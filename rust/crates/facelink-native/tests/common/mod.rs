//! Shared helpers that drive the crate only through its exported C ABI functions.
#![allow(dead_code)]

use std::ffi::c_char;

use facelink_native::abi::*;
use facelink_native::layout::*;

pub const CHANNELS: usize = FLN_CHANNEL_COUNT as usize;

pub fn utf8(text: &'static str) -> FlnUtf8 {
    FlnUtf8 {
        ptr: text.as_ptr(),
        len: text.len(),
    }
}

pub fn params(
    min_cutoff_hz: f32,
    beta: f32,
    d_cutoff_hz: f32,
    prediction_ms: f32,
) -> FlnOneEuroParams {
    FlnOneEuroParams {
        min_cutoff_hz,
        beta,
        d_cutoff_hz,
        prediction_ms,
    }
}

/// A valid config: `mode` and `temporal` codes, category filters with zero prediction.
pub fn config(mode: u32, temporal: u32) -> FlnSessionConfig {
    FlnSessionConfig {
        struct_size: size_u32::<FlnSessionConfig>(),
        abi_version: FLN_ABI_VERSION,
        configuration_id: utf8("native-test-config"),
        mode,
        temporal_algorithm: temporal,
        one_euro: params(1.7, 0.3, 1.1, 0.0),
        categories: [
            params(0.8, 0.0, 1.0, 0.0),
            params(1.1, 0.05, 1.1, 0.0),
            params(1.4, 0.1, 1.0, 0.0),
            params(0.9, 0.0, 1.0, 0.0),
            params(1.2, 0.0, 1.0, 0.0),
            params(1.0, 0.0, 1.0, 0.0),
        ],
        reset_gap_ms: 250,
    }
}

pub fn create(config: &FlnSessionConfig) -> u64 {
    let mut handle = u64::MAX;
    let status = unsafe { fln_session_create(config, &mut handle) };
    assert_eq!(status, FLN_STATUS_OK, "create: {}", last_error());
    assert_ne!(handle, 0);
    handle
}

pub fn last_error() -> String {
    let mut buffer = [0 as c_char; 512];
    let mut length = 0usize;
    let status = unsafe { fln_last_error(buffer.as_mut_ptr(), buffer.len(), &mut length) };
    assert_eq!(status, FLN_STATUS_OK);
    let bytes: Vec<u8> = buffer[..length].iter().map(|byte| *byte as u8).collect();
    String::from_utf8(bytes).expect("UTF-8 message")
}

/// One observation with owned buffers; `raw()` borrows them for a call.
#[derive(Clone)]
pub struct Obs {
    pub sequence: u64,
    pub timestamp_ms: i64,
    pub result_timestamp_ms: Option<i64>,
    pub session_id: &'static str,
    pub configuration_id: &'static str,
    pub epoch_id: u64,
    pub processing_revision: u64,
    pub is_tracking: bool,
    pub values: [f32; CHANNELS],
    pub mask: u64,
    pub head_pose: Option<[f32; 6]>,
    pub head_matrix: Option<[f32; 16]>,
}

impl Obs {
    pub fn tracked(sequence: u64, timestamp_ms: i64) -> Self {
        Obs {
            sequence,
            timestamp_ms,
            result_timestamp_ms: None,
            session_id: "host-session",
            configuration_id: "host-config",
            epoch_id: 1,
            processing_revision: 0,
            is_tracking: true,
            values: [0.0; CHANNELS],
            mask: 0,
            head_pose: None,
            head_matrix: None,
        }
    }

    pub fn no_face(sequence: u64, timestamp_ms: i64) -> Self {
        Obs {
            is_tracking: false,
            ..Obs::tracked(sequence, timestamp_ms)
        }
    }

    pub fn with(mut self, index: usize, value: f32) -> Self {
        self.values[index] = value;
        self.mask |= 1 << index;
        self
    }

    pub fn raw(&self) -> FlnObservation {
        let mut flags = 0;
        if self.head_pose.is_some() {
            flags |= FLN_OBS_HAS_HEAD_POSE;
        }
        if self.head_matrix.is_some() {
            flags |= FLN_OBS_HAS_HEAD_MATRIX;
        }
        if self.result_timestamp_ms.is_some() {
            flags |= FLN_OBS_HAS_RESULT_TIMESTAMP;
        }
        FlnObservation {
            struct_size: size_u32::<FlnObservation>(),
            schema_version: FLN_OBSERVATION_SCHEMA_V1,
            observation_sequence: self.sequence,
            timestamp_ms: self.timestamp_ms,
            result_timestamp_ms: self.result_timestamp_ms.unwrap_or(0),
            timestamp_domain: FLN_CLOCK_HOST_MONOTONIC_MS,
            flags,
            source_session_id: utf8(self.session_id),
            source_configuration_id: utf8(self.configuration_id),
            epoch_id: self.epoch_id,
            processing_revision: self.processing_revision,
            is_tracking: u32::from(self.is_tracking),
            head_space: if self.head_pose.is_some() {
                FLN_HEAD_SPACE_LEGACY_EULER_DEG_M
            } else {
                0
            },
            present_mask: self.mask,
            blend_shapes: self.values.as_ptr(),
            blend_shapes_len: CHANNELS,
            head_pose: self.head_pose.unwrap_or([0.0; 6]),
            head_matrix: self.head_matrix.unwrap_or([0.0; 16]),
            matrix_layout: if self.head_matrix.is_some() {
                FLN_MATRIX_COLUMN_MAJOR
            } else {
                0
            },
            reserved0: 0,
        }
    }
}

pub fn empty_result() -> FlnSubmitResult {
    FlnSubmitResult {
        struct_size: size_u32::<FlnSubmitResult>(),
        ..FlnSubmitResult::default()
    }
}

/// Submits the raw struct; returns the call status and the result.
pub fn submit_raw(handle: u64, observation: &FlnObservation) -> (i32, FlnSubmitResult) {
    let mut result = empty_result();
    let status = unsafe { fln_session_submit(handle, observation, &mut result) };
    (status, result)
}

/// Submits an observation that must reach the core; returns what the core decided.
pub fn submit(handle: u64, observation: &Obs) -> FlnSubmitResult {
    let raw = observation.raw();
    let (status, result) = submit_raw(handle, &raw);
    assert_eq!(status, FLN_STATUS_OK, "submit: {}", last_error());
    result
}

pub fn read(handle: u64) -> Result<FlnSnapshot, i32> {
    let mut snapshot = FlnSnapshot::empty();
    match unsafe { fln_session_read_latest(handle, &mut snapshot) } {
        FLN_STATUS_OK => Ok(snapshot),
        status => Err(status),
    }
}

pub fn index_of(name: &str) -> usize {
    facelink_core::Channel::from_name(name)
        .unwrap_or_else(|| panic!("unknown channel {name}"))
        .index()
}
