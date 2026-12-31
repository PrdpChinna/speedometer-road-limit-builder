package com.prdpchinna.speedometer.roadlimit.builder

import com.prdpchinna.speedometer.roadlimit.builder.codec.SlimTileCodec
import com.prdpchinna.speedometer.roadlimit.builder.geo.PolygonCountryBoundaryResolver
import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import com.prdpchinna.speedometer.roadlimit.builder.model.ExtractSpec
import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.AuditReporter
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.BorderTileMerger
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.BundleVerificationResult
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.DeliveryMode
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ExtractBuildConfig
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ExtractBuilder
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.GeofabrikFetcher
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.HexUtil
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ManifestBuildConfig
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ManifestBuilder
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ManifestControls
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ReleaseAuditReport
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.ReleaseBundleVerifier
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.TarArchiveReader
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.TileLayoutMode
import com.prdpchinna.speedometer.roadlimit.builder.pipeline.TileSizeEntry
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun cmdListExtracts(flags: Map<String, List<String>>) {
    val preset = flags.singleOrNull("preset") ?: "launch-all"
    val extracts = RegionCatalog.resolvePreset(preset)
    val format = flags.singleOrNull("format") ?: "text"
    if (format == "json-matrix") {
        val ids = extracts.joinToString(",") { "\"${it.id}\"" }
        println("[$ids]")
        return
    }
    for (e in extracts) {
        println("${e.id}\t${e.regionGroup}\t${e.countryCode}\t${e.signStyle}\t${e.pbfUrl}")
    }
}

internal fun cmdDownload(flags: Map<String, List<String>>) {
    val outDir = Path.of(flags.requireSingle("out-dir"))
    val specs = resolveExtractsFromFlags(flags)
    val baseUrl = flags.singleOrNull("geofabrik-url") ?: ExtractSpec.GEOFABRIK_BASE_URL
    val fetcher = GeofabrikFetcher(baseUrl = baseUrl)
    for (spec in specs) {
        val res = fetcher.downloadAndVerify(spec, outDir)
        val status = if (res.reusedCached) "CACHED (MD5 verified)" else "DOWNLOADED (MD5 verified)"
        println("[download] ${spec.id}: $status -> ${res.pbfPath} (md5=${res.md5Hex})")
    }
}

internal fun cmdBuildExtract(flags: Map<String, List<String>>) {
    val pbf = Path.of(flags.requireSingle("pbf"))
    val outDir = Path.of(flags.requireSingle("out-dir"))
    val extractIdFlag = flags.singleOrNull("extract-id")
    val catalogSpec = extractIdFlag?.let { RegionCatalog.findById(it) }

    val extractId = extractIdFlag ?: pbf.fileName.toString().removeSuffix(".osm.pbf")
    val regionGroup = flags.singleOrNull("region-group") ?: catalogSpec?.regionGroup ?: "custom"
    val countryCode = flags.singleOrNull("country") ?: catalogSpec?.countryCode
        ?: throw IllegalArgumentException("Specify --country <ISO2> or a catalog --extract-id")
    val displayName = flags.singleOrNull("display-name") ?: catalogSpec?.displayName ?: extractId
    val barePolicy = BareNumberPolicy.parse(flags.singleOrNull("bare-number-policy") ?: "quarantine-mph-regions")
    val threads = flags.singleOrNull("threads")?.toInt()
        ?: Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    val builder = ExtractBuilder()
    val metrics = builder.build(
        ExtractBuildConfig(
            pbfPath = pbf,
            outputDir = outDir,
            extractId = extractId,
            regionGroup = regionGroup,
            countryCode = countryCode,
            displayName = displayName,
            bareNumberPolicy = barePolicy,
            threads = threads
        )
    )
    println(
        String.format(
            Locale.US,
            "[build-extract] %s (%s): ways=%d/%d, tiles=%d, segments=%d, bytes=%d, tier1Coverage=%.1f%%, bareMphHits=%d",
            extractId,
            countryCode,
            metrics.includedWays,
            metrics.totalWaysSeen,
            metrics.tileCount,
            metrics.totalRoadSegments,
            metrics.totalTileBytes,
            metrics.tier1CorridorCoverage().taggedLengthPercent,
            metrics.bareNumberAudit.totalOccurrences
        )
    )
}

