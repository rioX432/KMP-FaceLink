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
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.SessionInstanceId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubmissionAlignedOutputTest {

    @Test
    fun callbackUsesSubmissionEpochSizeAfterCameraResolutionChanges() = runBlocking {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val session = SessionInstanceId("submission-aligned")
        val config = FaceTrackerConfig()
        val tracker = MediaPipeFaceTracker(
            PlatformContext(RuntimeEnvironment.getApplication(), owner),
            config,
            sessionInstanceId = session,
        )
        val image = BitmapImageBuilder(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)).build()
        try {
            val oldEpoch = epoch(1u, session, config, width = 640, height = 480)
            val newEpoch = epoch(2u, session, config, width = 480, height = 640)
            val processor = field(tracker, "resultProcessor").get(tracker) as FaceResultProcessor
            val store = field(tracker, "submittedFrameContexts").get(tracker) as SubmittedFrameContextStore
            val camera = checkNotNull(field(tracker, "cameraPipeline").get(tracker))
            val callback = tracker.javaClass
                .getDeclaredMethod("onFaceLandmarkerResult", FaceLandmarkerResult::class.java, MPImage::class.java)
                .apply { isAccessible = true }

            // Old frame submitted at 640x480, then the camera metadata changes before its callback.
            field(tracker, "currentEpoch").set(tracker, oldEpoch)
            store.record(100L, SubmittedFrameContext(oldEpoch, processor))
            setSize(camera, width = 480, height = 640)
            callback.invoke(tracker, SyntheticResult(100L), image)
            val old = tracker.trackingData.first()
            assertEquals(640, old.sourceImageWidth)
            assertEquals(480, old.sourceImageHeight)
            assertEquals(DimensionValue.Known(640), old.contextEpoch?.inputWidth)
            assertEquals(DimensionValue.Known(480), old.contextEpoch?.inputHeight)
            assertEquals(oldEpoch.epochId, old.faces.first().provenance?.contextEpochId)

            // A frame submitted after the change carries the new size.
            field(tracker, "currentEpoch").set(tracker, newEpoch)
            store.record(133L, SubmittedFrameContext(newEpoch, processor))
            callback.invoke(tracker, SyntheticResult(133L), image)
            val fresh: FaceTrackingData = tracker.trackingData.first()
            assertEquals(480, fresh.sourceImageWidth)
            assertEquals(640, fresh.sourceImageHeight)
        } finally {
            image.close()
            tracker.release()
        }
    }

    private fun epoch(id: ULong, session: SessionInstanceId, config: FaceTrackerConfig, width: Int, height: Int) =
        buildAndroidTrackingEpoch(
            epochId = id,
            sessionInstanceId = session,
            config = config,
            resolvedDelegate = Delegate.CPU,
            modelSha256 = "a".repeat(64),
            inputWidth = width,
            inputHeight = height,
            mirroredBeforeInference = true,
        )

    private fun setSize(camera: Any, width: Int, height: Int) {
        camera.javaClass.getDeclaredField("lastImageWidth").apply { isAccessible = true }.setInt(camera, width)
        camera.javaClass.getDeclaredField("lastImageHeight").apply { isAccessible = true }.setInt(camera, height)
    }

    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private class SyntheticResult(private val timestampMs: Long) : FaceLandmarkerResult() {
        private val faces = listOf(listOf(Category.create(0.5f, 0, BlendShape.MOUTH_SMILE_LEFT.arKitName, "")))

        override fun timestampMs(): Long = timestampMs

        override fun faceLandmarks(): List<List<NormalizedLandmark>> = emptyList()

        override fun faceBlendshapes(): Optional<List<List<Category>>> = Optional.of(faces)

        override fun facialTransformationMatrixes(): Optional<List<FloatArray>> = Optional.empty()
    }
}
