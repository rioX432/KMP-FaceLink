package io.github.kmpfacelink.avatar.rig

/**
 * Fixed semantic probe inputs. Each signal has pairs of inputs that differ only in that signal and
 * must therefore produce distinguishable values on the signal's rig channels.
 */
internal object RigProbeInputs {

    private const val CLOSED = 1f
    private const val JAW = 0.5f
    private const val SEAL_JAW = 0.4f
    private const val SEAL = 0.4f
    private const val SMILE = 0.8f
    private const val SPEECH_SMILE = 0.6f
    private const val PUFF = 0.8f
    private const val GAZE = 0.8f
    private const val YAW_DEGREES = 20f
    private const val PITCH_DEGREES = 15f
    private const val ROLL_DEGREES = 10f
    private const val EXTREME_DEGREES = 90f

    private val neutral = SemanticFaceInput()
    private val speechOnly = SemanticFaceInput(jawOpen = JAW)
    private val smileOnly = SemanticFaceInput(smileLeft = SPEECH_SMILE, smileRight = SPEECH_SMILE)
    private val speechAndSmile = SemanticFaceInput(jawOpen = JAW, smileLeft = SPEECH_SMILE, smileRight = SPEECH_SMILE)
    private val yawPair = SemanticFaceInput(headYaw = YAW_DEGREES) to SemanticFaceInput(headYaw = -YAW_DEGREES)

    val PAIRS: Map<RigSignal, List<Pair<SemanticFaceInput, SemanticFaceInput>>> = linkedMapOf(
        RigSignal.BILATERAL_EYE_CLOSURE to listOf(
            neutral to SemanticFaceInput(eyeClosureLeft = CLOSED, eyeClosureRight = CLOSED),
        ),
        RigSignal.UNILATERAL_EYE_CLOSURE to listOf(
            SemanticFaceInput(eyeClosureLeft = CLOSED) to SemanticFaceInput(eyeClosureRight = CLOSED),
        ),
        RigSignal.SPEECH to listOf(neutral to speechOnly),
        RigSignal.LIP_SEAL to listOf(
            SemanticFaceInput(jawOpen = SEAL_JAW) to SemanticFaceInput(jawOpen = SEAL_JAW, lipSeal = SEAL),
        ),
        RigSignal.SMILE to listOf(neutral to SemanticFaceInput(smileLeft = SMILE, smileRight = SMILE)),
        RigSignal.ASYMMETRIC_SMILE to listOf(
            SemanticFaceInput(smileLeft = SMILE) to SemanticFaceInput(smileRight = SMILE),
        ),
        RigSignal.SPEECH_WITH_SMILE to listOf(speechAndSmile to speechOnly, speechAndSmile to smileOnly),
        RigSignal.CHEEK_PUFF to listOf(neutral to SemanticFaceInput(cheekPuff = PUFF)),
        RigSignal.GAZE to listOf(
            SemanticFaceInput(gazeHorizontal = GAZE) to SemanticFaceInput(gazeHorizontal = -GAZE),
            SemanticFaceInput(gazeVertical = GAZE) to SemanticFaceInput(gazeVertical = -GAZE),
        ),
        RigSignal.HEAD_POSE to listOf(
            yawPair,
            SemanticFaceInput(headPitch = PITCH_DEGREES) to SemanticFaceInput(headPitch = -PITCH_DEGREES),
            SemanticFaceInput(headRoll = ROLL_DEGREES) to SemanticFaceInput(headRoll = -ROLL_DEGREES),
        ),
        RigSignal.POSE_CORRECTIVE to listOf(yawPair),
    )

    /** Saturated inputs in both directions, used only for range checks. */
    val EXTREMES: List<SemanticFaceInput> = listOf(
        SemanticFaceInput(
            eyeClosureLeft = 1f, eyeClosureRight = 1f, jawOpen = 1f, lipSeal = 1f, smileLeft = 1f, smileRight = 1f,
            cheekPuff = 1f, gazeHorizontal = 1f, gazeVertical = 1f,
            headYaw = EXTREME_DEGREES, headPitch = EXTREME_DEGREES, headRoll = EXTREME_DEGREES,
        ),
        SemanticFaceInput(
            gazeHorizontal = -1f,
            gazeVertical = -1f,
            headYaw = -EXTREME_DEGREES,
            headPitch = -EXTREME_DEGREES,
            headRoll = -EXTREME_DEGREES,
        ),
    )

    /** Every probe input, including neutral. */
    fun all(): List<SemanticFaceInput> =
        listOf(neutral) + PAIRS.values.flatten().flatMap { listOf(it.first, it.second) }
}
