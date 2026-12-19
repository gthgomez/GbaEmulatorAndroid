#!/usr/bin/env python3
"""Bootstrap the GBA_Emulator core pinned in core.lock.json.

Fetches the exact pinned public revision into a repo-local, gitignored
dependency directory. Checks the revision and cleanliness before printing the
local path on stdout, which CI and CMake can consume directly.

The default sibling-checkout layout and the GBA_CORE_OVERRIDE environment
variable remain supported as *development overrides*: they are reported as
NOT QUALIFIED on stderr and never used by CI or qualified builds.

Windows and Linux path conventions are supported (pathlib throughout).

Usage:
  python tools/bootstrap-core.py [--verify] [--force] [--lock PATH] [--dest PATH]

  --verify   Validate an existing bootstrapped checkout against the lock
             without fetching. Fails with a clear error if absent or mutated.
  --force    Re-fetch even if the destination already verifies.
  (default)  Fetch the pinned commit if needed, verify, print the local path.
"""

from __future__ import annotations

import argparse
import io
import json
import os
import re
import stat
import subprocess
import sys
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_LOCK = REPO_ROOT / "core.lock.json"
MARKER_NAME = ".core-lock-verified"


def fail(msg: str) -> "NoReturn":  # type: ignore[valid-type]
    print(f"bootstrap-core: ERROR: {msg}", file=sys.stderr)
    sys.exit(1)


def warn(msg: str) -> None:
    print(f"bootstrap-core: WARNING: {msg}", file=sys.stderr)


def load_lock(lock_path: Path) -> tuple[str, str, str]:
    try:
        lock = json.loads(lock_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"cannot read core lock {lock_path}: {exc}")
    core = lock.get("core", {})
    repository = core.get("repository")
    commit = core.get("commit")
    if not isinstance(repository, str) or not isinstance(commit, str) or not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail(f"core lock {lock_path} is missing core.repository or core.commit")
    marker_name = lock.get("bootstrap", {}).get("verification_marker", MARKER_NAME)
    if marker_name != MARKER_NAME:
        fail(f"core lock {lock_path} has an unsupported verification marker name")
    return repository, commit, marker_name


