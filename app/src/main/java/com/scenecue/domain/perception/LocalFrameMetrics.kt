package com.scenecue.domain.perception

import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * On-device fast frame metrics computed for every frame before any slow VLM call.
 * Values are rough normalized estimates intended for live visual hints and prompt context,
 * never as precise photographic measurements.
 */
data class LocalFrameMetrics(
    val brightness: Float,
    val contrast: Float,
    val sharpness: Float,
    val changeScore: Float,
    val cameraStable: Boolean,
    val warmthScore: Float? = null
) {
    val brightnessLabel: String
        get() = when {
            brightness < 0.25f -> "偏暗"
            brightness > 0.78f -> "偏亮"
            else -> "正常"
        }

    val sharpnessLabel: String
        get() = if (sharpness < 0.12f) "可能模糊" else "清晰"

    val stabilityLabel: String
        get() = if (cameraStable) "画面稳定" else "画面有变化"

    fun toDisplayLine(): String =
        "本地感知：亮度${brightnessLabel} · 清晰度${sharpnessLabel} · ${stabilityLabel}"

    fun toSummary(): String =
        "亮度${brightnessLabel}(${fmt(brightness)}), 对比度${fmt(contrast)}, " +
            "清晰度${sharpnessLabel}(${fmt(sharpness)}), ${stabilityLabel}(变化${fmt(changeScore)})"

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)
}

/**
 * Pure grayscale frame analyzer: brightness (mean), contrast (std-dev), sharpness
 * (mean |Laplacian|) and inter-frame change (mean abs diff). It keeps only the previous
 * downscaled frame so successive calls are cheap and deterministic.
 */
class LocalFrameAnalyzer {

    private var previous: IntArray? = null
    private var previousWidth = 0
    private var previousHeight = 0

    fun reset() {
        previous = null
        previousWidth = 0
        previousHeight = 0
    }

    fun process(width: Int, height: Int, gray: IntArray): LocalFrameMetrics {
        require(width > 0 && height > 0) { "width and height must be positive" }
        require(gray.size == width * height) { "gray size must equal width * height" }
        val count = gray.size
        var sum = 0.0
        for (value in gray) sum += value
        val mean = sum / count
        var varianceSum = 0.0
        for (value in gray) {
            val diff = value - mean
            varianceSum += diff * diff
        }
        val stdDev = sqrt(varianceSum / count)
        val brightness = (mean / 255.0).toFloat().coerceIn(0f, 1f)
        val contrast = (stdDev / 80.0).toFloat().coerceIn(0f, 1f)

        var laplacianSum = 0.0
        var laplacianCount = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val laplacian = 4 * gray[i] - gray[i - 1] - gray[i + 1] -
                    gray[i - width] - gray[i + width]
                laplacianSum += abs(laplacian)
                laplacianCount += 1
            }
        }
        val sharpness = if (laplacianCount == 0) {
            0f
        } else {
            ((laplacianSum / laplacianCount) / 32.0).toFloat().coerceIn(0f, 1f)
        }

        val prev = previous
        val comparable = prev != null &&
            prev.size == count &&
            previousWidth == width &&
            previousHeight == height
        val changeScore = if (comparable && prev != null) {
            var diffSum = 0.0
            for (i in 0 until count) {
                diffSum += abs(gray[i] - prev[i])
            }
            ((diffSum / count) / 255.0).toFloat().coerceIn(0f, 1f)
        } else {
            1f
        }
        val stable = comparable && changeScore < STABLE_CHANGE_THRESHOLD

        previous = gray.copyOf()
        previousWidth = width
        previousHeight = height
        return LocalFrameMetrics(
            brightness = brightness,
            contrast = contrast,
            sharpness = sharpness,
            changeScore = changeScore,
            cameraStable = stable
        )
    }

    companion object {
        const val STABLE_CHANGE_THRESHOLD = 0.03f
    }
}
