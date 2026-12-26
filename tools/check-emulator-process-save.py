"""Exercise a guest-written SRAM save across two Android processes on a disposable AVD."""

import argparse
import hashlib
import os
import shlex
import struct
import subprocess
import time
import uuid


PACKAGE = "com.gba.emulator.shell.debug"
if os.environ.get("GBA_ISOLATED_PREVIEW") == "1":
    PACKAGE += ".preview"
FIXTURE = "cache/rom-smoke.gba"


def cartridge(tag):
    rom = bytearray(512)
    # On a clean boot store 0x31 in SRAM. Only a restored 0x31 produces 0x62.
    code = [0xE3A0040E, 0xE5D01000, 0xE3510031, 0x03A01062, 0x13A01031, 0xE5C01000]
    # Both engine revisions support timer-driven Direct Sound. DMA1 repeatedly
    # sends the same four signed samples from work RAM to FIFO A on both speakers.
    strh, str_word = 0xE1C230B0, 0xE5823000  # strh/str r3, [r2]
    writes = [
        (0x04000000, 0x0403, strh),           # visible Mode 3
        (0x03000000, 0xC0C04040, str_word),   # square-wave samples
        (0x04000084, 0x0080, strh),           # enable sound
        (0x04000082, 0x0B04, strh),           # reset FIFO A, route to L/R, timer 0
        (0x040000BC, 0x03000000, str_word),   # DMA1 source
        (0x040000C0, 0x040000A0, str_word),   # DMA1 destination: FIFO A
        (0x040000C4, 0xB7400004, str_word),   # four words, fixed addresses, repeat
        (0x04000100, 0x0080F800, str_word),   # start timer 0 at 8,192 Hz
    ]
    for i, (address, value, store) in enumerate(writes):
        literal = 0x100 + 8 * i
        struct.pack_into("<II", rom, literal, address, value)
        offset = literal - (len(code) * 4 + 8)
        code.extend([0xE59F2000 | offset, 0xE59F3000 | offset, store])
    # Boot 1 holds a static picture. On the second launch the verified
    # battery marker selects a moving Mode 3 test. Keep the same sound workload.
    code.append(0xE3510062)  # cmp r1, #0x62
    code.append(0x0A000000 | ((0x140 - len(code) * 4 - 8) // 4))  # beq moving
    # The locked scheduler advances after an ARM branch to its own address.
    # A NOP and a branch back to it keep both revisions inside the wait loop.
    code.extend([0xE1A00000, 0xEAFFFFFD])
    struct.pack_into(f"<{len(code)}I", rom, 0, *code)
    # Change a dim, eight-row strip once per VBlank. This forces the full
    # presentation path without rapidly flashing the entire screen.
    moving = [
        0xE59F2038,                          # ldr r2, [pc, #56] (VCOUNT)
        0xE1D250B0, 0xE35500A0, 0x1AFFFFFC,  # wait for line 160
        0xE3A06406, 0xE3A07D1E,              # r6 = VRAM, r7 = 1920
        0xE2844001, 0xE204400F,              # next red value
        0xE0C640B2, 0xE2577001, 0x1AFFFFFC,  # strh and advance, until done
        0xE1D250B0, 0xE35500A0, 0x0AFFFFFC,  # wait until past line 160
        0xEAFFFFF1,                          # back to line wait
    ]
    struct.pack_into(f"<{len(moving)}I", rom, 0x140, *moving)
    struct.pack_into("<I", rom, 0x180, 0x04000006)
    rom[0xA0:0xAA] = b"DEATHPROBE"
    rom[0xAC:0xB3] = b"QAP101\x96"
    rom[0xBD] = (-0x19 - sum(rom[0xA0:0xBD])) & 0xFF
    rom[0xC0:0xC6] = b"SRAM_V"
    rom[0xD0:0xE0] = tag.bytes
    return bytes(rom)


def verify_recovery(shell, sha, original):
    """Only inspect copies generated on the second, current-app boot."""
    for kind in ("automatic", "upgrade"):
        directory = f"files/save-recovery/{sha}/Cartridge/{kind}"
        # The host must expand nothing. Only the app UID can walk the sandbox.
        entries = shell("run-as", PACKAGE, "ls", "-1", directory).stdout.splitlines()
        if not entries:
            raise RuntimeError(f"No {kind} recovery generations found")
        for entry in entries:
            path = f"{directory}/{entry.decode('ascii')}/previous"
            if shell("run-as", PACKAGE, "cat", path).stdout == original:
                break
        else:
            raise RuntimeError(f"No {kind} recovery copy matches the first verified SRAM envelope")
        print(f"Verified {kind} backup sha256={hashlib.sha256(original).hexdigest()}", flush=True)


def wait_for_stop(shell, pid, timeout=5.0):
    """Allow the killed PID to disappear. Never accept a restart or an ADB error."""
    end = time.monotonic() + timeout
    polls = 0
    while True:
        result = shell("pidof", PACKAGE, check=False)
        found = result.stdout.strip()
        if result.stderr:
            raise RuntimeError(f"pidof diagnostic during stop: {result.stderr!r}")
        if result.returncode == 1 and not found:
            print(f"Verified exit of pid={pid} after {polls} pending observations", flush=True)
            return
        if result.returncode != 0 or not found:
            raise RuntimeError(f"Could not verify process exit (pidof returned {result.returncode})")
        if found != pid.encode("ascii"):
            raise RuntimeError(f"Unexpected process after force-stop: {found!r}")
        if time.monotonic() >= end:
            raise RuntimeError(f"The target process {pid} survived the requested stop")
        polls += 1
        time.sleep(0.1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--upgrade", help="install this newer APK after the first verified flush")
    args = parser.parse_args()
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
    shell("run-as", PACKAGE, "test", "!", "-e", f"files/save-recovery/{sha}")
    shell("run-as", PACKAGE, "test", "!", "-e", f"files/snapshots/{sha}")
    shell("am", "force-stop", PACKAGE)
    # Noclobber opens this regular file exclusively. App SELinux contexts can forbid hard links.
    shell("run-as", PACKAGE, "sh", "-c", f"set -C; cat > {FIXTURE}", data=rom)
    try:
        if shell("run-as", PACKAGE, "cat", FIXTURE).stdout != rom:
            raise RuntimeError("Process probe cartridge did not round-trip through the app cache")
        pids = []
        original = None
        for marker in (0x31, 0x62):
            if marker == 0x62 and args.upgrade:
                def version():
                    info = shell("dumpsys", "package", PACKAGE).stdout.decode()
                    return int(info.split("versionCode=", 1)[1].split()[0])
                before = version()
                subprocess.run(adb + ["install", "-r", args.upgrade], check=True, timeout=120)
                after = version()
                if after <= before or shell("run-as", PACKAGE, "cat", save).stdout != raw:
                    raise RuntimeError("In-place upgrade did not advance version and preserve save bytes")
                print(f"Updated version {before} to {after}, verified unchanged SRAM envelope")
            shell("am", "start", "-W", "-a", "com.gba.emulator.shell.RUN_SMOKE",
                  "-n", PACKAGE + "/com.gba.emulator.shell.MainActivity")
            pid = shell("pidof", PACKAGE).stdout.strip().decode()
            if not pid.isdecimal() or pid in pids:
                raise RuntimeError(f"Expected a fresh target process, got {pid!r}")
            pids.append(pid)
            # Keep the preview running past cold-start composition. Save
            # probes on the ordinary packages retain their original scope.
            preview = PACKAGE.endswith(".preview")
            deadline = time.monotonic() + (150 if preview else 75)
            while time.monotonic() < deadline:
                log = shell("logcat", "-d", "--pid", pid, "-s", "FlowframeEmu:I").stdout.decode(errors="replace")
                frames = [line for line in log.splitlines() if "gameplay completed=" in line]
                if preview and any("gameplay completed=600 " in line for line in frames):
                    for line in frames:
                        print(line, flush=True)
                    break
                if not preview and frames:
                    print(frames[-1], flush=True)
                    break
                time.sleep(0.5)
            else:
                raise RuntimeError(f"Gameplay never reached the requested frame count in pid {pid}. "
                                   f"App log:\n{log[-3000:]}")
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
            if preview:
                # Stop-time metrics include intentional silence and the first
                # producer write. Only log this stream's numeric startup fields.
                audio = shell("logcat", "-d", "--pid", pid, "-s", "GbaApuAudio:D").stdout.decode(errors="replace")
                for entry in audio.splitlines():
                    if "audio startup: first_enqueue_ns=" in entry:
                        print(entry, flush=True)
            if marker == 0x31:
                original = raw
            else:
                # The debug cache launch starts from the cartridge, bypassing
                # the library's interactive checkpoint prompt. Only a true
                # cold boot with the first marker advances the guest to 0x62.
                verify_recovery(shell, sha, original)
            print(f"pid={pid} guest_marker={marker:#x} save_sha256={hashlib.sha256(raw).hexdigest()}", flush=True)
            shell("am", "force-stop", PACKAGE)
            wait_for_stop(shell, pid)
        print("PASS: two cold processes, two guest-written markers, two verified SRAM files and matching backups")
    finally:
        if shell("run-as", PACKAGE, "cat", FIXTURE, check=False).stdout == rom:
            shell("run-as", PACKAGE, "rm", FIXTURE)


if __name__ == "__main__":
    main()
