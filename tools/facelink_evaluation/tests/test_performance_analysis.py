"""Fault injection and metric controls for the performance analyzer, all on constructed synthetic traces."""

import copy
import datetime as _dt
import json
import unittest

from tools.facelink_evaluation.performance_analysis import (
    TREND_WINDOWS,
    analyze,
    latency_summary,
    nearest_rank,
)
from tools.facelink_evaluation.tests.performance_synthetic import (
    BASE_NS,
    MS,
    SyntheticRun,
    encode,
    lifecycle,
    refresh_footer,
    resource,
)

DATE = _dt.date(2026, 12, 13)
PERIOD_NS = 33 * MS
# Keys that #1029's qualification assembler treats as non-aggregate. Mirrored here (that branch is
# unmerged) so a performance report stays ingestible by its aggregate-only check.
QUALIFICATION_FORBIDDEN_KEYS = frozenset({
    "participant_key", "session_key", "device_key", "take_key", "takes", "sessions", "payload", "payloads",
    "samples", "frames", "landmarks", "dataset_id", "authorization_ref", "consent_ref",
})
QUALIFICATION_IDENTITY_FIELDS = (
    "sdk_source_commit", "artifact_sha256", "model_sha256", "configuration_sha256", "preprocessing_id",
    "candidate_id", "device_profile",
)


def run(run_manifest, records):
    return analyze(*encode(run_manifest, records), DATE)


def faults(report):
    return {item["fault"]: item["count"] for item in report["integrity_faults"]}


def conditions(report):
    return {item["condition"]: item["count"] for item in report["detected_conditions"]}


def capture_ns(seq):
    return BASE_NS + seq * PERIOD_NS


class PercentileTest(unittest.TestCase):
    def test_rank_rule_matches_the_kotlin_aggregator_control(self) -> None:
        # Same values and expectations as PerformanceRunManifestTest in kmp-facelink-capture.
        summary = latency_summary([1_000_000, 2_000_000, 3_000_000, 100_000_000])
        self.assertEqual((summary["count"], summary["p50_ms"], summary["p95_ms"], summary["p99_ms"]),
                         (4, 3.0, 100.0, 100.0))
        self.assertEqual(nearest_rank(list(range(1, 101)), 95), 96)

    def test_empty_summary_has_no_numbers(self) -> None:
        self.assertEqual(latency_summary([])["p95_ms"], None)


class CleanRunTest(unittest.TestCase):
    def setUp(self) -> None:
        self.report = run(*SyntheticRun().build())

    def test_clean_run_has_no_faults_or_conditions(self) -> None:
        self.assertEqual(self.report["integrity_faults"], [])
        self.assertEqual(self.report["detected_conditions"], [])
        self.assertTrue(self.report["verdict"]["integrity_ok"])
        self.assertEqual(self.report["verdict"]["qualification"], "NOT_QUALIFIED")

    def test_denominators_exclude_warmup(self) -> None:
        counts = self.report["counts"]
        self.assertEqual((counts["captured_frames"], counts["excluded_warmup_frames"]), (60, 5))
        self.assertEqual((counts["steady_captured_frames"], counts["delivered"]), (55, 55))

    def test_stage_and_end_to_end_latencies(self) -> None:
        intervals = self.report["intervals"]
        self.assertEqual(intervals["submit_to_inference_complete"]["p95_ms"], 10.0)
        self.assertEqual(intervals["input_age_at_consumer_receipt"]["p50_ms"], 15.0)
        self.assertEqual(intervals["capture_to_render_present"]["p99_ms"], 30.0)
        self.assertEqual(intervals["input_age_at_consumer_receipt"]["max_uncertainty_ms"], 0.1)
        self.assertEqual(intervals["external_camera_to_display"]["status"], "no_events")

    def test_rates_are_reported_separately(self) -> None:
        rates = self.report["rates"]
        expected = 1e9 / PERIOD_NS
        for name in ("capture_rate_hz", "callback_result_rate_hz", "render_submit_rate_hz", "display_present_rate_hz"):
            self.assertAlmostEqual(rates[name], expected)

    def test_startup_is_measured_on_one_clock(self) -> None:
        self.assertEqual(self.report["lifecycle"]["startup"]["p50_ms"], 115.0)

    def test_report_is_ingestible_aggregate_only(self) -> None:
        def keys(value):
            if isinstance(value, dict):
                for key, item in value.items():
                    yield key, item
                    yield from keys(item)
            elif isinstance(value, list):
                for item in value:
                    yield from keys(item)

        for key, item in keys(self.report):
            self.assertFalse(key in QUALIFICATION_FORBIDDEN_KEYS and not isinstance(item, int), key)
        self.assertEqual(tuple(self.report["identity"]), QUALIFICATION_IDENTITY_FIELDS)

    def test_report_size_is_bounded_by_aggregates_not_frame_count(self) -> None:
        long_report = run(*SyntheticRun(frames=3000).build())

        def longest_list(value):
            if isinstance(value, dict):
                return max([longest_list(item) for item in value.values()] or [0])
            if isinstance(value, list):
                return max([len(value)] + [longest_list(item) for item in value])
            return 0

        self.assertLessEqual(longest_list(long_report), TREND_WINDOWS)
        self.assertEqual(set(long_report), set(self.report))
        self.assertLess(len(json.dumps(long_report)), 2 * len(json.dumps(self.report)))


