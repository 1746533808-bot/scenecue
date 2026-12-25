package com.scenecue.spatial.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class CameraPathKind(val displayName: String) {
    TRUCK_LEFT("向左横移"),
    TRUCK_RIGHT("向右横移"),
    DOLLY_IN("向前推进"),
    DOLLY_OUT("向后拉远"),
    ORBIT_LEFT("向左环绕"),
    ORBIT_RIGHT("向右环绕"),
    CRANE_UP("抬高机位"),
    CRANE_DOWN("降低机位")
}

data class CameraPathConfig(
    val truckMeters: Float = 0.60f,
    val dollyMeters: Float = 0.50f,
    val orbitDegrees: Float = 20f,
    val craneMeters: Float = 0.25f,
    val sampleCount: Int = 7,
    val durationMs: Long = 3000L,
    val refineOcclusionEdges: Boolean = true,
    val maxRefinePasses: Int = 2,
    val edgeVisibilityDelta: Float = 0.12f,
    val maxExtraSamples: Int = 8,
    val autoShortenOnMidFailure: Boolean = true,
    val shortenFactor: Float = 0.5f
)

data class CameraPathCandidate(
    val id: String,
    val kind: CameraPathKind,
    val label: String,
    val poseAt: (Float) -> PoseWC,
    val nominalEndPose: PoseWC,
    val nominalTravelMeters: Float
)

data class CameraPathFrame(
    val t: Float,
    val pose: PoseWC,
    val evaluated: EvaluatedCandidate,
    val outOfFrame: Boolean
)

data class CameraPathMetrics(
    val frameCount: Int,
    val worstConservativeVisibility: Float,
    val meanConservativeVisibility: Float,
    val worstVisibilityAtT: Float,
    val maxUnknownRatio: Float,
    val maxForegroundObstructionRatio: Float,
    val outOfFrameFrames: Int,
    val outOfFrameDurationMs: Float,
    val smoothness: Float,
    val maxTurnAngleDeg: Float,
    val maxOrientationStepDeg: Float,
    val pathLengthMeters: Float,
    val nominalTravelMeters: Float
)

data class EvaluatedCameraPath(
    val id: String,
    val kind: CameraPathKind,
    val label: String,
    val frames: List<CameraPathFrame>,
    val metrics: CameraPathMetrics,
    val accepted: Boolean,
    val rejectionReasons: List<String>,
    val score: Float
)

data class CameraPathPlan(
    val paths: List<EvaluatedCameraPath>,
    val accepted: List<EvaluatedCameraPath>,
    val rejected: List<EvaluatedCameraPath>,
    val best: EvaluatedCameraPath?,
    val message: String
)

object CameraPathGenerator {

