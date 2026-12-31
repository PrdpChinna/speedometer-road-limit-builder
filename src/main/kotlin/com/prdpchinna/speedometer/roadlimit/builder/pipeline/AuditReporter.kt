package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.geo.TileMath
import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import com.prdpchinna.speedometer.roadlimit.builder.osm.BareNumberHit
import com.prdpchinna.speedometer.roadlimit.builder.osm.WayExclusionReason
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.ceil

data class HighwayCoverageStats(
    val wayCount: Long = 0L,
    val taggedWayCount: Long = 0L,
    val unlimitedWayCount: Long = 0L,
    val totalMeters: Double = 0.0,
    val taggedMeters: Double = 0.0
) {
    val taggedLengthPercent: Double
        get() = if (totalMeters > 0.0) (taggedMeters / totalMeters) * 100.0 else 0.0

    operator fun plus(other: HighwayCoverageStats): HighwayCoverageStats = HighwayCoverageStats(
        wayCount = wayCount + other.wayCount,
        taggedWayCount = taggedWayCount + other.taggedWayCount,
        unlimitedWayCount = unlimitedWayCount + other.unlimitedWayCount,
        totalMeters = totalMeters + other.totalMeters,
        taggedMeters = taggedMeters + other.taggedMeters
    )
}

data class BareNumberSample(
    val wayId: Long,
    val tagKey: String,
    val rawValue: String,
    val highwayClass: String,
    val quarantined: Boolean
)

data class BareNumberAudit(
    val totalOccurrences: Long = 0L,
    val quarantinedOccurrences: Long = 0L,
    val affectedMeters: Double = 0.0,
    val valueCounts: Map<String, Long> = emptyMap(),
    val samples: List<BareNumberSample> = emptyList()
) {
    fun merge(other: BareNumberAudit, maxSamples: Int = 25): BareNumberAudit {
        val mergedCounts = LinkedHashMap<String, Long>(valueCounts)
        for ((k, v) in other.valueCounts) {
            mergedCounts[k] = (mergedCounts[k] ?: 0L) + v
        }
        val mergedSamples = (samples + other.samples).take(maxSamples)
        return BareNumberAudit(
            totalOccurrences = totalOccurrences + other.totalOccurrences,
            quarantinedOccurrences = quarantinedOccurrences + other.quarantinedOccurrences,
            affectedMeters = affectedMeters + other.affectedMeters,
            valueCounts = mergedCounts.entries.sortedByDescending { it.value }.associate { it.key to it.value },
            samples = mergedSamples
        )
    }
}

data class ExtractAuditMetrics(
    val extractId: String,
    val regionGroup: String,
    val countryCode: String,
    val displayName: String,
    val bareNumberPolicy: BareNumberPolicy,
    val totalWaysSeen: Long,
    val includedWays: Long,
    val excludedByReason: Map<WayExclusionReason, Long>,
    val missingNodeRefsDropped: Long,
    val uniqueRoadNodes: Int,
    val tileCount: Int,
    val totalTileBytes: Long,
    val totalRoadSegments: Long,
    val coverageByHighway: Map<HighwayClass, HighwayCoverageStats>,
    val bareNumberAudit: BareNumberAudit,
    val serviceGeometryWayCount: Long = 0L,
    val serviceGeometryMeters: Double = 0.0
) {
    fun tier1CorridorCoverage(): HighwayCoverageStats {
        var acc = HighwayCoverageStats()
        for ((hw, stats) in coverageByHighway) {
            if (hw.isTier1Corridor) acc += stats
        }
        return acc
    }

    fun allRoadsCoverage(): HighwayCoverageStats {
        var acc = HighwayCoverageStats()
        for (stats in coverageByHighway.values) acc += stats
        return acc
    }
}

data class TileSizeEntry(
    val tileKey: TileKey,
    val compressedBytes: Long,
    val roadCount: Int
)

data class DecodeBenchmarkStats(
    val tilesTested: Int,
    val p50Ms: Double,
    val p95Ms: Double,
    val maxMs: Double
)

data class DenseMetroSpec(
    val id: String,
    val displayName: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
) {
    fun containsTile(tileKey: TileKey): Boolean {
        val nw = TileMath.latLonToTileKey(maxLat, minLon, tileKey.zoom)
        val se = TileMath.latLonToTileKey(minLat, maxLon, tileKey.zoom)
        val minX = minOf(nw.x, se.x)
        val maxX = maxOf(nw.x, se.x)
        val minY = minOf(nw.y, se.y)
        val maxY = maxOf(nw.y, se.y)
        return tileKey.x in minX..maxX && tileKey.y in minY..maxY
    }
}

data class DenseMetroTileStats(
    val id: String,
    val displayName: String,
    val tileCount: Int,
    val p50Kb: Double,
    val p90Kb: Double,
    val p95Kb: Double,
    val maxKb: Double
)

