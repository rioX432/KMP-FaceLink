package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.ArmSource
import io.github.kmpfacelink.model.BodyJoint
import io.github.kmpfacelink.model.BodyLandmarkPoint
import io.github.kmpfacelink.model.BodyTrackingData
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HandJoint
import io.github.kmpfacelink.model.HandLandmarkPoint
import io.github.kmpfacelink.model.HandTrackingData
import io.github.kmpfacelink.model.Handedness
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.HolisticTrackingData
import io.github.kmpfacelink.model.ThermalState
import io.github.kmpfacelink.model.TrackedBody
import io.github.kmpfacelink.model.TrackedHand
import io.github.kmpfacelink.model.TrackingModality
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fake-tracker sequences for the holistic availability contract (#987). No camera, virtual time only. */
@OptIn(ExperimentalCoroutinesApi::class)
class HolisticAssemblerTest {

    private val all = setOf(TrackingModality.FACE, TrackingModality.HAND, TrackingModality.BODY)
    private val policy = ModalityAvailabilityPolicy(stallTimeoutNanos = 100, firstObservationTimeoutNanos = 500)
    private var now = 0L

    private fun assembler(
        configured: Set<TrackingModality> = all,
        fuseArms: Boolean = false,
        semantics: Map<TrackingModality, TrackingTimestampSemantics> = emptyMap(),
    ) = HolisticAssembler(
        configured = configured,
        armFusion = if (fuseArms) ArmFusionProcessor() else null,
        semantics = semantics,
        nowNanos = { now },
        policy = policy,
        joinPolicy = TemporalJoinPolicy(maxSkewNanos = 50 * MS, maxArrivalAgeNanos = 150 * MS),
    )

    private fun face(ts: Long) = ModalityObservation.Face(
        FaceTrackingData(
            blendShapes = emptyMap(),
            headTransform = HeadTransform(),
            timestampMs = ts,
            isTracking = true,
        ),
    )

    private fun hand(ts: Long) = ModalityObservation.Hand(handData(ts))

    private fun body(ts: Long) = ModalityObservation.Body(bodyData(ts))

    @Test
    fun faceKeepsEmittingWhenBodyFailsBeforeItsFirstEmission() {
        val assembler = assembler().also { it.onSessionStarted() }
        assembler.onStartFailed(TrackingModality.BODY, "pose model failed")

        val output = assertNotNull(assembler.accept(face(10)))

        assertNotNull(output.face)
        assertNull(output.body)
        assertNull(output.hand)
        assertEquals(setOf(TrackingModality.FACE), output.activeModalities)
        assertEquals("BODY failed: pose model failed", assembler.availability().problemSummary())
    }

    @Test
    fun delayedHandStartupJoinsTheActiveSetWhenItFirstEmits() {
        val assembler = assembler().also { it.onSessionStarted() }

        val before = assertNotNull(assembler.accept(face(10)))
        now = 50
        val after = assertNotNull(assembler.accept(hand(20)))

        assertEquals(setOf(TrackingModality.FACE), before.activeModalities)
        assertEquals(setOf(TrackingModality.FACE, TrackingModality.HAND), after.activeModalities)
        assertNotNull(after.face)
        assertNotNull(after.hand)
    }

    @Test
    fun disabledModalityEmissionIsIgnored() {
        val assembler = assembler(configured = setOf(TrackingModality.FACE)).also { it.onSessionStarted() }

        assertNull(assembler.accept(hand(10)))
        val output = assertNotNull(assembler.accept(face(20)))

        assertNull(output.hand)
        assertEquals(setOf(TrackingModality.FACE), output.activeModalities)
    }

    @Test
    fun allFailedProducesNoOutputAndReportsAllFailed() {
        val assembler = assembler().also { it.onSessionStarted() }
        all.forEach { assembler.onStartFailed(it, "boom") }

        assertNull(assembler.accept(face(10)))
        assertTrue(assembler.availability().allConfiguredFailed)
    }

    @Test
    fun stalledHandIsDroppedInsteadOfHeldAndRecoversOnItsNextEmission() {
        val assembler = assembler().also { it.onSessionStarted() }
        assembler.accept(face(0))
        assembler.accept(hand(0))

        now = 150
        val stalled = assertNotNull(assembler.accept(face(150)))
        now = 160
        val recovered = assertNotNull(assembler.accept(hand(160)))

        assertNull(stalled.hand)
        assertEquals(setOf(TrackingModality.FACE), stalled.activeModalities)
        assertEquals(160L, recovered.hand?.timestampMs)
        assertEquals(setOf(TrackingModality.FACE, TrackingModality.HAND), recovered.activeModalities)
    }

    @Test
    fun missingModalitiesAreNullAndNeverFabricatedAsArmData() {
        val assembler = assembler(fuseArms = true).also { it.onSessionStarted() }

        val output = assertNotNull(assembler.accept(face(10)))

        assertNull(output.hand)
        assertNull(output.body)
        assertNull(output.arm)
    }

    @Test
    fun stopDropsValuesAndRestartDoesNotReplayThePreviousSession() {
        val assembler = assembler().also { it.onSessionStarted() }
        assembler.accept(face(10))
        assembler.accept(body(10))

        assembler.onSessionStopped()
        val whileStopped = assembler.accept(face(20))
        now = 1_000
        assembler.onSessionStarted()
        val afterRestart = assertNotNull(assembler.accept(face(1_000)))

        assertNull(whileStopped)
        assertNull(afterRestart.body)
        assertEquals(setOf(TrackingModality.FACE), afterRestart.activeModalities)
    }

    @Test
    fun comparableBodyHandPairWithinSkewIsFused() {
        val assembler = androidArmAssembler()
        assembler.accept(body(100))
        assembler.accept(hand(100))

        val output = assertNotNull(assembler.accept(face(100)))

        assertEquals(ArmPairOutcome.PAIRED, assembler.lastArmPairOutcome())
        assertEquals(ArmSource.FUSED, output.arm?.leftArm?.source)
    }

    @Test
    fun bodyHandPairBeyondSkewIsNotFusedAndTheFresherSourceIsUsedAlone() {
        val assembler = androidArmAssembler()
        assembler.accept(body(100))
        now = 20
        assembler.accept(hand(200))
        now = 30

        // Face at 150 joins both (each 50 ms away), but body and hand are 100 ms apart.
        val output = assertNotNull(assembler.accept(face(150)))

        assertNotNull(output.body)
        assertNotNull(output.hand)
        assertEquals(ArmPairOutcome.EXCLUDED_SKEW, assembler.lastArmPairOutcome())
        assertEquals(ArmSource.HAND_ONLY, output.arm?.leftArm?.source)
    }

    @Test
    fun aggregateTimestampIsTheLatestIncludedObservationNotAnExcludedOne() {
        val assembler = androidArmAssembler()
        assembler.accept(body(300))

        // Body at 300 is beyond the 50 ms skew of face at 100, so it must not inflate the aggregate timestamp.
        val output = assertNotNull(assembler.accept(face(100)))

        assertNull(output.body)
        assertEquals(100L, output.timestampMs)
        assertEquals(
            JoinMatch.Excluded(JoinExclusion.SKEW_EXCEEDED),
            assembler.lastJoinedFrame()?.matches?.get(TrackingModality.BODY),
        )
    }

    @Test
    fun thermalStateIsTheMostSevereOfThePresentModalities() {
        assertEquals(ThermalState.NOMINAL, mostSevereThermalState(null, null))
        assertEquals(ThermalState.SERIOUS, mostSevereThermalState(ThermalState.FAIR, ThermalState.SERIOUS, null))
    }

    @Test
    fun mergedFlowEmitsFaceWhileAnEnabledBodySourceNeverEmits() = runTest {
        val assembler = assembler().also { it.onSessionStarted() }
        val faceFlow = MutableSharedFlow<FaceTrackingData>()
        val handFlow = MutableSharedFlow<HandTrackingData>()
        val bodyFlow = MutableSharedFlow<BodyTrackingData>()
        val outputs = mutableListOf<HolisticTrackingData>()
        backgroundScope.launch { assembler.assemble(faceFlow, handFlow, bodyFlow).collect { outputs += it } }
        runCurrent()

        faceFlow.emit(face(10).data)
        faceFlow.emit(face(43).data)
        runCurrent()

        assertEquals(listOf(10L, 43L), outputs.map { it.face?.timestampMs })
        assertTrue(outputs.all { it.body == null && it.hand == null })
    }

    @Test
    fun mergedFlowAcceptsAbsentTrackers() = runTest {
        val assembler = assembler(configured = setOf(TrackingModality.FACE)).also { it.onSessionStarted() }
        val faceFlow = MutableSharedFlow<FaceTrackingData>()
        val outputs = mutableListOf<HolisticTrackingData>()
        backgroundScope.launch { assembler.assemble(faceFlow, hand = null, body = null).collect { outputs += it } }
        runCurrent()

        faceFlow.emit(face(10).data)
        runCurrent()

        assertEquals(1, outputs.size)
    }

    private fun androidArmAssembler() = assembler(
        fuseArms = true,
        semantics = TrackingTimestampSemantics.ANDROID_HOLISTIC,
    ).also {
        it.onSessionStarted()
        now = 10
    }

    private companion object {
        const val MS: Long = 1_000_000L

        fun handData(ts: Long) = HandTrackingData(
            hands = listOf(
                TrackedHand(
                    handedness = Handedness.LEFT,
                    landmarks = HandJoint.entries.map { HandLandmarkPoint(joint = it, x = 0.4f, y = 0.4f) },
                ),
            ),
            timestampMs = ts,
            isTracking = true,
        )

        fun bodyData(ts: Long) = BodyTrackingData(
            bodies = listOf(
                TrackedBody(
                    BodyJoint.entries.map { joint -> BodyLandmarkPoint(joint, x = 0.5f, y = 0.5f, visibility = 1f) },
                ),
            ),
            timestampMs = ts,
            isTracking = true,
        )
    }
}
