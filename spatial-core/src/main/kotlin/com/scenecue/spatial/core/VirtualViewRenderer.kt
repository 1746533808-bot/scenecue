package com.scenecue.spatial.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Minimal colored-point-cloud virtual camera renderer:
 * perspective projection + per-pixel Z-buffer + small splat footprint + unknown mask.
 * It never inpaints unobserved pixels and does not require Android/OpenGL.
 */
class VirtualViewRenderer(private val options: RenderOptions = RenderOptions()) {

    fun render(
        cloud: ColoredPointCloud,
        virtualPose: PoseWC,
        sourceCamera: CameraModel,
        width: Int = 320,
        height: Int = 240
    ): VirtualView {
        require(width > 0 && height > 0) { "output size must be positive" }
        require(sourceCamera.width > 0 && sourceCamera.height > 0) { "invalid source camera" }
        val camera = sourceCamera.scaledTo(width, height)
        val worldToCamera = virtualPose.inverse()
        val depth = FloatArray(width * height) { Float.POSITIVE_INFINITY }
        val argb = IntArray(width * height) { options.backgroundArgb }
        val observed = ByteArray(width * height)
        val confidence = ByteArray(width * height)
        val support = ByteArray(width * height)
        val objectIds = IntArray(width * height)
        var renderedPoints = 0

        for (point in cloud.points) {
            val pc = worldToCamera.transformPoint(point.position)
            if (pc.z <= options.nearMeters || pc.z > options.farMeters) continue
            val u = camera.fx * pc.x / pc.z + camera.cx
            val v = camera.fy * pc.y / pc.z + camera.cy
            if (u < -options.maxSplatRadiusPx || v < -options.maxSplatRadiusPx ||
                u > width + options.maxSplatRadiusPx || v > height + options.maxSplatRadiusPx
            ) {
                continue
            }
            val pointSize = cloud.pointSizeMeters.coerceAtLeast(0.005f) *
                point.splatScale.coerceIn(0.25f, 1f)
            val radius = ceil(camera.fx * pointSize * 0.5f / pc.z).toInt()
                .coerceIn(0, options.maxSplatRadiusPx)
            val centerX = u.roundToInt()
            val centerY = v.roundToInt()
            val confidenceByte = (point.confidence.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            val confidenceUnsigned = confidenceByte.toInt() and 0xFF
            val supportByte = if (point.confidence < options.lowConfidenceThreshold) {
                SupportMask.LOW_CONFIDENCE
            } else {
                SupportMask.OBSERVED
            }
            var touched = false
            for (dy in -radius..radius) {
                val y = centerY + dy
                if (y !in 0 until height) continue
                for (dx in -radius..radius) {
                    val x = centerX + dx
                    if (x !in 0 until width) continue
                    val index = y * width + x
                    val existingDepth = depth[index]
                    val existingConfidence = confidence[index].toInt() and 0xFF
                    val closer = pc.z < existingDepth - TIE_EPSILON
                    val equalDepthBetterConfidence =
                        abs(pc.z - existingDepth) <= TIE_EPSILON && confidenceUnsigned > existingConfidence
                    if (closer || equalDepthBetterConfidence) {
                        depth[index] = pc.z
                        argb[index] = point.rgb
                        observed[index] = 1
                        confidence[index] = confidenceByte
                        support[index] = supportByte
                        objectIds[index] = point.objectId
                        touched = true
                    }
                }
            }
            if (touched) renderedPoints++
        }

        var observedCount = 0
        var lowConfidenceCount = 0
        var confidenceSum = 0.0
        var centerObserved = 0
        var centerTotal = 0
        val centerLeft = width / 4
        val centerRight = width - width / 4
        val centerTop = height / 4
        val centerBottom = height - height / 4
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val isObserved = observed[index].toInt() != 0
                if (isObserved) {
                    observedCount++
                    confidenceSum += (confidence[index].toInt() and 0xFF) / 255.0
                    if (support[index] == SupportMask.LOW_CONFIDENCE) lowConfidenceCount++
                }
                if (x in centerLeft until centerRight && y in centerTop until centerBottom) {
                    centerTotal++
                    if (isObserved) centerObserved++
                }
            }
        }
        val totalPixels = width * height
        val coverage = if (totalPixels > 0) observedCount.toFloat() / totalPixels else 0f
        val unknown = 1f - coverage
        val meanConfidence = if (observedCount > 0) (confidenceSum / observedCount).toFloat() else 0f
        val centerCoverage = if (centerTotal > 0) centerObserved.toFloat() / centerTotal else 0f
        val previewConfidence = ((0.6f * centerCoverage + 0.4f * coverage) * meanConfidence)
            .coerceIn(0f, 1f)
        return VirtualView(
            width = width,
            height = height,
            argb = argb,
            depthMeters = depth,
            observedMask = observed,
            confidenceMask = confidence,
            supportMask = support,
            objectIdMap = objectIds,
            coverageRatio = coverage,
            unknownRatio = unknown,
            previewConfidence = previewConfidence,
            observedPixelCount = observedCount,
            lowConfidencePixelCount = lowConfidenceCount,
            renderedPointCount = renderedPoints
        )
    }

    fun renderWithTargetVisibility(
        cloud: ColoredPointCloud,
        virtualPose: PoseWC,
        sourceCamera: CameraModel,
        targetObjectIds: Set<Int>,
        width: Int = 320,
        height: Int = 240
    ): TargetRenderResult {
        val sceneView = render(cloud, virtualPose, sourceCamera, width, height)
        val targetCloud = cloud.filterObjectIds(targetObjectIds)
        val targetView = render(targetCloud, virtualPose, sourceCamera, width, height)
        val visibility = TargetVisibilityEvaluator.evaluate(
            sceneView = sceneView,
            targetView = targetView,
            targetObjectIds = targetObjectIds
        )
        return TargetRenderResult(sceneView, targetView, visibility)
    }

    data class TargetRenderResult(
        val sceneView: VirtualView,
        val targetView: VirtualView,
        val visibility: TargetVisibility
    )

    companion object {
        private const val TIE_EPSILON = 0.015f
    }
}

