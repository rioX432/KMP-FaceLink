//! Personal calibration: scalar fitting from neutral/activation takes and the per-frame alternative
//! producers built from the frozen result. The signal is either the estimator coefficient or the
//! verified MediaPipe aperture.

use std::collections::BTreeMap;
use std::fmt;

use crate::aperture::{self, VerifiedModel};
use crate::channel::Channel;
use crate::types::{
    Alternative, ImageEstimator, ImageObservation, ObservedChannels, ProfileBinding, Readiness,
    SourceContext,
};

pub const PRODUCER_ID_PREFIX: &str = "personal-calibration:estimator-neutral:";
pub const APERTURE_PRODUCER_ID_PREFIX: &str = "personal-calibration:mediapipe-aperture:";
pub const IMPLEMENTATION_REVISION: &str = "personal-calibration-linear/v1";
const MIN_SAMPLES: usize = 5;
const ACTIVE_PERCENTILE_DIVISOR: usize = 5;
const MIN_SPAN: f32 = 0.025;
const REASON_CONTEXT_MISMATCH: &str = "calibration_context_mismatch";
const REASON_OUTSIDE_EVALUATION: &str = "calibration_time_outside_evaluation";
const REASON_SIGNAL_MISSING: &str = "calibration_signal_missing";

/// One enrollment sample: a timestamp, the sparse coefficients and, for image input, the landmarks.
#[derive(Clone, Debug)]
pub struct CalibrationSample {
    pub timestamp_ms: i64,
    pub values: ObservedChannels,
    pub image: Option<ImageObservation>,
}

/// The signal a profile normalizes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CalibrationSource {
    Estimator,
    /// Eyelid and inner-lip apertures, only for a verified Face Landmarker model.
    MediaPipeAperture,
}

impl CalibrationSource {
    fn producer_id_prefix(self) -> &'static str {
        match self {
            CalibrationSource::Estimator => PRODUCER_ID_PREFIX,
            CalibrationSource::MediaPipeAperture => APERTURE_PRODUCER_ID_PREFIX,
        }
    }
}

/// What a profile is fitted for: the binding, the signal and, for image input, the estimator.
#[derive(Clone, Debug)]
pub struct CalibrationSetup {
    pub binding: ProfileBinding,
    pub source: CalibrationSource,
    pub image_estimator: Option<ImageEstimator>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FitError {
    InputContextMismatch,
    NeutralTimestampsNotIncreasing,
    ActivationTimestampsNotIncreasing(Channel),
    ActivationNotAfterNeutral(Channel),
    ExpiryNotAfterEnrollment,
}

impl fmt::Display for FitError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            FitError::InputContextMismatch => write!(
                f,
                "calibration inputs must match the primary face and preprocessing epoch"
            ),
            FitError::NeutralTimestampsNotIncreasing => {
                write!(
                    f,
                    "neutral take timestamps must be strictly increasing and non-negative"
                )
            }
            FitError::ActivationTimestampsNotIncreasing(channel) => {
                write!(
                    f,
                    "activation take for {} must be strictly increasing",
                    channel.name()
                )
            }
            FitError::ActivationNotAfterNeutral(channel) => write!(
                f,
                "activation take for {} must start after the neutral take",
                channel.name()
            ),
            FitError::ExpiryNotAfterEnrollment => {
                write!(f, "expires_at_ms must be after the last enrollment sample")
            }
        }
    }
}

impl std::error::Error for FitError {}

#[derive(Clone, Copy, Debug, PartialEq)]
struct ChannelFit {
    baseline: f32,
    span: f32,
}

/// A fitted, immutable calibration profile bound to one source context.
#[derive(Clone, Debug)]
pub struct FrozenProfile {
    binding: ProfileBinding,
    source: CalibrationSource,
    image_estimator: Option<ImageEstimator>,
    last_enrollment_ms: i64,
    expires_at_ms: i64,
    channels: BTreeMap<Channel, ChannelFit>,
}

impl FrozenProfile {
    pub fn binding(&self) -> &ProfileBinding {
        &self.binding
    }

