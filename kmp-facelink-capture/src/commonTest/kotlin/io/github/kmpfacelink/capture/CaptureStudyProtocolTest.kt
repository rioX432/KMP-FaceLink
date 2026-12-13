package io.github.kmpfacelink.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CaptureStudyProtocolTest {
    @Test
    fun iosRegisteredCoefficientRunStopsAtTheFrozenSeventeenthSlot() {
        val protocol = CaptureStudyProtocol.iosRegisteredCoefficient17()

        assertEquals(CaptureStudyProtocol.IOS_REGISTERED_COEFFICIENT_17_ID, protocol.id)
        assertEquals(CaptureStorageProfile.COEFFICIENTS_ONLY_V1, protocol.storageProfile)
        assertEquals(17, protocol.scenarios.size)
        assertEquals(CaptureScenario.NEUTRAL, protocol.scenarios.first())
        assertEquals(CaptureScenario.CHEEK_PUFF, protocol.scenarios.last())
        assertEquals(
            listOf(CaptureScenario.CHEEK_PUFF_LIGHT, CaptureScenario.CHEEK_PUFF_MID, CaptureScenario.CHEEK_PUFF),
            protocol.scenarios.takeLast(3),
        )
    }

    @Test
    fun sessionCIdentityStorageAndRepeatedSlotsAreFrozenTogether() {
        val protocol = CaptureStudyProtocol.learnedPatchSessionC12()

        assertEquals(CaptureStudyProtocol.LEARNED_PATCH_SESSION_C_ID, protocol.id)
        assertEquals(CaptureStorageProfile.CANONICAL_RGBA_240X320_V1, protocol.storageProfile)
        assertEquals(
            listOf(
                CaptureScenario.NEUTRAL,
                CaptureScenario.JAW_OPEN,
                CaptureScenario.CHEEK_PUFF_LIGHT,
                CaptureScenario.CHEEK_PUFF_MID,
                CaptureScenario.CHEEK_PUFF,
                CaptureScenario.BLOW,
                CaptureScenario.PUCKER,
                CaptureScenario.CHEEK_PUFF_LIGHT,
                CaptureScenario.CHEEK_PUFF_MID,
                CaptureScenario.CHEEK_PUFF,
                CaptureScenario.BLOW,
                CaptureScenario.PUCKER,
            ),
            protocol.scenarios,
        )
        val slots = studyTakeSlots(protocol.scenarios)
        assertEquals(listOf(1, 2), slots.filter { it.scenario == CaptureScenario.BLOW }.map { it.attempt })
        assertEquals(listOf(1, 2), slots.filter { it.scenario == CaptureScenario.PUCKER }.map { it.attempt })
    }

    @Test
    fun invalidProtocolCannotBecomeAnActiveBoundary() {
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol("", CaptureStorageProfile.COEFFICIENTS_ONLY_V1, listOf(CaptureScenario.NEUTRAL))
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                "valid",
                CaptureStorageProfile.LEGACY_DIAGNOSTIC_ONLY,
                listOf(CaptureScenario.NEUTRAL),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol("valid", CaptureStorageProfile.COEFFICIENTS_ONLY_V1, emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                CaptureStudyProtocol.LEARNED_PATCH_SESSION_C_ID,
                CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
                listOf(CaptureScenario.NEUTRAL),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                CaptureStudyProtocol.IOS_REGISTERED_COEFFICIENT_17_ID,
                CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
                listOf(CaptureScenario.NEUTRAL),
            )
        }
    }

    @Test
    fun attemptAllocationCannotEscapeTheFrozenPlan() {
        val protocol = CaptureStudyProtocol.learnedPatchSessionC12()
        val run = StudyRunIdentity.legacyUnscoped()
        val blow1 = StudyTakeRecord("blow-1", CaptureScenario.BLOW, 1, run)
        val blow2 = StudyTakeRecord("blow-2", CaptureScenario.BLOW, 2, run)

        assertEquals(1, nextProtocolAttempt(emptyList(), protocol, CaptureScenario.BLOW))
        assertEquals(2, nextProtocolAttempt(listOf(blow1), protocol, CaptureScenario.BLOW))
        assertFailsWith<IllegalArgumentException> {
            nextProtocolAttempt(listOf(blow1, blow2), protocol, CaptureScenario.BLOW)
        }
        assertFailsWith<IllegalArgumentException> {
            nextProtocolAttempt(emptyList(), protocol, CaptureScenario.SMILE)
        }
    }

    @Test
    fun thresholdCalibrationIdentityStorageAndRepeatedSlotsAreFrozenTogether() {
        val protocol = CaptureStudyProtocol.thresholdCalibration11()

        assertEquals(CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID, protocol.id)
        assertEquals(CaptureStorageProfile.COEFFICIENTS_ONLY_V1, protocol.storageProfile)
        assertEquals(11, protocol.scenarios.size)
        val slots = studyTakeSlots(protocol.scenarios)
        assertEquals(listOf(1, 2, 3), slots.filter { it.scenario == CaptureScenario.NEUTRAL }.map { it.attempt })
        listOf(CaptureScenario.JAW_OPEN, CaptureScenario.SMILE, CaptureScenario.CHEEK_PUFF).forEach { scenario ->
            assertEquals(listOf(1, 2), slots.filter { it.scenario == scenario }.map { it.attempt })
        }
        assertEquals(1, slots.count { it.scenario == CaptureScenario.BLINK })
        assertEquals(1, slots.count { it.scenario == CaptureScenario.HEAD_TURN })
        assertEquals(CaptureScenario.NEUTRAL, protocol.scenarios.first())
        assertEquals(CaptureScenario.NEUTRAL, protocol.scenarios.last())
        assertEquals(CaptureFramingPolicy.CALIBRATION_V1, protocol.framingPolicy)
        assertEquals(TakeQualityPolicy.CALIBRATION_V1, protocol.takeQualityPolicy)
    }

    @Test
    fun thresholdCalibrationIdentityRefusesAnyOtherStorageOrOrder() {
        val scenarios = CaptureStudyProtocol.thresholdCalibration11().scenarios
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID,
                CaptureStorageProfile.CANONICAL_RGBA_240X320_V1,
                scenarios,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID,
                CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
                scenarios.reversed().drop(1),
            )
        }
    }

    @Test
    fun existingProtocolsKeepTheHardGateOnlyAndTheirPublishPath() {
        listOf(
            CaptureStudyProtocol.guided22(),
            CaptureStudyProtocol.iosRegisteredCoefficient17(),
            CaptureStudyProtocol.learnedPatchSessionC12(),
        ).forEach { protocol ->
            assertEquals(CaptureFramingPolicy.LEGACY, protocol.framingPolicy)
            assertNull(protocol.takeQualityPolicy)
        }
    }

    @Test
    fun callerOwnedScenarioListCannotMutateTheActivePlan() {
        val callerOwned = mutableListOf(CaptureScenario.NEUTRAL)
        val protocol = CaptureStudyProtocol(
            "COPY_TEST_V1",
            CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
            callerOwned,
        )

        callerOwned += CaptureScenario.SMILE

        assertEquals(listOf(CaptureScenario.NEUTRAL), protocol.scenarios)
    }
}
