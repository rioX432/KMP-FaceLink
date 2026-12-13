//! Keeps the hand-written `include/facelink_native.h` in sync with the Rust ABI: every constant
//! and its value, every exported function and its C signature, and every struct's field names,
//! field offsets and size.

use std::collections::{BTreeMap, BTreeSet};
use std::mem::{offset_of, size_of};
use std::path::PathBuf;

use facelink_native::layout::*;

fn crate_file(relative: &str) -> String {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join(relative);
    std::fs::read_to_string(&path).unwrap_or_else(|error| panic!("{}: {error}", path.display()))
}

fn header() -> String {
    strip_comments(&crate_file("include/facelink_native.h"))
}

fn strip_comments(text: &str) -> String {
    let mut out = String::new();
    let mut rest = text;
    while let Some(start) = rest.find("/*") {
        out.push_str(&rest[..start]);
        let end = rest[start..].find("*/").expect("closed comment") + start + 2;
        rest = &rest[end..];
    }
    out.push_str(rest);
    out.lines()
        .map(|line| line.split("//").next().unwrap_or(""))
        .collect::<Vec<_>>()
        .join("\n")
}

fn parse_c_integer(text: &str) -> i128 {
    let digits = text.trim_end_matches(['u', 'U', 'l', 'L']);
    match digits.strip_prefix("0x") {
        Some(hex) => i128::from_str_radix(hex, 16).expect("hex literal"),
        None => digits.parse().expect("decimal literal"),
    }
}

fn header_constants() -> BTreeMap<String, i128> {
    header()
        .lines()
        .filter_map(|line| line.trim().strip_prefix("#define "))
        .filter_map(|rest| {
            let mut parts = rest.split_whitespace();
            let name = parts.next()?;
            let value = parts.next()?;
            name.starts_with("FLN_")
                .then(|| (name.to_owned(), parse_c_integer(value)))
        })
        .collect()
}

macro_rules! constants {
    ($($name:ident),* $(,)?) => {
        BTreeMap::from([$((stringify!($name).to_owned(), i128::from($name))),*])
    };
}

