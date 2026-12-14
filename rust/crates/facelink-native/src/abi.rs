//! The versioned C ABI over [`NativeSession`]. Declarations: `include/facelink_native.h`.
//!
//! Sessions are named by opaque `u64` handles from a process-wide registry. A handle is never
//! reused: a released (stale) handle is refused with `FLN_STATUS_STALE_HANDLE` instead of touching
//! freed memory. Every call on one session takes that session's mutex, so calls may come from any
//! thread and a reader never sees half of one snapshot and half of another. Every entry point
//! catches panics and reports `FLN_STATUS_PANIC`; a session that panicked while locked reports
//! `FLN_STATUS_POISONED` until it is released.
//!
//! Pointer arguments are checked for null only: a dangling, misaligned or too-short caller buffer
//! is undefined behaviour that no check here can detect, which is why the functions are `unsafe`.

use std::cell::RefCell;
use std::ffi::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr::addr_of;
use std::sync::{Arc, Mutex, MutexGuard};

use facelink_core::face_tracking::BlendShapeValues;
use facelink_core::{
    CategoryParams, Channel, OneEuroParams, SourceContext, TemporalConfig, CHANNEL_COUNT,
};

use crate::layout::*;
use crate::session::{
    mode_from_code, rejection_code, status_code, temporal_from_code, HeadPose, NativeSession,
    Observation, SessionConfig, HEAD_MATRIX_LEN,
};

/// A call failure: the status returned to C and the message kept for `fln_last_error`.
struct Failure {
    status: i32,
    message: String,
}

impl Failure {
    fn new(status: i32, message: impl Into<String>) -> Self {
        Failure {
            status,
            message: message.into(),
        }
    }
}

type Call = Result<(), Failure>;

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn set_last_error(message: &str) {
    LAST_ERROR.with(|cell| {
        let mut text = cell.borrow_mut();
        text.clear();
        text.push_str(message);
    });
}

/// Runs one entry point: panics become `FLN_STATUS_PANIC`, failures set the thread's last error.
fn guard(body: impl FnOnce() -> Call) -> i32 {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(Ok(())) => FLN_STATUS_OK,
        Ok(Err(failure)) => {
            set_last_error(&failure.message);
            failure.status
        }
        Err(payload) => {
            let detail = payload
                .downcast_ref::<&str>()
                .map(|text| (*text).to_owned())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "non-string panic payload".to_owned());
            set_last_error(&format!("panic caught at the C boundary: {detail}"));
            FLN_STATUS_PANIC
        }
    }
}

/// A session plus the source identity strings of its last observation, reused across frames.
struct SessionEntry {
    session: NativeSession,
    source: SourceContext,
}

struct Slot {
    generation: u32,
    entry: Option<Arc<Mutex<SessionEntry>>>,
}

struct Registry {
    slots: Vec<Slot>,
}

static REGISTRY: Mutex<Registry> = Mutex::new(Registry { slots: Vec::new() });

const HANDLE_INDEX_MASK: u64 = 0xFFFF_FFFF;
const HANDLE_GENERATION_SHIFT: u32 = 32;

fn registry() -> MutexGuard<'static, Registry> {
    // The registry holds only slot bookkeeping, which no panic can leave half-updated.
    REGISTRY
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn register(entry: SessionEntry) -> Result<u64, Failure> {
    let mut registry = registry();
    let free = registry
        .slots
        .iter()
        .position(|slot| slot.entry.is_none() && slot.generation < u32::MAX);
    let index = match free {
        Some(index) => index,
        None if registry.slots.len() < FLN_MAX_SESSIONS as usize => {
            registry.slots.push(Slot {
                generation: 0,
                entry: None,
            });
            registry.slots.len() - 1
        }
        None => {
            return Err(Failure::new(
                FLN_STATUS_CAPACITY,
                format!("at most {FLN_MAX_SESSIONS} sessions may be alive at once"),
            ))
        }
    };
    let slot = &mut registry.slots[index];
    slot.generation += 1;
    slot.entry = Some(Arc::new(Mutex::new(entry)));
    let index = u64::try_from(index).expect("slot index fits in u64") + 1;
    Ok((u64::from(slot.generation) << HANDLE_GENERATION_SHIFT) | index)
}

