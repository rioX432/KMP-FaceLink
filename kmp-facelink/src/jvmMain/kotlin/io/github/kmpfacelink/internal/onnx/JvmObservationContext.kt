package io.github.kmpfacelink.internal.onnx

import ai.onnxruntime.OrtEnvironment
import io.github.kmpfacelink.model.ALL_BLEND_SHAPES
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.CalibrationPhase
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceObservationProvenance
import io.github.kmpfacelink.model.FacePipelineKind
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.GazeData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.InferenceMaterialization
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch
import java.security.MessageDigest
import java.security.SecureRandom

/** Monotonic time source for desktop observations; injectable so tests control the clock. */
internal fun interface JvmMonotonicClock {
    fun nowNanos(): Long

    companion object {
        val System: JvmMonotonicClock = JvmMonotonicClock { java.lang.System.nanoTime() }
    }
}

/** Runtime facts that one desktop observation is bound to, captured before inference starts. */
internal data class JvmObservationSnapshot(
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
)

/** Facts about the loaded estimator that the loader has verified (model digests, runtime version). */
internal data class JvmEstimatorIdentity(
    val onnxRuntimeVersion: String,
    val detectionModelSha256: String,
    val landmarkModelSha256: String,
) {
    companion object {
        /** The pinned models are digest-checked by [OnnxModelLoader] before a session is created. */
        fun pinned(): JvmEstimatorIdentity = JvmEstimatorIdentity(
            onnxRuntimeVersion = OrtEnvironment.getEnvironment().version,
            detectionModelSha256 = OnnxModelLoader.DETECTION_MODEL_SHA256,
            landmarkModelSha256 = OnnxModelLoader.LANDMARK_MODEL_SHA256,
        )
    }
}

/**
 * Per-tracker-instance context for desktop observations.
 *
 * Timestamps are milliseconds on [clock] since this instance was created, taken when the image was
 * acquired (not optical exposure). Dimensions are those of the converted image that is actually
 * inferred, so a camera that changes resolution mid-stream rotates the epoch instead of reusing
 * startup dimensions. Nothing here is calibrated, smoothed or filtered, and it says so.
 */
