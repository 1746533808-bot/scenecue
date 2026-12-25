package com.scenecue.spatial.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToricSpaceSamplingTest {

    private val camera = CameraModel(
        fx = 300f,
        fy = 300f,
        cx = 80f,
        cy = 60f,
        width = 160,
        height = 120
    )

    private fun dual(
        a: Vec3 = Vec3(0.45f, 0f, 5f),
        b: Vec3 = Vec3(-0.45f, 0f, 5f),
        xa: Float = 0.35f,
        xb: Float = 0.65f
    ) = DualSubjectConstraint(
        objectIdA = 1,
        objectIdB = 2,
        worldA = a,
        worldB = b,
        targetX_A = xa,
        targetX_B = xb,
        targetY_A = 0.5f,
        targetY_B = 0.5f
    )

    @Test
    fun toricSamplerMatchesDesiredTwoSubjectLayout() {
        val constraint = dual()
        val candidates = ToricSpaceSampler().generate(
            dual = constraint,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            config = ToricSpaceConfig(maxCandidates = 12, maxAcceptableLayoutError = 0.02f)
        )
        assertTrue(candidates.isNotEmpty())
        assertTrue(candidates.any { it.source == DualSubjectCandidateSource.TORIC })
        val best = candidates.minByOrNull { it.layoutError }
        assertNotNull(best)
        best!!
        assertTrue("Expected small layout error, got ${best.layoutError}", best.layoutError < 0.01f)
        val normA = best.normA
        val normB = best.normB
        assertNotNull(normA)
        assertNotNull(normB)
        assertTrue(abs(normA!!.first - constraint.targetX_A) < 0.04f)
        assertTrue(abs(normB!!.first - constraint.targetX_B) < 0.04f)
        assertTrue(best.projectedA!!.depth > 0.1f)
        assertTrue(best.projectedB!!.depth > 0.1f)
    }

    @Test
    fun toricSamplerFallsBackOnInsufficientBaseline() {
        val constraint = dual(
            a = Vec3(0f, 0f, 5f),
            b = Vec3(0.05f, 0f, 5f)
        )
        val candidates = ToricSpaceSampler().generate(
            dual = constraint,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            config = ToricSpaceConfig(maxCandidates = 10)
        )
        assertTrue(candidates.isNotEmpty())
        assertTrue(candidates.all { it.source == DualSubjectCandidateSource.FALLBACK })
        assertTrue(candidates.all { it.projectedA != null && it.projectedB != null })
        assertTrue(candidates.size <= 10)
    }

    @Test
    fun toricPlannerAcceptsLayoutAndEnforcesDualConstraints() {
        val constraint = dual()
        val points = mutableListOf<CloudPoint>()
        var x = -2f
        while (x <= 2f + 1e-4f) {
            var y = -1.2f
            while (y <= 1.2f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 7f), 0xFF405060.toInt(), 0.85f, 0L, 0)
                y += 0.10f
            }
            x += 0.10f
        }
        for ((center, id) in listOf(constraint.worldA to 1, constraint.worldB to 2)) {
            var dx = -0.10f
            while (dx <= 0.10f + 1e-4f) {
                var dy = -0.20f
                while (dy <= 0.20f + 1e-4f) {
                    points += CloudPoint(
                        Vec3(center.x + dx, center.y + dy, center.z),
                        0xFF30C060.toInt(),
                        0.92f,
                        1L,
                        id
                    )
                    dy += 0.02f
                }
                dx += 0.02f
            }
        }
        val cloud = ColoredPointCloud(points, pointSizeMeters = 0.035f, sourceFrameIds = listOf(0L, 1L))
        val result = ToricCameraPlanner().plan(
            sceneCloud = cloud,
            dual = constraint,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = FramingTarget(
                minHeightRatio = 0.12f,
                maxHeightRatio = 0.65f,
                minHeadroomRatio = 0.02f,
                maxCenterOffset = 0.40f,
                minConservativeVisibility = 0.50f,
                maxTargetUnknownRatio = 0.35f,
                minTargetPixels = 25
            ),
            renderWidth = 160,
            renderHeight = 120,
            toricConfig = ToricSpaceConfig(maxCandidates = 8, maxAcceptableLayoutError = 0.08f)
        )
        assertTrue(result.candidates.isNotEmpty())
        assertTrue(result.accepted.isNotEmpty())
        val best = result.best
        assertNotNull(best)
        assertTrue(best!!.accepted)
        assertTrue(best.rejectionReasons.isEmpty())
        assertTrue(best.candidate.layoutError <= 0.08f)
        assertTrue(best.evaluated.accepted)
        assertTrue(result.message.contains("推荐"))
        result.accepted.forEach { evaluation ->
            assertTrue(evaluation.accepted)
            assertTrue(evaluation.candidate.normA!!.first in 0f..1f)
            assertTrue(evaluation.candidate.normB!!.first in 0f..1f)
        }
    }

    @Test
    fun toricPlannerRejectsImpossibleLayoutTarget() {
        val constraint = dual(xa = 1.20f, xb = -0.20f)
        val points = mutableListOf<CloudPoint>()
        for ((center, id) in listOf(constraint.worldA to 1, constraint.worldB to 2)) {
            var dx = -0.10f
            while (dx <= 0.10f + 1e-4f) {
                var dy = -0.20f
                while (dy <= 0.20f + 1e-4f) {
                    points += CloudPoint(
                        Vec3(center.x + dx, center.y + dy, center.z),
                        0xFF30C060.toInt(),
                        0.92f,
                        1L,
                        id
                    )
                    dy += 0.02f
                }
                dx += 0.02f
            }
        }
        val result = ToricCameraPlanner().plan(
            sceneCloud = ColoredPointCloud(points, pointSizeMeters = 0.035f),
            dual = constraint,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            renderWidth = 160,
            renderHeight = 120,
            toricConfig = ToricSpaceConfig(maxCandidates = 6, maxAcceptableLayoutError = 0.05f)
        )
        assertTrue(result.candidates.isNotEmpty())
        assertTrue(result.accepted.isEmpty())
        assertTrue(result.best == null)
        assertTrue(result.rejected.any { evaluation ->
            evaluation.rejectionReasons.contains("DUAL_LAYOUT_ERROR") ||
                evaluation.rejectionReasons.contains("DUAL_SUBJECT_OUT_OF_FRAME")
        })
    }
}
