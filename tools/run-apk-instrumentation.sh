#!/usr/bin/env bash
set -euo pipefail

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
adb shell am instrument -w -r "$runner" 2>&1 | tee "$results"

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
exit "$lifecycle_status"
