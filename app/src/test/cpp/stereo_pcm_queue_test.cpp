#include "stereo_pcm_queue.h"

#include <array>
#include <atomic>
#include <cstdlib>
#include <cmath>
#include <iostream>
#include <thread>
#include <random>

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

void test_stereo_reserve() {
  StereoReserve reserve;
  std::array<std::int16_t, 1098> batch{};
  for (int i = 0; i < 549; ++i) {
    batch[i * 2] = static_cast<std::int16_t>((i % 109) * 400 - 20000);
    batch[i * 2 + 1] = static_cast<std::int16_t>(20000 - (i % 109) * 400);
  }
  expect(reserve.extend(batch.data(), 549, 0, false) == 0, "accelerated Sync stays exact");
  expect(reserve.extend(batch.data(), 549, 850, true) == 0, "healthy queue stays exact");
  expect(reserve.extend(batch.data(), 547, 0, true) == 0, "partial batch stays exact");
  for (const auto count : {548u, 549u}) {
    const auto extra = reserve.extend(batch.data(), count, 500, true);
    expect(extra == 109, "find one matching stereo period");
    for (std::size_t i = 0; i < 2 * (count + extra); ++i) {
      expect(reserve.samples()[i] == batch[i % 218], "loop preserves stereo waveform and pitch");
    }
  }
  // 55 guest fps, close to the observed 1x workload. Fixed 96-frame
  // output callbacks with the same 32,768 Hz device clock for both runs.
  for (const bool adapt : {false, true}) {
    std::size_t pending = 1098, missing = 0, extended = 0;
    for (int i = 0; i < 600; ++i) {
      const auto extra = reserve.extend(batch.data(), 548, pending, adapt);
      extended += extra;
      pending += 548 + extra;
      const auto calls = (i + 1) * 32768 / (55 * 96) - i * 32768 / (55 * 96);
      const auto requested = static_cast<std::size_t>(calls * 96);
      missing += requested - std::min(pending, requested);
      pending -= std::min(pending, requested);
      expect(pending < 2 * 549, "bounded reserve");
    }
    expect(adapt ? missing == 0 && extended > 0 : missing > 20000 && extended == 0,
           "low queue overlap closes the measured throughput gap");
  }
}

void test_live_sync_upshift() {
  // A 96-frame callback repeats roughly six times per GBA frame. A cold
  // switch to 4x would need 2304 frames even before a late first batch.
  StereoPcmQueue<8192> queue;
  std::array<std::int16_t, 2 * 4392> pcm{};
  std::array<std::int16_t, 2 * 96> out{};
  expect(queue.enqueue(pcm.data(), 2000) == 2000, "seed live playback");
  expect(queue.dequeue_for_playback(out.data(), 96, 1, true, 2196).frames == 96, "establish Steady Music");
  for (int i = 0; i < 6; ++i) {
    auto read = queue.dequeue_for_playback(out.data(), 96, 4, false, 2196);
    expect(read.frames == 96 && !read.discarded && !read.prefix, "bridge one delayed production interval");
  }
  expect(queue.available_frames() == 1040, "switch finishes within one video period");
  expect(queue.enqueue(pcm.data(), 2196) == 2196, "first 4x batch");
  expect(queue.dequeue_for_playback(out.data(), 96, 4, false, 2196).frames == 96 &&
         queue.available_frames() == 2852, "stable Sync consumes four frames per output");
}

