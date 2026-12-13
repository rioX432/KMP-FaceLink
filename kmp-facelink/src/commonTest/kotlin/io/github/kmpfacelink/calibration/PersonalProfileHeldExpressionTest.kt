@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.FRAME_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.TAKE_FRAMES
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.TAKE_GAP_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.committed
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.context
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.enroll
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.jaw
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.left
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.lifecycle
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.right
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus.DETECTED
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus.NOT_DETECTABLE
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus.NOT_DETECTED
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.FaceLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The pre-registered person-relative held-expression check (#1042), through the production lifecycle. */
class PersonalProfileHeldExpressionTest {
    private val neutralOnly = PersonalFaceCalibrationArm(
        PersonalFaceCalibrationArm.Enrollment.NEUTRAL_ONLY,
        PersonalFaceCalibrationArm.Mapping.Linear,
    )

    // Jaw held at 0.4 (below the 0.5 ceiling) against the person's own 0.8: ratio 0.5. Right eye has a high genuine
    // rest of 0.3 against 0.95: ratio 0.316, the case a lower neutral ceiling would wrongly refuse.
    private val heldNeutral = mapOf(left to 0.1f, right to 0.3f, jaw to 0.4f)
    private val heldActive = mapOf(left to 0.6f, right to 0.95f, jaw to 0.8f)

    @Test
    fun heldExpressionBelowTheCeilingIsRefusedAgainstThePersonsOwnActivation() {
        // Act
        val result = committed(enroll(lifecycle(), neutral = heldNeutral, active = heldActive))

        // Assert
        assertEquals(setOf(left, right), result.record.ranges.keys)
        assertEquals(mapOf(jaw to PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL), result.refusedChannels)
        assertEquals(mapOf(left to NOT_DETECTED, right to NOT_DETECTED, jaw to DETECTED), result.heldExpression)
    }

    @Test
    fun neutralOnlyArmsReportAHeldExpressionBelowTheCeilingAsNotDetectableInsteadOfPassing() {
        // Act: the same takes; the neutral-only arm has no activation anchor.
        val result = committed(enroll(lifecycle(), neutral = heldNeutral, active = heldActive, arm = neutralOnly))

        // Assert: nothing is invented; the jaw is kept, and its status says the check could not see it.
        assertEquals(setOf(left, right, jaw), result.record.ranges.keys)
        assertEquals(emptyMap(), result.refusedChannels)
        assertEquals(
            mapOf(left to NOT_DETECTABLE, right to NOT_DETECTABLE, jaw to NOT_DETECTABLE),
            result.heldExpression,
        )
    }

    @Test
    fun neutralOnlyArmsStillRefuseAtTheCeiling() {
        // Act
        val result = committed(enroll(lifecycle(), neutral = heldNeutral + (jaw to 0.6f), arm = neutralOnly))

        // Assert
        assertEquals(mapOf(jaw to PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL), result.refusedChannels)
        assertEquals(mapOf(left to NOT_DETECTABLE, right to NOT_DETECTABLE, jaw to DETECTED), result.heldExpression)
    }

    @Test
    fun aRatioExactlyAtTheThresholdIsRefusedAndJustBelowItIsKept() {
        // Arrange: activation at 1, so the anchor is exactly 1 and the ratio is the neutral baseline itself.
        val atThreshold = PersonalProfileFitter.HELD_EXPRESSION_RATIO_THRESHOLD
        val neutral = mapOf(left to JUST_BELOW_THRESHOLD, right to 0.1f, jaw to atThreshold)
        val active = mapOf(left to 1f, right to 1f, jaw to 1f)

        // Act
        val result = committed(enroll(lifecycle(), neutral = neutral, active = active))

        // Assert
        val jawRange = PersonalFaceCalibration.CalibrationRange(atThreshold, 1f - atThreshold)
        assertEquals(1f, jawRange.neutral + jawRange.span, "the tie is exact in Float")
        assertEquals(mapOf(left to NOT_DETECTED, right to NOT_DETECTED, jaw to DETECTED), result.heldExpression)
        assertEquals(setOf(left, right), result.record.ranges.keys)
    }

    @Test
    fun whenEveryFittedChannelIsHeldTheRefusalNamesEachChannelAndItsStatus() {
        // Act
        val allHeld = mapOf(left to 0.45f, right to 0.45f, jaw to 0.4f)
        val result = enroll(lifecycle(), neutral = allHeld, active = heldActive)

        // Assert
        val refused = assertIs<PersonalProfileCommitResult.Refused>(result)
        assertEquals(PersonalProfileRefusal.NO_USABLE_CHANNEL, refused.reason)
        val held = PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL
        assertEquals(mapOf(left to held, right to held, jaw to held), refused.refusedChannels)
        assertEquals(mapOf(left to DETECTED, right to DETECTED, jaw to DETECTED), refused.heldExpression)
    }

    @Test
    fun apertureGeometryHasNoDeclaredScaleSoItsChannelsAreNotDetectable() {
        // Arrange: lips held almost as open during neutral (8 px) as in the activation take (10 px).
        val lifecycle = lifecycle()
        val runtime = context()
        val source = PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE
        assertEquals(null, lifecycle.beginEnrollment(runtime, source, PersonalFaceCalibrationArm.DEFAULT, setOf(jaw)))
        val enrollment = requireNotNull(lifecycle.enrollment)

        // Act
        assertEquals(null, enrollment.beginNeutral())
        offerLips(enrollment, startMs = 0L, gapPx = HELD_LIP_GAP_PX)
        assertEquals(null, enrollment.beginActivation(jaw))
        offerLips(enrollment, startMs = TAKE_GAP_MS, gapPx = ACTIVE_LIP_GAP_PX)
        val result = committed(lifecycle.commit())

        // Assert
        assertEquals(setOf(jaw), result.record.ranges.keys)
        assertEquals(mapOf(jaw to NOT_DETECTABLE), result.heldExpression)
    }

    private fun offerLips(enrollment: PersonalProfileEnrollment, startMs: Long, gapPx: Float) {
        repeat(TAKE_FRAMES) { index ->
            val time = startMs + index * FRAME_MS
            val epoch = enrollment.context.epoch
            val identity = CandidateInputIdentity(epoch.epochId, 0u, 0, time)
            val input = CandidateObservationInput(
                identity,
                emptyMap(),
                lipLandmarks(gapPx),
                PersonalProfileFixtures.WIDTH,
                PersonalProfileFixtures.HEIGHT,
            )
            assertEquals(PersonalProfileOffer.ACCEPTED, enrollment.offer(PersonalProfileObservation.Face(epoch, input)))
        }
        enrollment.endTake()
    }

    // Inner-lip corners 61/291 are 40 px apart; 13/14 are the upper and lower inner-lip midpoints.
    private fun lipLandmarks(gapPx: Float): List<FaceLandmark> {
        val points = MutableList(LANDMARK_COUNT) { FaceLandmark(0f, 0f, null) }
        fun point(index: Int, x: Float, y: Float) {
            points[index] = FaceLandmark(x / PersonalProfileFixtures.WIDTH, y / PersonalProfileFixtures.HEIGHT, null)
        }
        point(LIP_LEFT_CORNER, LIP_LEFT_X, LIP_Y)
        point(LIP_RIGHT_CORNER, LIP_RIGHT_X, LIP_Y)
        point(LIP_UPPER, LIP_MID_X, LIP_Y)
        point(LIP_LOWER, LIP_MID_X, LIP_Y + gapPx)
        return points
    }

    private companion object {
        const val JUST_BELOW_THRESHOLD = 0.44f
        const val HELD_LIP_GAP_PX = 8f
        const val ACTIVE_LIP_GAP_PX = 10f
        const val LANDMARK_COUNT = 478
        const val LIP_LEFT_CORNER = 61
        const val LIP_RIGHT_CORNER = 291
        const val LIP_UPPER = 13
        const val LIP_LOWER = 14
        const val LIP_LEFT_X = 290f
        const val LIP_RIGHT_X = 330f
        const val LIP_MID_X = 310f
        const val LIP_Y = 180f
    }
}
