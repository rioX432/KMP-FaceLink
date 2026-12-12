@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalInputRejection
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.internal.onnx.JvmEstimatorIdentity
import io.github.kmpfacelink.internal.onnx.JvmMonotonicClock
import io.github.kmpfacelink.internal.onnx.JvmObservationContext
import io.github.kmpfacelink.internal.onnx.OnnxModelLoader
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.InferenceMaterialization
import io.github.kmpfacelink.model.LiveLinkBlendShapes
import io.github.kmpfacelink.model.SessionInstanceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JvmObservationContextTest {

    private class FakeClock(var nanos: Long = 5_000_000_000L) : JvmMonotonicClock {
        override fun nowNanos(): Long = nanos
    }

    private val identity = JvmEstimatorIdentity(
        onnxRuntimeVersion = "1.24.2",
        detectionModelSha256 = OnnxModelLoader.DETECTION_MODEL_SHA256,
        landmarkModelSha256 = OnnxModelLoader.LANDMARK_MODEL_SHA256,
    )

    private fun context(clock: JvmMonotonicClock) =
        JvmObservationContext(clock, identity, SessionInstanceId("test-session"))

    private val landmarks = List(66) { FaceLandmark(x = 0.5f, y = 0.5f) }
    private val sparse = mapOf(BlendShape.EYE_BLINK_LEFT to 0.25f, BlendShape.JAW_OPEN to 0.5f)

    private fun JvmObservationContext.track(clock: FakeClock, width: Int, height: Int): FaceTrackingData {
        val snapshot = snapshot(observe(), width, height)
        return tracked(snapshot, sparse, HeadTransform(), null, landmarks, confidence = 0.9f)
    }

    private fun processor() = ExperimentalFaceProcessor(
        ExperimentalFaceProcessingConfig("jvm-test", ExperimentalProcessingMode.BASELINE),
    )

    @Test
    fun j01TimestampFollowsInjectedMonotonicClockNotWallClock() {
        val clock = FakeClock()
        val ctx = context(clock)
        clock.nanos += 250_000_000L
        val first = ctx.track(clock, 640, 480)
        clock.nanos += 33_000_000L
        val second = ctx.track(clock, 640, 480)

        assertEquals(250L, first.timestampMs)
        assertEquals(283L, second.timestampMs)
    }

    @Test
    fun j01DimensionsFollowEachConvertedImage() {
        val clock = FakeClock()
        val ctx = context(clock)
        val small = ctx.track(clock, 640, 480)
        clock.nanos += 33_000_000L
        val large = ctx.track(clock, 1280, 720)

        assertEquals(640 to 480, small.sourceImageWidth to small.sourceImageHeight)
        assertEquals(1280 to 720, large.sourceImageWidth to large.sourceImageHeight)
        assertEquals(DimensionValue.Known(1280), large.contextEpoch?.inputWidth)
        assertEquals(DimensionValue.Known(720), large.contextEpoch?.inputHeight)
        // A new geometry starts a new epoch; the old frame keeps pointing at its own.
        assertNotEquals(small.contextEpoch?.epochId, large.contextEpoch?.epochId)
        assertEquals(small.contextEpoch?.epochId, small.faces.single().provenance?.contextEpochId)
        assertEquals(large.contextEpoch?.epochId, large.faces.single().provenance?.contextEpochId)
    }

    @Test
    fun j01SameGeometryKeepsOneEpoch() {
        val clock = FakeClock()
        val ctx = context(clock)
        val a = ctx.track(clock, 640, 480)
        clock.nanos += 33_000_000L
        val b = ctx.track(clock, 640, 480)
        assertEquals(a.contextEpoch, b.contextEpoch)
    }

    @Test
    fun j02EpochCarriesOnlyVerifiedFactsAndLeavesTheRestUnknown() {
        val clock = FakeClock()
        val data = context(clock).track(clock, 640, 480)
        val epoch = assertNotNull(data.contextEpoch)
        val provenance = assertNotNull(data.faces.single().provenance)

        assertEquals(FaceTrackingBackend.ONNX, epoch.estimator.family)
        assertEquals(DimensionValue.Known("1.24.2"), epoch.estimator.libraryVersion)
        assertTrue(epoch.estimator.modelSha256 is DimensionValue.Known)
        assertEquals(DimensionValue.Unknown, epoch.platform.deviceModel)
        assertEquals(DimensionValue.Known(false), epoch.mirroredBeforeInference)
        assertTrue(epoch.configuredTransforms.isEmpty())
        assertTrue(provenance.appliedTransforms.isEmpty())
        assertEquals(InferenceMaterialization.FULL_INFERENCE, provenance.materialization)
        // Sparse: only what the 66-point solver measured is claimed.
        assertEquals(sparse.keys, provenance.emittedBlendShapes)
        assertEquals(66, data.landmarks?.size)
    }

    @Test
    fun j02DifferentModelDigestsGiveDifferentEstimatorIdentity() {
        val clock = FakeClock()
        val other = identity.copy(landmarkModelSha256 = "0".repeat(64))
        val a = context(clock).track(clock, 640, 480).contextEpoch
        val b = JvmObservationContext(clock, other, SessionInstanceId("test-session"))
            .track(clock, 640, 480).contextEpoch
        assertNotEquals(a?.estimator?.modelSha256, b?.estimator?.modelSha256)
        assertNotEquals(a?.platform?.estimatorConfigurationId, b?.platform?.estimatorConfigurationId)
    }

    @Test
    fun noFaceHasNoValuesAndKeepsTheImageSize() {
        val clock = FakeClock()
        val ctx = context(clock)
        val data = ctx.noFace(ctx.snapshot(ctx.observe(), 640, 480))
        assertEquals(false, data.isTracking)
        assertTrue(data.blendShapes.isEmpty())
        assertTrue(data.faces.isEmpty())
    }

    @Test
    fun i03StrictProcessorAcceptsARealJvmObservationAndNoFace() {
        val clock = FakeClock()
        val ctx = context(clock)
        val processor = processor()
        clock.nanos += 33_000_000L
        val accepted = processor.process(ctx.track(clock, 640, 480))
        clock.nanos += 33_000_000L
        val noFace = processor.process(ctx.noFace(ctx.snapshot(ctx.observe(), 640, 480)))

        assertEquals(ExperimentalPacketStatus.ACCEPTED, accepted.status)
        assertEquals(ExperimentalPacketStatus.NO_FACE, noFace.status)
    }

    @Test
    fun i03StrictProcessorRejectsBrokenJvmInputWithTheExactReason() {
        val clock = FakeClock()
        val good = context(clock).track(clock, 640, 480)
        val epoch = assertNotNull(good.contextEpoch)
        val provenance = assertNotNull(good.faces.single().provenance)
        fun reject(data: FaceTrackingData) = processor().process(data).rejection

        assertEquals(ExperimentalInputRejection.MISSING_CONTEXT, reject(good.copy(contextEpoch = null)))
        assertEquals(
            ExperimentalInputRejection.MISSING_PROVENANCE,
            reject(good.copy(faces = listOf(good.faces.single().copy(provenance = null)))),
        )
        assertEquals(
            ExperimentalInputRejection.INVALID_GEOMETRY,
            reject(good.copy(sourceImageWidth = 1280)),
        )
        assertEquals(
            ExperimentalInputRejection.UNKNOWN_GEOMETRY,
            reject(good.copy(contextEpoch = epoch.copy(inputWidth = DimensionValue.Unknown))),
        )
        assertEquals(
            ExperimentalInputRejection.INTERPOLATED_INPUT,
            reject(
                good.copy(
                    faces = listOf(
                        good.faces.single().copy(
                            provenance = provenance.copy(materialization = InferenceMaterialization.INTERPOLATED),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun l01SparseOutputKeepsLiveLinkOrderAndPresenceMask() {
        val clock = FakeClock()
        val data = context(clock).track(clock, 640, 480)
        val wire = LiveLinkBlendShapes.lower(data.blendShapes)
        val mask = LiveLinkBlendShapes.presentMask(data.blendShapes)

        assertEquals(LiveLinkBlendShapes.COUNT, wire.size)
        val blinkIndex = LiveLinkBlendShapes.order.indexOf(BlendShape.EYE_BLINK_LEFT)
        assertEquals(0.25f, wire[blinkIndex])
        assertEquals(2, java.lang.Long.bitCount(mask))
        // A channel the estimator never produced is a substitute zero, flagged absent by the mask.
        val missing = LiveLinkBlendShapes.order.indexOf(BlendShape.MOUTH_SMILE_LEFT)
        assertEquals(0f, wire[missing])
        assertEquals(0L, mask and (1L shl missing))
    }
}
