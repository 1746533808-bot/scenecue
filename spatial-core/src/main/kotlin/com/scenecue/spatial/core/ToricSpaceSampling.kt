package com.scenecue.spatial.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class DualSubjectConstraint(
    val objectIdA: Int,
    val objectIdB: Int,
    val worldA: Vec3,
    val worldB: Vec3,
    val targetX_A: Float = 0.35f,
    val targetX_B: Float = 0.65f,
    val targetY_A: Float = 0.50f,
    val targetY_B: Float = 0.50f
)

enum class DualSubjectCandidateSource {
    TORIC,
    FALLBACK
}

data class ToricSpaceConfig(
    val maxCandidates: Int = 12,
    val maxAzimuthDeg: Float = 180f,
    val azimuthSamples: Int = 13,
    val distanceFactors: List<Float> = listOf(0.70f, 0.85f, 1.0f, 1.20f, 1.45f),
    val currentDistanceFactors: List<Float> = listOf(0.70f, 0.90f, 1.0f, 1.25f, 1.60f),
    val heightOffsets: List<Float> = listOf(-0.25f, 0f, 0.25f),
    val minBaselineMeters: Float = 0.15f,
    val minDistanceMeters: Float = 0.6f,
    val maxDistanceMeters: Float = 8f,
    val minSeparationMeters: Float = 0.20f,
    val maxAcceptableLayoutError: Float = 0.08f,
    val edgeMargin: Float = 0.03f,
    val localRefinePasses: Int = 2
)

data class ToricCameraCandidate(
    val id: String,
    val label: String,
    val pose: PoseWC,
    val source: DualSubjectCandidateSource,
    val projectedA: ProjectedPoint?,
    val projectedB: ProjectedPoint?,
    val normA: Pair<Float, Float>?,
    val normB: Pair<Float, Float>?,
    val layoutError: Float,
    val azimuthDeg: Float,
    val distanceMeters: Float,
    val heightMeters: Float
)

/**
 * Paper [3] Toric Space-inspired dual-subject sampling:
 * - desired normalized image positions of A/B define the target ray/layout constraint;
 * - camera candidates are searched over azimuth around the pair midpoint, estimated distance
 *   and height, then locally refined to reduce projection layout error;
 * - if two-subject geometry is unreliable, fallback to local sampling around the current view.
 */
class ToricSpaceSampler {

    fun layoutError(
        pose: PoseWC,
        camera: CameraModel,
        dual: DualSubjectConstraint,
        config: ToricSpaceConfig = ToricSpaceConfig()
    ): Float = evaluateLayout(pose, camera, dual, config).error

    private data class LayoutProjection(
        val error: Float,
        val projectedA: ProjectedPoint?,
        val projectedB: ProjectedPoint?,
        val normA: Pair<Float, Float>?,
        val normB: Pair<Float, Float>?
    )

    private data class Params(
        val azimuthDeg: Float,
        val distance: Float,
        val height: Float
    )

