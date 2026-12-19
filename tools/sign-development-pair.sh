#!/usr/bin/env bash
# Offline step after reviewing a trusted build. No keystore is read by a PR runner.
set -euo pipefail
umask 077
input="$(realpath "${1:?directory with the CI pair}")"
destination="${2:?new output directory}"
: "${DEVELOPMENT_STORE:?dedicated development PKCS12 file}"
: "${DEVELOPMENT_PASSWORD_FILE:?path to password file}"
: "${DEVELOPMENT_CERT_SHA256:?expected certificate SHA-256}"
sdk="${ANDROID_HOME:?}/build-tools/36.0.0"
[[ "$DEVELOPMENT_CERT_SHA256" =~ ^[0-9a-f]{64}$ ]]
[[ ! -e "$destination" && ! -L "$destination" ]]
target="$(mktemp -d -- "$(dirname -- "$destination")/.gba-pair.XXXXXXXX")"
trap 'python3 -c "import shutil,sys; shutil.rmtree(sys.argv[1])" "$target"' EXIT
for apk in app-debug.apk app-debug-androidTest.apk; do
    "$sdk/apksigner" verify "$input/$apk"
    "$sdk/apksigner" sign --ks "$DEVELOPMENT_STORE" --ks-key-alias gba-dev --ks-pass "file:$DEVELOPMENT_PASSWORD_FILE" \
        --v4-signing-enabled false --out "$target/$apk" "$input/$apk"
    "$sdk/zipalign" -c -P 16 4 "$target/$apk"
    "$sdk/apksigner" verify --print-certs "$target/$apk" > "$target/$apk.cert"
    grep -Fx "Signer #1 certificate SHA-256 digest: $DEVELOPMENT_CERT_SHA256" "$target/$apk.cert"
    python3 - "$input/$apk" "$target/$apk" <<'PY'
import hashlib, re, sys, zipfile

def payload(path):
    with zipfile.ZipFile(path) as z:
        if len(z.namelist()) != len(set(z.namelist())):
            raise ValueError("Duplicate ZIP entry")
        return {name: hashlib.sha256(z.read(name)).digest() for name in z.namelist()
                if not re.fullmatch(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))", name)}

if payload(sys.argv[1]) != payload(sys.argv[2]):
    raise SystemExit("APK payload changed during signing")
PY
done
(cd "$target" && sha256sum app-debug.apk app-debug-androidTest.apk > SHA256SUMS)

# Publish only a complete verified pair, without replacing a previous release.
mv -T -n -- "$target" "$destination"
[[ ! -e "$target" ]]
trap - EXIT
