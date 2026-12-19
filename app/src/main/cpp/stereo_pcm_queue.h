#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cmath>
#include <cstring>

// One producer and one consumer. Neither cursor is reset while a callback can use it.
template <std::size_t CapacityFrames>
class StereoPcmQueue {
 public:
  static constexpr std::size_t kChannels = 2;
  static constexpr float kMaxPlaybackRate = 8.0f;

  struct ReadResult {
    std::size_t frames;
    std::size_t discarded;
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
    previous_rate_ = rate;
    auto limit = CapacityFrames;
    if (steady_music || downshift) {
      const auto wall_frames = std::min(CapacityFrames, std::max(wall_backlog_frames, frames));
      // Round up for fractional rates. The whole queue need never be exceeded.
      limit = static_cast<std::size_t>(std::min(
          static_cast<double>(CapacityFrames), std::ceil(static_cast<double>(wall_frames) * rate)));
    }
    return dequeue(output, frames, rate, limit);
  }

  // Only the callback can trim old samples, preserving ownership of the read cursor.
  [[nodiscard]] ReadResult dequeue(std::int16_t* output, std::size_t frames,
                                   float rate = 1.0f,
                                   std::size_t max_backlog = CapacityFrames) {
    if (output == nullptr || frames == 0) {
      return {0, 0};
    }

    const auto write = write_pos_.load(std::memory_order_acquire);
    auto read = read_pos_.load(std::memory_order_relaxed);
    const auto backlog = write - read;
    const auto discarded = backlog - std::min(backlog, std::max(max_backlog, frames));
    read += discarded;
    rate = normalized_rate(rate);

    if (rate == 1.0f) {
      const auto count = std::min(frames, write - read);
      const auto slot = read % CapacityFrames;
      const auto first = std::min(count, CapacityFrames - slot);
      std::memcpy(output, samples_.data() + slot * kChannels, sample_bytes(first));
      if (first < count) {
        std::memcpy(output + first * kChannels, samples_.data(), sample_bytes(count - first));
      }
      read_pos_.store(read + count, std::memory_order_release);
      return {count, discarded};
    }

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
  alignas(64) std::atomic<std::size_t> write_pos_{0};
};

// Shared between the real-time consumer and the off-thread metrics reader.
// Only the callback writes counters and fills missing stereo samples.
struct StereoDropouts {
  std::atomic<std::uint32_t> callbacks{0};
  std::atomic<std::uint32_t> frames{0};

  void fill_missing(std::int16_t* stereo, std::size_t produced, std::size_t requested) {
    if (produced >= requested) return;
    const auto missing = requested - produced;
    std::memset(stereo + produced * 2, 0, missing * 2 * sizeof(*stereo));
    frames.fetch_add(static_cast<std::uint32_t>(missing), std::memory_order_relaxed);
    callbacks.fetch_add(1, std::memory_order_relaxed);
  }
};
