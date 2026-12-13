"""Synthetic controls for the protocol-bound event evaluator (Q07 / #997).

Every timeline here is a hand-built change-point trace; no private path, recording or dataset is used.
"""

import copy
import datetime as dt
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from tools.facelink_evaluation import evaluate_events
from tools.facelink_evaluation.evaluate_events import EvaluationError, evaluate, evaluator_sha256
from tools.facelink_evaluation.protocol import canonical_sha256

PACKAGE = Path(__file__).resolve().parents[1]
EXAMPLE_PROTOCOL = PACKAGE / "protocols" / "face-quality-protocol-v1.json"
EXAMPLE_MANIFEST = PACKAGE / "examples" / "synthetic_dataset" / "manifest.json"
TODAY = dt.date(2026, 12, 12)
READ_PAYLOAD = "tools.facelink_evaluation.evaluate_events._read_payload"

# Change-point traces: [timestamp_ms, value, state].
OPEN = [[0, 0.0, "observed"]]
EST_OPEN = [[0, 0.1, "observed"]]
HELD_REF = [[0, 0.0, "observed"], [100, 1.0, "observed"], [600, 0.0, "observed"]]


def _score(name, metric, unit, numerator, denominator, aggregation, breakdown=()):
    return {
        "id": name, "event": "closure", "metric": metric, "unit": unit, "numerator": numerator,
        "denominator": denominator, "aggregation": aggregation,
        "confidence_interval": {"method": "participant_cluster_percentile_bootstrap"}, "breakdown": list(breakdown),
    }


def make_protocol(recall="pooled_ratio", tolerance=50, **missing) -> dict:
    return {
        "schema_version": "facelink-evaluation-protocol/1",
        "protocol_id": "unit-test-protocol",
        "protocol_version": "0.0.1-test",
        "status": "draft",
        "title": "Unit-test protocol",
        "tasks": [
            {"id": "pos", "description": "positive task"},
            {"id": "neg", "description": "named negative task"},
            {"id": "unscored", "description": "task with no event"},
        ],
        "events": [{
            "id": "closure", "description": "closure", "channel": "eye", "activation_threshold": 0.5,
            "match_tolerance_ms": tolerance, "positive_tasks": ["pos"], "negative_tasks": ["neg"],
        }],
        "scores": [
            _score("recall", "event_recall", "fraction", "matched_reference_events", "scored_reference_events",
                   recall, ("task",)),
            _score("fa", "false_activations_per_hour", "activations_per_hour", "false_activations",
                   "negative_exposure_hours", "pooled_ratio", ("task",)),
            _score("onset", "onset_error_ms", "milliseconds", "absolute_onset_error_ms", "matched_event_pairs",
                   "pooled_median_absolute"),
            _score("offset", "offset_error_ms", "milliseconds", "absolute_offset_error_ms", "matched_event_pairs",
                   "pooled_median_absolute"),
            _score("availability", "availability", "fraction", "estimate_available_ms", "reference_eligible_ms",
                   "pooled_ratio"),
        ],
        "missing_data": {
            "estimate_unavailable_during_reference_event": missing.get("event", "count_as_miss"),
            "negative_exposure": missing.get("exposure", "estimate_observed"),
            "reference_unobservable": "exclude_and_report",
            "not_ready": "unavailable_reported_separately",
            "censored_reference_events": "exclude_and_report",
        },
        "statistics": {
            "cluster_unit": "participant", "interval": "percentile", "quantile_method": "hyndman_fan_type7",
            "replicates": 1000, "seed": 1, "confidence_level": 0.95, "minimum_independent_participants": 2,
        },
        "splits": {
            "disjoint_units": ["participant", "session", "device"], "scored_split": "evaluation",
            "calibration_takes_scored": False, "frame_level_random_split": False, "pilot_use": "procedure only",
        },
        "authorization": {
            "consent_versions": ["synthetic-v1", "private-consent-v1"], "allowed_execution": ["local_only"],
            "max_retention_days": 365, "data_classes": ["synthetic", "authorized_private"],
            "authorized_private_requires_frozen_protocol": True,
            "physical_participant_work_requires_separate_owner_authorization": True,
            "raw_biometrics_in_git_or_hosted_ci": False,
        },
        "reference_policy": {
            "accepted_sources": ["synthetic_construction", "arkit_comparator"], "arkit_is_ground_truth": False,
        },
        "identity_fields": ["sdk_source_commit", "model_sha256", "configuration_sha256", "preprocessing_id"],
        "runtime": {"minimum_python": "3.10", "third_party_dependencies": []},
        "evaluator_sha256": None,
        "goals": [],
        "stop_criteria": ["stop on insufficient evidence"],
    }


