package com.prdpchinna.speedometer.roadlimit.builder

import com.prdpchinna.speedometer.roadlimit.builder.testutil.TestPbfWriter
import com.prdpchinna.speedometer.roadlimit.builder.testutil.TestPbfWriter.TestNode
import com.prdpchinna.speedometer.roadlimit.builder.testutil.TestPbfWriter.TestWay
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class LocalBuildTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun buildVerifyPackageAndDetectCorruptTile() {
        val root = temp.root.toPath()
        val input = root.resolve("sample.osm.pbf")
        val built = root.resolve("built")
        val out = root.resolve("out")
        TestPbfWriter.writePbf(
            input,
            listOf(TestNode(1, 39.1, -75.5), TestNode(2, 39.101, -75.501)),
            listOf(TestWay(10, listOf(1, 2), mapOf("highway" to "primary", "maxspeed" to "40 mph")))
        )
        runCli(arrayOf("build-extract", "--pbf", input.toString(), "--extract-id", "us-delaware",
            "--out-dir", built.resolve("us-delaware").toString()))
        runCli(arrayOf("merge-release", "--extracts-root", built.toString(), "--release", "2027-01",
            "--out-dir", out.toString()))
        val verify = arrayOf("verify-release-bundle", "--release-root", out.toString(), "--release", "2027-01")
        val archive = root.resolve("tiles.tar")
        runCli(verify + arrayOf("--package-bundle-tar", archive.toString(),
            "--write-bundle-checksums", root.resolve("checksums.txt").toString()))
        assertTrue(Files.size(archive) > 0)
        val tile = Files.walk(out).use { files -> files.filter { it.toString().endsWith(".slim.gz") }.findFirst().get() }
        Files.write(tile, ByteArray(Files.size(tile).toInt()))
        assertThrows(IllegalArgumentException::class.java) { runCli(verify) }
    }
}
