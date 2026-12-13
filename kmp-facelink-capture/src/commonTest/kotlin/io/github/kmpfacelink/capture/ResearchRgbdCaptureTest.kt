package io.github.kmpfacelink.capture

import io.github.kmpfacelink.capture.ResearchRgbdFixtures.EPOCH
import io.github.kmpfacelink.capture.ResearchRgbdFixtures.TAKE_ID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ResearchRgbdCaptureTest {

    @Test
    fun `published take reopens with source planes and depth exactly as written`() {
        val store = InMemoryResearchTakeStore()
        val manifest = ResearchRgbdFixtures.publishTake(store)
        val take = ResearchRgbdFixtures.openTake(store)

        assertEquals(6, manifest.rgbFrameCount)
        assertEquals(3, manifest.depthFrameCount)
        assertEquals(CaptureStorageProfile.RESEARCH_RGBD_V1, take.manifest.storageReceipt.profile)
        assertEquals(CapturePixelSemantics.RESEARCH_SOURCE_LOSSLESS, take.manifest.storageReceipt.pixelSemantics)
        assertEquals(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA, take.manifest.coefficientTakeManifestSha256)
        val expected = ResearchRgbdFixtures.rgbFrame(4)
        assertContentEquals(expected.planes[0], take.rgbFrames[4].planes[0])
        assertContentEquals(expected.planes[1], take.rgbFrames[4].planes[1])
        val depth = take.depthFrames[1]
        assertEquals(3, depth.record.validPixelCount)
        assertContentEquals(byteArrayOf(1, 1, 0, 1), depth.validMask)
        // The invalid sample is stored as supplied (NaN), not zero-filled.
        assertContentEquals(
            ResearchRgbdFixtures.float32LittleEndian(floatArrayOf(0.4f, 0.41f, Float.NaN, 0.43f)),
            depth.map
        )
        assertTrue(store.incomplete.isEmpty())
    }

    @Test
    fun `absent depth publishes an RGB-only take with no depth records`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store, depthCount = 0)
        val take = ResearchRgbdFixtures.openTake(store)
        assertEquals(0, take.depthFrames.size)
        assertEquals(6, take.rgbFrames.size)
    }

    @Test
    fun `invalid chroma layout fails the take and publishes nothing`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0))
        val failure = assertFailsWith<ResearchCaptureException> {
            recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(1, chromaWidth = 4))
        }
        assertEquals(ResearchCaptureFailure.INVALID_FORMAT, failure.failure)
        assertTrue(store.published.isEmpty() && store.incomplete.isEmpty())
        assertFailsWith<ResearchCaptureException> { recorder.finish(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA) }
    }

    @Test
    fun `depth marked valid must hold a positive finite sample and the mask must be binary`() {
        val zeroAsValid = ResearchRgbdFixtures.depthFrame(
            0,
            samples = floatArrayOf(0.4f, 0f, 0.4f, 0.4f),
            validMask = byteArrayOf(1, 1, 1, 1)
        )
        val nanAsValid = ResearchRgbdFixtures.depthFrame(
            0,
            samples = floatArrayOf(Float.NaN, 1f, 1f, 1f),
            validMask = byteArrayOf(1, 1, 1, 1)
        )
        val nonBinary = ResearchRgbdFixtures.depthFrame(0, validMask = byteArrayOf(1, 2, 0, 1))
        for (input in listOf(zeroAsValid, nanAsValid, nonBinary)) {
            val store = InMemoryResearchTakeStore()
            val recorder = ResearchRgbdFixtures.recorder(store)
            val failure = assertFailsWith<ResearchCaptureException> { recorder.acceptDepth(EPOCH, input) }
            assertEquals(ResearchCaptureFailure.INVALID_FORMAT, failure.failure)
            assertTrue(store.published.isEmpty() && store.incomplete.isEmpty())
        }
    }

    @Test
    fun `unregistered depth without supplied extrinsics is refused`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        val input = ResearchRgbdFixtures.depthFrame(
            0,
            registration = ResearchDepthRegistration.UNREGISTERED_WITH_EXTRINSICS,
            calibration = ResearchRgbdFixtures.depthCalibration(withExtrinsics = false),
        )
        assertEquals(
            ResearchCaptureFailure.INVALID_FORMAT,
            assertFailsWith<ResearchCaptureException> {
                recorder.acceptDepth(EPOCH, input)
            }.failure
        )
    }

    @Test
    fun `non-increasing capture clock fails the take`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(1))
        val failure =
            assertFailsWith<ResearchCaptureException> { recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0)) }
        assertEquals(ResearchCaptureFailure.NON_MONOTONIC_CLOCK, failure.failure)
        assertTrue(store.published.isEmpty() && store.incomplete.isEmpty())
    }

    @Test
    fun `late epoch callbacks are rejected and counted without entering the take`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        assertEquals(
            ResearchAdmission.REJECTED_LATE_EPOCH,
            recorder.acceptRgb(EPOCH - 1, ResearchRgbdFixtures.rgbFrame(0))
        )
        assertEquals(
            ResearchAdmission.REJECTED_LATE_EPOCH,
            recorder.acceptDepth(EPOCH - 1, ResearchRgbdFixtures.depthFrame(0))
        )
        assertEquals(ResearchAdmission.ACCEPTED, recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0)))
        val manifest = recorder.finish(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA)
        assertEquals(1, manifest.rgbFrameCount)
        assertEquals(0, manifest.depthFrameCount)
        assertEquals(ResearchAdmissionCounters(1, 1), manifest.admission)
    }

    @Test
    fun `cancellation discards the incomplete take and blocks later writes`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0))
        recorder.cancel()
        recorder.cancel()
        assertTrue(store.incomplete.isEmpty() && store.published.isEmpty())
        val failure =
            assertFailsWith<ResearchCaptureException> { recorder.finish(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA) }
        assertEquals(ResearchCaptureFailure.CANCELLED, failure.failure)
    }

    @Test
    fun `partial payload write fails closed and leaves nothing published`() {
        val store = InMemoryResearchTakeStore()
        store.partialWriteAt = { file, _ -> file == ResearchRgbdFormat.DEPTH_PAYLOAD_FILE }
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0))
        val failure =
            assertFailsWith<ResearchCaptureException> {
                recorder.acceptDepth(
                    EPOCH,
                    ResearchRgbdFixtures.depthFrame(0)
                )
            }
        assertEquals(ResearchCaptureFailure.WRITE, failure.failure)
        assertTrue(store.incomplete.isEmpty() && store.published.isEmpty())
        assertFailsWith<ResearchCaptureException> { recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(1)) }
    }

    @Test
    fun `publish failure discards the take`() {
        val store = InMemoryResearchTakeStore()
        store.failPublish = true
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0))
        assertFailsWith<IllegalStateException> { recorder.finish(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA) }
        assertTrue(store.incomplete.isEmpty() && store.published.isEmpty())
    }

    @Test
    fun `storage cap fails before the overflowing payload is written`() {
        val store = InMemoryResearchTakeStore()
        val frameBytes = 16L + 8L
        val recorder = ResearchRgbdFixtures.recorder(store, maxBytes = frameBytes + 1)
        recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(0))
        val appendsBefore = store.appends
        val failure =
            assertFailsWith<ResearchCaptureException> { recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(1)) }
        assertEquals(ResearchCaptureFailure.STORAGE_CAP, failure.failure)
        assertEquals(appendsBefore, store.appends)
        assertTrue(store.incomplete.isEmpty() && store.published.isEmpty())
    }

    @Test
    fun `record cap admits 2048 frames and refuses the 2049th`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        repeat(
            CaptureStorageReceipt.MAX_RECORDS_PER_TAKE
        ) { recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(it)) }
        val failure = assertFailsWith<ResearchCaptureException> {
            recorder.acceptRgb(EPOCH, ResearchRgbdFixtures.rgbFrame(CaptureStorageReceipt.MAX_RECORDS_PER_TAKE))
        }
        assertEquals(ResearchCaptureFailure.RECORD_CAP, failure.failure)
    }

    @Test
    fun `recorder cap above the authorized cap is refused before storage exists`() {
        val store = InMemoryResearchTakeStore()
        val failure = assertFailsWith<ResearchCaptureException> {
            ResearchRgbdFixtures.recorder(store, maxBytes = ResearchRgbdFixtures.MAX_BYTES + 1)
        }
        assertEquals(ResearchCaptureFailure.AUTHORIZATION, failure.failure)
        assertEquals(0, store.calls)
    }

    @Test
    fun `tampered payload byte is rejected as a hash mismatch`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        val files = store.published.getValue(TAKE_ID)
        files[ResearchRgbdFormat.RGB_PAYLOAD_FILE] = files.getValue(ResearchRgbdFormat.RGB_PAYLOAD_FILE).copyOf().also {
            it[5] = (it[5] + 1).toByte()
        }
        val result = ResearchRgbdFixtures.reader(
            store
        ).open(TAKE_ID, ResearchRgbdFixtures.authorizationBytes(), ResearchRgbdFixtures.expectation())
        assertEquals(ResearchReadFailure.HASH_MISMATCH, assertIs<ResearchOpenResult.Rejected>(result).failure)
    }

    @Test
    fun `tampered record file is rejected as a hash mismatch`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        val files = store.published.getValue(TAKE_ID)
        val original = files.getValue(ResearchRgbdFormat.DEPTH_RECORDS_FILE)
        val edited = original.decodeToString().replace(
            "\"validPixelCount\": 3",
            "\"validPixelCount\": 4"
        ).encodeToByteArray()
        assertTrue(!edited.contentEquals(original))
        files[ResearchRgbdFormat.DEPTH_RECORDS_FILE] = edited
        val reader = ResearchRgbdFixtures.reader(store)
        val result = reader.open(TAKE_ID, ResearchRgbdFixtures.authorizationBytes(), ResearchRgbdFixtures.expectation())
        assertEquals(ResearchReadFailure.HASH_MISMATCH, assertIs<ResearchOpenResult.Rejected>(result).failure)
    }

    @Test
    fun `truncated payload and unpublished take are rejected`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        val files = store.published.getValue(TAKE_ID)
        files[ResearchRgbdFormat.DEPTH_PAYLOAD_FILE] = files.getValue(ResearchRgbdFormat.DEPTH_PAYLOAD_FILE).copyOf(10)
        val reader = ResearchRgbdFixtures.reader(store)
        val truncated = reader.open(
            TAKE_ID,
            ResearchRgbdFixtures.authorizationBytes(),
            ResearchRgbdFixtures.expectation()
        )
        assertEquals(ResearchReadFailure.LENGTH_MISMATCH, assertIs<ResearchOpenResult.Rejected>(truncated).failure)
        val missing = reader.open(
            "take-incomplete",
            ResearchRgbdFixtures.authorizationBytes(),
            ResearchRgbdFixtures.expectation()
        )
        assertEquals(ResearchReadFailure.NOT_PUBLISHED, assertIs<ResearchOpenResult.Rejected>(missing).failure)
    }

    @Test
    fun `take bound to another authorization is rejected`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store)
        val other = ResearchRgbdFixtures.authorizationBytes(mapOf("accessScope" to "OTHER_LOCAL_RESEARCHERS"))
        val result = ResearchRgbdFixtures.reader(store).open(TAKE_ID, other, ResearchRgbdFixtures.expectation())
        assertEquals(ResearchReadFailure.AUTHORIZATION_MISMATCH, assertIs<ResearchOpenResult.Rejected>(result).failure)
    }

    @Test
    fun `coefficient-only run can never open the research writer`() {
        val store = InMemoryResearchTakeStore()
        val coefficientRun = ResearchRgbdFixtures.studyRun(
            profile = CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
            protocolId = CaptureStudyProtocol.IOS_REGISTERED_COEFFICIENT_17_ID,
        )
        val failure =
            assertFailsWith<ResearchCaptureException> {
                ResearchRgbdFixtures.recorder(
                    store,
                    studyRun = coefficientRun
                )
            }
        assertEquals(ResearchCaptureFailure.AUTHORIZATION, failure.failure)
        assertEquals(0, store.calls)
        assertFailsWith<IllegalArgumentException> {
            CaptureStorageReceipt.coefficientsOnly(1440, 1080).requireSchema4Consistency(1)
        }
        assertEquals(
            CaptureStorageProfile.COEFFICIENTS_ONLY_V1,
            CaptureStudyProtocol.iosRegisteredCoefficient17().storageProfile
        )
        assertEquals(CaptureStorageProfile.COEFFICIENTS_ONLY_V1, CaptureStudyProtocol.guided22().storageProfile)
    }

    @Test
    fun `research storage is reserved for the research protocol and vice versa`() {
        val registered = CaptureStudyProtocol.iosRegisteredCoefficient17().scenarios
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(
                CaptureStudyProtocol.IOS_REGISTERED_COEFFICIENT_17_ID,
                CaptureStorageProfile.RESEARCH_RGBD_V1,
                registered
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol("SOME_OTHER_PROTOCOL", CaptureStorageProfile.RESEARCH_RGBD_V1, registered)
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStudyProtocol(RESEARCH_RGBD_17_PROTOCOL_ID, CaptureStorageProfile.COEFFICIENTS_ONLY_V1, registered)
        }
        assertEquals(registered, researchRgbd17Protocol().scenarios)
    }

    @Test
    fun `research receipt refuses resized or canonicalized storage`() {
        assertFailsWith<IllegalArgumentException> {
            CaptureStorageReceipt(
                CaptureStorageProfile.RESEARCH_RGBD_V1, CapturePixelSemantics.RESEARCH_SOURCE_LOSSLESS,
                1440, 1080, 240, 320, "RECORDED_PER_FRAME", "RECORDED_PER_FRAME", "NONE",
            ).requireSchema4Consistency(1)
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureStorageReceipt(
                CaptureStorageProfile.RESEARCH_RGBD_V1, CapturePixelSemantics.CANONICALIZED_IOS_CAPTURE_COPY,
                1440, 1080, 1440, 1080, "RECORDED_PER_FRAME", "RECORDED_PER_FRAME", "NONE",
            ).requireSchema4Consistency(1)
        }
        researchStorageReceipt(1440, 1080).requireSchema4Consistency(1)
    }

    @Test
    fun `float16 disparity map is validated through its own sample type`() {
        val template = ResearchRgbdFixtures.depthFrame(0)
        val meta = template.meta.copy(
            kind = ResearchDepthKind.DISPARITY_INVERSE_METERS,
            sampleType = ResearchDepthSampleType.FLOAT16,
            bytesPerRow = 4,
        )
        // 1.0, 2.0, NaN (masked invalid), 0.0 (marked valid: refused).
        val halfs = byteArrayOf(0x00, 0x3c, 0x00, 0x40, 0x00, 0x7e, 0x00, 0x00)
        val accepted = ResearchDepthFrameInput(meta, halfs, byteArrayOf(1, 1, 0, 0), null)
        val next = meta.copy(depthSeq = 1, captureNs = meta.captureNs + 1)
        val refused = ResearchDepthFrameInput(next, halfs, byteArrayOf(1, 1, 0, 1), null)
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        assertEquals(ResearchAdmission.ACCEPTED, recorder.acceptDepth(EPOCH, accepted))
        val failure = assertFailsWith<ResearchCaptureException> { recorder.acceptDepth(EPOCH, refused) }
        assertEquals(ResearchCaptureFailure.INVALID_FORMAT, failure.failure)
    }

    @Test
    fun `binary16 decoding covers normal and subnormal and special values`() {
        assertEquals(1f, researchHalfToFloat(0x3c00))
        assertEquals(-2f, researchHalfToFloat(0xc000))
        assertEquals(5.9604645E-8f, researchHalfToFloat(0x0001))
        assertEquals(Float.POSITIVE_INFINITY, researchHalfToFloat(0x7c00))
        assertTrue(researchHalfToFloat(0x7e00).isNaN())
    }
}
