//! FaceLink processing core.
//!
//! The core owns no file, network or camera API: callers hand it sparse, already-extracted blend
//! shape coefficients, optionally with normalized landmarks and the source image size, and it
//! returns ordered, receipt-carrying outcomes. Landmark detection itself, native cameras and FFI
//! bindings are intentionally out of scope; the only landmark use is the verified MediaPipe aperture
//! readout for personal calibration.
//!
//! `face_tracking` holds plain data types that mirror the Kotlin `FaceTrackingData` frame snapshot
//! field for field; their only behaviour is the Kotlin constructor checks and small Kotlin helpers
//! (Live Link lowering, the six-float pose, combined gaze), and their JSON
//! codec lives in `facelink-replay`.

pub mod aperture;
pub mod calibration;
pub mod channel;
pub mod face_tracking;
pub mod legacy_adapter;
pub mod live_smoothing;
pub mod one_euro_legacy;
pub mod one_euro_timestamp;
pub mod selection;
pub mod session;
pub mod types;

pub use calibration::{
    fit_estimator_profile, fit_profile, CalibrationSample, CalibrationSetup, CalibrationSource,
    FitError, FrozenProfile,
};
pub use channel::{Channel, Region, CHANNEL_COUNT};
pub use session::{ConfigError, TrackingSession};
pub use types::*;
