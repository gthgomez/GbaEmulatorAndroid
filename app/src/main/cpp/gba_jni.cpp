#include "gba_engine_identity.h"
#include <android/log.h>
#include <jni.h>
#include <pthread.h>

#include "apu_audio_oboe.h"

#include "gba/core/android_core_bridge.hpp"
#include "gba/core/android_runtime.hpp"
#include "gba/core/apu.hpp"
#include "gba/core/save_state_codec.hpp"
#if __has_include("gba/core/rewind_history.hpp")
#include "gba/core/rewind_history.hpp"
#define GBA_SHARED_REWIND 1
#endif

#include "gba/core/memory_bus.hpp"

#include <algorithm>
#include <cstdint>
#include <exception>
#include <memory>
#include <new>
#include <string>
#include <utility>
#include <vector>

namespace {

constexpr jint kBridgeStatusInvalid = static_cast<jint>(gba::core::AndroidBridgeStatus::invalid_argument);
constexpr jint kStateWorkerFailed = 102;
constexpr auto kMaxRom = static_cast<jsize>(gba::core::MemoryBus::kGamePakRomWindowSize);
constexpr auto kMaxState = kMaxRom + 2 * 1024 * 1024;  // Same ceiling as SaveRepository.


// Legacy engine snapshots can use over 1 MiB of nested C++ stack space.
// Run the codec on a bounded native stack while the calling I/O operation
// retains ownership of the session. JNI objects stay on the calling thread.
template <typename Work>
bool run_state_codec(Work work) {
  struct Request {
    Work work;
    bool completed = false;
  };
  Request request{std::move(work)};
  const auto execute = [](void* raw) -> void* {
    auto& task = *static_cast<Request*>(raw);
    try {
      task.work();
      task.completed = true;
    } catch (const std::exception& failure) {
      __android_log_print(ANDROID_LOG_ERROR, "GbaSaveState", "%s", failure.what());
    } catch (...) {
      __android_log_write(ANDROID_LOG_ERROR, "GbaSaveState", "Unknown state codec error");
    }
    return nullptr;
  };

  pthread_attr_t attributes;
  if (pthread_attr_init(&attributes) != 0) {
    return false;
  }
  constexpr std::size_t kStateStackBytes = 4 * 1024 * 1024;
  pthread_t worker;
  int error = pthread_attr_setstacksize(&attributes, kStateStackBytes);
  if (error == 0) {
    error = pthread_create(&worker, &attributes, execute, &request);
  }
  pthread_attr_destroy(&attributes);
  if (error != 0) {
    __android_log_print(ANDROID_LOG_ERROR, "GbaSaveState", "Unable to start state worker: %d", error);
    return false;
  }
  // Only this caller joins the worker, which owns references until it exits.
  if (pthread_join(worker, nullptr) != 0) {
    std::terminate();
  }
  return request.completed;
}

jint bridge_status_to_java(gba::core::AndroidBridgeStatus status) {
  return static_cast<jint>(status);
}

jint runtime_status_to_java(gba::core::AndroidRuntimeStatus status) {
  return static_cast<jint>(status);
}

jint save_type_to_java(gba::core::GamePakSaveType type) {
  using gba::core::GamePakSaveType;
  switch (type) {
    case GamePakSaveType::none:
      return 0;
    case GamePakSaveType::sram32k:
      return 1;
    case GamePakSaveType::flash64k:
      return 2;
    case GamePakSaveType::flash128k:
      return 3;
    case GamePakSaveType::eeprom512:
      return 4;
    case GamePakSaveType::eeprom8k:
      return 5;
  }
  return 0;
}

struct RuntimeHandle {
  std::unique_ptr<gba::core::AndroidRuntime> runtime = std::make_unique<gba::core::AndroidRuntime>();
#ifdef GBA_SHARED_REWIND
  gba::core::RewindHistory history;
#endif
};

RuntimeHandle* as_handle(jlong handle) {
  return reinterpret_cast<RuntimeHandle*>(handle);
}

gba::core::AndroidRuntime* as_runtime(jlong handle) {
  return handle ? as_handle(handle)->runtime.get() : nullptr;
}

constexpr std::uint16_t to_rgb565(std::uint16_t gba_color) {
  const auto red = gba_color & 0x1FU;
  const auto green = (gba_color >> 5U) & 0x1FU;
  const auto blue = (gba_color >> 10U) & 0x1FU;
  const auto green6 = (green << 1U) | (green >> 4U);
  return static_cast<std::uint16_t>((red << 11U) | (green6 << 5U) | blue);
}

static_assert(to_rgb565(0x0000) == 0x0000);
static_assert(to_rgb565(0x001F) == 0xF800);
static_assert(to_rgb565(0x03E0) == 0x07E0);
static_assert(to_rgb565(0x7C00) == 0x001F);
static_assert(to_rgb565(0x7FFF) == 0xFFFF);
static_assert(to_rgb565(0x1234) == 0xA464);

}  // namespace

