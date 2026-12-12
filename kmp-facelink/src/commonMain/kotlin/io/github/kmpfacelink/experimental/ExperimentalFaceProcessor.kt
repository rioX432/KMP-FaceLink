package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.CONTEXT_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.DUPLICATE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INVALID_TIMESTAMP
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.OUT_OF_ORDER_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.PROFILE_CONTEXT_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.SOURCE_SESSION_CHANGED
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.STALE_CONTEXT
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.TrackingContextEpoch

@ExperimentalFaceLinkApi
public fun interface ExperimentalProcessingClock {
    public fun nowNanos(): Long
}

/** Processes one tracker stream on a single writer. */
@ExperimentalFaceLinkApi
public class ExperimentalFaceProcessor(
    private val config: ExperimentalFaceProcessingConfig,
    private val clock: ExperimentalProcessingClock? = null,
) {
    private val binding = config.personalBinding
    private val fittingSource = binding?.context?.let { SourceContext(it.epoch, it.processingRevision) }
    private val temporal = ExperimentalTemporalStage(config.temporal)
    private var session: CandidateObservationSession? = null
    private var acceptedSource: SourceContext? = null
    private var lastAcceptedTimestampMs: Long? = null
    private var rebindRejection: ExperimentalInputRejection? = null
    private var observationSequence: ULong = 0u

    public fun process(raw: FaceTrackingData): ExperimentalFacePacket {
        observationSequence++
        val start = clock?.nowNanos()
        val rejection = rebindRejection ?: if (raw.timestampMs < 0L) INVALID_TIMESTAMP else raw.rawInputRejection()
        val snapshot = raw.snapshot()
        return when {
            rejection != null -> rejected(snapshot, rejection, start)
            snapshot.isTracking -> processTracked(snapshot, start)
            else -> processNoFace(snapshot, start)
        }
    }

    /** Clears dynamic history while preserving source ordering and any requirement to rebind. */
    public fun resetDynamics() {
        session = null
        temporal.reset()
    }

    private fun processTracked(raw: FaceTrackingData, start: Long?): ExperimentalFacePacket {
        val epoch = checkNotNull(raw.contextEpoch)
        val revision = checkNotNull(raw.faces.single().provenance).processingStateRevision
        val source = SourceContext(epoch, revision)
        val orderingRejection = sourceRejection(source) ?: timestampRejection(raw.timestampMs)
        if (orderingRejection != null) return rejected(raw, orderingRejection, start)

        val fittingContext = binding?.context
        val runtime = fittingContext?.copy(epoch = epoch, processingRevision = revision)
        if (runtime != fittingContext) return rejected(raw, PROFILE_CONTEXT_MISMATCH, start)
        return acceptTracked(raw, source, runtime, start)
    }

    private fun sourceRejection(source: SourceContext): ExperimentalInputRejection? {
        val minimum = acceptedSource ?: fittingSource ?: return null
        val acceptedEpoch = acceptedSource?.epoch
        return when {
            source.epoch.sessionInstanceId != minimum.epoch.sessionInstanceId -> SOURCE_SESSION_CHANGED
            source.isOlderThan(minimum) -> STALE_CONTEXT
            acceptedEpoch != null && acceptedEpoch.epochId == source.epoch.epochId &&
                acceptedEpoch.epochFingerprint != source.epoch.epochFingerprint -> CONTEXT_MISMATCH
            else -> null
        }
    }

    private fun timestampRejection(timestampMs: Long): ExperimentalInputRejection? {
        val previous = lastAcceptedTimestampMs ?: return null
        return when {
            timestampMs == previous -> DUPLICATE_INPUT
            timestampMs < previous -> OUT_OF_ORDER_INPUT
            else -> null
        }
    }

    private fun acceptTracked(
        raw: FaceTrackingData,
        source: SourceContext,
        runtime: PersonalFaceCalibrationContext?,
        start: Long?,
    ): ExperimentalFacePacket {
        val dynamicsReset = session == null || source != acceptedSource
        var committed = false
        try {
            if (dynamicsReset) {
                resetDynamics()
                val profileFactories = runtime?.let { checkNotNull(binding).profile.producersFor(it) }.orEmpty()
                session = CandidateObservationSession(config.producerFactories + profileFactories)
            }
            val candidate = checkNotNull(session).observe(source.candidateInput(raw), config.selectionPolicy)
            val processed = temporal.apply(candidate.selected, raw.timestampMs).toMap()
            val published = if (config.mode == ExperimentalProcessingMode.SELECTED) processed else raw.blendShapes
            val packet = ExperimentalFacePacket(
                observationSequence = observationSequence,
                raw = raw,
                status = ExperimentalPacketStatus.ACCEPTED,
                rejection = null,
                candidateReceipt = candidate,
                processedBlendShapes = processed,
                publishedBlendShapes = published,
                processing = receipt(raw, start, dynamicsReset),
            )
            acceptedSource = source
            lastAcceptedTimestampMs = raw.timestampMs
            committed = true
            return packet
        } finally {
            if (!committed) resetDynamics()
        }
    }

    private fun processNoFace(raw: FaceTrackingData, start: Long?): ExperimentalFacePacket {
        val rejection = timestampRejection(raw.timestampMs)
        if (rejection != null) return rejected(raw, rejection, start)
        resetDynamics()
        val packet = ExperimentalFacePacket(
            observationSequence = observationSequence,
            raw = raw,
            status = ExperimentalPacketStatus.NO_FACE,
            rejection = null,
            candidateReceipt = null,
            processedBlendShapes = emptyMap(),
            publishedBlendShapes = emptyMap(),
            processing = receipt(raw, start, dynamicsReset = true),
        )
        lastAcceptedTimestampMs = raw.timestampMs
        return packet
    }

    private fun rejected(
        raw: FaceTrackingData,
        reason: ExperimentalInputRejection,
        start: Long?,
    ): ExperimentalFacePacket {
        if (reason == PROFILE_CONTEXT_MISMATCH || reason == SOURCE_SESSION_CHANGED) rebindRejection = reason
        return ExperimentalFacePacket(
            observationSequence = observationSequence,
            raw = raw,
            status = ExperimentalPacketStatus.REJECTED_INPUT,
            rejection = reason,
            candidateReceipt = null,
            processedBlendShapes = null,
            publishedBlendShapes = null,
            processing = receipt(raw, start, dynamicsReset = false),
        )
    }

    private fun receipt(raw: FaceTrackingData, start: Long?, dynamicsReset: Boolean): ExperimentalProcessingReceipt {
        val (duration, timingStatus) = timing(start)
        return ExperimentalProcessingReceipt(
            configurationId = config.configurationId,
            mode = config.mode,
            temporalAlgorithmId = temporal.algorithmId,
            profileTag = binding?.profileTag,
            sourceProcessingRevision = raw.faces.firstOrNull()?.provenance?.processingStateRevision,
            dynamicsReset = dynamicsReset,
            processingDurationNs = duration,
            timingStatus = timingStatus,
        )
    }

    private fun timing(start: Long?): Pair<Long?, ExperimentalTimingStatus> {
        if (start == null) return null to ExperimentalTimingStatus.NOT_MEASURED
        val end = checkNotNull(clock).nowNanos()
        val duration = end - start
        return if (end < start || duration < 0L) {
            null to ExperimentalTimingStatus.CLOCK_REGRESSED
        } else {
            duration to ExperimentalTimingStatus.MEASURED
        }
    }

    private data class SourceContext(val epoch: TrackingContextEpoch, val revision: ULong) {
        fun isOlderThan(other: SourceContext): Boolean =
            epoch.epochId < other.epoch.epochId || (epoch.epochId == other.epoch.epochId && revision < other.revision)

        fun candidateInput(raw: FaceTrackingData): CandidateObservationInput {
            val identity = CandidateInputIdentity(epoch.epochId, revision, 0, raw.timestampMs)
            return if (epoch.inputWidth == DimensionValue.NotApplicable) {
                CandidateObservationInput(identity, raw.blendShapes)
            } else {
                CandidateObservationInput(
                    identity,
                    raw.blendShapes,
                    raw.landmarks.orEmpty(),
                    raw.sourceImageWidth,
                    raw.sourceImageHeight,
                )
            }
        }
    }
}
