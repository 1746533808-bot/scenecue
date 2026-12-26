package com.scenecue.spatial.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

data class PoseGuidanceConfig(
    val arrivalHorizontalMeters: Float = 0.25f,
    val arrivalHeightMeters: Float = 0.20f,
    val arrivalYawDeg: Float = 8f,
    val arrivalPitchDeg: Float = 8f,
    val minActionMeters: Float = 0.05f,
    val minActionDeg: Float = 2f
)

data class RealViewCheck(
    val visibility: TargetVisibility,
    val framing: CandidateFraming?,
    val foregroundObstructionRatio: Float = 0f
)

enum class PoseGuidancePhase {
    NAVIGATING,
    ARRIVED_FOR_2D_FINE_TUNE,
    EARLY_ACHIEVED,
    PREDICTION_ERROR
}

enum class PoseGuidanceDiagnosis {
    NONE,
    GUIDANCE_NOT_ARRIVED,
    PREDICTION_OR_SCENE_CHANGED
}

data class PoseGuidanceResult(
    val phase: PoseGuidancePhase,
    val diagnosis: PoseGuidanceDiagnosis,
    val arrivedByPose: Boolean,
    val realViewPassed: Boolean?,
    val forwardMeters: Float,
    val rightMeters: Float,
    val upMeters: Float,
    val yawDeltaDeg: Float,
    val pitchDeltaDeg: Float,
    val horizontalDistanceMeters: Float,
    val distance3dMeters: Float,
    val primaryActionText: String,
    val currentPose: PoseWC,
    val targetPose: PoseWC
)

/**
 * New-plan 3.6: turn a recommended candidate pose back into human-executable guidance.
 * Both poses use the same SceneCue Y-up world and CV camera axes (+X right, +Y down, +Z forward).
 *
 * - Translational deltas are projected on the gravity-aligned horizontal plane separated into
 *   forward/right/up; yaw and pitch are separated too.
 * - If the real view already satisfies framing/visibility/foreground constraints, stop early
 *   even before reaching the recommended pose.
 * - If the user is already near the target pose but the real view still fails hard constraints,
 *   report a prediction/scene-change error instead of asking for more guidance.
 */
object PoseGuidancePlanner {

    fun plan(
        currentPose: PoseWC,
        targetPose: PoseWC,
        config: PoseGuidanceConfig = PoseGuidanceConfig(),
        framing: FramingTarget = FramingTarget(),
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy(),
        realViewCheck: RealViewCheck? = null
    ): PoseGuidanceResult {
        val delta = targetPose.translation - currentPose.translation
        var forward = Vec3(
            currentPose.cameraForward().x,
            0f,
            currentPose.cameraForward().z
        )
        if (forward.length() < 1e-4f) forward = Vec3(0f, 0f, 1f)
        forward = forward.normalized()
        // Matches the rest of SceneCue: right = horizontalForward x worldUp.
        val right = forward.cross(Vec3.UP).normalized()
        val forwardMeters = delta.dot(forward)
        val rightMeters = delta.dot(right)
        val upMeters = delta.y
        val horizontalDistance = hypot(delta.x, delta.z)
        val distance3d = delta.length()

        val camForward = currentPose.cameraForward()
        val tgtForward = targetPose.cameraForward()
        val camYaw = atan2(camForward.x, camForward.z)
        val tgtYaw = atan2(tgtForward.x, tgtForward.z)
        val yawDeltaDeg = normalizeDegrees(Math.toDegrees((camYaw - tgtYaw).toDouble()).toFloat())
        // World +Y is up, so a positive forward.y means looking up; report positive = tilt up.
        val camPitch = atan2(camForward.y, hypot(camForward.x, camForward.z))
        val tgtPitch = atan2(tgtForward.y, hypot(tgtForward.x, tgtForward.z))
        val pitchDeltaDeg = normalizeDegrees(Math.toDegrees((tgtPitch - camPitch).toDouble()).toFloat())

        val arrivedByPose = horizontalDistance <= config.arrivalHorizontalMeters &&
            abs(upMeters) <= config.arrivalHeightMeters &&
            abs(yawDeltaDeg) <= config.arrivalYawDeg &&
            abs(pitchDeltaDeg) <= config.arrivalPitchDeg
        val realPassed = realViewCheck?.let {
            passesRealView(it, framing, foregroundPolicy)
        }

        val phase: PoseGuidancePhase
        val diagnosis: PoseGuidanceDiagnosis
        val actionText: String
        when {
            realPassed == true -> {
                phase = PoseGuidancePhase.EARLY_ACHIEVED
                diagnosis = PoseGuidanceDiagnosis.NONE
                actionText = "实景已满足构图/遮挡要求，可提前拍摄"
            }
            arrivedByPose && realPassed == false -> {
                phase = PoseGuidancePhase.PREDICTION_ERROR
                diagnosis = PoseGuidanceDiagnosis.PREDICTION_OR_SCENE_CHANGED
                actionText = "已到位但实景未达标：遮挡或场景可能已变化，更新局部模型后重试或改手动拍摄"
            }
            arrivedByPose -> {
                phase = PoseGuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
                diagnosis = PoseGuidanceDiagnosis.NONE
                actionText = "已到达推荐机位，进入 2D 精细构图"
            }
            else -> {
                phase = PoseGuidancePhase.NAVIGATING
                diagnosis = if (realPassed == false) {
                    PoseGuidanceDiagnosis.GUIDANCE_NOT_ARRIVED
                } else {
                    PoseGuidanceDiagnosis.NONE
                }
                actionText = buildPrimaryActionText(
                    forwardMeters = forwardMeters,
                    rightMeters = rightMeters,
                    upMeters = upMeters,
                    yawDeltaDeg = yawDeltaDeg,
                    pitchDeltaDeg = pitchDeltaDeg,
                    horizontalDistance = horizontalDistance,
                    config = config
                )
            }
        }
        return PoseGuidanceResult(
            phase = phase,
            diagnosis = diagnosis,
            arrivedByPose = arrivedByPose,
            realViewPassed = realPassed,
            forwardMeters = forwardMeters,
            rightMeters = rightMeters,
            upMeters = upMeters,
            yawDeltaDeg = yawDeltaDeg,
            pitchDeltaDeg = pitchDeltaDeg,
            horizontalDistanceMeters = horizontalDistance,
            distance3dMeters = distance3d,
            primaryActionText = actionText,
            currentPose = currentPose,
            targetPose = targetPose
        )
    }

