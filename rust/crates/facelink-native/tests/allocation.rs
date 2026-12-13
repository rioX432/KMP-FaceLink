//! Steady-state streaming through the C ABI leaves no net heap growth. A counting global allocator
//! tracks live bytes; its own test binary, so nothing else allocates concurrently.

mod common;

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicIsize, Ordering};

use common::*;
use facelink_native::abi::*;
use facelink_native::layout::*;

struct Counting;

static LIVE_BYTES: AtomicIsize = AtomicIsize::new(0);

unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        LIVE_BYTES.fetch_add(layout.size() as isize, Ordering::SeqCst);
        System.alloc(layout)
    }

    unsafe fn dealloc(&self, pointer: *mut u8, layout: Layout) {
        LIVE_BYTES.fetch_sub(layout.size() as isize, Ordering::SeqCst);
        System.dealloc(pointer, layout)
    }
}

#[global_allocator]
static ALLOCATOR: Counting = Counting;

const WARMUP_FRAMES: u64 = 200;
const MEASURED_FRAMES: u64 = 20_000;

fn frame(sequence: u64) -> Obs {
    let mut observation = Obs::tracked(sequence, 33 * sequence as i64);
    for index in (0..CHANNELS).step_by(3) {
        observation = observation.with(index, ((sequence + index as u64) % 100) as f32 / 100.0);
    }
    observation.head_pose = Some([1.0, 2.0, 3.0, 0.1, 0.2, 0.3]);
    observation
}

fn stream(handle: u64, range: std::ops::RangeInclusive<u64>) {
    let mut result = empty_result();
    let mut snapshot = FlnSnapshot::empty();
    for sequence in range {
        let observation = frame(sequence);
        let raw = observation.raw();
        assert_eq!(
            unsafe { fln_session_submit(handle, &raw, &mut result) },
            FLN_STATUS_OK
        );
        assert_eq!(result.frame_status, FLN_FRAME_ACCEPTED);
        if sequence % 2 == 0 {
            assert_eq!(
                unsafe { fln_session_read_latest(handle, &mut snapshot) },
                FLN_STATUS_OK
            );
        }
    }
}

#[test]
fn streaming_has_no_net_heap_growth() {
    for algorithm in [
        FLN_TEMPORAL_NONE,
        FLN_TEMPORAL_LEGACY_ONE_EURO,
        FLN_TEMPORAL_LEGACY_CATEGORY_AWARE,
        FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
    ] {
        let handle = create(&config(FLN_MODE_SELECTED, algorithm));
        stream(handle, 1..=WARMUP_FRAMES);
        let before = LIVE_BYTES.load(Ordering::SeqCst);
        stream(handle, WARMUP_FRAMES + 1..=WARMUP_FRAMES + MEASURED_FRAMES);
        let after = LIVE_BYTES.load(Ordering::SeqCst);
        assert_eq!(
            after - before,
            0,
            "algorithm {algorithm}: {} live bytes leaked over {MEASURED_FRAMES} frames",
            after - before
        );
        assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    }
}
