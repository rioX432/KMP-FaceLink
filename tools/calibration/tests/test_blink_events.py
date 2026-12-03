"""Regression cases for blink agreement on frame-aligned coefficient streams."""

import sys
import unittest
from pathlib import Path


sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from blink_events import evaluate_blinks


class BlinkEvaluationTest(unittest.TestCase):
    def test_one_estimate_cannot_explain_two_closures(self) -> None:
        target = [0, 1, 0, 1, 0, 0]
        estimate = [0, 0, 0.75, 0, 0, 0]
        result = evaluate_blinks(target, estimate)
        self.assertEqual(result.reference_events, 2)
        self.assertEqual(result.onset_errors_frames, (1,))
        self.assertEqual(result.peak_absolute_errors, (0.25,))
        self.assertEqual(result.unmatched_estimate_events, 0)

    def test_early_and_spurious_events(self) -> None:
        target = [0, 0, 1, 0, 0, 0, 0, 0, 0]
        estimate = [0, 1, 0, 0, 0, 0, 0, 1, 0]
        result = evaluate_blinks(target, estimate)
        self.assertEqual(result.onset_errors_frames, (-1,))
        self.assertEqual(result.unmatched_estimate_events, 1)

    def test_maximum_matching_can_require_taking_the_more_distant_onset(self) -> None:
        result = evaluate_blinks(
            [0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0],
            [0, 0, 0, 1, 0, 0, 1, 1, 0, 0, 0, 0],
        )
        self.assertEqual(result.onset_errors_frames, (-2, -3))
        self.assertEqual(result.unmatched_estimate_events, 0)

    def test_minimize_total_onset_error_among_maximum_matchings(self) -> None:
        result = evaluate_blinks(
            [0, 0, 0, 1, 0, 0, 0],
            [0, 1, 0, 0, 1, 0, 0],
        )
        self.assertEqual(result.onset_errors_frames, (1,))
        self.assertEqual(result.unmatched_estimate_events, 1)

    def test_unobserved_reopening_cannot_create_a_second_blink(self) -> None:
        result = evaluate_blinks([0, 0, 1, 1, 1, 0, 0], [0, 0, 1, None, 1, 0, 0])
        self.assertEqual(result.reference_events, 1)
        self.assertEqual(result.unmatched_estimate_events, 0)
        self.assertEqual(result.onset_errors_frames, ())
        self.assertEqual(result.missing_estimates, 1)
        self.assertAlmostEqual(result.mae_with_missing_cost_one, 1 / 7)

    def test_unknown_transition_censors_the_estimate(self) -> None:
        for estimate in ([0, None, 1, 1, 0, 0], [0, 0, 1, 1, None, 0]):
            with self.subTest(estimate=estimate):
                result = evaluate_blinks([0, 0, 1, 1, 0, 0], estimate)
                self.assertEqual(result.reference_events, 1)
                self.assertEqual(result.onset_errors_frames, ())
                self.assertEqual(result.unmatched_estimate_events, 0)

    def test_constant_closed_eye_cannot_match_events(self) -> None:
        target = [0, 1, 0, 1, 0]
        result = evaluate_blinks(target, [1] * len(target))
        self.assertEqual(result.reference_events, 2)
        self.assertEqual(result.onset_errors_frames, ())
        self.assertEqual(result.mae_with_missing_cost_one, 0.6)

    def test_missing_estimates_stay_in_frame_and_event_denominators(self) -> None:
        result = evaluate_blinks([0, 1, 0], [None, None, None])
        self.assertEqual(result.scorable_frames, 3)
        self.assertEqual(result.missing_estimates, 3)
        self.assertEqual(result.mae_with_missing_cost_one, 1.0)
        self.assertEqual(result.reference_events, 1)
        self.assertEqual(result.onset_errors_frames, ())

    def test_occlusion_splits_matching_and_censors_partial_events(self) -> None:
        result = evaluate_blinks(
            [0, 1, 0, 1, None, 1, 0, 0],
            [0, 0, 0, 0, 0.5, 0, 1, 0],
        )
        self.assertEqual(result.scorable_frames, 7)
        self.assertEqual(result.reference_events, 1)
        self.assertEqual(result.unmatched_estimate_events, 1)
        self.assertEqual(result.onset_errors_frames, ())

    def test_no_visible_frames(self) -> None:
        result = evaluate_blinks([None], [None])
        self.assertEqual(result.scorable_frames, 0)
        self.assertIsNone(result.mae_with_missing_cost_one)

    def test_invalid_timelines(self) -> None:
        for reference, estimate in [
            ([0], []), ([0], [1.5]), ([-1], [0]), ([float("nan")], [0]), ([0], [True]),
        ]:
            with self.subTest(reference=reference, estimate=estimate), self.assertRaises(ValueError):
                evaluate_blinks(reference, estimate)


if __name__ == "__main__":
    unittest.main()
