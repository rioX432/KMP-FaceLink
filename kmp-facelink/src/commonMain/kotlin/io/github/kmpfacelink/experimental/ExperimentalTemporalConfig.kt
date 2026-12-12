package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.SmoothingConfig

@ExperimentalFaceLinkApi
public enum class ExperimentalTemporalAlgorithm { NONE, LEGACY_ONE_EURO, LEGACY_CATEGORY_AWARE }

/**
 * One Euro uses [oneEuro], including prediction. Category-aware smoothing uses the cutoffs and
 * beta in [categories]. Legacy filters keep their original gap behavior.
 */
@ExperimentalFaceLinkApi
public class ExperimentalTemporalConfig(
    public val algorithm: ExperimentalTemporalAlgorithm,
    public val oneEuro: SmoothingConfig.OneEuro = SmoothingConfig.OneEuro(),
    public val categories: SmoothingConfig.CategoryAware = SmoothingConfig.CategoryAware(),
    public val resetGapMs: Long = DEFAULT_RESET_GAP_MS,
) {
    init {
        if (algorithm != ExperimentalTemporalAlgorithm.NONE) {
            require(resetGapMs > 0L) { "resetGapMs must be positive" }
        }
        when (algorithm) {
            ExperimentalTemporalAlgorithm.NONE -> Unit
            ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO -> {
                oneEuro.requireFiniteCutoffsAndBeta()
                require(oneEuro.predictionMs.isFinite()) { "predictionMs must be finite" }
            }
            ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE -> listOf(
                categories.mouthConfig,
                categories.eyeConfig,
                categories.browConfig,
                categories.cheekConfig,
                categories.jawConfig,
                categories.otherConfig,
            ).forEach { it.requireFiniteCutoffsAndBeta() }
        }
    }
}

private const val DEFAULT_RESET_GAP_MS = 250L

private fun SmoothingConfig.OneEuro.requireFiniteCutoffsAndBeta() {
    require(minCutoff.isFinite() && dCutoff.isFinite() && beta.isFinite()) {
        "minCutoff, dCutoff, and beta must be finite"
    }
}
