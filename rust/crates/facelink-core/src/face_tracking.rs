//! Field-for-field mirror of the Kotlin `FaceTrackingData` frame snapshot (schema
//! `facelink-face-tracking-snapshot/1`).
//!
//! Every type here corresponds to one Kotlin type in `io.github.kmpfacelink.model` and carries
//! exactly its constructor properties, with the Kotlin numeric widths (`Float` -> `f32`, `Int` ->
//! `i32`, `Long` -> `i64`, `ULong` -> `u64`). Nothing is added that Kotlin lacks:
//!
//! - There is one clock, `timestamp_ms`, as in Kotlin. Kotlin does not separate capture time from
//!   result or emit time and carries no prediction age, so neither does this type.
//! - Per-channel presence is the only per-channel validity Kotlin has: a blend shape is present
//!   when the estimator measured it, and an absent channel is not a zero. Per-landmark `visibility`
//!   and `presence`, per-face `confidence` and the per-face provenance are mirrored where Kotlin has
//!   them; there is no per-channel confidence.
//! - Derived Kotlin properties (`GazeData.combinedYaw/combinedPitch`,
//!   `TrackingContextEpoch.configurationFingerprint/epochFingerprint`) are not stored; they are
//!   functions of the stored fields.
//! - Kotlin does not check that `faces[0]` agrees with the top-level single-face fields, nor that
//!   `transform_matrix` has 16 entries, so neither is enforced here.
//!
//! [`FaceTrackingData::validate`] applies the checks the Kotlin `init` blocks make, plus finiteness,
//! because JSON cannot carry NaN or infinity. The JSON codec lives in `facelink-replay`.

use crate::channel::{Channel, CHANNEL_COUNT};

/// Schema identifier written into every encoded snapshot.
pub const SNAPSHOT_SCHEMA_VERSION: &str = "facelink-face-tracking-snapshot/1";

/// Kotlin `BlendShapeData` (`Map<BlendShape, Float>`), stored in Live Link wire order.
///
/// `None` means the estimator did not produce that channel; `Some(0.0)` is a measured rest value.
/// Mapping is by ARKit name, so the Kotlin enum's anatomical ordinal order never leaks in.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct BlendShapeValues {
    values: [Option<f32>; CHANNEL_COUNT],
}

impl Default for BlendShapeValues {
    fn default() -> Self {
        Self {
            values: [None; CHANNEL_COUNT],
        }
    }
}

impl BlendShapeValues {
    /// No channel measured (Kotlin `emptyMap()`).
    pub fn new() -> Self {
        Self::default()
    }

    /// Every channel measured at rest (Kotlin `allShapesAtRest()`).
    pub fn all_at_rest() -> Self {
        Self {
            values: [Some(0.0); CHANNEL_COUNT],
        }
    }

    pub fn get(&self, channel: Channel) -> Option<f32> {
        self.values[channel.index()]
    }

    pub fn set(&mut self, channel: Channel, value: Option<f32>) {
        self.values[channel.index()] = value;
    }

    /// Present channels in Live Link order.
    pub fn iter(&self) -> impl Iterator<Item = (Channel, f32)> + '_ {
        Channel::all().filter_map(|channel| self.get(channel).map(|value| (channel, value)))
    }

    pub fn len(&self) -> usize {
        self.values.iter().filter(|value| value.is_some()).count()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// The Live Link 52-float lowering: absent channels become 0, as in
    /// `LiveLinkBlendShapes.lower`; pair it with [`Self::present_mask`].
    pub fn to_live_link_array(&self) -> [f32; CHANNEL_COUNT] {
        self.values.map(|value| value.unwrap_or(0.0))
    }

    /// Kotlin `LiveLinkBlendShapes.presentMask`: bit `i` is set when Live Link channel `i` is present.
    pub fn present_mask(&self) -> u64 {
        self.iter()
            .fold(0, |mask, (channel, _)| mask | (1 << channel.index()))
    }
}

/// Kotlin `Set<BlendShape>`, stored as a bit set over Live Link indices.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct ChannelSet(u64);

impl ChannelSet {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn all() -> Self {
        Channel::all().collect()
    }

    /// Adds `channel`; returns false when it was already present.
    pub fn insert(&mut self, channel: Channel) -> bool {
        let bit = 1 << channel.index();
        let fresh = self.0 & bit == 0;
        self.0 |= bit;
        fresh
    }

    pub fn contains(&self, channel: Channel) -> bool {
        self.0 & (1 << channel.index()) != 0
    }

