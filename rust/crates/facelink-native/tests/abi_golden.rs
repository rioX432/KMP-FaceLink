//! Golden tests of the C ABI, driven only through the exported functions: channel order,
//! anatomical sides, units, matrix layout, absent vs measured zero, schema and length checks,
//! ordering rejections, reset and stale handles. The `oracle_*` checks are also run against
//! deliberately broken snapshots, each of which must fail.

mod common;

use std::ffi::c_char;
use std::path::PathBuf;

use common::*;
use facelink_native::abi::*;
use facelink_native::layout::*;
use facelink_replay::json::{self, Value};

fn golden() -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../kmp-facelink-cbridge/conformance/live_link_conformance.json");
    json::parse(&std::fs::read_to_string(path).expect("shared Live Link fixture")).expect("JSON")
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

fn number(value: &Value) -> f32 {
    let Value::Number(token) = value else {
        panic!("not a number")
    };
    token.parse().expect("f32")
}

fn array(value: &Value) -> &Vec<Value> {
    let Value::Array(items) = value else {
        panic!("not an array")
    };
    items
}

type SnapshotMutation = fn(&mut FlnSnapshot);
type ObservationMutation = fn(&mut FlnObservation);

const HEAD_KEYS: [&str; 6] = [
    "pitch",
    "yaw",
    "roll",
    "positionX",
    "positionY",
    "positionZ",
];

fn channel_name(index: u32) -> Result<String, i32> {
    let mut buffer = [0 as c_char; 32];
    let mut length = 0usize;
    match unsafe { fln_channel_name(index, buffer.as_mut_ptr(), buffer.len(), &mut length) } {
        FLN_STATUS_OK => Ok(buffer[..length]
            .iter()
            .map(|byte| *byte as u8 as char)
            .collect()),
        status => Err(status),
    }
}

#[test]
fn channel_names_follow_the_shared_live_link_order() {
    let golden = golden();
    let order = array(member(&golden, "blendShapeChannelOrder"));
    assert_eq!(order.len(), CHANNELS);
    for (index, name) in order.iter().enumerate() {
        let Value::Str(name) = name else { panic!() };
        assert_eq!(channel_name(index as u32).as_deref(), Ok(name.as_str()));
    }
    assert_eq!(channel_name(52), Err(FLN_STATUS_OUT_OF_RANGE));
    let mut small = [0 as c_char; 4];
    let mut needed = 0usize;
    let status = unsafe { fln_channel_name(0, small.as_mut_ptr(), small.len(), &mut needed) };
    assert_eq!(status, FLN_STATUS_BUFFER_TOO_SMALL);
    assert_eq!(needed, "eyeBlinkLeft".len());
}

/// What one golden case must look like in a snapshot of a SHADOW / NONE session.
struct Expected {
    dense: [f32; CHANNELS],
    mask: u64,
    head: [f32; 6],
}

fn oracle_case(snapshot: &FlnSnapshot, expected: &Expected) -> Result<(), String> {
    for (plane, values, mask) in [
        ("raw", &snapshot.raw, snapshot.raw_present_mask),
        (
            "published",
            &snapshot.published,
            snapshot.published_present_mask,
        ),
    ] {
        if values != &expected.dense {
            return Err(format!("{plane} values differ"));
        }
        if mask != expected.mask {
            return Err(format!("{plane} mask {mask:#x} != {:#x}", expected.mask));
        }
    }
    if snapshot.head_pose != expected.head {
        return Err(format!(
            "head {:?} != {:?}",
            snapshot.head_pose, expected.head
        ));
    }
    if snapshot.head_space != FLN_HEAD_SPACE_LEGACY_EULER_DEG_M {
        return Err("head space".into());
    }
    if snapshot.published_plane != FLN_PLANE_RAW || snapshot.processed_applied != 0 {
        return Err("SHADOW/NONE must publish the unprocessed raw plane".into());
    }
    Ok(())
}

