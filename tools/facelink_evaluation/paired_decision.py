"""Participant-level aggregation, paired candidate-vs-baseline differences and preregistered decisions.

The independent unit is the participant. Every take of a participant is summed first; a frame, a
sample or a peak is never treated as an independent observation. Each participant contributes one
value per metric and system, and one paired improvement per metric:

    improvement = baseline - candidate   for metrics where lower is better
    improvement = candidate - baseline   for metrics where higher is better

so a positive improvement always favours the candidate, in the metric's own unit. The aggregate is
the equal-weight participant mean with the participant-cluster percentile bootstrap of #1023
(`cluster_bootstrap.percentile_interval`), refused below the protocol's minimum participants.

Decisions follow the preregistered rules only:

* a target is met when the lower interval bound of its improvement reaches `meaningful_improvement`
  in a modality's whole data, and it is not worse than `-non_inferiority_margin` in any stratum;
* a required metric is met when its lower bound is above `-non_inferiority_margin` everywhere;
* an absolute floor is met when the candidate's interval lies on the right side of the floor;
* a rule whose interval lies entirely on the wrong side rejects the candidate;
* anything else (an interval that straddles, too few participants, a refused jitter comparison at
  unmatched latency) is inconclusive.

`better_on_named_targets` needs every rule met in every modality present. Synthetic data, a
non-locked partition or a draft protocol can never produce it: the rule outcome is reported, but the
outcome is downgraded to `inconclusive`.
"""

from __future__ import annotations

import datetime as _dt
from dataclasses import dataclass
from math import sqrt
from statistics import median
from typing import Any, Callable, Iterable, Mapping, Sequence

from tools.facelink_evaluation.cluster_bootstrap import percentile_interval
from tools.facelink_evaluation.continuous_metrics import SignalTakeResult
from tools.facelink_evaluation.protocol import CONTINUOUS_METRICS

ESTIMATED = "estimated"
UNDEFINED = "undefined_zero_denominator"
INSUFFICIENT = "refused_insufficient_independent_units"
LATENCY_NOT_MATCHED = "refused_latency_not_matched"
BETTER = "better_on_named_targets"
REJECT = "reject"
INCONCLUSIVE = "inconclusive"
ALL_STRATUM = "all"


@dataclass(frozen=True)
class Row:
    """One scored (take, signal, system) result with its grouping, kept only in memory."""

    participant: str
    modality: str
    conditions: Mapping[str, str]
    task: str
    signal: str
    system: str
    result: SignalTakeResult


def _mean(values: Sequence[float]) -> float:
    return sum(values) / len(values)


def _peak_attenuation(item: SignalTakeResult) -> float | None:
    return _mean([1.0 - ratio for ratio in item.peak_ratios]) if item.peak_ratios else None


def _peak_amplitude_error(item: SignalTakeResult) -> float | None:
    return _mean([abs(1.0 - ratio) for ratio in item.peak_ratios]) if item.peak_ratios else None


METRIC_VALUES: Mapping[str, Callable[[SignalTakeResult], float | None]] = {
    "mean_absolute_error": lambda r: r.absolute_error_sum / r.observable if r.observable else None,
    "coverage": lambda r: r.observable / r.scorable if r.scorable else None,
    "peak_attenuation": _peak_attenuation,
    "peak_amplitude_error": _peak_amplitude_error,
    "jitter_rms": lambda r: sqrt(r.jitter_square_sum / r.jitter_pairs) if r.jitter_pairs else None,
    "median_latency_ms": lambda r: float(median(r.latencies_ms)) if r.latencies_ms else None,
    "recovery_time_ms": lambda r: float(median(r.recovery_ms)) if r.recovery_ms else None,
}


def participant_results(rows: Iterable[Row]) -> dict[str, SignalTakeResult]:
    """Sum every take of a participant; keys are only used in memory and never reported."""
    totals: dict[str, SignalTakeResult] = {}
    for row in rows:
        totals.setdefault(row.participant, SignalTakeResult()).add(row.result)
    return totals


