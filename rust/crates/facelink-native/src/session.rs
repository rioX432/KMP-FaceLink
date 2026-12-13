//! The safe Rust session: one observation in, one atomic snapshot out.
//!
//! [`NativeSession`] wraps one `facelink_core::TrackingSession` and owns nothing else: no thread,
//! no clock, no camera and no I/O. `submit` runs the core synchronously on the caller's thread and,
//! when the core accepts the frame or reports no face, replaces the single latest snapshot
//! (latest wins; memory is bounded by one snapshot). A rejected frame is reported to the
//! submitter and leaves the latest snapshot untouched.

use std::collections::BTreeMap;
use std::fmt;

use facelink_core::face_tracking::BlendShapeValues;
use facelink_core::{
    ConfigError, CoreConfig, ObservationFrame, ObservedChannels, ProcessingMode, Rejection,
    SourceContext, Status, TemporalAlgorithm, TemporalConfig, TrackingSession,
};

use crate::layout::*;

/// Head pose length in floats.
pub const HEAD_POSE_LEN: usize = FLN_HEAD_POSE_LEN as usize;
/// Head matrix length in floats.
pub const HEAD_MATRIX_LEN: usize = FLN_HEAD_MATRIX_LEN as usize;

/// What a session runs. Calibration profiles, selection routes and landmark input are not
/// available through this boundary yet (`UNSUPPORTED_FEATURES`); none of them is faked.
#[derive(Clone, Debug, PartialEq)]
pub struct SessionConfig {
    pub configuration_id: String,
    pub mode: ProcessingMode,
    pub temporal: TemporalConfig,
}

impl SessionConfig {
    fn core_config(&self) -> CoreConfig {
        CoreConfig {
            configuration_id: self.configuration_id.clone(),
            image_estimator: None,
            mode: self.mode,
            temporal: self.temporal,
            routes: BTreeMap::new(),
            profile: None,
        }
    }
}

/// Head pose in the legacy cbridge contract; the core passes it through unprocessed.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct HeadPose {
    /// `[pitch, yaw, roll]` in degrees (ZYX Euler, right-handed), then `[x, y, z]` in metres
    /// from the tracker origin.
    pub pose: [f32; HEAD_POSE_LEN],
    /// The platform 4x4 transform in column-major order, when the host has one.
    pub matrix: Option<[f32; HEAD_MATRIX_LEN]>,
}

/// One estimator result, borrowed for the duration of `submit`.
#[derive(Clone, Copy, Debug)]
pub struct Observation<'a> {
    pub observation_sequence: u64,
    /// Capture time, host monotonic clock, milliseconds. The core orders frames by it.
    pub timestamp_ms: i64,
    /// When the estimator produced the result, same clock; `None` when the host does not know.
    pub result_timestamp_ms: Option<i64>,
    pub source: &'a SourceContext,
    pub is_tracking: bool,
    /// Sparse coefficients: an absent channel was not measured; `Some(0.0)` was measured at rest.
    pub blend_shapes: BlendShapeValues,
    pub head: Option<HeadPose>,
}

/// An observation that breaks the boundary contract; the core never sees it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ObservationError {
    /// A head pose was supplied on a frame without a face.
    HeadPoseWithoutFace,
    /// A head pose or matrix value is NaN or infinite.
    NonFiniteHeadPose,
    /// `result_timestamp_ms` is earlier than the capture `timestamp_ms`.
    ResultBeforeCapture,
}

impl fmt::Display for ObservationError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let text = match self {
            ObservationError::HeadPoseWithoutFace => "head pose supplied on a frame without a face",
            ObservationError::NonFiniteHeadPose => "head pose or matrix is not finite",
            ObservationError::ResultBeforeCapture => {
                "result_timestamp_ms is earlier than timestamp_ms"
            }
        };
        f.write_str(text)
    }
}

impl std::error::Error for ObservationError {}

