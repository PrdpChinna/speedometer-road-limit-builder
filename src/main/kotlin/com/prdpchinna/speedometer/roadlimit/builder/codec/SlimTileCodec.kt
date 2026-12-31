package com.prdpchinna.speedometer.roadlimit.builder.codec

import com.prdpchinna.speedometer.roadlimit.builder.geo.MicroGridIndexer
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.osm.ProtobufReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Canonical encoder and defensive decoder for the `SLIM v1` binary road-limit tile format.
 *
 * Binary layout (big-endian fixed fields, unsigned LEB128 varints, ZigZag + LEB128 signed varints):
 * - Header (16 bytes):
 *   - `[0..3]`  ASCII `"SLIM"` (`0x53 0x4C 0x49 0x4D`)
 *   - `[4]`     `formatVersion: uint8` (`1`)
 *   - `[5]`     `zoom: uint8` (`12`)
 *   - `[6]`     `gridSize: uint8` (`8`)
 *   - `[7]`     `headerFlags: uint8` (`0`)
 *   - `[8..9]`  `tileX: uint16 BE`
 *   - `[10..11]` `tileY: uint16 BE`
 *   - `[12..15]` `roadCount: uint32 BE`
 * - Road records (`roadCount`, sorted deterministically by `(wayId, segmentIndex)`):
 *   - `wayId: uvarint64`
 *   - `segmentIndex: uint16 BE`
 *   - `flags: uint8` (`highwayClass[0..3] | onewayMode[4..5] | signStyle[6] | hasExplicitLimit[7]`)
 *   - `forwardLimitRaw: uint16 BE`
 *   - `backwardLimitRaw: uint16 BE`
 *   - `layerHint: uint8` (`(layer + 5)[0..3] | isBridge[4] | isTunnel[5]`)
 *   - `pointCount: uvarint32` (`>= 2`)
 *   - `qx0: svarint32`, `qy0: svarint32`
 *   - `(dx, dy)` × `(pointCount - 1)` (`svarint32` each)
 * - `8 × 8` Spatial micro-grid index (`64` cells, row-major `row * 8 + col`):
 *   - `entryCount: uvarint32`
 *   - `entryCount` delta-coded ascending `roadIndex`es (`uvarint32`)
 */
object SlimTileCodec {

    val MAGIC: ByteArray = byteArrayOf('S'.code.toByte(), 'L'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte())
    const val FORMAT_VERSION: Int = 1
    const val HEADER_SIZE_BYTES: Int = 16

    // Defensive decoder & producer caps
    const val MAX_COMPRESSED_BYTES: Int = 2 * 1024 * 1024
    const val MAX_DECOMPRESSED_BYTES: Int = 16 * 1024 * 1024
    const val MAX_ROADS_PER_TILE: Int = 250_000
    const val MAX_POINTS_PER_ROAD: Int = 65_535
    const val MAX_CELL_ENTRIES: Int = MAX_ROADS_PER_TILE
    const val MAX_TOTAL_POINTS_PER_TILE: Int = 500_000
    const val MAX_TOTAL_GRID_ENTRIES_PER_TILE: Int = 500_000
    const val MAX_DECODED_TILE_BYTES: Long = 12L * 1024 * 1024

    private const val TILE_BASE_OVERHEAD_BYTES: Long = 512L
    private const val ROAD_OBJECT_OVERHEAD_BYTES: Long = 128L
    private const val BYTES_PER_VERTEX: Long = 8L
    private const val GRID_CELL_OVERHEAD_BYTES: Long = 24L
    private const val BYTES_PER_GRID_ENTRY: Long = 4L

    private val ROAD_COMPARATOR = compareBy<SlimRoadRecord>({ it.wayId }, { it.segmentIndex })

    /**
     * Builds a canonical sorted [SlimTile] with its `8 × 8` micro-grid index computed.
     */
    fun buildTile(tileKey: TileKey, roads: List<SlimRoadRecord>): SlimTile {
        val sorted = roads.sortedWith(ROAD_COMPARATOR)
        val grid = MicroGridIndexer.buildIndex(sorted)
        return SlimTile(
            tileKey = tileKey,
            gridSize = SlimTile.DEFAULT_GRID_SIZE,
            roads = sorted,
            microGrid = grid
        )
    }

