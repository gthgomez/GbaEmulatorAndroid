#include "apu_audio_oboe.h"
#include "stereo_pcm_queue.h"
#ifdef FLOWFRAME_LAB
#include "../../lab/cpp/lab_audio.h"
#endif

#include <android/log.h>
#include <oboe/Oboe.h>

#include <array>
#include <atomic>
#include <cstring>
#include <chrono>

namespace {

constexpr const char* kTag = "GbaApuAudio";
// Roughly 250 ms at 32,768 Hz, including accelerated batches.
constexpr std::size_t kRingCapacityFrames = 8192;
constexpr std::size_t kWallBacklogFrames = 4 * 549;
constexpr int32_t kOboeBufferCapacityFrames = 4096;
constexpr std::size_t kPrerollFrames = 2 * 549;
using AudioQueue = StereoPcmQueue<kRingCapacityFrames>;

static_assert(std::atomic<std::uint64_t>::is_always_lock_free);
static_assert(std::atomic<bool>::is_always_lock_free);
static_assert(std::atomic<float>::is_always_lock_free);
static_assert(std::atomic<std::uint32_t>::is_always_lock_free);

// Oboe shares ownership of this object through stream closure and error delivery.
class GbaApuStreamCallback : public oboe::AudioStreamDataCallback,
                             public oboe::AudioStreamErrorCallback {
 public:
  oboe::DataCallbackResult onAudioReady(oboe::AudioStream*, void* audio_data,
                                        int32_t num_frames) override {
    const auto started = std::chrono::steady_clock::now();
    auto* out = static_cast<std::int16_t*>(audio_data);
    const auto frames = static_cast<std::size_t>(num_frames);
    const bool steady = steady_music.load(std::memory_order_relaxed);
    const auto read = ring.dequeue_for_playback(out, frames,
                                                playback_rate.load(std::memory_order_relaxed),
                                                steady, kWallBacklogFrames);
    if (read.discarded != 0) {
      trim_events.fetch_add(1, std::memory_order_relaxed);
      trimmed_frames.fetch_add(static_cast<std::uint32_t>(read.discarded), std::memory_order_relaxed);
    }
    dropouts.finish_callback(out, read.frames, frames, read.prefix);
#ifdef FLOWFRAME_LAB
    lab_audio::copy(1, out, frames);
#endif
    if (startup.observe(out, frames)) {
      first_signal_callback_ns.store(static_cast<std::uint64_t>(
          std::chrono::duration_cast<std::chrono::nanoseconds>(started - start_time).count()),
          std::memory_order_relaxed);
    }
    // Only this stream's callback writes these counters. Never lock or log on this thread.
    const auto ns = static_cast<std::uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - started).count());
    if (ns > max_callback_ns.load(std::memory_order_relaxed)) {
      max_callback_ns.store(ns, std::memory_order_relaxed);
    }
#ifdef FLOWFRAME_LAB
    lab_audio::monitor(out, frames);
#endif
    callback_count.fetch_add(1, std::memory_order_relaxed);
    return oboe::DataCallbackResult::Continue;
  }

  // The producer/lifecycle owner closes the stream on its own thread. Oboe
  // must not close it concurrently with a lifecycle stop.
  bool onError(oboe::AudioStream*, oboe::Result error) override {
    failed.store(true, std::memory_order_release);
    __android_log_print(ANDROID_LOG_WARN, kTag, "audio stream disconnected: %s",
                        oboe::convertToText(error));
    return true;
  }

  AudioQueue ring;
  std::atomic<std::uint64_t> callback_count{0};
  std::atomic<std::uint64_t> max_callback_ns{0};
  StereoDropouts dropouts;
  StereoStartup startup;
  std::chrono::steady_clock::time_point start_time;
  std::atomic<std::uint64_t> first_signal_callback_ns{0};
  std::atomic<std::uint32_t> trim_events{0};
  std::atomic<std::uint32_t> trimmed_frames{0};
  std::atomic<float> playback_rate{1.0f};
  std::atomic<bool> steady_music{false};
  std::atomic<bool> failed{false};
};

}  // namespace

