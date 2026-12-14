//! Native session boundary over `facelink-core`, for hosts that run their own camera and estimator
//! and want FaceLink's numeric state without a Kotlin runtime or per-frame JSON.
//!
//! Two faces of one implementation:
//!
//! - [`session::NativeSession`], the safe Rust API: submit one [`session::Observation`]
//!   (sparse 52-channel coefficients in Live Link order, source identity, capture clock, optional
//!   head pose), read the latest [`layout::FlnSnapshot`].
//! - [`abi`], the versioned C ABI declared in `include/facelink_native.h`, built as `cdylib` and
//!   `staticlib`. It forwards to the same `NativeSession`.
//!
//! The host owns the camera, permissions, lifecycle and inference runtime. This crate owns only
//! the core's numeric state: ordering, source latch, temporal filtering and the raw / processed /
//! published planes. Head pose is carried through unprocessed. Nothing here renders.

pub mod abi;
pub mod layout;
pub mod session;

pub use layout::FlnSnapshot;
pub use session::{
    HeadPose, NativeSession, Observation, ObservationError, SessionConfig, SubmitOutcome,
};
