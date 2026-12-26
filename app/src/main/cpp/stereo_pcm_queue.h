#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cmath>
#include <cstring>

// Sync fast-forward consumes 2, 3 or 4 input frames per output. Skipping
// directly to each Nth frame folds high frequencies into the audible band.
// This causal FIR runs only on the consumer and costs eight output samples
// of group delay. Normal speed and Steady Music use the original copy path.
class StereoDecimator {
 public:
  void reset() { factor_ = 0; }

  void push(const std::int16_t* pair, std::size_t factor) {
    if (factor != factor_) {
      history_.fill({pair[0], pair[1]});
      factor_ = factor;
    }
    newest_ = (newest_ + 1) & kMask;
    history_[newest_] = {pair[0], pair[1]};
  }

  void output(std::int16_t* pair) const {
    const auto* taps = factor_ == 2 ? kTwo : (factor_ == 3 ? kThree : kFour);
    const auto middle = 8 * factor_;
    // Symmetry halves the multiply count. Each full kernel has absolute
    // coefficient sum <= 53240, so the accumulator fits signed 32 bits.
    std::int32_t left = history_[(newest_ - middle) & kMask][0] * taps[middle];
    std::int32_t right = history_[(newest_ - middle) & kMask][1] * taps[middle];
    for (std::size_t i = 0; i < middle; ++i) {
      const auto& a = history_[(newest_ - i) & kMask];
      const auto& b = history_[(newest_ - 2 * middle + i) & kMask];
      left += (a[0] + b[0]) * taps[i];
      right += (a[1] + b[1]) * taps[i];
    }
    pair[0] = pcm(left);
    pair[1] = pcm(right);
  }

 private:
  static std::int16_t pcm(std::int32_t sum) {
    const auto rounded = (sum + (sum < 0 ? -16384 : 16384)) / 32768;
    return static_cast<std::int16_t>(std::clamp(rounded, -32768, 32767));
  }

  // First half through center of 16*N+1 Hamming-windowed sinc kernels.
  // h[i] = sinc(0.8*(i-8*N)/N) * (0.54-0.46*cos(2*pi*i/(16*N))).
  // Normalize and round to Q15, then adjust the center for unity DC gain.
  static constexpr std::int16_t kTwo[] = {
      50, 0, -81, -74, 110, 256, 0, -496, -413, 551, 1183, 0,
      -2144, -1884, 2956, 9824, 13092};
  static constexpr std::int16_t kThree[] = {
      33, 15, -18, -54, -64, -20, 73, 159, 150, 0, -233, -383, -276,
      118, 595, 789, 408, -497, -1430, -1634, -509, 1971, 5104, 7718, 8738};
  static constexpr std::int16_t kFour[] = {
      25, 16, 0, -21, -41, -49, -37, 0, 55, 107, 128, 94, 0, -131,
      -248, -289, -207, 0, 276, 514, 592, 422, 0, -567, -1073, -1269,
      -943, 0, 1479, 3241, 4916, 6117, 6554};
  static constexpr std::size_t kMask = 127;
  std::array<std::array<std::int16_t, 2>, kMask + 1> history_{};
  std::size_t newest_ = 0;
  std::size_t factor_ = 0;
};

// A late producer can exhaust the queue even at normal pitch. Extend a
// short batch only below a low watermark by matching two stereo windows,
// then overlapping them. Sample spacing stays unchanged. All searching
// and blending runs on the producer, never on the Oboe callback.
class StereoReserve {
 public:
  static constexpr std::size_t kThreshold = 850;
  static constexpr std::size_t kMaxExtra = 176;
  static constexpr std::size_t kOverlap = 96;

  std::size_t extend(const std::int16_t* in, std::size_t frames, std::size_t pending,
                     bool normal_pitch) {
    if (!normal_pitch || pending >= kThreshold || frames < 548 || frames > 549 || !in) return 0;
    const std::size_t join = frames / 2;
    const std::size_t minimum = pending < 549 ? 96 : 64;
    std::size_t lag = minimum;
    std::uint32_t best = UINT32_MAX;
    for (std::size_t candidate = minimum; candidate <= kMaxExtra; ++candidate) {
      std::uint32_t cost = 0;
      for (std::size_t i = 2 * join; i < 2 * (join + kOverlap); ++i) {
        cost += static_cast<std::uint32_t>(std::abs(in[i] - in[i - 2 * candidate]));
      }
      if (cost < best) {
        best = cost;
        lag = candidate;
        if (!cost) break;
      }
    }
    std::copy_n(in, 2 * join, output_.data());
    constexpr int span = kOverlap - 1;
    for (int i = 0; i <= span; ++i) {
      for (int c = 0; c < 2; ++c) {
        const auto j = 2 * (join + i) + c;
        output_[j] = static_cast<std::int16_t>(
            (in[j] * (span - i) + in[j - 2 * lag] * i) / span);
      }
    }
    std::copy(in + 2 * (join + kOverlap - lag), in + 2 * frames,
              output_.data() + 2 * (join + kOverlap));
    return lag;
  }
  const std::int16_t* samples() const { return output_.data(); }

