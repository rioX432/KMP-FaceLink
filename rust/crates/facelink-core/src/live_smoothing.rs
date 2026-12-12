//! Ports of the Kotlin live blend-shape smoothers selected by `SmoothingConfig`
//! (`SmoothingConfig.createFaceSmoother()`), in f32 with the Kotlin operation order.
//!
//! - `Ema` mirrors `ExponentialMovingAverage`.
//! - `Kalman` mirrors `KalmanBlendShapeSmoother`.
//! - One Euro and category-aware smoothing reuse [`LegacyFilter`], which already mirrors
//!   `OneEuroFilter` and `CategoryAwareSmoother`.
//!
//! `SmoothingConfig.NeuroPredictive` is not ported. Each smoother sees only what a live tracker
//! hands it: sparse coefficients, the frame timestamp and explicit resets. When a tracker resets
//! (start, stop, tracking loss) is platform policy and stays outside this module.

use std::collections::BTreeMap;
use std::fmt;

use crate::channel::Channel;
use crate::one_euro_legacy::LegacyFilter;
use crate::types::{CategoryParams, ObservedChannels, OneEuroParams};

const MILLIS_PER_SECOND: f32 = 1000.0;

/// `SmoothingConfig.Ema`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct EmaParams {
    pub alpha: f32,
}

/// `SmoothingConfig.Kalman`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct KalmanParams {
    pub process_noise: f32,
    pub measurement_noise: f32,
    pub prediction_frames: i32,
}

/// The `SmoothingConfig` variants that have a Rust port.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum LiveSmoothingConfig {
    Ema(EmaParams),
    OneEuro(OneEuroParams),
    CategoryAware(CategoryParams),
    Kalman(KalmanParams),
}

/// A configuration the Kotlin `SmoothingConfig` constructors would refuse.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LiveSmoothingError(pub &'static str);

impl fmt::Display for LiveSmoothingError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "invalid smoothing configuration: {}", self.0)
    }
}

impl std::error::Error for LiveSmoothingError {}

impl LiveSmoothingConfig {
    /// The `require` checks of the Kotlin `SmoothingConfig` constructors, on the parsed f32 values.
    /// `CategoryAware` nests `OneEuro`, so each nested parameter set is checked the same way.
    pub fn validate(&self) -> Result<(), LiveSmoothingError> {
        match self {
            LiveSmoothingConfig::Ema(params) => {
                if !(0.0..=1.0).contains(&params.alpha) {
                    return Err(LiveSmoothingError("alpha must be in 0.0..1.0"));
                }
                Ok(())
            }
            LiveSmoothingConfig::OneEuro(params) => validate_one_euro(params),
            LiveSmoothingConfig::CategoryAware(categories) => [
                categories.mouth,
                categories.eye,
                categories.brow,
                categories.cheek,
                categories.jaw,
                categories.other,
            ]
            .iter()
            .try_for_each(validate_one_euro),
            LiveSmoothingConfig::Kalman(params) => {
                if params.process_noise.is_nan() || params.process_noise <= 0.0 {
                    return Err(LiveSmoothingError("processNoise must be positive"));
                }
                if params.measurement_noise.is_nan() || params.measurement_noise <= 0.0 {
                    return Err(LiveSmoothingError("measurementNoise must be positive"));
                }
                if params.prediction_frames < 0 {
                    return Err(LiveSmoothingError("predictionFrames must be non-negative"));
                }
                Ok(())
            }
        }
    }
}

// Kotlin's `require(x > 0f)` is false for NaN, so NaN is refused like a non-positive value.
fn validate_one_euro(params: &OneEuroParams) -> Result<(), LiveSmoothingError> {
    if params.min_cutoff.is_nan() || params.min_cutoff <= 0.0 {
        return Err(LiveSmoothingError("minCutoff must be positive"));
    }
    if params.beta.is_nan() || params.beta < 0.0 {
        return Err(LiveSmoothingError("beta must be non-negative"));
    }
    if params.d_cutoff.is_nan() || params.d_cutoff <= 0.0 {
        return Err(LiveSmoothingError("dCutoff must be positive"));
    }
    if params.prediction_ms.is_nan() || params.prediction_ms < 0.0 {
        return Err(LiveSmoothingError("predictionMs must be non-negative"));
    }
    Ok(())
}

/// One live smoother instance, as `createFaceSmoother()` would build it.
pub enum LiveSmoother {
    Ema(Ema),
    Legacy(LegacyFilter),
    Kalman(Kalman),
}

