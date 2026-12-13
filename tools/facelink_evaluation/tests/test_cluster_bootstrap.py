"""Hand-checkable controls for the participant-cluster bootstrap and its aggregate statistics."""

import statistics
import unittest

from tools.facelink_evaluation.cluster_bootstrap import (
    RatioCluster,
    participant_mean,
    participant_mean_of_median_absolute,
    percentile_interval,
    pooled_median_absolute,
    pooled_ratio,
    type7_quantile,
)


class QuantileTest(unittest.TestCase):
    def test_type7_matches_hand_values_and_python_inclusive_quartiles(self) -> None:
        values = [1.0, 2.0, 3.0, 4.0]
        self.assertEqual(type7_quantile(values, 0.0), 1.0)
        self.assertEqual(type7_quantile(values, 1.0), 4.0)
        self.assertEqual(type7_quantile(values, 0.5), 2.5)
        self.assertEqual(type7_quantile(values, 0.25), 1.75)
        self.assertEqual(
            [type7_quantile(values, p) for p in (0.25, 0.5, 0.75)],
            statistics.quantiles(values, n=4, method="inclusive"),
        )
        self.assertEqual(type7_quantile([7.0], 0.3), 7.0)

    def test_invalid_quantile_inputs(self) -> None:
        with self.assertRaises(ValueError):
            type7_quantile([], 0.5)
        for probability in (-0.1, 1.1):
            with self.subTest(probability=probability), self.assertRaises(ValueError):
                type7_quantile([1.0], probability)


class AggregateTest(unittest.TestCase):
    def test_pooled_ratio_weights_events_and_participant_mean_weights_people(self) -> None:
        clusters = [RatioCluster(1, 1), RatioCluster(0, 9)]
        self.assertEqual(pooled_ratio(clusters), 0.1)
        self.assertEqual(participant_mean(clusters), 0.5)
        self.assertEqual(pooled_ratio([RatioCluster(1, 1_800_000)], 3_600_000), 2.0)

    def test_median_absolute_statistics(self) -> None:
        self.assertEqual(pooled_median_absolute([(-3, 1), (2,)]), 2.0)
        self.assertEqual(participant_mean_of_median_absolute([(-4, 0), (10,)]), 6.0)

    def test_degenerate_inputs_raise_instead_of_returning_zero(self) -> None:
        with self.assertRaises(ValueError):
            pooled_ratio([RatioCluster(0, 0)])
        with self.assertRaises(ValueError):
            participant_mean([RatioCluster(1, 1), RatioCluster(0, 0)])
        with self.assertRaises(ValueError):
            pooled_median_absolute([(), ()])
        with self.assertRaises(ValueError):
            participant_mean_of_median_absolute([(1,), ()])


class PercentileIntervalTest(unittest.TestCase):
    def test_two_opposite_participants_span_zero_to_one(self) -> None:
        # Replicates are 1.0, 0.0 (probability 1/4 each) or 0.5 (1/2): the 2.5% and 97.5% points are 0 and 1.
        clusters = [RatioCluster(10, 10), RatioCluster(0, 10)]
        self.assertEqual(percentile_interval(clusters, pooled_ratio, 10_000, 7, 0.95), (0.0, 1.0))

    def test_cluster_resampling_is_wider_than_treating_events_as_independent(self) -> None:
        clusters = [RatioCluster(10, 10), RatioCluster(0, 10)]
        events = [RatioCluster(1, 1)] * 10 + [RatioCluster(0, 1)] * 10
        cluster_low, cluster_high = percentile_interval(clusters, pooled_ratio, 5_000, 11, 0.95)
        event_low, event_high = percentile_interval(events, pooled_ratio, 5_000, 11, 0.95)
        self.assertLess(cluster_low, event_low)
        self.assertGreater(cluster_high, event_high)
        # Binomial(20, 0.5) / 20 has its central 95% inside (0.2, 0.8).
        self.assertGreater(event_low, 0.2)
        self.assertLess(event_high, 0.8)

    def test_replicate_distribution_matches_enumeration(self) -> None:
        clusters = [RatioCluster(1, 1), RatioCluster(0, 1)]
        draws = []
        percentile_interval(clusters, lambda sample: draws.append(pooled_ratio(sample)) or 0.0, 10_000, 3, 0.95)
        self.assertAlmostEqual(draws.count(0.5) / len(draws), 0.5, delta=0.03)
        self.assertAlmostEqual(draws.count(1.0) / len(draws), 0.25, delta=0.03)

    def test_identical_participants_give_a_degenerate_interval(self) -> None:
        clusters = [RatioCluster(3, 4)] * 5
        self.assertEqual(percentile_interval(clusters, participant_mean, 1_000, 1, 0.95), (0.75, 0.75))

    def test_seed_makes_the_interval_reproducible(self) -> None:
        clusters = [RatioCluster(n, 10) for n in (2, 5, 7, 9, 10)]
        first = percentile_interval(clusters, participant_mean, 2_000, 20261211, 0.9)
        self.assertEqual(first, percentile_interval(clusters, participant_mean, 2_000, 20261211, 0.9))
        self.assertLessEqual(first[0], participant_mean(clusters))
        self.assertGreaterEqual(first[1], participant_mean(clusters))

    def test_invalid_arguments(self) -> None:
        clusters = [RatioCluster(1, 1)]
        for args in (([], 10, 1, 0.95), (clusters, 0, 1, 0.95), (clusters, True, 1, 0.95),
                     (clusters, 10, 1, 1.0), (clusters, 10, 1, 0.0)):
            with self.subTest(args=args), self.assertRaises(ValueError):
                percentile_interval(args[0], pooled_ratio, *args[1:])


if __name__ == "__main__":
    unittest.main()
