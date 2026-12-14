//! `#[repr(C)]` types and constants of the C ABI, mirrored by `include/facelink_native.h`.
//!
//! The header is hand-written; `tests/header_sync.rs` parses it and fails when a constant,
//! function, struct field, field offset or struct size differs from this module.

use facelink_core::face_tracking::BlendShapeValues;
use facelink_core::{Channel, CHANNEL_COUNT};

/// Version of the C ABI. A caller compiled against another version is refused at create time.
pub const FLN_ABI_VERSION: u32 = 1;
/// `FlnObservation.schema_version` accepted by this ABI version.
pub const FLN_OBSERVATION_SCHEMA_V1: u32 = 1;
/// `FlnSnapshot.schema_version` written by this ABI version.
pub const FLN_SNAPSHOT_SCHEMA_V1: u32 = 1;

/// Number of blend shape channels, in ARKit Live Link wire order.
pub const FLN_CHANNEL_COUNT: u32 = CHANNEL_COUNT as u32;
/// Floats in the legacy head pose `[pitch, yaw, roll, x, y, z]`.
pub const FLN_HEAD_POSE_LEN: u32 = 6;
/// Floats in the 4x4 head matrix.
pub const FLN_HEAD_MATRIX_LEN: u32 = 16;
/// Most sessions that may be alive at once in one process.
pub const FLN_MAX_SESSIONS: u32 = 64;
/// Longest UTF-8 identifier accepted in a config or observation, in bytes.
pub const FLN_MAX_ID_BYTES: u32 = 1024;

// Call status, returned by every function that can fail.
pub const FLN_STATUS_OK: i32 = 0;
pub const FLN_STATUS_NULL_ARGUMENT: i32 = 1;
pub const FLN_STATUS_ABI_VERSION_MISMATCH: i32 = 2;
pub const FLN_STATUS_STRUCT_SIZE_MISMATCH: i32 = 3;
pub const FLN_STATUS_BUFFER_LENGTH: i32 = 4;
pub const FLN_STATUS_INVALID_UTF8: i32 = 5;
pub const FLN_STATUS_INVALID_CONFIG: i32 = 6;
pub const FLN_STATUS_INVALID_OBSERVATION: i32 = 7;
pub const FLN_STATUS_UNKNOWN_SCHEMA: i32 = 8;
pub const FLN_STATUS_NO_SNAPSHOT: i32 = 9;
pub const FLN_STATUS_STALE_HANDLE: i32 = 10;
pub const FLN_STATUS_CAPACITY: i32 = 11;
pub const FLN_STATUS_PANIC: i32 = 12;
pub const FLN_STATUS_POISONED: i32 = 13;
pub const FLN_STATUS_BUFFER_TOO_SMALL: i32 = 14;
pub const FLN_STATUS_OUT_OF_RANGE: i32 = 15;

// Processing mode (core `ProcessingMode`). Zero is never valid.
pub const FLN_MODE_BASELINE: u32 = 1;
pub const FLN_MODE_SHADOW: u32 = 2;
pub const FLN_MODE_SELECTED: u32 = 3;

// Temporal algorithm (core `TemporalAlgorithm`). Zero is never valid.
pub const FLN_TEMPORAL_NONE: u32 = 1;
pub const FLN_TEMPORAL_LEGACY_ONE_EURO: u32 = 2;
pub const FLN_TEMPORAL_LEGACY_CATEGORY_AWARE: u32 = 3;
pub const FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1: u32 = 4;

// Index of each region in `FlnSessionConfig.categories`.
pub const FLN_CATEGORY_MOUTH: u32 = 0;
pub const FLN_CATEGORY_EYE: u32 = 1;
pub const FLN_CATEGORY_BROW: u32 = 2;
pub const FLN_CATEGORY_CHEEK: u32 = 3;
pub const FLN_CATEGORY_JAW: u32 = 4;
pub const FLN_CATEGORY_OTHER: u32 = 5;
pub const FLN_CATEGORY_COUNT: u32 = 6;