impl LiveSmoother {
    pub fn new(config: LiveSmoothingConfig) -> Result<Self, LiveSmoothingError> {
        config.validate()?;
        Ok(match config {
            LiveSmoothingConfig::Ema(params) => LiveSmoother::Ema(Ema::new(params)),
            LiveSmoothingConfig::OneEuro(params) => {
                LiveSmoother::Legacy(LegacyFilter::one_euro(params))
            }
            LiveSmoothingConfig::CategoryAware(params) => {
                LiveSmoother::Legacy(LegacyFilter::category_aware(params))
            }
            LiveSmoothingConfig::Kalman(params) => LiveSmoother::Kalman(Kalman::new(params)),
        })
    }

    /// `BlendShapeSmoother.smooth(data, timestampMs)`.
    pub fn smooth(&mut self, data: &ObservedChannels, timestamp_ms: i64) -> ObservedChannels {
        match self {
            LiveSmoother::Ema(filter) => filter.smooth(data),
            LiveSmoother::Legacy(filter) => filter.smooth(data, timestamp_ms),
            LiveSmoother::Kalman(filter) => filter.smooth(data, timestamp_ms),
        }
    }

    /// `BlendShapeSmoother.reset()`.
    pub fn reset(&mut self) {
        match self {
            LiveSmoother::Ema(filter) => filter.reset(),
            LiveSmoother::Legacy(filter) => filter.reset(),
            LiveSmoother::Kalman(filter) => filter.reset(),
        }
    }
}

/// `ExponentialMovingAverage`: timestamp-free, with state kept for channels absent from a frame.
pub struct Ema {
    alpha: f32,
    /// `None` until the first frame after construction or a reset.
    previous: Option<ObservedChannels>,
}

impl Ema {
    pub fn new(params: EmaParams) -> Self {
        Ema {
            alpha: params.alpha,
            previous: None,
        }
    }

    pub fn reset(&mut self) {
        self.previous = None;
    }

    pub fn smooth(&mut self, data: &ObservedChannels) -> ObservedChannels {
        let Some(previous) = self.previous.as_mut() else {
            // The first frame is returned as-is and becomes the whole previous state.
            self.previous = Some(data.clone());
            return data.clone();
        };
        let mut result = ObservedChannels::new();
        for (&channel, &value) in data {
            // A channel seen for the first time smooths against itself, which yields its own value.
            let previous_value = previous.get(&channel).copied().unwrap_or(value);
            let smoothed = self.alpha * value + (1.0 - self.alpha) * previous_value;
            result.insert(channel, smoothed);
            previous.insert(channel, smoothed);
        }
        result
    }
}

/// Per-channel state of [`Kalman`]: position, velocity and the 2x2 covariance.
#[derive(Clone, Copy, Debug, PartialEq)]
struct KalmanState {
    x: f32,
    v: f32,
    p00: f32,
    p01: f32,
    p10: f32,
    p11: f32,
}

impl KalmanState {
    fn initial(value: f32) -> Self {
        KalmanState {
            x: value,
            v: 0.0,
            p00: 1.0,
            p01: 0.0,
            p10: 0.0,
            p11: 1.0,
        }
    }
}

/// `KalmanBlendShapeSmoother`: constant-velocity model per channel, one global timestamp.
pub struct Kalman {
    process_noise: f32,
    measurement_noise: f32,
    prediction_frames: i32,
    last_timestamp_ms: i64,
    states: BTreeMap<Channel, KalmanState>,
}

impl Kalman {
    pub fn new(params: KalmanParams) -> Self {
        Kalman {
            process_noise: params.process_noise,
            measurement_noise: params.measurement_noise,
            prediction_frames: params.prediction_frames,
            last_timestamp_ms: -1,
            states: BTreeMap::new(),
        }
    }

    pub fn reset(&mut self) {
        self.states.clear();
        self.last_timestamp_ms = -1;
    }

    pub fn smooth(&mut self, data: &ObservedChannels, timestamp_ms: i64) -> ObservedChannels {
        let mut result = ObservedChannels::new();
        // The first frame and a non-advancing timestamp pass through and re-seed every present
        // channel; the stored timestamp follows the frame even when it moved backwards.
        if self.last_timestamp_ms < 0 || timestamp_ms <= self.last_timestamp_ms {
            self.last_timestamp_ms = timestamp_ms;
            for (&channel, &value) in data {
                self.states.insert(channel, KalmanState::initial(value));
                result.insert(channel, value);
            }
            return result;
        }
        let dt = (timestamp_ms - self.last_timestamp_ms) as f32 / MILLIS_PER_SECOND;
        self.last_timestamp_ms = timestamp_ms;
        for (&channel, &raw) in data {
            let Some(state) = self.states.get(&channel).copied() else {
                self.states.insert(channel, KalmanState::initial(raw));
                result.insert(channel, raw);
                continue;
            };
            let updated = self.update(self.predict(state, dt), raw);
            self.states.insert(channel, updated);
            result.insert(channel, self.project_forward(updated, dt));
        }
        result
    }