internal fun cmdMergeRelease(flags: Map<String, List<String>>) {
    val release = ManifestBuildConfig.validateReleaseTag(flags.requireSingle("release"))
    val outDir = Path.of(flags.requireSingle("out-dir"))
    val extractDirs = collectExtractDirs(flags)
    require(extractDirs.isNotEmpty()) { "Provide at least one --extract-dir or --extracts-root" }

    val minAppVersion = flags.positiveIntFlag("min-app-version", ManifestBuildConfig.DEFAULT_MIN_APP_VERSION)
    val betaKillSwitch = flags.booleanFlag("beta-kill-switch", default = false)
    val disabledRegions = flags.singleOrNull("disabled-regions")
        ?.let { ManifestControls.parseDisabledRegionsArg(it) }
        ?: emptyList()
    val deliveryMode = flags.singleOrNull("delivery-mode")
        ?.let { DeliveryMode.parse(it) }
        ?: DeliveryMode.NORMAL
    val tileLayout = TileLayoutMode.parse(flags.singleOrNull("tile-layout") ?: "release")
    val benchmarkDecodeN = flags.singleOrNull("benchmark-decode")?.toInt() ?: 0
    val derivativeDbUrl = flags.singleOrNull("derivative-db-url")
        ?: ManifestBuildConfig.DEFAULT_DERIVATIVE_DB_URL
    val boundaryResolver = flags.singleOrNull("country-boundaries")
        ?.takeIf { it.isNotBlank() }
        ?.let { PolygonCountryBoundaryResolver.fromGeoJsonFile(Path.of(it)) }

    val inputs = BorderTileMerger.discoverExtractInputs(extractDirs)
    val releaseTilesRoot = outDir.resolve("v1").resolve(release).resolve("tiles")
    val mergeResult = BorderTileMerger.merge(inputs, releaseTilesRoot, boundaryResolver)

    val generatedAtUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC))
    val manifestResult = ManifestBuilder.writeReleaseMetadata(
        config = ManifestBuildConfig(
            release = release,
            generatedAtUtc = generatedAtUtc,
            outputRoot = outDir,
            minAppVersion = minAppVersion,
            betaKillSwitch = betaKillSwitch,
            disabledRegions = disabledRegions,
            deliveryMode = deliveryMode,
            tileLayout = tileLayout,
            derivativeDatabaseUrl = derivativeDbUrl
        ),
        mergedTiles = mergeResult.tiles
    )

    val tileEntries = mergeResult.tiles.map {
        TileSizeEntry(it.tileKey, it.compressedBytes, it.roadCount)
    }
    val tileStats = AuditReporter.computeTileStats(
        tiles = tileEntries,
        tileFileResolver = { key -> releaseTilesRoot.resolve(key.relativeTilePath) },
        benchmarkTopN = benchmarkDecodeN
    )
    val auditReport = ReleaseAuditReport(
        release = release,
        generatedAtUtc = generatedAtUtc,
        extracts = inputs.mapNotNull { it.auditMetrics },
        tileStats = tileStats
    )
    val auditDir = outDir.resolve("audit")
    val auditJsonPath = auditDir.resolve("$release-audit.json")
    val auditMdPath = auditDir.resolve("$release-audit.md")
    AuditReporter.writeReleaseAuditJson(auditJsonPath, auditReport)
    HexUtil.writeAtomicUtf8(auditMdPath, AuditReporter.formatMarkdownSummary(auditReport))

    println(
        String.format(
            Locale.US,
            "[merge-release] release=%s tiles=%d (single=%d, borderMerged=%d), p95=%.2f KB, manifest=%s, audit=%s",
            release,
            mergeResult.tiles.size,
            mergeResult.singleSourceCount,
            mergeResult.borderMergedCount,
            tileStats.p95Kb,
            manifestResult.manifestPath,
            auditMdPath
        )
    )
}