    fun generate(
        startPose: PoseWC,
        targetWorld: Vec3,
        config: CameraPathConfig = CameraPathConfig(),
        amplitudeScale: Float = 1f
    ): List<CameraPathCandidate> {
        val scale = amplitudeScale.coerceAtLeast(0.05f)
        val start = startPose.cameraPosition()
        var forward = Vec3(targetWorld.x - start.x, 0f, targetWorld.z - start.z)
        if (forward.length() < 0.05f) {
            val cameraForward = startPose.cameraForward()
            forward = Vec3(cameraForward.x, 0f, cameraForward.z)
        }
        if (forward.length() < 0.05f) forward = Vec3(0f, 0f, 1f)
        forward = forward.normalized()
        val right = forward.cross(Vec3.UP).normalized()
        val horizontalDistance = sqrt(
            (targetWorld.x - start.x) * (targetWorld.x - start.x) +
                (targetWorld.z - start.z) * (targetWorld.z - start.z)
        )
        val result = mutableListOf<CameraPathCandidate>()
        var index = 0

        fun add(
            kind: CameraPathKind,
            poseAt: (Float) -> PoseWC
        ) {
            val endPose = poseAt(1f)
            result += CameraPathCandidate(
                id = "path-${index++}",
                kind = kind,
                label = kind.displayName,
                poseAt = poseAt,
                nominalEndPose = endPose,
                nominalTravelMeters = (endPose.translation - start).length()
            )
        }

        add(CameraPathKind.TRUCK_LEFT) { t ->
            val position = start - right * (config.truckMeters * scale * t)
            PoseWC.lookAt(position, targetWorld)
        }
        add(CameraPathKind.TRUCK_RIGHT) { t ->
            val position = start + right * (config.truckMeters * scale * t)
            PoseWC.lookAt(position, targetWorld)
        }
        val dollyIn = minOf(
            config.dollyMeters * scale,
            (horizontalDistance - 0.35f).coerceAtLeast(0.05f)
        )
        add(CameraPathKind.DOLLY_IN) { t ->
            val position = start + forward * (dollyIn * t)
            PoseWC.lookAt(position, targetWorld)
        }
        add(CameraPathKind.DOLLY_OUT) { t ->
            val position = start - forward * (config.dollyMeters * scale * t)
            PoseWC.lookAt(position, targetWorld)
        }
        val orbitAngleRad = config.orbitDegrees * scale * PI.toFloat() / 180f
        add(CameraPathKind.ORBIT_LEFT) { t -> orbitPose(start, targetWorld, -orbitAngleRad * t) }
        add(CameraPathKind.ORBIT_RIGHT) { t -> orbitPose(start, targetWorld, orbitAngleRad * t) }
        add(CameraPathKind.CRANE_UP) { t ->
            val position = start + Vec3.UP * (config.craneMeters * scale * t)
            PoseWC.lookAt(position, targetWorld)
        }
        add(CameraPathKind.CRANE_DOWN) { t ->
            val position = start - Vec3.UP * (config.craneMeters * scale * t)
            PoseWC.lookAt(position, targetWorld)
        }
        return result
    }

    private fun orbitPose(start: Vec3, target: Vec3, angleRad: Float): PoseWC {
        val vx = start.x - target.x
        val vz = start.z - target.z
        val c = cos(angleRad)
        val s = sin(angleRad)
        val position = Vec3(
            target.x + vx * c - vz * s,
            start.y,
            target.z + vx * s + vz * c
        )
        return PoseWC.lookAt(position, target)
    }
}

/**
 * Paper-guided short camera path simulation:
 * - CinemaTraj [9]: atomic truck/dolly/orbit/crane trajectories;
 * - new plan 3.7: sample start/middle/end, densify around occlusion transitions, record
 *   worst-frame visibility, out-of-frame duration, unknown ratio and motion smoothness.
 */