/// What `submit` did with one observation.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SubmitOutcome {
    pub status: Status,
    pub rejection: Option<Rejection>,
    /// Whether the latest snapshot was replaced.
    pub published: bool,
    pub generation: u64,
    pub snapshot_sequence: u64,
}

/// One tracking session. Not shared between threads by itself; the C ABI serializes access.
pub struct NativeSession {
    config: SessionConfig,
    core: TrackingSession,
    generation: u64,
    snapshot_sequence: u64,
    rejected_frames: u64,
    unread_replaced: u64,
    latest: Option<FlnSnapshot>,
    latest_read: bool,
    /// Reused frame, so a steady stream does not reallocate the source strings.
    scratch: ObservationFrame,
}

impl NativeSession {
    pub fn new(config: SessionConfig) -> Result<Self, ConfigError> {
        let core = TrackingSession::new(config.core_config())?;
        Ok(NativeSession {
            config,
            core,
            generation: 1,
            snapshot_sequence: 0,
            rejected_frames: 0,
            unread_replaced: 0,
            latest: None,
            latest_read: false,
            scratch: ObservationFrame {
                observation_sequence: 0,
                context: SourceContext {
                    session_id: String::new(),
                    epoch_id: 0,
                    processing_revision: 0,
                    source_configuration_id: String::new(),
                },
                timestamp_ms: 0,
                is_tracking: false,
                channels: ObservedChannels::new(),
                image: None,
            },
        })
    }

    pub fn config(&self) -> &SessionConfig {
        &self.config
    }

    /// Starts at 1; every reset or reconfigure moves it on, so no snapshot crosses a reset.
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Replaces the core with a fresh one for the same configuration and drops the snapshot.
    ///
    /// Unlike `TrackingSession::reset_dynamics`, this also clears the source binding and the
    /// rebind latch: it is the host's stop/restart.
    pub fn reset(&mut self) {
        let core = TrackingSession::new(self.config.core_config())
            .expect("a configuration that built a session builds it again");
        self.restart(core);
    }

    /// Validates `config`, then restarts on it; on error the session is unchanged.
    pub fn reconfigure(&mut self, config: SessionConfig) -> Result<(), ConfigError> {
        let core = TrackingSession::new(config.core_config())?;
        self.config = config;
        self.restart(core);
        Ok(())
    }

    fn restart(&mut self, core: TrackingSession) {
        self.core = core;
        self.generation += 1;
        self.snapshot_sequence = 0;
        self.rejected_frames = 0;
        self.unread_replaced = 0;
        self.latest = None;
        self.latest_read = false;
    }

    /// Runs the core on `observation` and publishes the outcome unless the core rejected it.
    pub fn submit(
        &mut self,
        observation: &Observation<'_>,
    ) -> Result<SubmitOutcome, ObservationError> {
        check_observation(observation)?;
        self.fill_scratch(observation);
        let outcome = self.core.process(&self.scratch);
        let published = outcome.status != Status::RejectedInput;
        if published {
            if self.latest.is_some() && !self.latest_read {
                self.unread_replaced += 1;
            }
            self.snapshot_sequence += 1;
            let snapshot = self.build_snapshot(observation, &outcome);
            self.latest = Some(snapshot);
            self.latest_read = false;
        } else {
            self.rejected_frames += 1;
        }
        Ok(SubmitOutcome {
            status: outcome.status,
            rejection: outcome.rejection,
            published,
            generation: self.generation,
            snapshot_sequence: self.snapshot_sequence,
        })
    }

    /// The latest snapshot without marking it read.
    pub fn latest(&self) -> Option<&FlnSnapshot> {
        self.latest.as_ref()
    }

    /// Copies the latest snapshot into `out` and marks it read; false when there is none.
    pub fn read_latest(&mut self, out: &mut FlnSnapshot) -> bool {
        match &self.latest {
            Some(snapshot) => {
                *out = *snapshot;
                self.latest_read = true;
                true
            }
            None => false,
        }
    }

