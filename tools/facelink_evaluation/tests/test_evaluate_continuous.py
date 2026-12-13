"""End-to-end synthetic oracle tests for the continuous evaluator (#1037): injected failures, partitions,
the preregistration gate, evidence binding and the aggregate-only report."""

import hashlib
import json
import subprocess
import sys
import unittest
from pathlib import Path
from unittest import mock

from tools.facelink_evaluation import evaluate_continuous as ec
from tools.facelink_evaluation.evaluate_events import EvaluationError
from tools.facelink_evaluation.examples import build_synthetic_continuous_dataset as generator
from tools.facelink_evaluation.protocol import canonical_sha256
from tools.facelink_evaluation.tests.continuous_support import (
    TODAY,
    ContinuousTestCase,
    draft_v2,
    fast_protocol,
    freeze,
)

REPO = Path(__file__).resolve().parents[3]
PARTITION = "locked_qualification"


def at_all(report: dict, modality: str = "rgb") -> dict:
    """{(signal, metric): [check states]} for the whole-modality stratum."""
    return {
        (entry["signal"], entry["metric"]): [check["state"] for check in entry["checks"]]
        for entry in report["decision"]["by_modality"][modality]["strata"] if entry["stratum"] == "all"
    }


class CandidateDecisionTest(ContinuousTestCase):
    def test_constructed_better_candidate_meets_every_rule_but_synthetic_success_never_passes(self) -> None:
        protocol, approval = freeze(fast_protocol())
        report = self.run_eval(protocol, self.dataset(protocol, partition=PARTITION), PARTITION, approval,
                               ledger_entries=[])
        decision = report["decision"]
        self.assertEqual(decision["rule_outcome"], "better_on_named_targets")
        self.assertEqual(decision["outcome"], "inconclusive")
        self.assertFalse(decision["decision_eligible"])
        self.assertIn("synthetic", decision["ineligibility_reasons"][0])
        self.assertFalse(report["certification"]["certifiable_by_this_report"])
        self.assertFalse(report["human_qualification"])
        self.assertEqual(report["evidence_label"], "SYNTHETIC_DRY_RUN")

    def test_injected_failures_reject_the_candidate(self) -> None:
        protocol = fast_protocol()
        expected = {
            "stale": ("eye_aperture_left", "coverage"),
            "missing": ("eye_aperture_left", "coverage"),
            "left_right_swap": ("eye_aperture_left", "peak_amplitude_error"),
            "peak_attenuation": ("eye_aperture_left", "peak_amplitude_error"),
            "delay": ("eye_aperture_left", "mean_absolute_error"),
        }
        for failure, failing_rule in expected.items():
            with self.subTest(failure):
                manifest = self.dataset(protocol, name=failure, partition="dev", failure=failure)
                report = self.run_eval(protocol, manifest)
                self.assertEqual(report["decision"]["rule_outcome"], "reject")
                self.assertIn("failed", at_all(report)[failing_rule])

    def test_wink_leak_is_caught_in_its_task_stratum_not_hidden_in_the_average(self) -> None:
        protocol = fast_protocol()
        report = self.run_eval(protocol, self.dataset(protocol, failure="wink_leak", partition="dev"))
        modality = report["decision"]["by_modality"]["rgb"]
        self.assertEqual(report["decision"]["rule_outcome"], "reject")
        self.assertNotIn("failed", at_all(report)[("eye_aperture_right", "mean_absolute_error")])
        self.assertEqual(modality["worst_stratum"]["eye_aperture_right.mean_absolute_error"]["stratum"],
                         "task=wink_left")
        failed = {(e["stratum"], e["signal"]) for e in modality["strata"]
                  if any(c["state"] == "failed" for c in e["checks"])}
        self.assertIn(("task=wink_left", "eye_aperture_right"), failed)
        self.assertIn(("task=wink_right", "eye_aperture_left"), failed)

    def test_modalities_are_never_pooled(self) -> None:
        protocol = fast_protocol()
        report = self.run_eval(protocol, self.dataset(protocol, partition="dev", modalities=("rgb", "rgbd")))
        self.assertEqual(sorted(report["decision"]["by_modality"]), ["rgb", "rgbd"])
        self.assertEqual({entry["modality"] for entry in report["scores"]}, {"rgb", "rgbd"})
        self.assertEqual(report["counts"]["participants"], 24)
        only_rgb = self.run_eval(protocol, self.dataset(protocol, name="rgb", partition="dev"))
        self.assertEqual(only_rgb["decision"]["modalities_without_data"], ["rgbd"])

    def test_counts_are_people_sessions_and_events_with_every_input_accounted(self) -> None:
        protocol = fast_protocol()
        report = self.run_eval(protocol, self.dataset(protocol, partition="dev", failure="missing"))
        counts = report["counts"]
        self.assertEqual((counts["participants"], counts["sessions"], counts["devices"]), (12, 12, 12))
        self.assertEqual(counts["calibration_takes_not_scored"], 12)
        self.assertEqual(counts["enrollment_takes_not_scored"], 12)
        cell = report["eligibility"]["rgb"]["eye_aperture_left"]["candidate"]
        self.assertEqual(cell["eligible_reference_samples"],
                         sum(cell["unscorable"].values()) + cell["observable"] + sum(cell["unsupported"].values()))
        self.assertGreater(cell["unsupported"]["missing"], 0)
        self.assertEqual(cell["peaks"]["scored"] + cell["peaks"]["unsupported"] + cell["peaks"]["censored"], 48)
        score = next(s for s in report["scores"] if s["id"] == "rgb.eye_aperture_left.mean_absolute_error.candidate")
        self.assertEqual(score["unit"], "millimeter")
        self.assertEqual(score["independent_participants_with_denominator"], 12)