    fun generate(
        dual: DualSubjectConstraint,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        config: ToricSpaceConfig = ToricSpaceConfig()
    ): List<ToricCameraCandidate> {
        require(sourceCamera.width > 0 && sourceCamera.height > 0) { "invalid camera" }
        val midpoint = (dual.worldA + dual.worldB) * 0.5f
        val baseline = Vec3(
            dual.worldB.x - dual.worldA.x,
            0f,
            dual.worldB.z - dual.worldA.z
        )
        val baselineLength = baseline.length()
        if (baselineLength < config.minBaselineMeters) {
            return fallbackCandidates(dual, currentPose, sourceCamera, config)
        }
        val currentPosition = currentPose.cameraPosition()
        val toMid = Vec3(midpoint.x - currentPosition.x, 0f, midpoint.z - currentPosition.z)
        val currentDistance = toMid.length().coerceAtLeast(config.minDistanceMeters * 0.5f)
        val b = baseline * (1f / baselineLength)
        val normal = Vec3(-b.z, 0f, b.x)
        val camSide = Vec3(currentPosition.x - midpoint.x, 0f, currentPosition.z - midpoint.z).dot(normal)
        val nSide = if (camSide >= 0f) normal else normal * -1f

        val desiredPixelA = dual.targetX_A * sourceCamera.width
        val desiredPixelB = dual.targetX_B * sourceCamera.width
        val thetaA = atan(((desiredPixelA - sourceCamera.cx) / sourceCamera.fx).toDouble())
        val thetaB = atan(((desiredPixelB - sourceCamera.cx) / sourceCamera.fx).toDouble())
        val desiredSeparation = abs(thetaB - thetaA).toFloat().coerceIn(
            (2f * PI / 180f).toFloat(),
            (120f * PI / 180f).toFloat()
        )
        val estimatedDistance = (
            (baselineLength * 0.5f) / tan((desiredSeparation * 0.5f).toDouble()).toFloat()
            ).coerceIn(config.minDistanceMeters, config.maxDistanceMeters)
        val distances = (
            config.distanceFactors.map { estimatedDistance * it } +
                config.currentDistanceFactors.map { currentDistance * it }
            ).map { it.coerceIn(config.minDistanceMeters, config.maxDistanceMeters) }
            .distinctBy { (it * 20f).toInt() }
        val azimuthSamples = config.azimuthSamples.coerceAtLeast(1)
        val azimuths = if (azimuthSamples == 1) {
            listOf(0f)
        } else {
            (0 until azimuthSamples).map { index ->
                -config.maxAzimuthDeg + (2f * config.maxAzimuthDeg) * index / (azimuthSamples - 1).toFloat()
            }
        }
        val heights = config.heightOffsets.map { currentPosition.y + it }
        val grid = mutableListOf<ToricCameraCandidate>()
        var counter = 0
        var bestParams: Params? = null
        var bestLayout: LayoutProjection? = null
        for (distance in distances) {
            for (azimuth in azimuths) {
                for (height in heights) {
                    val params = Params(azimuth, distance, height)
                    val pose = toricPose(midpoint, nSide, b, params)
                    val layout = evaluateLayout(pose, sourceCamera, dual, config)
                    val candidate = buildCandidate(
                        id = "toric-${counter++}",
                        label = "toric_az${azimuth.toInt()}_d${fmt(distance)}_h${fmt(height)}",
                        pose = pose,
                        source = DualSubjectCandidateSource.TORIC,
                        layout = layout,
                        azimuthDeg = azimuth,
                        distanceMeters = distance,
                        heightMeters = height
                    )
                    grid += candidate
                    if (bestLayout == null || layout.error < bestLayout.error) {
                        bestLayout = layout
                        bestParams = params
                    }
                }
            }
        }
        if (bestParams != null && bestLayout != null) {
            val refined = refineLocally(
                midpoint = midpoint,
                nSide = nSide,
                b = b,
                camera = sourceCamera,
                dual = dual,
                config = config,
                start = bestParams,
                startError = bestLayout.error,
                startId = counter,
                minHeight = currentPosition.y + (config.heightOffsets.minOrNull() ?: 0f) - 0.05f,
                maxHeight = currentPosition.y + (config.heightOffsets.maxOrNull() ?: 0f) + 0.05f
            )
            if (refined != null) grid += refined
        }
        val inFront = grid.filter {
            it.projectedA != null && it.projectedB != null
        }.sortedBy { it.layoutError }
        if (inFront.isEmpty()) {
            return fallbackCandidates(dual, currentPose, sourceCamera, config)
        }
        val deduped = mutableListOf<ToricCameraCandidate>()
        for (candidate in inFront) {
            if (deduped.any {
                    (it.pose.translation - candidate.pose.translation).length() < config.minSeparationMeters
                }
            ) continue
            deduped += candidate
            if (deduped.size >= config.maxCandidates.coerceAtLeast(1)) break
        }
        return deduped
    }

