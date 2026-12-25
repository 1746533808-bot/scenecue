package com.scenecue.spatial.core

import java.util.Locale
import kotlin.math.abs

enum class OcclusionDecisionKind {
    KEEP_POSITION,
    MOVE,
    NO_SOLUTION
}

data class CandidateDecisionSnapshot(
    val id: String,
    val label: String,
    val pose: PoseWC,
    val accepted: Boolean,
    val rejectionReasons: List<String>,
    val conservativeVisibility: Float,
    val possibleVisibility: Float,
    val unknownRatio: Float,
    val targetPixels: Int,
    val visiblePixels: Int,
    val occludedPixels: Int,
    val unknownPixels: Int,
    val heightRatio: Float?,
    val headroomRatio: Float?,
    val centerOffset: Float?,
    val score: Float,
    val movementCost: Float,
    val pathLengthMeters: Float?,
    val foregroundObstructionRatio: Float = 0f
)

data class OcclusionDecisionResult(
    val kind: OcclusionDecisionKind,
    val summary: String,
    val current: CandidateDecisionSnapshot?,
    val recommended: CandidateDecisionSnapshot?,
    val recommendedCandidate: EvaluatedCandidate?,
    val plan: CandidatePlan,
    val targetWorld: Vec3
)

/**
 * Deterministic geometry-only occlusion decision: evaluate current pose + candidate poses,
 * enforce visibility/framing/ground constraints, then recommend staying or moving.
 */
object OcclusionDecisionRunner {

    fun decide(
        sceneCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        targetWorld: Vec3,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget = FramingTarget(),
        renderWidth: Int = 320,
        renderHeight: Int = 240,
        minSeparationMeters: Float = 0.35f,
        groundMap: TraversabilityMap? = null,
        clearanceMeters: Float = 0.30f,
        maxPathLengthMeters: Float = 12f,
        minScoreGain: Float = 0.03f,
        renderOptions: RenderOptions = RenderOptions(),
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy()
    ): OcclusionDecisionResult {
        val plan = CameraCandidatePlanner(VirtualViewRenderer(renderOptions)).plan(
            sceneCloud = sceneCloud,
            targetObjectIds = targetObjectIds,
            targetWorld = targetWorld,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = renderWidth,
            renderHeight = renderHeight,
            minSeparationMeters = minSeparationMeters,
            groundMap = groundMap,
            clearanceMeters = clearanceMeters,
            maxPathLengthMeters = maxPathLengthMeters,
            foregroundPolicy = foregroundPolicy
        )
        val current = plan.current
        val currentSnapshot = current?.toDecisionSnapshot()
        val best = plan.best
        if (best == null) {
            val text = if (currentSnapshot == null) {
                "没有生成可评估的候选；请确认目标与深度数据"
            } else {
                "无满足硬约束的候选，无法给出可靠机位；" +
                    "当前原位：${visibilityText(currentSnapshot)}" +
                    rejectionText(currentSnapshot.rejectionReasons)
            }
            return OcclusionDecisionResult(
                kind = OcclusionDecisionKind.NO_SOLUTION,
                summary = text,
                current = currentSnapshot,
                recommended = null,
                recommendedCandidate = null,
                plan = plan,
                targetWorld = targetWorld
            )
        }
        val bestSnapshot = best.toDecisionSnapshot()
        if (current == null) {
            return OcclusionDecisionResult(
                kind = OcclusionDecisionKind.MOVE,
                summary = buildMoveSummary("未能单独评估原位", null, best, bestSnapshot, currentPose, targetWorld) +
                    "；${plan.message.orEmpty()}",
                current = null,
                recommended = bestSnapshot,
                recommendedCandidate = best,
                plan = plan,
                targetWorld = targetWorld
            )
        }
        if (current.accepted) {
            val scoreGain = best.score - current.score
            if (best.id == current.id || scoreGain < minScoreGain) {
                val extra = if (best.id == current.id) {
                    "原位已是几何最优。"
                } else {
                    "最优候选 ${best.id} 仅提升评分 ${fmt(scoreGain)}，不足以抵消移动成本。"
                }
                return OcclusionDecisionResult(
                    kind = OcclusionDecisionKind.KEEP_POSITION,
                    summary = "保持原位：${visibilityText(currentSnapshot!!)}；$extra",
                    current = currentSnapshot,
                    recommended = currentSnapshot,
                    recommendedCandidate = current,
                    plan = plan,
                    targetWorld = targetWorld
                )
            }
            return OcclusionDecisionResult(
                kind = OcclusionDecisionKind.MOVE,
                summary = buildMoveSummary(
                    "原位可见但可改善",
                    currentSnapshot,
                    best,
                    bestSnapshot,
                    currentPose,
                    targetWorld
                ),
                current = currentSnapshot,
                recommended = bestSnapshot,
                recommendedCandidate = best,
                plan = plan,
                targetWorld = targetWorld
            )
        }
        return OcclusionDecisionResult(
            kind = OcclusionDecisionKind.MOVE,
            summary = buildMoveSummary(
                "原位被硬约束拒绝",
                currentSnapshot,
                best,
                bestSnapshot,
                currentPose,
                targetWorld
            ),
            current = currentSnapshot,
            recommended = bestSnapshot,
            recommendedCandidate = best,
            plan = plan,
            targetWorld = targetWorld
        )
    }

