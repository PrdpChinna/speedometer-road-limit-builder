package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.UUID

enum class TileLayoutMode(val wireName: String) {
    /**
     * Release-prefixed immutable URLs (`/v1/{release}/tiles/{z}/{x}/{y}.slim.gz`).
     * Resolve a tile directly from coordinates without a checksum lookup.
     */
    RELEASE("release"),

    /**
     * Content-addressed immutable object URLs (`/v1/objects/{sha256[0..1]}/{sha256}.slim.gz`)
     * resolved via the regional SHA-256 checksum index.
     */
    CONTENT_ADDRESSED("content-addressed");

    companion object {
        fun parse(value: String): TileLayoutMode = when (value.trim().lowercase()) {
            "release" -> RELEASE
            "content-addressed", "content_addressed", "cas" -> CONTENT_ADDRESSED
            else -> throw IllegalArgumentException(
                "Unknown tile layout '$value'. Expected 'release' or 'content-addressed'."
            )
        }
    }
}

data class CoverageBitset(
    val coverageZoom: Int,
    val minX: Int,
    val maxX: Int,
    val minY: Int,
    val maxY: Int,
    val bitsetBase64: String
) {
    /**
     * Returns true if the given `z12` tile `(tileX, tileY)` falls inside a covered macro-cell.
     */
    fun containsTile(tileX: Int, tileY: Int, tileZoom: Int = SlimTile.DEFAULT_ZOOM): Boolean {
        val shift = tileZoom - coverageZoom
        require(shift >= 0) { "tileZoom ($tileZoom) must be >= coverageZoom ($coverageZoom)" }
        val cx = tileX ushr shift
        val cy = tileY ushr shift
        if (cx !in minX..maxX || cy !in minY..maxY) return false
        val width = maxX - minX + 1
        val bitIndex = (cy - minY) * width + (cx - minX)
        val bytes = Base64.getDecoder().decode(bitsetBase64)
        val byteIdx = bitIndex ushr 3
        if (byteIdx !in bytes.indices) return false
        return ((bytes[byteIdx].toInt() ushr (bitIndex and 7)) and 1) != 0
    }

    companion object {
        const val DEFAULT_COVERAGE_ZOOM: Int = 8

        fun fromTiles(
            tiles: Collection<TileKey>,
            coverageZoom: Int = DEFAULT_COVERAGE_ZOOM
        ): CoverageBitset {
            require(tiles.isNotEmpty()) { "Cannot build CoverageBitset from empty tile list" }
            val shift = SlimTile.DEFAULT_ZOOM - coverageZoom
            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE

            for (t in tiles) {
                val cx = t.x ushr shift
                val cy = t.y ushr shift
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
            }

            val width = maxX - minX + 1
            val height = maxY - minY + 1
            val bitCount = width * height
            val bytes = ByteArray((bitCount + 7) ushr 3)
            for (t in tiles) {
                val cx = t.x ushr shift
                val cy = t.y ushr shift
                val bitIndex = (cy - minY) * width + (cx - minX)
                bytes[bitIndex ushr 3] = (bytes[bitIndex ushr 3].toInt() or (1 shl (bitIndex and 7))).toByte()
            }
            return CoverageBitset(
                coverageZoom = coverageZoom,
                minX = minX,
                maxX = maxX,
                minY = minY,
                maxY = maxY,
                bitsetBase64 = Base64.getEncoder().encodeToString(bytes)
            )
        }
    }
}

