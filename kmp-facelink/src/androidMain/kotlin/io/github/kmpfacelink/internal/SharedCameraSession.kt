package io.github.kmpfacelink.internal

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import io.github.kmpfacelink.api.PlatformContext
import io.github.kmpfacelink.model.CameraFacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Callback interface for receiving shared camera frames.
 * Implementations must NOT close the bitmap — the session manages its lifecycle. Each frame must be reported
 * through the [SharedFrameRegistration] returned by [SharedCameraSession.addFrameHandler].
 */
internal fun interface SharedFrameHandler {
    fun onFrame(bitmap: Bitmap, width: Int, height: Int, timestampMs: Long)
}

/**
 * Shared CameraX session that uses a single [ImageAnalysis] and distributes
 * converted bitmap frames to all registered [SharedFrameHandler]s.
 * This avoids CameraX surface count limits (typically Preview + 2 max).
 */
internal class SharedCameraSession(
    private val platformContext: PlatformContext,
) {
    private var cameraProvider: ProcessCameraProvider? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private val imageConverter = ImageProxyConverter()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var isFrontCamera = true

    /**
     * Per-consumer leases on every distributed bitmap, keyed by frame identity rather than a shared counter. A
     * bitmap returns to the pool only after every consumer completed or skipped it; otherwise it is dropped
     * without reuse because a detector may still reference it.
     */
    private val fanout = SharedFrameFanout<Bitmap>(MAX_OUTSTANDING_FRAMES) { bitmap, reusable ->
        if (reusable) imageConverter.returnBitmap(bitmap)
    }

    /**
     * Registers [handler] for frames delivered from now on. The returned token reports this handler's lease on each
     * frame and unregisters it; a repeated start must unregister the previous token first.
     */
    fun addFrameHandler(handler: SharedFrameHandler): SharedFrameRegistration<Bitmap> =
        fanout.register { bitmap, timestampMs -> handler.onFrame(bitmap, bitmap.width, bitmap.height, timestampMs) }

    /** Aggregate frame and lease counters (diagnostics and tests only). */
    internal fun frameStats(): SharedFrameStats = fanout.stats()

    fun setSurfaceProvider(provider: Preview.SurfaceProvider?) {
        surfaceProvider = provider
    }

    suspend fun start(cameraFacing: CameraFacing, analysisWidth: Int, analysisHeight: Int) {
        isFrontCamera = cameraFacing == CameraFacing.FRONT
        val provider = getCameraProvider()
        cameraProvider = provider

        val cameraSelector = when (cameraFacing) {
            CameraFacing.FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
            CameraFacing.BACK -> CameraSelector.DEFAULT_BACK_CAMERA
        }

        val preview = surfaceProvider?.let { sp ->
            Preview.Builder()
                .setResolutionSelector(CameraXManager.buildPreviewResolutionSelector())
                .build().also { it.surfaceProvider = sp }
        }

        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(CameraXManager.buildAnalysisResolutionSelector(analysisWidth, analysisHeight))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
            .also { it.setAnalyzer(analysisExecutor, ::processFrame) }

        // CameraX unbindAll/bindToLifecycle require the main thread
        withContext(Dispatchers.Main.immediate) {
            provider.unbindAll()
            bindUseCases(provider, cameraSelector, preview, imageAnalysis)
        }
    }

    private fun processFrame(imageProxy: ImageProxy) {
        // Delivery timestamps must increase strictly; the fanout skips a frame that shares the previous millisecond.
        fanout.deliverFromSource(
            source = imageProxy,
            convert = { imageConverter.convert(it, mirrorHorizontally = isFrontCamera) },
            timestampMs = SystemClock::elapsedRealtime,
            close = ImageProxy::close,
        )
    }

    private fun bindUseCases(
        provider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        preview: Preview?,
        imageAnalysis: ImageAnalysis,
    ) {
        val groupBuilder = UseCaseGroup.Builder()
        if (preview != null) {
            groupBuilder.addUseCase(preview)
        }
        groupBuilder.addUseCase(imageAnalysis)
        provider.bindToLifecycle(
            platformContext.lifecycleOwner,
            cameraSelector,
            groupBuilder.build(),
        )
    }

    /**
     * Unbinds all CameraX use cases, dispatching to the main thread if needed.
     * Safe to call from any thread (including non-suspend release paths).
     */
    fun stop() {
        val provider = cameraProvider ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            provider.unbindAll()
        } else {
            mainHandler.post { provider.unbindAll() }
        }
    }

    fun release() {
        stop()
        // Outstanding frames are dropped without reuse; consumers must not report after release.
        fanout.shutdown()
        imageConverter.release()
        analysisExecutor.shutdown()
    }

    private suspend fun getCameraProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(platformContext.context)
            future.addListener(
                {
                    try {
                        cont.resume(future.get())
                    } catch (e: ExecutionException) {
                        cont.resumeWithException(e.cause ?: e)
                    } catch (e: CancellationException) {
                        cont.resumeWithException(e)
                    }
                },
                ContextCompat.getMainExecutor(platformContext.context),
            )
        }

    private companion object {
        private val mainHandler = Handler(Looper.getMainLooper())

        /** Upper bound on frames retained while consumer callbacks are pending; matches the default [BitmapPool] size. */
        private const val MAX_OUTSTANDING_FRAMES = 4
    }
}
