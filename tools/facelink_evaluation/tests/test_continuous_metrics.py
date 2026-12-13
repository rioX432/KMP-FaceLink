"""Synthetic oracle tests for per-take continuous metrics (#1037): error, missingness, timing,
units, uncertainty, peaks, jitter and recovery, each with a closed-form expected value."""

import json
import unittest

from tools.facelink_evaluation.continuous_dataset import (
    DatasetError,
    EstimateSample,
    ReferenceSample,
    parse_continuous_take,
)
from tools.facelink_evaluation.continuous_metrics import score_signal_take
from tools.facelink_evaluation.tests.continuous_support import draft_v2

SIGNAL = {
    "id": "eye_aperture_left", "unit": "millimeter", "truth_source": "calibrated_geometry",
    "annotators_required": 1, "max_reference_uncertainty": 0.5,
    "peak": {"direction": "decrease", "min_excursion": 3.0, "window_ms": 40},
    "static_tolerance": 0.2, "recovery_tolerance": 1.0,
}
SCORING = {"max_hold_ms": 50, "stale_after_ms": 200}
STEP = 20


def reference(values, states=None, uncertainty=0.1):
    states = states or ["valid"] * len(values)
    return tuple(
        ReferenceSample(index * STEP, None if state in ("invalid", "occluded") else value, state,
                        None if state in ("invalid", "occluded") else uncertainty)
        for index, (value, state) in enumerate(zip(values, states))
    )


def estimate(values, latency=0, states=None):
    states = states or ["observed"] * len(values)
    return tuple(
        EstimateSample(index * STEP, value if state == "observed" else None, state,
                       index * STEP - latency if state == "observed" else None)
        for index, (value, state) in enumerate(zip(values, states))
    )


def score(ref, est, **signal):
    return score_signal_take(ref, est, dict(SIGNAL, **signal), SCORING)


class ErrorAndUncertaintyTest(unittest.TestCase):
    def test_constant_bias_gives_exact_mean_absolute_error_in_reference_units(self) -> None:
        result = score(reference([10.0] * 10), estimate([10.3] * 10))
        self.assertEqual((result.eligible, result.scorable, result.observable), (10, 10, 10))
        self.assertAlmostEqual(result.absolute_error_sum / result.observable, 0.3)
        self.assertEqual(result.errors_within_reference_uncertainty, 0)
        within = score(reference([10.0] * 10, uncertainty=0.5), estimate([10.3] * 10))
        self.assertEqual(within.errors_within_reference_uncertainty, 10)

    def test_unscorable_labels_and_uncertainty_are_counted_separately(self) -> None:
        states = ["valid", "uncertain", "invalid", "occluded", "valid", "valid"]
        ref = reference([10.0] * 6, states)
        ref = ref[:5] + (ReferenceSample(ref[5].timestamp_ms, 10.0, "valid", 0.9),)
        result = score(ref, estimate([10.0] * 6))
        self.assertEqual(result.eligible, 6)
        self.assertEqual(result.unscorable, {"reference_invalid": 1, "reference_uncertain": 1,
                                             "reference_occluded": 1, "reference_uncertainty_above_max": 1})
        self.assertEqual((result.scorable, result.observable), (2, 2))


class MissingnessAndTimingTest(unittest.TestCase):
    def test_every_unavailable_state_is_unsupported_and_stays_in_the_denominator(self) -> None:
        states = ["observed", "missing", "not_ready", "no_face", "observed"]
        result = score(reference([10.0] * 5), estimate([10.0] * 5, states=states))
        self.assertEqual(result.scorable, 5)
        self.assertEqual(result.observable, 2)
        self.assertEqual({k: v for k, v in result.unsupported.items() if v},
                         {"missing": 1, "not_ready": 1, "no_face": 1})

    def test_no_interpolation_across_a_gap_and_bounded_hold(self) -> None:
        ref = reference([10.0, 10.0, 10.0, 10.0])  # t = 0, 20, 40, 60
        est = (EstimateSample(0, 10.0, "observed", 0), EstimateSample(20, None, "missing", None),
               EstimateSample(60, 10.0, "observed", 60))
        result = score(ref, est)
        # t=40 sees the missing sample at 20: never filled from the neighbours at 0 and 60.
        self.assertEqual((result.observable, result.unsupported["missing"]), (2, 2))
        sparse = score(reference([10.0] * 5), (EstimateSample(0, 10.0, "observed", 0),))
        self.assertEqual((sparse.observable, sparse.unsupported["hold_exceeded"]), (3, 2))
        late = score(reference([10.0] * 3), (EstimateSample(30, 10.0, "observed", 30),))
        self.assertEqual(late.unsupported["no_estimate"], 2)

    def test_stale_frames_are_unsupported_not_scored(self) -> None:
        est = tuple(EstimateSample(i * STEP, 10.0, "observed", 0) for i in range(20))
        result = score(reference([10.0] * 20), est)
        # Frame age t - 0 exceeds 200 ms from t = 220 on.
        self.assertEqual(result.unsupported["stale"], 9)
        self.assertEqual(result.observable, 11)

    def test_latency_is_measured_and_never_aligned_away(self) -> None:
        ramp = [float(i) for i in range(20)]
        delayed = [max(0.0, value - 3.0) for value in ramp]  # Each frame shows truth from 60 ms earlier.
        result = score(reference(ramp), estimate(delayed, latency=60))
        self.assertEqual(set(result.latencies_ms), {60})
        self.assertGreater(result.absolute_error_sum / result.observable, 2.5)


