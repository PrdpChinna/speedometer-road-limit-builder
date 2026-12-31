package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimTile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal fun requireStrictBoolean(raw: Any?, fieldName: String): Boolean {
    require(raw is Boolean) { "Manifest '$fieldName' must be a JSON boolean, got $raw" }
    return raw
}

internal fun requireStrictPositiveInt(raw: Any?, fieldName: String): Int = when (raw) {
    is Int -> {
        require(raw > 0) { "Manifest '$fieldName' must be positive, got $raw" }
        raw
    }
    is Long -> {
        require(raw in 1L..Int.MAX_VALUE.toLong()) {
            "Manifest '$fieldName' out of positive Int range: $raw"
        }
        raw.toInt()
    }
    else -> throw IllegalArgumentException("Manifest '$fieldName' must be a positive integer, got $raw")
}

internal fun requireStrictNonNegativeInt(raw: Any?, fieldName: String): Int = when (raw) {
    is Int -> {
        require(raw >= 0) { "Manifest '$fieldName' must be non-negative, got $raw" }
        raw
    }
    is Long -> {
        require(raw in 0L..Int.MAX_VALUE.toLong()) {
            "Manifest '$fieldName' out of non-negative Int range: $raw"
        }
        raw.toInt()
    }
    else -> throw IllegalArgumentException("Manifest '$fieldName' must be a non-negative integer, got $raw")
}

internal fun requireStrictPositiveLong(raw: Any?, fieldName: String): Long = when (raw) {
    is Int -> {
        require(raw > 0) { "Manifest '$fieldName' must be positive, got $raw" }
        raw.toLong()
    }
    is Long -> {
        require(raw > 0L) { "Manifest '$fieldName' must be positive, got $raw" }
        raw
    }
    else -> throw IllegalArgumentException("Manifest '$fieldName' must be a positive integer, got $raw")
}

internal fun parseOptionalControlRevision(raw: Any?): Long = when (raw) {
    null -> 0L
    is Int -> {
        require(raw > 0) { "Manifest 'controlRevision' must be positive, got $raw" }
        raw.toLong()
    }
    is Long -> {
        require(raw > 0L) { "Manifest 'controlRevision' must be positive, got $raw" }
        raw
    }
    else -> throw IllegalArgumentException("Manifest 'controlRevision' must be a positive integer, got $raw")
}

internal data class ReleaseFile(
    val relativePath: String,
    val localPath: Path,
    val sha256Hex: String,
    val sizeBytes: Long
)

internal data class LocalRelease(
    val index: Map<String, String>,
    val checksums: List<ReleaseFile>,
    val manifest: ReleaseFile,
    val tilesDir: Path,
    val combinedChecksumSha256: String,
    val totalCompressedBytes: Long,
    val regionalChecksums: Map<String, String>
)