fn golden_cases() -> Vec<(String, Obs, Expected)> {
    let golden = golden();
    let cases = array(member(&golden, "cases"));
    assert_eq!(cases.len(), 9);
    cases
        .iter()
        .enumerate()
        .map(|(position, case)| {
            let Value::Str(name) = member(case, "name") else {
                panic!()
            };
            let input = member(case, "input");
            let Value::Object(shapes) = member(input, "blendShapes") else {
                panic!()
            };
            let mut observation = Obs::tracked(position as u64 + 1, 1000 + 33 * position as i64);
            for (channel, value) in shapes {
                observation = observation.with(index_of(channel), number(value));
            }
            observation.head_pose =
                Some(HEAD_KEYS.map(|key| number(member(member(input, "head"), key))));
            let expected = member(case, "expected");
            let mut dense = [0.0; CHANNELS];
            for (index, value) in array(member(expected, "blendShapesLiveLink"))
                .iter()
                .enumerate()
            {
                dense[index] = number(value);
            }
            let expected = Expected {
                dense,
                mask: observation.mask,
                head: HEAD_KEYS.map(|key| number(member(member(expected, "head"), key))),
            };
            (name.clone(), observation, expected)
        })
        .collect()
}

#[test]
fn the_shared_live_link_golden_passes_through_the_abi() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    for (name, observation, expected) in golden_cases() {
        let result = submit(handle, &observation);
        assert_eq!(result.frame_status, FLN_FRAME_ACCEPTED, "{name}");
        let snapshot = read(handle).expect("snapshot");
        assert_eq!(snapshot.observation_sequence, observation.sequence);
        oracle_case(&snapshot, &expected).unwrap_or_else(|error| panic!("{name}: {error}"));
    }
    assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
}

/// Each broken stage below is one plausible bug; the oracle must reject every one of them.
#[test]
fn the_golden_oracle_rejects_every_single_stage_mutation() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let cases = golden_cases();
    let mut caught = std::collections::BTreeMap::<&str, usize>::new();
    let mutations: [(&str, SnapshotMutation); 5] = [
        ("swap eyeBlinkLeft/eyeBlinkRight (mirror)", |s| {
            s.raw.swap(0, 7);
            s.published.swap(0, 7);
            let swap = |m: u64| (m & !(1 | 1 << 7)) | ((m & 1) << 7) | ((m >> 7) & 1);
            s.raw_present_mask = swap(s.raw_present_mask);
            s.published_present_mask = swap(s.published_present_mask);
        }),
        ("swap adjacent channels 16/17 (order)", |s| {
            s.raw.swap(16, 17);
            s.published.swap(16, 17);
        }),
        ("degrees converted to radians", |s| {
            for value in &mut s.head_pose[..3] {
                *value = value.to_radians();
            }
        }),
        ("absent channels reported as measured zero", |s| {
            s.raw_present_mask = (1 << CHANNELS) - 1;
            s.published_present_mask = (1 << CHANNELS) - 1;
        }),
        ("published copies a processed plane", |s| {
            s.published_plane = FLN_PLANE_PROCESSED;
        }),
    ];
    for (name, observation, expected) in &cases {
        submit(handle, observation);
        let snapshot = read(handle).expect("snapshot");
        oracle_case(&snapshot, expected).unwrap_or_else(|error| panic!("{name}: {error}"));
        for (mutation, apply) in &mutations {
            let mut broken = snapshot;
            apply(&mut broken);
            if oracle_case(&broken, expected).is_err() {
                *caught.entry(mutation).or_default() += 1;
            }
        }
    }
    for (mutation, _) in &mutations {
        assert!(
            caught.get(mutation).copied().unwrap_or(0) > 0,
            "no golden case catches: {mutation}"
        );
    }
    fln_session_release(handle);
}

