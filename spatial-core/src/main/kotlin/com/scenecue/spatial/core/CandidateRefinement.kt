package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.max
import java.util.Locale

/**
 * Scene-versioned failure memory inspired by PhotoFlow's region memory/dead-zone suppression:
 * rejected local refinement positions are remembered for the current scene version so later
 * rounds do not repeatedly test the same bad area. Changing the scene version clears memory
 * (subject/scene changed => directions may become valid again).
 */
data class RejectedRegion(
    val center: Vec3,
    val reason: String,
    val hits: Int
)

class RejectedRegionMemory(private val maxEntries: Int = 64) {
    private data class Entry(
        var center: Vec3,
        var reason: String,
        var hits: Int
    )

    private val entries = mutableListOf<Entry>()
    private var sceneVersion: Long? = null

    fun ensureVersion(version: Long) {
        if (sceneVersion != version) {
            sceneVersion = version
            entries.clear()
        }
    }

    fun record(
        position: Vec3,
        reasons: List<String>,
        sceneVersion: Long,
        mergeRadiusMeters: Float = 0.20f
    ) {
        ensureVersion(sceneVersion)
        if (reasons.isEmpty()) return
        val reason = reasons.joinToString(",")
        val existing = entries.firstOrNull { (it.center - position).length() <= mergeRadiusMeters }
        if (existing != null) {
            existing.center = position
            existing.reason = reason
            existing.hits++
            return
        }
        entries += Entry(position, reason, 1)
        while (entries.size > maxEntries.coerceAtLeast(1)) {
            entries.removeAt(0)
        }
    }

    fun isSuppressed(position: Vec3, radiusMeters: Float, sceneVersion: Long): Boolean {
        ensureVersion(sceneVersion)
        return entries.any { (it.center - position).length() <= radiusMeters }
    }

    fun snapshot(): List<RejectedRegion> = entries.map {
        RejectedRegion(center = it.center, reason = it.reason, hits = it.hits)
    }

    fun clear() {
        entries.clear()
        sceneVersion = null
    }
}

data class RefinementConfig(
    val maxRounds: Int = 2,
    val lateralStepMeters: Float = 0.25f,
    val depthStepMeters: Float = 0.25f,
    val heightStepMeters: Float = 0.15f,
    val minScoreGain: Float = 0.02f,
    val minVisitedSeparationMeters: Float = 0.08f,
    val deadZoneSuppressRadiusMeters: Float = 0.16f,
    val diagonalSteps: Boolean = true,
    val enableHighExplore: Boolean = true,
    val highExploreMultiplier: Float = 1.6f,
    val sceneVersion: Long = 0L
)

data class CandidateRefinementRound(
    val round: Int,
    val tested: Int,
    val skippedDeadZone: Int,
    val skippedVisited: Int,
    val accepted: Int,
    val promotedCandidateId: String?,
    val bestNeighborScore: Float?,
    val gain: Float,
    val rolledBack: Boolean
)

data class CandidateSearchResult(
    val initialPlan: CandidatePlan,
    val finalBest: EvaluatedCandidate?,
    val rounds: List<CandidateRefinementRound>,
    val rejectedRegions: List<RejectedRegion>,
    val message: String
)

/**
 * Iterative local repair around the initial candidate winner:
 * PhotoFlow [1] keeps the incumbent and suppresses failed regions; Before the Shutter [2]
 * checkpoints the frontier and rolls back when a branch does not improve enough.
 */
