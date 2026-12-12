package io.github.kmpfacelink.capture

// The implementation moved to core (io.github.kmpfacelink.calibration). These aliases keep capture
// source compatible only; capture is unpublished, so binary compatibility is not promised.
// Merge note: PR #1014 adds same-named classes in this package; resolve by keeping these aliases.

@Deprecated(
    "Moved to io.github.kmpfacelink.calibration",
    ReplaceWith("PersonalFaceCalibrationContext", "io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext"),
)
public typealias PersonalFaceCalibrationContext = io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext

@Deprecated(
    "Moved to io.github.kmpfacelink.calibration",
    ReplaceWith("PersonalFaceCalibrationSource", "io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource"),
)
public typealias PersonalFaceCalibrationSource = io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource

@Deprecated(
    "Moved to io.github.kmpfacelink.calibration",
    ReplaceWith("PersonalFaceCalibration", "io.github.kmpfacelink.calibration.PersonalFaceCalibration"),
)
public typealias PersonalFaceCalibration = io.github.kmpfacelink.calibration.PersonalFaceCalibration
