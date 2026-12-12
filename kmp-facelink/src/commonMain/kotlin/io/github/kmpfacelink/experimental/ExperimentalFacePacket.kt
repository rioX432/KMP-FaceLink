package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.CandidateObservationReceipt
import io.github.kmpfacelink.model.FaceTrackingData

@ExperimentalFaceLinkApi
public enum class ExperimentalPacketStatus { ACCEPTED, NO_FACE, REJECTED_INPUT }

@ExperimentalFaceLinkApi
public enum class ExperimentalTimingStatus { NOT_MEASURED, MEASURED, CLOCK_REGRESSED }

@ExperimentalFaceLinkApi
public enum class ExperimentalInputRejection {
    MALFORMED_NO_FACE, MISSING_CONTEXT, MISSING_PROVENANCE, MULTIPLE_FACES,
    PRIMARY_MISMATCH, CONTEXT_MISMATCH, UNKNOWN_GEOMETRY, INVALID_GEOMETRY,
    NON_RAW_INPUT, INTERPOLATED_INPUT, NON_FINITE_INPUT, OUT_OF_RANGE_INPUT,
    INVALID_TIMESTAMP, DUPLICATE_INPUT, OUT_OF_ORDER_INPUT, STALE_CONTEXT,
    SOURCE_SESSION_CHANGED, PROFILE_CONTEXT_MISMATCH,
}

@ExperimentalFaceLinkApi
@Suppress("LongParameterList") // One receipt records configuration, native revision, and local timing together.
public class ExperimentalProcessingReceipt internal constructor(
    public val configurationId: String,
    public val mode: ExperimentalProcessingMode,
    public val temporalAlgorithmId: String,
    public val profileTag: String?,
    public val sourceProcessingRevision: ULong?,
    public val dynamicsReset: Boolean,
    public val processingDurationNs: Long?,
    public val timingStatus: ExperimentalTimingStatus,
)

@ExperimentalFaceLinkApi
@Suppress("LongParameterList") // The planes and their receipts must be published together.
public class ExperimentalFacePacket internal constructor(
    public val observationSequence: ULong,
    public val raw: FaceTrackingData,
    public val status: ExperimentalPacketStatus,
    public val rejection: ExperimentalInputRejection?,
    public val candidateReceipt: CandidateObservationReceipt?,
    public val processedBlendShapes: BlendShapeData?,
    public val publishedBlendShapes: BlendShapeData?,
    public val processing: ExperimentalProcessingReceipt,
)
