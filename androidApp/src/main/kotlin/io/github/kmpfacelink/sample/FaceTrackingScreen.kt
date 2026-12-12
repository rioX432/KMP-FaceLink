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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
    // The diagnostic tracker is created once per entry and released with its session, outliving this composition
    // only long enough to finish an asynchronous stop.
    val diagnostic = remember {
        // Raw lane: no smoothing, no enhancer, no session calibration, so frames pass the strict raw-input guard.
        val tracker = createFaceTracker(
            platformContext = PlatformContext(activity, activity),
            config = FaceTrackerConfig(
                smoothingConfig = SmoothingConfig.None,
                calibrationConfig = CalibrationConfig(enabled = false),
            ),
        )
        val session = ExperimentalSampleSession(
            scope = activity.lifecycleScope,
            frames = tracker.trackingData,
            startSource = { tracker.start() },
            stopSource = { tracker.stop() },
            releaseSource = { tracker.release() },
        )
        tracker to session
    }
    val (tracker, session) = diagnostic

    DisposableEffect(session) {
        onDispose { activity.lifecycleScope.launch { session.release() } }
    }
    LaunchedEffect(Unit) {
        onStopNormal()
        // Only one tracker may own the camera.
        normalTracker.state.first { it != TrackingState.TRACKING && it != TrackingState.STARTING }
        session.start()
    }
    ExperimentalDiagnosticScreen(
        faceTracker = tracker,
        session = session,
        onExit = onExit,
    )
}
