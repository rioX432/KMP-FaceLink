//! Lifecycle, ownership and concurrency of the C ABI: stop/restart, calls racing a release,
//! torn-read freedom under a concurrent writer, latest-wins backpressure, resets racing readers,
//! and per-thread last errors.

mod common;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;

use common::*;
use facelink_native::abi::*;
use facelink_native::layout::*;

const FRAME_MS: i64 = 33;

/// A frame whose every value encodes its sequence, so a torn snapshot is detectable.
fn encoded(sequence: u64) -> Obs {
    let value = (sequence % 1000) as f32 / 1000.0;
    let mut observation = Obs::tracked(sequence, 1000 + FRAME_MS * sequence as i64);
    for index in 0..CHANNELS {
        observation = observation.with(index, value);
    }
    observation.head_pose = Some([sequence as f32, 0.0, 0.0, 0.0, 0.0, 0.0]);
    observation
}

fn assert_consistent(snapshot: &FlnSnapshot) {
    let value = (snapshot.observation_sequence % 1000) as f32 / 1000.0;
    assert!(
        snapshot.raw.iter().all(|raw| *raw == value),
        "torn raw plane at {}",
        snapshot.observation_sequence
    );
    assert_eq!(
        snapshot.head_pose[0], snapshot.observation_sequence as f32,
        "torn head pose"
    );
    assert_eq!(snapshot.raw_present_mask, (1 << CHANNELS) - 1);
}

#[test]
fn stop_and_restart_runs_a_fresh_core_each_time() {
    for round in 0..3u64 {
        let handle = create(&config(
            FLN_MODE_SELECTED,
            FLN_TEMPORAL_TIMESTAMP_CATEGORY_V1,
        ));
        for sequence in 1..=20 {
            assert_eq!(
                submit(handle, &encoded(sequence)).frame_status,
                FLN_FRAME_ACCEPTED,
                "round {round}"
            );
        }
        assert_eq!(fln_session_reset(handle), FLN_STATUS_OK);
        assert_eq!(read(handle), Err(FLN_STATUS_NO_SNAPSHOT));
        // After a restart the same timestamps are accepted again: no ordering state survives.
        for sequence in 1..=20 {
            assert_eq!(
                submit(handle, &encoded(sequence)).frame_status,
                FLN_FRAME_ACCEPTED
            );
        }
        let snapshot = read(handle).unwrap();
        assert_eq!(
            (snapshot.session_generation, snapshot.snapshot_sequence),
            (2, 20)
        );
        assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    }
}

#[test]
fn calls_racing_a_release_either_complete_or_see_a_stale_handle() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let started = Arc::new(AtomicBool::new(false));
    let worker = {
        let started = Arc::clone(&started);
        thread::spawn(move || {
            let mut sequence = 1;
            loop {
                let observation = encoded(sequence);
                let (status, _) = submit_raw(handle, &observation.raw());
                started.store(true, Ordering::SeqCst);
                match status {
                    FLN_STATUS_OK => sequence += 1,
                    FLN_STATUS_STALE_HANDLE => return sequence,
                    other => panic!("unexpected status {other} racing a release"),
                }
            }
        })
    };
    while !started.load(Ordering::SeqCst) {
        thread::yield_now();
    }
    assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
    let submitted = worker.join().expect("worker");
    assert!(submitted >= 1);
    assert_eq!(read(handle), Err(FLN_STATUS_STALE_HANDLE));
    assert_eq!(
        submit_raw(handle, &encoded(submitted).raw()).0,
        FLN_STATUS_STALE_HANDLE,
        "late submit after release"
    );
}

#[test]
fn a_concurrent_reader_never_sees_a_torn_or_regressing_snapshot() {
    const FRAMES: u64 = 5_000;
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let done = Arc::new(AtomicBool::new(false));
    let reader = {
        let done = Arc::clone(&done);
        thread::spawn(move || {
            let mut last = 0u64;
            let mut reads = 0u64;
            while !done.load(Ordering::SeqCst) {
                if let Ok(snapshot) = read(handle) {
                    assert_consistent(&snapshot);
                    assert!(
                        snapshot.snapshot_sequence >= last,
                        "snapshot went backwards"
                    );
                    last = snapshot.snapshot_sequence;
                    reads += 1;
                }
            }
            reads
        })
    };
    for sequence in 1..=FRAMES {
        submit(handle, &encoded(sequence));
    }
    done.store(true, Ordering::SeqCst);
    let reads = reader.join().expect("reader");
    let last = read(handle).unwrap();
    assert_eq!(last.snapshot_sequence, FRAMES);
    assert!(reads > 0);
    // Every publish after the first either was read or is counted as replaced unread.
    assert!(last.unread_replaced < FRAMES);
    fln_session_release(handle);
}

#[test]
fn backpressure_is_latest_wins_and_counted() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    for sequence in 1..=1000 {
        submit(handle, &encoded(sequence));
    }
    let snapshot = read(handle).unwrap();
    assert_eq!(
        snapshot.observation_sequence, 1000,
        "only the latest is kept"
    );
    assert_eq!(snapshot.unread_replaced, 999);
    submit(handle, &encoded(1001));
    assert_eq!(
        read(handle).unwrap().unread_replaced,
        999,
        "the read snapshot was not lost"
    );
    // Reading again without a new publish returns the same snapshot.
    assert_eq!(read(handle).unwrap().observation_sequence, 1001);
    fln_session_release(handle);
}

#[test]
fn readers_racing_resets_never_see_an_older_generation() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    let done = Arc::new(AtomicBool::new(false));
    let reader = {
        let done = Arc::clone(&done);
        thread::spawn(move || {
            let mut generation = 0;
            while !done.load(Ordering::SeqCst) {
                if let Ok(snapshot) = read(handle) {
                    assert!(
                        snapshot.session_generation >= generation,
                        "pre-reset snapshot returned"
                    );
                    generation = snapshot.session_generation;
                    assert_consistent(&snapshot);
                }
            }
        })
    };
    for round in 0..200 {
        for sequence in 1..=5 {
            submit(handle, &encoded(sequence));
        }
        assert_eq!(fln_session_reset(handle), FLN_STATUS_OK, "round {round}");
    }
    done.store(true, Ordering::SeqCst);
    reader.join().expect("reader");
    assert_eq!(read(handle), Err(FLN_STATUS_NO_SNAPSHOT));
    fln_session_release(handle);
}

#[test]
fn last_error_is_per_thread() {
    let handle = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    fln_session_release(handle);
    assert_eq!(fln_session_release(handle), FLN_STATUS_STALE_HANDLE);
    let here = last_error();
    assert!(here.contains("not alive"), "{here}");
    let there = thread::spawn(last_error).join().expect("thread");
    assert_eq!(there, "", "another thread's failure leaked");
    // A successful call does not clear the message.
    let other = create(&config(FLN_MODE_SHADOW, FLN_TEMPORAL_NONE));
    assert_eq!(last_error(), here);
    fln_session_release(other);
}
