package io.github.kmpfacelink

import io.github.kmpfacelink.model.ALL_BLEND_SHAPES
import io.github.kmpfacelink.model.AppliedTransform
import io.github.kmpfacelink.model.BlendShape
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
import io.github.kmpfacelink.model.ThermalState
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.model.TransformKind
import io.github.kmpfacelink.model.TransformSpec
import io.github.kmpfacelink.model.TransformStateDependence
import io.github.kmpfacelink.model.allShapesAtRest

/**
 * Synthetic [FaceTrackingData] instances for the `facelink-face-tracking-snapshot/1` cross-language fixture.
 *
 * They are built with the public constructors and factories, so the fixture can only contain values Kotlin
 * itself accepts. Every value is invented: no recording, face or device measurement is involved. Together the
 * cases cover absent versus zero channels, null versus empty landmarks, null versus present optional fields,
 * every [DimensionValue] state and enum constant, signed and 64-bit integer extremes, negative zero, subnormal
 * and extreme floats, and strings that need escaping.
 */
internal object FaceTrackingSnapshotFixtures {

    // Declared before [cases]: object properties initialize in order and the cases read this one.
    private val SHA_A = "a".repeat(SHA256_HEX_LENGTH)

    /** Cases in fixture-file order; the name is for diagnostics only and is not written. */
    val cases: List<Pair<String, FaceTrackingData>> = listOf(
        "not_tracking_default" to FaceTrackingData.notTracking(),
        "not_tracking_negative_timestamp" to FaceTrackingData.notTracking(timestampMs = -5L),
        "primary_face_full_context" to primaryFaceFullContext(),
        "sparse_two_faces" to sparseTwoFaces(),
        "extreme_values" to extremeValues(),
    )

    private fun primaryFaceFullContext(): FaceTrackingData {
        val transform = HeadTransform(
            pitch = 12.5f,
            yaw = -7.25f,
            roll = 0.5f,
            positionX = 0.01f,
            positionY = -0.02f,
            positionZ = -0.45f,
            transformMatrix = FloatArray(MATRIX_SIZE) { index -> if (index % MATRIX_SIDE_PLUS_ONE == 0) 1f else 0f },
        )
        val gaze = GazeData(leftEyeYaw = 3.5f, leftEyePitch = -1.25f, rightEyeYaw = 4f, rightEyePitch = -1f)
        val landmarks = listOf(
            FaceLandmark(x = 0.5f, y = 0.25f),
            FaceLandmark(x = 0.125f, y = 0.875f, relativeDepth = -0.03125f, visibility = 0.9f, presence = 0.75f),
            FaceLandmark(x = 0f, y = 1f, relativeDepth = 0f),
        )
        val shapes = allShapesAtRest() + mapOf(BlendShape.JAW_OPEN to 0.25f, BlendShape.EYE_BLINK_LEFT to 1f)
        val epoch = fullEpoch()
        val face = TrackedFace(
            faceIndex = 0,
            blendShapes = shapes,
            headTransform = transform,
            gazeData = gaze,
            landmarks = landmarks,
            confidence = 0.9f,
            provenance = FaceObservationProvenance(
                contextEpochId = epoch.epochId,
                faceIndex = 0,
                pipelineKind = FacePipelineKind.PRIMARY,
                appliedTransforms = listOf(
                    AppliedTransform(TransformKind.CALIBRATOR, "calibrator:synthetic"),
                    AppliedTransform(TransformKind.SMOOTHER, "smoother:ema:0.5"),
                ),
                calibrationPhase = CalibrationPhase.ACTIVE,
                calibrationStateRevision = 3uL,
                processingStateRevision = 7uL,
                materialization = InferenceMaterialization.FULL_INFERENCE,
                emittedBlendShapes = ALL_BLEND_SHAPES,
            ),
        )
        return FaceTrackingData(
            blendShapes = shapes,
            headTransform = transform,
            gazeData = gaze,
            landmarks = landmarks,
            sourceImageWidth = 640,
            sourceImageHeight = 480,
            timestampMs = 1_000_033L,
            isTracking = true,
            faces = listOf(face),
            thermalState = ThermalState.FAIR,
            contextEpoch = epoch,
        )
    }

    private fun fullEpoch(): TrackingContextEpoch = TrackingContextEpoch(
        epochId = 42uL,
        sessionInstanceId = SessionInstanceId("synthetic-session-1"),
        estimator = EstimatorArtifact(
            family = FaceTrackingBackend.MEDIAPIPE,
            libraryVersion = DimensionValue.Known("synthetic-library"),
            modelSha256 = DimensionValue.Known(SHA_A),
        ),
        platform = PlatformIdentity(
            platform = "synthetic-android",
            osVersion = DimensionValue.Known("0"),
            deviceModel = DimensionValue.Unknown,
            estimatorConfigurationId = DimensionValue.NotApplicable,
        ),
        runningMode = DimensionValue.Known(InferenceRunningMode.LIVE_STREAM),
        resolvedDelegate = DimensionValue.Known("CPU"),
        inputWidth = DimensionValue.Known(640),
        inputHeight = DimensionValue.Known(480),
        mirroredBeforeInference = DimensionValue.Known(false),
        configuredTransforms = listOf(
            TransformSpec(
                kind = TransformKind.CALIBRATOR,
                implementationId = "synthetic-calibrator",
                configurationFingerprint = "calibrator-config",
                stateDependence = TransformStateDependence.SESSION_LEARNED_STATE,
            ),
            TransformSpec(TransformKind.SMOOTHER, "synthetic-ema", "alpha=0.5"),
        ),
        activeBlendShapes = ALL_BLEND_SHAPES,
    )

