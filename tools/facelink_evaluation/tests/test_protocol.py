"""Protocol, freeze-record and manifest validation controls (E01 / #990)."""

import json
import subprocess
import sys
import unittest
from pathlib import Path

from tools.facelink_evaluation.examples import build_synthetic_dataset
from tools.facelink_evaluation.protocol import (
    ProtocolError,
    canonical_sha256,
    load_json_bytes,
    resolve_freeze_state,
    validate_approval,
    validate_manifest,
    validate_protocol,
)

PACKAGE = Path(__file__).resolve().parents[1]
REPO = PACKAGE.parents[1]
PROTOCOL_PATH = PACKAGE / "protocols" / "face-quality-protocol-v1.json"
DATASET = PACKAGE / "examples" / "synthetic_dataset"
SCHEMAS = PACKAGE / "schemas"


def draft_protocol() -> dict:
    return json.loads(PROTOCOL_PATH.read_text())


def example_manifest() -> dict:
    return json.loads((DATASET / "manifest.json").read_text())


def frozen_with_approval() -> tuple[dict, dict]:
    protocol = draft_protocol()
    protocol["status"] = "frozen"
    protocol["evaluator_sha256"] = "0" * 64
    approval = {
        "schema_version": "facelink-evaluation-protocol-approval/1",
        "protocol_id": protocol["protocol_id"],
        "protocol_version": protocol["protocol_version"],
        "protocol_sha256": canonical_sha256(protocol),
        "decision": "FREEZE_APPROVED",
        "approver_role": "repository_owner",
        "approver": "test-fixture-owner",
        "approved_on": "2026-12-12",
    }
    return protocol, approval


def _delete(document: dict, path: tuple) -> dict:
    target = document
    for key in path[:-1]:
        target = target[key]
    del target[path[-1]]
    return document


def _set(document: dict, path: tuple, value) -> dict:
    target = document
    for key in path[:-1]:
        target = target[key]
    target[path[-1]] = value
    return document


# (description, mutation) pairs that the protocol validator and the JSON Schema must both reject.
PROTOCOL_MUTATIONS = (
    ("unknown top-level field", lambda p: _set(p, ("extra",), 1)),
    ("unknown score field", lambda p: _set(p, ("scores", 0, "weight"), 1)),
    ("missing denominator", lambda p: _delete(p, ("scores", 0, "denominator"))),
    ("null denominator", lambda p: _set(p, ("scores", 0, "denominator"), None)),
    ("wrong denominator", lambda p: _set(p, ("scores", 0, "denominator"), "frames")),
    ("wrong unit", lambda p: _set(p, ("scores", 1, "unit"), "per_minute")),
    ("missing confidence interval", lambda p: _delete(p, ("scores", 0, "confidence_interval"))),
    ("other interval method", lambda p: _set(p, ("scores", 0, "confidence_interval", "method"), "wald")),
    ("aggregation not allowed for metric", lambda p: _set(p, ("scores", 2, "aggregation"), "pooled_ratio")),
    ("schema drift", lambda p: _set(p, ("schema_version",), "facelink-evaluation-protocol/2")),
    ("unknown status", lambda p: _set(p, ("status",), "approved")),
    ("session separation dropped", lambda p: _set(p, ("splits", "disjoint_units"), ["participant"])),
    ("calibration scored", lambda p: _set(p, ("splits", "calibration_takes_scored"), True)),
    ("frame-random split", lambda p: _set(p, ("splits", "frame_level_random_split"), True)),
    ("ARKit as ground truth", lambda p: _set(p, ("reference_policy", "arkit_is_ground_truth"), True)),
    ("third-party dependency", lambda p: _set(p, ("runtime", "third_party_dependencies"), ["numpy"])),
    ("binding goal", lambda p: _set(p, ("goals", 0, "binding"), True)),
    ("too few replicates", lambda p: _set(p, ("statistics", "replicates"), 10)),
    ("one participant minimum", lambda p: _set(p, ("statistics", "minimum_independent_participants"), 1)),
    ("hosted biometrics", lambda p: _set(p, ("authorization", "raw_biometrics_in_git_or_hosted_ci"), True)),
    ("no owner gate", lambda p: _set(
        p, ("authorization", "physical_participant_work_requires_separate_owner_authorization"), False)),
    ("identity field dropped", lambda p: _set(p, ("identity_fields",), ["model_sha256"])),
    ("frozen without evaluator pin", lambda p: _set(p, ("status",), "frozen")),
    ("zero threshold", lambda p: _set(p, ("events", 0, "activation_threshold"), 0)),
)

