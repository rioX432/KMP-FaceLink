package io.github.kmpfacelink.capture

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Non-biometric device facts for one take. */
@Serializable
internal data class CaptureDeviceRecord(
    val manufacturer: String,
    val model: String,
    val osName: String,
    val osVersion: String,
) {
    init {
        require(listOf(manufacturer, model, osName, osVersion).all { it.isNotBlank() }) {
            "device fields must not be blank; use \"unknown\" for an unavailable value"
        }
    }
}

/** Which camera produced the take. A null [cameraId] means the platform path does not record one. */
@Serializable
internal data class CaptureCameraRecord(
    val facing: String,
    val cameraId: String?,
) {
    init {
        require(facing in FACINGS) { "unknown camera facing" }
        require(cameraId == null || cameraId.isNotBlank()) { "camera id must be null or non-blank" }
    }

    companion object {
        const val FRONT: String = "FRONT"
        const val BACK: String = "BACK"
        private val FACINGS = setOf(FRONT, BACK)
    }
}

/** Operator-given position of a run in a repeated calibration schedule, both 1-based. */
@Serializable
internal data class CalibrationSessionIndex(
    val dayIndex: Int,
    val sessionIndex: Int,
) {
    init {
        require(dayIndex >= 1) { "calibration day index is 1-based" }
        require(sessionIndex >= 1) { "calibration session index is 1-based" }
    }

    /**
     * Capture root of this day and session. Each repetition gets its own root, so it is its own
     * study run with all 11 slots open, it resumes in place after an interruption, and opening it
     * never rotates the active run of another protocol's root.
     */
    val captureRootName: String get() = "capture-calibration-d$dayIndex-s$sessionIndex"
}

/** Count, minimum, upper median and maximum of a scalar; the statistics are null without samples. */
@Serializable
internal data class ScalarSummary(
    val samples: Int,
    val min: Double?,
    val median: Double?,
    val max: Double?,
) {
    companion object {
        fun of(values: List<Float>): ScalarSummary {
            val finite = values.filter { it.isFinite() }.sorted()
            if (finite.isEmpty()) return ScalarSummary(0, null, null, null)
            return ScalarSummary(
                samples = finite.size,
                min = finite.first().toDouble(),
                median = finite[finite.size / 2].toDouble(),
                max = finite.last().toDouble(),
            )
        }
    }
}

/** What the added pre-capture checks reported on the frame the take started from. */
@Serializable
internal data class StartGateRecord(
    val framingPolicyId: String,
    val frontal: Boolean?,
    val sharp: Boolean?,
    val laplacianVariance: Float?,
    val sharpnessObserved: Boolean,
)

/**
 * Versioned per-take condition record written beside `take.json` for protocols with a take
 * quality policy.
 *
 * It is a separate file so the take manifest schema, its goldens and its readers stay unchanged.
 * [takeManifestSha256] is the SHA-256 of the exact `take.json` bytes published with it, so a
 * sidecar cannot be attached to another take; everything [CaptureCondition] records (model hash,
 * resolution, delegate, running mode, mirroring, provenance) is read from that manifest rather
 * than copied here.
 */
@Serializable
internal data class TakeConditionSidecar(
    val schema: String,
    val takeId: String,
    val takeManifestSha256: String,
    val protocolId: String,
    val runId: String,
    val calibrationSession: CalibrationSessionIndex,
    val device: CaptureDeviceRecord,
    val camera: CaptureCameraRecord,
    val startGate: StartGateRecord,
    val scoredLuma: ScalarSummary,
    val quality: TakeQualityReport,
) {
    init {
        require(schema == SCHEMA) { "unsupported take condition schema" }
        require(takeId.isNotBlank() && protocolId.isNotBlank() && runId.isNotBlank()) {
            "take, protocol and run identities are required"
        }
        require(SHA256_HEX.matches(takeManifestSha256)) { "take manifest digest must be lowercase SHA-256" }
    }

    /** True when this sidecar was written for the manifest whose bytes hash to [manifestSha256]. */
    fun isBoundTo(manifestSha256: String): Boolean = takeManifestSha256 == manifestSha256

    companion object {
        const val SCHEMA: String = "facelink-take-condition/1"
        const val FILE_NAME: String = "take-condition.json"
        private val SHA256_HEX = Regex("[0-9a-f]{64}")

        // Unknown keys are refused: a reader that silently drops a field it does not know would
        // misread a newer sidecar as this version.
        private val json = Json { prettyPrint = true }

        fun encode(sidecar: TakeConditionSidecar): String = json.encodeToString(serializer(), sidecar)

        fun decode(text: String): TakeConditionSidecar = json.decodeFromString(serializer(), text)
    }
}

/** Builds the sidecar from the platform's facts; shared so both platforms fill it identically. */
@Suppress("LongParameterList") // Every field is a separate, required fact about the take.
internal fun takeConditionSidecar(
    manifest: TakeManifest,
    takeManifestSha256: String,
    calibrationSession: CalibrationSessionIndex,
    device: CaptureDeviceRecord,
    camera: CaptureCameraRecord,
    startGate: StartGateRecord,
    scoredLuma: List<Float>,
    quality: TakeQualityReport,
): TakeConditionSidecar = TakeConditionSidecar(
    schema = TakeConditionSidecar.SCHEMA,
    takeId = manifest.takeId,
    takeManifestSha256 = takeManifestSha256,
    protocolId = manifest.studyRun.protocolId,
    runId = manifest.studyRun.runId,
    calibrationSession = calibrationSession,
    device = device,
    camera = camera,
    startGate = startGate,
    scoredLuma = ScalarSummary.of(scoredLuma),
    quality = quality,
)
