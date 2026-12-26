package com.scenecue.domain.continuity

import com.scenecue.domain.composition.CompositionResult
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.spatial.contract.ImuAttitude
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Lightweight visual & spatial fingerprint captured when a Take is accepted.
 * Persisted optionally inside [Take.visualFingerprint] so multi-shot continuity checks
 * survive app restarts and project switching.
 */
@Serializable
data class ShotVisualFingerprint(
    val shotId: String,
    val shotType: ShotType,
    val brightness: Float?,
    val contrast: Float?,
    val subjectHeightRatio: Float?,
    val subjectCenterX: Float?,
    val yawDeg: Float?,
    val rollDeg: Float?,
    val warmthScore: Float? = null
)

enum class ContinuitySeverity { INFO, WARNING }

data class ContinuityIssue(
    val code: String,
    val severity: ContinuitySeverity,
    val message: String
)

data class ContinuityReport(
    val consistent: Boolean,
    val referenceShotId: String?,
    val issues: List<ContinuityIssue>
)

/**
 * Pure Kotlin film-grammar continuity engine.
 * Compares live framing/exposure/orientation against the previous accepted shot's fingerprint.
 */
object ContinuityGuard {

    private const val EXPOSURE_JUMP_THRESHOLD = 0.24f
    private const val JUMP_CUT_HEIGHT_DIFF_THRESHOLD = 0.08f
    private const val JUMP_CUT_CENTER_DIFF_THRESHOLD = 0.12f
    private const val AXIS_FLIP_YAW_MIN_DEG = 135f
    private const val HORIZON_SHIFT_THRESHOLD_DEG = 5.5f
    private const val COLOR_TEMP_JUMP_THRESHOLD = 0.14f

    fun latestAcceptedFingerprint(takes: List<Take>): ShotVisualFingerprint? =
        takes
            .filter { it.status == TakeStatus.ACCEPTED && it.visualFingerprint != null }
            .maxByOrNull { it.recordedAt }
            ?.visualFingerprint

    fun extractFingerprint(
        shotId: String,
        shotType: ShotType,
        metrics: LocalFrameMetrics?,
        composition: CompositionResult?,
        imu: ImuAttitude?
    ): ShotVisualFingerprint {
        val primary = composition?.primarySubject
        val centerX = primary?.let { ((it.box.left + it.box.right) / 2f).coerceIn(0f, 1f) }
        return ShotVisualFingerprint(
            shotId = shotId,
            shotType = shotType,
            brightness = metrics?.brightness,
            contrast = metrics?.contrast,
            subjectHeightRatio = composition?.subjectHeightRatio,
            subjectCenterX = centerX,
            yawDeg = imu?.yawDeg,
            rollDeg = imu?.rollDeg,
            warmthScore = metrics?.warmthScore
        )
    }

    fun evaluate(
        previous: ShotVisualFingerprint?,
        currentShotId: String,
        currentShotType: ShotType,
        currentMetrics: LocalFrameMetrics?,
        currentComposition: CompositionResult?,
        currentImu: ImuAttitude?
    ): ContinuityReport {
        if (previous == null || previous.shotId == currentShotId) {
            return ContinuityReport(consistent = true, referenceShotId = previous?.shotId, issues = emptyList())
        }

        val issues = mutableListOf<ContinuityIssue>()

        // 1. Exposure jump check
        val prevB = previous.brightness
        val currB = currentMetrics?.brightness
        if (prevB != null && currB != null) {
            val delta = currB - prevB
            if (abs(delta) >= EXPOSURE_JUMP_THRESHOLD) {
                val hint = if (delta < 0f) {
                    "当前画面比上一镜明显偏暗，建议适当拉高曝光保持衔接"
                } else {
                    "当前画面比上一镜明显偏亮，建议适当降低曝光保持衔接"
                }
                issues += ContinuityIssue(
                    code = "EXPOSURE_JUMP",
                    severity = ContinuitySeverity.WARNING,
                    message = hint
                )
            }
        }

        // 2. 180-degree axis-crossing risk check (large yaw flip + subject side swap)
        val prevYaw = previous.yawDeg
        val currYaw = currentImu?.yawDeg
        val currPrimary = currentComposition?.primarySubject
        val currCenterX = currPrimary?.let { ((it.box.left + it.box.right) / 2f).coerceIn(0f, 1f) }
        if (prevYaw != null && currYaw != null) {
            val yawDiff = shortestAngleDeltaDeg(prevYaw, currYaw)
            val prevX = previous.subjectCenterX
            val swappedSides = prevX != null && currCenterX != null &&
                ((prevX < 0.45f && currCenterX > 0.55f) || (prevX > 0.55f && currCenterX < 0.45f))
            if (yawDiff >= AXIS_FLIP_YAW_MIN_DEG && (swappedSides || prevX == null)) {
                issues += ContinuityIssue(
                    code = "AXIS_CROSSING_RISK",
                    severity = ContinuitySeverity.WARNING,
                    message = "机位角度翻转较大（约 ${yawDiff.toInt()}°），可能越过 180° 轴线导致剪辑方向跳变"
                )
            }
        }

        // 3. Jump-cut / framing similarity check when adjacent shots share the same ShotType
        val prevH = previous.subjectHeightRatio
        val currH = currentComposition?.subjectHeightRatio
        if (previous.shotType == currentShotType && prevH != null && currH != null) {
            val heightDiff = abs(currH - prevH)
            val centerDiff = if (previous.subjectCenterX != null && currCenterX != null) {
                abs(currCenterX - previous.subjectCenterX)
            } else {
                0f
            }
            if (heightDiff < JUMP_CUT_HEIGHT_DIFF_THRESHOLD && centerDiff < JUMP_CUT_CENTER_DIFF_THRESHOLD) {
                issues += ContinuityIssue(
                    code = "JUMP_CUT_SIMILAR_FRAMING",
                    severity = ContinuitySeverity.INFO,
                    message = "与上一镜景别和构图过近，剪辑易跳切，建议明显拉近/拉远或换角度"
                )
            }
        }

        // 4. Horizon consistency check
        val prevRoll = previous.rollDeg
        val currRoll = currentImu?.rollDeg
        if (prevRoll != null && currRoll != null && abs(currRoll - prevRoll) >= HORIZON_SHIFT_THRESHOLD_DEG) {
            issues += ContinuityIssue(
                code = "HORIZON_DRIFT",
                severity = ContinuitySeverity.INFO,
                message = "水平倾角与上一镜差异较大，建议回正手机保持画面连贯"
            )
        }

        // 5. White-balance / color temperature shift check
        val prevWarmth = previous.warmthScore
        val currWarmth = currentMetrics?.warmthScore
        if (prevWarmth != null && currWarmth != null) {
            val deltaW = currWarmth - prevWarmth
            if (abs(deltaW) >= COLOR_TEMP_JUMP_THRESHOLD) {
                val toneHint = if (deltaW > 0f) {
                    "当前画面色温比上一镜明显偏暖，注意光线一致性"
                } else {
                    "当前画面色温比上一镜明显偏冷，注意光线一致性"
                }
                issues += ContinuityIssue(
                    code = "COLOR_TEMP_JUMP",
                    severity = ContinuitySeverity.WARNING,
                    message = toneHint
                )
            }
        }

        return ContinuityReport(
            consistent = issues.isEmpty(),
            referenceShotId = previous.shotId,
            issues = issues
        )
    }

    internal fun shortestAngleDeltaDeg(a: Float, b: Float): Float {
        var diff = (b - a) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return abs(diff)
    }
}
