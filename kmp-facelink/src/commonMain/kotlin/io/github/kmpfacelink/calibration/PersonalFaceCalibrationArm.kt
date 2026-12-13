package io.github.kmpfacelink.calibration

import kotlin.math.pow

/**
 * One separately identified personal-calibration comparison arm: how the profile is enrolled and how a calibrated
 * linear value is mapped. Each arm carries its own producer id and implementation revision, so receipts from
 * different arms can never be confused.
 *
 * [DEFAULT] is the existing neutral+activation linear arm; its producer ids and revision are unchanged. The other
 * arms are internal comparison candidates for controlled replay only. They are not reachable through the public
 * [PersonalFaceCalibration.fit], and none of them is assumed better than the default.
 */
internal data class PersonalFaceCalibrationArm(
    val enrollment: Enrollment,
    val mapping: Mapping,
) {
    /** How the profile range is enrolled. */
    enum class Enrollment(internal val tag: String?) {
        /** Explicit neutral take plus a per-channel activation take (the existing arm). */
        NEUTRAL_AND_ACTIVATION(null),

        /**
         * Only the first [NEUTRAL_ONLY_WINDOW_MS] of the neutral take. Without an activation take the person's
         * maximum stays unknown, so the upper anchor is the estimator's own declared maximum of 1. Sources without a
         * declared maximum (MediaPipe aperture geometry) yield no profile.
         */
        NEUTRAL_ONLY("neutral-only"),
    }

    /** How a value already normalized to 0..1 between baseline and the upper anchor is mapped. */
    sealed class Mapping {
        internal abstract val tag: String?
        internal abstract val revisionName: String

        internal abstract fun apply(normalized: Float): Float

        /** Identity: the existing linear normalization, returned unchanged. */
        data object Linear : Mapping() {
            override val tag: String? = null
            override val revisionName: String = "linear"

            override fun apply(normalized: Float): Float = normalized
        }

        /**
         * `y = x ^ (exponentPermille / 1000)` on the clamped linear value. Any positive exponent is monotonic
         * non-decreasing and keeps 0 at 0 and 1 at 1. The exponent is a caller-chosen comparison parameter and is
         * part of the producer id; no value is preferred here.
         */
        data class PowerCurve(val exponentPermille: Int) : Mapping() {
            init {
                require(exponentPermille in 1..MAX_EXPONENT_PERMILLE) {
                    "exponentPermille must be in 1..$MAX_EXPONENT_PERMILLE"
                }
            }

            private val exponent: Float = exponentPermille / PERMILLE

            override val tag: String = "power-e$exponentPermille"
            override val revisionName: String = "power"

            override fun apply(normalized: Float): Float = normalized.pow(exponent)
        }
    }

    /** The producer-id prefix before `:<source>:<channel>`; the default arm keeps `personal-calibration`. */
    val producerPrefix: String
        get() = listOfNotNull(PRODUCER_STEM, enrollment.tag, mapping.tag).joinToString("-")

    /** The implementation revision; the default arm keeps `personal-calibration-linear/v1`. */
    val implementationRevision: String
        get() = listOfNotNull(PRODUCER_STEM, enrollment.tag, mapping.revisionName).joinToString("-") + REVISION_SUFFIX

    companion object {
        /** The existing arm: neutral+activation enrollment with linear mapping. */
        val DEFAULT: PersonalFaceCalibrationArm =
            PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, Mapping.Linear)

        /** Length of the short neutral-only enrollment window, after the first neutral frame (exclusive end). */
        const val NEUTRAL_ONLY_WINDOW_MS: Long = 1_000L

        /** Largest accepted power-curve exponent, 10, in thousandths. */
        const val MAX_EXPONENT_PERMILLE: Int = 10_000

        private const val PERMILLE = 1_000f
        private const val PRODUCER_STEM = "personal-calibration"
        private const val REVISION_SUFFIX = "/v1"
    }
}
