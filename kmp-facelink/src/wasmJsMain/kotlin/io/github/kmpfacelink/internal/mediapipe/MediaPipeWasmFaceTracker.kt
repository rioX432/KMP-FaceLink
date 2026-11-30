@file:Suppress("TooManyFunctions")

package io.github.kmpfacelink.internal.mediapipe

import io.github.kmpfacelink.api.FaceTracker
import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.model.CameraFacing
import io.github.kmpfacelink.model.FaceTrackerConfig
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.InferenceDelegate
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackerOperationStatus
import io.github.kmpfacelink.model.filterByActive
import io.github.kmpfacelink.util.FaceLinkLogger
import io.github.kmpfacelink.util.GazeEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.js.JsAny
import kotlin.js.Promise

/**
 * Face tracker for Wasm/JS that uses MediaPipe Tasks Vision FaceLandmarker.
 *
 * Acquires the browser camera via `getUserMedia()`, feeds video frames to
 * MediaPipe's FaceLandmarker running in the browser, and maps the results
 * to [FaceTrackingData] emitted via Kotlin Flow.
 *
 * The host HTML page must set up `globalThis.__faceLinkVision` with the
 * MediaPipe Tasks Vision module before calling [start].
 */
internal class MediaPipeWasmFaceTracker(
    private val config: FaceTrackerConfig,
) : FaceTracker {

    private val mutableTrackingData = MutableSharedFlow<FaceTrackingData>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val trackingData: Flow<FaceTrackingData> = mutableTrackingData.asSharedFlow()

    private val _state = MutableStateFlow(TrackingState.IDLE)
    override val state: StateFlow<TrackingState> = _state.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    override val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private class Session {
        var landmarker: JsFaceLandmarker? = null
        var stream: JsMediaStream? = null
        var cameraEndListener: JsAny? = null
        var video: JsVideoElement? = null
        var job: Job? = null
        var lastVideoTime: Double = -1.0
        var lastInferenceTimeMs: Double = -1.0
    }

    private var session: Session? = null
    private var cameraFacing: CameraFacing = config.cameraFacing

    override suspend fun start() {
        checkNotReleased("start")
        if (_state.value == TrackingState.TRACKING || _state.value == TrackingState.STARTING) return

        val starting = Session()
        session = starting
        _state.value = TrackingState.STARTING
        _errorMessage.value = null

        try {
            initializeAndTrack(starting)
        } catch (cancelled: CancellationException) {
            if (session === starting) stopSession(TrackingState.STOPPED)
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            failSession(starting, "Failed to start face tracking", e)
        }
    }

    private suspend fun initializeAndTrack(starting: Session) {
        val backend = resolveBackend()
        if (session !== starting) return
        val delegate = WebGpuCapability.resolveDelegate(backend)
        FaceLinkLogger.d(TAG, "Initializing FaceLandmarker with delegate=$delegate (backend=$backend)")
        initializeLandmarker(starting, delegate)
        val landmarker = starting.landmarker ?: return

        val facingMode = if (cameraFacing == CameraFacing.FRONT) "user" else "environment"
        awaitResource(starting, getFaceCameraJs(facingMode), ::stopMediaStreamJs) { starting.stream = it }
        val stream = starting.stream ?: return
        starting.cameraEndListener = listenForVideoTrackEndJs(stream) {
            if (!hasLiveVideoTrackJs(stream)) {
                failSession(starting, "Face tracking stopped", IllegalStateException("Camera stream ended"))
            }
        }
        check(hasLiveVideoTrackJs(stream)) { "Camera stream ended" }
        awaitResource(starting, createVideoElementJs(stream), ::removeVideoElementJs) { starting.video = it }
        val video = starting.video ?: return

        _state.value = TrackingState.TRACKING
        starting.job = CoroutineScope(Dispatchers.Default).launch {
            runTrackingLoop(starting, landmarker, video)
        }
    }

    private suspend fun resolveBackend(): GpuBackend = when (config.performanceConfig.inferenceDelegate) {
        InferenceDelegate.CPU -> GpuBackend.NONE
        InferenceDelegate.GPU, InferenceDelegate.AUTO,
        InferenceDelegate.NPU,
        -> WebGpuCapability.detect()
    }

    private suspend fun initializeLandmarker(starting: Session, delegate: String) {
        try {
            awaitLandmarker(starting, delegate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (session !== starting) return
            if (delegate == CPU_DELEGATE) throw e
            FaceLinkLogger.w(TAG, "GPU delegate failed, falling back to CPU", e)
            awaitLandmarker(starting, CPU_DELEGATE)
        }
    }

    private suspend fun awaitLandmarker(starting: Session, delegate: String) {
        val detection = config.detectionConfig
        val promise = createFaceLandmarkerJs(
            modelUrl = config.modelAssetPath,
            maxFaces = detection.maxFaces,
            delegate = delegate,
            minDetectionConfidence = detection.minDetectionConfidence,
            minPresenceConfidence = detection.minPresenceConfidence,
            minTrackingConfidence = detection.minTrackingConfidence,
        )
        awaitResource(starting, promise, ::closeFaceLandmarkerJs) { starting.landmarker = it }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : JsAny> awaitResource(
        starting: Session,
        promise: Promise<JsAny?>,
        dispose: (T) -> Unit,
        install: (T) -> Unit,
    ) {
        // The browser promise can complete after the requesting coroutine has been cancelled.
        val registered = promise.then<JsAny?> { result ->
            val resource = checkNotNull(result) as T
            if (session === starting) install(resource) else dispose(resource)
            result
        }
        awaitJsPromise<JsAny?>(registered)
    }

    private suspend fun runTrackingLoop(
        running: Session,
        lm: JsFaceLandmarker,
        video: JsVideoElement,
    ) {
        try {
            while (session === running) {
                val mediaTime = awaitFaceVideoFrame(video)
                processFrame(running, lm, video, mediaTime)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            failSession(running, "Face tracking stopped", e)
        }
    }

    private fun processFrame(running: Session, lm: JsFaceLandmarker, video: JsVideoElement, videoTime: Double) {
        if (videoTime < 0 || videoTime == running.lastVideoTime) return
        val submissionTimeMs = browserMonotonicTimeMsJs()
        if (submissionTimeMs <= running.lastInferenceTimeMs) return
        running.lastVideoTime = videoTime
        running.lastInferenceTimeMs = submissionTimeMs
        val jsResult = detectForVideoJs(lm, video, submissionTimeMs) ?: return

        @Suppress("UNCHECKED_CAST", "UNCHECKED_CAST_TO_EXTERNAL_INTERFACE")
        val result = jsResult as JsFaceLandmarkerResult
        val faceCount = getResultFaceCountJs(result)
        val timestamp = submissionTimeMs.toLong()

        if (faceCount == 0) {
            mutableTrackingData.tryEmit(FaceTrackingData.notTracking(timestamp))
            return
        }

        emitTrackingData(result, faceCount, video, timestamp)
    }

    private fun emitTrackingData(
        result: JsFaceLandmarkerResult,
        faceCount: Int,
        video: JsVideoElement,
        timestamp: Long,
    ) {
        val faces = buildTrackedFaces(result, faceCount)
        val primary = faces.first()

        val data = FaceTrackingData(
            blendShapes = primary.blendShapes,
            headTransform = primary.headTransform,
            gazeData = primary.gazeData,
            landmarks = primary.landmarks,
            sourceImageWidth = getVideoWidthJs(video),
            sourceImageHeight = getVideoHeightJs(video),
            timestampMs = timestamp,
            isTracking = true,
            faces = faces,
        )
        mutableTrackingData.tryEmit(data)
    }

    private fun buildTrackedFaces(
        result: JsFaceLandmarkerResult,
        faceCount: Int,
    ): List<TrackedFace> = List(faceCount) { i ->
        val rawBlendShapes = WasmResultMapper.extractBlendShapes(result, i)
        TrackedFace(
            faceIndex = i,
            blendShapes = rawBlendShapes.filterByActive(config.activeBlendShapes),
            headTransform = WasmResultMapper.extractHeadTransform(result, i),
            gazeData = GazeEstimator.estimate(rawBlendShapes),
            landmarks = WasmResultMapper.extractLandmarks(result, i),
        )
    }

    override suspend fun stop() {
        if (_state.value == TrackingState.STOPPED || _state.value == TrackingState.RELEASED) return
        stopSession(TrackingState.STOPPED)
    }

    override fun release() {
        if (_state.value == TrackingState.RELEASED) return
        stopSession(TrackingState.RELEASED)
    }

    private fun stopSession(state: TrackingState) {
        val previous = session
        session = null
        previous?.job?.cancel()
        previous?.stream?.let { stream ->
            previous.cameraEndListener?.let { removeVideoTrackEndListenerJs(stream, it) }
            stopMediaStreamJs(stream)
        }
        previous?.video?.let { removeVideoElementJs(it) }
        previous?.landmarker?.let {
            runCatching { closeFaceLandmarkerJs(it) }.onFailure { failure ->
                FaceLinkLogger.w(TAG, "Failed to close FaceLandmarker", failure)
            }
        }
        previous?.stream = null
        previous?.cameraEndListener = null
        previous?.video = null
        previous?.landmarker = null
        mutableTrackingData.tryEmit(FaceTrackingData.notTracking(browserMonotonicTimeMsJs().toLong()))
        _state.value = state
    }

    private fun failSession(failing: Session, message: String, cause: Throwable) {
        if (session !== failing) return
        FaceLinkLogger.e(TAG, message, cause)
        _errorMessage.value = cause.message ?: message
        stopSession(TrackingState.ERROR)
    }

    override fun resetCalibration(): TrackerOperationStatus {
        checkNotReleased("resetCalibration")
        // No calibration state in Wasm tracker yet
        return TrackerOperationStatus.UNSUPPORTED
    }

    override fun resetSmoothing(): TrackerOperationStatus {
        checkNotReleased("resetSmoothing")
        // No smoothing state in Wasm face tracker yet
        return TrackerOperationStatus.UNSUPPORTED
    }

    override fun updateSmoothing(config: SmoothingConfig): TrackerOperationStatus {
        checkNotReleased("updateSmoothing")
        // Smoothing not yet implemented for Wasm tracker
        return TrackerOperationStatus.UNSUPPORTED
    }

    override suspend fun switchCamera(facing: CameraFacing) {
        checkNotReleased("switchCamera")
        if (cameraFacing == facing) return
        cameraFacing = facing
        if (session == null) return
        stop()
        start()
    }

    private fun checkNotReleased(action: String) {
        check(_state.value != TrackingState.RELEASED) { "Cannot $action on a released tracker" }
    }

    private companion object {
        private const val TAG = "MediaPipeWasmFaceTracker"
        private const val CPU_DELEGATE = "CPU"
    }
}