class InjectedFaultTest(unittest.TestCase):
    def setUp(self) -> None:
        self.manifest, self.records = SyntheticRun().build()

    def test_queue_stall_is_detected(self) -> None:
        records = copy.deepcopy(self.records)
        blocked_until = capture_ns(20) + 250 * MS
        for record in records:
            if record.get("record") == "stage" and 20 <= record["seq"] <= 25 and record["stage"] not in (
                    "capture", "submit"):
                record["t_ns"] = max(record["t_ns"], blocked_until + (record["t_ns"] - capture_ns(record["seq"])))
        report = run(self.manifest, records)
        self.assertGreater(conditions(report).get("queue_stall", 0), 0)
        self.assertIn("queue_depth_exceeded", conditions(report))
        self.assertGreater(report["queue"]["worst_capture_to_next_output_ms"], 100)

    def test_background_pause_is_not_a_queue_stall(self) -> None:
        records = copy.deepcopy(self.records)
        pause = 2_000 * MS
        for record in records:
            if record.get("record") in ("stage", "resource") and record.get("seq", 99) >= 30:
                record["t_ns"] += pause
        records.insert(-1, lifecycle("background", capture_ns(29) + 40 * MS))
        records.insert(-1, lifecycle("foreground", capture_ns(30) + pause - 10 * MS))
        report = run(self.manifest, records)
        self.assertNotIn("queue_stall", conditions(report))
        self.assertEqual(report["lifecycle"]["resume"]["p50_ms"], 25.0)
        self.assertEqual(report["lifecycle"]["scenario_events"], {"background": 1, "foreground": 1})

    def test_frame_drop_is_detected_with_denominators(self) -> None:
        records = [r for r in self.records if not (r.get("seq") in (30, 31) and r.get("stage") not in (None, "capture"))]
        for record in records:
            if record.get("record") == "outcome" and record["seq"] in (30, 31):
                record["outcome"] = "dropped_before_submit"
                record["resolved_delegate"] = None
        report = run(self.manifest, refresh_footer(records))
        self.assertEqual(conditions(report)["frame_drop"], 2)
        self.assertEqual(report["counts"]["dropped_before_submit"], 2)
        self.assertAlmostEqual(report["counts"]["dropped_fraction"], 2 / 55)
        self.assertEqual(report["integrity_faults"], [])

    def test_platform_reported_drops_and_sequence_gaps_are_detected(self) -> None:
        records = refresh_footer([r for r in self.records if r.get("seq") != 40])
        self.assertEqual(faults(run(self.manifest, records))["sequence_gap"], 1)
        records[-1]["counters"]["platform_dropped_frames"] = 3
        self.assertEqual(conditions(run(self.manifest, records))["frame_drop"], 3)

    def test_stale_clock_epoch_is_detected(self) -> None:
        records = copy.deepcopy(self.records)
        for record in records:
            if record.get("record") == "stage" and record["seq"] == 35:
                record["epoch"] = 1
        report = run(self.manifest, records)
        self.assertGreater(faults(report)["stale_clock_epoch"], 0)

    def test_cross_epoch_frame_is_counted_not_subtracted(self) -> None:
        records = copy.deepcopy(self.records)
        for record in records:
            if record.get("record") == "stage" and record["seq"] == 10 and record["stage"] == "consumer_receipt":
                record["epoch"] = 1
        report = run(self.manifest, records)
        self.assertIn("stale_clock_epoch", faults(report))
        self.assertEqual(report["intervals"]["input_age_at_consumer_receipt"]["incomparable_pairs"], 1)
        self.assertEqual(report["intervals"]["input_age_at_consumer_receipt"]["count"], 54)

    def test_clock_regression_is_detected(self) -> None:
        records = copy.deepcopy(self.records)
        for record in records:
            if record.get("stage") == "capture" and record["seq"] == 12:
                record["t_ns"] = capture_ns(10)
        self.assertIn("clock_regression", faults(run(self.manifest, records)))

    def test_stale_out_of_order_delivery_is_detected(self) -> None:
        records = copy.deepcopy(self.records)
        for record in records:
            if record.get("stage") == "consumer_receipt" and record["seq"] == 20:
                record["t_ns"] = capture_ns(22) + 16 * MS
        report = run(self.manifest, records)
        # Receipt order becomes 21, 22, 20: one delivery is older than one already received.
        self.assertEqual(conditions(report)["stale_delivery"], 1)
        self.assertEqual(report["counts"]["stale_deliveries"], 1)

    def test_deliberate_fallback_is_detected(self) -> None:
        run_manifest = copy.deepcopy(self.manifest)
        run_manifest["delegate"].update(requested="GPU", expected_resolved="GPU")
        records = copy.deepcopy(self.records)
        records.insert(1, lifecycle("delegate_fallback", BASE_NS - 50 * MS, "gpu_to_cpu"))
        report = run(run_manifest, records)
        self.assertEqual(conditions(report)["delegate_fallback"], 61)
        self.assertEqual(report["delegate"]["observed_resolved"], {"CPU": 60})

    def test_resource_error_is_detected_and_recovery_measured(self) -> None:
        records = copy.deepcopy(self.records)
        records.insert(-1, lifecycle("resource_error", capture_ns(40) + 20 * MS, "camera_device_error"))
        report = run(self.manifest, records)
        self.assertEqual(conditions(report)["resource_error"], 1)
        self.assertEqual(report["lifecycle"]["recovery"]["p50_ms"], 28.0)
        unresolved = copy.deepcopy(self.records)
        unresolved.insert(-1, lifecycle("model_invalid", capture_ns(70)))
        self.assertEqual(conditions(run(self.manifest, unresolved))["resource_error"], 1)

    def test_missing_counters_are_faults(self) -> None:
        records = copy.deepcopy(self.records)
        del records[-1]["counters"]["consumer_receipts"]
        records[-1]["counters"]["platform_dropped_frames"] = None
        report = run(self.manifest, records)
        self.assertIn("missing_counter:consumer_receipts", faults(report))
        self.assertIn("missing_counter:platform_dropped_frames", faults(report))
        self.assertFalse(report["verdict"]["integrity_ok"])

    def test_missing_footer_is_a_fault_for_every_counter(self) -> None:
        report = run(self.manifest, self.records[:-1])
        self.assertIn("missing_footer", faults(report))
        self.assertIn("missing_counter:captured_frames", faults(report))

    def test_counter_contradiction_is_a_fault(self) -> None:
        records = copy.deepcopy(self.records)
        records[-1]["counters"]["captured_frames"] += 1
        self.assertIn("counter_mismatch:captured_frames", faults(run(self.manifest, records)))

    def test_unaccounted_frames_and_missing_stages_are_faults(self) -> None:
        records = [r for r in self.records if not (r.get("record") == "outcome" and r["seq"] == 15)]
        self.assertEqual(faults(run(self.manifest, records))["unaccounted_frames"], 1)
        records = refresh_footer([r for r in self.records if not (r.get("seq") == 16 and r.get("stage") == "submit")])
        self.assertEqual(faults(run(self.manifest, records))["missing_stage_event"], 1)

    def test_missing_required_telemetry_is_a_fault(self) -> None:
        records = copy.deepcopy(self.records)
        for record in records:
            if record.get("record") == "resource":
                record["fields"]["thermal_level"] = None
        self.assertEqual(faults(run(self.manifest, records))["missing_resource_field:thermal_level"], 6)
        records = refresh_footer([r for r in self.records if r.get("record") != "resource"])
        self.assertIn("missing_resource_samples", faults(run(self.manifest, records)))