#[test]
fn absent_and_measured_zero_stay_distinct_in_every_plane() {
    let handle = create(&config(FLN_MODE_SELECTED, FLN_TEMPORAL_LEGACY_ONE_EURO));
    let observation = Obs::tracked(1, 1000)
        .with(index_of("jawOpen"), 0.0)
        .with(index_of("eyeBlinkLeft"), 0.25);
    submit(handle, &observation);
    let snapshot = read(handle).expect("snapshot");
    let jaw = 1u64 << index_of("jawOpen");
    let blink = 1u64 << index_of("eyeBlinkLeft");
    for mask in [
        snapshot.raw_present_mask,
        snapshot.processed_present_mask,
        snapshot.published_present_mask,
    ] {
        assert_eq!(mask, jaw | blink);
    }
    let raw = snapshot.raw_values();
    let tongue = facelink_core::Channel::from_name("tongueOut").unwrap();
    let jaw_channel = facelink_core::Channel::from_name("jawOpen").unwrap();
    assert_eq!(raw.get(jaw_channel), Some(0.0));
    assert_eq!(raw.get(tongue), None);
    assert_eq!(snapshot.published_values().get(tongue), None);
    // SELECTED publishes the processed plane and says so, so it is not filtered twice.
    assert_eq!(snapshot.published_plane, FLN_PLANE_PROCESSED);
    assert_eq!(snapshot.processed_applied, FLN_APPLIED_TEMPORAL);
    assert_eq!(snapshot.published, snapshot.processed);
    fln_session_release(handle);
}

#[test]
fn garbage_in_absent_slots_is_never_read() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let mut observation = Obs::tracked(1, 1000).with(index_of("jawOpen"), 0.5);
    observation.values[index_of("tongueOut")] = f32::NAN;
    observation.values[index_of("cheekPuff")] = 7.0;
    let result = submit(handle, &observation);
    assert_eq!(result.frame_status, FLN_FRAME_ACCEPTED);
    let snapshot = read(handle).expect("snapshot");
    assert_eq!(snapshot.raw[index_of("tongueOut")], 0.0);
    assert_eq!(snapshot.raw[index_of("cheekPuff")], 0.0);
    assert_eq!(snapshot.raw_present_mask, 1 << index_of("jawOpen"));
    fln_session_release(handle);
}

#[test]
fn head_matrix_keeps_column_major_order_and_units_are_not_converted() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let mut matrix = [0.0f32; 16];
    for (index, value) in matrix.iter_mut().enumerate() {
        *value = index as f32 + 0.5;
    }
    let mut observation = Obs::tracked(1, 1000);
    observation.head_pose = Some([-5.0, 10.0, 2.5, 0.05, -0.1, 0.2]);
    observation.head_matrix = Some(matrix);
    submit(handle, &observation);
    let snapshot = read(handle).expect("snapshot");
    assert_eq!(
        snapshot.head_matrix, matrix,
        "element [col * 4 + row] must not be transposed"
    );
    assert_eq!(snapshot.matrix_layout, FLN_MATRIX_COLUMN_MAJOR);
    assert_eq!(snapshot.head_pose, [-5.0, 10.0, 2.5, 0.05, -0.1, 0.2]);
    assert_eq!(
        snapshot.flags & (FLN_SNAP_HAS_HEAD_POSE | FLN_SNAP_HAS_HEAD_MATRIX),
        FLN_SNAP_HAS_HEAD_POSE | FLN_SNAP_HAS_HEAD_MATRIX
    );

    // A frame without a head pose publishes none: no stale pose is carried forward.
    submit(handle, &Obs::tracked(2, 1033).with(0, 0.1));
    let snapshot = read(handle).expect("snapshot");
    assert_eq!(
        snapshot.flags & (FLN_SNAP_HAS_HEAD_POSE | FLN_SNAP_HAS_HEAD_MATRIX),
        0
    );
    assert_eq!(snapshot.head_pose, [0.0; 6]);
    assert_eq!(snapshot.head_space, 0);
    fln_session_release(handle);
}

#[test]
fn timestamps_keep_their_domain_and_the_source_age_is_only_what_the_host_gave() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let mut observation = Obs::tracked(1, 1000).with(0, 0.2);
    submit(handle, &observation);
    let snapshot = read(handle).expect("snapshot");
    assert_eq!(snapshot.timestamp_domain, FLN_CLOCK_HOST_MONOTONIC_MS);
    assert_eq!(snapshot.flags & FLN_SNAP_HAS_RESULT_TIMESTAMP, 0);
    assert_eq!(snapshot.result_timestamp_ms, 0);

    observation.sequence = 2;
    observation.timestamp_ms = 1033;
    observation.result_timestamp_ms = Some(1045);
    submit(handle, &observation);
    let snapshot = read(handle).expect("snapshot");
    assert_eq!(
        snapshot.flags & FLN_SNAP_HAS_RESULT_TIMESTAMP,
        FLN_SNAP_HAS_RESULT_TIMESTAMP
    );
    assert_eq!(snapshot.result_timestamp_ms - snapshot.timestamp_ms, 12);

    observation.sequence = 3;
    observation.timestamp_ms = 1066;
    observation.result_timestamp_ms = Some(1065);
    let (status, _) = submit_raw(handle, &observation.raw());
    assert_eq!(status, FLN_STATUS_INVALID_OBSERVATION);
    assert_eq!(read(handle).expect("snapshot").observation_sequence, 2);
    fln_session_release(handle);
}

