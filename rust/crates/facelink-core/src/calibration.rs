//! Estimator-neutral personal calibration: scalar fitting from neutral/activation takes and the
//! per-frame alternative producers built from the frozen result.

use std::collections::BTreeMap;
use std::fmt;

use crate::channel::Channel;
use crate::types::{Alternative, ObservedChannels, ProfileBinding, Readiness, SourceContext};

pub const PRODUCER_ID_PREFIX: &str = "personal-calibration:estimator-neutral:";
pub const IMPLEMENTATION_REVISION: &str = "personal-calibration-linear/v1";
const MIN_SAMPLES: usize = 5;
const ACTIVE_PERCENTILE_DIVISOR: usize = 5;
const MIN_SPAN: f32 = 0.025;
const REASON_CONTEXT_MISMATCH: &str = "calibration_context_mismatch";
const REASON_OUTSIDE_EVALUATION: &str = "calibration_time_outside_evaluation";
const REASON_SIGNAL_MISSING: &str = "calibration_signal_missing";

/// One enrollment sample: a timestamp and the sparse coefficients observed at it.
#[derive(Clone, Debug)]
pub struct CalibrationSample {
    pub timestamp_ms: i64,
    pub values: ObservedChannels,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FitError {
    NeutralTimestampsNotIncreasing,
    ActivationTimestampsNotIncreasing(Channel),
    ActivationNotAfterNeutral(Channel),
    ExpiryNotAfterEnrollment,
}

impl fmt::Display for FitError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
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
            .then(|| producer_id(channel))
    }

    /// One alternative per fitted channel, in channel order. Timestamps are already ordered by the caller.
    pub fn observe(
        &self,
        runtime: &SourceContext,
        timestamp_ms: i64,
        estimator: &ObservedChannels,
    ) -> Vec<Alternative> {
        self.channels
            .iter()
            .map(|(&channel, fit)| {
                let (readiness, value, reason) =
                    self.evaluate(fit, channel, runtime, timestamp_ms, estimator);
                Alternative {
                    producer_id: producer_id(channel),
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
        estimator: &ObservedChannels,
    ) -> (Readiness, Option<f32>, Option<&'static str>) {
        if *runtime != self.binding.context {
            return (Readiness::Rejected, None, Some(REASON_CONTEXT_MISMATCH));
        }
        if timestamp_ms <= self.last_enrollment_ms || timestamp_ms >= self.expires_at_ms {
            return (Readiness::Rejected, None, Some(REASON_OUTSIDE_EVALUATION));
        }
        match estimator
            .get(&channel)
            .copied()
            .filter(|raw| in_unit_range(*raw))
        {
            None => (Readiness::MissingInput, None, Some(REASON_SIGNAL_MISSING)),
            Some(raw) => {
                let normalized = (raw - fit.baseline) / fit.span;
                (Readiness::Ready, Some(normalized.clamp(0.0, 1.0)), None)
            }
        }
    }
}

pub fn producer_id(channel: Channel) -> String {
    format!("{PRODUCER_ID_PREFIX}{}", channel.name())
}

fn in_unit_range(value: f32) -> bool {
    (0.0..=1.0).contains(&value)
}

/// Fits per-channel baseline/span from the header takes.
///
/// Returns `Ok(None)` when no neutral samples exist, no activation takes exist, or no channel
/// has enough usable samples and span.
pub fn fit_estimator_profile(
    binding: ProfileBinding,
    neutral: &[CalibrationSample],
    activation: &BTreeMap<Channel, Vec<CalibrationSample>>,
    expires_at_ms: i64,
) -> Result<Option<FrozenProfile>, FitError> {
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
            fit_channel(channel, neutral, take).map(|fit| (channel, fit))
        })
        .collect();
    if channels.is_empty() {
        return Ok(None);
    }
    Ok(Some(FrozenProfile {
        binding,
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
    channel: Channel,
    neutral: &[CalibrationSample],
    take: &[CalibrationSample],
) -> Option<ChannelFit> {
    let neutral_range = sorted_values(channel, neutral);
    let active_range = sorted_values(channel, take);
    if neutral_range.len() < MIN_SAMPLES || active_range.len() < MIN_SAMPLES {
        return None;
    }
    // Upper median for the baseline, 20th percentile of the active take for the span.
    let baseline = neutral_range[neutral_range.len() / 2];
    let span = active_range[active_range.len() / ACTIVE_PERCENTILE_DIVISOR] - baseline;
    (span > MIN_SPAN).then_some(ChannelFit { baseline, span })
}

fn sorted_values(channel: Channel, samples: &[CalibrationSample]) -> Vec<f32> {
    let mut values: Vec<f32> = samples
        .iter()
        .filter_map(|sample| sample.values.get(&channel).copied())
        .filter(|value| in_unit_range(*value))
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
            let alternatives = profile.observe(&context(), 100, &estimator);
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
        let at_enrollment_end = profile.observe(&context(), 14, &estimator);
        assert_eq!(at_enrollment_end[0].readiness, Readiness::Rejected);
        let at_expiry = profile.observe(&context(), 1000, &estimator);
        assert_eq!(at_expiry[0].reason, Some(REASON_OUTSIDE_EVALUATION));
        let missing = profile.observe(&context(), 100, &ObservedChannels::new());
        assert_eq!(missing[0].readiness, Readiness::MissingInput);
        let mut other = context();
        other.epoch_id = 2;
        assert_eq!(
            profile.observe(&other, 100, &estimator)[0].reason,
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
}
