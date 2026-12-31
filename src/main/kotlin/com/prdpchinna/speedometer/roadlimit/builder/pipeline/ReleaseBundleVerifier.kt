package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.model.TileKey
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs

data class BundleVerificationResult(
    val release: String,
    val tileLayout: TileLayoutMode,
    val regionIds: List<String>,
    val verifiedTileCount: Int,
    val totalCompressedBytes: Long,
    val totalRoadSegments: Long,
    val combinedChecksumIndexSha256: String,
    val regionalChecksums: Map<String, String>,
    val auditReport: ReleaseAuditReport,
    val canonicalAuditBytes: ByteArray,
    val canonicalAuditSha256: String,
    val allowlistedRelativePaths: List<String>,
    val checksumsByRelativePath: Map<String, String>
)

/**
 * Verifies and packages SLIM v1 release bundles.
 *
 * - Builds an **exact allowlisted artifact inventory** (never including hidden dotfiles such as
 *   `.slim-builder-owned` which `actions/upload-artifact` excludes by default).
 * - Verifies `v1/manifest.json` <-> `v1/<release>/dataset-manifest.json` corpus parity,
 *   every regional/combined checksum index, every `.slim.gz` tile SHA-256 on disk, and
 *   audit JSON metrics (`tileCount`, `totalCompressedBytes`, `totalRoadSegments`, `denseMetroStats`)
 *   against the actual decoded tiles on disk.
 * - Supports packaging/unpacking a single deterministic `.tar` release bundle for GitHub
 *   Artifact Attestations (`actions/attest-build-provenance@v2`).
 */
object ReleaseBundleVerifier {

    const val BUNDLE_CHECKSUMS_FILENAME = "RELEASE-ARTIFACTS.sha256"
    private val SHA256_REGEX = Regex("""^[0-9a-f]{64}$""")
    private val TILE_REL_PATH_REGEX = Regex("""^(\d+)/(\d+)/(\d+)\.slim\.gz$""")