    /** Encodes a [SlimTile] into deterministic raw gzipped `.slim.gz` bytes. */
    fun encodeGzipped(tile: SlimTile): ByteArray {
        val raw = encodeUncompressed(tile)
        val out = ByteArrayOutputStream(raw.size / 2 + 64)
        GZIPOutputStream(out).use { gz ->
            gz.write(raw)
        }
        val bytes = out.toByteArray()
        // Normalize GZIP header MTIME (bytes 4..7 = 0) and OS byte (byte 9 = 0x03 Unix) so
        // compressed output is byte-identical for a given JDK/zlib build across Windows and Linux.
        if (bytes.size >= 10) {
            bytes[4] = 0
            bytes[5] = 0
            bytes[6] = 0
            bytes[7] = 0
            bytes[9] = 0x03
        }
        require(bytes.size <= MAX_COMPRESSED_BYTES) {
            "Encoded compressed SLIM tile ${tile.tileKey} exceeds cap (${bytes.size} > $MAX_COMPRESSED_BYTES bytes)"
        }
        return bytes
    }

    /**
     * Decodes raw `.slim.gz` bytes with strict compressed/decompressed size caps.
     * Any corrupt/truncated gzip or binary format error throws [IllegalArgumentException].
     */
    fun decodeGzipped(
        gzippedBytes: ByteArray,
        expectedTileKey: TileKey? = null
    ): SlimTile {
        require(gzippedBytes.size <= MAX_COMPRESSED_BYTES) {
            "Compressed SLIM tile exceeds cap (${gzippedBytes.size} > $MAX_COMPRESSED_BYTES bytes)"
        }
        val raw = try {
            gunzipBounded(gzippedBytes, MAX_DECOMPRESSED_BYTES)
        } catch (e: IOException) {
            throw IllegalArgumentException("Malformed or truncated gzip SLIM tile: ${e.message}", e)
        }
        return decodeUncompressed(raw, expectedTileKey)
    }

