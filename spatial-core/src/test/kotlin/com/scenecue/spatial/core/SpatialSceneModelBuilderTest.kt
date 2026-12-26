package com.scenecue.spatial.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialSceneModelBuilderTest {

    @Test
    fun labelsTargetDepthRegionAndBuildsWorldModelAcrossFrames() {
        val camera = CameraModel(16f, 16f, 8f, 6f, 16, 12)
        val region = SpatialTargetRegion(
            objectId = TARGET_ID,
            left = 0.25f,
            top = 0.20f,
            right = 0.75f,
            bottom = 0.80f,
            centerDepthMeters = 2.5f,
            depthToleranceMeters = 0.35f
        )
        val inputs = listOf(
            inputFrame(1L, camera, region),
            inputFrame(2L, camera, region)
        )

        val result = SpatialSceneModelBuilder(
            voxelSizeMeters = 0.025f,
            maxPoints = 2_000,
            sampleStride = 1,
            minTargetPoints = 8
        ).build(inputs, setOf(TARGET_ID))

        val model = result.model
        assertNotNull(model)
        assertTrue(result.scenePointCount > result.targetPointCount)
        assertTrue(result.targetPointCount >= 8)
        assertEquals(2.5f, model!!.targetWorld.z, 0.08f)
        assertTrue(model.cloud.points.any { it.objectId == 0 })
        assertTrue(model.cloud.points.any { it.objectId == TARGET_ID })
        assertEquals(listOf(1L, 2L), model.sourceFrameIds)
    }

    @Test
    fun depthBandKeepsBackgroundInsideLooseDetectorBoxOutOfTarget() {
        val width = 16
        val height = 12
        val depth = ShortArray(width * height) { 5_000.toShort() }
        for (y in 3..8) {
            for (x in 5..10) {
                depth[y * width + x] = 2_500.toShort()
            }
        }
        val frame = RgbdFrame(
            frameId = 7L,
            pose = PoseWC.IDENTITY,
            intrinsics = CameraModel(16f, 16f, 8f, 6f, width, height),
            depthWidth = width,
            depthHeight = height,
            depthMm = depth
        )
        val region = SpatialTargetRegion(
            objectId = TARGET_ID,
            left = 0f,
            top = 0f,
            right = 1f,
            bottom = 1f,
            centerDepthMeters = 2.5f,
            depthToleranceMeters = 0.3f
        )

        val result = SpatialSceneModelBuilder(
            voxelSizeMeters = 0.01f,
            maxPoints = 2_000,
            sampleStride = 1,
            minTargetPoints = 8
        ).build(listOf(SpatialSceneFrameInput(frame, listOf(region))), setOf(TARGET_ID))

        assertNotNull(result.model)
        assertTrue(result.targetPointCount in 30..40)
        assertTrue(result.scenePointCount > result.targetPointCount)
        assertEquals(2.5f, result.model!!.targetWorld.z, 0.05f)
    }

    @Test
    fun refusesToBuildWhenNoTargetSupportIsObserved() {
        val frame = RgbdFrame(
            frameId = 9L,
            pose = PoseWC.IDENTITY,
            intrinsics = CameraModel(8f, 8f, 4f, 3f, 8, 6),
            depthWidth = 8,
            depthHeight = 6,
            depthMm = ShortArray(48)
        )
        val result = SpatialSceneModelBuilder(minTargetPoints = 4).build(
            listOf(
                SpatialSceneFrameInput(
                    frame,
                    listOf(SpatialTargetRegion(TARGET_ID, 0.2f, 0.2f, 0.8f, 0.8f))
                )
            ),
            setOf(TARGET_ID)
        )

        assertNull(result.model)
        assertEquals("INSUFFICIENT_TARGET_POINTS", result.reason)
    }

    private fun inputFrame(
        frameId: Long,
        camera: CameraModel,
        region: SpatialTargetRegion
    ): SpatialSceneFrameInput {
        val width = camera.width
        val height = camera.height
        val depth = ShortArray(width * height) { 5_000.toShort() }
        for (y in 3..8) {
            for (x in 5..10) {
                depth[y * width + x] = 2_500.toShort()
            }
        }
        return SpatialSceneFrameInput(
            rgbd = RgbdFrame(
                frameId = frameId,
                pose = PoseWC.fromQuaternion(
                    tx = (frameId - 1L) * 0.05f,
                    ty = 0f,
                    tz = 0f,
                    qx = 0f,
                    qy = 0f,
                    qz = 0f,
                    qw = 1f
                ),
                intrinsics = camera,
                depthWidth = width,
                depthHeight = height,
                depthMm = depth,
                confidence = ByteArray(width * height) { 220.toByte() }
            ),
            targetRegions = listOf(region)
        )
    }

    @Test
    fun subjectDepthSelectorPrefersNearestSubstantialForegroundCluster() {
        val bicycle = List(14) { 2_250 + (it % 5) * 8 }
        val background = List(48) { 5_200 + (it % 7) * 12 }
        val band = SubjectDepthBandSelector.select(bicycle + background)
        assertNotNull(band)
        assertEquals(2.26f, band!!.centerMeters, 0.12f)
        assertTrue(band.inlierCount >= 12)
    }

    @Test
    fun subjectDepthSelectorIgnoresTinyNearNoiseAndFallsBackToLargestCluster() {
        val tinyNoise = listOf(310, 330, 350, 370, 390)
        val subject = List(24) { 2_420 + (it % 6) * 10 }
        val nearest = SubjectDepthBandSelector.select(tinyNoise + subject)
        assertNotNull(nearest)
        assertEquals(2.44f, nearest!!.centerMeters, 0.12f)

        val noisySubject = List(20) { 3_100 + (it % 4) * 15 } + tinyNoise
        val fallback = SubjectDepthBandSelector.select(noisySubject, minSamples = 12)
        assertNotNull(fallback)
        assertEquals(3.12f, fallback!!.centerMeters, 0.15f)
    }

    companion object {
        private const val TARGET_ID = 1
    }
}
