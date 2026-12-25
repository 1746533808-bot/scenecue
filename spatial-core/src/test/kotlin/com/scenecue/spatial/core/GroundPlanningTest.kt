package com.scenecue.spatial.core

import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroundPlanningTest {

    private fun builder(
        width: Int = 12,
        height: Int = 12,
        cellSize: Float = 0.5f
    ) = TraversabilityMapBuilder(
        originX = 0f,
        originZ = 0f,
        floorY = 0f,
        cellSize = cellSize,
        width = width,
        height = height
    )

    @Test
    fun clearanceDistinguishesFreeOccupiedUnknownAndBounds() {
        val map = builder()
            .markAllFree()
            .markRectOccupied(2.5f, 2.5f, 3.0f, 3.0f)
            .markRectUnknown(0.5f, 5.5f, 1.0f, 6.0f)
            .build()
        // Map bounds: x,z in [0, 6].
        assertEquals(ClearanceState.OCCUPIED, map.clearanceState(2.75f, 2.75f, 0.2f))
        assertEquals(ClearanceState.FREE, map.clearanceState(1.25f, 1.25f, 0.2f))
        assertEquals(ClearanceState.UNKNOWN, map.clearanceState(0.75f, 5.75f, 0.1f))
        assertEquals(ClearanceState.OUT_OF_BOUNDS, map.clearanceState(-0.1f, 1f, 0.2f))
        assertEquals(ClearanceState.OUT_OF_BOUNDS, map.clearanceState(5.95f, 1f, 0.2f))
    }

    @Test
    fun aStarFindsNearStraightPathOnOpenMap() {
        val map = builder().markAllFree().build()
        val startX = 0.75f
        val startZ = 0.75f
        val goalX = 5.25f
        val goalZ = 2.75f
        val path = PathPlanner.findPath(map, startX, startZ, goalX, goalZ, clearanceMeters = 0.2f)
        assertNotNull(path)
        val direct = hypot(goalX - startX, goalZ - startZ)
        assertTrue(path!!.lengthMeters >= direct - 0.01f)
        assertTrue(path.lengthMeters <= direct + 0.8f)
        assertEquals(startX, path.waypoints.first().x, 1e-4f)
        assertEquals(startZ, path.waypoints.first().z, 1e-4f)
        assertEquals(goalX, path.waypoints.last().x, 1e-4f)
        assertEquals(goalZ, path.waypoints.last().z, 1e-4f)
    }

    @Test
    fun aStarDetoursAroundOccupiedWallThroughGap() {
        val map = builder(width = 16, height = 12)
            .markAllFree()
            // Vertical wall at column ix=7 (x 3.5..4.0), leaving a gap at high z (z >= 4.5).
            .markRectOccupied(3.5f, 0f, 4.0f, 4.5f)
            .build()
        val startX = 0.75f
        val startZ = 2.75f
        val goalX = 7.25f
        val goalZ = 2.75f
        val direct = hypot(goalX - startX, goalZ - startZ)
        val path = PathPlanner.findPath(map, startX, startZ, goalX, goalZ, clearanceMeters = 0.2f)
        assertNotNull(path)
        assertTrue("Expected detour longer than direct path", path!!.lengthMeters > direct + 1.0f)
        assertTrue(path.waypoints.size > 2)
        // All simplified waypoints must be on FREE cells.
        for (waypoint in path.waypoints) {
            val cell = map.worldToCell(waypoint.x, waypoint.z)
            assertNotNull(cell)
            assertEquals(GroundCell.FREE, map.stateAt(cell!!.first, cell.second))
            // No waypoint may sit inside occupied wall strip.
            assertTrue(!(waypoint.x in 3.5f..4.0f && waypoint.z < 4.5f))
        }
    }

    @Test
    fun aStarReturnsNullWhenUnknownBarrierBlocksGoal() {
        val map = builder(width = 12, height = 12)
            .markAllFree()
            .markRectUnknown(3.5f, 0f, 4.0f, 6.0f)
            .build()
        val path = PathPlanner.findPath(
            map = map,
            startX = 0.75f,
            startZ = 2.75f,
            goalX = 5.25f,
            goalZ = 2.75f,
            clearanceMeters = 0.2f
        )
        assertNull(path)
    }

    @Test
    fun aStarReturnsNullWhenStartOrGoalIsBlocked() {
        val map = builder()
            .markAllFree()
            .markRectOccupied(0.5f, 0.5f, 1.0f, 1.0f)
            .build()
        assertNull(
            PathPlanner.findPath(map, 0.75f, 0.75f, 5.25f, 2.75f, clearanceMeters = 0.2f)
        )
    }
}