#[test]
fn repeated_and_out_of_order_timestamps_are_core_rejections_that_keep_the_snapshot() {
    let handle = create(&config(
        FLN_MODE_SELECTED,
        FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
    ));
    submit(handle, &Obs::tracked(1, 1000).with(0, 0.4));
    let before = read(handle).expect("snapshot");
    for (sequence, timestamp, rejection) in [
        (2, 1000, FLN_REJECTION_DUPLICATE_INPUT),
        (3, 900, FLN_REJECTION_OUT_OF_ORDER_INPUT),
        (4, -1, FLN_REJECTION_INVALID_TIMESTAMP),
    ] {
        let result = submit(handle, &Obs::tracked(sequence, timestamp).with(0, 0.9));
        assert_eq!(
            (result.frame_status, result.rejection, result.published),
            (FLN_FRAME_REJECTED, rejection, 0)
        );
    }
    let after = read(handle).expect("snapshot");
    assert_eq!(after.observation_sequence, before.observation_sequence);
    assert_eq!(after.raw, before.raw);
    assert_eq!(
        after.rejected_frames, 0,
        "the snapshot was taken before the rejections"
    );
    let next = submit(handle, &Obs::tracked(5, 1033).with(0, 0.5));
    assert_eq!(next.frame_status, FLN_FRAME_ACCEPTED);
    assert_eq!(read(handle).expect("snapshot").rejected_frames, 3);
    fln_session_release(handle);
}

#[test]
fn partial_and_out_of_range_data_follow_the_core_rules() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let partial = Obs::tracked(1, 1000).with(index_of("mouthSmileRight"), 1.0);
    assert_eq!(submit(handle, &partial).frame_status, FLN_FRAME_ACCEPTED);
    assert_eq!(read(handle).unwrap().raw_present_mask.count_ones(), 1);
    let over = Obs::tracked(2, 1033).with(3, 1.5);
    assert_eq!(
        submit(handle, &over).rejection,
        FLN_REJECTION_OUT_OF_RANGE_INPUT
    );
    let nan = Obs::tracked(3, 1066).with(3, f32::NAN);
    assert_eq!(
        submit(handle, &nan).rejection,
        FLN_REJECTION_NON_FINITE_INPUT
    );
    let malformed = Obs::no_face(4, 1100).with(3, 0.5);
    assert_eq!(
        submit(handle, &malformed).rejection,
        FLN_REJECTION_MALFORMED_NO_FACE
    );
    let no_face = submit(handle, &Obs::no_face(5, 1133));
    assert_eq!(
        (no_face.frame_status, no_face.published),
        (FLN_FRAME_NO_FACE, 1)
    );
    let snapshot = read(handle).unwrap();
    assert_eq!(snapshot.frame_status, FLN_FRAME_NO_FACE);
    assert_eq!(
        snapshot.raw_present_mask
            | snapshot.processed_present_mask
            | snapshot.published_present_mask,
        0
    );
    assert_eq!(
        snapshot.flags & FLN_SNAP_DYNAMICS_RESET,
        FLN_SNAP_DYNAMICS_RESET
    );
    fln_session_release(handle);
}