def freeze(protocol: dict) -> tuple[dict, bytes]:
    """Act as the repository owner in a test fixture: pin the evaluator and write a matching record."""
    protocol = copy.deepcopy(protocol)
    protocol["status"] = "frozen"
    protocol["evaluator_sha256"] = evaluator_sha256()
    approval = {
        "schema_version": "facelink-evaluation-protocol-approval/1", "protocol_id": protocol["protocol_id"],
        "protocol_version": protocol["protocol_version"], "protocol_sha256": canonical_sha256(protocol),
        "decision": "FREEZE_APPROVED", "approver_role": "repository_owner", "approver": "fixture-owner",
        "approved_on": "2026-12-12",
    }
    return protocol, json.dumps(approval).encode()


class Dataset:
    def __init__(self, folder: Path, protocol: dict, data_class: str = "synthetic") -> None:
        self.folder, self.protocol, self.data_class = folder, protocol, data_class
        self.sessions: dict[str, dict] = {}
        self.takes: list[dict] = []
        synthetic = data_class == "synthetic"
        self.authorization = {
            "authorization_ref": "synthetic:none" if synthetic else "authorization-0001",
            "consent_ref": "synthetic:none" if synthetic else "consent-0001",
            "consent_version": "synthetic-v1" if synthetic else "private-consent-v1",
            "access_scope": "unit test", "retention_until": "2027-06-01", "execution": "local_only",
        }
        self.extra: dict = {}

    def take(self, participant, task, reference, estimate, end=1000, role="evaluation", split="evaluation",
             device=None, clocks=("clk", "clk"), payload_extra=None, estimate_end=None) -> None:
        session = f"S-{participant}-{split}"
        self.sessions.setdefault(session, {
            "session_key": session, "participant_key": participant,
            "device_key": device or f"D-{participant}", "split": split,
        })
        take_key = f"T-{participant}-{split}-{task}-{len(self.takes)}"
        reference = copy.deepcopy(reference)
        first = reference[0] if reference else None
        if first and first[2] == "observed" and type(first[1]) is float and first[1] < 0.25:
            # A distinct sub-threshold value keeps payload digests unique, as real recordings are.
            first[1] = round(len(self.takes) * 1e-4, 6)
        if task == "unscored":
            end += len(self.takes)  # Never opened; the length only keeps its digest unique.
        payload = {
            "schema_version": "facelink-evaluation-take/1", "synthetic": self.data_class == "synthetic",
            "reference_clock_id": clocks[0], "estimate_clock_id": clocks[1], "reference_end_ms": end,
            "estimate_end_ms": end if estimate_end is None else estimate_end,
            "channels": {"eye": {"reference": reference, "estimate": estimate}} if task != "unscored" else {},
            **(payload_extra or {}),
        }
        data = json.dumps(payload).encode()
        name = f"{take_key}.json"
        (self.folder / name).write_bytes(data)
        self.takes.append({
            "take_key": take_key, "session_key": session, "task_id": task, "role": role, "payload": name,
            "payload_sha256": hashlib.sha256(data).hexdigest(),
        })

    def write(self, protocol: dict | None = None, **overrides) -> Path:
        manifest = {
            "schema_version": "facelink-evaluation-dataset/1", "dataset_id": "unit-test-dataset",
            "data_class": self.data_class, "purpose": "independent_quality_evaluation",
            "protocol_sha256": canonical_sha256(protocol or self.protocol),
            "reference_source": "synthetic_construction", "authorization": dict(self.authorization),
            "identity": {
                "sdk_source_commit": "c", "model_sha256": "m", "configuration_sha256": "k", "preprocessing_id": "p",
            },
            "sessions": list(self.sessions.values()), "takes": self.takes,
        }
        manifest.update(overrides)
        path = self.folder / "manifest.json"
        path.write_text(json.dumps(manifest))
        return path


