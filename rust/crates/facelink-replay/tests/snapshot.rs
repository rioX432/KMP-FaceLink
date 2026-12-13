//! `facelink-face-tracking-snapshot/1`: the Kotlin-written fixture must decode and re-encode to the same
//! values, and anything Kotlin could not construct or JSON cannot carry must be refused.

use facelink_core::face_tracking::{FaceTrackingData, SNAPSHOT_SCHEMA_VERSION};
use facelink_core::Channel;
use facelink_replay::json::{self, write_string, Value};
use facelink_replay::snapshot::{decode_snapshot, encode_snapshot, run_snapshot_round_trip};

const KOTLIN_FIXTURE: &str = include_str!("snapshot/face_tracking_snapshots.kotlin.jsonl");
const SHA: &str = "0123456789abcdef0123456789abcdef01234567";

fn kotlin_rows() -> Vec<&'static str> {
    KOTLIN_FIXTURE.lines().collect()
}

/// The fixture row with a context epoch, two faces and provenance.
fn full_row() -> Value {
    json::parse(kotlin_rows()[2]).expect("fixture row parses")
}

fn render(value: &Value) -> String {
    let mut out = String::new();
    render_into(&mut out, value);
    out
}

fn render_into(out: &mut String, value: &Value) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(flag) => out.push_str(if *flag { "true" } else { "false" }),
        Value::Number(token) => out.push_str(token),
        Value::Str(text) => write_string(out, text),
        Value::Array(items) => {
            out.push('[');
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                render_into(out, item);
            }
            out.push(']');
        }
        Value::Object(members) => {
            out.push('{');
            for (index, (key, item)) in members.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                write_string(out, key);
                out.push(':');
                render_into(out, item);
            }
            out.push('}');
        }
    }
}

/// Follows a dotted path of object keys and array indices to a mutable member.
fn at<'a>(value: &'a mut Value, path: &str) -> &'a mut Value {
    path.split('.').fold(value, |current, step| match current {
        Value::Object(members) => {
            &mut members
                .iter_mut()
                .find(|(key, _)| key == step)
                .unwrap_or_else(|| panic!("no key {step}"))
                .1
        }
        Value::Array(items) => &mut items[step.parse::<usize>().expect("index")],
        _ => panic!("cannot descend into {step}"),
    })
}

fn object_members<'a>(value: &'a mut Value, path: &str) -> &'a mut Vec<(String, Value)> {
    let target = if path.is_empty() {
        value
    } else {
        at(value, path)
    };
    match target {
        Value::Object(members) => members,
        _ => panic!("{path} is not an object"),
    }
}

fn reject(text: &str, expected: &str) {
    match decode_snapshot(text) {
        Ok(_) => panic!("accepted {text}"),
        Err(error) => assert!(
            error.0.contains(expected),
            "error {error:?} does not mention {expected:?}"
        ),
    }
}

fn reject_with(edit: impl FnOnce(&mut Value), expected: &str) {
    let mut value = full_row();
    edit(&mut value);
    reject(&render(&value), expected);
}

/// Structural equality with numbers compared as `f32` bit patterns, so `1.4E-45` equals `1e-45`
/// but `-0.0` does not equal `0.0`.
fn assert_same_values(want: &Value, got: &Value, path: &str) {
    match (want, got) {
        (Value::Number(left), Value::Number(right)) => {
            let narrow = |token: &str| token.parse::<f32>().expect("f32").to_bits();
            assert_eq!(narrow(left), narrow(right), "{path}: {left} vs {right}");
        }
        (Value::Array(left), Value::Array(right)) => {
            assert_eq!(left.len(), right.len(), "{path}: length");
            for (index, (l, r)) in left.iter().zip(right).enumerate() {
                assert_same_values(l, r, &format!("{path}[{index}]"));
            }
        }
        (Value::Object(left), Value::Object(right)) => {
            let keys = |members: &[(String, Value)]| -> Vec<String> {
                members.iter().map(|(key, _)| key.clone()).collect()
            };
            assert_eq!(keys(left), keys(right), "{path}: keys");
            for ((key, l), (_, r)) in left.iter().zip(right) {
                assert_same_values(l, r, &format!("{path}.{key}"));
            }
        }
        _ => assert_eq!(want, got, "{path}"),
    }
}

#[test]
fn kotlin_fixture_round_trips_value_for_value() {
    let rows = kotlin_rows();
    assert_eq!(rows.len(), 5);
    for (index, line) in rows.iter().enumerate() {
        let decoded = decode_snapshot(line).unwrap_or_else(|error| panic!("row {index}: {error}"));
        let encoded = encode_snapshot(&decoded).expect("encode");
        let original = json::parse(line).expect("parse");
        let reencoded = json::parse(&encoded).expect("re-encoded output parses");
        assert_same_values(&original, &reencoded, &format!("row {}", index + 1));
        let again = encode_snapshot(&decode_snapshot(&encoded).expect("decode own output"))
            .expect("encode again");
        assert_eq!(encoded, again, "row {}: encoding is not stable", index + 1);
    }
}

