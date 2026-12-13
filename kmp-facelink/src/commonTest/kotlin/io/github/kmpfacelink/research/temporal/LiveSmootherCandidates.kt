package io.github.kmpfacelink.research.temporal

import io.github.kmpfacelink.experimental.TimestampAwareOneEuro
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.util.createFaceSmoother

/** One channel of a live smoother, driven frame by frame. */
internal interface ScalarLane {
    fun step(value: Double, timestampMs: Long): Double

    fun reset()
}

/**
 * A configured live smoother: [family] names the algorithm, [setting] the swept parameter value,
 * and [create] builds a fresh lane for one blend-shape channel (the channel decides the category
 * the category-aware filters use).
 */
internal class LiveSmootherCandidate(
    val family: String,
    val setting: String,
    val isDefault: Boolean,
    val create: (BlendShape) -> ScalarLane,
)

/**
 * Every live face smoother the SDK can run, built through the same factories production uses.
 *
 * [defaults] holds one candidate per family at its shipped default; [sweeps] adds the parameter
 * grids the benchmark searches when it matches candidates on lag or jitter. Grids are illustrative
 * coverage of each family's useful range, not tuned optima.
 */
internal object LiveSmootherCandidates {
    const val NONE = "None"
    const val EMA = "EMA"
    const val ONE_EURO = "One Euro"
    const val CATEGORY_AWARE = "Category-aware One Euro"
    const val KALMAN = "Kalman"
    const val NEURO = "Neuro default (EWA)"
    const val TIMESTAMP_ONE_EURO = "Timestamp-aware One Euro stage"

    private val defaultEma = SmoothingConfig.Ema()
    private val defaultOneEuro = SmoothingConfig.OneEuro()
    private val defaultCategories = SmoothingConfig.CategoryAware()
    private val defaultKalman = SmoothingConfig.Kalman()
    private val defaultNeuro = SmoothingConfig.NeuroPredictive()

    fun defaults(): List<LiveSmootherCandidate> = listOf(
        legacy(NONE, "-", SmoothingConfig.None, isDefault = true),
        legacy(EMA, "alpha=${defaultEma.alpha}", defaultEma, isDefault = true),
        legacy(ONE_EURO, "minCutoff=${defaultOneEuro.minCutoff}", defaultOneEuro, isDefault = true),
        legacy(CATEGORY_AWARE, "scale=1.0", defaultCategories, isDefault = true),
        legacy(KALMAN, "R=${defaultKalman.measurementNoise}", defaultKalman, isDefault = true),
        legacy(NEURO, "window=${defaultNeuro.windowSize}", defaultNeuro, isDefault = true),
        timestamp("scale=1.0", defaultCategories, isDefault = true),
    )

    /** Live configurations that extrapolate past the latest sample; still causal, so still checked. */
    fun predictive(): List<LiveSmootherCandidate> = listOf(
        legacy(ONE_EURO, "predictionMs=$PREDICTION_MS", SmoothingConfig.OneEuro(predictionMs = PREDICTION_MS), false),
        legacy(
            KALMAN,
            "predictionFrames=$PREDICTION_FRAMES",
            SmoothingConfig.Kalman(predictionFrames = PREDICTION_FRAMES),
            false
        ),
    )

    fun sweeps(): List<LiveSmootherCandidate> = buildList {
        add(legacy(NONE, "-", SmoothingConfig.None, isDefault = true))
        EMA_ALPHAS.forEach { add(legacy(EMA, "alpha=$it", SmoothingConfig.Ema(it), it == defaultEma.alpha)) }
        ONE_EURO_CUTOFFS.forEach {
            add(
                legacy(
                    ONE_EURO,
                    "minCutoff=$it",
                    SmoothingConfig.OneEuro(minCutoff = it),
                    it == defaultOneEuro.minCutoff
                )
            )
        }
        CUTOFF_SCALES.forEach { add(legacy(CATEGORY_AWARE, "scale=$it", scaled(it), it == 1f)) }
        KALMAN_MEASUREMENT_NOISE.forEach {
            add(
                legacy(
                    KALMAN,
                    "R=$it",
                    SmoothingConfig.Kalman(measurementNoise = it),
                    it == defaultKalman.measurementNoise
                )
            )
        }
        NEURO_WINDOWS.forEach {
            add(legacy(NEURO, "window=$it", SmoothingConfig.NeuroPredictive(it), it == defaultNeuro.windowSize))
        }
        CUTOFF_SCALES.forEach { add(timestamp("scale=$it", scaled(it), it == 1f)) }
    }

    private fun legacy(family: String, setting: String, config: SmoothingConfig, isDefault: Boolean) =
        LiveSmootherCandidate(family, setting, isDefault) { shape ->
            val smoother = config.createFaceSmoother()
            object : ScalarLane {
                override fun step(value: Double, timestampMs: Long): Double {
                    val output = smoother?.smooth(mapOf(shape to value.toFloat()), timestampMs) ?: return value
                    return output.getValue(shape).toDouble()
                }

                override fun reset() {
                    smoother?.reset()
                }
            }
        }

    private fun timestamp(setting: String, config: SmoothingConfig.CategoryAware, isDefault: Boolean) =
        LiveSmootherCandidate(TIMESTAMP_ONE_EURO, setting, isDefault) { shape ->
            val filter = TimestampAwareOneEuro(config)
            object : ScalarLane {
                override fun step(value: Double, timestampMs: Long): Double =
                    filter.smooth(mapOf(shape to value.toFloat()), timestampMs).getValue(shape).toDouble()

                override fun reset() {
                    filter.reset()
                }
            }
        }

    private fun scaled(scale: Float): SmoothingConfig.CategoryAware {
        fun SmoothingConfig.OneEuro.scaled() = copy(minCutoff = minCutoff * scale)
        return SmoothingConfig.CategoryAware(
            mouthConfig = defaultCategories.mouthConfig.scaled(),
            eyeConfig = defaultCategories.eyeConfig.scaled(),
            browConfig = defaultCategories.browConfig.scaled(),
            cheekConfig = defaultCategories.cheekConfig.scaled(),
            jawConfig = defaultCategories.jawConfig.scaled(),
            otherConfig = defaultCategories.otherConfig.scaled(),
        )
    }

    private const val PREDICTION_MS = 33f
    private const val PREDICTION_FRAMES = 1
    private val EMA_ALPHAS = listOf(0.05f, 0.1f, 0.15f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f)
    private val ONE_EURO_CUTOFFS = listOf(0.1f, 0.25f, 0.5f, 1.0f, 1.5f, 2f, 3f, 4f, 6f, 8f, 12f, 20f)
    private val CUTOFF_SCALES = listOf(0.05f, 0.1f, 0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f, 8f)
    private val KALMAN_MEASUREMENT_NOISE = listOf(0.0003f, 0.001f, 0.003f, 0.01f, 0.03f, 0.1f, 0.3f, 1f, 3f)

    // The default weight builder only supports inputSize <= its hidden width (32), i.e. window <= 31.
    private val NEURO_WINDOWS = listOf(2, 3, 4, 6, 8, 12, 16, 24)
}