#[test]
fn unknown_schema_clock_space_and_flags_are_refused_before_the_core() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let mut head = Obs::tracked(1, 1000).with(0, 0.5);
    head.head_pose = Some([0.0; 6]);
    head.head_matrix = Some([0.0; 16]);
    let cases: [(&str, ObservationMutation, i32); 11] = [
        (
            "schema 2",
            |o| o.schema_version = 2,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "schema 0",
            |o| o.schema_version = 0,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "clock 0",
            |o| o.timestamp_domain = 0,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "clock 2",
            |o| o.timestamp_domain = 2,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "head space 2",
            |o| o.head_space = 2,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "matrix layout 2",
            |o| o.matrix_layout = 2,
            FLN_STATUS_UNKNOWN_SCHEMA,
        ),
        (
            "unknown flag",
            |o| o.flags |= 8,
            FLN_STATUS_INVALID_OBSERVATION,
        ),
        (
            "reserved",
            |o| o.reserved0 = 1,
            FLN_STATUS_INVALID_OBSERVATION,
        ),
        (
            "is_tracking 2",
            |o| o.is_tracking = 2,
            FLN_STATUS_INVALID_OBSERVATION,
        ),
        (
            "mask bit 52",
            |o| o.present_mask |= 1 << 52,
            FLN_STATUS_INVALID_OBSERVATION,
        ),
        (
            "matrix without pose",
            |o| {
                o.flags &= !FLN_OBS_HAS_HEAD_POSE;
                o.head_space = 0
            },
            FLN_STATUS_INVALID_OBSERVATION,
        ),
    ];
    for (name, mutate, expected) in cases {
        let mut raw = head.raw();
        mutate(&mut raw);
        let (status, _) = submit_raw(handle, &raw);
        assert_eq!(status, expected, "{name}: {}", last_error());
    }
    assert_eq!(
        read(handle),
        Err(FLN_STATUS_NO_SNAPSHOT),
        "nothing reached the core"
    );

    let mut no_face = Obs::no_face(1, 1000);
    no_face.head_pose = Some([1.0; 6]);
    assert_eq!(
        submit_raw(handle, &no_face.raw()).0,
        FLN_STATUS_INVALID_OBSERVATION
    );
    let mut infinite = Obs::tracked(1, 1000);
    infinite.head_pose = Some([f32::INFINITY, 0.0, 0.0, 0.0, 0.0, 0.0]);
    assert_eq!(
        submit_raw(handle, &infinite.raw()).0,
        FLN_STATUS_INVALID_OBSERVATION
    );
    fln_session_release(handle);
}

#[test]
fn wrong_buffer_lengths_struct_sizes_and_abi_versions_are_refused() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let observation = Obs::tracked(1, 1000).with(0, 0.5);
    for length in [0, 51, 53, usize::MAX] {
        let mut raw = observation.raw();
        raw.blend_shapes_len = length;
        assert_eq!(
            submit_raw(handle, &raw).0,
            FLN_STATUS_BUFFER_LENGTH,
            "length {length}"
        );
    }
    let mut null_span = observation.raw();
    null_span.blend_shapes = std::ptr::null();
    null_span.blend_shapes_len = 0;
    assert_eq!(
        submit_raw(handle, &null_span).0,
        FLN_STATUS_NULL_ARGUMENT,
        "mask without values"
    );
    let mut small = observation.raw();
    small.struct_size -= 8;
    assert_eq!(
        submit_raw(handle, &small).0,
        FLN_STATUS_STRUCT_SIZE_MISMATCH
    );
    let mut result = empty_result();
    result.struct_size = 16;
    let status = unsafe { fln_session_submit(handle, &observation.raw(), &mut result) };
    assert_eq!(status, FLN_STATUS_STRUCT_SIZE_MISMATCH);
    let mut snapshot = FlnSnapshot::empty();
    snapshot.struct_size += 4;
    assert_eq!(
        unsafe { fln_session_read_latest(handle, &mut snapshot) },
        FLN_STATUS_STRUCT_SIZE_MISMATCH
    );
    assert_eq!(
        read(handle),
        Err(FLN_STATUS_NO_SNAPSHOT),
        "no refused call reached the core"
    );

    let mut out = 7u64;
    let mut future = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    future.abi_version = FLN_ABI_VERSION + 1;
    assert_eq!(
        unsafe { fln_session_create(&future, &mut out) },
        FLN_STATUS_ABI_VERSION_MISMATCH
    );
    assert_eq!(out, 0);
    assert!(last_error().contains("ABI version"));
    let mut resized = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    resized.struct_size += 8;
    assert_eq!(
        unsafe { fln_session_create(&resized, &mut out) },
        FLN_STATUS_STRUCT_SIZE_MISMATCH
    );
    assert_eq!(fln_abi_version(), FLN_ABI_VERSION);
    fln_session_release(handle);
}

