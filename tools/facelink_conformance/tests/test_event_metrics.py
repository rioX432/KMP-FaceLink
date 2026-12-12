"""Independent controls for timestamped closure extraction, matching, and coverage."""

import random
import unittest
from itertools import combinations

from tools.facelink_conformance.event_metrics import (
    Event,
    ExtractedEvents,
    TimedSample,
    evaluate_paired_traces,
    extract_events,
    match_events,
)


def _events(*starts: int) -> tuple[Event, ...]:
    return tuple(Event(start, start + 1, 1.0) for start in starts)


def _exhaustive_matches(
    reference: tuple[Event, ...], estimated: tuple[Event, ...], tolerance_ms: int,
) -> tuple[tuple[int, int], ...]:
    solutions = []
    for count in range(min(len(reference), len(estimated)) + 1):
        for refs in combinations(range(len(reference)), count):
            for estimates in combinations(range(len(estimated)), count):
                pairs = tuple(zip(refs, estimates))
                errors = [abs(reference[i].onset_ms - estimated[j].onset_ms) for i, j in pairs]
                if all(error <= tolerance_ms for error in errors):
                    solutions.append((-count, sum(errors), pairs))
    return min(solutions)[2]


class ExtractEventsTest(unittest.TestCase):
    def test_observed_boundaries_threshold_and_censored_trace_edges(self) -> None:
        samples = [
            TimedSample(0, 0.8, True),
            TimedSample(11, 0.0, True),
            TimedSample(23, 0.5, True),
            TimedSample(28, 0.75, True),
            TimedSample(39, 0.49, True),
            TimedSample(50, 1.0, True),
        ]
        self.assertEqual(extract_events(samples, 60), ExtractedEvents((Event(23, 39, 0.75),), 2))

    def test_missing_sample_censors_both_visible_closure_fragments(self) -> None:
        samples = [
            TimedSample(0, 0.0, True),
            TimedSample(5, 0.75, True),
            TimedSample(7, 0.0, False),
            TimedSample(10, 1.0, True),
            TimedSample(15, 0.0, True),
            TimedSample(20, 0.5, True),
            TimedSample(25, 0.0, True),
        ]
        self.assertEqual(extract_events(samples, 30), ExtractedEvents((Event(20, 25, 0.5),), 2))

    def test_invalid_samples(self) -> None:
        for sample in (
            TimedSample(True, 0.0, True),
            TimedSample(float("nan"), 0.0, True),
            TimedSample(1.0, 0.0, True),
            TimedSample(1, True, True),
            TimedSample(1, None, True),
            TimedSample(1, float("nan"), True),
            TimedSample(1, float("nan"), False),
            TimedSample(1, float("inf"), True),
            TimedSample(1, -0.01, True),
            TimedSample(1, 1.01, True),
            TimedSample(1, "0", True),
            TimedSample(1, 0.0, 1),
        ):
            with self.subTest(sample=sample), self.assertRaises(ValueError):
                extract_events([sample], 2)

    def test_invalid_times_and_thresholds(self) -> None:
        sample = TimedSample(2, 0.0, True)
        for earlier in (sample, TimedSample(1, 0.0, True)):
            with self.subTest(earlier=earlier), self.assertRaises(ValueError):
                extract_events([sample, earlier], 3)
        for end in (2, 1, True, 3.0, float("nan")):
            with self.subTest(end=end), self.assertRaises(ValueError):
                extract_events([sample], end)
        for threshold in (True, -0.01, 1.01, float("nan")):
            with self.subTest(threshold=threshold), self.assertRaises(ValueError):
                extract_events([sample], 3, threshold)