class PartitionAndGateTest(ContinuousTestCase):
    def assertRefusedBeforePayloads(self, message: str, protocol: dict, manifest: Path, partition: str = "dev",
                                    approval=None, **kwargs) -> None:
        with mock.patch.object(ec, "_read_payload", side_effect=AssertionError("payload opened")):
            with self.assertRaisesRegex(EvaluationError, message):
                self.run_eval(protocol, manifest, partition, approval, **kwargs)

    def test_partition_rules_are_enforced_before_any_payload_is_opened(self) -> None:
        protocol = fast_protocol()
        manifest = self.dataset(protocol, partition="dev")
        self.assertRefusedBeforePayloads("training data", protocol, manifest, "train")
        self.assertRefusedBeforePayloads("frozen protocol", protocol, manifest, PARTITION)
        self.assertRefusedBeforePayloads("no evaluation take", protocol, manifest, "regression")

        def leak(document):
            document["sessions"][0]["partition"] = "train"  # Its enrollment session stays in dev.
        self.assertRefusedBeforePayloads("more than one partition", protocol, self.edit_manifest(manifest, leak))

    def test_enrollment_sessions_are_never_scored(self) -> None:
        protocol = fast_protocol()
        manifest = self.dataset(protocol, partition="dev")

        def score_enrollment(document):
            enrollment = next(t for t in document["takes"] if t["role"] == "enrollment")
            evaluation = next(t for t in document["takes"] if t["role"] == "evaluation")
            evaluation["session_key"] = enrollment["session_key"]
        self.assertRefusedBeforePayloads("enrollment", protocol, self.edit_manifest(manifest, score_enrollment))

    def test_locked_partition_needs_freeze_prior_approval_and_ledger(self) -> None:
        protocol, approval = freeze(fast_protocol())
        manifest = self.dataset(protocol, partition=PARTITION)
        self.assertRefusedBeforePayloads("ledger", protocol, manifest, PARTITION, approval)
        _, late = freeze(fast_protocol(), approved_on="2026-12-14")
        self.assertRefusedBeforePayloads("approved before", protocol, manifest, PARTITION, late, ledger_entries=[])
        pinned = dict(protocol, continuous_evaluator_sha256="f" * 64)
        _, record = freeze(pinned)
        record_doc = json.loads(record)
        record_doc["protocol_sha256"] = canonical_sha256(pinned)
        self.assertRefusedBeforePayloads("not the one pinned", pinned, manifest, PARTITION,
                                         json.dumps(record_doc).encode(), ledger_entries=[])

    def test_thresholds_cannot_change_after_a_locked_result_exists(self) -> None:
        protocol, approval = freeze(fast_protocol())
        manifest = self.dataset(protocol, partition=PARTITION)
        report = self.run_eval(protocol, manifest, PARTITION, approval, ledger_entries=[])
        entry = {"protocol_id": report["protocol"]["id"], "protocol_version": report["protocol"]["version"],
                 "protocol_sha256": report["protocol"]["sha256"],
                 "decision_rules_sha256": report["protocol"]["decision_rules_sha256"],
                 "locked_payload_sha256s": report["_locked_payload_sha256s"], "evaluation_date": TODAY.isoformat(),
                 "report_sha256": "0" * 64}
        rerun = self.run_eval(protocol, manifest, PARTITION, approval, ledger_entries=[entry])
        self.assertEqual(rerun["decision"]["rule_outcome"], report["decision"]["rule_outcome"])

        loosened = fast_protocol()
        loosened["preregistration"]["targets"][0]["meaningful_improvement"] = 0.01
        loosened, loosened_approval = freeze(loosened)
        rebound = self.edit_manifest(manifest, lambda d: d.update(protocol_sha256=canonical_sha256(loosened)))
        self.assertRefusedBeforePayloads("decision rules changed", loosened, rebound, PARTITION, loosened_approval,
                                         ledger_entries=[entry])

    def test_private_data_cannot_pass_the_draft_authorization(self) -> None:
        protocol = fast_protocol()
        manifest = self.dataset(protocol, partition="dev")

        def private(document):
            document["data_class"] = "authorized_private"
            document["authorization"].update(authorization_ref="auth-1", consent_ref="consent-1",
                                             consent_version="private-v1")
        self.assertRefusedBeforePayloads("consent_version", protocol, self.edit_manifest(manifest, private))

    def test_payload_drift_units_and_clocks_are_refused(self) -> None:
        protocol = fast_protocol()
        cases = (
            (b'"millimeter"', b'"centimeter"', "conversion is refused"),
            (b'"estimate_clock_id":"synthetic-clock"', b'"estimate_clock_id":"other"', "different clocks"),
            (b'"synthetic_simulator_geometry"', b'"arkit_comparator"', "truth source"),
        )
        for index, (old, new, message) in enumerate(cases):
            manifest = self.dataset(protocol, name=f"drift{index}", partition="dev")
            document = json.loads(manifest.read_text())
            take = next(t for t in document["takes"] if t["role"] == "evaluation")
            path = manifest.parent / take["payload"]
            data = path.read_bytes().replace(old, new)
            path.write_bytes(data)
            with self.subTest(message), self.assertRaisesRegex(EvaluationError, "SHA-256"):
                self.run_eval(protocol, manifest)
            take["payload_sha256"] = hashlib.sha256(data).hexdigest()
            manifest.write_text(json.dumps(document))
            with self.subTest(message), self.assertRaisesRegex(EvaluationError, message):
                self.run_eval(protocol, manifest)


