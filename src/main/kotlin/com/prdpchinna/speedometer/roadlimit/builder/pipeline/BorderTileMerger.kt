package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.geo.CountryBoundaryResolver
import com.prdpchinna.speedometer.roadlimit.builder.geo.CountryBoundarySplitter
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.TreeMap
import java.util.UUID

data class BuiltExtractInput(
    val extractId: String,
    val regionGroup: String,
    val directory: Path,
    val auditMetrics: ExtractAuditMetrics?,
    val countryCode: String? = null
)

data class MergedTileEntry(
    val tileKey: TileKey,
    val outputPath: Path,
    val sha256Hex: String,
    val compressedBytes: Long,
    val roadCount: Int,
    val regionGroups: Set<String>,
    val wasBorderMerged: Boolean
)

data class BorderMergeResult(
    val tiles: List<MergedTileEntry>,
    val borderMergedCount: Int,
    val singleSourceCount: Int
)

/**
 * Merges one or more built per-extract tile directories into a single unified release tile tree,
 * cleanly deduplicating cross-subregion border `z12` tiles by `(wayId, segmentIndex)` and
 * re-building their `8 × 8` micro-grid index deterministically.
 *
 * Guarantees:
 * - Cross-country conflicts: resolves country ownership via optional [CountryBoundaryResolver]
 *   (splitting cross-border geometry at boundaries with unique `segmentIndex`es); preserves geometry
 *   with `UNKNOWN` for any unresolved cross-country limit conflict regardless of merge order.
 * - Staged directory promotion: writes into a fresh sibling staging directory and swaps
 *   cleanly into `releaseTilesRoot` so deleted tiles never survive from prior runs.
 * - Producer cap parity: validates both compressed (`<= 2 MiB`) and decompressed
 *   (`<= 16 MiB`) caps for every single-source and border-merged tile.
 */
object BorderTileMerger {

    private data class TileSource(
        val extractId: String,
        val regionGroup: String,
        val countryCode: String?,
        val tilePath: Path
    )

    private data class SourcedRoadRecord(
        val extractId: String,
        val countryCode: String?,
        val record: SlimRoadRecord
    )

    fun discoverExtractInputs(extractDirs: List<Path>): List<BuiltExtractInput> {
        return extractDirs.map { dir ->
            val metaPath = dir.resolve(ExtractBuilder.META_FILENAME)
            val auditPath = dir.resolve(ExtractBuilder.AUDIT_FILENAME)
            val audit = if (Files.exists(auditPath)) AuditReporter.readExtractAuditJson(auditPath) else null
            var metaCountry: String? = null
            val (extractId, regionGroup) = if (Files.exists(metaPath)) {
                val meta = JsonCodec.parseObject(Files.readString(metaPath, Charsets.UTF_8))
                metaCountry = (meta["countryCode"] as? String)?.trim()?.uppercase(Locale.ROOT)?.ifEmpty { null }
                (meta["extractId"] as String) to (meta["regionGroup"] as String)
            } else if (audit != null) {
                audit.extractId to audit.regionGroup
            } else {
                val fallback = dir.fileName?.toString() ?: "unknown"
                fallback to fallback
            }
            val resolvedCountry = metaCountry
                ?: audit?.countryCode?.trim()?.uppercase(Locale.ROOT)?.ifEmpty { null }
                ?: RegionCatalog.findById(extractId)?.countryCode?.uppercase(Locale.ROOT)
            BuiltExtractInput(
                extractId = extractId,
                regionGroup = regionGroup,
                directory = dir,
                auditMetrics = audit,
                countryCode = resolvedCountry
            )
        }.sortedBy { it.extractId }
    }

