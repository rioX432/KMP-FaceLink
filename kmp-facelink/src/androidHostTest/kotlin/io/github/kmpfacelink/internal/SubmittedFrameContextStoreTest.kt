package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.util.PlatformLock
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
class SubmittedFrameContextStoreTest {

    @Test
    fun duplicateTimestampIsRejectedAndKeepsTheOriginalContext() {
        val store = SubmittedFrameContextStore()
        val first = context(epochId = 1u)
        val second = context(epochId = 2u)

        store.record(100L, first)
        assertFailsWith<IllegalStateException> { store.record(100L, second) }

        assertEquals(1, store.size())
        assertSame(first, store.take(100L))
        assertNull(store.take(100L))
    }

    private fun context(epochId: ULong) = SubmittedFrameContext(
        epoch = buildAndroidTrackingEpoch(
            epochId = epochId,
            sessionInstanceId = SessionInstanceId("store-test"),
            config = FaceTrackerConfig(),
            resolvedDelegate = com.google.mediapipe.tasks.core.Delegate.CPU,
            modelSha256 = "a".repeat(64),
            inputWidth = 640,
            inputHeight = 480,
            mirroredBeforeInference = false,
        ),
        resultProcessor = FaceResultProcessor(
            config = FaceTrackerConfig(),
            pipelineLock = PlatformLock(),
            isReleased = { false },
            isEnhancerDisabled = { false },
        ),
    )
}