fn rust_constants() -> BTreeMap<String, i128> {
    constants!(
        FLN_ABI_VERSION,
        FLN_OBSERVATION_SCHEMA_V1,
        FLN_SNAPSHOT_SCHEMA_V1,
        FLN_CHANNEL_COUNT,
        FLN_HEAD_POSE_LEN,
        FLN_HEAD_MATRIX_LEN,
        FLN_MAX_SESSIONS,
        FLN_MAX_ID_BYTES,
        FLN_STATUS_OK,
        FLN_STATUS_NULL_ARGUMENT,
        FLN_STATUS_ABI_VERSION_MISMATCH,
        FLN_STATUS_STRUCT_SIZE_MISMATCH,
        FLN_STATUS_BUFFER_LENGTH,
        FLN_STATUS_INVALID_UTF8,
        FLN_STATUS_INVALID_CONFIG,
        FLN_STATUS_INVALID_OBSERVATION,
        FLN_STATUS_UNKNOWN_SCHEMA,
        FLN_STATUS_NO_SNAPSHOT,
        FLN_STATUS_STALE_HANDLE,
        FLN_STATUS_CAPACITY,
        FLN_STATUS_PANIC,
        FLN_STATUS_POISONED,
        FLN_STATUS_BUFFER_TOO_SMALL,
        FLN_STATUS_OUT_OF_RANGE,
        FLN_MODE_BASELINE,
        FLN_MODE_SHADOW,
        FLN_MODE_SELECTED,
        FLN_TEMPORAL_NONE,
        FLN_TEMPORAL_LEGACY_ONE_EURO,
        FLN_TEMPORAL_LEGACY_CATEGORY_AWARE,
        FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
        FLN_CATEGORY_MOUTH,
        FLN_CATEGORY_EYE,
        FLN_CATEGORY_BROW,
        FLN_CATEGORY_CHEEK,
        FLN_CATEGORY_JAW,
        FLN_CATEGORY_OTHER,
        FLN_CATEGORY_COUNT,
        FLN_CLOCK_HOST_MONOTONIC_MS,
        FLN_HEAD_SPACE_LEGACY_EULER_DEG_M,
        FLN_MATRIX_COLUMN_MAJOR,
        FLN_OBS_HAS_HEAD_POSE,
        FLN_OBS_HAS_HEAD_MATRIX,
        FLN_OBS_HAS_RESULT_TIMESTAMP,
        FLN_OBS_KNOWN_FLAGS,
        FLN_FRAME_ACCEPTED,
        FLN_FRAME_NO_FACE,
        FLN_FRAME_REJECTED,
        FLN_REJECTION_NONE,
        FLN_REJECTION_INVALID_TIMESTAMP,
        FLN_REJECTION_MALFORMED_NO_FACE,
        FLN_REJECTION_NON_FINITE_INPUT,
        FLN_REJECTION_OUT_OF_RANGE_INPUT,
        FLN_REJECTION_SOURCE_SESSION_CHANGED,
        FLN_REJECTION_STALE_CONTEXT,
        FLN_REJECTION_CONTEXT_MISMATCH,
        FLN_REJECTION_DUPLICATE_INPUT,
        FLN_REJECTION_OUT_OF_ORDER_INPUT,
        FLN_REJECTION_PROFILE_CONTEXT_MISMATCH,
        FLN_REJECTION_INVALID_GEOMETRY,
        FLN_SNAP_HAS_RESULT_TIMESTAMP,
        FLN_SNAP_HAS_HEAD_POSE,
        FLN_SNAP_HAS_HEAD_MATRIX,
        FLN_SNAP_DYNAMICS_RESET,
        FLN_PLANE_RAW,
        FLN_PLANE_PROCESSED,
        FLN_APPLIED_TEMPORAL,
        FLN_FEATURE_COEFFICIENTS,
        FLN_FEATURE_HEAD_POSE,
        FLN_FEATURE_HEAD_MATRIX,
        FLN_FEATURE_RESULT_TIMESTAMP,
        FLN_FEATURE_TEMPORAL_LEGACY_ONE_EURO,
        FLN_FEATURE_TEMPORAL_LEGACY_CATEGORY_AWARE,
        FLN_FEATURE_TEMPORAL_TIMESTAMP_CATEGORY_V1,
        FLN_FEATURE_LANDMARKS,
        FLN_FEATURE_CALIBRATION_PROFILE,
        FLN_FEATURE_SELECTION_ROUTES,
        FLN_FEATURE_GAZE,
        FLN_FEATURE_MULTI_FACE,
        FLN_FEATURE_PER_CHANNEL_CONFIDENCE,
        FLN_FEATURE_HEAD_POSE_PROCESSING,
    )
}

/// Names of every `pub const FLN_*` in `src/layout.rs`, so a new Rust constant cannot be left out
/// of the table above (and therefore out of the header).
fn layout_constant_names() -> BTreeSet<String> {
    crate_file("src/layout.rs")
        .lines()
        .filter_map(|line| line.trim().strip_prefix("pub const "))
        .filter_map(|rest| rest.split(':').next())
        .filter(|name| name.starts_with("FLN_"))
        .map(str::to_owned)
        .collect()
}

#[test]
fn every_constant_matches_in_name_and_value() {
    let header = header_constants();
    let rust = rust_constants();
    assert_eq!(
        layout_constant_names(),
        rust.keys().cloned().collect::<BTreeSet<_>>(),
        "src/layout.rs constants and this test's table differ"
    );
    assert_eq!(header, rust, "header #defines and Rust constants differ");
}

#[derive(Debug, PartialEq, Eq)]
struct Signature {
    result: String,
    params: Vec<String>,
}

fn normalize(c_type: &str) -> String {
    c_type
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .replace(" *", "*")
}

fn header_functions() -> BTreeMap<String, Signature> {
    let mut functions = BTreeMap::new();
    for chunk in header().split(';') {
        // Prototypes are single-line: `<result> fln_<name>(<params>)`.
        let line = chunk.trim().lines().last().unwrap_or("").trim();
        let Some(name_start) = line.find("fln_") else {
            continue;
        };
        let Some(open) = line.find('(') else {
            continue;
        };
        let inner = &line[open + 1..line.rfind(')').expect("closing paren")];
        let params = if inner.trim() == "void" {
            Vec::new()
        } else {
            inner
                .split(',')
                .map(|param| {
                    let param = param.trim();
                    let split = param.rfind([' ', '*']).expect("named parameter");
                    normalize(&param[..=split])
                })
                .collect()
        };
        functions.insert(
            line[name_start..open].to_owned(),
            Signature {
                result: normalize(&line[..name_start]),
                params,
            },
        );
    }
    functions
}