fn slot_of(handle: u64) -> Option<(usize, u32)> {
    let index = usize::try_from(handle & HANDLE_INDEX_MASK)
        .ok()?
        .checked_sub(1)?;
    let generation = u32::try_from(handle >> HANDLE_GENERATION_SHIFT).ok()?;
    Some((index, generation))
}

fn stale(handle: u64) -> Failure {
    Failure::new(
        FLN_STATUS_STALE_HANDLE,
        format!("session handle {handle:#x} is not alive (never created or already released)"),
    )
}

fn lookup(handle: u64) -> Result<Arc<Mutex<SessionEntry>>, Failure> {
    let (index, generation) = slot_of(handle).ok_or_else(|| stale(handle))?;
    let registry = registry();
    registry
        .slots
        .get(index)
        .filter(|slot| slot.generation == generation)
        .and_then(|slot| slot.entry.clone())
        .ok_or_else(|| stale(handle))
}

fn with_session<T>(
    handle: u64,
    body: impl FnOnce(&mut SessionEntry) -> Result<T, Failure>,
) -> Result<T, Failure> {
    let entry = lookup(handle)?;
    let mut locked = entry.lock().map_err(|_| {
        Failure::new(
            FLN_STATUS_POISONED,
            "the session panicked while in use; release it and create a new one",
        )
    })?;
    body(&mut locked)
}

fn require<T>(pointer: *const T, name: &str) -> Result<(), Failure> {
    if pointer.is_null() {
        Err(Failure::new(
            FLN_STATUS_NULL_ARGUMENT,
            format!("{name} is NULL"),
        ))
    } else {
        Ok(())
    }
}

/// Reads `struct_size` from the start of a caller struct and compares it with `T`'s size.
///
/// # Safety
/// `pointer` is non-null and points to at least four readable bytes.
unsafe fn check_size<T>(pointer: *const T, name: &str) -> Call {
    let declared = pointer.cast::<u32>().read_unaligned();
    let expected = size_u32::<T>();
    if declared == expected {
        Ok(())
    } else {
        Err(Failure::new(
            FLN_STATUS_STRUCT_SIZE_MISMATCH,
            format!("{name}.struct_size is {declared}, this library expects {expected}"),
        ))
    }
}

/// Borrows a UTF-8 span; `{NULL, 0}` is the empty string.
///
/// # Safety
/// A non-null `span.ptr` points to `span.len` readable bytes that stay valid during the call.
unsafe fn utf8<'a>(span: FlnUtf8, name: &str) -> Result<&'a str, Failure> {
    if span.len > FLN_MAX_ID_BYTES as usize {
        return Err(Failure::new(
            FLN_STATUS_BUFFER_LENGTH,
            format!(
                "{name} is {} bytes, at most {FLN_MAX_ID_BYTES} are accepted",
                span.len
            ),
        ));
    }
    if span.ptr.is_null() {
        return if span.len == 0 {
            Ok("")
        } else {
            Err(Failure::new(
                FLN_STATUS_NULL_ARGUMENT,
                format!("{name}.ptr is NULL with a non-zero length"),
            ))
        };
    }
    let bytes = std::slice::from_raw_parts(span.ptr, span.len);
    std::str::from_utf8(bytes)
        .map_err(|_| Failure::new(FLN_STATUS_INVALID_UTF8, format!("{name} is not UTF-8")))
}

fn params(params: FlnOneEuroParams) -> OneEuroParams {
    OneEuroParams {
        min_cutoff: params.min_cutoff_hz,
        beta: params.beta,
        d_cutoff: params.d_cutoff_hz,
        prediction_ms: params.prediction_ms,
    }
}

