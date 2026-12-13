//! Strict JSON codec for `facelink-face-tracking-snapshot/1`, the field-for-field mirror of Kotlin
//! `FaceTrackingData` defined in `facelink_core::face_tracking`.
//!
//! One snapshot is one JSON object. Rules, all enforced on decode:
//!
//! - `schema_version` must be exactly [`SNAPSHOT_SCHEMA_VERSION`]; any other version is refused.
//! - Every key is required and no other key is allowed. A Kotlin nullable property is written as
//!   `null`, never omitted, so a missing key is always an error rather than a default.
//! - Duplicate keys, NaN and infinity are refused by the strict reader; a number must also fit a
//!   finite `f32`.
//! - Floats are JSON numbers. Integers are canonical decimal strings (`Int` and `Long` may carry a
//!   leading `-`, `ULong` may not; no leading zeros, no `-0`), so 64-bit values survive readers that
//!   parse numbers as doubles.
//! - Blend shape maps are objects keyed by ARKit name; an absent key is an absent channel, never a
//!   zero. Blend shape sets are arrays of ARKit names without duplicates. Unknown names are refused.
//!   The encoder writes both in Live Link order.
//! - The Kotlin `init` checks (non-blank identifiers, non-empty active set, non-negative provenance
//!   face index) are applied, so nothing Kotlin cannot construct is accepted.
//!
//! JSONL input whose first line declares this schema is re-encoded line by line by
//! [`run_snapshot_round_trip`]; the conformance comparator then checks the result against the
//! Kotlin writer's output.

use facelink_core::face_tracking::{
    AppliedTransform, BlendShapeValues, CalibrationPhase, ChannelSet, DimensionValue,
    EstimatorArtifact, FaceLandmark, FaceObservationProvenance, FacePipelineKind,
    FaceTrackingBackend, FaceTrackingData, GazeData, HeadTransform, InferenceMaterialization,
    InferenceRunningMode, PlatformIdentity, SnapshotError, ThermalState, TrackedFace,
    TrackingContextEpoch, TransformKind, TransformSpec, TransformStateDependence,
    SNAPSHOT_SCHEMA_VERSION,
};
use facelink_core::Channel;
use std::fmt::Write as _;

use crate::input::{decimal_u64, object};
use crate::json::{self, write_string, Value};

type Decoded<T> = Result<T, SnapshotError>;

const MAX_DECIMAL_DIGITS: usize = 20;

