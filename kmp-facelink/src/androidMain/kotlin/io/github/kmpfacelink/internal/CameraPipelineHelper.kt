package io.github.kmpfacelink.internal

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.model.CameraFacing
import io.github.kmpfacelink.util.FaceLinkLogger
import java.util.concurrent.Executor

/** `sourceImageWidth`/`sourceImageHeight` value for a result whose submitted geometry is unknown (the default). */
internal const val UNKNOWN_SOURCE_DIMENSION: Int = 0

/**
 * Configuration for starting the camera pipeline.
 * Groups camera-facing, analysis resolution, and preview surface.
 */
internal class CameraStartConfig(
    val cameraFacing: CameraFacing,
    val analysisWidth: Int,
    val analysisHeight: Int,
    val surfaceProvider: Preview.SurfaceProvider?,
)

/**
 * Context for processing a shared frame, grouping tracking state and detection callbacks.
 */
internal class SharedFrameContext(
    val trackingState: TrackingState,
    val callbacks: DetectionCallbacks,
    /** Whether the shared session mirrored the pixels before delivery, or null when unknown. */
    val mirrored: Boolean? = null,
)

/**
 * Tracker-specific detection callbacks passed to [CameraPipelineHelper] frame methods.
 * Bundles landmarker readiness, throttling, and async dispatch into a single object
 * to avoid excessive parameter counts.
 */
internal class DetectionCallbacks(
    val isLandmarkerReady: Boolean,
    val shouldProcess: (Long) -> Boolean,
    val detectAsync: (MPImage, Long) -> Unit,
)

/**
 * Builds [DetectionCallbacks] for the given nullable [landmarker], centralizing the
 * null-safe dispatch shared by all MediaPipe trackers. The [landmarker] is snapshotted
 * once so readiness and dispatch observe a consistent value; [detect] is invoked only
 * while it is non-null, so no force-unwrap is required at the call sites.
 */
internal fun <T : Any> detectionCallbacks(
    landmarker: T?,
    shouldProcess: (Long) -> Boolean,
    detect: T.(MPImage, Long) -> Unit,
): DetectionCallbacks = DetectionCallbacks(
    isLandmarkerReady = landmarker != null,
    shouldProcess = shouldProcess,
    detectAsync = { image, timestampMs -> landmarker?.detect(image, timestampMs) },
)

/**
 * Encapsulates the camera pipeline logic shared by all MediaPipe-based trackers.
 *
 * Handles camera setup (shared vs independent), frame throttling, ImageProxy conversion,
 * bitmap lifecycle management, and async detection dispatch. Each tracker delegates its
 * camera pipeline to an instance of this helper, supplying tracker-specific callbacks
 * via [DetectionCallbacks].
 */
