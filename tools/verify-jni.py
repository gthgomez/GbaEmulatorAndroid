"""Compare exported JNI names in the shipped binaries with the Kotlin bridge declarations."""
import re
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

src = Path(__file__).resolve().parents[1] / "app/src/main/java/com/gba/emulator/shell"
expected = set()
for bridge in ("GbaRuntimeBridge", "GbaCoreBridge", "ApuAudioEngine"):
    declarations = re.findall(r"\bexternal\s+fun\s+(\w+)\(", (src / f"{bridge}.kt").read_text())
    if not declarations or len(set(declarations)) != len(declarations):
        raise SystemExit(f"{bridge}: missing or overloaded declarations, check JNI binding rules")
    expected.update(f"Java_com_gba_emulator_shell_{bridge}_{method}" for method in declarations)

with TemporaryDirectory() as tmp, ZipFile(sys.argv[1]) as apk:
    for abi in ("arm64-v8a", "x86_64"):
        path = f"lib/{abi}/libgbaemulator.so"
        if apk.namelist().count(path) != 1:
            raise SystemExit(f"expected exactly one {path}")
        lib = Path(tmp) / "libgbaemulator.so"
        lib.write_bytes(apk.read(path))
        symbols = subprocess.check_output(["nm", "-D", "--defined-only", str(lib)], text=True)
        actual = {line.split()[-1] for line in symbols.splitlines() if " Java_" in line}
        if actual != expected:
            raise SystemExit(f"{abi} missing {sorted(expected - actual)}, unexpected {sorted(actual - expected)}")
        print(f"{abi} exports all {len(actual)} JNI methods")
