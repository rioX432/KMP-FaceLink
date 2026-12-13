package io.github.kmpfacelink.avatar.rig

/**
 * A semantic face signal that a target rig may or may not be able to express.
 *
 * These describe what a performer did, independent of any rig. Whether a rig can carry a signal
 * is a property of the rig ([RigCapabilityProfile]), not of the tracker.
 */
internal enum class RigSignal {
    /** Both eyelids close together. */
    BILATERAL_EYE_CLOSURE,

    /** One eyelid closes while the other stays open (a wink). */
    UNILATERAL_EYE_CLOSURE,

    /** The jaw opens, as in speech. */
    SPEECH,

    /** Lips press together while the jaw is open (ARKit `mouthClose`). */
    LIP_SEAL,

    /** Both mouth corners smile. */
    SMILE,

    /** One mouth corner smiles more than the other. */
    ASYMMETRIC_SMILE,

    /** The mouth opens for speech while the performer is smiling. */
    SPEECH_WITH_SMILE,

    /** The cheeks inflate. */
    CHEEK_PUFF,

    /** The eyes look away from centre. */
    GAZE,

    /** The head rotates (yaw, pitch, roll). */
    HEAD_POSE,

    /**
     * A rig-side corrective or follow channel that responds to head pose (e.g. body follow).
     *
     * The tracker has no measurement for these, so they are presentation, never tracking evidence.
     */
    POSE_CORRECTIVE,
}

/** How completely a rig can carry a [RigSignal]. */
internal enum class SignalSupportLevel {
    /** The rig declares dedicated channels for the whole signal. */
    FULL,

    /** The rig carries only some axes of the signal (e.g. horizontal gaze without vertical). */
    PARTIAL,

    /** The rig carries the signal only through a shared channel, losing left/right distinction. */
    COLLAPSED,

    /** The rig has no dedicated channel; a neighbouring channel approximates the visible result. */
    APPROXIMATED,

    /** The rig carries the signal, but a declared rig override suppresses or attenuates it. */
    ATTENUATED_BY_RIG,

    /** The rig declares channels for it, but they are presentation, not tracking evidence. */
    PRESENTATION_ONLY,

    /** The rig cannot express the signal at all. */
    UNSUPPORTED,
}

/** The support a rig offers for one [RigSignal], with a human-readable reason. */
internal data class SignalSupport(
    val level: SignalSupportLevel,
    val detail: String,
) {
    companion object {
        fun full(detail: String): SignalSupport = SignalSupport(SignalSupportLevel.FULL, detail)

        fun unsupported(detail: String): SignalSupport = SignalSupport(SignalSupportLevel.UNSUPPORTED, detail)
    }
}