class ClockDomainTest(unittest.TestCase):
    def _with_sensor_clock(self, basis):
        run_manifest, records = SyntheticRun().build()
        run_manifest["clock_domains"].append({
            "id": "camera_sensor", "source": "camera sensor timestamp", "monotonic": True,
            "equivalent_to": "android_elapsed_realtime_ns" if basis else None, "equivalence_basis": basis,
        })
        for record in records:
            if record.get("stage") == "capture":
                record["clock"] = "camera_sensor"
        return run(run_manifest, records)

    def test_incomparable_capture_clock_is_never_subtracted(self) -> None:
        report = self._with_sensor_clock(None)
        age = report["intervals"]["input_age_at_consumer_receipt"]
        self.assertEqual((age["status"], age["count"], age["incomparable_pairs"]),
                         ("incomparable_clock_domains", 0, 55))
        self.assertEqual(report["intervals"]["submit_to_inference_complete"]["status"], "measured")
        self.assertIn("queue_stall_not_evaluable", faults(report))

    def test_declared_equivalence_makes_the_clocks_comparable(self) -> None:
        report = self._with_sensor_clock("documented equivalence on this device")
        self.assertEqual(report["intervals"]["input_age_at_consumer_receipt"]["p95_ms"], 15.0)
        self.assertEqual(report["integrity_faults"], [])


