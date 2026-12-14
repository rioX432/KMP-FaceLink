//! Boundary cost, measured apart from inference (there is none here: inputs are prebuilt).
//!
//! Run: `cargo bench -p facelink-native --bench ffi_copy`
//!
//! Prints median ns/op over several runs for: the core alone, the safe Rust session, a C ABI
//! submit (lookup, lock, validation, conversion, core, snapshot build) and a C ABI read (lookup,
//! lock, one snapshot copy). The difference between the C submit and the core is the boundary.

use std::hint::black_box;
use std::time::Instant;

use facelink_core::face_tracking::BlendShapeValues;
use facelink_core::{
    CategoryParams, Channel, CoreConfig, ObservationFrame, ObservedChannels, OneEuroParams,
    ProcessingMode, SourceContext, TemporalAlgorithm, TemporalConfig, TrackingSession,
};
use facelink_native::abi::{
    fln_session_create, fln_session_read_latest, fln_session_release, fln_session_submit,
};
use facelink_native::layout::*;
use facelink_native::{HeadPose, NativeSession, Observation, SessionConfig};

const ITERATIONS: u64 = 200_000;
const RUNS: usize = 7;
const FRAME_MS: i64 = 33;
const SOURCE_SESSION: &str = "bench-camera";
const SOURCE_CONFIG: &str = "bench-estimator";

fn params() -> OneEuroParams {
    OneEuroParams {
        min_cutoff: 1.0,
        beta: 0.05,
        d_cutoff: 1.0,
        prediction_ms: 0.0,
    }
}

fn temporal() -> TemporalConfig {
    let p = params();
    TemporalConfig {
        algorithm: TemporalAlgorithm::TimestampCategoryV1,
        one_euro: p,
        categories: CategoryParams {
            mouth: p,
            eye: p,
            brow: p,
            cheek: p,
            jaw: p,
            other: p,
        },
        reset_gap_ms: 250,
    }
}

/// 51 measured channels (no `tongueOut`, as MediaPipe), values varying per frame.
fn values(sequence: u64) -> [f32; 52] {
    let mut dense = [0.0; 52];
    for (index, value) in dense.iter_mut().enumerate().take(51) {
        *value = ((sequence + index as u64) % 97) as f32 / 97.0;
    }
    dense
}

const MASK: u64 = (1 << 51) - 1;

fn median_ns(mut run: impl FnMut(u64) -> u64) -> f64 {
    let mut samples: Vec<f64> = (0..RUNS)
        .map(|round| {
            let start_sequence = round as u64 * ITERATIONS + 1;
            let started = Instant::now();
            let checksum = run(start_sequence);
            let elapsed = started.elapsed();
            black_box(checksum);
            elapsed.as_nanos() as f64 / ITERATIONS as f64
        })
        .collect();
    samples.sort_by(f64::total_cmp);
    samples[RUNS / 2]
}

fn source() -> SourceContext {
    SourceContext {
        session_id: SOURCE_SESSION.into(),
        epoch_id: 1,
        processing_revision: 0,
        source_configuration_id: SOURCE_CONFIG.into(),
    }
}

fn bench_core() -> f64 {
    let mut session = TrackingSession::new(CoreConfig {
        configuration_id: "bench".into(),
        image_estimator: None,
        mode: ProcessingMode::Selected,
        temporal: temporal(),
        routes: Default::default(),
        profile: None,
    })
    .expect("config");
    let frames: Vec<ObservationFrame> = (0..64u64)
        .map(|sequence| {
            let dense = values(sequence);
            let channels: ObservedChannels = Channel::all()
                .take(51)
                .map(|channel| (channel, dense[channel.index()]))
                .collect();
            ObservationFrame {
                observation_sequence: 0,
                context: source(),
                timestamp_ms: 0,
                is_tracking: true,
                channels,
                image: None,
            }
        })
        .collect();
    let mut frames = frames;
    median_ns(|start| {
        let mut checksum = 0u64;
        for sequence in start..start + ITERATIONS {
            let frame = &mut frames[(sequence % 64) as usize];
            frame.observation_sequence = sequence;
            frame.timestamp_ms = FRAME_MS * sequence as i64;
            let outcome = session.process(frame);
            checksum = checksum.wrapping_add(outcome.published.map_or(0, |p| p.len() as u64));
        }
        checksum
    })
}

