package io.github.kmpfacelink.sample

import io.github.kmpfacelink.api.FaceTracker
import io.github.kmpfacelink.recording.TrackingRecorder
import io.github.kmpfacelink.recording.TrackingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Holds the in-memory recorder and the face data collection job for RecordingTrackingScreen.
 */
internal class RecordingTrackingStateHolder(private val scope: CoroutineScope) {
    private val recorder = TrackingRecorder()
    private var recordingJob: Job? = null

    fun startTracking(faceTracker: FaceTracker) {
        recordingJob = scope.launch {
            faceTracker.trackingData.collect { data ->
                if (recorder.isRecording) recorder.record(data)
            }
        }
    }

    fun stopTracking() {
        recordingJob?.cancel()
    }

    suspend fun toggleRecording(
        isRecording: Boolean,
        onRecordingChange: (Boolean) -> Unit,
        onSessionChange: (TrackingSession?) -> Unit,
    ) {
        if (isRecording) {
            onSessionChange(recorder.stop())
            onRecordingChange(false)
        } else {
            recorder.start()
            onRecordingChange(true)
            onSessionChange(null)
        }
    }

    fun release() {
        recordingJob?.cancel()
    }
}
