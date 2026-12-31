package com.prdpchinna.speedometer.roadlimit.builder.geo

import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

data class WorldMercator(val wx: Double, val wy: Double)
data class LatLon(val lat: Double, val lon: Double)

data class TileRange(
    val minX: Int,
    val maxX: Int,
    val minY: Int,
    val maxY: Int
)

/**
 * Web Mercator Slippy tile math, 100 m seam-overlap calculations, and SLIM v1 coordinate
 * quantization (`QUANT_SCALE = 32768`, giving ~0.23 m resolution at 40°N in a z12 tile).
 */
object TileMath {

    const val DEFAULT_ZOOM: Int = SlimTile.DEFAULT_ZOOM
    const val QUANT_SCALE: Int = 32768
    const val SEAM_OVERLAP_METERS: Double = 100.0
    const val EARTH_RADIUS_METERS: Double = 6_371_008.8
    const val EARTH_CIRCUMFERENCE_METERS: Double = 40_075_016.68557849
    const val MAX_MERCATOR_LAT: Double = 85.05112877980659

    fun latLonToWorldMercator(lat: Double, lon: Double, zoom: Int = DEFAULT_ZOOM): WorldMercator {
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val n = (1 shl zoom).toDouble()
        val wx = ((lon + 180.0) / 360.0) * n
        val latRad = Math.toRadians(clampedLat)
        val wy = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        return WorldMercator(wx, wy)
    }

    fun worldMercatorToLatLon(wx: Double, wy: Double, zoom: Int = DEFAULT_ZOOM): LatLon {
        val n = (1 shl zoom).toDouble()
        val rawLon = (wx / n) * 360.0 - 180.0
        val lon = normalizeLon(rawLon)
        val latRad = atan(sinh(PI * (1.0 - 2.0 * wy / n)))
        return LatLon(Math.toDegrees(latRad), lon)
    }

    fun normalizeLon(lon: Double): Double {
        if (lon in -180.0..180.0) return lon
        val wrapped = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        return if (wrapped == -180.0 && lon > 0.0) 180.0 else wrapped
    }

    /** Wraps an unwrapped Slippy tile column index back into `[0, (1 shl zoom) - 1]`. */
    fun normalizeTileX(rawTileX: Int, zoom: Int = DEFAULT_ZOOM): Int {
        val n = 1 shl zoom
        return ((rawTileX % n) + n) % n
    }

    /**
     * Unwraps consecutive Web Mercator X coordinates along the shortest east/west path across
     * the antimeridian (`±180°`) so short edges crossing `x = 0 / 2^zoom` never span the globe.
     */
    fun unwrapWorldMercatorX(wx: DoubleArray, zoom: Int = DEFAULT_ZOOM): DoubleArray {
        if (wx.size <= 1) return wx.copyOf()
        val n = (1 shl zoom).toDouble()
        val halfN = n * 0.5
        val out = DoubleArray(wx.size)
        out[0] = wx[0]
        for (i in 1 until wx.size) {
            var dx = wx[i] - wx[i - 1]
            while (dx > halfN) dx -= n
            while (dx < -halfN) dx += n
            out[i] = out[i - 1] + dx
        }
        return out
    }

    fun latLonToTileKey(lat: Double, lon: Double, zoom: Int = DEFAULT_ZOOM): TileKey {
        val wm = latLonToWorldMercator(lat, lon, zoom)
        val maxIdx = (1 shl zoom) - 1
        val tx = floor(wm.wx).toInt().coerceIn(0, maxIdx)
        val ty = floor(wm.wy).toInt().coerceIn(0, maxIdx)
        return TileKey(zoom, tx, ty)
    }

    fun tileCenterLat(tileY: Int, zoom: Int = DEFAULT_ZOOM): Double {
        return worldMercatorToLatLon(0.0, tileY + 0.5, zoom).lat
    }

