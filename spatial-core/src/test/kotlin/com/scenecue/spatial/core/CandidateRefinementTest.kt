package com.scenecue.spatial.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateRefinementTest {

    private val camera = CameraModel(
        fx = 300f,
        fy = 300f,
        cx = 80f,
        cy = 60f,
        width = 160,
        height = 120
    )
    private val targetWorld = Vec3(0f, 0f, 4f)

    private fun sceneWithShoulder(): ColoredPointCloud {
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

    private fun framing() = FramingTarget(
        minHeightRatio = 0.15f,
        maxHeightRatio = 0.55f,
        minHeadroomRatio = 0.02f,
        maxCenterOffset = 0.35f,
        minConservativeVisibility = 0.65f,
        maxTargetUnknownRatio = 0.25f,
        minTargetPixels = 25
    )

    @Test
    fun deadZoneMemoryIsScopedBySceneVersionAndMergesNearbyFailures() {
        val memory = RejectedRegionMemory()
        memory.record(Vec3(1f, 0f, 2f), listOf("OCCLUDED_OR_UNKNOWN"), sceneVersion = 1L)
        assertTrue(memory.isSuppressed(Vec3(1.1f, 0f, 2f), 0.2f, sceneVersion = 1L))
        assertFalse(memory.isSuppressed(Vec3(1.5f, 0f, 2f), 0.2f, sceneVersion = 1L))
        // Same scene version, nearby failure merges and increments hits.
        memory.record(Vec3(1.05f, 0f, 2f), listOf("OCCLUDED_OR_UNKNOWN"), sceneVersion = 1L)
        assertEquals(1, memory.snapshot().size)
        assertEquals(2, memory.snapshot().single().hits)
        // A new scene version clears stale dead zones.
        assertFalse(memory.isSuppressed(Vec3(1f, 0f, 2f), 0.2f, sceneVersion = 2L))
        assertTrue(memory.snapshot().isEmpty())
    }

    @Test
    fun searchKeepsBestOrRollsBackAndRecordsFailedRegions() {
        val search = CameraCandidateSearch()
        val result = search.search(
            sceneCloud = sceneWithShoulder(),
            targetObjectIds = setOf(2),
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing(),
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1)),
            config = RefinementConfig(
                maxRounds = 2,
                lateralStepMeters = 0.20f,
                depthStepMeters = 0.20f,
                heightStepMeters = 0.12f,
                minScoreGain = 0.02f,
                sceneVersion = 10L
            )
        )
        val initialBest = result.initialPlan.best
        assertNotNull(initialBest)
        assertNotNull(result.finalBest)
        assertTrue(result.finalBest!!.accepted)
        assertTrue(result.finalBest!!.rejectionReasons.isEmpty())
        assertTrue(result.finalBest!!.score >= initialBest!!.score - 1e-5f)
        assertTrue(result.rounds.isNotEmpty())
        assertTrue(result.rounds.size <= 2)
        if (result.finalBest!!.id != initialBest.id) {
            assertTrue(result.rounds.any { !it.rolledBack && it.promotedCandidateId == result.finalBest!!.id })
            assertTrue(result.finalBest!!.id.startsWith("refine-"))
        } else {
            assertTrue(result.rounds.any { it.rolledBack })
        }
        // Every recorded dead zone belongs to a rejected position, never the final accepted pose.
        result.rejectedRegions.forEach { region ->
            assertTrue(region.reason.isNotBlank())
            assertTrue(region.hits >= 1)
        }
        assertTrue(result.message.contains("细化后"))
    }

    @Test
    fun secondRoundSkipsAlreadyVisitedOrDeadZonePositions() {
        val search = CameraCandidateSearch()
        val result = search.search(
            sceneCloud = sceneWithShoulder(),
            targetObjectIds = setOf(2),
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing(),
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1)),
            config = RefinementConfig(
                maxRounds = 2,
                lateralStepMeters = 0.20f,
                depthStepMeters = 0.20f,
                heightStepMeters = 0.12f,
                minScoreGain = 0.50f,
                enableHighExplore = false,
                sceneVersion = 11L
            )
        )
        assertEquals(2, result.rounds.size)
        // minScoreGain=0.50 forces rollback; the second round should not retest the same spots.
        assertTrue(result.rounds.all { it.rolledBack })
        assertTrue(result.rounds[1].tested == 0)
        assertTrue(result.rounds[1].skippedVisited + result.rounds[1].skippedDeadZone > 0)
    }

    @Test
    fun highExploreRelocationTestsFartherRingAfterRollback() {
        val search = CameraCandidateSearch()
        val result = search.search(
            sceneCloud = sceneWithShoulder(),
            targetObjectIds = setOf(2),
            targetWorld = targetWorld,
            currentPose = PoseWC.IDENTITY,
            sourceCamera = camera,
            framing = framing(),
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(allowedObjectIds = setOf(1)),
            config = RefinementConfig(
                maxRounds = 2,
                lateralStepMeters = 0.20f,
                depthStepMeters = 0.20f,
                heightStepMeters = 0.12f,
                minScoreGain = 0.50f,
                enableHighExplore = true,
                highExploreMultiplier = 1.6f,
                sceneVersion = 12L
            )
        )
        assertEquals(2, result.rounds.size)
        assertTrue(result.rounds.all { it.rolledBack })
        assertTrue("Expected farther-ring candidates in round 2", result.rounds[1].tested > 0)
        assertTrue(result.rounds[1].tested + result.rounds[1].skippedVisited > 0)
        assertTrue(result.finalBest != null)
        assertEquals(result.initialPlan.best?.id, result.finalBest?.id)
    }
}