    private fun refineLocally(
        midpoint: Vec3,
        nSide: Vec3,
        b: Vec3,
        camera: CameraModel,
        dual: DualSubjectConstraint,
        config: ToricSpaceConfig,
        start: Params,
        startError: Float,
        startId: Int,
        minHeight: Float,
        maxHeight: Float
    ): ToricCameraCandidate? {
        if (config.localRefinePasses <= 0) return null
        var best = start
        var bestError = startError
        var steps = floatArrayOf(
            (config.maxAzimuthDeg * 2f / config.azimuthSamples.coerceAtLeast(1).toFloat()) * 0.5f,
            (best.distance * 0.12f).coerceAtLeast(0.05f),
            0.08f
        )
        repeat(config.localRefinePasses.coerceAtMost(4)) {
            var improved = true
            var guard = 0
            while (improved && guard < 12) {
                improved = false
                guard++
                for (dim in 0..2) {
                    for (sign in listOf(-1f, 1f)) {
                        val delta = steps[dim] * sign
                        val next = when (dim) {
                            0 -> best.copy(azimuthDeg = (best.azimuthDeg + delta).coerceIn(
                                -config.maxAzimuthDeg, config.maxAzimuthDeg
                            ))
                            1 -> best.copy(distance = (best.distance + delta).coerceIn(
                                config.minDistanceMeters, config.maxDistanceMeters
                            ))
                            else -> best.copy(
                                height = (best.height + delta).coerceIn(minHeight, maxHeight)
                            )
                        }
                        val pose = toricPose(midpoint, nSide, b, next)
                        val layout = evaluateLayout(pose, camera, dual, config)
                        if (layout.error < bestError - 1e-5f) {
                            best = next
                            bestError = layout.error
                            improved = true
                        }
                    }
                }
            }
            for (i in steps.indices) steps[i] *= 0.5f
        }
        val pose = toricPose(midpoint, nSide, b, best)
        val layout = evaluateLayout(pose, camera, dual, config)
        return buildCandidate(
            id = "toric-${startId}-refined",
            label = "toric_refined",
            pose = pose,
            source = DualSubjectCandidateSource.TORIC,
            layout = layout,
            azimuthDeg = best.azimuthDeg,
            distanceMeters = best.distance,
            heightMeters = best.height
        )
    }

    private fun toricPose(midpoint: Vec3, nSide: Vec3, b: Vec3, params: Params): PoseWC {
        val theta = params.azimuthDeg * PI.toFloat() / 180f
        val dir = nSide * cos(theta) + b * sin(theta)
        val position = Vec3(
            midpoint.x + dir.x * params.distance,
            params.height,
            midpoint.z + dir.z * params.distance
        )
        return PoseWC.lookAt(position, midpoint)
    }

    private fun evaluateLayout(
        pose: PoseWC,
        camera: CameraModel,
        dual: DualSubjectConstraint,
        config: ToricSpaceConfig
    ): LayoutProjection {
        val inverse = pose.inverse()
        val pcA = inverse.transformPoint(dual.worldA)
        val pcB = inverse.transformPoint(dual.worldB)
        val projA = camera.project(pcA)
        val projB = camera.project(pcB)
        if (projA == null || projB == null || projA.depth < 0.12f || projB.depth < 0.12f) {
            return LayoutProjection(10f, projA, projB, null, null)
        }
        val xa = projA.u / camera.width.toFloat()
        val ya = projA.v / camera.height.toFloat()
        val xb = projB.u / camera.width.toFloat()
        val yb = projB.v / camera.height.toFloat()
        var error = 0f
        error += (xa - dual.targetX_A) * (xa - dual.targetX_A)
        error += (xb - dual.targetX_B) * (xb - dual.targetX_B)
        error += 0.35f * (ya - dual.targetY_A) * (ya - dual.targetY_A)
        error += 0.35f * (yb - dual.targetY_B) * (yb - dual.targetY_B)
        val expectedOrder = dual.targetX_A <= dual.targetX_B
        if ((expectedOrder && xa >= xb) || (!expectedOrder && xa <= xb)) {
            error += 0.5f
        }
        error += marginPenalty(xa, config.edgeMargin)
        error += marginPenalty(xb, config.edgeMargin)
        error += marginPenalty(ya, config.edgeMargin)
        error += marginPenalty(yb, config.edgeMargin)
        return LayoutProjection(
            error = error,
            projectedA = projA,
            projectedB = projB,
            normA = xa to ya,
            normB = xb to yb
        )
    }

