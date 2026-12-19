# Development builds from a phone

For a tested installation, open the [development releases](https://github.com/gthgomez/GbaEmulatorAndroid/releases) page. Choose a prerelease with a successful **delivery** run and a matching checksum. Download **app-debug.apk** only. The instrumentation APK and seed are for automated testing. This development package is debuggable, so use it only on a trusted phone.

1. If a copy is installed, save inside the game, pause and [export a cartridge backup](save-recovery.md) outside the app first. Do this for every important game. Never uninstall or clear storage to resolve an update failure.
2. Open the downloaded APK in My Files. Allow installation from that source only for this install, then turn that permission off. For updates Android should offer **Update**. Stop on a signature conflict. A device policy may prohibit sideloading.
3. Open Diagnostics Center and compare the version code, app revision, engine and certificate with the release. The development certificate SHA-256 is `2224aa38181515b230f27eb195327a2173a8dafd5eae7896d26cabe47e66ddfc`.
4. Use Open ROM to choose a permitted local file. Save in the game, pause, return to the library and reopen after a cold start. For upgrades, test disposable progress before opening a valuable save. Hardware observations belong in the [diagnostics report](diagnostics.md).
5. For recovery use a validated cartridge export with the identical ROM. Android blocks normal downgrades. A maintainer can rebuild reviewed older source with a higher version code and the same signer after checking data compatibility. An older build can lack support for newer snapshots. Keep the last working APK and backups separately.

## Manual build and verification

From [Actions → ci](https://github.com/gthgomez/GbaEmulatorAndroid/actions/workflows/ci.yml) in a signed-in mobile browser, choose Run workflow, the reviewed branch and **build**. Leave the replay fields empty. Standard public GitHub-hosted runners are used. Inspect each build job and its runtime result separately. APK pairs and their hashes are retained for 30 days. Each archive includes the app, instrumentation, certificate fingerprints, exact core and lock commits, package version, app commit and checksums. The PR commit can be a temporary GitHub merge. A cancelled run is not evidence.

These CI pairs use job-local debug certificates. Do not install a CI artifact over a personal build. **Replay** takes a run ID, artifact ID and independently recorded app and test SHA-256 values. It requires the current seven-test contract. PRs have no access to the development keystore.

## Maintainer delivery

On a trusted cloud workspace verify the archive digest against the Actions API, extract it, run `sha256sum -c SHA256SUMS`, and compare the contents to the reviewed checkout and job summary. Recheck engine identity with `tools/android_apk_qualification.py` and Kotlin bindings with `tools/verify-jni.py`. Use an isolated signing environment with Android build-tools 36.0.0 and a dedicated development PKCS12 key. Supply DEVELOPMENT_STORE, DEVELOPMENT_PASSWORD_FILE and independently pinned DEVELOPMENT_CERT_SHA256. Run `tools/sign-development-pair.sh INPUT NEW_OUTPUT`. It verifies both incoming signatures, alignment, the new certificate and equality of every non-signature payload entry. Keep signing files outside source control, logs and artifacts.

Attach the signed pair, SHA256SUMS and a lower-version same-signer seed.apk to a development prerelease named dev-VERSION-SHORTSHA. Run **delivery** with the tag and all three independent hashes. It downloads the published files, verifies the pinned signer, checks upgrade continuity on a disposable emulator and compares the installed bytes before instrumentation. Mark the build tested only after this run passes. Keep key custody separate from checkout and PR jobs. If the original signer is unavailable, an in-place update is unavailable.

For extra layout coverage, repeat a **replay** or **delivery** dispatch with **tall** or **tablet** selected. The tall profile requests 1080×2340 at 420 dpi, 130% text, a simulated camera hole and gesture navigation. The tablet profile requests 1200×1920 at 240 dpi and 150% text. Each starts a disposable hosted emulator and runs the same gameplay assertions in both orientations. These checks sample visible game pixels and actions. They cannot certify Samsung-specific behavior, physical latency or the absence of all clipping.

## Recovering the development signer

An Android update requires the original signer and an increasing version code. A different job's debug key cannot substitute for it. Keep the encrypted recovery archive under owner-only access and the high-entropy recovery code separately in a password manager. Avoid screenshots, chat text, repository contents and build logs for either secret. Do not upload a signing key to Actions. The phone only needs the published application APK.

In a private, trusted signing workspace, verify the source commit, APK pair and archive digests first. Use the reviewed recovery utility from a trusted checkout, separate from the candidate under test. It accepts the encrypted backup and the path to a private file containing the code. Use a private ephemeral filesystem for TMPDIR. Use GnuPG 2.4, a JDK with keytool and Android build tools 36.0.0. Never use a command-line password.

```sh
umask 077
python3 tools/sign-with-recovery.py "$BACKUP" "$CODE_FILE" "$REVIEWED_PAIR" "$NEW_OUTPUT"
```

The utility refuses CI, checks archive membership and verifies the certificate against the pinned development fingerprint before signing. It removes transient files on normal return or failure. A hard kill can leave files, so destroy the private temporary volume afterward. Keep both recovery factors out of the checkout. Do not rely on workspace persistence. Validate both APKs and repeat the published delivery test before declaring the release ready. Lost access to both the live signer and recovery material prevents updates under this identity.
