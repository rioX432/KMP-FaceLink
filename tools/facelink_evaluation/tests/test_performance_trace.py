"""Schema controls for the performance run manifest and trace: clocks, identity binding and lanes."""

import copy
import datetime as _dt
import json
import unittest

from tools.facelink_evaluation.performance_analysis import PerformanceAnalysisError, analyze
from tools.facelink_evaluation.protocol import ProtocolError
from tools.facelink_evaluation.performance_trace import (
    IncomparableClocks,
    Stamp,
    interval_ns,
    parse_trace,
    validate_run_manifest,
)
from tools.facelink_evaluation.tests.performance_synthetic import SyntheticRun, encode, manifest, stage

DATE = _dt.date(2026, 12, 13)


class IntervalTest(unittest.TestCase):
    def test_same_clock_and_epoch_subtracts(self) -> None:
        self.assertEqual(interval_ns(Stamp("a", 0, 10, 0), Stamp("a", 0, 25, 0)), 15)

    def test_different_clock_domains_are_never_subtracted(self) -> None:
        with self.assertRaises(IncomparableClocks):
            interval_ns(Stamp("a", 0, 10, 0), Stamp("b", 0, 25, 0))

    def test_different_epochs_are_never_subtracted(self) -> None:
        with self.assertRaises(IncomparableClocks):
            interval_ns(Stamp("a", 0, 10, 0), Stamp("a", 1, 25, 0))


class ManifestTest(unittest.TestCase):
    def test_synthetic_manifest_is_valid_for_every_lane(self) -> None:
        for lane in ("live_camera", "paced_replay", "offline_unpaced_replay"):
            with self.subTest(lane=lane):
                validate_run_manifest(manifest(lane=lane))

    def test_unknown_and_missing_keys_are_refused(self) -> None:
        extra = manifest()
        extra["landmarks"] = []
        with self.assertRaisesRegex(ProtocolError, "unknown key"):
            validate_run_manifest(extra)
        missing = manifest()
        del missing["detection"]
        with self.assertRaisesRegex(ProtocolError, "missing key"):
            validate_run_manifest(missing)

    def test_streaming_like_and_real_rtc_cannot_be_relabelled(self) -> None:
        value = manifest()
        value["transport"] = "real_rtc"
        with self.assertRaisesRegex(ProtocolError, "never interchangeable"):
            validate_run_manifest(value)

    def test_replay_lane_with_camera_mode_is_refused(self) -> None:
        value = manifest(lane="paced_replay")
        value["capture"]["camera_mode"] = "front_rgb"
        with self.assertRaisesRegex(ProtocolError, "contradicts lane"):
            validate_run_manifest(value)

    def test_paced_replay_requires_pacing_and_live_has_no_replay_source(self) -> None:
        value = manifest(lane="paced_replay")
        value["replay"]["pacing_rate_hz"] = None
        with self.assertRaisesRegex(ProtocolError, "pacing_rate_hz"):
            validate_run_manifest(value)
        live = manifest()
        live["replay"] = {"source_manifest_sha256": "9" * 64, "pacing_rate_hz": 30}
        with self.assertRaisesRegex(ProtocolError, "no replay source"):
            validate_run_manifest(live)

    def test_unknown_identity_or_device_values_are_refused(self) -> None:
        value = manifest()
        value["identity"]["device_profile"] = "unknown"
        with self.assertRaisesRegex(ProtocolError, "actual value"):
            validate_run_manifest(value)

    def test_clock_equivalence_requires_basis_and_refuses_chains(self) -> None:
        value = manifest()
        value["clock_domains"].append({"id": "camera_sensor", "source": "sensor timestamp", "monotonic": True,
                                       "equivalent_to": "android_elapsed_realtime_ns", "equivalence_basis": None})
        with self.assertRaisesRegex(ProtocolError, "set together"):
            validate_run_manifest(value)
        value["clock_domains"][1]["equivalence_basis"] = "documented by the platform for this device"
        validate_run_manifest(value)
        value["clock_domains"].append({"id": "third", "source": "x", "monotonic": True,
                                       "equivalent_to": "camera_sensor", "equivalence_basis": "x"})
        with self.assertRaisesRegex(ProtocolError, "chain"):
            validate_run_manifest(value)


