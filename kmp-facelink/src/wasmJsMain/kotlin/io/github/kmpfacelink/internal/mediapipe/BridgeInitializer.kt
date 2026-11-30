@file:Suppress("MaxLineLength")

package io.github.kmpfacelink.internal.mediapipe

import kotlin.js.JsAny
import kotlin.js.Promise

/**
 * JS bridge functions for MediaPipe Tasks Vision initialization.
 *
 * Uses a MediaPipe Tasks Vision module supplied by the host page.
 */

/**
 * Initializes the MediaPipe vision fileset and creates a FaceLandmarker.
 *
 * Resolves the host's Wasm assets before creating the task in VIDEO mode.
 *
 * @param modelUrl URL or path to the face landmarker model asset
 * @param maxFaces Maximum number of faces to detect
 * @param delegate Hardware delegate for inference: "GPU" or "CPU"
 * @return Promise resolving to the FaceLandmarker JS object
 */
internal fun createFaceLandmarkerJs(
    modelUrl: String,
    maxFaces: Int,
    delegate: String,
    minDetectionConfidence: Float,
    minPresenceConfidence: Float,
    minTrackingConfidence: Float,
): Promise<JsAny?> = js("""(async () => {
    const vision = await globalThis.__faceLinkVision;
    if (!vision) throw new Error('MediaPipe Tasks Vision not loaded. Set globalThis.__faceLinkVision to the vision module.');
    const fileset = vision.FilesetResolver
        ? await vision.FilesetResolver.forVisionTasks(globalThis.__faceLinkVisionWasmRoot)
        : vision;
    return vision.FaceLandmarker.createFromOptions(
        fileset,
        {
            baseOptions: { modelAssetPath: modelUrl, delegate: delegate },
            runningMode: 'VIDEO',
            numFaces: maxFaces,
            minFaceDetectionConfidence: minDetectionConfidence,
            minFacePresenceConfidence: minPresenceConfidence,
            minTrackingConfidence: minTrackingConfidence,
            outputFaceBlendshapes: true,
            outputFacialTransformationMatrixes: true
        }
    );
})()""")

/**
 * Calls `navigator.mediaDevices.getUserMedia({ video: true })` to get a camera stream.
 *
 * @return Promise resolving to a MediaStream
 */
internal fun getUserMediaJs(): Promise<JsAny?> =
    js("navigator.mediaDevices.getUserMedia({ video: { facingMode: 'user', width: { ideal: 640 }, height: { ideal: 480 } } })")

internal fun getFaceCameraJs(facingMode: String): Promise<JsAny?> =
    js("navigator.mediaDevices.getUserMedia({ video: { facingMode, width: { ideal: 640 }, height: { ideal: 480 } } })")

internal fun hasLiveVideoTrackJs(stream: JsMediaStream): Boolean =
    js("stream.getVideoTracks().some(track => track.readyState === 'live')")

internal fun listenForVideoTrackEndJs(stream: JsMediaStream, callback: () -> Unit): JsAny = js("""(() => {
    const listener = () => callback();
    stream.getVideoTracks().forEach(track => track.addEventListener('ended', listener));
    return listener;
})()""")

internal fun removeVideoTrackEndListenerJs(stream: JsMediaStream, listener: JsAny): Unit =
    js("{ stream.getVideoTracks().forEach(track => track.removeEventListener('ended', listener)); }")

/**
 * Creates an HTMLVideoElement, attaches the media stream, and starts playback.
 *
 * @param stream MediaStream from getUserMedia
 * @return Promise that resolves to the video element once it is playing
 */
internal fun createVideoElementJs(stream: JsMediaStream): Promise<JsAny?> = js("""(async () => {
    const video = document.createElement('video');
    video.setAttribute('playsinline', '');
    video.setAttribute('autoplay', '');
    video.muted = true;
    video.srcObject = stream;
    video.style.display = 'none';
    document.body.appendChild(video);
    try {
        await video.play();
        return video;
    } catch (error) {
        video.srcObject = null;
        video.remove();
        throw error;
    }
})()""")

/**
 * Stops all tracks on the given MediaStream.
 */
internal fun stopMediaStreamJs(stream: JsMediaStream): Unit =
    js("{ stream.getTracks().forEach(t => t.stop()); }")

/**
 * Removes the video element from the DOM.
 */
internal fun removeVideoElementJs(video: JsVideoElement): Unit =
    js("{ video.srcObject = null; video.remove(); }")

/**
 * Closes the FaceLandmarker and releases its resources.
 */
internal fun closeFaceLandmarkerJs(landmarker: JsFaceLandmarker): Unit =
    js("{ landmarker.close(); }")
