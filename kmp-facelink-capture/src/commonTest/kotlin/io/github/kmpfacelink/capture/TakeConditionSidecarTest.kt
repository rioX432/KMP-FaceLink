package io.github.kmpfacelink.capture

import io.github.kmpfacelink.model.LiveLinkBlendShapes
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TakeConditionSidecarTest {

    @Test
    fun sidecarRoundTripsAndStaysBoundToItsManifestBytes() {
        val sidecar = sidecar()

        val decoded = TakeConditionSidecar.decode(TakeConditionSidecar.encode(sidecar))

        assertEquals(sidecar, decoded)
        assertEquals(TakeConditionSidecar.SCHEMA, decoded.schema)
        assertEquals(TakeFixtures.TAKE_ID, decoded.takeId)
        assertEquals(CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID, decoded.protocolId)
        assertTrue(decoded.isBoundTo(MANIFEST_SHA))
        assertFalse(decoded.isBoundTo(OTHER_SHA))
    }

    @Test
    fun encodedSidecarCarriesTheRetakeReasonsAndNoCoefficient() {
        val text = TakeConditionSidecar.encode(sidecar())

        assertTrue("\"schema\": \"facelink-take-condition/1\"" in text)
        assertTrue("\"verdict\": \"ACCEPT\"" in text)
        assertTrue("\"dayIndex\": 2" in text)
        assertFalse("blendshape" in text.lowercase())
        assertFalse("landmark" in text.lowercase())
    }

    @Test
    fun unknownFieldOrSchemaIsRefused() {
        val text = TakeConditionSidecar.encode(sidecar())

        assertFailsWith<SerializationException> {
            TakeConditionSidecar.decode(text.replaceFirst("{", "{\n  \"extra\": 1,"))
        }
        assertFailsWith<IllegalArgumentException> {
            TakeConditionSidecar.decode(text.replace(TakeConditionSidecar.SCHEMA, "facelink-take-condition/2"))
        }
    }

    @Test
    fun malformedIdentityIsRefused() {
        assertFailsWith<IllegalArgumentException> { sidecar(sha = MANIFEST_SHA.uppercase()) }
        assertFailsWith<IllegalArgumentException> { sidecar(sha = "abc") }
        assertFailsWith<IllegalArgumentException> { CalibrationSessionIndex(dayIndex = 0, sessionIndex = 1) }
        assertFailsWith<IllegalArgumentException> { CalibrationSessionIndex(dayIndex = 1, sessionIndex = 0) }
        assertFailsWith<IllegalArgumentException> { CaptureDeviceRecord("maker", " ", "Android", "16") }
        assertFailsWith<IllegalArgumentException> { CaptureCameraRecord("SIDE", null) }
        assertFailsWith<IllegalArgumentException> { CaptureCameraRecord(CaptureCameraRecord.FRONT, "") }
    }

    @Test
    fun everyCalibrationDayAndSessionHasItsOwnValidCaptureRoot() {
        val rootName = Regex("[a-z0-9][a-z0-9-]{0,63}")
        val roots = listOf(1 to 1, 1 to 2, 2 to 1, Int.MAX_VALUE to Int.MAX_VALUE).map { (day, session) ->
            CalibrationSessionIndex(day, session).captureRootName
        }

        assertEquals("capture-calibration-d1-s2", roots[1])
        assertEquals(roots.size, roots.toSet().size)
        assertTrue(roots.all { rootName.matches(it) && it != "capture" })
    }

    @Test
    fun lumaSummaryIgnoresNonFiniteValuesAndKeepsEmptyAsNull() {
        val summary = ScalarSummary.of(listOf(90f, Float.NaN, 110f, 100f, Float.POSITIVE_INFINITY))
        val empty = ScalarSummary.of(emptyList())

        assertEquals(ScalarSummary(samples = 3, min = 90.0, median = 100.0, max = 110.0), summary)
        assertEquals(0, empty.samples)
        assertNull(empty.median)
    }

    private fun sidecar(sha: String = MANIFEST_SHA): TakeConditionSidecar = takeConditionSidecar(
        manifest = TakeFixtures.manifest(records = 0),
        takeManifestSha256 = sha,
        calibrationSession = CalibrationSessionIndex(dayIndex = 2, sessionIndex = 1),
        device = CaptureDeviceRecord("synthetic-maker", "synthetic-model", "Android", "16"),
        camera = CaptureCameraRecord(CaptureCameraRecord.FRONT, null),
        startGate = StartGateRecord(
            framingPolicyId = CaptureFramingPolicy.CALIBRATION_V1.id,
            frontal = true,
            sharp = true,
            laplacianVariance = 42f,
            sharpnessObserved = true,
        ),
        scoredLuma = listOf(100f, 120f, 110f),
        quality = evaluateTakeQuality(
            CaptureScenario.NEUTRAL,
            List((TakeScript(CaptureScenario.NEUTRAL).totalMs * NS_PER_MS / FRAME_NS).toInt()) { index ->
                val ns = index * FRAME_NS
                TakeFrameSample(
                    captureTimestampNs = ns,
                    phase = requireNotNull(TakeScript(CaptureScenario.NEUTRAL).phaseAt(ns / NS_PER_MS)),
                    hasFace = true,
                    yawSin = 0f,
                    pitchSin = 0f,
                )
            },
            TakeQualityPolicy.CALIBRATION_V1,
        ),
    )

    private companion object {
        val MANIFEST_SHA = "0123456789abcdef".repeat(4)
        val OTHER_SHA = "fedcba9876543210".repeat(4)
        const val FRAME_NS = 33_333_333L
        const val NS_PER_MS = 1_000_000L
    }
}