def participant_values(rows: Iterable[Row], metric: str) -> dict[str, float]:
    values = {}
    for participant, total in participant_results(rows).items():
        value = METRIC_VALUES[metric](total)
        if value is not None:
            values[participant] = value
    return values


def summarize(values: Sequence[float], statistics: Mapping[str, Any]) -> dict[str, Any]:
    """Equal-participant mean with the participant-cluster percentile bootstrap interval."""
    summary: dict[str, Any] = {
        "independent_participants_with_denominator": len(values), "estimate": None, "confidence_interval": None,
    }
    if not values:
        summary["status"] = UNDEFINED
    elif len(values) < statistics["minimum_independent_participants"]:
        summary["status"] = INSUFFICIENT
    else:
        low, high = percentile_interval(
            list(values), _mean, statistics["replicates"], statistics["seed"], statistics["confidence_level"],
        )
        summary.update(status=ESTIMATED, estimate=_mean(values), confidence_interval={
            "method": "participant_cluster_percentile_bootstrap", "level": statistics["confidence_level"],
            "replicates": statistics["replicates"], "seed": statistics["seed"],
            "quantile_method": statistics["quantile_method"], "low": low, "high": high,
        })
    return summary


def _pooled_median_latency(rows: Iterable[Row]) -> float | None:
    latencies = [latency for row in rows for latency in row.result.latencies_ms]
    return float(median(latencies)) if latencies else None


def paired_improvement(
    rows: Sequence[Row], signal: str, metric: str, statistics: Mapping[str, Any], latency_tolerance_ms: int,
) -> dict[str, Any]:
    """Per-participant paired improvement of the candidate over the baseline for one signal and metric."""
    selected = [row for row in rows if row.signal == signal]
    candidate_rows = [row for row in selected if row.system == "candidate"]
    baseline_rows = [row for row in selected if row.system == "baseline"]
    candidate = participant_values(candidate_rows, metric)
    baseline = participant_values(baseline_rows, metric)
    paired = sorted(set(candidate) & set(baseline))
    sign = 1.0 if CONTINUOUS_METRICS[metric]["direction"] == "higher" else -1.0
    improvements = [sign * (candidate[key] - baseline[key]) for key in paired]
    summary = summarize(improvements, statistics)
    summary["participants_without_pair"] = len((set(candidate) | set(baseline)) - set(paired))
    if metric == "jitter_rms":
        candidate_latency = _pooled_median_latency(candidate_rows)
        baseline_latency = _pooled_median_latency(baseline_rows)
        summary["median_latency_ms"] = {"candidate": candidate_latency, "baseline": baseline_latency}
        if candidate_latency is None or baseline_latency is None:
            summary.update(status=UNDEFINED, estimate=None, confidence_interval=None)
        elif candidate_latency - baseline_latency > latency_tolerance_ms:
            # Lower jitter bought with extra latency is not an improvement at matched latency.
            summary.update(status=LATENCY_NOT_MATCHED, estimate=None, confidence_interval=None)
    return summary


# ---------------------------------------------------------------------------------------------
# Strata


def strata(rows: Sequence[Row], condition_keys: Sequence[str]) -> list[tuple[str, list[Row]]]:
    """The whole modality first, then every session condition label and every task present.

    Tasks are conditions too: a failure confined to one task (a wink leaking into the other eye)
    must not hide inside the whole-modality average."""
    result = [(ALL_STRATUM, list(rows))]
    for key in condition_keys:
        for label in sorted({row.conditions[key] for row in rows}):
            result.append((f"{key}={label}", [row for row in rows if row.conditions[key] == label]))
    for task in sorted({row.task for row in rows}):
        result.append((f"task={task}", [row for row in rows if row.task == task]))
    return result


# ---------------------------------------------------------------------------------------------
# Rule classification


def _interval(summary: Mapping[str, Any]) -> tuple[float, float] | None:
    if summary["status"] != ESTIMATED:
        return None
    interval = summary["confidence_interval"]
    return interval["low"], interval["high"]