def run(protocol: dict, manifest: Path, approval: bytes | None = None, **kwargs) -> dict:
    return evaluate(json.dumps(protocol).encode(), manifest, approval, kwargs.pop("today", TODAY), **kwargs)


def scores(report: dict) -> dict:
    return {entry["id"]: entry for entry in report["scores"]}


class EvaluatorTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.folder = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def dataset(self, protocol: dict | None = None, data_class: str = "synthetic") -> Dataset:
        return Dataset(self.folder, protocol or make_protocol(), data_class)


class TimelineScoresTest(EvaluatorTestCase):
    def test_no_events_gives_undefined_recall_and_a_zero_rate_with_exposure(self) -> None:
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "neg", OPEN, EST_OPEN)
        result = scores(run(data.protocol, data.write()))
        self.assertEqual(result["recall"]["status"], "undefined_zero_denominator")
        self.assertIsNone(result["recall"]["estimate"])
        self.assertEqual(result["fa"]["status"], "estimated")
        self.assertEqual(result["fa"]["estimate"], 0.0)
        self.assertAlmostEqual(result["fa"]["denominator_total"], 2000 / 3_600_000)
        self.assertEqual(result["onset"]["status"], "undefined_zero_denominator")

    def test_one_held_event(self) -> None:
        data = self.dataset()
        estimate = [[0, 0.1, "observed"], [120, 0.9, "observed"], [600, 0.1, "observed"]]
        for participant in ("A", "B"):
            data.take(participant, "pos", HELD_REF, estimate)
        result = scores(run(data.protocol, data.write()))
        self.assertEqual((result["recall"]["estimate"], result["recall"]["numerator_total"]), (1.0, 2))
        self.assertEqual(result["recall"]["confidence_interval"]["low"], 1.0)
        self.assertEqual(result["onset"]["estimate"], 20.0)
        self.assertEqual(result["offset"]["estimate"], 0.0)
        self.assertEqual(result["fa"]["estimate"], 0.0)
        self.assertAlmostEqual(result["fa"]["denominator_total"], 1000 / 3_600_000)  # 2 x 500 ms negatives.
        self.assertEqual(result["availability"]["estimate"], 1.0)

    def test_repeated_bursts_are_matched_one_to_one(self) -> None:
        reference = [[0, 0.0, "observed"]]
        estimate = [[0, 0.1, "observed"]]
        for onset in (100, 200, 300):
            reference += [[onset, 1.0, "observed"], [onset + 50, 0.0, "observed"]]
            estimate += [[onset, 0.9, "observed"], [onset + 50, 0.1, "observed"]]
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "pos", reference, estimate)
        result = scores(run(data.protocol, data.write()))
        self.assertEqual((result["recall"]["numerator_total"], result["recall"]["denominator_total"]), (6, 6))
        self.assertEqual(result["fa"]["numerator_total"], 0)

    def test_duplicated_detections_split_into_duplicates_and_false_activations(self) -> None:
        reference = [[0, 0.0, "observed"], [100, 1.0, "observed"], [500, 0.0, "observed"]]
        estimate = [
            [0, 0.1, "observed"], [100, 0.9, "observed"], [200, 0.1, "observed"], [300, 0.9, "observed"],
            [400, 0.1, "observed"], [700, 0.9, "observed"], [800, 0.1, "observed"],
        ]
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "pos", reference, estimate)
        report = run(data.protocol, data.write())
        result = scores(report)
        self.assertEqual(result["recall"]["estimate"], 1.0)
        # Onset 300 lies inside the reference event (duplicate); onset 700 is a false activation.
        self.assertEqual(result["fa"]["numerator_total"], 2)
        self.assertAlmostEqual(result["fa"]["estimate"], 3_600_000 / 600)
        self.assertEqual(result["offset"]["estimate"], 300.0)
        accounting = report["availability_accounting"]["closure"]
        self.assertEqual(accounting["unmatched_estimates_outside_negative_exposure"], 2)

    def test_matching_window_boundary_is_inclusive(self) -> None:
        data = self.dataset()
        data.take("A", "pos", HELD_REF, [[0, 0.1, "observed"], [150, 0.9, "observed"], [600, 0.1, "observed"]])
        data.take("B", "pos", HELD_REF, [[0, 0.1, "observed"], [151, 0.9, "observed"], [600, 0.1, "observed"]])
        report = run(data.protocol, data.write())
        result = scores(report)
        self.assertEqual(result["recall"]["estimate"], 0.5)
        self.assertEqual(
            (result["recall"]["confidence_interval"]["low"], result["recall"]["confidence_interval"]["high"]),
            (0.0, 1.0),
        )
        self.assertEqual(result["fa"]["numerator_total"], 0)  # The late onset is inside the reference event.
        self.assertEqual(report["availability_accounting"]["closure"]["unmatched_estimates_outside_negative_exposure"], 1)

    def test_pooled_and_participant_weighted_recall_differ_in_closed_form(self) -> None:
        reference = [[0, 0.0, "observed"]]
        for onset in (100, 300, 500):
            reference += [[onset, 1.0, "observed"], [onset + 50, 0.0, "observed"]]
        partial = [[0, 0.1, "observed"], [100, 0.9, "observed"], [150, 0.1, "observed"]]
        expected = {"pooled_ratio": 2 / 4, "participant_mean": (1 + 1 / 3) / 2}
        for aggregation, value in expected.items():
            protocol = make_protocol(recall=aggregation)
            data = self.dataset(protocol)
            data.take("A", "pos", HELD_REF, [[0, 0.1, "observed"], [100, 0.9, "observed"], [600, 0.1, "observed"]])
            data.take("B", "pos", reference, partial)
            with self.subTest(aggregation=aggregation):
                self.assertAlmostEqual(scores(run(protocol, data.write()))["recall"]["estimate"], value)

    def test_task_breakdown_reports_each_condition(self) -> None:
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "pos", HELD_REF, [[0, 0.1, "observed"], [100, 0.9, "observed"], [600, 0.1, "observed"]])
            data.take(participant, "neg", OPEN, [[0, 0.1, "observed"], [400, 0.9, "observed"], [450, 0.1, "observed"]])
        fa = scores(run(data.protocol, data.write()))["fa"]
        self.assertEqual(set(fa["by_task"]), {"neg", "pos"})
        self.assertAlmostEqual(fa["by_task"]["neg"]["estimate"], 3_600_000 / 1000)
        self.assertEqual(fa["by_task"]["pos"]["estimate"], 0.0)