const SNAPSHOT_KEYS: [&str; 12] = [
    "schema_version",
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
const TRANSFORM_KEYS: [&str; 7] = [
    "pitch",
    "yaw",
    "roll",
    "position_x",
    "position_y",
    "position_z",
    "transform_matrix",
];
const GAZE_KEYS: [&str; 4] = [
    "left_eye_yaw",
    "left_eye_pitch",
    "right_eye_yaw",
    "right_eye_pitch",
];
const LANDMARK_KEYS: [&str; 5] = ["x", "y", "relative_depth", "visibility", "presence"];
const FACE_KEYS: [&str; 7] = [
    "face_index",
    "blend_shapes",
    "head_transform",
    "gaze_data",
    "landmarks",
    "confidence",
    "provenance",
];
const EPOCH_KEYS: [&str; 11] = [
    "epoch_id",
    "session_instance_id",
    "estimator",
    "platform",
    "running_mode",
    "resolved_delegate",
    "input_width",
    "input_height",
    "mirrored_before_inference",
    "configured_transforms",
    "active_blend_shapes",
];
const ESTIMATOR_KEYS: [&str; 3] = ["family", "library_version", "model_sha256"];
const PLATFORM_KEYS: [&str; 4] = [
    "platform",
    "os_version",
    "device_model",
    "estimator_configuration_id",
];
const SPEC_KEYS: [&str; 4] = [
    "kind",
    "implementation_id",
    "configuration_fingerprint",
    "state_dependence",
];
const PROVENANCE_KEYS: [&str; 9] = [
    "context_epoch_id",
    "face_index",
    "pipeline_kind",
    "applied_transforms",
    "calibration_phase",
    "calibration_state_revision",
    "processing_state_revision",
    "materialization",
    "emitted_blend_shapes",
];
const APPLIED_KEYS: [&str; 2] = ["kind", "transform_fingerprint"];

const THERMAL_STATES: [(&str, ThermalState); 4] = [
    ("NOMINAL", ThermalState::Nominal),
    ("FAIR", ThermalState::Fair),
    ("SERIOUS", ThermalState::Serious),
    ("CRITICAL", ThermalState::Critical),
];
const BACKENDS: [(&str, FaceTrackingBackend); 3] = [
    ("ARKIT", FaceTrackingBackend::Arkit),
    ("MEDIAPIPE", FaceTrackingBackend::Mediapipe),
    ("ONNX", FaceTrackingBackend::Onnx),
];
const RUNNING_MODES: [(&str, InferenceRunningMode); 3] = [
    ("IMAGE", InferenceRunningMode::Image),
    ("VIDEO", InferenceRunningMode::Video),
    ("LIVE_STREAM", InferenceRunningMode::LiveStream),
];
const TRANSFORM_KINDS: [(&str, TransformKind); 5] = [
    ("ENHANCER", TransformKind::Enhancer),
    ("CALIBRATOR", TransformKind::Calibrator),
    ("SMOOTHER", TransformKind::Smoother),
    ("ACTIVE_SHAPE_FILTER", TransformKind::ActiveShapeFilter),
    ("INTERPOLATOR", TransformKind::Interpolator),
];
const STATE_DEPENDENCES: [(&str, TransformStateDependence); 2] = [
    (
        "PORTABLE_CONFIGURATION",
        TransformStateDependence::PortableConfiguration,
    ),
    (
        "SESSION_LEARNED_STATE",
        TransformStateDependence::SessionLearnedState,
    ),
];
const PIPELINE_KINDS: [(&str, FacePipelineKind); 2] = [
    ("PRIMARY", FacePipelineKind::Primary),
    ("SECONDARY", FacePipelineKind::Secondary),
];
const CALIBRATION_PHASES: [(&str, CalibrationPhase); 3] = [
    ("DISABLED", CalibrationPhase::Disabled),
    ("WARMUP", CalibrationPhase::Warmup),
    ("ACTIVE", CalibrationPhase::Active),
];
const MATERIALIZATIONS: [(&str, InferenceMaterialization); 2] = [
    ("FULL_INFERENCE", InferenceMaterialization::FullInference),
    ("INTERPOLATED", InferenceMaterialization::Interpolated),
];

// ---------------------------------------------------------------------------------------------
// Decoding
// ---------------------------------------------------------------------------------------------

/// Decodes one snapshot object. The result has passed [`FaceTrackingData::validate`].
pub fn decode_snapshot(text: &str) -> Decoded<FaceTrackingData> {
    let value = json::parse(text).map_err(|error| SnapshotError::new(error.0))?;
    let Value::Object(entries) = &value else {
        return Err(SnapshotError::new("snapshot: expected an object"));
    };
    // The version is checked first so a future schema fails with a version error, not a key error.
    match entries.iter().find(|(key, _)| key == "schema_version") {
        Some((_, Value::Str(version))) if version == SNAPSHOT_SCHEMA_VERSION => {}
        Some((_, Value::Str(version))) => {
            return Err(SnapshotError::new(format!(
                "schema_version: unsupported '{version}', expected '{SNAPSHOT_SCHEMA_VERSION}'"
            )))
        }
        Some(_) => return Err(SnapshotError::new("schema_version: expected a string")),
        None => return Err(SnapshotError::new("snapshot: missing key 'schema_version'")),
    }
    let m = members(&value, "snapshot", &SNAPSHOT_KEYS)?;
    let data = FaceTrackingData {
        blend_shapes: blend_shapes(m("blend_shapes"), "blend_shapes")?,
        head_transform: head_transform(m("head_transform"), "head_transform")?,
        gaze_data: nullable(m("gaze_data"), "gaze_data", gaze)?,
        landmarks: nullable(m("landmarks"), "landmarks", landmarks)?,
        source_image_width: int32(m("source_image_width"), "source_image_width")?,
        source_image_height: int32(m("source_image_height"), "source_image_height")?,
        timestamp_ms: int64(m("timestamp_ms"), "timestamp_ms")?,
        is_tracking: boolean(m("is_tracking"), "is_tracking")?,
        faces: list(m("faces"), "faces", tracked_face)?,
        thermal_state: choice(m("thermal_state"), "thermal_state", &THERMAL_STATES)?,
        context_epoch: nullable(m("context_epoch"), "context_epoch", context_epoch)?,
    };
    data.validate()?;
    Ok(data)
}

/// Strict member lookup: every key in `keys` present, nothing else.
fn members<'a>(
    value: &'a Value,
    path: &str,
    keys: &'a [&'a str],
) -> Decoded<impl Fn(&str) -> &'a Value + 'a> {
    let found = object(value, path, keys).map_err(SnapshotError::new)?;
    // `object` guarantees every key in `keys` exists, so the lookup cannot fail for those keys.
    Ok(move |key: &str| found[key])
}

