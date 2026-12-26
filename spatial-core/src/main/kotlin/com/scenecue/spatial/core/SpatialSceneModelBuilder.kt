package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.ceil

data class SpatialTargetRegion(
    val objectId: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float = 1f,
    val centerDepthMeters: Float? = null,
    val depthToleranceMeters: Float? = null
) {
    init {
        require(objectId != 0) { "target objectId must be non-zero" }
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f)
        require(left < right && top < bottom) { "invalid normalized target bounds" }
    }

    fun contains(u: Float, v: Float, depthMeters: Float): Boolean {
        if (u !in left..right || v !in top..bottom) return false
        val center = centerDepthMeters ?: return true
        val tolerance = depthToleranceMeters ?: return true
        return abs(depthMeters - center) <= tolerance.coerceAtLeast(0.01f)
    }
}

data class SpatialSceneFrameInput(
    val rgbd: RgbdFrame,
    val targetRegions: List<SpatialTargetRegion>
)

data class SpatialBounds3(
    val min: Vec3,
    val max: Vec3
)

data class SpatialSceneModel(
    val cloud: ColoredPointCloud,
    val targetObjectIds: Set<Int>,
    val targetWorld: Vec3,
    val targetBounds: SpatialBounds3,
    val targetPointCount: Int,
    val targetConfidence: Float,
    val sourceFrameIds: List<Long>
)

data class SpatialSceneModelBuildResult(
    val model: SpatialSceneModel?,
    val scenePointCount: Int,
    val targetPointCount: Int,
    val reason: String?
)

/**
 * Builds a replayable local scene proxy from aligned RGB-D keyframes and detector/user regions.
 * Subject boxes are intersected with an optional depth band before labeling, so nearby or
 * background pixels inside a loose 2D box do not automatically become the target object.
 */
class SpatialSceneModelBuilder(
    private val voxelSizeMeters: Float = 0.04f,
    private val maxPoints: Int = 60_000,
    private val sampleStride: Int = 2,
    private val minTargetPoints: Int = 24
) {

    fun build(
        frames: List<SpatialSceneFrameInput>,
        targetObjectIds: Set<Int>,
        sampleStride: Int = this.sampleStride
    ): SpatialSceneModelBuildResult {
        if (frames.isEmpty()) return failed("NO_RGBD_FRAMES")
        if (targetObjectIds.isEmpty()) return failed("NO_TARGET_IDS")
        if (frames.none { frame -> frame.targetRegions.any { it.objectId in targetObjectIds } }) {
            return failed("NO_TARGET_REGIONS")
        }

        val regionsByFrame = frames.associate { it.rgbd.frameId to it.targetRegions }
        val cloud = CloudAccumulator(voxelSizeMeters, maxPoints).fuse(
            frames = frames.map { it.rgbd },
            sampleStride = sampleStride.coerceAtLeast(1),
            objectIdAtNormalized = { frameId, u, v, depth ->
                regionsByFrame[frameId]
                    ?.asSequence()
                    ?.filter { it.objectId in targetObjectIds && it.contains(u, v, depth) }
                    ?.maxByOrNull { it.confidence }
                    ?.objectId
                    ?: 0
            }
        )
        val targetPoints = cloud.points.filter { it.objectId in targetObjectIds }
        if (targetPoints.size < minTargetPoints) {
            return SpatialSceneModelBuildResult(
                model = null,
                scenePointCount = cloud.size,
                targetPointCount = targetPoints.size,
                reason = "INSUFFICIENT_TARGET_POINTS"
            )
        }

        val targetWorld = weightedCentroid(targetPoints)
        val min = Vec3(
            targetPoints.minOf { it.position.x },
            targetPoints.minOf { it.position.y },
            targetPoints.minOf { it.position.z }
        )
        val max = Vec3(
            targetPoints.maxOf { it.position.x },
            targetPoints.maxOf { it.position.y },
            targetPoints.maxOf { it.position.z }
        )
        val meanConfidence = targetPoints.sumOf { it.confidence.toDouble() }
            .div(targetPoints.size)
            .toFloat()
        val model = SpatialSceneModel(
            cloud = cloud,
            targetObjectIds = targetObjectIds,
            targetWorld = targetWorld,
            targetBounds = SpatialBounds3(min, max),
            targetPointCount = targetPoints.size,
            targetConfidence = meanConfidence.coerceIn(0f, 1f),
            sourceFrameIds = frames.map { it.rgbd.frameId }.distinct()
        )
        return SpatialSceneModelBuildResult(
            model = model,
            scenePointCount = cloud.size,
            targetPointCount = targetPoints.size,
            reason = null
        )
    }


    private fun weightedCentroid(points: List<CloudPoint>): Vec3 {
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        var total = 0.0
        for (point in points) {
            val weight = point.confidence.coerceAtLeast(0.05f).toDouble()
            sx += point.position.x * weight
            sy += point.position.y * weight
            sz += point.position.z * weight
            total += weight
        }
        val divisor = total.coerceAtLeast(1e-6)
        return Vec3((sx / divisor).toFloat(), (sy / divisor).toFloat(), (sz / divisor).toFloat())
    }

    private fun failed(reason: String) = SpatialSceneModelBuildResult(
        model = null,
        scenePointCount = 0,
        targetPointCount = 0,
        reason = reason
    )
}

data class SubjectDepthBand(
    val centerMeters: Float,
    val toleranceMeters: Float,
    val inlierCount: Int
)

/**
 * Chooses the nearest substantial depth surface inside a subject box.
 * For a close bicycle in front of distant background this rejects the background majority,
 * while ignoring tiny near-noise clusters such as fingers at the border of the box.
 */
object SubjectDepthBandSelector {

    fun select(
        valuesMm: List<Int>,
        minDepthMm: Int = 300,
        maxDepthMm: Int = 8000,
        minClusterFraction: Float = 0.06f,
        minSamples: Int = 6
    ): SubjectDepthBand? {
        val valid = valuesMm.filter { it in minDepthMm..maxDepthMm }.sorted()
        if (valid.isEmpty()) return null
        val clusters = mutableListOf<MutableList<Int>>()
        for (value in valid) {
            if (clusters.isEmpty()) {
                clusters += mutableListOf(value)
                continue
            }
            val current = clusters.last()
            val reference = current.last()
            val gapTolerance = maxOf(200, (reference * 0.12f).toInt())
            if (value - reference <= gapTolerance) {
                current += value
            } else {
                clusters += mutableListOf(value)
            }
        }
        val threshold = maxOf(minSamples, ceil(valid.size * minClusterFraction).toInt())
            .coerceAtMost(valid.size)
        val substantial = clusters.filter { it.size >= threshold }
        val chosen = substantial.minByOrNull { it[it.size / 2] }
            ?: clusters.maxByOrNull { it.size }!!
        val center = chosen[chosen.size / 2]
        val tolerance = maxOf(220, (center * 0.15f).toInt())
        val inliers = valid.filter { abs(it - center) <= tolerance }
        val refined = if (inliers.size >= minOf(minSamples, valid.size)) inliers else chosen
        val refinedCenter = refined[refined.size / 2]
        val refinedTolerance = maxOf(220, (refinedCenter * 0.15f).toInt())
        return SubjectDepthBand(
            centerMeters = refinedCenter / 1000f,
            toleranceMeters = refinedTolerance / 1000f,
            inlierCount = refined.size
        )
    }
}
