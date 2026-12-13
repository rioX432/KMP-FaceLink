/*
 * Copyright (c) KMP-FaceLink contributors. Licensed under Apache-2.0.
 *
 * facelink_native.h - versioned C ABI of the FaceLink native session (Rust crate facelink-native).
 *
 * Hand-written. rust/crates/facelink-native/tests/header_sync.rs parses this file and fails when
 * a constant, function, struct field, field offset or struct size differs from the Rust side.
 *
 * Scope
 *   The host owns the camera, permissions, lifecycle and the inference runtime. It submits one
 *   observation per estimator result: sparse blend shape coefficients in ARKit Live Link order,
 *   its source identity and capture clock, and optionally the head pose. The session runs the
 *   FaceLink core (ordering, source latch, temporal filtering) and keeps the latest complete
 *   snapshot. Nothing here renders, and no per-channel call or JSON is involved per frame.
 *   Unsupported in ABI v1, reported by fln_get_capabilities and never faked: landmarks,
 *   calibration profiles, selection routes, gaze, multiple faces, per-channel confidence and any
 *   processing of the head pose.
 *
 * Channels and sides
 *   Index i of every 52-float plane is Live Link channel i (fln_channel_name), mapped by ARKit
 *   name. "Left"/"Right" are the subject's anatomical sides as the estimator reports them; nothing
 *   here mirrors. Bit i of a present mask is set when channel i was measured: a clear bit means
 *   absent (the float is 0 and must not be read as a measurement); a set bit with 0.0f is a
 *   measured rest value.
 *
 * Head pose (FLN_HEAD_SPACE_LEGACY_EULER_DEG_M, the kmp-facelink-cbridge six-float contract)
 *   head_pose = [pitch, yaw, roll, x, y, z]: ZYX Euler angles in DEGREES, translation in METRES,
 *   right-handed (+X right, +Y up, -Z forward), tracker origin. head_matrix is the platform 4x4
 *   transform, FLN_MATRIX_COLUMN_MAJOR (element [col * 4 + row]). Both pass through unchanged.
 *
 * Clocks
 *   timestamp_ms is the capture time on the host's monotonic clock in milliseconds
 *   (FLN_CLOCK_HOST_MONOTONIC_MS); the core orders frames by it and refuses duplicates and
 *   regressions. result_timestamp_ms (optional) is when the estimator produced the result, same
 *   clock; result - capture is the source age at result time. The library reads no clock.
 *
 * Planes
 *   raw = the estimator values as submitted; processed = core "trial" (temporal filter applied
 *   when processed_applied has FLN_APPLIED_TEMPORAL); published = a copy of the plane named by
 *   published_plane (RAW for BASELINE and SHADOW, PROCESSED for SELECTED). A renderer that reads
 *   published must not filter it again when published_plane is FLN_PLANE_PROCESSED.
 *
 * Threading
 *   Every function may be called from any thread. Calls on one session are serialized by its
 *   mutex; submit runs the core synchronously on the calling thread. There is one snapshot slot
 *   per session: a newer publish replaces it (latest wins) and unread_replaced counts snapshots
 *   that were replaced before anyone read them. A core rejection does not replace the snapshot.
 *
 * Lifetime
 *   Handles are opaque; 0 is never valid. After fln_session_release a handle is stale forever
 *   (FLN_STATUS_STALE_HANDLE), never reused. Reset and configure start a new session_generation
 *   and drop the snapshot, so no snapshot from before a reset is ever returned. Spans passed in
 *   are borrowed for the duration of the call only.
 *
 * Failures
 *   Every function except fln_abi_version returns an FLN_STATUS_* code; on any status other than
 *   FLN_STATUS_OK no output is written (except *out_handle = 0 and *out_len) and the session is
 *   unchanged. fln_last_error copies the message of the last failed call on the calling thread.
 *   Only NULL pointers are detected: a dangling or too-short buffer is undefined behaviour.
 *   Panics are caught (FLN_STATUS_PANIC); a session that panicked mid-call is FLN_STATUS_POISONED
 *   until released.
 *
 * Structs
 *   The caller sets struct_size = sizeof(T) in every struct it passes, input or output. A
 *   mismatch is refused (FLN_STATUS_STRUCT_SIZE_MISMATCH), as is a config whose abi_version is
 *   not FLN_ABI_VERSION (FLN_STATUS_ABI_VERSION_MISMATCH).
 */

