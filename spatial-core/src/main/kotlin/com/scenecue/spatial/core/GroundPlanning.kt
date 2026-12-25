package com.scenecue.spatial.core

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

enum class GroundCell(val code: Byte) {
    UNKNOWN(0),
    FREE(1),
    OCCUPIED(2)
}

enum class ClearanceState {
    FREE,
    UNKNOWN,
    OCCUPIED,
    OUT_OF_BOUNDS
}

/**
 * Immutable 2D ground traversability map. UNKNOWN and OCCUPIED are both non-traversable;
 * only FREE cells can be used for standing or walking.
 */
class TraversabilityMap(
    val originX: Float,
    val originZ: Float,
    val floorY: Float,
    val cellSize: Float,
    val width: Int,
    val height: Int,
    states: ByteArray
) {
    private val stateData: ByteArray = states.copyOf()

    init {
        require(width > 0 && height > 0) { "invalid map size" }
        require(cellSize > 0f) { "cellSize must be positive" }
        require(stateData.size >= width * height) { "states buffer too small" }
    }

    fun stateAt(ix: Int, iy: Int): GroundCell {
        if (ix !in 0 until width || iy !in 0 until height) return GroundCell.UNKNOWN
        return when (stateData[iy * width + ix].toInt()) {
            1 -> GroundCell.FREE
            2 -> GroundCell.OCCUPIED
            else -> GroundCell.UNKNOWN
        }
    }

    fun worldToCell(x: Float, z: Float): Pair<Int, Int>? {
        val ix = floor((x - originX) / cellSize).toInt()
        val iy = floor((z - originZ) / cellSize).toInt()
        if (ix !in 0 until width || iy !in 0 until height) return null
        return ix to iy
    }

    fun cellCenterX(ix: Int): Float = originX + (ix + 0.5f) * cellSize
    fun cellCenterZ(iy: Int): Float = originZ + (iy + 0.5f) * cellSize

    fun clearanceState(x: Float, z: Float, radiusMeters: Float): ClearanceState {
        val radius = radiusMeters.coerceAtLeast(0f)
        val minX = originX
        val maxX = originX + width * cellSize
        val minZ = originZ
        val maxZ = originZ + height * cellSize
        if (x < minX || x > maxX || z < minZ || z > maxZ) return ClearanceState.OUT_OF_BOUNDS
        if (x - radius < minX || x + radius > maxX || z - radius < minZ || z + radius > maxZ) {
            return ClearanceState.OUT_OF_BOUNDS
        }
        var sawUnknown = false
        val ixStart = floor((x - radius - originX) / cellSize).toInt().coerceAtLeast(0)
        val ixEnd = floor((x + radius - originX) / cellSize).toInt().coerceAtMost(width - 1)
        val iyStart = floor((z - radius - originZ) / cellSize).toInt().coerceAtLeast(0)
        val iyEnd = floor((z + radius - originZ) / cellSize).toInt().coerceAtMost(height - 1)
        for (iy in iyStart..iyEnd) {
            val cz = cellCenterZ(iy)
            for (ix in ixStart..ixEnd) {
                val cx = cellCenterX(ix)
                val nearestX = x.coerceIn(cx - cellSize * 0.5f, cx + cellSize * 0.5f)
                val nearestZ = z.coerceIn(cz - cellSize * 0.5f, cz + cellSize * 0.5f)
                val dx = x - nearestX
                val dz = z - nearestZ
                if (dx * dx + dz * dz > radius * radius) continue
                when (stateAt(ix, iy)) {
                    GroundCell.OCCUPIED -> return ClearanceState.OCCUPIED
                    GroundCell.UNKNOWN -> sawUnknown = true
                    GroundCell.FREE -> Unit
                }
            }
        }
        return if (sawUnknown) ClearanceState.UNKNOWN else ClearanceState.FREE
    }
}