    /// x' = x + v*dt, v' = v; P' = F P F^T + Q with F = [[1, dt], [0, 1]], Q = diag(q, q).
    fn predict(&self, state: KalmanState, dt: f32) -> KalmanState {
        let x = state.x + state.v * dt;
        let v = state.v;
        let fp00 = state.p00 + dt * state.p10;
        let fp01 = state.p01 + dt * state.p11;
        let fp10 = state.p10;
        let fp11 = state.p11;
        KalmanState {
            x,
            v,
            p00: fp00 + fp01 * dt + self.process_noise,
            p01: fp01,
            p10: fp10 + fp11 * dt,
            p11: fp11 + self.process_noise,
        }
    }

    /// Scalar measurement with H = [1, 0]; P = (I - K H) P.
    fn update(&self, predicted: KalmanState, measurement: f32) -> KalmanState {
        let innovation = measurement - predicted.x;
        let s = predicted.p00 + self.measurement_noise;
        let k0 = predicted.p00 / s;
        let k1 = predicted.p10 / s;
        KalmanState {
            x: predicted.x + k0 * innovation,
            v: predicted.v + k1 * innovation,
            p00: predicted.p00 - k0 * predicted.p00,
            p01: predicted.p01 - k0 * predicted.p01,
            p10: predicted.p10 - k1 * predicted.p00,
            p11: predicted.p11 - k1 * predicted.p01,
        }
    }

