//! Reader, runner and writer for the live-smoother contract:
//! `facelink-live-smoother-replay/1` in, `facelink-live-smoother-output/1` out.
//!
//! The input names one `SmoothingConfig` and lists `frame` and `reset` operations in order. Each
//! frame is passed to the smoother with its timestamp; each reset calls `reset()`. Nothing else
//! (tracking loss policy, calibration, selection) is involved, so this compares the smoothers alone.

use facelink_core::live_smoothing::{
    EmaParams, KalmanParams, LiveSmoother, LiveSmoothingConfig, LiveSmoothingError,
};
use facelink_core::{CategoryParams, ObservedChannels};

use crate::input::{
    choice, decimal_i64, decimal_text, decimal_u64, expect_literal, number, object, parse_params,
    parse_shapes, string, Bound, InputError, Parsed,
};
use crate::json::{self, Value};
use crate::output;

pub const SCHEMA_VERSION: &str = "facelink-live-smoother-replay/1";
pub const OUTPUT_SCHEMA: &str = "facelink-live-smoother-output/1";
const SMOOTHER_TYPES: [&str; 4] = ["EMA", "ONE_EURO", "CATEGORY_AWARE", "KALMAN"];
const CATEGORIES: [&str; 6] = ["mouth", "eye", "brow", "cheek", "jaw", "other"];

pub struct LiveHeader {
    pub fixture_id: String,
    pub run_id: String,
    pub config: LiveSmoothingConfig,
}

/// One operation on the smoother, in input order.
pub enum LiveOperation {
    Frame {
        sequence: u64,
        timestamp_ms: i64,
        channels: ObservedChannels,
    },
    Reset {
        sequence: u64,
    },
}

pub struct LiveReplay {
    pub header: LiveHeader,
    pub operations: Vec<LiveOperation>,
}

/// Whether the first line is a header that declares the live-smoother schema.
/// Anything else, including unparsable input, goes to the observation replay reader.
pub fn declares_live_schema(bytes: &[u8]) -> bool {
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
        key == "schema_version" && matches!(value, Value::Str(text) if text == SCHEMA_VERSION)
    })
}

pub fn parse_live(bytes: &[u8]) -> Result<LiveReplay, InputError> {
    let text = std::str::from_utf8(bytes)
        .map_err(|error| InputError(format!("input is not valid UTF-8: {error}")))?;
    let mut lines: Vec<&str> = text.split('\n').collect();
    if lines.last() == Some(&"") {
        lines.pop();
    }
    let mut header: Option<LiveHeader> = None;
    let mut operations: Vec<LiveOperation> = Vec::new();
    for (index, line) in lines.iter().enumerate() {
        let number = index + 1;
        let located = |message: String| InputError(format!("line {number}: {message}"));
        if line.trim().is_empty() {
            return Err(located("blank line".into()));
        }
        let record = json::parse(line).map_err(|error| located(error.to_string()))?;
        if header.is_none() {
            header = Some(parse_header(&record).map_err(located)?);
        } else {
            let expected = operations.len() as u64 + 1;
            operations.push(parse_operation(&record, expected).map_err(located)?);
        }
    }
    let has_frame = operations
        .iter()
        .any(|operation| matches!(operation, LiveOperation::Frame { .. }));
    match header {
        Some(header) if has_frame => Ok(LiveReplay { header, operations }),
        _ => Err(InputError(
            "input needs a header followed by at least one frame".into(),
        )),
    }
}

fn parse_header(value: &Value) -> Parsed<LiveHeader> {
    let members = object(
        value,
        "header",
        &[
            "kind",
            "schema_version",
            "fixture_id",
            "run_id",
            "synthetic",
            "smoothing",
        ],
    )?;
    expect_literal(members["kind"], "header.kind", "header")?;
    expect_literal(
        members["schema_version"],
        "header.schema_version",
        SCHEMA_VERSION,
    )?;
    if !matches!(members["synthetic"], Value::Bool(true)) {
        return Err("header.synthetic: must be true".into());
    }
    Ok(LiveHeader {
        fixture_id: string(members["fixture_id"], "header.fixture_id")?,
        run_id: string(members["run_id"], "header.run_id")?,
        config: parse_smoothing(members["smoothing"], "header.smoothing")?,
    })
}

