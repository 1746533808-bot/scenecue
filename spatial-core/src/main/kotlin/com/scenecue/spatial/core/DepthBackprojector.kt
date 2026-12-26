package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

data class RgbdFrame(
    val frameId: Long,
    val pose: PoseWC,
    val intrinsics: CameraModel,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthMm: ShortArray,
    val confidence: ByteArray? = null,
    val rgbArgb: IntArray? = null,
    val rgbWidth: Int = 0,
    val rgbHeight: Int = 0,
    val sourceDepthWidth: Int = depthWidth,
    val sourceDepthHeight: Int = depthHeight,
    val minConfidence: Float = 0f
)

object DepthBackprojector {

    fun backproject(
        frame: RgbdFrame,
        minDepthMm: Int = 120,
        maxDepthMm: Int = 12_000,
        sampleStride: Int = 1,
        objectIdAtNormalized: ((u: Float, v: Float, depthMeters: Float) -> Int)? = null
    ): List<CloudPoint> {
        if (frame.depthWidth <= 0 || frame.depthHeight <= 0) return emptyList()
        val required = frame.depthWidth * frame.depthHeight
        if (frame.depthMm.size < required) return emptyList()
        val srcW = frame.sourceDepthWidth.coerceIn(1, frame.depthWidth)
        val srcH = frame.sourceDepthHeight.coerceIn(1, frame.depthHeight)
        val stride = sampleStride.coerceAtLeast(1)
        val result = ArrayList<CloudPoint>((srcW * srcH) / (stride * stride) + 1)
        val colors = frame.rgbArgb
        val hasColor = colors != null && frame.rgbWidth > 0 && frame.rgbHeight > 0
        val confidence = frame.confidence
        val hasConfidence = confidence != null && confidence.size >= required && srcW == frame.depthWidth && srcH == frame.depthHeight
        val neighborStepX = if (srcW == frame.depthWidth) 1 else (frame.depthWidth / srcW).coerceAtLeast(1)
        val neighborStepY = if (srcH == frame.depthHeight) 1 else (frame.depthHeight / srcH).coerceAtLeast(1)
        val cxNorm = frame.intrinsics.cx / frame.intrinsics.width
        val cyNorm = frame.intrinsics.cy / frame.intrinsics.height

        var sy = 0
        while (sy < srcH) {
            val dy = if (srcH == frame.depthHeight) {
                sy
            } else {
                (((sy + 0.5f) * frame.depthHeight / srcH).toInt()).coerceIn(0, frame.depthHeight - 1)
            }
            var sx = 0
            while (sx < srcW) {
                val dx = if (srcW == frame.depthWidth) {
                    sx
                } else {
                    (((sx + 0.5f) * frame.depthWidth / srcW).toInt()).coerceIn(0, frame.depthWidth - 1)
                }
                val index = dy * frame.depthWidth + dx
                val rawDepth = frame.depthMm[index].toInt() and 0xFFFF
                if (rawDepth in minDepthMm..maxDepthMm) {
                    val conf = if (hasConfidence && confidence != null) {
                        (confidence[index].toInt() and 0xFF) / 255f
                    } else if (confidence != null && confidence.size >= required) {
                        // Source dimensions differ from resampled depth buffer; sample the aligned pixel.
                        (confidence[index].toInt() and 0xFF) / 255f
                    } else {
                        1f
                    }
                    if (conf >= frame.minConfidence) {
                        val depthMeters = rawDepth * 0.001f
                        val pC = frame.intrinsics.unproject(dx + 0.5f, dy + 0.5f, depthMeters)
                        val pW = frame.pose.transformPoint(pC)
                        val rgb = if (hasColor && colors != null) {
                            val nx = ((dx + 0.5f) / frame.depthWidth).coerceIn(0.0001f, 0.9999f)
                            val ny = ((dy + 0.5f) / frame.depthHeight).coerceIn(0.0001f, 0.9999f)
                            val cx = (nx * frame.rgbWidth).toInt().coerceIn(0, frame.rgbWidth - 1)
                            val cy = (ny * frame.rgbHeight).toInt().coerceIn(0, frame.rgbHeight - 1)
                            colors[cy * frame.rgbWidth + cx]
                        } else {
                            0xFF808080.toInt()
                        }
                        val edgeThresholdMm = maxOf(
                            120,
                            (rawDepth * DEPTH_EDGE_RELATIVE_THRESHOLD).toInt()
                        )
                        val edge = isDepthEdge(
                            depthMm = frame.depthMm,
                            width = frame.depthWidth,
                            height = frame.depthHeight,
                            x = dx,
                            y = dy,
                            depth = rawDepth,
                            stepX = neighborStepX,
                            stepY = neighborStepY,
                            minDepthMm = minDepthMm,
                            maxDepthMm = maxDepthMm,
                            thresholdMm = edgeThresholdMm
                        )
                        val pxNorm = (dx + 0.5f) / frame.depthWidth
                        val pyNorm = (dy + 0.5f) / frame.depthHeight
                        val radial = hypot(pxNorm - cxNorm, pyNorm - cyNorm)
                        val viewScore = (1f - 0.5f * (radial / 0.75f)).coerceIn(0.5f, 1f)
                        val objectId = objectIdAtNormalized?.invoke(pxNorm, pyNorm, depthMeters) ?: 0
                        result += CloudPoint(
                            position = pW,
                            rgb = rgb,
                            confidence = conf,
                            sourceFrameId = frame.frameId,
                            objectId = objectId,
                            splatScale = if (edge) EDGE_SPLAT_SCALE else 1f,
                            viewScore = viewScore
                        )
                    }
                }
                sx += stride
            }
            sy += stride
        }
        return result
    }