MANIFEST_MUTATIONS = (
    ("missing authorization ref", lambda m: _delete(m, ("authorization", "authorization_ref"))),
    ("null consent ref", lambda m: _set(m, ("authorization", "consent_ref"), None)),
    ("blank consent ref", lambda m: _set(m, ("authorization", "consent_ref"), " ")),
    ("unknown authorization field", lambda m: _set(m, ("authorization", "signed_by"), "x")),
    ("missing authorization", lambda m: _delete(m, ("authorization",))),
    ("bad retention date", lambda m: _set(m, ("authorization", "retention_until"), "next year")),
    ("hosted execution", lambda m: _set(m, ("authorization", "execution"), "hosted_ci")),
    ("bad protocol digest", lambda m: _set(m, ("protocol_sha256",), "ABC")),
    ("unknown take field", lambda m: _set(m, ("takes", 0, "frames"), [])),
    ("bad split", lambda m: _set(m, ("sessions", 0, "split"), "train")),
)


class ProtocolValidationTest(unittest.TestCase):
    def test_draft_protocol_validates_with_a_stable_digest(self) -> None:
        protocol = validate_protocol(load_json_bytes(PROTOCOL_PATH.read_bytes(), "protocol"))
        state = resolve_freeze_state(protocol, None)
        self.assertEqual(state.status, "draft")
        self.assertIsNone(state.approval_sha256)
        reordered = json.loads(json.dumps(protocol), object_pairs_hook=lambda pairs: dict(reversed(pairs)))
        self.assertEqual(canonical_sha256(reordered), state.protocol_sha256)

    def test_every_score_states_denominator_unit_aggregation_and_interval(self) -> None:
        for score in draft_protocol()["scores"]:
            with self.subTest(score=score["id"]):
                for key in ("denominator", "unit", "aggregation", "confidence_interval"):
                    self.assertTrue(score[key])

    def test_mutations_are_rejected(self) -> None:
        for name, mutate in PROTOCOL_MUTATIONS:
            with self.subTest(name), self.assertRaises(ProtocolError):
                validate_protocol(mutate(draft_protocol()))

    def test_cross_references_are_checked(self) -> None:
        cases = (
            lambda p: _set(p, ("scores", 0, "event"), "missing_event"),
            lambda p: _set(p, ("events", 0, "positive_tasks"), ["missing_task"]),
            lambda p: _set(p, ("events", 0, "negative_tasks"), ["cheek_puff"]),
            lambda p: _set(p, ("goals", 0, "score"), "missing_score"),
            lambda p: p["scores"].append(dict(p["scores"][0], id="duplicate_metric")),
            lambda p: p["tasks"].append(dict(p["tasks"][0])),
        )
        for index, mutate in enumerate(cases):
            protocol = draft_protocol()
            mutate(protocol)
            with self.subTest(index=index), self.assertRaises(ProtocolError):
                validate_protocol(protocol)

    def test_strict_json_rejects_duplicate_keys_and_non_finite_numbers(self) -> None:
        for text in (b'{"a": 1, "a": 2}', b'{"a": NaN}', b'{"a": 1e999}', b"\xff"):
            with self.subTest(text=text), self.assertRaises(ProtocolError):
                load_json_bytes(text, "protocol")


class FreezeStateTest(unittest.TestCase):
    def test_matching_owner_record_freezes(self) -> None:
        protocol, approval = frozen_with_approval()
        validate_protocol(protocol)
        state = resolve_freeze_state(protocol, approval)
        self.assertEqual(state.status, "frozen")
        self.assertEqual(state.approval_sha256, canonical_sha256(approval))

    def test_frozen_status_cannot_be_self_declared(self) -> None:
        protocol, _ = frozen_with_approval()
        with self.assertRaisesRegex(ProtocolError, "owner approval record"):
            resolve_freeze_state(protocol, None)

    def test_a_record_never_upgrades_a_draft(self) -> None:
        draft = draft_protocol()
        _, approval = frozen_with_approval()
        approval["protocol_sha256"] = canonical_sha256(draft)
        with self.assertRaisesRegex(ProtocolError, "draft"):
            resolve_freeze_state(draft, approval)

    def test_any_protocol_change_after_approval_breaks_the_digest(self) -> None:
        protocol, approval = frozen_with_approval()
        protocol["events"][0]["activation_threshold"] = 0.6
        with self.assertRaisesRegex(ProtocolError, "digest"):
            resolve_freeze_state(protocol, approval)

    def test_record_fields_are_strict(self) -> None:
        protocol, approval = frozen_with_approval()
        cases = (
            ("protocol_id", "other-protocol", "protocol_id"),
            ("protocol_version", "2", "protocol_version"),
            ("approver_role", "evaluator", "approver_role"),
            ("decision", "APPROVED_BY_EVALUATOR", "decision"),
            ("approved_on", "2026-02-30", "approved_on"),
            ("approver", "", "approver"),
            ("extra", True, "unknown key"),
        )
        for key, value, message in cases:
            record = dict(approval, **{key: value})
            with self.subTest(key=key), self.assertRaisesRegex(ProtocolError, message):
                validate_approval(record)
                resolve_freeze_state(protocol, record)


