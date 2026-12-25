package com.scenecue.spatial.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualViewRendererTest {

    private val camera = CameraModel(
        fx = 300f,
        fy = 300f,
        cx = 80f,
        cy = 60f,
        width = 160,
        height = 120
    )

    private fun syntheticCloud(): ColoredPointCloud {
        val points = mutableListOf<CloudPoint>()
        // Far blue plane at z = 4m.
        var x = -0.8f
        while (x <= 0.8f + 1e-4f) {
            var y = -0.6f
            while (y <= 0.6f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 4f), 0xFF0000FF.toInt(), 0.85f, 1L)
                y += 0.04f
            }
            x += 0.04f
        }
        // Near red square at z = 2m, occluding the center of the far plane.
        x = -0.35f
        while (x <= 0.35f + 1e-4f) {
            var y = -0.3f
            while (y <= 0.3f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 2f), 0xFFFF0000.toInt(), 0.95f, 2L)
                y += 0.03f
            }
            x += 0.03f
        }
        return ColoredPointCloud(points, pointSizeMeters = 0.04f, sourceFrameIds = listOf(1L, 2L))
    }

    @Test
    fun zBufferKeepsNearSurfaceAndReportsUnknown() {
        val view = VirtualViewRenderer().render(
            cloud = syntheticCloud(),
            virtualPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            width = 160,
            height = 120
        )
        // Center ray hits the near red square at ~2m.
        assertTrue(view.isObserved(80, 60))
        assertEquals(0xFFFF0000.toInt(), view.argbAt(80, 60))
        assertEquals(2f, view.depthAt(80, 60), 0.06f)
        assertEquals(0.95f, view.confidenceAt(80, 60), 0.02f)

        // Off-center ray misses the near red square but hits the far blue plane at ~4m.
        assertTrue(view.isObserved(139, 96))
        assertEquals(0xFF0000FF.toInt(), view.argbAt(139, 96))
        assertEquals(4f, view.depthAt(139, 96), 0.12f)
        assertTrue(view.depthAt(139, 96) > view.depthAt(80, 60))

        // Extreme corner has no points -> unknown, not hallucinated.
        assertFalse(view.isObserved(1, 1))
        assertTrue(view.unknownRatio > 0f)
        assertTrue(view.coverageRatio > 0f)
        assertEquals(1f, view.coverageRatio + view.unknownRatio, 1e-4f)
        assertTrue(view.previewConfidence in 0f..1f)
    }

    @Test
    fun movingVirtualCameraAndOrbitViewsProduceClearlyDifferentImages() {
        val cloud = syntheticCloud()
        val renderer = VirtualViewRenderer()
        val target = Vec3(0f, 0f, 3f)
        val views = ViewpointSampler.orbitViews(PoseWC.IDENTITY, target)
        assertEquals(3, views.size)
        assertEquals(3, views.map { it.pose.translation }.toSet().size)

        val renders = views.map { sampled ->
            renderer.render(cloud, sampled.pose, camera, 160, 120)
        }
        assertTrue(renders.all { it.observedPixelCount > 0 })

        fun diffPixels(a: VirtualView, b: VirtualView): Int {
            var count = 0
            for (y in 0 until a.height) {
                for (x in 0 until a.width) {
                    if (a.isObserved(x, y) != b.isObserved(x, y) || a.argbAt(x, y) != b.argbAt(x, y)) {
                        count++
                    }
                }
            }
            return count
        }

        for (i in renders.indices) {
            for (j in i + 1 until renders.size) {
                assertTrue(
                    "views $i/$j are too similar",
                    diffPixels(renders[i], renders[j]) > 200
                )
            }
        }
    }

    @Test
    fun previewConfidenceDropsForLowConfidenceSparseCloud() {
        val dense = syntheticCloud()
        val lowConfidence = ColoredPointCloud(
            points = dense.points.take(300).map { it.copy(confidence = 0.1f) },
            pointSizeMeters = 0.04f
        )
        val renderer = VirtualViewRenderer()
        val good = renderer.render(dense, PoseWC.IDENTITY, camera, 160, 120)
        val sparse = renderer.render(lowConfidence, PoseWC.IDENTITY, camera, 160, 120)
        assertTrue(sparse.coverageRatio <= good.coverageRatio)
        assertTrue(sparse.previewConfidence < good.previewConfidence)
    }

    private fun overShoulderCloud(): ColoredPointCloud {
        val points = mutableListOf<CloudPoint>()
        // Background wall (objectId 0) at z = 6m.
        var x = -2f
        while (x <= 2f + 1e-4f) {
            var y = -1.2f
            while (y <= 1.2f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 6f), 0xFF405060.toInt(), 0.8f, 0L, 0)
                y += 0.08f
            }
            x += 0.08f
        }
        // Foreground person's shoulder/body (objectId 1) at z = 1.5m, blocking center.
        x = -0.7f
        while (x <= 0.15f + 1e-4f) {
            var y = -0.5f
            while (y <= 0.6f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 1.5f), 0xFFB03030.toInt(), 0.95f, 1L, 1)
                y += 0.015f
            }
            x += 0.015f
        }
        // Target listener's face (objectId 2) at z = 4m, smaller and behind the shoulder.
        x = -0.25f
        while (x <= 0.25f + 1e-4f) {
            var y = -0.25f
            while (y <= 0.25f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 4f), 0xFF30C060.toInt(), 0.92f, 2L, 2)
                y += 0.025f
            }
            x += 0.025f
        }
        return ColoredPointCloud(points, pointSizeMeters = 0.035f, sourceFrameIds = listOf(0L, 1L, 2L))
    }

    @Test
    fun overShoulderTargetVisibilityIsOccludedInPlaceAndVisibleAfterMovingRight() {
        val cloud = overShoulderCloud()
        val renderer = VirtualViewRenderer()
        val targetIds = setOf(2)

        val inPlace = renderer.renderWithTargetVisibility(
            cloud = cloud,
            virtualPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            targetObjectIds = targetIds,
            width = 160,
            height = 120
        )
        assertTrue(inPlace.visibility.reliable)
        assertEquals(1, inPlace.sceneView.objectIdAt(80, 60))
        assertEquals(2, inPlace.targetView.objectIdAt(80, 60))
        assertTrue(inPlace.targetView.exportObjectIdMap().any { it == 2 })
        assertTrue(inPlace.visibility.occludedPixels > inPlace.visibility.visiblePixels)
        assertTrue(inPlace.visibility.conservativeVisibility < 0.2f)

        val movedRightPose = PoseWC.lookAt(Vec3(0.8f, 0f, 0f), Vec3(0f, 0f, 4f))
        val movedRight = renderer.renderWithTargetVisibility(
            cloud = cloud,
            virtualPose = movedRightPose,
            sourceCamera = camera,
            targetObjectIds = targetIds,
            width = 160,
            height = 120
        )
        assertTrue(movedRight.visibility.reliable)
        assertTrue(movedRight.visibility.conservativeVisibility > 0.8f)
        assertTrue(movedRight.visibility.visiblePixels > inPlace.visibility.visiblePixels)
    }

    @Test
    fun targetVisibilitySeparatesOccludedAndUnknownPixels() {
        val cloud = overShoulderCloud()
        val renderer = VirtualViewRenderer()
        val targetOnly = ColoredPointCloud(
            points = cloud.points.filter { it.objectId == 2 },
            pointSizeMeters = cloud.pointSizeMeters
        )
        val shoulderOnly = ColoredPointCloud(
            points = cloud.points.filter { it.objectId == 1 },
            pointSizeMeters = cloud.pointSizeMeters
        )
        val targetView = renderer.render(targetOnly, PoseWC.IDENTITY, camera, 160, 120)
        val shoulderView = renderer.render(shoulderOnly, PoseWC.IDENTITY, camera, 160, 120)
        val occluded = TargetVisibilityEvaluator.evaluate(shoulderView, targetView, setOf(2))
        assertEquals(0, occluded.visiblePixels)
        assertTrue(occluded.occludedPixels > 0)
        assertEquals(0f, occluded.conservativeVisibility, 1e-4f)
        assertEquals(0f, occluded.possibleVisibility, 1e-4f)

        val emptyScene = renderer.render(ColoredPointCloud(emptyList()), PoseWC.IDENTITY, camera, 160, 120)
        val unknown = TargetVisibilityEvaluator.evaluate(emptyScene, targetView, setOf(2))
        assertEquals(0, unknown.visiblePixels)
        assertEquals(0, unknown.occludedPixels)
        assertTrue(unknown.unknownPixels > 0)
        assertEquals(0f, unknown.conservativeVisibility, 1e-4f)
        assertTrue(unknown.possibleVisibility > 0.9f)
        assertTrue(unknown.unknownRatio > 0.9f)

        val unreliable = TargetVisibilityEvaluator.evaluate(
            shoulderView,
            targetView,
            setOf(2),
            minTargetPixels = 1_000_000
        )
        assertFalse(unreliable.reliable)
        assertTrue(unreliable.message?.contains("像素过少") == true)
    }

    @Test
    fun supportMaskSeparatesObservedLowConfidenceAndUnknown() {
        val cloud = ColoredPointCloud(
            points = listOf(
                CloudPoint(Vec3(0f, 0f, 2f), 0xFFFFFFFF.toInt(), 0.9f, 1L, 0),
                CloudPoint(Vec3(0.4f, 0f, 2f), 0xFF999999.toInt(), 0.1f, 1L, 0)
            ),
            pointSizeMeters = 0.04f
        )
        val view = VirtualViewRenderer().render(cloud, PoseWC.IDENTITY, camera, 160, 120)
        assertEquals(SupportMask.OBSERVED, view.supportAt(80, 60))
        assertEquals(SupportMask.LOW_CONFIDENCE, view.supportAt(140, 60))
        assertEquals(SupportMask.UNKNOWN, view.supportAt(0, 0))
        assertTrue(view.lowConfidencePixelCount > 0)
        assertTrue(view.exportSupportMask().any { it == SupportMask.OBSERVED })
        assertTrue(view.exportSupportMask().any { it == SupportMask.LOW_CONFIDENCE })
        assertTrue(view.exportSupportMask().any { it == SupportMask.UNKNOWN })
        // Debug rendering uses checkerboard for unknown and dims low-confidence pixels.
        assertTrue(view.exportDebugArgb()[0] != view.argbAt(0, 0))
    }

    @Test
    fun lowConfidenceTargetIsTreatedAsUnknownNotConfirmedVisible() {
        val cloud = overShoulderCloud()
        val renderer = VirtualViewRenderer()
        val lowConfidenceTarget = ColoredPointCloud(
            points = cloud.points.filter { it.objectId == 2 }
                .map { it.copy(confidence = 0.1f) },
            pointSizeMeters = cloud.pointSizeMeters
        )
        val targetView = renderer.render(lowConfidenceTarget, PoseWC.IDENTITY, camera, 160, 120)
        val emptyScene = renderer.render(ColoredPointCloud(emptyList()), PoseWC.IDENTITY, camera, 160, 120)
        val visibility = TargetVisibilityEvaluator.evaluate(emptyScene, targetView, setOf(2))
        assertEquals(0, visibility.visiblePixels)
        assertTrue(visibility.unknownPixels > 0)
        assertEquals(0f, visibility.conservativeVisibility, 1e-4f)
        assertTrue(visibility.possibleVisibility > 0.9f)
    }

    @Test
    fun lookAtPosePointsOpticalAxisAtTarget() {
        val target = Vec3(1f, 0.5f, 3f)
        val pose = PoseWC.lookAt(Vec3(0f, 0f, 0f), target)
        val forward = pose.cameraForward()
        val expected = (target - pose.cameraPosition()).normalized()
        assertTrue(abs(forward.x - expected.x) < 1e-4f)
        assertTrue(abs(forward.y - expected.y) < 1e-4f)
        assertTrue(abs(forward.z - expected.z) < 1e-4f)
        val right = pose.cameraRight()
        val down = pose.cameraDown()
        // CV right-handed camera axes: right x down = forward.
        val cross = right.cross(down)
        assertTrue(abs(cross.x - forward.x) < 1e-4f)
        assertTrue(abs(cross.y - forward.y) < 1e-4f)
        assertTrue(abs(cross.z - forward.z) < 1e-4f)
    }
}
