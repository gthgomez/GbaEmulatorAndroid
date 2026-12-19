"""Negative tests use disposable bytes only. No signer or GnuPG required."""
import importlib.util
import io
from pathlib import Path
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("restore", Path(__file__).with_name("sign-with-recovery.py"))
restore = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore)


def archive(names):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w") as stream:
        for name in names:
            info = tarfile.TarInfo(name)
            if name == "link":
                info.name = "password"
                info.type = tarfile.SYMTYPE
                info.linkname = "../external"
            else:
                info.size = 1
            stream.addfile(info, io.BytesIO(b"x"))
    return output.getvalue()


class RecoveryTest(unittest.TestCase):
    def test_only_expected_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            data = archive(["password", "gba-dev.p12"])
            restore.unpack(data, Path(tmp))
            self.assertEqual(sorted(p.name for p in Path(tmp).iterdir()), ["gba-dev.p12", "password"])
            with self.assertRaises(FileExistsError):
                restore.unpack(data, Path(tmp))

    def test_reject_malformed_layout(self):
        for names in [[], ["password"], ["gba-dev.p12", "link"],
                      ["password", "password"], ["../external"], ["other"]]:
            with self.subTest(names=names), tempfile.TemporaryDirectory() as tmp:
                dest = Path(tmp) / "private"
                dest.mkdir()
                with self.assertRaises(ValueError):
                    restore.unpack(archive(names), dest)
                self.assertFalse((Path(tmp) / "external").exists())


if __name__ == "__main__":
    unittest.main()
