//! The single-writer tracking session: ordering, latching, calibration, selection and smoothing.

use std::fmt;

use crate::calibration::FrozenProfile;
use crate::one_euro_legacy::LegacyFilter;
use crate::one_euro_timestamp::TimestampFilter;
use crate::selection;
use crate::types::{
    CategoryParams, CoreConfig, FrameOutcome, ImageEstimator, ObservationFrame, ObservedChannels,
    OneEuroParams, ProcessingMode, ProcessingReceipt, Rejection, SourceContext, Status,
    TemporalAlgorithm, TemporalConfig,
};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ConfigError {
    BlankConfigurationId,
    BaselineWithProcessing,
    RoutesWithoutProfile,
    UnknownProducer(String),
    InvalidTemporal(&'static str),
}

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ConfigError::BlankConfigurationId => write!(f, "configuration_id must not be blank"),
            ConfigError::BaselineWithProcessing => {
                write!(
                    f,
                    "BASELINE requires temporal NONE, no calibration and no selection routes"
                )
            }
            ConfigError::RoutesWithoutProfile => {
                write!(f, "selection routes require a fitted calibration profile")
            }
            ConfigError::UnknownProducer(id) => write!(
                f,
                "route producer '{id}' is not a canonical alternative for its target"
            ),
            ConfigError::InvalidTemporal(reason) => {
                write!(f, "invalid temporal configuration: {reason}")
            }
        }
    }
}

impl std::error::Error for ConfigError {}

enum TemporalStage {
    Identity,
    Legacy(LegacyFilter),
    Timestamp(TimestampFilter),
}

impl TemporalStage {
    fn new(config: &TemporalConfig) -> Self {
        match config.algorithm {
            TemporalAlgorithm::None => TemporalStage::Identity,
            TemporalAlgorithm::LegacyOneEuro => {
                TemporalStage::Legacy(LegacyFilter::one_euro(config.one_euro))
            }
            TemporalAlgorithm::LegacyCategoryAware => {
                TemporalStage::Legacy(LegacyFilter::category_aware(config.categories))
            }
            TemporalAlgorithm::TimestampCategoryV1 => TemporalStage::Timestamp(
                TimestampFilter::new(config.categories, config.reset_gap_ms),
            ),
        }
    }

    fn reset(&mut self) {
        match self {
            TemporalStage::Identity => {}
            TemporalStage::Legacy(filter) => filter.reset(),
            TemporalStage::Timestamp(filter) => filter.reset(),
        }
    }

    fn smooth(&mut self, data: &ObservedChannels, timestamp_ms: i64) -> ObservedChannels {
        match self {
            TemporalStage::Identity => data.clone(),
            TemporalStage::Legacy(filter) => filter.smooth(data, timestamp_ms),
            TemporalStage::Timestamp(filter) => filter.smooth(data, timestamp_ms),
        }
    }
}

pub struct TrackingSession {
    config: CoreConfig,
    temporal: TemporalStage,
    /// Source of the last accepted tracked frame; kept across no-face frames.
    accepted_source: Option<SourceContext>,
    last_accepted_timestamp_ms: Option<i64>,
    /// Sticky rejection for a rebind; only a new session clears it.
    rebind_rejection: Option<Rejection>,
    /// `false` after a no-face frame or a reset, so the next tracked frame restarts dynamics.
    dynamics_active: bool,
}

impl TrackingSession {
    pub fn new(config: CoreConfig) -> Result<Self, ConfigError> {
        validate(&config)?;
        let temporal = TemporalStage::new(&config.temporal);
        Ok(TrackingSession {
            config,
            temporal,
            accepted_source: None,
            last_accepted_timestamp_ms: None,
            rebind_rejection: None,
            dynamics_active: false,
        })
    }

    /// Clears smoothing state. The source binding and any rebind latch are deliberately kept.
    pub fn reset_dynamics(&mut self) {
        self.temporal.reset();
        self.dynamics_active = false;
    }

    pub fn process(&mut self, frame: &ObservationFrame) -> FrameOutcome {
        if let Some(latched) = self.rebind_rejection {
            return self.rejected(frame, latched);
        }
        if frame.timestamp_ms < 0 {
            return self.rejected(frame, Rejection::InvalidTimestamp);
        }
        if let Some(rejection) = raw_guard(frame, self.config.image_estimator.as_ref()) {
            return self.rejected(frame, rejection);
        }
        if !frame.is_tracking {
            return self.process_no_face(frame);
        }
        self.process_tracked(frame)
    }

