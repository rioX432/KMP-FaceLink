@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.util.createFaceSmoother

internal class ExperimentalTemporalStage(config: ExperimentalTemporalConfig) {
    private val timestampFilter = if (config.algorithm == ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1) {
        TimestampAwareOneEuro(config.categories, config.resetGapMs)
    } else {
        null
    }

    private val smoother = when (config.algorithm) {
        ExperimentalTemporalAlgorithm.NONE -> null
        ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO -> config.oneEuro.createFaceSmoother()
        ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE -> config.categories.createFaceSmoother()
        ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1 -> null
    }

    val algorithmId: String = when (config.algorithm) {
        ExperimentalTemporalAlgorithm.NONE -> "none/v1"
        ExperimentalTemporalAlgorithm.LEGACY_ONE_EURO -> "kotlin-one-euro-legacy/f6c4d084"
        ExperimentalTemporalAlgorithm.LEGACY_CATEGORY_AWARE -> "kotlin-category-aware-legacy/f6c4d084"
        ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1 -> TIMESTAMP_CATEGORY_V1_ID
    }

    fun apply(selected: BlendShapeData, timestampMs: Long): BlendShapeData =
        timestampFilter?.smooth(selected, timestampMs) ?: smoother?.smooth(selected, timestampMs) ?: selected

    fun reset() {
        smoother?.reset()
        timestampFilter?.reset()
    }

    private companion object {
        const val TIMESTAMP_CATEGORY_V1_ID = "kotlin-timestamp-category-one-euro/v1"
    }
}