    private fun buildMoveSummary(
        lead: String,
        current: CandidateDecisionSnapshot?,
        best: EvaluatedCandidate,
        bestSnapshot: CandidateDecisionSnapshot,
        currentPose: PoseWC,
        targetWorld: Vec3
    ): String {
        val shift = describeMovement(currentPose, best.pose, targetWorld)
        val change = if (current == null) {
            "，前景遮挡占画面 ${pct(bestSnapshot.foregroundObstructionRatio)}"
        } else {
            "，保守可见率 ${pct(current.conservativeVisibility)}→${pct(bestSnapshot.conservativeVisibility)}" +
                "，未知比例 ${pct(current.unknownRatio)}→${pct(bestSnapshot.unknownRatio)}" +
                "，前景遮挡占比 ${pct(current.foregroundObstructionRatio)}→" +
                "${pct(bestSnapshot.foregroundObstructionRatio)}"
        }
        val reasons = current?.let { rejectionText(it.rejectionReasons) }.orEmpty()
        return lead + reasons + "；推荐 ${best.id}（${best.label}）：$shift$change；" +
            "移动成本 ${fmt(bestSnapshot.movementCost)}，期望评分 ${fmt(bestSnapshot.score)}"
    }

    private fun describeMovement(currentPose: PoseWC, targetPose: PoseWC, targetWorld: Vec3): String {
        val delta = targetPose.translation - currentPose.translation
        val towardTarget = targetWorld - currentPose.translation
        var forward = Vec3(towardTarget.x, 0f, towardTarget.z)
        if (forward.length() < 0.05f) {
            val cameraForward = currentPose.cameraForward()
            forward = Vec3(cameraForward.x, 0f, cameraForward.z)
        }
        if (forward.length() < 0.05f) forward = Vec3(0f, 0f, 1f)
        forward = forward.normalized()
        val right = forward.cross(Vec3.UP).normalized()
        val lateral = delta.dot(right)
        val depth = delta.dot(forward)
        val vertical = delta.y
        val parts = mutableListOf<String>()
        if (abs(lateral) >= 0.15f) {
            parts += "${if (lateral > 0f) "向右" else "向左"}平移 ${formatDistance(abs(lateral))}"
        }
        if (abs(depth) >= 0.15f) {
            parts += "${if (depth > 0f) "后退" else "前进"} ${formatDistance(abs(depth))}"
        }
        if (abs(vertical) >= 0.08f) {
            parts += "${if (vertical > 0f) "抬高" else "降低"} ${formatDistance(abs(vertical))}"
        }
        return if (parts.isEmpty()) "保持位置并微调朝向" else parts.joinToString("、")
    }

    private fun formatDistance(meters: Float): String {
        val cm = (meters * 100f).toInt()
        return if (cm >= 100) "${meters.toString().take(4)}m" else "${cm}cm"
    }

    private fun visibilityText(s: CandidateDecisionSnapshot): String =
        "保守可见率 ${pct(s.conservativeVisibility)}（可能 ${pct(s.possibleVisibility)}），" +
            "V/O/U=${s.visiblePixels}/${s.occludedPixels}/${s.unknownPixels}，" +
            "目标未知 ${pct(s.unknownRatio)}，前景遮挡占画面 ${pct(s.foregroundObstructionRatio)}"

    private fun rejectionText(reasons: List<String>): String =
        if (reasons.isEmpty()) "" else "（${reasons.joinToString("、")}）"

    private fun pct(value: Float): String = "${(value * 100f).toInt()}%"

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)

    private fun EvaluatedCandidate.toDecisionSnapshot() = CandidateDecisionSnapshot(
        id = id,
        label = label,
        pose = pose,
        accepted = accepted,
        rejectionReasons = rejectionReasons,
        conservativeVisibility = visibility.conservativeVisibility,
        possibleVisibility = visibility.possibleVisibility,
        unknownRatio = visibility.unknownRatio,
        targetPixels = visibility.targetPixels,
        visiblePixels = visibility.visiblePixels,
        occludedPixels = visibility.occludedPixels,
        unknownPixels = visibility.unknownPixels,
        heightRatio = framing?.heightRatio,
        headroomRatio = framing?.headroomRatio,
        centerOffset = framing?.centerOffset,
        score = score,
        movementCost = movementCost,
        pathLengthMeters = path?.lengthMeters,
        foregroundObstructionRatio = foregroundObstructionRatio
    )
}