    /// Channels that have a producer; only fitted channels do.
    pub fn fitted_channels(&self) -> impl Iterator<Item = Channel> + '_ {
        self.channels.keys().copied()
    }

    /// Producer id for a fitted channel, `None` when the channel has no producer.
    pub fn producer_id_for(&self, channel: Channel) -> Option<String> {
        self.channels
            .contains_key(&channel)
            .then(|| self.producer_id(channel))
    }

    fn producer_id(&self, channel: Channel) -> String {
        format!("{}{}", self.source.producer_id_prefix(), channel.name())
    }

    /// One alternative per fitted channel, in channel order. Timestamps are already ordered by the caller.
    pub fn observe(
        &self,
        runtime: &SourceContext,
        timestamp_ms: i64,
        estimator: &ObservedChannels,
        image: Option<&ImageObservation>,
    ) -> Vec<Alternative> {
        let signal = Signal { estimator, image };
        self.channels
            .iter()
            .map(|(&channel, fit)| {
                let (readiness, value, reason) =
                    self.evaluate(fit, channel, runtime, timestamp_ms, &signal);
                Alternative {
                    producer_id: self.producer_id(channel),
                    implementation_revision: IMPLEMENTATION_REVISION,
                    semantic_id: format!("canonical:{}", channel.name()),
                    proposed_target: channel,
                    value,
                    readiness,
                    reason,
                }
            })
            .collect()
    }

    fn evaluate(
        &self,
        fit: &ChannelFit,
        channel: Channel,
        runtime: &SourceContext,
        timestamp_ms: i64,
        signal: &Signal<'_>,
    ) -> (Readiness, Option<f32>, Option<&'static str>) {
        if *runtime != self.binding.context
            || !geometry_matches(self.image_estimator.as_ref(), signal.image)
        {
            return (Readiness::Rejected, None, Some(REASON_CONTEXT_MISMATCH));
        }
        if timestamp_ms <= self.last_enrollment_ms || timestamp_ms >= self.expires_at_ms {
            return (Readiness::Rejected, None, Some(REASON_OUTSIDE_EVALUATION));
        }
        let reader = Reader::new(self.source, self.image_estimator.as_ref());
        match reader.and_then(|reader| reader.read(signal, channel)) {
            None => (Readiness::MissingInput, None, Some(REASON_SIGNAL_MISSING)),
            Some(raw) => {
                let normalized = (raw - fit.baseline) / fit.span;
                (Readiness::Ready, Some(normalized.clamp(0.0, 1.0)), None)
            }
        }
    }
}

/// Estimator-source producer id; aperture profiles use [`APERTURE_PRODUCER_ID_PREFIX`].
pub fn producer_id(channel: Channel) -> String {
    format!("{PRODUCER_ID_PREFIX}{}", channel.name())
}

fn in_unit_range(value: f32) -> bool {
    (0.0..=1.0).contains(&value)
}

/// The per-observation input a channel is read from.
struct Signal<'a> {
    estimator: &'a ObservedChannels,
    image: Option<&'a ImageObservation>,
}

impl<'a> Signal<'a> {
    fn of(sample: &'a CalibrationSample) -> Self {
        Signal {
            estimator: &sample.values,
            image: sample.image.as_ref(),
        }
    }
}

/// Reads one channel's raw signal, as Kotlin's `readChannel`.
#[derive(Clone, Copy)]
enum Reader {
    Estimator,
    Aperture(&'static VerifiedModel),
}

impl Reader {
    /// `None` when the source is the aperture and the estimator has no verified model.
    fn new(source: CalibrationSource, estimator: Option<&ImageEstimator>) -> Option<Self> {
        match source {
            CalibrationSource::Estimator => Some(Reader::Estimator),
            CalibrationSource::MediaPipeAperture => {
                aperture::verified_model_for(estimator).map(Reader::Aperture)
            }
        }
    }

