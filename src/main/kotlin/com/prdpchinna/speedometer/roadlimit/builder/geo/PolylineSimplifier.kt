package com.prdpchinna.speedometer.roadlimit.builder.geo

import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import kotlin.math.sqrt

/**
 * Metric Douglas-Peucker polyline simplifier (default 4.0 m tolerance) that strictly preserves
 * every pinned vertex (`isPinned == true`, covering way endpoints, shared OSM junctions, and tile
 * seam clip vertices).
 *
 * By partitioning the polyline into spans between consecutive pinned vertices and running
 * Douglas-Peucker independently on each span, connected roads are guaranteed to retain identical
 * quantized junction coordinates with zero simplification drift.
 */
object PolylineSimplifier {

    const val DEFAULT_TOLERANCE_METERS: Double = 4.0

    fun simplifyAndQuantize(
        vertices: List<LocalVertex>,
        tileMeters: Double,
        toleranceMeters: Double = DEFAULT_TOLERANCE_METERS
    ): List<QuantizedPoint> {
        if (vertices.size < 2) return emptyList()
        val simplified = simplifyPreservingPins(vertices, tileMeters, toleranceMeters)
        val quantized = ArrayList<QuantizedPoint>(simplified.size)
        for (v in simplified) {
            val qp = QuantizedPoint(TileMath.quantize(v.u), TileMath.quantize(v.v))
            if (quantized.isEmpty() || quantized.last() != qp) {
                quantized += qp
            }
        }
        return if (quantized.size >= 2) quantized else emptyList()
    }

    internal fun simplifyPreservingPins(
        vertices: List<LocalVertex>,
        tileMeters: Double,
        toleranceMeters: Double = DEFAULT_TOLERANCE_METERS
    ): List<LocalVertex> {
        if (vertices.size <= 2) return vertices
        val tolTileUnits = (toleranceMeters / tileMeters.coerceAtLeast(1.0)).coerceAtLeast(0.0)
        val tolSq = tolTileUnits * tolTileUnits

        val keep = BooleanArray(vertices.size)
        keep[0] = true
        keep[vertices.lastIndex] = true

        // Collect all pinned indices (always includes 0 and lastIndex)
        val pins = ArrayList<Int>()
        for (i in vertices.indices) {
            if (i == 0 || i == vertices.lastIndex || vertices[i].isPinned) {
                keep[i] = true
                pins += i
            }
        }

        // Iterative Douglas-Peucker per pinned span to avoid deep recursion on long ways
        val stack = IntArray(vertices.size * 2)
        for (p in 0 until pins.size - 1) {
            val spanStart = pins[p]
            val spanEnd = pins[p + 1]
            if (spanEnd - spanStart <= 1) continue

            var sp = 0
            stack[sp++] = spanStart
            stack[sp++] = spanEnd

            while (sp > 0) {
                val end = stack[--sp]
                val start = stack[--sp]
                if (end - start <= 1) continue

                val a = vertices[start]
                val b = vertices[end]
                var maxDistSq = -1.0
                var maxIdx = -1

                for (i in start + 1 until end) {
                    val dSq = perpendicularDistanceSq(vertices[i], a, b)
                    if (dSq > maxDistSq) {
                        maxDistSq = dSq
                        maxIdx = i
                    }
                }

                if (maxIdx != -1 && maxDistSq > tolSq) {
                    keep[maxIdx] = true
                    if (maxIdx - start > 1) {
                        stack[sp++] = start
                        stack[sp++] = maxIdx
                    }
                    if (end - maxIdx > 1) {
                        stack[sp++] = maxIdx
                        stack[sp++] = end
                    }
                }
            }
        }

        val out = ArrayList<LocalVertex>(vertices.size)
        for (i in vertices.indices) {
            if (keep[i]) out += vertices[i]
        }
        return out
    }

    internal fun perpendicularDistanceMeters(
        p: LocalVertex,
        a: LocalVertex,
        b: LocalVertex,
        tileMeters: Double
    ): Double = sqrt(perpendicularDistanceSq(p, a, b)) * tileMeters

    private fun perpendicularDistanceSq(p: LocalVertex, a: LocalVertex, b: LocalVertex): Double {
        val dx = b.u - a.u
        val dy = b.v - a.v
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-24) {
            val ex = p.u - a.u
            val ey = p.v - a.v
            return ex * ex + ey * ey
        }
        val t = (((p.u - a.u) * dx + (p.v - a.v) * dy) / lenSq).coerceIn(0.0, 1.0)
        val projU = a.u + t * dx
        val projV = a.v + t * dy
        val ex = p.u - projU
        val ey = p.v - projV
        return ex * ex + ey * ey
    }
}
