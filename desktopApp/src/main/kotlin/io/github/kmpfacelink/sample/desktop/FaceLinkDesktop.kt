package io.github.kmpfacelink.sample.desktop

import io.github.kmpfacelink.api.PlatformContext
import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.api.createFaceTracker
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val OBSERVATION_WINDOW_MS = 10_000L

fun main(args: Array<String>) {
    if (args.isEmpty() || args.contentEquals(arrayOf("--help"))) {
        println("Use --camera to run the default webcam for 10 seconds and print frame counts.")
        return
    }
    require(args.contentEquals(arrayOf("--camera"))) { "Usage: --help or --camera" }
    runBlocking { observeCamera() }
}

private suspend fun observeCamera() = coroutineScope {
    val tracker = createFaceTracker(PlatformContext())
    var detectedFrames = 0
    var noFaceFrames = 0
    val collector = launch(start = CoroutineStart.UNDISPATCHED) {
        tracker.trackingData.collect { frame ->
            if (frame.isTracking) detectedFrames++ else noFaceFrames++
        }
    }
    try {
        tracker.start()
        val started = withTimeoutOrNull(OBSERVATION_WINDOW_MS) {
            tracker.state.first { it == TrackingState.TRACKING || it == TrackingState.ERROR }
        }
        check(started == TrackingState.TRACKING) { tracker.errorMessage.value ?: "Camera did not start" }
        withTimeoutOrNull(OBSERVATION_WINDOW_MS) {
            tracker.state.first { it != TrackingState.TRACKING }
        }
        check(tracker.state.value != TrackingState.ERROR) { tracker.errorMessage.value ?: "Tracking failed" }
    } finally {
        withContext(NonCancellable) {
            collector.cancelAndJoin()
            try {
                tracker.stop()
            } finally {
                tracker.release()
            }
        }
    }
    println("Tracking observations: $detectedFrames detected, $noFaceFrames without a face")
}
