"""Verify installed test completion and the evidence needed to interpret a run."""
import argparse
import math
from pathlib import Path
import re

AUDIO = "oboeStartsDrainsStopsAndReopens"
PROBE = "syntheticReplayRepeatsAndRejectsDamage"
PRODUCT = {
    PROBE,
    "libraryRelinksByContentAndPreservesGamePreferences",
    "nativeIdentityAndFrameStepAreUsable",
    "rejectsWrongRomStateWithoutChangingLiveSession",
    "cartridgeSurvivesReloadSwitchAndNewNativeSession",
    "recoversCorruptPrimaryWithoutLosingEitherCopy",
    "rejectsInvalidDocumentAndPlaysSyntheticBitmapThroughSystemPicker",
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def verify_run(text, expected):
    total = len(expected)
    summary = "OK (1 test)" if total == 1 else f"OK ({total} tests)"
    lines = text.splitlines()
    require(lines.count(summary) == 1, f"missing unique {summary}")
    require([line for line in lines if line.startswith("INSTRUMENTATION_CODE:")] ==
            ["INSTRUMENTATION_CODE: -1"], "missing successful instrumentation exit")
    passed = set()
    fields = {}
    active = None
    records = []
    for line in lines:
        if line.startswith("INSTRUMENTATION_STATUS: "):
            name, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            require(name not in fields, f"duplicate status field {name}")
            fields[name] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.split()[-1])
            method = fields.get("test")
            if code == 1:
                require(active is None and method in expected - passed, f"unexpected start {method}")
                active = method
            elif code == 0:
                require(active is not None and active == method, f"unexpected finish {method}")
                passed.add(method)
                active = None
            elif code == 2:
                require(active is not None, "orphan evidence")
                records.append((active, fields))
            else:
                raise ValueError(f"failed or skipped {method} ({code})")
            fields = {}
    require(not fields and active is None and passed == expected, f"incomplete run: {expected - passed}")
    return records


def verify_audio(text):
    records = verify_run(text, {AUDIO})
    require(len(records) == 1, "expected one isolated Oboe record")
    evidence = records[0][1].get("oboe", "")
    require(re.fullmatch(r"synthetic interruptions only\. drained=Metrics\(.+\) "
                         r"reopened=Metrics\(.+\) resumed=Metrics\(.+\)", evidence),
            "missing Oboe drain/reopen/resume metrics")


def verify_product(text, replay=False):
    records = verify_run(text, PRODUCT)
    require(len(records) == 5 and all(name == PROBE for name, _ in records),
            "expected four synthetic trials and one lifecycle record")
    require(re.fullmatch(r"32 create/load/step/destroy cycles, process native heap delta bytes=-?\d+",
                         records[-1][1].get("lifecycle", "")), "missing lifecycle heap measurement")
    measured = records[-1][1]
    if not replay or "canvas" in measured:
        require(re.fullmatch(r"software4x ns plain=[1-9]\d*,[1-9]\d* lcd=[1-9]\d*,[1-9]\d* changed=153600",
                             measured.get("canvas", "")), "invalid Canvas timing or pixel count")
    if not replay or "blocked" in measured:
        counts = "submitted=122 skipped=120 invalid=1 posted=1"
        require(measured.get("blocked") == f"rebind={counts} invalidate={counts}",
                "incomplete stalled presenter recovery")
    outputs = set()
    workloads = []
    for i, (_, fields) in enumerate(records[:4]):
        tokens = fields.get("synthetic", "").split()
        row = dict(token.split("=", 1) for token in tokens)
        require(len(row) == len(tokens) and row.get("trial") == str(i)
                and row.get("video") == str(i in (1, 2)).lower(), f"invalid ABBA trial {i}")
        fps = float(row["fps"])
        p95, p99 = int(row["p95us"]), int(row["p99us"])
        require(math.isfinite(fps) and fps > 0 and 0 < p95 <= p99, f"invalid timings in trial {i}")
        outputs.add((int(row["output"]), int(row["machine"])))
        if replay and row.keys().isdisjoint({"workload", "arch", "ns"}):
            continue  # Early Oboe-enabled APKs have no timing provenance.
        ns = int(row["ns"])
        require(ns >= p99 * 1000 and math.isclose(fps, 120e9 / ns, rel_tol=1e-12),
                f"inconsistent 120-frame throughput in trial {i}")
        require(re.fullmatch("[0-9a-f]{64}", row["workload"]) and row["arch"] in {"arm64-v8a", "x86_64"},
                f"invalid workload or architecture in trial {i}")
        workloads.append((row["workload"], row["arch"]))
    require(len(outputs) == 1, "output or machine hash changed between trials")
    if workloads:
        require(len(workloads) == 4 and workloads[0] == workloads[3] and workloads[1] == workloads[2]
                and workloads[0][0] != workloads[1][0] and workloads[0][1] == workloads[1][1],
                "workload or architecture mismatch")
    else:
        print("Historical replay. Workload digest, architecture and elapsed ns unavailable.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("audio", type=Path)
    parser.add_argument("product", type=Path)
    parser.add_argument("--replay", action="store_true")
    args = parser.parse_args()
    try:
        verify_audio(args.audio.read_text())
        verify_product(args.product.read_text(), args.replay)
    except (KeyError, ValueError) as error:
        raise SystemExit(f"Invalid instrumentation evidence: {error}") from error
    print("Verified isolated Oboe playback, ABBA replay, lifecycle and seven product tests")
