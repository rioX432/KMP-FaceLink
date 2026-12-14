//! The committed `facelink-observation-replay/1` traces, fed frame by frame through the C ABI,
//! against the committed Kotlin `experimentalReplay` reference outputs (written by Kotlin, not by
//! Rust). Only fixtures the ABI v1 can express run: coefficient input without calibration profile
//! or selection routes. The tolerance is the parity comparator's (abs 2e-6, rel 1e-5), unwidened.

mod common;

use std::path::PathBuf;

use common::*;
use facelink_core::{Channel, ProcessingMode, TemporalAlgorithm};
use facelink_native::abi::*;
use facelink_native::layout::*;
use facelink_native::session::{mode_code, rejection_code, status_code, temporal_code};
use facelink_replay::input::parse_replay;
use facelink_replay::json::{self, Value};

const ABS_TOL: f64 = 2e-6;
const REL_TOL: f64 = 1e-5;

fn parity_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../facelink-replay/tests/parity")
}

fn member<'a>(value: &'a Value, key: &str) -> &'a Value {
    let Value::Object(entries) = value else {
        panic!("not an object")
    };
    &entries
        .iter()
        .find(|(name, _)| name == key)
        .unwrap_or_else(|| panic!("missing {key}"))
        .1
}

fn text(value: &Value) -> &str {
    let Value::Str(text) = value else {
        panic!("not a string")
    };
    text
}

/// A Kotlin plane (`{name: number}` or null) compared with one ABI plane.
fn compare_plane(
    path: &str,
    reference: &Value,
    values: &[f32; CHANNELS],
    mask: u64,
    failures: &mut Vec<String>,
) {
    let Value::Object(entries) = reference else {
        failures.push(format!("{path}: reference is not an object"));
        return;
    };
    let mut expected_mask = 0u64;
    for (name, value) in entries {
        let index = Channel::from_name(name).expect("known channel").index();
        expected_mask |= 1 << index;
        let Value::Number(token) = value else {
            panic!("not a number")
        };
        let want: f64 = token.parse().expect("number");
        let got = f64::from(values[index]);
        if (want - got).abs() > ABS_TOL + REL_TOL * want.abs().max(got.abs()) {
            failures.push(format!("{path}.{name}: kotlin {want} vs abi {got}"));
        }
    }
    if expected_mask != mask {
        failures.push(format!(
            "{path}: kotlin mask {expected_mask:#x} vs abi {mask:#x}"
        ));
    }
}

fn abi_config(core: &facelink_core::CoreConfig) -> FlnSessionConfig {
    let p = |params: facelink_core::OneEuroParams| FlnOneEuroParams {
        min_cutoff_hz: params.min_cutoff,
        beta: params.beta,
        d_cutoff_hz: params.d_cutoff,
        prediction_ms: params.prediction_ms,
    };
    let c = core.temporal.categories;
    FlnSessionConfig {
        struct_size: size_u32::<FlnSessionConfig>(),
        abi_version: FLN_ABI_VERSION,
        configuration_id: FlnUtf8 {
            ptr: core.configuration_id.as_ptr(),
            len: core.configuration_id.len(),
        },
        mode: mode_code(core.mode),
        temporal_algorithm: temporal_code(core.temporal.algorithm),
        one_euro: p(core.temporal.one_euro),
        categories: [
            p(c.mouth),
            p(c.eye),
            p(c.brow),
            p(c.cheek),
            p(c.jaw),
            p(c.other),
        ],
        reset_gap_ms: core.temporal.reset_gap_ms,
    }
}