 private:
  std::array<std::int16_t, 2 * (549 + kMaxExtra)> output_{};
};

// One producer and one consumer. Neither cursor is reset while a callback can use it.
template <std::size_t CapacityFrames>
class StereoPcmQueue {
 public:
  static constexpr std::size_t kChannels = 2;
  static constexpr float kMaxPlaybackRate = 8.0f;

  struct ReadResult {
    std::size_t frames;
    std::size_t discarded;
    // Missing output before the first recovered PCM, excluded from frames.
    std::size_t prefix = 0;
  };

  // Called by the producer or while producer calls are serialized externally.
  [[nodiscard]] std::size_t available_frames() const {
    const auto write = write_pos_.load(std::memory_order_relaxed);
    const auto read = read_pos_.load(std::memory_order_acquire);
    return write - read;
  }

  // Accept only the prefix that fits. The consumer may still be reading any older slot.
  [[nodiscard]] std::size_t enqueue(const std::int16_t* samples, std::size_t frames) {
    if (samples == nullptr || frames == 0) {
      return 0;
    }

    const auto write = write_pos_.load(std::memory_order_relaxed);
    const auto read = read_pos_.load(std::memory_order_acquire);
    const auto count = std::min(frames, CapacityFrames - (write - read));
    const auto slot = write % CapacityFrames;
    const auto first = std::min(count, CapacityFrames - slot);
    std::memcpy(samples_.data() + slot * kChannels, samples, sample_bytes(first));
    if (first < count) {
      std::memcpy(samples_.data(), samples + first * kChannels, sample_bytes(count - first));
    }
    write_pos_.store(write + count, std::memory_order_release);
    return count;
  }

  // Only the consumer sees rate transitions. A stream primed at 4x can
  // otherwise retain 134 ms of old PCM indefinitely after returning to 1x.
  // On a downshift, apply the steady-mode wall-time ceiling once, retaining
  // enough input to supply even a callback larger than that ceiling.
  [[nodiscard]] ReadResult dequeue_for_playback(std::int16_t* output, std::size_t frames,
                                                 float rate, bool steady_music,
                                                 std::size_t wall_backlog_frames) {
    if (output == nullptr || frames == 0) return {0, 0};
    rate = steady_music ? 1.0f : normalized_rate(rate);
    const bool downshift = rate < previous_rate_;
    // Switching from 1x consumption (including Steady Music) to 4x Sync
    // can exhaust a whole 1x queue before the next video frame arrives.
    // Finish up to one video period at 1x while the producer accelerates.
    // Do this only on a live transition, never on a primed stream startup.
    if (rate != previous_rate_) {
      const bool accelerate = previous_rate_ == 1.0f && (rate == 2 || rate == 3 || rate == 4);
      upshift_budget_ = accelerate && started_ && CapacityFrames >= 3 * kBatch * rate ? kBatch : 0;
    }
    previous_rate_ = rate;
    if (upshift_budget_) {
      const auto pending = write_pos_.load(std::memory_order_acquire) -
                           read_pos_.load(std::memory_order_relaxed);
      if (frames <= upshift_budget_ && pending >= frames && pending < 2 * kBatch * rate) {
        upshift_budget_ -= frames;
        rate = 1.0f;
      } else {
        upshift_budget_ = 0;
      }
    }
    auto limit = CapacityFrames;
    if (steady_music || downshift) {
      const auto wall_frames = std::min(CapacityFrames, std::max(wall_backlog_frames, frames));
      // Round up for fractional rates. The whole queue need never be exceeded.
      limit = static_cast<std::size_t>(std::min(
          static_cast<double>(CapacityFrames), std::ceil(static_cast<double>(wall_frames) * rate)));
    }
    // After an empty callback the video producer can resume one batch
    // at a time. Draining the first batch immediately leaves no cushion
    // when the callback and video periods differ. Release short tails
    // after one video period rounded to a callback. With a sustained
    // producer and unpredictable callbacks, allow up to two periods in total.
    // Every silent frame still counts towards the dropout metrics.
    std::size_t prefix = 0;
    if (refill_ && rate == 1.0f && frames <= 2 * kBatch &&
        frames + kBatch <= CapacityFrames) {
      const auto pending = write_pos_.load(std::memory_order_acquire) -
                           read_pos_.load(std::memory_order_relaxed);
      if (pending == 0) return {0, 0};
      // A small first request doesn't predict the next burst. Reserve up
      // to two video periods once after starvation. A full 548/549-pair
      // batch is a potential continuing stream, not a short final tail.
      // Don't add silence when two periods are already queued at entry.
      if ((waited_ != 0 || pending < 2 * kBatch) && (waited_ < kBatch || pending >= kBatch - 1)) {
        prefix = std::min(frames, 2 * kBatch - waited_);
      }
      if (prefix == frames) {
        waited_ += frames;
        return {0, 0};
      }
    }
    auto result = dequeue(output + prefix * kChannels, frames - prefix, rate, limit, steady_music);
    started_ = result.frames != 0;
    result.prefix = prefix;
    refill_ = result.frames == 0 && rate == 1.0f;
    waited_ = 0;
    return result;
  }

