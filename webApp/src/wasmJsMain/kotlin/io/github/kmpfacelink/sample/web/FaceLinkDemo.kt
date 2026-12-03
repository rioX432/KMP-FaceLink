package io.github.kmpfacelink.sample.web

import io.github.kmpfacelink.api.PlatformContext
import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.api.createFaceTracker
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.InferenceDelegate
import io.github.kmpfacelink.model.PerformanceConfig
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val PERCENT = 100

fun main() {
    val scope = MainScope()
    val tracker = createFaceTracker(
        PlatformContext(),
        FaceTrackerConfig(
            modelAssetPath = "./vendor/face_landmarker.task",
            performanceConfig = PerformanceConfig(inferenceDelegate = InferenceDelegate.CPU),
        ),
    )
    onClick("start") { scope.launch { tracker.start() } }
    onClick("stop") { scope.launch { tracker.stop() } }
    onPageHide { persisted ->
        if (persisted) {
            scope.launch { tracker.stop() }
        } else {
            tracker.release()
            scope.cancel()
        }
    }
    scope.launch {
        tracker.state.collect { state ->
            val active = state == TrackingState.STARTING || state == TrackingState.TRACKING
            setDisabled("start", active)
            setDisabled("stop", !active)
            setText(
                "status",
                when (state) {
                    TrackingState.IDLE, TrackingState.STOPPED -> "Camera off"
                    TrackingState.STARTING -> "Starting camera…"
                    TrackingState.TRACKING -> "Camera on"
                    TrackingState.ERROR -> tracker.errorMessage.value ?: "Could not start tracking"
                    TrackingState.RELEASED -> "Tracker released"
                },
            )
        }
    }
    scope.launch {
        tracker.trackingData.collect { frame ->
            setText("observation", if (frame.isTracking) "Face detected" else "No face detected")
            setText("input-size", if (frame.isTracking) "${frame.sourceImageWidth} × ${frame.sourceImageHeight} px" else "—")
            listOf(BlendShape.EYE_BLINK_LEFT, BlendShape.EYE_BLINK_RIGHT, BlendShape.JAW_OPEN).forEach { shape ->
                val percent = frame.blendShapes[shape]?.let { (it * PERCENT).roundToInt() }
                setText(shape.arKitName, percent?.let { "$it%" } ?: "—")
            }
        }
    }
}

private fun setText(id: String, value: String): Unit =
    js("{ document.getElementById(id).textContent = value; }")

private fun setDisabled(id: String, value: Boolean): Unit =
    js("{ document.getElementById(id).disabled = value; }")

private fun onClick(id: String, callback: () -> Unit): Unit =
    js("{ document.getElementById(id).addEventListener('click', () => callback()); }")

private fun onPageHide(callback: (Boolean) -> Unit): Unit =
    js("{ window.addEventListener('pagehide', event => callback(event.persisted)); }")
