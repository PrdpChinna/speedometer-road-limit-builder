package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.geo.PolylineClipper
import com.prdpchinna.speedometer.roadlimit.builder.geo.PolylineSimplifier
import com.prdpchinna.speedometer.roadlimit.builder.geo.TileMath
import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.QuantizedPoint
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.osm.OsmPbfReader
import com.prdpchinna.speedometer.roadlimit.builder.osm.PrimitiveNodeRefTable
import com.prdpchinna.speedometer.roadlimit.builder.osm.ResolvedRoadWay
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.UUID

data class ExtractBuildConfig(
    val pbfPath: Path,
    val outputDir: Path,
    val extractId: String,
    val regionGroup: String,
    val countryCode: String,
    val displayName: String = extractId,
    val bareNumberPolicy: BareNumberPolicy = BareNumberPolicy.QUARANTINE_MPH_REGIONS,
    val simplifyToleranceMeters: Double = PolylineSimplifier.DEFAULT_TOLERANCE_METERS,
    val overlapMeters: Double = TileMath.SEAM_OVERLAP_METERS,
    val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    val nodeTableSpillThresholdEntries: Int = PrimitiveNodeRefTable.DEFAULT_SPILL_THRESHOLD_ENTRIES
) {
    init {
        require(SAFE_ID_REGEX.matches(extractId)) {
            "Invalid extractId '$extractId' (must match ${SAFE_ID_REGEX.pattern})"
        }
        require(SAFE_ID_REGEX.matches(regionGroup)) {
            "Invalid regionGroup '$regionGroup' (must match ${SAFE_ID_REGEX.pattern})"
        }
    }

    companion object {
        private val SAFE_ID_REGEX = Regex("""^[a-z0-9][a-z0-9_-]{0,63}$""")
    }
}

/**
 * Converts a single `.osm.pbf` extract into deterministic `SLIM v1` `z12` `.slim.gz` tiles plus
 * `extract-audit.json` and `extract-meta.json`.
 *
 * Uses a lazy 128-bucket disk spill between Pass 3 way clipping and tile encoding so peak JVM heap
 * stays bounded during both the PBF node pass and the tile encode pass.
 *
 * Note: [build] resets JVM-global heap pool peak counters at entry for per-extract telemetry and
 * therefore assumes sequential (one extract at a time) execution within a single JVM process.
 */
class ExtractBuilder {