data class ManifestBuildConfig(
    val release: String,
    val generatedAtUtc: String,
    val outputRoot: Path,
    val minAppVersion: Int = DEFAULT_MIN_APP_VERSION,
    val betaKillSwitch: Boolean = false,
    val controlRevision: Long = DEFAULT_CONTROL_REVISION,
    val disabledRegions: List<String> = emptyList(),
    val deliveryMode: DeliveryMode = DeliveryMode.NORMAL,
    val tileLayout: TileLayoutMode = TileLayoutMode.RELEASE,
    val derivativeDatabaseUrl: String = DEFAULT_DERIVATIVE_DB_URL
) {
    val normalizedDisabledRegions: List<String> = ManifestControls.validateDisabledRegions(disabledRegions)

    init {
        validateReleaseTag(release)
        require(minAppVersion > 0) { "minAppVersion must be a positive integer, got $minAppVersion" }
        require(controlRevision > 0L) { "controlRevision must be a positive integer, got $controlRevision" }
    }

    companion object {
        const val FORMAT_ID = "com.prdpchinna.speedometer.roadlimit"
        const val DATASET_MANIFEST_FORMAT_ID = "com.prdpchinna.speedometer.roadlimit.dataset"
        const val FORMAT_VERSION = 1
        const val DEFAULT_MIN_APP_VERSION = 42
        const val DEFAULT_CONTROL_REVISION = 1L
        const val LICENSE_ID = "ODbL-1.0"
        const val LICENSE_URL = "https://opendatacommons.org/licenses/odbl/"
        const val ATTRIBUTION = "Road speed limit data © OpenStreetMap contributors"
        const val DEFAULT_DERIVATIVE_DB_URL = "https://speedometer.prdplab.com/road-data"
        private val RELEASE_TAG_REGEX = Regex("""^(\d{4})-(0[1-9]|1[0-2])(?:-r([1-9]\d*))?$""")

        fun isValidReleaseTag(release: String): Boolean = RELEASE_TAG_REGEX.matches(release)

        fun validateReleaseTag(release: String): String {
            require(isValidReleaseTag(release)) {
                "Invalid release tag '$release'. Expected YYYY-MM with month 01..12 (or YYYY-MM-rN for respins), e.g. 2027-01."
            }
            return release
        }

        /**
         * Chronological comparator for validated release tags: compares `(year, month, revision)`
         * numerically so `2025-01-r10` sorts newer than `2025-01-r2` and `2025-01-r1` sorts newer
         * than base `2025-01` (revision 0).
         */
        fun compareReleaseTags(a: String, b: String): Int {
            val ma = RELEASE_TAG_REGEX.matchEntire(validateReleaseTag(a))!!
            val mb = RELEASE_TAG_REGEX.matchEntire(validateReleaseTag(b))!!
            val yearCmp = ma.groupValues[1].toInt().compareTo(mb.groupValues[1].toInt())
            if (yearCmp != 0) return yearCmp
            val monthCmp = ma.groupValues[2].toInt().compareTo(mb.groupValues[2].toInt())
            if (monthCmp != 0) return monthCmp
            val revA = ma.groupValues[3].takeIf { it.isNotEmpty() }?.let { BigInteger(it) } ?: BigInteger.ZERO
            val revB = mb.groupValues[3].takeIf { it.isNotEmpty() }?.let { BigInteger(it) } ?: BigInteger.ZERO
            return revA.compareTo(revB)
        }

        /** Suggests the next immutable respin tag (e.g. `2025-01` -> `2025-01-r1`, `2025-01-r1` -> `2025-01-r2`). */
        fun suggestNextRevisionTag(release: String): String {
            val validated = validateReleaseTag(release)
            val revIdx = validated.indexOf("-r")
            return if (revIdx < 0) {
                "$validated-r1"
            } else {
                val base = validated.substring(0, revIdx)
                val revNum = validated.substring(revIdx + 2).toInt()
                "$base-r${revNum + 1}"
            }
        }
    }
}

data class ManifestBuildResult(
    val manifestPath: Path,
    val datasetManifestPath: Path,
    val combinedIndexPath: Path,
    val regionalIndexPaths: Map<String, Path>
)

/**
 * Generates regional and combined SHA-256 checksum indexes plus `/v1/manifest.json` with compact
 * `z8` regional coverage bitsets for zero-network out-of-coverage detection on Android, and an
 * immutable release-scoped `dataset-manifest.json` for ODbL §4.7.b archiving.
 */
object ManifestBuilder {

    const val COMBINED_INDEX_NAME = "index.sha256"
    const val DATASET_MANIFEST_NAME = "dataset-manifest.json"