struct GbaApuAudioOutput::StreamHolderImpl {
  std::shared_ptr<GbaApuStreamCallback> callback = std::make_shared<GbaApuStreamCallback>();
  std::shared_ptr<oboe::AudioStream> stream;
  Owner owner = 0;
  std::uint64_t overflow_events = 0;
  std::uint64_t dropped_frames = 0;
  std::int64_t first_enqueue_ns = -1;
  StereoReserve reserve;
  std::uint64_t stretch_frames = 0;
};

GbaApuAudioOutput::GbaApuAudioOutput() = default;
GbaApuAudioOutput::~GbaApuAudioOutput() { stop_locked(); }

GbaApuAudioOutput& GbaApuAudioOutput::instance() {
  static GbaApuAudioOutput output;
  return output;
}

bool GbaApuAudioOutput::start(Owner owner, bool steady_music, float playback_rate) {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (owner == 0 || (holder_ != nullptr && !owns_stream(owner))) {
    return false;
  }
  if (holder_ != nullptr && !holder_->callback->failed.load(std::memory_order_acquire)) {
    return true;
  }
  stop_locked();
  auto holder = std::make_unique<StreamHolderImpl>();
  holder->owner = owner;
  holder->callback->steady_music.store(steady_music, std::memory_order_relaxed);
  holder->callback->playback_rate.store(playback_rate, std::memory_order_relaxed);
  constexpr std::size_t kMaxPrerollFrames = kPrerollFrames * 4;
  static constexpr std::array<std::int16_t, kMaxPrerollFrames * AudioQueue::kChannels> silence{};
  const float preroll_rate = !steady_music && playback_rate >= 1.0f
      ? std::min(playback_rate, 4.0f) : 1.0f;
  (void)holder->callback->ring.enqueue(
      silence.data(), static_cast<std::size_t>(kPrerollFrames * preroll_rate));


  oboe::AudioStreamBuilder builder;
  builder.setDirection(oboe::Direction::Output)
      ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
      ->setSharingMode(oboe::SharingMode::Exclusive)
      ->setFormat(oboe::AudioFormat::I16)
      ->setChannelCount(kChannelCount)
      ->setSampleRate(kSampleRate)
      ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
      ->setUsage(oboe::Usage::Game)
      ->setContentType(oboe::ContentType::Music)
      ->setDataCallback(holder->callback)
      ->setErrorCallback(holder->callback)
      ->setBufferCapacityInFrames(kOboeBufferCapacityFrames);

#ifdef FLOWFRAME_LAB
  // Only the optional, user-approved system mix test requests a shared
  // stream. Keep the latency and routing of the normal matrix unchanged.
  if (lab_audio::shared_mix()) {
    builder.setPerformanceMode(oboe::PerformanceMode::None)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setAllowedCapturePolicy(oboe::AllowedCapturePolicy::All);
  }
#endif
  const oboe::Result open_result = builder.openStream(holder->stream);
  if (open_result != oboe::Result::OK || holder->stream == nullptr) {
    __android_log_print(ANDROID_LOG_ERROR, kTag, "openStream failed: %s",
                        oboe::convertToText(open_result));
    return false;
  }

  if (holder->stream->getSampleRate() != kSampleRate ||
      holder->stream->getChannelCount() != kChannelCount ||
      holder->stream->getFormat() != oboe::AudioFormat::I16) {
    __android_log_print(ANDROID_LOG_ERROR, kTag, "unexpected audio stream format");
    holder->stream->close();
    return false;
  }

  holder->callback->start_time = std::chrono::steady_clock::now();
  const oboe::Result start_result = holder->stream->requestStart();
  if (start_result != oboe::Result::OK) {
    __android_log_print(ANDROID_LOG_ERROR, kTag, "requestStart failed: %s",
                        oboe::convertToText(start_result));
    holder->stream->close();
    return false;
  }

#ifdef FLOWFRAME_LAB
  lab_audio::set_device(holder->stream->getDeviceId());
#endif
  ++stream_generation_;
  holder_ = std::move(holder);
  return true;
}

void GbaApuAudioOutput::stop(Owner owner) {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (owns_stream(owner)) {
    stop_locked();
  }
}

bool GbaApuAudioOutput::owns_stream(Owner owner) const {
  return holder_ != nullptr && holder_->owner == owner;
}

