package com.scenecue.spatial.core

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraPathPlanningTest {

    private val camera = CameraModel(
        fx = 300f,
        fy = 300f,
        cx = 80f,
        cy = 60f,
        width = 160,
        height = 120
    )
    private val targetWorld = Vec3(0f, 0f, 4f)
    private val targetIds = setOf(2)

    private fun cleanScene(includeOccluder: Boolean = false): ColoredPointCloud {
        val points = mutableListOf<CloudPoint>()
        // background wall at z=6
        var x = -4f
        while (x <= 4f + 1e-4f) {
            var y = -2f
            while (y <= 2f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 6f), 0xFF405060.toInt(), 0.85f, 0L, 0)
                y += 0.10f
            }
            x += 0.10f
        }
        // target at z=4
        x = -0.25f
        while (x <= 0.25f + 1e-4f) {
            var y = -0.25f
            while (y <= 0.25f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 4f), 0xFF30C060.toInt(), 0.92f, 1L, 2)
                y += 0.02f
            }
            x += 0.02f
        }
        if (includeOccluder) {
            x = -0.30f
            while (x <= 0.30f + 1e-4f) {
                var y = -0.40f
                while (y <= 0.40f + 1e-4f) {
                    points += CloudPoint(Vec3(x, y, 1.5f), 0xFFB03030.toInt(), 0.95f, 2L, 0)
                    y += 0.03f
                }
                x += 0.03f
            }
        }
        return ColoredPointCloud(points, pointSizeMeters = 0.035f, sourceFrameIds = listOf(0L, 1L))
    }

    @Test
    fun generatesAtomicShortPathsAndAcceptsCleanScene() {
        val config = CameraPathConfig(
            truckMeters = 0.4f,
            dollyMeters = 0.3f,
            orbitDegrees = 15f,
            craneMeters = 0.2f,
            sampleCount = 5
        )
        val plan = CameraPathPlanner().plan(
            sceneCloud = cleanScene(),
            targetObjectIds = targetIds,
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            renderWidth = 160,
            renderHeight = 120,
            config = config
        )
        assertTrue(plan.paths.size >= 8)
        assertTrue(
            plan.paths.map { it.kind }.containsAll(
                listOf(
                    CameraPathKind.TRUCK_LEFT,
                    CameraPathKind.TRUCK_RIGHT,
                    CameraPathKind.DOLLY_IN,
                    CameraPathKind.DOLLY_OUT,
                    CameraPathKind.ORBIT_LEFT,
                    CameraPathKind.ORBIT_RIGHT,
                    CameraPathKind.CRANE_UP
                )
            )
        )
        assertTrue(plan.accepted.isNotEmpty())
        val best = plan.best
        assertNotNull(best)
        assertTrue(best!!.frames.size >= 5)
        assertTrue(best.metrics.worstConservativeVisibility >= 0.65f)
        assertTrue(best.metrics.pathLengthMeters > 0f)
        assertTrue(best.metrics.smoothness in 0f..1f)
        assertTrue(best.metrics.outOfFrameFrames == 0)
        plan.accepted.forEach { path ->
            assertTrue(path.accepted)
            assertTrue(path.rejectionReasons.isEmpty())
            assertTrue(path.frames.all { it.evaluated.accepted })
        }
    }

    @Test
    fun nearForegroundOccluderRejectsAffectedPaths() {
        val plan = CameraPathPlanner().plan(
            sceneCloud = cleanScene(includeOccluder = true),
            targetObjectIds = targetIds,
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            renderWidth = 160,
            renderHeight = 120,
            config = CameraPathConfig(sampleCount = 5)
        )
        assertTrue(plan.paths.all { it.frames.size >= 5 })
        assertTrue(plan.rejected.isNotEmpty())
        assertTrue(
            plan.rejected.any { path ->
                path.rejectionReasons.any {
                    it == "FOREGROUND_OBSTRUCTION" ||
                        it == "OCCLUDED_OR_UNKNOWN" ||
                        it == "TARGET_UNKNOWN"
                }
            }
        )
        plan.rejected.forEach { path ->
            assertTrue(path.frames.any { !it.evaluated.accepted })
        }
    }

    @Test
    fun autoShortensMidOccludedGeneratedTruckPath() {
        val points = cleanScene().points.toMutableList()
        // A narrow occluder drops conservative visibility below the hard threshold around t=0.75
        // while both endpoints stay accepted:
        // t=0 line x=0; t=0.75 (camera x=-0.45) sees target span x[-0.35..-0.10];
        // t=1 (camera x=-0.60) sees span x[-0.425..-0.175] -> only a small edge overlaps.
        var x = -0.23f
        while (x <= -0.13f + 1e-4f) {
            var y = -0.25f
            while (y <= 0.25f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 2f), 0xFFB03030.toInt(), 0.95f, 3L, 0)
                y += 0.025f
            }
            x += 0.02f
        }
        val scene = ColoredPointCloud(points, pointSizeMeters = 0.035f)
        val config = CameraPathConfig(
            truckMeters = 0.6f,
            dollyMeters = 0.3f,
            orbitDegrees = 12f,
            craneMeters = 0.2f,
            sampleCount = 5,
            refineOcclusionEdges = true,
            maxRefinePasses = 1,
            maxExtraSamples = 4,
            autoShortenOnMidFailure = true,
            shortenFactor = 0.10f
        )
        val plan = CameraPathPlanner().plan(
            sceneCloud = scene,
            targetObjectIds = targetIds,
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            renderWidth = 160,
            renderHeight = 120,
            config = config
        )
        val baseRight = plan.paths.first { it.kind == CameraPathKind.TRUCK_RIGHT && !it.id.contains("-short") }
        assertTrue("Base truck path should hit mid occlusion", !baseRight.accepted)
        assertTrue(baseRight.rejectionReasons.contains("MID_PATH_OCCLUSION"))
        val shortened = plan.paths.firstOrNull {
            it.kind == CameraPathKind.TRUCK_RIGHT && it.id.endsWith("-short10")
        }
        assertNotNull("Expected automatic shortened truck path", shortened)
        assertTrue("Shortened path should pass", shortened!!.accepted)
        assertTrue(plan.message.contains("自动缩短修复"))
    }

    @Test
    fun detectsMidPathOcclusionAndFlagsIt() {
        // Endpoints look straight at target; the middle of the path swings sideways so an
        // occluder at (x~1.5, z=2) blocks the line of sight only in the middle.
        val points = cleanScene().points.toMutableList()
        var x = 0.8f
        while (x <= 2.2f + 1e-4f) {
            var y = -0.5f
            while (y <= 0.5f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 2f), 0xFFB03030.toInt(), 0.95f, 3L, 0)
                y += 0.03f
            }
            x += 0.03f
        }
        val scene = ColoredPointCloud(points, pointSizeMeters = 0.035f)
        val midPath = CameraPathCandidate(
            id = "mid-test",
            kind = CameraPathKind.TRUCK_RIGHT,
            label = "mid occlusion test",
            poseAt = { t ->
                val offsetX = 3f * sin(PI.toFloat() * t.coerceIn(0f, 1f))
                PoseWC.lookAt(Vec3(offsetX, 0f, 0f), targetWorld)
            },
            nominalEndPose = PoseWC.lookAt(Vec3(0f, 0f, 0f), targetWorld),
            nominalTravelMeters = 0f
        )
        val plan = CameraPathPlanner().evaluate(
            paths = listOf(midPath),
            sceneCloud = scene,
            targetObjectIds = targetIds,
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            renderWidth = 160,
            renderHeight = 120,
            config = CameraPathConfig(
                sampleCount = 5,
                refineOcclusionEdges = true,
                maxRefinePasses = 1,
                maxExtraSamples = 4,
                durationMs = 3000L
            )
        )
        val path = plan.paths.single()
        assertTrue("Expected densified frames", path.frames.size >= 5)
        val first = path.frames.first()
        val last = path.frames.last()
        assertTrue("Endpoint start should see target", first.evaluated.accepted)
        assertTrue("Endpoint end should see target", last.evaluated.accepted)
        assertTrue(path.rejectionReasons.contains("MID_PATH_OCCLUSION"))
        assertTrue(path.metrics.worstConservativeVisibility < 0.65f)
        assertTrue(path.metrics.worstVisibilityAtT in 0.01f..0.99f)
        assertTrue(!path.accepted)
        assertTrue(plan.best == null)
        assertTrue(plan.message.contains("中段"))
    }
}