    private fun marginPenalty(value: Float, margin: Float): Float {
        return when {
            value < margin -> (margin - value) * (margin - value) * 2f
            value > 1f - margin -> (value - (1f - margin)) * (value - (1f - margin)) * 2f
            else -> 0f
        }
    }

    private fun fallbackCandidates(
        dual: DualSubjectConstraint,
        currentPose: PoseWC,
        camera: CameraModel,
        config: ToricSpaceConfig
    ): List<ToricCameraCandidate> {
        val midpoint = (dual.worldA + dual.worldB) * 0.5f
        val current = currentPose.cameraPosition()
        var forward = Vec3(midpoint.x - current.x, 0f, midpoint.z - current.z)
        if (forward.length() < 0.05f) {
            val cameraForward = currentPose.cameraForward()
            forward = Vec3(cameraForward.x, 0f, cameraForward.z)
        }
        if (forward.length() < 0.05f) forward = Vec3(0f, 0f, 1f)
        forward = forward.normalized()
        val right = forward.cross(Vec3.UP).normalized()
        val lateralOffsets = listOf(-0.6f, 0f, 0.6f)
        val depthOffsets = listOf(-0.4f, 0f, 0.4f)
        val heightOffsets = listOf(-0.2f, 0.2f)
        val result = mutableListOf<ToricCameraCandidate>()
        var index = 0
        fun add(position: Vec3, label: String) {
            val pose = PoseWC.lookAt(position, midpoint)
            val layout = evaluateLayout(pose, camera, dual, config)
            result += buildCandidate(
                id = "fallback-${index++}",
                label = label,
                pose = pose,
                source = DualSubjectCandidateSource.FALLBACK,
                layout = layout,
                azimuthDeg = 0f,
                distanceMeters = (position - midpoint).length(),
                heightMeters = position.y
            )
        }
        add(current, "fallback_current")
        for (depth in depthOffsets) {
            for (lateral in lateralOffsets) {
                for (height in heightOffsets) {
                    val position = current + forward * depth + right * lateral + Vec3.UP * height
                    add(position, "fallback_l${lateral}_d${depth}_h${height}")
                }
            }
        }
        return result
            .filter { it.projectedA != null && it.projectedB != null }
            .sortedBy { it.layoutError }
            .let { sorted ->
                val deduped = mutableListOf<ToricCameraCandidate>()
                for (candidate in sorted) {
                    if (deduped.any {
                            (it.pose.translation - candidate.pose.translation).length() <
                                config.minSeparationMeters
                        }
                    ) continue
                    deduped += candidate
                    if (deduped.size >= config.maxCandidates.coerceAtLeast(1)) break
                }
                deduped
            }
    }

    private fun buildCandidate(
        id: String,
        label: String,
        pose: PoseWC,
        source: DualSubjectCandidateSource,
        layout: LayoutProjection,
        azimuthDeg: Float,
        distanceMeters: Float,
        heightMeters: Float
    ): ToricCameraCandidate = ToricCameraCandidate(
        id = id,
        label = label,
        pose = pose,
        source = source,
        projectedA = layout.projectedA,
        projectedB = layout.projectedB,
        normA = layout.normA,
        normB = layout.normB,
        layoutError = layout.error,
        azimuthDeg = azimuthDeg,
        distanceMeters = distanceMeters,
        heightMeters = heightMeters
    )

    private fun fmt(value: Float): String = String.format(Locale.US, "%.1f", value)
}

