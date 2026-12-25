package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.max

data class FramingTarget(
    val minHeightRatio: Float = 0.18f,
    val maxHeightRatio: Float = 0.65f,
    val minHeadroomRatio: Float = 0.03f,
    val maxCenterOffset: Float = 0.35f,
    val minConservativeVisibility: Float = 0.65f,
    val maxTargetUnknownRatio: Float = 0.30f,
    val minTargetPixels: Int = 25,
    val allowClipping: Boolean = false
)

data class CandidateFraming(
    val minX: Int,
    val minY: Int,
    val maxX: Int,
    val maxY: Int,
    val heightRatio: Float,
    val headroomRatio: Float,
    val centerOffset: Float,
    val clipped: Boolean,
    val framingScore: Float
)

data class EvaluatedCandidate(
    val id: String,
    val label: String,
    val pose: PoseWC,
    val render: VirtualViewRenderer.TargetRenderResult,
    val visibility: TargetVisibility,
    val framing: CandidateFraming?,
    val path: PathPlan?,
    val movementCost: Float,
    val score: Float,
    val accepted: Boolean,
    val rejectionReasons: List<String>,
    val foregroundObstructionRatio: Float = 0f
)

data class CandidatePlan(
    val generatedCount: Int,
    val accepted: List<EvaluatedCandidate>,
    val rejected: List<EvaluatedCandidate>,
    val rejectionSummary: Map<String, Int>,
    val message: String?,
    val evaluated: List<EvaluatedCandidate> = emptyList()
) {
    val best: EvaluatedCandidate? get() = accepted.firstOrNull()
    val current: EvaluatedCandidate?
        get() = evaluated.firstOrNull { it.label == "current" }
            ?: accepted.firstOrNull { it.label == "current" }
            ?: rejected.firstOrNull { it.label == "current" }
}

/**
 * M1/M2 deterministic candidate pose generation around a target:
 * current full pose + 3 lateral x 3 depth x 2 height positions (19 total by default).
 */
object CandidatePoseGenerator {

    fun generate(
        targetWorld: Vec3,
        currentPose: PoseWC,
        lateralOffsets: List<Float> = listOf(-0.8f, 0f, 0.8f),
        depthOffsets: List<Float> = listOf(-0.6f, 0f, 0.6f),
        heightOffsets: List<Float> = listOf(-0.25f, 0.30f)
    ): List<SampledView> {
        val cameraPosition = currentPose.cameraPosition()
        val toTarget = targetWorld - cameraPosition
        var forwardHorizontal = Vec3(toTarget.x, 0f, toTarget.z)
        if (forwardHorizontal.length() < 0.05f) {
            val cameraForward = currentPose.cameraForward()
            forwardHorizontal = Vec3(cameraForward.x, 0f, cameraForward.z)
            if (forwardHorizontal.length() < 0.05f) forwardHorizontal = Vec3(0f, 0f, 1f)
        }
        val forward = forwardHorizontal.normalized()
        val baseDistance = forwardHorizontal.length().coerceAtLeast(0.8f)
        // Right-handed Y-up world with CV camera axes: right = forward x up.
        val right = forward.cross(Vec3.UP).normalized()
        val baseHeight = cameraPosition.y
        val result = mutableListOf<SampledView>()
        result += SampledView("current", currentPose)
        var index = 0
        for (heightOffset in heightOffsets) {
            for (depthOffset in depthOffsets) {
                for (lateralOffset in lateralOffsets) {
                    val position = targetWorld -
                        forward * (baseDistance + depthOffset) +
                        right * lateralOffset +
                        Vec3(0f, baseHeight - targetWorld.y + heightOffset, 0f)
                    val label = when {
                        lateralOffset < -0.01f -> "left_${index + 1}"
                        lateralOffset > 0.01f -> "right_${index + 1}"
                        else -> "center_${index + 1}"
                    } + "_d${depthOffset}_h${heightOffset}"
                    result += SampledView(
                        label = label,
                        pose = PoseWC.lookAt(position, targetWorld)
                    )
                    index++
                }
            }
        }
        return result
    }
}