    fn fill_scratch(&mut self, observation: &Observation<'_>) {
        let frame = &mut self.scratch;
        frame.observation_sequence = observation.observation_sequence;
        frame.timestamp_ms = observation.timestamp_ms;
        frame.is_tracking = observation.is_tracking;
        let context = &mut frame.context;
        if context.session_id != observation.source.session_id {
            context
                .session_id
                .clone_from(&observation.source.session_id);
        }
        if context.source_configuration_id != observation.source.source_configuration_id {
            context
                .source_configuration_id
                .clone_from(&observation.source.source_configuration_id);
        }
        context.epoch_id = observation.source.epoch_id;
        context.processing_revision = observation.source.processing_revision;
        frame.channels.clear();
        frame.channels.extend(observation.blend_shapes.iter());
    }

    fn build_snapshot(
        &self,
        observation: &Observation<'_>,
        outcome: &facelink_core::FrameOutcome,
    ) -> FlnSnapshot {
        let mut snapshot = FlnSnapshot::empty();
        snapshot.session_generation = self.generation;
        snapshot.snapshot_sequence = self.snapshot_sequence;
        snapshot.observation_sequence = outcome.observation_sequence;
        snapshot.timestamp_ms = outcome.timestamp_ms;
        snapshot.source_epoch_id = outcome.input_context.epoch_id;
        snapshot.source_processing_revision = outcome.input_context.processing_revision;
        snapshot.unread_replaced = self.unread_replaced;
        snapshot.rejected_frames = self.rejected_frames;
        snapshot.timestamp_domain = FLN_CLOCK_HOST_MONOTONIC_MS;
        snapshot.frame_status = status_code(outcome.status);
        snapshot.processing_mode = mode_code(self.config.mode);
        snapshot.temporal_algorithm = temporal_code(self.config.temporal.algorithm);
        snapshot.published_plane = match self.config.mode {
            ProcessingMode::Selected => FLN_PLANE_PROCESSED,
            ProcessingMode::Baseline | ProcessingMode::Shadow => FLN_PLANE_RAW,
        };
        if self.config.temporal.algorithm != TemporalAlgorithm::None {
            snapshot.processed_applied = FLN_APPLIED_TEMPORAL;
        }
        if outcome.receipt.dynamics_reset {
            snapshot.flags |= FLN_SNAP_DYNAMICS_RESET;
        }
        if let Some(result) = observation.result_timestamp_ms {
            snapshot.result_timestamp_ms = result;
            snapshot.flags |= FLN_SNAP_HAS_RESULT_TIMESTAMP;
        }
        let empty = ObservedChannels::new();
        (snapshot.raw, snapshot.raw_present_mask) = dense(&outcome.estimator);
        (snapshot.processed, snapshot.processed_present_mask) =
            dense(outcome.trial.as_ref().unwrap_or(&empty));
        (snapshot.published, snapshot.published_present_mask) =
            dense(outcome.published.as_ref().unwrap_or(&empty));
        if let Some(head) = observation.head.filter(|_| observation.is_tracking) {
            snapshot.head_pose = head.pose;
            snapshot.head_space = FLN_HEAD_SPACE_LEGACY_EULER_DEG_M;
            snapshot.flags |= FLN_SNAP_HAS_HEAD_POSE;
            if let Some(matrix) = head.matrix {
                snapshot.head_matrix = matrix;
                snapshot.matrix_layout = FLN_MATRIX_COLUMN_MAJOR;
                snapshot.flags |= FLN_SNAP_HAS_HEAD_MATRIX;
            }
        }
        snapshot
    }
}

fn check_observation(observation: &Observation<'_>) -> Result<(), ObservationError> {
    if let Some(head) = &observation.head {
        if !observation.is_tracking {
            return Err(ObservationError::HeadPoseWithoutFace);
        }
        let finite = head.pose.iter().all(|value| value.is_finite())
            && head.matrix.iter().flatten().all(|value| value.is_finite());
        if !finite {
            return Err(ObservationError::NonFiniteHeadPose);
        }
    }
    match observation.result_timestamp_ms {
        Some(result) if result < observation.timestamp_ms => {
            Err(ObservationError::ResultBeforeCapture)
        }
        _ => Ok(()),
    }
}