    /// Members in Live Link order.
    pub fn iter(&self) -> impl Iterator<Item = Channel> + '_ {
        Channel::all().filter(|channel| self.contains(*channel))
    }

    pub fn len(&self) -> usize {
        self.0.count_ones() as usize
    }

    pub fn is_empty(&self) -> bool {
        self.0 == 0
    }
}

impl FromIterator<Channel> for ChannelSet {
    fn from_iter<I: IntoIterator<Item = Channel>>(iter: I) -> Self {
        let mut set = ChannelSet::new();
        for channel in iter {
            set.insert(channel);
        }
        set
    }
}

/// Kotlin `HeadTransform`: Euler angles in degrees and translation, plus the optional raw matrix.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct HeadTransform {
    pub pitch: f32,
    pub yaw: f32,
    pub roll: f32,
    pub position_x: f32,
    pub position_y: f32,
    pub position_z: f32,
    /// Column-major 4x4 by Kotlin documentation; the length is not checked there or here.
    pub transform_matrix: Option<Vec<f32>>,
}

impl HeadTransform {
    /// The legacy six-float pose `[pitch, yaw, roll, x, y, z]`, units unchanged.
    pub fn legacy_pose(&self) -> [f32; 6] {
        [
            self.pitch,
            self.yaw,
            self.roll,
            self.position_x,
            self.position_y,
            self.position_z,
        ]
    }
}

/// Kotlin `GazeData`, degrees relative to the head's forward direction.
#[derive(Clone, Copy, Debug, PartialEq, Default)]
pub struct GazeData {
    pub left_eye_yaw: f32,
    pub left_eye_pitch: f32,
    pub right_eye_yaw: f32,
    pub right_eye_pitch: f32,
}

impl GazeData {
    /// Kotlin `combinedYaw`: `(leftEyeYaw + rightEyeYaw) / 2f` in f32.
    pub fn combined_yaw(&self) -> f32 {
        (self.left_eye_yaw + self.right_eye_yaw) / 2.0
    }

    /// Kotlin `combinedPitch`: `(leftEyePitch + rightEyePitch) / 2f` in f32.
    pub fn combined_pitch(&self) -> f32 {
        (self.left_eye_pitch + self.right_eye_pitch) / 2.0
    }
}

/// Kotlin `FaceLandmark`: image-normalized x/y; optional metadata stays `None` when not supplied.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FaceLandmark {
    pub x: f32,
    pub y: f32,
    pub relative_depth: Option<f32>,
    pub visibility: Option<f32>,
    pub presence: Option<f32>,
}

/// Kotlin `ThermalState`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum ThermalState {
    #[default]
    Nominal,
    Fair,
    Serious,
    Critical,
}

/// Kotlin `DimensionValue<T>`: observed, not applicable, or applicable but unobserved.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum DimensionValue<T> {
    Known(T),
    NotApplicable,
    Unknown,
}

/// Kotlin `FaceTrackingBackend`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FaceTrackingBackend {
    Arkit,
    Mediapipe,
    Onnx,
}

/// Kotlin `InferenceRunningMode`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InferenceRunningMode {
    Image,
    Video,
    LiveStream,
}

/// Kotlin `EstimatorArtifact`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EstimatorArtifact {
    pub family: FaceTrackingBackend,
    pub library_version: DimensionValue<String>,
    pub model_sha256: DimensionValue<String>,
}

/// Kotlin `PlatformIdentity`; `platform` must not be blank.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlatformIdentity {
    pub platform: String,
    pub os_version: DimensionValue<String>,
    pub device_model: DimensionValue<String>,
    pub estimator_configuration_id: DimensionValue<String>,
}

/// Kotlin `TransformKind`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransformKind {
    Enhancer,
    Calibrator,
    Smoother,
    ActiveShapeFilter,
    Interpolator,
}

/// Kotlin `TransformStateDependence`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransformStateDependence {
    PortableConfiguration,
    SessionLearnedState,
}

/// Kotlin `TransformSpec`; both identifiers must not be blank.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransformSpec {
    pub kind: TransformKind,
    pub implementation_id: String,
    pub configuration_fingerprint: String,
    pub state_dependence: TransformStateDependence,
}

/// Kotlin `TrackingContextEpoch` (constructor properties only).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TrackingContextEpoch {
    pub epoch_id: u64,
    /// Kotlin `SessionInstanceId.opaqueValue`; must not be blank.
    pub session_instance_id: String,
    pub estimator: EstimatorArtifact,
    pub platform: PlatformIdentity,
    pub running_mode: DimensionValue<InferenceRunningMode>,
    pub resolved_delegate: DimensionValue<String>,
    pub input_width: DimensionValue<i32>,
    pub input_height: DimensionValue<i32>,
    pub mirrored_before_inference: DimensionValue<bool>,
    pub configured_transforms: Vec<TransformSpec>,
    /// Must not be empty.
    pub active_blend_shapes: ChannelSet,
}