class PeakJitterRecoveryTest(unittest.TestCase):
    BLINK = [10.0] * 5 + [6.0, 2.0, 0.0, 2.0, 6.0] + [10.0] * 6

    def test_half_excursion_gives_attenuation_one_half(self) -> None:
        half = [10.0 - 0.5 * (10.0 - value) for value in self.BLINK]
        result = score(reference(self.BLINK), estimate(half))
        self.assertEqual(len(result.peak_ratios), 1)
        self.assertAlmostEqual(result.peak_ratios[0], 0.5)
        self.assertAlmostEqual(score(reference(self.BLINK), estimate(self.BLINK)).peak_ratios[0], 1.0)

    def test_censored_and_unsupported_peaks_are_counted_not_scored(self) -> None:
        edge = score(reference(self.BLINK[5:]), estimate(self.BLINK[5:]))
        self.assertEqual((edge.peak_ratios, edge.peaks_censored), ([], 1))
        states = ["observed"] * 7 + ["missing"] + ["observed"] * 8
        hole = score(reference(self.BLINK), estimate(self.BLINK, states=states))
        self.assertEqual((hole.peak_ratios, hole.peaks_unsupported), ([], 1))

    def test_jitter_is_rms_frame_change_in_static_reference(self) -> None:
        noisy = [10.0 + (0.1 if i % 2 else -0.1) for i in range(10)]
        result = score(reference([10.0] * 10), estimate(noisy))
        self.assertEqual(result.jitter_pairs, 9)
        self.assertAlmostEqual((result.jitter_square_sum / result.jitter_pairs) ** 0.5, 0.2)
        moving = score(reference([float(i) for i in range(10)]), estimate([float(i) for i in range(10)]))
        self.assertEqual(moving.jitter_pairs, 0)

    def test_recovery_after_occlusion(self) -> None:
        states = ["valid"] * 3 + ["occluded"] * 3 + ["valid"] * 6
        est_states = ["observed"] * 3 + ["no_face"] * 5 + ["observed"] * 4
        result = score(reference([10.0] * 12, states), estimate([10.0] * 12, states=est_states))
        self.assertEqual(result.recovery_ms, [40])  # Scorable again at 120 ms, estimate back at 160 ms.
        never = score(reference([10.0] * 12, states), estimate([10.0] * 12, states=["observed"] * 3 + ["no_face"] * 9))
        self.assertEqual((never.recovery_ms, never.unrecovered), ([], 1))


class PayloadUnitsAndTruthTest(unittest.TestCase):
    def payload(self, **changes) -> bytes:
        signal = {"reference": {"unit": "millimeter", "truth_source": "synthetic_simulator_geometry",
                                "annotators": 0, "samples": [[0, 10.0, "valid", 0.1]]},
                  "systems": {s: {"unit": "millimeter", "samples": [[0, 10.0, "observed", 0]]}
                              for s in ("candidate", "baseline")}}
        for path, value in changes.items():
            keys = path.split("__")
            target = signal
            for key in keys[:-1]:
                target = target[key]
            target[keys[-1]] = value
        return json.dumps({"schema_version": "facelink-evaluation-continuous-take/1", "synthetic": True,
                           "reference_clock_id": "c", "estimate_clock_id": "c",
                           "signals": {"eye_aperture_left": signal}}).encode()

    def test_strict_payload_refusals(self) -> None:
        signals = [draft_v2()["signals"][0]]
        parse_continuous_take(self.payload(), signals, True)
        cases = (
            ({"reference__unit": "centimeter"}, "conversion is refused"),
            ({"systems__candidate__unit": "blendshape_coefficient"}, "conversion is refused"),
            ({"reference__truth_source": "arkit_comparator"}, "accepted truth source"),
            ({"reference__samples": [[0, None, "valid", 0.1]]}, "finite number"),
            ({"reference__samples": [[0, 1.0, "occluded", None]]}, "null value"),
            ({"systems__baseline__samples": [[0, 0.0, "missing", None]]}, "null value"),
            ({"systems__baseline__samples": [[0, 1.0, "observed", 5]]}, "precede"),
            ({"systems__baseline__samples": [[5, 1.0, "observed", 0], [5, 1.0, "observed", 0]]}, "increasing"),
        )
        for changes, message in cases:
            with self.subTest(changes=changes), self.assertRaisesRegex(DatasetError, message):
                parse_continuous_take(self.payload(**changes), signals, True)
        with self.assertRaisesRegex(DatasetError, "accepted truth source"):
            parse_continuous_take(self.payload().replace(b'"synthetic": true', b'"synthetic": false'), signals,
                                  False)


if __name__ == "__main__":
    unittest.main()
