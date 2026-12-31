package com.prdpchinna.speedometer.roadlimit.builder.geo

data class LocalVertex(
    val u: Double,
    val v: Double,
    val isPinned: Boolean
)

/**
 * Axis-aligned Liang-Barsky polyline clipper producing zero or more contiguous clipped
 * sub-polylines inside a tile's expanded `[-margin, 1 + margin]` seam box.
 *
 * - Interior OSM junction flags (`isJunction[i]`) are preserved intact.
 * - Boundary entry/exit vertices created by clipping are marked `isPinned = true` so downstream
 *   simplification never pulls clipped ends off the seam boundary.
 * - A curved way that exits and later re-enters the same tile yields separate sub-polylines so
 *   no synthetic straight chord is ever drawn across the exterior.
 */
object PolylineClipper {

    private const val EPS = 1e-12

    fun clipToExpandedTile(
        worldX: DoubleArray,
        worldY: DoubleArray,
        isJunction: BooleanArray,
        tileX: Int,
        tileY: Int,
        margin: Double
    ): List<List<LocalVertex>> {
        if (worldX.size < 2) return emptyList()

        val minB = -margin
        val maxB = 1.0 + margin
        val result = ArrayList<List<LocalVertex>>(2)
        var current = ArrayList<LocalVertex>()

        fun flushCurrent() {
            if (current.size >= 2) {
                // Always pin endpoints of each clipped sub-polyline
                current[0] = current[0].copy(isPinned = true)
                val lastIdx = current.lastIndex
                current[lastIdx] = current[lastIdx].copy(isPinned = true)
                result += current
            }
            current = ArrayList()
        }

        fun appendVertex(u: Double, v: Double, pinned: Boolean) {
            if (current.isNotEmpty()) {
                val prev = current.last()
                if (kotlin.math.abs(prev.u - u) <= EPS && kotlin.math.abs(prev.v - v) <= EPS) {
                    if (pinned && !prev.isPinned) {
                        current[current.lastIndex] = prev.copy(isPinned = true)
                    }
                    return
                }
            }
            current += LocalVertex(u, v, pinned)
        }

        for (i in 0 until worldX.size - 1) {
            val u0 = worldX[i] - tileX
            val v0 = worldY[i] - tileY
            val u1 = worldX[i + 1] - tileX
            val v1 = worldY[i + 1] - tileY

            val clipped = clipSegmentLiangBarsky(u0, v0, u1, v1, minB, maxB, minB, maxB)
            if (clipped == null) {
                flushCurrent()
                continue
            }

            val t0 = clipped.t0
            val t1 = clipped.t1
            val enteredBoundary = t0 > EPS
            val exitedBoundary = t1 < 1.0 - EPS

            if (enteredBoundary && current.isNotEmpty()) {
                flushCurrent()
            }

            val su = u0 + t0 * (u1 - u0)
            val sv = v0 + t0 * (v1 - v0)
            val startPinned = enteredBoundary || isJunction[i]
            appendVertex(su, sv, startPinned)

            val eu = u0 + t1 * (u1 - u0)
            val ev = v0 + t1 * (v1 - v0)
            val endPinned = exitedBoundary || isJunction[i + 1]
            appendVertex(eu, ev, endPinned)

            if (exitedBoundary) {
                flushCurrent()
            }
        }

        flushCurrent()
        return result
    }

    internal data class ClipInterval(val t0: Double, val t1: Double)

    internal fun clipSegmentLiangBarsky(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double
    ): ClipInterval? {
        val dx = x1 - x0
        val dy = y1 - y0
        var t0 = 0.0
        var t1 = 1.0

        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(x0 - minX, maxX - x0, y0 - minY, maxY - y0)

        for (edge in 0 until 4) {
            val pe = p[edge]
            val qe = q[edge]
            if (pe == 0.0) {
                if (qe < 0.0) return null
            } else {
                val r = qe / pe
                if (pe < 0.0) {
                    if (r > t1) return null
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return null
                    if (r < t1) t1 = r
                }
            }
        }
        return if (t0 <= t1) ClipInterval(t0, t1) else null
    }
}
