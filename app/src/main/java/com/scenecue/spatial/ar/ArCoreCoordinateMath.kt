package com.scenecue.spatial.ar

/**
 * Pure-Kotlin coordinate/depth helpers used by the Android ARCore adapter.
 * Kept free of ARCore imports so they can be unit-tested on the JVM.
 */
object ArCoreCoordinateMath {

    /**
     * Convert an ARCore camera-to-world pose (camera axes: +X right, +Y up, +Z back)
     * to the contract/OpenCV camera axes (+X right, +Y down, +Z forward):
     * R_W_CV = R_W_AR * diag(1, -1, -1).
     *
     * The quaternion representing diag(1,-1,-1) is (x=1, y=0, z=0, w=0),
     * i.e. a 180-degree rotation about X. Quaternion layout is [x, y, z, w].
     */
    fun arToCvQuaternion(qx: Float, qy: Float, qz: Float, qw: Float): FloatArray =
        quaternionMultiply(qx, qy, qz, qw, 1f, 0f, 0f, 0f)

    fun quaternionMultiply(
        ax: Float, ay: Float, az: Float, aw: Float,
        bx: Float, by: Float, bz: Float, bw: Float
    ): FloatArray {
        val x = aw * bx + ax * bw + ay * bz - az * by
        val y = aw * by - ax * bz + ay * bw + az * bx
        val z = aw * bz + ax * by - ay * bx + az * bw
        val w = aw * bw - ax * bx - ay * by - az * bz
        return floatArrayOf(x, y, z, w)
    }

    fun rotateVectorByQuaternion(
        vx: Float, vy: Float, vz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float
    ): FloatArray {
        // v' = v + 2 * cross(q.xyz, cross(q.xyz, v) + q.w * v)
        val tx = 2f * (qy * vz - qz * vy)
        val ty = 2f * (qz * vx - qx * vz)
        val tz = 2f * (qx * vy - qy * vx)
        val x = vx + qw * tx + (qy * tz - qz * ty)
        val y = vy + qw * ty + (qz * tx - qx * tz)
        val z = vz + qw * tz + (qx * ty - qy * tx)
        return floatArrayOf(x, y, z)
    }

    /**
     * Resample a raw depth/confidence grid to the camera intrinsics resolution with nearest
     * neighbour sampling. Values are in millimetres; 0 stays 0 (invalid/no return).
     */
    fun resampleDepthNearest(
        depth: ShortArray,
        srcW: Int,
        srcH: Int,
        confidence: ByteArray?,
        dstW: Int,
        dstH: Int
    ): ResampledDepth {
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0) { "invalid dimensions" }
        require(depth.size >= srcW * srcH) { "depth buffer smaller than dimensions" }
        val outDepth = ShortArray(dstW * dstH)
        val outConfidence = if (confidence != null && confidence.size >= srcW * srcH) {
            ByteArray(dstW * dstH)
        } else {
            null
        }
        for (y in 0 until dstH) {
            val sy = (((y + 0.5f) * srcH / dstH).toInt()).coerceIn(0, srcH - 1)
            val srcRow = sy * srcW
            val dstRow = y * dstW
            for (x in 0 until dstW) {
                val sx = (((x + 0.5f) * srcW / dstW).toInt()).coerceIn(0, srcW - 1)
                val srcIndex = srcRow + sx
                outDepth[dstRow + x] = depth[srcIndex]
                if (outConfidence != null && confidence != null) {
                    outConfidence[dstRow + x] = confidence[srcIndex]
                }
            }
        }
        return ResampledDepth(outDepth, outConfidence)
    }

    data class ResampledDepth(
        val depthMm: ShortArray,
        val confidence: ByteArray?
    )
}