  // Only the callback can trim old samples, preserving ownership of the read cursor.
  [[nodiscard]] ReadResult dequeue(std::int16_t* output, std::size_t frames,
                                   float rate = 1.0f,
                                   std::size_t max_backlog = CapacityFrames,
                                   bool blend_trim = false) {
    if (output == nullptr || frames == 0) {
      return {0, 0};
    }

    const auto write = write_pos_.load(std::memory_order_acquire);
    auto read = read_pos_.load(std::memory_order_relaxed);
    const auto backlog = write - read;
    const auto discarded = backlog - std::min(backlog, std::max(max_backlog, frames));
    read += discarded;
    rate = normalized_rate(rate);

    if (discarded != 0) filter_.reset();
    if (rate == 1.0f) {
      filter_.reset();
      const auto count = std::min(frames, write - read);
      const auto slot = read % CapacityFrames;
      const auto first = std::min(count, CapacityFrames - slot);
      std::memcpy(output, samples_.data() + slot * kChannels, sample_bytes(first));
      if (first < count) {
        std::memcpy(output + first * kChannels, samples_.data(), sample_bytes(count - first));
      }
      // In Steady Music fast-forward the latency cap may skip a block
      // on every callback. Continue the untrimmed waveform at the seam,
      // then crossfade to the retained block over at most 1.46 ms.
      // Both regions are still owned by this reader until read_pos_ moves.
      if (blend_trim && discarded && count >= 2) {
        const auto length = static_cast<int>(std::min<std::size_t>(48, count));
        const int span = length - 1;
        for (int i = 0; i < span; ++i) {
          const auto old = (read - discarded + i) % CapacityFrames;
          for (std::size_t c = 0; c < kChannels; ++c) {
            auto& sample = output[i * kChannels + c];
            const int original = samples_[old * kChannels + c];
            sample = static_cast<std::int16_t>((original * (span - i) + sample * i) / span);
          }
        }
      }
      read_pos_.store(read + count, std::memory_order_release);
      return {count, discarded};
    }

    if (rate == 2.0f || rate == 3.0f || rate == 4.0f) {
      const auto factor = static_cast<std::size_t>(rate);
      const auto count = std::min(frames, (write - read) / factor);
      for (std::size_t i = 0; i < count; ++i) {
        for (std::size_t j = 0; j < factor; ++j) {
          filter_.push(samples_.data() + (read % CapacityFrames) * kChannels, factor);
          ++read;
        }
        filter_.output(output + i * kChannels);
      }
      if (count < frames) filter_.reset();
      read_pos_.store(read, std::memory_order_release);
      return {count, discarded};
    }

    filter_.reset();
    std::size_t produced = 0;
    while (produced < frames) {
      const float phase = read_phase_ + rate;
      const auto advance = static_cast<std::size_t>(phase);
      if (write - read < advance) {
        break;
      }
      const auto slot = (read % CapacityFrames) * kChannels;
      output[produced * kChannels] = samples_[slot];
      output[produced * kChannels + 1] = samples_[slot + 1];
      ++produced;
      read += advance;
      read_phase_ = phase - static_cast<float>(advance);
    }
    read_pos_.store(read, std::memory_order_release);
    return {produced, discarded};
  }

