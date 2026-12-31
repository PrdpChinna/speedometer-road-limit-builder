package com.prdpchinna.speedometer.roadlimit.builder.testutil

import com.prdpchinna.speedometer.roadlimit.builder.osm.ProtobufReader
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater

/**
 * Minimal spec-compliant OSM `.osm.pbf` file writer for golden end-to-end tests.
 * Supports both `DenseNodes` and non-dense `Node` messages, configurable multi-blob chunking
 * (to exercise parallel/multi-batch PBF paths), and `LocationsOnWays` test fixtures.
 */
object TestPbfWriter {

    data class TestNode(val id: Long, val lat: Double, val lon: Double)
    data class TestWay(val id: Long, val nodeIds: List<Long>, val tags: Map<String, String>)

    fun writePbf(
        path: Path,
        nodes: List<TestNode>,
        ways: List<TestWay>,
        nodesPerBlob: Int = Int.MAX_VALUE,
        waysPerBlob: Int = Int.MAX_VALUE,
        useDenseNodes: Boolean = true
    ) {
        Files.createDirectories(path.parent)
        val out = ByteArrayOutputStream()

        // 1. OSMHeader block
        val headerPayload = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "OsmSchema-V0.6")
            if (useDenseNodes) writeStringField(this, 4, "DenseNodes")
        }.toByteArray()
        writeBlobBlock(out, "OSMHeader", headerPayload)

        // 2. Node OSMData block(s)
        if (nodes.isNotEmpty()) {
            val sortedNodes = nodes.sortedBy { it.id }
            val step = nodesPerBlob.coerceAtLeast(1)
            for (chunk in sortedNodes.chunked(step)) {
                val group = if (useDenseNodes) encodeDenseNodeGroup(chunk) else encodeSingleNodeGroup(chunk)
                val emptyStringTable = ByteArrayOutputStream().apply {
                    writeBytesField(this, 1, ByteArray(0))
                }.toByteArray()
                val block = ByteArrayOutputStream().apply {
                    writeBytesField(this, 1, emptyStringTable)
                    writeBytesField(this, 2, group)
                }.toByteArray()
                writeBlobBlock(out, "OSMData", block)
            }
        }

        // 3. Ways OSMData block(s)
        if (ways.isNotEmpty()) {
            val step = waysPerBlob.coerceAtLeast(1)
            for (chunk in ways.chunked(step)) {
                val stringPool = ArrayList<String>().apply { add("") }
                val stringIndex = HashMap<String, Int>().apply { put("", 0) }
                fun intern(s: String): Int = stringIndex.getOrPut(s) {
                    val idx = stringPool.size
                    stringPool.add(s)
                    idx
                }

                val groupBuf = ByteArrayOutputStream()
                for (w in chunk) {
                    val keysBuf = ByteArrayOutputStream()
                    val valsBuf = ByteArrayOutputStream()
                    for ((k, v) in w.tags) {
                        writeUVarint64(keysBuf, intern(k).toLong())
                        writeUVarint64(valsBuf, intern(v).toLong())
                    }
                    val refsBuf = ByteArrayOutputStream()
                    var prevRef = 0L
                    for (nid in w.nodeIds) {
                        writeUVarint64(refsBuf, ProtobufReader.zigzagEncode64(nid - prevRef))
                        prevRef = nid
                    }
                    val wayMsg = ByteArrayOutputStream().apply {
                        writeVarintField(this, 1, w.id)
                        if (keysBuf.size() > 0) writeBytesField(this, 2, keysBuf.toByteArray())
                        if (valsBuf.size() > 0) writeBytesField(this, 3, valsBuf.toByteArray())
                        writeBytesField(this, 8, refsBuf.toByteArray())
                    }.toByteArray()
                    writeBytesField(groupBuf, 3, wayMsg)
                }

                val stBuf = ByteArrayOutputStream()
                for (s in stringPool) {
                    writeBytesField(stBuf, 1, s.toByteArray(Charsets.UTF_8))
                }
                val block = ByteArrayOutputStream().apply {
                    writeBytesField(this, 1, stBuf.toByteArray())
                    writeBytesField(this, 2, groupBuf.toByteArray())
                }.toByteArray()
                writeBlobBlock(out, "OSMData", block)
            }
        }

        Files.write(path, out.toByteArray())
    }

    /** Writes a PBF way using Osmium `LocationsOnWays` fields (9/10) without field 8 (`refs`). */
    fun writeLocationsOnWaysPbf(path: Path, wayId: Long, tags: Map<String, String>) {
        Files.createDirectories(path.parent)
        val out = ByteArrayOutputStream()
        val headerPayload = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "OsmSchema-V0.6")
        }.toByteArray()
        writeBlobBlock(out, "OSMHeader", headerPayload)

        val stringPool = ArrayList<String>().apply { add("") }
        val stringIndex = HashMap<String, Int>().apply { put("", 0) }
        fun intern(s: String): Int = stringIndex.getOrPut(s) {
            val idx = stringPool.size
            stringPool.add(s)
            idx
        }
        val keysBuf = ByteArrayOutputStream()
        val valsBuf = ByteArrayOutputStream()
        for ((k, v) in tags) {
            writeUVarint64(keysBuf, intern(k).toLong())
            writeUVarint64(valsBuf, intern(v).toLong())
        }
        val latsBuf = ByteArrayOutputStream().apply {
            writeUVarint64(this, ProtobufReader.zigzagEncode64(129_716_000L))
            writeUVarint64(this, ProtobufReader.zigzagEncode64(10_000L))
        }
        val lonsBuf = ByteArrayOutputStream().apply {
            writeUVarint64(this, ProtobufReader.zigzagEncode64(775_946_000L))
            writeUVarint64(this, ProtobufReader.zigzagEncode64(10_000L))
        }
        val wayMsg = ByteArrayOutputStream().apply {
            writeVarintField(this, 1, wayId)
            writeBytesField(this, 2, keysBuf.toByteArray())
            writeBytesField(this, 3, valsBuf.toByteArray())
            writeBytesField(this, 9, latsBuf.toByteArray())
            writeBytesField(this, 10, lonsBuf.toByteArray())
        }.toByteArray()
        val group = ByteArrayOutputStream().apply {
            writeBytesField(this, 3, wayMsg)
        }.toByteArray()
        val stBuf = ByteArrayOutputStream()
        for (s in stringPool) writeBytesField(stBuf, 1, s.toByteArray(Charsets.UTF_8))
        val block = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, stBuf.toByteArray())
            writeBytesField(this, 2, group)
        }.toByteArray()
        writeBlobBlock(out, "OSMData", block)
        Files.write(path, out.toByteArray())
    }

    private fun encodeDenseNodeGroup(chunk: List<TestNode>): ByteArray {
        val idsBuf = ByteArrayOutputStream()
        val latsBuf = ByteArrayOutputStream()
        val lonsBuf = ByteArrayOutputStream()
        var prevId = 0L
        var prevLat = 0L
        var prevLon = 0L
        for (n in chunk) {
            val rawLat = Math.round(n.lat * 1e7)
            val rawLon = Math.round(n.lon * 1e7)
            writeUVarint64(idsBuf, ProtobufReader.zigzagEncode64(n.id - prevId))
            writeUVarint64(latsBuf, ProtobufReader.zigzagEncode64(rawLat - prevLat))
            writeUVarint64(lonsBuf, ProtobufReader.zigzagEncode64(rawLon - prevLon))
            prevId = n.id
            prevLat = rawLat
            prevLon = rawLon
        }
        val denseNodes = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, idsBuf.toByteArray())
            writeBytesField(this, 8, latsBuf.toByteArray())
            writeBytesField(this, 9, lonsBuf.toByteArray())
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeBytesField(this, 2, denseNodes)
        }.toByteArray()
    }

    private fun encodeSingleNodeGroup(chunk: List<TestNode>): ByteArray {
        val groupBuf = ByteArrayOutputStream()
        for (n in chunk) {
            val rawLat = Math.round(n.lat * 1e7)
            val rawLon = Math.round(n.lon * 1e7)
            val nodeMsg = ByteArrayOutputStream().apply {
                writeVarintField(this, 1, ProtobufReader.zigzagEncode64(n.id))
                writeVarintField(this, 8, ProtobufReader.zigzagEncode64(rawLat))
                writeVarintField(this, 9, ProtobufReader.zigzagEncode64(rawLon))
            }.toByteArray()
            writeBytesField(groupBuf, 1, nodeMsg)
        }
        return groupBuf.toByteArray()
    }

    private fun writeBlobBlock(out: ByteArrayOutputStream, type: String, payload: ByteArray) {
        val compressed = zlibCompress(payload)
        val blob = ByteArrayOutputStream().apply {
            writeVarintField(this, 2, payload.size.toLong())
            writeBytesField(this, 3, compressed)
        }.toByteArray()

        val header = ByteArrayOutputStream().apply {
            writeStringField(this, 1, type)
            writeVarintField(this, 3, blob.size.toLong())
        }.toByteArray()

        val lenBuf = ByteBuffer.allocate(4).putInt(header.size).array()
        out.write(lenBuf)
        out.write(header)
        out.write(blob)
    }

    private fun zlibCompress(raw: ByteArray): ByteArray {
        val deflater = Deflater()
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(raw.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNum: Int, value: Long) {
        writeUVarint64(out, ((fieldNum shl 3) or 0).toLong())
        writeUVarint64(out, value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNum: Int, value: String) {
        writeBytesField(out, fieldNum, value.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNum: Int, bytes: ByteArray) {
        writeUVarint64(out, ((fieldNum shl 3) or 2).toLong())
        writeUVarint64(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeUVarint64(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL).toInt()) or 0x80)
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }
}