data class ReleaseTileStats(
    val tileCount: Int,
    val totalCompressedBytes: Long,
    val totalRoadSegments: Long,
    val averageBytesPerSegment: Double,
    val p50Kb: Double,
    val p90Kb: Double,
    val p95Kb: Double,
    val p99Kb: Double,
    val maxKb: Double,
    val topLargestTiles: List<TileSizeEntry>,
    val decodeBenchmark: DecodeBenchmarkStats? = null,
    val denseMetroStats: List<DenseMetroTileStats> = emptyList()
)

data class ReleaseAuditReport(
    val release: String,
    val generatedAtUtc: String,
    val extracts: List<ExtractAuditMetrics>,
    val tileStats: ReleaseTileStats
)

/**
 * Mutable accumulator used while streaming ways inside [ExtractBuilder].
 */
internal class ExtractAuditAccumulator(
    private val extractId: String,
    private val regionGroup: String,
    private val countryCode: String,
    private val displayName: String,
    private val bareNumberPolicy: BareNumberPolicy
) {
    private val coverage = HashMap<HighwayClass, MutableCoverage>()
    private var serviceGeometryWayCount = 0L
    private var serviceGeometryMeters = 0.0
    private var bareTotal = 0L
    private var bareQuarantined = 0L
    private var bareMeters = 0.0
    private val bareValueCounts = HashMap<String, Long>()
    private val bareSamples = ArrayList<BareNumberSample>(25)

    fun recordWay(
        wayId: Long,
        highwayClass: HighwayClass,
        hasExplicitLimit: Boolean,
        isUnlimited: Boolean,
        lengthMeters: Double,
        bareHits: List<BareNumberHit>,
        isServiceGeometry: Boolean = false
    ) {
        if (isServiceGeometry) {
            serviceGeometryWayCount++
            serviceGeometryMeters += lengthMeters
            return
        }
        val bucket = coverage.getOrPut(highwayClass) { MutableCoverage() }
        bucket.wayCount++
        bucket.totalMeters += lengthMeters
        if (hasExplicitLimit) {
            bucket.taggedWayCount++
            bucket.taggedMeters += lengthMeters
        }
        if (isUnlimited) {
            bucket.unlimitedWayCount++
        }
        if (bareHits.isNotEmpty()) {
            bareMeters += lengthMeters
            for (hit in bareHits) {
                bareTotal++
                if (hit.quarantined) bareQuarantined++
                bareValueCounts[hit.rawValue] = (bareValueCounts[hit.rawValue] ?: 0L) + 1L
                if (bareSamples.size < 25) {
                    bareSamples += BareNumberSample(
                        wayId = wayId,
                        tagKey = hit.tagKey,
                        rawValue = hit.rawValue,
                        highwayClass = hit.highwayClass.osmTag,
                        quarantined = hit.quarantined
                    )
                }
            }
        }
    }

    fun build(
        totalWaysSeen: Long,
        includedWays: Long,
        excludedByReason: Map<WayExclusionReason, Long>,
        missingNodeRefsDropped: Long,
        uniqueRoadNodes: Int,
        tileCount: Int,
        totalTileBytes: Long,
        totalRoadSegments: Long
    ): ExtractAuditMetrics {
        val covMap = linkedMapOf<HighwayClass, HighwayCoverageStats>()
        for (hw in HighwayClass.entries) {
            val m = coverage[hw]
            if (m != null && m.wayCount > 0L) {
                covMap[hw] = HighwayCoverageStats(
                    wayCount = m.wayCount,
                    taggedWayCount = m.taggedWayCount,
                    unlimitedWayCount = m.unlimitedWayCount,
                    totalMeters = m.totalMeters,
                    taggedMeters = m.taggedMeters
                )
            }
        }
        val sortedBareCounts = bareValueCounts.entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }

        return ExtractAuditMetrics(
            extractId = extractId,
            regionGroup = regionGroup,
            countryCode = countryCode,
            displayName = displayName,
            bareNumberPolicy = bareNumberPolicy,
            totalWaysSeen = totalWaysSeen,
            includedWays = includedWays,
            excludedByReason = excludedByReason,
            missingNodeRefsDropped = missingNodeRefsDropped,
            uniqueRoadNodes = uniqueRoadNodes,
            tileCount = tileCount,
            totalTileBytes = totalTileBytes,
            totalRoadSegments = totalRoadSegments,
            coverageByHighway = covMap,
            bareNumberAudit = BareNumberAudit(
                totalOccurrences = bareTotal,
                quarantinedOccurrences = bareQuarantined,
                affectedMeters = bareMeters,
                valueCounts = sortedBareCounts,
                samples = bareSamples.toList()
            ),
            serviceGeometryWayCount = serviceGeometryWayCount,
            serviceGeometryMeters = serviceGeometryMeters
        )
    }

    private class MutableCoverage {
        var wayCount = 0L
        var taggedWayCount = 0L
        var unlimitedWayCount = 0L
        var totalMeters = 0.0
        var taggedMeters = 0.0
    }
}

object AuditReporter {

