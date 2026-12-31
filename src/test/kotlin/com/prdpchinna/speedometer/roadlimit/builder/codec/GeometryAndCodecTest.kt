package com.prdpchinna.speedometer.roadlimit.builder.codec

import com.prdpchinna.speedometer.roadlimit.builder.geo.LocalVertex
import com.prdpchinna.speedometer.roadlimit.builder.geo.MicroGridIndexer
import com.prdpchinna.speedometer.roadlimit.builder.geo.PolylineClipper
import com.prdpchinna.speedometer.roadlimit.builder.geo.PolylineSimplifier
import com.prdpchinna.speedometer.roadlimit.builder.geo.TileMath
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SpeedLimitUnit
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.osm.ProtobufReader
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.BorderTileMerger
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.BuiltExtractInput
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.CoverageBitset
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ExtractBuildConfig
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ExtractBuilder
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.HexUtil
import com.prdpchinna.speedometer.roadlimit.builder.testutil.TestPbfWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.math.abs

class GeometryAndCodecTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun tileMathMatchesExpectedZ12GroundSpansAndPrecision() {
        assertEquals(9783.9, TileMath.tileMetersAtLat(0.0), 1.0)
        assertEquals(9533.2, TileMath.tileMetersAtLat(13.0), 2.0) // South India
        assertEquals(7494.9, TileMath.tileMetersAtLat(40.0), 2.0) // US mid-latitude
        assertEquals(5611.8, TileMath.tileMetersAtLat(55.0), 2.0) // UK
        assertEquals(4892.0, TileMath.tileMetersAtLat(60.0), 2.0) // Scandinavia

