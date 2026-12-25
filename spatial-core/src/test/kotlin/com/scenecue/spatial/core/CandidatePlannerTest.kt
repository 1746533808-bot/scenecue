package com.scenecue.spatial.core

import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidatePlannerTest {

    private val camera = CameraModel(
        fx = 300f,
        fy = 300f,
        cx = 80f,
        cy = 60f,
        width = 160,
        height = 120
    )

    private fun overShoulderCloud(): ColoredPointCloud {
        val points = mutableListOf<CloudPoint>()
        var x = -2f
        while (x <= 2f + 1e-4f) {
            var y = -1.2f
            while (y <= 1.2f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 6f), 0xFF405060.toInt(), 0.8f, 0L, 0)
                y += 0.08f
            }
            x += 0.08f
        }
        x = -0.7f
        while (x <= 0.15f + 1e-4f) {
            var y = -0.5f
            while (y <= 0.6f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 1.5f), 0xFFB03030.toInt(), 0.95f, 1L, 1)
                y += 0.015f
            }
            x += 0.015f
        }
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
    fun plannerGeneratesNineteenPosesAndFindsUnoccludedFramingCandidate() {
        val cloud = overShoulderCloud()
        val targetWorld = Vec3(0f, 0f, 4f)
        val framing = FramingTarget(
            minHeightRatio = 0.15f,
            maxHeightRatio = 0.55f,
            minHeadroomRatio = 0.02f,
            maxCenterOffset = 0.35f,
            minConservativeVisibility = 0.65f,
            maxTargetUnknownRatio = 0.25f,
            minTargetPixels = 25
        )
        val plan = CameraCandidatePlanner().plan(
            sceneCloud = cloud,
            targetObjectIds = setOf(2),
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing,
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1))
        )
        assertEquals(19, plan.generatedCount)
        assertTrue("Expected at least one accepted candidate", plan.accepted.isNotEmpty())
        assertTrue(plan.rejected.isNotEmpty())

        val current = plan.rejected.firstOrNull { it.label == "current" }
        assertNotNull("Current occluded pose must be evaluated", current)
        assertTrue(current!!.rejectionReasons.any { it == "OCCLUDED_OR_UNKNOWN" })
        assertTrue(current.visibility.conservativeVisibility < 0.2f)

        val best = plan.best
        assertNotNull(best)
        val bestFraming = best!!.framing
        assertNotNull(bestFraming)
        assertTrue(best.visibility.conservativeVisibility >= 0.65f)
        assertTrue(bestFraming!!.heightRatio in 0.15f..0.55f)
        assertTrue(bestFraming.headroomRatio >= 0.02f)
        assertTrue(bestFraming.centerOffset <= 0.35f)
        assertFalse(bestFraming.clipped)

        plan.accepted.forEach { candidate ->
            assertTrue(candidate.accepted)
            assertTrue(candidate.rejectionReasons.isEmpty())
            assertTrue(candidate.visibility.conservativeVisibility >= 0.65f)
            assertTrue(candidate.framing != null)
        }
        // Deduplication keeps distinct camera positions (3D separation includes height).
        for (i in plan.accepted.indices) {
            for (j in i + 1 until plan.accepted.size) {
                val a = plan.accepted[i].pose.translation
                val b = plan.accepted[j].pose.translation
                val dx = a.x - b.x
                val dy = a.y - b.y
                val dz = a.z - b.z
                assertTrue(kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) >= 0.349f)
            }
        }
        assertTrue(plan.message!!.contains("保留"))
    }

    @Test
    fun plannerRejectsAllCandidatesWhenFramingTargetIsImpossible() {
        val plan = CameraCandidatePlanner().plan(
            sceneCloud = overShoulderCloud(),
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = FramingTarget(
                minHeightRatio = 0.90f,
                maxHeightRatio = 1.0f,
                minHeadroomRatio = 0.02f,
                maxCenterOffset = 0.5f,
                minConservativeVisibility = 0.5f,
                maxTargetUnknownRatio = 0.5f,
                minTargetPixels = 25
            ),
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1))
        )
        assertEquals(19, plan.generatedCount)
        assertTrue(plan.accepted.isEmpty())
        assertTrue((plan.rejectionSummary["FRAMING_TOO_SMALL"] ?: 0) > 0)
        assertTrue(plan.message!!.contains("无满足硬约束"))
    }

    @Test
    fun plannerRejectsCandidatesWithTooMuchUnknownTargetArea() {
        val cloud = overShoulderCloud()
        val targetOnlyCloud = ColoredPointCloud(
            points = cloud.points.filter { it.objectId == 2 },
            pointSizeMeters = cloud.pointSizeMeters
        )
        // Scene has no observed scene points: target projection is entirely unknown,
        // so it must not be counted as confirmably visible.
        val sceneWithoutTarget = ColoredPointCloud(
            points = emptyList(),
            pointSizeMeters = cloud.pointSizeMeters
        )
        val visibility = TargetVisibilityEvaluator.evaluate(
            renderer = VirtualViewRenderer(),
            sceneCloud = sceneWithoutTarget,
            targetCloud = targetOnlyCloud,
            targetObjectIds = setOf(2),
            pose = PoseWC.IDENTITY,
            camera = camera
        )
        assertTrue(visibility.unknownPixels > 0)
        assertEquals(0f, visibility.conservativeVisibility, 1e-4f)
        assertTrue(visibility.possibleVisibility > 0.9f)
    }

    @Test
    fun plannerUsesGroundMapForClearancePathAndMovementCost() {
        val freeMap = TraversabilityMapBuilder(
            originX = -2f,
            originZ = -2f,
            floorY = 0f,
            cellSize = 0.25f,
            width = 32,
            height = 32
        ).markAllFree().build()
        val framing = FramingTarget(
            minHeightRatio = 0.15f,
            maxHeightRatio = 0.55f,
            minHeadroomRatio = 0.02f,
            maxCenterOffset = 0.35f,
            minConservativeVisibility = 0.65f,
            maxTargetUnknownRatio = 0.25f,
            minTargetPixels = 25
        )
        val plan = CameraCandidatePlanner().plan(
            sceneCloud = overShoulderCloud(),
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing,
            renderWidth = 160,
            renderHeight = 120,
            groundMap = freeMap,
            clearanceMeters = 0.3f,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1))
        )
        assertTrue(plan.accepted.isNotEmpty())
        val best = plan.best!!
        val path = best.path
        assertNotNull("Accepted candidate must have an A* path when ground map is supplied", path)
        assertTrue(path!!.waypoints.isNotEmpty())
        assertTrue(path.lengthMeters >= 0f)
        assertEquals((path.lengthMeters / 5f).coerceIn(0f, 1f), best.movementCost, 1e-4f)
    }

    @Test
    fun plannerRejectsCandidatesOnUnknownOrOccupiedGround() {
        val mostlyUnknown = TraversabilityMapBuilder(
            originX = -2f,
            originZ = -2f,
            floorY = 0f,
            cellSize = 0.25f,
            width = 32,
            height = 32
        ).markRectFree(-0.5f, -0.5f, 0.5f, 0.5f).build()
        val plan = CameraCandidatePlanner().plan(
            sceneCloud = overShoulderCloud(),
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = FramingTarget(
                minHeightRatio = 0.15f,
                maxHeightRatio = 0.55f,
                minHeadroomRatio = 0.02f,
                maxCenterOffset = 0.35f,
                minConservativeVisibility = 0.65f,
                maxTargetUnknownRatio = 0.25f,
                minTargetPixels = 25
            ),
            renderWidth = 160,
            renderHeight = 120,
            groundMap = mostlyUnknown,
            clearanceMeters = 0.3f,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1))
        )
        assertTrue(plan.accepted.isEmpty())
        val keys = plan.rejectionSummary.keys
        assertTrue(keys.any { it in setOf("UNKNOWN_GROUND", "NO_CLEARANCE", "OUT_OF_MAP", "NOT_REACHABLE") })
        assertTrue(keys.any { it == "OCCLUDED_OR_UNKNOWN" })
    }

    @Test
    fun allowClippingControlsFrameEdgeHardConstraint() {
        // Dense target plane larger than the frame: its silhouette always touches frame edges.
        val points = mutableListOf<CloudPoint>()
        var x = -3f
        while (x <= 3f + 1e-4f) {
            var y = -1f
            while (y <= 1f + 1e-4f) {
                points += CloudPoint(Vec3(x, y, 4f), 0xFF30C060.toInt(), 0.92f, 1L, 2)
                y += 0.05f
            }
            x += 0.05f
        }
        val cloud = ColoredPointCloud(points, pointSizeMeters = 0.05f)
        val framingBase = FramingTarget(
            minHeightRatio = 0.5f,
            maxHeightRatio = 1.0f,
            minHeadroomRatio = 0f,
            maxCenterOffset = 0.6f,
            minConservativeVisibility = 0.2f,
            maxTargetUnknownRatio = 0.8f,
            minTargetPixels = 25,
            allowClipping = false
        )
        val blocked = CameraCandidatePlanner().plan(
            sceneCloud = cloud,
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framingBase,
            renderWidth = 160,
            renderHeight = 120
        )
        val blockedCurrent = blocked.evaluated.first { it.label == "current" }
        assertTrue(blockedCurrent.framing!!.clipped)
        assertTrue(blockedCurrent.rejectionReasons.contains("TARGET_CLIPPED"))

        val allowed = CameraCandidatePlanner().plan(
            sceneCloud = cloud,
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framingBase.copy(allowClipping = true),
            renderWidth = 160,
            renderHeight = 120
        )
        val allowedCurrent = allowed.evaluated.first { it.label == "current" }
        assertTrue(allowedCurrent.framing!!.clipped)
        assertFalse(allowedCurrent.rejectionReasons.contains("TARGET_CLIPPED"))
        assertTrue(allowedCurrent.accepted)
    }

    @Test
    fun plannerRejectsLargeNearForegroundHandUnlessAllowed() {
        val framing = FramingTarget(
            minHeightRatio = 0.15f,
            maxHeightRatio = 0.55f,
            minHeadroomRatio = 0.02f,
            maxCenterOffset = 0.35f,
            minConservativeVisibility = 0.65f,
            maxTargetUnknownRatio = 0.25f,
            minTargetPixels = 25
        )
        // The foreground shoulder (objectId=1) is very close to the lens relative to the target
        // at 4m. With the default policy it must be treated like a hand/near blocker.
        val blocked = CameraCandidatePlanner().plan(
            sceneCloud = overShoulderCloud(),
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing,
            renderWidth = 160,
            renderHeight = 120
        )
        assertTrue((blocked.rejectionSummary["FOREGROUND_OBSTRUCTION"] ?: 0) > 0)
        blocked.accepted.forEach { candidate ->
            assertTrue(candidate.foregroundObstructionRatio <= 0.12f + 1e-4f)
        }
        // When the intent explicitly wants that foreground object (over-shoulder), allow its ID.
        val allowed = CameraCandidatePlanner().plan(
            sceneCloud = overShoulderCloud(),
            targetObjectIds = setOf(2),
            targetWorld = Vec3(0f, 0f, 4f),
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing,
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1))
        )
        assertTrue(allowed.accepted.isNotEmpty())
        assertTrue((allowed.rejectionSummary["FOREGROUND_OBSTRUCTION"] ?: 0) == 0)
    }

    private fun TargetVisibilityEvaluator.evaluate(
        renderer: VirtualViewRenderer,
        sceneCloud: ColoredPointCloud,
        targetCloud: ColoredPointCloud,
        targetObjectIds: Set<Int>,
        pose: PoseWC,
        camera: CameraModel
    ): TargetVisibility {
        val sceneView = renderer.render(sceneCloud, pose, camera, 160, 120)
        val targetView = renderer.render(targetCloud, pose, camera, 160, 120)
        return evaluate(sceneView, targetView, targetObjectIds)
    }
}
