"""Per-take continuous metrics against an independent reference (#1037).

Every reference sample of a scored take is an eligible input and is classified exactly once:

* `unscorable`: the reference cannot score it (label `invalid`, `uncertain` or `occluded`, or a
  numeric uncertainty above the signal's `max_reference_uncertainty`);
* `unsupported`: the reference is scorable but the system has no usable estimate at that instant
  (estimate `missing`, `not_ready` or `no_face`, no estimate yet, the last estimate is older than
  `max_hold_ms`, or its frame is older than `stale_after_ms`);
* `observable`: both are usable and an error is computed.

Estimates are looked up on the shared clock with a zero-order hold bounded by `max_hold_ms`: the
latest estimate sample at or before the reference instant is used only if it is itself observed.
Nothing is interpolated, nothing is shifted to maximise agreement, so latency stays in the error.

Peak attenuation compares, per reference excursion of at least `peak.min_excursion` from the take's
reference median, the estimate excursion from its own median inside the excursion widened by
`peak.window_ms`. A peak touching unscorable reference or the take edge is censored; a peak with any
unsupported estimate inside it is unsupported. Neither is scored, both are counted.

Jitter is the RMS of the estimate's frame-to-frame change minus the reference change, over
consecutive scorable reference pairs that move by at most `static_tolerance` and map to two distinct
observable estimate samples. Comparing jitter between systems is only valid at matched latency,
which the aggregation layer enforces.

Recovery is the time from each occluded-to-scorable reference transition to the first observable
estimate within `recovery_tolerance` of the reference; a transition without one before the next
occlusion or the take end is unrecovered.
"""

from __future__ import annotations

from bisect import bisect_right
from dataclasses import dataclass, field
from statistics import median
from typing import Any, Mapping, Sequence

from tools.facelink_evaluation.continuous_dataset import REFERENCE_VALUE_STATES, EstimateSample, ReferenceSample

UNSCORABLE_REASONS = (
    "reference_invalid", "reference_uncertain", "reference_occluded", "reference_uncertainty_above_max",
)
UNSUPPORTED_REASONS = ("missing", "not_ready", "no_face", "no_estimate", "hold_exceeded", "stale")


@dataclass
class SignalTakeResult:
    """Additive counts for one signal, one system and one take (sums of takes form a participant)."""

    eligible: int = 0
    unscorable: dict[str, int] = field(default_factory=lambda: dict.fromkeys(UNSCORABLE_REASONS, 0))
    unsupported: dict[str, int] = field(default_factory=lambda: dict.fromkeys(UNSUPPORTED_REASONS, 0))
    observable: int = 0
    absolute_error_sum: float = 0.0
    reference_uncertainty_sum: float = 0.0
    errors_within_reference_uncertainty: int = 0
    latencies_ms: list[int] = field(default_factory=list)
    peak_ratios: list[float] = field(default_factory=list)
    peaks_unsupported: int = 0
    peaks_censored: int = 0
    jitter_square_sum: float = 0.0
    jitter_pairs: int = 0
    recovery_ms: list[int] = field(default_factory=list)
    unrecovered: int = 0

    @property
    def scorable(self) -> int:
        return self.eligible - sum(self.unscorable.values())

    def add(self, other: "SignalTakeResult") -> None:
        for name in ("eligible", "observable", "absolute_error_sum", "reference_uncertainty_sum",
                     "errors_within_reference_uncertainty", "peaks_unsupported", "peaks_censored",
                     "jitter_square_sum", "jitter_pairs", "unrecovered"):
            setattr(self, name, getattr(self, name) + getattr(other, name))
        for reason in UNSCORABLE_REASONS:
            self.unscorable[reason] += other.unscorable[reason]
        for reason in UNSUPPORTED_REASONS:
            self.unsupported[reason] += other.unsupported[reason]
        self.latencies_ms.extend(other.latencies_ms)
        self.peak_ratios.extend(other.peak_ratios)
        self.recovery_ms.extend(other.recovery_ms)


@dataclass(frozen=True)
class _Lookup:
    """The estimate classification at one reference instant."""

    value: float | None
    reason: str | None  # None when observable
    sample_index: int | None


def _unscorable_reason(sample: ReferenceSample, max_uncertainty: float) -> str | None:
    if sample.state == "invalid":
        return "reference_invalid"
    if sample.state == "uncertain":
        return "reference_uncertain"
    if sample.state == "occluded":
        return "reference_occluded"
    if sample.uncertainty is not None and sample.uncertainty > max_uncertainty:
        return "reference_uncertainty_above_max"
    return None


def _lookup(estimate: Sequence[EstimateSample], times: Sequence[int], at: int, scoring: Mapping[str, Any]) -> _Lookup:
    index = bisect_right(times, at) - 1
    if index < 0:
        return _Lookup(None, "no_estimate", None)
    sample = estimate[index]
    if sample.state != "observed":
        return _Lookup(None, sample.state, index)
    if at - sample.timestamp_ms > scoring["max_hold_ms"]:
        return _Lookup(None, "hold_exceeded", index)
    if sample.source_timestamp_ms is None or at - sample.source_timestamp_ms > scoring["stale_after_ms"]:
        return _Lookup(None, "stale", index)
    return _Lookup(sample.value, None, index)


