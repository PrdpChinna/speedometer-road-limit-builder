package com.prdpchinna.speedometer.roadlimit.builder.geo

import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Builds the `8 × 8` internal spatial micro-grid index for a `SLIM v1` tile.
 *
 * - Cell `(col, row)` maps to index `row * 8 + col` (`0..63`).
 * - Perimeter cells (`col == 0`, `col == 7`, `row == 0`, `row == 7`) extend outward to cover the
 *   100 m seam overlap beyond `[0, 32768]`.
 * - Every polyline edge `(p[i], p[i+1])` is tested against intersected cells via exact
 *   segment-vs-AABB clipping so long straight highway edges spanning intermediate cells without
 *   vertices inside them are always indexed in those cells.
 */
object MicroGridIndexer {

    const val GRID_SIZE: Int = SlimTile.DEFAULT_GRID_SIZE
    private val CELL_QUANT_SPAN: Double = TileMath.QUANT_SCALE.toDouble() / GRID_SIZE.toDouble() // 4096.0

    fun buildIndex(roads: List<SlimRoadRecord>): List<IntArray> {
        val cellBuckets = Array(GRID_SIZE * GRID_SIZE) { ArrayList<Int>() }
        // Track last added roadIdx per cell so each road appears at most once (and sorted!) per cell
        val lastRoadInCell = IntArray(GRID_SIZE * GRID_SIZE) { -1 }

        for (roadIdx in roads.indices) {
            val pts = roads[roadIdx].points
            for (i in 0 until pts.size - 1) {
                val p0 = pts[i]
                val p1 = pts[i + 1]
                val gx0 = p0.qx / CELL_QUANT_SPAN
                val gy0 = p0.qy / CELL_QUANT_SPAN
                val gx1 = p1.qx / CELL_QUANT_SPAN
                val gy1 = p1.qy / CELL_QUANT_SPAN

                val minCol = cellCoord(min(gx0, gx1))
                val maxCol = cellCoord(max(gx0, gx1))
                val minRow = cellCoord(min(gy0, gy1))
                val maxRow = cellCoord(max(gy0, gy1))

                if (minCol == maxCol || minRow == maxRow) {
                    for (r in minRow..maxRow) {
                        for (c in minCol..maxCol) {
                            addRoad(cellBuckets, lastRoadInCell, r * GRID_SIZE + c, roadIdx)
                        }
                    }
                } else {
                    for (r in minRow..maxRow) {
                        val yMin = if (r == 0) Double.NEGATIVE_INFINITY else r.toDouble()
                        val yMax = if (r == GRID_SIZE - 1) Double.POSITIVE_INFINITY else (r + 1).toDouble()
                        for (c in minCol..maxCol) {
                            val cellId = r * GRID_SIZE + c
                            if (lastRoadInCell[cellId] == roadIdx) continue
                            val xMin = if (c == 0) Double.NEGATIVE_INFINITY else c.toDouble()
                            val xMax = if (c == GRID_SIZE - 1) Double.POSITIVE_INFINITY else (c + 1).toDouble()
                            if (PolylineClipper.clipSegmentLiangBarsky(gx0, gy0, gx1, gy1, xMin, xMax, yMin, yMax) != null) {
                                addRoad(cellBuckets, lastRoadInCell, cellId, roadIdx)
                            }
                        }
                    }
                }
            }
        }

        return cellBuckets.map { list ->
            val arr = IntArray(list.size)
            for (i in list.indices) arr[i] = list[i]
            arr
        }
    }

    fun cellIndexForQuantized(qx: Int, qy: Int): Int {
        val col = cellCoord(qx / CELL_QUANT_SPAN)
        val row = cellCoord(qy / CELL_QUANT_SPAN)
        return row * GRID_SIZE + col
    }

    private fun cellCoord(g: Double): Int = floor(g).toInt().coerceIn(0, GRID_SIZE - 1)

    private fun addRoad(
        buckets: Array<ArrayList<Int>>,
        lastRoad: IntArray,
        cellId: Int,
        roadIdx: Int
    ) {
        if (lastRoad[cellId] != roadIdx) {
            lastRoad[cellId] = roadIdx
            buckets[cellId].add(roadIdx)
        }
    }
}
