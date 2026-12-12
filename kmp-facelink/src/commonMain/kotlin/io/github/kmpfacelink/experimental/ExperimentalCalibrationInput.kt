package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue

/**
 * Rebuilds the exact raw candidate input of an accepted packet for personal-calibration enrollment.
 *
 * The estimator values and identity come from the packet's own candidate receipt, never from the selected, trial or
 * published planes, so a profile can only be fitted on raw measurements. Geometry follows the packet's raw frame: a
 * coefficient-only source (no image geometry) yields the coefficient-only form, otherwise the known size and the
 * raw landmarks are carried over. Returns null for rejected and no-face packets, which carry no candidate receipt.
 */
@ExperimentalFaceLinkApi
public fun ExperimentalFacePacket.calibrationInputOrNull(): CandidateObservationInput? {
    val receipt = candidateReceipt?.takeIf { status == ExperimentalPacketStatus.ACCEPTED } ?: return null
    val epoch = raw.contextEpoch ?: return null
    return if (epoch.inputWidth == DimensionValue.NotApplicable && epoch.inputHeight == DimensionValue.NotApplicable) {
        CandidateObservationInput(receipt.identity, receipt.estimator)
    } else {
        CandidateObservationInput(
            receipt.identity,
            receipt.estimator,
            raw.landmarks.orEmpty(),
            raw.sourceImageWidth,
            raw.sourceImageHeight,
        )
    }
}