/** Synthetic coefficient-only calibration take shared by the sidecar and export tests. */
internal object TakeFixtures {
    const val TAKE_ID = "synthetic-calibration-take"
    const val RUN_ID = "synthetic-run"

    fun manifest(
        records: Int,
        names: List<String> = mediaPipeNames(),
        receipt: CaptureStorageReceipt = CaptureStorageReceipt.coefficientsOnly(SOURCE_WIDTH, SOURCE_HEIGHT),
    ): TakeManifest = TakeManifest(
        schemaVersion = TakeManifest.SCHEMA_VERSION,
        takeId = TAKE_ID,
        scenarioId = CaptureScenario.NEUTRAL.id,
        attempt = 1,
        startedAtIso = "2026-12-13T00:00:00Z",
        condition = CaptureCondition(
            nativeResolution = "${SOURCE_WIDTH}x$SOURCE_HEIGHT",
            runningMode = "LIVE_STREAM",
            delegate = "CPU",
            numFaces = 1,
            minDetectionConfidence = 0.5f,
            minTrackingConfidence = 0.5f,
            minPresenceConfidence = 0.5f,
            mediapipeVersion = "synthetic",
            modelSha256 = "synthetic-model",
            mirrored = true,
            layer = MeasurementLayer.DEVICE_REALTIME,
            provenance = SourceProvenance("repo", "branch", "sha", "time", false),
        ),
        analysisFramesAdmitted = records,
        inferenceResults = records,
        noFaceResults = 0,
        inferenceFailedResults = 0,
        inferenceErrors = 0,
        framesStored = 0,
        softValidationPassed = true,
        softValidationReason = "time",
        medianIod = 0f,
        outOfDistanceBandFraction = 0f,
        spans = emptyList(),
        blendshapeNames = names,
        resultIndexSha256 = "",
        landmarksSha256 = "",
        blendshapesSha256 = "",
        transformSha256 = "",
        captureWorkflow = CaptureWorkflow.GUIDED_GATE_AUTOSTART_V1,
        storageReceipt = receipt,
        studyRun = StudyRunIdentity(
            StudyRunIdentity.SCHEMA_VERSION,
            RUN_ID,
            CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID,
            receipt.profile,
            "2026-12-13T00:00:00Z",
        ),
    )

    /**
     * MediaPipe's 52 categories: `_neutral` plus the Live Link names without `tongueOut`. The order
     * here is Live Link's; the exporter reads each value by its name, never by position.
     */
    fun mediaPipeNames(): List<String> =
        listOf(ObservationReplayExport.MEDIAPIPE_NEUTRAL_CATEGORY) +
            LiveLinkBlendShapes.names.filterNot { it == "tongueOut" }

    private const val SOURCE_WIDTH = 240
    private const val SOURCE_HEIGHT = 320
}
