# Flowframe playback reproducer

This test reproduces the debug build's automatic startup when a smoke-test ROM is cached. A green result means the reproduction worked. The expected player experience is to wait for a game selection. When that behavior changes, invert the second startup assertion and launch playback explicitly before checking counters.

## Run

Use the locked core checkout as for a debug build. Build the separate `com.gba.emulator.shell.lab` variant. The lab manifest and observer are limited to this variant. The test generates a short pulse routine at runtime in its own cache. It does not import the player's library or saves.

```powershell
.\gradlew.bat :app:assembleLab
android-lab plan --project . --suite playback
android-lab run --project . --suite playback
```

For an owner-directed test on an unlocked, connected arm64 phone, use [Android Lab 0.2 or later](https://github.com/gthgomez/AndroidLab). The owner's initial request covers in-scope retries on the same verified phone. Check the plan against the reviewed build before using its single-use ID. Keep the test in the foreground. A preexisting lab install blocks this route.

```powershell
android-lab devices list
android-lab supervise --device ALIAS --project . --suite phone-playback
android-lab supervise --device ALIAS --project . --suite phone-playback --confirm PLAN_ID
android-lab report --last
```

## Interpret the run

1. A fresh install opens without a cached probe. After about three seconds the observer creates the synthetic input. The app should still be outside Play.
2. The suite relaunches the same APK without pressing Play. The debug startup path in `MainActivity` finds the cached input and takes the app to Play.
3. After at least 15 seconds, two fresh samples must show increasing guest frames, presentation posts and audio callbacks. Check cleanup separately.
4. Inspect `missing`, `trimmed`, `dropped`, `queued`, `discarded_ms` and `callback_max_ns`. The audio callback counts missed input, deliberate backlog trimming and producer overflow separately. These counters do not measure speaker output.

For the existing debug installation, a local operator can run `android-lab supervise --device ALIAS --observe-apk PATH --launch --seconds 20` with the matching original debug APK. As above, repeat the reviewed plan with `--confirm PLAN_ID`. A launch can trigger normal gameplay and save behavior. Compare the before and after samples. The observer checks if the smoke file exists and collects numeric log fields. A positive cache check alone cannot identify the game or prove which route ran. The normal app and synthetic test can have different speed, audio mode and workload.
