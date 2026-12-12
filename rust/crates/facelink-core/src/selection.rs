//! Explicit per-channel selection between the estimator value and a calibration alternative.

use std::collections::BTreeMap;

use crate::channel::Channel;
use crate::types::{
    Alternative, ObservedChannels, Readiness, Route, RouteMode, SelectionProvenance,
    SelectionSource,
};

const REASON_NOT_SELECTABLE: &str = "candidate_not_selectable";

/// Applies the configured routes over a copy of the estimator output.
///
/// Channels without a route keep the estimator value and an ESTIMATOR provenance entry; a routed
/// channel records why its alternative was or was not used.
pub fn select(
    estimator: &ObservedChannels,
    routes: &BTreeMap<Channel, Route>,
    alternatives: &[Alternative],
) -> (ObservedChannels, BTreeMap<Channel, SelectionProvenance>) {
    let mut selected = estimator.clone();
    let mut provenance: BTreeMap<Channel, SelectionProvenance> = estimator
        .keys()
        .map(|&channel| {
            (
                channel,
                SelectionProvenance {
                    source: SelectionSource::Estimator,
                    producer_id: None,
                    mode: None,
                    reason: None,
                },
            )
        })
        .collect();
    for (&target, route) in routes {
        let candidate = alternatives
            .iter()
            .find(|alternative| alternative.producer_id == route.producer_id);
        let usable = candidate
            .filter(|alternative| {
                alternative.proposed_target == target && alternative.readiness == Readiness::Ready
            })
            .and_then(|alternative| alternative.value);
        match usable {
            Some(value) => {
                let combined = combine(route, value, estimator.get(&target).copied());
                selected.insert(target, combined.clamp(0.0, 1.0));
                provenance.insert(
                    target,
                    SelectionProvenance {
                        source: SelectionSource::Alternative,
                        producer_id: Some(route.producer_id.clone()),
                        mode: Some(route.mode),
                        reason: None,
                    },
                );
            }
            None => {
                let source = if selected.contains_key(&target) {
                    SelectionSource::Estimator
                } else {
                    SelectionSource::Absent
                };
                provenance.insert(
                    target,
                    SelectionProvenance {
                        source,
                        producer_id: None,
                        mode: Some(route.mode),
                        reason: Some(
                            candidate
                                .and_then(|alternative| alternative.reason)
                                .unwrap_or(REASON_NOT_SELECTABLE),
                        ),
                    },
                );
            }
        }
    }
    (selected, provenance)
}

fn combine(route: &Route, candidate: f32, estimator: Option<f32>) -> f32 {
    let Some(estimator) = estimator else {
        return candidate;
    };
    match route.mode {
        RouteMode::Replace => candidate,
        RouteMode::MaxWithEstimator => candidate.max(estimator),
        RouteMode::WeightedWithEstimator => {
            route.alternative_weight * candidate + (1.0 - route.alternative_weight) * estimator
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn jaw() -> Channel {
        Channel::from_name("jawOpen").expect("channel")
    }

    fn alternative(
        value: Option<f32>,
        readiness: Readiness,
        reason: Option<&'static str>,
    ) -> Alternative {
        Alternative {
            producer_id: "p".into(),
            implementation_revision: "r",
            semantic_id: "s".into(),
            proposed_target: jaw(),
            value,
            readiness,
            reason,
        }
    }

    fn route(mode: RouteMode, weight: f32) -> BTreeMap<Channel, Route> {
        BTreeMap::from([(
            jaw(),
            Route {
                producer_id: "p".into(),
                mode,
                alternative_weight: weight,
            },
        )])
    }

    fn run(mode: RouteMode, estimator: Option<f32>, candidate: f32) -> f32 {
        let estimator: ObservedChannels =
            estimator.map(|value| (jaw(), value)).into_iter().collect();
        let (selected, _) = select(
            &estimator,
            &route(mode, 0.25),
            &[alternative(Some(candidate), Readiness::Ready, None)],
        );
        selected[&jaw()]
    }

    #[test]
    fn modes_combine_as_specified() {
        assert_eq!(run(RouteMode::Replace, Some(0.9), 0.2), 0.2);
        assert_eq!(run(RouteMode::MaxWithEstimator, Some(0.9), 0.2), 0.9);
        let weighted = run(RouteMode::WeightedWithEstimator, Some(0.8), 0.4);
        assert_eq!(
            weighted.to_bits(),
            (0.25_f32 * 0.4 + (1.0_f32 - 0.25) * 0.8).to_bits()
        );
        assert_eq!(run(RouteMode::MaxWithEstimator, None, 0.3), 0.3);
    }

    #[test]
    fn unusable_candidate_keeps_the_estimator_and_records_the_reason() {
        let estimator = ObservedChannels::from([(jaw(), 0.6)]);
        let missing = alternative(
            None,
            Readiness::MissingInput,
            Some("calibration_signal_missing"),
        );
        let (selected, provenance) =
            select(&estimator, &route(RouteMode::Replace, 1.0), &[missing]);
        assert_eq!(selected[&jaw()], 0.6);
        assert_eq!(provenance[&jaw()].source, SelectionSource::Estimator);
        assert_eq!(
            provenance[&jaw()].reason,
            Some("calibration_signal_missing")
        );

        let (selected, provenance) = select(
            &ObservedChannels::new(),
            &route(RouteMode::Replace, 1.0),
            &[],
        );
        assert!(selected.is_empty());
        assert_eq!(provenance[&jaw()].source, SelectionSource::Absent);
        assert_eq!(provenance[&jaw()].reason, Some(REASON_NOT_SELECTABLE));
    }
}