// Timestamp domain of `timestamp_ms` and `result_timestamp_ms`.
pub const FLN_CLOCK_HOST_MONOTONIC_MS: u32 = 1;

// Head pose space: legacy cbridge contract (ZYX Euler degrees, metres, right-handed, tracker origin).
pub const FLN_HEAD_SPACE_LEGACY_EULER_DEG_M: u32 = 1;
// Head matrix element order.
pub const FLN_MATRIX_COLUMN_MAJOR: u32 = 1;

// `FlnObservation.flags`.
pub const FLN_OBS_HAS_HEAD_POSE: u32 = 1;
pub const FLN_OBS_HAS_HEAD_MATRIX: u32 = 2;
pub const FLN_OBS_HAS_RESULT_TIMESTAMP: u32 = 4;
pub const FLN_OBS_KNOWN_FLAGS: u32 =
    FLN_OBS_HAS_HEAD_POSE | FLN_OBS_HAS_HEAD_MATRIX | FLN_OBS_HAS_RESULT_TIMESTAMP;

// Frame status (core `Status`).
pub const FLN_FRAME_ACCEPTED: u32 = 1;
pub const FLN_FRAME_NO_FACE: u32 = 2;
pub const FLN_FRAME_REJECTED: u32 = 3;

// Rejection reason (core `Rejection`); zero means none.
pub const FLN_REJECTION_NONE: u32 = 0;
pub const FLN_REJECTION_INVALID_TIMESTAMP: u32 = 1;
pub const FLN_REJECTION_MALFORMED_NO_FACE: u32 = 2;
pub const FLN_REJECTION_NON_FINITE_INPUT: u32 = 3;
pub const FLN_REJECTION_OUT_OF_RANGE_INPUT: u32 = 4;
pub const FLN_REJECTION_SOURCE_SESSION_CHANGED: u32 = 5;
pub const FLN_REJECTION_STALE_CONTEXT: u32 = 6;
pub const FLN_REJECTION_CONTEXT_MISMATCH: u32 = 7;
pub const FLN_REJECTION_DUPLICATE_INPUT: u32 = 8;
pub const FLN_REJECTION_OUT_OF_ORDER_INPUT: u32 = 9;
pub const FLN_REJECTION_PROFILE_CONTEXT_MISMATCH: u32 = 10;
pub const FLN_REJECTION_INVALID_GEOMETRY: u32 = 11;

// `FlnSnapshot.flags`.
pub const FLN_SNAP_HAS_RESULT_TIMESTAMP: u32 = 1;
pub const FLN_SNAP_HAS_HEAD_POSE: u32 = 2;
pub const FLN_SNAP_HAS_HEAD_MATRIX: u32 = 4;
pub const FLN_SNAP_DYNAMICS_RESET: u32 = 8;

// Which plane `published` copies.
pub const FLN_PLANE_RAW: u32 = 1;
pub const FLN_PLANE_PROCESSED: u32 = 2;

// `FlnSnapshot.processed_applied`: processing already applied to the `processed` plane.
pub const FLN_APPLIED_TEMPORAL: u32 = 1;

// Feature bits of `FlnCapabilities`.
pub const FLN_FEATURE_COEFFICIENTS: u64 = 1;
pub const FLN_FEATURE_HEAD_POSE: u64 = 1 << 1;
pub const FLN_FEATURE_HEAD_MATRIX: u64 = 1 << 2;
pub const FLN_FEATURE_RESULT_TIMESTAMP: u64 = 1 << 3;
pub const FLN_FEATURE_TEMPORAL_LEGACY_ONE_EURO: u64 = 1 << 4;
pub const FLN_FEATURE_TEMPORAL_LEGACY_CATEGORY_AWARE: u64 = 1 << 5;
pub const FLN_FEATURE_TEMPORAL_TIMESTAMP_CATEGORY_V1: u64 = 1 << 6;
pub const FLN_FEATURE_LANDMARKS: u64 = 1 << 16;
pub const FLN_FEATURE_CALIBRATION_PROFILE: u64 = 1 << 17;
pub const FLN_FEATURE_SELECTION_ROUTES: u64 = 1 << 18;
pub const FLN_FEATURE_GAZE: u64 = 1 << 19;
pub const FLN_FEATURE_MULTI_FACE: u64 = 1 << 20;
pub const FLN_FEATURE_PER_CHANNEL_CONFIDENCE: u64 = 1 << 21;
pub const FLN_FEATURE_HEAD_POSE_PROCESSING: u64 = 1 << 22;