    fn process_no_face(&mut self, frame: &ObservationFrame) -> FrameOutcome {
        if let Some(rejection) = self.timestamp_rejection(frame.timestamp_ms) {
            return self.rejected(frame, rejection);
        }
        self.reset_dynamics();
        self.last_accepted_timestamp_ms = Some(frame.timestamp_ms);
        let mut outcome = self.base_outcome(frame, Status::NoFace, None);
        outcome.estimator = ObservedChannels::new();
        outcome.trial = Some(ObservedChannels::new());
        outcome.published = Some(ObservedChannels::new());
        outcome.receipt.dynamics_reset = true;
        outcome
    }

    fn process_tracked(&mut self, frame: &ObservationFrame) -> FrameOutcome {
        let ordering = self
            .source_rejection(&frame.context)
            .or_else(|| self.timestamp_rejection(frame.timestamp_ms));
        if let Some(rejection) = ordering {
            return self.rejected(frame, rejection);
        }
        if let Some(profile) = &self.config.profile {
            if frame.context != profile.binding().context {
                return self.rejected(frame, Rejection::ProfileContextMismatch);
            }
        }
        let dynamics_reset =
            !self.dynamics_active || self.accepted_source.as_ref() != Some(&frame.context);
        if dynamics_reset {
            self.temporal.reset();
            self.dynamics_active = true;
        }
        let alternatives = self
            .config
            .profile
            .as_ref()
            .map(|profile| {
                profile.observe(
                    &frame.context,
                    frame.timestamp_ms,
                    &frame.channels,
                    frame.image.as_ref(),
                )
            })
            .unwrap_or_default();
        let (selected, provenance) =
            selection::select(&frame.channels, &self.config.routes, &alternatives);
        let processed = self.temporal.smooth(&selected, frame.timestamp_ms);
        let published = match self.config.mode {
            ProcessingMode::Selected => processed.clone(),
            ProcessingMode::Baseline | ProcessingMode::Shadow => frame.channels.clone(),
        };
        self.accepted_source = Some(frame.context.clone());
        self.last_accepted_timestamp_ms = Some(frame.timestamp_ms);

        let mut outcome = self.base_outcome(frame, Status::Accepted, None);
        outcome.estimator = frame.channels.clone();
        outcome.alternatives = Some(alternatives);
        outcome.selected = Some(selected);
        outcome.selection_provenance = Some(provenance);
        outcome.trial = Some(processed);
        outcome.published = Some(published);
        outcome.receipt.dynamics_reset = dynamics_reset;
        outcome.receipt.source_processing_revision = Some(frame.context.processing_revision);
        outcome
    }

    fn source_rejection(&self, source: &SourceContext) -> Option<Rejection> {
        let minimum = self.accepted_source.as_ref().or_else(|| {
            self.config
                .profile
                .as_ref()
                .map(|profile| &profile.binding().context)
        })?;
        if source.session_id != minimum.session_id {
            return Some(Rejection::SourceSessionChanged);
        }
        let older = source.epoch_id < minimum.epoch_id
            || (source.epoch_id == minimum.epoch_id
                && source.processing_revision < minimum.processing_revision);
        if older {
            return Some(Rejection::StaleContext);
        }
        let accepted = self.accepted_source.as_ref()?;
        let same_epoch_other_fingerprint = source.epoch_id == accepted.epoch_id
            && source.source_configuration_id != accepted.source_configuration_id;
        same_epoch_other_fingerprint.then_some(Rejection::ContextMismatch)
    }

    fn timestamp_rejection(&self, timestamp_ms: i64) -> Option<Rejection> {
        let last = self.last_accepted_timestamp_ms?;
        match timestamp_ms.cmp(&last) {
            std::cmp::Ordering::Equal => Some(Rejection::DuplicateInput),
            std::cmp::Ordering::Less => Some(Rejection::OutOfOrderInput),
            std::cmp::Ordering::Greater => None,
        }
    }

    fn rejected(&mut self, frame: &ObservationFrame, rejection: Rejection) -> FrameOutcome {
        if matches!(
            rejection,
            Rejection::ProfileContextMismatch | Rejection::SourceSessionChanged
        ) {
            self.rebind_rejection = Some(rejection);
        }
        let mut outcome = self.base_outcome(frame, Status::RejectedInput, Some(rejection));
        outcome.estimator = frame.channels.clone();
        if frame.is_tracking {
            outcome.receipt.source_processing_revision = Some(frame.context.processing_revision);
        }
        outcome
    }

