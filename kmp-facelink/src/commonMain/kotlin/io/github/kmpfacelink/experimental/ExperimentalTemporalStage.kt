@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.util.createFaceSmoother

internal class ExperimentalTemporalStage(config: ExperimentalTemporalConfig) {
    private val smoother = when (config.algorithm) {
        ExperimentalTemporalAlgorithm.NONE -> null
        ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO -> config.oneEuro.createFaceSmoother()
        ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE -> config.categories.createFaceSmoother()
    }

    val algorithmId: String = when (config.algorithm) {
        ExperimentalTemporalAlgorithm.NONE -> "none/v1"
        ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO -> "kotlin-one-euro-legacy/f6c4d084"
        ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE -> "kotlin-category-aware-legacy/f6c4d084"
    }

    fun apply(selected: BlendShapeData, timestampMs: Long): BlendShapeData =
        smoother?.smooth(selected, timestampMs) ?: selected

    fun reset() {
        smoother?.reset()
    }
}