    fn read(self, signal: &Signal<'_>, channel: Channel) -> Option<f32> {
        match self {
            Reader::Estimator => signal
                .estimator
                .get(&channel)
                .copied()
                .filter(|raw| in_unit_range(*raw)),
            Reader::Aperture(model) => aperture::read(signal.image, channel, model),
        }
    }
}

/// Coefficient-only input matches only a profile without image geometry; image input must carry
/// exactly the estimator's input size.
fn geometry_matches(estimator: Option<&ImageEstimator>, image: Option<&ImageObservation>) -> bool {
    match (estimator, image) {
        (None, None) => true,
        (Some(estimator), Some(image)) => estimator.geometry_matches(image),
        _ => false,
    }
}

/// Fits an estimator-source profile for coefficient-only input.
pub fn fit_estimator_profile(
    binding: ProfileBinding,
    neutral: &[CalibrationSample],
    activation: &BTreeMap<Channel, Vec<CalibrationSample>>,
    expires_at_ms: i64,
) -> Result<Option<FrozenProfile>, FitError> {
    let setup = CalibrationSetup {
        binding,
        source: CalibrationSource::Estimator,
        image_estimator: None,
    };
    fit_profile(setup, neutral, activation, expires_at_ms)
}

/// Fits per-channel baseline/span from the header takes.
///
/// Returns `Ok(None)` when the aperture source has no verified model, no neutral samples exist,
/// no activation takes exist, or no channel has enough usable samples and span.
pub fn fit_profile(
    setup: CalibrationSetup,
    neutral: &[CalibrationSample],
    activation: &BTreeMap<Channel, Vec<CalibrationSample>>,
    expires_at_ms: i64,
) -> Result<Option<FrozenProfile>, FitError> {
    let Some(reader) = Reader::new(setup.source, setup.image_estimator.as_ref()) else {
        return Ok(None);
    };
    let estimator = setup.image_estimator.as_ref();
    let all_match = neutral
        .iter()
        .chain(activation.values().flatten())
        .all(|sample| geometry_matches(estimator, sample.image.as_ref()));
    if !all_match {
        return Err(FitError::InputContextMismatch);
    }
    if neutral.is_empty() {
        return Ok(None);
    }
    let last_neutral_ms = check_neutral_order(neutral)?;
    for (&channel, take) in activation {
        check_activation_order(channel, take, last_neutral_ms)?;
    }
    let Some(last_enrollment_ms) = activation
        .values()
        .filter_map(|take| take.last().map(|sample| sample.timestamp_ms))
        .max()
    else {
        return Ok(None);
    };
    if expires_at_ms <= last_enrollment_ms {
        return Err(FitError::ExpiryNotAfterEnrollment);
    }
    let channels: BTreeMap<Channel, ChannelFit> = activation
        .iter()
        .filter_map(|(&channel, take)| {
            fit_channel(reader, channel, neutral, take).map(|fit| (channel, fit))
        })
        .collect();
    if channels.is_empty() {
        return Ok(None);
    }
    Ok(Some(FrozenProfile {
        binding: setup.binding,
        source: setup.source,
        image_estimator: setup.image_estimator,
        last_enrollment_ms,
        expires_at_ms,
        channels,
    }))
}

fn check_neutral_order(neutral: &[CalibrationSample]) -> Result<i64, FitError> {
    let mut previous = -1_i64;
    for sample in neutral {
        if sample.timestamp_ms <= previous {
            return Err(FitError::NeutralTimestampsNotIncreasing);
        }
        previous = sample.timestamp_ms;
    }
    Ok(previous)
}

fn check_activation_order(
    channel: Channel,
    take: &[CalibrationSample],
    last_neutral_ms: i64,
) -> Result<(), FitError> {
    let mut previous = last_neutral_ms;
    for (index, sample) in take.iter().enumerate() {
        if sample.timestamp_ms <= previous {
            return Err(if index == 0 {
                FitError::ActivationNotAfterNeutral(channel)
            } else {
                FitError::ActivationTimestampsNotIncreasing(channel)
            });
        }
        previous = sample.timestamp_ms;
    }
    Ok(())
}

fn fit_channel(
    reader: Reader,
    channel: Channel,
    neutral: &[CalibrationSample],
    take: &[CalibrationSample],
) -> Option<ChannelFit> {
    let neutral_range = sorted_values(reader, channel, neutral);
    let active_range = sorted_values(reader, channel, take);
    if neutral_range.len() < MIN_SAMPLES || active_range.len() < MIN_SAMPLES {
        return None;
    }
    // Upper median for the baseline, 20th percentile of the active take for the span.
    let baseline = neutral_range[neutral_range.len() / 2];
    let span = active_range[active_range.len() / ACTIVE_PERCENTILE_DIVISOR] - baseline;
    (span > MIN_SPAN).then_some(ChannelFit { baseline, span })
}

/// The estimator source keeps only values in [0, 1]; apertures are signed ratios and unfiltered.
fn sorted_values(reader: Reader, channel: Channel, samples: &[CalibrationSample]) -> Vec<f32> {
    let mut values: Vec<f32> = samples
        .iter()
        .filter_map(|sample| reader.read(&Signal::of(sample), channel))
        .collect();
    values.sort_by(f32::total_cmp);
    values
}

#[cfg(test)]
mod tests {
    use super::*;

