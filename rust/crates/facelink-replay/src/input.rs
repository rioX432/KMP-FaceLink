//! Strict reader for `facelink-observation-replay/1`.
//!
//! Every object must carry exactly the contract keys; anything else is an error, and an error
//! anywhere means the whole input is rejected before any output exists.

use std::collections::{BTreeMap, HashMap};

use facelink_core::calibration::{
    fit_profile, CalibrationSample, CalibrationSetup, CalibrationSource,
};
use facelink_core::{CategoryParams, OneEuroParams};
use facelink_core::{
    Channel, CoreConfig, ImageEstimator, ImageObservation, Landmark, ObservationFrame,
    ObservedChannels, ProcessingMode, ProfileBinding, Route, RouteMode, SourceContext,
    TemporalAlgorithm, TemporalConfig,
};

use crate::json::{self, Value};

const SCHEMA_VERSION: &str = "facelink-observation-replay/1";
const INPUT_KIND: &str = "COEFFICIENT_ONLY_SYNTHETIC";
const LANDMARK_INPUT_KIND: &str = "LANDMARK_SYNTHETIC";
const MAX_DECIMAL_DIGITS: usize = 20;
const MAX_LANDMARKS: usize = 1000;
const LANDMARK_COORDINATE_BOUND: f64 = 1000.0;
const SHA256_HEX_LEN: usize = 64;

pub struct ReplayHeader {
    pub fixture_id: String,
    pub run_id: String,
    pub config: CoreConfig,
}

impl ReplayHeader {
    /// Whether frames carry landmarks and image size (`LANDMARK_SYNTHETIC`).
    pub fn is_landmark_input(&self) -> bool {
        self.config.image_estimator.is_some()
    }
}

pub struct Replay {
    pub header: ReplayHeader,
    pub frames: Vec<ObservationFrame>,
}

#[derive(Debug, PartialEq, Eq)]
pub struct InputError(pub String);

impl std::fmt::Display for InputError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}

impl std::error::Error for InputError {}

pub(crate) type Parsed<T> = Result<T, String>;
pub(crate) type Members<'a> = HashMap<&'a str, &'a Value>;

pub fn parse_replay(bytes: &[u8]) -> Result<Replay, InputError> {
    let text = std::str::from_utf8(bytes)
        .map_err(|error| InputError(format!("input is not valid UTF-8: {error}")))?;
    if text.trim().is_empty() {
        return Err(InputError("input is empty".into()));
    }
    let mut lines: Vec<&str> = text.split('\n').collect();
    if lines.last() == Some(&"") {
        lines.pop();
    }
    let mut header: Option<ReplayHeader> = None;
    let mut frames: Vec<ObservationFrame> = Vec::new();
    for (index, line) in lines.iter().enumerate() {
        let number = index + 1;
        let located = |message: String| InputError(format!("line {number}: {message}"));
        if line.trim().is_empty() {
            return Err(located("blank line".into()));
        }
        let record = json::parse(line).map_err(|error| located(error.to_string()))?;
        match &header {
            None => header = Some(parse_header(&record).map_err(located)?),
            Some(parsed) => frames.push(
                parse_frame(
                    &record,
                    frames.len() as u64 + 1,
                    parsed.config.image_estimator.as_ref(),
                )
                .map_err(located)?,
            ),
        }
    }
    match header {
        Some(header) if !frames.is_empty() => Ok(Replay { header, frames }),
        _ => Err(InputError(
            "input needs a header followed by at least one frame".into(),
        )),
    }
}

