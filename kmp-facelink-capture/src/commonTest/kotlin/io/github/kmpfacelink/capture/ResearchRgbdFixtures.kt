package io.github.kmpfacelink.capture

/**
 * Tiny synthetic RGB-D fixtures, generated in code. Nothing here is a recording of a person: pixel
 * planes are arithmetic ramps and depth maps are constant planes.
 */

/**
 * Test-only 256-bit content digest (eight FNV-1a lanes with distinct offsets). It is sensitive to
 * every byte and to length, which is what the integrity tests need; production injects the platform
 * SHA-256 through the same [H2Sha256] seam. It is not SHA-256 and is never used outside tests.
 */
internal val testContentDigest: H2Sha256 = H2Sha256 { bytes ->
    (0 until DIGEST_LANES).joinToString(separator = "") { lane ->
        var hash = FNV_OFFSET xor (lane * LANE_SALT)
        hash = (hash xor bytes.size) * FNV_PRIME
        for (byte in bytes) hash = (hash xor (byte.toInt() and 0xff)) * FNV_PRIME
        hash.toUInt().toString(radix = 16).padStart(length = 8, padChar = '0')
    }
}

private const val DIGEST_LANES = 8
private const val FNV_OFFSET = 0x811c9dc5.toInt()
private const val FNV_PRIME = 0x01000193
private const val LANE_SALT = 0x9e3779b1.toInt()

/** In-memory store with call accounting and injectable partial-write / publish failures. */
internal class InMemoryResearchTakeStore : ResearchTakeStore {
    val incomplete = mutableMapOf<String, MutableMap<String, ByteArray>>()
    val published = mutableMapOf<String, MutableMap<String, ByteArray>>()
    var calls = 0
        private set
    var creates = 0
        private set
    val reads = mutableListOf<String>()
    var appends = 0
        private set

    /** When it returns true for (file, appendIndex), half of the bytes land and the append throws. */
    var partialWriteAt: ((String, Int) -> Boolean)? = null
    var failPublish = false
    private var nextHandle = 0

    override fun createIncomplete(takeId: String): String {
        calls++
        creates++
        val handle = "tmp-${nextHandle++}"
        incomplete[handle] = mutableMapOf()
        return handle
    }

    override fun append(handle: String, file: String, bytes: ByteArray) {
        calls++
        val files = checkNotNull(incomplete[handle]) { "unknown handle" }
        val index = appends++
        val partial = partialWriteAt?.invoke(file, index) == true
        val landed = if (partial) bytes.copyOf(bytes.size / 2) else bytes
        files[file] = (files[file] ?: ByteArray(0)) + landed
        if (partial) error("simulated partial write")
    }

    override fun publish(handle: String, takeId: String) {
        calls++
        if (failPublish) error("simulated publish failure")
        published[takeId] = checkNotNull(incomplete.remove(handle))
    }

    override fun discard(handle: String) {
        calls++
        incomplete.remove(handle)
    }

    override fun publishedTakeIds(): List<String> {
        calls++
        return published.keys.toList()
    }

    override fun readPublished(takeId: String, file: String): ByteArray? {
        calls++
        reads += file
        return published[takeId]?.get(file)?.copyOf()
    }
}

internal object ResearchRgbdFixtures {
    const val RUN_ID = "synthetic-research-run"
    const val SESSION_ID = "synthetic-session"
    const val EPOCH = 7L
    const val TAKE_ID = "take-001"
    const val NOW = "2026-12-13T00:00:00Z"
    const val EXPIRES = "2027-01-01T00:00:00Z"
    const val MAX_BYTES = 1_000_000L
    const val RGB_PERIOD_NS = 33_333_333L
    const val DEPTH_PERIOD_NS = 66_666_666L
    const val BASE_NS = 1_000_000_000L
    const val WIDTH = 4
    const val HEIGHT = 4
    const val DEPTH_SIDE = 2
    val KEY_ID: String = testContentDigest.digest("synthetic-reviewed-key".encodeToByteArray())
    val COEFFICIENT_TAKE_SHA: String = testContentDigest.digest("coefficient-take-manifest".encodeToByteArray())

    /** Test signature scheme: the "signature" is the digest of the signed prefix, so any edit fails. */
    val verifier = ResearchAuthorizationSignatureVerifier { signed, signature, keyId ->
        keyId == KEY_ID && signature == testContentDigest.digest(signed)
    }

    fun gate(): ResearchAuthorizationGate = ResearchAuthorizationGate(verifier, testContentDigest)

    fun expectation(permitSynthetic: Boolean = true, runId: String = RUN_ID, now: String = NOW) =
        ResearchAuthorizationExpectation(
            runId = runId,
            signingKeyId = KEY_ID,
            nowUtc = now,
            permitSyntheticFixture = permitSynthetic
        )