internal fun cmdInspectTile(flags: Map<String, List<String>>) {
    val tilePath = Path.of(flags.requireSingle("tile"))
    val bytes = Files.readAllBytes(tilePath)
    val startNs = System.nanoTime()
    val tile = SlimTileCodec.decodeGzipped(bytes)
    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
    val explicitCount = tile.roads.count { it.hasExplicitLimit }
    val unlimitedCount = tile.roads.count { it.forwardLimit.isUnlimited || it.backwardLimit.isUnlimited }
    val maxCell = tile.microGrid.maxOfOrNull { it.size } ?: 0
    println("Tile: ${tile.tileKey.relativeTilePath}")
    println("Compressed bytes: ${bytes.size} (sha256=${HexUtil.sha256Hex(bytes)})")
    println(String.format(Locale.US, "Decode time: %.3f ms", elapsedMs))
    println("Roads: ${tile.roads.size} (explicit=$explicitCount, untagged=${tile.roads.size - explicitCount}, unlimited=$unlimitedCount)")
    println("Micro-grid: ${tile.gridSize}x${tile.gridSize} (max segments/cell=$maxCell)")
}

internal fun resolveExtractsFromFlags(flags: Map<String, List<String>>): List<ExtractSpec> {
    val explicitIds = flags["extract"].orEmpty()
    val preset = flags.singleOrNull("preset")
    val specs = LinkedHashMap<String, ExtractSpec>()
    if (preset != null) {
        for (s in RegionCatalog.resolvePreset(preset)) specs[s.id] = s
    }
    for (id in explicitIds) {
        val spec = RegionCatalog.findById(id)
            ?: throw IllegalArgumentException("Unknown extract id '$id'. Run 'list-extracts' to inspect valid IDs.")
        specs[spec.id] = spec
    }
    if (specs.isEmpty()) {
        throw IllegalArgumentException("Specify --preset <name> or one or more --extract <id>")
    }
    return specs.values.toList()
}

internal fun collectExtractDirs(flags: Map<String, List<String>>): List<Path> {
    val dirs = ArrayList<Path>()
    for (d in flags["extract-dir"].orEmpty()) {
        dirs.add(Path.of(d))
    }
    flags.singleOrNull("extracts-root")?.let { rootStr ->
        val root = Path.of(rootStr)
        if (Files.isDirectory(root)) {
            Files.list(root).use { stream ->
                stream.filter { Files.isDirectory(it) }.sorted().forEach { dirs.add(it) }
            }
        }
    }
    return dirs
}

internal fun parseFlags(args: List<String>): Map<String, List<String>> {
    val result = LinkedHashMap<String, MutableList<String>>()
    var i = 0
    while (i < args.size) {
        val token = args[i]
        if (!token.startsWith("--")) {
            throw IllegalArgumentException("Unexpected positional argument '$token'")
        }
        val body = token.removePrefix("--")
        val eqIdx = body.indexOf('=')
        if (eqIdx > 0) {
            val k = body.substring(0, eqIdx)
            val v = body.substring(eqIdx + 1)
            result.getOrPut(k) { ArrayList() }.add(v)
            i++
        } else {
            val next = args.getOrNull(i + 1)
            if (next == null || next.startsWith("--")) {
                result.getOrPut(body) { ArrayList() }.add("true")
                i++
            } else {
                result.getOrPut(body) { ArrayList() }.add(next)
                i += 2
            }
        }
    }
    return result
}

