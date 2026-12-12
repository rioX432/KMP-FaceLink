"""Participant-cluster percentile bootstrap and the aggregate statistics it resamples.

Method (preregistered by the protocol's `statistics` block):

1. The independent unit is the participant. Every scored take and session of one participant stays
   together; frames and events inside a participant are never resampled individually.
2. Only participants with a positive denominator for the score (or at least one matched pair for a
   timing score) enter the resampling set. A replicate draws that many participants uniformly with
   replacement from the set, using `random.Random(seed)` so reruns are bit-identical.
3. The aggregate statistic is recomputed on each replicate. The interval is the lower and upper
   `(1 - level) / 2` quantiles of the replicate distribution, using Hyndman and Fan (1996) type 7
   linear interpolation.

Limits: a percentile cluster bootstrap is approximate. With few clusters it tends to be too narrow
(Cameron, Gelbach and Miller 2008), it cannot represent variation that the sampled participants do
not show (a set where every participant scores 1.0 yields the degenerate interval [1, 1]), and it does
not model device or site variation unless those are nested inside participants. The evaluator
therefore refuses to report an estimate below the protocol's minimum number of participants.
"""

from __future__ import annotations

import random
from dataclasses import dataclass
from math import floor
from statistics import median
from typing import Callable, Sequence, TypeVar

T = TypeVar("T")


@dataclass(frozen=True)
class RatioCluster:
    """One participant's summed numerator and denominator for a ratio score."""

    numerator: float
    denominator: float


def type7_quantile(sorted_values: Sequence[float], probability: float) -> float:
    """Hyndman and Fan type 7: linear interpolation between order statistics (R's default)."""
    if not sorted_values:
        raise ValueError("quantile of an empty sequence")
    if not 0 <= probability <= 1:
        raise ValueError("probability must be in [0, 1]")
    position = (len(sorted_values) - 1) * probability
    lower = floor(position)
    upper = min(lower + 1, len(sorted_values) - 1)
    weight = position - lower
    return sorted_values[lower] + weight * (sorted_values[upper] - sorted_values[lower])


def percentile_interval(
    clusters: Sequence[T],
    statistic: Callable[[Sequence[T]], float],
    replicates: int,
    seed: int,
    level: float,
) -> tuple[float, float]:
    """Resample whole clusters with replacement and return the percentile interval."""
    if not clusters:
        raise ValueError("bootstrap needs at least one cluster")
    if type(replicates) is not int or replicates < 1:
        raise ValueError("replicates must be a positive integer")
    if not 0 < level < 1:
        raise ValueError("level must be in (0, 1)")
    rng = random.Random(seed)
    count = len(clusters)
    values = sorted(
        statistic([clusters[rng.randrange(count)] for _ in range(count)]) for _ in range(replicates)
    )
    tail = (1 - level) / 2
    return type7_quantile(values, tail), type7_quantile(values, 1 - tail)


def pooled_ratio(clusters: Sequence[RatioCluster], scale: float = 1.0) -> float:
    """Sum of numerators over sum of denominators (event- or exposure-weighted)."""
    denominator = sum(cluster.denominator for cluster in clusters)
    if denominator <= 0:
        raise ValueError("pooled ratio needs a positive total denominator")
    return scale * sum(cluster.numerator for cluster in clusters) / denominator


def participant_mean(clusters: Sequence[RatioCluster], scale: float = 1.0) -> float:
    """Equal-participant mean of per-participant ratios; every cluster must have a denominator."""
    if not clusters or any(cluster.denominator <= 0 for cluster in clusters):
        raise ValueError("participant mean needs clusters with positive denominators")
    return scale * sum(cluster.numerator / cluster.denominator for cluster in clusters) / len(clusters)


def pooled_median_absolute(clusters: Sequence[Sequence[int]]) -> float:
    """Median absolute error over all pairs of the given clusters."""
    values = [abs(error) for cluster in clusters for error in cluster]
    if not values:
        raise ValueError("median of no errors")
    return float(median(values))


def participant_mean_of_median_absolute(clusters: Sequence[Sequence[int]]) -> float:
    """Equal-participant mean of each participant's median absolute error."""
    if not clusters or any(not cluster for cluster in clusters):
        raise ValueError("every cluster needs at least one error")
    return sum(float(median(abs(error) for error in cluster)) for cluster in clusters) / len(clusters)