fn parse_header(value: &Value) -> Parsed<ReplayHeader> {
    let landmark_input = matches!(
        value,
        Value::Object(entries)
            if entries.iter().any(|(key, kind)| {
                key == "input_kind" && matches!(kind, Value::Str(text) if text == LANDMARK_INPUT_KIND)
            })
    );
    let mut keys = vec![
        "kind",
        "schema_version",
        "fixture_id",
        "run_id",
        "synthetic",
        "input_kind",
        "source_clock_id",
        "processing",
    ];
    if landmark_input {
        keys.push("estimator");
    }
    let members = object(value, "header", &keys)?;
    expect_literal(members["kind"], "header.kind", "header")?;
    expect_literal(
        members["schema_version"],
        "header.schema_version",
        SCHEMA_VERSION,
    )?;
    if !matches!(members["synthetic"], Value::Bool(true)) {
        return Err("header.synthetic: must be true".into());
    }
    choice(
        members["input_kind"],
        "header.input_kind",
        &[INPUT_KIND, LANDMARK_INPUT_KIND],
    )?;
    string(members["source_clock_id"], "header.source_clock_id")?;
    let image_estimator = if landmark_input {
        Some(parse_estimator(members["estimator"], "header.estimator")?)
    } else {
        None
    };
    Ok(ReplayHeader {
        fixture_id: string(members["fixture_id"], "header.fixture_id")?,
        run_id: string(members["run_id"], "header.run_id")?,
        config: parse_processing(members["processing"], "header.processing", image_estimator)?,
    })
}

fn parse_estimator(value: &Value, path: &str) -> Parsed<ImageEstimator> {
    let members = object(
        value,
        path,
        &[
            "family",
            "model_sha256",
            "mirrored_before_inference",
            "input_width",
            "input_height",
        ],
    )?;
    expect_literal(members["family"], &format!("{path}.family"), "MEDIAPIPE")?;
    let model_sha256 = match members["model_sha256"] {
        Value::Null => None,
        Value::Str(hash)
            if hash.len() == SHA256_HEX_LEN
                && hash
                    .bytes()
                    .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte)) =>
        {
            Some(hash.clone())
        }
        _ => {
            return Err(format!(
                "{path}.model_sha256: expected null or 64 lowercase hex digits"
            ))
        }
    };
    let mirrored_before_inference = match members["mirrored_before_inference"] {
        Value::Null => None,
        Value::Bool(mirrored) => Some(*mirrored),
        _ => {
            return Err(format!(
                "{path}.mirrored_before_inference: expected null or a boolean"
            ))
        }
    };
    Ok(ImageEstimator {
        model_sha256,
        mirrored_before_inference,
        input_width: image_side(members["input_width"], &format!("{path}.input_width"))?,
        input_height: image_side(members["input_height"], &format!("{path}.input_height"))?,
    })
}

fn parse_processing(
    value: &Value,
    path: &str,
    image_estimator: Option<ImageEstimator>,
) -> Parsed<CoreConfig> {
    let members = object(
        value,
        path,
        &[
            "configuration_id",
            "mode",
            "temporal",
            "selection_routes",
            "calibration",
        ],
    )?;
    let configuration_id = nonblank(
        members["configuration_id"],
        &format!("{path}.configuration_id"),
    )?;
    let mode = match choice(
        members["mode"],
        &format!("{path}.mode"),
        &["BASELINE", "SHADOW", "SELECTED"],
    )? {
        "BASELINE" => ProcessingMode::Baseline,
        "SHADOW" => ProcessingMode::Shadow,
        _ => ProcessingMode::Selected,
    };
    let temporal = parse_temporal(members["temporal"], &format!("{path}.temporal"))?;
    let routes = parse_routes(
        members["selection_routes"],
        &format!("{path}.selection_routes"),
    )?;
    let calibration_path = format!("{path}.calibration");
    let activation_channels = match members["calibration"] {
        Value::Null => None,
        calibration => Some(calibration),
    };
    if !routes.is_empty() && activation_channels.is_none() {
        return Err(format!(
            "{path}.selection_routes: routes require a calibration header"
        ));
    }
    let profile = match activation_channels {
        None => None,
        Some(calibration) => Some(parse_calibration(
            calibration,
            &calibration_path,
            &routes,
            image_estimator.as_ref(),
        )?),
    };
    Ok(CoreConfig {
        configuration_id,
        image_estimator,
        mode,
        temporal,
        routes,
        profile,
    })
}