#[test]
fn invalid_configs_and_null_arguments_are_refused() {
    let mut out = 0u64;
    let mut blank = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    blank.configuration_id = utf8("   ");
    assert_eq!(
        unsafe { fln_session_create(&blank, &mut out) },
        FLN_STATUS_INVALID_CONFIG
    );
    let mut zero_mode = config(0, FLN_TEMPORAL_NONE);
    assert_eq!(
        unsafe { fln_session_create(&zero_mode, &mut out) },
        FLN_STATUS_INVALID_CONFIG
    );
    zero_mode.mode = FLN_MODE_BASELINE;
    zero_mode.temporal_algorithm = FLN_TEMPORAL_LEGACY_ONE_EURO;
    assert_eq!(
        unsafe { fln_session_create(&zero_mode, &mut out) },
        FLN_STATUS_INVALID_CONFIG,
        "BASELINE with processing"
    );
    let mut bad_gap = config(FLN_MODE_SHADOW, FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1);
    bad_gap.reset_gap_ms = 0;
    assert_eq!(
        unsafe { fln_session_create(&bad_gap, &mut out) },
        FLN_STATUS_INVALID_CONFIG
    );
    let mut bad_utf8 = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    static INVALID: [u8; 2] = [0xC3, 0x28];
    bad_utf8.configuration_id = FlnUtf8 {
        ptr: INVALID.as_ptr(),
        len: INVALID.len(),
    };
    assert_eq!(
        unsafe { fln_session_create(&bad_utf8, &mut out) },
        FLN_STATUS_INVALID_UTF8
    );
    assert_eq!(
        unsafe { fln_session_create(std::ptr::null(), &mut out) },
        FLN_STATUS_NULL_ARGUMENT
    );
    let valid = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    assert_eq!(
        unsafe { fln_session_create(&valid, std::ptr::null_mut()) },
        FLN_STATUS_NULL_ARGUMENT
    );

    let handle = create(&valid);
    assert_eq!(
        unsafe { fln_session_submit(handle, std::ptr::null(), &mut empty_result()) },
        FLN_STATUS_NULL_ARGUMENT
    );
    assert_eq!(
        unsafe { fln_session_read_latest(handle, std::ptr::null_mut()) },
        FLN_STATUS_NULL_ARGUMENT
    );
    assert_eq!(
        unsafe { fln_get_capabilities(std::ptr::null_mut()) },
        FLN_STATUS_NULL_ARGUMENT
    );
    // A refused reconfigure leaves the running configuration in place.
    submit(handle, &Obs::tracked(1, 1000).with(0, 0.5));
    assert_eq!(
        unsafe { fln_session_configure(handle, &bad_gap) },
        FLN_STATUS_INVALID_CONFIG
    );
    assert_eq!(read(handle).expect("snapshot kept").session_generation, 1);
    fln_session_release(handle);
}

#[test]
fn capabilities_name_what_is_supported_and_what_is_not() {
    let mut capabilities = FlnCapabilities {
        struct_size: size_u32::<FlnCapabilities>(),
        ..Default::default()
    };
    assert_eq!(
        unsafe { fln_get_capabilities(&mut capabilities) },
        FLN_STATUS_OK
    );
    assert_eq!(capabilities.abi_version, FLN_ABI_VERSION);
    assert_eq!(capabilities.channel_count, 52);
    assert_eq!(
        (capabilities.head_pose_len, capabilities.head_matrix_len),
        (6, 16)
    );
    assert_eq!(
        capabilities.supported_features & capabilities.unsupported_features,
        0
    );
    for unsupported in [
        FLN_FEATURE_LANDMARKS,
        FLN_FEATURE_CALIBRATION_PROFILE,
        FLN_FEATURE_SELECTION_ROUTES,
        FLN_FEATURE_GAZE,
        FLN_FEATURE_MULTI_FACE,
    ] {
        assert_ne!(capabilities.unsupported_features & unsupported, 0);
    }
    let mut wrong = FlnCapabilities {
        struct_size: 8,
        ..Default::default()
    };
    assert_eq!(
        unsafe { fln_get_capabilities(&mut wrong) },
        FLN_STATUS_STRUCT_SIZE_MISMATCH
    );
}