data class ToricCandidateEvaluation(
    val candidate: ToricCameraCandidate,
    val evaluated: EvaluatedCandidate,
    val layoutScore: Float,
    val score: Float,
    val accepted: Boolean,
    val rejectionReasons: List<String>
)

data class ToricPlanningResult(
    val candidates: List<ToricCandidateEvaluation>,
    val accepted: List<ToricCandidateEvaluation>,
    val rejected: List<ToricCandidateEvaluation>,
    val best: ToricCandidateEvaluation?,
    val message: String
)

/**
 * Evaluates Toric/fallback dual-subject camera candidates with the same deterministic
 * visibility/framing/ground/foreground hard constraints as single-subject planning.
 */
class ToricCameraPlanner(
    private val sampler: ToricSpaceSampler = ToricSpaceSampler(),
    private val planner: CameraCandidatePlanner = CameraCandidatePlanner()
) {

    fun plan(
        sceneCloud: ColoredPointCloud,
        dual: DualSubjectConstraint,
        currentPose: PoseWC,
        sourceCamera: CameraModel,
        framing: FramingTarget = FramingTarget(),
        renderWidth: Int = 160,
        renderHeight: Int = 120,
        groundMap: TraversabilityMap? = null,
        clearanceMeters: Float = 0.30f,
        maxPathLengthMeters: Float = 12f,
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy(),
        toricConfig: ToricSpaceConfig = ToricSpaceConfig()
    ): ToricPlanningResult {
        val targetIds = setOf(dual.objectIdA, dual.objectIdB)
        val midpoint = (dual.worldA + dual.worldB) * 0.5f
        val generated = sampler.generate(dual, currentPose, sourceCamera, toricConfig)
        val evaluations = generated.map { candidate ->
            val targetDistance = max((midpoint - currentPose.translation).length(), 0.1f)
            val evaluated = planner.evaluatePose(
                id = candidate.id,
                label = candidate.label,
                pose = candidate.pose,
                sceneCloud = sceneCloud,
                targetObjectIds = targetIds,
                targetWorld = midpoint,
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
            val reasons = evaluated.rejectionReasons.toMutableList()
            if (candidate.layoutError > toricConfig.maxAcceptableLayoutError) {
                reasons += "DUAL_LAYOUT_ERROR"
            }
            val inFrame = candidate.normA?.let { (xa, ya) ->
                candidate.normB?.let { (xb, yb) ->
                    xa in 0f..1f && xb in 0f..1f && ya in 0f..1f && yb in 0f..1f
                }
            } ?: false
            if (!inFrame) reasons += "DUAL_SUBJECT_OUT_OF_FRAME"
            val orderedReasons = reasons.distinct()
            val accepted = orderedReasons.isEmpty() && evaluated.accepted
            val layoutScore = (1f - candidate.layoutError.coerceIn(0f, 1f))
            val score = (evaluated.score * (0.75f + 0.25f * layoutScore)).coerceIn(0f, 1f)
            ToricCandidateEvaluation(
                candidate = candidate,
                evaluated = evaluated,
                layoutScore = layoutScore,
                score = score,
                accepted = accepted,
                rejectionReasons = orderedReasons
            )
        }.sortedByDescending { it.score }
        val accepted = evaluations.filter { it.accepted }
        val rejected = evaluations.filter { !it.accepted }
        val best = accepted.firstOrNull()
        val message = if (best != null) {
            "生成 ${evaluations.size} 个双主体候选，${accepted.size} 个通过；" +
                "推荐 ${best.candidate.id}（布局误差 ${fmt(best.candidate.layoutError)}，" +
                "评分 ${fmt(best.score)}）"
        } else {
            "没有满足双主体构图/可见性/遮挡约束的候选"
        }
        return ToricPlanningResult(
            candidates = evaluations,
            accepted = accepted,
            rejected = rejected,
            best = best,
            message = message
        )
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.3f", value)
}
