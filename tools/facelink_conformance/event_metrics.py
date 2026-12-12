"""Score timestamped eye closures and integrate their observation coverage."""

from __future__ import annotations

from dataclasses import dataclass
from itertools import pairwise
from math import isfinite
from typing import Mapping, Sequence


@dataclass(frozen=True)
class TimedSample:
    timestamp_ms: int
    value: float | None
    observable: bool


@dataclass(frozen=True)
class Event:
    """A complete closure on [onset_ms, offset_ms)."""

    onset_ms: int
    offset_ms: int
    peak: float


@dataclass(frozen=True)
class ExtractedEvents:
    complete: tuple[Event, ...]
    censored_count: int


@dataclass(frozen=True)
class EyeMetrics:
    eligible_negative_ms: int
    observed_negative_ms: int
    missing_negative_ms: int
    reference_eligible_missing_fraction: float | None
    matched_count: int
    reference_count: int
    unmatched_estimates: int
    false_activation_count: int
    recall: float | None
    false_activations_per_hour: float | None
    onset_errors_ms: tuple[int, ...]
    offset_errors_ms: tuple[int, ...]
    signed_peak_losses: tuple[float, ...]
    absolute_peak_errors: tuple[float, ...]


def _is_finite_number(value: object) -> bool:
    return type(value) is int or (type(value) is float and isfinite(value))


def _validate_threshold(threshold: float) -> None:
    if not _is_finite_number(threshold) or not 0 <= threshold <= 1:
        raise ValueError("threshold must be a finite number in [0, 1]")


def _validate_tolerance(tolerance_ms: int) -> None:
    if type(tolerance_ms) is not int or tolerance_ms < 0:
        raise ValueError("tolerance_ms must be a nonnegative integer")


def extract_events(
    samples: Sequence[TimedSample], trace_end_ms: int, threshold: float = 0.5,
) -> ExtractedEvents:
    """Extract closures bounded by observed open samples in one segment."""
    _validate_threshold(threshold)
    if type(trace_end_ms) is not int:
        raise ValueError("trace_end_ms must be an integer")

    complete = []
    censored_count = 0
    previous_ms = None
    saw_open = False
    onset_ms = None
    peak = 0.0
    for sample in samples:
        if not isinstance(sample, TimedSample) or type(sample.timestamp_ms) is not int:
            raise ValueError("samples must be TimedSample objects with integer timestamps")
        if previous_ms is not None and sample.timestamp_ms <= previous_ms:
            raise ValueError("sample timestamps must be strictly increasing")
        previous_ms = sample.timestamp_ms
        if type(sample.observable) is not bool:
            raise ValueError("observable must be a bool")
        value = sample.value
        if value is not None and not _is_finite_number(value):
            raise ValueError("sample values must be finite numbers or None")
        if sample.observable and (value is None or not 0 <= value <= 1):
            raise ValueError("observable sample values must be in [0, 1]")

        if not sample.observable:
            if onset_ms is not None:
                censored_count += 1
                onset_ms = None
            saw_open = False
        elif value is not None and value >= threshold:
            if onset_ms is None:
                onset_ms = sample.timestamp_ms
                peak = value
            else:
                peak = max(peak, value)
        else:
            if onset_ms is not None:
                if saw_open:
                    complete.append(Event(onset_ms, sample.timestamp_ms, peak))
                else:
                    censored_count += 1
                onset_ms = None
            saw_open = True

    if previous_ms is not None and trace_end_ms <= previous_ms:
        raise ValueError("trace_end_ms must be after the final sample")
    if onset_ms is not None:
        censored_count += 1
    return ExtractedEvents(tuple(complete), censored_count)


def _validate_events(events: Sequence[Event]) -> None:
    previous_onset = None
    for event in events:
        if (
            not isinstance(event, Event)
            or type(event.onset_ms) is not int
            or type(event.offset_ms) is not int
        ):
            raise ValueError("events must be Event objects with integer boundaries")
        if previous_onset is not None and event.onset_ms <= previous_onset:
            raise ValueError("event onset times must be strictly increasing")
        if event.offset_ms <= event.onset_ms:
            raise ValueError("event offset must be after onset")
        if not _is_finite_number(event.peak) or not 0 <= event.peak <= 1:
            raise ValueError("event peak must be a finite number in [0, 1]")
        previous_onset = event.onset_ms