#[test]
fn kotlin_fixture_keeps_presence_nullability_and_extremes() {
    let rows: Vec<FaceTrackingData> = kotlin_rows()
        .iter()
        .map(|line| decode_snapshot(line).expect("decode"))
        .collect();
    let channel = |name: &str| Channel::from_name(name).expect("channel");

    let not_tracking = &rows[0];
    assert_eq!(not_tracking, &FaceTrackingData::not_tracking(0));
    assert_eq!(rows[1].timestamp_ms, -5);

    let full = &rows[2];
    assert_eq!(full.blend_shapes.len(), 52);
    assert_eq!(full.blend_shapes.get(channel("jawOpen")), Some(0.25));
    assert_eq!(full.head_transform.legacy_pose()[0], 12.5);
    assert_eq!(
        full.head_transform.transform_matrix.as_ref().map(Vec::len),
        Some(16)
    );
    let epoch = full.context_epoch.as_ref().expect("epoch");
    assert_eq!(epoch.active_blend_shapes.len(), 52);
    let provenance = full.faces[0].provenance.as_ref().expect("provenance");
    assert_eq!(provenance.context_epoch_id, epoch.epoch_id);

    let sparse = &rows[3];
    assert_eq!(sparse.blend_shapes.get(channel("jawOpen")), Some(0.0));
    assert_eq!(sparse.blend_shapes.get(channel("tongueOut")), None);
    assert_eq!(sparse.landmarks.as_deref(), Some(&[][..]));
    assert_eq!(sparse.faces[1].landmarks, None);
    assert_eq!(sparse.timestamp_ms, i64::MAX);
    let sparse_epoch = sparse.context_epoch.as_ref().expect("epoch");
    assert_eq!(sparse_epoch.epoch_id, u64::MAX);
    assert!(sparse_epoch.session_instance_id.ends_with('\u{1F600}'));
    assert!(sparse_epoch.session_instance_id.contains("\"quoted\"\n"));

    let extreme = &rows[4];
    let brow = extreme
        .blend_shapes
        .get(channel("browInnerUp"))
        .expect("present");
    assert_eq!(brow.to_bits(), (-0.0_f32).to_bits());
    assert_eq!(
        extreme.blend_shapes.get(channel("noseSneerLeft")),
        Some(f32::from_bits(1))
    );
    assert_eq!(
        extreme.blend_shapes.get(channel("noseSneerRight")),
        Some(f32::MAX)
    );
    assert_eq!(extreme.timestamp_ms, i64::MIN);
    assert_eq!(extreme.source_image_width, i32::MIN);
    assert_eq!(extreme.head_transform.transform_matrix, Some(Vec::new()));
}

#[test]
fn schema_version_must_be_exactly_v1() {
    reject_with(
        |value| {
            *at(value, "schema_version") = Value::Str("facelink-face-tracking-snapshot/2".into())
        },
        "unsupported 'facelink-face-tracking-snapshot/2'",
    );
    reject_with(
        |value| *at(value, "schema_version") = Value::Number("1".into()),
        "schema_version: expected a string",
    );
    reject_with(
        |value| object_members(value, "").retain(|(key, _)| key != "schema_version"),
        "missing key 'schema_version'",
    );
    assert_eq!(SNAPSHOT_SCHEMA_VERSION, "facelink-face-tracking-snapshot/1");
}

#[test]
fn every_key_is_required_even_when_nullable() {
    let top = [
        "blend_shapes",
        "head_transform",
        "gaze_data",
        "landmarks",
        "source_image_width",
        "source_image_height",
        "timestamp_ms",
        "is_tracking",
        "faces",
        "thermal_state",
        "context_epoch",
    ];
    for key in top {
        reject_with(
            |value| object_members(value, "").retain(|(name, _)| name != key),
            &format!("missing key '{key}'"),
        );
    }
    let nested = [
        ("head_transform", "transform_matrix"),
        ("landmarks.0", "relative_depth"),
        ("faces.0", "provenance"),
        ("faces.0.provenance", "emitted_blend_shapes"),
        ("context_epoch", "active_blend_shapes"),
        ("context_epoch.estimator", "model_sha256"),
        ("context_epoch.platform", "estimator_configuration_id"),
        ("context_epoch.configured_transforms.0", "state_dependence"),
    ];
    for (path, key) in nested {
        reject_with(
            |value| object_members(value, path).retain(|(name, _)| name != key),
            &format!(
                "{path_text}: missing key '{key}'",
                path_text = path.replace(".0", "[0]")
            ),
        );
    }
}

