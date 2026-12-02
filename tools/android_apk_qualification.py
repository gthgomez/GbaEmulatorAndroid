#!/usr/bin/env python3
"""Verify APK native ABI, embedded engine identity, and 16 KB ELF alignment."""

from __future__ import annotations

import re
import struct
import zipfile
import argparse
from pathlib import Path

ABI_MACHINES = {"arm64-v8a": 183, "x86_64": 62}
PAGE_SIZE = 16 * 1024
IDENTITY_PATTERN = re.compile(
    rb"[0-9a-f]{40} (?:locked|development(?:-dirty)?) lock=[0-9a-f]{40}"
)


def parse_elf(data: bytes, expected_machine: int, *, require_16k: bool) -> list[tuple[int, int, int]]:
    """Return PT_LOAD (offset, virtual address, alignment) tuples after validation."""
    if len(data) < 64 or data[:6] != b"\x7fELF\x02\x01":
        raise ValueError("expected a little-endian ELF64 file")
    machine = struct.unpack_from("<H", data, 18)[0]
    if machine != expected_machine:
        raise ValueError(f"ELF machine {machine} does not match expected {expected_machine}")
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    if phentsize < 56 or phoff + phentsize * phnum > len(data):
        raise ValueError("ELF program header table is malformed or truncated")

    loads = []
    for index in range(phnum):
        # Elf64_Phdr: p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz,
        # p_memsz, p_align. The two initial fields are 32-bit.
        p_type, _flags, offset, vaddr, _paddr, _filesz, _memsz, align = struct.unpack_from(
            "<IIQQQQQQ", data, phoff + index * phentsize
        )
        if p_type == 1:  # PT_LOAD
            loads.append((offset, vaddr, align))

    if not loads:
        raise ValueError("ELF has no PT_LOAD segments")
    if require_16k and any(
        align < PAGE_SIZE or offset % PAGE_SIZE != vaddr % PAGE_SIZE
        for offset, vaddr, align in loads
    ):
        raise ValueError(f"ELF PT_LOAD segments are not 16 KB aligned: {loads}")
    return loads


def verify_apk_identity(
    apk_path: str | Path,
    revision: str,
    qualification: str,
    locked_revision: str,
) -> dict[str, list[tuple[int, int, int]]]:
    """Verify every packaged native library and both engine identity strings."""
    expected_identity = f"{revision} {qualification} lock={locked_revision}".encode("ascii")
    result: dict[str, list[tuple[int, int, int]]] = {}
    with zipfile.ZipFile(apk_path) as archive:
        names = set(archive.namelist())
        for abi, machine in ABI_MACHINES.items():
            required = f"lib/{abi}/libgbaemulator.so"
            if required not in names:
                raise ValueError(f"APK is missing {required}")
            abi_names = sorted(
                name for name in names
                if name.startswith(f"lib/{abi}/") and name.endswith(".so")
            )
            if not abi_names:
                raise ValueError(f"APK has no native libraries for {abi}")
            for name in abi_names:
                library = archive.read(name)
                loads = parse_elf(library, machine, require_16k=True)
                if name == required:
                    identities = set(IDENTITY_PATTERN.findall(library))
                    if identities != {expected_identity}:
                        raise ValueError(
                            f"{abi} embeds {identities!r}, expected exactly {expected_identity!r}"
                        )
                    result[abi] = loads
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("revision")
    parser.add_argument("qualification", choices=("locked", "development"))
    parser.add_argument("locked_revision")
    args = parser.parse_args()
    result = verify_apk_identity(
        args.apk, args.revision, args.qualification, args.locked_revision
    )
    identity = f"{args.revision} {args.qualification} lock={args.locked_revision}"
    print(f"verified {args.apk} engine={identity}")
    for abi, loads in sorted(result.items()):
        print(f"{abi}: {len(loads)} PT_LOAD segments at 16 KB alignment")


if __name__ == "__main__":
    main()
