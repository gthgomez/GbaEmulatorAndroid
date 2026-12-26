# Phone diagnostics

Open **Diagnostics Center** from the library. No network or connected computer is required.

1. Tap **Run benchmark**. Use the same phone, power mode, temperature and background load for comparisons. Repeat once after the phone cools. If the build is already known to work, tap **Set as known good**. After an in-place update, run again before replacing that baseline.
2. **Check save integrity** separately if desired. It checks synthetic SRAM on disk, damages a scratch copy and verifies the original bytes remain readable. A fresh, isolated runtime also checks cartridge import/export and state restoration. It never repairs or certifies a player's save.
3. Tap **Start soak**. Play a permitted game at 1× with sound for an uninterrupted hour if possible. Check a diagonal plus A/B, release all controls and check the character stops. Try reconnecting a controller, changing audio routes and interrupting audio. Rotate the phone and compare standard and adaptive refresh. Check audio and responsiveness again after the phone warms up.
4. Save in the game and pause. Choose **Return to library**. In **Diagnostics Center**, tap each observation to mark it Pass or Issue. Leave unavailable equipment Untested. Select **Preview report**. Review the text, then tap **Share report** and choose a destination. Export before an update, as the soak is tied to the build.
5. To check update continuity, use disposable progress. Reopen after closing the app and verify the in-game save, then update in place, reopen, make a second save and verify again. Never uninstall to resolve a signature mismatch. Preserve an independent backup first.

## Reading the evidence

- The benchmark uses a deterministic ARM loop with a seeded backdrop and right-channel tone. It warms 12 frames, then measures 120 keypad, frame-step, RGB565 and PCM copies. Timings exclude fingerprint checks, pacing, screen presentation and speaker output. Lower throughput by over 10%, p95 growth above 25%, changed output, changed machine state or failed save checks warrant investigation. A machine hash can change with a core or schema revision while output remains the same. This probe cannot establish commercial-game compatibility.
- A selected baseline keeps both revisions, Android API level, architecture, build type, the exact timed nanoseconds, p95/p99, output and state fingerprints and a digest covering the fixture and settings. The report compares across revisions only when the workload, API, architecture and build type match. Older baselines without these fields are marked incomplete. Run a fresh benchmark on a trusted build before replacing one. Power mode, temperature and background load remain manual checks.
- Guest frames and successful Canvas posts are counted independently. Identical pictures can reuse the last posted buffer for up to 25 ms. Input transitions, display settings changes, new sessions and surface rebinds require a fresh post. Reuse has a separate counter and never increments the post or skip totals. Canvas post time is a proxy for delivery to the display. Keypad latency starts at a software transition and ends at a corresponding post. Audio queue metrics cannot certify what a listener heard.
- The optional soak accumulates active segments across pauses, tracking their count and longest duration. Checkpoints are requested every 15 active seconds and at pause. After process loss, reopen the same build to continue from the latest saved checkpoint. The last interval can be lost. The trace keeps at most 60 minute rows and stops automatically. Thermal level is Android's thermal status (0 normal, 3 severe, 6 shutdown). Refresh is the observed display mode. Heap estimates combine Java and native allocations.
- The preview includes app, engine and signing certificate identity, Android API level, previous process exit category when available, numeric telemetry and explicit observations. It excludes game names, paths, identifiers for users and devices, player files, images and raw logs. The benchmark result lasts for the current process. An explicitly selected baseline persists across compatible updates.

## Audio interruptions

At 1× with Sync, start a disposable game with sound. Pause and resume, switch between speaker and a headset, and trigger a short interruption. After a temporary interruption, sound should return once with no echo. A permanent focus loss or denied request requires an explicit pause and resume or mute and unmute. The game checks for a disconnected stream at each due wall slot. A failed reopen backs off for one second.

After fast-forward, listen for delayed sound. On a speed reduction, the consumer can trim old queued frames once to the same four-frame wall-time limit used by Steady Music, keeping enough for the current callback. **Trimmed** counts intentional backlog removal. **Dropped** counts incoming frames that did not fit. **Missing** counts callback frames filled with silence after starvation. These per-stream values reset on reopening. The session also totals underrun callbacks and overflow events across streams. The isolated installed Oboe test deliberately starves and overfills the queue using silent data. Its counters are independent of the phone soak.

## Reading the hour report

A continuous hour requires a single unpaused gameplay loop. Several visits totaling an hour show as cumulative, with the longest visit reported separately. After unexpected process death the last saved totals carry forward as a separate segment on the same build. Save the report before updating.

Compare average guest fps with Canvas posts per second. If gameplay stays near 59.73 fps but posts fall behind, check skipped submissions and post gaps over 50 ms. A minute row samples recent guest and post gaps separately, using up to 600 observations for each percentile. These are rolling windows, so they can miss a short stall between rows. Counters are cumulative across visits. A missing stream counts submitted audio frames with no active output. Intentional mute and fast-forward may submit no audio. Confirm audible behavior separately.

## Installed test evidence

Qualification checks a separate Oboe invocation, seven product methods, all four synthetic runs in A/B/B/A order (B enables periodic video readback), matching output and machine fingerprints, and a heap reading after 32 runtime lifecycles. Run `python3 tools/test-instrumentation-evidence.py` for host rejection controls. To recheck downloaded evidence use `python3 tools/verify_instrumentation.py oboe-results.txt instrumentation-results.txt`.

Use `--replay` only for historical Oboe-enabled test APKs that predate workload hashes and elapsed nanoseconds. For earlier seven-test APKs use the original workflow revision matching that pair. New builds and upgrade qualification require both invocations and the full timing fields.

## Counting guest cycles

The native frame result measures progress from a nominal video boundary. One instruction can cross that boundary. A second call can also resume the same frame after a limited step. Summing boundary progress double counts those clocks. The JNI bridge now subtracts the actual scheduler counts at entry and exit for each call. The existing array still has eleven fields.

In the seeded ARM replay, 180 completed frames end at 50,561,282 cycles. The old sum was 50,561,640. Both runs produced 98,755 stereo samples per channel and the same guest state. This corrects diagnostics and the source clock for intentional silence. It does not prove the absence of physical output underruns. The installed test compares a split call with an uninterrupted run. The Linux JNI probe also checks cumulative time on every frame.
