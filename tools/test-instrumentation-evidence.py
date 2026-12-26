"""Negative controls for installed qualification output, without a connected emulator."""
import unittest

from verify_instrumentation import AUDIO, PROBE, PRODUCT, verify_audio, verify_product


def status(key, value, code):
    return f"INSTRUMENTATION_STATUS: {key}={value}\nINSTRUMENTATION_STATUS_CODE: {code}\n"


def method(name, body=""):
    return status("test", name, 1) + body + status("test", name, 0)


def trials(legacy=False):
    reports = []
    for i in range(4):
        video = i in (1, 2)
        metadata = "" if legacy else f"ns=2000000000 workload={('a' if video else 'b') * 64} arch=x86_64 "
        reports.append(status("synthetic", f"trial={i} video={str(video).lower()} fps=60.0 "
                             f"{metadata}p95us=17000 p99us=19000 output=21 machine=-8", 2))
    return "".join(reports)


CANVAS = "INSTRUMENTATION_STATUS: canvas=software4x ns plain=1,2 lcd=3,4 changed=153600\n"
COUNTS = "submitted=122 skipped=120 invalid=1 posted=1"
BLOCKED = f"INSTRUMENTATION_STATUS: blocked=rebind={COUNTS} invalidate={COUNTS}\n"
LIFECYCLE = CANVAS + BLOCKED + status("lifecycle", "32 create/load/step/destroy cycles, process native heap delta bytes=-123", 2)
EXIT = "INSTRUMENTATION_CODE: -1\n"
RUN = (method(PROBE, trials() + LIFECYCLE) + "".join(method(name) for name in PRODUCT - {PROBE})
       + "OK (7 tests)\n" + EXIT)
AUDIO_RUN = method(AUDIO, status("oboe", "synthetic interruptions only. drained=Metrics(stream=1) "
                                 "reopened=Metrics(stream=2) resumed=Metrics(stream=3)", 2)) + "OK (1 test)\n" + EXIT


class EvidenceTest(unittest.TestCase):
    def test_full_capture(self):
        verify_audio(AUDIO_RUN)
        verify_product(RUN.replace("\n", "\r\n"))
        verify_product(RUN, replay=True)

    def test_old_capture_requires_explicit_replay(self):
        old = RUN.replace(trials(), trials(legacy=True)).replace(CANVAS + BLOCKED, "")
        verify_product(old, replay=True)
        with self.assertRaises((ValueError, KeyError)):
            verify_product(old)

    def test_incomplete_audio(self):
        for bad in (AUDIO_RUN.replace("CODE: 0", "CODE: -2"), AUDIO_RUN.replace("resumed=", "missing="),
                    AUDIO_RUN.replace(EXIT, ""), AUDIO_RUN.replace(AUDIO, PROBE, 1)):
            with self.assertRaises(ValueError):
                verify_audio(bad)

    def test_incomplete_or_inconsistent_product(self):
        changes = [(CANVAS, ""), (BLOCKED, ""), ("changed=153600", "changed=0"), ("plain=1", "plain=0"),
                   ("skipped=120", "skipped=119"), ("invalidate=", "rebind="), (LIFECYCLE, ""), (trials(), ""), ("trial=1", "trial=0"), ("video=true", "video=false"),
                   ("2000000000", "2000000"), ("60.0", "nan"), ("p95us=17", "p95us=29"),
                   ("arch=x86_64", "arch=arm64-v8a"), ("machine=-8", "machine=-9"), ("output=21", "output=0"),
                   ("CODE: 0", "CODE: -2"), ("b" * 64, "a" * 64), (EXIT, ""), ("CODE: 1", "CODE: 2")]
        for original, changed in changes:
            with self.subTest(original=original), self.assertRaises((ValueError, KeyError)):
                verify_product(RUN.replace(original, changed, 1))


if __name__ == "__main__":
    unittest.main()