    /** Dense-metro z12 p95 ceiling. */
    const val PHASE0_P95_TILE_KB_BUDGET: Double = 175.0
    const val DENSE_METRO_P95_WARN_KB: Double = 165.0
    const val PHASE0_TIER1_COVERAGE_PCT_GATE: Double = 75.0
    const val PHASE0_P95_DECODE_MS_BUDGET: Double = 50.0
    const val CANONICAL_AUDIT_GENERATED_AT = "canonical"

    /**
     * Measure dense urban tiles independently of the global distribution.
     */
    val DENSE_METRO_SPECS: List<DenseMetroSpec> = listOf(
        DenseMetroSpec("london", "London (Greater London)", 51.28, -0.51, 51.69, 0.33),
        DenseMetroSpec("dfw", "Dallas-Fort Worth Core", 32.60, -97.45, 33.05, -96.55),
        DenseMetroSpec("houston", "Houston Core", 29.55, -95.75, 29.98, -95.10),
        DenseMetroSpec("sydney", "Sydney Metro", -34.05, 150.85, -33.65, 151.35),
        DenseMetroSpec("melbourne", "Melbourne Metro", -38.05, 144.75, -37.65, 145.30)
    )

    fun computeTileStats(
        tiles: List<TileSizeEntry>,
        tileFileResolver: ((TileKey) -> Path)? = null,
        benchmarkTopN: Int = 0
    ): ReleaseTileStats {
        if (tiles.isEmpty()) {
            return ReleaseTileStats(0, 0L, 0L, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, emptyList(), null, emptyList())
        }
        val sortedSizes = tiles.map { it.compressedBytes }.sorted()
        val totalBytes = sortedSizes.sum()
        val totalSegments = tiles.sumOf { it.roadCount.toLong() }
        val avgBytesPerSeg = if (totalSegments > 0L) totalBytes.toDouble() / totalSegments.toDouble() else 0.0
        val topLargest = tiles.sortedWith(
            compareByDescending<TileSizeEntry> { it.compressedBytes }.thenBy { it.tileKey }
        ).take(10)

        val denseMetroStats = computeDenseMetroStats(tiles)

        val benchmark = if (benchmarkTopN > 0 && tileFileResolver != null) {
            benchmarkDecode(tiles.sortedByDescending { it.compressedBytes }.take(benchmarkTopN), tileFileResolver)
        } else {
            null
        }

        return ReleaseTileStats(
            tileCount = tiles.size,
            totalCompressedBytes = totalBytes,
            totalRoadSegments = totalSegments,
            averageBytesPerSegment = avgBytesPerSeg,
            p50Kb = percentile(sortedSizes, 0.50) / 1024.0,
            p90Kb = percentile(sortedSizes, 0.90) / 1024.0,
            p95Kb = percentile(sortedSizes, 0.95) / 1024.0,
            p99Kb = percentile(sortedSizes, 0.99) / 1024.0,
            maxKb = sortedSizes.last() / 1024.0,
            topLargestTiles = topLargest,
            decodeBenchmark = benchmark,
            denseMetroStats = denseMetroStats
        )
    }

    fun computeDenseMetroStats(tiles: List<TileSizeEntry>): List<DenseMetroTileStats> {
        val result = ArrayList<DenseMetroTileStats>()
        for (spec in DENSE_METRO_SPECS) {
            val metroSizes = tiles.filter { spec.containsTile(it.tileKey) }
                .map { it.compressedBytes }
                .sorted()
            if (metroSizes.isEmpty()) continue
            result += DenseMetroTileStats(
                id = spec.id,
                displayName = spec.displayName,
                tileCount = metroSizes.size,
                p50Kb = percentile(metroSizes, 0.50) / 1024.0,
                p90Kb = percentile(metroSizes, 0.90) / 1024.0,
                p95Kb = percentile(metroSizes, 0.95) / 1024.0,
                maxKb = metroSizes.last() / 1024.0
            )
        }
        return result
    }

    private fun benchmarkDecode(
        entries: List<TileSizeEntry>,
        resolver: (TileKey) -> Path
    ): DecodeBenchmarkStats? {
        if (entries.isEmpty()) return null
        val payloads = entries.map { it.tileKey to Files.readAllBytes(resolver(it.tileKey)) }
        // Warmup JIT
        repeat(2) {
            for ((key, bytes) in payloads) {
                SlimTileCodec.decodeGzipped(bytes, key)
            }
        }
        val durationsMs = ArrayList<Double>(payloads.size)
        for ((key, bytes) in payloads) {
            val start = System.nanoTime()
            SlimTileCodec.decodeGzipped(bytes, key)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
            durationsMs += elapsedMs
        }
        durationsMs.sort()
        return DecodeBenchmarkStats(
            tilesTested = durationsMs.size,
            p50Ms = percentileDouble(durationsMs, 0.50),
            p95Ms = percentileDouble(durationsMs, 0.95),
            maxMs = durationsMs.last()
        )
    }

    fun writeExtractAuditJson(target: Path, metrics: ExtractAuditMetrics) {
        HexUtil.writeAtomicUtf8(target, JsonCodec.stringify(extractMetricsToMap(metrics)))
    }

    fun readExtractAuditJson(path: Path): ExtractAuditMetrics =
        parseExtractAuditMap(JsonCodec.parseObject(Files.readString(path, Charsets.UTF_8)))