#ifndef FACELINK_NATIVE_H
#define FACELINK_NATIVE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define FLN_ABI_VERSION 1
#define FLN_OBSERVATION_SCHEMA_V1 1
#define FLN_SNAPSHOT_SCHEMA_V1 1

#define FLN_CHANNEL_COUNT 52
#define FLN_HEAD_POSE_LEN 6
#define FLN_HEAD_MATRIX_LEN 16
#define FLN_MAX_SESSIONS 64
#define FLN_MAX_ID_BYTES 1024

/* Call status. */
#define FLN_STATUS_OK 0
#define FLN_STATUS_NULL_ARGUMENT 1
#define FLN_STATUS_ABI_VERSION_MISMATCH 2
#define FLN_STATUS_STRUCT_SIZE_MISMATCH 3
#define FLN_STATUS_BUFFER_LENGTH 4
#define FLN_STATUS_INVALID_UTF8 5
#define FLN_STATUS_INVALID_CONFIG 6
#define FLN_STATUS_INVALID_OBSERVATION 7
#define FLN_STATUS_UNKNOWN_SCHEMA 8
#define FLN_STATUS_NO_SNAPSHOT 9
#define FLN_STATUS_STALE_HANDLE 10
#define FLN_STATUS_CAPACITY 11
#define FLN_STATUS_PANIC 12
#define FLN_STATUS_POISONED 13
#define FLN_STATUS_BUFFER_TOO_SMALL 14
#define FLN_STATUS_OUT_OF_RANGE 15

/* Processing mode. Zero is never valid. */
#define FLN_MODE_BASELINE 1
#define FLN_MODE_SHADOW 2
#define FLN_MODE_SELECTED 3

/* Temporal algorithm. Zero is never valid. */
#define FLN_TEMPORAL_NONE 1
#define FLN_TEMPORAL_LEGACY_ONE_EURO 2
#define FLN_TEMPORAL_LEGACY_CATEGORY_AWARE 3
#define FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1 4

/* Index of each region in FlnSessionConfig.categories. */
#define FLN_CATEGORY_MOUTH 0
#define FLN_CATEGORY_EYE 1
#define FLN_CATEGORY_BROW 2
#define FLN_CATEGORY_CHEEK 3
#define FLN_CATEGORY_JAW 4
#define FLN_CATEGORY_OTHER 5
#define FLN_CATEGORY_COUNT 6

#define FLN_CLOCK_HOST_MONOTONIC_MS 1
#define FLN_HEAD_SPACE_LEGACY_EULER_DEG_M 1
#define FLN_MATRIX_COLUMN_MAJOR 1

/* FlnObservation.flags. Unknown bits are refused. */
#define FLN_OBS_HAS_HEAD_POSE 1
#define FLN_OBS_HAS_HEAD_MATRIX 2
#define FLN_OBS_HAS_RESULT_TIMESTAMP 4
#define FLN_OBS_KNOWN_FLAGS 7

/* Frame status decided by the core. */
#define FLN_FRAME_ACCEPTED 1
#define FLN_FRAME_NO_FACE 2
#define FLN_FRAME_REJECTED 3

/* Rejection reason decided by the core. */
#define FLN_REJECTION_NONE 0
#define FLN_REJECTION_INVALID_TIMESTAMP 1
#define FLN_REJECTION_MALFORMED_NO_FACE 2
#define FLN_REJECTION_NON_FINITE_INPUT 3
#define FLN_REJECTION_OUT_OF_RANGE_INPUT 4
#define FLN_REJECTION_SOURCE_SESSION_CHANGED 5
#define FLN_REJECTION_STALE_CONTEXT 6
#define FLN_REJECTION_CONTEXT_MISMATCH 7
#define FLN_REJECTION_DUPLICATE_INPUT 8
#define FLN_REJECTION_OUT_OF_ORDER_INPUT 9
#define FLN_REJECTION_PROFILE_CONTEXT_MISMATCH 10
#define FLN_REJECTION_INVALID_GEOMETRY 11