    fn jaw() -> Channel {
        Channel::from_name("jawOpen").expect("channel")
    }

    fn context() -> SourceContext {
        SourceContext {
            session_id: "s".into(),
            epoch_id: 1,
            processing_revision: 0,
            source_configuration_id: "c".into(),
        }
    }

    fn binding() -> ProfileBinding {
        ProfileBinding {
            profile_tag: "tag".into(),
            enrollment_binding: "e".into(),
            preprocessing_id: "p".into(),
            context: context(),
        }
    }

    fn samples(start: i64, values: &[f32]) -> Vec<CalibrationSample> {
        values
            .iter()
            .enumerate()
            .map(|(index, value)| CalibrationSample {
                timestamp_ms: start + index as i64,
                values: ObservedChannels::from([(jaw(), *value)]),
                image: None,
            })
            .collect()
    }

    fn profile() -> FrozenProfile {
        let neutral = samples(0, &[0.1, 0.1, 0.1, 0.1, 0.1]);
        let activation = BTreeMap::from([(jaw(), samples(10, &[0.9, 0.9, 0.9, 0.9, 0.9]))]);
        fit_estimator_profile(binding(), &neutral, &activation, 1000)
            .expect("fit")
            .expect("profile")
    }

    /// The normalization oracle: baseline 0.1, span 0.8 gives 0, 0.5 and 1 for 0.1, 0.5 and 0.9.
    #[test]
    fn normalizes_between_baseline_and_span() {
        let profile = profile();
        for (raw, expected) in [(0.1_f32, 0.0_f32), (0.5, 0.5), (0.9, 1.0)] {
            let estimator = ObservedChannels::from([(jaw(), raw)]);
            let alternatives = profile.observe(&context(), 100, &estimator, None);
            let value = alternatives[0].value.expect("value");
            assert!(
                (value - expected).abs() < 1e-6,
                "{raw}: {value} vs {expected}"
            );
            assert_eq!(alternatives[0].readiness, Readiness::Ready);
        }
    }

    #[test]
    fn evaluation_window_and_missing_signal_are_reported() {
        let profile = profile();
        let estimator = ObservedChannels::from([(jaw(), 0.5)]);
        let at_enrollment_end = profile.observe(&context(), 14, &estimator, None);
        assert_eq!(at_enrollment_end[0].readiness, Readiness::Rejected);
        let at_expiry = profile.observe(&context(), 1000, &estimator, None);
        assert_eq!(at_expiry[0].reason, Some(REASON_OUTSIDE_EVALUATION));
        let missing = profile.observe(&context(), 100, &ObservedChannels::new(), None);
        assert_eq!(missing[0].readiness, Readiness::MissingInput);
        let mut other = context();
        other.epoch_id = 2;
        assert_eq!(
            profile.observe(&other, 100, &estimator, None)[0].reason,
            Some(REASON_CONTEXT_MISMATCH)
        );
    }

    #[test]
    fn narrow_span_and_short_takes_produce_no_profile() {
        let neutral = samples(0, &[0.1; 5]);
        let narrow = BTreeMap::from([(jaw(), samples(10, &[0.11; 5]))]);
        assert!(fit_estimator_profile(binding(), &neutral, &narrow, 1000)
            .expect("fit")
            .is_none());
        let short = BTreeMap::from([(jaw(), samples(10, &[0.9; 4]))]);
        assert!(fit_estimator_profile(binding(), &neutral, &short, 1000)
            .expect("fit")
            .is_none());
        assert!(fit_estimator_profile(binding(), &[], &short, 1000)
            .expect("fit")
            .is_none());
    }