def classify_improvement(summary: Mapping[str, Any], required_low: float, reject_below: float) -> str:
    """`met` when low >= required_low (strictly above when required_low is a negative margin bound),
    `failed` when the whole interval is below `reject_below`, else `inconclusive`/`insufficient`."""
    bounds = _interval(summary)
    if bounds is None:
        return "insufficient"
    low, high = bounds
    if high < reject_below:
        return "failed"
    met = low >= required_low if required_low > 0 else low > required_low
    return "met" if met else "inconclusive"


def classify_floor(summary: Mapping[str, Any], comparator: str, value: float) -> str:
    bounds = _interval(summary)
    if bounds is None:
        return "insufficient"
    low, high = bounds
    if comparator == ">=":
        return "met" if low >= value else ("failed" if high < value else "inconclusive")
    return "met" if high <= value else ("failed" if low > value else "inconclusive")


def _applicable(summary: Mapping[str, Any]) -> bool:
    """False only when neither system has a value in the stratum (for example no reference peaks in a
    neutral task); a stratum where one system has values and the other has none stays applicable."""
    return not (summary["status"] == UNDEFINED and summary["participants_without_pair"] == 0)


def _rule_checks(rules: Mapping[str, Any], name: str, summary: Mapping[str, Any], candidate: Mapping[str, Any],
                 whole: bool) -> list[dict[str, Any]]:
    """Classify every preregistered rule for one stratum."""
    checks = []
    if not whole and not _applicable(summary):
        return [{"rule": "any", "state": "not_applicable"}]
    for rule in rules["targets"]:
        if (rule["signal"], rule["metric"]) != name:
            continue
        margin = rule["non_inferiority_margin"]
        if whole:
            state = classify_improvement(summary, rule["meaningful_improvement"], -margin)
        else:
            state = classify_improvement(summary, -margin, -margin)
        checks.append({"rule": "target", "state": state})
    for rule in rules["required"]:
        if (rule["signal"], rule["metric"]) == name:
            margin = rule["non_inferiority_margin"]
            checks.append({"rule": "non_inferiority", "state": classify_improvement(summary, -margin, -margin)})
    for rule in rules["absolute_floors"]:
        if (rule["signal"], rule["metric"]) == name:
            checks.append({"rule": f"floor {rule['comparator']} {rule['value']}",
                           "state": classify_floor(candidate, rule["comparator"], rule["value"])})
    return checks


def decision_metrics(rules: Mapping[str, Any]) -> list[tuple[str, str]]:
    pairs: list[tuple[str, str]] = []
    for group in ("targets", "required", "absolute_floors"):
        for rule in rules[group]:
            if (rule["signal"], rule["metric"]) not in pairs:
                pairs.append((rule["signal"], rule["metric"]))
    return pairs


def evaluate_modality(
    rows: Sequence[Row], rules: Mapping[str, Any], condition_keys: Sequence[str],
    statistics: Mapping[str, Any], latency_tolerance_ms: int,
) -> dict[str, Any]:
    """Every decision metric in every stratum of one modality, with the per-modality rule outcome."""
    entries, worst = [], {}
    for stratum, stratum_rows in strata(rows, condition_keys):
        for signal, metric in decision_metrics(rules):
            paired = paired_improvement(stratum_rows, signal, metric, statistics, latency_tolerance_ms)
            candidate = summarize(list(participant_values(
                [row for row in stratum_rows if row.signal == signal and row.system == "candidate"], metric,
            ).values()), statistics)
            checks = _rule_checks(rules, (signal, metric), paired, candidate, stratum == ALL_STRATUM)
            entries.append({"stratum": stratum, "signal": signal, "metric": metric, "improvement": paired,
                            "candidate": candidate, "checks": checks})
            key = f"{signal}.{metric}"
            if paired["status"] == ESTIMATED and (key not in worst or paired["estimate"] < worst[key]["estimate"]):
                worst[key] = {"stratum": stratum, "estimate": paired["estimate"],
                              "confidence_interval": paired["confidence_interval"]}
    insufficient = sorted({
        entry["stratum"] for entry in entries if any(check["state"] == "insufficient" for check in entry["checks"])
    })
    return {"rule_outcome": _outcome(entries, rules["require_all_strata_sufficient"]), "strata": entries,
            "worst_stratum": worst, "insufficient_strata": insufficient}


