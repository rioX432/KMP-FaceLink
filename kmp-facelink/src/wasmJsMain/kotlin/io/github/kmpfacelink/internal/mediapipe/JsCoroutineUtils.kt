package io.github.kmpfacelink.internal.mediapipe

import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.js.JsAny
import kotlin.js.Promise

/**
 * Awaits a JS Promise from Kotlin/Wasm coroutine context.
 *
 * Uses kotlinx-coroutines' built-in [Promise.await] which provides
 * cancellation support and proper error propagation.
 *
 * @param T The expected return type
 * @param promise The JS Promise to await
 * @return The resolved value cast to T
 */
@Suppress("UNCHECKED_CAST")
internal suspend fun <T> awaitJsPromise(promise: Promise<JsAny?>): T =
    promise.await() as T

/**
 * Suspends until the next browser animation frame via `requestAnimationFrame`.
 *
 * This aligns tracking frame processing with the browser's render cycle,
 * preventing unnecessary CPU usage and ensuring smooth frame pacing.
 */
internal suspend fun awaitAnimationFrame(): Unit =
    suspendCancellableCoroutine { continuation ->
        val request = requestAnimationFrameJs { continuation.resume(Unit) }
        continuation.invokeOnCancellation { cancelAnimationFrameJs(request) }
    }

/**
 * Wraps `window.requestAnimationFrame` for use from Kotlin/Wasm.
 */
private fun requestAnimationFrameJs(callback: () -> Unit): Int =
    js("window.requestAnimationFrame(() => callback())")

private fun cancelAnimationFrameJs(request: Int): Unit =
    js("{ window.cancelAnimationFrame(request); }")

internal suspend fun awaitFaceVideoFrame(video: JsVideoElement): Double =
    suspendCancellableCoroutine { continuation ->
        val request = requestFaceVideoFrameJs(video) { mediaTime -> continuation.resume(mediaTime) }
        continuation.invokeOnCancellation { cancelFaceVideoFrameJs(video, request) }
    }

private fun requestFaceVideoFrameJs(video: JsVideoElement, callback: (Double) -> Unit): Int =
    js("""(typeof video.requestVideoFrameCallback === 'function'
        ? video.requestVideoFrameCallback((_, metadata) => callback(metadata.mediaTime))
        : window.requestAnimationFrame(() => callback(video.readyState >= 2 ? video.currentTime : -1)))""")

private fun cancelFaceVideoFrameJs(video: JsVideoElement, request: Int): Unit = js("""{
    if (typeof video.cancelVideoFrameCallback === 'function') {
        video.cancelVideoFrameCallback(request);
    } else {
        window.cancelAnimationFrame(request);
    }
}""")