// --- GbaCoreBridge (android_core_bridge C API) ---

extern "C" JNIEXPORT jstring JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeEngineIdentity(JNIEnv* env, jobject) {
  return env->NewStringUTF(GBA_ENGINE_REVISION " " GBA_ENGINE_QUALIFICATION
                          " lock=" GBA_ENGINE_LOCKED_REVISION);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeCreate(JNIEnv*, jclass) {
  return reinterpret_cast<jlong>(gba::core::gba_android_core_create());
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  gba::core::gba_android_core_destroy(reinterpret_cast<void*>(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeReset(JNIEnv*, jclass, jlong handle) {
  return bridge_status_to_java(
      gba::core::gba_android_core_reset(reinterpret_cast<void*>(handle)));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeLoadRom(JNIEnv* env, jclass, jlong handle,
                                                        jbyteArray rom_bytes) {
  if (rom_bytes == nullptr) {
    return kBridgeStatusInvalid;
  }
  const jsize size = env->GetArrayLength(rom_bytes);
  if (size <= 0) {
    return kBridgeStatusInvalid;
  }
  if (size > kMaxRom) {
    return bridge_status_to_java(gba::core::AndroidBridgeStatus::rom_rejected);
  }
  jbyte* elements = env->GetByteArrayElements(rom_bytes, nullptr);
  if (elements == nullptr) {
    return kBridgeStatusInvalid;
  }
  const auto* bytes = reinterpret_cast<const std::uint8_t*>(elements);
  const gba::core::AndroidBridgeStatus status =
      gba::core::gba_android_core_load_rom(reinterpret_cast<void*>(handle), bytes,
                                           static_cast<std::size_t>(size));
  env->ReleaseByteArrayElements(rom_bytes, elements, JNI_ABORT);
  return bridge_status_to_java(status);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeRun(JNIEnv* env, jclass, jlong handle,
                                                    jint max_steps) {
  jlongArray result = env->NewLongArray(4);
  if (result == nullptr) {
    return nullptr;
  }
  jlong values[4] = {kBridgeStatusInvalid, 0, 0, 0};
  gba::core::AndroidBridgeRunResult run{};
  const gba::core::AndroidBridgeStatus status = gba::core::gba_android_core_run(
      reinterpret_cast<void*>(handle), static_cast<std::uint32_t>(max_steps), &run);
  values[0] = bridge_status_to_java(status);
  values[1] = static_cast<jlong>(run.executed_steps);
  values[2] = static_cast<jlong>(run.final_pc);
  values[3] = static_cast<jlong>(run.state_hash);
  env->SetLongArrayRegion(result, 0, 4, values);
  return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_gba_emulator_shell_GbaCoreBridge_nativeStateHash(JNIEnv*, jclass, jlong handle) {
  std::uint64_t hash = 0;
  if (gba::core::gba_android_core_state_hash(reinterpret_cast<void*>(handle),
                                             &hash) !=
      gba::core::AndroidBridgeStatus::ok) {
    return static_cast<jlong>(0);
  }
  return static_cast<jlong>(hash);
}

// --- GbaRuntimeBridge (AndroidRuntime) ---

extern "C" JNIEXPORT jlong JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeCreate(JNIEnv*, jclass) {
  try {
    return reinterpret_cast<jlong>(new RuntimeHandle());
  } catch (const std::bad_alloc&) {
    return 0;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  delete as_handle(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSupportsSharedRewind(JNIEnv*, jclass) {
#ifdef GBA_SHARED_REWIND
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeClearRewind(JNIEnv*, jclass, jlong handle) {
#ifdef GBA_SHARED_REWIND
  if (handle) as_handle(handle)->history.clear();
#else
  (void)handle;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeCaptureRewind(JNIEnv*, jclass, jlong handle) {
#ifdef GBA_SHARED_REWIND
  auto* owner = as_handle(handle);
  try {
    if (owner && owner->history.capture(owner->runtime->session())) {
      return static_cast<jint>(owner->history.count());
    }
  } catch (const std::exception&) {
    // Optional history allocation failed. The live machine is unchanged.
  }
#else
  (void)handle;
#endif
  return 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeRestoreRewind(JNIEnv*, jclass, jlong handle,
                                                               jint steps) {
#ifdef GBA_SHARED_REWIND
  auto* owner = as_handle(handle);
  try {
    if (!owner || steps <= 0 || static_cast<std::size_t>(steps) > owner->history.count()) {
      return JNI_FALSE;
    }
    // Restoring vectors can allocate. Only publish the replacement runtime
    // after validation and all copies succeed. Keep the shared ROM identity.
    auto candidate = std::make_unique<gba::core::AndroidRuntime>();
    auto state = std::make_unique<gba::core::CoreSessionState>();
    owner->runtime->session().save_state_into(*state);
    candidate->session().load_state(*state);
    if (!owner->history.restore(candidate->session(), steps)) return JNI_FALSE;
    owner->runtime.swap(candidate);
    return JNI_TRUE;
  } catch (const std::exception&) {
    return JNI_FALSE;
  }
#else
  (void)handle;
  (void)steps;
  return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeReset(JNIEnv*, jclass, jlong handle) {
  if (handle == 0) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  return runtime_status_to_java(as_runtime(handle)->reset());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSupportsRtcSeed(JNIEnv*, jclass) {
#ifdef GBA_ANDROID_RUNTIME_HAS_RTC_SEED
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSupportsNarrowEeprom(JNIEnv*, jclass) {
#ifdef GBA_ANDROID_RUNTIME_HAS_NARROW_EEPROM
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

static jint load_runtime_rom(JNIEnv* env, jlong handle, jbyteArray rom_bytes,
                             jbyteArray calendar_bytes) try {
  if (handle == 0 || rom_bytes == nullptr) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  const jsize size = env->GetArrayLength(rom_bytes);
  if (size <= 0) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  // Validate before JNI can pin or copy an arbitrarily large Java array.
  if (size > kMaxRom) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::rom_rejected);
  }
  std::vector<std::uint8_t> rom(static_cast<std::size_t>(size));
  env->GetByteArrayRegion(rom_bytes, 0, size, reinterpret_cast<jbyte*>(rom.data()));
  if (env->ExceptionCheck()) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
#ifdef GBA_ANDROID_RUNTIME_HAS_RTC_SEED
  if (calendar_bytes != nullptr) {
    gba::core::CartridgeRtc::Calendar clock{};
    if (env->GetArrayLength(calendar_bytes) != static_cast<jsize>(clock.size())) {
      return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
    }
    env->GetByteArrayRegion(calendar_bytes, 0, static_cast<jsize>(clock.size()),
                            reinterpret_cast<jbyte*>(clock.data()));
    if (env->ExceptionCheck()) {
      return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
    }
    return runtime_status_to_java(as_runtime(handle)->load_rom_at(rom, clock));
  }
#else
  // Legacy core pins have no host clock API. Preserve their ordinary boot.
  (void)calendar_bytes;
#endif
  return runtime_status_to_java(as_runtime(handle)->load_rom(rom));
} catch (const std::bad_alloc&) {
  // Includes the engine's owned copy and cartridge save storage.
  return runtime_status_to_java(gba::core::AndroidRuntimeStatus::rom_rejected);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeLoadRom(JNIEnv* env, jclass, jlong handle,
                                                          jbyteArray rom_bytes) {
  return load_runtime_rom(env, handle, rom_bytes, nullptr);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeLoadRomAt(JNIEnv* env, jclass, jlong handle,
                                                            jbyteArray rom_bytes,
                                                            jbyteArray calendar_bytes) {
  return load_runtime_rom(env, handle, rom_bytes, calendar_bytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSetButtonMask(JNIEnv*, jclass, jlong handle,
                                                               jint pressed_mask) {
  if (handle == 0) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  return runtime_status_to_java(
      as_runtime(handle)->set_button_mask(static_cast<std::uint16_t>(pressed_mask)));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSeedDemoEnvironment(JNIEnv*, jclass,
                                                                       jlong handle) {
  if (handle == 0) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  gba::core::AndroidRuntime* runtime = as_runtime(handle);
  if (!runtime->session().memory().write16(0x05000000, 0x1234)) {
    return runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument);
  }
  runtime->session().apu().write_soundcnt_x(0x0080);
  // Route the demo square wave to the right output. Both mixers reset muted.
  runtime->session().apu().write_soundcnt_l(0x0177);
  runtime->session().apu().configure_square_channel(0, 2, 8, 4);
  [[maybe_unused]] const auto audio_seed = runtime->session().apu().tick(
      gba::core::Apu::kCpuCyclesPerAudioSample * 3U);
  return runtime_status_to_java(gba::core::AndroidRuntimeStatus::ok);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeStepFrame(JNIEnv* env, jclass, jlong handle,
                                                             jint max_steps) {
  constexpr jsize kFields = 11;
  jlongArray result = env->NewLongArray(kFields);
  if (result == nullptr) {
    return nullptr;
  }
  jlong values[kFields] = {
      runtime_status_to_java(gba::core::AndroidRuntimeStatus::invalid_argument)};
  if (handle != 0 && max_steps > 0) {
    // The core reports distance from a nominal frame boundary. JNI callers
    // accumulate elapsed time, so exclude cycles already reported by an
    // earlier instruction crossing that boundary or a partial frame call.
    auto* runtime = as_runtime(handle);
    const auto before = runtime->session().scheduler().scheduler_cycles();
    const gba::core::AndroidRuntimeFrameResult frame =
        runtime->step_frame(static_cast<std::uint32_t>(max_steps));
    values[0] = runtime_status_to_java(frame.status);
    values[1] = static_cast<jlong>(frame.run.executed_steps);
    values[2] = static_cast<jlong>(frame.rendered_scanlines);
    values[3] = static_cast<jlong>(frame.audio_samples);
    values[4] = static_cast<jlong>(frame.audio_underruns);
    values[5] = static_cast<jlong>(frame.state_hash);
    values[6] = static_cast<jlong>(frame.run.stop_reason);
    values[7] = static_cast<jlong>(frame.run.unsupported_steps);
    values[8] = static_cast<jlong>(frame.run.final_pc);
    values[9] = static_cast<jlong>(runtime->session().scheduler().scheduler_cycles() - before);
    values[10] = frame.frame_complete ? 1 : 0;
  }
  env->SetLongArrayRegion(result, 0, kFields, values);
  return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativePixel(JNIEnv*, jclass, jlong handle, jint x,
                                                         jint y) {
  if (handle == 0) {
    return -1;
  }
  return static_cast<jint>(as_runtime(handle)->pixel(static_cast<std::uint16_t>(x),
                                                   static_cast<std::uint16_t>(y)));
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeGetVideoDiagnostics(JNIEnv* env, jclass,
                                                                       jlong handle) {
  jlongArray result = env->NewLongArray(8);
  if (result == nullptr) {
    return nullptr;
  }
  jlong values[8] = {0, 0, 0, 0, 0, 0, 0, 0};
  if (handle != 0) {
    const gba::core::AndroidRuntimeVideoDiagnostics diagnostics =
        as_runtime(handle)->video_diagnostics();
    values[0] = static_cast<jlong>(diagnostics.dispcnt);
    values[1] = diagnostics.forced_blank ? 1LL : 0LL;
    values[2] = static_cast<jlong>(diagnostics.bg_enabled_mask);
    values[3] = static_cast<jlong>(diagnostics.non_zero_pixel_count);
    values[4] = to_rgb565(diagnostics.sample_rgb565);
    values[5] = static_cast<jlong>(diagnostics.unique_color_count);
    values[6] = static_cast<jlong>(diagnostics.dominant_color_ratio * 1000000.0F);
    values[7] = static_cast<jlong>(diagnostics.framebuffer_crc32);
  }
  env->SetLongArrayRegion(result, 0, 8, values);
  return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeCopyFramebuffer(JNIEnv* env, jclass,
                                                                   jlong handle,
                                                                   jshortArray out_pixels) {
  if (handle == 0 || out_pixels == nullptr) {
    return;
  }
  const gba::core::PpuRenderer::Framebuffer& framebuffer = as_runtime(handle)->framebuffer();
  const jsize expected =
      static_cast<jsize>(gba::core::PpuRenderer::kFramebufferPixels);
  if (env->GetArrayLength(out_pixels) != expected) {
    return;
  }
  jshort* pixels = env->GetShortArrayElements(out_pixels, nullptr);
  if (pixels == nullptr) {
    return;
  }
  for (jsize i = 0; i < expected; ++i) {
    pixels[i] = static_cast<jshort>(to_rgb565(framebuffer[static_cast<std::size_t>(i)]));
  }
  env->ReleaseShortArrayElements(out_pixels, pixels, 0);
}

// --- Audio (Agent 3): drain last APU batch + Oboe playback ---

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeDrainAudioBatch(JNIEnv* env, jclass,
                                                                   jlong handle,
                                                                   jshortArray out_audio) {
  if (handle == 0 || out_audio == nullptr) {
    return 0;
  }
  const std::vector<gba::core::ApuMixedSample>& batch =
      as_runtime(handle)->last_audio_batch();
  const jsize frame_count = static_cast<jsize>(batch.size());
  const jsize array_length = frame_count * 2;
  if (array_length == 0) {
    return 0;
  }
  if (env->GetArrayLength(out_audio) < array_length) {
    return -1;
  }
  jshort* elements = env->GetShortArrayElements(out_audio, nullptr);
  if (elements == nullptr) {
    return 0;
  }
  for (jsize i = 0; i < frame_count; ++i) {
    const gba::core::ApuMixedSample& sample = batch[static_cast<std::size_t>(i)];
    elements[i * 2] = static_cast<jshort>(sample.left);
    elements[i * 2 + 1] = static_cast<jshort>(sample.right);
  }
  env->ReleaseShortArrayElements(out_audio, elements, 0);
  return array_length;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeStart(JNIEnv*, jobject, jlong owner,
                                                      jboolean steady, jfloat rate) {
  return GbaApuAudioOutput::instance().start(owner, steady == JNI_TRUE, rate)
             ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeStreamFailed(JNIEnv*, jobject, jlong owner) {
  return GbaApuAudioOutput::instance().stream_failed(owner) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeStop(JNIEnv*, jobject, jlong owner) {
  GbaApuAudioOutput::instance().stop(owner);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeEnqueueBatch(JNIEnv* env, jobject, jlong owner,
                                                            jshortArray pcm_interleaved,
                                                            jint size) {
  if (pcm_interleaved == nullptr || size <= 0) {
    return JNI_FALSE;
  }
  const jsize length = std::min<jsize>(env->GetArrayLength(pcm_interleaved), size);
  if (length <= 0 || (length % 2) != 0) {
    return JNI_FALSE;
  }
  jshort* elements = env->GetShortArrayElements(pcm_interleaved, nullptr);
  if (elements == nullptr) {
    return JNI_FALSE;
  }
  const std::size_t frame_count = static_cast<std::size_t>(length / 2);
  const bool queued = GbaApuAudioOutput::instance().enqueue_interleaved_pcm16(
      owner, reinterpret_cast<const std::int16_t*>(elements), frame_count);
  env->ReleaseShortArrayElements(pcm_interleaved, elements, JNI_ABORT);
  return queued ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeAvailableFrames(JNIEnv*, jobject, jlong owner) {
  return static_cast<jint>(GbaApuAudioOutput::instance().metrics(owner).queued_frames);
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeSetSteadyMusicEnabled(JNIEnv*, jobject,
                                                                      jlong owner,
                                                                      jboolean enabled) {
  GbaApuAudioOutput::instance().set_steady_music_enabled(owner, enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeSetPlaybackRateMultiplier(JNIEnv*, jobject,
                                                                          jlong owner,
                                                                          jfloat multiplier) {
  GbaApuAudioOutput::instance().set_playback_rate_multiplier(owner, multiplier);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativePlaybackUnderruns(JNIEnv*, jobject, jlong owner) {
  return static_cast<jint>(GbaApuAudioOutput::instance().metrics(owner).underrun_callbacks);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_gba_emulator_shell_ApuAudioEngine_nativeMetrics(JNIEnv* env, jobject, jlong owner) {
  constexpr jsize kFields = 12;
  jlongArray result = env->NewLongArray(kFields);
  if (result == nullptr) {
    return nullptr;
  }
  const auto stats = GbaApuAudioOutput::instance().metrics(owner);
  const jlong values[kFields] = {
      static_cast<jlong>(stats.stream), static_cast<jlong>(stats.queued_frames),
      static_cast<jlong>(stats.underrun_callbacks), static_cast<jlong>(stats.underrun_frames),
      static_cast<jlong>(stats.overflow_events), static_cast<jlong>(stats.dropped_frames),
      static_cast<jlong>(stats.trim_events), static_cast<jlong>(stats.trimmed_frames),
      static_cast<jlong>(stats.callback_count), static_cast<jlong>(stats.max_callback_ns),
      static_cast<jlong>(stats.buffer_frames), static_cast<jlong>(stats.stretch_frames)};
  env->SetLongArrayRegion(result, 0, kFields, values);
  return result;
}

// --- GbaRuntimeBridge persistence (cartridge save + save states) ---

namespace {

constexpr jint kPersistenceOk = 0;
constexpr jint kPersistenceInvalid = 1;
constexpr jint kPersistenceNoSave = 2;
constexpr jint kPersistenceImportRejected = 3;

jbyteArray vector_to_jbyte_array(JNIEnv* env, const std::vector<std::uint8_t>& bytes) {
  if (bytes.empty()) {
    return env->NewByteArray(0);
  }
  jbyteArray array = env->NewByteArray(static_cast<jsize>(bytes.size()));
  if (array == nullptr) {
    return nullptr;
  }
  env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()),
                          reinterpret_cast<const jbyte*>(bytes.data()));
  return array;
}

bool jbyte_array_to_vector(JNIEnv* env, jbyteArray array, std::vector<std::uint8_t>& out) {
  if (array == nullptr) {
    return false;
  }
  const jsize size = env->GetArrayLength(array);
  if (size < 0) {
    return false;
  }
  try {
    out.resize(static_cast<std::size_t>(size));
  } catch (const std::bad_alloc&) {
    return false;
  }
  if (size > 0) {
    env->GetByteArrayRegion(array, 0, size, reinterpret_cast<jbyte*>(out.data()));
  }
  return !env->ExceptionCheck();
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeExportSave(JNIEnv* env, jclass,
                                                              jlong handle) {
  if (handle == 0) {
    return nullptr;
  }
  const gba::core::MemoryBus& memory = as_runtime(handle)->session().memory();
  if (!memory.has_game_pak_save()) {
    return env->NewByteArray(0);
  }
  try {
    return vector_to_jbyte_array(env, memory.export_game_pak_save());
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeImportSave(JNIEnv* env, jclass, jlong handle,
                                                              jbyteArray save_bytes) {
  if (handle == 0 || save_bytes == nullptr) {
    return kPersistenceInvalid;
  }
  gba::core::MemoryBus& memory = as_runtime(handle)->session().memory();
  if (!memory.has_game_pak_save()) {
    return kPersistenceNoSave;
  }
  if (static_cast<std::size_t>(env->GetArrayLength(save_bytes)) != memory.game_pak_save_size()) {
    return kPersistenceImportRejected;
  }
  std::vector<std::uint8_t> bytes;
  if (!jbyte_array_to_vector(env, save_bytes, bytes)) {
    return kPersistenceInvalid;
  }
  const gba::core::GamePakSaveType type = memory.game_pak_save_type();
  if (type == gba::core::GamePakSaveType::none) {
    return kPersistenceNoSave;
  }
  return memory.import_game_pak_save(type, bytes) ? kPersistenceOk
                                                   : kPersistenceImportRejected;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSaveState(JNIEnv* env, jclass, jlong handle) {
  if (handle == 0) {
    return nullptr;
  }
  std::vector<std::uint8_t> bytes;
  if (!run_state_codec([&] {
        bytes = gba::core::SaveStateCodec::encode(as_runtime(handle)->session());
      })) {
    return nullptr;
  }
  return vector_to_jbyte_array(env, bytes);
}

namespace {

jint restore_checked_state(gba::core::CoreSession& live, const std::vector<std::uint8_t>& bytes) {
  const auto scratch = std::make_unique<gba::core::CoreSession>();
  const auto decoded = gba::core::SaveStateCodec::decode_into(*scratch, bytes);
  if (decoded.status != gba::core::SaveStateDecodeStatus::ok) {
    return static_cast<jint>(decoded.status);
  }
  // The native state contains the original ROM and save protocol. Validate
  // both before changing the active session, including for older state files.
#ifdef GBA_ANDROID_RUNTIME_HAS_ROM_COMPARISON
  const bool matches = live.memory().same_game_pak_rom(scratch->memory());
#else
  const bool matches = live.memory().has_game_pak_rom() &&
      scratch->memory().export_game_pak_rom() == live.memory().export_game_pak_rom();
#endif
  if (!matches) return 100;
  if (scratch->memory().game_pak_save_type() != live.memory().game_pak_save_type()) {
    return 101;
  }
  live.load_state(scratch->save_state());
  return static_cast<jint>(decoded.status);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeLoadState(JNIEnv* env, jclass, jlong handle,
                                                             jbyteArray state_bytes) {
  if (handle == 0 || state_bytes == nullptr) {
    return static_cast<jint>(gba::core::SaveStateDecodeStatus::too_small);
  }
  if (env->GetArrayLength(state_bytes) > kMaxState) {
    return static_cast<jint>(gba::core::SaveStateDecodeStatus::corrupt_payload);
  }
  std::vector<std::uint8_t> bytes;
  if (!jbyte_array_to_vector(env, state_bytes, bytes)) {
    return static_cast<jint>(gba::core::SaveStateDecodeStatus::corrupt_payload);
  }
  jint result = kStateWorkerFailed;
  if (!run_state_codec([&] { result = restore_checked_state(as_runtime(handle)->session(), bytes); })) {
    return kStateWorkerFailed;
  }
  return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeSessionStateHash(JNIEnv*, jclass,
                                                                    jlong handle) {
  if (handle == 0) {
    return 0;
  }
  return static_cast<jlong>(as_runtime(handle)->session().state_hash());
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_gba_emulator_shell_GbaRuntimeBridge_nativeGetCartridgeMetadata(JNIEnv* env, jclass,
                                                                        jlong handle) {
  if (handle == 0) {
    return nullptr;
  }
  const gba::core::MemoryBus& memory = as_runtime(handle)->session().memory();
  const std::optional<gba::core::CartridgeHeader> header = memory.game_pak_header();
  // Use the configured protocol. Never rescan the cartridge on every flush
  // or advertise a tag for which storage was not allocated.
  const jint save_code = memory.has_game_pak_save()
                             ? save_type_to_java(memory.game_pak_save_type()) : -1;

  jclass string_class = env->FindClass("java/lang/String");
  if (string_class == nullptr) {
    return nullptr;
  }
  jobjectArray result = env->NewObjectArray(6, string_class, nullptr);
  if (result == nullptr) {
    return nullptr;
  }

  std::string title = "Unknown";
  std::string game_code = "----";
  std::string maker_code = "--";
  if (header.has_value()) {
    auto trim_field = [](const auto& field, std::size_t length) {
      std::string text;
      for (std::size_t index = 0; index < length; ++index) {
        const char ch = static_cast<char>(field.at(index));
        if (ch == '\0') {
          break;
        }
        // Header fields are fixed-width ASCII, not modified UTF-8.
        text.push_back(ch >= ' ' && ch <= '~' ? ch : '?');
      }
      while (!text.empty() && text.back() == ' ') {
        text.pop_back();
      }
      return text;
    };
    title = trim_field(header->title, header->title.size());
    if (title.empty()) {
      title = "Unknown";
    }
    game_code = trim_field(header->game_code, header->game_code.size());
    maker_code = trim_field(header->maker_code, header->maker_code.size());
  }

  const bool header_valid = memory.cartridge_header_is_valid();
  const bool complement_valid = memory.cartridge_header_complement_valid();

  const std::string code = std::to_string(save_code);
  const char* values[] = {title.c_str(), game_code.c_str(), maker_code.c_str(), code.c_str(),
                          header_valid ? "1" : "0", complement_valid ? "1" : "0"};
  for (jsize index = 0; index < 6; ++index) {
    jstring field = env->NewStringUTF(values[index]);
    if (!field) return nullptr;
    env->SetObjectArrayElement(result, index, field);
    env->DeleteLocalRef(field);
    if (env->ExceptionCheck()) return nullptr;
  }
  return result;
}
