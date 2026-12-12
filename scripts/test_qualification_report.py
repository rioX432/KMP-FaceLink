"""Tests for scripts/qualification_report.py.

Every input under scripts/fixtures/qualification/ is a hand-written synthetic fixture: the
declaration's evidence origin is `synthetic_fixture`, the evidence is labelled SYNTHETIC_DRY_RUN and
the approval role is `synthetic_fixture`. Tests that exercise the recorded-evidence path convert
those fixtures in memory only (`Scenario.as_recorded`); nothing recorded-looking is written to disk.
"""

import contextlib
import copy
import datetime
import hashlib
import io
import json
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import qualification_report as qr  # noqa: E402
import release_manifest as rm  # noqa: E402

SCRIPTS = pathlib.Path(__file__).resolve().parent
FIXTURES = SCRIPTS / "fixtures" / "qualification"
MANIFEST = SCRIPTS / "fixtures" / "release_manifest" / "golden-manifest.json"
TODAY = datetime.date(2026, 12, 12)
IOS = "ios-cheek-puff-detection"
INTENSITY = "ios-cheek-puff-intensity"
ANDROID = "android-cheek-puff-detection"


def load(name):
    return json.loads((FIXTURES / name).read_text())


def file_digest(obj):
    return hashlib.sha256(rm.canonical_bytes(obj)).hexdigest()


class Scenario:
    """Mutable copies of the synthetic fixtures for one assembly."""

    def __init__(self):
        self.manifest = rm.load_manifest(MANIFEST)
        self.declaration = load("declaration.json")
        self.gate = load("release-gate.json")
        self.candidate_checks = load("checks-candidate.json")
        self.evidence = [load("evidence-ios.json")]
        self.approvals = [load("approval-ios.json")]

    def profile(self, profile_id=IOS):
        return next(p for p in self.declaration["profiles"] if p["id"] == profile_id)

    def approval(self, profile_id=IOS):
        return next(a for a in self.approvals if a["profile_id"] == profile_id)

    def candidate_result(self, name):
        return next(r for r in self.candidate_checks["results"] if r["name"] == name)

    def as_recorded(self):
        """In-memory stand-in for authorized evidence, to exercise the recorded path."""
        self.declaration["evidence_origin"] = qr.RECORDED
        for report in self.evidence:
            report["evidence_label"] = "AUTHORIZED_PRIVATE_ESTIMATE"
            report["dataset"]["data_class"] = "authorized_private"
            report["dataset"]["reference_semantics"] = "independent_annotation"
        for approval in self.approvals:
            approval["approver_role"] = "repository_owner"
        return self

    def rebind_manifest(self):
        self.declaration["release_manifest_sha256"] = rm.manifest_digest(self.manifest)
        self.candidate_checks["release_manifest_sha256"] = rm.manifest_digest(self.manifest)

    def rebind_evidence(self, profile_id=IOS):
        self.profile(profile_id)["evidence_sha256"] = sorted(file_digest(e) for e in self.evidence)

    def rebind_approval(self, profile_id=IOS):
        approval = self.approval(profile_id)
        approval["profile_sha256"] = qr.canonical_digest(self.profile(profile_id))
        approval["evidence_sha256"] = list(self.profile(profile_id)["evidence_sha256"])
        approval["release_manifest_sha256"] = rm.manifest_digest(self.manifest)

    def rebind(self, profile_id=IOS):
        self.rebind_evidence(profile_id)
        self.rebind_approval(profile_id)

    def inputs(self):
        inputs = qr.Inputs()
        inputs.checks.append((file_digest(self.gate), qr.release_gate_as_check_results(self.gate)))
        inputs.checks.append((file_digest(self.candidate_checks), qr.validate_check_results(self.candidate_checks)))
        for report in self.evidence:
            inputs.evidence[file_digest(report)] = qr.validate_evaluation_report(report)
        for approval in self.approvals:
            inputs.approvals.append((file_digest(approval), qr.validate_approval(approval)))
        return inputs

    def report(self, today=TODAY):
        return qr.assemble(self.manifest, self.declaration, self.inputs(), today)

    def profile_report(self, profile_id=IOS, today=TODAY):
        return next(p for p in self.report(today)["profiles"] if p["id"] == profile_id)

    def physical(self, profile_id=IOS, today=TODAY):
        return self.profile_report(profile_id, today)["physical_qualification"]

    def check_release(self, channel="certified", claimed=(IOS,), release_date=TODAY, report_date=TODAY):
        report_bytes = rm.canonical_bytes(self.report(report_date))
        return qr.check_release(self.manifest, channel, list(claimed), release_date, report_bytes,
                                self.declaration, self.inputs())