/// Converts and version-checks a caller config.
///
/// # Safety
/// `config` is non-null and points to a readable `FlnSessionConfig` of the declared size.
unsafe fn session_config(config: *const FlnSessionConfig) -> Result<SessionConfig, Failure> {
    let declared_size = config.cast::<u32>().read_unaligned();
    if declared_size >= 8 {
        let abi = addr_of!((*config).abi_version).read_unaligned();
        if abi != FLN_ABI_VERSION {
            return Err(Failure::new(
                FLN_STATUS_ABI_VERSION_MISMATCH,
                format!("caller ABI version {abi}, library ABI version {FLN_ABI_VERSION}"),
            ));
        }
    }
    check_size(config, "config")?;
    let config = config.read_unaligned();
    let configuration_id = utf8(config.configuration_id, "config.configuration_id")?.to_owned();
    let invalid = |what: String| Failure::new(FLN_STATUS_INVALID_CONFIG, what);
    let mode = mode_from_code(config.mode)
        .ok_or_else(|| invalid(format!("unknown processing mode {}", config.mode)))?;
    let algorithm = temporal_from_code(config.temporal_algorithm).ok_or_else(|| {
        invalid(format!(
            "unknown temporal algorithm {}",
            config.temporal_algorithm
        ))
    })?;
    let category = |index: u32| params(config.categories[index as usize]);
    Ok(SessionConfig {
        configuration_id,
        mode,
        temporal: TemporalConfig {
            algorithm,
            one_euro: params(config.one_euro),
            categories: CategoryParams {
                mouth: category(FLN_CATEGORY_MOUTH),
                eye: category(FLN_CATEGORY_EYE),
                brow: category(FLN_CATEGORY_BROW),
                cheek: category(FLN_CATEGORY_CHEEK),
                jaw: category(FLN_CATEGORY_JAW),
                other: category(FLN_CATEGORY_OTHER),
            },
            reset_gap_ms: config.reset_gap_ms,
        },
    })
}

fn invalid_observation(message: impl Into<String>) -> Failure {
    Failure::new(FLN_STATUS_INVALID_OBSERVATION, message)
}

fn check_observation_header(observation: &FlnObservation) -> Call {
    if observation.schema_version != FLN_OBSERVATION_SCHEMA_V1 {
        return Err(Failure::new(
            FLN_STATUS_UNKNOWN_SCHEMA,
            format!(
                "observation schema_version {} is not {FLN_OBSERVATION_SCHEMA_V1}",
                observation.schema_version
            ),
        ));
    }
    if observation.timestamp_domain != FLN_CLOCK_HOST_MONOTONIC_MS {
        return Err(Failure::new(
            FLN_STATUS_UNKNOWN_SCHEMA,
            format!(
                "timestamp_domain {} is not FLN_CLOCK_HOST_MONOTONIC_MS",
                observation.timestamp_domain
            ),
        ));
    }
    if observation.flags & !FLN_OBS_KNOWN_FLAGS != 0 {
        return Err(invalid_observation(format!(
            "unknown observation flags {:#x}",
            observation.flags & !FLN_OBS_KNOWN_FLAGS
        )));
    }
    if observation.reserved0 != 0 {
        return Err(invalid_observation("reserved0 must be 0"));
    }
    if observation.is_tracking > 1 {
        return Err(invalid_observation("is_tracking must be 0 or 1"));
    }
    if observation.flags & FLN_OBS_HAS_RESULT_TIMESTAMP == 0 && observation.result_timestamp_ms != 0
    {
        return Err(invalid_observation(
            "result_timestamp_ms must be 0 without FLN_OBS_HAS_RESULT_TIMESTAMP",
        ));
    }
    Ok(())
}

