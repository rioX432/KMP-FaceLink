@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.api.FaceTracker
import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.experimental.ExperimentalTemporalConfig
import io.github.kmpfacelink.experimental.experimentalFacePackets
import io.github.kmpfacelink.model.CandidateReadiness
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.FaceTrackingData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One channel's values from a single packet. Every field comes from the same packet.
 *
 * - [raw]: the estimator value the candidate stage saw.
 * - [trial]: the final processed value (`packet.processedBlendShapes`), i.e. after candidate selection and the
 *   temporal stage. In SHADOW mode this is the value that would be published in SELECTED mode, so a temporal
 *   algorithm can be inspected without a calibration profile.
 * - [candidate], [candidateReadiness], [candidateProducerId]: the personal-calibration alternative proposed for this
 *   channel, if any. These describe the candidate stage only and are never the final trial value.
 * - [published]: what the packet actually publishes in the current mode.
 */
public data class DiagnosticChannelRow(
    val channel: EnrollmentChannel,
    val raw: Float?,
    val trial: Float?,
    val candidate: Float?,
    val candidateReadiness: CandidateReadiness?,
    val candidateProducerId: String?,
    val published: Float?,
)

/** Everything the diagnostic screen shows for one packet; published as one value so the UI never mixes frames. */
public class DiagnosticFrame(
    public val packet: ExperimentalFacePacket,
    public val runId: Int,
    public val rows: List<DiagnosticChannelRow>,
    public val sourceSummary: String,
    public val algorithmId: String,
    public val enrollment: EnrollmentSnapshot,
)

public data class SessionSettings(
    val mode: ExperimentalProcessingMode = ExperimentalProcessingMode.SHADOW,
    val temporal: ExperimentalTemporalAlgorithm = ExperimentalTemporalAlgorithm.NONE,
)

/**
 * One tracker's raw frames plus its lifecycle. A new source is created on every Start and released on every Stop,
 * so a stale replayed frame can never reach a new run.
 */
public class DiagnosticSource(
    public val tracker: FaceTracker?,
    public val frames: Flow<FaceTrackingData>,
    public val start: suspend () -> Unit,
    public val stop: suspend () -> Unit,
    public val release: () -> Unit,
)

/** Wraps a real tracker; [FaceTracker.stop] and [FaceTracker.release] are the only teardown calls. */
public fun FaceTracker.asDiagnosticSource(): DiagnosticSource = DiagnosticSource(
    tracker = this,
    frames = trackingData,
    start = { start() },
    stop = { stop() },
    release = { release() },
)

/**
 * Owns exactly one packet collector over a source's raw frame flow. A profile apply or mode change never restarts
 * the native source, because that would change the context the profile was fitted in: the collector is cancelled
 * and joined, then a new processor and run ID are created. Every command runs under one mutex, so commands from
 * separate UI coroutines cannot interleave and leave two collectors behind. `close()` does not take that mutex, so
 * use a single-threaded [scope] (Main on Android).
 */