/* FlnSnapshot.flags. */
#define FLN_SNAP_HAS_RESULT_TIMESTAMP 1
#define FLN_SNAP_HAS_HEAD_POSE 2
#define FLN_SNAP_HAS_HEAD_MATRIX 4
#define FLN_SNAP_DYNAMICS_RESET 8

/* FlnSnapshot.published_plane. */
#define FLN_PLANE_RAW 1
#define FLN_PLANE_PROCESSED 2

/* FlnSnapshot.processed_applied. */
#define FLN_APPLIED_TEMPORAL 1

/* Feature bits of FlnCapabilities. */
#define FLN_FEATURE_COEFFICIENTS 0x1ull
#define FLN_FEATURE_HEAD_POSE 0x2ull
#define FLN_FEATURE_HEAD_MATRIX 0x4ull
#define FLN_FEATURE_RESULT_TIMESTAMP 0x8ull
#define FLN_FEATURE_TEMPORAL_LEGACY_ONE_EURO 0x10ull
#define FLN_FEATURE_TEMPORAL_LEGACY_CATEGORY_AWARE 0x20ull
#define FLN_FEATURE_TEMPORAL_TIMESTAMP_CATEGORY_V1 0x40ull
#define FLN_FEATURE_LANDMARKS 0x10000ull
#define FLN_FEATURE_CALIBRATION_PROFILE 0x20000ull
#define FLN_FEATURE_SELECTION_ROUTES 0x40000ull
#define FLN_FEATURE_GAZE 0x80000ull
#define FLN_FEATURE_MULTI_FACE 0x100000ull
#define FLN_FEATURE_PER_CHANNEL_CONFIDENCE 0x200000ull
#define FLN_FEATURE_HEAD_POSE_PROCESSING 0x400000ull

/* A borrowed UTF-8 span, not NUL-terminated; {NULL, 0} is the empty string. */
typedef struct FlnUtf8 {
    const uint8_t* ptr;
    uintptr_t len;
} FlnUtf8;

typedef struct FlnOneEuroParams {
    float min_cutoff_hz;
    float beta;
    float d_cutoff_hz;
    float prediction_ms;
} FlnOneEuroParams;

typedef struct FlnSessionConfig {
    uint32_t struct_size;            /* sizeof(FlnSessionConfig) */
    uint32_t abi_version;            /* FLN_ABI_VERSION */
    FlnUtf8 configuration_id;        /* not blank */
    uint32_t mode;                   /* FLN_MODE_* */
    uint32_t temporal_algorithm;     /* FLN_TEMPORAL_* */
    FlnOneEuroParams one_euro;       /* LEGACY_ONE_EURO */
    FlnOneEuroParams categories[6];  /* LEGACY_CATEGORY_AWARE, TIMESTAMP_CATEGORY_V1; FLN_CATEGORY_* */
    int64_t reset_gap_ms;            /* TIMESTAMP_CATEGORY_V1; > 0 unless temporal is NONE */
} FlnSessionConfig;

typedef struct FlnObservation {
    uint32_t struct_size;              /* sizeof(FlnObservation) */
    uint32_t schema_version;           /* FLN_OBSERVATION_SCHEMA_V1 */
    uint64_t observation_sequence;     /* host counter, echoed in the snapshot */
    int64_t timestamp_ms;              /* capture time, timestamp_domain clock */
    int64_t result_timestamp_ms;       /* with FLN_OBS_HAS_RESULT_TIMESTAMP, else 0; >= timestamp_ms */
    uint32_t timestamp_domain;         /* FLN_CLOCK_HOST_MONOTONIC_MS */
    uint32_t flags;                    /* FLN_OBS_* */
    FlnUtf8 source_session_id;         /* tracker session identity */
    FlnUtf8 source_configuration_id;   /* tracker configuration fingerprint */
    uint64_t epoch_id;                 /* tracker context epoch */
    uint64_t processing_revision;      /* tracker processing revision within the epoch */
    uint32_t is_tracking;              /* 1 = a face was found, 0 = no face */
    uint32_t head_space;               /* FLN_HEAD_SPACE_LEGACY_EULER_DEG_M with a head pose, else 0 */
    uint64_t present_mask;             /* bit i: channel i measured; bits >= 52 refused */
    const float* blend_shapes;         /* 52 floats, Live Link order; {NULL, 0} only with mask 0 */
    uintptr_t blend_shapes_len;        /* must be FLN_CHANNEL_COUNT */
    float head_pose[6];                /* with FLN_OBS_HAS_HEAD_POSE; only on a tracked frame */
    float head_matrix[16];             /* with FLN_OBS_HAS_HEAD_MATRIX; column-major */
    uint32_t matrix_layout;            /* FLN_MATRIX_COLUMN_MAJOR with a matrix, else 0 */
    uint32_t reserved0;                /* 0 */
} FlnObservation;