    @Suppress("UNCHECKED_CAST")
    fun verifyBundle(
        releaseRoot: Path,
        release: String,
        tileLayout: TileLayoutMode = TileLayoutMode.RELEASE,
        requireAllLaunchRegions: Boolean = false,
        verifyAuditAgainstTiles: Boolean = true
    ): BundleVerificationResult {
        ManifestBuildConfig.validateReleaseTag(release)
        val v1Dir = releaseRoot.resolve("v1")
        val releaseDir = v1Dir.resolve(release)
        val tilesDir = releaseDir.resolve("tiles")
        val manifestPath = v1Dir.resolve("manifest.json")
        val datasetManifestPath = releaseDir.resolve(ManifestBuilder.DATASET_MANIFEST_NAME)
        val auditJsonPath = releaseRoot.resolve("audit").resolve("$release-audit.json")
        val auditMdPath = releaseRoot.resolve("audit").resolve("$release-audit.md")

        val local = validateReleaseFiles(releaseRoot, release, tileLayout, requireAllLaunchRegions)
        require(Files.isRegularFile(datasetManifestPath)) {
            "Missing immutable dataset manifest at $datasetManifestPath"
        }
        require(Files.isRegularFile(auditJsonPath)) {
            "Missing release audit JSON at $auditJsonPath"
        }

        // Cross-verify dataset-manifest.json against manifest.json on all immutable corpus fields
        val manifestBytes = Files.readAllBytes(manifestPath)
        val manifestMap = JsonCodec.parseObject(manifestBytes.toString(Charsets.UTF_8))
        val dmBytes = Files.readAllBytes(datasetManifestPath)
        val dmMap = JsonCodec.parseObject(dmBytes.toString(Charsets.UTF_8))
        require(dmMap["format"] == ManifestBuildConfig.DATASET_MANIFEST_FORMAT_ID) {
            "Unexpected dataset-manifest format '${dmMap["format"]}'"
        }
        for (forbidden in listOf("betaKillSwitch", "disabledRegions", "minAppVersion", "deliveryMode", "controlRevision")) {
            require(!dmMap.containsKey(forbidden)) {
                "Immutable dataset-manifest.json must not contain operational control field '$forbidden'"
            }
        }
        for (sharedField in listOf(
            "formatVersion",
            "release",
            "tileZoom",
            "tileLayout",
            "tileUrlTemplate",
            "combinedChecksumIndexPath",
            "combinedChecksumIndexSha256",
            "totalTileCount",
            "totalCompressedBytes",
            "regions"
        )) {
            require(dmMap[sharedField] == manifestMap[sharedField]) {
                "dataset-manifest.json disagrees with manifest.json on immutable field '$sharedField'"
            }
        }

        val auditJsonBytes = Files.readAllBytes(auditJsonPath)
        val auditReport = AuditReporter.parseReleaseAuditJson(auditJsonBytes.toString(Charsets.UTF_8))
        require(auditReport.release == release) {
            "Audit JSON release '${auditReport.release}' != '$release'"
        }
        val canonicalAuditBytes = AuditReporter.formatCanonicalBaselineAuditJson(auditReport).toByteArray(Charsets.UTF_8)
        val canonicalAuditSha = HexUtil.sha256Hex(canonicalAuditBytes)

        val combinedIndex = local.index

        // Verify EVERY tile SHA-256 on disk and decode to verify audit JSON parity against real tiles
        val actualTileEntries = ArrayList<TileSizeEntry>(combinedIndex.size)
        val allowlistedChecksums = sortedMapOf<String, String>()
        allowlistedChecksums["v1/manifest.json"] = HexUtil.sha256Hex(manifestBytes)
        allowlistedChecksums["v1/$release/${ManifestBuilder.DATASET_MANIFEST_NAME}"] = HexUtil.sha256Hex(dmBytes)
        allowlistedChecksums["audit/$release-audit.json"] = HexUtil.sha256Hex(auditJsonBytes)
        if (Files.isRegularFile(auditMdPath)) {
            allowlistedChecksums["audit/$release-audit.md"] = HexUtil.sha256Hex(auditMdPath)
        }

        for (file in local.checksums) {
            allowlistedChecksums[file.relativePath] = file.sha256Hex
        }

        var actualTotalBytes = 0L
        var actualTotalSegments = 0L
        for ((relTilePath, expectedSha) in combinedIndex.entries.sortedBy { it.key }) {
            val tilePath = tilesDir.resolve(relTilePath)
            require(Files.isRegularFile(tilePath)) {
                "Tile listed in combined index missing on disk: $tilePath"
            }
            val tileBytes = Files.readAllBytes(tilePath)
            val actualSha = HexUtil.sha256Hex(tileBytes)
            require(actualSha == expectedSha) {
                "Tile digest verification failed for '$relTilePath': expected=$expectedSha actual=$actualSha"
            }
            allowlistedChecksums["v1/$release/tiles/$relTilePath"] = actualSha
            actualTotalBytes += tileBytes.size.toLong()

            if (verifyAuditAgainstTiles) {
                val tileKey = parseTileKey(relTilePath)
                val decoded = SlimTileCodec.decodeGzipped(tileBytes, tileKey)
                val roadCount = decoded.roads.size
                actualTotalSegments += roadCount.toLong()
                actualTileEntries += TileSizeEntry(
                    tileKey = tileKey,
                    compressedBytes = tileBytes.size.toLong(),
                    roadCount = roadCount
                )
            }
        }

        if (verifyAuditAgainstTiles) {
            val ts = auditReport.tileStats
            require(ts.tileCount == actualTileEntries.size) {
                "Audit tileStats.tileCount (${ts.tileCount}) != actual verified tiles on disk (${actualTileEntries.size})"
            }
            require(ts.totalCompressedBytes == actualTotalBytes) {
                "Audit tileStats.totalCompressedBytes (${ts.totalCompressedBytes}) != actual tile bytes on disk ($actualTotalBytes)"
            }
            require(ts.totalRoadSegments == actualTotalSegments) {
                "Audit tileStats.totalRoadSegments (${ts.totalRoadSegments}) != actual decoded road segments ($actualTotalSegments)"
            }
            val computedMetros = AuditReporter.computeDenseMetroStats(actualTileEntries).associateBy { it.id }
            val auditMetros = ts.denseMetroStats.associateBy { it.id }
            for ((metroId, expectedMetro) in computedMetros) {
                val reported = auditMetros[metroId]
                    ?: throw IllegalArgumentException(
                        "Audit tileStats.denseMetroStats missing populated dense metro '$metroId' " +
                            "(${expectedMetro.tileCount} tiles on disk)"
                    )
                require(reported.tileCount == expectedMetro.tileCount) {
                    "Audit denseMetroStats['$metroId'].tileCount (${reported.tileCount}) != actual (${expectedMetro.tileCount})"
                }
                require(abs(reported.p95Kb - expectedMetro.p95Kb) <= 0.05) {
                    "Audit denseMetroStats['$metroId'].p95Kb (${reported.p95Kb}) != actual (${expectedMetro.p95Kb})"
                }
            }
        }

        return BundleVerificationResult(
            release = release,
            tileLayout = tileLayout,
            regionIds = local.regionalChecksums.keys.toList(),
            verifiedTileCount = combinedIndex.size,
            totalCompressedBytes = actualTotalBytes,
            totalRoadSegments = actualTotalSegments,
            combinedChecksumIndexSha256 = local.combinedChecksumSha256,
            regionalChecksums = local.regionalChecksums,
            auditReport = auditReport,
            canonicalAuditBytes = canonicalAuditBytes,
            canonicalAuditSha256 = canonicalAuditSha,
            allowlistedRelativePaths = allowlistedChecksums.keys.toList(),
            checksumsByRelativePath = allowlistedChecksums
        )
    }

