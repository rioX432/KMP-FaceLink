//! The 52 ARKit channel names and their smoothing regions.

/// Number of canonical channels.
pub const CHANNEL_COUNT: usize = 52;

/// Canonical ARKit names in Live Link wire order.
pub const CHANNEL_NAMES: [&str; CHANNEL_COUNT] = [
    "eyeBlinkLeft",
    "eyeLookDownLeft",
    "eyeLookInLeft",
    "eyeLookOutLeft",
    "eyeLookUpLeft",
    "eyeSquintLeft",
    "eyeWideLeft",
    "eyeBlinkRight",
    "eyeLookDownRight",
    "eyeLookInRight",
    "eyeLookOutRight",
    "eyeLookUpRight",
    "eyeSquintRight",
    "eyeWideRight",
    "jawForward",
    "jawLeft",
    "jawRight",
    "jawOpen",
    "mouthClose",
    "mouthFunnel",
    "mouthPucker",
    "mouthLeft",
    "mouthRight",
    "mouthSmileLeft",
    "mouthSmileRight",
    "mouthFrownLeft",
    "mouthFrownRight",
    "mouthDimpleLeft",
    "mouthDimpleRight",
    "mouthStretchLeft",
    "mouthStretchRight",
    "mouthRollLower",
    "mouthRollUpper",
    "mouthShrugLower",
    "mouthShrugUpper",
    "mouthPressLeft",
    "mouthPressRight",
    "mouthLowerDownLeft",
    "mouthLowerDownRight",
    "mouthUpperUpLeft",
    "mouthUpperUpRight",
    "browDownLeft",
    "browDownRight",
    "browInnerUp",
    "browOuterUpLeft",
    "browOuterUpRight",
    "cheekPuff",
    "cheekSquintLeft",
    "cheekSquintRight",
    "noseSneerLeft",
    "noseSneerRight",
    "tongueOut",
];

/// Smoothing category of a channel (Kotlin `BlendShape.category()`, with nose folded into `Other`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Region {
    Mouth,
    Eye,
    Brow,
    Cheek,
    Jaw,
    Other,
}

/// One canonical channel, ordered by its Live Link index.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Channel(u8);

impl Channel {
    /// Looks a channel up by its exact ARKit name; unknown names are not channels.
    pub fn from_name(name: &str) -> Option<Channel> {
        CHANNEL_NAMES
            .iter()
            .position(|candidate| *candidate == name)
            .and_then(Channel::from_index)
    }

    pub fn from_index(index: usize) -> Option<Channel> {
        u8::try_from(index)
            .ok()
            .filter(|value| usize::from(*value) < CHANNEL_COUNT)
            .map(Channel)
    }

    pub fn index(self) -> usize {
        usize::from(self.0)
    }

    pub fn name(self) -> &'static str {
        CHANNEL_NAMES[self.index()]
    }

    pub fn region(self) -> Region {
        let name = self.name();
        if name.starts_with("mouth") || name == "tongueOut" {
            Region::Mouth
        } else if name.starts_with("eye") {
            Region::Eye
        } else if name.starts_with("brow") {
            Region::Brow
        } else if name.starts_with("cheek") {
            Region::Cheek
        } else if name.starts_with("jaw") {
            Region::Jaw
        } else {
            Region::Other
        }
    }

    pub fn all() -> impl Iterator<Item = Channel> {
        (0..CHANNEL_COUNT).filter_map(Channel::from_index)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_round_trip_and_unknown_names_are_rejected() {
        for channel in Channel::all() {
            assert_eq!(Channel::from_name(channel.name()), Some(channel));
        }
        assert_eq!(Channel::all().count(), CHANNEL_COUNT);
        assert_eq!(Channel::from_name("EyeBlinkLeft"), None);
        assert_eq!(Channel::from_name(""), None);
    }

    #[test]
    fn regions_follow_the_kotlin_category_rule() {
        let region = |name: &str| Channel::from_name(name).map(Channel::region);
        assert_eq!(region("tongueOut"), Some(Region::Mouth));
        assert_eq!(region("mouthClose"), Some(Region::Mouth));
        assert_eq!(region("eyeBlinkLeft"), Some(Region::Eye));
        assert_eq!(region("browInnerUp"), Some(Region::Brow));
        assert_eq!(region("cheekPuff"), Some(Region::Cheek));
        assert_eq!(region("jawOpen"), Some(Region::Jaw));
        assert_eq!(region("noseSneerLeft"), Some(Region::Other));
    }
}
