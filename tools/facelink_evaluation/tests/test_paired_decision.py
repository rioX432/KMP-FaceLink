"""Paired statistics, independence, decision rules and the locked-partition ledger (#1037)."""

import unittest

from tools.facelink_evaluation import paired_decision as pd
from tools.facelink_evaluation.cluster_bootstrap import percentile_interval
from tools.facelink_evaluation.continuous_metrics import SignalTakeResult

STATISTICS = {"replicates": 1000, "seed": 7, "confidence_level": 0.95, "quantile_method": "hyndman_fan_type7",
              "minimum_independent_participants": 3}


def take(error: float, samples: int = 10, scorable_missing: int = 0, latency: int = 30,
         jitter: float = 0.0) -> SignalTakeResult:
    result = SignalTakeResult()
    result.eligible = samples + scorable_missing
    result.observable = samples
    result.unsupported["missing"] = scorable_missing
    result.absolute_error_sum = error * samples
    result.latencies_ms = [latency] * samples
    result.jitter_square_sum, result.jitter_pairs = jitter * jitter * samples, samples
    return result


def row(participant: str, system: str, result: SignalTakeResult, lighting: str = "bright",
        task: str = "blink") -> pd.Row:
    return pd.Row(participant, "rgb", {"lighting": lighting}, task, "eye", system, result)


def paired_rows(candidate_errors, baseline_errors, **kwargs) -> list:
    rows = []
    for index, (c, b) in enumerate(zip(candidate_errors, baseline_errors)):
        rows += [row(f"P{index}", "candidate", take(c, **kwargs)), row(f"P{index}", "baseline", take(b))]
    return rows


class PairedStatisticsTest(unittest.TestCase):
    def test_paired_improvement_is_the_participant_mean_with_the_cluster_bootstrap(self) -> None:
        rows = paired_rows([0.2, 0.3, 0.4, 0.1], [0.5, 0.5, 0.5, 0.5])
        summary = pd.paired_improvement(rows, "eye", "mean_absolute_error", STATISTICS, 10)
        self.assertEqual(summary["status"], pd.ESTIMATED)
        self.assertAlmostEqual(summary["estimate"], 0.25)
        improvements = [-(error - 0.5) for error in (0.2, 0.3, 0.4, 0.1)]
        expected = percentile_interval(improvements, lambda v: sum(v) / len(v), 1000, 7, 0.95)
        low, high = summary["confidence_interval"]["low"], summary["confidence_interval"]["high"]
        # Same clusters (sorted by participant), same seed, same production bootstrap.
        self.assertEqual((low, high), expected)
        self.assertEqual(summary["independent_participants_with_denominator"], 4)

    def test_higher_is_better_metrics_flip_the_sign(self) -> None:
        rows = []
        for index in range(3):
            rows += [row(f"P{index}", "candidate", take(0.1, samples=8, scorable_missing=2)),
                     row(f"P{index}", "baseline", take(0.1, samples=10))]
        summary = pd.paired_improvement(rows, "eye", "coverage", STATISTICS, 10)
        self.assertAlmostEqual(summary["estimate"], -0.2)  # Candidate covers 0.8, baseline 1.0.

    def test_consecutive_frames_and_takes_never_add_independent_units(self) -> None:
        few = paired_rows([0.2, 0.3, 0.4], [0.5, 0.5, 0.5])
        many = paired_rows([0.2, 0.3, 0.4], [0.5, 0.5, 0.5], samples=10_000) * 5
        a = pd.paired_improvement(few, "eye", "mean_absolute_error", STATISTICS, 10)
        b = pd.paired_improvement(many, "eye", "mean_absolute_error", STATISTICS, 10)
        self.assertEqual(a["independent_participants_with_denominator"], 3)
        self.assertEqual(b["independent_participants_with_denominator"], 3)
        self.assertAlmostEqual(a["estimate"], b["estimate"])

    def test_small_n_is_refused_and_unpaired_participants_are_counted(self) -> None:
        rows = paired_rows([0.2, 0.3], [0.5, 0.5]) + [row("P9", "baseline", take(0.5))]
        summary = pd.paired_improvement(rows, "eye", "mean_absolute_error", STATISTICS, 10)
        self.assertEqual(summary["status"], pd.INSUFFICIENT)
        self.assertIsNone(summary["estimate"])
        self.assertEqual(summary["participants_without_pair"], 1)

    def test_jitter_is_compared_only_at_matched_latency(self) -> None:
        rows = []
        for index in range(3):
            rows += [row(f"P{index}", "candidate", take(0.1, latency=120, jitter=0.01)),
                     row(f"P{index}", "baseline", take(0.1, latency=30, jitter=0.2))]
        smoothed = pd.paired_improvement(rows, "eye", "jitter_rms", STATISTICS, 10)
        self.assertEqual(smoothed["status"], pd.LATENCY_NOT_MATCHED)
        self.assertEqual(smoothed["median_latency_ms"], {"candidate": 120.0, "baseline": 30.0})
        matched = pd.paired_improvement(rows, "eye", "jitter_rms", STATISTICS, 100)
        self.assertEqual(matched["status"], pd.ESTIMATED)
        self.assertAlmostEqual(matched["estimate"], 0.19)