class CameraPathPlanner(
    private val planner: CameraCandidatePlanner = CameraCandidatePlanner()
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
        groundMap: TraversabilityMap? = null,
        clearanceMeters: Float = 0.30f,
        maxPathLengthMeters: Float = 12f,
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy(),
        config: CameraPathConfig = CameraPathConfig()
    ): CameraPathPlan {
        require(targetObjectIds.isNotEmpty()) { "targetObjectIds must not be empty" }
        val candidates = CameraPathGenerator.generate(currentPose, targetWorld, config)
        val initial = evaluate(
            paths = candidates,
            sceneCloud = sceneCloud,
            targetObjectIds = targetObjectIds,
            targetWorld = targetWorld,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = renderWidth,
            renderHeight = renderHeight,
            groundMap = groundMap,
            clearanceMeters = clearanceMeters,
            maxPathLengthMeters = maxPathLengthMeters,
            foregroundPolicy = foregroundPolicy,
            config = config
        )
        if (!config.autoShortenOnMidFailure) return initial
        val shortBases = CameraPathGenerator.generate(
            startPose = currentPose,
            targetWorld = targetWorld,
            config = config,
            amplitudeScale = config.shortenFactor
        ).associateBy { it.kind }
        val repairCandidates = initial.rejected
            .filter { it.rejectionReasons.contains("MID_PATH_OCCLUSION") }
            .mapNotNull { failed ->
                val base = shortBases[failed.kind] ?: return@mapNotNull null
                base.copy(
                    id = "${failed.id}-short${(config.shortenFactor * 100f).toInt()}",
                    label = "${failed.kind.displayName}（缩短${(config.shortenFactor * 100f).toInt()}%）"
                )
            }
        if (repairCandidates.isEmpty()) return initial
        val repaired = evaluate(
            paths = repairCandidates,
            sceneCloud = sceneCloud,
            targetObjectIds = targetObjectIds,
            targetWorld = targetWorld,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = renderWidth,
            renderHeight = renderHeight,
            groundMap = groundMap,
            clearanceMeters = clearanceMeters,
            maxPathLengthMeters = maxPathLengthMeters,
            foregroundPolicy = foregroundPolicy,
            config = config
        )
        val all = initial.paths + repaired.paths
        val accepted = all.filter { it.accepted }.sortedByDescending { it.score }
        val rejected = all.filter { !it.accepted }
        val best = accepted.firstOrNull()
        val message = if (best != null) {
            "生成 ${all.size} 条路径（含自动缩短修复 ${repaired.paths.size} 条），${accepted.size} 条全程通过；" +
                "推荐 ${best.id}（${best.label}），最差帧可见率 ${pct(best.metrics.worstConservativeVisibility)}，" +
                "出框 ${best.metrics.outOfFrameFrames} 帧，平滑度 ${fmt(best.metrics.smoothness)}"
        } else {
            "生成 ${all.size} 条路径（含自动缩短修复 ${repaired.paths.size} 条），均未全程通过；" +
                "建议调整机位或增加观测"
        }
        return CameraPathPlan(
            paths = all,
            accepted = accepted,
            rejected = rejected,
            best = best,
            message = message
        )
    }

    fun evaluate(
        paths: List<CameraPathCandidate>,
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
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy(),
        config: CameraPathConfig = CameraPathConfig()
    ): CameraPathPlan {
        val evaluated = paths.map { path ->
            evaluatePath(
                path = path,
                sceneCloud = sceneCloud,
                targetObjectIds = targetObjectIds,
                targetWorld = targetWorld,
                currentPose = currentPose,
                sourceCamera = sourceCamera,
                framing = framing,
                renderWidth = renderWidth,
                renderHeight = renderHeight,
                groundMap = groundMap,
                clearanceMeters = clearanceMeters,
                maxPathLengthMeters = maxPathLengthMeters,
                foregroundPolicy = foregroundPolicy,
                config = config
            )
        }
        val accepted = evaluated.filter { it.accepted }.sortedByDescending { it.score }
        val rejected = evaluated.filter { !it.accepted }
        val best = accepted.firstOrNull()
        val message = if (best != null) {
            "生成 ${evaluated.size} 条路径，${accepted.size} 条全程通过；推荐 ${best.id}（${best.label}），" +
                "最差帧可见率 ${pct(best.metrics.worstConservativeVisibility)}，" +
                "出框 ${best.metrics.outOfFrameFrames} 帧，" +
                "平滑度 ${fmt(best.metrics.smoothness)}"
        } else {
            val hadMidFailure = evaluated.any { it.rejectionReasons.contains("MID_PATH_OCCLUSION") }
            if (hadMidFailure) {
                "没有全程通过路径；检测到中段遮挡/出框，建议缩短路径或减小幅度"
            } else {
                "没有全程通过的短路径；请调整机位或增加观测"
            }
        }
        return CameraPathPlan(
            paths = evaluated,
            accepted = accepted,
            rejected = rejected,
            best = best,
            message = message
        )
    }

    private fun evaluatePath(
        path: CameraPathCandidate,
        sceneCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        targetWorld: Vec3,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget,
        renderWidth: Int,
        renderHeight: Int,
        groundMap: TraversabilityMap?,
        clearanceMeters: Float,
        maxPathLengthMeters: Float,
        foregroundPolicy: ForegroundObstructionPolicy,
        config: CameraPathConfig
    ): EvaluatedCameraPath {
        var frameCounter = 0
        fun evaluateAt(t: Float): CameraPathFrame {
            val pose = path.poseAt(t.coerceIn(0f, 1f))
            val evaluated = planner.evaluatePose(
                id = "${path.id}-f${frameCounter++}",
                label = "${path.label}@${(t * 100f).toInt()}%",
                pose = pose,
                sceneCloud = sceneCloud,
                targetObjectIds = targetObjectIds,
                targetWorld = targetWorld,
                currentPose = currentPose,
                sourceCamera = sourceCamera,
                framing = framing,
                renderWidth = renderWidth,
                renderHeight = renderHeight,
                groundMap = groundMap,
                clearanceMeters = clearanceMeters,
                maxPathLengthMeters = maxPathLengthMeters,
                foregroundPolicy = foregroundPolicy
            )
            val outOfFrame = evaluated.framing == null ||
                (evaluated.framing.clipped && !framing.allowClipping) ||
                !evaluated.visibility.reliable
            return CameraPathFrame(t = t, pose = pose, evaluated = evaluated, outOfFrame = outOfFrame)
        }

        val sampleCount = config.sampleCount.coerceAtLeast(2)
        var frames = (0 until sampleCount)
            .map { index -> evaluateAt(index.toFloat() / (sampleCount - 1).toFloat()) }
            .toMutableList()
        var extraSamples = 0
        if (config.refineOcclusionEdges && config.maxRefinePasses > 0) {
            val minGap = 0.45f / (sampleCount - 1).toFloat()
            var pass = 0
            while (pass < config.maxRefinePasses && extraSamples < config.maxExtraSamples) {
                val sorted = frames.sortedBy { it.t }
                val insertTs = mutableListOf<Float>()
                for (i in 0 until sorted.lastIndex) {
                    val a = sorted[i]
                    val b = sorted[i + 1]
                    if (b.t - a.t <= minGap) continue
                    if (!needsEdgeSample(a, b, config)) continue
                    insertTs += (a.t + b.t) * 0.5f
                    if (insertTs.size + extraSamples >= config.maxExtraSamples) break
                }
                if (insertTs.isEmpty()) break
                for (t in insertTs) {
                    frames += evaluateAt(t)
                    extraSamples++
                }
                frames = frames.sortedBy { it.t }.toMutableList()
                pass++
            }
        }
        frames = frames.sortedBy { it.t }.toMutableList()

        val acceptedFrames = frames.count { it.evaluated.accepted }
        val worstFrame = frames.minByOrNull { it.evaluated.visibility.conservativeVisibility }
        val worstVisibility = worstFrame?.evaluated?.visibility?.conservativeVisibility ?: 0f
        val meanVisibility = if (frames.isNotEmpty()) {
            frames.sumOf { it.evaluated.visibility.conservativeVisibility.toDouble() }.toFloat() / frames.size
        } else {
            0f
        }
        val maxUnknown = frames.maxOfOrNull { it.evaluated.visibility.unknownRatio } ?: 0f
        val maxForeground = frames.maxOfOrNull { it.evaluated.foregroundObstructionRatio } ?: 0f
        val outOfFrameFrames = frames.count { it.outOfFrame }
        var outOfFrameFraction = 0f
        if (frames.isNotEmpty()) {
            for (i in frames.indices) {
                val prevT = if (i == 0) 0f else (frames[i - 1].t + frames[i].t) * 0.5f
                val nextT = if (i == frames.lastIndex) 1f else (frames[i].t + frames[i + 1].t) * 0.5f
                if (frames[i].outOfFrame) outOfFrameFraction += (nextT - prevT)
            }
        }
        val outOfFrameDurationMs = config.durationMs * outOfFrameFraction.coerceIn(0f, 1f)

        var pathLength = 0f
        val directions = mutableListOf<Vec3>()
        var maxOrientationStepDeg = 0f
        for (i in 1 until frames.size) {
            val delta = frames[i].pose.translation - frames[i - 1].pose.translation
            val len = delta.length()
            pathLength += len
            if (len > 1e-4f) directions += delta * (1f / len)
            maxOrientationStepDeg = max(
                maxOrientationStepDeg,
                angleDeg(frames[i - 1].pose.cameraForward(), frames[i].pose.cameraForward())
            )
        }
        var maxTurnDeg = 0f
        for (i in 1 until directions.size) {
            maxTurnDeg = max(maxTurnDeg, angleDeg(directions[i - 1], directions[i]))
        }
        val smoothness = (
            1f -
                0.5f * (maxTurnDeg / 45f).coerceIn(0f, 1f) -
                0.5f * (maxOrientationStepDeg / 30f).coerceIn(0f, 1f)
            ).coerceIn(0f, 1f)

        val metrics = CameraPathMetrics(
            frameCount = frames.size,
            worstConservativeVisibility = worstVisibility,
            meanConservativeVisibility = meanVisibility,
            worstVisibilityAtT = worstFrame?.t ?: 0f,
            maxUnknownRatio = maxUnknown,
            maxForegroundObstructionRatio = maxForeground,
            outOfFrameFrames = outOfFrameFrames,
            outOfFrameDurationMs = outOfFrameDurationMs,
            smoothness = smoothness,
            maxTurnAngleDeg = maxTurnDeg,
            maxOrientationStepDeg = maxOrientationStepDeg,
            pathLengthMeters = pathLength,
            nominalTravelMeters = path.nominalTravelMeters
        )
        val reasons = mutableListOf<String>()
        for (frame in frames) {
            for (reason in frame.evaluated.rejectionReasons) {
                if (reason !in reasons) reasons += reason
            }
        }
        val endpointsAccepted = frames.firstOrNull()?.evaluated?.accepted == true &&
            frames.lastOrNull()?.evaluated?.accepted == true
        if (!frames.all { it.evaluated.accepted } && endpointsAccepted && acceptedFrames < frames.size) {
            if (frames.indices.any { i ->
                    i > 0 && i < frames.lastIndex && !frames[i].evaluated.accepted
                }
            ) {
                reasons += "MID_PATH_OCCLUSION"
            }
        }
        if (outOfFrameFrames > 0 && "PATH_TARGET_OUT_OF_FRAME" !in reasons) {
            reasons += "PATH_TARGET_OUT_OF_FRAME"
        }
        val accepted = frames.isNotEmpty() && frames.all { it.evaluated.accepted }
        val rawScore =
            0.45f * worstVisibility +
                0.20f * meanVisibility +
                0.10f * (1f - maxUnknown) +
                0.10f * (1f - maxForeground) +
                0.10f * smoothness -
                0.05f * (pathLength / 5f).coerceIn(0f, 1f)
        val score = rawScore.coerceIn(0f, 1f)
        return EvaluatedCameraPath(
            id = path.id,
            kind = path.kind,
            label = path.label,
            frames = frames,
            metrics = metrics,
            accepted = accepted,
            rejectionReasons = reasons.distinct(),
            score = score
        )
    }

    private fun needsEdgeSample(a: CameraPathFrame, b: CameraPathFrame, config: CameraPathConfig): Boolean {
        if (a.evaluated.accepted != b.evaluated.accepted) return true
        if (abs(a.evaluated.visibility.conservativeVisibility -
                b.evaluated.visibility.conservativeVisibility) > config.edgeVisibilityDelta
        ) return true
        if (abs(a.evaluated.visibility.unknownRatio - b.evaluated.visibility.unknownRatio) >
            config.edgeVisibilityDelta
        ) return true
        if (abs(a.evaluated.foregroundObstructionRatio - b.evaluated.foregroundObstructionRatio) > 0.15f) {
            return true
        }
        return false
    }

    private fun angleDeg(a: Vec3, b: Vec3): Float {
        val la = a.length()
        val lb = b.length()
        if (la < 1e-6f || lb < 1e-6f) return 0f
        val cosine = (a.dot(b) / (la * lb)).coerceIn(-1f, 1f)
        return acos(cosine) * 180f / PI.toFloat()
    }

    private fun pct(value: Float): String = "${(value * 100f).toInt()}%"

    private fun fmt(value: Float): String = "%.2f".format(java.util.Locale.US, value)
}
