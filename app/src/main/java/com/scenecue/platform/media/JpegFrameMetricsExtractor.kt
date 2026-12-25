package com.scenecue.platform.media

import android.graphics.BitmapFactory
import com.scenecue.domain.perception.LocalFrameAnalyzer
import com.scenecue.domain.perception.LocalFrameMetrics

/**
 * Decodes a JPEG frame at a small resolution and runs the pure LocalFrameAnalyzer.
 * Call from a background dispatcher; keeps the previous downscaled frame for stability.
 */
class JpegFrameMetricsExtractor(
    private val maxDimension: Int = 96
) {
    private val analyzer = LocalFrameAnalyzer()

    fun reset() {
        analyzer.reset()
    }

    fun extract(jpeg: ByteArray): LocalFrameMetrics? {
        if (jpeg.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        try {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return null
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val gray = IntArray(width * height)
            var rbDiffSum = 0.0
            for (i in pixels.indices) {
                val pixel = pixels[i]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                gray[i] = (r * 299 + g * 587 + b * 114) / 1000
                rbDiffSum += (r - b)
            }
            val warmth = ((rbDiffSum / pixels.size) / 255.0).toFloat().coerceIn(-1f, 1f)
            return analyzer.process(width, height, gray).copy(warmthScore = warmth)
        } finally {
            bitmap.recycle()
        }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        val longest = maxOf(width, height)
        while (longest / sample > maxDimension) {
            sample *= 2
        }
        return sample
    }
}
