//! JSONL replay runner around `facelink-core`. All file and JSON handling lives here, never in the core.

pub mod input;
pub mod json;
pub mod live;
pub mod output;
pub mod sha256;
pub mod snapshot;

use facelink_core::TrackingSession;

/// Everything that can make a replay fail; each variant means no output must be written.
#[derive(Debug)]
pub enum ReplayError {
    Input(input::InputError),
    Config(facelink_core::ConfigError),
    Smoothing(facelink_core::live_smoothing::LiveSmoothingError),
    Snapshot(facelink_core::face_tracking::SnapshotError),
}

impl std::fmt::Display for ReplayError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ReplayError::Input(error) => write!(f, "invalid replay input: {error}"),
            ReplayError::Config(error) => write!(f, "invalid processing configuration: {error}"),
            ReplayError::Smoothing(error) => write!(f, "{error}"),
            ReplayError::Snapshot(error) => write!(f, "invalid face tracking snapshot: {error}"),
        }
    }
}

impl std::error::Error for ReplayError {}

/// Replays `input` and returns the complete output file text. A header declaring
/// `facelink-live-smoother-replay/1` selects the live-smoother runner; a first line declaring
/// `facelink-face-tracking-snapshot/1` selects the snapshot round trip, which re-encodes every row
/// and does not use `source_sha`; anything else is read as `facelink-observation-replay/1`.
pub fn run_replay(input: &[u8], source_sha: &str) -> Result<String, ReplayError> {
    if snapshot::declares_snapshot_schema(input) {
        return snapshot::run_snapshot_round_trip(input).map_err(ReplayError::Snapshot);
    }
    if live::declares_live_schema(input) {
        let replay = live::parse_live(input).map_err(ReplayError::Input)?;
        return live::run_live(&replay, source_sha, &sha256::hex_digest(input))
            .map_err(ReplayError::Smoothing);
    }
    let replay = input::parse_replay(input).map_err(ReplayError::Input)?;
    let input_sha256 = sha256::hex_digest(input);
    let supported_subset = if replay.header.is_landmark_input() {
        output::LANDMARK_SUPPORTED_SUBSET
    } else {
        output::SUPPORTED_SUBSET
    };
    let mut session = TrackingSession::new(replay.header.config).map_err(ReplayError::Config)?;
    let outcomes: Vec<_> = replay
        .frames
        .iter()
        .map(|frame| session.process(frame))
        .collect();
    Ok(output::render(
        &output::OutputHeader {
            fixture_id: &replay.header.fixture_id,
            run_id: &replay.header.run_id,
            source_sha,
            input_sha256: &input_sha256,
            supported_subset,
        },
        &outcomes,
    ))
}