class CameraCandidateSearch(
    private val planner: CameraCandidatePlanner = CameraCandidatePlanner(),
    private val deadZoneMemory: RejectedRegionMemory = RejectedRegionMemory()
) {

    fun search(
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
        foregroundPolicy: ForegroundObstructionPolicy = ForegroundObstructionPolicy(),
        config: RefinementConfig = RefinementConfig()
    ): CandidateSearchResult {
        require(targetObjectIds.isNotEmpty()) { "targetObjectIds must not be empty" }
        deadZoneMemory.ensureVersion(config.sceneVersion)
        val initialPlan = planner.plan(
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
        val initialWinner = initialPlan.best
        if (initialWinner == null) {
            return CandidateSearchResult(
                initialPlan = initialPlan,
                finalBest = null,
                rounds = emptyList(),
                rejectedRegions = deadZoneMemory.snapshot(),
                message = "初筛无通过硬约束的候选，无法局部细化"
            )
        }
        var incumbent: EvaluatedCandidate = initialWinner
        val visited = initialPlan.evaluated.map { it.pose.translation }.toMutableList()
        val rounds = mutableListOf<CandidateRefinementRound>()
        val maxRounds = config.maxRounds.coerceAtLeast(0)
        var exploreScale = 1f

        for (round in 1..maxRounds) {
            val offsets = localOffsets(incumbent.pose, targetWorld, config, exploreScale)
            var tested = 0
            var skippedDead = 0
            var skippedVisited = 0
            val acceptedNeighbors = mutableListOf<EvaluatedCandidate>()
            for ((index, position) in offsets.withIndex()) {
                if (visited.any { (it - position).length() < config.minVisitedSeparationMeters }) {
                    skippedVisited++
                    continue
                }
                if (deadZoneMemory.isSuppressed(
                        position,
                        config.deadZoneSuppressRadiusMeters,
                        config.sceneVersion
                    )
                ) {
                    skippedDead++
                    continue
                }
                visited += position
                tested++
                val candidate = planner.evaluatePose(
                    id = "refine-r${round}-n${index}",
                    label = "refine_r${round}_n${index}",
                    pose = PoseWC.lookAt(position, targetWorld),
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
                if (candidate.accepted) {
                    acceptedNeighbors += candidate
                } else {
                    deadZoneMemory.record(
                        position = position,
                        reasons = candidate.rejectionReasons,
                        sceneVersion = config.sceneVersion
                    )
                }
            }
            val bestNeighbor = acceptedNeighbors.maxByOrNull { it.score }
            val bestNeighborScore = bestNeighbor?.score
            val gain = if (bestNeighbor != null) bestNeighbor.score - incumbent.score else 0f
            val promote = bestNeighbor != null && gain >= config.minScoreGain
            if (promote) {
                incumbent = bestNeighbor!!
                exploreScale = 1f
                rounds += CandidateRefinementRound(
                    round = round,
                    tested = tested,
                    skippedDeadZone = skippedDead,
                    skippedVisited = skippedVisited,
                    accepted = acceptedNeighbors.size,
                    promotedCandidateId = incumbent.id,
                    bestNeighborScore = bestNeighborScore,
                    gain = gain,
                    rolledBack = false
                )
            } else {
                rounds += CandidateRefinementRound(
                    round = round,
                    tested = tested,
                    skippedDeadZone = skippedDead,
                    skippedVisited = skippedVisited,
                    accepted = acceptedNeighbors.size,
                    promotedCandidateId = null,
                    bestNeighborScore = bestNeighborScore,
                    gain = gain,
                    rolledBack = true
                )
                // Keep the checkpointed incumbent. On rollback, optionally relocate the next
                // exploration ring further out (PhotoFlow high-explore relocation) instead of
                // re-testing the same local neighborhood.
                if (tested == 0 && !config.enableHighExplore) break
                if (config.enableHighExplore && round < maxRounds) {
                    exploreScale *= config.highExploreMultiplier.coerceAtLeast(1.05f)
                }
            }
        }
        val promotedCount = rounds.count { !it.rolledBack }
        val rolledBackCount = rounds.count { it.rolledBack }
        return CandidateSearchResult(
            initialPlan = initialPlan,
            finalBest = incumbent,
            rounds = rounds,
            rejectedRegions = deadZoneMemory.snapshot(),
            message = "初筛 ${initialWinner.id}（${fmt(initialWinner.score)}）→ 细化后 " +
                "${incumbent.id}（${fmt(incumbent.score)}）；" +
                "采纳 $promotedCount 轮，回滚 $rolledBackCount 轮，" +
                "死区 ${deadZoneMemory.snapshot().size} 个"
        )
    }

    private fun localOffsets(
        incumbentPose: PoseWC,
        targetWorld: Vec3,
        config: RefinementConfig,
        scale: Float
    ): List<Vec3> {
        val position = incumbentPose.translation
        var forward = Vec3(targetWorld.x - position.x, 0f, targetWorld.z - position.z)
        if (forward.length() < 0.05f) {
            val cameraForward = incumbentPose.cameraForward()
            forward = Vec3(cameraForward.x, 0f, cameraForward.z)
        }
        if (forward.length() < 0.05f) forward = Vec3(0f, 0f, 1f)
        forward = forward.normalized()
        val right = forward.cross(Vec3.UP).normalized()
        val lateral = right * (config.lateralStepMeters * scale)
        val depth = forward * (config.depthStepMeters * scale)
        val height = Vec3.UP * (config.heightStepMeters * scale)
        val offsets = mutableListOf(
            position + lateral,
            position - lateral,
            position + depth,
            position - depth,
            position + height,
            position - height
        )
        if (config.diagonalSteps) {
            offsets += position + lateral + depth
            offsets += position + lateral - depth
            offsets += position - lateral + depth
            offsets += position - lateral - depth
        }
        return offsets
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)
}