    fun build(config: ExtractBuildConfig): ExtractAuditMetrics {
        val startNs = System.nanoTime()
        resetHeapPoolPeaks()
        val absOutputDir = config.outputDir.toAbsolutePath().normalize()
        Files.createDirectories(absOutputDir)
        // Build ONLY the builder-owned `tiles/` tree into a sibling staging directory and promote
        // atomically via ownership verification so deleted tiles never survive reuse
        // while any unrelated user files in `outputDir` (e.g., notes.txt) are preserved untouched.
        val stagingTilesDir = absOutputDir.resolve(".tiles.staging-${UUID.randomUUID()}")
        val finalTilesDir = absOutputDir.resolve("tiles")
        Files.createDirectories(stagingTilesDir)

        val spillDir = Files.createTempDirectory("slim-spill-${config.extractId}-")
        val bucketFiles = Array(SPILL_BUCKETS) { idx -> spillDir.resolve("bucket-$idx.bin") }
        val bucketStreams = arrayOfNulls<DataOutputStream>(SPILL_BUCKETS)

        val auditAcc = ExtractAuditAccumulator(
            extractId = config.extractId,
            regionGroup = config.regionGroup,
            countryCode = config.countryCode,
            displayName = config.displayName,
            bareNumberPolicy = config.bareNumberPolicy
        )

        val reader = OsmPbfReader(
            threads = config.threads,
            nodeTableSpillThresholdEntries = config.nodeTableSpillThresholdEntries
        )
        try {
            val scanSummary = reader.streamDrivableWays(
                pbfPath = config.pbfPath,
                countryCode = config.countryCode,
                bareNumberPolicy = config.bareNumberPolicy
            ) { way ->
                processWayIntoBuckets(way, config, auditAcc, bucketFiles, bucketStreams)
            }

            // Flush & close opened spill buckets before reading them one bucket at a time
            for (i in bucketStreams.indices) {
                bucketStreams[i]?.let { stream ->
                    stream.flush()
                    stream.close()
                    bucketStreams[i] = null
                }
            }

            var tileCount = 0
            var totalTileBytes = 0L
            var totalRoadSegments = 0L

            for (bucketIdx in 0 until SPILL_BUCKETS) {
                val bucketFile = bucketFiles[bucketIdx]
                if (!Files.exists(bucketFile) || Files.size(bucketFile) == 0L) continue

                val byTile = readSpillBucket(bucketFile)
                for ((tileKey, roads) in byTile.entries.sortedBy { it.key }) {
                    val tile = SlimTileCodec.buildTile(tileKey, roads)
                    val gzBytes = SlimTileCodec.encodeGzipped(tile)
                    val outPath = stagingTilesDir.resolve(tileKey.relativeTilePath)
                    HexUtil.writeAtomic(outPath, gzBytes)
                    tileCount++
                    totalTileBytes += gzBytes.size.toLong()
                    totalRoadSegments += roads.size.toLong()
                }
                Files.deleteIfExists(bucketFile)
            }

            val metrics = auditAcc.build(
                totalWaysSeen = scanSummary.totalWaysSeen,
                includedWays = scanSummary.includedWays,
                excludedByReason = scanSummary.excludedByReason,
                missingNodeRefsDropped = scanSummary.missingNodeRefsDropped,
                uniqueRoadNodes = scanSummary.uniqueRoadNodes,
                tileCount = tileCount,
                totalTileBytes = totalTileBytes,
                totalRoadSegments = totalRoadSegments
            )

            HexUtil.replaceOwnedDirectoryFromStaging(
                stagingDir = stagingTilesDir,
                targetDir = finalTilesDir,
                ownerKind = "extract-tiles",
                isOwnedRelativePath = { rel ->
                    ManifestBuilder.isValidCanonicalTilePath(rel.toString().replace('\\', '/'))
                }
            )
            AuditReporter.writeExtractAuditJson(absOutputDir.resolve(AUDIT_FILENAME), metrics)
            HexUtil.writeAtomicUtf8(
                absOutputDir.resolve(META_FILENAME),
                JsonCodec.stringify(
                    linkedMapOf(
                        "extractId" to config.extractId,
                        "regionGroup" to config.regionGroup,
                        "countryCode" to config.countryCode,
                        "displayName" to config.displayName,
                        "tileCount" to tileCount
                    )
                )
            )
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            val heap = captureHeapSnapshot()
            val maxHeapStr = heap.maxHeapMb?.let { String.format(Locale.US, "%.1fMiB", it) } ?: "undefined"
            println(
                String.format(
                    Locale.US,
                    "[extract-telemetry] %s: elapsed=%.2fs %s=%.1fMiB usedHeap=%.1fMiB committed=%.1fMiB maxHeap=%s nodes=%d tiles=%d segments=%d",
                    config.extractId,
                    elapsedSec,
                    heap.poolPeakLabel,
                    heap.poolPeakMb,
                    heap.usedHeapMb,
                    heap.committedHeapMb,
                    maxHeapStr,
                    scanSummary.uniqueRoadNodes,
                    tileCount,
                    totalRoadSegments
                )
            )
            return metrics
        } finally {
            for (stream in bucketStreams) {
                if (stream != null) runCatching { stream.close() }
            }
            bucketFiles.forEach { runCatching { Files.deleteIfExists(it) } }
            runCatching { Files.deleteIfExists(spillDir) }
            if (Files.exists(stagingTilesDir)) {
                runCatching { HexUtil.deleteRecursively(stagingTilesDir) }
            }
        }
    }

