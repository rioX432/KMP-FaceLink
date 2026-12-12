//! Lowering from sparse core output to the fixed-width legacy Live Link vectors.

use crate::channel::{Channel, CHANNEL_COUNT};
use crate::types::ObservedChannels;

/// Head pose as the legacy bridge carries it: rotation in degrees, translation in metres.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LegacyPose {
    pub pitch: f32,
    pub yaw: f32,
    pub roll: f32,
    pub position_x: f32,
    pub position_y: f32,
    pub position_z: f32,
}

/// Dense 52-float Live Link vector in wire order; channels that were not observed become 0.
pub fn lower_live_link(channels: &ObservedChannels) -> [f32; CHANNEL_COUNT] {
    let mut dense = [0.0_f32; CHANNEL_COUNT];
    for channel in Channel::all() {
        dense[channel.index()] = channels.get(&channel).copied().unwrap_or(0.0);
    }
    dense
}

/// The six pose floats in `[pitch, yaw, roll, x, y, z]` order; units are not converted.
pub fn lower_legacy_pose(pose: &LegacyPose) -> [f32; 6] {
    [
        pose.pitch,
        pose.yaw,
        pose.roll,
        pose.position_x,
        pose.position_y,
        pose.position_z,
    ]
}
