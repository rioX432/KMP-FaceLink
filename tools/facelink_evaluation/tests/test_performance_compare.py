"""Paired comparison controls: hash-bound limits, randomized order, same-device refusal and decisions."""

import copy
import datetime as _dt
import hashlib
import json
import unittest
from pathlib import Path

from tools.facelink_evaluation.performance_analysis import analyze, report_bytes
from tools.facelink_evaluation.performance_compare import (
    ComparisonError,
    compare,
    planned_orders,
    validate_limits,
)
from tools.facelink_evaluation.protocol import ProtocolError, canonical_sha256
from tools.facelink_evaluation.tests.performance_synthetic import SyntheticRun, encode

DATE = _dt.date(2026, 12, 13)
EXAMPLE_LIMITS = Path(__file__).resolve().parents[1] / "examples" / "performance" / "limits-example.unapproved.json"
SEED = 20261213


def limits(status="frozen", **overrides):
    value = {
        "schema_version": "facelink-performance-limits/1",
        "limits_id": "synthetic-limits", "limits_version": "1", "status": status,
        "profile_id": "synthetic-profile", "required_lane": "live_camera", "min_repeats": 3,
        "min_warmup_frames": 5, "min_sustained_duration_ms": 1_000, "smoke_duration_ms": 500,
        "tolerated_conditions": ["frame_drop"],
        "criteria": [
            {"metric": "intervals.input_age_at_consumer_receipt.p95_ms", "direction": "lower_is_better",
             "absolute_limit": 40, "non_inferiority_margin": 3},
            {"metric": "rates.callback_result_rate_hz", "direction": "higher_is_better",
             "absolute_limit": 25, "non_inferiority_margin": 1},
        ],
        "rationale": "synthetic test limits",
    }
    value.update(overrides)
    return value


def approval(limits_value):
    return {
        "schema_version": "facelink-performance-limits-approval/1", "limits_id": limits_value["limits_id"],
        "limits_version": limits_value["limits_version"], "limits_sha256": canonical_sha256(limits_value),
        "decision": "FREEZE_APPROVED", "approver_role": "repository_owner", "approver": "synthetic-owner",
        "approved_on": "2026-12-01",
    }


def report_for(candidate, shift_ms=0, mutate=None, repeat=1):
    run_manifest, records = SyntheticRun(candidate=candidate, latency_shift_ms=shift_ms).build()
    run_manifest["run_id"] = f"synthetic-{candidate}-{repeat}"
    if candidate != "baseline":
        run_manifest["identity"]["artifact_sha256"] = "5" * 64
    if mutate:
        mutate(run_manifest, records)
    return json.loads(report_bytes(analyze(*encode(run_manifest, records), DATE)))


def digest(report):
    return hashlib.sha256(report_bytes(report)).hexdigest()


def pairing(baselines, candidates, seed=SEED):
    orders = planned_orders(seed, len(baselines))
    return {
        "schema_version": "facelink-performance-pairing/1", "profile_id": "synthetic-profile",
        "method": "python_random_seeded", "seed": seed,
        "pairs": [{"repeat": index + 1, "order": orders[index], "baseline_report_sha256": digest(b),
                   "candidate_report_sha256": digest(c)} for index, (b, c) in enumerate(zip(baselines, candidates))],
    }


def by_sha(*reports):
    return {digest(report): report for report in reports}


class LimitsTest(unittest.TestCase):
    def test_shipped_example_limits_are_valid_but_unapproved(self) -> None:
        value = json.loads(EXAMPLE_LIMITS.read_text(encoding="utf-8"))
        validate_limits(value)
        self.assertEqual(value["status"], "draft")
        self.assertIn("UNAPPROVED", value["rationale"])
        self.assertIn("unapproved", EXAMPLE_LIMITS.name)

    def test_smoke_must_be_shorter_than_the_sustained_target(self) -> None:
        with self.assertRaisesRegex(ProtocolError, "smoke"):
            validate_limits(limits(smoke_duration_ms=1_000))

    def test_a_single_repeat_cannot_characterize_variance(self) -> None:
        with self.assertRaises(ProtocolError):
            validate_limits(limits(min_repeats=1))