/// Features this build implements.
pub const SUPPORTED_FEATURES: u64 = FLN_FEATURE_COEFFICIENTS
    | FLN_FEATURE_HEAD_POSE
    | FLN_FEATURE_HEAD_MATRIX
    | FLN_FEATURE_RESULT_TIMESTAMP
    | FLN_FEATURE_TEMPORAL_LEGACY_ONE_EURO
    | FLN_FEATURE_TEMPORAL_LEGACY_CATEGORY_AWARE
    | FLN_FEATURE_TEMPORAL_TIMESTAMP_CATEGORY_V1;

/// Features the ABI names but this build does not implement; nothing fakes them.
pub const UNSUPPORTED_FEATURES: u64 = FLN_FEATURE_LANDMARKS
    | FLN_FEATURE_CALIBRATION_PROFILE
    | FLN_FEATURE_SELECTION_ROUTES
    | FLN_FEATURE_GAZE
    | FLN_FEATURE_MULTI_FACE
    | FLN_FEATURE_PER_CHANNEL_CONFIDENCE
    | FLN_FEATURE_HEAD_POSE_PROCESSING;

/// A borrowed UTF-8 byte span, not NUL-terminated.
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct FlnUtf8 {
    pub ptr: *const u8,
    pub len: usize,
}

/// One-Euro parameters, as core `OneEuroParams`.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct FlnOneEuroParams {
    pub min_cutoff_hz: f32,
    pub beta: f32,
    pub d_cutoff_hz: f32,
    pub prediction_ms: f32,
}

/// Session configuration. Calibration profiles and selection routes are not part of ABI v1.
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct FlnSessionConfig {
    pub struct_size: u32,
    pub abi_version: u32,
    pub configuration_id: FlnUtf8,
    pub mode: u32,
    pub temporal_algorithm: u32,
    pub one_euro: FlnOneEuroParams,
    pub categories: [FlnOneEuroParams; FLN_CATEGORY_COUNT as usize],
    pub reset_gap_ms: i64,
}

/// One estimator result for one frame, as the native host hands it over.
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct FlnObservation {
    pub struct_size: u32,
    pub schema_version: u32,
    pub observation_sequence: u64,
    pub timestamp_ms: i64,
    pub result_timestamp_ms: i64,
    pub timestamp_domain: u32,
    pub flags: u32,
    pub source_session_id: FlnUtf8,
    pub source_configuration_id: FlnUtf8,
    pub epoch_id: u64,
    pub processing_revision: u64,
    pub is_tracking: u32,
    pub head_space: u32,
    pub present_mask: u64,
    pub blend_shapes: *const f32,
    pub blend_shapes_len: usize,
    pub head_pose: [f32; FLN_HEAD_POSE_LEN as usize],
    pub head_matrix: [f32; FLN_HEAD_MATRIX_LEN as usize],
    pub matrix_layout: u32,
    pub reserved0: u32,
}

/// What the core decided about one submitted observation.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FlnSubmitResult {
    pub struct_size: u32,
    pub frame_status: u32,
    pub rejection: u32,
    pub published: u32,
    pub session_generation: u64,
    pub snapshot_sequence: u64,
}