    fun writeReleaseMetadata(
        config: ManifestBuildConfig,
        mergedTiles: List<MergedTileEntry>
    ): ManifestBuildResult {
        val v1Dir = config.outputRoot.resolve("v1")
        val releaseDir = v1Dir.resolve(config.release)
        val checksumsDir = releaseDir.resolve("checksums")
        Files.createDirectories(releaseDir)
        // Stage checksums in a fresh sibling directory and promote atomically so deleted regions
        // never leave stale `.sha256` files behind when reusing an output directory.
        val stagingChecksumsDir = releaseDir.resolve(".checksums.staging-${UUID.randomUUID()}")
        Files.createDirectories(stagingChecksumsDir)

        val sortedTiles = mergedTiles.sortedBy { it.tileKey }

        try {
            // 1. Write combined index.sha256
            val combinedText = formatChecksumIndex(sortedTiles)
            val stagedCombinedPath = stagingChecksumsDir.resolve(COMBINED_INDEX_NAME)
            HexUtil.writeAtomicUtf8(stagedCombinedPath, combinedText)

            // 2. Group tiles by regionGroup and write per-region checksum indexes + z8 bitsets
            val byRegion = LinkedHashMap<String, MutableList<MergedTileEntry>>()
            for (tile in sortedTiles) {
                for (group in tile.regionGroups) {
                    byRegion.getOrPut(group) { ArrayList() }.add(tile)
                }
            }

            val regionalIndexPaths = LinkedHashMap<String, Path>()
            val regionManifestEntries = ArrayList<Map<String, Any?>>()

            for (group in byRegion.keys.sorted()) {
                val regionTiles = byRegion.getValue(group).sortedBy { it.tileKey }
                val indexText = formatChecksumIndex(regionTiles)
                val stagedRegionPath = stagingChecksumsDir.resolve("$group.sha256")
                HexUtil.writeAtomicUtf8(stagedRegionPath, indexText)
                regionalIndexPaths[group] = checksumsDir.resolve("$group.sha256")

                val indexSha256 = HexUtil.sha256Hex(indexText.toByteArray(Charsets.UTF_8))
                val keys = regionTiles.map { it.tileKey }
                val bitset = CoverageBitset.fromTiles(keys)
                val minX = keys.minOf { it.x }
                val maxX = keys.maxOf { it.x }
                val minY = keys.minOf { it.y }
                val maxY = keys.maxOf { it.y }

                regionManifestEntries += linkedMapOf(
                    "id" to group,
                    "displayName" to RegionCatalog.groupDisplayName(group),
                    "tileCount" to regionTiles.size,
                    "totalBytes" to regionTiles.sumOf { it.compressedBytes },
                    "checksumIndexPath" to "/v1/${config.release}/checksums/$group.sha256",
                    "checksumIndexSha256" to indexSha256,
                    "tileBounds" to linkedMapOf(
                        "minX" to minX,
                        "maxX" to maxX,
                        "minY" to minY,
                        "maxY" to maxY
                    ),
                    "coverageZoom" to bitset.coverageZoom,
                    "coverageBounds" to linkedMapOf(
                        "minX" to bitset.minX,
                        "maxX" to bitset.maxX,
                        "minY" to bitset.minY,
                        "maxY" to bitset.maxY
                    ),
                    "coverageBitsetBase64" to bitset.bitsetBase64
                )
            }

            val allowedRegionGroups = RegionCatalog.REGION_GROUPS.keys + byRegion.keys
            HexUtil.replaceOwnedDirectoryFromStaging(
                stagingDir = stagingChecksumsDir,
                targetDir = checksumsDir,
                ownerKind = "release-checksums",
                isOwnedRelativePath = { rel ->
                    rel.nameCount == 1 && isValidChecksumFileName(rel.fileName.toString(), allowedRegionGroups)
                }
            )

            val tileUrlTemplate = when (config.tileLayout) {
                TileLayoutMode.RELEASE -> "/v1/{release}/tiles/{z}/{x}/{y}.slim.gz"
                TileLayoutMode.CONTENT_ADDRESSED -> "/v1/objects/{sha256Prefix2}/{sha256}.slim.gz"
            }

            val combinedSha256 = HexUtil.sha256Hex(combinedText.toByteArray(Charsets.UTF_8))
            val totalCompressedBytes = sortedTiles.sumOf { it.compressedBytes }

            val manifestMap = linkedMapOf<String, Any?>(
                "format" to ManifestBuildConfig.FORMAT_ID,
                "formatVersion" to ManifestBuildConfig.FORMAT_VERSION,
                "release" to config.release,
                "generatedAtUtc" to config.generatedAtUtc,
                "tileZoom" to SlimTile.DEFAULT_ZOOM,
                "minAppVersion" to config.minAppVersion,
                "betaKillSwitch" to config.betaKillSwitch,
                "disabledRegions" to config.normalizedDisabledRegions,
                "deliveryMode" to config.deliveryMode.wireName,
                "controlRevision" to config.controlRevision,
                "tileLayout" to config.tileLayout.wireName,
                "tileUrlTemplate" to tileUrlTemplate,
                "combinedChecksumIndexPath" to "/v1/${config.release}/checksums/$COMBINED_INDEX_NAME",
                "combinedChecksumIndexSha256" to combinedSha256,
                "license" to ManifestBuildConfig.LICENSE_ID,
                "licenseUrl" to ManifestBuildConfig.LICENSE_URL,
                "attribution" to ManifestBuildConfig.ATTRIBUTION,
                "derivativeDatabaseUrl" to config.derivativeDatabaseUrl,
                "totalTileCount" to sortedTiles.size,
                "totalCompressedBytes" to totalCompressedBytes,
                "regions" to regionManifestEntries
            )

            // Keep mutable controls out of the immutable dataset manifest.
            val datasetManifestMap = linkedMapOf<String, Any?>(
                "format" to ManifestBuildConfig.DATASET_MANIFEST_FORMAT_ID,
                "formatVersion" to ManifestBuildConfig.FORMAT_VERSION,
                "release" to config.release,
                "generatedAtUtc" to config.generatedAtUtc,
                "tileZoom" to SlimTile.DEFAULT_ZOOM,
                "tileLayout" to config.tileLayout.wireName,
                "tileUrlTemplate" to tileUrlTemplate,
                "combinedChecksumIndexPath" to "/v1/${config.release}/checksums/$COMBINED_INDEX_NAME",
                "combinedChecksumIndexSha256" to combinedSha256,
                "license" to ManifestBuildConfig.LICENSE_ID,
                "licenseUrl" to ManifestBuildConfig.LICENSE_URL,
                "attribution" to ManifestBuildConfig.ATTRIBUTION,
                "derivativeDatabaseUrl" to config.derivativeDatabaseUrl,
                "totalTileCount" to sortedTiles.size,
                "totalCompressedBytes" to totalCompressedBytes,
                "regions" to regionManifestEntries
            )

            val manifestPath = v1Dir.resolve("manifest.json")
            val datasetManifestPath = releaseDir.resolve(DATASET_MANIFEST_NAME)
            HexUtil.writeAtomicUtf8(datasetManifestPath, JsonCodec.stringify(datasetManifestMap))
            HexUtil.writeAtomicUtf8(manifestPath, JsonCodec.stringify(manifestMap))

            return ManifestBuildResult(
                manifestPath = manifestPath,
                datasetManifestPath = datasetManifestPath,
                combinedIndexPath = checksumsDir.resolve(COMBINED_INDEX_NAME),
                regionalIndexPaths = regionalIndexPaths
            )
        } finally {
            if (Files.exists(stagingChecksumsDir)) {
                runCatching { HexUtil.deleteRecursively(stagingChecksumsDir) }
            }
        }
    }

