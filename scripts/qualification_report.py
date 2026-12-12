#!/usr/bin/env python3
"""Assemble qualification reports for one exact release candidate and check release claims.

A qualification report joins four kinds of input and reports three things separately for every
declared profile: API stability, implementation availability and physical qualification. Each is
one of `qualified`, `experimental`, `unavailable` or `not_evaluated`, with the blockers that kept
it from `qualified`.

Inputs:
  * the release manifest (`scripts/release_manifest.py`), which fixes the source SHA, version and
    XCFramework bytes;
  * a qualification declaration (`kmp-facelink.qualification-declaration` v1) bound to that
    manifest's digest. Each profile names one artifact, capability, claim level, device profile,
    pinned model/configuration/preprocessing/protocol/evaluator identities, the required source and
    consumer checks, the evidence files and the acceptance criteria;
  * check results (`kmp-facelink.check-results` v1, or the release gate's `--json-out` decision);
  * aggregate evaluation reports (`facelink-evaluation-report/1`) and owner qualification approvals
    (`kmp-facelink.qualification-approval` v1).

Fail-closed rules: an evidence identity that differs from the pinned artifact, model,
configuration, preprocessing, protocol, protocol approval or evaluator; a missing, expired,
mismatched or duplicated approval; a missing, failed or skipped required check; a refused or
undefined score, too few independent participants or a non-independent reference; an unknown
device; and any claim level without an accepted evidence schema all keep a profile from
`qualified`. Approvals bind the release manifest digest and the profile's canonical digest, so a
new artifact or configuration never inherits an earlier qualification.

Only `candidate_detection` (event-level detection scores) has an accepted evidence schema. Certified
intensity and avatar-visible behavior stay `not_evaluated` until a separate evidence schema exists.

Evidence origin `synthetic_fixture` exists for tests: it expects synthetic labels, marks the whole
report `SYNTHETIC_FIXTURE_NOT_EVIDENCE`, and `check-release` refuses such reports for any channel.

Subcommands:
  assemble       write the canonical qualification report
  check-release  accept a release channel only when the claimed profiles match the report
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import release_manifest as rm  # noqa: E402

DECLARATION_SCHEMA = "kmp-facelink.qualification-declaration"
CHECKS_SCHEMA = "kmp-facelink.check-results"
APPROVAL_SCHEMA = "kmp-facelink.qualification-approval"
REPORT_SCHEMA = "kmp-facelink.qualification-report"
STATEMENT_SCHEMA = "kmp-facelink.release-qualification-statement"
EVALUATION_REPORT_SCHEMA = "facelink-evaluation-report/1"
SCHEMA_VERSION = 1

QUALIFIED = "qualified"
EXPERIMENTAL = "experimental"
UNAVAILABLE = "unavailable"
NOT_EVALUATED = "not_evaluated"

RECORDED = "recorded"
SYNTHETIC_FIXTURE = "synthetic_fixture"
ORIGIN_EXPECTATIONS = {
    RECORDED: {
        "evidence_label": "AUTHORIZED_PRIVATE_ESTIMATE",
        "data_class": "authorized_private",
        "reference_semantics": "independent_annotation",
        "approver_role": "repository_owner",
        "label": "QUALIFICATION_REPORT",
    },
    SYNTHETIC_FIXTURE: {
        "evidence_label": "SYNTHETIC_DRY_RUN",
        "data_class": "synthetic",
        "reference_semantics": "constructed_synthetic_truth",
        "approver_role": "synthetic_fixture",
        "label": "SYNTHETIC_FIXTURE_NOT_EVIDENCE",
    },
}

CLAIMS = ("candidate_detection", "certified_intensity", "avatar_visible_behavior")
# Claim level -> metrics an acceptance criterion may use, and the metrics it must bound.
DETECTION_METRICS = frozenset(
    {"event_recall", "false_activations_per_hour", "onset_error_ms", "offset_error_ms", "availability"}
)
QUALIFIABLE_CLAIMS = {"candidate_detection": (DETECTION_METRICS, ("event_recall", "false_activations_per_hour"))}
CLAIM_SCOPE = {
    "candidate_detection": "candidate observation/detection events",
    "certified_intensity": "certified continuous intensity",
    "avatar_visible_behavior": "avatar-visible behavior",
}
API_DECLARATIONS = ("stable", "experimental", "unavailable")
IMPLEMENTATION_DECLARATIONS = ("available", "experimental", "unavailable")
ARTIFACT_KINDS = ("xcframework", "maven_module")
CHECK_SCOPES = ("source", "candidate")
DECISIONS = ("QUALIFIED", "NO_GO")
COMPARATORS = {">=": "confidence_interval_low", "<=": "confidence_interval_high"}
UNKNOWN_VALUES = frozenset({"", "unknown", "n/a", "none"})

# Evidence identity fields, each compared with the declaration or the release manifest.
EVIDENCE_IDENTITY_FIELDS = (
    "sdk_source_commit", "artifact_sha256", "model_sha256", "configuration_sha256",
    "preprocessing_id", "candidate_id", "device_profile",
)
# Keys that would mean an evidence file is not aggregate-only.
FORBIDDEN_EVIDENCE_KEYS = frozenset({
    "participant_key", "session_key", "device_key", "take_key", "takes", "sessions", "payload",
    "payloads", "samples", "frames", "landmarks", "dataset_id", "authorization_ref", "consent_ref",
})

DECLARATION_KEYS = {"schema", "schema_version", "evidence_origin", "release_manifest_sha256", "profiles"}
PROFILE_KEYS = {
    "id", "artifact", "capability", "claim", "api_stability", "implementation", "device", "identity",
    "api_checks", "implementation_checks", "evidence_sha256", "acceptance",
    "minimum_independent_participants", "known_limitations",
}
DEVICE_KEYS = {"profile_id", "platform", "model", "os"}
IDENTITY_KEYS = {
    "model_sha256", "configuration_sha256", "preprocessing_id", "candidate_id", "protocol_sha256",
    "protocol_approval_sha256", "evaluator_sha256",
}
CHECK_REF_KEYS = {"name", "lane", "scope"}
CRITERION_KEYS = {"score", "metric", "comparator", "value"}
CHECKS_KEYS = {"schema", "schema_version", "source_sha", "release_manifest_sha256", "results"}
RESULT_KEYS = {"name", "lane", "conclusion"}
APPROVAL_KEYS = {
    "schema", "schema_version", "profile_id", "profile_sha256", "release_manifest_sha256",
    "evidence_sha256", "decision", "approver_role", "approver", "approved_on", "expires_on", "rationale",
}

SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")
DATE_PATTERN = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
ID_PATTERN = re.compile(r"^[a-z0-9][a-z0-9_.-]{0,79}$")

CLAIM_POLICY = (
    "A certified release claim is supported only for a profile whose API stability, implementation "
    "availability and physical qualification are all qualified, and only within its evidence scope, "
    "device profile and configuration. Every other artifact and profile is unqualified."
)


class QualificationError(Exception):
    """An input is malformed or a claim cannot be accepted."""


# ---------------------------------------------------------------------------------------------
# Small validators


def _object(value: Any, path: str, keys: set[str]) -> dict:
    if not isinstance(value, dict):
        raise QualificationError(f"{path}: expected a JSON object")
    if set(value) != keys:
        raise QualificationError(
            f"{path}: keys differ: missing {sorted(keys - set(value))}, unknown {sorted(set(value) - keys)}"
        )
    return value


def _string(value: Any, path: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise QualificationError(f"{path}: expected a non-empty string")
    return value


def _choice(value: Any, path: str, choices: tuple[str, ...]) -> str:
    if value not in choices:
        raise QualificationError(f"{path}: expected one of {list(choices)}, got {value!r}")
    return value


def _sha256(value: Any, path: str) -> str:
    if not isinstance(value, str) or not SHA256_PATTERN.match(value):
        raise QualificationError(f"{path}: expected a lowercase SHA-256 hex digest")
    return value


def _date(value: Any, path: str) -> _dt.date:
    if not isinstance(value, str) or not DATE_PATTERN.match(value):
        raise QualificationError(f"{path}: expected YYYY-MM-DD")
    try:
        return _dt.date.fromisoformat(value)
    except ValueError as error:
        raise QualificationError(f"{path}: {error}") from error


def _schema(obj: dict, path: str, schema: str) -> None:
    if obj.get("schema") != schema:
        raise QualificationError(f"{path}: unknown schema {obj.get('schema')!r}")
    version = obj.get("schema_version")
    if isinstance(version, bool) or version != SCHEMA_VERSION:
        raise QualificationError(f"{path}: unsupported schema_version {version!r}")


def _list(value: Any, path: str) -> list:
    if not isinstance(value, list):
        raise QualificationError(f"{path}: expected a list")
    return value


def canonical_digest(value: Any) -> str:
    return hashlib.sha256(rm.canonical_bytes(value)).hexdigest()


# ---------------------------------------------------------------------------------------------
# Input validation


def validate_declaration(obj: Any) -> dict:
    _object(obj, "declaration", DECLARATION_KEYS)
    _schema(obj, "declaration", DECLARATION_SCHEMA)
    _choice(obj["evidence_origin"], "declaration.evidence_origin", (RECORDED, SYNTHETIC_FIXTURE))
    _sha256(obj["release_manifest_sha256"], "declaration.release_manifest_sha256")
    profiles = _list(obj["profiles"], "declaration.profiles")
    if not profiles:
        raise QualificationError("declaration.profiles: must not be empty")
    ids = [_validate_profile(profile, f"declaration.profiles[{i}]") for i, profile in enumerate(profiles)]
    if len(set(ids)) != len(ids):
        raise QualificationError("declaration.profiles: duplicate profile id")
    return obj


def _validate_profile(profile: Any, path: str) -> str:
    _object(profile, path, PROFILE_KEYS)
    if not isinstance(profile["id"], str) or not ID_PATTERN.match(profile["id"]):
        raise QualificationError(f"{path}.id: expected a lowercase identifier")
    artifact = _object(profile["artifact"], f"{path}.artifact", {"kind", "name"})
    _choice(artifact["kind"], f"{path}.artifact.kind", ARTIFACT_KINDS)
    _string(artifact["name"], f"{path}.artifact.name")
    _string(profile["capability"], f"{path}.capability")
    _choice(profile["claim"], f"{path}.claim", CLAIMS)
    _choice(profile["api_stability"], f"{path}.api_stability", API_DECLARATIONS)
    _choice(profile["implementation"], f"{path}.implementation", IMPLEMENTATION_DECLARATIONS)
    device = _object(profile["device"], f"{path}.device", DEVICE_KEYS)
    for key in sorted(DEVICE_KEYS):
        if not isinstance(device[key], str):
            raise QualificationError(f"{path}.device.{key}: expected a string")
    identity = _object(profile["identity"], f"{path}.identity", IDENTITY_KEYS)
    for key in sorted(IDENTITY_KEYS - {"preprocessing_id", "candidate_id"}):
        _sha256(identity[key], f"{path}.identity.{key}")
    _string(identity["preprocessing_id"], f"{path}.identity.preprocessing_id")
    _string(identity["candidate_id"], f"{path}.identity.candidate_id")
    for key in ("api_checks", "implementation_checks"):
        refs = _list(profile[key], f"{path}.{key}")
        for index, ref in enumerate(refs):
            _object(ref, f"{path}.{key}[{index}]", CHECK_REF_KEYS)
            _string(ref["name"], f"{path}.{key}[{index}].name")
            _string(ref["lane"], f"{path}.{key}[{index}].lane")
            _choice(ref["scope"], f"{path}.{key}[{index}].scope", CHECK_SCOPES)
    evidence = _list(profile["evidence_sha256"], f"{path}.evidence_sha256")
    for index, digest in enumerate(evidence):
        _sha256(digest, f"{path}.evidence_sha256[{index}]")
    if evidence != sorted(set(evidence)):
        raise QualificationError(f"{path}.evidence_sha256: must be sorted and unique")
    for index, criterion in enumerate(_list(profile["acceptance"], f"{path}.acceptance")):
        _object(criterion, f"{path}.acceptance[{index}]", CRITERION_KEYS)
        _string(criterion["score"], f"{path}.acceptance[{index}].score")
        _string(criterion["metric"], f"{path}.acceptance[{index}].metric")
        _choice(criterion["comparator"], f"{path}.acceptance[{index}].comparator", tuple(COMPARATORS))
        value = criterion["value"]
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise QualificationError(f"{path}.acceptance[{index}].value: expected a number")
    minimum = profile["minimum_independent_participants"]
    if isinstance(minimum, bool) or not isinstance(minimum, int) or minimum < 1:
        raise QualificationError(f"{path}.minimum_independent_participants: expected a positive integer")
    for index, item in enumerate(_list(profile["known_limitations"], f"{path}.known_limitations")):
        _string(item, f"{path}.known_limitations[{index}]")
    return profile["id"]


def validate_check_results(obj: Any) -> dict:
    _object(obj, "check results", CHECKS_KEYS)
    _schema(obj, "check results", CHECKS_SCHEMA)
    if not isinstance(obj["source_sha"], str) or not rm.SHA_PATTERN.match(obj["source_sha"]):
        raise QualificationError("check results.source_sha: expected a full lowercase commit SHA")
    if obj["release_manifest_sha256"] is not None:
        _sha256(obj["release_manifest_sha256"], "check results.release_manifest_sha256")
    for index, result in enumerate(_list(obj["results"], "check results.results")):
        _object(result, f"check results.results[{index}]", RESULT_KEYS)
        for key in sorted(RESULT_KEYS):
            _string(result[key], f"check results.results[{index}].{key}")
    return obj


def release_gate_as_check_results(decision: Any) -> dict:
    """Convert `release_gate.py --json-out` into check results for the CI lane of its SHA."""
    if not isinstance(decision, dict) or not {"sha", "required", "state"} <= set(decision):
        raise QualificationError("release gate decision: expected sha, required and state")
    if not isinstance(decision["sha"], str) or not rm.SHA_PATTERN.match(decision["sha"]):
        raise QualificationError("release gate decision.sha: expected a full lowercase commit SHA")
    names = _list(decision["required"], "release gate decision.required")
    conclusion = "success" if decision["state"] == "pass" else f"release_gate_{decision['state']}"
    return validate_check_results({
        "schema": CHECKS_SCHEMA,
        "schema_version": SCHEMA_VERSION,
        "source_sha": decision["sha"],
        "release_manifest_sha256": None,
        "results": [{"name": name, "lane": "ci", "conclusion": conclusion} for name in names],
    })


def validate_approval(obj: Any) -> dict:
    _object(obj, "approval", APPROVAL_KEYS)
    _schema(obj, "approval", APPROVAL_SCHEMA)
    _string(obj["profile_id"], "approval.profile_id")
    _sha256(obj["profile_sha256"], "approval.profile_sha256")
    _sha256(obj["release_manifest_sha256"], "approval.release_manifest_sha256")
    evidence = _list(obj["evidence_sha256"], "approval.evidence_sha256")
    for index, digest in enumerate(evidence):
        _sha256(digest, f"approval.evidence_sha256[{index}]")
    if evidence != sorted(set(evidence)):
        raise QualificationError("approval.evidence_sha256: must be sorted and unique")
    _choice(obj["decision"], "approval.decision", DECISIONS)
    roles = tuple(expectation["approver_role"] for expectation in ORIGIN_EXPECTATIONS.values())
    _choice(obj["approver_role"], "approval.approver_role", roles)
    _string(obj["approver"], "approval.approver")
    if _date(obj["expires_on"], "approval.expires_on") <= _date(obj["approved_on"], "approval.approved_on"):
        raise QualificationError("approval.expires_on: must be after approved_on")
    _string(obj["rationale"], "approval.rationale")
    return obj


def _forbidden_keys(value: Any, path: str = "evidence") -> list[str]:
    found = []
    if isinstance(value, dict):
        for key, item in value.items():
            # A plain integer under such a key is an aggregate count (for example counts.sessions).
            is_count = isinstance(item, int) and not isinstance(item, bool)
            if key in FORBIDDEN_EVIDENCE_KEYS and not is_count:
                found.append(f"{path}.{key}")
            found += _forbidden_keys(item, f"{path}.{key}")
    elif isinstance(value, list):
        for index, item in enumerate(value):
            found += _forbidden_keys(item, f"{path}[{index}]")
    return found


def validate_evaluation_report(obj: Any) -> dict:
    """Shape checks for the aggregate fields this assembler reads; the evaluator owns the rest."""
    if not isinstance(obj, dict) or obj.get("schema_version") != EVALUATION_REPORT_SCHEMA:
        raise QualificationError(f"evidence: expected schema_version {EVALUATION_REPORT_SCHEMA!r}")
    forbidden = _forbidden_keys(obj)
    if forbidden:
        raise QualificationError("evidence is not aggregate-only: " + ", ".join(forbidden))
    for key in ("evidence_label", "protocol", "dataset", "evaluator", "counts", "scores"):
        if key not in obj:
            raise QualificationError(f"evidence.{key}: missing")
    _date(obj.get("evaluation_date"), "evidence.evaluation_date")
    for key in ("protocol", "dataset", "evaluator", "counts"):
        if not isinstance(obj[key], dict):
            raise QualificationError(f"evidence.{key}: expected an object")
    if not isinstance(obj["dataset"].get("identity"), dict):
        raise QualificationError("evidence.dataset.identity: expected an object")
    for index, score in enumerate(_list(obj["scores"], "evidence.scores")):
        if not isinstance(score, dict) or not {"id", "metric", "status"} <= set(score):
            raise QualificationError(f"evidence.scores[{index}]: expected id, metric and status")
    return obj


# ---------------------------------------------------------------------------------------------
# Assembly


@dataclass
class Inputs:
    """Validated inputs, each keyed by the SHA-256 of the file bytes it came from."""

    checks: list[tuple[str, dict]] = field(default_factory=list)
    evidence: dict[str, dict] = field(default_factory=dict)
    approvals: list[tuple[str, dict]] = field(default_factory=list)


@dataclass
class _Result:
    conclusion: str
    candidate_bound: bool


def _index_checks(manifest: dict, manifest_sha: str, inputs: Inputs) -> tuple[dict, list[str]]:
    index: dict[tuple[str, str], list[_Result]] = {}
    ignored = []
    for digest, checks in inputs.checks:
        if checks["source_sha"] != manifest["source_sha"]:
            ignored.append(f"check results {digest}: source_sha {checks['source_sha']} is not the release source")
            continue
        bound = checks["release_manifest_sha256"]
        if bound is not None and bound != manifest_sha:
            ignored.append(f"check results {digest}: bound to another release manifest")
            continue
        for result in checks["results"]:
            index.setdefault((result["name"], result["lane"]), []).append(
                _Result(result["conclusion"], bound is not None)
            )
    return index, ignored


def _evaluate_checks(refs: list[dict], index: dict) -> tuple[list[dict], list[str]]:
    rows, blockers = [], []
    for ref in refs:
        found = [r for r in index.get((ref["name"], ref["lane"]), []) if ref["scope"] == "source" or r.candidate_bound]
        label = f"required check '{ref['name']}' ({ref['lane']})"
        if not found:
            target = "this release candidate" if ref["scope"] == "candidate" else "the release source commit"
            blockers.append(f"{label} has no result for {target}")
            result = "missing"
        else:
            bad = sorted({r.conclusion for r in found if r.conclusion != "success"})
            result = bad[0] if bad else "success"
            if "skipped" in bad:
                blockers.append(f"{label} was skipped; a skipped lane is not a pass")
            elif bad:
                blockers.append(f"{label} concluded {', '.join(bad)}")
        rows.append({**ref, "result": result})
    return rows, blockers


def _artifact(manifest: dict, artifact: dict) -> tuple[bool, str | None]:
    if artifact["kind"] == "xcframework":
        entry = next((e for e in manifest["xcframeworks"] if e["name"] == artifact["name"]), None)
        return entry is not None, None if entry is None else entry["sha256"]
    return artifact["name"] in manifest["maven_modules"], None


def _api_stability(profile: dict, index: dict) -> dict:
    declared = profile["api_stability"]
    rows, blockers = _evaluate_checks(profile["api_checks"], index)
    if declared != "stable":
        # A declared experimental or unavailable API is reported as declared; checks stay informative.
        status = EXPERIMENTAL if declared == "experimental" else UNAVAILABLE
        return {"declared": declared, "status": status, "checks": rows, "blockers": []}
    if not profile["api_checks"]:
        blockers.append("stable API declared without any API check")
    return {"declared": declared, "status": NOT_EVALUATED if blockers else QUALIFIED, "checks": rows,
            "blockers": blockers}


def _implementation(profile: dict, index: dict, present: bool) -> dict:
    declared = profile["implementation"]
    rows, blockers = _evaluate_checks(profile["implementation_checks"], index)
    if declared == "unavailable":
        return {"declared": declared, "status": UNAVAILABLE, "checks": rows, "blockers": []}
    if not present:
        artifact = profile["artifact"]
        return {"declared": declared, "status": UNAVAILABLE, "checks": rows,
                "blockers": [f"{artifact['kind']} {artifact['name']} is not in the release manifest"]}
    if declared == "experimental":
        return {"declared": declared, "status": EXPERIMENTAL, "checks": rows, "blockers": []}
    if not profile["implementation_checks"]:
        blockers.append("available implementation declared without any source or consumer check")
    return {"declared": declared, "status": NOT_EVALUATED if blockers else QUALIFIED, "checks": rows,
            "blockers": blockers}


def _expected_identity(profile: dict, manifest: dict, artifact_sha: str | None) -> dict:
    identity = profile["identity"]
    return {
        "sdk_source_commit": manifest["source_sha"],
        "artifact_sha256": artifact_sha,
        "model_sha256": identity["model_sha256"],
        "configuration_sha256": identity["configuration_sha256"],
        "preprocessing_id": identity["preprocessing_id"],
        "candidate_id": identity["candidate_id"],
        "device_profile": profile["device"]["profile_id"],
    }


def _evidence_blockers(
    digest: str, report: dict, profile: dict, expected: dict, origin: str, today: _dt.date,
) -> list[str]:
    want = ORIGIN_EXPECTATIONS[origin]
    identity = profile["identity"]
    prefix = f"evidence {digest[:12]}"
    blockers = []
    if report["evidence_label"] != want["evidence_label"]:
        blockers.append(
            f"{prefix}: label {report['evidence_label']!r}, expected {want['evidence_label']!r} for {origin} evidence"
        )
    dataset, protocol = report["dataset"], report["protocol"]
    if dataset.get("data_class") != want["data_class"]:
        blockers.append(f"{prefix}: data class {dataset.get('data_class')!r}, expected {want['data_class']!r}")
    if dataset.get("reference_semantics") != want["reference_semantics"]:
        blockers.append(
            f"{prefix}: reference {dataset.get('reference_semantics')!r} is not {want['reference_semantics']!r}; "
            "insufficient independent evidence"
        )
    if protocol.get("status") != "frozen" or not protocol.get("approval_sha256"):
        blockers.append(f"{prefix}: protocol is not frozen with an owner approval record")
    pinned = (
        ("protocol", protocol.get("sha256"), identity["protocol_sha256"]),
        ("protocol approval", protocol.get("approval_sha256"), identity["protocol_approval_sha256"]),
        ("evaluator", report["evaluator"].get("sha256"), identity["evaluator_sha256"]),
    )
    for name, actual, wanted in pinned:
        if actual != wanted:
            blockers.append(f"{prefix}: {name} sha256 {actual!r} is not the pinned {wanted}")
    for key in EVIDENCE_IDENTITY_FIELDS:
        actual = dataset["identity"].get(key)
        if actual is None:
            blockers.append(f"{prefix}: identity does not record {key!r}")
        elif actual != expected[key]:
            blockers.append(f"{prefix}: identity {key} {actual!r} is not {expected[key]!r}")
    if _dt.date.fromisoformat(report["evaluation_date"]) > today:
        blockers.append(f"{prefix}: evaluated after the report date")
    return blockers


def _score_rows(report: dict) -> list[dict]:
    rows = []
    for score in report["scores"]:
        interval = score.get("confidence_interval") or {}
        rows.append({
            "id": score["id"],
            "metric": score["metric"],
            "status": score["status"],
            "estimate": score.get("estimate"),
            "confidence_interval_low": interval.get("low"),
            "confidence_interval_high": interval.get("high"),
            "confidence_level": interval.get("level"),
            "independent_participants_with_denominator": score.get("independent_participants_with_denominator"),
        })
    return rows


def _acceptance(profile: dict, evidence_rows: list[dict]) -> tuple[list[dict], list[str]]:
    criteria, blockers = [], []
    allowed, required = QUALIFIABLE_CLAIMS[profile["claim"]]
    minimum = profile["minimum_independent_participants"]
    bounded = {criterion["metric"] for criterion in profile["acceptance"]}
    missing = [metric for metric in required if metric not in bounded]
    if missing:
        blockers.append("acceptance criteria do not bound " + ", ".join(missing))
    for criterion in profile["acceptance"]:
        label = f"acceptance {criterion['score']}"
        bound = COMPARATORS[criterion["comparator"]]
        row = {**criterion, "bound": bound, "observed": [], "met": None}
        criteria.append(row)
        if criterion["metric"] not in allowed:
            blockers.append(f"{label}: metric {criterion['metric']!r} is not accepted for {profile['claim']}")
            continue
        scores = [s for e in evidence_rows for s in e["scores"] if s["id"] == criterion["score"]]
        if not scores:
            blockers.append(f"{label}: no evidence reports this score")
            continue
        usable = True
        for score in scores:
            if score["metric"] != criterion["metric"]:
                blockers.append(f"{label}: evidence metric {score['metric']!r} is not {criterion['metric']!r}")
                usable = False
            elif score["status"] != "estimated":
                blockers.append(f"{label}: score status {score['status']!r}; insufficient independent evidence")
                usable = False
            elif (score["independent_participants_with_denominator"] or 0) < minimum:
                blockers.append(
                    f"{label}: {score['independent_participants_with_denominator']} independent participants, "
                    f"fewer than {minimum}"
                )
                usable = False
            elif not isinstance(score[bound], (int, float)) or isinstance(score[bound], bool):
                blockers.append(f"{label}: evidence has no {bound}")
                usable = False
            else:
                row["observed"].append(score[bound])
        if usable:
            value = criterion["value"]
            row["met"] = all(o >= value if criterion["comparator"] == ">=" else o <= value for o in row["observed"])
    return criteria, blockers


def _approval(profile: dict, profile_sha: str, manifest_sha: str, inputs: Inputs, origin: str,
              today: _dt.date, latest_evidence: _dt.date | None) -> tuple[dict | None, list[str]]:
    matches = [(digest, a) for digest, a in inputs.approvals if a["profile_id"] == profile["id"]]
    if not matches:
        return None, ["no qualification approval for this profile"]
    if len(matches) > 1:
        return None, [f"{len(matches)} qualification approvals for this profile; exactly one is accepted"]
    digest, approval = matches[0]
    approved_on = _dt.date.fromisoformat(approval["approved_on"])
    expires_on = _dt.date.fromisoformat(approval["expires_on"])
    blockers = []
    if approval["approver_role"] != ORIGIN_EXPECTATIONS[origin]["approver_role"]:
        blockers.append(f"approval role {approval['approver_role']!r} is not valid for {origin} evidence")
    if approval["release_manifest_sha256"] != manifest_sha:
        blockers.append("approval belongs to another release manifest; qualification is not inherited")
    if approval["profile_sha256"] != profile_sha:
        blockers.append("profile declaration changed after approval; qualification is not inherited")
    if approval["evidence_sha256"] != profile["evidence_sha256"]:
        blockers.append("approval reviewed a different evidence set")
    if today > expires_on:
        blockers.append(f"approval expired on {approval['expires_on']}")
    if today < approved_on:
        blockers.append(f"approval is dated after the report date ({approval['approved_on']})")
    if latest_evidence is not None and approved_on < latest_evidence:
        blockers.append("approval predates the evidence it binds")
    summary = {
        "sha256": digest,
        "decision": approval["decision"],
        "approved_on": approval["approved_on"],
        "expires_on": approval["expires_on"],
        "rationale": approval["rationale"],
    }
    return summary, blockers


def _device_known(device: dict) -> bool:
    return all(device[key].strip().lower() not in UNKNOWN_VALUES for key in sorted(DEVICE_KEYS))


def _evidence_scope(profile: dict, artifact_sha: str | None) -> str:
    device = profile["device"]
    return (
        f"{CLAIM_SCOPE[profile['claim']]} for {profile['capability']} on device profile "
        f"{device['profile_id']} ({device['platform']}, {device['model']}, {device['os']}), "
        f"{profile['artifact']['kind']} {profile['artifact']['name']} sha256 {artifact_sha or 'not recorded'}, "
        f"configuration sha256 {profile['identity']['configuration_sha256']}, "
        f"model sha256 {profile['identity']['model_sha256']}, preprocessing {profile['identity']['preprocessing_id']}"
    )


def _physical(profile: dict, profile_sha: str, manifest: dict, manifest_sha: str, inputs: Inputs,
              origin: str, today: _dt.date, implementation: str, artifact_sha: str | None) -> dict:
    blockers: list[str] = []
    result = {"status": NOT_EVALUATED, "outcome": None, "claim": profile["claim"],
              "evidence_scope": _evidence_scope(profile, artifact_sha), "evidence": [], "acceptance": [],
              "approval": None, "blockers": blockers, "notes": []}
    if implementation == UNAVAILABLE:
        result["status"] = UNAVAILABLE
        return result
    if profile["claim"] not in QUALIFIABLE_CLAIMS:
        blockers.append(f"no accepted evidence schema for {profile['claim']}; only candidate_detection can qualify")
        return result
    if profile["artifact"]["kind"] == "maven_module":
        blockers.append(
            "the release manifest records no binary digest for Maven modules; exact-binary evidence cannot be bound"
        )
    if implementation == NOT_EVALUATED:
        blockers.append("implementation availability is not established for this release candidate")
    if not _device_known(profile["device"]):
        blockers.append("device profile is unknown; evidence cannot be scoped to a device, OS and configuration")
    if not profile["evidence_sha256"]:
        blockers.append("no measurement evidence")
        return result

    expected = _expected_identity(profile, manifest, artifact_sha)
    reports, dataset_digests = [], set()
    for digest in profile["evidence_sha256"]:
        report = inputs.evidence.get(digest)
        if report is None:
            blockers.append(f"evidence {digest[:12]} was not supplied")
            continue
        blockers += _evidence_blockers(digest, report, profile, expected, origin, today)
        dataset_digest = report["dataset"].get("manifest_sha256")
        if dataset_digest in dataset_digests:
            blockers.append(f"evidence {digest[:12]}: same dataset as another evidence report; not independent")
        dataset_digests.add(dataset_digest)
        reports.append(report)
        result["evidence"].append({
            "sha256": digest,
            "evidence_label": report["evidence_label"],
            "data_class": report["dataset"].get("data_class"),
            "reference_semantics": report["dataset"].get("reference_semantics"),
            "evaluation_date": report["evaluation_date"],
            "counts": {k: report["counts"].get(k) for k in ("participants", "sessions", "devices", "scored_takes")},
            "scores": _score_rows(report),
        })
    if not reports:
        return result

    result["acceptance"], acceptance_blockers = _acceptance(profile, result["evidence"])
    blockers += acceptance_blockers
    latest = max(_dt.date.fromisoformat(r["evaluation_date"]) for r in reports)
    result["approval"], approval_blockers = _approval(profile, profile_sha, manifest_sha, inputs, origin, today, latest)
    blockers += approval_blockers
    if blockers:
        return result

    unmet = [c["score"] for c in result["acceptance"] if c["met"] is False]
    if unmet or result["approval"]["decision"] == "NO_GO":
        if unmet and result["approval"]["decision"] == "QUALIFIED":
            result["notes"].append(
                "approval decision QUALIFIED contradicts unmet acceptance criteria: " + ", ".join(unmet)
            )
        result["status"], result["outcome"] = EXPERIMENTAL, "no_go"
    elif implementation != QUALIFIED:
        result["status"], result["outcome"] = EXPERIMENTAL, "implementation_not_qualified"
    else:
        result["status"], result["outcome"] = QUALIFIED, "approved"
    return result


def _limitations(profile: dict, origin: str) -> list[str]:
    automatic = []
    if origin == SYNTHETIC_FIXTURE:
        automatic.append("SYNTHETIC FIXTURE: not evidence about people, devices or product quality.")
    if profile["claim"] == "candidate_detection":
        automatic.append(
            "Detection-event scores only; they are not certified continuous intensity and not avatar-visible behavior."
        )
    automatic.append(
        "Scoped to the declared device profile, OS and configuration; other devices and settings are not evaluated."
    )
    return list(profile["known_limitations"]) + automatic


def assemble(manifest: dict, declaration: dict, inputs: Inputs, today: _dt.date) -> dict:
    """Build the canonical qualification report. Mismatches become blockers, never `qualified`."""
    rm.validate(manifest)
    validate_declaration(declaration)
    manifest_sha = rm.manifest_digest(manifest)
    if declaration["release_manifest_sha256"] != manifest_sha:
        raise QualificationError("declaration is bound to another release manifest")
    origin = declaration["evidence_origin"]
    index, ignored = _index_checks(manifest, manifest_sha, inputs)

    profiles = []
    for profile in sorted(declaration["profiles"], key=lambda p: p["id"]):
        profile_sha = canonical_digest(profile)
        present, artifact_sha = _artifact(manifest, profile["artifact"])
        api = _api_stability(profile, index)
        implementation = _implementation(profile, index, present)
        physical = _physical(profile, profile_sha, manifest, manifest_sha, inputs, origin, today,
                             implementation["status"], artifact_sha)
        profiles.append({
            "id": profile["id"],
            "profile_sha256": profile_sha,
            "artifact": {**profile["artifact"], "sha256": artifact_sha, "in_release": present},
            "capability": profile["capability"],
            "device": dict(profile["device"]),
            "identity": dict(profile["identity"]),
            "api_stability": api,
            "implementation_availability": implementation,
            "physical_qualification": physical,
            "known_limitations": _limitations(profile, origin),
        })
    referenced = {d for p in declaration["profiles"] for d in p["evidence_sha256"]}
    unreferenced = sorted(set(inputs.evidence) - referenced)
    ignored += [f"evidence {digest[:12]} is not referenced by any profile" for digest in unreferenced]
    return {
        "schema": REPORT_SCHEMA,
        "schema_version": SCHEMA_VERSION,
        "label": ORIGIN_EXPECTATIONS[origin]["label"],
        "evidence_origin": origin,
        "evaluation_date": today.isoformat(),
        "release": {k: manifest[k] for k in ("source_sha", "version", "tag")} | {"manifest_sha256": manifest_sha},
        "declaration_sha256": canonical_digest(declaration),
        "inputs": {
            "check_results_sha256": sorted(d for d, _ in inputs.checks),
            "evidence_sha256": sorted(inputs.evidence),
            "approvals_sha256": sorted(d for d, _ in inputs.approvals),
        },
        "ignored_inputs": ignored,
        "claim_policy": CLAIM_POLICY,
        "profiles": profiles,
    }


# ---------------------------------------------------------------------------------------------
# Release claim check


def _certified(profile: dict) -> bool:
    return all(
        profile[key]["status"] == QUALIFIED
        for key in ("api_stability", "implementation_availability", "physical_qualification")
    )


def _statuses(profile: dict) -> dict:
    return {
        "api_stability": profile["api_stability"]["status"],
        "implementation_availability": profile["implementation_availability"]["status"],
        "physical_qualification": profile["physical_qualification"]["status"],
    }


def check_release(manifest: dict, channel: str, claimed: list[str], release_date: _dt.date,
                  report_bytes: bytes | None = None, declaration: dict | None = None,
                  inputs: Inputs | None = None) -> dict:
    """Return the release qualification statement, or raise when the claim is not supported."""
    rm.validate(manifest)
    manifest_sha = rm.manifest_digest(manifest)
    if len(set(claimed)) != len(claimed):
        raise QualificationError("a profile is claimed twice")
    current = None
    if report_bytes is not None:
        if declaration is None or inputs is None:
            raise QualificationError("a report is checked only together with its declaration and inputs")
        try:
            report = json.loads(report_bytes.decode("ascii"))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise QualificationError(f"report: not canonical ASCII JSON ({error})") from error
        if not isinstance(report, dict):
            raise QualificationError("report: expected a JSON object")
        _schema(report, "report", REPORT_SCHEMA)
        if report.get("evidence_origin") != RECORDED:
            raise QualificationError("report is a synthetic fixture; fixtures never support a release")
        if report.get("release", {}).get("manifest_sha256") != manifest_sha:
            raise QualificationError("report belongs to another release manifest")
        report_date = _date(report.get("evaluation_date"), "report.evaluation_date")
        regenerated = assemble(manifest, declaration, inputs, report_date)
        if rm.canonical_bytes(regenerated) != report_bytes:
            raise QualificationError("report does not match what its declaration and inputs produce")
        current = assemble(manifest, declaration, inputs, release_date)

    by_id = {p["id"]: p for p in current["profiles"]} if current else {}
    if channel == "unqualified":
        if claimed:
            raise QualificationError("an unqualified channel cannot carry qualification claims")
    else:
        if not claimed:
            raise QualificationError("a certified channel must claim at least one profile")
        if current is None:
            raise QualificationError("a certified channel requires a qualification report")
        reasons = []
        for profile_id in claimed:
            profile = by_id.get(profile_id)
            if profile is None:
                reasons.append(f"{profile_id}: not declared in the report")
            elif not _certified(profile):
                blockers = (profile["api_stability"]["blockers"] + profile["implementation_availability"]["blockers"]
                            + profile["physical_qualification"]["blockers"])
                reasons.append(f"{profile_id}: {_statuses(profile)}" + (f"; {blockers[0]}" if blockers else ""))
        if reasons:
            raise QualificationError("claim not supported on " + release_date.isoformat() + ": " + " | ".join(reasons))

    certified = [by_id[p] for p in sorted(claimed)]
    covered = {(p["artifact"]["kind"], p["artifact"]["name"]) for p in certified}
    artifacts = [("xcframework", entry["name"]) for entry in manifest["xcframeworks"]]
    artifacts += [("maven_module", module) for module in manifest["maven_modules"]]
    return {
        "schema": STATEMENT_SCHEMA,
        "schema_version": SCHEMA_VERSION,
        "channel": channel,
        "release_date": release_date.isoformat(),
        "release": {k: manifest[k] for k in ("source_sha", "version", "tag")} | {"manifest_sha256": manifest_sha},
        "certified_scope": [
            {"profile": p["id"], "evidence_scope": p["physical_qualification"]["evidence_scope"],
             "known_limitations": p["known_limitations"]}
            for p in certified
        ],
        "unqualified_profiles": [
            {"profile": profile_id, **_statuses(by_id[profile_id])}
            for profile_id in sorted(by_id) if profile_id not in claimed
        ],
        "artifacts_without_certified_claim": [
            f"{kind} {name}" for kind, name in artifacts if (kind, name) not in covered
        ],
        "claim_policy": CLAIM_POLICY,
    }


# ---------------------------------------------------------------------------------------------
# Rendering and CLI


def render_report_markdown(report: dict) -> str:
    lines = [f"## Qualification report ({report['label']})", "",
             f"- Release: `{report['release']['tag']}` source `{report['release']['source_sha']}`",
             f"- Manifest sha256: `{report['release']['manifest_sha256']}`",
             f"- Evaluation date: {report['evaluation_date']}", "",
             "| Profile | API stability | Implementation | Physical qualification |", "|---|---|---|---|"]
    for p in report["profiles"]:
        s = _statuses(p)
        lines.append(f"| `{p['id']}` | {s['api_stability']} | {s['implementation_availability']} | "
                     f"{s['physical_qualification']} |")
    for p in report["profiles"]:
        blockers = (p["api_stability"]["blockers"] + p["implementation_availability"]["blockers"]
                    + p["physical_qualification"]["blockers"])
        if blockers:
            lines += ["", f"<details><summary>{p['id']}: {len(blockers)} blocker(s)</summary>", ""]
            lines += [f"- {b}" for b in blockers] + ["", "</details>"]
    return "\n".join(lines) + "\n"


def render_statement_markdown(statement: dict) -> str:
    lines = [f"## Release qualification statement: {statement['channel'].upper()}", ""]
    if statement["certified_scope"]:
        lines += [f"- Certified: `{c['profile']}` — {c['evidence_scope']}" for c in statement["certified_scope"]]
    else:
        lines.append("- No qualification claim. Every artifact in this release is unqualified.")
    lines += [f"- Unqualified profile `{p['profile']}`: physical {p['physical_qualification']}"
              for p in statement["unqualified_profiles"]]
    lines.append(f"- Artifacts without a certified claim: {len(statement['artifacts_without_certified_claim'])}")
    return "\n".join(lines) + "\n"


def _load(path: Path) -> tuple[str, Any]:
    raw = path.read_bytes()
    try:
        return hashlib.sha256(raw).hexdigest(), json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise QualificationError(f"{path}: not JSON ({error})") from error


def load_inputs(checks: list[Path], gates: list[Path], evidence: list[Path], approvals: list[Path]) -> Inputs:
    inputs = Inputs()
    for path in checks:
        digest, obj = _load(path)
        inputs.checks.append((digest, validate_check_results(obj)))
    for path in gates:
        digest, obj = _load(path)
        inputs.checks.append((digest, release_gate_as_check_results(obj)))
    for path in evidence:
        digest, obj = _load(path)
        if digest in inputs.evidence:
            raise QualificationError(f"{path}: the same evidence file was given twice")
        inputs.evidence[digest] = validate_evaluation_report(obj)
    for path in approvals:
        digest, obj = _load(path)
        inputs.approvals.append((digest, validate_approval(obj)))
    return inputs


def _date_arg(value: str) -> _dt.date:
    try:
        return _date(value, "date")
    except QualificationError as error:
        raise argparse.ArgumentTypeError(str(error)) from error


def _add_inputs(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--declaration", type=Path)
    parser.add_argument("--checks", type=Path, action="append", default=[])
    parser.add_argument("--release-gate-json", type=Path, action="append", default=[])
    parser.add_argument("--evidence", type=Path, action="append", default=[])
    parser.add_argument("--approval", type=Path, action="append", default=[])
    parser.add_argument("--markdown-out", type=Path)


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    assemble_parser = sub.add_parser("assemble")
    _add_inputs(assemble_parser)
    assemble_parser.add_argument("--evaluation-date", type=_date_arg, required=True)
    assemble_parser.add_argument("--out", type=Path, required=True)
    release = sub.add_parser("check-release")
    _add_inputs(release)
    release.add_argument("--report", type=Path)
    release.add_argument("--channel", choices=("certified", "unqualified"), required=True)
    release.add_argument("--profile", action="append", default=[], help="claimed profile id (certified only)")
    release.add_argument("--release-date", type=_date_arg, required=True)
    release.add_argument("--out", type=Path)
    return parser.parse_args(argv)


def run(args: argparse.Namespace) -> str:
    manifest = rm.load_manifest(args.manifest)
    declaration = None
    if args.declaration is not None:
        declaration = validate_declaration(_load(args.declaration)[1])
    inputs = load_inputs(args.checks, args.release_gate_json, args.evidence, args.approval)
    if args.command == "assemble":
        if declaration is None:
            raise QualificationError("assemble requires --declaration")
        protected = {p.resolve() for p in [args.manifest, args.declaration, *args.checks,
                                           *args.release_gate_json, *args.evidence, *args.approval]}
        if args.out.resolve() in protected:
            raise QualificationError("--out must not overwrite an input file")
        report = assemble(manifest, declaration, inputs, args.evaluation_date)
        args.out.write_bytes(rm.canonical_bytes(report))
        markdown = render_report_markdown(report)
    else:
        report_bytes = args.report.read_bytes() if args.report else None
        statement = check_release(manifest, args.channel, args.profile, args.release_date,
                                  report_bytes, declaration, inputs)
        if args.out:
            args.out.write_bytes(rm.canonical_bytes(statement))
        markdown = render_statement_markdown(statement)
    if args.markdown_out:
        with args.markdown_out.open("a", encoding="utf-8") as handle:
            handle.write(markdown)
    return markdown


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        sys.stdout.write(run(args))
    except (QualificationError, rm.ManifestError, OSError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