    /** Ground span in meters of one tile edge (both E-W and N-S in conformal Web Mercator). */
    fun tileMetersAtLat(lat: Double, zoom: Int = DEFAULT_ZOOM): Double {
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val n = (1 shl zoom).toDouble()
        return (EARTH_CIRCUMFERENCE_METERS / n) * cos(Math.toRadians(clampedLat))
    }

    /** Seam overlap distance expressed in tile-local fractional `[0.0, 1.0]` Mercator units. */
    fun overlapTileUnits(
        lat: Double,
        overlapMeters: Double = SEAM_OVERLAP_METERS,
        zoom: Int = DEFAULT_ZOOM
    ): Double {
        val tileMeters = tileMetersAtLat(lat, zoom).coerceAtLeast(1.0)
        return (overlapMeters / tileMeters).coerceAtMost(0.25)
    }

    fun quantize(localCoord: Double): Int = Math.round(localCoord * QUANT_SCALE).toInt()

    fun dequantize(q: Int): Double = q.toDouble() / QUANT_SCALE

    fun quantizedToLatLon(tileKey: TileKey, point: QuantizedPoint): LatLon {
        val wx = tileKey.x + dequantize(point.qx)
        val wy = tileKey.y + dequantize(point.qy)
        return worldMercatorToLatLon(wx, wy, tileKey.zoom)
    }

    /**
     * Computes all tiles at [zoom] whose expanded `[ -overlap, 1 + overlap ]` seam box intersects
     * the given way's world Mercator bounding box.
     *
     * Unwraps consecutive X coordinates across the antimeridian (`±180°`) so a short edge crossing
     * `±180°` yields a compact contiguous unwrapped `[minX..maxX]` range (e.g. `4095..4096`);
     * callers clip against raw unwrapped `tx` and map tile keys via [normalizeTileX].
     */
    fun coveringTileRange(
        wx: DoubleArray,
        wy: DoubleArray,
        lats: DoubleArray,
        overlapMeters: Double = SEAM_OVERLAP_METERS,
        zoom: Int = DEFAULT_ZOOM
    ): TileRange {
        val unwrappedWx = unwrapWorldMercatorX(wx, zoom)
        var minWx = Double.POSITIVE_INFINITY
        var maxWx = Double.NEGATIVE_INFINITY
        var minWy = Double.POSITIVE_INFINITY
        var maxWy = Double.NEGATIVE_INFINITY
        var maxAbsLat = 0.0

        for (i in unwrappedWx.indices) {
            minWx = min(minWx, unwrappedWx[i])
            maxWx = max(maxWx, unwrappedWx[i])
            minWy = min(minWy, wy[i])
            maxWy = max(maxWy, wy[i])
            maxAbsLat = max(maxAbsLat, abs(lats[i]))
        }

        val margin = overlapTileUnits(maxAbsLat, overlapMeters, zoom)
        val n = 1 shl zoom
        val maxIdx = n - 1
        val rawMinX = floor(minWx - margin).toInt()
        val rawMaxX = min(floor(maxWx + margin).toInt(), rawMinX + n - 1)
        return TileRange(
            minX = rawMinX,
            maxX = rawMaxX,
            minY = floor(minWy - margin).toInt().coerceIn(0, maxIdx),
            maxY = floor(maxWy + margin).toInt().coerceIn(0, maxIdx)
        )
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val sinDLat = sin(dLat * 0.5)
        val sinDLon = sin(dLon * 0.5)
        val a = sinDLat * sinDLat + cos(rLat1) * cos(rLat2) * sinDLon * sinDLon
        val c = 2.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
        return EARTH_RADIUS_METERS * c
    }

    fun polylineLengthMeters(lats: DoubleArray, lons: DoubleArray): Double {
        var total = 0.0
        for (i in 1 until lats.size) {
            total += haversineMeters(lats[i - 1], lons[i - 1], lats[i], lons[i])
        }
        return total
    }
}
