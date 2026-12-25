package com.scenecue.spatial.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthBackprojectionTest {

    @Test
    fun unprojectsPixelCentersWithCvAxesAndSkipsZeroDepth() {
        val camera = CameraModel(2f, 2f, 1f, 1f, 2, 2)
        val depth = shortArrayOf(1000, 2000, 3000, 0)
        val frame = RgbdFrame(
            frameId = 10L,
            pose = PoseWC.IDENTITY,
            intrinsics = camera,
            depthWidth = 2,
            depthHeight = 2,
            depthMm = depth,
            rgbArgb = intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFF000000.toInt()),
            rgbWidth = 2,
            rgbHeight = 2
        )
        val points = DepthBackprojector.backproject(frame)
        assertEquals(3, points.size)
        // Pixel (0.5,0.5) at 1m with fx=2,cx=1 -> x=-0.25,y=-0.25,z=1
        val p0 = points.first { abs(it.position.z - 1f) < 1e-4f }
        assertEquals(-0.25f, p0.position.x, 1e-4f)
        assertEquals(-0.25f, p0.position.y, 1e-4f)
        assertEquals(0xFFFF0000.toInt(), p0.rgb)
        val p1 = points.first { abs(it.position.z - 2f) < 1e-4f }
        assertEquals(0.5f, p1.position.x, 1e-4f)
        assertEquals(-0.5f, p1.position.y, 1e-4f)
        val p2 = points.first { abs(it.position.z - 3f) < 1e-4f }
        assertEquals(-0.75f, p2.position.x, 1e-4f)
        assertEquals(0.75f, p2.position.y, 1e-4f)
        assertTrue(points.none { abs(it.position.z) < 1e-4f })
    }

    @Test
    fun resampledDepthSamplesSourceGridWithoutDuplicateExplosion() {
        // 4x4 depth is a 2x nearest-neighbour upscale of a 2x2 source grid.
        val depth = shortArrayOf(
            1000, 1000, 2000, 2000,
            1000, 1000, 2000, 2000,
            3000, 3000, 0, 0,
            3000, 3000, 0, 0
        )
        val camera = CameraModel(4f, 4f, 2f, 2f, 4, 4)
        val frame = RgbdFrame(
            frameId = 11L,
            pose = PoseWC.IDENTITY,
            intrinsics = camera,
            depthWidth = 4,
            depthHeight = 4,
            depthMm = depth,
            sourceDepthWidth = 2,
            sourceDepthHeight = 2
        )
        val points = DepthBackprojector.backproject(frame)
        assertEquals(3, points.size)
        val depths = points.map { it.position.z }.sorted()
        assertEquals(1f, depths[0], 1e-4f)
        assertEquals(2f, depths[1], 1e-4f)
        assertEquals(3f, depths[2], 1e-4f)
    }

    @Test
    fun depthDiscontinuityReducesSplatScaleAtJumpAndKeepsCenterViewScoreHigher() {
        val depth = shortArrayOf(
            1000, 1000, 3000, 3000,
            1000, 1000, 3000, 3000,
            1000, 1000, 3000, 3000,
            1000, 1000, 3000, 3000
        )
        val camera = CameraModel(4f, 4f, 2f, 2f, 4, 4)
        val frame = RgbdFrame(
            frameId = 12L,
            pose = PoseWC.IDENTITY,
            intrinsics = camera,
            depthWidth = 4,
            depthHeight = 4,
            depthMm = depth
        )
        val points = DepthBackprojector.backproject(frame)
        assertEquals(16, points.size)
        assertEquals(8, points.count { it.splatScale < 1f })
        assertEquals(8, points.count { it.splatScale == 1f })
        assertTrue(points.maxOf { it.viewScore } > points.minOf { it.viewScore })
    }

    @Test
    fun accumulatorsKeepHighestConfidencePerVoxel() {
        val camera = CameraModel(1f, 1f, 0.5f, 0.5f, 1, 1)
        val frameLow = RgbdFrame(
            frameId = 1L,
            pose = PoseWC.IDENTITY,
            intrinsics = camera,
            depthWidth = 1,
            depthHeight = 1,
            depthMm = shortArrayOf(1000),
            confidence = byteArrayOf(50),
            rgbArgb = intArrayOf(0xFF112233.toInt()),
            rgbWidth = 1,
            rgbHeight = 1
        )
        val frameHigh = frameLow.copy(
            frameId = 2L,
            confidence = byteArrayOf(200.toByte()),
            rgbArgb = intArrayOf(0xFFAABBCC.toInt())
        )
        val cloud = CloudAccumulator(voxelSizeMeters = 0.05f).fuse(listOf(frameLow, frameHigh))
        assertEquals(1, cloud.size)
        assertEquals(200f / 255f, cloud.points.single().confidence, 1e-3f)
        assertEquals(0xFFAABBCC.toInt(), cloud.points.single().rgb)
        assertEquals(listOf(1L, 2L), cloud.sourceFrameIds)
    }
}