class SemanticsTest(unittest.TestCase):
    def test_end_to_end_percentile_is_per_frame_not_a_sum_of_stage_percentiles(self) -> None:
        run_manifest, records = SyntheticRun().build()
        for record in records:
            if record.get("record") != "stage" or record["stage"] not in ("inference_complete", "postprocess_emit",
                                                                          "consumer_receipt"):
                continue
            seq, base = record["seq"], capture_ns(record["seq"])
            slow_inference = seq % 2 == 0
            offsets = {"inference_complete": 30 if slow_inference else 12,
                       "postprocess_emit": 32 if slow_inference else 14,
                       "consumer_receipt": 33 if slow_inference else 33}
            record["t_ns"] = base + offsets[record["stage"]] * MS
        report = run(run_manifest, records)
        intervals = report["intervals"]
        summed = sum(intervals[name]["p95_ms"] for name in (
            "capture_to_submit", "submit_to_inference_complete", "inference_complete_to_postprocess_emit",
            "postprocess_emit_to_consumer_receipt"))
        self.assertEqual(intervals["input_age_at_consumer_receipt"]["p95_ms"], 33.0)
        self.assertEqual(summed, 2 + 28 + 2 + 19)

    def test_render_submission_is_never_reported_as_display_rate(self) -> None:
        run_manifest, records = SyntheticRun().build()
        records = refresh_footer([r for r in records if r.get("stage") != "render_present"])
        report = run(run_manifest, records)
        self.assertIsNotNone(report["rates"]["render_submit_rate_hz"])
        self.assertIsNone(report["rates"]["display_present_rate_hz"])
        self.assertTrue(any(item.startswith("display_present_rate") for item in report["not_measured"]))

    def test_warmup_frames_do_not_enter_steady_percentiles(self) -> None:
        run_manifest, records = SyntheticRun().build()
        for record in records:
            if record.get("stage") == "consumer_receipt" and record["seq"] < 5:
                record["t_ns"] += 500 * MS
        report = run(run_manifest, records)
        self.assertEqual(report["intervals"]["input_age_at_consumer_receipt"]["max_ms"], 15.0)

    def test_memory_growth_and_thermal_escalation_trends(self) -> None:
        run_manifest, records = SyntheticRun(frames=600, memory_slope_kib_per_sample=50).build()
        levels = iter(["0"] * 20 + ["1"] * 20 + ["3"] * 20)
        for record in records:
            if record.get("record") == "resource":
                record["fields"]["thermal_level"] = next(levels)
        report = run(run_manifest, records)
        memory = report["sustained"]["memory"]["pss_kib"]
        self.assertAlmostEqual(memory["slope_per_min"], 50 / (10 * 0.033 / 60), places=3)
        self.assertLessEqual(len(memory["window_medians"]), TREND_WINDOWS)
        thermal = report["sustained"]["thermal"]
        self.assertEqual((thermal["peak"], thermal["last"], thermal["escalated"]), ("3", "3", True))
        self.assertEqual(thermal["first_escalation_after_ms"], 19 * 10 * 33.0)

    def test_resource_samples_never_carry_unknown_fields(self) -> None:
        run_manifest, records = SyntheticRun(frames=12).build()
        records.insert(1, resource(BASE_NS, 1.0, "0"))
        records[1]["fields"]["face_mesh"] = 1
        with self.assertRaises(ValueError):
            run(run_manifest, records)


if __name__ == "__main__":
    unittest.main()