    fun authorizationBytes(overrides: Map<String, String> = emptyMap(), sign: Boolean = true): ByteArray {
        val values = linkedMapOf(
            "schema" to ResearchAuthorizationGate.SCHEMA,
            "protocolId" to RESEARCH_RGBD_17_PROTOCOL_ID,
            "storageProfile" to CaptureStorageProfile.RESEARCH_RGBD_V1.name,
            "runId" to RUN_ID,
            "purpose" to ResearchAuthorizationGate.PURPOSE,
            "rightsReceiptSha256" to testContentDigest.digest("rights".encodeToByteArray()),
            "faceDataPolicyReviewSha256" to testContentDigest.digest("face-data-review".encodeToByteArray()),
            "storageScope" to ResearchAuthorizationGate.STORAGE_SCOPE,
            "accessScope" to "NAMED_LOCAL_RESEARCHERS",
            "retentionExpiresAt" to EXPIRES,
            "transfer" to ResearchAuthorizationGate.TRANSFER,
            "maxTakeBytes" to MAX_BYTES.toString(),
            "fixture" to ResearchAuthorizationGate.SYNTHETIC_FIXTURE,
            "signingKeyId" to KEY_ID,
        )
        values.putAll(overrides.filterKeys { it != "signatureDerHex" })
        val prefix = values.entries.joinToString(separator = "") { (key, value) -> "$key=$value\n" }
        val signature = overrides["signatureDerHex"]
            ?: if (sign) testContentDigest.digest(prefix.encodeToByteArray()) else "00"
        return "${prefix}signatureDerHex=$signature\n".encodeToByteArray()
    }

    fun grant(): ResearchAuthorizationDecision.Granted =
        gate().verify(authorizationBytes(), expectation()) as ResearchAuthorizationDecision.Granted

    fun studyRun(
        runId: String = RUN_ID,
        profile: CaptureStorageProfile = CaptureStorageProfile.RESEARCH_RGBD_V1,
        protocolId: String = RESEARCH_RGBD_17_PROTOCOL_ID,
    ) = StudyRunIdentity(StudyRunIdentity.SCHEMA_VERSION, runId, protocolId, profile, "2026-12-13T00:00:00Z")

    val acquisition = ResearchAcquisitionContext(
        captureMode = "ARFaceTrackingConfiguration",
        videoFormatWidth = WIDTH,
        videoFormatHeight = HEIGHT,
        videoFormatFramesPerSecond = 30,
        deviceModel = "SYNTHETIC_FIXTURE",
        osVersion = "SYNTHETIC_FIXTURE",
        clockDomain = "SYNTHETIC_MONOTONIC_NS",
    )

    fun recorder(
        store: InMemoryResearchTakeStore,
        maxBytes: Long = MAX_BYTES,
        studyRun: StudyRunIdentity = studyRun(),
        grant: ResearchAuthorizationDecision.Granted = grant(),
    ) = ResearchRgbdTakeRecorder(
        store,
        grant,
        studyRun,
        ResearchRecorderConfig(TAKE_ID, SESSION_ID, EPOCH, acquisition, maxBytes),
        testContentDigest,
    )

    fun reader(store: InMemoryResearchTakeStore) = ResearchRgbdTakeReader(store, gate(), testContentDigest)

