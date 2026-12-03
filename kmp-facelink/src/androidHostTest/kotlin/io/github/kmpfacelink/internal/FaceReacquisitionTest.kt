package io.github.kmpfacelink.internal

import android.graphics.Bitmap
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import io.github.kmpfacelink.api.PlatformContext
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.DetectionConfig
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.FrameSkipConfig
import io.github.kmpfacelink.model.SessionInstanceId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Optional
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FaceReacquisitionTest {

    @Test
    fun defaultSmoothingDropsHistoryAfterNoFace() = runBlocking {
        val config = FaceTrackerConfig(detectionConfig = DetectionConfig(maxFaces = 2))
        CallbackReplay(config).use { replay ->
            val first = replay.result(100L, 0.8f, 0.6f)
            val continued = replay.result(133L, 1f, 1f)
            val lost = replay.result(166L)
            val recovered = (0..5).map { index -> replay.result(199L + 33L * index, 0f, 0f) }
            val primary = recovered.map { it.blendShapes.getValue(SHAPE) }
            val secondary = recovered.map { it.faces[1].blendShapes.getValue(SHAPE) }
            println("FACE_REACQUISITION primary=$primary secondary=$secondary")

            assertEquals(0.8f, first.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0.9f, continued.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0.8f, continued.faces[1].blendShapes.getValue(SHAPE), TOLERANCE)
            assertFalse(lost.isTracking)
            assertTrue(lost.blendShapes.isEmpty())
            assertTrue(recovered.all { it.isTracking })
            assertTrue(primary.all { abs(it) <= TOLERANCE }, "Stale primary expression: $primary")
            assertTrue(secondary.all { abs(it) <= TOLERANCE }, "Stale secondary expression: $secondary")
            assertEquals(1uL, recovered.first().faces[0].provenance?.processingStateRevision)
            val resumed = replay.result(397L, 1f, 1f)
            assertEquals(0.5f, resumed.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0.5f, resumed.faces[1].blendShapes.getValue(SHAPE), TOLERANCE)
        }
    }

    @Test
    fun noFaceInvalidatesInterpolationUntilFreshHistoryExists() = runBlocking {
        val config = FaceTrackerConfig(frameSkipConfig = FrameSkipConfig(enabled = true))
        CallbackReplay(config).use { replay ->
            replay.result(100L, 1f)
            replay.result(133L, 1f)
            assertFalse(replay.shouldProcess(166L))
            assertFalse(replay.shouldProcess(199L))
            assertTrue(replay.shouldProcess(232L))
            replay.result(232L)
            val processAfterLoss = replay.shouldProcess(265L)
            val outputAfterLoss = replay.latest()
            println(
                "FACE_REACQUISITION processAfterLoss=$processAfterLoss trackingAfterLoss=${outputAfterLoss.isTracking}",
            )

            assertTrue(processAfterLoss)
            assertFalse(outputAfterLoss.isTracking)
            replay.result(265L, 0f)
            assertTrue(replay.shouldProcess(298L))
            replay.result(298L, 0f)
            assertFalse(replay.shouldProcess(331L))
            assertTrue(replay.latest().isTracking)
        }
    }

    @Test
    fun delayedLossFromPreviousEpochDoesNotResetActiveTracking() = runBlocking {
        CallbackReplay(FaceTrackerConfig()).use { replay ->
            val first = replay.result(100L, 0.8f)
            replay.advanceEpoch()
            assertEquals(first, replay.result(133L, submittedBeforeEpochChange = true))

            val continued = replay.result(166L, 0.6f)
            assertEquals(0.7f, continued.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0uL, continued.faces.single().provenance?.processingStateRevision)
        }
    }

    @Test
    fun anOlderNoFaceResultCannotEraseANewerDetectionInTheSameEpoch() = runBlocking {
        CallbackReplay(FaceTrackerConfig()).use { replay ->
            replay.result(100L, 0.8f)
            val latest = replay.result(166L, 0.6f)
            assertEquals(latest, replay.result(133L))

            val continued = replay.result(199L, 0.4f)
            assertEquals(0.55f, continued.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0uL, continued.faces.single().provenance?.processingStateRevision)
        }
    }

    @Test
    fun aDelayedDetectionBeforeTheLossCannotSeedRecovery() = runBlocking {
        CallbackReplay(FaceTrackerConfig()).use { replay ->
            replay.result(100L, 0.8f)
            replay.advanceEpoch()
            val lost = replay.result(166L)
            assertEquals(lost, replay.result(133L, 1f, submittedBeforeEpochChange = true))

            val recovered = replay.result(199L, 0f)
            assertEquals(0f, recovered.blendShapes.getValue(SHAPE), TOLERANCE)
        }
    }

    @Test
    fun secondarySmoothingRestartsAfterItsIndexStopsAppearing() = runBlocking {
        val config = FaceTrackerConfig(detectionConfig = DetectionConfig(maxFaces = 2))
        CallbackReplay(config).use { replay ->
            replay.result(100L, 1f, 1f)
            assertEquals(1, replay.result(133L, 0f).faces.size)

            val recovered = replay.result(166L, 0f, 0f)
            assertEquals(0.25f, recovered.blendShapes.getValue(SHAPE), TOLERANCE)
            assertEquals(0f, recovered.faces[1].blendShapes.getValue(SHAPE), TOLERANCE)
        }
    }

    /** Seeds submission contexts so detections can enter the tracker without camera or model assets. */
    private class CallbackReplay(config: FaceTrackerConfig) : AutoCloseable {
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        private val session = SessionInstanceId("synthetic-reacquisition")
        private val tracker = MediaPipeFaceTracker(
            PlatformContext(RuntimeEnvironment.getApplication(), owner),
            config,
            sessionInstanceId = session,
        )
        private val firstEpoch = buildAndroidTrackingEpoch(
            epochId = 1u,
            sessionInstanceId = session,
            config = config,
            resolvedDelegate = Delegate.CPU,
            modelSha256 = "a".repeat(64),
            inputWidth = 640,
            inputHeight = 480,
            mirroredBeforeInference = true,
        )
        private var epoch = firstEpoch
        private val processor = field("resultProcessor").get(tracker) as FaceResultProcessor
        private val store = field("submittedFrameContexts").get(tracker) as SubmittedFrameContextStore
        private val callback = tracker.javaClass
            .getDeclaredMethod("onFaceLandmarkerResult", FaceLandmarkerResult::class.java, MPImage::class.java)
            .apply { isAccessible = true }
        private val frameDecision = tracker.javaClass
            .getDeclaredMethod("shouldProcessFrame", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        private val image = BitmapImageBuilder(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)).build()

        init {
            field("currentEpoch").set(tracker, epoch)
        }

        fun advanceEpoch() {
            epoch = firstEpoch.copy(epochId = 2u)
            field("currentEpoch").set(tracker, epoch)
        }

        suspend fun result(
            timestampMs: Long,
            vararg scores: Float,
            submittedBeforeEpochChange: Boolean = false,
        ): FaceTrackingData {
            val submissionEpoch = if (submittedBeforeEpochChange) firstEpoch else epoch
            store.record(timestampMs, SubmittedFrameContext(submissionEpoch, processor))
            callback.invoke(tracker, SyntheticResult(timestampMs, scores), image)
            return latest()
        }

        fun shouldProcess(timestampMs: Long): Boolean = frameDecision.invoke(tracker, timestampMs) as Boolean

        suspend fun latest(): FaceTrackingData = tracker.trackingData.first()

        override fun close() {
            image.close()
            tracker.release()
        }

        private fun field(name: String) = tracker.javaClass.getDeclaredField(name).apply { isAccessible = true }
    }

    private class SyntheticResult(private val timestampMs: Long, scores: FloatArray) : FaceLandmarkerResult() {
        private val faces = scores.map { listOf(Category.create(it, 0, SHAPE.arKitName, "")) }

        override fun timestampMs(): Long = timestampMs

        override fun faceLandmarks(): List<List<NormalizedLandmark>> = emptyList()

        override fun faceBlendshapes(): Optional<List<List<Category>>> = Optional.of(faces)

        override fun facialTransformationMatrixes(): Optional<List<FloatArray>> = Optional.empty()
    }

    private companion object {
        private val SHAPE = BlendShape.MOUTH_SMILE_LEFT
        private const val TOLERANCE = 1e-6f
    }
}