    private fun processWayIntoBuckets(
        way: ResolvedRoadWay,
        config: ExtractBuildConfig,
        auditAcc: ExtractAuditAccumulator,
        bucketFiles: Array<Path>,
        bucketStreams: Array<DataOutputStream?>
    ) {
        if (way.runs.isEmpty()) return

        var lengthMeters = 0.0
        for (run in way.runs) {
            if (run.lats.size >= 2) {
                lengthMeters += TileMath.polylineLengthMeters(run.lats, run.lons)
            }
        }
        val tags = way.tags
        auditAcc.recordWay(
            wayId = way.wayId,
            highwayClass = tags.highwayClass,
            hasExplicitLimit = tags.hasExplicitLimit,
            isUnlimited = tags.forwardLimit.isUnlimited || tags.backwardLimit.isUnlimited,
            lengthMeters = lengthMeters,
            bareHits = tags.bareNumberHits,
            isServiceGeometry = tags.isServiceGeometry
        )

        // Track next segmentIndex per normalized (tileX, tileY) across all resolved runs
        // and any wrapped antimeridian passes so (wayId, segmentIndex) is always unique.
        val segIdxByTile = HashMap<Long, Int>(4)

        for (run in way.runs) {
            val n = run.lats.size
            if (n < 2) continue

            val rawWx = DoubleArray(n)
            val wy = DoubleArray(n)
            for (i in 0 until n) {
                val wm = TileMath.latLonToWorldMercator(run.lats[i], run.lons[i], SlimTile.DEFAULT_ZOOM)
                rawWx[i] = wm.wx
                wy[i] = wm.wy
            }
            val wx = TileMath.unwrapWorldMercatorX(rawWx, SlimTile.DEFAULT_ZOOM)

            val range = TileMath.coveringTileRange(
                wx = wx,
                wy = wy,
                lats = run.lats,
                overlapMeters = config.overlapMeters,
                zoom = SlimTile.DEFAULT_ZOOM
            )

            for (rawTx in range.minX..range.maxX) {
                val normalizedTx = TileMath.normalizeTileX(rawTx, SlimTile.DEFAULT_ZOOM)
                for (ty in range.minY..range.maxY) {
                    val centerLat = TileMath.tileCenterLat(ty, SlimTile.DEFAULT_ZOOM)
                    val tileMeters = TileMath.tileMetersAtLat(centerLat, SlimTile.DEFAULT_ZOOM)
                    val margin = TileMath.overlapTileUnits(centerLat, config.overlapMeters, SlimTile.DEFAULT_ZOOM)

                    val clippedParts = PolylineClipper.clipToExpandedTile(
                        worldX = wx,
                        worldY = wy,
                        isJunction = run.isJunction,
                        tileX = rawTx,
                        tileY = ty,
                        margin = margin
                    )
                    if (clippedParts.isEmpty()) continue

                    val bucketId = ((normalizedTx * 31) + ty) and (SPILL_BUCKETS - 1)
                    val out = bucketStreams[bucketId] ?: DataOutputStream(
                        BufferedOutputStream(Files.newOutputStream(bucketFiles[bucketId]), 16 * 1024)
                    ).also { bucketStreams[bucketId] = it }

                    val tilePacked = (normalizedTx.toLong() shl 16) or (ty.toLong() and 0xFFFFL)
                    var segIdx = segIdxByTile[tilePacked] ?: 0
                    for (part in clippedParts) {
                        val quantized = PolylineSimplifier.simplifyAndQuantize(
                            vertices = part,
                            tileMeters = tileMeters,
                            toleranceMeters = config.simplifyToleranceMeters
                        )
                        if (quantized.size < 2) continue
                        if (segIdx > 0xFFFF) break

                        val record = SlimRoadRecord(
                            wayId = way.wayId,
                            segmentIndex = segIdx,
                            highwayClass = tags.highwayClass,
                            onewayMode = tags.onewayMode,
                            signStyle = tags.signStyle,
                            forwardLimit = tags.forwardLimit,
                            backwardLimit = tags.backwardLimit,
                            layer = tags.layer,
                            isBridge = tags.isBridge,
                            isTunnel = tags.isTunnel,
                            points = quantized
                        )
                        writeSpillRecord(out, normalizedTx, ty, record)
                        segIdx++
                    }
                    segIdxByTile[tilePacked] = segIdx
                }
            }
        }
    }

    private fun writeSpillRecord(out: DataOutputStream, tileX: Int, tileY: Int, record: SlimRoadRecord) {
        out.writeShort(tileX)
        out.writeShort(tileY)
        out.writeLong(record.wayId)
        out.writeShort(record.segmentIndex)
        out.writeByte(record.packFlagsByte())
        out.writeShort(record.forwardLimit.raw)
        out.writeShort(record.backwardLimit.raw)
        out.writeByte(record.packLayerHintByte())
        out.writeInt(record.points.size)
        for (p in record.points) {
            out.writeInt(p.qx)
            out.writeInt(p.qy)
        }
    }

