// Development engine only. Each Halt step must yield at the next presentation boundary.
#include "gba/core/core_session.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <iostream>
#include <memory>
#include <stdexcept>

namespace {
std::uint64_t profile(bool armed) {
  using namespace gba::core;
  auto session = std::make_unique<CoreSession>();
  session->configure_for_game_boot();
  session->interrupts().write_interrupt_enable(0);
  session->apu().write_soundcnt_x(0x0080);
  session->apu().write_soundcnt_h(0x0304);
  for (unsigned i = 0; i < 65536; ++i) {
    if (!session->memory().write32(0x02000000 + i * 4, i * 0x01010101U)) {
      throw std::runtime_error("Unable to seed PCM");
    }
  }
  session->dma().write_source(1, 0x02000000);
  session->dma().write_destination(1, 0x040000A0);
  session->dma().write_control(1, armed ? 0xB640 : 0x3640);
  session->timers().write_reload(0, 0xFE00);
  session->timers().write_control(0, 0x0080);
  session->scheduler().halt_until_interrupt();
  std::array<std::int64_t, 180> times{};
  std::uint64_t pcm = 0, events = 0, samples = 0;
  for (auto& ns : times) {
    auto begin = std::chrono::steady_clock::now();
    const auto frame = session->step();
    ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - begin).count();
    if (!frame.step || !session->scheduler().halted()) throw std::runtime_error("unexpected wake");
    events += frame.step->devices.apu_timer_events;
    while (const auto sample = session->apu().pop_audio_sample()) {
      pcm = pcm * 31 + sample->left;
      pcm = pcm * 31 + sample->right;
      ++samples;
    }
  }
  std::sort(times.begin(), times.end());
  const auto cycles = session->scheduler().scheduler_cycles();
  const auto source = session->dma().save_state().channels[1].current_source;
  if (cycles / PpuTiming::kCyclesPerFrame != times.size() || events == 0 ||
      (armed && (source <= 0x02000000 || pcm == 0)) || (!armed && pcm != 0)) {
    throw std::runtime_error("HALT probe missed timer, frame or FIFO data");
  }
  const auto hash = session->state_hash();
  std::cout << "fifo=" << armed << " frames=" << times.size() << " cycles=" << cycles
            << " events=" << events << " samples=" << samples << " pcm=" << pcm
            << " state=" << hash << " p50/p95/p99 ns=" << times[89] << "/" << times[170]
            << "/" << times[178] << "\n";
  return hash ^ pcm ^ cycles ^ events;
}
}  // namespace

int main() {
  for (bool armed : {false, true}) {
    const auto first = profile(armed);
    if (first != profile(armed)) throw std::runtime_error("HALT replay diverged");
  }
}