class EvidenceBindingTest(ContinuousTestCase):
    def test_report_binds_identities_and_is_aggregate_only(self) -> None:
        protocol = fast_protocol()
        manifest = self.dataset(protocol, partition="dev")
        report = self.run_eval(protocol, manifest)
        document = json.loads(manifest.read_text())
        text = json.dumps({k: v for k, v in report.items() if not k.startswith("_")})
        for session in document["sessions"]:
            for key in ("session_key", "participant_key", "device_key"):
                self.assertNotIn(session[key], text)
        for take in document["takes"]:
            self.assertNotIn(take["take_key"], text)
            self.assertNotIn(take["payload"], text)
            self.assertNotIn(take["payload_sha256"], text)
        self.assertNotIn(document["dataset_id"], text)
        self.assertEqual(report["schema_version"], "facelink-evaluation-continuous-report/1")
        self.assertEqual(report["evidence_level"], "certified_intensity")
        self.assertEqual(report["dataset"]["identity"], document["systems"]["candidate"])
        self.assertEqual(report["dataset"]["label_set_sha256"], document["label_set_sha256"])
        self.assertEqual(report["evaluator"]["sha256"], ec.continuous_evaluator_sha256())
        self.assertEqual(report["dataset"]["reference_semantics"], "constructed_synthetic_truth")
        required = {"id", "metric", "status", "unit", "independent_participants_with_denominator"}
        for score in report["scores"]:
            self.assertTrue(required <= set(score))

    def test_unrun_physical_tests_and_foreign_receipts_block_certification(self) -> None:
        protocol = fast_protocol()
        manifest = self.dataset(protocol, partition="dev")
        report = self.run_eval(protocol, manifest)
        tests = {t["id"]: t["status"] for t in report["certification"]["required_physical_tests"]}
        self.assertEqual(tests, {"independent_human_pilot": "NOT_RUN", "device_capture_latency": "NOT_RUN"})
        receipt = {"schema_version": "facelink-physical-test-receipt/1", "test_id": "device_capture_latency",
                   "status": "PASS", "candidate_identity_sha256": "0" * 64, "receipt_date": "2026-12-13",
                   "summary": "fixture"}
        foreign = self.run_eval(protocol, manifest, receipts=[json.dumps(receipt).encode()])
        latency = next(t for t in foreign["certification"]["required_physical_tests"]
                       if t["id"] == "device_capture_latency")
        self.assertEqual(latency["status"], "NOT_RUN")
        receipt["candidate_identity_sha256"] = report["binding"]["candidate_identity_sha256"]
        bound = self.run_eval(protocol, manifest, receipts=[json.dumps(receipt).encode()])
        statuses = {t["id"]: t["status"] for t in bound["certification"]["required_physical_tests"]}
        self.assertEqual(statuses["device_capture_latency"], "PASS")
        self.assertIn("physical test independent_human_pilot: NOT_RUN", bound["certification"]["blockers"])