/// Live Link lowering of one plane: the dense array and Kotlin `presentMask` semantics.
fn dense(channels: &ObservedChannels) -> ([f32; facelink_core::CHANNEL_COUNT], u64) {
    let mut values = BlendShapeValues::new();
    for (channel, value) in channels {
        values.set(*channel, Some(*value));
    }
    (values.to_live_link_array(), values.present_mask())
}

pub fn status_code(status: Status) -> u32 {
    match status {
        Status::Accepted => FLN_FRAME_ACCEPTED,
        Status::NoFace => FLN_FRAME_NO_FACE,
        Status::RejectedInput => FLN_FRAME_REJECTED,
    }
}

pub fn rejection_code(rejection: Option<Rejection>) -> u32 {
    match rejection {
        None => FLN_REJECTION_NONE,
        Some(Rejection::InvalidTimestamp) => FLN_REJECTION_INVALID_TIMESTAMP,
        Some(Rejection::MalformedNoFace) => FLN_REJECTION_MALFORMED_NO_FACE,
        Some(Rejection::NonFiniteInput) => FLN_REJECTION_NON_FINITE_INPUT,
        Some(Rejection::OutOfRangeInput) => FLN_REJECTION_OUT_OF_RANGE_INPUT,
        Some(Rejection::SourceSessionChanged) => FLN_REJECTION_SOURCE_SESSION_CHANGED,
        Some(Rejection::StaleContext) => FLN_REJECTION_STALE_CONTEXT,
        Some(Rejection::ContextMismatch) => FLN_REJECTION_CONTEXT_MISMATCH,
        Some(Rejection::DuplicateInput) => FLN_REJECTION_DUPLICATE_INPUT,
        Some(Rejection::OutOfOrderInput) => FLN_REJECTION_OUT_OF_ORDER_INPUT,
        Some(Rejection::ProfileContextMismatch) => FLN_REJECTION_PROFILE_CONTEXT_MISMATCH,
        Some(Rejection::InvalidGeometry) => FLN_REJECTION_INVALID_GEOMETRY,
    }
}

pub fn mode_code(mode: ProcessingMode) -> u32 {
    match mode {
        ProcessingMode::Baseline => FLN_MODE_BASELINE,
        ProcessingMode::Shadow => FLN_MODE_SHADOW,
        ProcessingMode::Selected => FLN_MODE_SELECTED,
    }
}

pub fn mode_from_code(code: u32) -> Option<ProcessingMode> {
    match code {
        FLN_MODE_BASELINE => Some(ProcessingMode::Baseline),
        FLN_MODE_SHADOW => Some(ProcessingMode::Shadow),
        FLN_MODE_SELECTED => Some(ProcessingMode::Selected),
        _ => None,
    }
}

pub fn temporal_code(algorithm: TemporalAlgorithm) -> u32 {
    match algorithm {
        TemporalAlgorithm::None => FLN_TEMPORAL_NONE,
        TemporalAlgorithm::LegacyOneEuro => FLN_TEMPORAL_LEGACY_ONE_EURO,
        TemporalAlgorithm::LegacyCategoryAware => FLN_TEMPORAL_LEGACY_CATEGORY_AWARE,
        TemporalAlgorithm::TimestampCategoryV1 => FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
    }
}

pub fn temporal_from_code(code: u32) -> Option<TemporalAlgorithm> {
    match code {
        FLN_TEMPORAL_NONE => Some(TemporalAlgorithm::None),
        FLN_TEMPORAL_LEGACY_ONE_EURO => Some(TemporalAlgorithm::LegacyOneEuro),
        FLN_TEMPORAL_LEGACY_CATEGORY_AWARE => Some(TemporalAlgorithm::LegacyCategoryAware),
        FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1 => Some(TemporalAlgorithm::TimestampCategoryV1),
        _ => None,
    }
}