class Base(unittest.TestCase):
    def assertBlocked(self, physical, fragment):
        self.assertEqual(qr.NOT_EVALUATED, physical["status"])
        self.assertTrue(any(fragment in b for b in physical["blockers"]), physical["blockers"])


class FixtureTest(Base):
    def test_cli_assembly_matches_golden_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp) / "report.json"
            with contextlib.redirect_stdout(io.StringIO()):
                status = qr.main([
                    "assemble", "--manifest", str(MANIFEST),
                    "--declaration", str(FIXTURES / "declaration.json"),
                    "--release-gate-json", str(FIXTURES / "release-gate.json"),
                    "--checks", str(FIXTURES / "checks-candidate.json"),
                    "--evidence", str(FIXTURES / "evidence-ios.json"),
                    "--approval", str(FIXTURES / "approval-ios.json"),
                    "--evaluation-date", "2026-12-12", "--out", str(out),
                ])
            self.assertEqual(0, status)
            self.assertEqual((FIXTURES / "expected-report.json").read_bytes(), out.read_bytes())

    def test_fixture_files_are_canonical_and_bound(self):
        for path in sorted(FIXTURES.glob("*.json")):
            with self.subTest(path=path.name):
                obj = json.loads(path.read_text())
                self.assertEqual(path.read_bytes(), rm.canonical_bytes(obj))
        scenario = Scenario()
        self.assertEqual([file_digest(scenario.evidence[0])], scenario.profile()["evidence_sha256"])
        self.assertEqual(qr.canonical_digest(scenario.profile()), scenario.approval()["profile_sha256"])

    def test_every_fixture_is_marked_synthetic(self):
        scenario = Scenario()
        self.assertEqual(qr.SYNTHETIC_FIXTURE, scenario.declaration["evidence_origin"])
        self.assertTrue(all(e["evidence_label"] == "SYNTHETIC_DRY_RUN" for e in scenario.evidence))
        self.assertTrue(all(e["dataset"]["data_class"] == "synthetic" for e in scenario.evidence))
        self.assertTrue(all(a["approver_role"] == "synthetic_fixture" for a in scenario.approvals))
        report = scenario.report()
        self.assertEqual("SYNTHETIC_FIXTURE_NOT_EVIDENCE", report["label"])
        for profile in report["profiles"]:
            self.assertTrue(any("SYNTHETIC FIXTURE" in item for item in profile["known_limitations"]))

    def test_success_fixture_reports_three_dimensions_separately(self):
        report = Scenario().report()
        by_id = {p["id"]: p for p in report["profiles"]}
        ios = by_id[IOS]

        self.assertEqual(qr.QUALIFIED, ios["api_stability"]["status"])
        self.assertEqual(qr.QUALIFIED, ios["implementation_availability"]["status"])
        self.assertEqual(qr.QUALIFIED, ios["physical_qualification"]["status"])
        self.assertEqual("approved", ios["physical_qualification"]["outcome"])
        self.assertIn("synthetic-ios-device-a", ios["physical_qualification"]["evidence_scope"])
        self.assertIn("candidate observation/detection", ios["physical_qualification"]["evidence_scope"])
        self.assertEqual([True, True], [c["met"] for c in ios["physical_qualification"]["acceptance"]])
        self.assertEqual(qr.NOT_EVALUATED, by_id[INTENSITY]["physical_qualification"]["status"])
        self.assertEqual(qr.NOT_EVALUATED, by_id[ANDROID]["physical_qualification"]["status"])
        self.assertEqual([], report["ignored_inputs"])

    def test_assembly_is_deterministic(self):
        self.assertEqual(rm.canonical_bytes(Scenario().report()), rm.canonical_bytes(Scenario().report()))


