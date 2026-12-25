package com.scenecue.spatial.core

/**
 * Rejects candidate views whose frame contains a large near-field non-target object
 * (hand, cup, lens blocker, etc.). Such objects can sit outside the target silhouette while
 * still blocking the lens or dominating the composition; target visibility alone cannot catch them.
 *
 * A pixel counts as near-field obstruction when it is observed, is not the target or an allowed
 * foreground object, and its depth is less than targetDistance * [maxRelativeDepth].
 */
data class ForegroundObstructionPolicy(
    val enabled: Boolean = true,
    val maxRelativeDepth: Float = 0.75f,
    val maxFrameRatio: Float = 0.12f,
    val allowedObjectIds: Set<Int> = emptySet()
)

data class ForegroundObstructionMetrics(
    val frameRatio: Float,
    val nearPixelCount: Int,
    val totalPixelCount: Int,
    val depthThresholdMeters: Float
)

object ForegroundObstructionEvaluator {

    fun evaluate(
        sceneView: VirtualView,
        targetObjectIds: Set<Int>,
        targetDistanceMeters: Float,
        policy: ForegroundObstructionPolicy
    ): ForegroundObstructionMetrics {
        val total = sceneView.width * sceneView.height
        val threshold = (targetDistanceMeters.coerceAtLeast(0.1f) * policy.maxRelativeDepth)
        if (!policy.enabled || total <= 0) {
            return ForegroundObstructionMetrics(0f, 0, total, threshold)
        }
        var nearPixels = 0
        for (y in 0 until sceneView.height) {
            for (x in 0 until sceneView.width) {
                if (!sceneView.isObserved(x, y)) continue
                val objectId = sceneView.objectIdAt(x, y)
                if (objectId in targetObjectIds || objectId in policy.allowedObjectIds) continue
                val depth = sceneView.depthAt(x, y)
                if (depth > 0.02f && depth < threshold) nearPixels++
            }
        }
        return ForegroundObstructionMetrics(
            frameRatio = nearPixels.toFloat() / total.toFloat(),
            nearPixelCount = nearPixels,
            totalPixelCount = total,
            depthThresholdMeters = threshold
        )
    }
}