fn rust_to_c(rust: &str) -> String {
    let rust = rust.trim();
    if let Some(pointee) = rust.strip_prefix("*const ") {
        return format!("const {}*", rust_to_c(pointee));
    }
    if let Some(pointee) = rust.strip_prefix("*mut ") {
        return format!("{}*", rust_to_c(pointee));
    }
    match rust {
        "u8" => "uint8_t".into(),
        "u32" => "uint32_t".into(),
        "i32" => "int32_t".into(),
        "u64" => "uint64_t".into(),
        "i64" => "int64_t".into(),
        "usize" => "uintptr_t".into(),
        "f32" => "float".into(),
        "c_char" => "char".into(),
        other => other.into(),
    }
}

fn rust_functions() -> BTreeMap<String, Signature> {
    let source = crate_file("src/abi.rs");
    let mut functions = BTreeMap::new();
    for (index, _) in source.match_indices("extern \"C\" fn ") {
        let rest = &source[index + "extern \"C\" fn ".len()..];
        let open = rest.find('(').expect("parameter list");
        let name = rest[..open].trim().to_owned();
        let close = rest.find(')').expect("parameter list end");
        let params = rest[open + 1..close]
            .split(',')
            .map(str::trim)
            .filter(|param| !param.is_empty())
            .map(|param| rust_to_c(param.split_once(':').expect("typed parameter").1))
            .collect();
        let tail = &rest[close + 1..rest.find('{').expect("body")];
        let result = rust_to_c(tail.trim().strip_prefix("->").expect("return type"));
        functions.insert(name, Signature { result, params });
    }
    functions
}

#[test]
fn every_exported_function_matches_its_prototype() {
    let header = header_functions();
    let rust = rust_functions();
    assert_eq!(header.len(), 10, "{header:#?}");
    assert_eq!(header, rust);
}

struct CField {
    name: String,
    c_type: String,
    count: usize,
}

fn header_structs() -> BTreeMap<String, Vec<CField>> {
    let text = header();
    let mut structs = BTreeMap::new();
    let mut rest = text.as_str();
    while let Some(start) = rest.find("typedef struct ") {
        let after = &rest[start + "typedef struct ".len()..];
        let open = after.find('{').expect("struct body");
        let name = after[..open].trim().to_owned();
        let close = after.find('}').expect("struct end");
        let fields = after[open + 1..close]
            .split(';')
            .map(str::trim)
            .filter(|field| !field.is_empty())
            .map(|field| {
                let (declaration, count) = match field.split_once('[') {
                    Some((declaration, count)) => (
                        declaration,
                        count
                            .trim_end_matches(']')
                            .trim()
                            .parse()
                            .expect("array length"),
                    ),
                    None => (field, 1),
                };
                let split = declaration.rfind([' ', '*']).expect("typed field");
                CField {
                    name: declaration[split + 1..].trim().to_owned(),
                    c_type: normalize(&declaration[..=split]),
                    count,
                }
            })
            .collect();
        structs.insert(name, fields);
        rest = &after[close..];
    }
    structs
}

/// `(size, alignment)` of a C field type under the platform's natural layout.
fn c_size_align(c_type: &str, layouts: &BTreeMap<String, (usize, usize)>) -> (usize, usize) {
    if c_type.ends_with('*') {
        return (size_of::<usize>(), size_of::<usize>());
    }
    match c_type {
        "uint32_t" | "int32_t" | "float" => (4, 4),
        "uint64_t" | "int64_t" => (8, 8),
        "uintptr_t" => (size_of::<usize>(), size_of::<usize>()),
        other => *layouts
            .get(other)
            .unwrap_or_else(|| panic!("unknown C type {other}")),
    }
}

fn round_up(value: usize, alignment: usize) -> usize {
    value.div_ceil(alignment) * alignment
}