object TargetVisibilityEvaluator {

    fun evaluate(
        sceneView: VirtualView,
        targetView: VirtualView,
        targetObjectIds: Set<Int>,
        minTargetPixels: Int = 25,
        depthToleranceMeters: Float = 0.08f
    ): TargetVisibility {
        require(sceneView.width == targetView.width && sceneView.height == targetView.height) {
            "scene and target views must share the same resolution"
        }
        require(targetObjectIds.isNotEmpty()) { "targetObjectIds must not be empty" }
        var visible = 0
        var occluded = 0
        var unknown = 0
        for (y in 0 until targetView.height) {
            for (x in 0 until targetView.width) {
                if (!targetView.isObserved(x, y)) continue
                if (targetView.objectIdAt(x, y) !in targetObjectIds) continue
                val targetSupport = targetView.supportAt(x, y)
                if (targetSupport != SupportMask.OBSERVED) {
                    unknown++
                    continue
                }
                val targetDepth = targetView.depthAt(x, y)
                val sceneObserved = sceneView.isObserved(x, y) &&
                    sceneView.supportAt(x, y) == SupportMask.OBSERVED
                if (!sceneObserved) {
                    unknown++
                } else {
                    val sceneDepth = sceneView.depthAt(x, y)
                    if (sceneDepth < targetDepth - depthToleranceMeters) {
                        occluded++
                    } else {
                        visible++
                    }
                }
            }
        }
        val targetPixels = visible + occluded + unknown
        val conservative = if (targetPixels > 0) visible.toFloat() / targetPixels else 0f
        val possible = if (targetPixels > 0) (visible + unknown).toFloat() / targetPixels else 0f
        val unknownRatio = if (targetPixels > 0) unknown.toFloat() / targetPixels else 0f
        val reliable = targetPixels >= minTargetPixels
        return TargetVisibility(
            targetObjectIds = targetObjectIds,
            targetPixels = targetPixels,
            visiblePixels = visible,
            occludedPixels = occluded,
            unknownPixels = unknown,
            conservativeVisibility = conservative,
            possibleVisibility = possible,
            unknownRatio = unknownRatio,
            reliable = reliable,
            message = if (reliable) null else "目标投影像素过少（$targetPixels），无法估计可见性"
        )
    }
}