class DecisionRuleTest(unittest.TestCase):
    RULES = {
        "targets": [{"signal": "eye", "metric": "mean_absolute_error", "meaningful_improvement": 0.1,
                     "non_inferiority_margin": 0.05}],
        "required": [{"signal": "eye", "metric": "coverage", "non_inferiority_margin": 0.02}],
        "absolute_floors": [{"signal": "eye", "metric": "coverage", "comparator": ">=", "value": 0.9}],
        "require_all_strata_sufficient": True,
    }

    def outcome(self, rows, rules=None) -> dict:
        return pd.evaluate_modality(rows, rules or self.RULES, ["lighting"], STATISTICS, 10)

    def rows(self, candidate, baseline, missing=0):
        rows = []
        for index, (c, b) in enumerate(zip(candidate, baseline)):
            lighting = "bright" if index % 2 else "dim"
            rows += [row(f"P{index}", "candidate", take(c, scorable_missing=missing), lighting),
                     row(f"P{index}", "baseline", take(b), lighting)]
        return rows

    def test_better_on_named_target_without_worsening(self) -> None:
        result = self.outcome(self.rows([0.2] * 6, [0.5] * 6))
        self.assertEqual(result["rule_outcome"], pd.BETTER)
        self.assertEqual(result["worst_stratum"]["eye.mean_absolute_error"]["estimate"], 0.3)

    def test_clearly_worse_target_rejects(self) -> None:
        self.assertEqual(self.outcome(self.rows([0.9] * 6, [0.5] * 6))["rule_outcome"], pd.REJECT)

    def test_target_gain_does_not_hide_a_required_regression(self) -> None:
        result = self.outcome(self.rows([0.2] * 6, [0.5] * 6, missing=5))  # Coverage 10/15.
        self.assertEqual(result["rule_outcome"], pd.REJECT)

    def test_improvement_below_the_meaningful_margin_is_inconclusive(self) -> None:
        result = self.outcome(self.rows([0.45] * 6, [0.5] * 6))
        self.assertEqual(result["rule_outcome"], pd.INCONCLUSIVE)

    def test_insufficient_stratum_is_inconclusive_when_strata_are_required(self) -> None:
        rows = self.rows([0.2] * 6, [0.5] * 6)
        rows = [r for r in rows if not (r.conditions["lighting"] == "dim" and r.participant in ("P0", "P2"))]
        result = self.outcome(rows)
        self.assertEqual(result["insufficient_strata"], ["lighting=dim"])
        self.assertEqual(result["rule_outcome"], pd.INCONCLUSIVE)
        relaxed = dict(self.RULES, require_all_strata_sufficient=False)
        self.assertEqual(self.outcome(rows, relaxed)["rule_outcome"], pd.BETTER)

    def test_synthetic_or_ineligible_success_can_never_pass(self) -> None:
        ineligible = pd.combine_outcomes({"rgb": pd.BETTER}, False, ["synthetic data"])
        self.assertEqual((ineligible["rule_outcome"], ineligible["outcome"]), (pd.BETTER, pd.INCONCLUSIVE))
        self.assertEqual(pd.combine_outcomes({"rgb": pd.BETTER}, True, [])["outcome"], pd.BETTER)
        self.assertEqual(pd.combine_outcomes({"rgb": pd.REJECT}, False, ["x"])["outcome"], pd.REJECT)
        mixed = pd.combine_outcomes({"rgb": pd.BETTER, "rgbd": pd.INCONCLUSIVE}, True, [])
        self.assertEqual(mixed["outcome"], pd.INCONCLUSIVE)
        self.assertEqual(pd.combine_outcomes({}, True, [])["outcome"], pd.INCONCLUSIVE)

    def test_classification_boundaries(self) -> None:
        def summary(low, high):
            return {"status": pd.ESTIMATED, "confidence_interval": {"low": low, "high": high}}
        self.assertEqual(pd.classify_improvement(summary(0.1, 0.3), 0.1, -0.05), "met")
        self.assertEqual(pd.classify_improvement(summary(0.09, 0.3), 0.1, -0.05), "inconclusive")
        self.assertEqual(pd.classify_improvement(summary(-0.3, -0.06), 0.1, -0.05), "failed")
        self.assertEqual(pd.classify_improvement(summary(-0.05, 0.1), -0.05, -0.05), "inconclusive")
        self.assertEqual(pd.classify_improvement({"status": pd.INSUFFICIENT}, 0.1, 0.0), "insufficient")
        self.assertEqual(pd.classify_floor(summary(0.9, 0.95), ">=", 0.9), "met")
        self.assertEqual(pd.classify_floor(summary(0.7, 0.89), ">=", 0.9), "failed")
        self.assertEqual(pd.classify_floor(summary(0.5, 1.2), "<=", 1.0), "inconclusive")


