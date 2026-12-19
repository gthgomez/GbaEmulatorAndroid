#!/usr/bin/env bash
# Host-only branch and save checks against the actual Kotlin session and JNI.
# Build the Linux JNI library with tools/jni/run-linux.sh first.
# Usage: tools/jni/run-rewind.sh [path/to/libbridge.so [--live]]
set -euo pipefail
cd "$(dirname "$0")/../.."
bridge="$(realpath "${1:-build/jni-linux/libbridge.so}")"
lib="${GRADLE_HOME:?Set GRADLE_HOME to the unpacked Gradle distribution}/lib"
android="${ANDROID_HOME:?Set ANDROID_HOME to the SDK}/platforms/android-36/android.jar"
stdlib=("$lib"/kotlin-stdlib-*.jar)
[[ -s "$bridge" && -s "$android" && -s "${stdlib[0]}" ]] || {
  echo "Missing JNI library, Android API 36 or Gradle Kotlin runtime" >&2
  exit 1
}
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
ln -s "$bridge" "$work/libgbaemulator.so"
source_dir=app/src/main/java/com/gba/emulator/shell
cp="${stdlib[0]}:$android"
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
    -cp "$cp" -d "$work/probe.jar" tools/jni/RewindProbe.kt \
    "$source_dir"/{StateArchive,SaveRepository,SaveRecoveryCatalog,SaveDocumentTransfer}.kt \
    "$source_dir"/{CartridgeCalendar,CartridgeMetadata,CartridgeSaveFile,EmulatorSession}.kt \
    "$source_dir"/{GbaRuntimeBridge,KeypadButtons,RewindHistory,RomValidator,RomLoader,SyntheticRom}.kt
java -Djava.library.path="$work" -cp "$work/probe.jar:$cp" com.gba.emulator.shell.RewindProbeKt "${@:2}"