/// Kotlin `FacePipelineKind`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FacePipelineKind {
    Primary,
    Secondary,
}

/// Kotlin `CalibrationPhase`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CalibrationPhase {
    Disabled,
    Warmup,
    Active,
}

/// Kotlin `InferenceMaterialization`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InferenceMaterialization {
    FullInference,
    Interpolated,
}

/// Kotlin `AppliedTransform`; the fingerprint must not be blank.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppliedTransform {
    pub kind: TransformKind,
    pub transform_fingerprint: String,
}

/// Kotlin `FaceObservationProvenance`; `face_index` must not be negative.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FaceObservationProvenance {
    pub context_epoch_id: u64,
    pub face_index: i32,
    pub pipeline_kind: FacePipelineKind,
    pub applied_transforms: Vec<AppliedTransform>,
    pub calibration_phase: CalibrationPhase,
    pub calibration_state_revision: u64,
    pub processing_state_revision: u64,
    pub materialization: InferenceMaterialization,
    pub emitted_blend_shapes: ChannelSet,
}

/// Kotlin `TrackedFace`.
#[derive(Clone, Debug, PartialEq)]
pub struct TrackedFace {
    pub face_index: i32,
    pub blend_shapes: BlendShapeValues,
    pub head_transform: HeadTransform,
    pub gaze_data: Option<GazeData>,
    /// `None`: the estimator has no landmarks; `Some(empty)`: it looked and found none.
    pub landmarks: Option<Vec<FaceLandmark>>,
    pub confidence: f32,
    pub provenance: Option<FaceObservationProvenance>,
}

/// Kotlin `FaceTrackingData`: one frame, primary face at top level plus every face in `faces`.
#[derive(Clone, Debug, PartialEq)]
pub struct FaceTrackingData {
    pub blend_shapes: BlendShapeValues,
    pub head_transform: HeadTransform,
    pub gaze_data: Option<GazeData>,
    /// `None`: the estimator has no landmarks; `Some(empty)`: it looked and found none.
    pub landmarks: Option<Vec<FaceLandmark>>,
    pub source_image_width: i32,
    pub source_image_height: i32,
    /// Frame timestamp in milliseconds on a monotonic clock, the only clock Kotlin carries.
    pub timestamp_ms: i64,
    pub is_tracking: bool,
    pub faces: Vec<TrackedFace>,
    pub thermal_state: ThermalState,
    pub context_epoch: Option<TrackingContextEpoch>,
}

impl FaceTrackingData {
    /// Kotlin `FaceTrackingData.notTracking(timestampMs)`: nothing measured, no landmarks.
    pub fn not_tracking(timestamp_ms: i64) -> Self {
        Self {
            blend_shapes: BlendShapeValues::new(),
            head_transform: HeadTransform::default(),
            gaze_data: None,
            landmarks: None,
            source_image_width: 0,
            source_image_height: 0,
            timestamp_ms,
            is_tracking: false,
            faces: Vec::new(),
            thermal_state: ThermalState::Nominal,
            context_epoch: None,
        }
    }

    /// The Kotlin `init` checks of every nested type, plus finiteness of every float.
    pub fn validate(&self) -> Result<(), SnapshotError> {
        check_shapes(&self.blend_shapes, "blend_shapes")?;
        check_transform(&self.head_transform, "head_transform")?;
        if let Some(gaze) = &self.gaze_data {
            check_gaze(gaze, "gaze_data")?;
        }
        check_landmarks(self.landmarks.as_deref(), "landmarks")?;
        for (index, face) in self.faces.iter().enumerate() {
            face.validate(&format!("faces[{index}]"))?;
        }
        if let Some(epoch) = &self.context_epoch {
            epoch.validate("context_epoch")?;
        }
        Ok(())
    }
}

impl TrackedFace {
    fn validate(&self, path: &str) -> Result<(), SnapshotError> {
        check_shapes(&self.blend_shapes, &format!("{path}.blend_shapes"))?;
        check_transform(&self.head_transform, &format!("{path}.head_transform"))?;
        if let Some(gaze) = &self.gaze_data {
            check_gaze(gaze, &format!("{path}.gaze_data"))?;
        }
        check_landmarks(self.landmarks.as_deref(), &format!("{path}.landmarks"))?;
        check_finite(self.confidence, &format!("{path}.confidence"))?;
        if let Some(provenance) = &self.provenance {
            provenance.validate(&format!("{path}.provenance"))?;
        }
        Ok(())
    }
}

