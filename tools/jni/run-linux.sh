#!/usr/bin/env bash
# HotSpot probe of the actual JNI entry points. Excludes Android audio output (Oboe).
set -euo pipefail
cd "$(dirname "$0")/../.."
core="$(realpath "${1:?Supply a clean engine checkout}")"
dest="$(realpath -m "${2:-build/jni-linux}")"
jdk="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
mkdir -p "$dest/android"
python3 tools/bootstrap-core.py --build-identity --dest "$core" --development --identity-header "$dest/gba_engine_identity.h"
cat > "$dest/android/log.h" <<'LOG'
#include <cstdio>
#define ANDROID_LOG_ERROR 6
#define __android_log_print(level,tag,...) std::fprintf(stderr,__VA_ARGS__)
#define __android_log_write(level,tag,msg) std::fputs(msg,stderr)
LOG
# Lazy resolution leaves the uncalled Oboe symbols unresolved on Linux.
# Use the selected engine's manifest. Android-only source files do not
# belong to the host bridge, even when a new variant adds another .cpp.
if [[ -f "$core/cmake/GbaCoreSources.cmake" ]]; then
    cmake -DCORE="$core" -DOUT="$dest/runtime.txt" -P tools/jni/runtime-sources.cmake
    mapfile -t sources < "$dest/runtime.txt"
else
    # Pre-manifest pins list explicit GBA_CORE_DIR paths in the Android build.
    mapfile -t sources < <(sed -nE 's@^[[:space:]]*\$\{GBA_CORE_DIR\}/([a-z0-9_]+\.cpp)[[:space:]]*$@\1@p' app/src/main/cpp/CMakeLists.txt)
    for i in "${!sources[@]}"; do sources[$i]="$core/src/core/${sources[$i]}"; done
fi
(( ${#sources[@]} > 0 )) || { echo "No engine runtime sources found" >&2; exit 1; }
g++ -O3 -std=c++17 -shared -fPIC -pthread -I"$jdk/include" -I"$jdk/include/linux" \
  -I"$dest" -I"$core/include" app/src/main/cpp/gba_jni.cpp "${sources[@]}" -o "$dest/libbridge.so"
javac -d "$dest" tools/jni/GbaRuntimeBridge.java
java -Xss4m -cp "$dest" -Djava.library.path="$dest" com.gba.emulator.shell.GbaRuntimeBridge
if [[ "${HALT_PROBE:-0}" == 1 ]]; then
    g++ -O3 -std=c++17 -I"$core/include" tools/jni/halt_probe.cpp -L"$dest" -lbridge \
        -Wl,--allow-shlib-undefined -Wl,-rpath,"$dest" -o "$dest/halt"
    "$dest/halt"
fi
