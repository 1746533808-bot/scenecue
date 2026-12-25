package com.scenecue.spatial.core

import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Float): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)
    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z
    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )
    fun length(): Float = sqrt(dot(this))
    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-8f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 0f)
    }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val UP = Vec3(0f, 1f, 0f)
    }
}

data class Mat3(
    val m00: Float, val m01: Float, val m02: Float,
    val m10: Float, val m11: Float, val m12: Float,
    val m20: Float, val m21: Float, val m22: Float
) {
    operator fun times(v: Vec3): Vec3 = Vec3(
        m00 * v.x + m01 * v.y + m02 * v.z,
        m10 * v.x + m11 * v.y + m12 * v.z,
        m20 * v.x + m21 * v.y + m22 * v.z
    )

    fun transpose(): Mat3 = Mat3(
        m00, m10, m20,
        m01, m11, m21,
        m02, m12, m22
    )

    operator fun times(other: Mat3): Mat3 = Mat3(
        m00 * other.m00 + m01 * other.m10 + m02 * other.m20,
        m00 * other.m01 + m01 * other.m11 + m02 * other.m21,
        m00 * other.m02 + m01 * other.m12 + m02 * other.m22,
        m10 * other.m00 + m11 * other.m10 + m12 * other.m20,
        m10 * other.m01 + m11 * other.m11 + m12 * other.m21,
        m10 * other.m02 + m11 * other.m12 + m12 * other.m22,
        m20 * other.m00 + m21 * other.m10 + m22 * other.m20,
        m20 * other.m01 + m21 * other.m11 + m22 * other.m21,
        m20 * other.m02 + m21 * other.m12 + m22 * other.m22
    )

    companion object {
        val IDENTITY = Mat3(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f
        )

        fun fromColumns(c0: Vec3, c1: Vec3, c2: Vec3): Mat3 = Mat3(
            c0.x, c1.x, c2.x,
            c0.y, c1.y, c2.y,
            c0.z, c1.z, c2.z
        )

        fun fromQuaternion(qx: Float, qy: Float, qz: Float, qw: Float): Mat3 {
            val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
            if (len < 1e-8f) return IDENTITY
            val x = qx / len
            val y = qy / len
            val z = qz / len
            val w = qw / len
            return Mat3(
                1f - 2f * (y * y + z * z), 2f * (x * y - z * w), 2f * (x * z + y * w),
                2f * (x * y + z * w), 1f - 2f * (x * x + z * z), 2f * (y * z - x * w),
                2f * (x * z - y * w), 2f * (y * z + x * w), 1f - 2f * (x * x + y * y)
            )
        }
    }
}

/** Camera-to-world transform T_WC with CV camera axes (+X right, +Y down, +Z forward). */
data class PoseWC(val rotation: Mat3, val translation: Vec3) {
    fun transformPoint(point: Vec3): Vec3 = rotation * point + translation

    fun transformDirection(direction: Vec3): Vec3 = rotation * direction

    fun inverse(): PoseWC {
        val rt = rotation.transpose()
        return PoseWC(rt, rt * translation * -1f)
    }

    fun cameraPosition(): Vec3 = translation

    fun cameraForward(): Vec3 = rotation * Vec3(0f, 0f, 1f)
    fun cameraRight(): Vec3 = rotation * Vec3(1f, 0f, 0f)
    fun cameraDown(): Vec3 = rotation * Vec3(0f, 1f, 0f)

    companion object {
        val IDENTITY = PoseWC(Mat3.IDENTITY, Vec3.ZERO)

        fun fromQuaternion(
            tx: Float, ty: Float, tz: Float,
            qx: Float, qy: Float, qz: Float, qw: Float
        ): PoseWC = PoseWC(Mat3.fromQuaternion(qx, qy, qz, qw), Vec3(tx, ty, tz))

        fun lookAt(position: Vec3, target: Vec3, worldUp: Vec3 = Vec3.UP): PoseWC {
            val forward = (target - position).normalized()
            var right = forward.cross(worldUp)
            if (right.length() < 1e-5f) {
                right = forward.cross(Vec3(0f, 0f, 1f))
            }
            right = right.normalized()
            val down = forward.cross(right).normalized()
            return PoseWC(Mat3.fromColumns(right, down, forward), position)
        }
    }
}

data class ProjectedPoint(val u: Float, val v: Float, val depth: Float)

/** Pinhole camera model for CV camera axes. */
data class CameraModel(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int
) {
    fun scaledTo(newWidth: Int, newHeight: Int): CameraModel {
        val sx = newWidth.toFloat() / width.toFloat()
        val sy = newHeight.toFloat() / height.toFloat()
        return CameraModel(fx * sx, fy * sy, cx * sx, cy * sy, newWidth, newHeight)
    }

    fun project(point: Vec3): ProjectedPoint? {
        if (point.z <= 1e-5f) return null
        return ProjectedPoint(
            u = fx * point.x / point.z + cx,
            v = fy * point.y / point.z + cy,
            depth = point.z
        )
    }

    fun unproject(u: Float, v: Float, depth: Float): Vec3 = Vec3(
        (u - cx) / fx * depth,
        (v - cy) / fy * depth,
        depth
    )
}