def match_events(
    reference: Sequence[Event], estimated: Sequence[Event], tolerance_ms: int = 50,
) -> tuple[tuple[int, int], ...]:
    """Maximize chronological pairs, then minimize onset cost and break ties by index."""
    _validate_tolerance(tolerance_ms)
    _validate_events(reference)
    _validate_events(estimated)

    # A first pair (i, j) always uses the same optimal suffix from (i + 1, j + 1).
    # Compare negative count, cost, and first pair without storing entire paths.
    empty = (0, 0, 0, 0)
    best = [[empty] * (len(estimated) + 1) for _ in range(len(reference) + 1)]
    for i in range(len(reference) - 1, -1, -1):
        row, below = best[i], best[i + 1]
        for j in range(len(estimated) - 1, -1, -1):
            choice = min(below[j], row[j + 1])
            error = abs(reference[i].onset_ms - estimated[j].onset_ms)
            if error <= tolerance_ms:
                negative_count, cost, _, _ = below[j + 1]
                choice = min(choice, (negative_count - 1, cost + error, i, j))
            row[j] = choice

    pairs = []
    i = j = 0
    while best[i][j][0]:
        _, _, ref_index, est_index = best[i][j]
        pairs.append((ref_index, est_index))
        i, j = ref_index + 1, est_index + 1
    return tuple(pairs)


def _evaluate_eye(
    reference: Sequence[TimedSample],
    estimated: Sequence[TimedSample],
    reference_end_ms: int,
    estimated_end_ms: int,
    threshold: float,
    tolerance_ms: int,
) -> EyeMetrics:
    reference_events = extract_events(reference, reference_end_ms, threshold).complete
    estimated_events = extract_events(estimated, estimated_end_ms, threshold).complete
    matches = match_events(reference_events, estimated_events, tolerance_ms)
    matched_estimates = {est_index for _, est_index in matches}
    unmatched_onsets = {
        event.onset_ms for index, event in enumerate(estimated_events) if index not in matched_estimates
    }

    reference_changes = {
        sample.timestamp_ms: sample.value if sample.observable else None for sample in reference
    }
    reference_changes[reference_end_ms] = None
    estimated_changes = {sample.timestamp_ms: sample.observable for sample in estimated}
    estimated_changes[estimated_end_ms] = False
    boundaries = sorted(reference_changes.keys() | estimated_changes.keys())

    reference_value = None
    estimate_observable = False
    reference_eligible_ms = reference_missing_ms = 0
    eligible_negative_ms = observed_negative_ms = false_activation_count = 0
    for start, end in pairwise(boundaries):
        reference_value = reference_changes.get(start, reference_value)
        estimate_observable = estimated_changes.get(start, estimate_observable)
        if reference_value is None:
            continue
        duration_ms = end - start
        reference_eligible_ms += duration_ms
        if not estimate_observable:
            reference_missing_ms += duration_ms
        if reference_value < threshold:
            eligible_negative_ms += duration_ms
            if estimate_observable:
                observed_negative_ms += duration_ms
            if start in unmatched_onsets:
                false_activation_count += 1

    onset_errors = []
    offset_errors = []
    peak_losses = []
    for ref_index, est_index in matches:
        target, estimate = reference_events[ref_index], estimated_events[est_index]
        onset_errors.append(estimate.onset_ms - target.onset_ms)
        offset_errors.append(estimate.offset_ms - target.offset_ms)
        peak_losses.append(target.peak - estimate.peak)

    return EyeMetrics(
        eligible_negative_ms=eligible_negative_ms,
        observed_negative_ms=observed_negative_ms,
        missing_negative_ms=eligible_negative_ms - observed_negative_ms,
        reference_eligible_missing_fraction=(
            reference_missing_ms / reference_eligible_ms if reference_eligible_ms else None
        ),
        matched_count=len(matches),
        reference_count=len(reference_events),
        unmatched_estimates=len(unmatched_onsets),
        false_activation_count=false_activation_count,
        recall=len(matches) / len(reference_events) if reference_events else None,
        false_activations_per_hour=(
            false_activation_count * 3_600_000 / observed_negative_ms if observed_negative_ms else None
        ),
        onset_errors_ms=tuple(onset_errors),
        offset_errors_ms=tuple(offset_errors),
        signed_peak_losses=tuple(peak_losses),
        absolute_peak_errors=tuple(abs(loss) for loss in peak_losses),
    )


def evaluate_paired_traces(
    reference: Mapping[str, Sequence[TimedSample]],
    estimated: Mapping[str, Sequence[TimedSample]],
    reference_end_ms: int,
    estimated_end_ms: int,
    threshold: float = 0.5,
    tolerance_ms: int = 50,
) -> dict[str, EyeMetrics]:
    """Score each eye label independently, using the explicit end of each source.

    An empty sequence is an entirely unobserved eye. Coverage includes all
    reference-observable time. Signed timing errors are estimate minus reference.
    """
    _validate_threshold(threshold)
    _validate_tolerance(tolerance_ms)
    if type(reference_end_ms) is not int or type(estimated_end_ms) is not int:
        raise ValueError("trace ends must be integers")
    if reference.keys() != estimated.keys():
        raise ValueError("reference and estimated traces must have the same eye labels")
    return {
        eye: _evaluate_eye(
            samples, estimated[eye], reference_end_ms, estimated_end_ms, threshold, tolerance_ms,
        )
        for eye, samples in reference.items()
    }