/// Reads the 52-float span selected by `present_mask` into a sparse map.
///
/// # Safety
/// A non-null `observation.blend_shapes` points to `blend_shapes_len` readable floats.
unsafe fn blend_shapes(observation: &FlnObservation) -> Result<BlendShapeValues, Failure> {
    let mask = observation.present_mask;
    if mask >> CHANNEL_COUNT != 0 {
        return Err(invalid_observation(format!(
            "present_mask sets bits above channel {}",
            CHANNEL_COUNT - 1
        )));
    }
    let mut values = BlendShapeValues::new();
    if observation.blend_shapes.is_null() && observation.blend_shapes_len == 0 {
        return if mask == 0 {
            Ok(values)
        } else {
            Err(Failure::new(
                FLN_STATUS_NULL_ARGUMENT,
                "blend_shapes is NULL but present_mask is not 0",
            ))
        };
    }
    if observation.blend_shapes_len != CHANNEL_COUNT {
        return Err(Failure::new(
            FLN_STATUS_BUFFER_LENGTH,
            format!(
                "blend_shapes_len is {}, it must be {CHANNEL_COUNT}",
                observation.blend_shapes_len
            ),
        ));
    }
    require(observation.blend_shapes, "blend_shapes")?;
    let dense = std::slice::from_raw_parts(observation.blend_shapes, CHANNEL_COUNT);
    for channel in Channel::all() {
        if mask & (1 << channel.index()) != 0 {
            values.set(channel, Some(dense[channel.index()]));
        }
    }
    Ok(values)
}

fn head_pose(observation: &FlnObservation) -> Result<Option<HeadPose>, Failure> {
    let has_pose = observation.flags & FLN_OBS_HAS_HEAD_POSE != 0;
    let has_matrix = observation.flags & FLN_OBS_HAS_HEAD_MATRIX != 0;
    if has_matrix && !has_pose {
        return Err(invalid_observation(
            "FLN_OBS_HAS_HEAD_MATRIX requires FLN_OBS_HAS_HEAD_POSE",
        ));
    }
    let expected_space = if has_pose {
        FLN_HEAD_SPACE_LEGACY_EULER_DEG_M
    } else {
        0
    };
    if observation.head_space != expected_space {
        return Err(Failure::new(
            FLN_STATUS_UNKNOWN_SCHEMA,
            format!(
                "head_space {} where {expected_space} is required",
                observation.head_space
            ),
        ));
    }
    let expected_layout = if has_matrix {
        FLN_MATRIX_COLUMN_MAJOR
    } else {
        0
    };
    if observation.matrix_layout != expected_layout {
        return Err(Failure::new(
            FLN_STATUS_UNKNOWN_SCHEMA,
            format!(
                "matrix_layout {} where {expected_layout} is required",
                observation.matrix_layout
            ),
        ));
    }
    Ok(has_pose.then(|| HeadPose {
        pose: observation.head_pose,
        matrix: has_matrix.then_some::<[f32; HEAD_MATRIX_LEN]>(observation.head_matrix),
    }))
}

fn update_source(
    cached: &mut SourceContext,
    session_id: &str,
    configuration_id: &str,
    raw: &FlnObservation,
) {
    if cached.session_id != session_id {
        cached.session_id.clear();
        cached.session_id.push_str(session_id);
    }
    if cached.source_configuration_id != configuration_id {
        cached.source_configuration_id.clear();
        cached.source_configuration_id.push_str(configuration_id);
    }
    cached.epoch_id = raw.epoch_id;
    cached.processing_revision = raw.processing_revision;
}

