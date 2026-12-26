# Rewind verification

The Android app samples elapsed time with `System.nanoTime`. Rewind starts off
and requires engine support for the game's save states. Engines with
`RewindHistory` share the immutable cartridge for all supported sizes through
32 MiB. They check exact shared ownership, save protocol and the mutable machine
hash before loading. Older engines retain the 2 MiB cartridge limit and use
encoded snapshots. Each session retains up to 12 points and 8 MiB of payload. A capture
taking more than 20 ms, an oversized point or a failed capture clears history
and turns rewind off. The limit applies to retained snapshots. The native
encoder and temporary arrays can use additional memory during capture.

## Reproduce on Linux

Set `GRADLE_HOME` to the unpacked Gradle distribution used by this project
and `ANDROID_HOME` to the SDK with platform 36 installed. Run from the
Android repository root with a clean sibling engine checkout.

```sh
./gradlew :app:testDebugUnitTest --tests '*RewindHistoryTest' --tests '*StateArchiveTest'
tools/jni/run-linux.sh ../GBA_Emulator
tools/jni/run-rewind.sh build/jni-linux/libbridge.so
tools/jni/run-rewind.sh build/jni-linux/libbridge.so --live
```

The first JNI replay uses a simulated 1 ms capture clock to exercise every
branch under host contention. The optional `--live` replay enforces actual
elapsed time. Both print the engine identity and measured host capture
durations in nanoseconds. A slow live capture must stop the probe with a
nonzero exit and the app's warning. Neither mode measures phone performance.

The synthetic program mirrors active-low button inputs into SRAM. The probe
checks the 120-frame boundary, compares restored snapshots before another
frame runs, branches from an older point and verifies the original progress
remains recoverable after a pause. It also checks that a competing save
prevents stale restore without consuming a point, switching games clears
history, and 16 and 32 MiB synthetic Flash cartridges rewind and resume on
engines with shared history. Older engines check the 2 MiB limit instead. Only temporary test
files are used. The host library excludes Oboe and Android rendering.
