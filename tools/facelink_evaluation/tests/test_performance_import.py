"""Converter controls for the existing Android `PerformanceRunManifest` (schema 2) aggregate.

The fixture was serialized by the production Kotlin classes (`PerformanceRunManifest` and
`CaptureCondition` with kotlinx.serialization defaults) from synthetic values, after
`PerformanceRunValidator.rejectionReasons` returned no reasons. It holds no device or face data.
"""

import datetime as _dt
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from tools.facelink_evaluation import performance_import
from tools.facelink_evaluation.performance_compare import ComparisonError, compare, planned_orders
from tools.facelink_evaluation.performance_import import ImportRefused, convert, verify_sidecar
from tools.facelink_evaluation.tests.test_performance_compare import approval, limits

DATE = _dt.date(2026, 12, 13)
FIXTURE = Path(__file__).resolve().parents[1] / "examples" / "performance" / "android-performance-run-v2.synthetic.json"


class ConvertTest(unittest.TestCase):
    def setUp(self) -> None:
        self.data = FIXTURE.read_bytes()
        self.report = convert(self.data, "synthetic", DATE)

    def test_steady_boundaries_map_to_stage_intervals_on_one_clock(self) -> None:
        source = json.loads(self.data)
        steady = source["phases"][1]["latencies"]
        intervals = self.report["intervals"]
        for boundary, name in (("ESTIMATOR_CALL_ONLY", "submit_to_inference_complete"),
                               ("SDK_PROCESS_TO_OUTPUT_READY", "inference_complete_to_postprocess_emit"),
                               ("ESTIMATOR_TO_SDK_OUTPUT_READY", "submit_to_postprocess_emit")):
            with self.subTest(boundary=boundary):
                self.assertEqual(intervals[name]["p95_ms"], steady[boundary]["p95Ms"])
                self.assertEqual(intervals[name]["count"], 60)
                self.assertEqual(intervals[name]["clock"], "android_elapsed_realtime_ns")
        self.assertEqual(intervals["input_age_at_consumer_receipt"]["status"], "not_recorded_by_source")

    def test_lane_identity_and_denominators(self) -> None:
        self.assertEqual(self.report["origin"], "imported_android_performance_run_v2")
        self.assertEqual(self.report["run"]["lane"], "offline_unpaced_replay")
        self.assertEqual(self.report["identity"]["artifact_sha256"], "5" * 64)
        self.assertEqual(self.report["identity"]["candidate_id"], None)
        self.assertEqual(self.report["unbound_identity_fields"], ["preprocessing_id", "candidate_id", "device_profile"])
        self.assertEqual((self.report["counts"]["untracked"], self.report["counts"]["failed"]), (5, 1))
        self.assertEqual(self.report["detected_conditions"], [{"condition": "processing_failure", "count": 1}])
        self.assertIsNone(self.report["rates"]["display_present_rate_hz"])
        self.assertEqual(self.report["evidence_label"], "SYNTHETIC_DRY_RUN")

    def test_thermal_phases_use_the_android_scale(self) -> None:
        thermal = self.report["sustained"]["thermal"]
        self.assertEqual((thermal["initial"], thermal["peak"], thermal["escalated"]), ("0", "1", True))

    def test_corrupted_source_is_refused(self) -> None:
        source = json.loads(self.data)
        source["phases"][1]["faceOutputs"] += 1
        with self.assertRaisesRegex(ImportRefused, "accounting"):
            convert(json.dumps(source).encode(), "synthetic", DATE)
        source = json.loads(self.data)
        source["schemaVersion"] = 3
        with self.assertRaisesRegex(ImportRefused, "schemaVersion"):
            convert(json.dumps(source).encode(), "synthetic", DATE)
        source = json.loads(self.data)
        source["frames"] = []
        with self.assertRaisesRegex(ImportRefused, "key set"):
            convert(json.dumps(source).encode(), "synthetic", DATE)

    def test_data_class_is_never_defaulted(self) -> None:
        with self.assertRaisesRegex(ImportRefused, "data class"):
            convert(self.data, "", DATE)

    def test_sidecar_hash_mismatch_is_refused(self) -> None:
        name = FIXTURE.name
        verify_sidecar(self.data, f"{hashlib.sha256(self.data).hexdigest()}  {name}\n", name)
        with self.assertRaisesRegex(ImportRefused, "does not match"):
            verify_sidecar(self.data, f"{'0' * 64}  {name}\n", name)

    def test_imported_aggregates_cannot_enter_a_paired_comparison(self) -> None:
        digest = hashlib.sha256(json.dumps(self.report).encode()).hexdigest()
        record = {"schema_version": "facelink-performance-pairing/1", "profile_id": "synthetic-profile",
                  "method": "python_random_seeded", "seed": 1,
                  "pairs": [{"repeat": 1, "order": ["candidate", "baseline"], "baseline_report_sha256": digest,
                             "candidate_report_sha256": "f" * 64}]}
        frozen = limits()
        record["pairs"][0]["order"] = planned_orders(1, 1)[0]
        with self.assertRaisesRegex(ComparisonError, "imported aggregates"):
            compare(frozen, approval(frozen), record, {digest: self.report, "f" * 64: self.report}, DATE)

    def test_cli_writes_report_and_verifies_sidecar(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            run_file = Path(folder) / FIXTURE.name
            run_file.write_bytes(self.data)
            sidecar = Path(folder) / "run.sha256"
            sidecar.write_text(f"{hashlib.sha256(self.data).hexdigest()}  {FIXTURE.name}\n", encoding="utf-8")
            out = Path(folder) / "report.json"
            args = ["--android-run", str(run_file), "--sidecar", str(sidecar), "--data-class", "synthetic",
                    "--report-out", str(out), "--analysis-date", "2026-12-13"]
            self.assertEqual(performance_import.main(args), 0)
            self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["origin"], performance_import.ORIGIN)
            sidecar.write_text(f"{'0' * 64}  {FIXTURE.name}\n", encoding="utf-8")
            self.assertEqual(performance_import.main(args), 1)


if __name__ == "__main__":
    unittest.main()