class MissingDataTest(EvaluatorTestCase):
    # Reference event [100, 300); estimate missing [150, 250), not ready [500, 600), spike at 800.
    ESTIMATE = [
        [0, 0.1, "observed"], [150, None, "missing"], [250, 0.1, "observed"], [500, None, "not_ready"],
        [600, 0.1, "observed"], [800, 0.9, "observed"], [850, 0.1, "observed"],
    ]
    REFERENCE = [[0, 0.0, "observed"], [100, 1.0, "observed"], [300, 0.0, "observed"]]

    def _run(self, **policy) -> dict:
        protocol = make_protocol(**policy)
        data = self.dataset(protocol)
        for participant in ("A", "B"):
            data.take(participant, "pos", self.REFERENCE, self.ESTIMATE)
        return run(protocol, data.write())

    def test_count_as_miss_keeps_the_event_in_the_denominator(self) -> None:
        report = self._run(event="count_as_miss")
        result = scores(report)
        self.assertEqual((result["recall"]["numerator_total"], result["recall"]["denominator_total"]), (0, 2))
        self.assertEqual(result["recall"]["estimate"], 0.0)
        accounting = report["availability_accounting"]["closure"]
        self.assertEqual(accounting["estimate_missing_ms"], 200)
        self.assertEqual(accounting["estimate_not_ready_ms"], 200)
        self.assertEqual(accounting["reference_events_excluded_for_unavailable_estimate"], 0)
        self.assertAlmostEqual(result["availability"]["estimate"], 0.8)

    def test_exclude_and_count_removes_and_reports_the_event(self) -> None:
        report = self._run(event="exclude_and_count")
        result = scores(report)
        self.assertEqual(result["recall"]["status"], "undefined_zero_denominator")
        self.assertEqual(report["availability_accounting"]["closure"]["reference_events_excluded_for_unavailable_estimate"], 2)

    def test_negative_exposure_denominator_follows_the_protocol(self) -> None:
        observed = scores(self._run(exposure="estimate_observed"))["fa"]
        eligible = scores(self._run(exposure="reference_eligible"))["fa"]
        self.assertAlmostEqual(observed["estimate"], 3_600_000 / 700)
        self.assertAlmostEqual(eligible["estimate"], 3_600_000 / 800)

    def test_exclusion_uses_half_open_event_intervals(self) -> None:
        estimate = [[0, 0.1, "observed"], [100, 0.9, "observed"], [300, None, "missing"], [400, 0.1, "observed"]]
        protocol = make_protocol(event="exclude_and_count")
        data = self.dataset(protocol)
        for participant in ("A", "B"):
            data.take(participant, "pos", self.REFERENCE, estimate)
        report = run(protocol, data.write())
        self.assertEqual(report["availability_accounting"]["closure"]["reference_events_excluded_for_unavailable_estimate"], 0)
        self.assertEqual(scores(report)["recall"]["estimate"], 0.0)  # The censored estimate is still a miss.

    def test_zero_negative_exposure_is_undefined_not_zero(self) -> None:
        reference = [[0, 0.0, "observed"], [100, 1.0, "observed"], [200, 0.0, "observed"]]
        missing = [[0, None, "missing"]]
        protocol = make_protocol(exposure="estimate_observed")
        data = self.dataset(protocol)
        for participant in ("A", "B"):
            data.take(participant, "pos", reference, missing, end=300)
        fa = scores(run(protocol, data.write()))["fa"]
        self.assertEqual(fa["status"], "undefined_zero_denominator")
        self.assertIsNone(fa["estimate"])
        self.assertIsNone(fa["confidence_interval"])

    def test_reference_unobservable_time_is_excluded_and_censoring_reported(self) -> None:
        reference = [[0, 0.0, "observed"], [100, 1.0, "observed"], [200, None, "missing"], [400, 0.0, "observed"]]
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "pos", reference, EST_OPEN)
        report = run(data.protocol, data.write())
        accounting = report["availability_accounting"]["closure"]
        self.assertEqual(accounting["reference_censored_events"], 2)
        self.assertEqual(accounting["reference_eligible_ms"], 2 * 800)
        self.assertEqual(scores(report)["recall"]["status"], "undefined_zero_denominator")