        // Quantization precision at 40°N: <= 0.25 m
        val lat = 40.7128
        val lon = -74.0060
        val key = TileMath.latLonToTileKey(lat, lon)
        val wm = TileMath.latLonToWorldMercator(lat, lon)
        val qp = QuantizedPoint(TileMath.quantize(wm.wx - key.x), TileMath.quantize(wm.wy - key.y))
        val back = TileMath.quantizedToLatLon(key, qp)
        val errMeters = TileMath.haversineMeters(lat, lon, back.lat, back.lon)
        assertTrue("Quantization error $errMeters m exceeded 0.25 m", errMeters < 0.25)
    }

    @Test
    fun clipperSplitsReenteringWayIntoSeparateSegmentsWithoutExteriorChord() {
        // U-shaped road inside tile (100, 200): enters east, exits north above 1+margin, re-enters north
        val margin = 0.02
        val wx = doubleArrayOf(100.2, 100.2, 100.8, 100.8)
        val wy = doubleArrayOf(200.5, 201.5, 201.5, 200.5)
        val junctions = booleanArrayOf(true, false, false, true)

        val parts = PolylineClipper.clipToExpandedTile(wx, wy, junctions, 100, 200, margin)
        assertEquals("Re-entering road must produce 2 disconnected segments", 2, parts.size)
        // Part 0 clipped at v = 1 + margin
        assertEquals(1.0 + margin, parts[0].last().v, 1e-9)
        assertTrue(parts[0].last().isPinned)
        // Part 1 re-enters at v = 1 + margin
        assertEquals(1.0 + margin, parts[1].first().v, 1e-9)
        assertTrue(parts[1].first().isPinned)
    }

    @Test
    fun simplifierPreservesPinnedJunctionEvenWhenCollinear() {
        val tileMeters = 7500.0
        // Straight horizontal road across tile with 5 vertices:
        // v[1] deviates by 1 m (should be dropped), v[2] is a collinear JUNCTION (MUST be kept!),
        // v[3] deviates by 10 m (MUST be kept!)
        val vertices = listOf(
            LocalVertex(0.10, 0.50, isPinned = true),
            LocalVertex(0.20, 0.50 + 1.0 / tileMeters, isPinned = false),
            LocalVertex(0.40, 0.50, isPinned = true), // Collinear junction!
            LocalVertex(0.60, 0.50 + 10.0 / tileMeters, isPinned = false),
            LocalVertex(0.80, 0.50, isPinned = true)
        )
        val kept = PolylineSimplifier.simplifyPreservingPins(vertices, tileMeters, 4.0)
        assertEquals(4, kept.size)
        assertEquals(0.10, kept[0].u, 1e-12)
        assertEquals(0.40, kept[1].u, 1e-12) // Junction preserved exactly!
        assertEquals(0.60, kept[2].u, 1e-12) // 10 m bend preserved!
        assertEquals(0.80, kept[3].u, 1e-12)
    }

    @Test
    fun microGridIndexesIntermediateCellsAlongLongDiagonalAndSeamOverlap() {
        // Single 2-point diagonal spanning from west seam overlap (-300, -200) to east seam overlap (33100, 33000)
        val diagRoad = SlimRoadRecord(
            wayId = 42L,
            segmentIndex = 0,
            highwayClass = HighwayClass.MOTORWAY,
            onewayMode = OnewayMode.FORWARD_ONLY,
            signStyle = RoadSignStyle.MUTCD_RECTANGLE,
            forwardLimit = EncodedSpeedLimit.known(70, SpeedLimitUnit.MPH),
            backwardLimit = EncodedSpeedLimit.UNKNOWN,
            layer = 0,
            isBridge = false,
            isTunnel = false,
            points = listOf(QuantizedPoint(-300, -200), QuantizedPoint(33100, 33000))
        )
        val grid = MicroGridIndexer.buildIndex(listOf(diagRoad))
        assertEquals(64, grid.size)
        // Every diagonal cell (0,0), (1,1), ..., (7,7) must contain road 0
        for (i in 0 until 8) {
            assertTrue("Cell ($i,$i) missing diagonal road", 0 in grid[i * 8 + i])
        }
        // Far off-diagonal corner (7, 0) must NOT contain road 0
        assertFalse(0 in grid[0 * 8 + 7])
    }

    @Test
    fun slimCodecRoundTripsDeterministicallyIncludingLargeWayIdsAndAllFlags() {
        val tileKey = TileKey(12, 655, 1583)
        val roads = listOf(
            SlimRoadRecord(
                wayId = 12_345_678_901L, // > 32-bit OSM way ID
                segmentIndex = 2,
                highwayClass = HighwayClass.MOTORWAY,
                onewayMode = OnewayMode.FORWARD_ONLY,
                signStyle = RoadSignStyle.MUTCD_RECTANGLE,
                forwardLimit = EncodedSpeedLimit.known(65, SpeedLimitUnit.MPH),
                backwardLimit = EncodedSpeedLimit.UNKNOWN,
                layer = -5,
                isBridge = false,
                isTunnel = true,
                points = listOf(QuantizedPoint(-420, 1024), QuantizedPoint(12000, 14500), QuantizedPoint(33100, 29000))
            ),
            SlimRoadRecord(
                wayId = 99L,
                segmentIndex = 0,
                highwayClass = HighwayClass.RESIDENTIAL,
                onewayMode = OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.UNKNOWN,
                backwardLimit = EncodedSpeedLimit.UNKNOWN,
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = listOf(QuantizedPoint(5000, 5000), QuantizedPoint(5500, 5200))
            ),
            SlimRoadRecord(
                wayId = 500L,
                segmentIndex = 1,
                highwayClass = HighwayClass.MOTORWAY,
                onewayMode = OnewayMode.BACKWARD_ONLY,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.UNKNOWN,
                backwardLimit = EncodedSpeedLimit.UNLIMITED,
                layer = 5,
                isBridge = true,
                isTunnel = false,
                points = listOf(QuantizedPoint(20000, 1000), QuantizedPoint(20000, 30000))
            )
        )

        val tile = SlimTileCodec.buildTile(tileKey, roads)
        // Verify canonical sorting by (wayId, segmentIndex)
        assertEquals(listOf(99L, 500L, 12_345_678_901L), tile.roads.map { it.wayId })

        val gz1 = SlimTileCodec.encodeGzipped(tile)
        val gz2 = SlimTileCodec.encodeGzipped(SlimTileCodec.buildTile(tileKey, roads.reversed()))
        assertArrayEquals("Encoded .slim.gz must be byte-for-byte deterministic", gz1, gz2)

        val decoded = SlimTileCodec.decodeGzipped(gz1, expectedTileKey = tileKey)
        assertEquals(tile.tileKey, decoded.tileKey)
        assertEquals(tile.roads, decoded.roads)
        for (i in 0 until 64) {
            assertArrayEquals("Micro-grid cell $i mismatch", tile.microGrid[i], decoded.microGrid[i])
        }
    }

    @Test
    fun slimCodecRejectsCorruptTruncatedZipBombAndWrongKeyPayloads() {
        val key = TileKey(12, 10, 20)
        val tile = SlimTileCodec.buildTile(
            key,
            listOf(
                SlimRoadRecord(
                    wayId = 1L,
                    segmentIndex = 0,
                    highwayClass = HighwayClass.PRIMARY,
                    onewayMode = OnewayMode.BIDIRECTIONAL,
                    signStyle = RoadSignStyle.VIENNA_CIRCLE,
                    forwardLimit = EncodedSpeedLimit.known(80, SpeedLimitUnit.KMH),
                    backwardLimit = EncodedSpeedLimit.known(80, SpeedLimitUnit.KMH),
                    layer = 0,
                    isBridge = false,
                    isTunnel = false,
                    points = listOf(QuantizedPoint(100, 100), QuantizedPoint(200, 200))
                )
            )
        )
        val raw = SlimTileCodec.encodeUncompressed(tile)
        val gz = SlimTileCodec.encodeGzipped(tile)

        // Wrong expected tile key
        assertThrowsIllegalArgument { SlimTileCodec.decodeGzipped(gz, TileKey(12, 10, 21)) }
        // Bad magic
        val badMagic = raw.copyOf().also { it[0] = 'X'.code.toByte() }
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(badMagic) }
        // Unsupported format version
        val badVer = raw.copyOf().also { it[4] = 2 }
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(badVer) }
        // Non-zero header flags
        val badFlags = raw.copyOf().also { it[7] = 1 }
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(badFlags) }
        // Trailing garbage bytes
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(raw + byteArrayOf(0x42)) }
        // Truncated uncompressed payload
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(raw.copyOf(raw.size - 5)) }
        // Corrupt / truncated gzip payload must surface as IllegalArgumentException (not raw IOException)
        assertThrowsIllegalArgument { SlimTileCodec.decodeGzipped(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x00)) }
        assertThrowsIllegalArgument { SlimTileCodec.decodeGzipped(gz.copyOf(gz.size - 4)) }

        // Zip bomb (> MAX_DECOMPRESSED_BYTES of zeros compresses tiny in gzip)
        val bombOut = ByteArrayOutputStream()
        GZIPOutputStream(bombOut).use { g ->
            val chunk = ByteArray(64 * 1024)
            repeat((SlimTileCodec.MAX_DECOMPRESSED_BYTES / chunk.size) + 2) {
                g.write(chunk)
            }
        }
        val bombBytes = bombOut.toByteArray()
        assertTrue("Zip bomb should compress well under 2 MB", bombBytes.size < 200_000)
        assertThrowsIllegalArgument { SlimTileCodec.decodeGzipped(bombBytes) }
    }

    @Test
    fun slimCodecRejectsUnsortedDuplicateRecordsAndNonCanonicalOrOverflowingVarints() {
        val key = TileKey(12, 10, 20)
        // 1. Out-of-order records (wayId 20 before wayId 10)
        val unsorted = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(2) // roadCount = 2
            // Record 0: wayId=20, seg=0, flags=0, fwd=0, bwd=0, layerHint=5, pts=2, (0,0),(1,1)
            write(byteArrayOf(20, 0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            // Record 1: wayId=10 (out of order!)
            write(byteArrayOf(10, 0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(unsorted, key) }

        // 2. Duplicate (wayId=10, seg=0)
        val duplicate = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(2)
            write(byteArrayOf(10, 0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            write(byteArrayOf(10, 0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(duplicate, key) }

        // 3. Non-canonical overlong uvarint64 (wayId encoded as 0x81 0x00 instead of 0x01)
        val overlongWayId = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(1)
            write(byteArrayOf(0x81.toByte(), 0x00, 0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(overlongWayId, key) }

        // 4. Overflowing 10th byte in uvarint64 (0x02 at shift 63 overflows 64 bits)
        val overflowUvarint64 = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(1)
            repeat(9) { write(0x81) }
            write(0x02) // > 0x01 at terminal 10th byte
            write(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 5, 2, 0, 0, 2, 2))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(overflowUvarint64, key) }

        // 5. Overflowing 5th byte in uvarint32 (pointCount with 0x10 at shift 28)
        val overflowUvarint32 = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(1)
            write(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 5))
            write(byteArrayOf(0x82.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(overflowUvarint32, key) }

        // 6. Non-12 header zoom rejected even when expectedTileKey is omitted
        val nonZoom12 = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(16); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(0)
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(nonZoom12) }
    }

    @Test
    fun denseTileDecodesWellUnder50MsBudgetAnd100KbSize() {
        val key = TileKey(12, 1205, 1540)
        val roads = (1..2_500).map { i ->
            val baseX = (i * 137) % 30000
            val baseY = (i * 251) % 30000
            SlimRoadRecord(
                wayId = 100_000L + i,
                segmentIndex = 0,
                highwayClass = HighwayClass.entries[i % HighwayClass.entries.size],
                onewayMode = if (i % 3 == 0) OnewayMode.FORWARD_ONLY else OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.MUTCD_RECTANGLE,
                forwardLimit = if (i % 4 == 0) EncodedSpeedLimit.UNKNOWN else EncodedSpeedLimit.known(35, SpeedLimitUnit.MPH),
                backwardLimit = if (i % 3 == 0 || i % 4 == 0) EncodedSpeedLimit.UNKNOWN else EncodedSpeedLimit.known(35, SpeedLimitUnit.MPH),
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = listOf(
                    QuantizedPoint(baseX, baseY),
                    QuantizedPoint(baseX + 180, baseY + 95),
                    QuantizedPoint(baseX + 350, baseY + 210),
                    QuantizedPoint(baseX + 510, baseY + 280)
                )
            )
        }
        val tile = SlimTileCodec.buildTile(key, roads)
        val gz = SlimTileCodec.encodeGzipped(tile)
        assertTrue("Dense 2,500-road tile was ${gz.size} bytes (expected < 100 KB)", gz.size < 100 * 1024)

        // Warmup then measure
        repeat(3) { SlimTileCodec.decodeGzipped(gz, key) }
        val start = System.nanoTime()
        val decoded = SlimTileCodec.decodeGzipped(gz, key)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        assertEquals(2_500, decoded.roads.size)
        assertTrue(
            String.format(Locale.US, "Dense tile decode took %.2f ms (budget < 50 ms)", elapsedMs),
            elapsedMs < 50.0
        )
        // Sanity check quantization offset stays finite
        assertTrue(abs(decoded.roads.first().points.first().qx) < 40000)
    }

    @Test
    fun p2_m05_antimeridianShortEdgeProducesOnlyAdjacentEdgeColumnsAndZeroInteriorWorldTiles() {
        val lats = doubleArrayOf(0.04, 0.04)
        val lons = doubleArrayOf(179.9999, -179.9999)
        val rawWx = DoubleArray(2) { i -> TileMath.latLonToWorldMercator(lats[i], lons[i]).wx }
        val wy = DoubleArray(2) { i -> TileMath.latLonToWorldMercator(lats[i], lons[i]).wy }

        val range = TileMath.coveringTileRange(rawWx, wy, lats)
        val normalizedCols = (range.minX..range.maxX).map { TileMath.normalizeTileX(it) }.toSet()
        assertEquals("Short antimeridian edge must touch ONLY columns 4095 and 0", setOf(4095, 0), normalizedCols)

        // End-to-end ExtractBuilder check across ±180°
        val root = tempFolder.newFolder("antimeridian").toPath()
        val pbf = root.resolve("anti.osm.pbf")
        val outDir = root.resolve("built")
        TestPbfWriter.writePbf(
            pbf,
            nodes = listOf(
                TestPbfWriter.TestNode(1L, 0.04, 179.9999),
                TestPbfWriter.TestNode(2L, 0.04, -179.9999)
            ),
            ways = listOf(
                TestPbfWriter.TestWay(9001L, listOf(1L, 2L), mapOf("highway" to "primary", "maxspeed" to "80"))
            )
        )
        val metrics = ExtractBuilder().build(
            ExtractBuildConfig(pbf, outDir, "oceania-fiji", "oceania", "FJ")
        )
        assertEquals("Only 2 antimeridian tiles (x=4095 and x=0) should be emitted", 2, metrics.tileCount)
        assertTrue(Files.exists(outDir.resolve("tiles/12/4095/2047.slim.gz")))
        assertTrue(Files.exists(outDir.resolve("tiles/12/0/2047.slim.gz")))
        assertFalse("Unrelated central column x=2048 must never receive geometry", Files.exists(outDir.resolve("tiles/12/2048/2047.slim.gz")))
    }

    @Test
    fun p2_m06_m07_rejectsOversizedPayloadsIllegalDirectionalSlotsAndOverflowingCoordinateSums() {
        val key = TileKey(12, 10, 20)

        // 1. Constructor rejects illegal directional slots
        assertThrowsIllegalArgument {
            SlimRoadRecord(
                wayId = 1L,
                segmentIndex = 0,
                highwayClass = HighwayClass.PRIMARY,
                onewayMode = OnewayMode.BACKWARD_ONLY,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.known(50, SpeedLimitUnit.KMH),
                backwardLimit = EncodedSpeedLimit.UNKNOWN,
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = listOf(QuantizedPoint(100, 100), QuantizedPoint(200, 200))
            )
        }
        assertThrowsIllegalArgument {
            SlimRoadRecord(
                wayId = 2L,
                segmentIndex = 0,
                highwayClass = HighwayClass.PRIMARY,
                onewayMode = OnewayMode.FORWARD_ONLY,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.UNKNOWN,
                backwardLimit = EncodedSpeedLimit.known(50, SpeedLimitUnit.KMH),
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = listOf(QuantizedPoint(100, 100), QuantizedPoint(200, 200))
            )
        }

        // 2. Decoder rejects BACKWARD_ONLY wire record with forward=50 and backward=UNKNOWN
        val illegalBackwardWire = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(1)
            write(1) // wayId=1
            write(0); write(0) // seg=0
            write(0x80 or (OnewayMode.BACKWARD_ONLY.code shl 4) or HighwayClass.PRIMARY.code)
            write(0); write(50) // forwardLimit = 50 km/h (ILLEGAL on BACKWARD_ONLY!)
            write(0); write(0)  // backwardLimit = UNKNOWN
            write(5) // layer 0
            write(2) // pointCount=2
            write(0); write(0) // qx0=0, qy0=0
            write(2); write(2) // dx=1, dy=1
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(illegalBackwardWire, key) }

        // 3. Decoder rejects canonical delta causing 32-bit Int overflow (qx0=100, dx=Int.MAX_VALUE)
        fun writeUVarint32(out: ByteArrayOutputStream, value: Int) {
            var v = value
            while ((v and 0x7F.inv()) != 0) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v and 0x7F)
        }
        val overflowingDeltaWire = ByteArrayOutputStream().apply {
            write(SlimTileCodec.MAGIC)
            write(1); write(12); write(8); write(0)
            write(0); write(10); write(0); write(20)
            write(0); write(0); write(0); write(1)
            write(1) // wayId=1
            write(0); write(0) // seg=0
            write(0x00) // bidirectional, no limit
            write(0); write(0); write(0); write(0)
            write(5) // layer 0
            write(2) // pointCount=2
            writeUVarint32(this, ProtobufReader.zigzagEncode32(100))
            writeUVarint32(this, ProtobufReader.zigzagEncode32(100))
            writeUVarint32(this, ProtobufReader.zigzagEncode32(Int.MAX_VALUE))
            writeUVarint32(this, ProtobufReader.zigzagEncode32(0))
            repeat(64) { write(0) }
        }.toByteArray()
        assertThrowsIllegalArgument { SlimTileCodec.decodeUncompressed(overflowingDeltaWire, key) }

        // 4. Producer rejects tile exceeding 16 MiB decompressed cap (132 records x 64,000 points)
        val densePoints = List(64_000) { i -> QuantizedPoint(100 + (i and 1), 100) }
        val oversizedRoads = (1L..132L).map { wid ->
            SlimRoadRecord(
                wayId = wid,
                segmentIndex = 0,
                highwayClass = HighwayClass.RESIDENTIAL,
                onewayMode = OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.UNKNOWN,
                backwardLimit = EncodedSpeedLimit.UNKNOWN,
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = densePoints
            )
        }
        val oversizedTile = SlimTileCodec.buildTile(key, oversizedRoads)
        assertThrowsIllegalArgument { SlimTileCodec.encodeUncompressed(oversizedTile) }
        assertThrowsIllegalArgument { SlimTileCodec.encodeGzipped(oversizedTile) }

        // 5. BorderTileMerger rejects a single-source tile whose decompressed stream exceeds 16 MiB
        val root = tempFolder.newFolder("m06-single-source").toPath()
        val extDir = root.resolve("ext-oversized")
        val bombOut = ByteArrayOutputStream()
        GZIPOutputStream(bombOut).use { gz ->
            // Write valid 16-byte SLIM header followed by > 16 MiB of zeros
            gz.write(SlimTileCodec.MAGIC)
            gz.write(byteArrayOf(1, 12, 8, 0, 0, 10, 0, 20, 0, 0, 0, 0))
            val chunk = ByteArray(64 * 1024)
            repeat((SlimTileCodec.MAX_DECOMPRESSED_BYTES / chunk.size) + 2) { gz.write(chunk) }
        }
        HexUtil.writeAtomic(extDir.resolve("tiles").resolve(key.relativeTilePath), bombOut.toByteArray())
        assertThrowsIllegalArgument {
            BorderTileMerger.merge(
                listOf(BuiltExtractInput("ext-oversized", "us", extDir, null, "US")),
                root.resolve("merged")
            )
        }
    }

    @Test
    fun p2_crossModuleFrozenNonByteAlignedMultiRowBitsetMatchesExactBytes9101() {
        // 2 rows x 5 columns at z8: cx in 10..14 (width=5), cy in 20..21 (height=2) -> 10 bits = 2 bytes.
        // Select bits 0 (10,20), 4 (14,20), 7 (12,21), and 8 (13,21) -> byte0 = 0b10010001 = 0x91, byte1 = 0b00000001 = 0x01.
        val tiles = listOf(
            TileKey(12, 10 shl 4, 20 shl 4), // bit 0
            TileKey(12, 14 shl 4, 20 shl 4), // bit 4
            TileKey(12, 12 shl 4, 21 shl 4), // bit 7 (byte boundary!)
            TileKey(12, 13 shl 4, 21 shl 4)  // bit 8 (next byte!)
        )
        val bitset = CoverageBitset.fromTiles(tiles, coverageZoom = 8)
        assertEquals(10, bitset.minX)
        assertEquals(14, bitset.maxX)
        assertEquals(20, bitset.minY)
        assertEquals(21, bitset.maxY)
        val decodedBytes = Base64.getDecoder().decode(bitset.bitsetBase64)
        assertArrayEquals(byteArrayOf(0x91.toByte(), 0x01.toByte()), decodedBytes)
        assertEquals("kQE=", bitset.bitsetBase64)

        val expectedSetBits = setOf(0, 4, 7, 8)
        for (cy in 20..21) {
            for (cx in 10..14) {
                val bitIndex = (cy - 20) * 5 + (cx - 10)
                assertEquals(
                    "Mismatch at z8 ($cx,$cy) bit=$bitIndex",
                    bitIndex in expectedSetBits,
                    bitset.containsTile(cx shl 4, cy shl 4)
                )
            }
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected IllegalArgumentException, but block succeeded")
    }

    @Test
    fun p0_s2_b02_producerRejectsTilesExceedingCumulativeVertexAndDecodedMemoryAdmissionBudgets() {
        val key = TileKey(12, 100, 200)
        // 10 roads x 60,000 points = 600,000 cumulative vertices (> MAX_TOTAL_POINTS_PER_TILE = 500,000),
        // even though wire size (~1.2 MiB uncompressed, <20 KiB gzip) is well below wire byte caps!
        val pts = List(60_000) { i -> QuantizedPoint(100 + (i and 1), 100) }
        val roads = (1L..10L).map { wid ->
            SlimRoadRecord(
                wayId = wid,
                segmentIndex = 0,
                highwayClass = HighwayClass.RESIDENTIAL,
                onewayMode = OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.UNKNOWN,
                backwardLimit = EncodedSpeedLimit.UNKNOWN,
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = pts
            )
        }
        val tile = SlimTileCodec.buildTile(key, roads)
        assertThrowsIllegalArgument { SlimTileCodec.encodeUncompressed(tile) }
        assertThrowsIllegalArgument { SlimTileCodec.encodeGzipped(tile) }
    }
}