    private val IDENTITY_EXTRINSICS = listOf(1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    private val intrinsics = ResearchIntrinsics(3.0, 3.0, 2.0, 2.0, WIDTH, HEIGHT)

    fun rgbGeometry(mirrored: Boolean = false, orientation: ResearchOrientation = ResearchOrientation.RIGHT) =
        ResearchRgbGeometry(WIDTH, HEIGHT, intrinsics, orientation, mirrored, ResearchCrop(0, 0, WIDTH, HEIGHT))

    /** YCbCr 4:2:0 biplanar frame, like ARKit's `capturedImage`, with a frame-dependent ramp. */
    fun rgbFrame(
        seq: Int,
        captureNs: Long = BASE_NS + seq * RGB_PERIOD_NS,
        observation: ResearchArkitObservation = trackedObservation(seq),
        mirrored: Boolean = false,
        chromaWidth: Int = WIDTH / 2,
    ): ResearchRgbFrameInput {
        val luma = ResearchPlane(WIDTH, HEIGHT, 1, WIDTH, (WIDTH * HEIGHT).toLong())
        val chroma =
            ResearchPlane(chromaWidth, HEIGHT / 2, 2, chromaWidth * 2, (chromaWidth * 2 * (HEIGHT / 2)).toLong())
        val meta = ResearchRgbFrameMeta(
            frameSeq = seq.toLong(),
            analysisFrameSeq = seq,
            captureNs = captureNs,
            submissionNs = captureNs + 2_000_000L + seq * 1_000L,
            anchorNs = if (observation.anchorPresent) captureNs else null,
            pixelFormat = ResearchRgbPixelFormat.YCBCR_420_BIPLANAR_FULL_RANGE,
            planes = listOf(luma, chroma),
            geometry = rgbGeometry(mirrored),
            observation = observation,
        )
        return ResearchRgbFrameInput(
            meta,
            listOf(
                ByteArray(luma.byteLength.toInt()) { (seq * 13 + it).toByte() },
                ByteArray(chroma.byteLength.toInt()) { (seq * 7 + it * 3).toByte() },
            ),
        )
    }

    fun trackedObservation(seq: Int) = ResearchArkitObservation(
        anchorPresent = true,
        isTracked = true,
        coefficients = mapOf("jawOpen" to (seq % 10) / 10f, "cheekPuff" to 0.25f),
    )

    /** 2x2 FLOAT32 metric depth registered to RGB; [validMask] marks which samples are meaningful. */
    fun depthFrame(
        seq: Int,
        captureNs: Long = BASE_NS + seq * DEPTH_PERIOD_NS,
        mirrored: Boolean = false,
        registration: ResearchDepthRegistration = ResearchDepthRegistration.REGISTERED_TO_RGB,
        calibration: ResearchDepthCalibration? = depthCalibration(withExtrinsics = false),
        samples: FloatArray = floatArrayOf(0.4f, 0.41f, Float.NaN, 0.43f),
        validMask: ByteArray = byteArrayOf(1, 1, 0, 1),
    ): ResearchDepthFrameInput {
        val meta = ResearchDepthFrameMeta(
            depthSeq = seq.toLong(),
            captureNs = captureNs,
            width = DEPTH_SIDE,
            height = DEPTH_SIDE,
            kind = ResearchDepthKind.DEPTH_METERS,
            sampleType = ResearchDepthSampleType.FLOAT32,
            bytesPerRow = DEPTH_SIDE * 4,
            orientation = ResearchOrientation.RIGHT,
            mirrored = mirrored,
            registration = registration,
            calibration = calibration,
            filtered = false,
            accuracy = ResearchDepthAccuracy.ABSOLUTE,
            quality = ResearchDepthQuality.HIGH,
            confidenceLevels = null,
        )
        return ResearchDepthFrameInput(meta, float32LittleEndian(samples), validMask, null)
    }

    fun depthCalibration(withExtrinsics: Boolean) = ResearchDepthCalibration(
        intrinsics = ResearchIntrinsics(1.5, 1.5, 1.0, 1.0, DEPTH_SIDE, DEPTH_SIDE),
        extrinsicsToRgbRowMajor3x4 = if (withExtrinsics) IDENTITY_EXTRINSICS else null,
        lensDistortionCenterX = null,
        lensDistortionCenterY = null,
        lensDistortionLookupTableSha256 = null,
    )

    fun float32LittleEndian(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 4)
        samples.forEachIndexed { index, sample ->
            val bits = sample.toRawBits()
            for (shift in 0 until 4) bytes[index * 4 + shift] = (bits ushr (shift * 8)).toByte()
        }
        return bytes
    }

    /** Records [rgbCount] RGB frames at 30 fps and [depthCount] depth frames at 15 fps, then publishes. */
    fun publishTake(
        store: InMemoryResearchTakeStore,
        rgbCount: Int = 6,
        depthCount: Int = 3,
        depthShiftNs: Long = 0L,
        depthMirrored: Boolean = false,
        registration: ResearchDepthRegistration = ResearchDepthRegistration.REGISTERED_TO_RGB,
        observations: (Int) -> ResearchArkitObservation = ::trackedObservation,
    ): ResearchRgbdManifest {
        val recorder = recorder(store)
        repeat(rgbCount) { recorder.acceptRgb(EPOCH, rgbFrame(it, observation = observations(it))) }
        repeat(depthCount) {
            recorder.acceptDepth(
                EPOCH,
                depthFrame(
                    it,
                    captureNs = BASE_NS + it * DEPTH_PERIOD_NS + depthShiftNs,
                    mirrored = depthMirrored,
                    registration = registration,
                    calibration = depthCalibration(registration != ResearchDepthRegistration.REGISTERED_TO_RGB),
                ),
            )
        }
        return recorder.finish(COEFFICIENT_TAKE_SHA)
    }

    fun openTake(store: InMemoryResearchTakeStore): ResearchRgbdTake {
        val result = reader(store).open(TAKE_ID, authorizationBytes(), expectation())
        return (result as? ResearchOpenResult.Opened)?.take ?: error("expected an opened take, got $result")
    }
}