class TraversabilityMapBuilder(
    private val originX: Float,
    private val originZ: Float,
    private val floorY: Float = 0f,
    private val cellSize: Float = 0.25f,
    private val width: Int,
    private val height: Int
) {
    private val states = ByteArray(width * height) { GroundCell.UNKNOWN.code }

    fun markAllFree(): TraversabilityMapBuilder {
        states.fill(GroundCell.FREE.code)
        return this
    }

    fun markAllOccupied(): TraversabilityMapBuilder {
        states.fill(GroundCell.OCCUPIED.code)
        return this
    }

    fun markRectFree(xMin: Float, zMin: Float, xMax: Float, zMax: Float): TraversabilityMapBuilder =
        markRect(xMin, zMin, xMax, zMax, GroundCell.FREE)

    fun markRectOccupied(xMin: Float, zMin: Float, xMax: Float, zMax: Float): TraversabilityMapBuilder =
        markRect(xMin, zMin, xMax, zMax, GroundCell.OCCUPIED)

    fun markRectUnknown(xMin: Float, zMin: Float, xMax: Float, zMax: Float): TraversabilityMapBuilder =
        markRect(xMin, zMin, xMax, zMax, GroundCell.UNKNOWN)

    private fun markRect(
        xMin: Float,
        zMin: Float,
        xMax: Float,
        zMax: Float,
        state: GroundCell
    ): TraversabilityMapBuilder {
        val ixStart = floor((xMin - originX) / cellSize).toInt().coerceIn(0, width - 1)
        val ixEnd = floor((xMax - originX) / cellSize).toInt().coerceIn(0, width - 1)
        val iyStart = floor((zMin - originZ) / cellSize).toInt().coerceIn(0, height - 1)
        val iyEnd = floor((zMax - originZ) / cellSize).toInt().coerceIn(0, height - 1)
        for (iy in iyStart..iyEnd) {
            for (ix in ixStart..ixEnd) {
                states[iy * width + ix] = state.code
            }
        }
        return this
    }

    fun build(): TraversabilityMap = TraversabilityMap(
        originX = originX,
        originZ = originZ,
        floorY = floorY,
        cellSize = cellSize,
        width = width,
        height = height,
        states = states
    )
}

data class PathPlan(
    val waypoints: List<Vec3>,
    val lengthMeters: Float,
    val expandedNodes: Int,
    val pathCellCount: Int
)

object PathPlanner {

    fun findPath(
        map: TraversabilityMap,
        startX: Float,
        startZ: Float,
        goalX: Float,
        goalZ: Float,
        clearanceMeters: Float = 0.30f
    ): PathPlan? {
        val start = map.worldToCell(startX, startZ) ?: return null
        val goal = map.worldToCell(goalX, goalZ) ?: return null
        val passable = BooleanArray(map.width * map.height)
        for (iy in 0 until map.height) {
            for (ix in 0 until map.width) {
                passable[iy * map.width + ix] =
                    map.clearanceState(map.cellCenterX(ix), map.cellCenterZ(iy), clearanceMeters) ==
                        ClearanceState.FREE
            }
        }
        val startIndex = start.second * map.width + start.first
        val goalIndex = goal.second * map.width + goal.first
        if (!passable[startIndex] || !passable[goalIndex]) return null

        val total = map.width * map.height
        val gScore = FloatArray(total) { Float.POSITIVE_INFINITY }
        val cameFrom = IntArray(total) { -1 }
        val closed = BooleanArray(total)
        val startXCell = start.first
        val startYCell = start.second
        val goalXCell = goal.first
        val goalYCell = goal.second
        val open = PriorityQueue<Node>(compareBy<Node> { it.f }.thenBy { it.h })
        gScore[startIndex] = 0f
        val startH = heuristic(startXCell, startYCell, goalXCell, goalYCell)
        open.add(Node(startIndex, start.first, start.second, 0f, startH))
        var expanded = 0

        while (open.isNotEmpty()) {
            val current = open.poll()
            if (closed[current.index]) continue
            closed[current.index] = true
            expanded++
            if (current.index == goalIndex) {
                val rawPath = reconstruct(cameFrom, startIndex, goalIndex)
                val simplified = simplifyPath(rawPath, map, passable)
                val waypoints = simplified.map { index ->
                    val ix = index % map.width
                    val iy = index / map.width
                    Vec3(map.cellCenterX(ix), map.floorY, map.cellCenterZ(iy))
                }
                return PathPlan(
                    waypoints = waypoints,
                    lengthMeters = gScore[goalIndex] * map.cellSize,
                    expandedNodes = expanded,
                    pathCellCount = rawPath.size
                )
            }
            for (dir in DIRECTIONS) {
                val nx = current.ix + dir.dx
                val ny = current.iy + dir.dy
                if (nx !in 0 until map.width || ny !in 0 until map.height) continue
                val nIndex = ny * map.width + nx
                if (closed[nIndex] || !passable[nIndex]) continue
                if (dir.diagonal) {
                    // No corner cutting: both orthogonal neighbors must be passable.
                    val sideA = current.iy * map.width + nx
                    val sideB = ny * map.width + current.ix
                    if (!passable[sideA] || !passable[sideB]) continue
                }
                val tentative = gScore[current.index] + dir.cost
                if (tentative < gScore[nIndex]) {
                    gScore[nIndex] = tentative
                    cameFrom[nIndex] = current.index
                    val h = heuristic(nx, ny, goalXCell, goalYCell)
                    open.add(Node(nIndex, nx, ny, tentative, h))
                }
            }
        }
        return null
    }

