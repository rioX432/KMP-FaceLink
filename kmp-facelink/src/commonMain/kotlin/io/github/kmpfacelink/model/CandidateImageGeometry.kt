package io.github.kmpfacelink.model

import io.github.kmpfacelink.ExperimentalFaceLinkApi

/** Pixel dimensions of a candidate input with image geometry. */
@ExperimentalFaceLinkApi
public data class CandidateImageGeometry(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0) { "width must be positive" }
        require(height > 0) { "height must be positive" }
    }
}