internal class JvmObservationContext(
    private val clock: JvmMonotonicClock = JvmMonotonicClock.System,
    private val identity: JvmEstimatorIdentity = JvmEstimatorIdentity.pinned(),
    private val sessionInstanceId: SessionInstanceId = newSessionInstanceId(),
) {
    private val originNanos: Long = clock.nowNanos()
    private var nextEpochId: ULong = 1u
    private var currentEpoch: TrackingContextEpoch? = null

    /** Milliseconds since this instance was created, read at the moment the image is acquired. */
    fun observe(): Long = (clock.nowNanos() - originNanos) / NANOS_PER_MILLI

    /** Binds an acquisition time to the size of the converted image that is about to be inferred. */
    fun snapshot(timestampMs: Long, imageWidth: Int, imageHeight: Int): JvmObservationSnapshot =
        JvmObservationSnapshot(timestampMs, imageWidth, imageHeight)

    /** A frame with no usable face: values are missing, not zero. */
    fun noFace(snapshot: JvmObservationSnapshot): FaceTrackingData =
        FaceTrackingData.notTracking(snapshot.timestampMs)
            .copy(sourceImageWidth = snapshot.imageWidth, sourceImageHeight = snapshot.imageHeight)

    @Suppress("LongParameterList")
    fun tracked(
        snapshot: JvmObservationSnapshot,
        blendShapes: BlendShapeData,
        headTransform: HeadTransform,
        gazeData: GazeData?,
        landmarks: List<FaceLandmark>,
        confidence: Float,
    ): FaceTrackingData {
        val epoch = epochFor(snapshot.imageWidth, snapshot.imageHeight)
        // Copied so later changes to the solver's scratch map cannot alter the emitted observation.
        val emitted = HashMap(blendShapes)
        val face = TrackedFace(
            faceIndex = 0,
            blendShapes = emitted,
            headTransform = headTransform,
            gazeData = gazeData,
            landmarks = landmarks,
            confidence = confidence,
            provenance = FaceObservationProvenance(
                contextEpochId = epoch.epochId,
                faceIndex = 0,
                pipelineKind = FacePipelineKind.PRIMARY,
                appliedTransforms = emptyList(),
                calibrationPhase = CalibrationPhase.DISABLED,
                calibrationStateRevision = 0u,
                processingStateRevision = 0u,
                materialization = InferenceMaterialization.FULL_INFERENCE,
                emittedBlendShapes = emitted.keys.toSet(),
            ),
        )
        return FaceTrackingData(
            blendShapes = emitted,
            headTransform = headTransform,
            gazeData = gazeData,
            landmarks = landmarks,
            sourceImageWidth = snapshot.imageWidth,
            sourceImageHeight = snapshot.imageHeight,
            timestampMs = snapshot.timestampMs,
            isTracking = true,
            faces = listOf(face),
            contextEpoch = epoch,
        )
    }

    /** Returns the epoch for these dimensions, starting a new one when they change. */
    fun epochFor(imageWidth: Int, imageHeight: Int): TrackingContextEpoch {
        currentEpoch?.let { existing ->
            if (existing.inputWidth == DimensionValue.Known(imageWidth) &&
                existing.inputHeight == DimensionValue.Known(imageHeight)
            ) {
                return existing
            }
        }
        return buildEpoch(nextEpochId++, imageWidth, imageHeight).also { currentEpoch = it }
    }

    private fun buildEpoch(epochId: ULong, imageWidth: Int, imageHeight: Int): TrackingContextEpoch =
        TrackingContextEpoch(
            epochId = epochId,
            sessionInstanceId = sessionInstanceId,
            estimator = EstimatorArtifact(
                family = FaceTrackingBackend.ONNX,
                libraryVersion = DimensionValue.Known(identity.onnxRuntimeVersion),
                modelSha256 = DimensionValue.Known(identity.combinedModelSha256()),
            ),
            platform = PlatformIdentity(
                platform = JVM_PLATFORM,
                osVersion = DimensionValue.Known(osVersion()),
                // The JVM does not expose a trustworthy hardware model.
                deviceModel = DimensionValue.Unknown,
                estimatorConfigurationId = DimensionValue.Known(identity.estimatorConfigurationId()),
            ),
            // Detection runs on every frame, with no tracking state carried between frames.
            runningMode = DimensionValue.Known(InferenceRunningMode.IMAGE),
            // Sessions are created without extra execution providers, so ONNX Runtime uses its CPU provider.
            resolvedDelegate = DimensionValue.Known(CPU_DELEGATE),
            inputWidth = DimensionValue.Known(imageWidth),
            inputHeight = DimensionValue.Known(imageHeight),
            // The desktop pipeline never flips the camera image.
            mirroredBeforeInference = DimensionValue.Known(false),
            // The desktop tracker applies no enhancer, calibrator, smoother or shape filter.
            configuredTransforms = emptyList(),
            activeBlendShapes = ALL_BLEND_SHAPES,
        )

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val JVM_PLATFORM = "jvm"
        private const val CPU_DELEGATE = "CPU"
        private const val SESSION_ID_BYTES = 16

        private fun newSessionInstanceId(): SessionInstanceId {
            val bytes = ByteArray(SESSION_ID_BYTES).also { SecureRandom().nextBytes(it) }
            return SessionInstanceId(bytes.toHex())
        }

        private fun osVersion(): String {
            val name = System.getProperty("os.name") ?: "unknown"
            val version = System.getProperty("os.version") ?: "unknown"
            val arch = System.getProperty("os.arch") ?: "unknown"
            return "$name;$version;$arch"
        }

        private fun JvmEstimatorIdentity.combinedModelSha256(): String =
            sha256("OSF_DETECTION=$detectionModelSha256|OSF_LANDMARK=$landmarkModelSha256")

        private fun JvmEstimatorIdentity.estimatorConfigurationId(): String = sha256(
            "OPENSEEFACE_ONNX_V1|topology=OSF66|detectionInput=$DETECTION_INPUT_SIZE|" +
                "landmarkInput=$LANDMARK_INPUT_SIZE|detection=$detectionModelSha256|landmark=$landmarkModelSha256",
        )

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHex()

        private fun ByteArray.toHex(): String = joinToString(separator = "") { "%02x".format(it) }
    }
}

internal const val DETECTION_INPUT_SIZE = 224
internal const val LANDMARK_INPUT_SIZE = 224
