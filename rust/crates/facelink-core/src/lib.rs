//! Coefficient-only FaceLink processing core.
//!
//! The core owns no file, network or camera API: callers hand it sparse, already-extracted blend
//! shape coefficients and it returns ordered, receipt-carrying outcomes. Landmark and aperture
//! extraction, native cameras and FFI bindings are intentionally out of scope.

pub mod calibration;
pub mod channel;
pub mod legacy_adapter;
pub mod one_euro_legacy;
pub mod one_euro_timestamp;
pub mod selection;
pub mod session;
pub mod types;

pub use calibration::{fit_estimator_profile, CalibrationSample, FitError, FrozenProfile};
pub use channel::{Channel, Region, CHANNEL_COUNT};
pub use session::{ConfigError, TrackingSession};
pub use types::*;
