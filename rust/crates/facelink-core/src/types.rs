//! Sparse input, configuration and outcome types shared by the core modules.

use std::collections::BTreeMap;

use crate::calibration::FrozenProfile;
use crate::channel::Channel;

/// Sparse coefficients keyed by channel; an absent key means the channel was not observed.
pub type ObservedChannels = BTreeMap<Channel, f32>;

/// Identity of the tracking source a frame came from.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SourceContext {
    pub session_id: String,
    pub epoch_id: u64,
    pub processing_revision: u64,
    pub source_configuration_id: String,
}

/// One normalized landmark position; `x` and `y` are fractions of the source image.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Landmark {
    pub x: f32,
    pub y: f32,
}

/// Landmarks and the source image size an image-based estimator reported with one observation.
#[derive(Clone, Debug, PartialEq)]
pub struct ImageObservation {
    pub landmarks: Vec<Landmark>,
    pub width: u32,
    pub height: u32,
}

/// The image-based estimator every frame of a session comes from. `None` fields are unknown.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ImageEstimator {
    pub model_sha256: Option<String>,
    pub mirrored_before_inference: Option<bool>,
    pub input_width: u32,
    pub input_height: u32,
}

impl ImageEstimator {
    /// Whether `image` carries exactly the input size this estimator declares.
    pub fn geometry_matches(&self, image: &ImageObservation) -> bool {
        image.width == self.input_width && image.height == self.input_height
    }
}