class PairingTest(unittest.TestCase):
    def test_planned_order_is_deterministic(self) -> None:
        self.assertEqual(planned_orders(SEED, 6), planned_orders(SEED, 6))
        self.assertEqual({tuple(order) for order in planned_orders(SEED, 40)},
                         {("baseline", "candidate"), ("candidate", "baseline")})


class CompareTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.baselines = [report_for("baseline", repeat=repeat) for repeat in (1, 2, 3)]
        cls.candidates = [report_for("candidate", shift, repeat=shift + 1) for shift in (0, 1, 2)]

    def _compare(self, candidates=None, baselines=None, limits_value=None, approve=True, **kwargs):
        baselines = baselines or self.baselines
        candidates = candidates or self.candidates
        limits_value = limits_value or limits()
        record = approval(limits_value) if approve else None
        return compare(limits_value, record, pairing(baselines, candidates), by_sha(*baselines, *candidates), DATE,
                       **kwargs)

    def test_paired_difference_reports_variance_across_repeats(self) -> None:
        result = self._compare()
        self.assertEqual(result["decision"], "PASS")
        age = result["criteria"][0]
        self.assertEqual(age["paired_difference"]["mean"], 1.0)
        self.assertEqual(age["paired_difference"]["stdev"], 1.0)
        self.assertEqual((age["paired_difference"]["min"], age["paired_difference"]["max"]), (0.0, 2.0))
        self.assertEqual(result["pairing"]["repeats"], 3)
        self.assertFalse(result["qualification_eligible"])
        self.assertIn("synthetic data is never qualification evidence", result["qualification_blockers"])

    def test_worst_pair_beyond_the_margin_fails_non_inferiority(self) -> None:
        candidates = [report_for("candidate", shift, repeat=index) for index, shift in enumerate((0, 1, 5))]
        result = self._compare(candidates=candidates)
        self.assertEqual(result["decision"], "FAIL")
        self.assertFalse(result["criteria"][0]["non_inferiority_met"])
        self.assertTrue(result["criteria"][0]["absolute_usability_met"])

    def test_draft_limits_never_produce_a_decision(self) -> None:
        draft = limits(status="draft")
        with self.assertRaisesRegex(ComparisonError, "unapproved"):
            self._compare(limits_value=draft, approve=False)
        result = self._compare(limits_value=draft, approve=False, allow_unapproved_limits=True)
        self.assertEqual(result["decision"], "NOT_EVALUATED_UNAPPROVED_LIMITS")

    def test_limits_approval_is_hash_bound(self) -> None:
        frozen = limits()
        record = approval(frozen)
        tampered = copy.deepcopy(frozen)
        tampered["criteria"][0]["absolute_limit"] = 400
        with self.assertRaisesRegex(ComparisonError, "canonical digest"):
            compare(tampered, record, pairing(self.baselines, self.candidates),
                    by_sha(*self.baselines, *self.candidates), DATE)
        with self.assertRaisesRegex(ComparisonError, "approval record"):
            self._compare(approve=False)
        with self.assertRaisesRegex(ComparisonError, "draft limits cannot carry"):
            draft = limits(status="draft")
            compare(draft, approval(draft), pairing(self.baselines, self.candidates),
                    by_sha(*self.baselines, *self.candidates), DATE)

    def test_rearranged_run_order_is_refused(self) -> None:
        record = pairing(self.baselines, self.candidates)
        record["pairs"][0]["order"] = list(reversed(record["pairs"][0]["order"]))
        with self.assertRaisesRegex(ComparisonError, "seeded randomized order"):
            compare(limits(), approval(limits()), record, by_sha(*self.baselines, *self.candidates), DATE)

    def test_cross_device_comparison_is_refused(self) -> None:
        def other_device(run_manifest, _records):
            run_manifest["device"]["model"] = "another-model"

        candidates = [report_for("candidate", 0, other_device)] + self.candidates[1:]
        with self.assertRaisesRegex(ComparisonError, "cross-device"):
            self._compare(candidates=candidates)

    def test_missing_counter_never_passes(self) -> None:
        def drop_counter(_manifest, records):
            del records[-1]["counters"]["consumer_receipts"]

        candidates = [report_for("candidate", 0, drop_counter)] + self.candidates[1:]
        result = self._compare(candidates=candidates)
        self.assertEqual(result["decision"], "NOT_EVALUABLE")
        self.assertTrue(any("missing_counter:consumer_receipts" in item for item in result["blockers"]))

    def test_untolerated_candidate_condition_fails(self) -> None:
        def fallback(run_manifest, records):
            for record in records:
                if record.get("record") == "outcome":
                    record["resolved_delegate"] = "GPU"

        candidates = [report_for("candidate", 0, fallback)] + self.candidates[1:]
        result = self._compare(candidates=candidates)
        self.assertEqual(result["decision"], "FAIL")
        self.assertTrue(any("delegate_fallback" in item for item in result["failures"]))

    def test_short_run_keeps_the_profile_unqualified(self) -> None:
        result = self._compare(limits_value=limits(min_sustained_duration_ms=3_600_000, smoke_duration_ms=300_000))
        self.assertEqual(result["decision"], "NOT_EVALUABLE")
        self.assertTrue(any("stays unqualified" in item for item in result["blockers"]))

    def test_too_few_repeats_is_not_evaluable(self) -> None:
        result = self._compare(limits_value=limits(min_repeats=4))
        self.assertEqual(result["decision"], "NOT_EVALUABLE")

    def test_unsupplied_report_or_identical_candidate_is_refused(self) -> None:
        record = pairing(self.baselines, self.candidates)
        with self.assertRaisesRegex(ComparisonError, "not supplied"):
            compare(limits(), approval(limits()), record, by_sha(*self.baselines), DATE)
        same = [report_for("baseline", 1, repeat=repeat + 10) for repeat in range(3)]
        with self.assertRaisesRegex(ComparisonError, "candidate_id"):
            self._compare(candidates=same)

    def test_lane_must_match_the_limits(self) -> None:
        with self.assertRaisesRegex(ComparisonError, "lane"):
            self._compare(limits_value=limits(required_lane="paced_replay"))