internal fun Map<String, List<String>>.singleOrNull(key: String): String? = this[key]?.lastOrNull()
internal fun Map<String, List<String>>.booleanFlag(key: String, default: Boolean = false): Boolean {
    val raw = singleOrNull(key) ?: return default
    return raw.lowercase().toBooleanStrictOrNull()
        ?: throw IllegalArgumentException("Invalid boolean value '$raw' for --$key (expected true or false)")
}
internal fun Map<String, List<String>>.positiveIntFlag(key: String, default: Int): Int {
    val raw = singleOrNull(key) ?: return default
    val v = raw.toIntOrNull()
        ?: throw IllegalArgumentException("Invalid integer value '$raw' for --$key")
    require(v > 0) { "--$key must be a positive integer, got $v" }
    return v
}
internal fun Map<String, List<String>>.nonNegativeIntFlag(key: String, default: Int): Int {
    val raw = singleOrNull(key) ?: return default
    val v = raw.toIntOrNull()
        ?: throw IllegalArgumentException("Invalid integer value '$raw' for --$key")
    require(v >= 0) { "--$key must be a non-negative integer, got $v" }
    return v
}
internal fun Map<String, List<String>>.validateStrictFlags(
    command: String,
    allowed: Set<String>,
    repeatable: Set<String> = emptySet()
) {
    for ((key, values) in this) {
        if (key !in allowed) {
            throw IllegalArgumentException(
                "Unknown option '--$key' for command '$command' (allowed: ${allowed.sorted().joinToString(", ") { "--$it" }})"
            )
        }
        if (key !in repeatable && values.size > 1) {
            throw IllegalArgumentException("Duplicate option '--$key' for command '$command'")
        }
    }
}
internal fun Map<String, List<String>>.requireSingle(key: String): String =
    singleOrNull(key) ?: throw IllegalArgumentException("Missing required option --$key")

internal fun verifyLocalBundle(flags: Map<String, List<String>>): BundleVerificationResult {
    val releaseRoot = Path.of(flags.requireSingle("release-root"))
    val release = ManifestBuildConfig.validateReleaseTag(flags.requireSingle("release"))
    val tileLayout = TileLayoutMode.parse(flags.singleOrNull("tile-layout") ?: "release")
    val requireAllLaunchRegions = flags.booleanFlag("require-all-launch-regions", default = false)
    val skipAuditTileCheck = flags.booleanFlag("skip-audit-tile-check", default = false)

    flags.singleOrNull("unpack-bundle-tar")?.takeIf { it.isNotBlank() }?.let { tarStr ->
        val extracted = TarArchiveReader.extractTo(Path.of(tarStr), releaseRoot)
        println("[verify-release-bundle] Extracted ${extracted.size} allowlisted entries from '$tarStr'")
    }

    val verified = ReleaseBundleVerifier.verifyBundle(
        releaseRoot = releaseRoot,
        release = release,
        tileLayout = tileLayout,
        requireAllLaunchRegions = requireAllLaunchRegions,
        verifyAuditAgainstTiles = !skipAuditTileCheck
    )

    flags.singleOrNull("verify-bundle-checksums")?.takeIf { it.isNotBlank() }?.let { sumsStr ->
        ReleaseBundleVerifier.verifyBundleChecksums(Path.of(sumsStr), releaseRoot, verified)
    }

    val writeChecksumsPath = flags.singleOrNull("write-bundle-checksums")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    val packageTarPath = flags.singleOrNull("package-bundle-tar")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    if (packageTarPath != null) {
        val sumsTarget = writeChecksumsPath ?: releaseRoot.resolve(ReleaseBundleVerifier.BUNDLE_CHECKSUMS_FILENAME)
        val tarSha = ReleaseBundleVerifier.packageBundleTar(
            releaseRoot = releaseRoot,
            verified = verified,
            tarOutPath = packageTarPath,
            checksumsPath = sumsTarget
        )
        println(
            "[verify-release-bundle] Packaged attested bundle tar='$packageTarPath' " +
                "sha256=$tarSha files=${verified.allowlistedRelativePaths.size}"
        )
    } else if (writeChecksumsPath != null) {
        val sumsSha = ReleaseBundleVerifier.writeBundleChecksums(writeChecksumsPath, verified)
        println(
            "[verify-release-bundle] Wrote allowlisted bundle checksums='$writeChecksumsPath' " +
                "sha256=$sumsSha entries=${verified.allowlistedRelativePaths.size}"
        )
    }

    return verified
}