class CameraCandidatePlanner(
    private val renderer: VirtualViewRenderer = VirtualViewRenderer()
) {

    fun plan(
        sceneCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        targetWorld: Vec3,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget = FramingTarget(),
        renderWidth: Int = 160,
        renderHeight: Int = 120,
        minSeparationMeters: Float = 0.35f,
        groundMap: TraversabilityMap? = null,
        clearanceMeters: Float = 0.30f,
        maxPathLengthMeters: Float = 12f,
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy()
    ): CandidatePlan {
        require(targetObjectIds.isNotEmpty()) { "targetObjectIds must not be empty" }
        val poses = CandidatePoseGenerator.generate(targetWorld, currentPose)
        val evaluated = poses.mapIndexed { index, sampled ->
            evaluateCandidate(
                id = "cand-${index}",
                label = sampled.label,
                pose = sampled.pose,
                sceneCloud = sceneCloud,
                targetObjectIds = targetObjectIds,
                currentPose = currentPose,
                sourceCamera = sourceCamera,
                framing = framing,
                renderWidth = renderWidth,
                renderHeight = renderHeight,
                groundMap = groundMap,
                clearanceMeters = clearanceMeters,
                maxPathLengthMeters = maxPathLengthMeters,
                targetWorld = targetWorld,
                foregroundPolicy = foregroundPolicy
            )
        }
        val acceptedSorted = evaluated.filter { it.accepted }.sortedByDescending { it.score }
        val deduped = mutableListOf<EvaluatedCandidate>()
        for (candidate in acceptedSorted) {
            val tooClose = deduped.any { existing ->
                (existing.pose.translation - candidate.pose.translation).length() < minSeparationMeters
            }
            if (!tooClose) deduped += candidate
        }
        val rejected = evaluated.filter { !it.accepted }
        val rejectionSummary = evaluated
            .flatMap { it.rejectionReasons }
            .groupingBy { it }
            .eachCount()
        return CandidatePlan(
            generatedCount = evaluated.size,
            accepted = deduped,
            rejected = rejected,
            rejectionSummary = rejectionSummary,
            message = if (deduped.isEmpty()) {
                "无满足硬约束的候选机位（${rejectionSummary.entries.joinToString { "${it.key}×${it.value}" }}）"
            } else {
                "生成 ${evaluated.size} 个候选，通过硬约束并去重后保留 ${deduped.size} 个"
            },
            evaluated = evaluated
        )
    }

    fun evaluatePose(
        id: String,
        label: String,
        pose: PoseWC,
        sceneCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        targetWorld: Vec3,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget = FramingTarget(),
        renderWidth: Int = 160,
        renderHeight: Int = 120,
        groundMap: TraversabilityMap? = null,
        clearanceMeters: Float = 0.30f,
        maxPathLengthMeters: Float = 12f,
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy()
    ): EvaluatedCandidate = evaluateCandidate(
        id = id,
        label = label,
        pose = pose,
        sceneCloud = sceneCloud,
        targetObjectIds = targetObjectIds,
        currentPose = currentPose,
        sourceCamera = sourceCamera,
        framing = framing,
        renderWidth = renderWidth,
        renderHeight = renderHeight,
        groundMap = groundMap,
        clearanceMeters = clearanceMeters,
        maxPathLengthMeters = maxPathLengthMeters,
        targetWorld = targetWorld,
        foregroundPolicy = foregroundPolicy
    )

    private fun evaluateCandidate(
        id: String,
        label: String,
        pose: PoseWC,
        sceneCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget,
        renderWidth: Int,
        renderHeight: Int,
        groundMap: TraversabilityMap?,
        clearanceMeters: Float,
        maxPathLengthMeters: Float,
        targetWorld: Vec3,
        foregroundPolicy: ForegroundObstructionPolicy
    ): EvaluatedCandidate {
        val render = renderer.renderWithTargetVisibility(
            cloud = sceneCloud,
            virtualPose = pose,
            sourceCamera = sourceCamera,
            targetObjectIds = targetObjectIds,
            width = renderWidth,
            height = renderHeight
        )
        val visibility = render.visibility
        val framingResult = computeFraming(render.targetView, targetObjectIds)
        val rejection = mutableListOf<String>()
        if (!visibility.reliable || framingResult == null) {
            rejection += "TARGET_TOO_SMALL"
        }
        if (visibility.targetPixels > 0 &&
            visibility.conservativeVisibility < framing.minConservativeVisibility
        ) {
            rejection += "OCCLUDED_OR_UNKNOWN"
        }
        if (visibility.unknownRatio > framing.maxTargetUnknownRatio) {
            rejection += "TARGET_UNKNOWN"
        }
        if (framingResult != null) {
            if (framingResult.clipped && !framing.allowClipping) rejection += "TARGET_CLIPPED"
            if (framingResult.heightRatio < framing.minHeightRatio) rejection += "FRAMING_TOO_SMALL"
            if (framingResult.heightRatio > framing.maxHeightRatio) rejection += "FRAMING_TOO_LARGE"
            if (framingResult.headroomRatio < framing.minHeadroomRatio) rejection += "HEADROOM_TOO_SMALL"
            if (framingResult.centerOffset > framing.maxCenterOffset) rejection += "TARGET_OFF_CENTER"
        }
        val targetDistance = (targetWorld - pose.translation).length().coerceAtLeast(0.1f)
        val foregroundMetrics = ForegroundObstructionEvaluator.evaluate(
            sceneView = render.sceneView,
            targetObjectIds = targetObjectIds,
            targetDistanceMeters = targetDistance,
            policy = foregroundPolicy
        )
        if (foregroundPolicy.enabled &&
            foregroundMetrics.frameRatio > foregroundPolicy.maxFrameRatio
        ) {
            rejection += "FOREGROUND_OBSTRUCTION"
        }
        var path: PathPlan? = null
        var movementCost = ((pose.translation - currentPose.translation).length() / 5f)
            .coerceIn(0f, 1f)
        if (groundMap != null) {
            val position = pose.translation
            val clearance = groundMap.clearanceState(position.x, position.z, clearanceMeters)
            when (clearance) {
                ClearanceState.OUT_OF_BOUNDS -> rejection += "OUT_OF_MAP"
                ClearanceState.UNKNOWN -> rejection += "UNKNOWN_GROUND"
                ClearanceState.OCCUPIED -> rejection += "NO_CLEARANCE"
                ClearanceState.FREE -> {
                    val found = PathPlanner.findPath(
                        map = groundMap,
                        startX = currentPose.translation.x,
                        startZ = currentPose.translation.z,
                        goalX = position.x,
                        goalZ = position.z,
                        clearanceMeters = clearanceMeters
                    )
                    if (found == null) {
                        rejection += "NOT_REACHABLE"
                    } else if (found.lengthMeters > maxPathLengthMeters) {
                        rejection += "PATH_TOO_LONG"
                    } else {
                        path = found
                        movementCost = (found.lengthMeters / 5f).coerceIn(0f, 1f)
                    }
                }
            }
        }
        val heightFit = if (framingResult != null) {
            val mid = (framing.minHeightRatio + framing.maxHeightRatio) * 0.5f
            val half = max((framing.maxHeightRatio - framing.minHeightRatio) * 0.5f, 0.01f)
            (1f - abs(framingResult.heightRatio - mid) / half).coerceIn(0f, 1f)
        } else {
            0f
        }
        val centerFit = if (framingResult != null) {
            (1f - framingResult.centerOffset / max(framing.maxCenterOffset, 0.01f)).coerceIn(0f, 1f)
        } else {
            0f
        }
        val headroomFit = if (framingResult != null) {
            (1f - abs(framingResult.headroomRatio - 0.12f) / 0.25f).coerceIn(0f, 1f)
        } else {
            0f
        }
        val framingFit = 0.6f * heightFit + 0.25f * centerFit + 0.15f * headroomFit
        val foregroundPenalty = if (foregroundPolicy.enabled) {
            0.15f * foregroundMetrics.frameRatio.coerceIn(0f, 1f)
        } else {
            0f
        }
        val score = (
            0.55f * visibility.conservativeVisibility +
                0.30f * framingFit +
                0.05f * (1f - visibility.unknownRatio) -
                0.10f * movementCost -
                foregroundPenalty
            ).coerceIn(0f, 1f)
        val orderedReasons = rejection.distinct()
        return EvaluatedCandidate(
            id = id,
            label = label,
            pose = pose,
            render = render,
            visibility = visibility,
            framing = framingResult,
            path = path,
            movementCost = movementCost,
            score = score,
            accepted = orderedReasons.isEmpty(),
            rejectionReasons = orderedReasons,
            foregroundObstructionRatio = foregroundMetrics.frameRatio
        )
    }

    private fun computeFraming(
        targetView: VirtualView,
        targetObjectIds: Set<Int>
    ): CandidateFraming? {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var pixelCount = 0
        for (y in 0 until targetView.height) {
            for (x in 0 until targetView.width) {
                if (!targetView.isObserved(x, y)) continue
                if (targetView.supportAt(x, y) != SupportMask.OBSERVED) continue
                if (targetView.objectIdAt(x, y) !in targetObjectIds) continue
                pixelCount++
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
            }
        }
        if (pixelCount == 0) return null
        val heightRatio = (maxY - minY + 1).toFloat() / targetView.height.toFloat()
        val headroomRatio = minY.toFloat() / targetView.height.toFloat()
        val centerX = (minX + maxX) * 0.5f / targetView.width.toFloat()
        val centerOffset = abs(centerX - 0.5f)
        val clipped = minX <= 0 || minY <= 0 ||
            maxX >= targetView.width - 1 || maxY >= targetView.height - 1
        val framingScore = (
            0.6f * heightRatio.coerceIn(0f, 1f) +
                0.25f * (1f - centerOffset.coerceIn(0f, 0.5f) * 2f) +
                0.15f * headroomRatio.coerceIn(0f, 1f)
            ).coerceIn(0f, 1f)
        return CandidateFraming(
            minX = minX,
            minY = minY,
            maxX = maxX,
            maxY = maxY,
            heightRatio = heightRatio,
            headroomRatio = headroomRatio,
            centerOffset = centerOffset,
            clipped = clipped,
            framingScore = framingScore
        )
    }
}