if __name__ == "__main__":
    unittest.main()


class CliTest(unittest.TestCase):
    def test_analyze_then_compare_end_to_end(self) -> None:
        import tempfile

        from tools.facelink_evaluation import performance_analysis, performance_compare

        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            reports = []
            for arm, shift in (("baseline", 0), ("candidate", 1)):
                for repeat in (1, 2, 3):
                    run_manifest, records = SyntheticRun(candidate=arm, latency_shift_ms=shift).build()
                    run_manifest["run_id"] = f"synthetic-{arm}-{repeat}"
                    if arm == "candidate":
                        run_manifest["identity"]["artifact_sha256"] = "5" * 64
                    manifest_bytes, trace_bytes = encode(run_manifest, records)
                    (root / f"{arm}{repeat}.manifest.json").write_bytes(manifest_bytes)
                    (root / f"{arm}{repeat}.trace.jsonl").write_bytes(trace_bytes)
                    out = root / f"{arm}{repeat}.report.json"
                    self.assertEqual(performance_analysis.main([
                        "--manifest", str(root / f"{arm}{repeat}.manifest.json"),
                        "--trace", str(root / f"{arm}{repeat}.trace.jsonl"), "--report-out", str(out),
                        "--analysis-date", "2026-12-13"]), 0)
                    reports.append(json.loads(out.read_text(encoding="utf-8")))
            limits_value = limits()
            (root / "limits.json").write_text(json.dumps(limits_value), encoding="utf-8")
            (root / "approval.json").write_text(json.dumps(approval(limits_value)), encoding="utf-8")
            record = pairing(reports[:3], reports[3:])
            (root / "pairing.json").write_text(json.dumps(record), encoding="utf-8")
            report_args = []
            for path in sorted(root.glob("*.report.json")):
                report_args += ["--report", str(path)]
            out = root / "comparison.json"
            self.assertEqual(performance_compare.main([
                "compare", "--limits", str(root / "limits.json"), "--approval", str(root / "approval.json"),
                "--pairing", str(root / "pairing.json"), *report_args, "--comparison-out", str(out),
                "--comparison-date", "2026-12-13"]), 0)
            self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["decision"], "PASS")
            self.assertEqual(performance_compare.main([
                "compare", "--limits", str(root / "limits.json"), "--pairing", str(root / "pairing.json"),
                *report_args, "--comparison-out", str(out)]), 1)
