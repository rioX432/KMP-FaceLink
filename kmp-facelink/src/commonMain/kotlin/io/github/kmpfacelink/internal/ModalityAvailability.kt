package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingModality

/**
 * Per-modality availability in a holistic session (#987).
 *
 * Transitions (all driven by [reduceModalityAvailability], with time supplied by the caller):
 * - [DISABLED] is fixed for modalities the configuration did not enable.
 * - Session start: every configured modality becomes [STARTING].
 * - Start failure: [STARTING] -> [FAILED] with the reason. It stays failed for the session; the only retry is an
 *   explicit stop/start of the composite, so there is no retry loop.
 * - First or later observation: [STARTING] or [STALLED] -> [ACTIVE].
 * - No observation for the stall timeout (or no first observation within the first-observation timeout):
 *   [ACTIVE]/[STARTING] -> [STALLED]. A later observation recovers it.
 * - Session stop: nothing is active until the next start.
 */
internal enum class ModalityStatus {
    DISABLED,
    STARTING,
    ACTIVE,
    STALLED,
    FAILED,
}

/** One modality's status, the reason for a non-healthy status, and the caller-clock times that drive timeouts. */
internal data class ModalityState(
    val status: ModalityStatus,
    val reason: String? = null,
    val startedAtNanos: Long? = null,
    val lastObservationNanos: Long? = null,
)

/**
 * Timeouts on the caller's monotonic clock. Defaults are policy choices, not measured thresholds: the stall timeout is
 * twice the frame interval of the slowest configurable thermal throttle (1 fps), so throttling alone does not mark a
 * modality stalled; the first-observation timeout leaves room for camera start after model loading.
 */
internal data class ModalityAvailabilityPolicy(
    val stallTimeoutNanos: Long = DEFAULT_STALL_TIMEOUT_NANOS,
    val firstObservationTimeoutNanos: Long = DEFAULT_FIRST_OBSERVATION_TIMEOUT_NANOS,
) {
    init {
        require(stallTimeoutNanos > 0) { "stallTimeoutNanos must be positive" }
        require(firstObservationTimeoutNanos > 0) { "firstObservationTimeoutNanos must be positive" }
    }

    companion object {
        const val DEFAULT_STALL_TIMEOUT_NANOS: Long = 2_000_000_000L
        const val DEFAULT_FIRST_OBSERVATION_TIMEOUT_NANOS: Long = 5_000_000_000L
    }
}

