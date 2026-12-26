# Flowframe playback regression tests

The player waits for game selection even when the debug cache contains a smoke ROM. The debug button still works. Process-save automation requests `com.gba.emulator.shell.RUN_SMOKE` explicitly. Ordinary cold launches never request that action.

Build with the pinned core and [Android Lab 0.3](https://github.com/gthgomez/AndroidLab). The separate lab package generates a small pulse routine. Its private cache, playback capture permissions, command handler and recording code are separate from the regular installation. Use a complete APK build for the ABIs in the project. On constrained hosts add `-PserialNativeBuild=true` and `--max-workers=1`.

```powershell
.\gradlew.bat :app:assembleLab
android-lab plan --project . --suite playback
android-lab run --project . --suite playback
```

For a connected arm64 phone the owner's request covers the named test and retries on the same verified device. Review the package, file digest, actions and private phone tag, then repeat the exact command with the single-use plan ID. Keep the phone unlocked and the app in front.

```powershell
android-lab devices list
android-lab supervise --device ALIAS --project . --suite phone-matrix --live
android-lab supervise --device ALIAS --project . --suite phone-matrix --live --confirm PLAN_ID
android-lab report --last
```

| Suite | What to check |
|---|---|
| `playback`, `phone-playback` | Empty and cached launches remain outside Play. Start the synthetic ROM explicitly. Require advancing frames, posts and callbacks and a non-silent input and output. |
| `phone-matrix` | Same startup controls. Compare 1×, 2× and 4× in Sync and Steady Music, then verify pause, menu and resume. Inspect all seven windows. |
| `phone-mix` | Add `--allow-mix` in both commands. Accept Android's audio and projection prompts. The test starts in the library and requests shared playback for a two-second system mix comparison. No microphone data or screen video is read. |

Add `--interactive` to a supervised controls suite to continue with typed local input. Pass `--replay PATH_TO_REPLAY_JSON` on both plan and run for repeat testing. Use `android-lab compare BEFORE_SESSION AFTER_SESSION` to compare the same actions. Keep all local reports private.

## Reading the evidence

Each `trace-N/index.html` aligns screenshots, counters, actions and audio with the device monotonic clock. The lab variant silences the synthetic tone after measuring the callback. Only the explicitly approved mix recording sends a signal to Android, at one eighth amplitude for up to two seconds. The game viewport is deliberately blank in this audio fixture. The in-game overlay and pause dialog remain visible. `in` is guest PCM before queueing, `out` is the Oboe callback buffer before the lab monitor gain and `mix` is optional playback captured by Android for this app's UID and game usage. A shared mix test changes routing and latency. None of these measures the physical speaker.

Counter deltas use samples within each recording and exclude changes of stream or settings. Inspect missing frames, overflow drops, freezes, pauses, trim activity, input versus output levels and audio gaps separately. Steady Music discards surplus guest PCM to bound latency at high speed. It crossfades both stereo channels at a cut. Mean absolute callback boundary steps are useful for comparisons with the same synthetic signal and callback size. Natural waveform edges also contribute. A completed control script can still identify audio faults.

The existing debug app supports a separate numeric observer with the original installed APK. See Android Lab's supervised workflow. Existing game workloads, mode and speed can differ from this fixture.
