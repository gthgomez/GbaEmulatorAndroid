"""Exercise a guest-written SRAM save across two Android processes on a disposable AVD."""

import hashlib
import os
import shlex
import struct
import subprocess
import time
import uuid


PACKAGE = "com.gba.emulator.shell.debug"
FIXTURE = "cache/rom-smoke.gba"


def cartridge(tag):
    rom = bytearray(512)
    # On a clean boot store 0x31 in SRAM. Only a restored 0x31 produces 0x62.
    code = [0xE3A0040E, 0xE5D01000, 0xE3510031, 0x03A01062, 0x13A01031, 0xE5C01000]
    # Enable visible mode 3 and route a repeating square wave to both speakers.
    registers = [(0x04000000, 0x0403), (0x04000084, 0x0080), (0x04000080, 0x1177),
                 (0x04000082, 0x0002), (0x04000062, 0xF080), (0x04000064, 0x8600)]
    for i, (address, value) in enumerate(registers):
        literal = 0x100 + 8 * i
        struct.pack_into("<II", rom, literal, address, value)
        offset = literal - (len(code) * 4 + 8)
        code.extend([0xE59F2000 | offset, 0xE59F3000 | offset, 0xE1C230B0])
    code.append(0xEAFFFFFE)
    struct.pack_into(f"<{len(code)}I", rom, 0, *code)
    rom[0xA0:0xAA] = b"DEATHPROBE"
    rom[0xAC:0xB3] = b"QAP101\x96"
    rom[0xBD] = (-0x19 - sum(rom[0xA0:0xBD])) & 0xFF
    rom[0xC0:0xC6] = b"SRAM_V"
    rom[0xD0:0xE0] = tag.bytes
    return bytes(rom)


def main():
    serial = subprocess.check_output(["adb", "get-serialno"], text=True, timeout=10).strip()
    adb = ["adb", "-s", serial]

    def shell(*args, check=True, data=None):
        result = subprocess.run(adb + ["shell", "-T", shlex.join(args)], input=data,
                                capture_output=True, timeout=20)
        if check and result.returncode:
            raise RuntimeError(f"Android command {args!r} failed ({result.returncode}): "
                               + result.stderr.decode(errors="replace"))
        return result

    if not serial.startswith("emulator-") or shell("getprop", "ro.kernel.qemu").stdout.strip() != b"1":
        raise RuntimeError("This process-termination probe requires a disposable emulator")
    tag = uuid.UUID(os.environ["PROBE_UUID"]) if "PROBE_UUID" in os.environ else uuid.uuid4()
    rom = cartridge(tag)
    sha = hashlib.sha256(rom).hexdigest()
    save = f"files/cartridge-saves/{sha}.gbsv"
    print(f"emulator={serial} fixture_uuid={tag} rom_sha256={sha}", flush=True)
    # No actual debug cache fixture or prior save may be displaced.
    shell("run-as", PACKAGE, "test", "!", "-e", FIXTURE)
    shell("run-as", PACKAGE, "test", "!", "-e", save)
    shell("am", "force-stop", PACKAGE)
    # Noclobber opens this regular file exclusively. App SELinux contexts can forbid hard links.
    shell("run-as", PACKAGE, "sh", "-c", f"set -C; cat > {FIXTURE}", data=rom)
    try:
        if shell("run-as", PACKAGE, "cat", FIXTURE).stdout != rom:
            raise RuntimeError("Process probe cartridge did not round-trip through the app cache")
        pids = []
        for marker in (0x31, 0x62):
            shell("am", "start", "-W", "-n", PACKAGE + "/com.gba.emulator.shell.MainActivity")
            pid = shell("pidof", PACKAGE).stdout.strip().decode()
            if not pid.isdecimal() or pid in pids:
                raise RuntimeError(f"Expected a fresh target process, got {pid!r}")
            pids.append(pid)
            deadline = time.monotonic() + 75
            while time.monotonic() < deadline:
                log = shell("logcat", "-d", "--pid", pid, "-s", "FlowframeEmu:I").stdout.decode(errors="replace")
                frames = [line for line in log.splitlines() if "gameplay completed=" in line]
                if frames:
                    print(frames[-1], flush=True)
                    break
                time.sleep(0.5)
            else:
                raise RuntimeError("Gameplay never reported a completed batch")
            shell("input", "keyevent", "KEYCODE_HOME")
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                raw = shell("run-as", PACKAGE, "cat", save, check=False).stdout
                if len(raw) == 104 + 32768 and raw[104] == marker:
                    break
                time.sleep(0.25)
            else:
                raise RuntimeError(f"Guest SRAM did not persist the expected byte {marker:#x}")
            if (raw[:8] != struct.pack(">II", 0x47425331, 1) or raw[8:72] != sha.encode() or
                    raw[72:104] != hashlib.sha256(raw[104:]).digest()):
                raise RuntimeError("Persisted ROM identity, SRAM type, or payload checksum disagrees")
            print(f"pid={pid} guest_marker={marker:#x} save_sha256={hashlib.sha256(raw).hexdigest()}", flush=True)
            shell("am", "force-stop", PACKAGE)
            if shell("pidof", PACKAGE, check=False).stdout.strip():
                raise RuntimeError("The target process survived the requested stop")
        print("PASS: two cold processes, two guest-written markers, two verified SRAM files")
    finally:
        if shell("run-as", PACKAGE, "cat", FIXTURE, check=False).stdout == rom:
            shell("run-as", PACKAGE, "rm", FIXTURE)


if __name__ == "__main__":
    main()