fn parse_temporal(value: &Value, path: &str) -> Parsed<TemporalConfig> {
    let members = object(
        value,
        path,
        &["algorithm", "one_euro", "categories", "reset_gap_ms"],
    )?;
    let algorithm = match choice(
        members["algorithm"],
        &format!("{path}.algorithm"),
        &[
            "NONE",
            "LEGACY_ONE_EURO",
            "LEGACY_CATEGORY_AWARE",
            "TIMESTAMP_CATEGORY_V1",
        ],
    )? {
        "NONE" => TemporalAlgorithm::None,
        "LEGACY_ONE_EURO" => TemporalAlgorithm::LegacyOneEuro,
        "LEGACY_CATEGORY_AWARE" => TemporalAlgorithm::LegacyCategoryAware,
        _ => TemporalAlgorithm::TimestampCategoryV1,
    };
    let one_euro = parse_params(members["one_euro"], &format!("{path}.one_euro"))?;
    let category_path = format!("{path}.categories");
    let categories = object(
        members["categories"],
        &category_path,
        &["mouth", "eye", "brow", "cheek", "jaw", "other"],
    )?;
    let category = |name: &str| parse_params(categories[name], &format!("{category_path}.{name}"));
    let categories = CategoryParams {
        mouth: category("mouth")?,
        eye: category("eye")?,
        brow: category("brow")?,
        cheek: category("cheek")?,
        jaw: category("jaw")?,
        other: category("other")?,
    };
    let reset_gap_ms = decimal_i64(members["reset_gap_ms"], &format!("{path}.reset_gap_ms"))?;
    if reset_gap_ms <= 0 {
        return Err(format!("{path}.reset_gap_ms: must be positive"));
    }
    if algorithm == TemporalAlgorithm::TimestampCategoryV1 {
        let all = [
            categories.mouth,
            categories.eye,
            categories.brow,
            categories.cheek,
            categories.jaw,
            categories.other,
        ];
        if all.iter().any(|params| params.prediction_ms != 0.0) {
            return Err(format!("{path}.categories: TIMESTAMP_CATEGORY_V1 requires prediction_ms 0 in every category"));
        }
    }
    Ok(TemporalConfig {
        algorithm,
        one_euro,
        categories,
        reset_gap_ms,
    })
}

pub(crate) fn parse_params(value: &Value, path: &str) -> Parsed<OneEuroParams> {
    let members = object(
        value,
        path,
        &["min_cutoff_hz", "beta", "d_cutoff_hz", "prediction_ms"],
    )?;
    Ok(OneEuroParams {
        min_cutoff: number(
            members["min_cutoff_hz"],
            &format!("{path}.min_cutoff_hz"),
            Bound::Above(0.0),
            None,
        )?,
        beta: number(
            members["beta"],
            &format!("{path}.beta"),
            Bound::AtLeast(0.0),
            None,
        )?,
        d_cutoff: number(
            members["d_cutoff_hz"],
            &format!("{path}.d_cutoff_hz"),
            Bound::Above(0.0),
            None,
        )?,
        prediction_ms: number(
            members["prediction_ms"],
            &format!("{path}.prediction_ms"),
            Bound::AtLeast(0.0),
            None,
        )?,
    })
}

fn parse_routes(value: &Value, path: &str) -> Parsed<BTreeMap<Channel, Route>> {
    let Value::Object(entries) = value else {
        return Err(format!("{path}: expected an object"));
    };
    let mut routes = BTreeMap::new();
    for (target, route) in entries {
        let channel = Channel::from_name(target)
            .ok_or_else(|| format!("{path}: unknown channel '{target}'"))?;
        let route_path = format!("{path}.{target}");
        let members = object(
            route,
            &route_path,
            &["producer_id", "mode", "alternative_weight"],
        )?;
        let mode = match choice(
            members["mode"],
            &format!("{route_path}.mode"),
            &["REPLACE", "MAX_WITH_ESTIMATOR", "WEIGHTED_WITH_ESTIMATOR"],
        )? {
            "REPLACE" => RouteMode::Replace,
            "MAX_WITH_ESTIMATOR" => RouteMode::MaxWithEstimator,
            _ => RouteMode::WeightedWithEstimator,
        };
        routes.insert(
            channel,
            Route {
                producer_id: string(members["producer_id"], &format!("{route_path}.producer_id"))?,
                mode,
                alternative_weight: number(
                    members["alternative_weight"],
                    &format!("{route_path}.alternative_weight"),
                    Bound::AtLeast(0.0),
                    Some(1.0),
                )?,
            },
        );
    }
    Ok(routes)
}

