package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.TrackingContextEpoch

/**
 * Face Landmarker models whose landmark topology and preprocessing were checked against the model file itself, so
 * [MediaPipeAperture] may read fixed landmark indices from them. A model is identified by the SHA-256 of the whole
 * `.task` bundle, exactly as the Android tracker reports it in [TrackingContextEpoch.estimator]; a point count alone
 * never identifies a topology.
 *
 * Add an entry only after inspecting the bundle: hash the downloaded file, read the landmark detector's output
 * tensor, and confirm every index [MediaPipeAperture] reads against MediaPipe's published mesh connection sets. Never
 * add a hash that was not computed from a file that was inspected this way.
 */
@ExperimentalFaceLinkApi
internal object MediaPipeFaceMeshContract {
    /** One inspected model and the facts the aperture readout depends on. */
    internal class VerifiedModel(
        val modelSha256: String,
        val landmarkCount: Int,
        val landmarkInputSquarePx: Int,
    )

    /**
     * `face_landmarker.task` float16 v1, the bundle pinned by `scripts/verify_face_landmarker_asset_contract.py` and
     * shipped as `face_landmarker_v2_with_blendshapes.task`. Verified on 2026-12-12 from
     * `storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task`
     * (the `latest` path served identical bytes): `face_landmarks_detector.tflite` takes a 1x256x256x3 input and its
     * landmark output is 1x1x1x1434 (478 points x 3). The eye and lip indices used by [MediaPipeAperture] are members
     * of `FACEMESH_LEFT_EYE`, `FACEMESH_RIGHT_EYE` and `FACEMESH_LIPS` in MediaPipe v0.10.21
     * `face_mesh_connections.py`, with no left-eye index in the right-eye set.
     */
    private val FACE_LANDMARKER_FLOAT16_V1 = VerifiedModel(
        modelSha256 = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff",
        landmarkCount = 478,
        landmarkInputSquarePx = 256,
    )

    private val verified: Map<String, VerifiedModel> =
        listOf(FACE_LANDMARKER_FLOAT16_V1).associateBy { it.modelSha256 }

    /**
     * The verified model for [epoch], or null (fail closed) unless every part of the contract is known to hold: a
     * MediaPipe estimator, a known model hash on the verified list, input that was not mirrored before inference (the
     * left/right labels follow anatomical topology on unmirrored input), and known input geometry so normalized
     * landmarks can be scaled back to pixels.
     */
    fun verifiedModelFor(epoch: TrackingContextEpoch): VerifiedModel? {
        val hash = (epoch.estimator.modelSha256 as? DimensionValue.Known)?.value
        return when {
            epoch.estimator.family != FaceTrackingBackend.MEDIAPIPE -> null
            epoch.mirroredBeforeInference != DimensionValue.Known(false) -> null
            epoch.inputWidth !is DimensionValue.Known || epoch.inputHeight !is DimensionValue.Known -> null
            hash == null -> null
            else -> verified[hash.lowercase()]
        }
    }
}