    private fun readSpillBucket(bucketFile: Path): Map<TileKey, MutableList<SlimRoadRecord>> {
        val byTile = HashMap<TileKey, MutableList<SlimRoadRecord>>()
        DataInputStream(BufferedInputStream(Files.newInputStream(bucketFile), 64 * 1024)).use { input ->
            while (true) {
                val tx = try {
                    input.readUnsignedShort()
                } catch (_: EOFException) {
                    break
                }
                val ty = input.readUnsignedShort()
                val wayId = input.readLong()
                val segIdx = input.readUnsignedShort()
                val flags = input.readUnsignedByte()
                val fwdRaw = input.readUnsignedShort()
                val bwdRaw = input.readUnsignedShort()
                val layerHint = input.readUnsignedByte()
                val ptCount = input.readInt()
                val pts = ArrayList<QuantizedPoint>(ptCount)
                repeat(ptCount) {
                    pts += QuantizedPoint(input.readInt(), input.readInt())
                }

                val key = TileKey(SlimTile.DEFAULT_ZOOM, tx, ty)
                val record = SlimRoadRecord(
                    wayId = wayId,
                    segmentIndex = segIdx,
                    highwayClass = HighwayClass.fromCode(flags and 0x0F),
                    onewayMode = OnewayMode.fromCode((flags ushr 4) and 0x03),
                    signStyle = RoadSignStyle.fromCode((flags ushr 6) and 0x01),
                    forwardLimit = EncodedSpeedLimit.fromRaw(fwdRaw),
                    backwardLimit = EncodedSpeedLimit.fromRaw(bwdRaw),
                    layer = (layerHint and 0x0F) + SlimRoadRecord.MIN_LAYER,
                    isBridge = (layerHint and SlimRoadRecord.BRIDGE_BIT) != 0,
                    isTunnel = (layerHint and SlimRoadRecord.TUNNEL_BIT) != 0,
                    points = pts
                )
                byTile.getOrPut(key) { ArrayList() }.add(record)
            }
        }
        return byTile
    }

    private data class HeapSnapshot(
        val poolPeakLabel: String,
        val poolPeakMb: Double,
        val usedHeapMb: Double,
        val committedHeapMb: Double,
        val maxHeapMb: Double?
    )

    private fun resetHeapPoolPeaks() {
        for (pool in ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.type == java.lang.management.MemoryType.HEAP) {
                runCatching { pool.resetPeakUsage() }
            }
        }
    }

    private fun captureHeapSnapshot(): HeapSnapshot {
        val mib = 1024.0 * 1024.0
        val heapUsage = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        val heapPools = ManagementFactory.getMemoryPoolMXBeans()
            .filter { it.type == java.lang.management.MemoryType.HEAP }
        // Prefer the Old/Tenured pool peak (avoids double-counting non-simultaneous Eden + Old Gen peaks).
        // If the active GC does not expose an Old/Tenured pool name, label the fallback honestly.
        val oldGenPool = heapPools.firstOrNull {
            val n = it.name.lowercase(Locale.ROOT)
            "old" in n || "tenured" in n
        }
        val (peakLabel, peakBytes) = if (oldGenPool != null) {
            "oldGenPeak" to (oldGenPool.peakUsage?.used?.coerceAtLeast(0L) ?: 0L)
        } else {
            val fallbackBytes = heapPools.maxOfOrNull { it.peakUsage?.used?.coerceAtLeast(0L) ?: 0L }
                ?: heapUsage.used.coerceAtLeast(0L)
            "maxPoolPeak" to fallbackBytes
        }
        return HeapSnapshot(
            poolPeakLabel = peakLabel,
            poolPeakMb = peakBytes / mib,
            usedHeapMb = heapUsage.used.coerceAtLeast(0L) / mib,
            committedHeapMb = heapUsage.committed.coerceAtLeast(0L) / mib,
            maxHeapMb = heapUsage.max.takeIf { it >= 0L }?.let { it / mib }
        )
    }

    companion object {
        private const val SPILL_BUCKETS = 128 // power of 2
        const val AUDIT_FILENAME = "extract-audit.json"
        const val META_FILENAME = "extract-meta.json"
    }
}