    fun encodeUncompressed(tile: SlimTile): ByteArray {
        require(tile.roads.size <= MAX_ROADS_PER_TILE) {
            "Road count ${tile.roads.size} exceeds MAX_ROADS_PER_TILE ($MAX_ROADS_PER_TILE)"
        }
        // Ensure canonical strictly ascending (wayId, segmentIndex) ordering and Android decoded-heap parity
        val expectedCells = tile.gridSize * tile.gridSize
        require(tile.microGrid.size == expectedCells) {
            "Expected $expectedCells micro-grid cells, got ${tile.microGrid.size}"
        }
        var totalPoints = 0L
        var estimatedDecodedBytes = TILE_BASE_OVERHEAD_BYTES +
            tile.roads.size.toLong() * ROAD_OBJECT_OVERHEAD_BYTES +
            expectedCells.toLong() * GRID_CELL_OVERHEAD_BYTES
        for (i in tile.roads.indices) {
            if (i > 0) {
                require(ROAD_COMPARATOR.compare(tile.roads[i - 1], tile.roads[i]) < 0) {
                    "SlimTile roads must be strictly sorted and unique by (wayId, segmentIndex)"
                }
            }
            val ptCount = tile.roads[i].points.size
            require(ptCount in 2..MAX_POINTS_PER_ROAD) {
                "Road ${tile.roads[i].wayId} pointCount=$ptCount out of bounds"
            }
            totalPoints += ptCount.toLong()
            require(totalPoints <= MAX_TOTAL_POINTS_PER_TILE) {
                "SLIM tile ${tile.tileKey} cumulative vertices exceed cap ($totalPoints > $MAX_TOTAL_POINTS_PER_TILE)"
            }
            estimatedDecodedBytes += ptCount.toLong() * BYTES_PER_VERTEX
            require(estimatedDecodedBytes <= MAX_DECODED_TILE_BYTES) {
                "SLIM tile ${tile.tileKey} decoded memory exceeds cap ($estimatedDecodedBytes > $MAX_DECODED_TILE_BYTES bytes)"
            }
        }
        var totalGridEntries = 0L
        for (cell in tile.microGrid) {
            totalGridEntries += cell.size.toLong()
            require(totalGridEntries <= MAX_TOTAL_GRID_ENTRIES_PER_TILE) {
                "SLIM tile ${tile.tileKey} cumulative micro-grid refs exceed cap ($totalGridEntries > $MAX_TOTAL_GRID_ENTRIES_PER_TILE)"
            }
            estimatedDecodedBytes += cell.size.toLong() * BYTES_PER_GRID_ENTRY
            require(estimatedDecodedBytes <= MAX_DECODED_TILE_BYTES) {
                "SLIM tile ${tile.tileKey} decoded memory exceeds cap ($estimatedDecodedBytes > $MAX_DECODED_TILE_BYTES bytes)"
            }
        }

        val out = ByteArrayOutputStream(HEADER_SIZE_BYTES + tile.roads.size * 28)
        // Header (16 bytes)
        out.write(MAGIC)
        out.write(FORMAT_VERSION)
        out.write(tile.tileKey.zoom)
        out.write(tile.gridSize)
        out.write(0) // headerFlags
        writeU16(out, tile.tileKey.x)
        writeU16(out, tile.tileKey.y)
        writeU32(out, tile.roads.size)

        // Road records
        for (road in tile.roads) {
            require(road.points.size in 2..MAX_POINTS_PER_ROAD) {
                "Road ${road.wayId} pointCount=${road.points.size} out of bounds"
            }
            writeUVarint64(out, road.wayId)
            writeU16(out, road.segmentIndex)
            out.write(road.packFlagsByte())
            writeU16(out, road.forwardLimit.raw)
            writeU16(out, road.backwardLimit.raw)
            out.write(road.packLayerHintByte())

            val pts = road.points
            writeUVarint32(out, pts.size)
            writeSVarint32(out, pts[0].qx)
            writeSVarint32(out, pts[0].qy)
            for (i in 1 until pts.size) {
                writeSVarint32(out, pts[i].qx - pts[i - 1].qx)
                writeSVarint32(out, pts[i].qy - pts[i - 1].qy)
            }
            if (out.size() > MAX_DECOMPRESSED_BYTES) {
                throw IllegalArgumentException(
                    "Encoded uncompressed SLIM tile ${tile.tileKey} exceeds cap (${out.size()} > $MAX_DECOMPRESSED_BYTES bytes)"
                )
            }
        }

        // 8x8 Micro-grid index
        for (cell in tile.microGrid) {
            writeUVarint32(out, cell.size)
            var prev = 0
            for (i in cell.indices) {
                val idx = cell[i]
                require(idx in tile.roads.indices) { "Cell road index $idx out of bounds" }
                if (i == 0) {
                    writeUVarint32(out, idx)
                } else {
                    val delta = idx - prev
                    require(delta > 0) { "Micro-grid cell indices must be strictly ascending" }
                    writeUVarint32(out, delta)
                }
                prev = idx
            }
            if (out.size() > MAX_DECOMPRESSED_BYTES) {
                throw IllegalArgumentException(
                    "Encoded uncompressed SLIM tile ${tile.tileKey} exceeds cap (${out.size()} > $MAX_DECOMPRESSED_BYTES bytes)"
                )
            }
        }

        val raw = out.toByteArray()
        require(raw.size <= MAX_DECOMPRESSED_BYTES) {
            "Encoded uncompressed SLIM tile ${tile.tileKey} exceeds cap (${raw.size} > $MAX_DECOMPRESSED_BYTES bytes)"
        }
        return raw
    }