fn parse_calibration(
    value: &Value,
    path: &str,
    routes: &BTreeMap<Channel, Route>,
    image_estimator: Option<&ImageEstimator>,
) -> Parsed<facelink_core::FrozenProfile> {
    let mut keys = vec![
        "profile_tag",
        "binding",
        "enrollment_binding",
        "preprocessing_id",
        "expires_at_ms",
        "neutral_take",
        "activation_takes",
    ];
    if image_estimator.is_some() {
        keys.push("source");
    }
    let members = object(value, path, &keys)?;
    let source = if image_estimator.is_some() {
        match choice(
            members["source"],
            &format!("{path}.source"),
            &["ESTIMATOR", "MEDIAPIPE_APERTURE"],
        )? {
            "ESTIMATOR" => CalibrationSource::Estimator,
            _ => CalibrationSource::MediaPipeAperture,
        }
    } else {
        CalibrationSource::Estimator
    };
    let binding = ProfileBinding {
        profile_tag: nonblank(members["profile_tag"], &format!("{path}.profile_tag"))?,
        enrollment_binding: nonblank(
            members["enrollment_binding"],
            &format!("{path}.enrollment_binding"),
        )?,
        preprocessing_id: nonblank(
            members["preprocessing_id"],
            &format!("{path}.preprocessing_id"),
        )?,
        context: parse_context(members["binding"], &format!("{path}.binding"))?,
    };
    let expires_at_ms = decimal_i64(members["expires_at_ms"], &format!("{path}.expires_at_ms"))?;
    let neutral = parse_samples(
        members["neutral_take"],
        &format!("{path}.neutral_take"),
        image_estimator,
    )?;
    let takes_path = format!("{path}.activation_takes");
    let Value::Object(takes) = members["activation_takes"] else {
        return Err(format!("{takes_path}: expected a non-empty object"));
    };
    if takes.is_empty() {
        return Err(format!("{takes_path}: expected a non-empty object"));
    }
    let mut activation = BTreeMap::new();
    for (name, samples) in takes {
        let channel = Channel::from_name(name)
            .ok_or_else(|| format!("{takes_path}: unknown channel '{name}'"))?;
        activation.insert(
            channel,
            parse_samples(samples, &format!("{takes_path}.{name}"), image_estimator)?,
        );
    }
    if let Some(unavailable) = routes
        .keys()
        .find(|target| !activation.contains_key(target))
    {
        return Err(format!(
            "header.processing.selection_routes: '{}' has no activation take to fit",
            unavailable.name()
        ));
    }
    let setup = CalibrationSetup {
        binding,
        source,
        image_estimator: image_estimator.cloned(),
    };
    fit_profile(setup, &neutral, &activation, expires_at_ms)
        .map_err(|error| format!("{path}: {error}"))?
        .ok_or_else(|| format!("{path}: calibration produced no usable channel"))
}

/// Enrollment samples of a landmark replay carry landmarks and use the header input size.
fn parse_samples(
    value: &Value,
    path: &str,
    image_estimator: Option<&ImageEstimator>,
) -> Parsed<Vec<CalibrationSample>> {
    let Value::Array(items) = value else {
        return Err(format!("{path}: expected a non-empty array"));
    };
    if items.is_empty() {
        return Err(format!("{path}: expected a non-empty array"));
    }
    items
        .iter()
        .enumerate()
        .map(|(index, item)| {
            let sample_path = format!("{path}[{index}]");
            let keys: &[&str] = if image_estimator.is_some() {
                &["timestamp_ms", "values", "landmarks"]
            } else {
                &["timestamp_ms", "values"]
            };
            let members = object(item, &sample_path, keys)?;
            let image = match image_estimator {
                None => None,
                Some(estimator) => Some(ImageObservation {
                    landmarks: parse_landmarks(
                        members["landmarks"],
                        &format!("{sample_path}.landmarks"),
                    )?,
                    width: estimator.input_width,
                    height: estimator.input_height,
                }),
            };
            Ok(CalibrationSample {
                timestamp_ms: decimal_i64(
                    members["timestamp_ms"],
                    &format!("{sample_path}.timestamp_ms"),
                )?,
                values: parse_shapes(members["values"], &format!("{sample_path}.values"))?,
                image,
            })
        })
        .collect()
}

