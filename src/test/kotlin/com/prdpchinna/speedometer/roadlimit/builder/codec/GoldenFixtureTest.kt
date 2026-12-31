package com.prdpchinna.speedometer.roadlimit.builder.codec

import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.SpeedLimitUnit
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.HexUtil
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.JsonCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.file.Path

/**
 * Verifies frozen golden `SLIM v1` `.slim.gz` fixtures committed under `src/test/resources/golden/`.
 *
 * The uncompressed SLIM v1 payload SHA-256 is pinned independent of JDK/zlib
 * deflate differences, and every edge-case field is asserted verbatim.
 *
 * To regenerate fixtures intentionally after an approved format bump, run:
 *   `./gradlew test --tests "*GoldenFixtureTest*" -DregenerateGolden=true`
 */
class GoldenFixtureTest {

    private fun edgeCaseTile(): SlimTile {
        val key = TileKey(12, 655, 1583)
        val roads = listOf(
            // 1. Untagged bidirectional residential road (VIENNA_CIRCLE, layer 0)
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
                points = listOf(QuantizedPoint(4096, 4096), QuantizedPoint(5200, 4800))
            ),
            // 2. Autobahn backward-only unlimited bridge at layer +5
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
            ),
            // 3. Bidirectional asymmetric km/h road (60 fwd / 40 bwd)
            SlimRoadRecord(
                wayId = 850L,
                segmentIndex = 0,
                highwayClass = HighwayClass.PRIMARY,
                onewayMode = OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.VIENNA_CIRCLE,
                forwardLimit = EncodedSpeedLimit.known(60, SpeedLimitUnit.KMH),
                backwardLimit = EncodedSpeedLimit.known(40, SpeedLimitUnit.KMH),
                layer = 0,
                isBridge = false,
                isTunnel = false,
                points = listOf(QuantizedPoint(8000, 16000), QuantizedPoint(12000, 16500), QuantizedPoint(16000, 16000))
            ),
            // 4. Large >32-bit wayId, segmentIndex=2, MUTCD mph tunnel at layer -5, spanning 100 m seam overlap
            SlimRoadRecord(
                wayId = 12_345_678_901L,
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
            )
        )
        return SlimTileCodec.buildTile(key, roads)
    }

    private fun denseMetroTile(): SlimTile {
        val key = TileKey(12, 1205, 1540)
        val roads = (1..500).map { i ->
            val baseX = (i * 197) % 30000
            val baseY = (i * 313) % 30000
            SlimRoadRecord(
                wayId = 200_000L + i,
                segmentIndex = 0,
                highwayClass = HighwayClass.entries[i % HighwayClass.entries.size],
                onewayMode = if (i % 3 == 0) OnewayMode.FORWARD_ONLY else OnewayMode.BIDIRECTIONAL,
                signStyle = RoadSignStyle.MUTCD_RECTANGLE,
                forwardLimit = if (i % 4 == 0) EncodedSpeedLimit.UNKNOWN else EncodedSpeedLimit.known(35, SpeedLimitUnit.MPH),
                backwardLimit = if (i % 3 == 0 || i % 4 == 0) EncodedSpeedLimit.UNKNOWN else EncodedSpeedLimit.known(35, SpeedLimitUnit.MPH),
                layer = (i % 3) - 1,
                isBridge = i % 11 == 0,
                isTunnel = i % 17 == 0,
                points = listOf(
                    QuantizedPoint(baseX, baseY),
                    QuantizedPoint(baseX + 220, baseY + 115),
                    QuantizedPoint(baseX + 440, baseY + 230)
                )
            )
        }
        return SlimTileCodec.buildTile(key, roads)
    }

    @Test
    fun frozenGoldenFixturesMatchExactDecodedRecordsAndPinnedUncompressedSha256() {
        val edgeTile = edgeCaseTile()
        val denseTile = denseMetroTile()

        val regenerate = java.lang.Boolean.getBoolean("regenerateGolden")
        val goldenDir = Path.of("src", "test", "resources", "golden")
        if (regenerate) {
            writeGoldenFixtures(goldenDir, edgeTile, denseTile)
        }

        fun loadGoldenBytes(fileName: String): ByteArray {
            if (regenerate) {
                return java.nio.file.Files.readAllBytes(goldenDir.resolve(fileName))
            }
            val stream = javaClass.getResourceAsStream("/golden/$fileName")
            assertNotNull("Missing frozen resource /golden/$fileName", stream)
            return stream!!.readAllBytes()
        }

        val manifest = JsonCodec.parseObject(loadGoldenBytes("golden-manifest.json").toString(Charsets.UTF_8))

        @Suppress("UNCHECKED_CAST")
        val fixtures = manifest["fixtures"] as List<Map<String, Any?>>
        assertEquals(2, fixtures.size)

        val expectedByFile = mapOf(
            "edge-cases-12-655-1583.slim.gz" to edgeTile,
            "dense-metro-12-1205-1540.slim.gz" to denseTile
        )

        for (entry in fixtures) {
            val fileName = entry["file"] as String
            val expectedTile = expectedByFile.getValue(fileName)
            val expectedUncompressedSha = entry["uncompressedSha256"] as String
            val expectedRoadCount = (entry["roadCount"] as Number).toInt()
            val expectedTileX = (entry["tileX"] as Number).toInt()
            val expectedTileY = (entry["tileY"] as Number).toInt()

            val gzBytes = loadGoldenBytes(fileName)

            val decoded = SlimTileCodec.decodeGzipped(gzBytes, TileKey(12, expectedTileX, expectedTileY))
            assertEquals(expectedRoadCount, decoded.roads.size)
            assertEquals(expectedTile.tileKey, decoded.tileKey)
            assertEquals(expectedTile.roads, decoded.roads)
            for (c in 0 until 64) {
                assertArrayEquals("Micro-grid cell $c mismatch in $fileName", expectedTile.microGrid[c], decoded.microGrid[c])
            }

            // Re-encoding decoded tile must match pinned uncompressed SLIM v1 SHA-256 byte-for-byte
            val reencodedRaw = SlimTileCodec.encodeUncompressed(decoded)
            assertEquals(expectedUncompressedSha, HexUtil.sha256Hex(reencodedRaw))
            assertArrayEquals(SlimTileCodec.encodeUncompressed(expectedTile), reencodedRaw)
        }
    }

    private fun writeGoldenFixtures(dir: Path, edgeTile: SlimTile, denseTile: SlimTile) {
        val edgeName = "edge-cases-12-655-1583.slim.gz"
        val denseName = "dense-metro-12-1205-1540.slim.gz"

        val edgeRaw = SlimTileCodec.encodeUncompressed(edgeTile)
        val edgeGz = SlimTileCodec.encodeGzipped(edgeTile)
        val denseRaw = SlimTileCodec.encodeUncompressed(denseTile)
        val denseGz = SlimTileCodec.encodeGzipped(denseTile)

        HexUtil.writeAtomic(dir.resolve(edgeName), edgeGz)
        HexUtil.writeAtomic(dir.resolve(denseName), denseGz)

        val manifest = linkedMapOf(
            "formatVersion" to SlimTileCodec.FORMAT_VERSION,
            "note" to "Frozen SLIM v1 fixtures for decoder compatibility tests.",
            "fixtures" to listOf(
                linkedMapOf(
                    "file" to edgeName,
                    "zoom" to edgeTile.tileKey.zoom,
                    "tileX" to edgeTile.tileKey.x,
                    "tileY" to edgeTile.tileKey.y,
                    "roadCount" to edgeTile.roads.size,
                    "uncompressedBytes" to edgeRaw.size,
                    "uncompressedSha256" to HexUtil.sha256Hex(edgeRaw),
                    "compressedBytes" to edgeGz.size,
                    "compressedSha256" to HexUtil.sha256Hex(edgeGz),
                    "records" to edgeTile.roads.map { r ->
                        linkedMapOf(
                            "wayId" to r.wayId,
                            "segmentIndex" to r.segmentIndex,
                            "highwayClass" to r.highwayClass.osmTag,
                            "onewayMode" to r.onewayMode.name,
                            "signStyle" to r.signStyle.name,
                            "forwardLimitRaw" to r.forwardLimit.raw,
                            "backwardLimitRaw" to r.backwardLimit.raw,
                            "layer" to r.layer,
                            "isBridge" to r.isBridge,
                            "isTunnel" to r.isTunnel,
                            "pointCount" to r.points.size
                        )
                    }
                ),
                linkedMapOf(
                    "file" to denseName,
                    "zoom" to denseTile.tileKey.zoom,
                    "tileX" to denseTile.tileKey.x,
                    "tileY" to denseTile.tileKey.y,
                    "roadCount" to denseTile.roads.size,
                    "uncompressedBytes" to denseRaw.size,
                    "uncompressedSha256" to HexUtil.sha256Hex(denseRaw),
                    "compressedBytes" to denseGz.size,
                    "compressedSha256" to HexUtil.sha256Hex(denseGz)
                )
            )
        )
        HexUtil.writeAtomicUtf8(dir.resolve("golden-manifest.json"), JsonCodec.stringify(manifest))
    }
}
