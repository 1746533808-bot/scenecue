package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

data class FloorPlaneEstimate(
    val floorY: Float,
    val centerX: Float,
    val centerZ: Float,
    val extentX: Float,
    val extentZ: Float,
    val supportPoints: Int
)

/**
 * Estimates a horizontal walkable floor from a fused world point cloud when ARCore has not
 * produced (or only partially produced) a horizontal plane trackable.
 *
 * The world frame is ARCore Y-up metres, so gravity already aligns the floor with +Y. Only
 * points below the camera within a plausible camera-to-floor height range are considered.
 * The lowest y band with enough support, horizontal coverage and forward-depth spread wins;
 * a vertical wall or a table top has no forward-depth spread in a thin y band and is rejected.
 * Returns null when the cloud has no convincing floor-like band.
 */
object FloorPlaneEstimator {
    private const val DEFAULT_MIN_CAMERA_HEIGHT_M = 0.80f
    private const val DEFAULT_MAX_CAMERA_HEIGHT_M = 2.25f
    private const val DEFAULT_BIN_SIZE_M = 0.04f
    private const val DEFAULT_MIN_SUPPORT_POINTS = 16
    private const val DEFAULT_MIN_BIN_SHARE = 0.30f
    private const val DEFAULT_MIN_HORIZONTAL_SPAN_M = 0.80f
    private const val DEFAULT_MIN_FORWARD_DEPTH_SPREAD_M = 0.15f

    fun estimate(
        points: List<CloudPoint>,
        cameraPose: PoseWC,
        minCameraHeightMeters: Float = DEFAULT_MIN_CAMERA_HEIGHT_M,
        maxCameraHeightMeters: Float = DEFAULT_MAX_CAMERA_HEIGHT_M,
        binSizeMeters: Float = DEFAULT_BIN_SIZE_M,
        minSupportPoints: Int = DEFAULT_MIN_SUPPORT_POINTS,
        minBinShare: Float = DEFAULT_MIN_BIN_SHARE,
        minHorizontalSpanMeters: Float = DEFAULT_MIN_HORIZONTAL_SPAN_M,
        minForwardDepthSpreadMeters: Float = DEFAULT_MIN_FORWARD_DEPTH_SPREAD_M
    ): FloorPlaneEstimate? {
        if (points.isEmpty()) return null
        val cameraY = cameraPose.translation.y
        val minY = cameraY - maxCameraHeightMeters
        val maxY = cameraY - minCameraHeightMeters
        if (minY >= maxY) return null

        val binSize = binSizeMeters.coerceAtLeast(0.01f)
        val counts = HashMap<Int, Int>()
        var candidatePoints = 0
        for (point in points) {
            val y = point.position.y
            if (!y.isFinite() || y < minY || y > maxY) continue
            val key = floor(y / binSize).toInt()
            counts[key] = (counts[key] ?: 0) + 1
            candidatePoints++
        }
        if (candidatePoints < minSupportPoints || counts.isEmpty()) return null

        val densest = counts.values.maxOrNull() ?: return null
        val threshold = max(minSupportPoints, ceil(densest * minBinShare).toInt())
        val keys = counts.keys.sorted()
        for (key in keys) {
            val support = ((key - 1)..(key + 1)).sumOf { counts[it] ?: 0 }
            if (support < threshold) continue
            val bandY = (key + 0.5f) * binSize
            val estimate = fitBand(
                points = points,
                cameraPose = cameraPose,
                bandY = bandY,
                binSize = binSize,
                minSupportPoints = minSupportPoints,
                minHorizontalSpanMeters = minHorizontalSpanMeters,
                minForwardDepthSpreadMeters = minForwardDepthSpreadMeters
            )
            if (estimate != null) return estimate
        }
        return null
    }

    private fun fitBand(
        points: List<CloudPoint>,
        cameraPose: PoseWC,
        bandY: Float,
        binSize: Float,
        minSupportPoints: Int,
        minHorizontalSpanMeters: Float,
        minForwardDepthSpreadMeters: Float
    ): FloorPlaneEstimate? {
        val halfBand = max(0.10f, binSize * 4.5f)
        val band = ArrayList<CloudPoint>()
        for (point in points) {
            if (abs(point.position.y - bandY) <= halfBand) band += point
        }
        if (band.size < minSupportPoints) return null

        val ys = band.map { it.position.y }.sorted()
        val medianY = ys[ys.size / 2]
        val inliers = band.filter { abs(it.position.y - medianY) <= halfBand }
        if (inliers.size < minSupportPoints) return null

        val cameraForward = cameraPose.cameraForward()
        val horizontalLength = hypot(cameraForward.x, cameraForward.z)
        val fx: Float
        val fz: Float
        if (horizontalLength < 0.05f) {
            fx = 0f
            fz = 1f
        } else {
            fx = cameraForward.x / horizontalLength
            fz = cameraForward.z / horizontalLength
        }
        val camX = cameraPose.translation.x
        val camZ = cameraPose.translation.z
        var minForward = Float.POSITIVE_INFINITY
        var maxForward = Float.NEGATIVE_INFINITY
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var sumX = 0.0
        var sumZ = 0.0
        for (point in inliers) {
            val px = point.position.x
            val pz = point.position.z
            val forward = (px - camX) * fx + (pz - camZ) * fz
            if (forward < minForward) minForward = forward
            if (forward > maxForward) maxForward = forward
            if (px < minX) minX = px
            if (px > maxX) maxX = px
            if (pz < minZ) minZ = pz
            if (pz > maxZ) maxZ = pz
            sumX += px
            sumZ += pz
        }
        if (maxForward - minForward < minForwardDepthSpreadMeters) return null
        val spanX = maxX - minX
        val spanZ = maxZ - minZ
        if (max(spanX, spanZ) < minHorizontalSpanMeters) return null
        val count = inliers.size.toDouble()
        return FloorPlaneEstimate(
            floorY = medianY,
            centerX = (sumX / count).toFloat(),
            centerZ = (sumZ / count).toFloat(),
            extentX = spanX,
            extentZ = spanZ,
            supportPoints = inliers.size
        )
    }
}