void test_steady_trim_crossfade() {
  StereoPcmQueue<256> queue;
  std::array<std::int16_t, 512> input{}, out{};
  // Start close enough to the ring end that the old block wraps.
  expect(queue.enqueue(input.data(), 240) == 240, "prime wrap");
  expect(queue.dequeue(out.data(), 240).frames == 240, "drain prime");
  for (int i = 0; i < 192; ++i) {
    input[2*i] = i < 96 ? 23500 : -23500;
    input[2*i+1] = -input[2*i];
  }
  expect(queue.enqueue(input.data(), 192) == 192, "enqueue opposite phases");
  auto r = queue.dequeue_for_playback(out.data(), 64, 1, true, 96);
  expect(r.discarded == 96 && r.frames == 64 && queue.available_frames() == 32,
         "blend preserves latency bound and frame accounting");
  for (int i = 0; i < 64; ++i) {
    const int left = 23500 - 1000 * std::min(47, i);
    expect(out[2*i] == left && out[2*i+1] == -left,
           "steady trim joins both channels smoothly and ends at retained PCM");
  }
  expect(queue.dequeue(out.data(), 32).frames == 32, "drain tail");
  expect(queue.enqueue(input.data(), 98) == 98, "seed small trim");
  r = queue.dequeue_for_playback(out.data(), 2, 1, true, 2);
  expect(r.discarded == 96 && out[0] == 23500 && out[2] == -23500, "short callback endpoints");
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

void test_cold_producer() {
  // Model a cold first step taking 12 device periods. Compare the two
  // stream start points with the same producer and pre-roll. Silence
  // before stream start is wall time, not output or lost queue data.
  constexpr std::size_t block = 192, cold = 12 * block, preroll = 2 * 549;
  for (const auto start : {std::size_t{0}, cold}) {
    StereoPcmQueue<8192> queue;
    StereoStartup startup;
    StereoDropouts gaps;
    std::array<std::int16_t, 2 * preroll> pcm{};
    std::array<std::int16_t, 2 * block> out{};
    expect(queue.enqueue(pcm.data(), preroll) == preroll, "initial silence");
    for (std::size_t i = 1; i < pcm.size(); i += 2) pcm[i] = -8192;
    std::size_t first_callback = 0;
    for (auto t = start; t + block <= cold + 2 * preroll; t += block) {
      if (t == cold || t == cold + 5 * block) {
        expect(queue.enqueue(pcm.data(), preroll) == preroll, "producer supplied PCM");
      }
      const auto read = queue.dequeue_for_playback(out.data(), block, 1, false, 2196);
      gaps.finish_callback(out.data(), read.frames, block, read.prefix);
      if (startup.observe(out.data(), block)) first_callback = t;
    }
    expect(startup.signal_seen, "right-only signal detected");
    if (start == 0) {
      expect(gaps.callbacks == 7 && gaps.frames == cold - preroll &&
                 startup.silent_frames == cold && first_callback == cold,
             "early start exposes producer delay as partial and full gaps");
    } else {
      expect(gaps.callbacks == 0 && gaps.frames == 0 && startup.silent_frames == preroll &&
                 first_callback == cold + preroll / block * block,
             "starting with PCM ready preserves pre-roll without cold gaps");
    }
  }
}

void check_refill_clock(std::size_t cycles_per_batch, std::size_t late_phase) {
  const auto clock = [=](std::size_t batch) { return batch * cycles_per_batch / 512; };
  // Run the video producer and audio callback on a shared sample clock.
  // Late video batches recur every seven frames. One startup stall must
  // not become a succession of cuts as the two periods slip past each other.
  for (const std::size_t block : {64, 128, 192, 274, 512, 548, 549, 550, 600, 768, 822}) {
    StereoPcmQueue<8192> queue;
    std::array<std::int16_t, 2 * 549> pcm{};
    std::array<std::int16_t, 2 * 822> out{};
    StereoDropouts gaps;
    auto read = [&] { return queue.dequeue_for_playback(out.data(), block, 1.0f, false, 2196); };
    expect(read().frames == 0, "stream runs dry");
    gaps.finish_callback(out.data(), 0, block);
    std::size_t batches = 0, copied = 0;
    for (std::size_t time = 0; time < 32768 * 10; time += block) {
      while (clock(batches) + (batches % 7 == late_phase ? 200 : 0) <= time) {
        const auto count = clock(batches + 1) - clock(batches);
        for (std::size_t i = 0; i < count; ++i) {
          pcm[2 * i] = static_cast<std::int16_t>((clock(batches) + i) % 30000);
          pcm[2 * i + 1] = -pcm[2 * i];
        }
        expect(queue.enqueue(pcm.data(), count) == count, "recovery has no overflow");
        ++batches;
      }
      const auto result = read();
      if (result.frames || copied || time >= 1098u) {
        expect(result.frames + result.prefix == block, "no missing tail after refill");
      }
      if (copied) expect(result.prefix == 0, "uninterrupted after refill");
      if (!copied && result.frames) {
        expect(time + result.prefix <= 1098, "recovery wait bounded by two video periods");
      }
      expect(result.discarded == 0, "normal-speed recovery does not trim");
      for (std::size_t i = 0; i < result.frames; ++i) {
        const auto sample = static_cast<std::int16_t>((copied + i) % 30000);
        const auto offset = 2 * (i + result.prefix);
        expect(out[offset] == sample && out[offset + 1] == -sample, "refill preserves stereo sequence");
      }
      gaps.finish_callback(out.data(), result.frames, block, result.prefix);
      expect(std::all_of(out.begin(), out.begin() + 2 * result.prefix,
                         [](auto x) { return x == 0; }), "missing prefix is silent");
      if (result.prefix) {
        const auto index = std::min<std::size_t>(15, result.frames - 1);
        const int expected = static_cast<int>(index * (index + 1) / 32);
        const auto offset = 2 * (result.prefix + index);
        expect(out[offset] == expected && out[offset + 1] == -expected,
               "mid-block recovery ramps up at the first real sample");
        expect(gaps.callbacks == 2 + time / block, "partial recovery counts exactly one additional gap");
      }
      copied += result.frames;
      expect(gaps.frames == time + 2 * block - copied, "all silent frames reported");
    }
    expect(copied + queue.available_frames() == clock(batches), "all input samples accounted for");
  }
}

void test_refill_after_empty_callback() {
  // Delay each possible batch after the first, including the second
  // while the queue still contains exactly one video frame of PCM.
  for (std::size_t phase = 1; phase < 7; ++phase) {
    check_refill_clock(549 * 512, phase);  // Fixed upper-bound batch.
    check_refill_clock(280896, phase);     // Real alternating 548/549 output clock.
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

void test_mixed_refill() {
  using Sizes = std::array<std::size_t, 2>;
  for (const auto blocks : {Sizes{128, 822}, Sizes{822, 128}, Sizes{548, 822},
                            Sizes{822, 548}, Sizes{300, 800}, Sizes{32, 512}}) {
    StereoPcmQueue<8192> queue;
    StereoDropouts gaps;
    std::array<std::int16_t, 2 * 822> pcm{};
    auto play = [&](std::size_t n) {
      const auto r = queue.dequeue_for_playback(pcm.data(), n, 1, false, 2196);
      gaps.finish_callback(pcm.data(), r.frames, n, r.prefix);
      return r;
    };
    expect(play(blocks[0]).frames == 0, "mixed callback startup gap");
    std::size_t t = 0, batch = 0, written = 0, copied = 0, index = 0;
    while (t < 32768 * 10) {
      const auto block = blocks[index++ % 2];
      while (written + (batch % 7 == 3 ? 200 : 0) <= t) {
        const auto next = ++batch * 280896 / 512;
        expect(queue.enqueue(pcm.data(), next - written) == next - written, "mixed input fits");
        written = next;
      }
      const auto r = play(block);
      if (copied) expect(r.frames == block, "mixed refill never runs dry again");
      else expect(t + (r.frames ? r.prefix : block) <= 1098, "mixed refill deadline");
      t += block;
      copied += r.frames;
      expect(copied + queue.available_frames() == written &&
                 gaps.frames == t + blocks[0] - copied, "mixed frame accounting");
    }
  }
}

void test_irregular_refill() {
  // Draw a fresh request size on every callback, including bursts after
  // several small requests. Delay the producer independently of the burst.
  constexpr std::size_t sizes[] = {32, 64, 96, 128, 160, 192, 224, 256, 274, 300,
                                   384, 512, 548, 549, 550, 600, 640, 768, 800, 822};
  for (unsigned seed = 0; seed < 256; ++seed) {
    std::mt19937 rng(seed);
    StereoPcmQueue<8192> queue;
    std::array<std::int16_t, 1644> out{}, pcm{};
    auto read = [&](std::size_t n) { return queue.dequeue_for_playback(out.data(), n, 1, false, 2196); };
    expect(read(32).frames == 0, "initial starvation");
    std::size_t written = 0, delay = 0, batch = 0, copied = 0;
    for (std::size_t time = 0; time < 2 * 32768;) {
      const auto block = sizes[rng() % std::size(sizes)];
      while (written + delay <= time) {
        const auto next = ++batch * 280896 / 512;
        expect(queue.enqueue(pcm.data(), next - written) == next - written, "irregular refill fits");
        written = next;
        delay = rng() % 201;
      }
      const auto r = read(block);
      if (copied) expect(r.frames == block, "no subsequent gap after an unexpected larger burst");
      else expect(time + (r.frames ? r.prefix : block) <= 1098, "irregular refill deadline");
      copied += r.frames;
      expect(copied + queue.available_frames() == written, "irregular recovery preserves all samples");
      time += block;
    }
  }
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
  test_cold_producer();
  test_refill_after_empty_callback();
  test_mixed_refill();
  test_irregular_refill();
  test_dropout_edges();
  test_concurrent_stereo_order();
  test_callback_starvation();
  test_stereo_reserve();
  test_live_sync_upshift();
  test_steady_trim_crossfade();
  test_rate_change_bounds_old_pcm_once();
  std::cout << "Stereo PCM queue tests passed\n";
}