impl FaceObservationProvenance {
    fn validate(&self, path: &str) -> Result<(), SnapshotError> {
        if self.face_index < 0 {
            return Err(SnapshotError::new(format!(
                "{path}.face_index: must not be negative"
            )));
        }
        for (index, transform) in self.applied_transforms.iter().enumerate() {
            check_not_blank(
                &transform.transform_fingerprint,
                &format!("{path}.applied_transforms[{index}].transform_fingerprint"),
            )?;
        }
        Ok(())
    }
}

impl TrackingContextEpoch {
    fn validate(&self, path: &str) -> Result<(), SnapshotError> {
        check_not_blank(
            &self.session_instance_id,
            &format!("{path}.session_instance_id"),
        )?;
        check_not_blank(
            &self.platform.platform,
            &format!("{path}.platform.platform"),
        )?;
        for (index, spec) in self.configured_transforms.iter().enumerate() {
            let spec_path = format!("{path}.configured_transforms[{index}]");
            check_not_blank(
                &spec.implementation_id,
                &format!("{spec_path}.implementation_id"),
            )?;
            check_not_blank(
                &spec.configuration_fingerprint,
                &format!("{spec_path}.configuration_fingerprint"),
            )?;
        }
        if self.active_blend_shapes.is_empty() {
            return Err(SnapshotError::new(format!(
                "{path}.active_blend_shapes: must not be empty"
            )));
        }
        Ok(())
    }
}

/// A snapshot that Kotlin could not construct or JSON could not carry.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SnapshotError(pub String);

impl SnapshotError {
    pub fn new(message: impl Into<String>) -> Self {
        Self(message.into())
    }
}

impl std::fmt::Display for SnapshotError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for SnapshotError {}

/// Kotlin `String.isBlank()` on the JVM: every char is `Char.isWhitespace()`, which is
/// `Character.isWhitespace || Character.isSpaceChar`. That set differs from Rust's
/// `char::is_whitespace` (it includes U+001C..U+001F and excludes U+0085), so it is spelled out.
pub fn is_kotlin_blank(text: &str) -> bool {
    text.chars().all(is_kotlin_whitespace)
}

fn is_kotlin_whitespace(character: char) -> bool {
    matches!(
        character,
        '\t' | '\n'
            | '\u{000B}'
            | '\u{000C}'
            | '\r'
            | '\u{001C}'..='\u{001F}'
            // Unicode Zs (space separators).
            | ' '
            | '\u{00A0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200A}'
            | '\u{202F}'
            | '\u{205F}'
            | '\u{3000}'
            // Zl and Zp.
            | '\u{2028}'
            | '\u{2029}'
    )
}

fn check_not_blank(text: &str, path: &str) -> Result<(), SnapshotError> {
    if is_kotlin_blank(text) {
        Err(SnapshotError::new(format!("{path}: must not be blank")))
    } else {
        Ok(())
    }
}

fn check_finite(value: f32, path: &str) -> Result<(), SnapshotError> {
    if value.is_finite() {
        Ok(())
    } else {
        Err(SnapshotError::new(format!("{path}: must be finite")))
    }
}

fn check_shapes(shapes: &BlendShapeValues, path: &str) -> Result<(), SnapshotError> {
    for (channel, value) in shapes.iter() {
        check_finite(value, &format!("{path}.{}", channel.name()))?;
    }
    Ok(())
}

fn check_transform(transform: &HeadTransform, path: &str) -> Result<(), SnapshotError> {
    for (name, value) in [
        "pitch",
        "yaw",
        "roll",
        "position_x",
        "position_y",
        "position_z",
    ]
    .iter()
    .zip(transform.legacy_pose())
    {
        check_finite(value, &format!("{path}.{name}"))?;
    }
    for (index, value) in transform.transform_matrix.iter().flatten().enumerate() {
        check_finite(*value, &format!("{path}.transform_matrix[{index}]"))?;
    }
    Ok(())
}

fn check_gaze(gaze: &GazeData, path: &str) -> Result<(), SnapshotError> {
    let values = [
        ("left_eye_yaw", gaze.left_eye_yaw),
        ("left_eye_pitch", gaze.left_eye_pitch),
        ("right_eye_yaw", gaze.right_eye_yaw),
        ("right_eye_pitch", gaze.right_eye_pitch),
    ];
    for (name, value) in values {
        check_finite(value, &format!("{path}.{name}"))?;
    }
    Ok(())
}