    /// Output-only look-ahead, clamped to [0, 1]; the state itself is never projected.
    fn project_forward(&self, state: KalmanState, dt: f32) -> f32 {
        if self.prediction_frames <= 0 {
            return state.x.clamp(0.0, 1.0);
        }
        let projected = state.x + state.v * dt * self.prediction_frames as f32;
        projected.clamp(0.0, 1.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn channel(name: &str) -> Channel {
        Channel::from_name(name).expect("channel")
    }

    fn frame(entries: &[(&str, f32)]) -> ObservedChannels {
        entries
            .iter()
            .map(|(name, value)| (channel(name), *value))
            .collect()
    }

    fn kalman(prediction_frames: i32) -> Kalman {
        Kalman::new(KalmanParams {
            process_noise: 0.001,
            measurement_noise: 0.1,
            prediction_frames,
        })
    }

    #[test]
    fn ema_first_frame_passes_through_and_then_blends() {
        let mut ema = Ema::new(EmaParams { alpha: 0.25 });
        let first = ema.smooth(&frame(&[("jawOpen", 0.8)]));
        assert_eq!(first[&channel("jawOpen")], 0.8);

        let second = ema.smooth(&frame(&[("jawOpen", 0.2)]))[&channel("jawOpen")];
        let expected = 0.25_f32 * 0.2_f32 + (1.0_f32 - 0.25_f32) * 0.8_f32;
        assert_eq!(second.to_bits(), expected.to_bits());
    }

    #[test]
    fn ema_keeps_absent_channels_and_seeds_new_ones_with_their_value() {
        let mut ema = Ema::new(EmaParams { alpha: 0.5 });
        ema.smooth(&frame(&[("jawOpen", 0.4)]));
        let out = ema.smooth(&frame(&[("browInnerUp", 0.3)]));
        assert_eq!(out.len(), 1);
        assert_eq!(out[&channel("browInnerUp")], 0.3);
        let back = ema.smooth(&frame(&[("jawOpen", 0.0)]))[&channel("jawOpen")];
        assert_eq!(back, 0.2);
    }

    #[test]
    fn ema_reset_makes_the_next_frame_a_first_frame() {
        let mut ema = Ema::new(EmaParams { alpha: 0.5 });
        ema.smooth(&frame(&[("jawOpen", 0.4)]));
        ema.reset();
        assert_eq!(
            ema.smooth(&frame(&[("jawOpen", 1.0)]))[&channel("jawOpen")],
            1.0
        );
    }

    #[test]
    fn ema_alpha_bounds_select_new_or_previous() {
        let mut follow = Ema::new(EmaParams { alpha: 1.0 });
        let mut hold = Ema::new(EmaParams { alpha: 0.0 });
        for filter in [&mut follow, &mut hold] {
            filter.smooth(&frame(&[("jawOpen", 0.4)]));
        }
        assert_eq!(
            follow.smooth(&frame(&[("jawOpen", 0.9)]))[&channel("jawOpen")],
            0.9
        );
        assert_eq!(
            hold.smooth(&frame(&[("jawOpen", 0.9)]))[&channel("jawOpen")],
            0.4
        );
    }

    /// The same expressions, evaluated step by step in f32, are the oracle for the second sample.
    #[test]
    fn kalman_second_sample_uses_the_kotlin_f32_operation_order() {
        let mut filter = kalman(0);
        assert_eq!(
            filter.smooth(&frame(&[("jawOpen", 0.2)]), 100)[&channel("jawOpen")],
            0.2
        );
        let out = filter.smooth(&frame(&[("jawOpen", 0.8)]), 133)[&channel("jawOpen")];

        let (q, r, dt) = (0.001_f32, 0.1_f32, 33.0_f32 / 1000.0_f32);
        let (x0, v0, p00, p01, p10, p11) = (0.2_f32, 0.0_f32, 1.0_f32, 0.0_f32, 0.0_f32, 1.0_f32);
        let x = x0 + v0 * dt;
        let fp00 = p00 + dt * p10;
        let fp01 = p01 + dt * p11;
        let pp00 = fp00 + fp01 * dt + q;
        let s = pp00 + r;
        let k0 = pp00 / s;
        let expected = (x + k0 * (0.8_f32 - x)).clamp(0.0, 1.0);
        assert_eq!(out.to_bits(), expected.to_bits());
    }

    #[test]
    fn kalman_prediction_is_clamped_and_not_fed_back() {
        let mut predicted = kalman(1000);
        let mut plain = kalman(0);
        for filter in [&mut predicted, &mut plain] {
            filter.smooth(&frame(&[("jawOpen", 0.0)]), 0);
            filter.smooth(&frame(&[("jawOpen", 1.0)]), 33);
        }
        let high = predicted.smooth(&frame(&[("jawOpen", 1.0)]), 66)[&channel("jawOpen")];
        let base = plain.smooth(&frame(&[("jawOpen", 1.0)]), 66)[&channel("jawOpen")];
        assert_eq!(high, 1.0);
        assert!(base < 1.0);
        assert_eq!(
            predicted.states[&channel("jawOpen")],
            plain.states[&channel("jawOpen")]
        );
    }

    #[test]
    fn kalman_non_advancing_timestamp_reseeds_and_moves_the_clock_back() {
        let mut filter = kalman(0);
        filter.smooth(&frame(&[("jawOpen", 0.4)]), 100);
        filter.smooth(&frame(&[("jawOpen", 0.6)]), 133);
        let out = filter.smooth(&frame(&[("jawOpen", 0.9)]), 120);
        assert_eq!(out[&channel("jawOpen")], 0.9);
        assert_eq!(filter.last_timestamp_ms, 120);
        assert_eq!(
            filter.states[&channel("jawOpen")],
            KalmanState::initial(0.9)
        );
    }

    #[test]
    fn kalman_absent_channel_keeps_its_state_and_new_channel_passes_through() {
        let mut filter = kalman(0);
        filter.smooth(&frame(&[("jawOpen", 0.4)]), 100);
        let out = filter.smooth(&frame(&[("browInnerUp", 0.7)]), 133);
        assert_eq!(out[&channel("browInnerUp")], 0.7);
        assert_eq!(
            filter.states[&channel("jawOpen")],
            KalmanState::initial(0.4)
        );
    }

    #[test]
    fn kalman_first_frame_is_not_clamped() {
        // Inputs are validated to [0, 1] upstream; the first frame is returned as given.
        let mut filter = kalman(3);
        assert_eq!(
            filter.smooth(&frame(&[("jawOpen", 1.0)]), 0)[&channel("jawOpen")],
            1.0
        );
    }

    #[test]
    fn configuration_checks_follow_the_kotlin_constructors() {
        let one_euro = OneEuroParams {
            min_cutoff: 1.0,
            beta: 0.0,
            d_cutoff: 1.0,
            prediction_ms: 0.0,
        };
        let kalman = KalmanParams {
            process_noise: 0.001,
            measurement_noise: 0.1,
            prediction_frames: 0,
        };
        let valid = [
            LiveSmoothingConfig::Ema(EmaParams { alpha: 0.0 }),
            LiveSmoothingConfig::Ema(EmaParams { alpha: 1.0 }),
            LiveSmoothingConfig::OneEuro(one_euro),
            LiveSmoothingConfig::Kalman(kalman),
        ];
        assert!(valid.iter().all(|config| config.validate().is_ok()));
        let invalid = [
            LiveSmoothingConfig::Ema(EmaParams { alpha: 1.5 }),
            LiveSmoothingConfig::Ema(EmaParams { alpha: f32::NAN }),
            LiveSmoothingConfig::OneEuro(OneEuroParams {
                min_cutoff: 0.0,
                ..one_euro
            }),
            LiveSmoothingConfig::Kalman(KalmanParams {
                process_noise: 0.0,
                ..kalman
            }),
            LiveSmoothingConfig::Kalman(KalmanParams {
                measurement_noise: -1.0,
                ..kalman
            }),
            LiveSmoothingConfig::Kalman(KalmanParams {
                prediction_frames: -1,
                ..kalman
            }),
        ];
        assert!(invalid.iter().all(|config| config.validate().is_err()));
    }
}