class LedgerGateTest(unittest.TestCase):
    ENTRY = {"protocol_id": "p", "protocol_version": "2", "protocol_sha256": "a" * 64,
             "decision_rules_sha256": "b" * 64, "locked_payload_sha256s": ["1" * 64, "2" * 64],
             "evaluation_date": "2026-12-13", "report_sha256": "c" * 64}

    def test_changed_thresholds_after_a_locked_result_are_refused(self) -> None:
        entries = pd.validate_ledger({"schema_version": pd.LEDGER_SCHEMA, "entries": [self.ENTRY]})
        pd.check_ledger(entries, "a" * 64, "b" * 64, ["2" * 64])  # Same rules and protocol: rerun allowed.
        with self.assertRaisesRegex(pd.GateError, "decision rules changed"):
            pd.check_ledger(entries, "d" * 64, "e" * 64, ["2" * 64, "3" * 64])
        with self.assertRaisesRegex(pd.GateError, "another protocol"):
            pd.check_ledger(entries, "d" * 64, "b" * 64, ["1" * 64])
        pd.check_ledger(entries, "d" * 64, "e" * 64, ["9" * 64])  # A fresh locked partition is independent.

    def test_malformed_ledgers_are_refused(self) -> None:
        for value in ({}, {"schema_version": "x", "entries": []},
                      {"schema_version": pd.LEDGER_SCHEMA, "entries": [{"protocol_id": "p"}]}):
            with self.subTest(value=value), self.assertRaises(pd.GateError):
                pd.validate_ledger(value)


if __name__ == "__main__":
    unittest.main()