class InputRefusalTest(EvaluatorTestCase):
    def _two_participants(self, protocol=None, data_class="synthetic") -> Dataset:
        data = self.dataset(protocol, data_class)
        for participant in ("A", "B"):
            data.take(participant, "pos", HELD_REF, EST_OPEN)
        return data

    def assertRefusedBeforePayloads(self, protocol: dict, manifest: Path, message: str, approval=None) -> None:
        with mock.patch(READ_PAYLOAD) as reader:
            with self.assertRaisesRegex(EvaluationError, message):
                run(protocol, manifest, approval)
            reader.assert_not_called()

    def test_unauthorized_inputs_are_refused_before_any_payload_is_opened(self) -> None:
        data = self._two_participants()
        protocol = data.protocol
        cases = (
            ("authorization_ref", None, "authorization/consent reference"),
            ("consent_ref", "", "non-empty"),
            ("consent_version", "unknown-consent", "consent version"),
            ("retention_until", "2026-12-11", "expired"),
            ("retention_until", "2028-12-12", "retention limit"),
            ("authorization_ref", "authorization-0001", "synthetic"),
        )
        for key, value, message in cases:
            data.authorization = dict(self._two_participants().authorization, **{key: value})
            with self.subTest(key=key, value=value):
                self.assertRefusedBeforePayloads(protocol, data.write(), message)
        data = self._two_participants()
        self.assertRefusedBeforePayloads(protocol, data.write(protocol_sha256="0" * 64), "not bound")
        self.assertRefusedBeforePayloads(protocol, data.write(purpose="same_recording_parity"), "parity")
        self.assertRefusedBeforePayloads(protocol, data.write(reference_source="independent_human_annotation"),
                                         "reference_source")
        missing_auth = json.loads(data.write().read_text())
        del missing_auth["authorization"]
        (self.folder / "manifest.json").write_text(json.dumps(missing_auth))
        self.assertRefusedBeforePayloads(protocol, self.folder / "manifest.json", "authorization")

    def test_private_data_needs_a_frozen_protocol(self) -> None:
        data = self._two_participants(data_class="authorized_private")
        self.assertRefusedBeforePayloads(data.protocol, data.write(), "frozen protocol")

    def test_frozen_protocol_scores_authorized_private_data_with_its_record(self) -> None:
        protocol, approval = freeze(make_protocol())
        data = self.dataset(protocol, "authorized_private")
        for participant in ("A", "B"):
            data.take(participant, "pos", HELD_REF, EST_OPEN)
        report = run(protocol, data.write(), approval)
        self.assertEqual(report["evidence_label"], "AUTHORIZED_PRIVATE_ESTIMATE")
        self.assertFalse(report["human_qualification"])
        self.assertEqual(report["protocol"]["status"], "frozen")
        self.assertEqual(report["protocol"]["approval_sha256"], canonical_sha256(json.loads(approval)))

    def test_frozen_protocol_pins_the_evaluator(self) -> None:
        protocol, _ = freeze(make_protocol())
        protocol["evaluator_sha256"] = "f" * 64
        approval = json.loads(freeze(make_protocol())[1])
        approval["protocol_sha256"] = canonical_sha256(protocol)
        data = self._two_participants(protocol)
        self.assertRefusedBeforePayloads(protocol, data.write(), "evaluator", json.dumps(approval).encode())

    def test_freeze_record_problems_are_refused(self) -> None:
        protocol, approval = freeze(make_protocol())
        data = self._two_participants(protocol)
        manifest = data.write()
        self.assertRefusedBeforePayloads(protocol, manifest, "owner approval record")
        changed = copy.deepcopy(protocol)
        changed["events"][0]["match_tolerance_ms"] = 60
        self.assertRefusedBeforePayloads(changed, data.write(changed), "digest", approval)
        self.assertRefusedBeforePayloads(make_protocol(), self._two_participants().write(), "draft", approval)

    def test_split_leakage_is_refused_before_any_payload_is_opened(self) -> None:
        data = self._two_participants()
        data.take("A", "pos", HELD_REF, [[0, 0.2, "observed"]], split="pilot")
        self.assertRefusedBeforePayloads(data.protocol, data.write(), "participant appears in more than one split")

        data = self._two_participants()
        data.take("C", "pos", HELD_REF, [[0, 0.2, "observed"]], split="pilot", device="D-A")
        self.assertRefusedBeforePayloads(data.protocol, data.write(), "device appears in more than one split")
        relaxed = make_protocol()
        relaxed["splits"]["disjoint_units"] = ["participant", "session"]
        data.protocol = relaxed
        self.assertEqual(run(relaxed, data.write())["counts"]["pilot_takes_not_scored"], 1)

        data = self._two_participants()
        data.takes.append(dict(data.takes[0], take_key="T-copy"))
        self.assertRefusedBeforePayloads(data.protocol, data.write(), "same payload")

    def test_no_scored_take_is_refused(self) -> None:
        data = self.dataset()
        data.take("A", "pos", HELD_REF, EST_OPEN, role="calibration")
        self.assertRefusedBeforePayloads(data.protocol, data.write(), "no evaluation take")

    def test_incompatible_clocks_are_refused(self) -> None:
        data = self.dataset()
        data.take("A", "pos", HELD_REF, EST_OPEN, clocks=("camera-clock", "render-clock"))
        data.take("B", "pos", HELD_REF, EST_OPEN)
        with self.assertRaisesRegex(EvaluationError, "incompatible clocks"):
            run(data.protocol, data.write())

    def test_payload_drift_and_identity_mismatch_are_refused(self) -> None:
        cases = (
            ({"payload_extra": {"landmarks": []}}, "exactly"),
            ({"payload_extra": {"schema_version": "facelink-evaluation-take/2"}}, "schema_version"),
            ({"payload_extra": {"synthetic": False}}, "data class"),
            ({"reference": [[0, 1.5, "observed"]]}, r"\[0, 1\]"),
            ({"reference": [[0, None, "observed"]]}, r"\[0, 1\]"),
            ({"reference": [[0, 0.5, "missing"]]}, "null"),
            ({"reference": [[10, 0.0, "observed"], [10, 0.0, "observed"]]}, "increasing"),
            ({"reference": [[0, 0.0, "blurred"]]}, "state"),
            ({"end": 0}, "after the final"),
        )
        for options, message in cases:
            data = self.dataset()
            options = dict(options)
            reference = options.pop("reference", HELD_REF)
            data.take("A", "pos", reference, EST_OPEN, **options)
            data.take("B", "pos", HELD_REF, EST_OPEN)
            with self.subTest(message=message), self.assertRaisesRegex(EvaluationError, message):
                run(data.protocol, data.write())
        data = self._two_participants()
        (self.folder / data.takes[0]["payload"]).write_bytes(b"{}")
        with self.assertRaisesRegex(EvaluationError, "SHA-256"):
            run(data.protocol, data.write())

    def test_interpreter_below_the_protocol_minimum_is_refused(self) -> None:
        data = self._two_participants()
        with self.assertRaisesRegex(EvaluationError, "Python 3.10"):
            run(data.protocol, data.write(), python_version=(3, 9, 18))