/** Validates manifest metadata, tile sizes and the union of regional checksum indexes on disk. */
@Suppress("UNCHECKED_CAST")
internal fun validateReleaseFiles(
    releaseRoot: Path,
    release: String,
    tileLayout: TileLayoutMode,
    requireAllLaunchRegions: Boolean
): LocalRelease {
    ManifestBuildConfig.validateReleaseTag(release)
    val v1Dir = releaseRoot.resolve("v1")
    val releaseDir = v1Dir.resolve(release)
    val tilesDir = releaseDir.resolve("tiles")
    val checksumsDir = releaseDir.resolve("checksums")
    val manifestPath = v1Dir.resolve("manifest.json")
    val combinedIndexPath = checksumsDir.resolve(ManifestBuilder.COMBINED_INDEX_NAME)

    require(Files.exists(manifestPath)) { "Missing manifest.json at $manifestPath" }
    require(Files.exists(combinedIndexPath)) { "Missing combined checksum index at $combinedIndexPath" }
    require(Files.isDirectory(tilesDir)) { "Missing tiles directory at $tilesDir" }

    val manifestBytes = Files.readAllBytes(manifestPath)
    val manifest = JsonCodec.parseObject(manifestBytes.toString(Charsets.UTF_8))

    val format = manifest["format"] as? String
    require(format == ManifestBuildConfig.FORMAT_ID) {
        "Manifest format mismatch: expected '${ManifestBuildConfig.FORMAT_ID}', got '$format'"
    }
    val formatVersion = (manifest["formatVersion"] as? Number)?.toInt()
    require(formatVersion == ManifestBuildConfig.FORMAT_VERSION) {
        "Manifest formatVersion mismatch: expected ${ManifestBuildConfig.FORMAT_VERSION}, got $formatVersion"
    }
    val manifestRelease = manifest["release"] as? String
    require(manifestRelease == release) {
        "Manifest release '$manifestRelease' does not match target release '${release}' " +
            "(mixed release root)"
    }
    val manifestLayout = manifest["tileLayout"] as? String
    require(manifestLayout == tileLayout.wireName) {
        "Manifest tileLayout '$manifestLayout' does not match expected tileLayout '${tileLayout.wireName}'"
    }
    val expectedTemplate = when (tileLayout) {
        TileLayoutMode.RELEASE -> "/v1/{release}/tiles/{z}/{x}/{y}.slim.gz"
        TileLayoutMode.CONTENT_ADDRESSED -> "/v1/objects/{sha256Prefix2}/{sha256}.slim.gz"
    }
    val actualTemplate = manifest["tileUrlTemplate"] as? String
    require(actualTemplate == expectedTemplate) {
        "Manifest tileUrlTemplate '$actualTemplate' does not match expected '$expectedTemplate'"
    }
    val tileZoom = (manifest["tileZoom"] as? Number)?.toInt()
    require(tileZoom == SlimTile.DEFAULT_ZOOM) {
        "Manifest tileZoom mismatch: expected ${SlimTile.DEFAULT_ZOOM}, got $tileZoom"
    }
    requireStrictPositiveInt(manifest["minAppVersion"], "minAppVersion")
    requireStrictBoolean(manifest["betaKillSwitch"], "betaKillSwitch")
    ManifestControls.parseOptionalDisabledRegionsJson(manifest["disabledRegions"])
    ManifestControls.parseOptionalDeliveryModeJson(manifest["deliveryMode"])
    if (manifest.containsKey("controlRevision")) {
        parseOptionalControlRevision(manifest["controlRevision"])
    }

    val expectedCombinedPath = "/v1/${release}/checksums/${ManifestBuilder.COMBINED_INDEX_NAME}"
    val manifestCombinedPath = manifest["combinedChecksumIndexPath"] as? String
    require(manifestCombinedPath == expectedCombinedPath) {
        "Manifest combinedChecksumIndexPath '$manifestCombinedPath' does not match '$expectedCombinedPath'"
    }
    val combinedBytes = Files.readAllBytes(combinedIndexPath)
    val actualCombinedSha = HexUtil.sha256Hex(combinedBytes)
    val manifestCombinedSha = (manifest["combinedChecksumIndexSha256"] as? String)?.lowercase(Locale.ROOT)
    require(actualCombinedSha == manifestCombinedSha) {
        "Combined checksum index SHA-256 mismatch: manifest=$manifestCombinedSha disk=$actualCombinedSha"
    }

    val currentIndex = ManifestBuilder.parseChecksumIndex(combinedIndexPath)
    val manifestTotalTiles = (manifest["totalTileCount"] as? Number)?.toInt()
        ?: throw IllegalArgumentException("Manifest missing totalTileCount")
    require(currentIndex.size == manifestTotalTiles) {
        "Combined checksum index tile count (${currentIndex.size}) != manifest totalTileCount ($manifestTotalTiles)"
    }

    // Verify every tile referenced by the combined index exists on disk and stays within codec caps
    var actualTotalTileBytes = 0L
    val tileSizesByRelPath = HashMap<String, Long>(currentIndex.size * 2)
    for ((relTilePath, _) in currentIndex) {
        val localFile = tilesDir.resolve(relTilePath)
        require(Files.isRegularFile(localFile)) { "Tile listed in index missing on disk: $localFile" }
        val size = Files.size(localFile)
        require(size in 1L..SlimTileCodec.MAX_COMPRESSED_BYTES.toLong()) {
            "Tile $relTilePath compressed size $size out of SLIM v1 cap [1..${SlimTileCodec.MAX_COMPRESSED_BYTES}]"
        }
        tileSizesByRelPath[relTilePath] = size
        actualTotalTileBytes += size
    }
    val manifestTotalBytes = (manifest["totalCompressedBytes"] as? Number)?.toLong()
        ?: throw IllegalArgumentException("Manifest missing totalCompressedBytes")
    require(actualTotalTileBytes == manifestTotalBytes) {
        "Total tile bytes on disk ($actualTotalTileBytes) != manifest totalCompressedBytes ($manifestTotalBytes)"
    }

    // Verify every regional checksum file referenced by the manifest exists, matches its SHA-256,
    // matches tile count & byte totals, and matches the combined index membership exactly.
    val regions = manifest["regions"] as? List<Map<String, Any?>>
        ?: throw IllegalArgumentException("Manifest missing 'regions' array")
    val expectedChecksumNames = LinkedHashSet<String>().apply { add(ManifestBuilder.COMBINED_INDEX_NAME) }
    val checksums = ArrayList<ReleaseFile>(regions.size + 1)
    checksums += ReleaseFile(
        relativePath = "v1/${release}/checksums/${ManifestBuilder.COMBINED_INDEX_NAME}",
        localPath = combinedIndexPath,
        sha256Hex = actualCombinedSha,
        sizeBytes = combinedBytes.size.toLong()
    )

    val regionalUnion = HashMap<String, String>(currentIndex.size * 2)
    for (region in regions) {
        val regionId = (region["id"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Region entry missing id")
        val expectedFileName = "$regionId.sha256"
        val expectedRelPath = "/v1/${release}/checksums/$expectedFileName"
        val manifestRegPath = region["checksumIndexPath"] as? String
        require(manifestRegPath == expectedRelPath) {
            "Region '$regionId' checksumIndexPath '$manifestRegPath' != '$expectedRelPath'"
        }
        val regionFile = checksumsDir.resolve(expectedFileName)
        require(Files.isRegularFile(regionFile)) {
            "Regional checksum index referenced by manifest is missing on disk: $regionFile"
        }
        val regBytes = Files.readAllBytes(regionFile)
        val actualRegSha = HexUtil.sha256Hex(regBytes)
        val expectedRegSha = (region["checksumIndexSha256"] as? String)?.lowercase(Locale.ROOT)
        require(actualRegSha == expectedRegSha) {
            "Regional checksum index '$expectedFileName' SHA-256 mismatch: manifest=$expectedRegSha disk=$actualRegSha"
        }

        val regEntries = ManifestBuilder.parseChecksumIndex(regionFile)
        val declaredTileCount = (region["tileCount"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("Region '$regionId' missing tileCount")
        require(regEntries.size == declaredTileCount) {
            "Region '$regionId' checksum entry count (${regEntries.size}) != manifest tileCount ($declaredTileCount)"
        }
        var regionBytesSum = 0L
        for ((relPath, sha) in regEntries) {
            val combinedSha = currentIndex[relPath]
            require(combinedSha == sha) {
                "Region '$regionId' entry $relPath ($sha) disagrees with combined index ($combinedSha)"
            }
            regionBytesSum += tileSizesByRelPath.getValue(relPath)
            regionalUnion[relPath] = sha
        }
        val declaredTotalBytes = (region["totalBytes"] as? Number)?.toLong()
            ?: throw IllegalArgumentException("Region '$regionId' missing totalBytes")
        require(regionBytesSum == declaredTotalBytes) {
            "Region '$regionId' tile bytes ($regionBytesSum) != manifest totalBytes ($declaredTotalBytes)"
        }

        require(expectedChecksumNames.add(expectedFileName)) {
            "Duplicate region checksum filename in manifest: $expectedFileName"
        }
        checksums += ReleaseFile(
            relativePath = "v1/${release}/checksums/$expectedFileName",
            localPath = regionFile,
            sha256Hex = actualRegSha,
            sizeBytes = regBytes.size.toLong()
        )
    }

    require(regionalUnion.keys == currentIndex.keys) {
        "Regional checksum union (${regionalUnion.size} tiles) does not match combined index (${currentIndex.size} tiles)"
    }

    // Reject stray `.sha256` files in checksumsDir (catches mixed/polluted release roots)
    Files.list(checksumsDir).use { stream ->
        stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sha256") }
            .forEach { file ->
                val name = file.fileName.toString()
                require(name in expectedChecksumNames) {
                    "Unexpected extraneous checksum file '$name' not referenced by manifest in $checksumsDir"
                }
            }
    }

    // Keep the combined index last.
    checksums.sortWith(
        compareBy<ReleaseFile> {
            it.localPath.fileName.toString() == ManifestBuilder.COMBINED_INDEX_NAME
        }.thenBy { it.relativePath }
    )

    val manifestObj = ReleaseFile(
        relativePath = "v1/manifest.json",
        localPath = manifestPath,
        sha256Hex = HexUtil.sha256Hex(manifestBytes),
        sizeBytes = manifestBytes.size.toLong()
    )

    val regionalChecksums = sortedMapOf<String, String>()
    for (cObj in checksums) {
        val name = cObj.localPath.fileName.toString()
        if (name != ManifestBuilder.COMBINED_INDEX_NAME) {
            regionalChecksums[name.removeSuffix(".sha256")] = cObj.sha256Hex
        }
    }
    if (requireAllLaunchRegions) {
        val missingRegions = RegionCatalog.REGION_GROUPS.keys
            .filter { it !in regionalChecksums.keys }
            .sorted()
        require(missingRegions.isEmpty()) {
            "Release requires all launch-all regions (${RegionCatalog.REGION_GROUPS.keys.sorted().joinToString(", ")}); " +
                "missing: ${missingRegions.joinToString(", ")}."
        }
    }
    require(currentIndex.isNotEmpty()) { "Release must contain at least one tile" }
    return LocalRelease(
        currentIndex, checksums, manifestObj, tilesDir, actualCombinedSha, actualTotalTileBytes, regionalChecksums
    )
}