    fun geometryPassesRealView(check: RealViewCheck, framing: FramingTarget): Boolean {
        val visibility = check.visibility
        if (!visibility.reliable || visibility.targetPixels < framing.minTargetPixels) return false
        if (visibility.conservativeVisibility < framing.minConservativeVisibility) return false
        if (visibility.unknownRatio > framing.maxTargetUnknownRatio) return false
        val f = check.framing ?: return false
        if (f.clipped && !framing.allowClipping) return false
        if (f.heightRatio < framing.minHeightRatio || f.heightRatio > framing.maxHeightRatio) return false
        if (f.headroomRatio < framing.minHeadroomRatio) return false
        if (f.centerOffset > framing.maxCenterOffset) return false
        return true
    }

    private fun passesRealView(
        check: RealViewCheck,
        framing: FramingTarget,
        foregroundPolicy: ForegroundObstructionPolicy
    ): Boolean {
        if (!geometryPassesRealView(check, framing)) return false
        if (foregroundPolicy.enabled &&
            check.foregroundObstructionRatio > foregroundPolicy.maxFrameRatio
        ) {
            return false
        }
        return true
    }

    private fun buildPrimaryActionText(
        forwardMeters: Float,
        rightMeters: Float,
        upMeters: Float,
        yawDeltaDeg: Float,
        pitchDeltaDeg: Float,
        horizontalDistance: Float,
        config: PoseGuidanceConfig
    ): String {
        if (horizontalDistance > config.arrivalHorizontalMeters) {
            val horizontalAction = if (abs(rightMeters) >= abs(forwardMeters) &&
                abs(rightMeters) >= config.minActionMeters
            ) {
                val dir = if (rightMeters > 0f) "向右移动" else "向左移动"
                "$dir ${formatDistance(abs(rightMeters))}"
            } else if (abs(forwardMeters) >= config.minActionMeters) {
                val dir = if (forwardMeters > 0f) "向前推进" else "向后退"
                "$dir ${formatDistance(abs(forwardMeters))}"
            } else {
                null
            }
            if (horizontalAction != null) {
                val heightAction = when {
                    upMeters <= -max(config.arrivalHeightMeters, 0.20f) -> "并蹲下"
                    upMeters >= max(config.arrivalHeightMeters, 0.20f) -> "并抬高手机"
                    else -> ""
                }
                return horizontalAction + heightAction
            }
        }
        if (abs(yawDeltaDeg) > config.arrivalYawDeg) {
            val dir = if (yawDeltaDeg > 0f) "向右转" else "向左转"
            return "${dir}约 ${abs(yawDeltaDeg).toInt()}° 对准主体"
        }
        if (abs(upMeters) > config.arrivalHeightMeters) {
            return if (upMeters > 0f) {
                "抬高手机约 ${formatDistance(abs(upMeters))}"
            } else {
                "降低手机约 ${formatDistance(abs(upMeters))}"
            }
        }
        if (abs(pitchDeltaDeg) > config.arrivalPitchDeg) {
            val dir = if (pitchDeltaDeg > 0f) "抬头" else "低头"
            return "${dir}约 ${abs(pitchDeltaDeg).toInt()}° 微调俯仰"
        }
        return "微调取景，接近推荐机位"
    }

    private fun normalizeDegrees(value: Float): Float {
        var v = value
        while (v > 180f) v -= 360f
        while (v < -180f) v += 360f
        return v
    }

    private fun formatDistance(meters: Float): String {
        val cm = (meters * 100f).toInt()
        return if (cm >= 100) String.format(Locale.US, "%.1fm", meters) else "${max(1, cm)}cm"
    }
}
