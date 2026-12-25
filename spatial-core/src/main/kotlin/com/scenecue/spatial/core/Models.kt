package com.scenecue.spatial.core

object SupportMask {
    const val UNKNOWN: Byte = 0
    const val OBSERVED: Byte = 1
    const val LOW_CONFIDENCE: Byte = 2
    const val PROXY: Byte = 3
}

data class CloudPoint(
    val position: Vec3,
    val rgb: Int,
    val confidence: Float,
    val sourceFrameId: Long = 0L,
    val objectId: Int = 0,
    val splatScale: Float = 1f,
    val viewScore: Float = 1f
)

class ColoredPointCloud(
    points: List<CloudPoint>,
    val pointSizeMeters: Float = 0.04f,
    sourceFrameIds: List<Long> = emptyList()
) {
    val points: List<CloudPoint> = points.toList()
    val sourceFrameIds: List<Long> = sourceFrameIds.toList()
    val size: Int get() = points.size

    fun centroid(): Vec3? {
        if (points.isEmpty()) return null
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (point in points) {
            sx += point.position.x
            sy += point.position.y
            sz += point.position.z
        }
        val n = points.size.toDouble()
        return Vec3((sx / n).toFloat(), (sy / n).toFloat(), (sz / n).toFloat())
    }

    fun filterObjectIds(ids: Set<Int>): ColoredPointCloud = ColoredPointCloud(
        points = points.filter { it.objectId in ids },
        pointSizeMeters = pointSizeMeters,
        sourceFrameIds = sourceFrameIds
    )
}

data class TargetVisibility(
    val targetObjectIds: Set<Int>,
    val targetPixels: Int,
    val visiblePixels: Int,
    val occludedPixels: Int,
    val unknownPixels: Int,
    val conservativeVisibility: Float,
    val possibleVisibility: Float,
    val unknownRatio: Float,
    val reliable: Boolean,
    val message: String? = null
)

data class RenderOptions(
    val nearMeters: Float = 0.15f,
    val farMeters: Float = 12f,
    val maxSplatRadiusPx: Int = 2,
    val backgroundArgb: Int = 0xFF121212.toInt(),
    val lowConfidenceThreshold: Float = 0.25f
)

/**
 * Immutable virtual-view result. Unknown pixels are never filled with hallucinated content;
 * observedMask distinguishes real point coverage from unknown areas.
 */
class VirtualView(
    width: Int,
    height: Int,
    argb: IntArray,
    depthMeters: FloatArray,
    observedMask: ByteArray,
    confidenceMask: ByteArray,
    supportMask: ByteArray = observedMask.copyOf(),
    objectIdMap: IntArray = IntArray(width * height),
    val coverageRatio: Float,
    val unknownRatio: Float,
    val previewConfidence: Float,
    val observedPixelCount: Int,
    val lowConfidencePixelCount: Int = 0,
    val renderedPointCount: Int
) {
    val width: Int = width
    val height: Int = height
    private val argbData: IntArray = argb.copyOf()
    private val depthData: FloatArray = depthMeters.copyOf()
    private val observedData: ByteArray = observedMask.copyOf()
    private val confidenceData: ByteArray = confidenceMask.copyOf()
    private val supportData: ByteArray = supportMask.copyOf()
    private val objectIdData: IntArray = objectIdMap.copyOf()

    fun argbAt(x: Int, y: Int): Int = argbData[y * width + x]
    fun depthAt(x: Int, y: Int): Float = depthData[y * width + x]
    fun isObserved(x: Int, y: Int): Boolean = observedData[y * width + x].toInt() != 0
    fun confidenceAt(x: Int, y: Int): Float = (confidenceData[y * width + x].toInt() and 0xFF) / 255f
    fun supportAt(x: Int, y: Int): Byte = supportData[y * width + x]
    fun objectIdAt(x: Int, y: Int): Int = objectIdData[y * width + x]
    fun exportArgb(): IntArray = argbData.copyOf()
    fun exportDepth(): FloatArray = depthData.copyOf()
    fun exportObservedMask(): ByteArray = observedData.copyOf()
    fun exportConfidenceMask(): ByteArray = confidenceData.copyOf()
    fun exportSupportMask(): ByteArray = supportData.copyOf()
    fun exportObjectIdMap(): IntArray = objectIdData.copyOf()

    /** Debug PNG view: unknown pixels get a dark checkerboard; low-confidence pixels are dimmed. */
    fun exportDebugArgb(): IntArray {
        val out = argbData.copyOf()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                if (observedData[idx].toInt() == 0 || supportData[idx] == SupportMask.PROXY) {
                    out[idx] = if (((x / 4) + (y / 4)) % 2 == 0) {
                        0xFF202020.toInt()
                    } else {
                        0xFF2C2C2C.toInt()
                    }
                } else if (supportData[idx] == SupportMask.LOW_CONFIDENCE ||
                    confidenceAt(x, y) < LOW_CONFIDENCE_DEBUG
                ) {
                    val c = out[idx]
                    val r = (((c shr 16) and 0xFF) * 0.55f).toInt()
                    val g = (((c shr 8) and 0xFF) * 0.55f).toInt()
                    val b = ((c and 0xFF) * 0.55f).toInt()
                    out[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    companion object {
        private const val LOW_CONFIDENCE_DEBUG = 0.35f
    }
}

data class SampledView(val label: String, val pose: PoseWC)