    #[test]
    fn ordering_and_expiry_violations_are_errors() {
        let neutral = samples(0, &[0.1; 5]);
        let activation = BTreeMap::from([(jaw(), samples(10, &[0.9; 5]))]);
        assert_eq!(
            fit_estimator_profile(binding(), &neutral, &activation, 14).unwrap_err(),
            FitError::ExpiryNotAfterEnrollment
        );
        let overlapping = BTreeMap::from([(jaw(), samples(3, &[0.9; 5]))]);
        assert_eq!(
            fit_estimator_profile(binding(), &neutral, &overlapping, 1000).unwrap_err(),
            FitError::ActivationNotAfterNeutral(jaw())
        );
        let mut reversed = samples(0, &[0.1; 5]);
        reversed[2].timestamp_ms = 1;
        assert_eq!(
            fit_estimator_profile(binding(), &reversed, &activation, 1000).unwrap_err(),
            FitError::NeutralTimestampsNotIncreasing
        );
    }

    const VERIFIED_HASH: &str = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff";

    fn mediapipe(hash: &str) -> ImageEstimator {
        ImageEstimator {
            model_sha256: Some(hash.into()),
            mirrored_before_inference: Some(false),
            input_width: 640,
            input_height: 480,
        }
    }

    /// 478 points with the lips 100 px wide and `gap_px` apart vertically.
    fn lips(gap_px: f32) -> ImageObservation {
        let mut landmarks = vec![crate::types::Landmark { x: 0.5, y: 0.5 }; 478];
        landmarks[61] = crate::types::Landmark { x: 0.4, y: 0.5 };
        landmarks[291] = crate::types::Landmark {
            x: 0.4 + 100.0 / 640.0,
            y: 0.5,
        };
        landmarks[14] = crate::types::Landmark {
            x: 0.5,
            y: 0.5 + gap_px / 480.0,
        };
        ImageObservation {
            landmarks,
            width: 640,
            height: 480,
        }
    }

    fn lip_samples(start: i64, gap_px: f32) -> Vec<CalibrationSample> {
        (0..5)
            .map(|index| CalibrationSample {
                timestamp_ms: start + index,
                values: ObservedChannels::new(),
                image: Some(lips(gap_px)),
            })
            .collect()
    }

    fn aperture_setup(hash: &str) -> CalibrationSetup {
        CalibrationSetup {
            binding: binding(),
            source: CalibrationSource::MediaPipeAperture,
            image_estimator: Some(mediapipe(hash)),
        }
    }

    #[test]
    fn aperture_profile_normalizes_lip_gap_and_names_its_source() {
        let neutral = lip_samples(0, 10.0);
        let activation = BTreeMap::from([(jaw(), lip_samples(10, 50.0))]);
        let profile = fit_profile(aperture_setup(VERIFIED_HASH), &neutral, &activation, 1000)
            .expect("fit")
            .expect("profile");
        assert_eq!(
            profile.producer_id_for(jaw()).as_deref(),
            Some("personal-calibration:mediapipe-aperture:jawOpen")
        );
        let estimator = ObservedChannels::new();
        let middle = lips(30.0);
        let alternatives = profile.observe(&context(), 100, &estimator, Some(&middle));
        let value = alternatives[0].value.expect("value");
        assert!((value - 0.5).abs() < 1e-5, "{value}");
        let missing = profile.observe(&context(), 100, &estimator, None);
        assert_eq!(missing[0].reason, Some(REASON_CONTEXT_MISMATCH));
    }

    #[test]
    fn aperture_without_a_verified_model_or_matching_geometry_fits_nothing() {
        let neutral = lip_samples(0, 10.0);
        let activation = BTreeMap::from([(jaw(), lip_samples(10, 50.0))]);
        let unverified = fit_profile(aperture_setup(&"0".repeat(64)), &neutral, &activation, 1000);
        assert!(unverified.expect("fit").is_none());
        let mut resized = lip_samples(10, 50.0);
        resized[0].image.as_mut().expect("image").width = 320;
        let mismatched = BTreeMap::from([(jaw(), resized)]);
        assert_eq!(
            fit_profile(aperture_setup(VERIFIED_HASH), &neutral, &mismatched, 1000).unwrap_err(),
            FitError::InputContextMismatch
        );
    }
}