    private fun sparseTwoFaces(): FaceTrackingData {
        // jawOpen is a measured zero, tongueOut is absent: the two must stay distinguishable.
        val primaryShapes = mapOf(BlendShape.JAW_OPEN to 0f, BlendShape.MOUTH_SMILE_RIGHT to 0.5f)
        val epoch = TrackingContextEpoch(
            epochId = ULong.MAX_VALUE,
            sessionInstanceId = SessionInstanceId("session \"quoted\"\n\u00e9\u3042\uD83D\uDE00"),
            estimator = EstimatorArtifact(
                FaceTrackingBackend.ARKIT,
                DimensionValue.Unknown,
                DimensionValue.NotApplicable,
            ),
            platform = PlatformIdentity(
                "synthetic-ios",
                DimensionValue.Known(""),
                DimensionValue.NotApplicable,
                DimensionValue.Unknown,
            ),
            runningMode = DimensionValue.NotApplicable,
            resolvedDelegate = DimensionValue.Unknown,
            inputWidth = DimensionValue.Unknown,
            inputHeight = DimensionValue.NotApplicable,
            mirroredBeforeInference = DimensionValue.Known(true),
            configuredTransforms = emptyList(),
            activeBlendShapes = setOf(BlendShape.TONGUE_OUT, BlendShape.JAW_OPEN, BlendShape.MOUTH_SMILE_RIGHT),
        )
        val secondary = TrackedFace(
            faceIndex = 1,
            blendShapes = mapOf(BlendShape.CHEEK_PUFF to 0.0625f),
            headTransform = HeadTransform(yaw = 30f),
            gazeData = null,
            landmarks = null,
            confidence = 0.75f,
            provenance = FaceObservationProvenance(
                contextEpochId = ULong.MAX_VALUE,
                faceIndex = 1,
                pipelineKind = FacePipelineKind.SECONDARY,
                appliedTransforms = emptyList(),
                calibrationPhase = CalibrationPhase.WARMUP,
                calibrationStateRevision = ULong.MAX_VALUE,
                processingStateRevision = 0uL,
                materialization = InferenceMaterialization.INTERPOLATED,
                emittedBlendShapes = setOf(BlendShape.CHEEK_PUFF),
            ),
        )
        return FaceTrackingData(
            blendShapes = primaryShapes,
            headTransform = HeadTransform(),
            gazeData = null,
            landmarks = emptyList(),
            sourceImageWidth = 1,
            sourceImageHeight = 1,
            timestampMs = Long.MAX_VALUE,
            isTracking = true,
            faces = listOf(
                TrackedFace(
                    faceIndex = 0,
                    blendShapes = primaryShapes,
                    headTransform = HeadTransform(),
                    landmarks = emptyList(),
                ),
                secondary,
            ),
            thermalState = ThermalState.CRITICAL,
            contextEpoch = epoch,
        )
    }

    /** Values Kotlin accepts without range checks; the snapshot must carry them unchanged. */
    private fun extremeValues(): FaceTrackingData {
        val epoch = fullEpoch().copy(
            epochId = 0uL,
            estimator = EstimatorArtifact(FaceTrackingBackend.ONNX, DimensionValue.Known(""), DimensionValue.Unknown),
            runningMode = DimensionValue.Known(InferenceRunningMode.IMAGE),
            inputWidth = DimensionValue.Known(Int.MIN_VALUE),
            inputHeight = DimensionValue.Known(Int.MAX_VALUE),
            configuredTransforms = listOf(
                TransformSpec(TransformKind.ENHANCER, "e", "f"),
                TransformSpec(TransformKind.ACTIVE_SHAPE_FILTER, "a", "f"),
                TransformSpec(TransformKind.INTERPOLATOR, "i", "f"),
            ),
            activeBlendShapes = setOf(BlendShape.BROW_INNER_UP),
        )
        return FaceTrackingData(
            blendShapes = mapOf(
                BlendShape.BROW_INNER_UP to -0f,
                BlendShape.NOSE_SNEER_LEFT to Float.MIN_VALUE,
                BlendShape.NOSE_SNEER_RIGHT to Float.MAX_VALUE,
                BlendShape.MOUTH_CLOSE to -1.5f,
                BlendShape.EYE_WIDE_RIGHT to 0.1f,
            ),
            headTransform = HeadTransform(pitch = -Float.MAX_VALUE, roll = 1.0e-7f, transformMatrix = floatArrayOf()),
            gazeData = GazeData(),
            landmarks = listOf(FaceLandmark(x = -0.5f, y = 1.5f, visibility = 0f, presence = 1f)),
            sourceImageWidth = Int.MIN_VALUE,
            sourceImageHeight = -1,
            timestampMs = Long.MIN_VALUE,
            isTracking = false,
            faces = emptyList(),
            thermalState = ThermalState.SERIOUS,
            contextEpoch = epoch,
        )
    }

    private const val SHA256_HEX_LENGTH = 64
    private const val MATRIX_SIZE = 16
    private const val MATRIX_SIDE_PLUS_ONE = 5
}
