package com.scenecue.spatial.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorPlaneEstimatorTest {

    private fun pt(x: Float, y: Float, z: Float): CloudPoint = CloudPoint(
        position = Vec3(x, y, z),
        rgb = 0xFF808080.toInt(),
        confidence = 0.9f,
        sourceFrameId = 1L
    )

    private fun horizontalCamera(y: Float = 1.45f, z: Float = 0f): PoseWC = PoseWC(
        rotation = Mat3.IDENTITY,
        translation = Vec3(0f, y, z)
    )

    @Test
    fun estimatesLowestDenseFloorBandAndIgnoresTableAndWall() {
        val points = ArrayList<CloudPoint>()
        for (ix in -20..20) {
            for (iz in -20..20) {
                points += pt(ix * 0.1f, 0f, iz * 0.1f)
            }
        }
        // Dense table surface at 0.75 m and a vertical wall; neither should be chosen.
        for (ix in 0..30) points += pt(-1.5f + ix * 0.1f, 0.75f, 1.0f)
        for (iy in 0..40) {
            for (ix in 0..20) {
                points += pt(-1f + ix * 0.1f, iy * 0.05f, 2.0f)
            }
        }
        val estimate = FloorPlaneEstimator.estimate(points, horizontalCamera())
        assertNotNull(estimate)
        assertEquals(0f, estimate!!.floorY, 0.08f)
        assertTrue(estimate.extentX >= 2f)
        assertTrue(estimate.supportPoints >= 100)
    }

    @Test
    fun rejectsWallOnlyCloudWithoutFloor() {
        val points = ArrayList<CloudPoint>()
        for (iy in 0..40) {
            for (ix in 0..20) {
                points += pt(-1f + ix * 0.1f, 0.2f + iy * 0.05f, 2.0f)
            }
        }
        assertNull(FloorPlaneEstimator.estimate(points, horizontalCamera()))
    }

    @Test
    fun ignoresTableTopWhenCameraHeightDifferenceIsTooSmall() {
        val points = ArrayList<CloudPoint>()
        for (ix in -15..15) {
            for (iz in -15..15) {
                points += pt(ix * 0.1f, 0.70f, 0.5f + iz * 0.1f)
            }
        }
        // 0.75 m above a 0.70 m table is below the plausible camera-to-floor height.
        assertNull(FloorPlaneEstimator.estimate(points, horizontalCamera(y = 1.45f)))
    }

    @Test
    fun estimatesFloorWithPitchedCameraPose() {
        val points = ArrayList<CloudPoint>()
        for (ix in -15..15) {
            for (iz in 0..25) {
                points += pt(ix * 0.1f, -1.0f, 1.0f + iz * 0.1f)
            }
        }
        // Camera 1.6 m above the floor plane, pitched down ~20 degrees.
        val pitch = Math.toRadians(20.0).toFloat()
        val rotation = Mat3(
            1f, 0f, 0f,
            0f, kotlin.math.cos(pitch), -kotlin.math.sin(pitch),
            0f, kotlin.math.sin(pitch), kotlin.math.cos(pitch)
        )
        val estimate = FloorPlaneEstimator.estimate(
            points,
            PoseWC(rotation = rotation, translation = Vec3(0f, 0.6f, 0f))
        )
        assertNotNull(estimate)
        assertEquals(-1.0f, estimate!!.floorY, 0.08f)
    }
}