#[test]
fn reset_starts_a_new_generation_and_never_returns_an_old_snapshot() {
    let handle = create(&config(
        FLN_MODE_SELECTED,
        FLN_TEMPORAL_LEGACY_CATEGORY_AWARE,
    ));
    submit(handle, &Obs::tracked(1, 1000).with(0, 0.3));
    submit(handle, &Obs::tracked(2, 1033).with(0, 0.6));
    assert_eq!(read(handle).unwrap().session_generation, 1);
    assert_eq!(fln_session_reset(handle), FLN_STATUS_OK);
    assert_eq!(read(handle), Err(FLN_STATUS_NO_SNAPSHOT));
    // The fresh core accepts an earlier timestamp and a new source session: a real restart.
    let mut restarted = Obs::tracked(1, 10).with(0, 0.6);
    restarted.session_id = "camera-restart";
    let result = submit(handle, &restarted);
    assert_eq!(
        (
            result.frame_status,
            result.session_generation,
            result.snapshot_sequence
        ),
        (FLN_FRAME_ACCEPTED, 2, 1)
    );
    let snapshot = read(handle).unwrap();
    assert_eq!(
        (snapshot.session_generation, snapshot.snapshot_sequence),
        (2, 1)
    );
    assert_ne!(
        snapshot.flags & FLN_SNAP_DYNAMICS_RESET,
        0,
        "filter state did not survive the reset"
    );
    assert_eq!(
        snapshot.processed[0], 0.6,
        "first frame after reset passes through the filter"
    );
    fln_session_release(handle);
}

#[test]
fn stale_sources_and_released_handles_are_refused() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let mut current = Obs::tracked(1, 1000).with(0, 0.5);
    current.epoch_id = 3;
    current.processing_revision = 2;
    submit(handle, &current);
    let mut older_epoch = current.clone();
    older_epoch.sequence = 2;
    older_epoch.timestamp_ms = 1033;
    older_epoch.epoch_id = 2;
    assert_eq!(
        submit(handle, &older_epoch).rejection,
        FLN_REJECTION_STALE_CONTEXT
    );
    let mut older_revision = older_epoch.clone();
    older_revision.epoch_id = 3;
    older_revision.processing_revision = 1;
    assert_eq!(
        submit(handle, &older_revision).rejection,
        FLN_REJECTION_STALE_CONTEXT
    );
    let mut other_config = older_revision.clone();
    other_config.processing_revision = 2;
    other_config.configuration_id = "other-fingerprint";
    assert_eq!(
        submit(handle, &other_config).rejection,
        FLN_REJECTION_CONTEXT_MISMATCH
    );
    let mut other_session = other_config.clone();
    other_session.configuration_id = "host-config";
    other_session.session_id = "another-tracker";
    assert_eq!(
        submit(handle, &other_session).rejection,
        FLN_REJECTION_SOURCE_SESSION_CHANGED
    );
    // The latch holds until the host resets.
    let mut back = current.clone();
    back.sequence = 9;
    back.timestamp_ms = 2000;
    assert_eq!(
        submit(handle, &back).rejection,
        FLN_REJECTION_SOURCE_SESSION_CHANGED
    );
    let snapshot = read(handle).unwrap();
    assert_eq!(
        (
            snapshot.source_epoch_id,
            snapshot.source_processing_revision
        ),
        (3, 2)
    );

    assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    assert_eq!(submit_raw(handle, &back.raw()).0, FLN_STATUS_STALE_HANDLE);
    assert_eq!(read(handle), Err(FLN_STATUS_STALE_HANDLE));
    assert_eq!(fln_session_reset(handle), FLN_STATUS_STALE_HANDLE);
    assert_eq!(fln_session_release(handle), FLN_STATUS_STALE_HANDLE);
    assert!(last_error().contains("not alive"));
    // A new session never receives the released handle value.
    let next = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    assert_ne!(next, handle);
    fln_session_release(next);
}