fn parse_context(value: &Value, path: &str) -> Parsed<SourceContext> {
    let members = object(
        value,
        path,
        &[
            "source_session_id",
            "epoch_id",
            "source_processing_revision",
            "source_configuration_id",
        ],
    )?;
    Ok(SourceContext {
        session_id: nonblank(
            members["source_session_id"],
            &format!("{path}.source_session_id"),
        )?,
        epoch_id: decimal_u64(members["epoch_id"], &format!("{path}.epoch_id"))?,
        processing_revision: decimal_u64(
            members["source_processing_revision"],
            &format!("{path}.source_processing_revision"),
        )?,
        source_configuration_id: string(
            members["source_configuration_id"],
            &format!("{path}.source_configuration_id"),
        )?,
    })
}

fn parse_frame(
    value: &Value,
    expected_sequence: u64,
    image_estimator: Option<&ImageEstimator>,
) -> Parsed<ObservationFrame> {
    let mut keys = vec![
        "kind",
        "observation_sequence",
        "context",
        "timestamp_ms",
        "is_tracking",
        "blend_shapes",
    ];
    if image_estimator.is_some() {
        keys.extend(["landmarks", "source_image_width", "source_image_height"]);
    }
    let members = object(value, "frame", &keys)?;
    expect_literal(members["kind"], "frame.kind", "frame")?;
    let sequence = decimal_u64(
        members["observation_sequence"],
        "frame.observation_sequence",
    )?;
    if sequence != expected_sequence {
        return Err(format!(
            "frame.observation_sequence: expected {expected_sequence}, found {sequence}"
        ));
    }
    let Value::Bool(is_tracking) = members["is_tracking"] else {
        return Err("frame.is_tracking: expected a boolean".into());
    };
    let image = match image_estimator {
        None => None,
        Some(_) => Some(ImageObservation {
            landmarks: parse_landmarks(members["landmarks"], "frame.landmarks")?,
            width: image_side(members["source_image_width"], "frame.source_image_width")?,
            height: image_side(members["source_image_height"], "frame.source_image_height")?,
        }),
    };
    Ok(ObservationFrame {
        observation_sequence: sequence,
        context: parse_context(members["context"], "frame.context")?,
        timestamp_ms: decimal_i64(members["timestamp_ms"], "frame.timestamp_ms")?,
        is_tracking: *is_tracking,
        channels: parse_shapes(members["blend_shapes"], "frame.blend_shapes")?,
        image,
    })
}

fn parse_landmarks(value: &Value, path: &str) -> Parsed<Vec<Landmark>> {
    let Value::Array(points) = value else {
        return Err(format!("{path}: expected an array"));
    };
    if points.len() > MAX_LANDMARKS {
        return Err(format!("{path}: more than {MAX_LANDMARKS} landmarks"));
    }
    points
        .iter()
        .enumerate()
        .map(|(index, point)| {
            let point_path = format!("{path}[{index}]");
            let Value::Array(xy) = point else {
                return Err(format!("{point_path}: expected an [x, y] pair"));
            };
            let [x, y] = xy.as_slice() else {
                return Err(format!("{point_path}: expected an [x, y] pair"));
            };
            let coordinate = |value: &Value, axis: &str| {
                number(
                    value,
                    &format!("{point_path}.{axis}"),
                    Bound::AtLeast(-LANDMARK_COORDINATE_BOUND),
                    Some(LANDMARK_COORDINATE_BOUND),
                )
            };
            Ok(Landmark {
                x: coordinate(x, "x")?,
                y: coordinate(y, "y")?,
            })
        })
        .collect()
}

/// A positive Int32 image side, written as a canonical decimal string.
fn image_side(value: &Value, path: &str) -> Parsed<u32> {
    let side = decimal_u64(value, path)?;
    if side == 0 || side > i32::MAX as u64 {
        return Err(format!("{path}: must be a positive Int32"));
    }
    Ok(side as u32)
}

pub(crate) fn parse_shapes(value: &Value, path: &str) -> Parsed<ObservedChannels> {
    let Value::Object(entries) = value else {
        return Err(format!("{path}: expected an object"));
    };
    let mut channels = ObservedChannels::new();
    for (name, coefficient) in entries {
        let channel =
            Channel::from_name(name).ok_or_else(|| format!("{path}: unknown channel '{name}'"))?;
        channels.insert(
            channel,
            number(
                coefficient,
                &format!("{path}.{name}"),
                Bound::AtLeast(0.0),
                Some(1.0),
            )?,
        );
    }
    Ok(channels)
}