class ManifestValidationTest(unittest.TestCase):
    def test_example_manifest_validates(self) -> None:
        protocol = draft_protocol()
        manifest = validate_manifest(example_manifest(), protocol)
        self.assertEqual(manifest["protocol_sha256"], canonical_sha256(protocol))
        self.assertEqual(manifest["data_class"], "synthetic")

    def test_mutations_are_rejected(self) -> None:
        for name, mutate in MANIFEST_MUTATIONS + (
            ("identity field missing", lambda m: _delete(m, ("identity", "model_sha256"))),
            ("absolute payload", lambda m: _set(m, ("takes", 0, "payload"), "/private/take.json")),
            ("escaping payload", lambda m: _set(m, ("takes", 0, "payload"), "../take.json")),
            ("unknown session", lambda m: _set(m, ("takes", 0, "session_key"), "S-missing")),
            ("unknown task", lambda m: _set(m, ("takes", 0, "task_id"), "dancing")),
            ("duplicate take", lambda m: m["takes"].append(dict(m["takes"][0]))),
        ):
            with self.subTest(name), self.assertRaises(ProtocolError):
                validate_manifest(mutate(example_manifest()), draft_protocol())


class JsonSchemaAgreementTest(unittest.TestCase):
    """The schemas are documentation copies; they must accept and reject the same core cases."""

    def setUp(self) -> None:
        try:
            import jsonschema
        except ImportError:
            self.skipTest("jsonschema is not installed; the standard-library validator remains authoritative")
        self.jsonschema = jsonschema

    def _validator(self, name: str):
        schema = json.loads((SCHEMAS / f"{name}.schema.json").read_text())
        self.jsonschema.Draft202012Validator.check_schema(schema)
        return self.jsonschema.Draft202012Validator(schema)

    def test_examples_are_accepted(self) -> None:
        self._validator("protocol").validate(draft_protocol())
        self._validator("dataset").validate(example_manifest())
        self._validator("approval").validate(frozen_with_approval()[1])

    def test_mutations_are_rejected_by_the_schemas_too(self) -> None:
        for name, mutate in PROTOCOL_MUTATIONS:
            with self.subTest(name):
                self.assertFalse(self._validator("protocol").is_valid(mutate(draft_protocol())))
        for name, mutate in MANIFEST_MUTATIONS:
            with self.subTest(name):
                self.assertFalse(self._validator("dataset").is_valid(mutate(example_manifest())))


class ValidateProtocolCliTest(unittest.TestCase):
    def _run(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, "-m", "tools.facelink_evaluation.validate_protocol", *args],
            cwd=REPO, capture_output=True, text=True, check=False,
        )

    def test_valid_protocol_and_manifest(self) -> None:
        result = self._run(str(PROTOCOL_PATH), "--manifest", str(DATASET / "manifest.json"),
                           "--evaluation-date", "2026-12-12")
        self.assertEqual(result.returncode, 0, result.stderr)
        summary = json.loads(result.stdout)
        self.assertEqual(summary["status"], "draft")
        self.assertEqual(summary["protocol_sha256"], canonical_sha256(draft_protocol()))

    def test_invalid_and_unreadable_inputs(self) -> None:
        expired = self._run(str(PROTOCOL_PATH), "--manifest", str(DATASET / "manifest.json"),
                            "--evaluation-date", "2028-01-01")
        self.assertEqual(expired.returncode, 1)
        self.assertIn("expired", expired.stderr)
        self.assertEqual(self._run(str(PACKAGE / "missing.json")).returncode, 2)


class SyntheticExampleDriftTest(unittest.TestCase):
    def test_committed_dataset_matches_the_generator(self) -> None:
        expected = build_synthetic_dataset.build()
        committed = {
            path.relative_to(DATASET).as_posix(): path.read_bytes() for path in DATASET.rglob("*") if path.is_file()
        }
        self.assertEqual(sorted(committed), sorted(expected))
        for relative, data in expected.items():
            with self.subTest(relative=relative):
                self.assertEqual(committed[relative], data)


if __name__ == "__main__":
    unittest.main()
