@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalInputRejection
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.CONTEXT_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.DUPLICATE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INTERPOLATED_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INVALID_GEOMETRY
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INVALID_TIMESTAMP
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MALFORMED_NO_FACE
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MISSING_CONTEXT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MISSING_PROVENANCE
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MULTIPLE_FACES
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.NON_FINITE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.NON_RAW_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.OUT_OF_ORDER_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.OUT_OF_RANGE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.PRIMARY_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.PROFILE_CONTEXT_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.SOURCE_SESSION_CHANGED
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.STALE_CONTEXT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.UNKNOWN_GEOMETRY
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalPersonalBinding
import io.github.kmpfacelink.experimental.ExperimentalProcessingClock
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.experimental.ExperimentalTemporalConfig
import io.github.kmpfacelink.experimental.ExperimentalTimingStatus
import io.github.kmpfacelink.experimental.toExperimentalTrackingData
import io.github.kmpfacelink.model.ALL_BLEND_SHAPES
import io.github.kmpfacelink.model.AppliedTransform
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.CalibrationPhase
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationProducer
import io.github.kmpfacelink.model.CandidateObservationProducerFactory
import io.github.kmpfacelink.model.CandidateProducerDescriptor
import io.github.kmpfacelink.model.CandidateProducerOutput
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.CandidateSemanticIntent
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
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
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.model.TransformKind
import io.github.kmpfacelink.model.TransformSpec
import io.github.kmpfacelink.util.GazeEstimator
import io.github.kmpfacelink.util.createFaceSmoother
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExperimentalFaceProcessorTest {
    @Test
    fun structuralRawAndNumericRejectionsUseFixedPrecedenceWithoutChangingState() {
        val factory = CountingFaceProducerFactory()
        val processor = selectedProcessor(factory)
        val control = selectedProcessor(CountingFaceProducerFactory())
        for (run in listOf(processor, control)) run.process(experimentalTestFrame(100))

        val interpolatedAndSmoothed = experimentalTestFrame(
            101,
            transforms = listOf(AppliedTransform(TransformKind.SMOOTHER, "one-euro")),
        ).withProvenance { it.copy(materialization = InferenceMaterialization.INTERPOLATED) }
        val wrongSize = experimentalTestFrame(102).copy(sourceImageWidth = 0)
        val missingContextAndProvenance = experimentalTestFrame(103).let {
            it.copy(contextEpoch = null, faces = listOf(it.faces.single().copy(provenance = null)))
        }
        val countMismatch = experimentalTestFrame(104).copy(faces = emptyList(), contextEpoch = null)
        val noFaceWithPoints = FaceTrackingData.notTracking(105).copy(landmarks = listOf(FaceLandmark(0f, 0f)))
        val outOfRange = experimentalTestFrame(106, values = mapOf(LEFT_BLINK to 1.1f))
        val nonFinite = experimentalTestFrame(
            107,
            values = mapOf(LEFT_BLINK to 1.1f),
            head = HeadTransform(transformMatrix = floatArrayOf(Float.NaN)),
        )
        val unknownSize = experimentalTestFrame(
            108,
            epoch = experimentalTestEpoch().copy(inputWidth = DimensionValue.Unknown),
        )
        val badKeys = experimentalTestFrame(109).withProvenance { it.copy(emittedBlendShapes = emptySet()) }
        val cases = listOf(
            noFaceWithPoints.copy(timestampMs = -1) to INVALID_TIMESTAMP,
            noFaceWithPoints to MALFORMED_NO_FACE,
            countMismatch to MULTIPLE_FACES,
            missingContextAndProvenance to MISSING_CONTEXT,
            missingContextAndProvenance.copy(contextEpoch = experimentalTestEpoch()) to MISSING_PROVENANCE,
            nonFinite to NON_FINITE_INPUT,
            outOfRange to OUT_OF_RANGE_INPUT,
            interpolatedAndSmoothed to INTERPOLATED_INPUT,
            wrongSize to INVALID_GEOMETRY,
            unknownSize to UNKNOWN_GEOMETRY,
            badKeys to CONTEXT_MISMATCH,
        )
        for ((input, reason) in cases) assertRejected(reason, processor.process(input))
        assertEquals(1, factory.calls)
        assertEquals(1, factory.instances)
        val next = experimentalTestFrame(133, values = mapOf(LEFT_BLINK to 1f))
        val actual = processor.process(next)
        assertEquals(control.process(next).processedBlendShapes, actual.processedBlendShapes)
        assertFalse(actual.processing.dynamicsReset)
    }

    @Test
    fun coefficientOnlyArKitRetainsMeasuredZeroAndMissingLandmarks() {
        val factory = CountingFaceProducerFactory()
        val processor = ExperimentalFaceProcessor(
            ExperimentalFaceProcessingConfig(
                "coefficients",
                ExperimentalProcessingMode.SELECTED,
                producerFactories = listOf(factory),
            ),
        )
        val rgb = experimentalTestEpoch()
        val epoch = rgb.copy(
            estimator = rgb.estimator.copy(family = FaceTrackingBackend.ARKIT),
            inputWidth = DimensionValue.NotApplicable,
            inputHeight = DimensionValue.NotApplicable,
        )
        val input = experimentalTestFrame(100, epoch = epoch).copy(sourceImageWidth = 0, sourceImageHeight = 0)
        assertRejected(INVALID_GEOMETRY, processor.process(input.copy(sourceImageWidth = 1)))
        val withLandmarks = input.copy(
            landmarks = emptyList(),
            faces = listOf(input.faces.single().copy(landmarks = emptyList())),
        )
        assertRejected(INVALID_GEOMETRY, processor.process(withLandmarks))
        val wrongBackend = input.copy(contextEpoch = epoch.copy(estimator = rgb.estimator))
        assertRejected(INVALID_GEOMETRY, processor.process(wrongBackend))
        val packet = processor.process(input)
        assertEquals(ExperimentalPacketStatus.ACCEPTED, packet.status)
        val candidate = assertNotNull(packet.candidateReceipt)
        val planes = listOf(
            packet.raw.blendShapes,
            candidate.estimator,
            candidate.selected,
            packet.processedBlendShapes,
            packet.publishedBlendShapes,
        )
        for (plane in planes) {
            assertEquals(mapOf(LEFT_BLINK to 0f), plane)
        }
        assertNull(packet.raw.landmarks)
        val observed = assertNotNull(factory.lastInput)
        assertEquals(DimensionValue.NotApplicable, observed.imageGeometry)
        assertTrue(observed.landmarks.isEmpty())
        assertSame(candidate.identity, candidate.alternatives.single().identity)
    }

    @Test
    fun duplicateAndOutOfOrderFramesDoNotAffectCandidatesOrSmoothing() {
        val factory = CountingFaceProducerFactory()
        val processor = selectedProcessor(factory)
        val control = selectedProcessor(CountingFaceProducerFactory())
        val initial = experimentalTestFrame(100)
        processor.process(initial)
        control.process(initial)
        val duplicate = processor.process(experimentalTestFrame(100, values = mapOf(LEFT_BLINK to 1f)))
        val earlier = processor.process(experimentalTestFrame(99, values = mapOf(LEFT_BLINK to 1f)))
        assertRejected(DUPLICATE_INPUT, duplicate)
        assertRejected(OUT_OF_ORDER_INPUT, earlier)
        assertEquals(2uL, duplicate.observationSequence)
        assertEquals(3uL, earlier.observationSequence)
        val next = experimentalTestFrame(133, values = mapOf(LEFT_BLINK to 0.8f))
        val expected = control.process(next)
        val actual = processor.process(next)
        assertEquals(4uL, actual.observationSequence)
        assertEquals(expected.processedBlendShapes, actual.processedBlendShapes)
        assertEquals(
            assertNotNull(expected.candidateReceipt).alternatives.single().value,
            assertNotNull(actual.candidateReceipt).alternatives.single().value,
        )
        assertEquals(2, factory.calls)
    }

    @Test
    fun contextVersionsResetOnlyOnAnAcceptedNewVersion() {
        val factory = CountingFaceProducerFactory()
        val processor = selectedProcessor(factory)
        val original = experimentalTestEpoch()
        val newer = original.copy(epochId = 2u)
        val nextRevision = experimentalTestFrame(120, epoch = original, revision = 7u)
        assertTrue(processor.process(experimentalTestFrame(100, revision = 6u)).processing.dynamicsReset)
        assertTrue(processor.process(nextRevision).processing.dynamicsReset)
        assertRejected(STALE_CONTEXT, processor.process(experimentalTestFrame(140, revision = 6u)))
        assertRejected(DUPLICATE_INPUT, processor.process(experimentalTestFrame(120, epoch = newer)))
        val afterEpoch = processor.process(experimentalTestFrame(133, epoch = newer, revision = 0u))
        assertTrue(afterEpoch.processing.dynamicsReset)
        assertEquals(0uL, afterEpoch.processing.sourceProcessingRevision)
        assertEquals(2uL, afterEpoch.candidateReceipt?.identity?.contextEpochId)
        assertEquals(0uL, afterEpoch.candidateReceipt?.identity?.processingStateRevision)
        assertRejected(STALE_CONTEXT, processor.process(experimentalTestFrame(150, epoch = original, revision = 99u)))
        val collision = newer.copy(platform = newer.platform.copy(deviceModel = Known("different")))
        assertRejected(CONTEXT_MISMATCH, processor.process(experimentalTestFrame(155, epoch = collision)))
        assertFalse(processor.process(experimentalTestFrame(166, epoch = newer)).processing.dynamicsReset)
        assertEquals(3, factory.instances)
        assertEquals(4, factory.calls)
    }

    @Test
    fun personalBindingRejectsUnfittedContextAndLatchesAValidSourceMismatch() {
        val context = profileContext()
        val profile = fitProfile(context)
        assertFailsWith<IllegalArgumentException> {
            ExperimentalPersonalBinding("profile", context.copy(preprocessingId = "different"), profile)
        }
        val binding = ExperimentalPersonalBinding("profile", context, profile)
        val producer = profile.producersFor(context).single()
        val config = ExperimentalFaceProcessingConfig(
            "bound",
            ExperimentalProcessingMode.SELECTED,
            CandidateSelectionPolicy(mapOf(LEFT_BLINK to CandidateSelectionRoute(producer.descriptor.producerId))),
            personalBinding = binding,
        )
        val processor = ExperimentalFaceProcessor(config)
        val stale = experimentalTestFrame(99, epoch = context.epoch.copy(epochId = 1u), revision = 99u)
        assertRejected(STALE_CONTEXT, processor.process(stale))
        val fitting = experimentalTestFrame(
            100,
            epoch = context.epoch,
            revision = 3u,
            values = mapOf(LEFT_BLINK to 0.6f),
        )
        val staleRevision = experimentalTestFrame(100, epoch = context.epoch, revision = 2u)
        assertRejected(STALE_CONTEXT, processor.process(staleRevision))
        val calibrated = processor.process(fitting)
        assertEquals("profile", calibrated.processing.profileTag)
        assertEquals(0.5f, assertNotNull(calibrated.publishedBlendShapes?.get(LEFT_BLINK)), 0.0001f)
        val changed = context.epoch.copy(platform = context.epoch.platform.copy(deviceModel = Known("different")))
        val sameVersion = experimentalTestFrame(101, epoch = changed, revision = 3u)
        assertRejected(CONTEXT_MISMATCH, processor.process(sameVersion))
        assertRejected(PROFILE_CONTEXT_MISMATCH, ExperimentalFaceProcessor(config).process(sameVersion))
        val newer = experimentalTestFrame(101, epoch = context.epoch.copy(epochId = 3u))
        assertRejected(OUT_OF_ORDER_INPUT, processor.process(newer.copy(timestampMs = 98)))
        assertEquals(ExperimentalPacketStatus.ACCEPTED, processor.process(fitting.copy(timestampMs = 101)).status)
        assertRejected(PROFILE_CONTEXT_MISMATCH, processor.process(newer.copy(timestampMs = 102)))
        processor.resetDynamics()
        assertRejected(PROFILE_CONTEXT_MISMATCH, processor.process(fitting.copy(timestampMs = 103)))
        assertRejected(PROFILE_CONTEXT_MISMATCH, processor.process(FaceTrackingData.notTracking(-1)))
    }

    @Test
    fun foreignSourceLatchesUntilNewProcessorEvenAfterReset() {
        val processor = baselineProcessor()
        processor.process(experimentalTestFrame(100))
        val foreign = experimentalTestEpoch().copy(sessionInstanceId = SessionInstanceId("foreign"))
        assertRejected(SOURCE_SESSION_CHANGED, processor.process(experimentalTestFrame(101, epoch = foreign)))
        processor.resetDynamics()
        assertRejected(SOURCE_SESSION_CHANGED, processor.process(experimentalTestFrame(102)))
        assertRejected(SOURCE_SESSION_CHANGED, processor.process(FaceTrackingData.notTracking(103)))
        val fresh = baselineProcessor().process(experimentalTestFrame(101, epoch = foreign))
        assertEquals(ExperimentalPacketStatus.ACCEPTED, fresh.status)
    }

    @Test
    fun noFaceAdvancesClockAndClearsDynamicsWithoutBindingEnvelope() {
        val factory = CountingFaceProducerFactory()
        val processor = selectedProcessor(factory)
        val envelope = experimentalTestEpoch().copy(epochId = 99u, sessionInstanceId = SessionInstanceId("foreign"))
        val firstNoFace = processor.process(FaceTrackingData.notTracking(90).copy(contextEpoch = envelope))
        assertNoFace(firstNoFace)
        assertRejected(DUPLICATE_INPUT, processor.process(experimentalTestFrame(90)))
        assertEquals(0, factory.calls)
        val first = processor.process(experimentalTestFrame(100))
        assertTrue(first.processing.dynamicsReset)
        assertNoFace(processor.process(FaceTrackingData.notTracking(110).copy(contextEpoch = envelope)))
        assertRejected(OUT_OF_ORDER_INPUT, processor.process(FaceTrackingData.notTracking()))
        assertRejected(OUT_OF_ORDER_INPUT, processor.process(experimentalTestFrame(109)))
        val reacquired = experimentalTestFrame(120, values = mapOf(LEFT_BLINK to 0.75f))
        val packet = processor.process(reacquired)
        val fresh = selectedProcessor(CountingFaceProducerFactory()).process(reacquired)
        assertTrue(packet.processing.dynamicsReset)
        assertEquals(fresh.processedBlendShapes, packet.processedBlendShapes)
        assertEquals(2, factory.instances)
        assertEquals(2, factory.calls)
    }

    @Test
    fun retainedPacketsOwnEveryMutableInputAndLegacyScratchMap() {
        val values = mutableMapOf(LEFT_BLINK to 0f, BlendShape.JAW_OPEN to 0.25f)
        val valuesByFace = values.toMutableMap()
        val landmarks = mutableListOf(FaceLandmark(0f, 0f), FaceLandmark(1f, 1f))
        val faceLandmarks = landmarks.toMutableList()
        val transforms = mutableListOf(AppliedTransform(TransformKind.ACTIVE_SHAPE_FILTER, "all"))
        val configured = mutableListOf(TransformSpec(TransformKind.ACTIVE_SHAPE_FILTER, "all", "all"))
        val active = ALL_BLEND_SHAPES.toMutableSet()
        val emitted = values.keys.toMutableSet()
        val head = HeadTransform(transformMatrix = FloatArray(16) { it.toFloat() })
        val faceHead = head.copy(transformMatrix = head.transformMatrix?.copyOf())
        val epoch = experimentalTestEpoch().copy(configuredTransforms = configured, activeBlendShapes = active)
        val input = experimentalTestFrame(
            100,
            values,
            epoch,
            head = head,
            landmarks = landmarks,
            transforms = transforms,
        ).withProvenance { it.copy(emittedBlendShapes = emitted) }
        val face = input.faces.single().copy(
            blendShapes = valuesByFace,
            headTransform = faceHead,
            landmarks = faceLandmarks,
        )
        val faces = mutableListOf(face)
        val processor = selectedProcessor(CountingFaceProducerFactory())
        val retained = processor.process(input.copy(faces = faces))
        val processed = retained.processedBlendShapes?.toMap()
        assertEquals(ExperimentalPacketStatus.ACCEPTED, retained.status)

        val unequalHead = faceHead.copy(transformMatrix = FloatArray(16))
        val mismatch = input.copy(faces = listOf(face.copy(headTransform = unequalHead)))
        assertRejected(PRIMARY_MISMATCH, processor.process(mismatch))
        values.clear()
        valuesByFace.clear()
        landmarks.clear()
        faceLandmarks.clear()
        faces.clear()
        head.transformMatrix?.fill(-1f)
        faceHead.transformMatrix?.fill(-1f)
        transforms.clear()
        configured.clear()
        active.clear()
        emitted.clear()
        val nextEpoch = epoch.copy(
            configuredTransforms = listOf(TransformSpec(TransformKind.ACTIVE_SHAPE_FILTER, "all", "all")),
            activeBlendShapes = ALL_BLEND_SHAPES,
        )
        val next = processor.process(experimentalTestFrame(133, values = mapOf(LEFT_BLINK to 1f), epoch = nextEpoch))
        assertEquals(ExperimentalPacketStatus.ACCEPTED, next.status)
        assertFalse(next.processing.dynamicsReset)

        val expected = mapOf(LEFT_BLINK to 0f, BlendShape.JAW_OPEN to 0.25f)
        assertEquals(expected, retained.raw.blendShapes)
        assertEquals(expected, retained.raw.faces.single().blendShapes)
        assertEquals(expected, retained.candidateReceipt?.estimator)
        assertEquals(processed, retained.processedBlendShapes)
        assertEquals(processed, retained.publishedBlendShapes)
        assertEquals(2, retained.raw.landmarks?.size)
        assertEquals(retained.raw.landmarks, retained.raw.faces.single().landmarks)
        assertContentEquals(FloatArray(16) { it.toFloat() }, retained.raw.headTransform.transformMatrix)
        assertContentEquals(FloatArray(16) { it.toFloat() }, retained.raw.faces.single().headTransform.transformMatrix)
        assertEquals(ALL_BLEND_SHAPES, retained.raw.contextEpoch?.activeBlendShapes)
        assertEquals("all", retained.raw.contextEpoch?.configuredTransforms?.single()?.implementationId)
        val provenance = retained.raw.faces.single().provenance
        assertEquals(expected.keys, provenance?.emittedBlendShapes)
        assertEquals(TransformKind.ACTIVE_SHAPE_FILTER, provenance?.appliedTransforms?.single()?.kind)
    }

    @Test
    fun rejectsTransformsAlreadyAppliedByTheNativeTracker() {
        val factory = CountingFaceProducerFactory()
        val processor = selectedProcessor(factory)
        val input = experimentalTestFrame(100)
        val kinds = listOf(
            TransformKind.ENHANCER,
            TransformKind.CALIBRATOR,
            TransformKind.SMOOTHER,
            TransformKind.INTERPOLATOR,
        )
        for (kind in kinds) {
            val transformed = input.withProvenance {
                it.copy(appliedTransforms = listOf(AppliedTransform(kind, "already-applied")))
            }
            assertRejected(NON_RAW_INPUT, processor.process(transformed))
        }
        val warmup = input.withProvenance { it.copy(calibrationPhase = CalibrationPhase.WARMUP) }
        assertRejected(NON_RAW_INPUT, processor.process(warmup))
        val filteredEpoch = experimentalTestEpoch().copy(activeBlendShapes = setOf(LEFT_BLINK))
        val filtered = experimentalTestFrame(
            100,
            epoch = filteredEpoch,
            transforms = listOf(AppliedTransform(TransformKind.ACTIVE_SHAPE_FILTER, "subset")),
        )
        assertRejected(NON_RAW_INPUT, processor.process(filtered))
        assertEquals(0, factory.calls)
        assertEquals(ExperimentalPacketStatus.ACCEPTED, processor.process(input).status)
        assertEquals(1, factory.calls)
    }

    @Test
    fun shadowAndSelectedRunOneIdenticalTrialAndPublishDifferentPlanes() {
        val shadowFactory = CountingFaceProducerFactory()
        val selectedFactory = CountingFaceProducerFactory()
        val shadow = selectedProcessor(shadowFactory, mode = ExperimentalProcessingMode.SHADOW)
        val selected = selectedProcessor(selectedFactory)
        for ((index, time) in listOf(100L, 133L, 166L).withIndex()) {
            val frame = experimentalTestFrame(time, values = mapOf(LEFT_BLINK to 0.8f))
            val shadowPacket = shadow.process(frame)
            val selectedPacket = selected.process(frame)
            val shadowCandidate = assertNotNull(shadowPacket.candidateReceipt)
            val selectedCandidate = assertNotNull(selectedPacket.candidateReceipt)
            assertEquals(time, selectedCandidate.identity.timestampMs)
            assertEquals(shadowCandidate.estimator, selectedCandidate.estimator)
            assertEquals(shadowCandidate.selected, selectedCandidate.selected)
            assertEquals(shadowCandidate.alternatives.single().value, selectedCandidate.alternatives.single().value)
            assertEquals(shadowPacket.processedBlendShapes, selectedPacket.processedBlendShapes)
            assertEquals(frame.blendShapes, shadowPacket.publishedBlendShapes)
            assertEquals(selectedPacket.processedBlendShapes, selectedPacket.publishedBlendShapes)
            assertNotEquals(shadowPacket.publishedBlendShapes, selectedPacket.publishedBlendShapes)
            assertEquals(index + 1, shadowFactory.calls)
            assertEquals(index + 1, selectedFactory.calls)
        }
    }

    @Test
    fun projectionRecomputesGazeFromPublishedEyeLookAndClearsNativeMetadata() {
        val eyeLook = ALL_BLEND_SHAPES.filter { it.arKitName.startsWith("eyeLook") }.associateWith { 0f }
        val processor = selectedProcessor()
        processor.process(experimentalTestFrame(100, eyeLook))
        val moving = eyeLook + (BlendShape.EYE_LOOK_IN_LEFT to 1f)
        val nativeGaze = assertNotNull(GazeEstimator.estimate(moving))
        val accepted = processor.process(experimentalTestFrame(133, moving, gaze = nativeGaze))
        val projection = assertNotNull(accepted.toExperimentalTrackingData())
        val published = assertNotNull(accepted.publishedBlendShapes)
        val expected = assertNotNull(GazeEstimator.estimate(published))
        assertTrue(expected.leftEyeYaw in 0f..nativeGaze.leftEyeYaw)
        assertNotEquals(nativeGaze, expected)
        assertEquals(nativeGaze, accepted.raw.gazeData)
        assertEquals(expected, projection.gazeData)
        assertEquals(expected, projection.faces.single().gazeData)
        assertEquals(published, projection.blendShapes)
        assertEquals(published, projection.faces.single().blendShapes)
        assertNull(projection.contextEpoch)
        assertNull(projection.faces.single().provenance)

        val sparse = moving - BlendShape.EYE_LOOK_UP_RIGHT
        val missingEyeLook = processor.process(experimentalTestFrame(166, sparse, gaze = nativeGaze))
        val next = assertNotNull(missingEyeLook.toExperimentalTrackingData())
        assertNull(next.gazeData)
        assertNull(next.faces.single().gazeData)
        assertFalse(BlendShape.EYE_LOOK_UP_RIGHT in next.blendShapes)
    }

    @Test
    fun processingClockReportsMeasuredRegressedAndUnmeasuredWithoutChangingTheTrial() {
        val measuredClock = listOf(10L, 10L, 30L, 44L).iterator()
        val regressedClock = listOf(20L, 15L, 30L, 25L).iterator()
        val measured = selectedProcessor(clock = ExperimentalProcessingClock { measuredClock.next() })
        val regressed = selectedProcessor(clock = ExperimentalProcessingClock { regressedClock.next() })
        val unmeasured = selectedProcessor()
        for ((index, frame) in listOf(
            experimentalTestFrame(100),
            experimentalTestFrame(133, values = mapOf(LEFT_BLINK to 1f)),
        ).withIndex()) {
            val ordinary = unmeasured.process(frame)
            val timed = measured.process(frame)
            val backwards = regressed.process(frame)
            assertEquals(ExperimentalTimingStatus.MEASURED, timed.processing.timingStatus)
            assertEquals(listOf(0L, 14L)[index], timed.processing.processingDurationNs)
            assertEquals(ExperimentalTimingStatus.CLOCK_REGRESSED, backwards.processing.timingStatus)
            assertNull(backwards.processing.processingDurationNs)
            assertEquals(ExperimentalTimingStatus.NOT_MEASURED, ordinary.processing.timingStatus)
            assertNull(ordinary.processing.processingDurationNs)
            assertEquals(ordinary.processedBlendShapes, timed.processedBlendShapes)
            assertEquals(ordinary.processedBlendShapes, backwards.processedBlendShapes)
        }
    }

    @Test
    fun categoryAwareUsesLegacyFilteringAndExplicitResetRetainsSourceOrdering() {
        val categories = SmoothingConfig.CategoryAware()
        val processor = ExperimentalFaceProcessor(
            ExperimentalFaceProcessingConfig(
                "legacy-categories",
                ExperimentalProcessingMode.SELECTED,
                temporal = ExperimentalTemporalConfig(
                    ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE,
                    categories = categories,
                ),
            ),
        )
        val reference = assertNotNull(categories.createFaceSmoother())
        for ((time, strength) in listOf(100L to 0f, 133L to 1f, 166L to 0.8f)) {
            val values = mapOf(LEFT_BLINK to strength, BlendShape.JAW_OPEN to strength)
            val packet = processor.process(experimentalTestFrame(time, values))
            assertEquals("kotlin-category-aware-legacy/f6c4d084", packet.processing.temporalAlgorithmId)
            assertEquals(reference.smooth(values, time), packet.processedBlendShapes)
        }
        processor.resetDynamics()
        assertRejected(DUPLICATE_INPUT, processor.process(experimentalTestFrame(166)))
        val next = processor.process(experimentalTestFrame(200, values = mapOf(LEFT_BLINK to 1f)))
        assertTrue(next.processing.dynamicsReset)
        assertEquals(mapOf(LEFT_BLINK to 1f), next.publishedBlendShapes)
    }

    @Test
    fun timestampCategoryRunsIndependentOracleAndRejectedFramesDoNotTouchState() {
        val fixed = SmoothingConfig.OneEuro(minCutoff = 1f, beta = 0f, dCutoff = 1f)
        val processor = timestampProcessor(fixed)
        val expected = listOf(100L to 0f, 200L to 0.385869545095038f, 400L to 0.727855903193318f)
        val inputs = listOf(0f, 1f, 1f)
        for ((index, entry) in expected.withIndex()) {
            val (time, value) = entry
            if (index == 2) {
                // A duplicate and a regressed frame must not change filter state.
                val duplicate = experimentalTestFrame(200, mapOf(LEFT_BLINK to 0f))
                val regressed = experimentalTestFrame(150, mapOf(LEFT_BLINK to 0f))
                assertRejected(DUPLICATE_INPUT, processor.process(duplicate))
                assertRejected(OUT_OF_ORDER_INPUT, processor.process(regressed))
            }
            val packet = processor.process(experimentalTestFrame(time, mapOf(LEFT_BLINK to inputs[index])))
            assertEquals("kotlin-timestamp-category-one-euro/v1", packet.processing.temporalAlgorithmId)
            assertEquals(value, assertNotNull(packet.processedBlendShapes).getValue(LEFT_BLINK), 1e-6f)
        }
    }

    @Test
    fun timestampCategoryShadowAndSelectedShareOneTemporalTrial() {
        val fixed = SmoothingConfig.OneEuro(minCutoff = 1f, beta = 0f, dCutoff = 1f)
        val shadow = timestampProcessor(fixed, ExperimentalProcessingMode.SHADOW)
        val selected = timestampProcessor(fixed, ExperimentalProcessingMode.SELECTED)
        for ((time, value) in listOf(100L to 0f, 133L to 1f, 166L to 0.8f)) {
            val frame = experimentalTestFrame(time, mapOf(LEFT_BLINK to value))
            val shadowPacket = shadow.process(frame)
            val selectedPacket = selected.process(frame)
            assertEquals(shadowPacket.processedBlendShapes, selectedPacket.processedBlendShapes)
            assertEquals(frame.blendShapes, shadowPacket.publishedBlendShapes)
            assertEquals(selectedPacket.processedBlendShapes, selectedPacket.publishedBlendShapes)
        }
    }

    @Test
    fun timestampCategoryReseedsAfterGapAndAfterNoFace() {
        val processor = timestampProcessor(SmoothingConfig.OneEuro(minCutoff = 1f, beta = 0f, dCutoff = 1f))
        processor.process(experimentalTestFrame(100, mapOf(LEFT_BLINK to 0f)))
        // 251 ms gap with resetGapMs = 250 re-seeds from the raw value.
        assertEquals(1f, processor.processedLeftBlink(351, 1f))
        processor.process(experimentalTestFrame(400, mapOf(LEFT_BLINK to 0f)))
        processor.process(FaceTrackingData.notTracking(430))
        assertEquals(0.9f, processor.processedLeftBlink(460, 0.9f))
    }

    @Test
    fun baselinePreservesSparseRawValuesAndStillReturnsAnObservationReceipt() {
        val input = experimentalTestFrame(100)
        val packet = baselineProcessor().process(input)
        val candidate = assertNotNull(packet.candidateReceipt)
        assertEquals(ExperimentalPacketStatus.ACCEPTED, packet.status)
        assertEquals(input.blendShapes, candidate.estimator)
        assertEquals(input.blendShapes, candidate.selected)
        assertEquals(input.blendShapes, packet.processedBlendShapes)
        assertEquals(input.blendShapes, packet.publishedBlendShapes)
        assertEquals("none/v1", packet.processing.temporalAlgorithmId)
        assertTrue(candidate.alternatives.isEmpty())
    }

    @Test
    fun configRejectsInvalidRoutesAndCopiesRouteAndFactoryMembership() {
        val producer = CountingFaceProducerFactory()
        val route = CandidateSelectionRoute(producer.descriptor.producerId)
        val policy = CandidateSelectionPolicy(mapOf(LEFT_BLINK to route))
        val factories = mutableListOf<CandidateObservationProducerFactory>(producer)
        val config = ExperimentalFaceProcessingConfig(
            "snapshotted",
            ExperimentalProcessingMode.SELECTED,
            policy,
            producerFactories = factories,
        )
        factories.clear()
        (policy.routes as MutableMap<BlendShape, CandidateSelectionRoute>).clear()
        val packet = ExperimentalFaceProcessor(config).process(experimentalTestFrame(100))
        assertEquals(mapOf(LEFT_BLINK to 0.2f), packet.publishedBlendShapes)

        assertFailsWith<IllegalArgumentException> {
            ExperimentalFaceProcessingConfig(
                "baseline",
                ExperimentalProcessingMode.BASELINE,
                producerFactories = listOf(producer),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ExperimentalFaceProcessingConfig(
                "unknown",
                ExperimentalProcessingMode.SHADOW,
                CandidateSelectionPolicy(mapOf(LEFT_BLINK to route)),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ExperimentalFaceProcessingConfig(
                "target",
                ExperimentalProcessingMode.SHADOW,
                CandidateSelectionPolicy(mapOf(BlendShape.JAW_OPEN to route)),
                producerFactories = listOf(producer),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ExperimentalFaceProcessingConfig(
                "duplicates",
                ExperimentalProcessingMode.SELECTED,
                producerFactories = listOf(producer, producer),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ExperimentalTemporalConfig(
                ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO,
                oneEuro = SmoothingConfig.OneEuro(beta = Float.POSITIVE_INFINITY),
            )
        }
    }

    @Test
    fun producerFailureSurfacesAndAllowsRetryAtTheUncommittedTimestamp() {
        val failure = IllegalStateException("candidate failed")
        val factory = CountingFaceProducerFactory(failAt = 133, failure = failure)
        val processor = selectedProcessor(factory)
        processor.process(experimentalTestFrame(100))
        assertSame(failure, assertFailsWith<IllegalStateException> { processor.process(experimentalTestFrame(133)) })
        assertRejected(DUPLICATE_INPUT, processor.process(experimentalTestFrame(100)))
        val retried = processor.process(experimentalTestFrame(133))
        assertEquals(ExperimentalPacketStatus.ACCEPTED, retried.status)
        assertEquals(4uL, retried.observationSequence)
        assertTrue(retried.processing.dynamicsReset)
        assertEquals(2, factory.instances)
        assertEquals(3, factory.calls)
    }
}

private fun assertRejected(expected: ExperimentalInputRejection, packet: ExperimentalFacePacket) {
    assertEquals(ExperimentalPacketStatus.REJECTED_INPUT, packet.status)
    assertEquals(expected, packet.rejection)
    assertNull(packet.candidateReceipt)
    assertNull(packet.processedBlendShapes)
    assertNull(packet.publishedBlendShapes)
    assertFalse(packet.processing.dynamicsReset)
    assertNull(packet.toExperimentalTrackingData())
}

private fun assertNoFace(packet: ExperimentalFacePacket) {
    assertEquals(ExperimentalPacketStatus.NO_FACE, packet.status)
    assertNull(packet.rejection)
    assertNull(packet.candidateReceipt)
    assertEquals(emptyMap(), packet.processedBlendShapes)
    assertEquals(emptyMap(), packet.publishedBlendShapes)
    assertTrue(packet.processing.dynamicsReset)
    assertNull(packet.processing.sourceProcessingRevision)
    assertEquals(FaceTrackingData.notTracking(packet.raw.timestampMs), packet.toExperimentalTrackingData())
}

private fun baselineProcessor() = ExperimentalFaceProcessor(
    ExperimentalFaceProcessingConfig("baseline", ExperimentalProcessingMode.BASELINE),
)

private fun profileContext() = PersonalFaceCalibrationContext(
    enrollment = ParticipantEnrollmentBinding("synthetic"),
    epoch = experimentalTestEpoch().copy(epochId = 2u),
    processingRevision = 3u,
    preprocessingId = "known-image",
)

private fun fitProfile(context: PersonalFaceCalibrationContext): PersonalFaceCalibration {
    fun take(start: Long, strength: Float) = List(5) { index ->
        CandidateObservationInput(
            CandidateInputIdentity(context.epoch.epochId, context.processingRevision, 0, start + index),
            mapOf(LEFT_BLINK to strength),
            emptyList(),
            640,
            480,
        )
    }
    return assertNotNull(
        PersonalFaceCalibration.fit(
            context,
            PersonalFaceCalibrationSource.ESTIMATOR,
            take(0, 0.4f),
            mapOf(LEFT_BLINK to take(10, 0.8f)),
            1000,
        )
    )
}

private fun FaceTrackingData.withProvenance(
    update: (FaceObservationProvenance) -> FaceObservationProvenance,
): FaceTrackingData {
    val face = faces.single()
    return copy(faces = listOf(face.copy(provenance = update(assertNotNull(face.provenance)))))
}

internal val LEFT_BLINK = BlendShape.EYE_BLINK_LEFT

internal fun selectedProcessor(
    factory: CountingFaceProducerFactory? = null,
    mode: ExperimentalProcessingMode = ExperimentalProcessingMode.SELECTED,
    clock: ExperimentalProcessingClock? = null,
): ExperimentalFaceProcessor = ExperimentalFaceProcessor(
    ExperimentalFaceProcessingConfig(
        "selected",
        mode,
        selectionPolicy = CandidateSelectionPolicy(
            factory?.let { mapOf(LEFT_BLINK to CandidateSelectionRoute(it.descriptor.producerId)) }.orEmpty(),
        ),
        temporal = ExperimentalTemporalConfig(ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO),
        producerFactories = listOfNotNull(factory),
    ),
    clock,
)

internal class CountingFaceProducerFactory(
    private val failAt: Long? = null,
    private val failure: IllegalStateException? = null,
) : CandidateObservationProducerFactory {
    var instances = 0
        private set
    var calls = 0
        private set
    var lastInput: CandidateObservationInput? = null
        private set

    override val descriptor = CandidateProducerDescriptor(
        producerId = "counting",
        implementationRevision = "test/v1",
        semanticId = "canonical:eyeBlinkLeft",
        semanticIntent = CandidateSemanticIntent.CANONICAL_ALTERNATIVE_CANDIDATE,
        proposedTarget = LEFT_BLINK,
    )

    override fun create(): CandidateObservationProducer {
        instances++
        var state = 0
        return CandidateObservationProducer { input ->
            lastInput = input
            calls++
            state++
            if (instances == 1 && input.identity.timestampMs == failAt) throw checkNotNull(failure)
            CandidateProducerOutput.ready(0.2f * state)
        }
    }
}

private fun experimentalTestEpoch() = TrackingContextEpoch(
    epochId = 1u,
    sessionInstanceId = SessionInstanceId("synthetic-session"),
    estimator = EstimatorArtifact(FaceTrackingBackend.MEDIAPIPE, Known("test"), DimensionValue.Unknown),
    platform = PlatformIdentity("synthetic", Known("test"), DimensionValue.Unknown, Known("raw")),
    runningMode = Known(InferenceRunningMode.VIDEO),
    resolvedDelegate = Known("CPU"),
    inputWidth = Known(640),
    inputHeight = Known(480),
    mirroredBeforeInference = Known(false),
    configuredTransforms = emptyList(),
    activeBlendShapes = ALL_BLEND_SHAPES,
)

internal fun experimentalTestFrame(
    timestamp: Long,
    values: BlendShapeData = mapOf(LEFT_BLINK to 0f),
    epoch: TrackingContextEpoch = experimentalTestEpoch(),
    revision: ULong = 0u,
    head: HeadTransform = HeadTransform(),
    landmarks: List<FaceLandmark>? = null,
    gaze: GazeData? = null,
    transforms: List<AppliedTransform> = emptyList(),
): FaceTrackingData {
    val provenance = FaceObservationProvenance(
        contextEpochId = epoch.epochId,
        faceIndex = 0,
        pipelineKind = FacePipelineKind.PRIMARY,
        appliedTransforms = transforms,
        calibrationPhase = CalibrationPhase.DISABLED,
        calibrationStateRevision = 0u,
        processingStateRevision = revision,
        materialization = InferenceMaterialization.FULL_INFERENCE,
        emittedBlendShapes = values.keys,
    )
    return FaceTrackingData(
        blendShapes = values,
        headTransform = head,
        gazeData = gaze,
        landmarks = landmarks,
        sourceImageWidth = 640,
        sourceImageHeight = 480,
        timestampMs = timestamp,
        isTracking = true,
        faces = listOf(TrackedFace(0, values, head, gaze, landmarks, provenance = provenance)),
        contextEpoch = epoch,
    )
}

private fun timestampProcessor(
    fixed: SmoothingConfig.OneEuro,
    mode: ExperimentalProcessingMode = ExperimentalProcessingMode.SELECTED,
) = ExperimentalFaceProcessor(
    ExperimentalFaceProcessingConfig(
        "timestamp-category",
        mode,
        temporal = ExperimentalTemporalConfig(
            ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1,
            categories = SmoothingConfig.CategoryAware(
                mouthConfig = fixed,
                eyeConfig = fixed,
                browConfig = fixed,
                cheekConfig = fixed,
                jawConfig = fixed,
                otherConfig = fixed,
            ),
        ),
    ),
)

private fun ExperimentalFaceProcessor.processedLeftBlink(time: Long, value: Float): Float =
    assertNotNull(process(experimentalTestFrame(time, mapOf(LEFT_BLINK to value))).processedBlendShapes)
        .getValue(LEFT_BLINK)
