#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>

// Oboe playback for stereo PCM16 @ 32,768 Hz (GBA APU contract).
class GbaApuAudioOutput {
 public:
  static constexpr int kSampleRate = 32768;
  static constexpr int kChannelCount = 2;

  static GbaApuAudioOutput& instance();

  using Owner = std::uint64_t;

  struct Metrics {
    std::uint64_t stream = 0;
    std::uint64_t queued_frames = 0;
    std::uint64_t underrun_callbacks = 0;
    std::uint64_t underrun_frames = 0;
    std::uint64_t overflow_events = 0;
    std::uint64_t dropped_frames = 0;
    std::uint64_t trim_events = 0;
    std::uint64_t trimmed_frames = 0;
    std::uint64_t callback_count = 0;
    std::uint64_t max_callback_ns = 0;
    int32_t buffer_frames = 0;
    std::uint64_t stretch_frames = 0;
  };

  bool start(Owner owner, bool steady_music, float playback_rate);
  void stop(Owner owner);
  bool enqueue_interleaved_pcm16(Owner owner, const std::int16_t* samples,
                                std::size_t frame_count);
  [[nodiscard]] Metrics metrics(Owner owner) const;
  [[nodiscard]] bool stream_failed(Owner owner) const;
  void set_steady_music_enabled(Owner owner, bool enabled);
  void set_playback_rate_multiplier(Owner owner, float multiplier);

 private:
  GbaApuAudioOutput();
  ~GbaApuAudioOutput();
  void stop_locked();
  [[nodiscard]] bool owns_stream(Owner owner) const;

  struct StreamHolderImpl;
  mutable std::mutex mutex_;
  std::unique_ptr<StreamHolderImpl> holder_;
  std::uint64_t stream_generation_ = 0;
};