pub(crate) fn object<'a>(value: &'a Value, path: &str, keys: &[&str]) -> Parsed<Members<'a>> {
    let Value::Object(entries) = value else {
        return Err(format!("{path}: expected an object"));
    };
    let members: Members = entries
        .iter()
        .map(|(key, member)| (key.as_str(), member))
        .collect();
    if let Some(missing) = keys.iter().find(|key| !members.contains_key(*key)) {
        return Err(format!("{path}: missing key '{missing}'"));
    }
    if let Some((unknown, _)) = entries
        .iter()
        .find(|(key, _)| !keys.contains(&key.as_str()))
    {
        return Err(format!("{path}: unknown key '{unknown}'"));
    }
    Ok(members)
}

pub(crate) fn string(value: &Value, path: &str) -> Parsed<String> {
    match value {
        Value::Str(text) if !text.is_empty() => Ok(text.clone()),
        _ => Err(format!("{path}: expected a non-empty string")),
    }
}

/// Identifiers the Kotlin runner refuses to construct when blank.
fn nonblank(value: &Value, path: &str) -> Parsed<String> {
    let text = string(value, path)?;
    if text.trim().is_empty() {
        return Err(format!("{path}: must not be blank"));
    }
    Ok(text)
}

pub(crate) fn expect_literal(value: &Value, path: &str, expected: &str) -> Parsed<()> {
    match value {
        Value::Str(text) if text == expected => Ok(()),
        _ => Err(format!("{path}: must be '{expected}'")),
    }
}

pub(crate) fn choice<'a>(value: &Value, path: &str, allowed: &[&'a str]) -> Parsed<&'a str> {
    match value {
        Value::Str(text) => allowed
            .iter()
            .find(|candidate| **candidate == text.as_str())
            .copied()
            .ok_or_else(|| format!("{path}: '{text}' is not one of {allowed:?}")),
        _ => Err(format!("{path}: expected one of {allowed:?}")),
    }
}

pub(crate) enum Bound {
    AtLeast(f64),
    Above(f64),
}

/// Checks the range on the f64 reading of the token and returns the f32 the Kotlin runner would parse.
pub(crate) fn number(value: &Value, path: &str, low: Bound, high: Option<f64>) -> Parsed<f32> {
    let Value::Number(token) = value else {
        return Err(format!("{path}: expected a number"));
    };
    let wide: f64 = token
        .parse()
        .map_err(|_| format!("{path}: number is not representable"))?;
    if !wide.is_finite() {
        return Err(format!("{path}: number is not finite"));
    }
    let below = match low {
        Bound::AtLeast(limit) => wide < limit,
        Bound::Above(limit) => wide <= limit,
    };
    if below {
        return Err(format!("{path}: {token} is below the allowed minimum"));
    }
    if high.is_some_and(|limit| wide > limit) {
        return Err(format!("{path}: {token} is above the allowed maximum"));
    }
    let narrow: f32 = token
        .parse()
        .map_err(|_| format!("{path}: number is not representable"))?;
    if !narrow.is_finite() {
        return Err(format!("{path}: number does not fit a 32-bit float"));
    }
    Ok(narrow)
}

pub(crate) fn decimal_text<'a>(value: &'a Value, path: &str) -> Parsed<&'a str> {
    let Value::Str(text) = value else {
        return Err(format!("{path}: expected a decimal string"));
    };
    let canonical = !text.is_empty()
        && text.len() <= MAX_DECIMAL_DIGITS
        && text.bytes().all(|byte| byte.is_ascii_digit())
        && (text == "0" || !text.starts_with('0'));
    if canonical {
        Ok(text)
    } else {
        Err(format!("{path}: not a canonical nonnegative decimal"))
    }
}

pub(crate) fn decimal_u64(value: &Value, path: &str) -> Parsed<u64> {
    decimal_text(value, path)?
        .parse()
        .map_err(|_| format!("{path}: exceeds the UInt64 range"))
}

pub(crate) fn decimal_i64(value: &Value, path: &str) -> Parsed<i64> {
    decimal_text(value, path)?
        .parse()
        .map_err(|_| format!("{path}: exceeds the Int64 range"))
}