#[derive(Clone, Debug)]
pub struct ObservationFrame {
    pub observation_sequence: u64,
    pub context: SourceContext,
    pub timestamp_ms: i64,
    pub is_tracking: bool,
    pub channels: ObservedChannels,
    /// `None` for coefficient-only input, which carries no landmarks and no image size.
    pub image: Option<ImageObservation>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct OneEuroParams {
    pub min_cutoff: f32,
    pub beta: f32,
    pub d_cutoff: f32,
    pub prediction_ms: f32,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CategoryParams {
    pub mouth: OneEuroParams,
    pub eye: OneEuroParams,
    pub brow: OneEuroParams,
    pub cheek: OneEuroParams,
    pub jaw: OneEuroParams,
    pub other: OneEuroParams,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TemporalAlgorithm {
    None,
    LegacyOneEuro,
    LegacyCategoryAware,
    TimestampCategoryV1,
}

impl TemporalAlgorithm {
    /// Stable identifier recorded in every processing receipt.
    pub fn id(self) -> &'static str {
        match self {
            TemporalAlgorithm::None => "none/v1",
            TemporalAlgorithm::LegacyOneEuro => "kotlin-one-euro-legacy/f6c4d084",
            TemporalAlgorithm::LegacyCategoryAware => "kotlin-category-aware-legacy/f6c4d084",
            TemporalAlgorithm::TimestampCategoryV1 => "timestamp-category-one-euro/v1",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TemporalConfig {
    pub algorithm: TemporalAlgorithm,
    pub one_euro: OneEuroParams,
    pub categories: CategoryParams,
    pub reset_gap_ms: i64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProcessingMode {
    Baseline,
    Shadow,
    Selected,
}

impl ProcessingMode {
    pub fn name(self) -> &'static str {
        match self {
            ProcessingMode::Baseline => "BASELINE",
            ProcessingMode::Shadow => "SHADOW",
            ProcessingMode::Selected => "SELECTED",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RouteMode {
    Replace,
    MaxWithEstimator,
    WeightedWithEstimator,
}

impl RouteMode {
    pub fn name(self) -> &'static str {
        match self {
            RouteMode::Replace => "REPLACE",
            RouteMode::MaxWithEstimator => "MAX_WITH_ESTIMATOR",
            RouteMode::WeightedWithEstimator => "WEIGHTED_WITH_ESTIMATOR",
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Route {
    pub producer_id: String,
    pub mode: RouteMode,
    pub alternative_weight: f32,
}

/// The enrollment context a profile is fitted for and later bound to.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProfileBinding {
    pub profile_tag: String,
    pub enrollment_binding: String,
    pub preprocessing_id: String,
    pub context: SourceContext,
}

#[derive(Clone, Debug)]
pub struct CoreConfig {
    pub configuration_id: String,
    /// `None` for a coefficient-only session; otherwise every tracked frame must match its input size.
    pub image_estimator: Option<ImageEstimator>,
    pub mode: ProcessingMode,
    pub temporal: TemporalConfig,
    pub routes: BTreeMap<Channel, Route>,
    pub profile: Option<FrozenProfile>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Status {
    Accepted,
    NoFace,
    RejectedInput,
}

impl Status {
    pub fn name(self) -> &'static str {
        match self {
            Status::Accepted => "ACCEPTED",
            Status::NoFace => "NO_FACE",
            Status::RejectedInput => "REJECTED_INPUT",
        }
    }
}

/// Rejections reachable from the coefficient-only and landmark subsets, named as in the Kotlin processor.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Rejection {
    InvalidTimestamp,
    MalformedNoFace,
    NonFiniteInput,
    OutOfRangeInput,
    SourceSessionChanged,
    StaleContext,
    ContextMismatch,
    DuplicateInput,
    OutOfOrderInput,
    ProfileContextMismatch,
    InvalidGeometry,
}

impl Rejection {
    pub fn name(self) -> &'static str {
        match self {
            Rejection::InvalidTimestamp => "INVALID_TIMESTAMP",
            Rejection::MalformedNoFace => "MALFORMED_NO_FACE",
            Rejection::NonFiniteInput => "NON_FINITE_INPUT",
            Rejection::OutOfRangeInput => "OUT_OF_RANGE_INPUT",
            Rejection::SourceSessionChanged => "SOURCE_SESSION_CHANGED",
            Rejection::StaleContext => "STALE_CONTEXT",
            Rejection::ContextMismatch => "CONTEXT_MISMATCH",
            Rejection::DuplicateInput => "DUPLICATE_INPUT",
            Rejection::OutOfOrderInput => "OUT_OF_ORDER_INPUT",
            Rejection::ProfileContextMismatch => "PROFILE_CONTEXT_MISMATCH",
            Rejection::InvalidGeometry => "INVALID_GEOMETRY",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Readiness {
    Ready,
    Rejected,
    MissingInput,
}

impl Readiness {
    pub fn name(self) -> &'static str {
        match self {
            Readiness::Ready => "READY",
            Readiness::Rejected => "REJECTED",
            Readiness::MissingInput => "MISSING_INPUT",
        }
    }
}

/// One candidate producer's answer for a frame.
#[derive(Clone, Debug, PartialEq)]
pub struct Alternative {
    pub producer_id: String,
    pub implementation_revision: &'static str,
    pub semantic_id: String,
    pub proposed_target: Channel,
    pub value: Option<f32>,
    pub readiness: Readiness,
    pub reason: Option<&'static str>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SelectionSource {
    Estimator,
    Alternative,
    Absent,
}

impl SelectionSource {
    pub fn name(self) -> &'static str {
        match self {
            SelectionSource::Estimator => "ESTIMATOR",
            SelectionSource::Alternative => "ALTERNATIVE",
            SelectionSource::Absent => "ABSENT",
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct SelectionProvenance {
    pub source: SelectionSource,
    pub producer_id: Option<String>,
    pub mode: Option<RouteMode>,
    pub reason: Option<&'static str>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct ProcessingReceipt {
    pub configuration_id: String,
    pub mode: ProcessingMode,
    pub temporal_algorithm_id: &'static str,
    pub profile_tag: Option<String>,
    pub source_processing_revision: Option<u64>,
    pub dynamics_reset: bool,
}

/// Everything the processor decided about one input frame.
#[derive(Clone, Debug)]
pub struct FrameOutcome {
    pub observation_sequence: u64,
    pub input_context: SourceContext,
    pub timestamp_ms: i64,
    pub status: Status,
    pub rejection: Option<Rejection>,
    pub estimator: ObservedChannels,
    pub alternatives: Option<Vec<Alternative>>,
    pub selected: Option<ObservedChannels>,
    pub selection_provenance: Option<BTreeMap<Channel, SelectionProvenance>>,
    pub trial: Option<ObservedChannels>,
    pub published: Option<ObservedChannels>,
    pub receipt: ProcessingReceipt,
}
