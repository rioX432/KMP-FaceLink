package io.github.kmpfacelink.internal.onnx

import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.util.FaceLinkLogger
import io.github.kmpfacelink.util.GazeEstimator
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

private const val TAG = "TrackingLoop"
private const val NUM_LANDMARKS = 66
private const val FRAME_DELAY_MS = 33L // ~30 FPS target

/**
 * Main tracking loop for the OnnxFaceTracker.
 *
 * Captures frames, runs detection + landmark inference, and emits FaceTrackingData.
 */
internal suspend fun OnnxFaceTracker.runTrackingLoop() {
    val cam = getCameraManager() ?: return
    val det = getDetector() ?: return
    val lm = getLandmarkInference() ?: return
    val context = observationContext()
    val stats = InferenceLatencyStats()

    while (coroutineContext.isActive) {
        try {
            val frame = cam.grab() ?: continue
            // Stamped as soon as the frame is in hand, before conversion and inference.
            val acquiredAt = context.observe()
            val image = ImagePreprocessor.frameToBufferedImage(frame) ?: continue
            // The converted image is what is inferred, so its size, not the camera's startup size, is the truth.
            val snapshot = context.snapshot(acquiredAt, image.width, image.height)
            emitTrackingData(context.inferOnnxFrame(image, snapshot, det, lm, stats))
        } catch (expected: Exception) {
            if (expected is kotlinx.coroutines.CancellationException) throw expected
            FaceLinkLogger.w(TAG, "Frame processing error: ${expected.message}")
        }
        delay(FRAME_DELAY_MS)
    }
}

/**
 * Runs detection and landmark inference on one converted image and assembles its observation.
 *
 * This is the whole per-frame estimator path of the desktop tracker. The live loop and the offline
 * same-input replay adapter both call it, so a replayed frame goes through exactly the code a camera
 * frame does. Latency is recorded in [stats] only when a face was detected, as before. The receiver
 * stamps epochs and assembles the observation.
 */
internal fun JvmObservationContext.inferOnnxFrame(
    image: java.awt.image.BufferedImage,
    snapshot: JvmObservationSnapshot,
    det: FaceDetector,
    lm: LandmarkInference,
    stats: InferenceLatencyStats?,
): FaceTrackingData {
    val inferenceStart = System.nanoTime()
    val detectionInput = ImagePreprocessor.preprocessForDetection(image, DETECTION_INPUT_SIZE)

    val detectStart = System.nanoTime()
    val faces = det.detect(detectionInput, snapshot.imageWidth, snapshot.imageHeight)
    val detectNs = System.nanoTime() - detectStart

    if (faces.isEmpty()) return noFace(snapshot)

    val landmarkStart = System.nanoTime()
    val trackingData = processDetectedFace(faces.first(), image, snapshot, lm, this)
    val landmarkNs = System.nanoTime() - landmarkStart
    val inferenceNs = System.nanoTime() - inferenceStart

    stats?.record(detectNs, landmarkNs, inferenceNs)
    return trackingData
}

private fun processDetectedFace(
    face: FaceBox,
    image: java.awt.image.BufferedImage,
    snapshot: JvmObservationSnapshot,
    lm: LandmarkInference,
    context: JvmObservationContext,
): FaceTrackingData {
    val lmInput = ImagePreprocessor.preprocessForLandmark(image, face, LANDMARK_INPUT_SIZE)
    val result = lm.infer(lmInput, snapshot.imageWidth, snapshot.imageHeight)
        ?: return context.noFace(snapshot)

    val blendShapes = LandmarkToBlendShapeMapper.map(result.landmarks)
    return context.tracked(
        snapshot = snapshot,
        blendShapes = blendShapes,
        headTransform = HeadPoseEstimator.estimate(result.landmarks),
        gazeData = GazeEstimator.estimate(blendShapes),
        landmarks = toLandmarkList(result),
        confidence = face.confidence,
    )
}

private fun toLandmarkList(result: LandmarkResult): List<FaceLandmark> {
    return List(NUM_LANDMARKS) { i ->
        FaceLandmark(
            x = result.landmarks[i * 2],
            y = result.landmarks[i * 2 + 1],
            visibility = result.confidences[i],
            presence = result.confidences[i],
        )
    }
}