class ReportTest(EvaluatorTestCase):
    def test_insufficient_independent_units_refuse_a_claim(self) -> None:
        data = self.dataset()
        data.take("A", "pos", HELD_REF, [[0, 0.1, "observed"], [100, 0.9, "observed"], [600, 0.1, "observed"]])
        data.take("A", "pos", HELD_REF, [[0, 0.1, "observed"], [110, 0.9, "observed"], [600, 0.1, "observed"]])
        report = run(data.protocol, data.write())
        for entry in report["scores"]:
            with self.subTest(score=entry["id"]):
                self.assertEqual(entry["status"], "refused_insufficient_independent_units")
                self.assertIsNone(entry["estimate"])
                self.assertIsNone(entry["confidence_interval"])
        self.assertEqual(scores(report)["recall"]["numerator_total"], 2)

    def test_report_is_aggregate_only_and_labelled_synthetic(self) -> None:
        data = self.dataset()
        for participant in ("Alice-0001", "Bob-0002"):
            data.take(participant, "pos", HELD_REF, [[0, 0.1, "observed"], [100, 0.9, "observed"], [600, 0.1, "observed"]])
            data.take(participant, "pos", HELD_REF, EST_OPEN, role="calibration")
            data.take(participant, "unscored", OPEN, EST_OPEN)
        report = run(data.protocol, data.write())
        text = json.dumps(report)
        for secret in ("Alice-0001", "Bob-0002", "unit-test-dataset", "synthetic:none", "S-", "T-", ".json", "D-"):
            with self.subTest(secret=secret):
                self.assertNotIn(secret, text)
        self.assertEqual(report["evidence_label"], "SYNTHETIC_DRY_RUN")
        self.assertFalse(report["human_qualification"])
        self.assertIn("not evidence", report["claim"])
        self.assertEqual(report["counts"]["calibration_takes_not_scored"], 2)
        self.assertEqual(report["counts"]["takes_without_events"], 2)
        self.assertEqual(report["counts"]["scored_takes"], 2)
        self.assertEqual(report["reproduce"]["evaluator_sha256"], evaluator_sha256())
        self.assertEqual(report["protocol"]["sha256"], canonical_sha256(data.protocol))

    def test_arkit_reference_is_labelled_as_comparator_agreement(self) -> None:
        data = self.dataset()
        for participant in ("A", "B"):
            data.take(participant, "pos", HELD_REF, EST_OPEN)
        report = run(data.protocol, data.write(reference_source="arkit_comparator"))
        self.assertEqual(report["dataset"]["reference_semantics"], "agreement_with_comparator_not_ground_truth")