/// Converts, validates and submits one caller observation.
///
/// # Safety
/// `observation` is non-null and readable, and its spans are valid as documented in the header.
unsafe fn submit(
    entry: &mut SessionEntry,
    observation: *const FlnObservation,
) -> Result<FlnSubmitResult, Failure> {
    check_size(observation, "observation")?;
    let raw = observation.read_unaligned();
    check_observation_header(&raw)?;
    let blend_shapes = blend_shapes(&raw)?;
    let head = head_pose(&raw)?;
    let session_id = utf8(raw.source_session_id, "observation.source_session_id")?;
    let configuration_id = utf8(
        raw.source_configuration_id,
        "observation.source_configuration_id",
    )?;
    update_source(&mut entry.source, session_id, configuration_id, &raw);
    let observation = Observation {
        observation_sequence: raw.observation_sequence,
        timestamp_ms: raw.timestamp_ms,
        result_timestamp_ms: (raw.flags & FLN_OBS_HAS_RESULT_TIMESTAMP != 0)
            .then_some(raw.result_timestamp_ms),
        source: &entry.source,
        is_tracking: raw.is_tracking == 1,
        blend_shapes,
        head,
    };
    let outcome = entry
        .session
        .submit(&observation)
        .map_err(|error| invalid_observation(error.to_string()))?;
    Ok(FlnSubmitResult {
        struct_size: size_u32::<FlnSubmitResult>(),
        frame_status: status_code(outcome.status),
        rejection: rejection_code(outcome.rejection),
        published: u32::from(outcome.published),
        session_generation: outcome.generation,
        snapshot_sequence: outcome.snapshot_sequence,
    })
}

/// Copies `text` as a NUL-terminated string; `out_len` receives its length without the NUL.
///
/// # Safety
/// A non-null `buffer` points to `capacity` writable bytes; a non-null `out_len` is writable.
unsafe fn copy_text(text: &str, buffer: *mut c_char, capacity: usize, out_len: *mut usize) -> Call {
    if !out_len.is_null() {
        out_len.write(text.len());
    }
    require(buffer, "buffer")?;
    if capacity <= text.len() {
        return Err(Failure::new(
            FLN_STATUS_BUFFER_TOO_SMALL,
            format!(
                "buffer holds {capacity} bytes, {} are needed",
                text.len() + 1
            ),
        ));
    }
    std::ptr::copy_nonoverlapping(text.as_ptr(), buffer.cast::<u8>(), text.len());
    buffer.add(text.len()).write(0);
    Ok(())
}

/// The ABI version this library implements (`FLN_ABI_VERSION`).
#[no_mangle]
pub extern "C" fn fln_abi_version() -> u32 {
    FLN_ABI_VERSION
}

/// Fills `out` with this build's capabilities.
///
/// # Safety
/// `out` is NULL or points to a writable `FlnCapabilities` whose `struct_size` is set.
#[no_mangle]
pub unsafe extern "C" fn fln_get_capabilities(out: *mut FlnCapabilities) -> i32 {
    guard(|| {
        require(out, "out")?;
        check_size(out.cast_const(), "out")?;
        out.write_unaligned(FlnCapabilities {
            struct_size: size_u32::<FlnCapabilities>(),
            abi_version: FLN_ABI_VERSION,
            observation_schema: FLN_OBSERVATION_SCHEMA_V1,
            snapshot_schema: FLN_SNAPSHOT_SCHEMA_V1,
            channel_count: FLN_CHANNEL_COUNT,
            head_pose_len: FLN_HEAD_POSE_LEN,
            head_matrix_len: FLN_HEAD_MATRIX_LEN,
            max_sessions: FLN_MAX_SESSIONS,
            supported_features: SUPPORTED_FEATURES,
            unsupported_features: UNSUPPORTED_FEATURES,
        });
        Ok(())
    })
}

/// Copies the ARKit name of Live Link channel `index` (NUL-terminated) into `buffer`.
///
/// # Safety
/// `buffer` is NULL or points to `capacity` writable bytes; `out_len` is NULL or writable.
#[no_mangle]
pub unsafe extern "C" fn fln_channel_name(
    index: u32,
    buffer: *mut c_char,
    capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        let channel = usize::try_from(index)
            .ok()
            .and_then(Channel::from_index)
            .ok_or_else(|| {
                Failure::new(
                    FLN_STATUS_OUT_OF_RANGE,
                    format!("channel index {index} is not below {CHANNEL_COUNT}"),
                )
            })?;
        copy_text(channel.name(), buffer, capacity, out_len)
    })
}

