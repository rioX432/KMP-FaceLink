@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** One channel's values from a single packet. Every field comes from the same packet. */
public data class DiagnosticChannelRow(
    val channel: EnrollmentChannel,
    val raw: Float?,
    val trial: Float?,
    val trialReadiness: CandidateReadiness?,
    val trialProducerId: String?,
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
 * Owns exactly one packet collector over a tracker's raw frame flow. The native tracker is never restarted by a
 * profile apply or a mode change, because that would change the context the profile was fitted in: the collector
 * is cancelled and joined, then a new processor and run ID are created. Use a single-threaded [scope].
 */
public class ExperimentalSampleSession(
    private val scope: CoroutineScope,
    private val frames: Flow<FaceTrackingData>,
    private val startSource: suspend () -> Unit,
    private val stopSource: suspend () -> Unit,
    private val releaseSource: () -> Unit,
    private val enrollment: EnrollmentController = EnrollmentController(),
) {
    private val frameState = MutableStateFlow<DiagnosticFrame?>(null)
    private val settingsState = MutableStateFlow(SessionSettings())
    private var collector: Job? = null
    private val runningState = MutableStateFlow(false)
    private var sourceRunning: Boolean
        get() = runningState.value
        set(value) {
            runningState.value = value
        }
    private var released = false

    /** Final source timestamp the previous collector consumed; a replayed cache entry at or before it is skipped. */
    private var consumedThroughMs: Long = Long.MIN_VALUE
    private var runCounter = 0

    public val frame: StateFlow<DiagnosticFrame?> = frameState.asStateFlow()
    public val settings: StateFlow<SessionSettings> = settingsState.asStateFlow()
    public val runId: Int get() = runCounter
    public val enrollmentSnapshot: EnrollmentSnapshot get() = enrollment.snapshot()
    public val running: StateFlow<Boolean> = runningState.asStateFlow()

    /** Starts the collector first, then the source, so no frame is emitted before someone listens. */
    public suspend fun start() {
        check(!released) { "session released" }
        if (sourceRunning) return
        restartCollector()
        startSource()
        sourceRunning = true
    }

    public suspend fun configure(settings: SessionSettings) {
        if (settings == settingsState.value) return
        settingsState.value = settings
        if (sourceRunning) restartCollector()
    }

    public suspend fun applyProfile() {
        if (enrollment.apply() == null) return
        if (sourceRunning) restartCollector()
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

    /** Full stop: cancels the collector, stops the source, drops the enrollment and any applied profile. */
    public suspend fun stop() {
        collector?.cancelAndJoin()
        collector = null
        if (sourceRunning) stopSource()
        sourceRunning = false
        enrollment.discardAll()
        consumedThroughMs = Long.MIN_VALUE
        frameState.value = null
    }

    public suspend fun release() {
        if (released) return
        stop()
        released = true
        releaseSource()
    }

    private suspend fun restartCollector() {
        collector?.cancelAndJoin()
        runCounter++
        val config = buildConfig()
        val run = runCounter
        val replaySkipUntil = consumedThroughMs
        collector = scope.launch {
            frames
                .filter { it.timestampMs > replaySkipUntil }
                .onEach { consumedThroughMs = maxOf(consumedThroughMs, it.timestampMs) }
                .experimentalFacePackets { ExperimentalFaceProcessor(config) }
                .collect { packet -> handle(packet, run) }
        }
    }

    private fun handle(packet: ExperimentalFacePacket, run: Int) {
        val profileDropped = enrollment.observe(packet)
        frameState.value = buildFrame(packet, run)
        if (profileDropped) restartFromCollector()
    }

    /** The profile became invalid inside the collector: rebuild without it from a fresh coroutine. */
    private fun restartFromCollector() {
        val old = collector
        scope.launch {
            if (collector === old) restartCollector()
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

/** Raw, trial and published values for the three diagnostic channels, all read from one packet. */
public fun diagnosticRows(packet: ExperimentalFacePacket): List<DiagnosticChannelRow> {
    val accepted = packet.status == ExperimentalPacketStatus.ACCEPTED
    val receipt = packet.candidateReceipt
    return EnrollmentChannel.entries.map { channel ->
        val trial = receipt?.alternatives?.firstOrNull { it.proposedTarget == channel.shape }
        DiagnosticChannelRow(
            channel = channel,
            raw = if (accepted) receipt?.estimator?.get(channel.shape) else null,
            trial = trial?.value,
            trialReadiness = trial?.readiness,
            trialProducerId = trial?.producerId,
            published = if (accepted) packet.publishedBlendShapes?.get(channel.shape) else null,
        )
    }
}

internal fun sourceSummary(raw: FaceTrackingData): String {
    val epoch = raw.contextEpoch ?: return "no source metadata"
    return "${epoch.estimator.family} · ${epoch.platform.platform} · epoch ${epoch.epochId} · " +
        "mirrored ${epoch.mirroredBeforeInference} · ${raw.sourceImageWidth}x${raw.sourceImageHeight}"
}
