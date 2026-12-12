//! Legacy One Euro and category-aware smoothing, in f32 with the Kotlin operation order.

use std::collections::BTreeMap;

use crate::channel::{Channel, Region};
use crate::types::{CategoryParams, ObservedChannels, OneEuroParams};

const MILLIS_PER_SECOND: f32 = 1000.0;

enum Params {
    Single(OneEuroParams),
    ByRegion(CategoryParams),
}

#[derive(Clone, Copy)]
struct ChannelState {
    x: f32,
    dx: f32,
}

/// Global-timestamp filter that keeps per-channel state across frames where the channel is absent.
pub struct LegacyFilter {
    params: Params,
    last_timestamp_ms: i64,
    states: BTreeMap<Channel, ChannelState>,
}

impl LegacyFilter {
    /// One Euro with a single parameter set; the only mode that applies prediction.
    pub fn one_euro(params: OneEuroParams) -> Self {
        Self::new(Params::Single(params))
    }

    /// Per-region parameters; the nested prediction horizon is ignored, as in Kotlin.
    pub fn category_aware(params: CategoryParams) -> Self {
        Self::new(Params::ByRegion(params))
    }

    fn new(params: Params) -> Self {
        LegacyFilter {
            params,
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
        // The first frame and a non-advancing timestamp pass through and re-seed every present channel.
        if self.last_timestamp_ms < 0 || timestamp_ms <= self.last_timestamp_ms {
            self.last_timestamp_ms = timestamp_ms;
            for (&channel, &value) in data {
                self.states
                    .insert(channel, ChannelState { x: value, dx: 0.0 });
                result.insert(channel, value);
            }
            return result;
        }
        let dt = (timestamp_ms - self.last_timestamp_ms) as f32 / MILLIS_PER_SECOND;
        self.last_timestamp_ms = timestamp_ms;
        for (&channel, &raw) in data {
            let params = self.params_for(channel);
            let Some(state) = self.states.get(&channel).copied() else {
                self.states
                    .insert(channel, ChannelState { x: raw, dx: 0.0 });
                result.insert(channel, raw);
                continue;
            };
            let dx = (raw - state.x) / dt;
            let edx = low_pass(dx, state.dx, smoothing_factor(dt, params.d_cutoff));
            let cutoff = params.min_cutoff + params.beta * edx.abs();
            let filtered = low_pass(raw, state.x, smoothing_factor(dt, cutoff));
            self.states.insert(
                channel,
                ChannelState {
                    x: filtered,
                    dx: edx,
                },
            );
            result.insert(channel, self.predicted(filtered, edx));
        }
        result
    }

    fn params_for(&self, channel: Channel) -> OneEuroParams {
        match &self.params {
            Params::Single(params) => *params,
            Params::ByRegion(categories) => match channel.region() {
                Region::Mouth => categories.mouth,
                Region::Eye => categories.eye,
                Region::Brow => categories.brow,
                Region::Cheek => categories.cheek,
                Region::Jaw => categories.jaw,
                Region::Other => categories.other,
            },
        }
    }

    /// Prediction is output-only and never fed back into the filter state.
    fn predicted(&self, filtered: f32, edx: f32) -> f32 {
        let Params::Single(params) = &self.params else {
            return filtered;
        };
        let prediction_seconds = params.prediction_ms / MILLIS_PER_SECOND;
        if prediction_seconds > 0.0 {
            coerce_unit(filtered + edx * prediction_seconds)
        } else {
            filtered
        }
    }
}

fn smoothing_factor(dt: f32, cutoff: f32) -> f32 {
    let r = 2.0 * std::f32::consts::PI * cutoff * dt;
    r / (r + 1.0)
}

fn low_pass(x: f32, x_prev: f32, alpha: f32) -> f32 {
    alpha * x + (1.0 - alpha) * x_prev
}

fn coerce_unit(value: f32) -> f32 {
    value.clamp(0.0, 1.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params(prediction_ms: f32) -> OneEuroParams {
        OneEuroParams {
            min_cutoff: 1.0,
            beta: 0.5,
            d_cutoff: 1.0,
            prediction_ms,
        }
    }

    fn channel(name: &str) -> Channel {
        Channel::from_name(name).expect("channel")
    }

    fn frame(name: &str, value: f32) -> ObservedChannels {
        ObservedChannels::from([(channel(name), value)])
    }

    /// F01: the same expression, evaluated step by step in f32, is the oracle for the second sample.
    #[test]
    fn second_sample_uses_the_kotlin_f32_operation_order() {
        let mut filter = LegacyFilter::one_euro(params(0.0));
        let first = filter.smooth(&frame("jawOpen", 0.2), 100);
        assert_eq!(first[&channel("jawOpen")], 0.2);

        let out = filter.smooth(&frame("jawOpen", 0.8), 133)[&channel("jawOpen")];

        let dt = 33.0_f32 / 1000.0_f32;
        let r_d = 2.0_f32 * std::f32::consts::PI * 1.0_f32 * dt;
        let a_d = r_d / (r_d + 1.0_f32);
        let dx = (0.8_f32 - 0.2_f32) / dt;
        let edx = a_d * dx + (1.0_f32 - a_d) * 0.0_f32;
        let cutoff = 1.0_f32 + 0.5_f32 * edx.abs();
        let r = 2.0_f32 * std::f32::consts::PI * cutoff * dt;
        let a = r / (r + 1.0_f32);
        let expected = a * 0.8_f32 + (1.0_f32 - a) * 0.2_f32;
        assert_eq!(out.to_bits(), expected.to_bits());
    }

    #[test]
    fn prediction_is_clamped_and_not_fed_back() {
        let mut predicted = LegacyFilter::one_euro(params(200.0));
        let mut plain = LegacyFilter::one_euro(params(0.0));
        for filter in [&mut predicted, &mut plain] {
            filter.smooth(&frame("jawOpen", 0.2), 100);
        }
        let high = predicted.smooth(&frame("jawOpen", 1.0), 133)[&channel("jawOpen")];
        let base = plain.smooth(&frame("jawOpen", 1.0), 133)[&channel("jawOpen")];
        assert!(high <= 1.0 && high >= base);
        // Filter state is identical, so the next unpredicted output agrees.
        let next_predicted = predicted.smooth(&frame("jawOpen", 0.0), 166)[&channel("jawOpen")];
        let next_plain = plain.smooth(&frame("jawOpen", 0.0), 166)[&channel("jawOpen")];
        assert!(next_predicted.is_finite() && next_plain.is_finite());
        assert_eq!(
            predicted.states[&channel("jawOpen")].x.to_bits(),
            plain.states[&channel("jawOpen")].x.to_bits()
        );
    }

    #[test]
    fn absent_channel_keeps_its_state() {
        let mut filter = LegacyFilter::one_euro(params(0.0));
        filter.smooth(&frame("jawOpen", 0.4), 100);
        filter.smooth(&frame("browInnerUp", 0.1), 133);
        assert_eq!(filter.states[&channel("jawOpen")].x, 0.4);
    }

    #[test]
    fn non_advancing_timestamp_passes_through() {
        let mut filter = LegacyFilter::one_euro(params(0.0));
        filter.smooth(&frame("jawOpen", 0.4), 100);
        let out = filter.smooth(&frame("jawOpen", 0.9), 100);
        assert_eq!(out[&channel("jawOpen")], 0.9);
    }
}