/// Creates a session; `*out_handle` is set to the new handle, or to 0 on failure.
///
/// # Safety
/// `config` is NULL or a readable `FlnSessionConfig`; `out_handle` is NULL or writable.
#[no_mangle]
pub unsafe extern "C" fn fln_session_create(
    config: *const FlnSessionConfig,
    out_handle: *mut u64,
) -> i32 {
    guard(|| {
        require(out_handle.cast_const(), "out_handle")?;
        out_handle.write(0);
        require(config, "config")?;
        let config = session_config(config)?;
        let session = NativeSession::new(config)
            .map_err(|error| Failure::new(FLN_STATUS_INVALID_CONFIG, error.to_string()))?;
        let handle = register(SessionEntry {
            session,
            source: SourceContext {
                session_id: String::new(),
                epoch_id: 0,
                processing_revision: 0,
                source_configuration_id: String::new(),
            },
        })?;
        out_handle.write(handle);
        Ok(())
    })
}

/// Replaces the configuration; the session restarts (new generation, no snapshot).
/// On failure the session keeps running on its previous configuration.
///
/// # Safety
/// `config` is NULL or a readable `FlnSessionConfig`.
#[no_mangle]
pub unsafe extern "C" fn fln_session_configure(
    handle: u64,
    config: *const FlnSessionConfig,
) -> i32 {
    guard(|| {
        require(config, "config")?;
        let config = session_config(config)?;
        with_session(handle, |entry| {
            entry
                .session
                .reconfigure(config)
                .map_err(|error| Failure::new(FLN_STATUS_INVALID_CONFIG, error.to_string()))
        })
    })
}

/// Runs the core on one observation, synchronously on the calling thread.
///
/// Returns `FLN_STATUS_OK` whenever the core decided, including a core rejection, which is
/// reported in `out->frame_status` and `out->rejection`. Any other status means the observation
/// broke the ABI contract, the core never saw it and nothing changed.
///
/// # Safety
/// `observation` is NULL or readable with valid spans; `out` is NULL or a writable
/// `FlnSubmitResult` whose `struct_size` is set.
#[no_mangle]
pub unsafe extern "C" fn fln_session_submit(
    handle: u64,
    observation: *const FlnObservation,
    out: *mut FlnSubmitResult,
) -> i32 {
    guard(|| {
        require(observation, "observation")?;
        require(out.cast_const(), "out")?;
        check_size(out.cast_const(), "out")?;
        let result = with_session(handle, |entry| submit(entry, observation))?;
        out.write_unaligned(result);
        Ok(())
    })
}

/// Copies the latest complete snapshot into `out`; `FLN_STATUS_NO_SNAPSHOT` (and `out` untouched)
/// when nothing was published since create, reset or configure.
///
/// # Safety
/// `out` is NULL or a writable `FlnSnapshot` whose `struct_size` is set.
#[no_mangle]
pub unsafe extern "C" fn fln_session_read_latest(handle: u64, out: *mut FlnSnapshot) -> i32 {
    guard(|| {
        require(out.cast_const(), "out")?;
        check_size(out.cast_const(), "out")?;
        with_session(handle, |entry| {
            let mut snapshot = FlnSnapshot::empty();
            if entry.session.read_latest(&mut snapshot) {
                out.write_unaligned(snapshot);
                Ok(())
            } else {
                Err(Failure::new(
                    FLN_STATUS_NO_SNAPSHOT,
                    "no snapshot was published since the session (re)started",
                ))
            }
        })
    })
}

/// Restarts the session on its configuration: new generation, fresh core, no snapshot.
#[no_mangle]
pub extern "C" fn fln_session_reset(handle: u64) -> i32 {
    guard(|| {
        with_session(handle, |entry| {
            entry.session.reset();
            Ok(())
        })
    })
}