fn head_transform(value: &Value, path: &str) -> Decoded<HeadTransform> {
    let m = members(value, path, &TRANSFORM_KEYS)?;
    let field = |key: &str| float(m(key), &format!("{path}.{key}"));
    Ok(HeadTransform {
        pitch: field("pitch")?,
        yaw: field("yaw")?,
        roll: field("roll")?,
        position_x: field("position_x")?,
        position_y: field("position_y")?,
        position_z: field("position_z")?,
        transform_matrix: nullable(
            m("transform_matrix"),
            &format!("{path}.transform_matrix"),
            |item, item_path| list(item, item_path, float),
        )?,
    })
}

fn gaze(value: &Value, path: &str) -> Decoded<GazeData> {
    let m = members(value, path, &GAZE_KEYS)?;
    let field = |key: &str| float(m(key), &format!("{path}.{key}"));
    Ok(GazeData {
        left_eye_yaw: field("left_eye_yaw")?,
        left_eye_pitch: field("left_eye_pitch")?,
        right_eye_yaw: field("right_eye_yaw")?,
        right_eye_pitch: field("right_eye_pitch")?,
    })
}

fn landmarks(value: &Value, path: &str) -> Decoded<Vec<FaceLandmark>> {
    list(value, path, |point, point_path| {
        let m = members(point, point_path, &LANDMARK_KEYS)?;
        let optional = |key: &str| nullable(m(key), &format!("{point_path}.{key}"), float);
        Ok(FaceLandmark {
            x: float(m("x"), &format!("{point_path}.x"))?,
            y: float(m("y"), &format!("{point_path}.y"))?,
            relative_depth: optional("relative_depth")?,
            visibility: optional("visibility")?,
            presence: optional("presence")?,
        })
    })
}