#[test]
fn unknown_keys_are_refused() {
    reject_with(
        |value| object_members(value, "").push(("extra".into(), Value::Null)),
        "snapshot: unknown key 'extra'",
    );
    reject_with(
        |value| {
            object_members(value, "gaze_data")
                .push(("combined_yaw".into(), Value::Number("0".into())))
        },
        "gaze_data: unknown key 'combined_yaw'",
    );
    reject_with(
        |value| {
            object_members(value, "context_epoch")
                .push(("epoch_fingerprint".into(), Value::Str("x".into())))
        },
        "context_epoch: unknown key 'epoch_fingerprint'",
    );
}

#[test]
fn non_finite_and_out_of_range_floats_are_refused() {
    let line = kotlin_rows()[2];
    for (bad, expected) in [
        ("NaN", "unexpected character"),
        ("Infinity", "unexpected character"),
        ("-Infinity", "invalid number"),
        ("1e39", "does not fit a finite 32-bit float"),
        ("-3.5e38", "does not fit a finite 32-bit float"),
    ] {
        reject(
            &line.replacen("\"pitch\":12.5", &format!("\"pitch\":{bad}"), 1),
            expected,
        );
    }
    reject_with(
        |value| *at(value, "head_transform.pitch") = Value::Str("12.5".into()),
        "head_transform.pitch: expected a number",
    );
}

#[test]
fn channel_names_must_be_exact_arkit_names() {
    reject_with(
        |value| {
            object_members(value, "blend_shapes")
                .push(("JawOpen2".into(), Value::Number("0".into())))
        },
        "blend_shapes: unknown channel 'JawOpen2'",
    );
    reject_with(
        |value| {
            object_members(value, "faces.0.blend_shapes")
                .push(("jaw_open".into(), Value::Number("0".into())))
        },
        "faces[0].blend_shapes: unknown channel 'jaw_open'",
    );
    reject_with(
        |value| {
            *at(value, "context_epoch.active_blend_shapes.0") = Value::Str("EYE_BLINK_LEFT".into())
        },
        "unknown channel 'EYE_BLINK_LEFT'",
    );
    reject_with(
        |value| {
            *at(value, "context_epoch.active_blend_shapes.1") = Value::Str("eyeBlinkLeft".into())
        },
        "duplicate channel 'eyeBlinkLeft'",
    );
}

#[test]
fn duplicate_keys_are_refused_at_any_depth() {
    let line = kotlin_rows()[2];
    reject(
        &line.replacen(
            "\"is_tracking\":true",
            "\"is_tracking\":true,\"is_tracking\":true",
            1,
        ),
        "duplicate object key 'is_tracking'",
    );
    reject(
        &line.replacen("\"jawOpen\":0.25", "\"jawOpen\":0.25,\"jawOpen\":0.5", 1),
        "duplicate object key 'jawOpen'",
    );
}

#[test]
fn integers_must_be_canonical_decimal_strings_in_range() {
    for (path, bad, expected) in [
        ("timestamp_ms", "01", "not a canonical decimal integer"),
        ("timestamp_ms", "-0", "not a canonical decimal integer"),
        ("timestamp_ms", "+1", "not a canonical decimal integer"),
        ("timestamp_ms", "1.0", "not a canonical decimal integer"),
        (
            "timestamp_ms",
            "9223372036854775808",
            "exceeds the Int64 range",
        ),
        (
            "source_image_width",
            "2147483648",
            "exceeds the Int32 range",
        ),
        (
            "faces.0.face_index",
            "-2147483649",
            "exceeds the Int32 range",
        ),
        (
            "context_epoch.epoch_id",
            "-1",
            "not a canonical nonnegative decimal",
        ),
        (
            "context_epoch.epoch_id",
            "18446744073709551616",
            "exceeds the UInt64 range",
        ),
    ] {
        reject_with(|value| *at(value, path) = Value::Str(bad.into()), expected);
    }
    reject_with(
        |value| *at(value, "timestamp_ms") = Value::Number("5".into()),
        "timestamp_ms: expected a decimal string",
    );
}