    fun merge(
        inputs: List<BuiltExtractInput>,
        releaseTilesRoot: Path,
        countryBoundaryResolver: CountryBoundaryResolver? = null
    ): BorderMergeResult {
        val sortedInputs = inputs.sortedBy { it.extractId }
        val sourcesByTile = TreeMap<TileKey, MutableList<TileSource>>()

        for (input in sortedInputs) {
            val tilesDir = input.directory.resolve("tiles")
            if (!Files.exists(tilesDir)) continue
            val normalizedCountry = input.countryCode?.trim()?.uppercase(Locale.ROOT)?.ifEmpty { null }
                ?: input.auditMetrics?.countryCode?.trim()?.uppercase(Locale.ROOT)?.ifEmpty { null }
                ?: RegionCatalog.findById(input.extractId)?.countryCode?.uppercase(Locale.ROOT)
            Files.walk(tilesDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".slim.gz") }
                    .forEach { file ->
                        val rel = tilesDir.relativize(file)
                        val key = parseTileKeyFromPath(rel) ?: return@forEach
                        sourcesByTile.getOrPut(key) { ArrayList(2) }
                            .add(TileSource(input.extractId, input.regionGroup, normalizedCountry, file))
                    }
            }
        }

        val absTarget = releaseTilesRoot.toAbsolutePath().normalize()
        val parent = absTarget.parent
            ?: throw IllegalArgumentException("Release tiles root must have a parent: $absTarget")
        Files.createDirectories(parent)
        val stagingRoot = parent.resolve(".${absTarget.fileName}.staging-${UUID.randomUUID()}")
        Files.createDirectories(stagingRoot)

        val mergedEntries = ArrayList<MergedTileEntry>(sourcesByTile.size)
        var borderMergedCount = 0
        var singleSourceCount = 0

        try {
            for ((tileKey, sources) in sourcesByTile) {
                val stagedPath = stagingRoot.resolve(tileKey.relativeTilePath)
                val finalPath = absTarget.resolve(tileKey.relativeTilePath)
                val groups = sources.map { it.regionGroup }.toSortedSet()

                if (sources.size == 1) {
                    val bytes = Files.readAllBytes(sources[0].tilePath)
                    val roadCount = validateSingleSourceTile(bytes, tileKey)
                    val sha256 = HexUtil.sha256Hex(bytes)
                    HexUtil.writeAtomic(stagedPath, bytes)
                    mergedEntries += MergedTileEntry(
                        tileKey = tileKey,
                        outputPath = finalPath,
                        sha256Hex = sha256,
                        compressedBytes = bytes.size.toLong(),
                        roadCount = roadCount,
                        regionGroups = groups,
                        wasBorderMerged = false
                    )
                    singleSourceCount++
                } else {
                    val mergedRecords = mergeBorderRoadRecords(tileKey, sources, countryBoundaryResolver)
                    val mergedTile = SlimTileCodec.buildTile(tileKey, mergedRecords)
                    val bytes = SlimTileCodec.encodeGzipped(mergedTile)
                    val sha256 = HexUtil.sha256Hex(bytes)
                    HexUtil.writeAtomic(stagedPath, bytes)
                    mergedEntries += MergedTileEntry(
                        tileKey = tileKey,
                        outputPath = finalPath,
                        sha256Hex = sha256,
                        compressedBytes = bytes.size.toLong(),
                        roadCount = mergedTile.roads.size,
                        regionGroups = groups,
                        wasBorderMerged = true
                    )
                    borderMergedCount++
                }
            }

            HexUtil.replaceOwnedDirectoryFromStaging(
                stagingDir = stagingRoot,
                targetDir = absTarget,
                ownerKind = "merged-tiles",
                isOwnedRelativePath = { rel ->
                    ManifestBuilder.isValidCanonicalTilePath(rel.toString().replace('\\', '/'))
                }
            )
        } finally {
            if (Files.exists(stagingRoot)) {
                runCatching { HexUtil.deleteRecursively(stagingRoot) }
            }
        }

        return BorderMergeResult(
            tiles = mergedEntries,
            borderMergedCount = borderMergedCount,
            singleSourceCount = singleSourceCount
        )
    }

    private fun mergeBorderRoadRecords(
        tileKey: TileKey,
        sources: List<TileSource>,
        countryBoundaryResolver: CountryBoundaryResolver?
    ): List<SlimRoadRecord> {
        val grouped = LinkedHashMap<Pair<Long, Int>, MutableList<SourcedRoadRecord>>()
        for (source in sources.sortedBy { it.extractId }) {
            val bytes = Files.readAllBytes(source.tilePath)
            val decoded = SlimTileCodec.decodeGzipped(bytes, tileKey)
            for (road in decoded.roads) {
                grouped.getOrPut(road.wayId to road.segmentIndex) { ArrayList(2) }
                    .add(SourcedRoadRecord(source.extractId, source.countryCode, road))
            }
        }

        val resolvedByWay = LinkedHashMap<Long, MutableList<SlimRoadRecord>>()
        val wayNeededSplit = HashSet<Long>()

        for ((identity, candidates) in grouped.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))) {
            val wayId = identity.first
            val emitted = resolveBorderCandidates(tileKey, candidates, countryBoundaryResolver)
            if (emitted.size > 1) wayNeededSplit += wayId
            resolvedByWay.getOrPut(wayId) { ArrayList() }.addAll(emitted)
        }

        val out = ArrayList<SlimRoadRecord>(grouped.size)
        for ((wayId, records) in resolvedByWay) {
            if (wayId in wayNeededSplit) {
                records.forEachIndexed { idx, rec ->
                    if (idx <= 0xFFFF) {
                        out += rec.copy(segmentIndex = idx)
                    }
                }
            } else {
                out.addAll(records)
            }
        }
        return out
    }

    private fun resolveBorderCandidates(
        tileKey: TileKey,
        candidates: List<SourcedRoadRecord>,
        countryBoundaryResolver: CountryBoundaryResolver?
    ): List<SlimRoadRecord> {
        if (candidates.size == 1) {
            return listOf(candidates[0].record)
        }

        val distinctCountries = candidates.mapNotNull { it.countryCode }.toSet()
        val anyUnknownCountry = candidates.any { it.countryCode == null }

        // Same known country (e.g. adjacent US states): apply standard explicit/completeness tie-breaker.
        if (!anyUnknownCountry && distinctCountries.size == 1) {
            return listOf(selectSameCountryWinner(candidates).record)
        }

        // Cross-country overlap (e.g. US/CA or DE/FR) or unknown country provenance:
        // 1. When a polygon boundary resolver is available, resolve ownership and split at borders.
        if (countryBoundaryResolver != null) {
            val base = selectMostCompleteGeometry(candidates).record
            val splitParts = CountryBoundarySplitter.splitPolyline(tileKey, base.points, countryBoundaryResolver)
            val emitted = ArrayList<SlimRoadRecord>(splitParts.size)
            for (part in splitParts) {
                val owner = part.countryCode
                val matchingOwner = if (owner != null) {
                    candidates.filter { it.countryCode == owner }
                } else {
                    emptyList()
                }
                val chosen = if (matchingOwner.isNotEmpty()) {
                    selectSameCountryWinner(matchingOwner).record.copy(points = part.points)
                } else {
                    resolveConservativeCrossCountry(candidates).copy(points = part.points)
                }
                emitted += chosen
            }
            return emitted
        }

        // 2. Unresolved cross-country overlap: never let one country's policy override another's
        //    (e.g. CA bare 55 km/h overriding US quarantine, or DE UNLIMITED overriding FR UNKNOWN).
        return listOf(resolveConservativeCrossCountry(candidates))
    }

    /**
     * Order-independent conservative cross-country resolution:
     * - Preserves the most complete road geometry.
     * - Retains a directional speed limit ONLY when every contributing extract agrees on it;
     *   otherwise downgrades that conflicting direction to `UNKNOWN`.
     */
    private fun resolveConservativeCrossCountry(candidates: List<SourcedRoadRecord>): SlimRoadRecord {
        val base = selectMostCompleteGeometry(candidates).record
        val forwardLimits = candidates.map { it.record.forwardLimit }.toSet()
        val backwardLimits = candidates.map { it.record.backwardLimit }.toSet()
        val agreedForward = if (forwardLimits.size == 1) forwardLimits.single() else EncodedSpeedLimit.UNKNOWN
        val agreedBackward = if (backwardLimits.size == 1) backwardLimits.single() else EncodedSpeedLimit.UNKNOWN
        return base.copy(
            forwardLimit = agreedForward,
            backwardLimit = agreedBackward
        )
    }

    private fun selectMostCompleteGeometry(candidates: List<SourcedRoadRecord>): SourcedRoadRecord =
        candidates.minWith(
            compareByDescending<SourcedRoadRecord> { it.record.points.size }
                .thenBy { it.extractId }
        )

    /**
     * Deterministic same-country tie-breaker when the same OSM `(wayId, segmentIndex)` appears in
     * adjacent sub-extracts of the same country:
     * 1. Prefer the record carrying an explicit speed limit.
     * 2. Prefer the record with more geometry points.
     * 3. Otherwise retain the lexicographically earlier `extractId`.
     */
    private fun selectSameCountryWinner(candidates: List<SourcedRoadRecord>): SourcedRoadRecord =
        candidates.minWith(
            compareByDescending<SourcedRoadRecord> { it.record.hasExplicitLimit }
                .thenByDescending { it.record.points.size }
                .thenBy { it.extractId }
        )

    /**
     * Validates a single-source tile against SLIM v1 wire/decompressed caps AND full producer
     * decoded-memory admission parity.
     */
    private fun validateSingleSourceTile(gzippedBytes: ByteArray, expectedKey: TileKey): Int {
        return SlimTileCodec.decodeGzipped(gzippedBytes, expectedTileKey = expectedKey).roads.size
    }

    private fun parseTileKeyFromPath(relativePath: Path): TileKey? {
        if (relativePath.nameCount != 3) return null
        val z = relativePath.getName(0).toString().toIntOrNull() ?: return null
        val x = relativePath.getName(1).toString().toIntOrNull() ?: return null
        val yFile = relativePath.getName(2).toString()
        if (!yFile.endsWith(".slim.gz")) return null
        val y = yFile.removeSuffix(".slim.gz").toIntOrNull() ?: return null
        if (z != SlimTile.DEFAULT_ZOOM) return null
        return TileKey(z, x, y)
    }
}