public class ExperimentalSampleSession(
    private val scope: CoroutineScope,
    private val createSource: () -> DiagnosticSource,
    private val enrollment: EnrollmentController = EnrollmentController(),
) {
    private val lock = Mutex()
    private val frameState = MutableStateFlow<DiagnosticFrame?>(null)
    private val settingsState = MutableStateFlow(SessionSettings())
    private val runningState = MutableStateFlow(false)
    private val errorState = MutableStateFlow<String?>(null)
    private val trackerState = MutableStateFlow<FaceTracker?>(null)
    private var source: DiagnosticSource? = null
    private var collector: Job? = null
    private var released = false

    /** Final source timestamp the previous collector consumed; a replayed cache entry at or before it is skipped. */
    private var consumedThroughMs: Long = Long.MIN_VALUE
    private var runCounter = 0

    public val frame: StateFlow<DiagnosticFrame?> = frameState.asStateFlow()
    public val settings: StateFlow<SessionSettings> = settingsState.asStateFlow()
    public val running: StateFlow<Boolean> = runningState.asStateFlow()
    public val error: StateFlow<String?> = errorState.asStateFlow()

    /** The tracker the preview should show, or null while stopped. */
    public val tracker: StateFlow<FaceTracker?> = trackerState.asStateFlow()
    public val runId: Int get() = runCounter
    public val enrollmentSnapshot: EnrollmentSnapshot get() = enrollment.snapshot()

    /** Creates a fresh source, starts the collector first, then the source, so no frame precedes a listener. */
    public suspend fun start() {
        lock.withLock {
            if (released || runningState.value) return
            errorState.value = null
            val created = createSource()
            source = created
            trackerState.value = created.tracker
            runningState.value = true
            restartCollector()
            try {
                created.start()
            } catch (failure: CancellationException) {
                throw failure
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                errorState.value = failure.message ?: failure::class.simpleName
                stopLocked()
            }
        }
    }

    public suspend fun configure(settings: SessionSettings) {
        lock.withLock {
            if (settings == settingsState.value) return
            settingsState.value = settings
            if (runningState.value) restartCollector()
        }
    }

    public suspend fun applyProfile() {
        lock.withLock {
            if (enrollment.apply() == null) return
            if (runningState.value) restartCollector()
        }
    }

    public fun beginNeutral() {
        enrollment.beginNeutral()
        republish()
    }

    public fun finishNeutral() {
        enrollment.finishNeutral()
        republish()
    }

    public fun beginActivation(channel: EnrollmentChannel) {
        enrollment.beginActivation(channel)
        republish()
    }

    public fun finishActivation() {
        enrollment.finishActivation()
        republish()
    }

    public fun finishProfile() {
        enrollment.finishProfile()
        republish()
    }

    public fun cancelEnrollment() {
        enrollment.cancel()
        republish()
    }

    /** Full stop: cancels the collector, stops and releases the source, drops the enrollment and any profile. */
    public suspend fun stop() {
        lock.withLock { stopLocked() }
    }

    public suspend fun release() {
        lock.withLock {
            stopLocked()
            released = true
        }
    }

    /**
     * Non-suspending teardown for a dying host (for example a cancelled lifecycle scope, where a launched
     * [release] would never run). Cancels the collector and releases the source immediately.
     */
    public fun close() {
        released = true
        collector?.cancel()
        collector = null
        val closing = source
        source = null
        trackerState.value = null
        runningState.value = false
        enrollment.discardAll()
        frameState.value = null
        closing?.let { it.release() }
    }

    private suspend fun stopLocked() {
        collector?.cancelAndJoin()
        collector = null
        val stopping = source
        source = null
        runningState.value = false
        trackerState.value = null
        enrollment.discardAll()
        consumedThroughMs = Long.MIN_VALUE
        frameState.value = null
        if (stopping == null) return
        try {
            stopping.stop()
        } catch (failure: CancellationException) {
            stopping.release()
            throw failure
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            errorState.value = errorState.value ?: failure.message ?: failure::class.simpleName
        }
        stopping.release()
    }

    private suspend fun restartCollector() {
        collector?.cancelAndJoin()
        val active = source ?: return
        runCounter++
        val config = buildConfig()
        val run = runCounter
        val replaySkipUntil = consumedThroughMs
        collector = scope.launch {
            try {
                active.frames
                    .filter { it.timestampMs > replaySkipUntil }
                    .onEach { consumedThroughMs = maxOf(consumedThroughMs, it.timestampMs) }
                    .experimentalFacePackets { ExperimentalFaceProcessor(config) }
                    .collect { packet -> handle(packet, run) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                // Contract C5: report the error, stop the source, and require an explicit Start.
                errorState.value = failure.message ?: failure::class.simpleName
                val failed = coroutineContext[Job]
                scope.launch { stopAfterFailure(failed) }
            }
        }
    }

    private suspend fun stopAfterFailure(failed: Job?) {
        lock.withLock { if (collector === failed) stopLocked() }
    }

    private fun handle(packet: ExperimentalFacePacket, run: Int) {
        val profileDropped = enrollment.observe(packet)
        frameState.value = buildFrame(packet, run)
        if (profileDropped) restartWithoutProfile()
    }

    /** The profile became invalid inside the collector: rebuild without it from a fresh coroutine. */
    private fun restartWithoutProfile() {
        val old = collector
        scope.launch {
            lock.withLock { if (collector === old && runningState.value) restartCollector() }
        }
    }

    private fun buildConfig(): ExperimentalFaceProcessingConfig {
        val current = settingsState.value
        val temporal = ExperimentalTemporalConfig(current.temporal)
        val profile = enrollment.appliedProfile
        if (current.mode == ExperimentalProcessingMode.BASELINE) {
            return ExperimentalFaceProcessingConfig("sample-baseline", current.mode)
        }
        return ExperimentalFaceProcessingConfig(
            configurationId = "sample-${current.mode.name.lowercase()}-run$runCounter",
            mode = current.mode,
            selectionPolicy = profile?.policy ?: CandidateSelectionPolicy.DEFAULT_OFF,
            temporal = temporal,
            personalBinding = profile?.binding,
        )
    }

    private fun republish() {
        val last = frameState.value ?: return
        frameState.value = DiagnosticFrame(
            last.packet, last.runId, last.rows, last.sourceSummary, last.algorithmId, enrollment.snapshot(),
        )
    }

    private fun buildFrame(packet: ExperimentalFacePacket, run: Int): DiagnosticFrame = DiagnosticFrame(
        packet = packet,
        runId = run,
        rows = diagnosticRows(packet),
        sourceSummary = sourceSummary(packet.raw),
        algorithmId = packet.processing.temporalAlgorithmId,
        enrollment = enrollment.snapshot(),
    )
}

/**
 * Raw, trial (final processed), candidate and published values for the three diagnostic channels, all read from one
 * packet. Values are shown only for accepted packets.
 */
public fun diagnosticRows(packet: ExperimentalFacePacket): List<DiagnosticChannelRow> {
    val accepted = packet.status == ExperimentalPacketStatus.ACCEPTED
    val receipt = packet.candidateReceipt
    return EnrollmentChannel.entries.map { channel ->
        val candidate = receipt?.alternatives?.firstOrNull { it.proposedTarget == channel.shape }
        DiagnosticChannelRow(
            channel = channel,
            raw = if (accepted) receipt?.estimator?.get(channel.shape) else null,
            trial = if (accepted) packet.processedBlendShapes?.get(channel.shape) else null,
            candidate = candidate?.value,
            candidateReadiness = candidate?.readiness,
            candidateProducerId = candidate?.producerId,
            published = if (accepted) packet.publishedBlendShapes?.get(channel.shape) else null,
        )
    }
}

internal fun sourceSummary(raw: FaceTrackingData): String {
    val epoch = raw.contextEpoch ?: return "no source metadata"
    return "${epoch.estimator.family} · ${epoch.platform.platform} · epoch ${epoch.epochId} · " +
        "mirrored ${epoch.mirroredBeforeInference} · ${raw.sourceImageWidth}x${raw.sourceImageHeight}"
}