    fn base_outcome(
        &self,
        frame: &ObservationFrame,
        status: Status,
        rejection: Option<Rejection>,
    ) -> FrameOutcome {
        FrameOutcome {
            observation_sequence: frame.observation_sequence,
            input_context: frame.context.clone(),
            timestamp_ms: frame.timestamp_ms,
            status,
            rejection,
            estimator: ObservedChannels::new(),
            alternatives: None,
            selected: None,
            selection_provenance: None,
            trial: None,
            published: None,
            receipt: ProcessingReceipt {
                configuration_id: self.config.configuration_id.clone(),
                mode: self.config.mode,
                temporal_algorithm_id: self.config.temporal.algorithm.id(),
                profile_tag: self
                    .config
                    .profile
                    .as_ref()
                    .map(|profile| profile.binding().profile_tag.clone()),
                source_processing_revision: None,
                dynamics_reset: false,
            },
        }
    }
}

/// Defensive checks in the Kotlin guard's order: NON_FINITE, then OUT_OF_RANGE, then geometry.
fn raw_guard(frame: &ObservationFrame, estimator: Option<&ImageEstimator>) -> Option<Rejection> {
    let landmarks = frame
        .image
        .as_ref()
        .map_or(&[][..], |image| &image.landmarks[..]);
    if !frame.is_tracking {
        let carries_values = !frame.channels.is_empty() || !landmarks.is_empty();
        return carries_values.then_some(Rejection::MalformedNoFace);
    }
    let finite = frame.channels.values().all(|value| value.is_finite())
        && landmarks
            .iter()
            .all(|point| point.x.is_finite() && point.y.is_finite());
    if !finite {
        return Some(Rejection::NonFiniteInput);
    }
    if frame
        .channels
        .values()
        .any(|value| !(0.0..=1.0).contains(value))
    {
        return Some(Rejection::OutOfRangeInput);
    }
    let geometry_ok = match (estimator, &frame.image) {
        (None, None) => true,
        (Some(estimator), Some(image)) => estimator.geometry_matches(image),
        _ => false,
    };
    (!geometry_ok).then_some(Rejection::InvalidGeometry)
}

fn validate(config: &CoreConfig) -> Result<(), ConfigError> {
    if config.configuration_id.trim().is_empty() {
        return Err(ConfigError::BlankConfigurationId);
    }
    validate_temporal(&config.temporal)?;
    if config.mode == ProcessingMode::Baseline
        && (config.profile.is_some()
            || !config.routes.is_empty()
            || config.temporal.algorithm != TemporalAlgorithm::None)
    {
        return Err(ConfigError::BaselineWithProcessing);
    }
    if !config.routes.is_empty() && config.profile.is_none() {
        return Err(ConfigError::RoutesWithoutProfile);
    }
    for (&target, route) in &config.routes {
        let known = config
            .profile
            .as_ref()
            .and_then(|profile: &FrozenProfile| profile.producer_id_for(target))
            .is_some_and(|id| id == route.producer_id);
        if !known {
            return Err(ConfigError::UnknownProducer(route.producer_id.clone()));
        }
    }
    Ok(())
}

fn validate_temporal(temporal: &TemporalConfig) -> Result<(), ConfigError> {
    if temporal.algorithm == TemporalAlgorithm::None {
        return Ok(());
    }
    if temporal.reset_gap_ms <= 0 {
        return Err(ConfigError::InvalidTemporal(
            "reset_gap_ms must be positive",
        ));
    }
    let CategoryParams {
        mouth,
        eye,
        brow,
        cheek,
        jaw,
        other,
    } = temporal.categories;
    let all_valid = [temporal.one_euro, mouth, eye, brow, cheek, jaw, other]
        .iter()
        .all(params_valid);
    if !all_valid {
        return Err(ConfigError::InvalidTemporal(
            "filter parameters must be finite and in range",
        ));
    }
    if temporal.algorithm == TemporalAlgorithm::TimestampCategoryV1
        && [mouth, eye, brow, cheek, jaw, other]
            .iter()
            .any(|params| params.prediction_ms != 0.0)
    {
        return Err(ConfigError::InvalidTemporal(
            "timestamp algorithm requires prediction_ms 0",
        ));
    }
    Ok(())
}

fn params_valid(params: &OneEuroParams) -> bool {
    params.min_cutoff.is_finite()
        && params.min_cutoff > 0.0
        && params.beta.is_finite()
        && params.beta >= 0.0
        && params.d_cutoff.is_finite()
        && params.d_cutoff > 0.0
        && params.prediction_ms.is_finite()
        && params.prediction_ms >= 0.0
}