fn tracked_face(value: &Value, path: &str) -> Decoded<TrackedFace> {
    let m = members(value, path, &FACE_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(TrackedFace {
        face_index: int32(m("face_index"), &at("face_index"))?,
        blend_shapes: blend_shapes(m("blend_shapes"), &at("blend_shapes"))?,
        head_transform: head_transform(m("head_transform"), &at("head_transform"))?,
        gaze_data: nullable(m("gaze_data"), &at("gaze_data"), gaze)?,
        landmarks: nullable(m("landmarks"), &at("landmarks"), landmarks)?,
        confidence: float(m("confidence"), &at("confidence"))?,
        provenance: nullable(m("provenance"), &at("provenance"), provenance)?,
    })
}

fn provenance(value: &Value, path: &str) -> Decoded<FaceObservationProvenance> {
    let m = members(value, path, &PROVENANCE_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(FaceObservationProvenance {
        context_epoch_id: uint64(m("context_epoch_id"), &at("context_epoch_id"))?,
        face_index: int32(m("face_index"), &at("face_index"))?,
        pipeline_kind: choice(m("pipeline_kind"), &at("pipeline_kind"), &PIPELINE_KINDS)?,
        applied_transforms: list(
            m("applied_transforms"),
            &at("applied_transforms"),
            applied_transform,
        )?,
        calibration_phase: choice(
            m("calibration_phase"),
            &at("calibration_phase"),
            &CALIBRATION_PHASES,
        )?,
        calibration_state_revision: uint64(
            m("calibration_state_revision"),
            &at("calibration_state_revision"),
        )?,
        processing_state_revision: uint64(
            m("processing_state_revision"),
            &at("processing_state_revision"),
        )?,
        materialization: choice(
            m("materialization"),
            &at("materialization"),
            &MATERIALIZATIONS,
        )?,
        emitted_blend_shapes: channel_set(m("emitted_blend_shapes"), &at("emitted_blend_shapes"))?,
    })
}

fn applied_transform(value: &Value, path: &str) -> Decoded<AppliedTransform> {
    let m = members(value, path, &APPLIED_KEYS)?;
    Ok(AppliedTransform {
        kind: choice(m("kind"), &format!("{path}.kind"), &TRANSFORM_KINDS)?,
        transform_fingerprint: text(
            m("transform_fingerprint"),
            &format!("{path}.transform_fingerprint"),
        )?,
    })
}

fn context_epoch(value: &Value, path: &str) -> Decoded<TrackingContextEpoch> {
    let m = members(value, path, &EPOCH_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(TrackingContextEpoch {
        epoch_id: uint64(m("epoch_id"), &at("epoch_id"))?,
        session_instance_id: text(m("session_instance_id"), &at("session_instance_id"))?,
        estimator: estimator(m("estimator"), &at("estimator"))?,
        platform: platform(m("platform"), &at("platform"))?,
        running_mode: dimension(m("running_mode"), &at("running_mode"), |item, item_path| {
            choice(item, item_path, &RUNNING_MODES)
        })?,
        resolved_delegate: dimension(m("resolved_delegate"), &at("resolved_delegate"), text)?,
        input_width: dimension(m("input_width"), &at("input_width"), int32)?,
        input_height: dimension(m("input_height"), &at("input_height"), int32)?,
        mirrored_before_inference: dimension(
            m("mirrored_before_inference"),
            &at("mirrored_before_inference"),
            boolean,
        )?,
        configured_transforms: list(
            m("configured_transforms"),
            &at("configured_transforms"),
            transform_spec,
        )?,
        active_blend_shapes: channel_set(m("active_blend_shapes"), &at("active_blend_shapes"))?,
    })
}

fn estimator(value: &Value, path: &str) -> Decoded<EstimatorArtifact> {
    let m = members(value, path, &ESTIMATOR_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(EstimatorArtifact {
        family: choice(m("family"), &at("family"), &BACKENDS)?,
        library_version: dimension(m("library_version"), &at("library_version"), text)?,
        model_sha256: dimension(m("model_sha256"), &at("model_sha256"), text)?,
    })
}

fn platform(value: &Value, path: &str) -> Decoded<PlatformIdentity> {
    let m = members(value, path, &PLATFORM_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(PlatformIdentity {
        platform: text(m("platform"), &at("platform"))?,
        os_version: dimension(m("os_version"), &at("os_version"), text)?,
        device_model: dimension(m("device_model"), &at("device_model"), text)?,
        estimator_configuration_id: dimension(
            m("estimator_configuration_id"),
            &at("estimator_configuration_id"),
            text,
        )?,
    })
}

fn transform_spec(value: &Value, path: &str) -> Decoded<TransformSpec> {
    let m = members(value, path, &SPEC_KEYS)?;
    let at = |key: &str| format!("{path}.{key}");
    Ok(TransformSpec {
        kind: choice(m("kind"), &at("kind"), &TRANSFORM_KINDS)?,
        implementation_id: text(m("implementation_id"), &at("implementation_id"))?,
        configuration_fingerprint: text(
            m("configuration_fingerprint"),
            &at("configuration_fingerprint"),
        )?,
        state_dependence: choice(
            m("state_dependence"),
            &at("state_dependence"),
            &STATE_DEPENDENCES,
        )?,
    })
}

/// `{"state":"KNOWN","value":...}`, `{"state":"NOT_APPLICABLE"}` or `{"state":"UNKNOWN"}`.
fn dimension<T>(
    value: &Value,
    path: &str,
    known: impl Fn(&Value, &str) -> Decoded<T>,
) -> Decoded<DimensionValue<T>> {
    let Value::Object(entries) = value else {
        return Err(SnapshotError::new(format!("{path}: expected an object")));
    };
    let state = entries
        .iter()
        .find(|(key, _)| key == "state")
        .map(|(_, state)| state)
        .ok_or_else(|| SnapshotError::new(format!("{path}: missing key 'state'")))?;
    match state {
        Value::Str(name) if name == "KNOWN" => {
            let m = members(value, path, &["state", "value"])?;
            Ok(DimensionValue::Known(known(
                m("value"),
                &format!("{path}.value"),
            )?))
        }
        Value::Str(name) if name == "NOT_APPLICABLE" => {
            object(value, path, &["state"]).map_err(SnapshotError::new)?;
            Ok(DimensionValue::NotApplicable)
        }
        Value::Str(name) if name == "UNKNOWN" => {
            object(value, path, &["state"]).map_err(SnapshotError::new)?;
            Ok(DimensionValue::Unknown)
        }
        _ => Err(SnapshotError::new(format!(
            "{path}.state: expected one of KNOWN, NOT_APPLICABLE, UNKNOWN"
        ))),
    }
}

fn blend_shapes(value: &Value, path: &str) -> Decoded<BlendShapeValues> {
    let Value::Object(entries) = value else {
        return Err(SnapshotError::new(format!("{path}: expected an object")));
    };
    let mut shapes = BlendShapeValues::new();
    for (name, coefficient) in entries {
        let channel = Channel::from_name(name)
            .ok_or_else(|| SnapshotError::new(format!("{path}: unknown channel '{name}'")))?;
        // Duplicate keys never reach this point: the strict reader refuses them.
        shapes.set(
            channel,
            Some(float(coefficient, &format!("{path}.{name}"))?),
        );
    }
    Ok(shapes)
}

fn channel_set(value: &Value, path: &str) -> Decoded<ChannelSet> {
    let Value::Array(items) = value else {
        return Err(SnapshotError::new(format!("{path}: expected an array")));
    };
    let mut set = ChannelSet::new();
    for (index, item) in items.iter().enumerate() {
        let Value::Str(name) = item else {
            return Err(SnapshotError::new(format!(
                "{path}[{index}]: expected a channel name"
            )));
        };
        let channel = Channel::from_name(name)
            .ok_or_else(|| SnapshotError::new(format!("{path}: unknown channel '{name}'")))?;
        if !set.insert(channel) {
            return Err(SnapshotError::new(format!(
                "{path}: duplicate channel '{name}'"
            )));
        }
    }
    Ok(set)
}

fn nullable<T>(
    value: &Value,
    path: &str,
    present: impl Fn(&Value, &str) -> Decoded<T>,
) -> Decoded<Option<T>> {
    match value {
        Value::Null => Ok(None),
        other => present(other, path).map(Some),
    }
}

fn list<T>(
    value: &Value,
    path: &str,
    item: impl Fn(&Value, &str) -> Decoded<T>,
) -> Decoded<Vec<T>> {
    let Value::Array(items) = value else {
        return Err(SnapshotError::new(format!("{path}: expected an array")));
    };
    items
        .iter()
        .enumerate()
        .map(|(index, element)| item(element, &format!("{path}[{index}]")))
        .collect()
}

fn choice<T: Copy>(value: &Value, path: &str, allowed: &[(&str, T)]) -> Decoded<T> {
    let names: Vec<&str> = allowed.iter().map(|(name, _)| *name).collect();
    match value {
        Value::Str(text) => allowed
            .iter()
            .find(|(name, _)| name == text)
            .map(|(_, variant)| *variant)
            .ok_or_else(|| SnapshotError::new(format!("{path}: '{text}' is not one of {names:?}"))),
        _ => Err(SnapshotError::new(format!(
            "{path}: expected one of {names:?}"
        ))),
    }
}

/// Any string, including an empty one; blankness is checked where Kotlin checks it.
fn text(value: &Value, path: &str) -> Decoded<String> {
    match value {
        Value::Str(text) => Ok(text.clone()),
        _ => Err(SnapshotError::new(format!("{path}: expected a string"))),
    }
}

fn boolean(value: &Value, path: &str) -> Decoded<bool> {
    match value {
        Value::Bool(flag) => Ok(*flag),
        _ => Err(SnapshotError::new(format!("{path}: expected a boolean"))),
    }
}

/// A JSON number that is finite both as written and after narrowing to `f32`.
fn float(value: &Value, path: &str) -> Decoded<f32> {
    let Value::Number(token) = value else {
        return Err(SnapshotError::new(format!("{path}: expected a number")));
    };
    let narrow: f32 = token
        .parse()
        .map_err(|_| SnapshotError::new(format!("{path}: number is not representable")))?;
    if narrow.is_finite() {
        Ok(narrow)
    } else {
        Err(SnapshotError::new(format!(
            "{path}: {token} does not fit a finite 32-bit float"
        )))
    }
}

fn uint64(value: &Value, path: &str) -> Decoded<u64> {
    decimal_u64(value, path).map_err(SnapshotError::new)
}

/// A canonical signed decimal string: `0`, or an optional `-` and digits without a leading zero.
fn int64(value: &Value, path: &str) -> Decoded<i64> {
    let Value::Str(text) = value else {
        return Err(SnapshotError::new(format!(
            "{path}: expected a decimal string"
        )));
    };
    let digits = text.strip_prefix('-').unwrap_or(text);
    let canonical = !digits.is_empty()
        && digits.len() <= MAX_DECIMAL_DIGITS
        && digits.bytes().all(|byte| byte.is_ascii_digit())
        && (digits == "0" || !digits.starts_with('0'))
        && text != "-0";
    if !canonical {
        return Err(SnapshotError::new(format!(
            "{path}: not a canonical decimal integer"
        )));
    }
    text.parse()
        .map_err(|_| SnapshotError::new(format!("{path}: exceeds the Int64 range")))
}

fn int32(value: &Value, path: &str) -> Decoded<i32> {
    i32::try_from(int64(value, path)?)
        .map_err(|_| SnapshotError::new(format!("{path}: exceeds the Int32 range")))
}

// ---------------------------------------------------------------------------------------------
// Encoding
// ---------------------------------------------------------------------------------------------

/// Encodes one snapshot as a single-line JSON object with keys in schema order.
/// Refuses values Kotlin could not construct or JSON could not carry.
pub fn encode_snapshot(data: &FaceTrackingData) -> Decoded<String> {
    data.validate()?;
    let mut out = String::new();
    out.push('{');
    key(&mut out, "schema_version", true);
    write_string(&mut out, SNAPSHOT_SCHEMA_VERSION);
    key(&mut out, "blend_shapes", false);
    write_shapes(&mut out, &data.blend_shapes);
    key(&mut out, "head_transform", false);
    write_transform(&mut out, &data.head_transform);
    key(&mut out, "gaze_data", false);
    write_nullable(&mut out, data.gaze_data.as_ref(), write_gaze);
    key(&mut out, "landmarks", false);
    write_nullable(&mut out, data.landmarks.as_deref(), write_landmarks);
    key(&mut out, "source_image_width", false);
    write_integer(&mut out, data.source_image_width);
    key(&mut out, "source_image_height", false);
    write_integer(&mut out, data.source_image_height);
    key(&mut out, "timestamp_ms", false);
    write_integer(&mut out, data.timestamp_ms);
    key(&mut out, "is_tracking", false);
    out.push_str(if data.is_tracking { "true" } else { "false" });
    key(&mut out, "faces", false);
    write_list(&mut out, &data.faces, write_face);
    key(&mut out, "thermal_state", false);
    write_choice(&mut out, data.thermal_state, &THERMAL_STATES);
    key(&mut out, "context_epoch", false);
    write_nullable(&mut out, data.context_epoch.as_ref(), write_epoch);
    out.push('}');
    Ok(out)
}

fn key(out: &mut String, name: &str, first: bool) {
    if !first {
        out.push(',');
    }
    write_string(out, name);
    out.push(':');
}

fn write_float(out: &mut String, value: f32) {
    // Debug formatting is the shortest round-trip form and a valid JSON number for finite values,
    // which `validate` has already guaranteed.
    let _ = write!(out, "{value:?}");
}

fn write_integer(out: &mut String, value: impl std::fmt::Display) {
    out.push('"');
    let _ = write!(out, "{value}");
    out.push('"');
}

fn write_choice<T: Copy + PartialEq>(out: &mut String, value: T, names: &[(&str, T)]) {
    let name = names
        .iter()
        .find(|(_, variant)| *variant == value)
        .map(|(name, _)| *name)
        .unwrap_or_default();
    write_string(out, name);
}

fn write_nullable<T: ?Sized>(out: &mut String, value: Option<&T>, write: fn(&mut String, &T)) {
    match value {
        Some(value) => write(out, value),
        None => out.push_str("null"),
    }
}

fn write_list<T>(out: &mut String, items: &[T], write: fn(&mut String, &T)) {
    out.push('[');
    for (index, item) in items.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }
        write(out, item);
    }
    out.push(']');
}

fn write_shapes(out: &mut String, shapes: &BlendShapeValues) {
    out.push('{');
    for (index, (channel, value)) in shapes.iter().enumerate() {
        key(out, channel.name(), index == 0);
        write_float(out, value);
    }
    out.push('}');
}

fn write_channel_set(out: &mut String, set: &ChannelSet) {
    out.push('[');
    for (index, channel) in set.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }
        write_string(out, channel.name());
    }
    out.push(']');
}

fn write_transform(out: &mut String, transform: &HeadTransform) {
    out.push('{');
    for (index, (name, value)) in TRANSFORM_KEYS
        .iter()
        .zip(transform.legacy_pose())
        .enumerate()
    {
        key(out, name, index == 0);
        write_float(out, value);
    }
    key(out, "transform_matrix", false);
    write_nullable(out, transform.transform_matrix.as_deref(), |out, matrix| {
        write_list(out, matrix, |out, value| write_float(out, *value))
    });
    out.push('}');
}

fn write_gaze(out: &mut String, gaze: &GazeData) {
    let values = [
        gaze.left_eye_yaw,
        gaze.left_eye_pitch,
        gaze.right_eye_yaw,
        gaze.right_eye_pitch,
    ];
    out.push('{');
    for (index, (name, value)) in GAZE_KEYS.iter().zip(values).enumerate() {
        key(out, name, index == 0);
        write_float(out, value);
    }
    out.push('}');
}

fn write_optional_float(out: &mut String, value: Option<f32>) {
    match value {
        Some(value) => write_float(out, value),
        None => out.push_str("null"),
    }
}

fn write_landmarks(out: &mut String, landmarks: &[FaceLandmark]) {
    write_list(out, landmarks, |out, landmark| {
        out.push('{');
        key(out, "x", true);
        write_float(out, landmark.x);
        key(out, "y", false);
        write_float(out, landmark.y);
        key(out, "relative_depth", false);
        write_optional_float(out, landmark.relative_depth);
        key(out, "visibility", false);
        write_optional_float(out, landmark.visibility);
        key(out, "presence", false);
        write_optional_float(out, landmark.presence);
        out.push('}');
    });
}

fn write_face(out: &mut String, face: &TrackedFace) {
    out.push('{');
    key(out, "face_index", true);
    write_integer(out, face.face_index);
    key(out, "blend_shapes", false);
    write_shapes(out, &face.blend_shapes);
    key(out, "head_transform", false);
    write_transform(out, &face.head_transform);
    key(out, "gaze_data", false);
    write_nullable(out, face.gaze_data.as_ref(), write_gaze);
    key(out, "landmarks", false);
    write_nullable(out, face.landmarks.as_deref(), write_landmarks);
    key(out, "confidence", false);
    write_float(out, face.confidence);
    key(out, "provenance", false);
    write_nullable(out, face.provenance.as_ref(), write_provenance);
    out.push('}');
}

fn write_provenance(out: &mut String, provenance: &FaceObservationProvenance) {
    out.push('{');
    key(out, "context_epoch_id", true);
    write_integer(out, provenance.context_epoch_id);
    key(out, "face_index", false);
    write_integer(out, provenance.face_index);
    key(out, "pipeline_kind", false);
    write_choice(out, provenance.pipeline_kind, &PIPELINE_KINDS);
    key(out, "applied_transforms", false);
    write_list(out, &provenance.applied_transforms, |out, transform| {
        out.push('{');
        key(out, "kind", true);
        write_choice(out, transform.kind, &TRANSFORM_KINDS);
        key(out, "transform_fingerprint", false);
        write_string(out, &transform.transform_fingerprint);
        out.push('}');
    });
    key(out, "calibration_phase", false);
    write_choice(out, provenance.calibration_phase, &CALIBRATION_PHASES);
    key(out, "calibration_state_revision", false);
    write_integer(out, provenance.calibration_state_revision);
    key(out, "processing_state_revision", false);
    write_integer(out, provenance.processing_state_revision);
    key(out, "materialization", false);
    write_choice(out, provenance.materialization, &MATERIALIZATIONS);
    key(out, "emitted_blend_shapes", false);
    write_channel_set(out, &provenance.emitted_blend_shapes);
    out.push('}');
}

fn write_dimension<T>(out: &mut String, value: &DimensionValue<T>, known: fn(&mut String, &T)) {
    out.push('{');
    key(out, "state", true);
    match value {
        DimensionValue::Known(item) => {
            write_string(out, "KNOWN");
            key(out, "value", false);
            known(out, item);
        }
        DimensionValue::NotApplicable => write_string(out, "NOT_APPLICABLE"),
        DimensionValue::Unknown => write_string(out, "UNKNOWN"),
    }
    out.push('}');
}

fn write_text(out: &mut String, text: &DimensionValue<String>) {
    write_dimension(out, text, |out, text| write_string(out, text));
}

fn write_epoch(out: &mut String, epoch: &TrackingContextEpoch) {
    out.push('{');
    key(out, "epoch_id", true);
    write_integer(out, epoch.epoch_id);
    key(out, "session_instance_id", false);
    write_string(out, &epoch.session_instance_id);
    key(out, "estimator", false);
    out.push('{');
    key(out, "family", true);
    write_choice(out, epoch.estimator.family, &BACKENDS);
    key(out, "library_version", false);
    write_text(out, &epoch.estimator.library_version);
    key(out, "model_sha256", false);
    write_text(out, &epoch.estimator.model_sha256);
    out.push('}');
    key(out, "platform", false);
    out.push('{');
    key(out, "platform", true);
    write_string(out, &epoch.platform.platform);
    key(out, "os_version", false);
    write_text(out, &epoch.platform.os_version);
    key(out, "device_model", false);
    write_text(out, &epoch.platform.device_model);
    key(out, "estimator_configuration_id", false);
    write_text(out, &epoch.platform.estimator_configuration_id);
    out.push('}');
    key(out, "running_mode", false);
    write_dimension(out, &epoch.running_mode, |out, mode| {
        write_choice(out, *mode, &RUNNING_MODES)
    });
    key(out, "resolved_delegate", false);
    write_text(out, &epoch.resolved_delegate);
    key(out, "input_width", false);
    write_dimension(out, &epoch.input_width, |out, side| {
        write_integer(out, side)
    });
    key(out, "input_height", false);
    write_dimension(out, &epoch.input_height, |out, side| {
        write_integer(out, side)
    });
    key(out, "mirrored_before_inference", false);
    write_dimension(out, &epoch.mirrored_before_inference, |out, flag| {
        out.push_str(if *flag { "true" } else { "false" })
    });
    key(out, "configured_transforms", false);
    write_list(out, &epoch.configured_transforms, |out, spec| {
        out.push('{');
        key(out, "kind", true);
        write_choice(out, spec.kind, &TRANSFORM_KINDS);
        key(out, "implementation_id", false);
        write_string(out, &spec.implementation_id);
        key(out, "configuration_fingerprint", false);
        write_string(out, &spec.configuration_fingerprint);
        key(out, "state_dependence", false);
        write_choice(out, spec.state_dependence, &STATE_DEPENDENCES);
        out.push('}');
    });
    key(out, "active_blend_shapes", false);
    write_channel_set(out, &epoch.active_blend_shapes);
    out.push('}');
}

// ---------------------------------------------------------------------------------------------
// JSONL round trip
// ---------------------------------------------------------------------------------------------

/// Whether the first line is a snapshot object declaring this schema.
pub fn declares_snapshot_schema(bytes: &[u8]) -> bool {
    let first = bytes
        .split(|byte| *byte == b'\n')
        .next()
        .unwrap_or_default();
    let Ok(text) = std::str::from_utf8(first) else {
        return false;
    };
    let Ok(Value::Object(entries)) = json::parse(text) else {
        return false;
    };
    entries.iter().any(|(key, value)| {
        key == "schema_version" && *value == Value::Str(SNAPSHOT_SCHEMA_VERSION.to_owned())
    })
}

/// Decodes every line of a snapshot JSONL file and re-encodes it; any bad line fails the whole file.
/// Blank lines are refused, except for the single trailing newline.
pub fn run_snapshot_round_trip(bytes: &[u8]) -> Decoded<String> {
    let text = std::str::from_utf8(bytes)
        .map_err(|_| SnapshotError::new("snapshot input is not valid UTF-8"))?;
    let body = text.strip_suffix('\n').unwrap_or(text);
    if body.is_empty() {
        return Err(SnapshotError::new("snapshot input has no rows"));
    }
    let mut out = String::new();
    for (index, line) in body.split('\n').enumerate() {
        let snapshot = decode_snapshot(line)
            .map_err(|error| SnapshotError::new(format!("line {}: {error}", index + 1)))?;
        out.push_str(&encode_snapshot(&snapshot)?);
        out.push('\n');
    }
    Ok(out)
}
