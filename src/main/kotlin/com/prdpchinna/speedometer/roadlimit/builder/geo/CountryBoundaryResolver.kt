package com.prdpchinna.speedometer.roadlimit.builder.geo

import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.JsonCodec
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Resolves the owning ISO 3166-1 alpha-2 country code for a WGS-84 coordinate on cross-country
 * border tiles.
 */
fun interface CountryBoundaryResolver {
    /** Returns uppercase ISO 3166-1 alpha-2 country code owning `(lat, lon)`, or `null` if unresolved. */
    fun resolveCountryCode(lat: Double, lon: Double): String?
}

data class BoundarySplitSegment(
    val countryCode: String?,
    val points: List<QuantizedPoint>
)

/**
 * Lightweight zero-dependency polygon country resolver supporting GeoJSON `FeatureCollection`
 * (`Polygon` and `MultiPolygon` geometries with outer rings + optional holes).
 */
class PolygonCountryBoundaryResolver(
    polygons: List<CountryPolygon>
) : CountryBoundaryResolver {

    data class LinearRing(
        val lons: DoubleArray,
        val lats: DoubleArray,
        val minLon: Double,
        val maxLon: Double,
        val minLat: Double,
        val maxLat: Double
    ) {
        fun containsPoint(lat: Double, lon: Double): Boolean {
            if (lon < minLon || lon > maxLon || lat < minLat || lat > maxLat) return false
            var inside = false
            val n = lons.size
            var j = n - 1
            for (i in 0 until n) {
                val yi = lats[i]
                val yj = lats[j]
                val xi = lons[i]
                val xj = lons[j]
                val intersects = ((yi > lat) != (yj > lat)) &&
                    (lon < (xj - xi) * (lat - yi) / (yj - yi) + xi)
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }

        /**
         * Collects parametric intersection points `t in (0, 1)` where segment
         * `(lonA, latA) -> (lonB, latB)` crosses any edge of this polygon ring.
         */
        internal fun collectSegmentCrossingParameters(
            lonA: Double,
            latA: Double,
            lonB: Double,
            latB: Double,
            out: MutableList<Double>
        ) {
            val segMinLon = min(lonA, lonB)
            val segMaxLon = max(lonA, lonB)
            val segMinLat = min(latA, latB)
            val segMaxLat = max(latA, latB)
            if (segMaxLon < minLon || segMinLon > maxLon || segMaxLat < minLat || segMinLat > maxLat) {
                return
            }
            val rx = lonB - lonA
            val ry = latB - latA
            val n = lons.size
            var j = n - 1
            for (i in 0 until n) {
                val px = lons[j]
                val py = lats[j]
                val sx = lons[i] - px
                val sy = lats[i] - py
                val denom = rx * sy - ry * sx
                if (abs(denom) > 1e-12) {
                    val qpx = px - lonA
                    val qpy = py - latA
                    val t = (qpx * sy - qpy * sx) / denom
                    val u = (qpx * ry - qpy * rx) / denom
                    if (t > 1e-9 && t < 1.0 - 1e-9 && u >= -1e-9 && u <= 1.0 + 1e-9) {
                        out += t
                    }
                }
                j = i
            }
        }

        companion object {
            fun fromLonLatPairs(coords: List<Pair<Double, Double>>): LinearRing {
                require(coords.size >= 3) { "Polygon ring requires at least 3 vertices" }
                val lons = DoubleArray(coords.size)
                val lats = DoubleArray(coords.size)
                var minLon = Double.POSITIVE_INFINITY
                var maxLon = Double.NEGATIVE_INFINITY
                var minLat = Double.POSITIVE_INFINITY
                var maxLat = Double.NEGATIVE_INFINITY
                for (i in coords.indices) {
                    val (lon, lat) = coords[i]
                    lons[i] = lon
                    lats[i] = lat
                    minLon = min(minLon, lon)
                    maxLon = max(maxLon, lon)
                    minLat = min(minLat, lat)
                    maxLat = max(maxLat, lat)
                }
                return LinearRing(lons, lats, minLon, maxLon, minLat, maxLat)
            }
        }
    }

    data class CountryPolygon(
        val countryCode: String,
        val outer: LinearRing,
        val holes: List<LinearRing> = emptyList()
    ) {
        val normalizedCountryCode: String = countryCode.trim().uppercase(Locale.ROOT)

        fun contains(lat: Double, lon: Double): Boolean {
            if (!outer.containsPoint(lat, lon)) return false
            for (hole in holes) {
                if (hole.containsPoint(lat, lon)) return false
            }
            return true
        }
    }

    private val entries: List<CountryPolygon> = polygons.toList()

    override fun resolveCountryCode(lat: Double, lon: Double): String? {
        var matched: String? = null
        for (poly in entries) {
            if (poly.contains(lat, lon)) {
                val cc = poly.normalizedCountryCode
                if (matched == null) {
                    matched = cc
                } else if (matched != cc) {
                    // Ambiguous overlapping country polygons -> treat as unresolved
                    return null
                }
            }
        }
        return matched
    }

    /**
     * Checks whether the edge's bounding box intersects more than one country polygon (or any hole
     * ring) so interior single-country edges can fast-path without missing border crossings.
     */
    internal fun mayCrossBoundary(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double
    ): Boolean {
        var matchedCountry: String? = null
        for (poly in entries) {
            val outer = poly.outer
            if (maxLon < outer.minLon || minLon > outer.maxLon || maxLat < outer.minLat || minLat > outer.maxLat) {
                continue
            }
            if (poly.holes.any { h ->
                    !(maxLon < h.minLon || minLon > h.maxLon || maxLat < h.minLat || minLat > h.maxLat)
                }
            ) {
                return true
            }
            val cc = poly.normalizedCountryCode
            if (matchedCountry == null) {
                matchedCountry = cc
            } else if (matchedCountry != cc) {
                return true
            }
        }
        return false
    }

    /**
     * Computes exact parametric crossings `t in (0, 1)` along the true Web Mercator polyline edge
     * `a -> b` by subdividing into piecewise Mercator sub-chords whose `(lon, lat)` sagitta is
     * sub-millimeter and intersecting each sub-chord against every candidate country polygon ring.
     *
     * Intersecting along the exact Mercator trajectory eliminates the diagonal chord-curvature
     * mismatch where a straight `(lon, lat)` chord stays in one country while the Web Mercator
     * road segment briefly bows across a border into another country.
     */
    internal fun findMercatorEdgeCrossingParameters(
        tileKey: TileKey,
        a: QuantizedPoint,
        b: QuantizedPoint,
        subChords: Int
    ): DoubleArray {
        val chords = subChords.coerceIn(1, 64)
        val raw = ArrayList<Double>(4)
        var prevT = 0.0
        var prevLl = TileMath.quantizedToLatLon(tileKey, a)
        for (step in 1..chords) {
            val currT = step.toDouble() / chords.toDouble()
            val currLl = if (step == chords) {
                TileMath.quantizedToLatLon(tileKey, b)
            } else {
                val qx = a.qx + (b.qx - a.qx) * currT
                val qy = a.qy + (b.qy - a.qy) * currT
                val wx = tileKey.x.toDouble() + qx / TileMath.QUANT_SCALE.toDouble()
                val wy = tileKey.y.toDouble() + qy / TileMath.QUANT_SCALE.toDouble()
                TileMath.worldMercatorToLatLon(wx, wy, tileKey.zoom)
            }
            val localHits = ArrayList<Double>(2)
            for (poly in entries) {
                poly.outer.collectSegmentCrossingParameters(prevLl.lon, prevLl.lat, currLl.lon, currLl.lat, localHits)
                for (hole in poly.holes) {
                    hole.collectSegmentCrossingParameters(prevLl.lon, prevLl.lat, currLl.lon, currLl.lat, localHits)
                }
            }
            for (u in localHits) {
                raw += prevT + u * (currT - prevT)
            }
            prevT = currT
            prevLl = currLl
        }
        if (raw.isEmpty()) return DoubleArray(0)
        raw.sort()
        val deduped = ArrayList<Double>(raw.size)
        for (t in raw) {
            if (deduped.isEmpty() || abs(t - deduped.last()) > 1e-7) {
                deduped += t
            }
        }
        return deduped.toDoubleArray()
    }

    companion object {
        fun fromGeoJsonFile(path: Path): PolygonCountryBoundaryResolver =
            fromGeoJson(Files.readString(path, Charsets.UTF_8))

        @Suppress("UNCHECKED_CAST")
        fun fromGeoJson(jsonText: String): PolygonCountryBoundaryResolver {
            val root = JsonCodec.parseObject(jsonText)
            require(root["type"] == "FeatureCollection") {
                "Expected GeoJSON FeatureCollection for country boundaries"
            }
            val features = root["features"] as? List<Map<String, Any?>>
                ?: throw IllegalArgumentException("Missing features array in country boundaries GeoJSON")
            val polygons = ArrayList<CountryPolygon>(features.size)
            for (feature in features) {
                val props = feature["properties"] as? Map<String, Any?> ?: continue
                val code = (
                    props["ISO_A2"] ?: props["iso_a2"] ?: props["countryCode"] ?: props["country"] ?: props["id"]
                    ) as? String ?: continue
                val normalized = code.trim().uppercase(Locale.ROOT)
                if (normalized.length != 2) continue
                val geom = feature["geometry"] as? Map<String, Any?> ?: continue
                val geomType = geom["type"] as? String ?: continue
                val coords = geom["coordinates"] ?: continue
                when (geomType) {
                    "Polygon" -> {
                        parsePolygonRings(normalized, coords as List<List<List<Number>>>)?.let { polygons += it }
                    }
                    "MultiPolygon" -> {
                        for (polyCoords in coords as List<List<List<List<Number>>>>) {
                            parsePolygonRings(normalized, polyCoords)?.let { polygons += it }
                        }
                    }
                }
            }
            return PolygonCountryBoundaryResolver(polygons)
        }

        private fun parsePolygonRings(
            countryCode: String,
            ringsRaw: List<List<List<Number>>>
        ): CountryPolygon? {
            if (ringsRaw.isEmpty()) return null
            val parsedRings = ringsRaw.mapNotNull { ring ->
                if (ring.size < 3) return@mapNotNull null
                val pairs = ring.map { pt -> pt[0].toDouble() to pt[1].toDouble() }
                LinearRing.fromLonLatPairs(pairs)
            }
            if (parsedRings.isEmpty()) return null
            return CountryPolygon(
                countryCode = countryCode,
                outer = parsedRings.first(),
                holes = parsedRings.drop(1)
            )
        }
    }
}

/**
 * Splits a tile-local quantized polyline at country boundaries when a [CountryBoundaryResolver]
 * indicates that vertices or intermediate points along an edge cross between countries, including
 * multiple crossings along a single edge whose endpoints share the same country (e.g. DE -> FR -> DE).
 */
object CountryBoundarySplitter {

    private const val BISECT_STEPS: Int = 14
    private const val MIN_EDGE_SAMPLES: Int = 32
    private const val MAX_EDGE_SAMPLES: Int = 256
    private const val SAMPLE_STEP_QUANT_UNITS: Int = 128
    private const val MAX_TRANSITION_RECURSION: Int = 4

    fun splitPolyline(
        tileKey: TileKey,
        points: List<QuantizedPoint>,
        resolver: CountryBoundaryResolver
    ): List<BoundarySplitSegment> {
        if (points.size < 2) return emptyList()

        val vertexCoords = Array(points.size) { idx ->
            TileMath.quantizedToLatLon(tileKey, points[idx])
        }
        val vertexCountries = Array(points.size) { idx ->
            resolver.resolveCountryCode(vertexCoords[idx].lat, vertexCoords[idx].lon)
        }

        val result = ArrayList<BoundarySplitSegment>(2)
        var currentCountry: String? = vertexCountries[0]
        var currentPoints = ArrayList<QuantizedPoint>().apply { add(points[0]) }

        fun appendPoint(list: MutableList<QuantizedPoint>, pt: QuantizedPoint) {
            if (list.isEmpty() || list.last() != pt) list.add(pt)
        }

        fun flush(nextCountry: String?, startPoint: QuantizedPoint) {
            if (currentPoints.size >= 2) {
                result += BoundarySplitSegment(currentCountry, currentPoints)
            }
            currentCountry = nextCountry
            currentPoints = ArrayList<QuantizedPoint>().apply { add(startPoint) }
        }

        fun interpolate(a: QuantizedPoint, b: QuantizedPoint, t: Double): QuantizedPoint =
            QuantizedPoint(
                Math.round(a.qx + (b.qx - a.qx) * t).toInt(),
                Math.round(a.qy + (b.qy - a.qy) * t).toInt()
            )

        fun resolveAt(a: QuantizedPoint, b: QuantizedPoint, t: Double): String? {
            val ll = TileMath.quantizedToLatLon(tileKey, interpolate(a, b, t))
            return resolver.resolveCountryCode(ll.lat, ll.lon)
        }

        fun emitTransition(
            a: QuantizedPoint,
            b: QuantizedPoint,
            loT: Double,
            loCountry: String?,
            hiT: Double,
            hiCountry: String?,
            depth: Int
        ) {
            if (loCountry == hiCountry) return
            var lo = loT
            var hi = hiT
            repeat(BISECT_STEPS) {
                val midT = (lo + hi) * 0.5
                val midCountry = resolveAt(a, b, midT)
                when (midCountry) {
                    loCountry -> lo = midT
                    hiCountry -> hi = midT
                    else -> {
                        if (depth < MAX_TRANSITION_RECURSION) {
                            emitTransition(a, b, lo, loCountry, midT, midCountry, depth + 1)
                            emitTransition(a, b, midT, midCountry, hi, hiCountry, depth + 1)
                        } else {
                            // Unresolvable multi-boundary ambiguity -> conservatively emit UNKNOWN
                            val midPt = interpolate(a, b, midT)
                            appendPoint(currentPoints, midPt)
                            flush(nextCountry = null, startPoint = midPt)
                            val endPt = interpolate(a, b, hi)
                            appendPoint(currentPoints, endPt)
                            flush(nextCountry = hiCountry, startPoint = endPt)
                        }
                        return
                    }
                }
            }
            val splitPt = interpolate(a, b, (lo + hi) * 0.5)
            appendPoint(currentPoints, splitPt)
            flush(nextCountry = hiCountry, startPoint = splitPt)
        }

        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            val ca = vertexCountries[i]
            val cb = vertexCountries[i + 1]
            val llA = vertexCoords[i]
            val llB = vertexCoords[i + 1]

            val probes = buildEdgeProbes(tileKey, a, b, llA.lat, llA.lon, llB.lat, llB.lon, ca, cb, resolver)

            var prevT = 0.0
            var prevCountry = ca
            for (pIdx in 1 until probes.size) {
                val currT = probes[pIdx]
                val currCountry = if (pIdx == probes.lastIndex) cb else resolveAt(a, b, currT)
                if (currCountry != prevCountry) {
                    emitTransition(a, b, prevT, prevCountry, currT, currCountry, depth = 0)
                    prevCountry = currCountry
                }
                prevT = currT
            }
            appendPoint(currentPoints, b)
        }

        if (currentPoints.size >= 2) {
            result += BoundarySplitSegment(currentCountry, currentPoints)
        }
        return if (result.isNotEmpty()) result else listOf(BoundarySplitSegment(null, points))
    }

    private fun buildEdgeProbes(
        tileKey: TileKey,
        a: QuantizedPoint,
        b: QuantizedPoint,
        latA: Double,
        lonA: Double,
        latB: Double,
        lonB: Double,
        countryA: String?,
        countryB: String?,
        resolver: CountryBoundaryResolver
    ): DoubleArray {
        val edgeSpan = max(abs(b.qx - a.qx), abs(b.qy - a.qy))
        val uniformSteps = if (edgeSpan < 2) {
            1
        } else {
            (edgeSpan / SAMPLE_STEP_QUANT_UNITS).coerceIn(MIN_EDGE_SAMPLES, MAX_EDGE_SAMPLES)
        }

        val crossings = if (resolver is PolygonCountryBoundaryResolver) {
            val midLat = TileMath.quantizedToLatLon(
                tileKey,
                QuantizedPoint((a.qx + b.qx) / 2, (a.qy + b.qy) / 2)
            ).lat
            val minLat = min(min(latA, latB), midLat) - 1e-4
            val maxLat = max(max(latA, latB), midLat) + 1e-4
            val minLon = min(lonA, lonB) - 1e-4
            val maxLon = max(lonA, lonB) + 1e-4
            if (countryA == countryB && countryA != null &&
                !resolver.mayCrossBoundary(minLat, maxLat, minLon, maxLon)
            ) {
                return doubleArrayOf(0.0, 1.0)
            }
            val subChords = (edgeSpan / 1024).coerceIn(4, 32)
            resolver.findMercatorEdgeCrossingParameters(tileKey, a, b, subChords)
        } else {
            DoubleArray(0)
        }

        val probeList = ArrayList<Double>(uniformSteps + 1 + crossings.size * 2 + 2)
        for (s in 0..uniformSteps) {
            probeList += s.toDouble() / uniformSteps.toDouble()
        }
        if (crossings.isNotEmpty()) {
            var prevBoundary = 0.0
            for (c in crossings) {
                probeList += (prevBoundary + c) * 0.5
                probeList += c
                prevBoundary = c
            }
            probeList += (prevBoundary + 1.0) * 0.5
        }
        probeList.sort()
        val deduped = ArrayList<Double>(probeList.size)
        for (t in probeList) {
            val clamped = t.coerceIn(0.0, 1.0)
            if (deduped.isEmpty() || abs(clamped - deduped.last()) > 1e-9) {
                deduped += clamped
            }
        }
        if (deduped.last() != 1.0) {
            deduped[deduped.lastIndex] = 1.0
        }
        return deduped.toDoubleArray()
    }
}
