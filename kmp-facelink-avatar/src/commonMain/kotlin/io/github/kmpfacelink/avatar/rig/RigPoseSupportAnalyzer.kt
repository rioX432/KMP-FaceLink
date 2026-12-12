package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.avatar.rig.RigChannelRole.CHEEK_PUFF
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_DOWN
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_UP
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_X
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_Y
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_PITCH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_ROLL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_YAW
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_PITCH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_ROLL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_YAW

/** Static support analysis for cheek, gaze, head pose and pose-corrective signals. */
internal object RigPoseSupportAnalyzer {

    private const val HEAD_AXIS_COUNT = 3

    fun cheekPuff(profile: RigCapabilityProfile): SignalSupport =
        if (profile.has(CHEEK_PUFF)) {
            SignalSupport.full("dedicated cheek-puff channel")
        } else {
            SignalSupport.unsupported("no cheek-puff channel declared")
        }

    fun gaze(profile: RigCapabilityProfile): SignalSupport {
        val horizontal = profile.has(GAZE_X) || (profile.has(GAZE_LEFT) && profile.has(GAZE_RIGHT))
        val vertical = profile.has(GAZE_Y) || (profile.has(GAZE_UP) && profile.has(GAZE_DOWN))
        return when {
            horizontal && vertical -> SignalSupport.full("horizontal and vertical gaze channels")
            horizontal -> SignalSupport(SignalSupportLevel.PARTIAL, "horizontal gaze only")
            vertical -> SignalSupport(SignalSupportLevel.PARTIAL, "vertical gaze only")
            else -> SignalSupport.unsupported("no gaze channel declared")
        }
    }

    fun headPose(profile: RigCapabilityProfile): SignalSupport {
        val axes = listOf(HEAD_YAW, HEAD_PITCH, HEAD_ROLL).filter { profile.has(it) }
        return when (axes.size) {
            0 -> SignalSupport.unsupported("no head rotation channel declared")
            HEAD_AXIS_COUNT -> SignalSupport.full("yaw, pitch and roll channels")
            else -> SignalSupport(SignalSupportLevel.PARTIAL, "head axes declared: ${axes.joinToString(",")}")
        }
    }

    fun poseCorrective(profile: RigCapabilityProfile): SignalSupport =
        if (profile.hasAny(POSE_CORRECTIVE_YAW, POSE_CORRECTIVE_PITCH, POSE_CORRECTIVE_ROLL)) {
            SignalSupport(
                SignalSupportLevel.PRESENTATION_ONLY,
                "pose-corrective channels are presentation, not tracking",
            )
        } else {
            SignalSupport.unsupported("no pose-corrective channel declared")
        }
}