/// The latest complete output of a session; copied out whole, never torn.
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FlnSnapshot {
    pub struct_size: u32,
    pub schema_version: u32,
    pub session_generation: u64,
    pub snapshot_sequence: u64,
    pub observation_sequence: u64,
    pub timestamp_ms: i64,
    pub result_timestamp_ms: i64,
    pub source_epoch_id: u64,
    pub source_processing_revision: u64,
    pub unread_replaced: u64,
    pub rejected_frames: u64,
    pub timestamp_domain: u32,
    pub frame_status: u32,
    pub flags: u32,
    pub processing_mode: u32,
    pub temporal_algorithm: u32,
    pub published_plane: u32,
    pub processed_applied: u32,
    pub head_space: u32,
    pub matrix_layout: u32,
    pub reserved0: u32,
    pub raw_present_mask: u64,
    pub processed_present_mask: u64,
    pub published_present_mask: u64,
    pub raw: [f32; CHANNEL_COUNT],
    pub processed: [f32; CHANNEL_COUNT],
    pub published: [f32; CHANNEL_COUNT],
    pub head_pose: [f32; FLN_HEAD_POSE_LEN as usize],
    pub head_matrix: [f32; FLN_HEAD_MATRIX_LEN as usize],
}

impl FlnSnapshot {
    /// An all-zero snapshot with the size and schema filled in; holds no observation.
    pub fn empty() -> Self {
        FlnSnapshot {
            struct_size: size_u32::<FlnSnapshot>(),
            schema_version: FLN_SNAPSHOT_SCHEMA_V1,
            session_generation: 0,
            snapshot_sequence: 0,
            observation_sequence: 0,
            timestamp_ms: 0,
            result_timestamp_ms: 0,
            source_epoch_id: 0,
            source_processing_revision: 0,
            unread_replaced: 0,
            rejected_frames: 0,
            timestamp_domain: 0,
            frame_status: 0,
            flags: 0,
            processing_mode: 0,
            temporal_algorithm: 0,
            published_plane: 0,
            processed_applied: 0,
            head_space: 0,
            matrix_layout: 0,
            reserved0: 0,
            raw_present_mask: 0,
            processed_present_mask: 0,
            published_present_mask: 0,
            raw: [0.0; CHANNEL_COUNT],
            processed: [0.0; CHANNEL_COUNT],
            published: [0.0; CHANNEL_COUNT],
            head_pose: [0.0; FLN_HEAD_POSE_LEN as usize],
            head_matrix: [0.0; FLN_HEAD_MATRIX_LEN as usize],
        }
    }

    /// The raw estimator plane as a sparse map: absent stays absent, a measured 0 stays 0.
    pub fn raw_values(&self) -> BlendShapeValues {
        sparse(&self.raw, self.raw_present_mask)
    }

    /// The processed plane (core `trial`), with the processing named by `processed_applied`.
    pub fn processed_values(&self) -> BlendShapeValues {
        sparse(&self.processed, self.processed_present_mask)
    }

    /// The published plane, a copy of the plane named by `published_plane`.
    pub fn published_values(&self) -> BlendShapeValues {
        sparse(&self.published, self.published_present_mask)
    }
}

/// Capabilities of this build.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FlnCapabilities {
    pub struct_size: u32,
    pub abi_version: u32,
    pub observation_schema: u32,
    pub snapshot_schema: u32,
    pub channel_count: u32,
    pub head_pose_len: u32,
    pub head_matrix_len: u32,
    pub max_sessions: u32,
    pub supported_features: u64,
    pub unsupported_features: u64,
}

fn sparse(dense: &[f32; CHANNEL_COUNT], mask: u64) -> BlendShapeValues {
    let mut values = BlendShapeValues::new();
    for channel in Channel::all() {
        if mask & (1 << channel.index()) != 0 {
            values.set(channel, Some(dense[channel.index()]));
        }
    }
    values
}

/// `size_of::<T>()` as the `u32` the structs carry; every ABI struct is far below `u32::MAX`.
pub fn size_u32<T>() -> u32 {
    u32::try_from(std::mem::size_of::<T>()).expect("ABI struct size fits in u32")
}
