package io.github.kmpfacelink.sample

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import io.github.kmpfacelink.api.FaceTracker
import io.github.kmpfacelink.api.PlatformContext
import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.api.createFaceTracker
import io.github.kmpfacelink.model.CalibrationConfig
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.sample.experimental.ExperimentalDiagnosticScreen
import io.github.kmpfacelink.sample.experimental.ExperimentalSampleSession
import io.github.kmpfacelink.sample.experimental.asDiagnosticSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import io.github.kmpfacelink.sample.ui.FaceTrackingScreen as SharedFaceTrackingScreen

/**
 * Android face tracking screen that delegates to the shared CMP implementation.
 *
 * The experimental diagnostic route is reached only through an explicit button; the normal sample is unchanged.
 */
@Composable
internal fun FaceTrackingScreen(
    faceTracker: FaceTracker,
    trackingDataState: MutableStateFlow<FaceTrackingData?>,
    initialSmoothingConfig: SmoothingConfig,
    onModeChange: (TrackingMode) -> Unit,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
) {
    var diagnostics by remember { mutableStateOf(false) }
    if (diagnostics) {
        DiagnosticRoute(
            normalTracker = faceTracker,
            onStopNormal = onStopClick,
            onExit = { diagnostics = false },
        )
        return
    }
    SharedFaceTrackingScreen(
        faceTracker = faceTracker,
        trackingDataState = trackingDataState,
        initialSmoothingConfig = initialSmoothingConfig,
        onModeChange = { sharedMode -> onModeChange(sharedMode.toLocal()) },
        onStartClick = onStartClick,
        onStopClick = onStopClick,
        onExperimentalClick = { diagnostics = true },
    )
}

@Composable
private fun DiagnosticRoute(normalTracker: FaceTracker, onStopNormal: () -> Unit, onExit: () -> Unit) {
    val activity = LocalContext.current as ComponentActivity
    // Each Start creates a raw tracker and each Stop releases it; the session owns that lifecycle.
    val session = remember {
        ExperimentalSampleSession(
            scope = activity.lifecycleScope,
            createSource = {
                // Raw lane: no smoothing, no enhancer, no session calibration, so frames pass the raw-input guard.
                createFaceTracker(
                    platformContext = PlatformContext(activity, activity),
                    config = FaceTrackerConfig(
                        smoothingConfig = SmoothingConfig.None,
                        calibrationConfig = CalibrationConfig(enabled = false),
                    ),
                ).asDiagnosticSource()
            },
        )
    }

    // close() is synchronous: a launched release would never run once the lifecycle scope is cancelled.
    DisposableEffect(session) {
        onDispose { session.close() }
    }
    LaunchedEffect(Unit) {
        onStopNormal()
        // Only one tracker may own the camera.
        normalTracker.state.first { it != TrackingState.TRACKING && it != TrackingState.STARTING }
        session.start()
    }
    ExperimentalDiagnosticScreen(
        session = session,
        onExit = onExit,
    )
}