    fun decodeUncompressed(
        data: ByteArray,
        expectedTileKey: TileKey? = null
    ): SlimTile {
        if (data.size < HEADER_SIZE_BYTES) {
            throw IllegalArgumentException("SLIM payload too small (${data.size} bytes)")
        }
        if (data.size > MAX_DECOMPRESSED_BYTES) {
            throw IllegalArgumentException("SLIM payload exceeds max decompressed cap (${data.size} bytes)")
        }
        for (i in 0 until 4) {
            if (data[i] != MAGIC[i]) {
                throw IllegalArgumentException("Invalid SLIM magic header")
            }
        }
        val version = data[4].toInt() and 0xFF
        if (version != FORMAT_VERSION) {
            throw IllegalArgumentException("Unsupported SLIM formatVersion=$version (expected $FORMAT_VERSION)")
        }
        val zoom = data[5].toInt() and 0xFF
        val gridSize = data[6].toInt() and 0xFF
        val headerFlags = data[7].toInt() and 0xFF
        if (zoom != SlimTile.DEFAULT_ZOOM) {
            throw IllegalArgumentException(
                "Unsupported SLIM zoom=$zoom (expected ${SlimTile.DEFAULT_ZOOM})"
            )
        }
        if (gridSize != SlimTile.DEFAULT_GRID_SIZE) {
            throw IllegalArgumentException("Unsupported SLIM gridSize=$gridSize")
        }
        if (headerFlags != 0) {
            throw IllegalArgumentException("Unsupported non-zero SLIM headerFlags=0x${headerFlags.toString(16)}")
        }
        val tileX = readU16(data, 8)
        val tileY = readU16(data, 10)
        val roadCountLong = readU32(data, 12)
        if (roadCountLong < 0L || roadCountLong > MAX_ROADS_PER_TILE) {
            throw IllegalArgumentException("SLIM roadCount=$roadCountLong exceeds cap $MAX_ROADS_PER_TILE")
        }
        val roadCount = roadCountLong.toInt()
        val cellCount = gridSize * gridSize
        val baseEstimatedBytes = TILE_BASE_OVERHEAD_BYTES +
            roadCount.toLong() * ROAD_OBJECT_OVERHEAD_BYTES +
            cellCount.toLong() * GRID_CELL_OVERHEAD_BYTES
        val minTotalPoints = roadCount.toLong() * 2L
        if (minTotalPoints > MAX_TOTAL_POINTS_PER_TILE ||
            baseEstimatedBytes + minTotalPoints * BYTES_PER_VERTEX > MAX_DECODED_TILE_BYTES
        ) {
            throw IllegalArgumentException(
                "SLIM tile exceeds decoded memory budget: roadCount=$roadCount (maxDecodedBytes=$MAX_DECODED_TILE_BYTES)"
            )
        }
        val tileKey = TileKey(zoom, tileX, tileY)
        if (expectedTileKey != null && tileKey != expectedTileKey) {
            throw IllegalArgumentException("SLIM tile key mismatch: header=$tileKey expected=$expectedTileKey")
        }

        val cursor = BinaryCursor(data, HEADER_SIZE_BYTES)
        val roads = ArrayList<SlimRoadRecord>(roadCount)
        var totalPoints = 0L
        var estimatedBytes = baseEstimatedBytes

        return try {
            var prevWayId = -1L
            var prevSegIdx = -1
            for (r in 0 until roadCount) {
                val wayId = cursor.readUVarint64()
                if (wayId <= 0L) {
                    throw IllegalArgumentException("Invalid non-positive wayId=$wayId at road $r")
                }
                val segmentIndex = cursor.readU16()
                if (r > 0 && (wayId < prevWayId || (wayId == prevWayId && segmentIndex <= prevSegIdx))) {
                    throw IllegalArgumentException(
                        "SLIM road records must be strictly ascending by (wayId, segmentIndex): " +
                            "prev=($prevWayId,$prevSegIdx), curr=($wayId,$segmentIndex)"
                    )
                }
                prevWayId = wayId
                prevSegIdx = segmentIndex

                val flags = cursor.readU8()
                val forwardRaw = cursor.readU16()
                val backwardRaw = cursor.readU16()
                val layerHint = cursor.readU8()

                val highwayClass = HighwayClass.fromCode(flags and 0x0F)
                val onewayMode = OnewayMode.fromCode((flags ushr 4) and 0x03)
                val signStyle = RoadSignStyle.fromCode((flags ushr 6) and 0x01)
                val hasExplicitFlag = (flags and 0x80) != 0

                val forwardLimit = EncodedSpeedLimit.fromRaw(forwardRaw)
                val backwardLimit = EncodedSpeedLimit.fromRaw(backwardRaw)
                val expectedExplicit = !forwardLimit.isUnknown || !backwardLimit.isUnknown
                if (hasExplicitFlag != expectedExplicit) {
                    throw IllegalArgumentException("Inconsistent hasExplicitLimit flag on wayId=$wayId")
                }
                if (onewayMode == OnewayMode.FORWARD_ONLY && !backwardLimit.isUnknown) {
                    throw IllegalArgumentException(
                        "Illegal non-UNKNOWN backwardLimit=$backwardLimit on FORWARD_ONLY wayId=$wayId"
                    )
                }
                if (onewayMode == OnewayMode.BACKWARD_ONLY && !forwardLimit.isUnknown) {
                    throw IllegalArgumentException(
                        "Illegal non-UNKNOWN forwardLimit=$forwardLimit on BACKWARD_ONLY wayId=$wayId"
                    )
                }

                if ((layerHint and SlimRoadRecord.RESERVED_LAYER_MASK) != 0) {
                    throw IllegalArgumentException("Unsupported reserved layerHint bits: 0x${layerHint.toString(16)}")
                }
                val rawLayerNibble = layerHint and 0x0F
                val layer = rawLayerNibble + SlimRoadRecord.MIN_LAYER
                if (layer !in SlimRoadRecord.MIN_LAYER..SlimRoadRecord.MAX_LAYER) {
                    throw IllegalArgumentException("Decoded layer out of range: $layer")
                }
                val isBridge = (layerHint and SlimRoadRecord.BRIDGE_BIT) != 0
                val isTunnel = (layerHint and SlimRoadRecord.TUNNEL_BIT) != 0

                val pointCount = cursor.readUVarint32()
                if (pointCount < 2 || pointCount > MAX_POINTS_PER_ROAD) {
                    throw IllegalArgumentException("Invalid pointCount=$pointCount on wayId=$wayId")
                }
                totalPoints += pointCount.toLong()
                if (totalPoints > MAX_TOTAL_POINTS_PER_TILE) {
                    throw IllegalArgumentException(
                        "SLIM tile cumulative vertices exceed cap ($totalPoints > $MAX_TOTAL_POINTS_PER_TILE)"
                    )
                }
                estimatedBytes += pointCount.toLong() * BYTES_PER_VERTEX
                if (estimatedBytes > MAX_DECODED_TILE_BYTES) {
                    throw IllegalArgumentException(
                        "SLIM tile decoded memory exceeds cap ($estimatedBytes > $MAX_DECODED_TILE_BYTES bytes)"
                    )
                }
                val points = ArrayList<QuantizedPoint>(pointCount)
                val minCoord = SlimRoadRecord.MIN_QUANT_COORD.toLong()
                val maxCoord = SlimRoadRecord.MAX_QUANT_COORD.toLong()
                var qx = cursor.readSVarint32().toLong()
                var qy = cursor.readSVarint32().toLong()
                if (qx !in minCoord..maxCoord || qy !in minCoord..maxCoord) {
                    throw IllegalArgumentException(
                        "Decoded initial coordinate ($qx, $qy) out of allowed envelope [$minCoord..$maxCoord] on wayId=$wayId"
                    )
                }
                points += QuantizedPoint(qx.toInt(), qy.toInt())
                for (p in 1 until pointCount) {
                    qx += cursor.readSVarint32().toLong()
                    qy += cursor.readSVarint32().toLong()
                    if (qx !in minCoord..maxCoord || qy !in minCoord..maxCoord) {
                        throw IllegalArgumentException(
                            "Decoded coordinate ($qx, $qy) out of allowed envelope [$minCoord..$maxCoord] on wayId=$wayId"
                        )
                    }
                    points += QuantizedPoint(qx.toInt(), qy.toInt())
                }

                roads += SlimRoadRecord(
                    wayId = wayId,
                    segmentIndex = segmentIndex,
                    highwayClass = highwayClass,
                    onewayMode = onewayMode,
                    signStyle = signStyle,
                    forwardLimit = forwardLimit,
                    backwardLimit = backwardLimit,
                    layer = layer,
                    isBridge = isBridge,
                    isTunnel = isTunnel,
                    points = points
                )
            }

            val microGrid = ArrayList<IntArray>(cellCount)
            var totalGridEntries = 0L
            for (c in 0 until cellCount) {
                val entryCount = cursor.readUVarint32()
                if (entryCount < 0 || entryCount > MAX_CELL_ENTRIES || entryCount > roadCount) {
                    throw IllegalArgumentException("Invalid micro-grid entryCount=$entryCount in cell $c")
                }
                totalGridEntries += entryCount.toLong()
                if (totalGridEntries > MAX_TOTAL_GRID_ENTRIES_PER_TILE) {
                    throw IllegalArgumentException(
                        "SLIM tile cumulative micro-grid refs exceed cap ($totalGridEntries > $MAX_TOTAL_GRID_ENTRIES_PER_TILE)"
                    )
                }
                estimatedBytes += entryCount.toLong() * BYTES_PER_GRID_ENTRY
                if (estimatedBytes > MAX_DECODED_TILE_BYTES) {
                    throw IllegalArgumentException(
                        "SLIM tile decoded memory exceeds cap ($estimatedBytes > $MAX_DECODED_TILE_BYTES bytes)"
                    )
                }
                val arr = IntArray(entryCount)
                var runningIdx = 0
                for (i in 0 until entryCount) {
                    val delta = cursor.readUVarint32()
                    runningIdx = if (i == 0) delta else {
                        if (delta <= 0 || runningIdx > roadCount - delta) {
                            throw IllegalArgumentException("Non-ascending or overflowing micro-grid delta in cell $c")
                        }
                        runningIdx + delta
                    }
                    if (runningIdx !in 0 until roadCount) {
                        throw IllegalArgumentException("Micro-grid road index $runningIdx out of bounds ($roadCount)")
                    }
                    arr[i] = runningIdx
                }
                microGrid += arr
            }

            if (cursor.hasRemaining()) {
                throw IllegalArgumentException(
                    "Trailing garbage bytes at end of SLIM tile: ${cursor.remaining()} bytes remaining"
                )
            }

            SlimTile(
                tileKey = tileKey,
                gridSize = gridSize,
                roads = roads,
                microGrid = microGrid
            )
        } catch (e: IOException) {
            throw IllegalArgumentException("Truncated SLIM v1 tile payload: ${e.message}", e)
        }
    }