    private fun isDepthEdge(
        depthMm: ShortArray,
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        depth: Int,
        stepX: Int,
        stepY: Int,
        minDepthMm: Int,
        maxDepthMm: Int,
        thresholdMm: Int
    ): Boolean {
        for ((nx, ny) in arrayOf(
            x - stepX to y,
            x + stepX to y,
            x to y - stepY,
            x to y + stepY
        )) {
            if (nx !in 0 until width || ny !in 0 until height) continue
            val neighbor = depthMm[ny * width + nx].toInt() and 0xFFFF
            if (neighbor in minDepthMm..maxDepthMm && abs(neighbor - depth) > thresholdMm) {
                return true
            }
        }
        return false
    }

    private const val DEPTH_EDGE_RELATIVE_THRESHOLD = 0.08f
    private const val EDGE_SPLAT_SCALE = 0.5f
}

/**
 * Voxel-grid fusion keeping the highest-confidence representative per voxel. Sufficient for
 * M1 point-cloud preview; full occupancy/voxel map comes in a later milestone.
 */
class CloudAccumulator(
    private val voxelSizeMeters: Float = 0.05f,
    private val maxPoints: Int = 60_000
) {
    private data class VoxelKey(val x: Int, val y: Int, val z: Int)

    fun fuse(
        frames: List<RgbdFrame>,
        minDepthMm: Int = 120,
        maxDepthMm: Int = 12_000,
        sampleStride: Int = 1,
        objectIdAtNormalized: ((frameId: Long, u: Float, v: Float, depthMeters: Float) -> Int)? = null
    ): ColoredPointCloud {
        val voxels = HashMap<VoxelKey, CloudPoint>()
        val inv = 1f / voxelSizeMeters.coerceAtLeast(0.001f)
        for (frame in frames) {
            val labelPoint = objectIdAtNormalized?.let { label ->
                { u: Float, v: Float, depthMeters: Float ->
                    label(frame.frameId, u, v, depthMeters)
                }
            }
            val points = DepthBackprojector.backproject(
                frame = frame,
                minDepthMm = minDepthMm,
                maxDepthMm = maxDepthMm,
                sampleStride = sampleStride,
                objectIdAtNormalized = labelPoint
            )
            for (point in points) {
                val key = VoxelKey(
                    floor(point.position.x * inv).toInt(),
                    floor(point.position.y * inv).toInt(),
                    floor(point.position.z * inv).toInt()
                )
                val existing = voxels[key]
                val pointScore = point.confidence * point.viewScore
                val existingScore = existing?.let { it.confidence * it.viewScore } ?: -1f
                val preferTargetLabel = existing != null && existing.objectId == 0 && point.objectId != 0
                val preserveTargetLabel = existing != null && existing.objectId != 0 && point.objectId == 0
                if (existing == null || preferTargetLabel ||
                    (!preserveTargetLabel && pointScore > existingScore)
                ) {
                    voxels[key] = point
                }
            }
        }
        var points = voxels.values.toList()
        if (points.size > maxPoints) {
            points = points.sortedByDescending { it.confidence }.take(maxPoints)
        }
        return ColoredPointCloud(
            points = points,
            pointSizeMeters = voxelSizeMeters,
            sourceFrameIds = frames.map { it.frameId }
        )
    }
}