class MatchEventsTest(unittest.TestCase):
    def test_nearest_first_loses_a_pair(self) -> None:
        reference = _events(60, 110)
        estimated = _events(20, 70)
        expected = ((0, 0), (1, 1))
        self.assertEqual(_exhaustive_matches(reference, estimated, 50), expected)
        self.assertEqual(match_events(reference, estimated), expected)

    def test_cost_then_index_tie_break(self) -> None:
        self.assertEqual(match_events(_events(100), _events(80, 107)), ((0, 1),))
        self.assertEqual(match_events(_events(90, 110), _events(100)), ((0, 0),))
        self.assertEqual(match_events(_events(0, 100), _events(0, 90, 110)), ((0, 0), (1, 1)))

    def test_tolerance_is_inclusive_and_uses_only_onset(self) -> None:
        self.assertEqual(match_events(_events(0), _events(50)), ((0, 0),))
        self.assertEqual(match_events(_events(0), _events(51)), ())

    def test_matches_exhaustive_enumeration_on_random_tiny_sets(self) -> None:
        rng = random.Random(418)
        for _ in range(250):
            reference = _events(*sorted(rng.sample(range(-10, 11), rng.randrange(6))))
            estimated = _events(*sorted(rng.sample(range(-10, 11), rng.randrange(6))))
            tolerance_ms = rng.randrange(11)
            with self.subTest(reference=reference, estimated=estimated, tolerance_ms=tolerance_ms):
                self.assertEqual(
                    match_events(reference, estimated, tolerance_ms),
                    _exhaustive_matches(reference, estimated, tolerance_ms),
                )

    def test_invalid_events_and_tolerances(self) -> None:
        for events in (
            _events(1, 1),
            _events(2, 1),
            (Event(1, 1, 1.0),),
            (Event(True, 2, 1.0),),
            (Event(0, True, 1.0),),
            (Event(0, 1, True),),
            (Event(0, 1, float("nan")),),
        ):
            with self.subTest(events=events), self.assertRaises(ValueError):
                match_events(_events(1), events)
        for tolerance_ms in (-1, True, 50.0, float("nan")):
            with self.subTest(tolerance_ms=tolerance_ms), self.assertRaises(ValueError):
                match_events((), (), tolerance_ms)