/** Snapshot of every modality's availability. */
internal data class ModalityAvailability(
    val configured: Set<TrackingModality>,
    val states: Map<TrackingModality, ModalityState>,
    val sessionActive: Boolean,
) {
    /** Modalities whose data may be emitted now. Empty while the session is stopped. */
    val activeModalities: Set<TrackingModality>
        get() = if (sessionActive) modalitiesWith(ModalityStatus.ACTIVE) else emptySet()

    /** Modalities that may still produce data in this session (starting, active or stalled). */
    val liveModalities: Set<TrackingModality>
        get() = if (!sessionActive) {
            emptySet()
        } else {
            states.filterValues { it.status in LIVE_STATUSES }.keys
        }

    val failedModalities: Set<TrackingModality>
        get() = modalitiesWith(ModalityStatus.FAILED)

    /** True when at least one modality is configured and every configured modality failed to start. */
    val allConfiguredFailed: Boolean
        get() = configured.isNotEmpty() && configured.all { states[it]?.status == ModalityStatus.FAILED }

    /** Human-readable reasons for failed or stalled modalities, or null when every configured modality is healthy. */
    fun problemSummary(): String? {
        val problems = configured.sortedBy { it.ordinal }.mapNotNull { modality ->
            val state = states[modality] ?: return@mapNotNull null
            when (state.status) {
                ModalityStatus.FAILED -> "$modality failed: ${state.reason}"
                ModalityStatus.STALLED -> "$modality stalled: ${state.reason}"
                else -> null
            }
        }
        return problems.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    private fun modalitiesWith(status: ModalityStatus): Set<TrackingModality> =
        states.filterValues { it.status == status }.keys

    companion object {
        /** Initial (stopped) availability for [configured] modalities; the rest are [ModalityStatus.DISABLED]. */
        fun initial(configured: Set<TrackingModality>): ModalityAvailability = ModalityAvailability(
            configured = configured,
            states = TrackingModality.entries.associateWith { modality ->
                ModalityState(if (modality in configured) ModalityStatus.STARTING else ModalityStatus.DISABLED)
            },
            sessionActive = false,
        )
    }
}

/** Inputs to the availability reducer. Every timed event carries the caller's monotonic clock in nanoseconds. */
internal sealed interface ModalityEvent {
    data class SessionStarted(val nowNanos: Long) : ModalityEvent
    data class StartFailed(val modality: TrackingModality, val reason: String) : ModalityEvent
    data class Observed(val modality: TrackingModality, val nowNanos: Long) : ModalityEvent
    data class ClockAdvanced(val nowNanos: Long) : ModalityEvent
    data object SessionStopped : ModalityEvent
}

/** Pure availability transition function; see [ModalityStatus] for the state machine. */
internal fun reduceModalityAvailability(
    current: ModalityAvailability,
    event: ModalityEvent,
    policy: ModalityAvailabilityPolicy = ModalityAvailabilityPolicy(),
): ModalityAvailability = when (event) {
    is ModalityEvent.SessionStarted -> current.copy(
        states = current.states.mapValues { (modality, state) ->
            if (modality in current.configured) {
                ModalityState(ModalityStatus.STARTING, startedAtNanos = event.nowNanos)
            } else {
                state
            }
        },
        sessionActive = true,
    )
    is ModalityEvent.StartFailed -> current.updateIfConfigured(event.modality) { state ->
        if (state.status == ModalityStatus.STARTING) {
            state.copy(status = ModalityStatus.FAILED, reason = event.reason)
        } else {
            state
        }
    }
    is ModalityEvent.Observed -> current.observe(event, policy)
    is ModalityEvent.ClockAdvanced -> current.applyTimeouts(event.nowNanos, policy)
    ModalityEvent.SessionStopped -> current.copy(sessionActive = false)
}

private fun ModalityAvailability.observe(
    event: ModalityEvent.Observed,
    policy: ModalityAvailabilityPolicy,
): ModalityAvailability {
    if (!sessionActive) return this
    val observed = updateIfConfigured(event.modality) { state ->
        when (state.status) {
            ModalityStatus.STARTING, ModalityStatus.ACTIVE, ModalityStatus.STALLED -> state.copy(
                status = ModalityStatus.ACTIVE,
                reason = null,
                lastObservationNanos = event.nowNanos,
            )
            // A failed tracker's value can only be a replay from an earlier session: never revive it implicitly.
            ModalityStatus.FAILED, ModalityStatus.DISABLED -> state
        }
    }
    return observed.applyTimeouts(event.nowNanos, policy)
}

private fun ModalityAvailability.applyTimeouts(
    nowNanos: Long,
    policy: ModalityAvailabilityPolicy,
): ModalityAvailability {
    if (!sessionActive) return this
    return copy(
        states = states.mapValues { (_, state) ->
            when (state.status) {
                ModalityStatus.ACTIVE -> {
                    val last = state.lastObservationNanos
                    if (last != null && nowNanos - last > policy.stallTimeoutNanos) {
                        state.copy(status = ModalityStatus.STALLED, reason = NO_RECENT_OBSERVATION)
                    } else {
                        state
                    }
                }
                ModalityStatus.STARTING -> {
                    val started = state.startedAtNanos
                    if (started != null && nowNanos - started > policy.firstObservationTimeoutNanos) {
                        state.copy(status = ModalityStatus.STALLED, reason = NO_FIRST_OBSERVATION)
                    } else {
                        state
                    }
                }
                else -> state
            }
        },
    )
}

private inline fun ModalityAvailability.updateIfConfigured(
    modality: TrackingModality,
    transform: (ModalityState) -> ModalityState,
): ModalityAvailability {
    if (modality !in configured) return this
    val state = states[modality] ?: return this
    return copy(states = states + (modality to transform(state)))
}

private val LIVE_STATUSES: Set<ModalityStatus> =
    setOf(ModalityStatus.STARTING, ModalityStatus.ACTIVE, ModalityStatus.STALLED)
private const val NO_RECENT_OBSERVATION: String = "no observation within the stall timeout"
private const val NO_FIRST_OBSERVATION: String = "no first observation within the start timeout"