 private:
  // A power-of-two capacity keeps slot indices continuous when counters wrap.
  static_assert(CapacityFrames > 0 && (CapacityFrames & (CapacityFrames - 1)) == 0);
  static_assert(std::atomic<std::size_t>::is_always_lock_free);

  static constexpr float normalized_rate(float rate) {
    return rate >= 1.0f ? std::min(rate, kMaxPlaybackRate) : 1.0f;
  }

  static constexpr std::size_t sample_bytes(std::size_t frames) {
    return frames * kChannels * sizeof(std::int16_t);
  }

  std::array<std::int16_t, CapacityFrames * kChannels> samples_{};
  alignas(64) std::atomic<std::size_t> read_pos_{0};
  float read_phase_ = 0.0f;
  float previous_rate_ = 1.0f;
  // ceil(280896 guest cycles / 512 cycles per stereo frame).
  static constexpr std::size_t kBatch = 549;
  bool started_ = false;
  std::size_t upshift_budget_ = 0;
  bool refill_ = false;
  std::size_t waited_ = 0;
  StereoDecimator filter_;
  alignas(64) std::atomic<std::size_t> write_pos_{0};
};

// Shared between the real-time consumer and the off-thread metrics reader.
// Only the callback writes counters and fills missing stereo samples.
struct StereoDropouts {
  std::atomic<std::uint32_t> callbacks{0};
  std::atomic<std::uint32_t> frames{0};

  // Smooth the edges of real PCM at an underrun, while keeping all missing
  // samples silent. Carry recovery across callbacks smaller than 1 ms.
  void finish_callback(std::int16_t* stereo, std::size_t produced, std::size_t requested,
                       std::size_t prefix = 0) {
    if (prefix > 0) {
      std::memset(stereo, 0, prefix * 2 * sizeof(*stereo));
      frames.fetch_add(static_cast<std::uint32_t>(prefix), std::memory_order_relaxed);
      if (prefix + produced == requested) callbacks.fetch_add(1, std::memory_order_relaxed);
      stereo += 2 * prefix;
      requested -= prefix;
    }
    constexpr std::size_t kRamp = 32;
    const auto ramp_in = std::min(recovery_, produced);
    for (std::size_t i = 0; i < ramp_in; ++i) {
      scale(stereo + 2 * i, static_cast<int>(kRamp + 1 - recovery_));
      --recovery_;
    }
    if (produced < requested) {
      for (std::size_t i = 0; i < std::min(kRamp, produced); ++i) {
        scale(stereo + 2 * (produced - 1 - i), static_cast<int>(i));
      }
      recovery_ = kRamp;
      fill_missing(stereo, produced, requested);
    }
  }

  void fill_missing(std::int16_t* stereo, std::size_t produced, std::size_t requested) {
    if (produced >= requested) return;
    const auto missing = requested - produced;
    std::memset(stereo + produced * 2, 0, missing * 2 * sizeof(*stereo));
    frames.fetch_add(static_cast<std::uint32_t>(missing), std::memory_order_relaxed);
    callbacks.fetch_add(1, std::memory_order_relaxed);
  }

 private:
  static void scale(std::int16_t* pair, int gain) {
    pair[0] = static_cast<std::int16_t>(pair[0] * gain / 32);
    pair[1] = static_cast<std::int16_t>(pair[1] * gain / 32);
  }
  std::size_t recovery_ = 0;
};

// Observe final output, including pre-roll, underruns and guest silence.
// The callback is the only writer. Stop-time diagnostics read atomically.
struct StereoStartup {
  std::atomic<std::uint64_t> silent_frames{0};
  std::atomic<bool> signal_seen{false};

  bool observe(const std::int16_t* stereo, std::size_t frames) {
    if (signal_seen.load(std::memory_order_relaxed)) return false;
    std::size_t i = 0;
    while (i < frames && stereo[i * 2] == 0 && stereo[i * 2 + 1] == 0) ++i;
    silent_frames.fetch_add(i, std::memory_order_relaxed);
    if (i == frames) return false;
    signal_seen.store(true, std::memory_order_relaxed);
    return true;
  }
};