internal class CameraPipelineHelper(
    private val tag: String,
    private val sharedCameraSession: SharedCameraSession?,
    private val cameraManager: CameraXManager?,
    private val imageConverter: ImageProxyConverter,
    private val analysisExecutor: Executor,
) {

    /**
     * Identity-keyed ownership of bitmaps submitted on the independent camera path. A result callback ends only
     * the lease for its own timestamp; only a frame's own result (or a frame that was never submitted) hands the
     * bitmap back to the pool. See [FrameLeaseRegistry] for the verified MediaPipe LIVE_STREAM contract.
     */
    private val independentLeases = FrameLeaseRegistry<Bitmap>(MAX_OUTSTANDING_FRAMES) { bitmap, outcome ->
        if (outcome.payloadReusable) imageConverter.returnBitmap(bitmap)
    }

    /** This helper's consumer token on the shared session, or null when not registered. */
    @Volatile
    private var sharedRegistration: SharedFrameRegistration<Bitmap>? = null

    /**
     * Frame identity and input geometry recorded at submission (#986). Result callbacks read their own frame's
     * snapshot through [takeSubmittedFrame] instead of [lastImageWidth]/[lastImageHeight], which may already describe a
     * newer frame after a resolution or camera change.
     */
    private val frameTiming = FrameTimingSequencer()
    private val submittedFrames = SubmittedFrameTimingStore(MAX_RECORDED_SUBMISSIONS)

    @Volatile
    internal var lastImageWidth: Int = 0

    @Volatile
    internal var lastImageHeight: Int = 0

    /**
     * Starts the camera pipeline, either joining a shared session or binding an
     * independent CameraX analysis use-case.
     */
    internal suspend fun startCamera(
        config: CameraStartConfig,
        onSharedFrame: SharedFrameHandler,
        onImageProxy: (ImageProxy) -> Unit,
    ) {
        submittedFrames.clear()
        frameTiming.startSession()
        if (sharedCameraSession != null) {
            // A repeated start must not accumulate consumers on the shared session.
            sharedRegistration?.unregister()
            sharedRegistration = sharedCameraSession.addFrameHandler(onSharedFrame)
        } else {
            independentLeases.startSession()
            val imageAnalysis = buildImageAnalysis(
                config.analysisWidth,
                config.analysisHeight,
                onImageProxy,
            )
            requireNotNull(cameraManager) {
                "cameraManager must be set when no shared camera session is active"
            }.startCamera(
                cameraFacing = config.cameraFacing,
                imageAnalysis = imageAnalysis,
                surfaceProvider = config.surfaceProvider,
            )
        }
    }

    /**
     * Processes an [ImageProxy] frame from the independent camera path.
     *
     * Checks landmarker readiness and tracking state, applies throttling, converts the
     * image, and dispatches async detection via [DetectionCallbacks.detectAsync].
     */
    internal fun processFrame(
        imageProxy: ImageProxy,
        trackingState: TrackingState,
        isFrontCamera: Boolean,
        callbacks: DetectionCallbacks,
    ) {
        if (!callbacks.isLandmarkerReady || trackingState != TrackingState.TRACKING) {
            imageProxy.close()
            return
        }

        if (!callbacks.shouldProcess(SystemClock.elapsedRealtime())) {
            imageProxy.close()
            return
        }

        val bitmap = imageConverter.convert(imageProxy, mirrorHorizontally = isFrontCamera)
        if (bitmap == null) {
            imageProxy.close()
            return
        }

        lastImageWidth = bitmap.width
        lastImageHeight = bitmap.height

        dispatchDetection(bitmap, SystemClock.elapsedRealtime(), isFrontCamera, callbacks)
        imageProxy.close()
    }

    /**
     * Processes a shared bitmap frame from the [SharedCameraSession].
     *
     * Checks landmarker readiness and tracking state, applies throttling, builds an
     * [MPImage], and dispatches async detection via [DetectionCallbacks.detectAsync].
     */
    internal fun processSharedFrame(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        timestampMs: Long,
        context: SharedFrameContext,
    ) {
        val registration = sharedRegistration
        if (!context.callbacks.isLandmarkerReady || context.trackingState != TrackingState.TRACKING) {
            registration?.skip(timestampMs)
            return
        }

        if (!context.callbacks.shouldProcess(timestampMs)) {
            registration?.skip(timestampMs)
            return
        }

        lastImageWidth = width
        lastImageHeight = height

        recordSubmission(timestampMs, width, height, context.mirrored)
        val mpImage = BitmapImageBuilder(bitmap).build()
        try {
            context.callbacks.detectAsync(mpImage, timestampMs)
        } catch (e: Exception) {
            FaceLinkLogger.w(tag, "detectAsync failed", e)
            submittedFrames.take(timestampMs)
            registration?.fail(timestampMs)
        }
    }

    /**
     * Returns the in-flight frame bitmap for [timestampMs] without releasing it, or null if none is
     * tracked *for that timestamp*.
     *
     * Intended for reading pixels (e.g. depth estimation) inside a result callback *before*
     * [returnBitmapAfterResult] returns the bitmap to the pool. The bitmap must not be mutated and is
     * only valid until [returnBitmapAfterResult] is called for the same result. On the independent
     * path the bitmap is looked up by its own lease, so a newer in-flight frame is never returned;
     * if the lease already ended, null is returned and depth is safely skipped for this frame.
     */
    internal fun peekInFlightBitmap(timestampMs: Long): Bitmap? =
        if (sharedCameraSession != null) {
            sharedRegistration?.peek(timestampMs)
        } else {
            independentLeases.peek(timestampMs)
        }

    /**
     * Returns the in-flight bitmap after a MediaPipe result callback completes.
     * Handles both shared (per-consumer lease) and independent (identity-keyed lease) camera paths. A duplicate,
     * stale or unknown callback releases nothing on either path.
     */
    internal fun returnBitmapAfterResult(timestampMs: Long) {
        if (sharedCameraSession != null) {
            sharedRegistration?.complete(timestampMs)
        } else {
            independentLeases.complete(timestampMs)
        }
    }

    /**
     * Ends this helper's frame ownership after the detector was stopped, closed or failed to start: unregisters the
     * shared-session consumer and ends the independent-path session. Outstanding frames are dropped without
     * returning them to the pool, because native code may still reference them; their late callbacks become
     * unmatched. Idempotent.
     */
    internal fun terminateOutstandingFrames() {
        frameTiming.endSession()
        submittedFrames.clear()
        sharedRegistration?.unregister()
        sharedRegistration = null
        independentLeases.terminateSession()
    }

    /**
     * True if a result for [timestampMs] belongs to this helper's current camera session. Results from a previous
     * session (before a restart, or after [terminateOutstandingFrames]) return false and must not be emitted.
     */
    internal fun isCurrentSessionResult(timestampMs: Long): Boolean =
        if (sharedCameraSession != null) {
            sharedRegistration?.isCurrent(timestampMs) == true
        } else {
            independentLeases.isCurrentSession(timestampMs)
        }

    /**
     * Removes and returns the identity, submission time and input geometry recorded when the frame keyed by
     * [timestampMs] was submitted, or null when that frame is unknown (never submitted, evicted, or from an ended
     * session). Capture time is null on both paths: neither records a sensor timestamp yet, and the elapsed-realtime
     * key is a submission time that must not be relabelled as capture time.
     */
    internal fun takeSubmittedFrame(timestampMs: Long): SubmittedFrameTiming? = submittedFrames.take(timestampMs)

    /** Aggregate ownership counters for the independent path (diagnostics and tests only). */
    internal fun independentFrameStats(): FrameLeaseStats = independentLeases.stats()

    private fun buildImageAnalysis(
        analysisWidth: Int,
        analysisHeight: Int,
        onImageProxy: (ImageProxy) -> Unit,
    ): ImageAnalysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            CameraXManager.buildAnalysisResolutionSelector(analysisWidth, analysisHeight),
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .build()
        .also { it.setAnalyzer(analysisExecutor, onImageProxy) }

    /**
     * Admits the bitmap under its own lease, builds the MPImage and calls detectAsync. A bitmap that cannot be
     * admitted (no session, non-increasing timestamp) is handed back by the registry before submission. A
     * synchronous detectAsync failure ends the lease without reusing the bitmap.
     */
    private fun dispatchDetection(
        bitmap: Bitmap,
        timestampMs: Long,
        mirrored: Boolean,
        callbacks: DetectionCallbacks,
    ) {
        val lease = independentLeases.submit(bitmap, timestampMs) ?: return
        recordSubmission(timestampMs, bitmap.width, bitmap.height, mirrored)
        val mpImage = BitmapImageBuilder(bitmap).build()

        try {
            callbacks.detectAsync(mpImage, timestampMs)
            independentLeases.accepted(lease)
        } catch (e: Exception) {
            FaceLinkLogger.w(tag, "detectAsync failed", e)
            submittedFrames.take(timestampMs)
            independentLeases.failed(lease)
        }
    }

    /** Snapshots this frame's submission time and geometry under its MediaPipe key before detectAsync. */
    private fun recordSubmission(timestampMs: Long, width: Int, height: Int, mirrored: Boolean?) {
        if (width <= 0 || height <= 0) return
        val timing = frameTiming.submit(
            capture = null,
            submission = ClockInstant.fromMillis(ELAPSED_REALTIME_DOMAIN, timestampMs),
            input = SubmittedInputGeometry(width = width, height = height, mirrored = mirrored),
        ) ?: return
        submittedFrames.record(timestampMs, timing)
    }

    private companion object {
        /**
         * Upper bound on independent-path frames retained while their callbacks are pending. Matches the default
         * [BitmapPool] size so a full set of outstanding frames never forces more pooled bitmaps than the pool keeps.
         */
        const val MAX_OUTSTANDING_FRAMES = 4

        /**
         * Upper bound on recorded submission snapshots. Larger than [MAX_OUTSTANDING_FRAMES] because the shared path's
         * per-consumer lease bound lives in the fanout; the oldest snapshot is evicted, so memory stays bounded even if
         * MediaPipe drops callbacks.
         */
        const val MAX_RECORDED_SUBMISSIONS = 16

        /** MediaPipe keys on both paths are `SystemClock.elapsedRealtime()` milliseconds. */
        val ELAPSED_REALTIME_DOMAIN = TrackingClockDomain(TrackingClockKind.ANDROID_ELAPSED_REALTIME)
    }
}