class IdentityMismatchTest(Base):
    def test_wrong_identity_never_qualifies(self):
        for key in qr.EVIDENCE_IDENTITY_FIELDS:
            with self.subTest(key=key):
                scenario = Scenario()
                scenario.evidence[0]["dataset"]["identity"][key] = "f" * 64
                scenario.rebind()
                self.assertBlocked(scenario.physical(), f"identity {key}")

    def test_missing_identity_field_never_qualifies(self):
        # The draft v1 protocol records no artifact_sha256 or device_profile identity field.
        for key in ("artifact_sha256", "device_profile"):
            with self.subTest(key=key):
                scenario = Scenario()
                del scenario.evidence[0]["dataset"]["identity"][key]
                scenario.rebind()
                self.assertBlocked(scenario.physical(), f"does not record '{key}'")

    def test_wrong_protocol_approval_or_evaluator_never_qualifies(self):
        for location, key, label in (
            ("protocol", "sha256", "protocol sha256"),
            ("protocol", "approval_sha256", "protocol approval sha256"),
            ("evaluator", "sha256", "evaluator sha256"),
        ):
            with self.subTest(label=label):
                scenario = Scenario()
                scenario.evidence[0][location][key] = "e" * 64
                scenario.rebind()
                self.assertBlocked(scenario.physical(), label)

    def test_draft_protocol_never_qualifies(self):
        scenario = Scenario()
        scenario.evidence[0]["protocol"]["status"] = "draft"
        scenario.evidence[0]["protocol"]["approval_sha256"] = None
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "not frozen")

    def test_rebuilt_binary_does_not_inherit_qualification(self):
        scenario = Scenario()
        scenario.manifest["xcframeworks"][0]["sha256"] = "a" * 64
        scenario.rebind_manifest()

        physical = scenario.physical()

        self.assertBlocked(physical, "another release manifest; qualification is not inherited")
        self.assertTrue(any("identity artifact_sha256" in b for b in physical["blockers"]))

    def test_changed_configuration_does_not_inherit_qualification(self):
        scenario = Scenario()
        new_config = hashlib.sha256(b"another configuration").hexdigest()
        scenario.profile()["identity"]["configuration_sha256"] = new_config
        scenario.evidence[0]["dataset"]["identity"]["configuration_sha256"] = new_config
        scenario.rebind_evidence()
        scenario.approval()["evidence_sha256"] = scenario.profile()["evidence_sha256"]

        self.assertBlocked(scenario.physical(), "profile declaration changed after approval")

    def test_declaration_for_another_manifest_is_rejected(self):
        scenario = Scenario()
        scenario.declaration["release_manifest_sha256"] = "0" * 64

        with self.assertRaisesRegex(qr.QualificationError, "another release manifest"):
            scenario.report()