void GbaApuAudioOutput::stop_locked() {
  if (holder_ == nullptr) {
    return;
  }
  holder_->stream->requestStop();
  holder_->stream->close();
  const auto remaining = holder_->callback->ring.available_frames();
  const bool disconnected = holder_->callback->failed.load(std::memory_order_acquire);
  const auto trimmed = holder_->callback->trimmed_frames.load(std::memory_order_relaxed);
  const auto underruns = holder_->callback->dropouts.callbacks.load(std::memory_order_relaxed);
  __android_log_print(ANDROID_LOG_DEBUG, kTag,
                      "audio stream stopped: disconnected=%d queued_frames_discarded=%zu "
                      "overflow_dropped_frames=%llu trimmed_frames=%u underrun_callbacks=%u",
                      disconnected, remaining, static_cast<unsigned long long>(holder_->dropped_frames),
                      trimmed, underruns);
  // Output timeline and wall time differ when the device pulls in bursts.
  // Game-authored silence is included. Neither measure is speaker latency.
  const auto& callback = *holder_->callback;
  __android_log_print(ANDROID_LOG_DEBUG, kTag,
                      "audio startup: first_enqueue_ns=%lld leading_silent_frames=%llu "
                      "first_signal_callback_ns=%llu signal_seen=%d",
                      static_cast<long long>(holder_->first_enqueue_ns),
                      static_cast<unsigned long long>(callback.startup.silent_frames.load()),
                      static_cast<unsigned long long>(callback.first_signal_callback_ns.load()),
                      static_cast<int>(callback.startup.signal_seen.load()));
#ifdef FLOWFRAME_LAB
  lab_audio::set_device(0);
#endif
  holder_.reset();
}

bool GbaApuAudioOutput::enqueue_interleaved_pcm16(Owner owner, const std::int16_t* samples,
                                                  const std::size_t frame_count) {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (!owns_stream(owner) || holder_->callback->failed.load(std::memory_order_acquire) ||
      frame_count == 0 || samples == nullptr) {
    return false;
  }
#ifdef FLOWFRAME_LAB
  lab_audio::copy(0, samples, frame_count);
#endif
  auto& callback = *holder_->callback;
  const bool normal_pitch = callback.steady_music.load(std::memory_order_relaxed) ||
                            callback.playback_rate.load(std::memory_order_relaxed) == 1.0f;
  const auto extra = holder_->reserve.extend(samples, frame_count,
                                             callback.ring.available_frames(), normal_pitch);
  const auto accepted = callback.ring.enqueue(extra ? holder_->reserve.samples() : samples,
                                              frame_count + extra);
  holder_->stretch_frames += extra;
  if (accepted && holder_->first_enqueue_ns < 0) {
    holder_->first_enqueue_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - holder_->callback->start_time).count();
  }
  if (accepted < frame_count) {
    ++holder_->overflow_events;
    holder_->dropped_frames += frame_count - accepted;
  }
  return true;
}

GbaApuAudioOutput::Metrics GbaApuAudioOutput::metrics(Owner owner) const {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (!owns_stream(owner)) {
    return {};
  }
  const auto& callback = *holder_->callback;
  return {stream_generation_,
          callback.ring.available_frames(),
          callback.dropouts.callbacks.load(std::memory_order_relaxed),
          callback.dropouts.frames.load(std::memory_order_relaxed),
          holder_->overflow_events,
          holder_->dropped_frames,
          callback.trim_events.load(std::memory_order_relaxed),
          callback.trimmed_frames.load(std::memory_order_relaxed),
          callback.callback_count.load(std::memory_order_relaxed),
          callback.max_callback_ns.load(std::memory_order_relaxed),
          holder_->stream->getBufferSizeInFrames(), holder_->stretch_frames};
}

bool GbaApuAudioOutput::stream_failed(Owner owner) const {
  const std::lock_guard<std::mutex> lock(mutex_);
  return !owns_stream(owner) || holder_->callback->failed.load(std::memory_order_acquire);
}

void GbaApuAudioOutput::set_steady_music_enabled(Owner owner, const bool enabled) {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (owns_stream(owner)) {
    holder_->callback->steady_music.store(enabled, std::memory_order_relaxed);
  }
}

void GbaApuAudioOutput::set_playback_rate_multiplier(Owner owner, const float multiplier) {
  const std::lock_guard<std::mutex> lock(mutex_);
  if (owns_stream(owner)) {
    holder_->callback->playback_rate.store(multiplier, std::memory_order_relaxed);
  }
}