    private fun gunzipBounded(gzippedBytes: ByteArray, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(gzippedBytes.size * 4, maxBytes))
        val buf = ByteArray(8192)
        GZIPInputStream(ByteArrayInputStream(gzippedBytes)).use { gz ->
            var total = 0
            while (true) {
                val n = gz.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException(
                        "Decompressed SLIM tile exceeds max cap of $maxBytes bytes (possible zip bomb)"
                    )
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeUVarint32(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    private fun writeSVarint32(out: ByteArrayOutputStream, value: Int) {
        writeUVarint32(out, ProtobufReader.zigzagEncode32(value))
    }

    private fun writeUVarint64(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL).toInt()) or 0x80)
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)

    private class BinaryCursor(private val data: ByteArray, private var pos: Int) {
        fun hasRemaining(): Boolean = pos < data.size
        fun remaining(): Int = data.size - pos

        fun readU8(): Int {
            if (pos >= data.size) throw EOFException("Unexpected EOF reading uint8 at $pos")
            return data[pos++].toInt() and 0xFF
        }

        fun readU16(): Int {
            if (pos + 2 > data.size) throw EOFException("Unexpected EOF reading uint16 at $pos")
            val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }

        fun readUVarint32(): Int {
            var result = 0
            var shift = 0
            while (shift <= 28) {
                val b = readU8()
                if (shift == 28 && (b and 0xF0) != 0) {
                    throw IllegalArgumentException("Overflow or overlong uvarint32 at offset $pos")
                }
                if (shift > 0 && b == 0) {
                    throw IllegalArgumentException("Non-canonical overlong uvarint32 at offset $pos")
                }
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Malformed uvarint32 at offset $pos")
        }

        fun readSVarint32(): Int = ProtobufReader.zigzagDecode32(readUVarint32())

        fun readUVarint64(): Long {
            var result = 0L
            var shift = 0
            while (shift <= 63) {
                val b = readU8()
                if (shift == 63 && (b and 0xFE) != 0) {
                    throw IllegalArgumentException("Overflow or overlong uvarint64 at offset $pos")
                }
                if (shift > 0 && b == 0) {
                    throw IllegalArgumentException("Non-canonical overlong uvarint64 at offset $pos")
                }
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Malformed uvarint64 at offset $pos")
        }
    }
}