/// Releases a session. The handle is stale afterwards; a second release is refused.
/// A call already running on another thread finishes on the released session safely.
#[no_mangle]
pub extern "C" fn fln_session_release(handle: u64) -> i32 {
    guard(|| {
        let (index, generation) = slot_of(handle).ok_or_else(|| stale(handle))?;
        let removed = {
            let mut registry = registry();
            registry
                .slots
                .get_mut(index)
                .filter(|slot| slot.generation == generation)
                .and_then(|slot| slot.entry.take())
        };
        // Dropped outside the registry lock, after any in-flight call releases its reference.
        removed.map(drop).ok_or_else(|| stale(handle))
    })
}

/// Copies the message of the last failed call on this thread (NUL-terminated) into `buffer`.
/// Successful calls do not clear it. An empty message means no call on this thread has failed.
///
/// # Safety
/// `buffer` is NULL or points to `capacity` writable bytes; `out_len` is NULL or writable.
#[no_mangle]
pub unsafe extern "C" fn fln_last_error(
    buffer: *mut c_char,
    capacity: usize,
    out_len: *mut usize,
) -> i32 {
    let message = LAST_ERROR.with(|cell| cell.borrow().clone());
    // Not routed through `guard`, so reading the message never overwrites it.
    match catch_unwind(AssertUnwindSafe(|| {
        copy_text(&message, buffer, capacity, out_len)
    })) {
        Ok(Ok(())) => FLN_STATUS_OK,
        Ok(Err(failure)) => failure.status,
        Err(_) => FLN_STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_panic_inside_an_entry_point_becomes_a_status_and_a_message() {
        let status = guard(|| panic!("deliberate test panic"));
        assert_eq!(status, FLN_STATUS_PANIC);
        let message = LAST_ERROR.with(|cell| cell.borrow().clone());
        assert!(message.contains("deliberate test panic"), "{message}");
    }

    #[test]
    fn a_session_that_panicked_while_locked_is_poisoned_until_released() {
        let config = SessionConfig {
            configuration_id: "poison".into(),
            mode: facelink_core::ProcessingMode::Shadow,
            temporal: TemporalConfig {
                algorithm: facelink_core::TemporalAlgorithm::None,
                one_euro: OneEuroParams {
                    min_cutoff: 1.0,
                    beta: 0.0,
                    d_cutoff: 1.0,
                    prediction_ms: 0.0,
                },
                categories: CategoryParams {
                    mouth: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                    eye: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                    brow: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                    cheek: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                    jaw: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                    other: OneEuroParams {
                        min_cutoff: 1.0,
                        beta: 0.0,
                        d_cutoff: 1.0,
                        prediction_ms: 0.0,
                    },
                },
                reset_gap_ms: 250,
            },
        };
        let handle = register(SessionEntry {
            session: NativeSession::new(config).unwrap(),
            source: SourceContext {
                session_id: String::new(),
                epoch_id: 0,
                processing_revision: 0,
                source_configuration_id: String::new(),
            },
        })
        .unwrap_or_else(|failure| panic!("{}", failure.message));
        let status =
            guard(|| with_session(handle, |_| panic!("panic while the session is locked")));
        assert_eq!(status, FLN_STATUS_PANIC);
        assert_eq!(fln_session_reset(handle), FLN_STATUS_POISONED);
        assert_eq!(fln_session_release(handle), FLN_STATUS_OK);
        assert_eq!(fln_session_release(handle), FLN_STATUS_STALE_HANDLE);
    }

    #[test]
    fn malformed_handles_are_stale_not_out_of_bounds() {
        for handle in [0, 1, u64::MAX, 1 << 32, (1 << 32) | HANDLE_INDEX_MASK] {
            assert_eq!(
                fln_session_reset(handle),
                FLN_STATUS_STALE_HANDLE,
                "{handle:#x}"
            );
        }
    }
}
