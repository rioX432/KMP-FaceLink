//! R04/L01: Rust replay against committed Kotlin reference outputs and the shared Live Link golden.
//!
//! The reference files were produced by the Kotlin `experimentalReplay` task, never by this crate.

use std::path::PathBuf;

use facelink_core::legacy_adapter::{lower_legacy_pose, lower_live_link, LegacyPose};
use facelink_core::{Channel, ObservedChannels, CHANNEL_COUNT};
use facelink_replay::json::{self, Value};
use facelink_replay::run_replay;

const ABS_TOL: f64 = 2e-6;
const REL_TOL: f64 = 1e-5;
const SOURCE_SHA: &str = "218e0f998b0ecdfdbeeac02b6aa8c23e8cce72bb";

fn crate_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
}

fn repo_root() -> PathBuf {
    crate_dir().join("../../..")
}

fn compare(path: &str, reference: &Value, candidate: &Value, failures: &mut Vec<String>) {
    match (reference, candidate) {
        (Value::Number(a), Value::Number(b)) => {
            let (a, b): (f64, f64) = (a.parse().unwrap(), b.parse().unwrap());
            if (a - b).abs() > ABS_TOL + REL_TOL * a.abs().max(b.abs()) {
                failures.push(format!("{path}: {a} vs {b}"));
            }
        }
        (Value::Object(a), Value::Object(b)) => {
            let keys = |entries: &Vec<(String, Value)>| {
                entries.iter().map(|(k, _)| k.clone()).collect::<Vec<_>>()
            };
            if keys(a) != keys(b) {
                failures.push(format!("{path}: keys {:?} vs {:?}", keys(a), keys(b)));
                return;
            }
            for ((key, left), (_, right)) in a.iter().zip(b) {
                compare(&format!("{path}.{key}"), left, right, failures);
            }
        }
        (Value::Array(a), Value::Array(b)) if a.len() == b.len() => {
            for (index, (left, right)) in a.iter().zip(b).enumerate() {
                compare(&format!("{path}[{index}]"), left, right, failures);
            }
        }
        (a, b) if a == b => {}
        (a, b) => failures.push(format!("{path}: {a:?} vs {b:?}")),
    }
}

fn rows(text: &str) -> Vec<Value> {
    text.lines()
        .map(|line| json::parse(line).unwrap())
        .collect()
}

fn member<'a>(value: &'a Value, key: &str) -> &'a Value {
    let Value::Object(entries) = value else {
        panic!("not an object")
    };
    &entries.iter().find(|(name, _)| name == key).unwrap().1
}

fn assert_parity(input: PathBuf, reference: PathBuf) {
    assert_parity_with_header(
        input,
        reference,
        &[
            "fixture_id",
            "run_id",
            "input_sha256",
            "supported_subset",
            "schema_version",
        ],
    );
}

/// Every row except the header must match within tolerance; in the header only the implementation name and its
/// source SHA may differ from the identity `keys`.
fn assert_parity_with_header(input: PathBuf, reference: PathBuf, keys: &[&str]) {
    let bytes = std::fs::read(&input).unwrap();
    let produced = run_replay(&bytes, SOURCE_SHA).unwrap();
    let expected = std::fs::read_to_string(reference).unwrap();
    let (reference_rows, candidate_rows) = (rows(&expected), rows(&produced));
    assert_eq!(reference_rows.len(), candidate_rows.len(), "row count");
    let mut failures = Vec::new();
    for (index, (reference, candidate)) in reference_rows.iter().zip(&candidate_rows).enumerate() {
        if index == 0 {
            for key in keys {
                compare(
                    &format!("header.{key}"),
                    member(reference, key),
                    member(candidate, key),
                    &mut failures,
                );
            }
            assert_eq!(
                member(candidate, "implementation"),
                &Value::Str("rust".into())
            );
        } else {
            compare(&format!("row{index}"), reference, candidate, &mut failures);
        }
    }
    assert!(failures.is_empty(), "{input:?}: {failures:#?}");
}

