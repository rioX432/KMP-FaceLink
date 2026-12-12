//! TIMESTAMP_CATEGORY_V1: per-channel One Euro driven by source timestamps, f64 state, no prediction.

use std::collections::BTreeMap;

use crate::channel::{Channel, Region};
use crate::types::{CategoryParams, ObservedChannels, OneEuroParams};

const MILLIS_PER_SECOND: f64 = 1000.0;

#[derive(Clone, Copy)]
struct ChannelState {
    raw: f64,
    filtered: f64,
    derivative: f64,
    timestamp_ms: i64,
}

pub struct TimestampFilter {
    categories: CategoryParams,
    reset_gap_ms: i64,
    states: BTreeMap<Channel, ChannelState>,
}

impl TimestampFilter {
    /// `reset_gap_ms` is a strict threshold: a gap equal to it still filters normally.
    pub fn new(categories: CategoryParams, reset_gap_ms: i64) -> Self {
        TimestampFilter {
            categories,
            reset_gap_ms,
            states: BTreeMap::new(),
        }
    }

    pub fn reset(&mut self) {
        self.states.clear();
    }

    /// Callers must have rejected duplicate and regressed timestamps; a channel absent from `data` loses its history.
    pub fn smooth(&mut self, data: &ObservedChannels, timestamp_ms: i64) -> ObservedChannels {
        self.states.retain(|channel, _| data.contains_key(channel));
        let mut result = ObservedChannels::new();
        for (&channel, &raw_value) in data {
            let raw = f64::from(raw_value);
            let next = match self.states.get(&channel) {
                Some(previous) if timestamp_ms - previous.timestamp_ms <= self.reset_gap_ms => {
                    self.advance(channel, *previous, raw, timestamp_ms)
                }
                _ => ChannelState {
                    raw,
                    filtered: raw,
                    derivative: 0.0,
                    timestamp_ms,
                },
            };
            self.states.insert(channel, next);
            result.insert(channel, next.filtered as f32);
        }
        result
    }

    fn advance(
        &self,
        channel: Channel,
        previous: ChannelState,
        raw: f64,
        timestamp_ms: i64,
    ) -> ChannelState {
        let params = self.params_for(channel);
        let dt = (timestamp_ms - previous.timestamp_ms) as f64 / MILLIS_PER_SECOND;
        let raw_derivative = (raw - previous.raw) / dt;
        let d_alpha = smoothing_factor(dt, f64::from(params.d_cutoff));
        let derivative = d_alpha * raw_derivative + (1.0 - d_alpha) * previous.derivative;
        let cutoff = f64::from(params.min_cutoff) + f64::from(params.beta) * derivative.abs();
        let alpha = smoothing_factor(dt, cutoff);
        let filtered = alpha * raw + (1.0 - alpha) * previous.filtered;
        ChannelState {
            raw,
            filtered,
            derivative,
            timestamp_ms,
        }
    }

    fn params_for(&self, channel: Channel) -> OneEuroParams {
        match channel.region() {
            Region::Mouth => self.categories.mouth,
            Region::Eye => self.categories.eye,
            Region::Brow => self.categories.brow,
            Region::Cheek => self.categories.cheek,
            Region::Jaw => self.categories.jaw,
            Region::Other => self.categories.other,
        }
    }
}

fn smoothing_factor(dt: f64, cutoff: f64) -> f64 {
    let r = 2.0 * std::f64::consts::PI * cutoff * dt;
    r / (1.0 + r)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unit() -> OneEuroParams {
        OneEuroParams {
            min_cutoff: 1.0,
            beta: 0.0,
            d_cutoff: 1.0,
            prediction_ms: 0.0,
        }
    }

    fn categories() -> CategoryParams {
        CategoryParams {
            mouth: unit(),
            eye: unit(),
            brow: unit(),
            cheek: unit(),
            jaw: unit(),
            other: unit(),
        }
    }

    fn jaw() -> Channel {
        Channel::from_name("jawOpen").expect("channel")
    }

    fn eye() -> Channel {
        Channel::from_name("eyeBlinkLeft").expect("channel")
    }

    fn one(channel: Channel, value: f32) -> ObservedChannels {
        ObservedChannels::from([(channel, value)])
    }

    /// F02: hand-evaluated f64 oracle for min_cutoff 1 Hz, beta 0, d_cutoff 1 Hz, dt 0.1 s.
    #[test]
    fn matches_the_scalar_oracle() {
        let mut filter = TimestampFilter::new(categories(), 250);
        assert_eq!(filter.smooth(&one(jaw(), 0.0), 100)[&jaw()], 0.0);
        let second = filter.smooth(&one(jaw(), 1.0), 200)[&jaw()];

        let r = 2.0 * std::f64::consts::PI * 0.1;
        let alpha = r / (1.0 + r);
        // beta is 0, so the cutoff stays at min_cutoff and the same alpha applies to the value.
        let expected = alpha * 1.0 + (1.0 - alpha) * 0.0;
        assert!(
            (f64::from(second) - expected).abs() < 1e-6,
            "{second} vs {expected}"
        );
        assert!((f64::from(second) - 0.385_869_545_095_038).abs() < 1e-6);
    }

    /// F03: a channel missing in one frame stays absent and re-seeds from raw; others keep their state.
    #[test]
    fn missing_channel_reseeds_without_disturbing_others() {
        let mut filter = TimestampFilter::new(categories(), 250);
        let both = |jaw_value: f32, eye_value: f32| {
            ObservedChannels::from([(jaw(), jaw_value), (eye(), eye_value)])
        };
        filter.smooth(&both(0.0, 0.0), 100);
        let middle = filter.smooth(&one(jaw(), 1.0), 200);
        assert!(!middle.contains_key(&eye()));
        let last = filter.smooth(&both(1.0, 0.7), 300);
        assert_eq!(last[&eye()], 0.7, "eye re-seeds from its raw value");
        assert!(
            last[&jaw()] > middle[&jaw()] && last[&jaw()] < 1.0,
            "jaw keeps filtering"
        );
    }

    /// F04: a 250 ms gap filters normally; 251 ms resets to raw.
    #[test]
    fn gap_threshold_is_strictly_greater_than() {
        let mut at_limit = TimestampFilter::new(categories(), 250);
        at_limit.smooth(&one(jaw(), 0.0), 1000);
        let filtered = at_limit.smooth(&one(jaw(), 1.0), 1250)[&jaw()];
        assert!(filtered > 0.0 && filtered < 1.0);

        let mut beyond = TimestampFilter::new(categories(), 250);
        beyond.smooth(&one(jaw(), 0.0), 1000);
        assert_eq!(beyond.smooth(&one(jaw(), 1.0), 1251)[&jaw()], 1.0);
        assert_eq!(beyond.states[&jaw()].derivative, 0.0);
    }
}