def _outcome(entries: Sequence[Mapping[str, Any]], require_all_strata: bool) -> str:
    states = []
    for entry in entries:
        for check in entry["checks"]:
            state = check["state"]
            if state == "not_applicable":
                continue
            if state == "insufficient" and entry["stratum"] != ALL_STRATUM and not require_all_strata:
                continue
            states.append(state)
    if "failed" in states:
        return REJECT
    if states and all(state == "met" for state in states):
        return BETTER
    return INCONCLUSIVE


def combine_outcomes(modality_outcomes: Mapping[str, str], eligible: bool, reasons: Sequence[str]) -> dict[str, Any]:
    """Every modality is judged on its own; no ranking pools modalities or devices."""
    values = list(modality_outcomes.values())
    if not values:
        rule_outcome = INCONCLUSIVE
    elif REJECT in values:
        rule_outcome = REJECT
    elif all(value == BETTER for value in values):
        rule_outcome = BETTER
    else:
        rule_outcome = INCONCLUSIVE
    outcome = rule_outcome if eligible or rule_outcome != BETTER else INCONCLUSIVE
    return {"rule_outcome": rule_outcome, "outcome": outcome, "decision_eligible": eligible,
            "ineligibility_reasons": list(reasons)}


# ---------------------------------------------------------------------------------------------
# Locked-partition ledger


LEDGER_SCHEMA = "facelink-locked-partition-ledger/1"
LEDGER_ENTRY_KEYS = (
    "protocol_id", "protocol_version", "protocol_sha256", "decision_rules_sha256", "locked_payload_sha256s",
    "evaluation_date", "report_sha256",
)


class GateError(ValueError):
    """The preregistration gate refused a locked-partition run."""


def validate_ledger(value: Any) -> list[Mapping[str, Any]]:
    if not isinstance(value, dict) or set(value) != {"schema_version", "entries"}:
        raise GateError("ledger: expected an object with exactly schema_version and entries")
    if value["schema_version"] != LEDGER_SCHEMA or not isinstance(value["entries"], list):
        raise GateError(f"ledger: expected {LEDGER_SCHEMA!r} with an entries array")
    for index, entry in enumerate(value["entries"]):
        if not isinstance(entry, dict) or set(entry) != set(LEDGER_ENTRY_KEYS):
            raise GateError(f"ledger.entries[{index}]: expected exactly {sorted(LEDGER_ENTRY_KEYS)}")
        if not isinstance(entry["locked_payload_sha256s"], list):
            raise GateError(f"ledger.entries[{index}].locked_payload_sha256s: expected an array")
    return value["entries"]


def check_ledger(
    entries: Sequence[Mapping[str, Any]], protocol_sha256: str, rules_sha256: str, payload_sha256s: Sequence[str],
) -> None:
    """Refuse a locked run when any locked payload was already scored under other rules or protocol.

    Once a locked-partition result exists, the thresholds, margins, floors and the rest of the protocol
    that produced it are fixed for every recording in that partition."""
    current = set(payload_sha256s)
    for index, entry in enumerate(entries):
        if not current & set(entry["locked_payload_sha256s"]):
            continue
        if entry["decision_rules_sha256"] != rules_sha256:
            raise GateError(
                f"ledger.entries[{index}]: decision rules changed after a locked-partition result exists; "
                "thresholds and margins cannot be adjusted after seeing held-out results"
            )
        if entry["protocol_sha256"] != protocol_sha256:
            raise GateError(
                f"ledger.entries[{index}]: the locked recordings were already scored under another protocol; "
                "a new protocol needs a new locked partition"
            )


def ledger_entry(protocol: Mapping[str, Any], protocol_sha256: str, rules_sha256: str,
                 payload_sha256s: Sequence[str], today: _dt.date, report_sha256: str) -> dict[str, Any]:
    return {
        "protocol_id": protocol["protocol_id"], "protocol_version": protocol["protocol_version"],
        "protocol_sha256": protocol_sha256, "decision_rules_sha256": rules_sha256,
        "locked_payload_sha256s": list(payload_sha256s), "evaluation_date": today.isoformat(),
        "report_sha256": report_sha256,
    }
