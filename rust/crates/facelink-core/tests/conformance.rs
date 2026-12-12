//! Processor state-machine conformance: rejection precedence, source latch, and the no-I/O contract.

use facelink_core::{
    CategoryParams, Channel, CoreConfig, ObservationFrame, ObservedChannels, OneEuroParams,
    ProcessingMode, Rejection, SourceContext, Status, TemporalAlgorithm, TemporalConfig,
    TrackingSession,
};
use std::collections::BTreeMap;

fn params() -> OneEuroParams {
    OneEuroParams {
        min_cutoff: 1.0,
        beta: 0.0,
        d_cutoff: 1.0,
        prediction_ms: 0.0,
    }
}

fn session(algorithm: TemporalAlgorithm) -> TrackingSession {
    let categories = CategoryParams {
        mouth: params(),
        eye: params(),
        brow: params(),
        cheek: params(),
        jaw: params(),
        other: params(),
    };
    TrackingSession::new(CoreConfig {
        configuration_id: "c".into(),
        image_estimator: None,
        mode: ProcessingMode::Shadow,
        temporal: TemporalConfig {
            algorithm,
            one_euro: params(),
            categories,
            reset_gap_ms: 250,
        },
        routes: BTreeMap::new(),
        profile: None,
    })
    .unwrap()
}

fn context(session_id: &str, epoch: u64) -> SourceContext {
    SourceContext {
        session_id: session_id.into(),
        epoch_id: epoch,
        processing_revision: 0,
        source_configuration_id: "src".into(),
    }
}

fn frame(
    sequence: u64,
    timestamp_ms: i64,
    context: SourceContext,
    jaw: Option<f32>,
) -> ObservationFrame {
    let mut channels = ObservedChannels::new();
    if let Some(value) = jaw {
        channels.insert(Channel::from_name("jawOpen").unwrap(), value);
    }
    ObservationFrame {
        observation_sequence: sequence,
        context,
        timestamp_ms,
        is_tracking: true,
        channels,
        image: None,
    }
}

#[test]
fn duplicate_and_regressed_timestamps_are_rejected_without_state_change() {
    let mut s = session(TemporalAlgorithm::None);
    let ctx = context("a", 1);
    assert_eq!(
        s.process(&frame(1, 100, ctx.clone(), Some(0.5))).status,
        Status::Accepted
    );
    let duplicate = s.process(&frame(2, 100, ctx.clone(), Some(0.5)));
    assert_eq!(duplicate.rejection, Some(Rejection::DuplicateInput));
    let regressed = s.process(&frame(3, 90, ctx.clone(), Some(0.5)));
    assert_eq!(regressed.rejection, Some(Rejection::OutOfOrderInput));
    assert_eq!(
        s.process(&frame(4, 101, ctx, Some(0.5))).status,
        Status::Accepted
    );
}

#[test]
fn changing_source_session_latches_every_later_frame() {
    let mut s = session(TemporalAlgorithm::None);
    assert_eq!(
        s.process(&frame(1, 10, context("a", 1), Some(0.1))).status,
        Status::Accepted
    );
    let changed = s.process(&frame(2, 20, context("b", 1), Some(0.1)));
    assert_eq!(changed.rejection, Some(Rejection::SourceSessionChanged));
    // Returning to the original source does not clear the latch.
    let back = s.process(&frame(3, 30, context("a", 1), Some(0.1)));
    assert_eq!(back.status, Status::RejectedInput);
    assert_eq!(back.rejection, Some(Rejection::SourceSessionChanged));
}

#[test]
fn rejected_input_keeps_the_raw_estimator_and_nulls_other_planes() {
    let mut s = session(TemporalAlgorithm::None);
    s.process(&frame(1, 10, context("a", 1), Some(0.1)));
    let out = s.process(&frame(2, 10, context("a", 1), Some(0.7)));
    assert_eq!(
        out.estimator.get(&Channel::from_name("jawOpen").unwrap()),
        Some(&0.7)
    );
    assert!(
        out.selected.is_none()
            && out.trial.is_none()
            && out.published.is_none()
            && out.alternatives.is_none()
    );
}

#[test]
fn untracked_frame_is_no_face_with_empty_planes() {
    let mut s = session(TemporalAlgorithm::None);
    let mut lost = frame(1, 10, context("a", 1), None);
    lost.is_tracking = false;
    let out = s.process(&lost);
    assert_eq!(out.status, Status::NoFace);
    assert!(out.estimator.is_empty());
    assert!(out.receipt.dynamics_reset);
}

#[test]
fn negative_timestamp_is_rejected() {
    let mut s = session(TemporalAlgorithm::None);
    let out = s.process(&frame(1, -1, context("a", 1), Some(0.1)));
    assert_eq!(out.rejection, Some(Rejection::InvalidTimestamp));
}

#[test]
fn baseline_with_temporal_processing_is_a_configuration_error() {
    let categories = CategoryParams {
        mouth: params(),
        eye: params(),
        brow: params(),
        cheek: params(),
        jaw: params(),
        other: params(),
    };
    let config = CoreConfig {
        configuration_id: "c".into(),
        image_estimator: None,
        mode: ProcessingMode::Baseline,
        temporal: TemporalConfig {
            algorithm: TemporalAlgorithm::LegacyOneEuro,
            one_euro: params(),
            categories,
            reset_gap_ms: 250,
        },
        routes: BTreeMap::new(),
        profile: None,
    };
    assert!(TrackingSession::new(config).is_err());
}
