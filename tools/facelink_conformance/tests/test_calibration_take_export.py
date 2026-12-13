"""The Kotlin calibration-take exporter's golden output must satisfy the replay contract.

The golden lives in the Kotlin common test (ObservationReplayExportTest), which asserts that the
production exporter emits exactly these lines. This test reads the same block and validates it
with the contract parser, so neither side can drift without the other failing.
"""

import json
import re
import unittest
from pathlib import Path

from tools.facelink_conformance.replay_contract import CHANNEL_SET, parse_replay_bytes

ROOT = Path(__file__).resolve().parents[3]
KOTLIN_TEST = (
    ROOT
    / "kmp-facelink-capture/src/commonTest/kotlin/io/github/kmpfacelink/capture/ObservationReplayExportTest.kt"
)
GOLDEN = re.compile(r'// GOLDEN-BEGIN\n\s*const val GOLDEN_JSONL = """\n(.*?)"""\n\s*// GOLDEN-END', re.S)


def golden_bytes() -> bytes:
    match = GOLDEN.search(KOTLIN_TEST.read_text(encoding="utf-8"))
    if match is None:
        raise AssertionError("golden block not found in the Kotlin export test")
    return match.group(1).encode("utf-8")


class CalibrationTakeExportTest(unittest.TestCase):
    def test_golden_is_a_valid_baseline_replay_input(self) -> None:
        replay = parse_replay_bytes(golden_bytes())

        self.assertEqual("COEFFICIENT_ONLY_SYNTHETIC", replay.header["input_kind"])
        self.assertTrue(replay.header["synthetic"])
        self.assertEqual("BASELINE", replay.header["processing"]["mode"])
        self.assertEqual("NONE", replay.header["processing"]["temporal"]["algorithm"])
        self.assertEqual(4, len(replay.frames))

    def test_golden_frames_are_sparse_and_drop_the_mediapipe_neutral_category(self) -> None:
        replay = parse_replay_bytes(golden_bytes())

        tracking = [frame for frame in replay.frames if frame["is_tracking"]]
        lost = [frame for frame in replay.frames if not frame["is_tracking"]]
        self.assertEqual(2, len(tracking))
        for frame in lost:
            self.assertEqual({}, frame["blend_shapes"])
        for frame in tracking:
            names = set(frame["blend_shapes"])
            self.assertNotIn("_neutral", names)
            self.assertNotIn("tongueOut", names)
            self.assertEqual(CHANNEL_SET - {"tongueOut"}, names)

    def test_golden_keeps_capture_clock_and_stream_order(self) -> None:
        lines = [json.loads(line) for line in golden_bytes().decode("utf-8").splitlines()]
        frames = lines[1:]

        self.assertEqual(["1", "2", "3", "4"], [frame["observation_sequence"] for frame in frames])
        self.assertEqual(["1000", "1033", "1066", "1099"], [frame["timestamp_ms"] for frame in frames])


if __name__ == "__main__":
    unittest.main()
