"""Score one eye on two frame-aligned blink coefficient timelines.

Run `python3 tools/calibration/blink_events.py` with a JSON object on stdin:

    {"reference": [0, 1, 0, 0, 0], "estimate": [0, 0, 0.8, 0, null]}

Supply one sample per consecutive frame. A null reference excludes an unscorable
frame (for example an occlusion). A null estimate records tracker loss. Use
separate invocations for different eyes, takes or frame rates.
"""

from __future__ import annotations

import json
import sys
from bisect import bisect_left, bisect_right
from dataclasses import asdict, dataclass
from itertools import groupby
from typing import Iterable, Sequence


@dataclass(frozen=True)
class BlinkEvaluation:
    scorable_frames: int
    missing_estimates: int
    mae_with_missing_cost_one: float | None
    reference_events: int
    unmatched_estimate_events: int
    onset_errors_frames: tuple[int, ...]
    peak_absolute_errors: tuple[float, ...]


def _runs(active: Iterable[bool]) -> Iterable[tuple[int, int]]:
    """Yield half-open intervals."""
    for enabled, group in groupby(enumerate(active), key=lambda sample: sample[1]):
        if enabled:
            first, _ = next(group)
            stop = first + 1 + sum(1 for _ in group)
            yield first, stop


def _blink_runs(values: Sequence[float | None]) -> list[tuple[int, int]]:
    # Both transitions need observed samples. Loss during a closure cannot
    # establish that the eye opened between the visible fragments.
    blinks = []
    for first, stop in _runs(value is not None for value in values):
        closed = (value >= 0.5 for value in values[first:stop])
        for a, b in _runs(closed):
            if a > 0 and b < stop - first:
                blinks.append((first + a, first + b))
    return blinks


def _match_events(reference: list[tuple[int, int]], estimate: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """Find the largest chronological pairing, then minimize total absolute onset error."""
    starts = [a for a, _ in estimate]
    # Once a chain ends before the current three-frame window, every future
    # estimate can extend it. Only the best such chain must be retained.
    scores = [(0, 0)]
    links = []
    pending = []
    best_past = 0
    for ref_index, (start, end) in enumerate(reference):
        low = bisect_left(starts, start - 3)
        high = bisect_right(starts, start + 3, lo=low)
        still_eligible = []
        for obs_index, chain in pending:
            if obs_index >= low:
                still_eligible.append((obs_index, chain))
            elif scores[chain] > scores[best_past]:
                best_past = chain

        pending = still_eligible.copy()
        for obs_index in range(low, high):
            a, b = estimate[obs_index]
            if a >= end + 2 or b <= start - 2:
                continue
            previous = best_past
            for earlier_index, chain in still_eligible:
                if earlier_index < obs_index and scores[chain] > scores[previous]:
                    previous = chain
            count, cost = scores[previous]
            links.append((ref_index, obs_index, previous))
            scores.append((count + 1, cost - abs(a - start)))
            pending.append((obs_index, len(scores) - 1))

    best = max(range(len(scores)), key=scores.__getitem__)
    pairs = []
    while best:
        ref_index, obs_index, best = links[best - 1]
        pairs.append((ref_index, obs_index))
    return list(reversed(pairs))


def evaluate_blinks(
    reference: Sequence[float | None], estimate: Sequence[float | None],
) -> BlinkEvaluation:
    """Maximize one-to-one matched complete blinks, then minimize total onset error.

    A match starts within three frames and overlaps the reference interval
    expanded by two frames on each side. Each observed closure must be bounded
    by two observed open-eye samples in the same uninterrupted visibility span.
    Signed onset error is estimate minus reference. The length of the returned
    onset list is the number of matches. Missing estimates cost one in MAE.
    """
    if len(reference) != len(estimate):
        raise ValueError("reference and estimate must have equal lengths")
    for values in (reference, estimate):
        for value in values:
            if value is not None and (type(value) not in (float, int) or not 0 <= value <= 1):
                raise ValueError("coefficients must be finite numbers in [0, 1] or null")

    scorable_frames = 0
    absolute_error_sum = 0.0
    missing = 0
    expected = 0
    unmatched_estimates = 0
    onset_errors = []
    peak_errors = []
    for first, stop in _runs(v is not None for v in reference):
        targets = reference[first:stop]
        predictions = estimate[first:stop]
        scorable_frames += stop - first
        for target, prediction in zip(targets, predictions):
            if prediction is None:
                missing += 1
                absolute_error_sum += 1.0
            else:
                absolute_error_sum += abs(target - prediction)
        reference_events = _blink_runs(targets)
        observed = _blink_runs(predictions)
        matches = _match_events(reference_events, observed)
        expected += len(reference_events)
        unmatched_estimates += len(observed) - len(matches)
        for ref_index, obs_index in matches:
            start, end = reference_events[ref_index]
            a, b = observed[obs_index]
            onset_errors.append(a - start)
            peak_errors.append(abs(max(targets[start:end]) - max(predictions[a:b])))

    return BlinkEvaluation(
        scorable_frames=scorable_frames,
        missing_estimates=missing,
        mae_with_missing_cost_one=absolute_error_sum / scorable_frames if scorable_frames else None,
        reference_events=expected,
        unmatched_estimate_events=unmatched_estimates,
        onset_errors_frames=tuple(onset_errors),
        peak_absolute_errors=tuple(peak_errors),
    )


if __name__ == "__main__":
    sample = json.load(sys.stdin)
    result = evaluate_blinks(sample["reference"], sample["estimate"])
    print(json.dumps(asdict(result), allow_nan=False))
