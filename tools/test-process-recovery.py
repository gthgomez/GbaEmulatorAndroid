"""Host negative controls for the disposable AVD recovery check."""

import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest


spec = importlib.util.spec_from_file_location("probe", Path(__file__).with_name("check-emulator-process-save.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class ProcessRecoveryTest(unittest.TestCase):
    def check(self, records):
        def shell(*args):
            self.assertEqual(("run-as", probe.PACKAGE), args[:2])
            parts = args[-1].split("/")
            self.assertEqual(["files", "save-recovery", "synthetic", "Cartridge"], parts[:4])
            files = records[parts[4]]
            if args[2] == "ls":
                return SimpleNamespace(stdout="\n".join(files).encode())
            self.assertEqual(("cat", "previous"), (args[2], parts[6]))
            return SimpleNamespace(stdout=files[parts[5]])

        probe.verify_recovery(shell, "synthetic", b"original")

    def test_requires_both_exact_generations(self):
        self.check({"automatic": {"older": b"other", "newer": b"original"}, "upgrade": {"rev": b"original"}})
        for kind in ("automatic", "upgrade"):
            for invalid in ({}, {"one": b"truncated"}):
                with self.subTest(kind=kind, records=invalid):
                    with self.assertRaisesRegex(RuntimeError, kind):
                        self.check({"automatic": {"one": b"original"}, "upgrade": {"rev": b"original"}, kind: invalid})


if __name__ == "__main__":
    unittest.main()
