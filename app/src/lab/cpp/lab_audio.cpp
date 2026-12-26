#include "lab_audio.h"
#include <jni.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <new>
#include <thread>

namespace lab_audio {
namespace {
using U64 = std::uint64_t;
U64 now() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
      std::chrono::steady_clock::now().time_since_epoch()).count();
}

// Stereo I16 at the engine rate. Bound each capture to ten seconds, plus
// capacity for 4x production on the input side. Allocate and touch off RT.
struct Lane {
  std::unique_ptr<std::int16_t[]> samples;
  std::size_t capacity = 0, count = 0;
  U64 first = 0, last = 0, calls = 0, burst = 0;
  std::atomic<unsigned> lost{0};
  std::atomic_flag busy = ATOMIC_FLAG_INIT;
};
struct Window {
  Lane lanes[2];
  U64 start = 0;
};
static_assert(std::atomic<Window*>::is_always_lock_free && std::atomic<unsigned>::is_always_lock_free);
std::atomic<Window*> live{nullptr};
std::atomic<unsigned> writers{0};
}

// The synthetic fixture is silent on the device unless the operator requests
// an Android mix measurement. Bound that exception even if the host disappears.
static std::atomic<U64> monitor_until{0};
void monitor(std::int16_t* output, std::size_t frames) noexcept {
  const auto deadline = monitor_until.load();
  if (deadline == 0 || now() >= deadline) {
    std::memset(output, 0, frames * 4);
  } else {
    for (std::size_t i = 0; i < frames * 2; ++i) output[i] /= 8;
  }
}

static std::atomic<bool> mix{false};
bool shared_mix() { return mix.load(); }
extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_LabAudio_setSharedMix(JNIEnv*, jobject, jboolean on) {
  mix.store(on == JNI_TRUE);
}

static std::atomic<int> output_device{0};
void set_device(int id) { output_device.store(id); }
extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_LabAudio_outputDevice(JNIEnv*, jobject) { return output_device.load(); }

// Readers announce before accessing the pointer. The consumer detaches the
// window and waits for readers off the callback thread before exporting it.
void copy(unsigned lane, const std::int16_t* samples, std::size_t frames) noexcept {
  if (!live.load()) return;
  writers.fetch_add(1);
  if (auto* w = live.load()) {
    auto& dst = w->lanes[lane];
    if (!dst.busy.test_and_set()) {
      const auto time = now();
      if (dst.calls++ == 0) dst.first = time;
      dst.last = time;
      dst.burst = std::max<U64>(dst.burst, frames);
      const auto take = std::min(dst.capacity - dst.count, frames);
      std::memcpy(dst.samples.get() + 2 * dst.count, samples, take * 4);
      dst.count += take;
      dst.lost.fetch_add(frames - take);
      dst.busy.clear();
    } else {
      dst.lost.fetch_add(frames);
    }
  }
  writers.fetch_sub(1);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_LabAudio_begin(JNIEnv*, jobject, jint ms, jboolean audible) {
  if (ms < 100 || ms > 10000) return JNI_FALSE;
  std::unique_ptr<Window> w(new (std::nothrow) Window);
  if (!w) return JNI_FALSE;
  for (unsigned i = 0; i < 2; ++i) {
    auto& dst = w->lanes[i];
    dst.capacity = (ms + 500) * 32768ULL / 1000 * (i ? 1 : 4);
    dst.samples.reset(new (std::nothrow) std::int16_t[2 * dst.capacity]());
    if (!dst.samples) return JNI_FALSE;
  }
  w->start = now();
  Window* empty = nullptr;
  if (!live.compare_exchange_strong(empty, w.get())) return JNI_FALSE;
  if (audible) monitor_until.store(w->start + std::min(ms, 2000) * 1000000ULL);
  w.release();
  return JNI_TRUE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_gba_emulator_shell_LabAudio_end(JNIEnv* env, jobject) {
  monitor_until.store(0);
  std::unique_ptr<Window> w(live.exchange(nullptr));
  if (!w) return nullptr;
  while (writers.load() != 0) std::this_thread::yield();
  const auto stop = now();
  auto clazz = env->FindClass("[B");
  if (!clazz) return nullptr;
  auto result = env->NewObjectArray(2, clazz, nullptr);
  if (!result) return nullptr;
  for (int i = 0; i < 2; ++i) {
    const auto& lane = w->lanes[i];
    const U64 header[] = {w->start, stop, lane.first, lane.last, lane.calls, lane.burst, lane.lost.load()};
    auto data = env->NewByteArray(sizeof(header) + lane.count * 4);
    if (!data) return nullptr;
    env->SetByteArrayRegion(data, 0, sizeof(header), reinterpret_cast<const jbyte*>(header));
    env->SetByteArrayRegion(data, sizeof(header), lane.count * 4,
                            reinterpret_cast<const jbyte*>(lane.samples.get()));
    env->SetObjectArrayElement(result, i, data);
    if (env->ExceptionCheck()) return nullptr;
  }
  return result;
}
}  // namespace lab_audio