class ApprovalTest(Base):
    def test_missing_approval(self):
        scenario = Scenario()
        scenario.approvals = []

        self.assertBlocked(scenario.physical(), "no qualification approval")

    def test_expired_approval(self):
        self.assertBlocked(Scenario().physical(today=datetime.date(2027, 3, 3)), "approval expired on 2027-03-02")

    def test_approval_after_report_date_or_before_evidence(self):
        self.assertBlocked(Scenario().physical(today=datetime.date(2026, 12, 1)), "dated after the report date")
        scenario = Scenario()
        scenario.approval()["approved_on"] = "2026-11-30"
        self.assertBlocked(scenario.physical(), "predates the evidence")

    def test_duplicate_approval(self):
        scenario = Scenario()
        extra = copy.deepcopy(scenario.approval())
        extra["rationale"] = "second record"
        scenario.approvals.append(extra)

        self.assertBlocked(scenario.physical(), "exactly one is accepted")

    def test_approval_for_different_evidence_set(self):
        scenario = Scenario()
        scenario.approval()["evidence_sha256"] = ["d" * 64]

        self.assertBlocked(scenario.physical(), "different evidence set")

    def test_fixture_role_is_not_owner_approval_for_recorded_evidence(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()
        scenario.approval()["approver_role"] = "synthetic_fixture"

        self.assertBlocked(scenario.physical(), "not valid for recorded evidence")

    def test_malformed_approval_is_rejected(self):
        approval = load("approval-ios.json")
        approval["expires_on"] = approval["approved_on"]

        with self.assertRaisesRegex(qr.QualificationError, "after approved_on"):
            qr.validate_approval(approval)


class OutcomeTest(Base):
    def test_documented_no_go(self):
        scenario = Scenario()
        scenario.approval()["decision"] = "NO_GO"
        scenario.approval()["rationale"] = "Synthetic no-go: false activations during speech exceed the product cost."

        physical = scenario.physical()

        self.assertEqual(qr.EXPERIMENTAL, physical["status"])
        self.assertEqual("no_go", physical["outcome"])
        self.assertIn("Synthetic no-go", physical["approval"]["rationale"])

    def test_unmet_acceptance_is_no_go_even_with_qualified_approval(self):
        scenario = Scenario()
        score = scenario.evidence[0]["scores"][1]
        score["confidence_interval"]["high"] = 0.2  # upper bound above the 0.1 limit
        scenario.rebind()

        physical = scenario.physical()

        self.assertEqual(qr.EXPERIMENTAL, physical["status"])
        self.assertEqual("no_go", physical["outcome"])
        self.assertIn("contradicts unmet acceptance", physical["notes"][0])

    def test_acceptance_uses_conservative_interval_bound(self):
        scenario = Scenario()
        scenario.evidence[0]["scores"][0]["estimate"] = 0.99
        scenario.evidence[0]["scores"][0]["confidence_interval"]["low"] = 0.90  # point estimate passes, bound fails
        scenario.rebind()

        self.assertEqual("no_go", scenario.physical()["outcome"])

    def test_acceptance_must_bound_recall_and_false_activations(self):
        scenario = Scenario()
        scenario.profile()["acceptance"] = scenario.profile()["acceptance"][:1]
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "do not bound false_activations_per_hour")

    def test_experimental_declarations_are_reported_as_declared(self):
        scenario = Scenario()
        scenario.profile()["api_stability"] = "experimental"
        scenario.profile()["implementation"] = "experimental"
        scenario.rebind()

        profile = scenario.profile_report()

        self.assertEqual(qr.EXPERIMENTAL, profile["api_stability"]["status"])
        self.assertEqual(qr.EXPERIMENTAL, profile["implementation_availability"]["status"])
        self.assertEqual(qr.EXPERIMENTAL, profile["physical_qualification"]["status"])
        self.assertEqual("implementation_not_qualified", profile["physical_qualification"]["outcome"])

    def test_artifact_missing_from_release_is_unavailable(self):
        scenario = Scenario()
        scenario.profile()["artifact"]["name"] = "KMPFaceLinkRetired"
        scenario.rebind()

        profile = scenario.profile_report()

        self.assertEqual(qr.UNAVAILABLE, profile["implementation_availability"]["status"])
        self.assertEqual(qr.UNAVAILABLE, profile["physical_qualification"]["status"])

    def test_claims_without_evidence_schema_are_not_evaluated(self):
        for claim in ("certified_intensity", "avatar_visible_behavior"):
            with self.subTest(claim=claim):
                scenario = Scenario()
                scenario.profile()["claim"] = claim
                scenario.rebind()
                physical = scenario.physical()
                self.assertBlocked(physical, f"no accepted evidence schema for {claim}")
                self.assertNotIn("detection", physical["evidence_scope"])