def git(*args: str, cwd: Path | None = None) -> str:
    result = subprocess.run(
        ["git", "--no-replace-objects", *args], cwd=str(cwd) if cwd else None,
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        fail(f"git {' '.join(args)} failed:\n{result.stderr.strip()}")
    return result.stdout.strip()


def head_commit(core_dir: Path) -> str:
    top = Path(git("rev-parse", "--show-toplevel", cwd=core_dir)).resolve()
    if top != core_dir:
        fail(f"{core_dir} is inside a different Git checkout: {top}")
    commit = git("rev-parse", "HEAD", cwd=core_dir)
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail(f"cannot read a Git commit from {core_dir}")
    return commit


def source_change(core_dir: Path, marker_name: str) -> str | None:
    changes = git("-c", "core.fsmonitor=false", "status", "--porcelain=v1", "-z",
                  "--untracked-files=all", cwd=core_dir)
    if any(item and item != f"?? {marker_name}" for item in changes.split("\0")):
        return "staged, modified or untracked files"
    ignored = git("ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--",
                  "src", "include", "cmake", "CMakeLists.txt", cwd=core_dir)
    if ignored:
        return "ignored files under build input paths"
    entries = git("ls-files", "-v", "-z", cwd=core_dir)
    if any(item and (item[0].islower() or item[0] == "S") for item in entries.split("\0")):
        return "tracked files hidden from normal change detection"
    return None


def verify_checkout(core_dir: Path, commit: str, marker_name: str) -> None:
    current = head_commit(core_dir)
    if current != commit:
        fail(f"core checkout at {core_dir} is at {current}, expected locked {commit}")
    change = source_change(core_dir, marker_name)
    if change:
        fail(f"core checkout at {core_dir} has {change}")


def prepare_snapshot(core_dir: Path, commit: str, destination: Path) -> None:
    """Compile the locked Git objects even if the source checkout changes mid-build."""
    inputs = git("ls-tree", "--name-only", commit, "--", "src", "include", "cmake",
                 cwd=core_dir).splitlines()
    try:
        archive = subprocess.check_output(
            ["git", "--no-replace-objects", "archive", "--format=zip", commit, "--", *inputs], cwd=core_dir,
        )
        with zipfile.ZipFile(io.BytesIO(archive)) as entries:
            files = [entry for entry in entries.infolist() if not entry.is_dir()]
            if any(stat.S_ISLNK(entry.external_attr >> 16) for entry in files):
                fail("the locked core snapshot contains a symbolic link")
            if not destination.exists():
                destination.mkdir(parents=True)
                entries.extractall(destination)
            actual = {
                file.relative_to(destination).as_posix() for file in destination.rglob("*")
                if file.is_file() or file.is_symlink()
            }
            if actual != {entry.filename for entry in files}:
                fail(f"locked core build snapshot files changed at {destination}")
            for entry in files:
                file = destination / entry.filename
                if file.is_symlink() or file.read_bytes() != entries.read(entry):
                    fail(f"locked core build snapshot changed: {file}")
    except (OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        fail(f"cannot prepare locked core build snapshot: {exc}")


def build_identity(core_dir: Path, commit: str, marker_name: str,
                   development: bool, header: Path | None, snapshot: Path | None) -> None:
    if development:
        actual = head_commit(core_dir)
        mode = "development-dirty" if source_change(core_dir, marker_name) else "development"
    else:
        verify_checkout(core_dir, commit, marker_name)
        if snapshot:
            prepare_snapshot(core_dir, commit, snapshot)
        actual = commit
        mode = "locked"
    if header:
        contents = ('#pragma once\n'
                    f'#define GBA_ENGINE_REVISION "{actual}"\n'
                    f'#define GBA_ENGINE_LOCKED_REVISION "{commit}"\n'
                    f'#define GBA_ENGINE_QUALIFICATION "{mode}"\n')
        if not header.exists() or header.read_text(encoding="utf-8") != contents:
            header.write_text(contents, encoding="utf-8", newline="\n")
    print(f"{actual} {mode} lock={commit}")


def fetch_pinned(repository: str, commit: str, dest: Path) -> None:
    """Clone/fetch the exact pinned commit. Never fetches a branch head."""
    if dest.exists():
        git("fetch", "--quiet", repository, commit, cwd=dest)
    else:
        dest.parent.mkdir(parents=True, exist_ok=True)
        # Full clone so any pinned historical SHA is reachable; no branch is
        # ever fetched or checked out by name.
        git("clone", "--quiet", "--no-checkout", repository, str(dest))
        git("fetch", "--quiet", repository, commit, cwd=dest)
    git("checkout", "--quiet", "--detach", commit, cwd=dest)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--lock", type=Path, default=DEFAULT_LOCK,
                        help="path to core.lock.json")
    parser.add_argument("--dest", type=Path,
                        default=REPO_ROOT / "deps" / "GBA_Emulator",
                        help="dependency directory for the core checkout")
    parser.add_argument("--verify", action="store_true",
                        help="validate an existing checkout; do not fetch")
    parser.add_argument("--force", action="store_true",
                        help="re-fetch even if the checkout already verifies")
    parser.add_argument("--build-identity", action="store_true",
                        help="verify and identify the exact core used by a native build")
    parser.add_argument("--development", action="store_true",
                        help="identify a deliberately unqualified source checkout")
    parser.add_argument("--identity-header", type=Path,
                        help="write the identity to this native build directory")
    parser.add_argument("--snapshot-dir", type=Path,
                        help="prepare and verify a locked build-local core source snapshot")
    args = parser.parse_args()

    repository, commit, marker_name = load_lock(args.lock)
    dest = args.dest.resolve()
    if args.build_identity:
        if not (dest / "include" / "gba" / "core" / "android_core_bridge.hpp").is_file():
            fail(f"core bridge header not found at {dest}")
        if args.development and args.snapshot_dir:
            parser.error("--snapshot-dir requires a locked build")
        build_identity(dest, commit, marker_name, args.development,
                       args.identity_header, args.snapshot_dir)
        return
    if args.development or args.identity_header or args.snapshot_dir:
        parser.error("build identity options require --build-identity")
    if args.verify:
        if not dest.is_dir():
            fail(f"no core checkout at {dest}; run tools/bootstrap-core.py without --verify")
        verify_checkout(dest, commit, marker_name)
        print(dest)
        return

    override = os.environ.get("GBA_CORE_OVERRIDE") if not args.force else None
    if override:
        override_path = Path(override).resolve()
        if not (override_path / "include" / "gba" / "core" / "android_core_bridge.hpp").is_file():
            fail(f"GBA_CORE_OVERRIDE={override_path} does not contain the GBA core bridge header")
        warn(f"using GBA_CORE_OVERRIDE={override_path}; development override, NOT QUALIFIED")
        print(override_path)
        return

    if dest.exists():
        try:
            current = head_commit(dest)
        except SystemExit:
            fail(f"{dest} exists but is not a usable git checkout; select a new --dest")
        change = source_change(dest, marker_name)
        if change:
            fail(f"core checkout at {dest} has {change}")
        if current == commit and not args.force:
            print(dest)
            return
        if current != commit:
            warn(f"{dest} is at {current}, does not match locked {commit}; re-fetching")

    fetch_pinned(repository, commit, dest)
    verify_checkout(dest, commit, marker_name)
    print(dest)


if __name__ == "__main__":
    main()
