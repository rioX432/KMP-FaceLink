//! A renderer-free native Rust host on the safe API: it plays a synthetic estimator (no camera,
//! no model; values are generated), submits each result to a `NativeSession` running the real
//! `facelink-core`, and reads the latest snapshot as a renderer would.
//!
//! Run: `cargo run -p facelink-native --example native_host`

use facelink_core::face_tracking::BlendShapeValues;
use facelink_core::{
    CategoryParams, Channel, OneEuroParams, ProcessingMode, SourceContext, TemporalAlgorithm,
    TemporalConfig,
};
use facelink_native::layout::{FLN_PLANE_PROCESSED, FLN_SNAP_DYNAMICS_RESET};
use facelink_native::{FlnSnapshot, HeadPose, NativeSession, Observation, SessionConfig};

const FRAME_MS: i64 = 33;
const FRAMES: u64 = 120;
const NO_FACE_FRAMES: std::ops::Range<u64> = 60..66;
const PRINT_EVERY: u64 = 15;

fn params(min_cutoff: f32, beta: f32) -> OneEuroParams {
    OneEuroParams {
        min_cutoff,
        beta,
        d_cutoff: 1.0,
        prediction_ms: 0.0,
    }
}

fn channel(name: &str) -> Channel {
    Channel::from_name(name).expect("ARKit channel")
}

/// One synthetic estimator result: a jaw sweep, a blink, no `tongueOut` (as MediaPipe), a yaw sweep.
fn estimate(sequence: u64) -> (bool, BlendShapeValues, Option<HeadPose>) {
    if NO_FACE_FRAMES.contains(&sequence) {
        return (false, BlendShapeValues::new(), None);
    }
    let phase = sequence as f32 / 20.0;
    let mut shapes = BlendShapeValues::new();
    shapes.set(channel("jawOpen"), Some(0.5 + 0.5 * phase.sin()));
    let blink = if sequence % 40 < 3 { 1.0 } else { 0.0 };
    shapes.set(channel("eyeBlinkLeft"), Some(blink));
    shapes.set(channel("eyeBlinkRight"), Some(blink));
    shapes.set(channel("mouthSmileLeft"), Some(0.25));
    let yaw_degrees = 15.0 * phase.cos();
    let head = HeadPose {
        pose: [0.0, yaw_degrees, 0.0, 0.0, 0.0, -0.4],
        matrix: None,
    };
    (true, shapes, Some(head))
}

fn describe(snapshot: &FlnSnapshot) -> String {
    let jaw = channel("jawOpen");
    let tongue = channel("tongueOut");
    format!(
        "gen {} snap {:>3} obs {:>3} t={:>5}ms jawOpen raw {:?} processed {:?} published({}) {:?} tongueOut {:?} yaw {:+.2}deg{}",
        snapshot.session_generation,
        snapshot.snapshot_sequence,
        snapshot.observation_sequence,
        snapshot.timestamp_ms,
        snapshot.raw_values().get(jaw),
        snapshot.processed_values().get(jaw),
        if snapshot.published_plane == FLN_PLANE_PROCESSED { "processed" } else { "raw" },
        snapshot.published_values().get(jaw),
        snapshot.raw_values().get(tongue),
        snapshot.head_pose[1],
        if snapshot.flags & FLN_SNAP_DYNAMICS_RESET != 0 { " [dynamics reset]" } else { "" },
    )
}

fn main() {
    let mut session = NativeSession::new(SessionConfig {
        configuration_id: "native-host-example".into(),
        mode: ProcessingMode::Selected,
        temporal: TemporalConfig {
            algorithm: TemporalAlgorithm::TimestampCategoryV1,
            one_euro: params(1.0, 0.0),
            categories: CategoryParams {
                mouth: params(0.8, 0.0),
                eye: params(1.1, 0.05),
                brow: params(1.4, 0.1),
                cheek: params(0.9, 0.0),
                jaw: params(1.2, 0.0),
                other: params(1.0, 0.0),
            },
            reset_gap_ms: 250,
        },
    })
    .expect("valid configuration");
    let source = SourceContext {
        session_id: "synthetic-camera".into(),
        epoch_id: 1,
        processing_revision: 0,
        source_configuration_id: "synthetic-estimator".into(),
    };
    let mut latest = FlnSnapshot::empty();
    for sequence in 0..FRAMES {
        let (is_tracking, blend_shapes, head) = estimate(sequence);
        let timestamp_ms = 1_000 + FRAME_MS * sequence as i64;
        let outcome = session
            .submit(&Observation {
                observation_sequence: sequence,
                timestamp_ms,
                result_timestamp_ms: Some(timestamp_ms + 8),
                source: &source,
                is_tracking,
                blend_shapes,
                head,
            })
            .expect("a well-formed observation");
        assert!(outcome.published, "the synthetic stream is never rejected");
        if sequence % PRINT_EVERY == 0 || sequence == NO_FACE_FRAMES.start {
            assert!(session.read_latest(&mut latest));
            println!("{}", describe(&latest));
        }
    }
    session.reset();
    println!(
        "after reset: generation {}, snapshot present: {}",
        session.generation(),
        session.latest().is_some()
    );
}
