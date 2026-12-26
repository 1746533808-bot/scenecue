package com.scenecue.domain.composition

import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import kotlin.math.abs

data class CompositionTarget(
    val minSubjectHeightRatio: Float = 0.25f,
    val maxSubjectHeightRatio: Float = 0.80f,
    val minHeadroomRatio: Float = 0.03f,
    val centerTolerance: Float = 0.20f,
    val thirdsTolerance: Float = 0.12f,
    val horizonToleranceDeg: Float = 8f
)

data class CompositionIssue(
    val code: String,
    val message: String
)

data class CompositionResult(
    val passed: Boolean,
    val primarySubject: ObservedSubject2D?,
    val subjectHeightRatio: Float?,
    val headroomRatio: Float?,
    val centerOffset: Float?,
    val thirdsOffset: Float?,
    val horizonRollDeg: Float?,
    val issues: List<CompositionIssue>
)

/**
 * Pure 2D framing rules used for the 2D fallback and for final fine-tuning after spatial
 * navigation. Works on normalized subject boxes from a local detector or user tap; no VLM.
 */
object CompositionEvaluator {

    fun evaluate(
        subjects: List<ObservedSubject2D>,
        imu: ImuAttitude? = null,
        target: CompositionTarget = CompositionTarget()
    ): CompositionResult {
        val primary = subjects.firstOrNull { it.isUserSelected }
            ?: subjects.maxByOrNull { (it.box.right - it.box.left) * (it.box.bottom - it.box.top) * it.confidence }
        val issues = mutableListOf<CompositionIssue>()
        if (primary == null) {
            issues += CompositionIssue("NO_SUBJECT", "没有识别到主体，可点击画面指认主体")
            return CompositionResult(
                passed = false,
                primarySubject = null,
                subjectHeightRatio = null,
                headroomRatio = null,
                centerOffset = null,
                thirdsOffset = null,
                horizonRollDeg = imu?.screenRollDeg ?: imu?.rollDeg,
                issues = issues
            )
        }
        val box = primary.box
        val heightRatio = (box.bottom - box.top).coerceIn(0f, 1f)
        val headroom = box.top.coerceIn(0f, 1f)
        val centerX = ((box.left + box.right) / 2f).coerceIn(0f, 1f)
        val centerOffset = abs(centerX - 0.5f)
        val thirdsOffset = minOf(abs(centerX - 1f / 3f), abs(centerX - 2f / 3f))
        if (heightRatio < target.minSubjectHeightRatio) {
            issues += CompositionIssue("SUBJECT_TOO_SMALL", "主体偏小，可以靠近一些或放大画面")
        }
        if (heightRatio > target.maxSubjectHeightRatio) {
            issues += CompositionIssue("SUBJECT_TOO_LARGE", "主体过大，可以后退一些或保持更多环境")
        }
        if (headroom < target.minHeadroomRatio) {
            issues += CompositionIssue("HEADROOM_TOO_SMALL", "头顶空间不足，稍微抬高手机或让主体下移")
        }
        if (centerOffset > target.centerTolerance && thirdsOffset > target.thirdsTolerance) {
            if (centerX < 0.5f) {
                issues += CompositionIssue("SUBJECT_LEFT", "主体偏左，可向右微调")
            } else {
                issues += CompositionIssue("SUBJECT_RIGHT", "主体偏右，可向左微调")
            }
        }
        imu?.let {
            val rollValue = it.screenRollDeg ?: it.rollDeg
            val roll = abs(rollValue)
            if (roll > target.horizonToleranceDeg) {
                issues += CompositionIssue(
                    "HORIZON_TILT",
                    if (rollValue > 0f) "画面向右倾斜，稍微向左回正" else "画面向左倾斜，稍微向右回正"
                )
            }
        }
        return CompositionResult(
            passed = issues.isEmpty(),
            primarySubject = primary,
            subjectHeightRatio = heightRatio,
            headroomRatio = headroom,
            centerOffset = centerOffset,
            thirdsOffset = thirdsOffset,
            horizonRollDeg = imu?.screenRollDeg ?: imu?.rollDeg,
            issues = issues
        )
    }
}
