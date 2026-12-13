package io.github.kmpfacelink.capture.app

import io.github.kmpfacelink.capture.CaptureFailureCategory
import io.github.kmpfacelink.capture.CaptureStudyProtocol
import io.github.kmpfacelink.capture.captureFailure

// Developer launch values for the coefficient-only threshold-calibration plan.
internal const val THRESHOLD_CALIBRATION_INTENT_VALUE: String = "threshold_calibration_coefficient_11_v1"

/** 1-based day and session of a repeated calibration schedule, given by the operator per launch. */
internal const val CALIBRATION_DAY_INTENT_EXTRA: String = "calibration_day"
internal const val CALIBRATION_SESSION_INTENT_EXTRA: String = "calibration_session"

/**
 * The calibration protocol records which day and session of the schedule a run is, so a launch
 * without both (absent extras read as 0) fails closed before the camera opens. Other protocols
 * ignore the extras.
 */
internal fun requireCalibrationSchedule(protocol: CaptureStudyProtocol, day: Int, session: Int) {
    if (protocol.id == CaptureStudyProtocol.THRESHOLD_CALIBRATION_ID && (day < 1 || session < 1)) {
        throw captureFailure(CaptureFailureCategory.CONFIGURATION)
    }
}