    private fun heuristic(x: Int, y: Int, goalX: Int, goalY: Int): Float {
        val dx = abs(x - goalX).toFloat()
        val dy = abs(y - goalY).toFloat()
        return max(dx, dy) + (SQRT2 - 1f) * minOf(dx, dy)
    }

    private fun reconstruct(cameFrom: IntArray, start: Int, goal: Int): List<Int> {
        val reversed = mutableListOf<Int>()
        var current = goal
        var guard = 0
        while (current != -1 && guard < cameFrom.size + 1) {
            reversed += current
            if (current == start) break
            current = cameFrom[current]
            guard++
        }
        if (reversed.lastOrNull() != start) return emptyList()
        return reversed.reversed()
    }

    private fun simplifyPath(
        path: List<Int>,
        map: TraversabilityMap,
        passable: BooleanArray
    ): List<Int> {
        if (path.size <= 2) return path
        val result = mutableListOf<Int>()
        var anchor = 0
        result += path[0]
        while (anchor < path.lastIndex) {
            var next = anchor + 1
            for (candidate in path.lastIndex downTo anchor + 1) {
                if (lineOfSight(path[anchor], path[candidate], map, passable)) {
                    next = candidate
                    break
                }
            }
            result += path[next]
            anchor = next
        }
        return result
    }

    private fun lineOfSight(
        from: Int,
        to: Int,
        map: TraversabilityMap,
        passable: BooleanArray
    ): Boolean {
        val x0 = (from % map.width).toFloat()
        val y0 = (from / map.width).toFloat()
        val x1 = (to % map.width).toFloat()
        val y1 = (to / map.width).toFloat()
        val dx = x1 - x0
        val dy = y1 - y0
        val distance = sqrt(dx * dx + dy * dy)
        val steps = max(1, (distance / 0.25f).toInt())
        for (i in 1..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = (x0 + dx * t).toInt().coerceIn(0, map.width - 1)
            val y = (y0 + dy * t).toInt().coerceIn(0, map.height - 1)
            if (!passable[y * map.width + x]) return false
        }
        return true
    }

    private data class Node(
        val index: Int,
        val ix: Int,
        val iy: Int,
        val g: Float,
        val h: Float
    ) {
        val f: Float get() = g + h
    }

    private data class Direction(val dx: Int, val dy: Int, val cost: Float) {
        val diagonal: Boolean get() = dx != 0 && dy != 0
    }

    private const val SQRT2 = 1.4142135f

    private val DIRECTIONS = listOf(
        Direction(1, 0, 1f),
        Direction(-1, 0, 1f),
        Direction(0, 1, 1f),
        Direction(0, -1, 1f),
        Direction(1, 1, SQRT2),
        Direction(1, -1, SQRT2),
        Direction(-1, 1, SQRT2),
        Direction(-1, -1, SQRT2)
    )
}