#[test]
fn kotlin_init_checks_are_enforced() {
    reject_with(
        |value| {
            *at(value, "context_epoch.session_instance_id") = Value::Str(" \u{1c}\u{3000}".into())
        },
        "context_epoch.session_instance_id: must not be blank",
    );
    reject_with(
        |value| *at(value, "context_epoch.platform.platform") = Value::Str(String::new()),
        "context_epoch.platform.platform: must not be blank",
    );
    reject_with(
        |value| {
            *at(
                value,
                "context_epoch.configured_transforms.1.implementation_id",
            ) = Value::Str("\t".into())
        },
        "configured_transforms[1].implementation_id: must not be blank",
    );
    reject_with(
        |value| {
            *at(
                value,
                "faces.0.provenance.applied_transforms.0.transform_fingerprint",
            ) = Value::Str(" ".into())
        },
        "applied_transforms[0].transform_fingerprint: must not be blank",
    );
    reject_with(
        |value| *at(value, "context_epoch.active_blend_shapes") = Value::Array(Vec::new()),
        "context_epoch.active_blend_shapes: must not be empty",
    );
    reject_with(
        |value| *at(value, "faces.0.provenance.face_index") = Value::Str("-1".into()),
        "faces[0].provenance.face_index: must not be negative",
    );
    // U+0085 is Rust whitespace but not Kotlin whitespace, so Kotlin accepts it as an identifier.
    let mut value = full_row();
    *at(&mut value, "context_epoch.session_instance_id") = Value::Str("\u{85}".into());
    assert!(decode_snapshot(&render(&value)).is_ok());
    // An empty Known string is legal in Kotlin and must stay legal.
    let mut value = full_row();
    *at(&mut value, "context_epoch.resolved_delegate.value") = Value::Str(String::new());
    assert!(decode_snapshot(&render(&value)).is_ok());
}

#[test]
fn enums_dimensions_and_types_are_checked() {
    reject_with(
        |value| *at(value, "thermal_state") = Value::Str("HOT".into()),
        "thermal_state: 'HOT' is not one of",
    );
    reject_with(
        |value| *at(value, "is_tracking") = Value::Str("true".into()),
        "is_tracking: expected a boolean",
    );
    reject_with(
        |value| *at(value, "head_transform") = Value::Null,
        "head_transform: expected an object",
    );
    reject_with(
        |value| *at(value, "faces") = Value::Null,
        "faces: expected an array",
    );
    reject_with(
        |value| {
            object_members(value, "context_epoch.resolved_delegate")
                .retain(|(key, _)| key != "value")
        },
        "context_epoch.resolved_delegate: missing key 'value'",
    );
    reject_with(
        |value| {
            object_members(value, "context_epoch.platform.device_model")
                .push(("value".into(), Value::Str("x".into())))
        },
        "context_epoch.platform.device_model: unknown key 'value'",
    );
    reject_with(
        |value| {
            *at(value, "context_epoch.platform.device_model.state") = Value::Str("MISSING".into())
        },
        "device_model.state: expected one of KNOWN, NOT_APPLICABLE, UNKNOWN",
    );
    reject_with(
        |value| *at(value, "context_epoch.running_mode.value") = Value::Str("STREAM".into()),
        "context_epoch.running_mode.value: 'STREAM' is not one of",
    );
    reject_with(
        |value| {
            *at(value, "context_epoch.mirrored_before_inference.value") = Value::Str("false".into())
        },
        "mirrored_before_inference.value: expected a boolean",
    );
    reject("[]", "snapshot: expected an object");
    reject("{", "column 2");
}

#[test]
fn encoder_refuses_values_json_or_kotlin_cannot_carry() {
    let mut data = decode_snapshot(kotlin_rows()[2]).expect("decode");
    data.head_transform.yaw = f32::INFINITY;
    assert!(encode_snapshot(&data).is_err());
    let mut data = decode_snapshot(kotlin_rows()[2]).expect("decode");
    if let Some(epoch) = data.context_epoch.as_mut() {
        epoch.session_instance_id = " ".into();
    }
    assert!(encode_snapshot(&data).is_err());
}

#[test]
fn jsonl_round_trip_runs_through_the_replay_entry_point() {
    let output = facelink_replay::run_replay(KOTLIN_FIXTURE.as_bytes(), SHA).expect("round trip");
    assert_eq!(output.lines().count(), 5);
    assert_eq!(
        output,
        run_snapshot_round_trip(KOTLIN_FIXTURE.as_bytes()).expect("direct")
    );

    let rows = kotlin_rows();
    let blank_inside = format!("{}\n\n{}\n", rows[0], rows[1]);
    let error = run_snapshot_round_trip(blank_inside.as_bytes()).expect_err("blank line");
    assert!(error.0.starts_with("line 2:"), "{error:?}");

    let bad_last = format!("{}\n{}\n", rows[0], rows[1].replace("\"-5\"", "\"-05\""));
    let error = facelink_replay::run_replay(bad_last.as_bytes(), SHA).expect_err("bad row");
    assert!(
        error.to_string().contains("line 2: timestamp_ms"),
        "{error}"
    );
}
