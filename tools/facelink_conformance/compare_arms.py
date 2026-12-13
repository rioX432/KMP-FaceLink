"""Compare two `facelink-arm-stream/1` arms of one same-input clip and write a difference report (#1034).

The report extends the #1023 aggregate report (`facelink-evaluation-report/1`): it keeps its identity,
evidence-label, counts, availability-accounting and reproduce blocks, and adds the comparison-specific
blocks under `facelink-arm-difference-report/1`. Agreement between identical observations is parity, not
accuracy, and every report says so.

Before any value is compared, the inputs are refused when they are not comparable: different lanes or
running modes, an UNAVAILABLE lane (reported NOT_RUN, never substituted), another clip or manifest, changed
decoded pixels, a different session, mirrored versus unmirrored inference, double temporal correction, or a
result stream that omits, repeats, reorders, misjoins or adds frames. A left/right swap signature is refused
as swapped anatomy. Missing coefficients are absent, never 0, and presence mismatches are counted.

Values are compared per stage (`raw` estimate and corrected `output`) under the frozen tolerances of
`compare_core_outputs.py`. Events use the #1023 protocol's event definitions and `event_metrics` on the
source clock, with no alignment: a lagging arm shows up as event delay. Measured arm timing is reported
separately and is never used to join or score.

Exit status: 0 report matches `--expect`, 1 refused or unexpected outcome, 2 unreadable or invalid input.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_conformance.compare_core_outputs import (  # noqa: E402
    ABSOLUTE_TOLERANCE,
    RELATIVE_TOLERANCE,
    within_tolerance,
)
from tools.facelink_conformance.event_metrics import TimedSample, extract_events, match_events  # noqa: E402
from tools.facelink_conformance.same_input_contract import (  # noqa: E402
    ArmStream,
    SameInputContractError,
    load_manifest_bytes,
    parse_arm_stream_bytes,
)
from tools.facelink_evaluation.evaluate_events import REPORT_SCHEMA as BASE_REPORT_SCHEMA  # noqa: E402
from tools.facelink_evaluation.evaluate_events import evaluator_sha256 as event_evaluator_sha256  # noqa: E402
from tools.facelink_evaluation.protocol import ProtocolError, load_json_bytes, validate_protocol  # noqa: E402

REPORT_SCHEMA = "facelink-arm-difference-report/1"
STAGES = ("raw", "output")
EXPECTED_STATUS = {"parity": "PARITY_PASS", "difference": "DIFFERENCES_ATTRIBUTED", "refused": "REFUSED"}
REPO_ROOT = Path(__file__).resolve().parents[2]
COMPARATOR_SOURCES = (
    "tools/facelink_conformance/compare_arms.py",
    "tools/facelink_conformance/compare_core_outputs.py",
    "tools/facelink_conformance/event_metrics.py",
    "tools/facelink_conformance/replay_contract.py",
    "tools/facelink_conformance/same_input_contract.py",
)
LATERAL_PAIRS = (("Left", "Right"),)
PERCENTILES = (50, 95)
MAX_LISTED = 20
REPRODUCE_COMMAND = (
    "python3 -m tools.facelink_conformance.compare_arms --manifest <MANIFEST> --baseline <ARM> --candidate <ARM> "
    "[--protocol <PROTOCOL>] --expect parity|difference|refused --report-out <REPORT.json> [--markdown-out <REPORT.md>]"
)
COMPARISON_CLAIM = (
    "Comparison of two arms on byte-identical inputs. Agreement on identical observations is parity, not "
    "accuracy; synthetic inputs say nothing about people, devices or product quality."
)


class ArmInputError(ValueError):
    """An unreadable or contract-invalid manifest, arm stream or protocol."""


@dataclass
class _StageStats:
    deltas: dict[str, list[float]] = field(default_factory=dict)
    within: dict[str, int] = field(default_factory=dict)
    presence: dict[str, list[int]] = field(default_factory=dict)  # [both, baseline_only, candidate_only]
    frames_with_difference: int = 0
    swap_frames: int = 0


def comparator_sha256(root: Path = REPO_ROOT) -> str:
    """Digest over (relative path, file SHA-256) of every source that decides a comparison, in fixed order."""
    digest = hashlib.sha256()
    for relative in COMPARATOR_SOURCES:
        file_digest = hashlib.sha256((root / relative).read_bytes()).hexdigest()
        digest.update(f"{relative}\0{file_digest}\n".encode("utf-8"))
    return digest.hexdigest()


# ---------------------------------------------------------------------------------------------
# Comparability and accounting


def _header_refusals(manifest: Mapping[str, Any], manifest_sha: str, arms: Mapping[str, ArmStream]) -> list[str]:
    reasons = []
    for role, arm in arms.items():
        header = arm.header
        if header["lane_status"] == "UNAVAILABLE":
            reasons.append(f"{role}: lane {header['lane']}/{header['running_mode']} is UNAVAILABLE "
                           f"(NOT_RUN): {header['unavailable_reason']}")
        if header["input_manifest_sha256"] != manifest_sha:
            reasons.append(f"{role}: arm was produced from another manifest")
        if header["source_session_id"] != manifest["session_id"]:
            reasons.append(f"{role}: stale session {header['source_session_id']!r}")
        if header["synthetic"] != manifest["synthetic"]:
            reasons.append(f"{role}: synthetic flag differs from the manifest")
        if header["lane"] == "DECODED_RGB" and header["lane_input_sha256"] != manifest["frames_sha256"]:
            reasons.append(f"{role}: decoded frames differ from the manifest (changed pixels or hash)")
    baseline, candidate = arms["baseline"].header, arms["candidate"].header
    for key, label in (
        ("lane", "lanes"), ("running_mode", "running modes"), ("lane_input_sha256", "lane inputs"),
        ("mirrored_before_inference", "mirroring before inference"),
    ):
        if baseline[key] != candidate[key]:
            reasons.append(f"incomparable sources: {label} differ ({baseline[key]!r} versus {candidate[key]!r})")
    return reasons


def _record_refusals(manifest: Mapping[str, Any], role: str, arm: ArmStream) -> list[str]:
    frames = {frame["frame_id"]: frame for frame in manifest["frames"]}
    by_hash: dict[str, set[str]] = {}
    for frame in manifest["frames"]:
        if frame["decoded_sha256"] is not None:
            by_hash.setdefault(frame["decoded_sha256"], set()).add(frame["frame_id"])
    expected = [frame["frame_id"] for frame in manifest["frames"] if frame["arrival"] == "ADMITTED"]
    reasons, seen, order = [], set(), []
    decoded = arm.header["lane"] == "DECODED_RGB"
    for record in arm.records:
        frame_id = record["frame_id"]
        frame = frames.get(frame_id)
        where = f"{role} frame {frame_id}"
        if frame is None:
            reasons.append(f"{where}: not in the manifest")
            continue
        if frame_id in seen:
            reasons.append(f"{where}: repeated frame (more than one result)")
            continue
        seen.add(frame_id)
        order.append(frame_id)
        if frame["arrival"] != "ADMITTED":
            reasons.append(f"{where}: dropped at the source, yet a result exists")
            continue
        if record["session_id"] != manifest["session_id"]:
            reasons.append(f"{where}: stale session {record['session_id']!r}")
        if record["epoch_id"] != frame["epoch_id"]:
            reasons.append(f"{where}: stale or out-of-order epoch {record['epoch_id']}")
        if record["source_timestamp_ms"] != frame["source_timestamp_ms"]:
            reasons.append(f"{where}: callback misjoin (source timestamp {record['source_timestamp_ms']})")
        if record["pre_roll"] != (frame["phase"] == "PRE_ROLL"):
            reasons.append(f"{where}: pre-roll flag differs from the manifest phase")
        if decoded and record["input_sha256"] != frame["decoded_sha256"]:
            joined = by_hash.get(record["input_sha256"], set()) - {frame_id}
            reasons.append(f"{where}: callback misjoin (result of frame {min(joined, key=int)})" if joined
                           else f"{where}: changed decoded pixels or hash")
    missing = [frame_id for frame_id in expected if frame_id not in seen]
    if missing:
        reasons.append(f"{role}: omitted result for admitted frames {missing[:MAX_LISTED]}")
    if [frame_id for frame_id in order if frame_id in expected] != [f for f in expected if f in seen]:
        reasons.append(f"{role}: results are out of order")
    return reasons


def _observation_refusals(baseline: ArmStream, candidate: ArmStream) -> list[str]:
    """The observation lane has no pixels; both arms must name the same observation for every frame."""
    if baseline.header["lane"] != "OBSERVATION":
        return []
    left = {record["frame_id"]: record["input_sha256"] for record in baseline.records}
    owner = {digest: frame_id for frame_id, digest in left.items()}
    reasons = []
    for record in candidate.records:
        expected = left.get(record["frame_id"])
        if expected is not None and expected != record["input_sha256"]:
            other = owner.get(record["input_sha256"])
            reasons.append(f"candidate frame {record['frame_id']}: " + (
                f"callback misjoin (observation of frame {other})" if other else "observation input differs"))
    return reasons


# ---------------------------------------------------------------------------------------------
# Values


def _lateral_partner(name: str) -> str | None:
    for left, right in LATERAL_PAIRS:
        if name.endswith(left):
            return name[: -len(left)] + right
        if name.endswith(right):
            return name[: -len(right)] + left
    return None


def _compare_maps(base: Mapping[str, float], cand: Mapping[str, float], stats: _StageStats) -> None:
    differs, swapped, other_differences = False, 0, 0
    for name in sorted(set(base) | set(cand)):
        presence = stats.presence.setdefault(name, [0, 0, 0])
        if name not in cand or name not in base:
            presence[1 if name in base else 2] += 1
            differs = True
            other_differences += 1
            continue
        presence[0] += 1
        stats.deltas.setdefault(name, []).append(float(cand[name]) - float(base[name]))
        if within_tolerance(float(base[name]), float(cand[name])):
            stats.within[name] = stats.within.get(name, 0) + 1
            continue
        differs = True
        partner = _lateral_partner(name)
        if (partner and partner in base and partner in cand
                and within_tolerance(float(cand[name]), float(base[partner]))
                and within_tolerance(float(cand[partner]), float(base[name]))):
            swapped += 1  # Exchanged in both directions: the signature of swapped anatomy.
        else:
            other_differences += 1
    stats.frames_with_difference += int(differs)
    stats.swap_frames += int(swapped > 0 and other_differences == 0)


def _percentile(sorted_values: Sequence[float], percentile: int) -> float:
    rank = max(1, -(-percentile * len(sorted_values) // 100))  # Nearest rank, deterministic.
    return sorted_values[rank - 1]


def _stage_json(stats: _StageStats) -> dict[str, Any]:
    channels = {}
    for name in sorted(stats.presence):
        both, baseline_only, candidate_only = stats.presence[name]
        deltas = stats.deltas.get(name, [])
        absolute = sorted(abs(delta) for delta in deltas)
        entry: dict[str, Any] = {
            "both_valid": both, "baseline_only": baseline_only, "candidate_only": candidate_only,
            "within_tolerance": stats.within.get(name, 0),
        }
        if absolute:
            entry["delta"] = {
                "count": len(deltas), "mean_signed": sum(deltas) / len(deltas),
                "mean_abs": sum(absolute) / len(absolute), "max_abs": absolute[-1],
                **{f"p{p}_abs": _percentile(absolute, p) for p in PERCENTILES},
            }
        channels[name] = entry
    return {
        "frames_with_difference": stats.frames_with_difference,
        "channels_outside_tolerance": sorted(
            name for name, (both, b_only, c_only) in stats.presence.items()
            if b_only or c_only or stats.within.get(name, 0) < both
        ),
        "max_abs_delta": max((abs(d) for values in stats.deltas.values() for d in values), default=0.0),
        "channels": channels,
    }


def _join(manifest: Mapping[str, Any], arms: Mapping[str, ArmStream]) -> list[tuple[Mapping, Mapping, Mapping]]:
    frames = {frame["frame_id"]: frame for frame in manifest["frames"]}
    candidate = {record["frame_id"]: record for record in arms["candidate"].records}
    return [(frames[r["frame_id"]], r, candidate[r["frame_id"]]) for r in arms["baseline"].records]


def _status_counts(records: Sequence[Mapping[str, Any]]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for record in records:
        counts[record["status"]] = counts.get(record["status"], 0) + 1
    return dict(sorted(counts.items()))


def _availability(records: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    tracked = [record for record in records if record["status"] == "TRACKED"]
    valid: dict[str, int] = {}
    for record in tracked:
        for name in record["output"]:
            valid[name] = valid.get(name, 0) + 1
    return {
        "scored_results": len(records), "tracked_results": len(tracked),
        "channel_valid_counts": dict(sorted(valid.items())),
        "channel_absent_when_tracked": {name: len(tracked) - count for name, count in sorted(valid.items())},
    }


# ---------------------------------------------------------------------------------------------
# Events and timing


def _trace(manifest: Mapping[str, Any], records: Mapping[str, Mapping[str, Any]], channel: str) -> list[TimedSample]:
    samples = []
    for frame in manifest["frames"]:
        if frame["phase"] == "PRE_ROLL":
            continue
        record = records.get(frame["frame_id"])
        values = None if record is None else record["output"]
        value = None if values is None else values.get(channel)
        samples.append(TimedSample(int(frame["source_timestamp_ms"]), value, value is not None))
    return samples


def _events(manifest: Mapping[str, Any], arms: Mapping[str, ArmStream], protocol: Mapping[str, Any]) -> dict:
    end_ms = int(manifest["frames"][-1]["source_timestamp_ms"]) + 1
    by_frame = {role: {r["frame_id"]: r for r in arm.records} for role, arm in arms.items()}
    result = {}
    for event in protocol["events"]:
        threshold, tolerance = event["activation_threshold"], event["match_tolerance_ms"]
        extracted = {
            role: extract_events(_trace(manifest, records, event["channel"]), end_ms, threshold)
            for role, records in by_frame.items()
        }
        base, cand = extracted["baseline"].complete, extracted["candidate"].complete
        pairs = match_events(base, cand, tolerance)
        result[event["id"]] = {
            "channel": event["channel"], "activation_threshold": threshold, "match_tolerance_ms": tolerance,
            "baseline_events": len(base), "candidate_events": len(cand),
            "baseline_censored": extracted["baseline"].censored_count,
            "candidate_censored": extracted["candidate"].censored_count,
            "matched": len(pairs), "unmatched_baseline": len(base) - len(pairs),
            "unmatched_candidate": len(cand) - len(pairs),
            "onset_delay_ms": [cand[j].onset_ms - base[i].onset_ms for i, j in pairs][:MAX_LISTED],
            "offset_delay_ms": [cand[j].offset_ms - base[i].offset_ms for i, j in pairs][:MAX_LISTED],
        }
    return result


def _timing(arm: ArmStream) -> dict[str, Any]:
    measured = [record["timing"] for record in arm.records if record["timing"] is not None]
    return {
        "clock_id": arm.header["timing_clock_id"],
        "measured_results": len(measured),
        "unmeasured_results": len(arm.records) - len(measured),
        "submit_to_emit_total_ns": sum(int(t["emit_ns"]) - int(t["submit_ns"]) for t in measured),
        "note": "measured on the arm's own clock; never used for joins, events or the source timeline",
    }


# ---------------------------------------------------------------------------------------------
# Report


def _identity(arm: ArmStream) -> dict[str, Any]:
    header = arm.header
    return {
        "arm_id": header["arm_id"], **header["implementation"], "lane": header["lane"],
        "running_mode": header["running_mode"], "execution": header["execution"],
        "lane_status": header["lane_status"], "corrections": header["corrections"],
        "upstream_corrections": header["upstream_corrections"],
    }


def _outcome(kind: str, statuses_differ: int, stages: Mapping[str, Mapping[str, Any]]) -> tuple[str, list[str]]:
    differing = [stage for stage in STAGES if stages[stage]["frames_with_difference"]]
    attribution = (["TRACKING_STATUS"] if statuses_differ else []) + (
        ["ESTIMATOR"] if "raw" in differing else ["CORRECTION"] if "output" in differing else [])
    if kind == "PARITY":
        return ("PARITY_FAIL" if attribution else "PARITY_PASS"), attribution
    return ("DIFFERENCES_ATTRIBUTED" if attribution else "NO_DIFFERENCE_DETECTED"), attribution


def _base_report(manifest: Mapping[str, Any], manifest_sha: str, arms: Mapping[str, ArmStream],
                 protocol: Mapping[str, Any] | None, protocol_sha: str | None) -> dict[str, Any]:
    return {
        "schema_version": REPORT_SCHEMA,
        "extends": BASE_REPORT_SCHEMA,
        "evidence_label": "SYNTHETIC_DRY_RUN",  # The manifest contract admits synthetic clips only.
        "human_qualification": False,
        "claim": COMPARISON_CLAIM,
        "protocol": None if protocol is None else {
            "id": protocol["protocol_id"], "version": protocol["protocol_version"], "status": protocol["status"],
            "sha256": protocol_sha, "used_for": "event definitions only",
        },
        "dataset": {
            "manifest_sha256": manifest_sha, "data_class": "synthetic",
            "identity": {"fixture_id": manifest["fixture_id"], "frames_sha256": manifest["frames_sha256"],
                         "source_kind": manifest["source"]["kind"], "generator_id": manifest["source"]["generator_id"]},
            "lane": arms["baseline"].header["lane"],
            "lane_input_sha256": arms["baseline"].header["lane_input_sha256"],
        },
        "evaluator": {
            "comparator_sha256": comparator_sha256(), "event_evaluator_sha256": event_evaluator_sha256(),
            "python": ".".join(str(part) for part in sys.version_info[:3]), "third_party_dependencies": [],
        },
        "arms": {role: _identity(arm) for role, arm in arms.items()},
        "tolerance": {"absolute": ABSOLUTE_TOLERANCE, "relative": RELATIVE_TOLERANCE,
                      "source": "tools/facelink_conformance/compare_core_outputs.py (frozen, never widened)"},
        "reproduce": {
            "command": REPRODUCE_COMMAND, "manifest_sha256": manifest_sha,
            **{f"{role}_configuration_sha256": arm.header["implementation"]["configuration_sha256"]
               for role, arm in arms.items()},
        },
    }


def compare(manifest_bytes: bytes, baseline_bytes: bytes, candidate_bytes: bytes,
            protocol_bytes: bytes | None = None) -> dict[str, Any]:
    try:
        manifest = load_manifest_bytes(manifest_bytes)
        arms = {"baseline": parse_arm_stream_bytes(baseline_bytes),
                "candidate": parse_arm_stream_bytes(candidate_bytes)}
        protocol = None if protocol_bytes is None else validate_protocol(load_json_bytes(protocol_bytes, "protocol"))
    except (SameInputContractError, ProtocolError) as error:
        raise ArmInputError(str(error)) from error
    manifest_sha = hashlib.sha256(manifest_bytes).hexdigest()
    protocol_sha = None if protocol_bytes is None else hashlib.sha256(protocol_bytes).hexdigest()
    report = _base_report(manifest, manifest_sha, arms, protocol, protocol_sha)
    refusals = _header_refusals(manifest, manifest_sha, arms)
    if not refusals:
        for role, arm in arms.items():
            refusals += _record_refusals(manifest, role, arm)
        refusals += _observation_refusals(arms["baseline"], arms["candidate"])
    if refusals:
        report.update(status="REFUSED", refusals=refusals[:MAX_LISTED], refusal_count=len(refusals))
        return report
    return _score(report, manifest, arms, protocol)


def _score(report: dict[str, Any], manifest: Mapping[str, Any], arms: Mapping[str, ArmStream],
           protocol: Mapping[str, Any] | None) -> dict[str, Any]:
    joined = [row for row in _join(manifest, arms) if row[0]["phase"] != "PRE_ROLL"]
    stats = {stage: _StageStats() for stage in STAGES}
    statuses_differ = eligible = 0
    for _, base, cand in joined:
        if base["status"] != cand["status"]:
            statuses_differ += 1
        elif base["status"] == "TRACKED":
            eligible += 1
            for stage in STAGES:
                _compare_maps(base[stage], cand[stage], stats[stage])
    swapped = {stage: stats[stage].swap_frames for stage in STAGES if stats[stage].swap_frames}
    if swapped:
        report.update(status="REFUSED", refusal_count=1,
                      refusals=[f"swapped anatomy: left/right exchange signature in {swapped}"])
        return report
    kind = "PARITY" if (arms["baseline"].header["implementation"]["configuration_sha256"]
                        == arms["candidate"].header["implementation"]["configuration_sha256"]) else "DIFFERENCE"
    stages = {stage: _stage_json(stats[stage]) for stage in STAGES}
    status, attribution = _outcome(kind, statuses_differ, stages)
    frames = manifest["frames"]
    scored = {role: [r for r in arm.records if not r["pre_roll"]] for role, arm in arms.items()}
    report.update({
        "status": status, "comparison_kind": kind, "attribution": attribution, "refusals": [], "refusal_count": 0,
        "counts": {
            "manifest_frames": len(frames),
            "admitted_frames": sum(f["arrival"] == "ADMITTED" for f in frames),
            "dropped_at_source": sum(f["arrival"] == "DROPPED_AT_SOURCE" for f in frames),
            "pre_roll_frames": sum(f["phase"] == "PRE_ROLL" and f["arrival"] == "ADMITTED" for f in frames),
            "scored_joined_frames": len(joined), "eligible_both_tracked": eligible,
            "tracking_status_mismatch": statuses_differ,
            "result_status": {role: _status_counts(records) for role, records in scored.items()},
        },
        "availability_accounting": {role: _availability(records) for role, records in scored.items()},
        "stages": stages,
        "events": None if protocol is None else _events(manifest, arms, protocol),
        "timing": {role: _timing(arm) for role, arm in arms.items()},
        "exclusions": {
            "pre_roll_frames_not_scored": sum(f["phase"] == "PRE_ROLL" and f["arrival"] == "ADMITTED" for f in frames),
            "dropped_at_source_not_scored": sum(f["arrival"] == "DROPPED_AT_SOURCE" for f in frames),
            "scored_frames_not_tracked_by_both": len(joined) - eligible - statuses_differ,
            "human_clip": "NOT_RUN: no authorized human clip in this runner",
        },
    })
    return report


def markdown(report: Mapping[str, Any]) -> str:
    arms = report["arms"]
    lines = [
        f"# Same-input arm comparison: {report['status']}",
        "",
        f"- Evidence: {report['evidence_label']} (human qualification: no). {report['claim']}",
        f"- Lane: {report['dataset']['lane']}; fixture {report['dataset']['identity']['fixture_id']}; "
        f"manifest `{report['dataset']['manifest_sha256'][:16]}`",
        f"- Baseline: `{arms['baseline']['arm_id']}` ({arms['baseline']['name']}, "
        f"{arms['baseline']['configuration_id']})",
        f"- Candidate: `{arms['candidate']['arm_id']}` ({arms['candidate']['name']}, "
        f"{arms['candidate']['configuration_id']})",
    ]
    if report["status"] == "REFUSED":
        lines += ["", "## Refused", ""] + [f"- {reason}" for reason in report["refusals"]]
        return "\n".join(lines) + "\n"
    counts = report["counts"]
    lines += [
        f"- Comparison: {report['comparison_kind']}; attribution: {', '.join(report['attribution']) or 'none'}",
        "",
        "## Denominators",
        "",
        f"- Frames: {counts['manifest_frames']} on the timeline, {counts['admitted_frames']} admitted, "
        f"{counts['dropped_at_source']} dropped at source, {counts['pre_roll_frames']} pre-roll (not scored)",
        f"- Scored joined frames: {counts['scored_joined_frames']}; both tracked: {counts['eligible_both_tracked']}; "
        f"tracking status mismatch: {counts['tracking_status_mismatch']}",
        "",
        "## Stages",
        "",
        "| Stage | Frames with difference | Max abs delta | Channels outside tolerance |",
        "|---|---|---|---|",
    ]
    for stage, entry in report["stages"].items():
        outside = entry["channels_outside_tolerance"]
        lines.append(f"| {stage} | {entry['frames_with_difference']} | {entry['max_abs_delta']:.6g} | "
                     f"{len(outside)}{': ' + ', '.join(outside[:6]) if outside else ''} |")
    if report["events"]:
        lines += ["", "## Events (source clock, no alignment)", ""]
        for event_id, entry in report["events"].items():
            lines.append(f"- {event_id}: baseline {entry['baseline_events']}, candidate {entry['candidate_events']}, "
                         f"matched {entry['matched']}, onset delay ms {entry['onset_delay_ms']}")
    return "\n".join(lines) + "\n"


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--protocol", type=Path, help="#1023 protocol whose event definitions are scored")
    parser.add_argument("--expect", choices=sorted(EXPECTED_STATUS), required=True)
    parser.add_argument("--report-out", type=Path, required=True)
    parser.add_argument("--markdown-out", type=Path)
    args = parser.parse_args(argv)
    try:
        report = compare(args.manifest.read_bytes(), args.baseline.read_bytes(), args.candidate.read_bytes(),
                         args.protocol.read_bytes() if args.protocol else None)
    except ArmInputError as error:
        print(f"invalid input: {error}", file=sys.stderr)
        return 2
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    args.report_out.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    if args.markdown_out is not None:
        args.markdown_out.write_text(markdown(report), encoding="utf-8")
    print(f"{report['status']}: {args.baseline.name} versus {args.candidate.name}")
    return 0 if report["status"] == EXPECTED_STATUS[args.expect] else 1


if __name__ == "__main__":
    sys.exit(main())