    @Suppress("UNCHECKED_CAST")
    private fun parseExtractAuditMap(root: Map<String, Any?>): ExtractAuditMetrics {
        val excludedMap = LinkedHashMap<WayExclusionReason, Long>()
        val rawExcluded = root["excludedByReason"] as? Map<String, Any?> ?: emptyMap()
        for ((k, v) in rawExcluded) {
            val reason = WayExclusionReason.valueOf(k)
            excludedMap[reason] = (v as Number).toLong()
        }

        val coverageMap = LinkedHashMap<HighwayClass, HighwayCoverageStats>()
        val rawCov = root["coverageByHighway"] as? Map<String, Any?> ?: emptyMap()
        for ((k, v) in rawCov) {
            val hw = HighwayClass.fromOsmTag(k) ?: continue
            val m = v as Map<String, Any?>
            val wayCount = requireNonNegativeLong(m["wayCount"], "coverageByHighway[$k].wayCount")
            val taggedWayCount = requireNonNegativeLong(m["taggedWayCount"], "coverageByHighway[$k].taggedWayCount")
            val unlimitedWayCount = requireNonNegativeLong(m["unlimitedWayCount"], "coverageByHighway[$k].unlimitedWayCount")
            val totalMeters = requireNonNegativeFiniteDouble(m["totalMeters"], "coverageByHighway[$k].totalMeters")
            val taggedMeters = requireNonNegativeFiniteDouble(m["taggedMeters"], "coverageByHighway[$k].taggedMeters")
            require(taggedWayCount <= wayCount) {
                "Inconsistent audit coverageByHighway[$k]: taggedWayCount ($taggedWayCount) > wayCount ($wayCount)"
            }
            require(unlimitedWayCount <= wayCount) {
                "Inconsistent audit coverageByHighway[$k]: unlimitedWayCount ($unlimitedWayCount) > wayCount ($wayCount)"
            }
            require(taggedMeters <= totalMeters + 1e-2) {
                "Inconsistent audit coverageByHighway[$k]: taggedMeters ($taggedMeters) > totalMeters ($totalMeters)"
            }
            coverageMap[hw] = HighwayCoverageStats(
                wayCount = wayCount,
                taggedWayCount = taggedWayCount,
                unlimitedWayCount = unlimitedWayCount,
                totalMeters = totalMeters,
                taggedMeters = taggedMeters
            )
        }

        val rawBare = root["bareNumberAudit"] as? Map<String, Any?> ?: emptyMap()
        val bareCounts = LinkedHashMap<String, Long>()
        for ((k, v) in (rawBare["valueCounts"] as? Map<String, Any?> ?: emptyMap())) {
            bareCounts[k] = requireNonNegativeLong(v, "bareNumberAudit.valueCounts[$k]")
        }
        val bareSamples = (rawBare["samples"] as? List<Map<String, Any?>> ?: emptyList()).map { s ->
            BareNumberSample(
                wayId = (s["wayId"] as Number).toLong(),
                tagKey = s["tagKey"] as String,
                rawValue = s["rawValue"] as String,
                highwayClass = s["highwayClass"] as String,
                quarantined = s["quarantined"] as Boolean
            )
        }

        val totalWaysSeen = requireNonNegativeLong(root["totalWaysSeen"], "totalWaysSeen")
        val includedWays = requireNonNegativeLong(root["includedWays"], "includedWays")
        require(includedWays <= totalWaysSeen) {
            "Inconsistent extract audit: includedWays ($includedWays) > totalWaysSeen ($totalWaysSeen)"
        }
        return ExtractAuditMetrics(
            extractId = (root["extractId"] as String).also { require(it.isNotBlank()) { "Blank extractId" } },
            regionGroup = (root["regionGroup"] as String).also { require(it.isNotBlank()) { "Blank regionGroup" } },
            countryCode = (root["countryCode"] as String).also { require(it.isNotBlank()) { "Blank countryCode" } },
            displayName = root["displayName"] as String,
            bareNumberPolicy = BareNumberPolicy.valueOf(root["bareNumberPolicy"] as String),
            totalWaysSeen = totalWaysSeen,
            includedWays = includedWays,
            excludedByReason = excludedMap,
            missingNodeRefsDropped = requireNonNegativeLong(root["missingNodeRefsDropped"], "missingNodeRefsDropped"),
            uniqueRoadNodes = requireNonNegativeInt(root["uniqueRoadNodes"], "uniqueRoadNodes"),
            tileCount = requireNonNegativeInt(root["tileCount"], "tileCount"),
            totalTileBytes = requireNonNegativeLong(root["totalTileBytes"], "totalTileBytes"),
            totalRoadSegments = requireNonNegativeLong(root["totalRoadSegments"], "totalRoadSegments"),
            coverageByHighway = coverageMap,
            bareNumberAudit = BareNumberAudit(
                totalOccurrences = (rawBare["totalOccurrences"] as? Number)?.toLong()?.also { require(it >= 0L) } ?: 0L,
                quarantinedOccurrences = (rawBare["quarantinedOccurrences"] as? Number)?.toLong()?.also { require(it >= 0L) } ?: 0L,
                affectedMeters = (rawBare["affectedMeters"] as? Number)?.toDouble()?.also { require(it.isFinite() && it >= 0.0) } ?: 0.0,
                valueCounts = bareCounts,
                samples = bareSamples
            ),
            serviceGeometryWayCount = (root["serviceGeometryWayCount"] as? Number)?.toLong()?.also { require(it >= 0L) } ?: 0L,
            serviceGeometryMeters = (root["serviceGeometryMeters"] as? Number)?.toDouble()?.also { require(it.isFinite() && it >= 0.0) } ?: 0.0
        )
    }