#[test]
fn shipped_fixtures_match_kotlin() {
    let inputs = repo_root().join("kmp-facelink-cbridge/conformance/experimental/inputs");
    for name in [
        "timestamp_oracle",
        "normalization_oracle",
        "sequence_edge_cases",
        "tongue_presence",
    ] {
        assert_parity(
            inputs.join(format!("{name}.jsonl")),
            crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")),
        );
    }
}

#[test]
fn stress_inputs_match_kotlin() {
    for name in [
        "timestamp_multi",
        "legacy_category",
        "legacy_one_euro_pred",
        "timestamp_calib_latch",
        "legacy_calib_weighted",
    ] {
        assert_parity(
            crate_dir().join(format!("tests/parity/{name}.input.jsonl")),
            crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")),
        );
    }
}

#[test]
fn edge_path_inputs_match_kotlin() {
    for name in [
        "source_rejections",
        "baseline_none",
        "shadow_none_routes",
        "calibration_window",
        "legacy_one_euro_gaps",
        "legacy_category_gaps",
        "timestamp_short_gap",
    ] {
        assert_parity(
            crate_dir().join(format!("tests/parity/{name}.input.jsonl")),
            crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")),
        );
    }
}

/// Live `SmoothingConfig` smoothers alone (`facelink-live-smoother-replay/1`).
#[test]
fn live_smoother_inputs_match_kotlin() {
    for name in [
        "live_ema",
        "live_kalman",
        "live_kalman_prediction",
        "live_one_euro_prediction",
        "live_category_aware",
    ] {
        assert_parity_with_header(
            crate_dir().join(format!("tests/parity/{name}.input.jsonl")),
            crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")),
            &[
                "fixture_id",
                "run_id",
                "input_sha256",
                "smoother_id",
                "schema_version",
            ],
        );
    }
}

