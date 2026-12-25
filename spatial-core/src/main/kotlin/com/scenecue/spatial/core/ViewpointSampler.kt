package com.scenecue.spatial.core

import kotlin.math.cos
import kotlin.math.sin

/**
 * M1 virtual viewpoint sampling: orbit around a target while preserving the original
 * viewing distance/height (plus optional height offsets), always looking at the target with
 * gravity-aligned roll.
 */
object ViewpointSampler {

    fun orbitViews(
        originalPose: PoseWC,
        target: Vec3,
        azimuthOffsetsDeg: List<Float> = listOf(-35f, 0f, 35f),
        heightOffsetsMeters: List<Float> = listOf(0.15f, 0f, -0.12f)
    ): List<SampledView> {
        val cameraPosition = originalPose.cameraPosition()
        val toCamera = cameraPosition - target
        var horizontal = Vec3(toCamera.x, 0f, toCamera.z)
        if (horizontal.length() < 0.05f) {
            val forward = originalPose.cameraForward()
            horizontal = Vec3(-forward.x, 0f, -forward.z)
            if (horizontal.length() < 0.05f) horizontal = Vec3(0f, 0f, 1f)
        }
        val baseDirection = horizontal.normalized()
        val radius = horizontal.length().coerceIn(0.8f, 4.0f)
        val baseHeightOffset = cameraPosition.y - target.y
        return azimuthOffsetsDeg.mapIndexed { index, azimuthDeg ->
            val rad = Math.toRadians(azimuthDeg.toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            // Rotate the horizontal camera offset around the world +Y axis.
            val hx = baseDirection.x * c + baseDirection.z * s
            val hz = -baseDirection.x * s + baseDirection.z * c
            val heightOffset = heightOffsetsMeters.getOrElse(index) { 0f }
            val position = Vec3(
                target.x + hx * radius,
                target.y + baseHeightOffset + heightOffset,
                target.z + hz * radius
            )
            val label = when {
                azimuthDeg < -1f -> "left"
                azimuthDeg > 1f -> "right"
                else -> "original_side"
            }
            SampledView(
                label = "view_$index-$label",
                pose = PoseWC.lookAt(position, target)
            )
        }
    }
}