typedef struct FlnSubmitResult {
    uint32_t struct_size;          /* set by the caller to sizeof(FlnSubmitResult) */
    uint32_t frame_status;         /* FLN_FRAME_* */
    uint32_t rejection;            /* FLN_REJECTION_* */
    uint32_t published;            /* 1 when the latest snapshot was replaced */
    uint64_t session_generation;
    uint64_t snapshot_sequence;    /* snapshots published in this generation */
} FlnSubmitResult;

typedef struct FlnSnapshot {
    uint32_t struct_size;              /* set by the caller to sizeof(FlnSnapshot) */
    uint32_t schema_version;           /* FLN_SNAPSHOT_SCHEMA_V1 */
    uint64_t session_generation;       /* starts at 1, +1 per reset or configure */
    uint64_t snapshot_sequence;        /* 1-based within the generation */
    uint64_t observation_sequence;
    int64_t timestamp_ms;
    int64_t result_timestamp_ms;       /* with FLN_SNAP_HAS_RESULT_TIMESTAMP, else 0 */
    uint64_t source_epoch_id;
    uint64_t source_processing_revision;
    uint64_t unread_replaced;          /* snapshots replaced unread in this generation */
    uint64_t rejected_frames;          /* core rejections in this generation */
    uint32_t timestamp_domain;         /* FLN_CLOCK_HOST_MONOTONIC_MS */
    uint32_t frame_status;             /* FLN_FRAME_ACCEPTED or FLN_FRAME_NO_FACE */
    uint32_t flags;                    /* FLN_SNAP_* */
    uint32_t processing_mode;          /* FLN_MODE_* */
    uint32_t temporal_algorithm;       /* FLN_TEMPORAL_* */
    uint32_t published_plane;          /* FLN_PLANE_* */
    uint32_t processed_applied;        /* FLN_APPLIED_* */
    uint32_t head_space;               /* with FLN_SNAP_HAS_HEAD_POSE, else 0 */
    uint32_t matrix_layout;            /* with FLN_SNAP_HAS_HEAD_MATRIX, else 0 */
    uint32_t reserved0;
    uint64_t raw_present_mask;
    uint64_t processed_present_mask;
    uint64_t published_present_mask;
    float raw[52];
    float processed[52];
    float published[52];
    float head_pose[6];
    float head_matrix[16];
} FlnSnapshot;

typedef struct FlnCapabilities {
    uint32_t struct_size;          /* set by the caller to sizeof(FlnCapabilities) */
    uint32_t abi_version;
    uint32_t observation_schema;
    uint32_t snapshot_schema;
    uint32_t channel_count;
    uint32_t head_pose_len;
    uint32_t head_matrix_len;
    uint32_t max_sessions;
    uint64_t supported_features;   /* FLN_FEATURE_* implemented by this build */
    uint64_t unsupported_features; /* FLN_FEATURE_* named by the ABI but not implemented */
} FlnCapabilities;

uint32_t fln_abi_version(void);
int32_t fln_get_capabilities(FlnCapabilities* out);
int32_t fln_channel_name(uint32_t index, char* buffer, uintptr_t capacity, uintptr_t* out_len);
int32_t fln_session_create(const FlnSessionConfig* config, uint64_t* out_handle);
int32_t fln_session_configure(uint64_t handle, const FlnSessionConfig* config);
int32_t fln_session_submit(uint64_t handle, const FlnObservation* observation, FlnSubmitResult* out);
int32_t fln_session_read_latest(uint64_t handle, FlnSnapshot* out);
int32_t fln_session_reset(uint64_t handle);
int32_t fln_session_release(uint64_t handle);
int32_t fln_last_error(char* buffer, uintptr_t capacity, uintptr_t* out_len);

#ifdef __cplusplus
}
#endif

#endif /* FACELINK_NATIVE_H */
