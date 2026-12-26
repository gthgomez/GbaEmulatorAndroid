#include "stereo_pcm_queue.h"

#include <array>
#include <atomic>
#include <cstdlib>
#include <cmath>
#include <iostream>
#include <thread>

namespace {

void expect(bool condition, const char* description) {
  if (!condition) {
    std::cerr << description << '\n';
    std::exit(EXIT_FAILURE);
  }
}

void test_full_queue_and_wraparound() {
  StereoPcmQueue<4> queue;
  constexpr std::array<std::int16_t, 10> input{1, -1, 2, -2, 3, -3, 4, -4, 5, -5};
  std::array<std::int16_t, 8> output{};

  expect(queue.dequeue(output.data(), 4).frames == 0, "empty read");
  expect(queue.enqueue(input.data(), 5) == 4, "oversized write is bounded");
  expect(queue.enqueue(input.data(), 1) == 0, "full queue rejects incoming frames");
  expect(queue.dequeue(output.data(), 2).frames == 2, "partial read releases two frames");
  expect(output[0] == 1 && output[1] == -1 && output[2] == 2 && output[3] == -2,
         "overflow leaves queued stereo samples intact");
  expect(queue.enqueue(input.data() + 6, 2) == 2, "new samples wrap into released slots");
  expect(queue.available_frames() == 4, "occupancy at capacity");
  expect(queue.dequeue(output.data(), 4).frames == 4, "full wrapped read");
  expect(output == std::array<std::int16_t, 8>{3, -3, 4, -4, 4, -4, 5, -5},
         "wrapped read preserves stereo order");
  expect(queue.available_frames() == 0, "queue empty after drain");
}

void test_accelerated_starvation() {
  StereoPcmQueue<8> queue;
  constexpr std::array<std::int16_t, 8> input{1, -1, 2, -2, 3, -3, 4, -4};
  std::array<std::int16_t, 8> output{};

  expect(queue.enqueue(input.data(), 1) == 1, "seed one frame");
  expect(queue.dequeue(output.data(), 4, 4.0f).frames == 0, "4x read waits for four frames");
  expect(queue.available_frames() == 1, "starvation does not move the read cursor");
  expect(queue.enqueue(input.data() + 2, 3) == 3, "complete four-frame input");
  expect(queue.dequeue(output.data(), 4, 4.0f).frames == 1, "4x read emits only real data");
  expect(output[0] == 1 && output[1] == -1 && queue.available_frames() == 0,
         "4x read consumes exactly four stereo frames");
}

void test_fractional_rate_and_latency_limit() {
  StereoPcmQueue<8> queue;
  constexpr std::array<std::int16_t, 12> input{1, -1, 2, -2, 3, -3, 4, -4, 5, -5, 6, -6};
  std::array<std::int16_t, 4> output{};

  expect(queue.enqueue(input.data(), 6) == 6, "seed fractional-rate input");
  expect(queue.dequeue(output.data(), 1, 1.5f).frames == 1 && output[0] == 1,
         "first fractional step advances one frame");
  expect(queue.dequeue(output.data(), 1, 1.5f).frames == 1 && output[0] == 2,
         "second fractional step advances two frames");
  expect(queue.available_frames() == 3, "fractional phase survives callback boundaries");

  const auto trimmed = queue.dequeue(output.data(), 2, 1.0f, 2);
  expect(trimmed.frames == 2 && trimmed.discarded == 1 && output[0] == 5 && output[2] == 6,
         "only the consumer discards old samples to limit latency");
}

void test_rate_change_bounds_old_pcm_once() {
  StereoPcmQueue<8192> queue;
  constexpr std::size_t ceiling = 4 * 549;
  constexpr std::size_t preroll_4x = 2 * 549 * 4;
  std::array<std::int16_t, 16384> pcm{};
  for (std::size_t i = 0; i < pcm.size() / 2; ++i) {
    pcm[2 * i] = static_cast<std::int16_t>(i);
    pcm[2 * i + 1] = static_cast<std::int16_t>(-static_cast<int>(i));
  }
  std::array<std::int16_t, 8192> out{};
  auto play = [&](std::size_t frames, float rate, bool steady = false) {
    return queue.dequeue_for_playback(out.data(), frames, rate, steady, ceiling);
  };
  expect(queue.enqueue(pcm.data(), preroll_4x) == preroll_4x, "4x preroll");
  expect(play(128, 4.0f).discarded == 0, "increasing rate leaves PCM intact");
  expect(queue.enqueue(pcm.data(), 512) == 512, "maintain accelerated backlog");
  auto changed = play(128, 1.0f);
  expect(changed.discarded == preroll_4x - ceiling && changed.frames == 128 &&
             queue.available_frames() == ceiling - 128 && out[0] == 2708 && out[1] == -2708,
         "4x to 1x reports trimmed stereo frames and preserves the new tail");
  expect(queue.enqueue(pcm.data(), 512) == 512, "restore backlog");
  expect(play(128, 1.0f).discarded == 0, "stable Sync does not keep trimming");
  expect(play(128, 1.0f, true).discarded == 256, "steady music still bounds the backlog");

  StereoPcmQueue<8192> large;
  expect(large.enqueue(pcm.data(), 8192) == 8192, "seed a large device callback");
  expect(large.dequeue_for_playback(out.data(), 1, 4.0f, false, ceiling).frames == 1,
         "establish accelerated rate");
  auto read = large.dequeue_for_playback(out.data(), 3000, 2.0f, false, ceiling);
  expect(read.frames == 3000 && read.discarded == 2188 && large.available_frames() == 0,
         "downshift retains a complete large callback at the new rate");
  expect(large.enqueue(pcm.data(), 512) == 512, "short queue before release");
  read = large.dequeue_for_playback(out.data(), 128, 1.0f, false, ceiling);
  expect(read.frames == 128 && read.discarded == 0 && large.available_frames() == 384,
         "downshift with little headroom preserves every sample");
}

void test_sync_antialiasing() {
  constexpr double tau = 6.283185307179586;
  constexpr std::size_t frames = 512;
  for (std::size_t factor : {2u, 3u, 4u}) {
    StereoPcmQueue<2048> queue;
    std::array<std::int16_t, frames * 4 * 2> input{};
    std::array<std::int16_t, frames * 2> out{};
    for (std::size_t i = 0; i < frames * factor; ++i) {
      // At the new rate, L lands at 1/8 sample rate, R at 3/4 (would alias to 1/4).
      const double phase = tau * i / factor;
      input[2 * i] = static_cast<std::int16_t>(std::lround(16000 * std::sin(phase / 8)));
      input[2 * i + 1] = static_cast<std::int16_t>(std::lround(16000 * std::sin(phase * 0.75)));
    }
    expect(queue.enqueue(input.data(), frames * factor) == frames * factor, "seed 2x-4x signal");
    // Split at a non-periodic boundary. Any filter reset would leak the right channel.
    constexpr std::size_t first = 137;
    expect(queue.dequeue_for_playback(out.data(), first, factor, false, 2196).frames == first,
           "first Sync callback completes");
    expect(queue.dequeue_for_playback(out.data() + first * 2, frames - first, factor, false, 2196)
               .frames == frames - first && queue.available_frames() == 0,
           "split accelerated read consumes exactly N stereo frames per output");
    std::int64_t pass_energy = 0;
    std::int64_t alias_energy = 0;
    for (std::size_t i = 32; i < frames; ++i) {
      pass_energy += out[2 * i] * out[2 * i];
      alias_energy += out[2 * i + 1] * out[2 * i + 1];
    }
    const auto reference = 16000LL * 16000 * (frames - 32) / 2;
    expect(std::abs(static_cast<double>(pass_energy) / reference - 1.0) < 0.01,
           "low-frequency stereo signal retains energy");
    expect(alias_energy * 10000 < pass_energy, "alias suppressed by at least 40 dB");
    expect(queue.enqueue(input.data(), frames) == frames, "seed Steady Music playback");
    expect(queue.dequeue_for_playback(out.data(), frames, factor, true, 2196).frames == frames &&
               std::equal(out.begin(), out.end(), input.begin()),
           "Steady Music bypasses Sync filter and stale history");
    for (std::size_t i = 0; i < frames * factor; ++i) {
      input[2 * i] = -32768;
      input[2 * i + 1] = 32767;
    }
    expect(queue.enqueue(input.data(), frames * factor) == frames * factor, "seed wrapped extrema");
    expect(queue.dequeue_for_playback(out.data(), frames, factor, false, 2196).frames == frames &&
               std::equal(out.begin(), out.end(), input.begin()),
           "accelerated constant inputs remain exact through both full-scale limits");
  }
}

void test_refill_after_empty_callback() {
  // Run the video producer and audio callback on a shared sample clock.
  // Late video batches recur every seven frames. One startup stall must
  // not become a succession of cuts as the two periods slip past each other.
  for (const std::size_t block : {64, 128, 192, 274, 512}) {
    StereoPcmQueue<8192> queue;
    std::array<std::int16_t, 2 * 549> pcm{};
    std::array<std::int16_t, 2 * 512> out{};
    auto read = [&] { return queue.dequeue_for_playback(out.data(), block, 1.0f, false, 2196); };
    expect(read().frames == 0, "stream runs dry");
    std::size_t batches = 0, copied = 0;
    for (std::size_t time = 0; time < 32768 * 10; time += block) {
      while (batches * 549 + (batches % 7 == 3 ? 200 : 0) <= time) {
        for (std::size_t i = 0; i < 549; ++i) {
          pcm[2 * i] = static_cast<std::int16_t>((549 * batches + i) % 30000);
          pcm[2 * i + 1] = -pcm[2 * i];
        }
        expect(queue.enqueue(pcm.data(), 549) == 549, "recovery has no overflow");
        ++batches;
      }
      const auto result = read();
      if (copied || time >= 549) expect(result.frames == block, "uninterrupted after refill");
      expect(result.discarded == 0, "normal-speed recovery does not trim");
      for (std::size_t i = 0; i < result.frames; ++i) {
        const auto sample = static_cast<std::int16_t>((copied + i) % 30000);
        expect(out[2 * i] == sample && out[2 * i + 1] == -sample, "refill preserves stereo sequence");
      }
      copied += result.frames;
    }
    expect(copied + queue.available_frames() == 549 * batches, "all input samples accounted for");
  }

  StereoPcmQueue<8192> queue;
  std::array<std::int16_t, 2 * 1200> pcm{};
  auto play = [&](std::size_t count, float rate = 1.0f) {
    return queue.dequeue_for_playback(pcm.data(), count, rate, false, 2196).frames;
  };
  expect(play(822) == 0 && queue.enqueue(pcm.data(), 512) == 512, "short tail after empty callback");
  expect(play(822) == 0 && play(822) == 512, "one large callback bounds the wait for a short tail");
  expect(play(128) == 0 && queue.enqueue(pcm.data(), 512) == 512, "new gap before rate change");
  expect(play(128, 4.0f) == 128, "Sync fast-forward bypasses refill");
  expect(play(128) == 0 && queue.enqueue(pcm.data(), 512) == 512, "empty before long request");
  expect(play(1200) == 512, "callbacks longer than two video frames never wait");
}

void test_dropout_edges() {
  StereoDropouts gaps;
  std::array<std::int16_t, 2 * 64> out{};
  auto fill = [&] {
    for (std::size_t i = 0; i < out.size(); i += 2) {
      out[i] = 16000;
      out[i + 1] = -16000;
    }
  };
  fill();
  const auto clean = out;
  gaps.finish_callback(out.data(), 64, 64);
  expect(out == clean, "uninterrupted PCM remains bit-exact");
  gaps.finish_callback(out.data(), 48, 64);
  expect(out[30] == 16000 && out[32] == 15500 && out[33] == -15500 &&
             out[94] == 0 && out[95] == 0, "partial callback ramps both channels to zero");
  expect(std::all_of(out.begin() + 96, out.end(), [](auto x) { return x == 0; }),
         "missing tail stays silent");
  fill();
  gaps.finish_callback(out.data(), 0, 64);
  expect(std::all_of(out.begin(), out.end(), [](auto x) { return x == 0; }),
         "complete dropout stays silent");
  fill();
  gaps.finish_callback(out.data(), 8, 8);
  gaps.finish_callback(out.data() + 16, 56, 56);
  for (int i = 0; i < 64; ++i) {
    const int expected = std::min(32, i + 1) * 500;
    expect(out[2 * i] == expected && out[2 * i + 1] == -expected,
           "recovery ramp spans short callbacks and preserves stereo polarity");
  }
  expect(gaps.callbacks == 2 && gaps.frames == 80, "edge smoothing keeps exact dropout counts");
}

void test_callback_starvation() {
  StereoPcmQueue<8> queue;
  StereoDropouts gaps;
  constexpr std::array<std::int16_t, 8> input{1, -1, 2, -2, 3, -3, 4, -4};
  auto output = input;
  auto consume = [&] {
    auto result = queue.dequeue(output.data(), 4);
    gaps.fill_missing(output.data(), result.frames, 4);
  };
  consume();
  expect(gaps.callbacks == 1 && gaps.frames == 4 && output == std::array<std::int16_t, 8>{},
         "complete dropout fills both channels and counts exactly one callback");
  expect(queue.enqueue(input.data(), 2) == 2, "partial recovery");
  output.fill(0x7FFF);
  consume();
  expect(gaps.callbacks == 2 && gaps.frames == 6 &&
             output == std::array<std::int16_t, 8>{1, -1, 2, -2, 0, 0, 0, 0},
         "partial dropout preserves existing stereo samples and clears the tail");
  expect(queue.enqueue(input.data(), 4) == 4, "full recovery");
  consume();
  expect(gaps.callbacks == 2 && gaps.frames == 6 && output == input,
         "normal output resumes and gap counters stop increasing");
}

void test_concurrent_stereo_order() {
  StereoPcmQueue<32> queue;
  constexpr int frame_count = 100'000;
  std::atomic<bool> producer_done{false};

  std::thread producer([&] {
    for (int frame = 0; frame < frame_count; ++frame) {
      const auto left = static_cast<std::int16_t>(frame % 30'000);
      const auto right = static_cast<std::int16_t>(-left - 1);
      const std::array<std::int16_t, 2> input{left, right};
      while (queue.enqueue(input.data(), 1) == 0) {
        std::this_thread::yield();
      }
    }
    producer_done.store(true, std::memory_order_release);
  });

  int verified = 0;
  while (verified < frame_count) {
    std::array<std::int16_t, 14> output{};
    auto result = queue.dequeue(output.data(), output.size() / 2);
    if (result.frames == 0) {
      if (!producer_done.load(std::memory_order_acquire)) {
        std::this_thread::yield();
        continue;
      }
      result = queue.dequeue(output.data(), output.size() / 2);
      if (result.frames == 0) {
        break;
      }
    }
    for (std::size_t frame = 0; frame < result.frames; ++frame) {
      const auto expected = static_cast<std::int16_t>(verified++ % 30'000);
      expect(output[frame * 2] == expected && output[frame * 2 + 1] == -expected - 1,
             "concurrent stereo sample is neither lost nor torn");
    }
  }
  producer.join();
  expect(verified == frame_count, "concurrent transfer checked all frames");
}

}  // namespace

int main() {
  test_full_queue_and_wraparound();
  test_accelerated_starvation();
  test_fractional_rate_and_latency_limit();
  test_sync_antialiasing();
  test_refill_after_empty_callback();
  test_dropout_edges();
  test_concurrent_stereo_order();
  test_callback_starvation();
  test_rate_change_bounds_old_pcm_once();
  std::cout << "Stereo PCM queue tests passed\n";
}