class TraceBindingTest(unittest.TestCase):
    def setUp(self) -> None:
        self.manifest, self.records = SyntheticRun(frames=12).build()

    def _parse(self, records, header=None, run_manifest=None):
        manifest_bytes, trace_bytes = encode(run_manifest or self.manifest, records, header)
        return parse_trace(trace_bytes, validate_run_manifest(json.loads(manifest_bytes)))

    def test_clean_trace_parses(self) -> None:
        trace = self._parse(self.records)
        self.assertEqual(len(trace.stages), 12)
        self.assertEqual(trace.counters["captured_frames"], 12)

    def test_mismatched_artifact_hash_between_trace_and_manifest_is_refused(self) -> None:
        with self.assertRaisesRegex(ProtocolError, "artifact_sha256"):
            self._parse(self.records, header={"artifact_sha256": "8" * 64})
        with self.assertRaisesRegex(ProtocolError, "model_sha256"):
            self._parse(self.records, header={"model_sha256": "8" * 64})

    def test_manifest_edited_after_trace_is_refused(self) -> None:
        _, trace_bytes = encode(self.manifest, self.records)
        edited = copy.deepcopy(self.manifest)
        edited["warmup_frames"] = 0
        with self.assertRaisesRegex(ProtocolError, "canonical digest"):
            parse_trace(trace_bytes, validate_run_manifest(edited))

    def test_live_replay_mislabel_is_refused(self) -> None:
        with self.assertRaisesRegex(ProtocolError, "lane"):
            self._parse(self.records, header={"lane": "paced_replay"})
        relabelled = copy.deepcopy(self.records)
        for record in relabelled:
            if record.get("stage") == "capture":
                record["source"] = "stored_frame"
        with self.assertRaisesRegex(ProtocolError, "never relabelled"):
            self._parse(relabelled)
        replay_manifest, replay_records = SyntheticRun(frames=12, lane="paced_replay").build()
        for record in replay_records:
            if record.get("stage") == "capture":
                record["source"] = "camera"
        with self.assertRaisesRegex(ProtocolError, "never relabelled"):
            self._parse(replay_records, run_manifest=replay_manifest)

    def test_analyzer_refuses_the_same_structural_faults(self) -> None:
        manifest_bytes, trace_bytes = encode(self.manifest, self.records, {"artifact_sha256": "8" * 64})
        with self.assertRaises(PerformanceAnalysisError):
            analyze(manifest_bytes, trace_bytes, DATE)

    def test_undeclared_clock_is_refused(self) -> None:
        records = self.records + []
        records.insert(1, stage(0, "pose_evaluation", 1, clock="undeclared_clock"))
        with self.assertRaisesRegex(ProtocolError, "not a clock domain declared"):
            self._parse(records)

    def test_face_payload_keys_cannot_enter_a_trace(self) -> None:
        records = copy.deepcopy(self.records)
        records[1]["blendshapes"] = {"jawOpen": 0.5}
        with self.assertRaisesRegex(ProtocolError, "unknown key"):
            self._parse(records)
        free_text = copy.deepcopy(self.records)
        free_text[0]["detail"] = "Free text with spaces"
        with self.assertRaisesRegex(ProtocolError, "no free text"):
            self._parse(free_text)

    def test_duplicate_events_and_records_after_footer_are_refused(self) -> None:
        duplicate = self.records[:2] + [self.records[1]] + self.records[2:]
        with self.assertRaisesRegex(ProtocolError, "duplicate"):
            self._parse(duplicate)
        after = self.records + [self.records[1]]
        with self.assertRaisesRegex(ProtocolError, "after the footer"):
            self._parse(after)

    def test_non_finite_and_duplicate_json_keys_are_refused(self) -> None:
        manifest_bytes, trace_bytes = encode(self.manifest, self.records)
        broken = trace_bytes.replace(b'"t_ns": 5000000000', b'"t_ns": NaN', 1)
        with self.assertRaises(ProtocolError):
            parse_trace(broken, validate_run_manifest(json.loads(manifest_bytes)))


if __name__ == "__main__":
    unittest.main()
