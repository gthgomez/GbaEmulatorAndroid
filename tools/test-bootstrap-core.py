#!/usr/bin/env python3
"""Negative controls for the core verification used by Gradle and CMake."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


BOOTSTRAP = Path(__file__).with_name("bootstrap-core.py")


class CoreQualificationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.core = self.root / "core"
        self.core.mkdir()
        self.header = self.core / "include/gba/core/android_core_bridge.hpp"
        self.header.parent.mkdir(parents=True)
        self.header.write_text("first\n", encoding="utf-8")
        (self.core / ".gitignore").write_text("*.bin\n", encoding="utf-8")
        self.git("init", "--quiet")
        self.git("add", ".")
        self.commit("initial")
        self.original = self.git("rev-parse", "HEAD")
        self.header.write_text("second\n", encoding="utf-8")
        self.git("add", ".")
        self.commit("current")
        self.current = self.git("rev-parse", "HEAD")
        self.lock = self.root / "core.lock.json"
        self.set_lock(self.current)

    def git(self, *args):
        return subprocess.check_output(
            ["git", "-C", str(self.core), *args], text=True
        ).strip()

    def commit(self, description):
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "--quiet", "-m", description)

    def set_lock(self, commit):
        self.lock.write_text(json.dumps({"core": {"repository": "fixture", "commit": commit}}),
                             encoding="utf-8")

    def run_bootstrap(self, *args):
        return subprocess.run(
            [sys.executable, str(BOOTSTRAP), "--lock", str(self.lock), "--dest", str(self.core),
             *args],
            check=False, capture_output=True, text=True,
        )

    def test_missing_and_stale_marker_cannot_change_identity(self):
        without_marker = self.run_bootstrap("--build-identity")
        self.assertEqual(without_marker.returncode, 0, without_marker.stderr)
        marker = self.core / ".core-lock-verified"
        marker.write_text(self.original, encoding="utf-8")
        self.assertEqual(self.run_bootstrap("--build-identity").stdout, without_marker.stdout)
        self.set_lock(self.original)
        result = self.run_bootstrap("--build-identity")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("expected locked", result.stderr)

    def test_modified_staged_ignored_and_hidden_inputs(self):
        self.header.write_text("modified\n", encoding="utf-8")
        self.assertNotEqual(self.run_bootstrap("--verify").returncode, 0)
        self.git("add", ".")
        self.assertNotEqual(self.run_bootstrap("--verify").returncode, 0)
        self.git("restore", "--source=HEAD", "--staged", "--worktree", ".")
        ignored = self.header.parent / "mutated.bin"
        ignored.write_bytes(b"excluded input")
        self.assertIn("ignored files", self.run_bootstrap("--verify").stderr)
        ignored.unlink()
        self.git("update-index", "--assume-unchanged", "include/gba/core/android_core_bridge.hpp")
        self.assertIn("hidden", self.run_bootstrap("--verify").stderr)

    def test_development_override_reports_actual_revision_and_dirty_state(self):
        self.set_lock(self.original)
        self.header.write_text("modified\n", encoding="utf-8")
        identity = self.root / "gba_engine_identity.h"
        result = self.run_bootstrap("--build-identity", "--development",
                                    "--identity-header", str(identity))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"{self.current} development-dirty lock={self.original}", result.stdout)
        text = identity.read_text(encoding="utf-8")
        self.assertIn(f'GBA_ENGINE_REVISION "{self.current}"', text)
        self.assertIn(f'GBA_ENGINE_LOCKED_REVISION "{self.original}"', text)
        self.assertIn('GBA_ENGINE_QUALIFICATION "development-dirty"', text)

    def test_locked_snapshot_contains_the_git_objects_and_rejects_mutation(self):
        output = self.root / "build" / "snapshot"
        result = self.run_bootstrap("--build-identity", "--snapshot-dir", str(output))
        self.assertEqual(result.returncode, 0, result.stderr)
        header = output / self.header.relative_to(self.core)
        self.assertEqual(header.read_text(encoding="utf-8"), "second\n")
        header.write_text("changed after configuration\n", encoding="utf-8")
        rejected = self.run_bootstrap("--build-identity", "--snapshot-dir", str(output))
        self.assertNotEqual(rejected.returncode, 0)
        self.assertIn("locked core build snapshot changed", rejected.stderr)

    def test_replace_object_cannot_substitute_locked_inputs(self):
        self.git("replace", self.current, self.original)
        self.git("read-tree", "--reset", "-u", "HEAD")
        self.assertNotEqual(self.run_bootstrap("--verify").returncode, 0)
        self.git("--no-replace-objects", "read-tree", "--reset", "-u", "HEAD")
        output = self.root / "build" / "snapshot"
        result = self.run_bootstrap("--build-identity", "--snapshot-dir", str(output))
        self.assertEqual(result.returncode, 0, result.stderr)
        header = output / self.header.relative_to(self.core)
        self.assertEqual(header.read_text(encoding="utf-8"), "second\n")


if __name__ == "__main__":
    unittest.main()
