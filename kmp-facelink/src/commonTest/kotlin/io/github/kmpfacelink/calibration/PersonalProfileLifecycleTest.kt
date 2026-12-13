@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.EVALUATION_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.FRAME_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.MutableClock
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.OTHER_MODEL_SHA256
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.TTL_MS
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.begin
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.bits
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.channels
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.committed
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.context
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.enroll
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.epoch
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.face
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.jaw
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.left
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.lifecycle
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.offerTake
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.refusal
import io.github.kmpfacelink.calibration.PersonalProfileFixtures.right
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.TransformKind
import io.github.kmpfacelink.model.TransformSpec
import io.github.kmpfacelink.model.TransformStateDependence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersonalProfileLifecycleTest {
    private val evaluation = mapOf(left to 0.35f, right to 0.5f, jaw to 0.3f, BlendShape.MOUTH_SMILE_LEFT to 0.4f)

    @Test
    fun enrollmentRequiresExplicitOptInAndOptOutDeletesEverything() {
        // Arrange
        val lifecycle = PersonalProfileLifecycle(MutableClock(), TTL_MS)

        // Act
        val refused = lifecycle.beginEnrollment(
            context(),
            PersonalFaceCalibrationSource.ESTIMATOR,
            PersonalFaceCalibrationArm.DEFAULT,
            channels,
        )
        lifecycle.optIn()
        committed(enroll(lifecycle))
        lifecycle.optOut()

        // Assert
        assertEquals(PersonalProfileRefusal.NOT_OPTED_IN, refused)
        val snapshot = lifecycle.snapshot()
        assertFalse(snapshot.optedIn)
        assertNull(snapshot.committedSha256)
        assertNull(snapshot.lastGoodSha256)
        assertNull(lifecycle.exportProfile())
        assertEquals(PersonalProfileRefusal.NOT_OPTED_IN, lifecycle.importProfile("anything"))
    }

    @Test
    fun committedProfileAppliesExactlyTheExistingFitAndPassesOtherChannelsThrough() {
        // Arrange
        val lifecycle = lifecycle()
        val result = committed(enroll(lifecycle))
        val runtime = context()
        val reference = assertNotNull(referenceFit(runtime))
        val session = CandidateObservationSession(reference.producersFor(runtime))
        val sample = face(runtime.epoch, EVALUATION_MS, evaluation)

        // Act
        assertNull(lifecycle.bindRuntime(runtime))
        val output = lifecycle.apply(sample)

        // Assert
        assertTrue(result.refusedChannels.isEmpty())
        assertNull(output.fallback)
        assertEquals(channels, output.calibrated)
        val expected = session.observe(sample.input, CandidateSelectionPolicy.DEFAULT_OFF).alternatives
            .associate { requireNotNull(it.proposedTarget) to requireNotNull(it.value) }
        for (shape in channels) {
            assertEquals(expected.getValue(shape).toRawBits(), output.values.getValue(shape).toRawBits())
        }
        assertEquals(0.5f, output.values.getValue(left), TOLERANCE)
        assertEquals(0.4f, output.values.getValue(BlendShape.MOUTH_SMILE_LEFT))
        assertEquals(evaluation.keys, output.values.keys)
    }

    @Test
    fun wrongIdentityIsRefusedAndFallsBackToTheUntouchedBaseline() {
        // Arrange
        val enrolled = lifecycle()
        committed(enroll(enrolled))
        val restored = lifecycle()
        assertNull(restored.importProfile(assertNotNull(enrolled.exportProfile())))
        val other = context(enrollment = "local-synthetic-b")

        // Act
        val reason = restored.bindRuntime(other)
        val output = restored.apply(face(other.epoch, EVALUATION_MS, evaluation))

        // Assert
        assertEquals(PersonalProfileRefusal.WRONG_IDENTITY, reason)
        assertEquals(PersonalProfileRefusal.WRONG_IDENTITY, output.fallback)
        assertEquals(bits(evaluation), bits(output.values))
        assertTrue(output.calibrated.isEmpty())
    }

    @Test
    fun laterSessionOfTheSameConfigurationIsAcceptedButInputFromAnotherSessionOrEpochFallsBack() {
        // Arrange
        val enrolled = lifecycle()
        committed(enroll(enrolled))
        val restored = lifecycle()
        assertNull(restored.importProfile(assertNotNull(enrolled.exportProfile())))
        val laterSession = context(epoch("synthetic-session-2", epochId = 7u))
        val firstSession = context()
        val sameSessionOtherEpoch = epoch("synthetic-session-2", epochId = 8u)

        // Act
        val reason = restored.bindRuntime(laterSession)
        val fromLater = restored.apply(face(laterSession.epoch, EVALUATION_MS, evaluation))
        val fromFirst = restored.apply(face(firstSession.epoch, EVALUATION_MS + FRAME_MS, evaluation))
        val fromOtherEpoch = restored.apply(face(sameSessionOtherEpoch, EVALUATION_MS + 2 * FRAME_MS, evaluation))
        // Same epoch object, but an input identity that names another epoch.
        val mislabeled = PersonalProfileObservation.Face(
            laterSession.epoch,
            PersonalProfileFixtures.input(sameSessionOtherEpoch, EVALUATION_MS + 3 * FRAME_MS, evaluation),
        )
        val fromMislabeled = restored.apply(mislabeled)

        // Assert
        assertNull(reason)
        assertNull(fromLater.fallback)
        assertEquals(channels, fromLater.calibrated)
        for (output in listOf(fromFirst, fromOtherEpoch, fromMislabeled)) {
            assertEquals(PersonalProfileRefusal.CONTEXT_MISMATCH, output.fallback)
            assertEquals(bits(evaluation), bits(output.values))
        }
    }

    @Test
    fun everyBoundContextDimensionIsDetectedAndNamed() {
        // Arrange
        val enrolled = lifecycle()
        committed(enroll(enrolled))
        val text = assertNotNull(enrolled.exportProfile())
        val cases = mapOf(
            context(epoch(model = Known(OTHER_MODEL_SHA256))) to setOf("estimator.modelSha256", "configuration"),
            context(epoch(mirrored = Known(true))) to setOf("input.mirrored", "configuration"),
            context(epoch(width = Known(PersonalProfileFixtures.HEIGHT), height = Known(PersonalProfileFixtures.WIDTH)))
                to setOf("input.resolution", "input.orientation", "configuration"),
            context(epoch(width = Known(LARGER_WIDTH), height = Known(LARGER_HEIGHT)))
                to setOf("input.resolution", "configuration"),
            context(preprocessing = "synthetic-other-v1") to setOf("preprocessing"),
        )

        for ((runtime, expected) in cases) {
            val restored = lifecycle()
            assertNull(restored.importProfile(text))

            // Act
            val reason = restored.bindRuntime(runtime)
            val output = restored.apply(face(runtime.epoch, EVALUATION_MS, evaluation))

            // Assert
            assertEquals(PersonalProfileRefusal.CONTEXT_MISMATCH, reason, "reason for $expected")
            assertEquals(expected, restored.snapshot().mismatchedFields)
            assertEquals(bits(evaluation), bits(output.values), "baseline for $expected")
        }
    }

    @Test
    fun unknownContextAndStaleOrCorruptProfilesAreRefusedWithoutChangingState() {
        // Arrange
        val clock = MutableClock()
        val lifecycle = lifecycle(clock)
        val first = committed(enroll(lifecycle))
        val olderText = assertNotNull(lifecycle.exportProfile())
        val second = committed(enroll(lifecycle, neutral = mapOf(left to 0.15f, right to 0.2f, jaw to 0.05f)))
        val before = lifecycle.snapshot()

        // Act
        val stale = lifecycle.importProfile(olderText)
        val corrupt = lifecycle.importProfile(olderText.replaceFirst("revision=1", "revision=9"))
        val unknown = lifecycle.bindRuntime(context(epoch(model = DimensionValue.Unknown)))

        // Assert
        assertEquals(1uL, first.record.revision)
        assertEquals(2uL, second.record.revision)
        assertEquals(PersonalProfileRefusal.STALE_REVISION, stale)
        assertEquals(PersonalProfileRefusal.CORRUPT_PROFILE, corrupt)
        assertEquals(PersonalProfileRefusal.UNKNOWN_CONTEXT, unknown)
        assertEquals(before.committedSha256, lifecycle.snapshot().committedSha256)
        assertEquals(before.lastGoodSha256, lifecycle.snapshot().lastGoodSha256)
    }

    @Test
    fun expiryFallsBackOnApplyAndRefusesImport() {
        // Arrange
        val clock = MutableClock()
        val lifecycle = lifecycle(clock)
        committed(enroll(lifecycle))
        val runtime = context()
        assertNull(lifecycle.bindRuntime(runtime))
        val text = assertNotNull(lifecycle.exportProfile())
        val beforeExpiry = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, evaluation))

        // Act
        clock.now += TTL_MS
        val atExpiry = lifecycle.apply(face(runtime.epoch, EVALUATION_MS + FRAME_MS, evaluation))
        val fresh = lifecycle(clock)

        // Assert
        assertNull(beforeExpiry.fallback)
        assertEquals(PersonalProfileRefusal.EXPIRED, atExpiry.fallback)
        assertEquals(bits(evaluation), bits(atExpiry.values))
        assertEquals(PersonalProfileRefusal.EXPIRED, lifecycle.snapshot().inactiveReason)
        assertEquals(PersonalProfileRefusal.EXPIRED, fresh.importProfile(text))
        assertEquals(PersonalProfileRefusal.EXPIRED, lifecycle.bindRuntime(runtime))
    }

    @Test
    fun noFaceStaleAndRepeatedInputNeverProduceCalibratedOrInventedValues() {
        // Arrange
        val lifecycle = lifecycle()
        committed(enroll(lifecycle))
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val first = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, evaluation))

        // Act
        val noFace = lifecycle.apply(PersonalProfileObservation.NoFace(EVALUATION_MS + FRAME_MS))
        val repeated = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, evaluation))
        val stale = lifecycle.apply(face(runtime.epoch, EVALUATION_MS - FRAME_MS, evaluation))
        val next = lifecycle.apply(face(runtime.epoch, EVALUATION_MS + 2 * FRAME_MS, evaluation))

        // Assert
        assertNull(first.fallback)
        assertEquals(PersonalProfileRefusal.NO_FACE, noFace.fallback)
        assertTrue(noFace.values.isEmpty())
        assertEquals(PersonalProfileRefusal.DOUBLE_APPLICATION, repeated.fallback)
        assertEquals(bits(evaluation), bits(repeated.values))
        assertEquals(PersonalProfileRefusal.STALE_INPUT, stale.fallback)
        assertEquals(bits(evaluation), bits(stale.values))
        assertEquals(bits(first.values), bits(next.values))
    }

    @Test
    fun aPipelineThatAlreadyCalibratesIsRefusedForEnrollmentAndApplication() {
        // Arrange
        val calibrator = TransformSpec(
            kind = TransformKind.CALIBRATOR,
            implementationId = "session-range-calibrator-v1",
            configurationFingerprint = "synthetic",
            stateDependence = TransformStateDependence.SESSION_LEARNED_STATE,
        )
        val calibrated = context(epoch(transforms = listOf(calibrator)))
        val lifecycle = lifecycle()
        committed(enroll(lifecycle))

        // Act
        val enrollment = lifecycle.beginEnrollment(
            calibrated,
            PersonalFaceCalibrationSource.ESTIMATOR,
            PersonalFaceCalibrationArm.DEFAULT,
            channels,
        )
        val binding = lifecycle.bindRuntime(calibrated)
        val output = lifecycle.apply(face(calibrated.epoch, EVALUATION_MS, evaluation))

        // Assert
        assertEquals(PersonalProfileRefusal.ALREADY_CALIBRATED, enrollment)
        assertEquals(PersonalProfileRefusal.ALREADY_CALIBRATED, binding)
        assertEquals(PersonalProfileRefusal.ALREADY_CALIBRATED, output.fallback)
        assertEquals(bits(evaluation), bits(output.values))
    }

    @Test
    fun heldExpressionDuringNeutralIsNeverFrozenAsRest() {
        // Arrange: the jaw is held open at 0.6 through the whole neutral take; left and right are at rest.
        val held = mapOf(left to 0.1f, right to 0.2f, jaw to 0.6f)
        val active = mapOf(left to 0.6f, right to 0.8f, jaw to 0.9f)
        val neutralOnly = PersonalFaceCalibrationArm(
            PersonalFaceCalibrationArm.Enrollment.NEUTRAL_ONLY,
            PersonalFaceCalibrationArm.Mapping.Linear,
        )

        // Act
        val withActivation = committed(enroll(lifecycle(), neutral = held, active = active))
        val withoutActivation = committed(enroll(lifecycle(), neutral = held, active = active, arm = neutralOnly))
        val allHeld = enroll(lifecycle(), neutral = held + (left to 0.7f) + (right to 0.7f), arm = neutralOnly)

        // Assert
        for (result in listOf(withActivation, withoutActivation)) {
            assertEquals(setOf(left, right), result.record.ranges.keys)
            assertEquals(
                mapOf(jaw to PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL),
                result.refusedChannels,
            )
        }
        assertEquals(PersonalProfileRefusal.NO_USABLE_CHANNEL, refusal(allHeld))
    }

    @Test
    fun prolongedHeldExpressionDuringUseNeverUpdatesTheProfile() {
        // Arrange
        val lifecycle = lifecycle()
        val committedSha = committed(enroll(lifecycle)).record.contentSha256
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val heldValues = mapOf(left to 0.1f, right to 0.2f, jaw to 0.5f)

        // Act: one minute of a held jaw at 30 fps, then release.
        val outputs = (0 until HELD_FRAMES).map { index ->
            lifecycle.apply(face(runtime.epoch, EVALUATION_MS + index * FRAME_MS, heldValues)).values.getValue(jaw)
        }
        val release = lifecycle.apply(
            face(runtime.epoch, EVALUATION_MS + HELD_FRAMES * FRAME_MS, mapOf(jaw to 0.05f)),
        )

        // Assert
        assertTrue(outputs.all { it.toRawBits() == outputs.first().toRawBits() })
        assertEquals(0f, release.values.getValue(jaw))
        assertEquals(committedSha, lifecycle.snapshot().committedSha256)
        assertEquals(committedSha, lifecycle.committedRecord().contentSha256)
    }

    @Test
    fun partialChannelsStayAbsentOrBaselineAndAreNeverFilledWithZero() {
        // Arrange
        val lifecycle = lifecycle()
        committed(enroll(lifecycle))
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val partial = mapOf(left to 0.35f, jaw to 1.5f, BlendShape.CHEEK_PUFF to 0.2f)

        // Act
        val output = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, partial))

        // Assert: right is absent, out-of-range jaw keeps its baseline, cheek puff (not profiled) passes through.
        assertEquals(setOf(left), output.calibrated)
        assertEquals(partial.keys, output.values.keys)
        assertFalse(right in output.values)
        assertEquals(1.5f, output.values.getValue(jaw))
        assertEquals(0.2f, output.values.getValue(BlendShape.CHEEK_PUFF))
        assertEquals(setOf(right, jaw), output.channelFallbacks.keys)
        assertTrue(output.channelFallbacks.values.all { it == "calibration_signal_missing" })
    }

    @Test
    fun enrollmentRejectsOtherContextsStaleFramesFaceLossAndTheSampleBound() {
        // Arrange
        val lifecycle = PersonalProfileLifecycle(MutableClock(), TTL_MS, maxEnrollmentSamples = SMALL_BOUND)
        lifecycle.optIn()
        val runtime = context()
        assertNull(begin(lifecycle, runtime))
        val enrollment = assertNotNull(lifecycle.enrollment)
        val rest = mapOf(left to 0.1f)

        // Act / Assert
        assertEquals(PersonalProfileOffer.NO_TAKE, enrollment.offer(face(runtime.epoch, 0L, rest)))
        assertEquals(PersonalProfileRefusal.NO_NEUTRAL_TAKE, enrollment.beginActivation(left))
        assertNull(enrollment.beginNeutral())
        assertEquals(PersonalProfileRefusal.TAKE_IN_PROGRESS, enrollment.beginNeutral())
        assertEquals(PersonalProfileOffer.ACCEPTED, enrollment.offer(face(runtime.epoch, 10L, rest)))
        assertEquals(PersonalProfileOffer.STALE, enrollment.offer(face(runtime.epoch, 10L, rest)))
        assertEquals(PersonalProfileOffer.CONTEXT_MISMATCH, enrollment.offer(face(epoch("other-session"), 20L, rest)))
        assertEquals(PersonalProfileOffer.CONTEXT_MISMATCH, enrollment.offer(face(epoch(epochId = 2u), 20L, rest)))
        assertEquals(PersonalProfileOffer.TAKE_INTERRUPTED, enrollment.offer(PersonalProfileObservation.NoFace(30L)))
        assertEquals(0, enrollment.bufferedCount)
        assertNull(enrollment.beginNeutral())
        repeat(SMALL_BOUND) {
            assertEquals(PersonalProfileOffer.ACCEPTED, enrollment.offer(face(runtime.epoch, 40L + it, rest)))
        }
        assertEquals(PersonalProfileOffer.BUFFER_FULL, enrollment.offer(face(runtime.epoch, 100L, rest)))
        assertEquals(SMALL_BOUND, lifecycle.snapshot().bufferedSamples)
        assertEquals(PersonalProfileRefusal.UNSUPPORTED_CHANNEL, enrollment.beginActivation(BlendShape.CHEEK_PUFF))
        assertNull(enrollment.beginActivation(left))
        enrollment.endTake()
        assertEquals(PersonalProfileRefusal.OUT_OF_ORDER_TAKE, enrollment.beginNeutral())
    }

    @Test
    fun cancellationReleasesEveryObservationAndLeavesTheCommittedProfileAndOutputUnchanged() {
        // Arrange
        val lifecycle = lifecycle()
        committed(enroll(lifecycle))
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val before = lifecycle.snapshot()
        val expected = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, evaluation)).values
        assertNull(begin(lifecycle, runtime))
        val attempt = assertNotNull(lifecycle.enrollment)
        attempt.beginNeutral()
        offerTake(attempt, 0L, mapOf(left to 0.3f))
        assertTrue(lifecycle.snapshot().bufferedSamples > 0)

        // Act
        lifecycle.cancelEnrollment()
        val after = lifecycle.apply(face(runtime.epoch, EVALUATION_MS + FRAME_MS, evaluation)).values

        // Assert
        assertEquals(before, lifecycle.snapshot())
        assertEquals(0, attempt.bufferedCount)
        assertEquals(PersonalProfileOffer.CLOSED, attempt.offer(face(runtime.epoch, 1L, evaluation)))
        assertEquals(bits(expected), bits(after))
        assertEquals(
            PersonalProfileRefusal.NO_ENROLLMENT,
            refusal(lifecycle.commit()),
        )
    }

    @Test
    fun rollbackWithoutAnEarlierProfileRestoresLegacyOutputAndStateExactly() {
        // Arrange
        val lifecycle = lifecycle()
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val frames = (0 until STEPS).map { face(runtime.epoch, EVALUATION_MS + it * FRAME_MS, ramp(it)) }
        val legacyState = lifecycle.snapshot()
        val legacy = frames.map { bits(lifecycle.apply(it).values) }

        // Act
        committed(enroll(lifecycle))
        val calibrated = frames.map { bits(lifecycle.apply(it).values) }
        val rolledBack = lifecycle.rollback()
        val restored = frames.map { bits(lifecycle.apply(it).values) }

        // Assert
        assertEquals(frames.map { bits(it.input.estimator) }, legacy)
        assertNotEquals(legacy, calibrated)
        assertTrue(rolledBack)
        assertEquals(legacy, restored)
        assertEquals(legacyState, lifecycle.snapshot())
        assertFalse(lifecycle.rollback())
    }

    @Test
    fun rollbackRestoresTheLastGoodProfileOutputAndStateExactly() {
        // Arrange
        val lifecycle = lifecycle()
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val frames = (0 until STEPS).map { face(runtime.epoch, EVALUATION_MS + it * FRAME_MS, ramp(it)) }
        committed(enroll(lifecycle))
        val goodState = lifecycle.snapshot()
        val good = frames.map { bits(lifecycle.apply(it).values) }

        // Act
        val otherNeutral = mapOf(left to 0.2f, right to 0.3f, jaw to 0.1f)
        val second = committed(enroll(lifecycle, neutral = otherNeutral, startMs = SECOND_ENROLLMENT_MS))
        val replaced = frames.map { bits(lifecycle.apply(it).values) }
        val replacedState = lifecycle.snapshot()
        lifecycle.rollback()
        val restored = frames.map { bits(lifecycle.apply(it).values) }

        // Assert
        assertEquals(goodState.committedSha256, replacedState.lastGoodSha256)
        assertEquals(second.record.contentSha256, replacedState.committedSha256)
        assertNotEquals(good, replaced)
        assertEquals(good, restored)
        assertEquals(goodState, lifecycle.snapshot())
    }

    @Test
    fun refusedCommitIsAtomicAndKeepsTheCurrentProfile() {
        // Arrange
        val lifecycle = lifecycle()
        committed(enroll(lifecycle))
        val runtime = context()
        lifecycle.bindRuntime(runtime)
        val before = lifecycle.snapshot()
        val expected = lifecycle.apply(face(runtime.epoch, EVALUATION_MS, evaluation)).values

        // Act: a flat activation yields no usable range in the existing fit.
        val flat = mapOf(left to 0.1f, right to 0.1f, jaw to 0.1f)
        val refused = enroll(lifecycle, neutral = flat, active = flat)
        val after = lifecycle.apply(face(runtime.epoch, EVALUATION_MS + FRAME_MS, evaluation)).values

        // Assert
        assertEquals(PersonalProfileRefusal.NO_USABLE_CHANNEL, refusal(refused))
        assertEquals(before, lifecycle.snapshot())
        assertEquals(bits(expected), bits(after))
    }

    private fun ramp(step: Int): Map<BlendShape, Float> {
        val value = step / STEPS.toFloat()
        return mapOf(left to value, right to value, jaw to value)
    }

    private fun referenceFit(runtime: PersonalFaceCalibrationContext): PersonalFaceCalibration? {
        val epoch = runtime.epoch
        val neutralValues = mapOf(left to 0.1f, right to 0.2f, jaw to 0.05f)
        val activeValues = mapOf(left to 0.6f, right to 0.8f, jaw to 0.55f)
        val neutral = (0 until PersonalProfileFixtures.TAKE_FRAMES).map {
            PersonalProfileFixtures.input(epoch, it * FRAME_MS, neutralValues)
        }
        val activation = channels.withIndex().associate { (index, shape) ->
            val start = (index + 1) * PersonalProfileFixtures.TAKE_GAP_MS
            shape to (0 until PersonalProfileFixtures.TAKE_FRAMES).map {
                val values = neutralValues + (shape to activeValues.getValue(shape))
                PersonalProfileFixtures.input(epoch, start + it * FRAME_MS, values)
            }
        }
        val source = PersonalFaceCalibrationSource.ESTIMATOR
        return PersonalFaceCalibration.fit(runtime, source, neutral, activation, Long.MAX_VALUE)
    }

    private fun PersonalProfileLifecycle.committedRecord(): PersonalProfileRecord {
        val decoded = PersonalProfileCodec.decode(assertNotNull(exportProfile()))
        return assertIs<PersonalProfileDecodeResult.Decoded>(decoded).record
    }

    private companion object {
        const val TOLERANCE = 0.0001f
        const val HELD_FRAMES = 1_800
        const val STEPS = 50
        const val SMALL_BOUND = 4
        const val LARGER_WIDTH = 1280
        const val LARGER_HEIGHT = 960
        const val SECOND_ENROLLMENT_MS = 50_000L
    }
}
