"""Protocol /2 (#1037) validation: the v1 rules still hold and the extension fails closed."""

import copy
import json
import unittest
from pathlib import Path

from tools.facelink_evaluation.protocol import (
    ProtocolError,
    canonical_sha256,
    decision_rules_sha256,
    load_json_bytes,
    resolve_freeze_state,
    validate_protocol,
)
from tools.facelink_evaluation.tests.continuous_support import DRAFT_V2_PATH, draft_v2, freeze

V1_PATH = Path(__file__).resolve().parents[1] / "protocols" / "face-quality-protocol-v1.json"


def _set(document: dict, path: tuple, value) -> dict:
    target = document
    for key in path[:-1]:
        target = target[key]
    target[path[-1]] = value
    return document


def _append(document: dict, path: tuple, value) -> dict:
    target = document
    for key in path:
        target = target[key]
    target.append(value)
    return document


LEFT_MAE_AS_REQUIRED = {"signal": "eye_aperture_left", "metric": "mean_absolute_error", "non_inferiority_margin": 0.1}

# (description, JSON path, new value, expected message fragment): each case must fail for its own reason.
V2_SET_CASES = (
    ("ARKit declared as truth", ("signals", 0, "truth_source"), "arkit_comparator", "is not truth"),
    ("estimator declared as truth", ("signals", 0, "truth_source"), "estimator_comparator", "is not truth"),
    ("simulator geometry as real truth", ("signals", 0, "truth_source"), "synthetic_simulator_geometry",
     "is not truth"),
    ("aperture in degrees", ("signals", 0, "unit"), "degree", "never mixed"),
    ("intensity as a raw coefficient", ("signals", 4, "unit"), "blendshape_coefficient", "never mixed"),
    ("single human annotator", ("signals", 4, "annotators_required"), 1, "annotators_required"),
    ("cross-correlation alignment", ("continuous_scoring", "alignment"), "cross_correlation", "erases"),
    ("linear interpolation", ("continuous_scoring", "estimate_resampling"), "linear", "interpolation"),
    ("hold longer than staleness", ("continuous_scoring", "stale_after_ms"), 10, "stale_after_ms"),
    ("RGB and RGB-D pooled", ("continuous_scoring", "modality_pooling"), "pooled", "modality_pooling"),
    ("unit conversion", ("continuous_scoring", "unit_conversion"), "linear_scale", "unit_conversion"),
    ("unknown modality", ("strata", "modalities"), ["rgb", "thermal"], "thermal"),
    ("training data scored", ("partitions", "train_scored"), True, "train_scored"),
    ("enrollment sessions scored", ("partitions", "enrollment_sessions_scored"), True, "enrollment_sessions"),
    ("locked without freeze", ("partitions", "locked_requires_frozen_protocol"), False, "locked_requires"),
    ("partition renamed", ("partitions", "names"), ["train", "dev", "test"], "partitions.names"),
    ("session separation dropped", ("partitions", "disjoint_units"), ["participant"], "session separation"),
    ("no named target", ("preregistration", "targets"), [], "targets"),
    ("descriptive metric decides", ("preregistration", "targets", 0, "metric"), "peak_attenuation",
     "descriptive only"),
    ("unknown decision signal", ("preregistration", "required", 0, "signal"), "nose", "unknown signal"),
    ("zero meaningful improvement", ("preregistration", "targets", 0, "meaningful_improvement"), 0,
     "meaningful_improvement"),
    ("negative margin", ("preregistration", "required", 0, "non_inferiority_margin"), -0.1, "non_inferiority"),
    ("non-boolean strata rule", ("preregistration", "require_all_strata_sufficient"), "yes", "require_all_strata"),
    ("no physical test", ("preregistration", "required_physical_tests"), [], "required_physical_tests"),
    ("unknown extension field", ("strata", "weights"), {}, "unknown key"),
)
V2_MUTATIONS = tuple(
    (name, lambda p, path=path, value=value: _set(p, path, value), message)
    for name, path, value, message in V2_SET_CASES
) + (
    ("target repeated as required", lambda p: _append(p, ("preregistration", "required"), LEFT_MAE_AS_REQUIRED),
     "already a target"),
    ("binding identity dropped", lambda p: _set(p, ("identity_fields",), p["identity_fields"][:-1]),
     "device_profile"),
    ("frozen without continuous evaluator pin",
     lambda p: _set(_set(p, ("status",), "frozen"), ("evaluator_sha256",), "0" * 64), "continuous_evaluator"),
)


class ProtocolV2ValidationTest(unittest.TestCase):
    def test_v1_protocol_still_validates_and_v2_draft_validates(self) -> None:
        v1 = validate_protocol(load_json_bytes(V1_PATH.read_bytes(), "protocol"))
        self.assertNotIn("signals", v1)
        v2 = validate_protocol(load_json_bytes(DRAFT_V2_PATH.read_bytes(), "protocol"))
        self.assertEqual(resolve_freeze_state(v2, None).status, "draft")

    def test_v2_keeps_every_v1_block_unchanged(self) -> None:
        v1 = json.loads(V1_PATH.read_text())
        v2 = draft_v2()
        for key in ("tasks", "events", "scores", "missing_data", "statistics", "splits", "authorization",
                    "reference_policy", "runtime", "goals"):
            with self.subTest(key=key):
                self.assertEqual(v2[key], v1[key])

    def test_extension_mutations_are_rejected(self) -> None:
        for name, mutate, message in V2_MUTATIONS:
            with self.subTest(name), self.assertRaisesRegex(ProtocolError, message):
                validate_protocol(mutate(draft_v2()))

    def test_v1_rules_still_apply_inside_v2(self) -> None:
        for mutate in (
            lambda p: _set(p, ("reference_policy", "arkit_is_ground_truth"), True),
            lambda p: _set(p, ("splits", "calibration_takes_scored"), True),
            lambda p: _set(p, ("statistics", "minimum_independent_participants"), 1),
        ):
            with self.subTest(mutate=mutate), self.assertRaises(ProtocolError):
                validate_protocol(mutate(draft_v2()))

    def test_v1_document_relabelled_v2_is_rejected_and_extension_keys_need_v2(self) -> None:
        v1 = json.loads(V1_PATH.read_text())
        with self.assertRaises(ProtocolError):
            validate_protocol(dict(v1, schema_version="facelink-evaluation-protocol/2"))
        with self.assertRaisesRegex(ProtocolError, "unknown key"):
            validate_protocol(dict(v1, signals=draft_v2()["signals"]))

    def test_estimators_are_declarable_only_as_comparators(self) -> None:
        protocol = draft_v2()
        for signal in protocol["signals"]:
            self.assertIn("arkit_face_anchor", signal["reference_comparators"])
            self.assertIn(signal["truth_source"], ("independent_human_annotation", "calibrated_geometry"))


class PreregistrationFreezeTest(unittest.TestCase):
    def test_frozen_v2_needs_the_owner_record_and_any_threshold_change_breaks_it(self) -> None:
        protocol, approval = freeze(draft_v2())
        validate_protocol(protocol)
        self.assertEqual(resolve_freeze_state(protocol, json.loads(approval)).status, "frozen")
        before = decision_rules_sha256(protocol)
        changed = copy.deepcopy(protocol)
        changed["preregistration"]["targets"][0]["meaningful_improvement"] = 0.1
        self.assertNotEqual(decision_rules_sha256(changed), before)
        with self.assertRaisesRegex(ProtocolError, "digest"):
            resolve_freeze_state(changed, json.loads(approval))
        self.assertNotEqual(canonical_sha256(changed), canonical_sha256(protocol))


if __name__ == "__main__":
    unittest.main()