    /** Formats deterministic GNU sha256sum-compatible lines: `<sha256>  12/<x>/<y>.slim.gz\n`. */
    fun formatChecksumIndex(tiles: List<MergedTileEntry>): String {
        val sb = StringBuilder(tiles.size * 90)
        for (t in tiles.sortedBy { it.tileKey }) {
            sb.append(t.sha256Hex).append("  ").append(t.tileKey.relativeTilePath).append('\n')
        }
        return sb.toString()
    }

    /** Parses a `*.sha256` checksum index into `relativeTilePath -> sha256Hex`. */
    fun parseChecksumIndex(path: Path): Map<String, String> {
        if (!Files.exists(path)) return emptyMap()
        val entries = LinkedHashMap<String, String>()
        Files.newBufferedReader(path, Charsets.UTF_8).useLines { lines ->
            lines.forEachIndexed { idx, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                require(parseChecksumEntry(line, entries)) {
                    "Malformed checksum index line ${idx + 1} in $path: '$line'"
                }
            }
        }
        return entries
    }

    internal fun parseChecksumEntry(line: String, entries: MutableMap<String, String>): Boolean {
        val parts = line.split(Regex("""\s+"""), limit = 2)
        val validEntry = parts.size == 2 &&
            parts[0].length == 64 &&
            SHA256_HEX_REGEX.matches(parts[0]) &&
            isValidCanonicalTilePath(parts[1])
        if (validEntry) entries[parts[1]] = parts[0].lowercase(Locale.ROOT)
        return validEntry
    }

    /**
     * Validates a complete canonical SLIM relative tile path (`<z>/<x>/<y>.slim.gz`, e.g.
     * `12/655/1583.slim.gz`) with non-negative canonical integers in valid slippy-tile bounds.
     * Rejects truncated journal tails like `12/655/1583.sli` or stray paths.
     */
    fun isValidCanonicalTilePath(path: String): Boolean {
        val m = CANONICAL_TILE_PATH_REGEX.matchEntire(path) ?: return false
        val z = m.groupValues[1].toIntOrNull() ?: return false
        if (z !in 0..20) return false
        val maxCoord = 1 shl z
        val x = m.groupValues[2].toIntOrNull() ?: return false
        val y = m.groupValues[3].toIntOrNull() ?: return false
        return x in 0 until maxCoord && y in 0 until maxCoord
    }

    fun isValidChecksumFileName(
        fileName: String,
        allowedRegionGroups: Set<String> = RegionCatalog.REGION_GROUPS.keys
    ): Boolean {
        if (fileName == COMBINED_INDEX_NAME) return true
        if (!fileName.endsWith(".sha256")) return false
        return fileName.removeSuffix(".sha256") in allowedRegionGroups
    }

    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")
    private val CANONICAL_TILE_PATH_REGEX = Regex("""^(0|[1-9]\d{0,1})/(0|[1-9]\d{0,6})/(0|[1-9]\d{0,6})\.slim\.gz$""")
}
