@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnrollmentControllerTest {
    private val processor = ExperimentalFaceProcessor(
        ExperimentalFaceProcessingConfig("test", ExperimentalProcessingMode.BASELINE),
    )
    private var clock = 0L

    private fun feed(controller: EnrollmentController, count: Int, left: Float = 0.1f, jaw: Float = 0.1f): Boolean {
        var dropped = false
        repeat(count) {
            val packet = processor.process(syntheticFrame(clock++, left = left, jaw = jaw))
            dropped = controller.observe(packet) || dropped
        }
        return dropped
    }

    private fun enrollBlink(controller: EnrollmentController) {
        controller.beginNeutral()
        feed(controller, 6, left = 0.1f)
        controller.finishNeutral()
        controller.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(controller, 6, left = 0.9f)
        controller.finishActivation()
        controller.finishProfile()
    }

    @Test
    fun readyChannelsOnlyGetReplaceRoutes() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        val snapshot = controller.snapshot()
        assertEquals(EnrollmentState.Ready, snapshot.state)
        assertEquals(setOf(EnrollmentChannel.BLINK_LEFT), snapshot.readyChannels)
        val applied = assertNotNull(controller.apply())
        assertEquals(setOf(BlendShape.EYE_BLINK_LEFT), applied.policy.routes.keys)
        assertEquals(EnrollmentState.Applied, controller.snapshot().state)
        assertEquals(applied.expiresAtMs, 11L + EnrollmentController.PROFILE_TTL_MS)
    }

    @Test
    fun channelWithTooFewSamplesIsInsufficientAndGetsNoRoute() {
        val controller = EnrollmentController()
        controller.beginNeutral()
        feed(controller, 6)
        controller.finishNeutral()
        controller.beginActivation(EnrollmentChannel.JAW_OPEN)
        feed(controller, 3, jaw = 0.9f)
        controller.finishActivation()
        controller.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(controller, 6, left = 0.9f)
        controller.finishActivation()
        controller.finishProfile()
        val snapshot = controller.snapshot()
        assertEquals(EnrollmentState.Ready, snapshot.state)
        assertEquals(setOf(EnrollmentChannel.JAW_OPEN), snapshot.insufficientChannels)
        assertEquals(setOf(BlendShape.EYE_BLINK_LEFT), assertNotNull(controller.apply()).policy.routes.keys)
    }

    @Test
    fun noReadyChannelIsInsufficientAndCannotApply() {
        val controller = EnrollmentController()
        controller.beginNeutral()
        feed(controller, 6)
        controller.finishNeutral()
        controller.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(controller, 6, left = 0.11f) // span below the 0.025 floor
        controller.finishActivation()
        controller.finishProfile()
        assertEquals(EnrollmentState.Insufficient, controller.snapshot().state)
        assertNull(controller.apply())
    }

    @Test
    fun bufferStopsAtLimitWithoutOverwritingEarlySamples() {
        val controller = EnrollmentController()
        controller.beginNeutral()
        feed(controller, 6)
        controller.finishNeutral()
        controller.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(controller, EnrollmentController.MAX_BUFFERED_INPUTS + 50, left = 0.9f)
        val snapshot = controller.snapshot()
        assertEquals(EnrollmentController.MAX_BUFFERED_INPUTS, snapshot.bufferedCount)
        assertEquals(EnrollmentFailure.BUFFER_LIMIT, snapshot.failure)
        assertTrue(!snapshot.capturing)
    }

    @Test
    fun neutralThatHitsItsCapStillLeavesRoomToEnrollAndApply() {
        val controller = EnrollmentController()
        controller.beginNeutral()
        feed(controller, EnrollmentController.MAX_BUFFERED_INPUTS + 10)
        assertEquals(EnrollmentController.MAX_NEUTRAL_INPUTS, controller.snapshot().bufferedCount)
        controller.finishNeutral()
        controller.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(controller, 6, left = 0.9f)
        controller.finishActivation()
        controller.finishProfile()
        assertNotNull(controller.apply())
    }

    @Test
    fun failedFitWhileAProfileIsActiveKeepsTheStateApplied() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        assertNotNull(controller.apply())
        controller.beginNeutral()
        feed(controller, 2)
        controller.finishNeutral()
        controller.finishProfile()
        val snapshot = controller.snapshot()
        assertEquals(EnrollmentState.Applied, snapshot.state)
        assertTrue(snapshot.profileActive)
    }

    @Test
    fun failedRetryKeepsThePreviousProfileInTheSameContext() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        val first = assertNotNull(controller.apply())
        controller.beginNeutral()
        feed(controller, 2)
        controller.finishNeutral() // too short
        controller.finishProfile()
        assertEquals(EnrollmentFailure.NEUTRAL_MISSING, controller.snapshot().failure)
        assertTrue(controller.snapshot().profileActive)
        assertEquals(first, controller.appliedProfile)
        controller.cancel()
        assertEquals(EnrollmentState.Applied, controller.snapshot().state)
    }

    @Test
    fun sourceChangeDiscardsTheAppliedProfileAndTheAttempt() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        assertNotNull(controller.apply())
        val other = ExperimentalFaceProcessor(ExperimentalFaceProcessingConfig("o", ExperimentalProcessingMode.BASELINE))
        val frame: FaceTrackingData = syntheticFrame(clock++, epoch = syntheticEpoch(epochId = 2u))
        val dropped = controller.observe(other.process(frame))
        assertTrue(dropped)
        assertNull(controller.appliedProfile)
        assertEquals(EnrollmentFailure.SOURCE_CHANGED, controller.snapshot().failure)
    }

    @Test
    fun profileExpiresAtTheFixedTimeAndImpossibleExpiryFailsTheAttempt() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        val profile = assertNotNull(controller.apply())
        clock = profile.expiresAtMs
        assertTrue(feed(controller, 1))
        assertNull(controller.appliedProfile)
        assertEquals(EnrollmentFailure.EXPIRED, controller.snapshot().failure)

        val overflow = EnrollmentController()
        clock = Long.MAX_VALUE - 100
        overflow.beginNeutral()
        feed(overflow, 6)
        overflow.finishNeutral()
        overflow.beginActivation(EnrollmentChannel.BLINK_LEFT)
        feed(overflow, 6, left = 0.9f)
        overflow.finishActivation()
        overflow.finishProfile()
        assertEquals(EnrollmentFailure.EXPIRY_OVERFLOW, overflow.snapshot().failure)
        assertNull(overflow.apply())
    }

    @Test
    fun discardAllDropsEverything() {
        val controller = EnrollmentController()
        enrollBlink(controller)
        controller.apply()
        controller.discardAll()
        assertNull(controller.appliedProfile)
        assertEquals(EnrollmentState.Idle, controller.snapshot().state)
        assertEquals(0, controller.snapshot().bufferedCount)
    }
}