class CommandLineTest(EvaluatorTestCase):
    def test_committed_synthetic_dry_run_is_deterministic(self) -> None:
        report_path = self.folder / "report.json"
        args = ["--protocol", str(EXAMPLE_PROTOCOL), "--manifest", str(EXAMPLE_MANIFEST),
                "--evaluation-date", "2026-12-12", "--report-out", str(report_path)]
        self.assertEqual(evaluate_events.main(args), 0)
        first = report_path.read_bytes()
        self.assertEqual(evaluate_events.main(args), 0)
        self.assertEqual(report_path.read_bytes(), first)
        report = json.loads(first)
        self.assertEqual(report["evidence_label"], "SYNTHETIC_DRY_RUN")
        puff = scores(report)["deliberate_cheek_puff_recall"]
        # Participants 3 and 7 each miss one of two puffs: participant mean (10 + 2 x 0.5) / 12.
        self.assertEqual((puff["numerator_total"], puff["denominator_total"]), (22, 24))
        self.assertAlmostEqual(puff["estimate"], 11 / 12)
        self.assertEqual(report["counts"]["participants"], 12)
        self.assertEqual(report["counts"]["pilot_takes_not_scored"], 2)

    def test_the_evaluator_never_writes_approval_records_or_inputs(self) -> None:
        protocol_path = self.folder / "protocol.json"
        protocol_path.write_text(json.dumps(make_protocol()))
        approval_path = self.folder / "protocol.approval.json"
        common = ["--protocol", str(protocol_path), "--manifest", str(EXAMPLE_MANIFEST)]
        self.assertEqual(evaluate_events.main(common + ["--report-out", str(approval_path)]), 1)
        self.assertFalse(approval_path.exists())
        before = protocol_path.read_bytes()
        self.assertEqual(evaluate_events.main(common + ["--report-out", str(protocol_path)]), 1)
        self.assertEqual(protocol_path.read_bytes(), before)

    def test_exit_codes(self) -> None:
        report_path = self.folder / "report.json"
        refused = ["--protocol", str(EXAMPLE_PROTOCOL), "--manifest", str(EXAMPLE_MANIFEST),
                   "--evaluation-date", "2030-01-01", "--report-out", str(report_path)]
        self.assertEqual(evaluate_events.main(refused), 1)
        self.assertFalse(report_path.exists())
        missing = ["--protocol", str(self.folder / "missing.json"), "--manifest", str(EXAMPLE_MANIFEST),
                   "--report-out", str(report_path)]
        self.assertEqual(evaluate_events.main(missing), 2)


if __name__ == "__main__":
    unittest.main()