class EvidenceSufficiencyTest(Base):
    def test_no_measurements(self):
        scenario = Scenario()
        scenario.profile()["evidence_sha256"] = []
        scenario.rebind_approval()

        self.assertBlocked(scenario.physical(), "no measurement evidence")

    def test_referenced_evidence_not_supplied(self):
        scenario = Scenario()
        scenario.evidence = []

        self.assertBlocked(scenario.physical(), "was not supplied")

    def test_unknown_device(self):
        scenario = Scenario()
        scenario.profile()["device"]["model"] = "unknown"
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "device profile is unknown")

    def test_refused_score_is_insufficient_evidence(self):
        scenario = Scenario()
        score = scenario.evidence[0]["scores"][0]
        score.update(status="refused_insufficient_independent_units", estimate=None, confidence_interval=None)
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "insufficient independent evidence")

    def test_too_few_participants(self):
        scenario = Scenario()
        scenario.profile()["minimum_independent_participants"] = 20
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "fewer than 20")

    def test_comparator_reference_is_not_independent(self):
        scenario = Scenario().as_recorded()
        scenario.evidence[0]["dataset"]["reference_semantics"] = "agreement_with_comparator_not_ground_truth"
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "insufficient independent evidence")

    def test_same_dataset_twice_is_not_independent(self):
        scenario = Scenario()
        duplicate = copy.deepcopy(scenario.evidence[0])
        duplicate["evaluation_date"] = "2026-11-30"
        scenario.evidence.append(duplicate)
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "same dataset as another evidence report")

    def test_synthetic_evidence_is_not_recorded_evidence(self):
        scenario = Scenario()
        scenario.declaration["evidence_origin"] = qr.RECORDED
        scenario.approval()["approver_role"] = "repository_owner"
        scenario.rebind()

        self.assertBlocked(scenario.physical(), "label 'SYNTHETIC_DRY_RUN'")

    def test_recorded_evidence_path_can_qualify(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()

        report = scenario.report()

        self.assertEqual("QUALIFICATION_REPORT", report["label"])
        physical = next(p for p in report["profiles"] if p["id"] == IOS)["physical_qualification"]
        self.assertEqual(qr.QUALIFIED, physical["status"])


class CheckResultsTest(Base):
    def test_failed_required_check(self):
        scenario = Scenario()
        scenario.gate["state"] = "fail"

        profile = scenario.profile_report()

        self.assertEqual(qr.NOT_EVALUATED, profile["api_stability"]["status"])
        self.assertIn("concluded release_gate_fail", profile["api_stability"]["blockers"][0])
        self.assertEqual(qr.NOT_EVALUATED, profile["implementation_availability"]["status"])
        self.assertBlocked(profile["physical_qualification"], "implementation availability is not established")

    def test_skipped_lane(self):
        scenario = Scenario()
        scenario.candidate_result("SwiftPM consumer smoke")["conclusion"] = "skipped"

        profile = scenario.profile_report()

        self.assertEqual(qr.NOT_EVALUATED, profile["implementation_availability"]["status"])
        self.assertIn("skipped lane is not a pass", profile["implementation_availability"]["blockers"][0])
        self.assertEqual(qr.NOT_EVALUATED, profile["physical_qualification"]["status"])

    def test_conflicting_results_fail_closed(self):
        scenario = Scenario()
        scenario.candidate_checks["results"].append(
            {"name": "SwiftPM consumer smoke", "lane": "macos", "conclusion": "failure"}
        )

        self.assertIn("concluded failure", scenario.profile_report()["implementation_availability"]["blockers"][0])

    def test_results_for_other_source_or_candidate_are_ignored(self):
        scenario = Scenario()
        scenario.candidate_checks["release_manifest_sha256"] = "c" * 64
        scenario.gate["sha"] = "2" * 40

        report = scenario.report()
        profile = next(p for p in report["profiles"] if p["id"] == IOS)

        self.assertEqual(2, len(report["ignored_inputs"]))
        blockers = " ".join(profile["implementation_availability"]["blockers"])
        self.assertIn("no result for this release candidate", blockers)
        self.assertIn("no result for the release source commit", profile["api_stability"]["blockers"][0])

    def test_source_bound_results_do_not_satisfy_candidate_checks(self):
        scenario = Scenario()
        scenario.candidate_checks["release_manifest_sha256"] = None

        self.assertIn("no result for this release candidate",
                      " ".join(scenario.profile_report()["implementation_availability"]["blockers"]))


class PrivacyTest(Base):
    def test_non_aggregate_evidence_is_rejected(self):
        for path, value in ((("dataset", "participant_key"), "P-1"), (("frames",), [[0, 1]])):
            with self.subTest(key=path[-1]):
                report = load("evidence-ios.json")
                target = report
                for key in path[:-1]:
                    target = target[key]
                target[path[-1]] = value
                with self.assertRaisesRegex(qr.QualificationError, "not aggregate-only"):
                    qr.validate_evaluation_report(report)

    def test_report_carries_no_identifying_or_raw_fields(self):
        scenario = Scenario()
        scenario.approval()["approver"] = "Owner Name Not To Publish"
        text = rm.canonical_bytes(scenario.report()).decode("ascii")

        self.assertEqual([], qr._forbidden_keys(json.loads(text)))
        self.assertNotIn(scenario.approval()["approver"], text)
        self.assertNotIn(scenario.evidence[0]["dataset"]["authorization_sha256"], text)


class DeclarationValidationTest(Base):
    def test_rejects_malformed_declarations(self):
        cases = {
            "schema_version": lambda d: d.update(schema_version=2),
            "duplicate profile id": lambda d: d["profiles"].append(copy.deepcopy(d["profiles"][0])),
            "sorted and unique": lambda d: d["profiles"][0].update(evidence_sha256=["b" * 64, "a" * 64]),
            "identity.model_sha256": lambda d: d["profiles"][0]["identity"].update(model_sha256="model"),
            "claim": lambda d: d["profiles"][0].update(claim="intensity"),
            "keys differ": lambda d: d["profiles"][0].pop("known_limitations"),
        }
        for message, mutate in cases.items():
            with self.subTest(message=message):
                declaration = load("declaration.json")
                mutate(declaration)
                with self.assertRaisesRegex(qr.QualificationError, message):
                    qr.validate_declaration(declaration)


class CheckReleaseTest(Base):
    def test_fixture_report_never_supports_a_release(self):
        for channel, claimed in (("certified", (IOS,)), ("unqualified", ())):
            with self.subTest(channel=channel):
                with self.assertRaisesRegex(qr.QualificationError, "synthetic fixture"):
                    Scenario().check_release(channel, claimed)

    def test_certified_claim_matching_report(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()

        statement = scenario.check_release()

        self.assertEqual([IOS], [c["profile"] for c in statement["certified_scope"]])
        self.assertEqual(
            ["xcframework KMPFaceLinkAvatar", "maven_module kmp-facelink", "maven_module kmp-facelink-avatar"],
            statement["artifacts_without_certified_claim"],
        )
        self.assertEqual({ANDROID, INTENSITY}, {p["profile"] for p in statement["unqualified_profiles"]})

    def test_claim_of_unqualified_profile_is_refused(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()

        with self.assertRaisesRegex(qr.QualificationError, f"{INTENSITY}: .*not_evaluated"):
            scenario.check_release(claimed=(IOS, INTENSITY))
        with self.assertRaisesRegex(qr.QualificationError, "not declared"):
            scenario.check_release(claimed=("ios-unknown",))

    def test_approval_expired_by_release_date_is_refused(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()

        with self.assertRaisesRegex(qr.QualificationError, "approval expired"):
            scenario.check_release(release_date=datetime.date(2027, 4, 1))

    def test_tampered_report_is_refused(self):
        scenario = Scenario().as_recorded()
        scenario.approval()["decision"] = "NO_GO"
        scenario.rebind()
        report = scenario.report()
        ios = next(p for p in report["profiles"] if p["id"] == IOS)
        ios["physical_qualification"].update(status=qr.QUALIFIED, outcome="approved")

        with self.assertRaisesRegex(qr.QualificationError, "does not match"):
            qr.check_release(scenario.manifest, "certified", [IOS], TODAY, rm.canonical_bytes(report),
                             scenario.declaration, scenario.inputs())

    def test_report_for_another_manifest_is_refused(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()
        report_bytes = rm.canonical_bytes(scenario.report())
        other = copy.deepcopy(scenario.manifest)
        other["xcframeworks"][1]["sha256"] = "b" * 64

        with self.assertRaisesRegex(qr.QualificationError, "another release manifest"):
            qr.check_release(other, "certified", [IOS], TODAY, report_bytes, scenario.declaration, scenario.inputs())

    def test_channel_rules(self):
        scenario = Scenario().as_recorded()
        scenario.rebind()
        manifest = scenario.manifest

        with self.assertRaisesRegex(qr.QualificationError, "cannot carry qualification claims"):
            scenario.check_release("unqualified", (IOS,))
        with self.assertRaisesRegex(qr.QualificationError, "at least one profile"):
            scenario.check_release("certified", ())
        with self.assertRaisesRegex(qr.QualificationError, "requires a qualification report"):
            qr.check_release(manifest, "certified", [IOS], TODAY)

        statement = qr.check_release(manifest, "unqualified", [], TODAY)
        self.assertEqual([], statement["certified_scope"])
        self.assertEqual(4, len(statement["artifacts_without_certified_claim"]))


class DryRunCliTest(Base):
    def test_publication_dry_run_with_fixtures_refuses_and_unqualified_needs_no_report(self):
        inputs = [
            "--manifest", str(MANIFEST), "--declaration", str(FIXTURES / "declaration.json"),
            "--release-gate-json", str(FIXTURES / "release-gate.json"),
            "--checks", str(FIXTURES / "checks-candidate.json"),
            "--evidence", str(FIXTURES / "evidence-ios.json"), "--approval", str(FIXTURES / "approval-ios.json"),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            report = pathlib.Path(tmp) / "report.json"
            statement = pathlib.Path(tmp) / "statement.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as stderr:
                assembled = qr.main(["assemble", *inputs, "--evaluation-date", "2026-12-12", "--out", str(report)])
                refused = qr.main(["check-release", *inputs, "--report", str(report), "--channel", "certified",
                                   "--profile", IOS, "--release-date", "2026-12-12"])
                unqualified = qr.main(["check-release", "--manifest", str(MANIFEST), "--channel", "unqualified",
                                       "--release-date", "2026-12-12", "--out", str(statement)])
            self.assertEqual(0, assembled)
            self.assertEqual(1, refused)
            self.assertIn("synthetic fixture", stderr.getvalue())
            self.assertEqual(0, unqualified)
            self.assertEqual("unqualified", json.loads(statement.read_text())["channel"])

    def test_assemble_refuses_to_overwrite_an_input(self):
        with tempfile.TemporaryDirectory() as tmp:
            declaration = pathlib.Path(tmp) / "declaration.json"
            declaration.write_bytes((FIXTURES / "declaration.json").read_bytes())
            with contextlib.redirect_stderr(io.StringIO()) as stderr:
                status = qr.main(["assemble", "--manifest", str(MANIFEST), "--declaration", str(declaration),
                                  "--evaluation-date", "2026-12-12", "--out", str(declaration)])
            self.assertEqual(1, status)
            self.assertIn("must not overwrite", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