def score_signal_take(
    reference: Sequence[ReferenceSample], estimate: Sequence[EstimateSample],
    signal: Mapping[str, Any], scoring: Mapping[str, Any],
) -> SignalTakeResult:
    """Score one system's estimate of one signal on one take."""
    result = SignalTakeResult()
    times = [sample.timestamp_ms for sample in estimate]
    scorable: list[bool] = []
    lookups: list[_Lookup | None] = []
    for sample in reference:
        result.eligible += 1
        reason = _unscorable_reason(sample, signal["max_reference_uncertainty"])
        if reason is not None:
            result.unscorable[reason] += 1
            scorable.append(False)
            lookups.append(None)
            continue
        scorable.append(True)
        found = _lookup(estimate, times, sample.timestamp_ms, scoring)
        lookups.append(found)
        if found.reason is not None:
            result.unsupported[found.reason] += 1
            continue
        assert sample.value is not None and sample.uncertainty is not None and found.value is not None
        error = abs(found.value - sample.value)
        result.observable += 1
        result.absolute_error_sum += error
        result.reference_uncertainty_sum += sample.uncertainty
        result.errors_within_reference_uncertainty += error <= sample.uncertainty
        matched = estimate[found.sample_index]
        result.latencies_ms.append(matched.timestamp_ms - matched.source_timestamp_ms)
    _score_peaks(result, reference, scorable, lookups, signal)
    _score_jitter(result, reference, scorable, lookups, signal["static_tolerance"])
    _score_recovery(result, reference, scorable, lookups, signal["recovery_tolerance"])
    return result


def _peak_runs(reference: Sequence[ReferenceSample], scorable: Sequence[bool], sign: int, rest: float,
               minimum: float) -> list[tuple[int, int]]:
    """Maximal index runs of scorable samples whose signed excursion from `rest` reaches `minimum`."""
    runs, start = [], None
    for index, sample in enumerate(reference):
        above = scorable[index] and sample.value is not None and sign * (sample.value - rest) >= minimum
        if above and start is None:
            start = index
        if not above and start is not None:
            runs.append((start, index - 1))
            start = None
    if start is not None:
        runs.append((start, len(reference) - 1))
    return runs


def _score_peaks(result: SignalTakeResult, reference: Sequence[ReferenceSample], scorable: Sequence[bool],
                 lookups: Sequence[_Lookup | None], signal: Mapping[str, Any]) -> None:
    values = [sample.value for sample, ok in zip(reference, scorable) if ok and sample.value is not None]
    estimates = [item.value for item in lookups if item is not None and item.value is not None]
    if not values:
        return
    peak = signal["peak"]
    sign = 1 if peak["direction"] == "increase" else -1
    rest = median(values)
    estimate_rest = median(estimates) if estimates else None
    for start, end in _peak_runs(reference, scorable, sign, rest, peak["min_excursion"]):
        if start == 0 or end == len(reference) - 1 or not scorable[start - 1] or not scorable[end + 1]:
            result.peaks_censored += 1
            continue
        inside = lookups[start:end + 1]
        if estimate_rest is None or any(item is None or item.value is None for item in inside):
            result.peaks_unsupported += 1
            continue
        reference_excursion = max(sign * (sample.value - rest) for sample in reference[start:end + 1])
        low = reference[start].timestamp_ms - peak["window_ms"]
        high = reference[end].timestamp_ms + peak["window_ms"]
        window = [
            item.value for sample, item in zip(reference, lookups)
            if low <= sample.timestamp_ms <= high and item is not None and item.value is not None
        ]
        estimate_excursion = max(sign * (value - estimate_rest) for value in window)
        result.peak_ratios.append(estimate_excursion / reference_excursion)


def _score_jitter(result: SignalTakeResult, reference: Sequence[ReferenceSample], scorable: Sequence[bool],
                  lookups: Sequence[_Lookup | None], tolerance: float) -> None:
    for index in range(1, len(reference)):
        previous, current = lookups[index - 1], lookups[index]
        if not (scorable[index - 1] and scorable[index]) or previous is None or current is None:
            continue
        if previous.value is None or current.value is None or previous.sample_index == current.sample_index:
            continue
        reference_change = reference[index].value - reference[index - 1].value
        if abs(reference_change) > tolerance:
            continue
        difference = (current.value - previous.value) - reference_change
        result.jitter_square_sum += difference * difference
        result.jitter_pairs += 1


def _score_recovery(result: SignalTakeResult, reference: Sequence[ReferenceSample], scorable: Sequence[bool],
                    lookups: Sequence[_Lookup | None], tolerance: float) -> None:
    pending: int | None = None
    after_occlusion = False
    for index, sample in enumerate(reference):
        if sample.state == "occluded":
            if pending is not None:
                result.unrecovered += 1
            pending, after_occlusion = None, True
            continue
        if after_occlusion and scorable[index]:
            pending, after_occlusion = sample.timestamp_ms, False
        found = lookups[index]
        if pending is None or found is None or found.value is None or sample.state not in REFERENCE_VALUE_STATES:
            continue
        if abs(found.value - sample.value) <= tolerance:
            result.recovery_ms.append(sample.timestamp_ms - pending)
            pending = None
    if pending is not None:
        result.unrecovered += 1