/// Each live reference really leaves the raw input: a mismatch in the smoother would show up as a value change.
#[test]
fn live_smoother_references_exercise_resets_and_filtering() {
    for name in ["live_ema", "live_kalman_prediction", "live_category_aware"] {
        let input =
            std::fs::read_to_string(crate_dir().join(format!("tests/parity/{name}.input.jsonl")))
                .unwrap();
        let reference =
            std::fs::read_to_string(crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")))
                .unwrap();
        assert!(
            reference.contains("{\"kind\":\"reset\""),
            "{name}: no reset row"
        );
        let (inputs, outputs) = (rows(&input), rows(&reference));
        let changed = inputs.iter().zip(&outputs).skip(1).any(|(row, out)| {
            member(row, "kind") == &Value::Str("frame".into())
                && member(row, "blend_shapes") != member(out, "smoothed")
        });
        assert!(changed, "{name}: smoother never changed a value");
    }
}

#[test]
fn landmark_inputs_match_kotlin() {
    for name in ["aperture_calibration", "aperture_estimator_source"] {
        assert_parity(
            crate_dir().join(format!("tests/parity/{name}.input.jsonl")),
            crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")),
        );
    }
}

#[test]
fn landmark_references_exercise_aperture_paths() {
    let reference =
        std::fs::read_to_string(crate_dir().join("tests/parity/aperture_calibration.kotlin.jsonl"))
            .unwrap();
    for expected in [
        "LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1",
        "personal-calibration:mediapipe-aperture:jawOpen",
        "calibration_signal_missing",
        "calibration_time_outside_evaluation",
        "INVALID_GEOMETRY",
        "MALFORMED_NO_FACE",
    ] {
        assert!(reference.contains(expected), "{expected} missing");
    }
}

/// The aperture model contract refuses these, so both implementations fail with no output.
#[test]
fn unverified_aperture_models_are_rejected() {
    for name in ["aperture_unverified_model", "aperture_mirrored"] {
        let path = crate_dir().join(format!("tests/parity/{name}.reject.input.jsonl"));
        let error = run_replay(&std::fs::read(&path).unwrap(), SOURCE_SHA)
            .err()
            .unwrap_or_else(|| panic!("{name} must be rejected"));
        assert!(
            error
                .to_string()
                .contains("calibration produced no usable channel"),
            "{name}: {error}"
        );
    }
}

#[test]
fn edge_path_references_exercise_each_rejection_and_mode() {
    let read = |name: &str| {
        std::fs::read_to_string(crate_dir().join(format!("tests/parity/{name}.kotlin.jsonl")))
            .unwrap()
    };
    let rejections = read("source_rejections");
    for expected in [
        "STALE_CONTEXT",
        "CONTEXT_MISMATCH",
        "SOURCE_SESSION_CHANGED",
    ] {
        assert!(rejections.contains(expected), "{expected} missing");
    }
    assert!(read("calibration_window").contains("calibration_time_outside_evaluation"));
    let baseline =
        std::fs::read_to_string(crate_dir().join("tests/parity/baseline_none.input.jsonl"))
            .unwrap();
    assert!(baseline.contains("\"mode\":\"BASELINE\""));
    assert!(baseline.contains("\"algorithm\":\"NONE\""));
}

#[test]
fn comparison_detects_a_perturbed_coefficient() {
    let input = crate_dir().join("tests/parity/timestamp_multi.input.jsonl");
    let produced = run_replay(&std::fs::read(input).unwrap(), SOURCE_SHA).unwrap();
    let reference =
        std::fs::read_to_string(crate_dir().join("tests/parity/timestamp_multi.kotlin.jsonl"))
            .unwrap();
    let (mut candidate_rows, reference_rows) = (rows(&produced), rows(&reference));
    let Value::Object(frame) = &mut candidate_rows[3] else {
        panic!()
    };
    let published = &mut frame.iter_mut().find(|(k, _)| k == "published").unwrap().1;
    let Value::Object(shapes) = published else {
        panic!()
    };
    shapes[0].1 = Value::Number("0.987654".into());
    let mut failures = Vec::new();
    compare(
        "row3",
        &reference_rows[3],
        &candidate_rows[3],
        &mut failures,
    );
    assert!(!failures.is_empty());
}

fn f32_of(value: &Value) -> f32 {
    let Value::Number(token) = value else {
        panic!("not a number")
    };
    token.parse().unwrap()
}

#[test]
fn live_link_golden_lowering() {
    let text = std::fs::read_to_string(
        repo_root().join("kmp-facelink-cbridge/conformance/live_link_conformance.json"),
    )
    .unwrap();
    let golden = json::parse(&text).unwrap();
    let Value::Array(order) = member(&golden, "blendShapeChannelOrder") else {
        panic!()
    };
    assert_eq!(order.len(), CHANNEL_COUNT);
    for (index, name) in order.iter().enumerate() {
        let Value::Str(name) = name else { panic!() };
        assert_eq!(
            Channel::from_name(name).unwrap().index(),
            index,
            "order of {name}"
        );
    }
    let Value::Array(cases) = member(&golden, "cases") else {
        panic!()
    };
    assert_eq!(cases.len(), 9);
    for case in cases {
        let input = member(case, "input");
        let mut channels = ObservedChannels::new();
        let Value::Object(shapes) = member(input, "blendShapes") else {
            panic!()
        };
        for (name, value) in shapes {
            channels.insert(Channel::from_name(name).unwrap(), f32_of(value));
        }
        let expected = member(case, "expected");
        let Value::Array(dense) = member(expected, "blendShapesLiveLink") else {
            panic!()
        };
        let lowered = lower_live_link(&channels);
        for (index, want) in dense.iter().enumerate() {
            assert_eq!(
                lowered[index],
                f32_of(want),
                "case {:?} channel {index}",
                member(case, "name")
            );
        }
        let head = member(input, "head");
        let pose = LegacyPose {
            pitch: f32_of(member(head, "pitch")),
            yaw: f32_of(member(head, "yaw")),
            roll: f32_of(member(head, "roll")),
            position_x: f32_of(member(head, "positionX")),
            position_y: f32_of(member(head, "positionY")),
            position_z: f32_of(member(head, "positionZ")),
        };
        let expected_head = member(expected, "head");
        let want = [
            "pitch",
            "yaw",
            "roll",
            "positionX",
            "positionY",
            "positionZ",
        ]
        .map(|key| f32_of(member(expected_head, key)));
        assert_eq!(lower_legacy_pose(&pose), want);
    }
}
