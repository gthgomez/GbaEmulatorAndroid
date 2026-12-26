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
    # Stream the installed bytes without adb sync compression. A failed or
    # truncated stream must still fail the complete byte comparison below.
    path="${installed_path#package:}"
    [[ "$path" =~ ^/data/app/[a-zA-Z0-9._~=/+-]+/base\.apk$ ]]
    adb exec-out cat "$path" > "$qualification_dir/installed.apk"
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
adb shell am instrument -w -r -e notClass "$audio_class" "$runner" 2>&1 | tee "$results"

options=()
if [[ "${1:-}" == "--lifecycle" ]]; then options+=(--replay); fi
python3 tools/verify_instrumentation.py "$audio_results" "$results" "${options[@]}"
if (( audio_status != 0 )); then
    echo 'Oboe playback verification failed' >&2
    exit "$audio_status"
fi
# Verify side-by-side installation and a fresh, separate application data
# directory using the exact bytes of the development preview on the hosted AVD.
preview="$RUNNER_TEMP/preview/Flowframe-Preview.apk"
if [[ -f "$preview" && "${1:-}" == --upgrade ]]; then
    [[ "${GITHUB_ACTIONS:-}" == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
    adb install "$preview"
    package=com.gba.emulator.shell.debug.preview
    path="$(adb shell pm path "$package" | tr -d '\r')"
    [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9._~=/+-]+/base\.apk$ ]]
    adb exec-out cat "${path#package:}" | cmp "$preview" -
    GBA_ISOLATED_PREVIEW=1 python3 tools/check-emulator-process-save.py 2>&1 | tee "$qualification_dir/preview-results.txt"
fi
exit "$lifecycle_status"
