package com.scenecue.spatial.core

import kotlin.math.max
import kotlin.math.sqrt

data class WeightedColor(
    val red: Int,
    val green: Int,
    val blue: Int,
    val weight: Float
)

data class FusedColor(
    val rgb: Int,
    val usedSamples: Int,
    val rejectedSamples: Int
)

/**
 * Multi-view texture fusion for one reconstructed surface point (new plan 3.4):
 * prefer views near the image center, and reject color outliers relative to the per-channel
 * median before taking a weighted average. This keeps lighting/occlusion mismatches from one
 * source view from dominating the virtual-camera preview color.
 */
object MultiViewColorFusion {

    fun fuse(
        samples: List<WeightedColor>,
        outlierThreshold: Float = 35f
    ): FusedColor? {
        val valid = samples.filter {
            it.weight > 0f &&
                it.red in 0..255 && it.green in 0..255 && it.blue in 0..255
        }
        if (valid.isEmpty()) return null
        val n = valid.size
        val medR = median(valid.map { it.red })
        val medG = median(valid.map { it.green })
        val medB = median(valid.map { it.blue })
        val distances = FloatArray(n) { index ->
            val c = valid[index]
            val dr = c.red - medR
            val dg = c.green - medG
            val db = c.blue - medB
            sqrt((dr * dr + dg * dg + db * db).toFloat())
        }
        val threshold = max(outlierThreshold, percentile(distances, 0.70f))
        val kept = valid.filterIndexed { index, _ -> distances[index] <= threshold + 1e-4f }
            .ifEmpty { valid }
        var sumW = 0f
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        for (c in kept) {
            sumW += c.weight
            sumR += c.red * c.weight
            sumG += c.green * c.weight
            sumB += c.blue * c.weight
        }
        if (sumW <= 0f) return null
        val r = (sumR / sumW).toInt().coerceIn(0, 255)
        val g = (sumG / sumW).toInt().coerceIn(0, 255)
        val b = (sumB / sumW).toInt().coerceIn(0, 255)
        return FusedColor(
            rgb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b,
            usedSamples = kept.size,
            rejectedSamples = valid.size - kept.size
        )
    }

    private fun median(values: List<Int>): Int {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun percentile(values: FloatArray, fraction: Float): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sortedArray()
        val index = (sorted.size * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
