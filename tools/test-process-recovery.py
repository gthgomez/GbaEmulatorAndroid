"""Host negative controls for the disposable AVD recovery check."""

import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch


spec = importlib.util.spec_from_file_location("probe", Path(__file__).with_name("check-emulator-process-save.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class ProcessRecoveryTest(unittest.TestCase):
    def test_stop_requires_observed_exit_without_restart(self):
        def response(code, data=b"", error=b""):
            return SimpleNamespace(returncode=code, stdout=data, stderr=error)

        alive = response(0, b"512\n")
        gone = response(1)
        with patch.object(probe.time, "sleep"):
            for sequence in ([gone], [alive, alive, gone]):
                shell = Mock(side_effect=sequence)
                probe.wait_for_stop(shell, "512")
                self.assertEqual(len(sequence), shell.call_count)
                shell.assert_called_with("pidof", probe.PACKAGE, check=False)
            for invalid in (alive, response(0, b"513"), response(0, b"512 513"),
                            response(0), response(127), response(1, error=b"offline")):
                with self.subTest(invalid=invalid), self.assertRaises(RuntimeError):
                    probe.wait_for_stop(Mock(return_value=invalid), "512", timeout=0)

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