fn parse_smoothing(value: &Value, path: &str) -> Parsed<LiveSmoothingConfig> {
    let Value::Object(entries) = value else {
        return Err(format!("{path}: expected an object"));
    };
    let declared = entries
        .iter()
        .find(|(key, _)| key == "type")
        .map(|(_, kind)| kind)
        .ok_or_else(|| format!("{path}: missing key 'type'"))?;
    let kind = choice(declared, &format!("{path}.type"), &SMOOTHER_TYPES)?;
    let field = |key: &str| format!("{path}.{key}");
    Ok(match kind {
        "EMA" => {
            let members = object(value, path, &["type", "alpha"])?;
            LiveSmoothingConfig::Ema(EmaParams {
                alpha: number(
                    members["alpha"],
                    &field("alpha"),
                    Bound::AtLeast(0.0),
                    Some(1.0),
                )?,
            })
        }
        "ONE_EURO" => {
            object(
                value,
                path,
                &[
                    "type",
                    "min_cutoff_hz",
                    "beta",
                    "d_cutoff_hz",
                    "prediction_ms",
                ],
            )?;
            // The parameter keys are those of the observation replay's `one_euro` object.
            let params: Vec<(String, Value)> = entries
                .iter()
                .filter(|(key, _)| key != "type")
                .cloned()
                .collect();
            LiveSmoothingConfig::OneEuro(parse_params(&Value::Object(params), path)?)
        }
        "CATEGORY_AWARE" => {
            let members = object(value, path, &["type", "categories"])?;
            let categories_path = field("categories");
            let categories = object(members["categories"], &categories_path, &CATEGORIES)?;
            let category =
                |name: &str| parse_params(categories[name], &format!("{categories_path}.{name}"));
            LiveSmoothingConfig::CategoryAware(CategoryParams {
                mouth: category("mouth")?,
                eye: category("eye")?,
                brow: category("brow")?,
                cheek: category("cheek")?,
                jaw: category("jaw")?,
                other: category("other")?,
            })
        }
        _ => {
            let members = object(
                value,
                path,
                &[
                    "type",
                    "process_noise",
                    "measurement_noise",
                    "prediction_frames",
                ],
            )?;
            let prediction_path = field("prediction_frames");
            let prediction_frames = decimal_text(members["prediction_frames"], &prediction_path)?
                .parse::<i32>()
                .map_err(|_| format!("{prediction_path}: exceeds the Int32 range"))?;
            LiveSmoothingConfig::Kalman(KalmanParams {
                process_noise: number(
                    members["process_noise"],
                    &field("process_noise"),
                    Bound::Above(0.0),
                    None,
                )?,
                measurement_noise: number(
                    members["measurement_noise"],
                    &field("measurement_noise"),
                    Bound::Above(0.0),
                    None,
                )?,
                prediction_frames,
            })
        }
    })
}

fn parse_operation(value: &Value, expected_sequence: u64) -> Parsed<LiveOperation> {
    let Value::Object(entries) = value else {
        return Err("record: expected an object".into());
    };
    let declared = entries
        .iter()
        .find(|(key, _)| key == "kind")
        .map(|(_, kind)| kind)
        .ok_or_else(|| "record: missing key 'kind'".to_string())?;
    let kind = choice(declared, "record.kind", &["frame", "reset"])?;
    let keys: &[&str] = if kind == "frame" {
        &["kind", "sequence", "timestamp_ms", "blend_shapes"]
    } else {
        &["kind", "sequence"]
    };
    let members = object(value, kind, keys)?;
    let sequence = decimal_u64(members["sequence"], &format!("{kind}.sequence"))?;
    if sequence != expected_sequence {
        return Err(format!(
            "{kind}.sequence: expected {expected_sequence}, found {sequence}"
        ));
    }
    if kind == "reset" {
        return Ok(LiveOperation::Reset { sequence });
    }
    Ok(LiveOperation::Frame {
        sequence,
        timestamp_ms: decimal_i64(members["timestamp_ms"], "frame.timestamp_ms")?,
        channels: parse_shapes(members["blend_shapes"], "frame.blend_shapes")?,
    })
}

/// Contract identifier of the Kotlin smoother each configuration mirrors.
pub fn smoother_id(config: &LiveSmoothingConfig) -> &'static str {
    match config {
        LiveSmoothingConfig::Ema(_) => "kotlin-live-ema",
        LiveSmoothingConfig::OneEuro(_) => "kotlin-live-one-euro",
        LiveSmoothingConfig::CategoryAware(_) => "kotlin-live-category-aware",
        LiveSmoothingConfig::Kalman(_) => "kotlin-live-kalman",
    }
}

/// Replays `replay` and returns the complete output file text.
pub fn run_live(
    replay: &LiveReplay,
    source_sha: &str,
    input_sha256: &str,
) -> Result<String, LiveSmoothingError> {
    let mut smoother = LiveSmoother::new(replay.header.config)?;
    let mut out = String::new();
    out.push_str("{\"kind\":\"header\",\"schema_version\":");
    output::string(&mut out, OUTPUT_SCHEMA);
    output::field(&mut out, "fixture_id", &replay.header.fixture_id);
    output::field(&mut out, "run_id", &replay.header.run_id);
    output::field(&mut out, "implementation", "rust");
    output::field(&mut out, "implementation_source_sha", source_sha);
    output::field(&mut out, "input_sha256", input_sha256);
    output::field(&mut out, "smoother_id", smoother_id(&replay.header.config));
    out.push_str("}\n");
    for operation in &replay.operations {
        match operation {
            LiveOperation::Frame {
                sequence,
                timestamp_ms,
                channels,
            } => {
                let smoothed = smoother.smooth(channels, *timestamp_ms);
                out.push_str("{\"kind\":\"frame\"");
                output::field(&mut out, "sequence", &sequence.to_string());
                output::field(&mut out, "timestamp_ms", &timestamp_ms.to_string());
                out.push_str(",\"smoothed\":");
                output::shapes(&mut out, &smoothed);
                out.push_str("}\n");
            }
            LiveOperation::Reset { sequence } => {
                smoother.reset();
                out.push_str("{\"kind\":\"reset\"");
                output::field(&mut out, "sequence", &sequence.to_string());
                out.push_str("}\n");
            }
        }
    }
    Ok(out)
}