/// Replays one fixture through the ABI; returns the number of frames compared.
fn replay(stem: &str) -> usize {
    let input = std::fs::read(parity_dir().join(format!("{stem}.input.jsonl"))).expect("input");
    let replay = parse_replay(&input).expect("valid replay");
    let config = &replay.header.config;
    assert!(
        config.profile.is_none() && config.routes.is_empty() && config.image_estimator.is_none(),
        "{stem} needs features ABI v1 lacks"
    );
    let reference_text = std::fs::read_to_string(parity_dir().join(format!("{stem}.kotlin.jsonl")))
        .expect("reference");
    let references: Vec<Value> = reference_text
        .lines()
        .skip(1)
        .map(|line| json::parse(line).expect("JSON"))
        .collect();
    assert_eq!(references.len(), replay.frames.len(), "{stem}");

    let mut handle = 0u64;
    assert_eq!(
        unsafe { fln_session_create(&abi_config(config), &mut handle) },
        FLN_STATUS_OK,
        "{}",
        last_error()
    );
    let mut failures = Vec::new();
    for (frame, reference) in replay.frames.iter().zip(&references) {
        let mut values = [0.0f32; CHANNELS];
        let mut mask = 0u64;
        for (channel, value) in &frame.channels {
            values[channel.index()] = *value;
            mask |= 1 << channel.index();
        }
        let observation = FlnObservation {
            struct_size: size_u32::<FlnObservation>(),
            schema_version: FLN_OBSERVATION_SCHEMA_V1,
            observation_sequence: frame.observation_sequence,
            timestamp_ms: frame.timestamp_ms,
            result_timestamp_ms: 0,
            timestamp_domain: FLN_CLOCK_HOST_MONOTONIC_MS,
            flags: 0,
            source_session_id: FlnUtf8 {
                ptr: frame.context.session_id.as_ptr(),
                len: frame.context.session_id.len(),
            },
            source_configuration_id: FlnUtf8 {
                ptr: frame.context.source_configuration_id.as_ptr(),
                len: frame.context.source_configuration_id.len(),
            },
            epoch_id: frame.context.epoch_id,
            processing_revision: frame.context.processing_revision,
            is_tracking: u32::from(frame.is_tracking),
            head_space: 0,
            present_mask: mask,
            blend_shapes: values.as_ptr(),
            blend_shapes_len: CHANNELS,
            head_pose: [0.0; 6],
            head_matrix: [0.0; 16],
            matrix_layout: 0,
            reserved0: 0,
        };
        let (status, result) = submit_raw(handle, &observation);
        assert_eq!(status, FLN_STATUS_OK, "{stem}: {}", last_error());
        let path = format!("{stem}#{}", frame.observation_sequence);
        let want_status = text(member(reference, "status"));
        let want_rejection = match member(reference, "rejection") {
            Value::Null => "",
            other => text(other),
        };
        let got_status = match result.frame_status {
            FLN_FRAME_ACCEPTED => "ACCEPTED",
            FLN_FRAME_NO_FACE => "NO_FACE",
            _ => "REJECTED_INPUT",
        };
        if got_status != want_status {
            failures.push(format!(
                "{path}: status kotlin {want_status} vs abi {got_status}"
            ));
            continue;
        }
        if want_status == "REJECTED_INPUT" {
            let names = [
                "INVALID_TIMESTAMP",
                "MALFORMED_NO_FACE",
                "NON_FINITE_INPUT",
                "OUT_OF_RANGE_INPUT",
                "SOURCE_SESSION_CHANGED",
                "STALE_CONTEXT",
                "CONTEXT_MISMATCH",
                "DUPLICATE_INPUT",
                "OUT_OF_ORDER_INPUT",
                "PROFILE_CONTEXT_MISMATCH",
                "INVALID_GEOMETRY",
            ];
            let got = names
                .get(result.rejection as usize - 1)
                .copied()
                .unwrap_or("?");
            if got != want_rejection {
                failures.push(format!(
                    "{path}: rejection kotlin {want_rejection} vs abi {got}"
                ));
            }
            assert_eq!(result.published, 0);
            continue;
        }
        let snapshot = read(handle).expect("published snapshot");
        assert_eq!(snapshot.observation_sequence, frame.observation_sequence);
        compare_plane(
            &format!("{path}.estimator"),
            member(reference, "estimator"),
            &snapshot.raw,
            snapshot.raw_present_mask,
            &mut failures,
        );
        compare_plane(
            &format!("{path}.trial"),
            member(reference, "trial"),
            &snapshot.processed,
            snapshot.processed_present_mask,
            &mut failures,
        );
        compare_plane(
            &format!("{path}.published"),
            member(reference, "published"),
            &snapshot.published,
            snapshot.published_present_mask,
            &mut failures,
        );
        let processing = member(reference, "processing");
        let reset = matches!(member(processing, "dynamics_reset"), Value::Bool(true));
        if reset != (snapshot.flags & FLN_SNAP_DYNAMICS_RESET != 0) {
            failures.push(format!("{path}: dynamics_reset differs"));
        }
    }
    assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    assert!(failures.is_empty(), "{stem}:\n{}", failures.join("\n"));
    references.len()
}

#[test]
fn every_profile_free_coefficient_trace_matches_the_kotlin_reference_through_the_abi() {
    let fixtures = [
        "baseline_none",
        "legacy_category",
        "legacy_category_gaps",
        "legacy_one_euro_gaps",
        "legacy_one_euro_pred",
        "source_rejections",
        "timestamp_multi",
        "timestamp_short_gap",
    ];
    let frames: usize = fixtures.iter().map(|stem| replay(stem)).sum();
    assert!(frames > 50, "only {frames} frames compared");
}

#[test]
fn every_parity_fixture_is_either_replayed_here_or_needs_an_unsupported_feature() {
    let mut replayed = Vec::new();
    let mut unsupported = Vec::new();
    for entry in std::fs::read_dir(parity_dir()).expect("parity dir") {
        let name = entry
            .expect("entry")
            .file_name()
            .into_string()
            .expect("UTF-8");
        let Some(stem) = name.strip_suffix(".input.jsonl") else {
            continue;
        };
        if stem.ends_with(".reject") || stem.starts_with("live_") {
            continue;
        }
        let replay =
            parse_replay(&std::fs::read(parity_dir().join(&name)).unwrap()).expect("valid");
        let config = replay.header.config;
        if config.profile.is_none() && config.routes.is_empty() && config.image_estimator.is_none()
        {
            replayed.push(stem.to_owned());
        } else {
            unsupported.push(stem.to_owned());
        }
    }
    replayed.sort();
    assert_eq!(
        replayed,
        [
            "baseline_none",
            "legacy_category",
            "legacy_category_gaps",
            "legacy_one_euro_gaps",
            "legacy_one_euro_pred",
            "source_rejections",
            "timestamp_multi",
            "timestamp_short_gap"
        ],
        "a new expressible fixture must be added to the replay list"
    );
    assert!(!unsupported.is_empty());
    // The code tables used above agree with the core enums.
    assert_eq!(
        status_code(facelink_core::Status::NoFace),
        FLN_FRAME_NO_FACE
    );
    assert_eq!(
        rejection_code(Some(facelink_core::Rejection::InvalidGeometry)),
        FLN_REJECTION_INVALID_GEOMETRY
    );
    assert_eq!(mode_code(ProcessingMode::Selected), FLN_MODE_SELECTED);
    assert_eq!(
        temporal_code(TemporalAlgorithm::TimestampCategoryV1),
        FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1
    );
}