fn check_landmarks(landmarks: Option<&[FaceLandmark]>, path: &str) -> Result<(), SnapshotError> {
    for (index, landmark) in landmarks.into_iter().flatten().enumerate() {
        let point = format!("{path}[{index}]");
        check_finite(landmark.x, &format!("{point}.x"))?;
        check_finite(landmark.y, &format!("{point}.y"))?;
        let optional = [
            ("relative_depth", landmark.relative_depth),
            ("visibility", landmark.visibility),
            ("presence", landmark.presence),
        ];
        for (name, value) in optional {
            if let Some(value) = value {
                check_finite(value, &format!("{point}.{name}"))?;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn channel(name: &str) -> Channel {
        Channel::from_name(name).expect("known channel")
    }

    #[test]
    fn absent_and_zero_channels_stay_distinct() {
        let mut shapes = BlendShapeValues::new();
        shapes.set(channel("jawOpen"), Some(0.0));
        assert_eq!(shapes.get(channel("jawOpen")), Some(0.0));
        assert_eq!(shapes.get(channel("tongueOut")), None);
        assert_eq!(shapes.len(), 1);
        assert_eq!(shapes.present_mask(), 1 << 17);
        assert_eq!(shapes.to_live_link_array()[17], 0.0);
        assert_eq!(BlendShapeValues::all_at_rest().len(), CHANNEL_COUNT);
    }

    #[test]
    fn channel_sets_iterate_in_live_link_order() {
        let set: ChannelSet = [channel("tongueOut"), channel("eyeBlinkLeft")]
            .into_iter()
            .collect();
        let names: Vec<_> = set.iter().map(Channel::name).collect();
        assert_eq!(names, ["eyeBlinkLeft", "tongueOut"]);
        let mut again = set;
        assert!(!again.insert(channel("tongueOut")));
        assert_eq!(ChannelSet::all().len(), CHANNEL_COUNT);
    }

    #[test]
    fn legacy_pose_keeps_the_six_float_order() {
        let transform = HeadTransform {
            pitch: 1.0,
            yaw: 2.0,
            roll: 3.0,
            position_x: 4.0,
            position_y: 5.0,
            position_z: 6.0,
            transform_matrix: None,
        };
        assert_eq!(transform.legacy_pose(), [1.0, 2.0, 3.0, 4.0, 5.0, 6.0]);
    }

    #[test]
    fn kotlin_blankness_differs_from_rust_whitespace() {
        assert!(is_kotlin_blank(""));
        assert!(is_kotlin_blank(" \t\u{00A0}\u{001C}\u{3000}"));
        assert!(!is_kotlin_blank("\u{0085}"));
        assert!(!is_kotlin_blank("\u{200B}"));
        assert!(!is_kotlin_blank(" a "));
    }

    #[test]
    fn validation_mirrors_the_kotlin_init_checks() {
        let mut data = FaceTrackingData::not_tracking(0);
        assert_eq!(data.validate(), Ok(()));
        data.blend_shapes.set(channel("jawOpen"), Some(f32::NAN));
        assert!(data.validate().is_err());
        data.blend_shapes = BlendShapeValues::new();
        data.faces.push(TrackedFace {
            face_index: 0,
            blend_shapes: BlendShapeValues::new(),
            head_transform: HeadTransform::default(),
            gaze_data: None,
            landmarks: None,
            confidence: 1.0,
            provenance: Some(FaceObservationProvenance {
                context_epoch_id: 0,
                face_index: -1,
                pipeline_kind: FacePipelineKind::Primary,
                applied_transforms: Vec::new(),
                calibration_phase: CalibrationPhase::Disabled,
                calibration_state_revision: 0,
                processing_state_revision: 0,
                materialization: InferenceMaterialization::FullInference,
                emitted_blend_shapes: ChannelSet::new(),
            }),
        });
        let error = data.validate().expect_err("negative provenance face index");
        assert!(error.0.contains("faces[0].provenance.face_index"));
    }

    #[test]
    fn combined_gaze_is_the_f32_mean() {
        let gaze = GazeData {
            left_eye_yaw: 1.0,
            left_eye_pitch: -2.0,
            right_eye_yaw: 2.0,
            right_eye_pitch: 4.0,
        };
        assert_eq!(gaze.combined_yaw(), 1.5);
        assert_eq!(gaze.combined_pitch(), 1.0);
    }
}
