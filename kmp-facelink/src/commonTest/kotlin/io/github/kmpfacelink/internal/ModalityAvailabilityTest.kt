package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingModality
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure state-machine tests for holistic modality availability (#987), driven by virtual nanoseconds. */
class ModalityAvailabilityTest {

    private val all = setOf(TrackingModality.FACE, TrackingModality.HAND, TrackingModality.BODY)
    private val policy = ModalityAvailabilityPolicy(stallTimeoutNanos = 100, firstObservationTimeoutNanos = 500)

    private fun ModalityAvailability.on(event: ModalityEvent) = reduceModalityAvailability(this, event, policy)

    private fun ModalityAvailability.statusOf(modality: TrackingModality) = states.getValue(modality).status

    private fun started(configured: Set<TrackingModality> = all) =
        ModalityAvailability.initial(configured).on(ModalityEvent.SessionStarted(nowNanos = 0))

    @Test
    fun unconfiguredModalityIsDisabledAndNeverBecomesActive() {
        val state = started(setOf(TrackingModality.FACE))
            .on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 10))

        assertEquals(ModalityStatus.DISABLED, state.statusOf(TrackingModality.HAND))
        assertEquals(emptySet(), state.activeModalities)
    }

    @Test
    fun configuredModalitiesStartAsStartingAndNothingIsActiveBeforeFirstObservation() {
        val state = started()

        assertTrue(all.all { state.statusOf(it) == ModalityStatus.STARTING })
        assertEquals(emptySet(), state.activeModalities)
        assertEquals(all, state.liveModalities)
    }

    @Test
    fun startFailureMarksOnlyThatModalityFailedWithItsReason() {
        val state = started()
            .on(ModalityEvent.StartFailed(TrackingModality.BODY, "model missing"))
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 10))

        assertEquals(setOf(TrackingModality.FACE), state.activeModalities)
        assertEquals(setOf(TrackingModality.BODY), state.failedModalities)
        assertEquals("BODY failed: model missing", state.problemSummary())
        assertFalse(state.allConfiguredFailed)
    }

    @Test
    fun allConfiguredFailingIsReportedAsAllFailed() {
        val state = all.fold(started()) { acc, modality -> acc.on(ModalityEvent.StartFailed(modality, "boom")) }

        assertTrue(state.allConfiguredFailed)
        assertEquals(emptySet(), state.activeModalities)
    }

    @Test
    fun failedModalityIsNotRevivedByAReplayedObservation() {
        val state = started()
            .on(ModalityEvent.StartFailed(TrackingModality.HAND, "boom"))
            .on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 10))

        assertEquals(ModalityStatus.FAILED, state.statusOf(TrackingModality.HAND))
    }

    @Test
    fun delayedFirstObservationTurnsStartingIntoActive() {
        val state = started()
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 10))
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 380))
            .on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 400))

        assertEquals(setOf(TrackingModality.FACE, TrackingModality.HAND), state.activeModalities)
        assertEquals(ModalityStatus.STARTING, state.statusOf(TrackingModality.BODY))
    }

    @Test
    fun noFirstObservationWithinTimeoutStallsTheModalityWithAReason() {
        val state = started().on(ModalityEvent.ClockAdvanced(nowNanos = 501))

        assertEquals(ModalityStatus.STALLED, state.statusOf(TrackingModality.BODY))
        assertNotNull(state.problemSummary())
    }

    @Test
    fun sourceThatStopsEmittingStallsAndRecoversOnItsNextObservation() {
        val stalled = started()
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 0))
            .on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 0))
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 101))

        val recovered = stalled.on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 150))

        assertEquals(ModalityStatus.STALLED, stalled.statusOf(TrackingModality.HAND))
        assertEquals(setOf(TrackingModality.FACE), stalled.activeModalities)
        assertEquals(ModalityStatus.ACTIVE, recovered.statusOf(TrackingModality.HAND))
        assertTrue(TrackingModality.HAND in recovered.activeModalities)
    }

    @Test
    fun observationExactlyAtTheStallTimeoutKeepsTheModalityActive() {
        val state = started()
            .on(ModalityEvent.Observed(TrackingModality.HAND, nowNanos = 0))
            .on(ModalityEvent.ClockAdvanced(nowNanos = 100))

        assertEquals(ModalityStatus.ACTIVE, state.statusOf(TrackingModality.HAND))
    }

    @Test
    fun stopClearsTheActiveSetAndIgnoresLaterObservations() {
        val stopped = started()
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 10))
            .on(ModalityEvent.SessionStopped)
            .on(ModalityEvent.Observed(TrackingModality.FACE, nowNanos = 20))

        assertEquals(emptySet(), stopped.activeModalities)
        assertEquals(emptySet(), stopped.liveModalities)
    }

    @Test
    fun restartRetriesFailedModalitiesOnceAndClearsReasons() {
        val restarted = started()
            .on(ModalityEvent.StartFailed(TrackingModality.BODY, "boom"))
            .on(ModalityEvent.SessionStopped)
            .on(ModalityEvent.SessionStarted(nowNanos = 1_000))

        assertEquals(ModalityStatus.STARTING, restarted.statusOf(TrackingModality.BODY))
        assertNull(restarted.problemSummary())
        assertEquals(1_000L, restarted.states.getValue(TrackingModality.BODY).startedAtNanos)
    }

    @Test
    fun emptyConfigurationIsNeverAllFailed() {
        assertFalse(started(emptySet()).allConfiguredFailed)
    }
}
