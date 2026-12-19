#!/usr/bin/env bash
set -euo pipefail

# Only manual GitHub-hosted replay jobs set this. Never change a personal display.
if [[ -n "${GBA_AVD_PROFILE:-}" && "$GBA_AVD_PROFILE" != standard ]]; then
    [[ "${GITHUB_ACTIONS:-}" == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
    case "$GBA_AVD_PROFILE" in
        tall)
            adb shell wm size 1080x2340
            adb shell wm density 420
            adb shell settings put system font_scale 1.3
            adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.gestural
            adb shell cmd overlay enable-exclusive --category com.android.internal.display.cutout.emulation.hole
            adb shell cmd overlay list | grep -F '[x] com.android.internal.systemui.navbar.gestural'
            adb shell cmd overlay list | grep -F '[x] com.android.internal.display.cutout.emulation.hole'
            ;;
        tablet)
            adb shell wm size 1200x1920
            adb shell wm density 240
            adb shell settings put system font_scale 1.5
            ;;
        *) exit 2 ;;
    esac
    adb shell wm size
    adb shell wm density
    adb shell settings get system font_scale
fi

qualification_dir="${RUNNER_TEMP:?RUNNER_TEMP is required}/android-qualification"
app_apk="$qualification_dir/app-debug.apk"
test_apk="$qualification_dir/app-debug-androidTest.apk"
results="$qualification_dir/instrumentation-results.txt"

if [[ "${1:-}" == "--upgrade" ]]; then
    adb install -r "$RUNNER_TEMP/seed.apk"
    python3 tools/check-emulator-process-save.py --upgrade "$app_apk" 2>&1 | tee "$qualification_dir/upgrade-results.txt"
else
    adb install -r "$app_apk"
fi
adb install -r -t "$test_apk"
for package in com.gba.emulator.shell.debug com.gba.emulator.shell.debug.test; do
    installed_path="$(adb shell pm path "$package" | tr -d '\r')"
    [[ "$installed_path" == package:/*/base.apk && "$installed_path" != *$'\n'* ]]
    expected="$app_apk"
    if [[ "$package" == *.test ]]; then expected="$test_apk"; fi
    adb pull "${installed_path#package:}" "$qualification_dir/installed.apk" >/dev/null
    cmp "$expected" "$qualification_dir/installed.apk"
    sha256sum "$expected"
done
lifecycle_status=0
if [[ "${1:-}" == "--lifecycle" || "${1:-}" == "--upgrade" ]]; then
    python3 tools/check-emulator-process-save.py 2>&1 | tee "$qualification_dir/process-save-results.txt" || lifecycle_status=$?
fi
instrumentation="$(adb shell pm list instrumentation)"
runner='com.gba.emulator.shell.debug.test/androidx.test.runner.AndroidJUnitRunner'
printf '%s\n' "$instrumentation" | grep -Fq "instrumentation:$runner (target=com.gba.emulator.shell.debug)"
# Exercise actual Oboe callbacks before the gameplay test opens an audio owner.
# Two invocations give the audio probe its own process and preserve the seven
# original assertions, including their exact per-method success checks.
audio_class=com.gba.emulator.shell.OboePlaybackTest
audio_results="$qualification_dir/oboe-results.txt"
audio_status=0
adb shell am instrument -w -r -e class "$audio_class" "$runner" 2>&1 | tr -d '\r' | tee "$audio_results" || audio_status=$?
grep -Fx 'OK (1 test)' "$audio_results" >/dev/null || audio_status=1
grep -Fx 'INSTRUMENTATION_STATUS: test=oboeStartsDrainsStopsAndReopens' "$audio_results" >/dev/null || audio_status=1
grep -F 'INSTRUMENTATION_STATUS: oboe=' "$audio_results" >/dev/null || audio_status=1
adb shell am instrument -w -r -e notClass "$audio_class" "$runner" 2>&1 | tee "$results"

python3 - "$results" <<'PY'
import re
import sys
from pathlib import Path

text = Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
if not re.search(r"(?m)^OK \(7 tests\)\s*$", text):
    raise SystemExit("instrumentation did not report exactly OK (7 tests)")

expected = {
    "syntheticReplayRepeatsAndRejectsDamage",
    "libraryRelinksByContentAndPreservesGamePreferences",
    "nativeIdentityAndFrameStepAreUsable",
    "rejectsWrongRomStateWithoutChangingLiveSession",
    "cartridgeSurvivesReloadSwitchAndNewNativeSession",
    "recoversCorruptPrimaryWithoutLosingEitherCopy",
    "rejectsInvalidDocumentAndPlaysSyntheticBitmapThroughSystemPicker",
}
passed = set()
active_test = None
for line in text.splitlines():
    match = re.match(r"INSTRUMENTATION_STATUS: test=(\S+)", line)
    if match:
        active_test = match.group(1)
        continue
    code = re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line)
    if code:
        if code.group(1) == "0" and active_test:
            passed.add(active_test)
        active_test = None

missing = expected - passed
if missing:
    raise SystemExit(f"instrumentation did not report per-test PASS status for: {sorted(missing)}")
if passed != expected:
    raise SystemExit(f"instrumentation reported unexpected passing tests: {sorted(passed - expected)}")
print(f"Verified {len(passed)} passing instrumentation tests: {', '.join(sorted(passed))}")
PY
if (( audio_status != 0 )); then
    echo 'Oboe playback verification failed' >&2
    exit "$audio_status"
fi
exit "$lifecycle_status"