fn bench_native_session() -> f64 {
    let mut session = NativeSession::new(SessionConfig {
        configuration_id: "bench".into(),
        mode: ProcessingMode::Selected,
        temporal: temporal(),
    })
    .expect("config");
    let source = source();
    let shapes: Vec<BlendShapeValues> = (0..64u64)
        .map(|sequence| {
            let dense = values(sequence);
            let mut shapes = BlendShapeValues::new();
            for channel in Channel::all().take(51) {
                shapes.set(channel, Some(dense[channel.index()]));
            }
            shapes
        })
        .collect();
    median_ns(|start| {
        let mut checksum = 0u64;
        for sequence in start..start + ITERATIONS {
            let outcome = session
                .submit(&Observation {
                    observation_sequence: sequence,
                    timestamp_ms: FRAME_MS * sequence as i64,
                    result_timestamp_ms: None,
                    source: &source,
                    is_tracking: true,
                    blend_shapes: shapes[(sequence % 64) as usize],
                    head: Some(HeadPose {
                        pose: [1.0, 2.0, 3.0, 0.1, 0.2, 0.3],
                        matrix: None,
                    }),
                })
                .expect("valid");
            checksum = checksum.wrapping_add(outcome.snapshot_sequence);
        }
        checksum
    })
}

fn abi_config() -> FlnSessionConfig {
    let p = FlnOneEuroParams {
        min_cutoff_hz: 1.0,
        beta: 0.05,
        d_cutoff_hz: 1.0,
        prediction_ms: 0.0,
    };
    FlnSessionConfig {
        struct_size: size_u32::<FlnSessionConfig>(),
        abi_version: FLN_ABI_VERSION,
        configuration_id: FlnUtf8 {
            ptr: b"bench".as_ptr(),
            len: 5,
        },
        mode: FLN_MODE_SELECTED,
        temporal_algorithm: FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
        one_euro: p,
        categories: [p; 6],
        reset_gap_ms: 250,
    }
}

fn abi_observation(sequence: u64, dense: &[f32; 52]) -> FlnObservation {
    FlnObservation {
        struct_size: size_u32::<FlnObservation>(),
        schema_version: FLN_OBSERVATION_SCHEMA_V1,
        observation_sequence: sequence,
        timestamp_ms: FRAME_MS * sequence as i64,
        result_timestamp_ms: 0,
        timestamp_domain: FLN_CLOCK_HOST_MONOTONIC_MS,
        flags: FLN_OBS_HAS_HEAD_POSE,
        source_session_id: FlnUtf8 {
            ptr: SOURCE_SESSION.as_ptr(),
            len: SOURCE_SESSION.len(),
        },
        source_configuration_id: FlnUtf8 {
            ptr: SOURCE_CONFIG.as_ptr(),
            len: SOURCE_CONFIG.len(),
        },
        epoch_id: 1,
        processing_revision: 0,
        is_tracking: 1,
        head_space: FLN_HEAD_SPACE_LEGACY_EULER_DEG_M,
        present_mask: MASK,
        blend_shapes: dense.as_ptr(),
        blend_shapes_len: 52,
        head_pose: [1.0, 2.0, 3.0, 0.1, 0.2, 0.3],
        head_matrix: [0.0; 16],
        matrix_layout: 0,
        reserved0: 0,
    }
}

fn bench_abi() -> (f64, f64) {
    let mut handle = 0u64;
    assert_eq!(
        unsafe { fln_session_create(&abi_config(), &mut handle) },
        FLN_STATUS_OK
    );
    let dense: Vec<[f32; 52]> = (0..64u64).map(values).collect();
    let mut result = FlnSubmitResult {
        struct_size: size_u32::<FlnSubmitResult>(),
        ..Default::default()
    };
    let submit = median_ns(|start| {
        let mut checksum = 0u64;
        for sequence in start..start + ITERATIONS {
            let observation = abi_observation(sequence, &dense[(sequence % 64) as usize]);
            let status = unsafe { fln_session_submit(handle, &observation, &mut result) };
            checksum = checksum.wrapping_add(status as u64 + result.snapshot_sequence);
        }
        checksum
    });
    let mut snapshot = FlnSnapshot::empty();
    let read = median_ns(|_| {
        let mut checksum = 0u64;
        for _ in 0..ITERATIONS {
            let status = unsafe { fln_session_read_latest(handle, black_box(&mut snapshot)) };
            checksum = checksum.wrapping_add(status as u64 + snapshot.snapshot_sequence);
        }
        checksum
    });
    assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    (submit, read)
}

fn main() {
    let core = bench_core();
    let native = bench_native_session();
    let (submit, read) = bench_abi();
    println!("facelink-native boundary benchmark: {ITERATIONS} frames x {RUNS} runs, median ns/op");
    println!(
        "  51 measured channels, TIMESTAMP_CATEGORY_V1, SELECTED; no inference, inputs prebuilt"
    );
    println!("  core TrackingSession::process      {core:>9.1}");
    println!("  NativeSession::submit (Rust API)   {native:>9.1}");
    println!("  fln_session_submit (C ABI)         {submit:>9.1}");
    println!("  fln_session_read_latest (C ABI)    {read:>9.1}");
    println!(
        "  boundary = C submit - core         {:>9.1}",
        submit - core
    );
    println!(
        "  snapshot bytes copied per read     {:>9}",
        std::mem::size_of::<FlnSnapshot>()
    );
}
