#!/usr/bin/env python3
"""Use a separately supplied recovery code without permanently importing keys."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile

CERT = "2224aa38181515b230f27eb195327a2173a8dafd5eae7896d26cabe47e66ddfc"


def unpack(data, dest):
    expected = {"gba-dev.p12", "password"}
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:") as archive:
        for member in archive:
            if member.name not in expected or not member.isfile() or not 0 < member.size <= 65536:
                raise ValueError("Unexpected recovery archive entry")
            expected.remove(member.name)
            # No archive-specified paths, links, permissions or ownership.
            with archive.extractfile(member) as src, (dest / member.name).open("xb") as out:
                out.write(src.read())
    if expected:
        raise ValueError("Incomplete signing backup")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("backup", "code_file", "ci_pair", "signed_output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    if os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS"):
        parser.error("Recovery is restricted to the private signing workspace")
    if args.code_file.stat().st_mode & 0o077:
        parser.error("Recovery code file must be private (chmod 600)")
    if args.backup.stat().st_size > 131072:
        parser.error("Oversized recovery backup")
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix="gba-sign-") as tmp:
        root = Path(tmp)
        home = root / "gnupg"
        home.mkdir(mode=0o700)
        try:
            data = subprocess.check_output([
                "gpg", "--no-options", "--homedir", str(home), "--batch", "--no-symkey-cache",
                "--pinentry-mode", "loopback", "--passphrase-file", str(args.code_file.resolve()),
                "--max-output", "131072", "--decrypt", str(args.backup.resolve()),
            ])
            unpack(data, root)
            alias = "gba-dev"
            # Match the sole development identity before asking it to sign.
            cert = subprocess.check_output([
                "keytool", "-exportcert", "-keystore", str(root / "gba-dev.p12"),
                "-storetype", "PKCS12", "-storepass:file", str(root / "password"),
                "-alias", alias,
            ])
            if hashlib.sha256(cert).hexdigest() != CERT:
                raise ValueError("Unrecognized development certificate")
            env = dict(os.environ, DEVELOPMENT_STORE=str(root / "gba-dev.p12"),
                       DEVELOPMENT_PASSWORD_FILE=str(root / "password"),
                       DEVELOPMENT_CERT_SHA256=CERT)
            subprocess.run([str(Path(__file__).with_name("sign-development-pair.sh").resolve()),
                            str(args.ci_pair), str(args.signed_output)], env=env, check=True)
        finally:
            subprocess.run(["gpgconf", "--homedir", str(home), "--kill", "gpg-agent"], check=False)


if __name__ == "__main__":
    main()