class PairedTracesTest(unittest.TestCase):
    def test_unequal_timelines_integrate_missing_spans_per_eye(self) -> None:
        reference = {
            "left": [
                TimedSample(10, 0.0, True),
                TimedSample(40, 0.875, True),
                TimedSample(65, 0.0, True),
                TimedSample(100, None, False),
                TimedSample(125, 0.0, True),
            ],
            "right": [
                TimedSample(10, 0.0, True),
                TimedSample(40, 0.5, True),
                TimedSample(60, 0.0, True),
            ],
        }
        estimated = {
            "left": [
                TimedSample(0, 0.0, True),
                TimedSample(14, None, False),
                TimedSample(29, 0.0, True),
                TimedSample(35, 0.75, True),
                TimedSample(54, 0.0, True),
                TimedSample(56, None, False),
                TimedSample(62, 0.0, True),
                TimedSample(65, 0.625, True),
                TimedSample(72, 0.0, True),
                TimedSample(100, 0.625, True),
                TimedSample(115, 0.0, True),
            ],
            "right": [
                TimedSample(5, 0.0, True),
                TimedSample(46, 1.0, True),
                TimedSample(70, 0.0, True),
            ],
        }
        results = evaluate_paired_traces(reference, estimated, 150, 140, tolerance_ms=10)
        self.assertEqual(results.keys(), {"left", "right"})
        left, right = results["left"], results["right"]

        # Reference negatives: [10, 40), [65, 100), [125, 150).
        # Missing estimate: [14, 29) and [140, 150) in negative time, plus [56, 62) in closed time.
        self.assertEqual(left.eligible_negative_ms, 90)
        self.assertEqual(left.observed_negative_ms, 65)
        self.assertEqual(left.missing_negative_ms, 25)
        self.assertAlmostEqual(left.reference_eligible_missing_fraction, 31 / 115)
        self.assertEqual((left.matched_count, left.reference_count, left.unmatched_estimates), (1, 1, 2))
        self.assertEqual(left.recall, 1.0)
        self.assertEqual(left.false_activation_count, 1)
        self.assertAlmostEqual(left.false_activations_per_hour, 3_600_000 / 65)
        self.assertEqual(left.onset_errors_ms, (-5,))
        self.assertEqual(left.offset_errors_ms, (-11,))
        self.assertEqual(left.signed_peak_losses, (0.125,))
        self.assertEqual(left.absolute_peak_errors, (0.125,))

        self.assertEqual(right.eligible_negative_ms, 120)
        self.assertEqual(right.observed_negative_ms, 110)
        self.assertEqual(right.missing_negative_ms, 10)
        self.assertAlmostEqual(right.reference_eligible_missing_fraction, 10 / 140)
        self.assertEqual((right.matched_count, right.reference_count, right.unmatched_estimates), (1, 1, 0))
        self.assertEqual(right.false_activations_per_hour, 0.0)
        self.assertEqual(right.onset_errors_ms, (6,))
        self.assertEqual(right.offset_errors_ms, (10,))
        self.assertEqual(right.signed_peak_losses, (-0.5,))
        self.assertEqual(right.absolute_peak_errors, (0.5,))

    def test_false_activation_requires_onset_in_reference_negative_time(self) -> None:
        reference = {"left": [
            TimedSample(10, 0.0, True),
            TimedSample(30, 0.5, True),
            TimedSample(50, 0.0, True),
        ]}
        estimated = {"left": [
            TimedSample(20, 0.0, True),
            TimedSample(35, 0.75, True),
            TimedSample(40, 0.0, True),
            TimedSample(50, 0.75, True),
            TimedSample(60, 0.0, True),
            TimedSample(80, 0.75, True),
            TimedSample(90, 0.0, True),
        ]}
        result = evaluate_paired_traces(reference, estimated, 80, 100, tolerance_ms=0)["left"]
        self.assertEqual(result.eligible_negative_ms, 50)
        self.assertEqual(result.observed_negative_ms, 40)
        self.assertEqual(result.missing_negative_ms, 10)
        self.assertEqual(result.unmatched_estimates, 3)
        self.assertEqual(result.false_activation_count, 1)
        self.assertEqual(result.false_activations_per_hour, 90_000.0)

    def test_zero_reference_events_has_undefined_recall(self) -> None:
        reference = {"left": [TimedSample(0, 0.0, True)]}
        estimated = {"left": [
            TimedSample(0, 0.0, True),
            TimedSample(20, 0.5, True),
            TimedSample(30, 0.0, True),
        ]}
        result = evaluate_paired_traces(reference, estimated, 40, 40)["left"]
        self.assertEqual(result.reference_count, 0)
        self.assertEqual(result.matched_count, 0)
        self.assertEqual(result.unmatched_estimates, 1)
        self.assertIsNone(result.recall)
        self.assertEqual(result.observed_negative_ms, 40)
        self.assertEqual(result.false_activations_per_hour, 90_000.0)

    def test_zero_observed_negative_exposure_has_undefined_rate(self) -> None:
        reference = {"left": [
            TimedSample(0, 0.0, True),
            TimedSample(10, 0.5, True),
            TimedSample(20, 0.0, True),
        ]}
        estimated = {"left": [TimedSample(10, 0.0, True)]}
        result = evaluate_paired_traces(reference, estimated, 30, 20)["left"]
        self.assertEqual(result.eligible_negative_ms, 20)
        self.assertEqual(result.observed_negative_ms, 0)
        self.assertEqual(result.missing_negative_ms, 20)
        self.assertIsNone(result.false_activations_per_hour)
        self.assertEqual(result.recall, 0.0)
        self.assertAlmostEqual(result.reference_eligible_missing_fraction, 2 / 3)

    def test_absent_reference_has_undefined_coverage(self) -> None:
        result = evaluate_paired_traces({"left": []}, {"left": [TimedSample(0, 0.0, True)]}, 10, 10)["left"]
        self.assertEqual(result.eligible_negative_ms, 0)
        self.assertEqual(result.observed_negative_ms, 0)
        self.assertEqual(result.missing_negative_ms, 0)
        self.assertIsNone(result.reference_eligible_missing_fraction)
        self.assertIsNone(result.false_activations_per_hour)


if __name__ == "__main__":
    unittest.main()
