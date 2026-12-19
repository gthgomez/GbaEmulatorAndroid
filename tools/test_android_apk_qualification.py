#!/usr/bin/env python3
"""Host-side tests for the APK qualification parser and rejection controls."""

from __future__ import annotations

import platform
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

from android_apk_qualification import parse_elf, verify_apk_identity


def synthetic_elf(machine: int = 62, *, offset: int = 0, vaddr: int = 0,
                  align: int = 16384) -> bytes:
    data = bytearray(120)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", data, 18, machine)
    struct.pack_into("<Q", data, 32, 64)  # e_phoff
    struct.pack_into("<HH", data, 54, 56, 1)  # e_phentsize, e_phnum
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, offset, vaddr, 0, 32, 32, align)
    return bytes(data)


def synthetic_apk(path: Path, *, identity: str, misaligned_abi: str | None = None) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        for abi, machine in (("arm64-v8a", 183), ("x86_64", 62)):
            elf = synthetic_elf(
                machine,
                offset=4096 if abi == misaligned_abi else 0,
                vaddr=4096 if abi == misaligned_abi else 0,
                align=4096 if abi == misaligned_abi else 16384,
            )
            archive.writestr(f"lib/{abi}/libgbaemulator.so", elf + identity.encode("ascii"))


class ElfQualificationTests(unittest.TestCase):
    def test_reads_program_headers_from_real_host_elf(self):
        machine = 62 if platform.machine() in ("x86_64", "amd64") else 183
        loads = parse_elf(Path(sys.executable).read_bytes(), machine, require_16k=False)
        self.assertTrue(loads)
        self.assertTrue(all(offset >= 0 and address >= 0 and align >= 1
                            for offset, address, align in loads))

    def test_accepts_16k_aligned_elf(self):
        self.assertEqual(parse_elf(synthetic_elf(), 62, require_16k=True), [(0, 0, 16384)])

    def test_rejects_wrong_machine(self):
        with self.assertRaisesRegex(ValueError, "does not match"):
            parse_elf(synthetic_elf(machine=183), 62, require_16k=True)

    def test_rejects_misaligned_load_segment(self):
        with self.assertRaisesRegex(ValueError, "not 16 KB aligned"):
            parse_elf(synthetic_elf(offset=4096, vaddr=4096, align=4096), 62, require_16k=True)

    def test_rejects_truncated_program_table(self):
        with self.assertRaisesRegex(ValueError, "truncated"):
            parse_elf(synthetic_elf()[:80], 62, require_16k=True)

    def test_accepts_expected_dual_abi_identity(self):
        revision, lock = "a" * 40, "b" * 40
        identity = f"{revision} development lock={lock}"
        with tempfile.TemporaryDirectory() as temp_dir:
            apk = Path(temp_dir) / "app.apk"
            synthetic_apk(apk, identity=identity)
            result = verify_apk_identity(apk, revision, "development", lock)
        self.assertEqual(set(result), {"arm64-v8a", "x86_64"})

    def test_rejects_wrong_embedded_identity(self):
        revision, lock = "a" * 40, "b" * 40
        wrong_identity = f"{'c' * 40} development lock={lock}"
        with tempfile.TemporaryDirectory() as temp_dir:
            apk = Path(temp_dir) / "wrong-identity.apk"
            synthetic_apk(apk, identity=wrong_identity)
            with self.assertRaisesRegex(ValueError, "embeds"):
                verify_apk_identity(apk, revision, "development", lock)

    def test_rejects_misaligned_packaged_abi(self):
        revision, lock = "a" * 40, "b" * 40
        identity = f"{revision} development lock={lock}"
        with tempfile.TemporaryDirectory() as temp_dir:
            apk = Path(temp_dir) / "misaligned.apk"
            synthetic_apk(apk, identity=identity, misaligned_abi="arm64-v8a")
            with self.assertRaisesRegex(ValueError, "not 16 KB aligned"):
                verify_apk_identity(apk, revision, "development", lock)


if __name__ == "__main__":
    unittest.main()