    fun readReleaseAuditJson(path: Path): ReleaseAuditReport =
        parseReleaseAuditJson(Files.readString(path, Charsets.UTF_8))

    @Suppress("UNCHECKED_CAST")
    fun parseReleaseAuditJson(json: String): ReleaseAuditReport {
        val root = JsonCodec.parseObject(json)
        val release = ManifestBuildConfig.validateReleaseTag((root["release"] as? String).orEmpty())
        val generatedAtUtc = (root["generatedAtUtc"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Release audit JSON missing 'generatedAtUtc'")
        val ts = root["tileStats"] as? Map<String, Any?>
            ?: throw IllegalArgumentException("Release audit JSON missing 'tileStats'")
        val topLargest = (ts["topLargestTiles"] as? List<Map<String, Any?>> ?: emptyList()).map { t ->
            val relTilePath = t["tile"] as String
            TileSizeEntry(
                tileKey = parseRelativeTilePath(relTilePath),
                compressedBytes = (t["compressedBytes"] as Number).toLong(),
                roadCount = (t["roadCount"] as Number).toInt()
            )
        }
        val rawBench = ts["decodeBenchmark"] as? Map<String, Any?>
        val decodeBench = rawBench?.let { b ->
            DecodeBenchmarkStats(
                tilesTested = (b["tilesTested"] as Number).toInt(),
                p50Ms = (b["p50Ms"] as Number).toDouble(),
                p95Ms = (b["p95Ms"] as Number).toDouble(),
                maxMs = (b["maxMs"] as Number).toDouble()
            )
        }
        val rawMetros = ts["denseMetroStats"] as? List<Map<String, Any?>> ?: emptyList()
        val denseMetroStats = rawMetros.map { m ->
            DenseMetroTileStats(
                id = (m["id"] as String).also { require(it.isNotBlank()) { "Blank denseMetroStats id" } },
                displayName = m["displayName"] as String,
                tileCount = requireNonNegativeInt(m["tileCount"], "denseMetroStats.tileCount"),
                p50Kb = requireNonNegativeFiniteDouble(m["p50Kb"], "denseMetroStats.p50Kb"),
                p90Kb = requireNonNegativeFiniteDouble(m["p90Kb"], "denseMetroStats.p90Kb"),
                p95Kb = requireNonNegativeFiniteDouble(m["p95Kb"], "denseMetroStats.p95Kb"),
                maxKb = requireNonNegativeFiniteDouble(m["maxKb"], "denseMetroStats.maxKb")
            )
        }
        val tileStats = ReleaseTileStats(
            tileCount = requireNonNegativeInt(ts["tileCount"], "tileStats.tileCount"),
            totalCompressedBytes = requireNonNegativeLong(ts["totalCompressedBytes"], "tileStats.totalCompressedBytes"),
            totalRoadSegments = requireNonNegativeLong(ts["totalRoadSegments"], "tileStats.totalRoadSegments"),
            averageBytesPerSegment = requireNonNegativeFiniteDouble(ts["averageBytesPerSegment"], "tileStats.averageBytesPerSegment"),
            p50Kb = requireNonNegativeFiniteDouble(ts["p50Kb"], "tileStats.p50Kb"),
            p90Kb = requireNonNegativeFiniteDouble(ts["p90Kb"], "tileStats.p90Kb"),
            p95Kb = requireNonNegativeFiniteDouble(ts["p95Kb"], "tileStats.p95Kb"),
            p99Kb = requireNonNegativeFiniteDouble(ts["p99Kb"], "tileStats.p99Kb"),
            maxKb = requireNonNegativeFiniteDouble(ts["maxKb"], "tileStats.maxKb"),
            topLargestTiles = topLargest,
            decodeBenchmark = decodeBench,
            denseMetroStats = denseMetroStats
        )
        val extracts = (root["extracts"] as? List<Map<String, Any?>> ?: emptyList()).map {
            parseExtractAuditMap(it)
        }
        return ReleaseAuditReport(
            release = release,
            generatedAtUtc = generatedAtUtc,
            extracts = extracts,
            tileStats = tileStats
        )
    }

    private fun requireNonNegativeInt(raw: Any?, fieldName: String): Int {
        val v = (raw as? Number)?.toInt()
            ?: throw IllegalArgumentException("Audit field '$fieldName' must be an integer, got $raw")
        require(v >= 0) { "Audit field '$fieldName' must be non-negative, got $v" }
        return v
    }

    private fun requireNonNegativeLong(raw: Any?, fieldName: String): Long {
        val v = (raw as? Number)?.toLong()
            ?: throw IllegalArgumentException("Audit field '$fieldName' must be an integer, got $raw")
        require(v >= 0L) { "Audit field '$fieldName' must be non-negative, got $v" }
        return v
    }

    private fun requireNonNegativeFiniteDouble(raw: Any?, fieldName: String): Double {
        val v = (raw as? Number)?.toDouble()
            ?: throw IllegalArgumentException("Audit field '$fieldName' must be a number, got $raw")
        require(v.isFinite() && v >= 0.0) { "Audit field '$fieldName' must be finite and non-negative, got $v" }
        return v
    }

    private fun parseRelativeTilePath(relPath: String): TileKey {
        require(ManifestBuilder.isValidCanonicalTilePath(relPath)) {
            "Invalid relative tile path in audit JSON: '$relPath'"
        }
        val parts = relPath.removeSuffix(".slim.gz").split('/')
        return TileKey(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
    }

    /**
     * Produces a strictly deterministic canonical baseline audit JSON: strips volatile
     * per-run fields (`generatedAtUtc` wall clock and JIT `decodeBenchmark` timings) and sorts
     * extracts, top-largest tiles, and dense-metro entries deterministically so same-corpus
     * retries yield identical reports.
     */
    fun formatCanonicalBaselineAuditJson(report: ReleaseAuditReport): String {
        val canonicalReport = ReleaseAuditReport(
            release = report.release,
            generatedAtUtc = CANONICAL_AUDIT_GENERATED_AT,
            extracts = report.extracts.sortedBy { it.extractId },
            tileStats = report.tileStats.copy(
                topLargestTiles = report.tileStats.topLargestTiles.sortedWith(
                    compareByDescending<TileSizeEntry> { it.compressedBytes }.thenBy { it.tileKey }
                ),
                decodeBenchmark = null,
                denseMetroStats = report.tileStats.denseMetroStats.sortedBy { it.id }
            )
        )
        return formatReleaseAuditJson(canonicalReport)
    }

    fun canonicalBaselineEquals(a: ReleaseAuditReport, b: ReleaseAuditReport): Boolean =
        formatCanonicalBaselineAuditJson(a) == formatCanonicalBaselineAuditJson(b)

    fun formatReleaseAuditJson(report: ReleaseAuditReport): String {
        val root = linkedMapOf<String, Any?>(
            "release" to report.release,
            "generatedAtUtc" to report.generatedAtUtc,
            "tileStats" to linkedMapOf(
                "tileCount" to report.tileStats.tileCount,
                "totalCompressedBytes" to report.tileStats.totalCompressedBytes,
                "totalRoadSegments" to report.tileStats.totalRoadSegments,
                "averageBytesPerSegment" to round2(report.tileStats.averageBytesPerSegment),
                "p50Kb" to round2(report.tileStats.p50Kb),
                "p90Kb" to round2(report.tileStats.p90Kb),
                "p95Kb" to round2(report.tileStats.p95Kb),
                "p99Kb" to round2(report.tileStats.p99Kb),
                "maxKb" to round2(report.tileStats.maxKb),
                "topLargestTiles" to report.tileStats.topLargestTiles.map { t ->
                    linkedMapOf(
                        "tile" to t.tileKey.relativeTilePath,
                        "compressedBytes" to t.compressedBytes,
                        "roadCount" to t.roadCount
                    )
                },
                "denseMetroStats" to report.tileStats.denseMetroStats.map { m ->
                    linkedMapOf(
                        "id" to m.id,
                        "displayName" to m.displayName,
                        "tileCount" to m.tileCount,
                        "p50Kb" to round2(m.p50Kb),
                        "p90Kb" to round2(m.p90Kb),
                        "p95Kb" to round2(m.p95Kb),
                        "maxKb" to round2(m.maxKb)
                    )
                },
                "decodeBenchmark" to report.tileStats.decodeBenchmark?.let { b ->
                    linkedMapOf(
                        "tilesTested" to b.tilesTested,
                        "p50Ms" to round2(b.p50Ms),
                        "p95Ms" to round2(b.p95Ms),
                        "maxMs" to round2(b.maxMs)
                    )
                }
            ),
            "extracts" to report.extracts.map { extractMetricsToMap(it) }
        )
        return JsonCodec.stringify(root)
    }

    fun writeReleaseAuditJson(target: Path, report: ReleaseAuditReport) {
        HexUtil.writeAtomicUtf8(target, formatReleaseAuditJson(report))
    }

    fun formatMarkdownSummary(report: ReleaseAuditReport): String {
        val sb = StringBuilder()
        val ts = report.tileStats
        sb.appendLine("# Dynamic Road Speed Limits — Release Audit (`${report.release}`)")
        sb.appendLine()
        sb.appendLine("- **Generated (UTC):** `${report.generatedAtUtc}`")
        sb.appendLine("- **Non-empty `z12` tiles:** `${ts.tileCount}`")
        sb.appendLine("- **Total compressed size:** `${formatMiB(ts.totalCompressedBytes)}` (${round2(ts.averageBytesPerSegment)} bytes/segment across `${ts.totalRoadSegments}` tile segments)")
        sb.appendLine(
            "- **Tile size percentiles:** p50 `${round2(ts.p50Kb)} KB`, p90 `${round2(ts.p90Kb)} KB`, " +
                "p95 `${round2(ts.p95Kb)} KB` (budget < $PHASE0_P95_TILE_KB_BUDGET KB: ${if (ts.p95Kb < PHASE0_P95_TILE_KB_BUDGET) "PASS" else "CHECK"}), " +
                "p99 `${round2(ts.p99Kb)} KB`, max `${round2(ts.maxKb)} KB`"
        )
        ts.decodeBenchmark?.let { b ->
            sb.appendLine(
                "- **Dense-tile decode benchmark (`${b.tilesTested}` tiles):** p50 `${round2(b.p50Ms)} ms`, " +
                    "p95 `${round2(b.p95Ms)} ms` (budget < $PHASE0_P95_DECODE_MS_BUDGET ms: ${if (b.p95Ms < PHASE0_P95_DECODE_MS_BUDGET) "PASS" else "CHECK"}), " +
                    "max `${round2(b.maxMs)} ms`"
            )
        }
        sb.appendLine()

        if (report.extracts.isNotEmpty()) {
            sb.appendLine("## Length-Weighted `maxspeed` Coverage by Region")
            sb.appendLine()
            sb.appendLine("| Region | Extracts | Tier-1 Corridors (motorway/trunk/primary) | All Drivable Roads | Bare-Number Hits (mph regions) |")
            sb.appendLine("| --- | ---: | ---: | ---: | ---: |")

            val byGroup = report.extracts.groupBy { it.regionGroup }
            for ((group, list) in byGroup.entries.sortedBy { it.key }) {
                var tier1 = HighwayCoverageStats()
                var all = HighwayCoverageStats()
                var bare = BareNumberAudit()
                for (e in list) {
                    tier1 += e.tier1CorridorCoverage()
                    all += e.allRoadsCoverage()
                    bare = bare.merge(e.bareNumberAudit)
                }
                val gateBadge = if (group != "india" && tier1.totalMeters > 0.0) {
                    if (tier1.taggedLengthPercent >= PHASE0_TIER1_COVERAGE_PCT_GATE) " (PASS)" else " (< 75%)"
                } else {
                    ""
                }
                sb.appendLine(
                    "| ${RegionCatalog.groupDisplayName(group)} | ${list.size} | " +
                        "${formatPct(tier1.taggedLengthPercent)} (${formatKm(tier1.taggedMeters)} / ${formatKm(tier1.totalMeters)})$gateBadge | " +
                        "${formatPct(all.taggedLengthPercent)} (${formatKm(all.taggedMeters)} / ${formatKm(all.totalMeters)}) | " +
                        "${bare.totalOccurrences} (${bare.quarantinedOccurrences} quarantined) |"
                )
            }
            sb.appendLine()

            // US / UK bare-number audit breakdown
            val mphExtracts = report.extracts.filter { it.bareNumberAudit.totalOccurrences > 0L }
            if (mphExtracts.isNotEmpty()) {
                sb.appendLine("## US / UK Bare-Number `maxspeed` Audit")
                sb.appendLine()
                sb.appendLine("| Extract | Country | Policy | Bare Hits | Quarantined | Affected Road km | Top Values |")
                sb.appendLine("| --- | --- | --- | ---: | ---: | ---: | --- |")
                for (e in mphExtracts) {
                    val b = e.bareNumberAudit
                    val topVals = b.valueCounts.entries.take(5).joinToString(", ") { "`${it.key}` (${it.value})" }
                    sb.appendLine(
                        "| ${e.displayName} | ${e.countryCode} | `${e.bareNumberPolicy}` | " +
                            "${b.totalOccurrences} | ${b.quarantinedOccurrences} | ${formatKm(b.affectedMeters)} | $topVals |"
                    )
                }
                sb.appendLine()
            }

            // Per-highway class breakdown across all included extracts
            val globalByHighway = LinkedHashMap<HighwayClass, HighwayCoverageStats>()
            for (e in report.extracts) {
                for ((hw, stats) in e.coverageByHighway) {
                    globalByHighway[hw] = (globalByHighway[hw] ?: HighwayCoverageStats()) + stats
                }
            }
            val globalServiceWays = report.extracts.sumOf { it.serviceGeometryWayCount }
            val globalServiceMeters = report.extracts.sumOf { it.serviceGeometryMeters }
            if (globalByHighway.isNotEmpty() || globalServiceWays > 0L) {
                sb.appendLine("## Coverage by `highway` Class")
                sb.appendLine()
                sb.appendLine("| Highway Class | Ways | Tagged Ways | Unlimited (`none`) | Total km | Tagged km | Length Coverage |")
                sb.appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
                for (hw in HighwayClass.entries) {
                    val s = globalByHighway[hw] ?: continue
                    sb.appendLine(
                        "| `${hw.osmTag}` | ${s.wayCount} | ${s.taggedWayCount} | ${s.unlimitedWayCount} | " +
                            "${formatKm(s.totalMeters)} | ${formatKm(s.taggedMeters)} | ${formatPct(s.taggedLengthPercent)} |"
                    )
                }
                if (globalServiceWays > 0L) {
                    sb.appendLine(
                        "| `service` *(geometry-only, encoded as `residential`)* | $globalServiceWays | 0 | 0 | " +
                            "${formatKm(globalServiceMeters)} | 0.0 km | — |"
                    )
                }
                sb.appendLine()
            }
        }

        if (ts.denseMetroStats.isNotEmpty()) {
            sb.appendLine("## Dense-Metro `z12` Tile Percentiles")
            sb.appendLine()
            sb.appendLine("| Dense Metro | Tiles | p50 KB | p90 KB | p95 KB (warn > $DENSE_METRO_P95_WARN_KB / ceiling $PHASE0_P95_TILE_KB_BUDGET) | Max KB |")
            sb.appendLine("| --- | ---: | ---: | ---: | ---: | ---: |")
            for (m in ts.denseMetroStats) {
                val badge = when {
                    m.p95Kb > PHASE0_P95_TILE_KB_BUDGET -> " (OVER CEILING)"
                    m.p95Kb > DENSE_METRO_P95_WARN_KB -> " (WARN)"
                    else -> " (PASS)"
                }
                sb.appendLine(
                    "| ${m.displayName} | ${m.tileCount} | ${round2(m.p50Kb)} | ${round2(m.p90Kb)} | " +
                        "${round2(m.p95Kb)}$badge | ${round2(m.maxKb)} |"
                )
            }
            sb.appendLine()
        }

        if (ts.topLargestTiles.isNotEmpty()) {
            sb.appendLine("## Top Largest Tiles")
            sb.appendLine()
            sb.appendLine("| Tile | Compressed KB | Road Segments |")
            sb.appendLine("| --- | ---: | ---: |")
            for (t in ts.topLargestTiles) {
                sb.appendLine("| `${t.tileKey.relativeTilePath}` | ${round2(t.compressedBytes / 1024.0)} | ${t.roadCount} |")
            }
        }
        return sb.toString()
    }

    private fun extractMetricsToMap(m: ExtractAuditMetrics): Map<String, Any?> = linkedMapOf(
        "extractId" to m.extractId,
        "regionGroup" to m.regionGroup,
        "countryCode" to m.countryCode,
        "displayName" to m.displayName,
        "bareNumberPolicy" to m.bareNumberPolicy.name,
        "totalWaysSeen" to m.totalWaysSeen,
        "includedWays" to m.includedWays,
        "excludedByReason" to m.excludedByReason.entries.sortedBy { it.key.name }.associate { it.key.name to it.value },
        "missingNodeRefsDropped" to m.missingNodeRefsDropped,
        "uniqueRoadNodes" to m.uniqueRoadNodes,
        "tileCount" to m.tileCount,
        "totalTileBytes" to m.totalTileBytes,
        "totalRoadSegments" to m.totalRoadSegments,
        "serviceGeometryWayCount" to m.serviceGeometryWayCount,
        "serviceGeometryMeters" to round2(m.serviceGeometryMeters),
        "coverageByHighway" to m.coverageByHighway.entries.associate { (hw, stats) ->
            hw.osmTag to linkedMapOf(
                "wayCount" to stats.wayCount,
                "taggedWayCount" to stats.taggedWayCount,
                "unlimitedWayCount" to stats.unlimitedWayCount,
                "totalMeters" to round2(stats.totalMeters),
                "taggedMeters" to round2(stats.taggedMeters),
                "taggedLengthPercent" to round2(stats.taggedLengthPercent)
            )
        },
        "bareNumberAudit" to linkedMapOf(
            "totalOccurrences" to m.bareNumberAudit.totalOccurrences,
            "quarantinedOccurrences" to m.bareNumberAudit.quarantinedOccurrences,
            "affectedMeters" to round2(m.bareNumberAudit.affectedMeters),
            "valueCounts" to m.bareNumberAudit.valueCounts,
            "samples" to m.bareNumberAudit.samples.map { s ->
                linkedMapOf(
                    "wayId" to s.wayId,
                    "tagKey" to s.tagKey,
                    "rawValue" to s.rawValue,
                    "highwayClass" to s.highwayClass,
                    "quarantined" to s.quarantined
                )
            }
        )
    )

    private fun percentile(sorted: List<Long>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx].toDouble()
    }

    private fun percentileDouble(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0
    private fun formatPct(v: Double): String = String.format(Locale.US, "%.1f%%", v)
    private fun formatKm(meters: Double): String = String.format(Locale.US, "%.1f km", meters / 1000.0)
    private fun formatMiB(bytes: Long): String = String.format(Locale.US, "%.2f MiB", bytes / (1024.0 * 1024.0))
}
