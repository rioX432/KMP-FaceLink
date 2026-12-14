//! The session registry is bounded and never reuses a handle value. Its own test binary, because
//! it fills the process-wide registry.

mod common;

use std::collections::BTreeSet;

use common::*;
use facelink_native::abi::*;
use facelink_native::layout::*;

#[test]
fn the_registry_is_bounded_and_handles_are_never_reused() {
    let valid = config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE);
    let mut seen = BTreeSet::new();
    let mut alive: Vec<u64> = (0..FLN_MAX_SESSIONS).map(|_| create(&valid)).collect();
    seen.extend(alive.iter().copied());
    let mut extra = 1u64;
    assert_eq!(
        unsafe { fln_session_create(&valid, &mut extra) },
        FLN_STATUS_CAPACITY
    );
    assert_eq!(extra, 0);
    // Release and recreate many times: slots are reused, handle values never are.
    for _ in 0..1000 {
        let released = alive.remove(0);
        assert_eq!(fln_session_release(released), FLN_STATUS_OK);
        let fresh = create(&valid);
        assert!(seen.insert(fresh), "handle {fresh:#x} was handed out twice");
        assert_eq!(fln_session_reset(released), FLN_STATUS_STALE_HANDLE);
        alive.push(fresh);
    }
    for handle in alive {
        assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    }
}