class CliTest(ContinuousTestCase):
    def _run(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run([sys.executable, "-m", "tools.facelink_evaluation.evaluate_continuous", *args],
                              cwd=REPO, capture_output=True, text=True, check=False)

    def test_locked_run_writes_report_then_ledger_and_refuses_changed_rules(self) -> None:
        protocol, approval = freeze(fast_protocol())
        manifest = self.dataset(protocol, partition=PARTITION)
        paths = {name: self.folder / name for name in ("protocol.json", "approval.json", "ledger.json",
                                                         "report.json", "loose.json", "loose-approval.json")}
        paths["protocol.json"].write_text(json.dumps(protocol))
        paths["approval.json"].write_bytes(approval)
        common = ["--manifest", str(manifest), "--partition", PARTITION, "--evaluation-date", "2026-12-13",
                  "--locked-ledger", str(paths["ledger.json"]), "--report-out", str(paths["report.json"])]
        first = self._run("--protocol", str(paths["protocol.json"]), "--approval", str(paths["approval.json"]),
                          *common)
        self.assertEqual(first.returncode, 0, first.stderr)
        ledger = json.loads(paths["ledger.json"].read_text())
        self.assertEqual(len(ledger["entries"]), 1)
        self.assertEqual(ledger["entries"][0]["report_sha256"],
                         hashlib.sha256(paths["report.json"].read_bytes()).hexdigest())
        self.assertNotIn("_locked_payload_sha256s", json.loads(paths["report.json"].read_text()))

        loose = fast_protocol()
        loose["preregistration"]["absolute_floors"] = []
        loose, loose_approval = freeze(loose)
        paths["loose.json"].write_text(json.dumps(loose))
        paths["loose-approval.json"].write_bytes(loose_approval)
        self.edit_manifest(manifest, lambda d: d.update(protocol_sha256=canonical_sha256(loose)))
        second = self._run("--protocol", str(paths["loose.json"]), "--approval", str(paths["loose-approval.json"]),
                           *common)
        self.assertEqual(second.returncode, 1)
        self.assertIn("decision rules changed", second.stderr)
        self.assertEqual(len(json.loads(paths["ledger.json"].read_text())["entries"]), 1)

    def test_draft_protocol_dry_run_and_refusals(self) -> None:
        manifest = generator.write(self.folder / "draft", generator.build(draft_v2(), partition="dev"))
        report = self.folder / "draft-report.json"
        draft = str(Path(generator.DRAFT_V2))
        result = self._run("--protocol", draft, "--manifest", str(manifest), "--partition", "dev",
                           "--evaluation-date", "2026-12-13", "--report-out", str(report))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(report.read_text())["decision"]["outcome"], "inconclusive")
        refused = self._run("--protocol", draft, "--manifest", str(manifest), "--partition", "dev",
                            "--report-out", str(self.folder / "x.approval.json"))
        self.assertEqual(refused.returncode, 1)
        v1 = str(Path(generator.PACKAGE) / "protocols" / "face-quality-protocol-v1.json")
        wrong = self._run("--protocol", v1, "--manifest", str(manifest), "--partition", "dev",
                          "--evaluation-date", "2026-12-13", "--report-out", str(report))
        self.assertEqual(wrong.returncode, 1)
        self.assertIn("protocol/2", wrong.stderr)


if __name__ == "__main__":
    unittest.main()
