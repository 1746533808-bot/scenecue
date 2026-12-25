package com.scenecue.spatial.core

/**
 * Splits a center-ROI depth distribution into near/background layers. For a window/high-vantage
 * landscape with a near occluder, the near layer must stay foreground (objectId 0) instead of
 * being labeled as the target just because it covers the center of the frame.
 */
object DepthLayerSplitter {

    data class DepthBand(
        val minMeters: Float,
        val maxMeters: Float,
        val farClusterSelected: Boolean,
        val gapMeters: Float,
        val nearCount: Int,
        val farCount: Int
    )

    fun backgroundTargetBand(
        depths: List<Float>,
        minGapMeters: Float = 0.35f,
        minClusterFraction: Float = 0.10f,
        marginMeters: Float = 0.15f
    ): DepthBand? {
        val values = depths.filter { it.isFinite() && it > 0.10f && it < 6.0f }.sorted()
        if (values.isEmpty()) return null
        val p10All = percentile(values, 0.10f)
        val p90All = percentile(values, 0.90f)
        if (values.size < 20) {
            return DepthBand(
                minMeters = (p10All - marginMeters).coerceAtLeast(0.2f),
                maxMeters = p90All + marginMeters,
                farClusterSelected = false,
                gapMeters = 0f,
                nearCount = 0,
                farCount = values.size
            )
        }
        val minSide = maxOf(15, (values.size * minClusterFraction).toInt())
        var bestIndex = -1
        var bestGap = 0f
        for (i in minSide..(values.size - minSide)) {
            val gap = values[i] - values[i - 1]
            // Require a meaningful absolute or relative foreground/background separation.
            val requiredGap = maxOf(minGapMeters, values[i] * 0.12f)
            if (gap >= requiredGap && gap > bestGap) {
                bestGap = gap
                bestIndex = i
            }
        }
        if (bestIndex < 0) {
            return DepthBand(
                minMeters = (p10All - marginMeters).coerceAtLeast(0.2f),
                maxMeters = p90All + marginMeters,
                farClusterSelected = false,
                gapMeters = 0f,
                nearCount = 0,
                farCount = values.size
            )
        }
        val far = values.subList(bestIndex, values.size)
        val p10Far = percentile(far, 0.10f)
        val p90Far = percentile(far, 0.90f)
        return DepthBand(
            minMeters = (p10Far - marginMeters).coerceAtLeast(0.2f),
            maxMeters = p90Far + marginMeters,
            farClusterSelected = true,
            gapMeters = bestGap,
            nearCount = bestIndex,
            farCount = far.size
        )
    }

    private fun percentile(sorted: List<Float>, fraction: Float): Float {
        if (sorted.isEmpty()) return 0f
        val index = (sorted.size * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
