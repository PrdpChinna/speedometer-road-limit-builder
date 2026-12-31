package com.prdpchinna.speedometer.roadlimit.builder

import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        runCli(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("ERROR: ${e.message}")
        exitProcess(2)
    }
}

internal fun runCli(args: Array<String>) {
    val command = args.firstOrNull() ?: "help"
    val flags = parseFlags(args.drop(1))
    when (command) {
        "help", "-h", "--help" -> println(
            """
            road-limit-builder <command> [options]
              list-extracts --preset <name> [--format json-matrix]
              download --extract <id> --out-dir <directory>
              build-extract --pbf <file> --out-dir <directory> (--extract-id <id> | --country <ISO2>)
                            [--region-group <group>] [--bare-number-policy quarantine-mph-regions|osm-kmh] [--threads <n>]
              merge-release --release <tag> --out-dir <directory> (--extract-dir <directory> | --extracts-root <directory>)
                            [--tile-layout release|content-addressed] [--country-boundaries <geojson>]
                            [--min-app-version <n>] [--benchmark-decode <n>] [--derivative-db-url <url>]
              inspect-tile --tile <file>
              verify-release-bundle --release-root <directory> --release <tag> [--tile-layout release|content-addressed]
                                    [--write-bundle-checksums <file>] [--package-bundle-tar <file>]
            """.trimIndent()
        )
        "list-extracts" -> cmdListExtracts(flags)
        "download" -> cmdDownload(flags)
        "build-extract" -> cmdBuildExtract(flags)
        "merge-release" -> cmdMergeRelease(flags)
        "inspect-tile" -> cmdInspectTile(flags)
        "verify-release-bundle" -> {
            flags.validateStrictFlags(command, setOf(
                "release-root", "release", "tile-layout", "write-bundle-checksums",
                "verify-bundle-checksums", "package-bundle-tar"
            ))
            val verified = verifyLocalBundle(flags)
            println("Verified ${verified.verifiedTileCount} tiles for ${verified.release}")
        }
        else -> throw IllegalArgumentException("Unknown command '$command'. Run --help for usage.")
    }
}