/// Field offsets and the total size of every header struct, laid out as a C compiler would.
fn c_layouts() -> BTreeMap<String, (usize, Vec<(String, usize)>)> {
    let mut size_align = BTreeMap::new();
    let mut result = BTreeMap::new();
    let structs = header_structs();
    // Nested structs are declared before their users, so dependency order is declaration order.
    for name in [
        "FlnUtf8",
        "FlnOneEuroParams",
        "FlnSessionConfig",
        "FlnObservation",
        "FlnSubmitResult",
        "FlnSnapshot",
        "FlnCapabilities",
    ] {
        let fields = &structs[name];
        let mut offset = 0;
        let mut alignment = 1;
        let mut offsets = Vec::new();
        for field in fields {
            let (size, align) = c_size_align(&field.c_type, &size_align);
            offset = round_up(offset, align);
            offsets.push((field.name.clone(), offset));
            offset += size * field.count;
            alignment = alignment.max(align);
        }
        let size = round_up(offset, alignment);
        size_align.insert(name.to_owned(), (size, alignment));
        result.insert(name.to_owned(), (size, offsets));
    }
    assert_eq!(
        result.len(),
        structs.len(),
        "a header struct is not checked"
    );
    result
}

macro_rules! rust_layout {
    ($type:ident { $($field:ident),* $(,)? }) => {
        (
            stringify!($type).to_owned(),
            (
                size_of::<$type>(),
                vec![$((stringify!($field).to_owned(), offset_of!($type, $field))),*],
            ),
        )
    };
}

#[test]
fn every_struct_matches_in_field_order_offset_and_size() {
    let rust: BTreeMap<String, (usize, Vec<(String, usize)>)> = BTreeMap::from([
        rust_layout!(FlnUtf8 { ptr, len }),
        rust_layout!(FlnOneEuroParams {
            min_cutoff_hz,
            beta,
            d_cutoff_hz,
            prediction_ms
        }),
        rust_layout!(FlnSessionConfig {
            struct_size,
            abi_version,
            configuration_id,
            mode,
            temporal_algorithm,
            one_euro,
            categories,
            reset_gap_ms,
        }),
        rust_layout!(FlnObservation {
            struct_size,
            schema_version,
            observation_sequence,
            timestamp_ms,
            result_timestamp_ms,
            timestamp_domain,
            flags,
            source_session_id,
            source_configuration_id,
            epoch_id,
            processing_revision,
            is_tracking,
            head_space,
            present_mask,
            blend_shapes,
            blend_shapes_len,
            head_pose,
            head_matrix,
            matrix_layout,
            reserved0,
        }),
        rust_layout!(FlnSubmitResult {
            struct_size,
            frame_status,
            rejection,
            published,
            session_generation,
            snapshot_sequence,
        }),
        rust_layout!(FlnSnapshot {
            struct_size,
            schema_version,
            session_generation,
            snapshot_sequence,
            observation_sequence,
            timestamp_ms,
            result_timestamp_ms,
            source_epoch_id,
            source_processing_revision,
            unread_replaced,
            rejected_frames,
            timestamp_domain,
            frame_status,
            flags,
            processing_mode,
            temporal_algorithm,
            published_plane,
            processed_applied,
            head_space,
            matrix_layout,
            reserved0,
            raw_present_mask,
            processed_present_mask,
            published_present_mask,
            raw,
            processed,
            published,
            head_pose,
            head_matrix,
        }),
        rust_layout!(FlnCapabilities {
            struct_size,
            abi_version,
            observation_schema,
            snapshot_schema,
            channel_count,
            head_pose_len,
            head_matrix_len,
            max_sessions,
            supported_features,
            unsupported_features,
        }),
    ]);
    let c = c_layouts();
    for (name, (size, fields)) in &rust {
        let (c_size, c_fields) = &c[name];
        assert_eq!(
            c_fields, fields,
            "{name}: header field names/offsets differ from Rust"
        );
        assert_eq!(c_size, size, "{name}: header size differs from Rust");
    }
    assert_eq!(rust.len(), c.len());
    // Pinned sizes on 64-bit targets; a change here is an ABI break and needs FLN_ABI_VERSION + 1.
    if size_of::<usize>() == 8 {
        assert_eq!(size_of::<FlnSessionConfig>(), 152);
        assert_eq!(size_of::<FlnObservation>(), 216);
        assert_eq!(size_of::<FlnSubmitResult>(), 32);
        assert_eq!(size_of::<FlnSnapshot>(), 856);
        assert_eq!(size_of::<FlnCapabilities>(), 48);
    }
}