    /**
     * Writes deterministic GNU sha256sum-compatible `RELEASE-ARTIFACTS.sha256` strictly from the
     * allowlisted artifact inventory (ZERO `.slim-builder-owned` or hidden dotfiles).
     */
    fun writeBundleChecksums(targetPath: Path, verified: BundleVerificationResult): String {
        val sb = StringBuilder(verified.checksumsByRelativePath.size * 110)
        for ((relPath, sha) in verified.checksumsByRelativePath.entries.sortedBy { it.key }) {
            assertAllowlistedRelativePath(relPath)
            sb.append(sha).append("  ").append(relPath).append('\n')
        }
        val text = sb.toString()
        HexUtil.writeAtomicUtf8(targetPath, text)
        return HexUtil.sha256Hex(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * Verifies `RELEASE-ARTIFACTS.sha256` against both the allowlisted bundle inventory and files
     * on disk: rejects hidden files, path traversal, extra/missing entries, and any digest mismatch.
     */
    fun verifyBundleChecksums(checksumsPath: Path, releaseRoot: Path, verified: BundleVerificationResult) {
        require(Files.isRegularFile(checksumsPath)) {
            "Missing release bundle checksums file at $checksumsPath"
        }
        val parsed = parseBundleChecksums(Files.readString(checksumsPath, Charsets.UTF_8))
        require(parsed.isNotEmpty()) { "Release bundle checksums file $checksumsPath is empty" }
        val expected = verified.checksumsByRelativePath
        if (parsed.keys != expected.keys) {
            val missing = (expected.keys - parsed.keys).sorted()
            val extra = (parsed.keys - expected.keys).sorted()
            throw IllegalArgumentException(
                "Release bundle checksums inventory mismatch: missing=${missing.take(5)} (${missing.size}), " +
                    "unexpected=${extra.take(5)} (${extra.size})"
            )
        }
        for ((relPath, declaredSha) in parsed) {
            val actualSha = expected.getValue(relPath)
            require(declaredSha == actualSha) {
                "Release bundle checksum mismatch for '$relPath': declared=$declaredSha actual=$actualSha"
            }
            val diskPath = releaseRoot.resolve(relPath)
            require(Files.isRegularFile(diskPath)) {
                "Release bundle file listed in checksums missing on disk: $diskPath"
            }
        }
    }

    /**
     * Packages the exact allowlisted bundle files + `RELEASE-ARTIFACTS.sha256` into a single
     * deterministic POSIX USTAR `.tar` archive suitable for `actions/attest-build-provenance@v2`.
     */
    fun packageBundleTar(
        releaseRoot: Path,
        verified: BundleVerificationResult,
        tarOutPath: Path,
        checksumsPath: Path
    ): String {
        writeBundleChecksums(checksumsPath, verified)
        tarOutPath.parent?.let { Files.createDirectories(it) }
        val tmpTar = tarOutPath.resolveSibling(".${tarOutPath.fileName}.tmp")
        try {
            TarArchiveWriter(Files.newOutputStream(tmpTar)).use { tar ->
                tar.writeFile(BUNDLE_CHECKSUMS_FILENAME, checksumsPath)
                for (relPath in verified.allowlistedRelativePaths.sorted()) {
                    assertAllowlistedRelativePath(relPath)
                    val actualSha = tar.writeFile(relPath, releaseRoot.resolve(relPath))
                    val expectedSha = verified.checksumsByRelativePath.getValue(relPath)
                    require(actualSha == expectedSha) {
                        "Bundle file '$relPath' mutated during tar packaging: expected=$expectedSha actual=$actualSha"
                    }
                }
            }
            Files.move(
                tmpTar,
                tarOutPath,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmpTar, tarOutPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmpTar)
        }
        return HexUtil.sha256Hex(tarOutPath)
    }

    fun parseBundleChecksums(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((idx, rawLine) in text.split('\n').withIndex()) {
            val line = rawLine.removeSuffix("\r").trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("""\s+"""), limit = 2)
            require(parts.size == 2 && SHA256_REGEX.matches(parts[0].lowercase(Locale.ROOT))) {
                "Malformed bundle checksum line ${idx + 1}: '$line'"
            }
            val relPath = parts[1]
            assertAllowlistedRelativePath(relPath)
            require(result.putIfAbsent(relPath, parts[0].lowercase(Locale.ROOT)) == null) {
                "Duplicate path '$relPath' in bundle checksums"
            }
        }
        return result
    }

    private fun assertAllowlistedRelativePath(relPath: String) {
        require(relPath.isNotEmpty() && !relPath.startsWith("/") && !relPath.contains('\\')) {
            "Unsafe relative path in bundle: '$relPath'"
        }
        val segments = relPath.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") }) {
            "Hidden or traversal path forbidden in release bundle: '$relPath'"
        }
    }

    private fun parseTileKey(relTilePath: String): TileKey {
        val m = TILE_REL_PATH_REGEX.matchEntire(relTilePath)
            ?: throw IllegalArgumentException("Invalid relative tile path '$relTilePath'")
        return TileKey(
            zoom = m.groupValues[1].toInt(),
            x = m.groupValues[2].toInt(),
            y = m.groupValues[3].toInt()
        )
    }
}
