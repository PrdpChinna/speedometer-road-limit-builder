package com.prdpchinna.speedometer.roadlimit.builder.osm

import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.BitSet
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.Inflater

/**
 * One contiguous resolved coordinate run of an OSM way.
 *
 * Splitting at missing interior node references guarantees we never fabricate a straight
 * synthetic edge across an unreferenced gap.
 */
data class ResolvedWayRun(
    val lats: DoubleArray,
    val lons: DoubleArray,
    val isJunction: BooleanArray
)

/**
 * Resolved drivable OSM way yielded by [OsmPbfReader.streamDrivableWays].
 *
 * Parallel primitive arrays per contiguous [ResolvedWayRun] avoid per-vertex object boxing when
 * streaming millions of ways.
 */
data class ResolvedRoadWay(
    val wayId: Long,
    val tags: ParsedRoadTags,
    val runs: List<ResolvedWayRun>
)

data class PbfScanSummary(
    val totalWaysSeen: Long,
    val includedWays: Long,
    val excludedByReason: Map<WayExclusionReason, Long>,
    val missingNodeRefsDropped: Long,
    val uniqueRoadNodes: Int
)

/**
 * Memory-bounded, parallel three-pass reader for node-referenced OSM PBF extracts.
 *
 * 1. **Pass 1 (Ways discovery & road-node collection):** Scans `OSMData` blobs in parallel,
 *    classifies which blobs contain nodes vs. ways, evaluates road tags, and collects ONLY the
 *    `nodeId`s referenced by included drivable ways into a compact primitive hash table while
 *    tracking junction nodes (`refCount >= 2` across drivable ways or way endpoints).
 * 2. **Pass 2 (Coordinate resolution):** Reads only node-bearing blobs in parallel and populates
 *    compact `latE7: IntArray` / `lonE7: IntArray` solely for the sorted road `nodeId`s.
 * 3. **Pass 3 (Way emission):** Reads only way-bearing blobs, resolves coordinates and junction
 *    flags for each included drivable way, and streams [ResolvedRoadWay] objects to the callback.
 */
class OsmPbfReader(
    private val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    private val nodeTableSpillThresholdEntries: Int = PrimitiveNodeRefTable.DEFAULT_SPILL_THRESHOLD_ENTRIES
) {

    fun streamDrivableWays(
        pbfPath: Path,
        countryCode: String,
        bareNumberPolicy: BareNumberPolicy,
        onWay: (ResolvedRoadWay) -> Unit
    ): PbfScanSummary {
        FileChannel.open(pbfPath, StandardOpenOption.READ).use { channel ->
            val blobs = indexOsmDataBlobs(channel)
            if (blobs.isEmpty()) {
                return PbfScanSummary(0L, 0L, emptyMap(), 0L, 0)
            }

            val executor = Executors.newFixedThreadPool(threads)
            try {
                // Pass 1: inspect blobs in bounded batches, tag node/way blobs, collect road node IDs
                val nodeBlobs = ArrayList<BlobEntry>()
                val wayBlobs = ArrayList<BlobEntry>()

                var totalWaysSeen = 0L
                var includedWays = 0L
                val excludedCounts = HashMap<WayExclusionReason, Long>()

                val batchSize = threads * 2
                val compacted = PrimitiveNodeRefTable(
                    spillThresholdEntries = nodeTableSpillThresholdEntries
                ).use { nodeTable ->
                    for (batchStart in blobs.indices step batchSize) {
                        val batchEnd = minOf(batchStart + batchSize, blobs.size)
                        val tasks = (batchStart until batchEnd).map { idx ->
                            val entry = blobs[idx]
                            Callable {
                                scanBlobForWaysPass1(
                                    channel = channel,
                                    entry = entry,
                                    countryCode = countryCode,
                                    bareNumberPolicy = bareNumberPolicy
                                )
                            }
                        }
                        val results = executor.invokeAll(tasks).map { it.get() }
                        for (res in results) {
                            if (res.hasNodes) nodeBlobs += res.entry
                            if (res.hasWays) wayBlobs += res.entry
                            totalWaysSeen += res.waysSeen
                            includedWays += res.includedWays
                            for ((reason, count) in res.excludedCounts) {
                                excludedCounts[reason] = (excludedCounts[reason] ?: 0L) + count
                            }
                            for (i in 0 until res.nodeRefCount) {
                                val packed = res.collectedRefs[i]
                                val nodeId = packed ushr 1
                                val isEndpoint = (packed and 1L) != 0L
                                nodeTable.recordReference(nodeId, isEndpoint)
                            }
                        }
                    }

                    // Compact node reference table into sorted primitive LongArray + BitSet
                    nodeTable.compactToSorted()
                }
                val sortedNodeIds = compacted.sortedNodeIds
                val junctionBits = compacted.junctionBits
                val latE7 = IntArray(sortedNodeIds.size) { MISSING_COORD }
                val lonE7 = IntArray(sortedNodeIds.size) { MISSING_COORD }

                // Pass 2: populate lat/lon ONLY for referenced road nodes
                if (sortedNodeIds.isNotEmpty() && nodeBlobs.isNotEmpty()) {
                    for (batchStart in nodeBlobs.indices step batchSize) {
                        val batchEnd = minOf(batchStart + batchSize, nodeBlobs.size)
                        val tasks = (batchStart until batchEnd).map { idx ->
                            val entry = nodeBlobs[idx]
                            Callable {
                                populateNodesPass2(channel, entry, sortedNodeIds, latE7, lonE7)
                            }
                        }
                        executor.invokeAll(tasks).forEach { it.get() }
                    }
                }

                // Pass 3: resolve included ways and invoke callback sequentially (deterministic order)
                var missingNodeRefsDropped = 0L
                for (batchStart in wayBlobs.indices step batchSize) {
                    val batchEnd = minOf(batchStart + batchSize, wayBlobs.size)
                    val tasks = (batchStart until batchEnd).map { idx ->
                        val entry = wayBlobs[idx]
                        Callable {
                            resolveWaysPass3(
                                channel = channel,
                                entry = entry,
                                countryCode = countryCode,
                                bareNumberPolicy = bareNumberPolicy,
                                sortedNodeIds = sortedNodeIds,
                                junctionBits = junctionBits,
                                latE7 = latE7,
                                lonE7 = lonE7
                            )
                        }
                    }
                    val batchResults = executor.invokeAll(tasks).map { it.get() }
                    for (batch in batchResults) {
                        missingNodeRefsDropped += batch.missingNodeRefs
                        for (way in batch.ways) {
                            onWay(way)
                        }
                    }
                }

                return PbfScanSummary(
                    totalWaysSeen = totalWaysSeen,
                    includedWays = includedWays,
                    excludedByReason = excludedCounts,
                    missingNodeRefsDropped = missingNodeRefsDropped,
                    uniqueRoadNodes = sortedNodeIds.size
                )
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private data class BlobEntry(val blobOffset: Long, val blobSize: Int)

    private data class Pass1BlobResult(
        val entry: BlobEntry,
        val hasNodes: Boolean,
        val hasWays: Boolean,
        val waysSeen: Long,
        val includedWays: Long,
        val excludedCounts: Map<WayExclusionReason, Long>,
        val collectedRefs: LongArray,
        val nodeRefCount: Int
    )

    private data class Pass3BlobResult(
        val ways: List<ResolvedRoadWay>,
        val missingNodeRefs: Long
    )

    private fun indexOsmDataBlobs(channel: FileChannel): List<BlobEntry> {
        val fileSize = channel.size()
        val entries = ArrayList<BlobEntry>()
        var offset = 0L
        val lenBuf = ByteBuffer.allocate(4)

        while (offset < fileSize) {
            if (offset + 4 > fileSize) {
                throw EOFException("Truncated BlobHeader length at offset $offset")
            }
            lenBuf.clear()
            readFully(channel, offset, lenBuf)
            lenBuf.flip()
            val headerLen = lenBuf.int
            if (headerLen <= 0 || headerLen > MAX_BLOB_HEADER_BYTES) {
                throw IllegalArgumentException("Invalid PBF BlobHeader length: $headerLen at offset $offset")
            }
            offset += 4

            val headerBytes = readFullyBytes(channel, offset, headerLen)
            offset += headerLen

            var type = ""
            var dataSize = -1
            val reader = ProtobufReader(headerBytes)
            while (reader.hasRemaining()) {
                val tag = reader.readTag()
                when (ProtobufReader.fieldNumber(tag)) {
                    1 -> type = reader.readString()
                    3 -> dataSize = reader.readVarint32()
                    else -> reader.skipField(ProtobufReader.wireType(tag))
                }
            }
            if (dataSize < 0 || dataSize > MAX_BLOB_BYTES || offset + dataSize > fileSize) {
                throw IllegalArgumentException("Invalid PBF Blob datasize=$dataSize at offset $offset")
            }
            if (type == "OSMData") {
                entries += BlobEntry(offset, dataSize)
            }
            offset += dataSize
        }
        return entries
    }

    private fun scanBlobForWaysPass1(
        channel: FileChannel,
        entry: BlobEntry,
        countryCode: String,
        bareNumberPolicy: BareNumberPolicy
    ): Pass1BlobResult {
        val payload = readAndDecompressBlob(channel, entry)
        val block = parsePrimitiveBlockHeader(payload)

        var hasNodes = false
        var hasWays = false
        var waysSeen = 0L
        var includedWays = 0L
        val excludedCounts = HashMap<WayExclusionReason, Long>()
        var refsBuffer = LongArray(0)
        var refCount = 0

        fun ensureCapacity(additional: Int) {
            val needed = refCount + additional
            if (needed <= refsBuffer.size) return
            val newSize = maxOf(needed, maxOf(256, refsBuffer.size * 2))
            refsBuffer = refsBuffer.copyOf(newSize)
        }

        val wayTags = HashMap<String, String>(16)
        val wayRefs = LongList(64)

        for (groupSlice in block.primitiveGroups) {
            val gr = groupSlice.reader()
            while (gr.hasRemaining()) {
                val tag = gr.readTag()
                val fieldNum = ProtobufReader.fieldNumber(tag)
                val wireType = ProtobufReader.wireType(tag)
                when (fieldNum) {
                    1, 2 -> {
                        hasNodes = true
                        gr.skipField(wireType)
                    }
                    3 -> {
                        hasWays = true
                        waysSeen++
                        val waySlice = gr.readBytesSlice()
                        wayTags.clear()
                        wayRefs.clear()
                        val parsed = parseWaySlice(waySlice, block.stringTable, wayTags, wayRefs)
                        if (parsed.hasEmbeddedLocations && parsed.nodeCount == 0) {
                            throw UnsupportedOperationException(
                                "OSM Way ${parsed.wayId} uses LocationsOnWays without node refs; " +
                                    "use standard node-referenced .osm.pbf extracts (e.g., Geofabrik)."
                            )
                        }
                        if (parsed.nodeCount >= 2) {
                            when (val eval = RoadTagParser.evaluate(wayTags, countryCode, bareNumberPolicy)) {
                                is WayTagEvaluation.Excluded -> {
                                    excludedCounts[eval.reason] = (excludedCounts[eval.reason] ?: 0L) + 1L
                                }
                                is WayTagEvaluation.Included -> {
                                    includedWays++
                                    // If way already embeds LocationsOnWays we still collect node IDs harmlessly
                                    val count = wayRefs.size
                                    ensureCapacity(count)
                                    for (i in 0 until count) {
                                        val isEndpoint = (i == 0 || i == count - 1)
                                        val nid = wayRefs[i]
                                        if (nid > 0L) {
                                            refsBuffer[refCount++] = (nid shl 1) or (if (isEndpoint) 1L else 0L)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> gr.skipField(wireType)
                }
            }
        }

        return Pass1BlobResult(
            entry = entry,
            hasNodes = hasNodes,
            hasWays = hasWays,
            waysSeen = waysSeen,
            includedWays = includedWays,
            excludedCounts = excludedCounts,
            collectedRefs = refsBuffer,
            nodeRefCount = refCount
        )
    }

    private fun populateNodesPass2(
        channel: FileChannel,
        entry: BlobEntry,
        sortedNodeIds: LongArray,
        latE7: IntArray,
        lonE7: IntArray
    ) {
        val payload = readAndDecompressBlob(channel, entry)
        val block = parsePrimitiveBlockHeader(payload)

        val ids = LongList(8192)
        val lats = LongList(8192)
        val lons = LongList(8192)

        for (groupSlice in block.primitiveGroups) {
            val gr = groupSlice.reader()
            while (gr.hasRemaining()) {
                val tag = gr.readTag()
                val fieldNum = ProtobufReader.fieldNumber(tag)
                val wireType = ProtobufReader.wireType(tag)
                when (fieldNum) {
                    1 -> {
                        val nodeSlice = gr.readBytesSlice()
                        decodeSingleNode(nodeSlice, block, sortedNodeIds, latE7, lonE7)
                    }
                    2 -> {
                        val denseSlice = gr.readBytesSlice()
                        ids.clear()
                        lats.clear()
                        lons.clear()
                        decodeDenseNodes(denseSlice, ids, lats, lons)
                        val count = minOf(ids.size, minOf(lats.size, lons.size))
                        var prevIdx = -1
                        for (i in 0 until count) {
                            val nid = ids[i]
                            val idx = findNodeIndex(sortedNodeIds, nid, prevIdx)
                            if (idx >= 0) {
                                prevIdx = idx
                                latE7[idx] = toE7(block.latOffset, block.granularity, lats[i])
                                lonE7[idx] = toE7(block.lonOffset, block.granularity, lons[i])
                            }
                        }
                    }
                    else -> gr.skipField(wireType)
                }
            }
        }
    }

    private fun resolveWaysPass3(
        channel: FileChannel,
        entry: BlobEntry,
        countryCode: String,
        bareNumberPolicy: BareNumberPolicy,
        sortedNodeIds: LongArray,
        junctionBits: BitSet,
        latE7: IntArray,
        lonE7: IntArray
    ): Pass3BlobResult {
        val payload = readAndDecompressBlob(channel, entry)
        val block = parsePrimitiveBlockHeader(payload)
        val resolved = ArrayList<ResolvedRoadWay>()
        var missingRefs = 0L

        val wayTags = HashMap<String, String>(16)
        val wayRefs = LongList(64)

        for (groupSlice in block.primitiveGroups) {
            val gr = groupSlice.reader()
            while (gr.hasRemaining()) {
                val tag = gr.readTag()
                val fieldNum = ProtobufReader.fieldNumber(tag)
                val wireType = ProtobufReader.wireType(tag)
                if (fieldNum == 3) {
                    val waySlice = gr.readBytesSlice()
                    wayTags.clear()
                    wayRefs.clear()
                    val parsed = parseWaySlice(waySlice, block.stringTable, wayTags, wayRefs)
                    if (parsed.nodeCount < 2 || parsed.wayId <= 0L) continue

                    val eval = RoadTagParser.evaluate(wayTags, countryCode, bareNumberPolicy)
                    if (eval !is WayTagEvaluation.Included) continue

                    val count = wayRefs.size
                    val runs = ArrayList<ResolvedWayRun>(1)
                    var runLats = DoubleArray(count)
                    var runLons = DoubleArray(count)
                    var runJunction = BooleanArray(count)
                    var runLen = 0

                    fun flushRun() {
                        if (runLen >= 2) {
                            runJunction[0] = true
                            runJunction[runLen - 1] = true
                            runs += ResolvedWayRun(
                                lats = if (runLen == runLats.size) runLats else runLats.copyOf(runLen),
                                lons = if (runLen == runLons.size) runLons else runLons.copyOf(runLen),
                                isJunction = if (runLen == runJunction.size) runJunction else runJunction.copyOf(runLen)
                            )
                            if (runLen == runLats.size) {
                                // Only allocate fresh buffers if another run could follow
                                runLats = DoubleArray(0)
                                runLons = DoubleArray(0)
                                runJunction = BooleanArray(0)
                            }
                        }
                        runLen = 0
                    }

                    for (i in 0 until count) {
                        val nid = wayRefs[i]
                        val idx = Arrays.binarySearch(sortedNodeIds, nid)
                        if (idx >= 0 && latE7[idx] != MISSING_COORD && lonE7[idx] != MISSING_COORD) {
                            val remaining = count - i
                            if (runLen == runLats.size) {
                                val nextCap = maxOf(runLen + remaining, 4)
                                runLats = runLats.copyOf(nextCap)
                                runLons = runLons.copyOf(nextCap)
                                runJunction = runJunction.copyOf(nextCap)
                            }
                            runLats[runLen] = latE7[idx] * 1e-7
                            runLons[runLen] = lonE7[idx] * 1e-7
                            runJunction[runLen] = junctionBits.get(idx) || i == 0 || i == count - 1
                            runLen++
                        } else {
                            missingRefs++
                            flushRun()
                        }
                    }
                    flushRun()

                    if (runs.isNotEmpty()) {
                        resolved += ResolvedRoadWay(
                            wayId = parsed.wayId,
                            tags = eval.road,
                            runs = runs
                        )
                    }
                } else {
                    gr.skipField(wireType)
                }
            }
        }

        return Pass3BlobResult(resolved, missingRefs)
    }

    private data class PrimitiveBlockHeader(
        val stringTable: Array<String>,
        val primitiveGroups: List<ByteSlice>,
        val granularity: Int,
        val latOffset: Long,
        val lonOffset: Long
    )

    private fun parsePrimitiveBlockHeader(payload: ByteArray): PrimitiveBlockHeader {
        val r = ProtobufReader(payload)
        var strings = emptyArray<String>()
        val groups = ArrayList<ByteSlice>(4)
        var granularity = 100
        var latOffset = 0L
        var lonOffset = 0L

        while (r.hasRemaining()) {
            val tag = r.readTag()
            when (ProtobufReader.fieldNumber(tag)) {
                1 -> strings = parseStringTable(r.readBytesSlice())
                2 -> groups += r.readBytesSlice()
                17 -> granularity = r.readVarint32()
                19 -> latOffset = r.readVarint64()
                20 -> lonOffset = r.readVarint64()
                else -> r.skipField(ProtobufReader.wireType(tag))
            }
        }
        return PrimitiveBlockHeader(strings, groups, granularity, latOffset, lonOffset)
    }

    private fun parseStringTable(slice: ByteSlice): Array<String> {
        val list = ArrayList<String>(256)
        val r = slice.reader()
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (ProtobufReader.fieldNumber(tag) == 1) {
                list += r.readString()
            } else {
                r.skipField(ProtobufReader.wireType(tag))
            }
        }
        return list.toTypedArray()
    }

    private data class ParsedWayMeta(
        val wayId: Long,
        val nodeCount: Int,
        val hasEmbeddedLocations: Boolean
    )

    private fun parseWaySlice(
        slice: ByteSlice,
        stringTable: Array<String>,
        outTags: MutableMap<String, String>,
        outRefs: LongList
    ): ParsedWayMeta {
        val r = slice.reader()
        var wayId = 0L
        val keys = IntList(16)
        val vals = IntList(16)
        var runningRef = 0L
        var hasEmbeddedLocations = false

        while (r.hasRemaining()) {
            val tag = r.readTag()
            val fieldNum = ProtobufReader.fieldNumber(tag)
            val wireType = ProtobufReader.wireType(tag)
            when (fieldNum) {
                1 -> wayId = r.readVarint64()
                2 -> readIntListField(r, wireType, keys)
                3 -> readIntListField(r, wireType, vals)
                8 -> {
                    if (wireType == ProtobufReader.WIRE_LENGTH_DELIMITED) {
                        val packed = r.readBytesSlice().reader()
                        while (packed.hasRemaining()) {
                            runningRef += packed.readSignedVarint64()
                            outRefs.add(runningRef)
                        }
                    } else {
                        runningRef += r.readSignedVarint64()
                        outRefs.add(runningRef)
                    }
                }
                9, 10 -> {
                    hasEmbeddedLocations = true
                    r.skipField(wireType)
                }
                else -> r.skipField(wireType)
            }
        }

        val tagCount = minOf(keys.size, vals.size)
        for (i in 0 until tagCount) {
            val kIdx = keys[i]
            val vIdx = vals[i]
            if (kIdx in stringTable.indices && vIdx in stringTable.indices) {
                outTags[stringTable[kIdx]] = stringTable[vIdx]
            }
        }
        return ParsedWayMeta(wayId, outRefs.size, hasEmbeddedLocations)
    }

    private fun decodeSingleNode(
        slice: ByteSlice,
        block: PrimitiveBlockHeader,
        sortedNodeIds: LongArray,
        latE7: IntArray,
        lonE7: IntArray
    ) {
        val r = slice.reader()
        var id = 0L
        var rawLat = 0L
        var rawLon = 0L
        var hasLat = false
        var hasLon = false

        while (r.hasRemaining()) {
            val tag = r.readTag()
            when (ProtobufReader.fieldNumber(tag)) {
                1 -> id = r.readSignedVarint64()
                8 -> {
                    rawLat = r.readSignedVarint64()
                    hasLat = true
                }
                9 -> {
                    rawLon = r.readSignedVarint64()
                    hasLon = true
                }
                else -> r.skipField(ProtobufReader.wireType(tag))
            }
        }
        if (hasLat && hasLon && id > 0L) {
            val idx = Arrays.binarySearch(sortedNodeIds, id)
            if (idx >= 0) {
                latE7[idx] = toE7(block.latOffset, block.granularity, rawLat)
                lonE7[idx] = toE7(block.lonOffset, block.granularity, rawLon)
            }
        }
    }

    private fun decodeDenseNodes(
        slice: ByteSlice,
        outIds: LongList,
        outLats: LongList,
        outLons: LongList
    ) {
        val r = slice.reader()
        var runningId = 0L
        var runningLat = 0L
        var runningLon = 0L

        while (r.hasRemaining()) {
            val tag = r.readTag()
            val fieldNum = ProtobufReader.fieldNumber(tag)
            val wireType = ProtobufReader.wireType(tag)
            when (fieldNum) {
                1 -> runningId = readDeltaSignedListField(r, wireType, runningId, outIds)
                8 -> runningLat = readDeltaSignedListField(r, wireType, runningLat, outLats)
                9 -> runningLon = readDeltaSignedListField(r, wireType, runningLon, outLons)
                else -> r.skipField(wireType)
            }
        }
    }

    private fun readIntListField(r: ProtobufReader, wireType: Int, out: IntList) {
        if (wireType == ProtobufReader.WIRE_LENGTH_DELIMITED) {
            val packed = r.readBytesSlice().reader()
            while (packed.hasRemaining()) {
                out.add(packed.readVarint32())
            }
        } else {
            out.add(r.readVarint32())
        }
    }

    private fun readDeltaSignedListField(
        r: ProtobufReader,
        wireType: Int,
        initial: Long,
        out: LongList
    ): Long {
        var acc = initial
        if (wireType == ProtobufReader.WIRE_LENGTH_DELIMITED) {
            val packed = r.readBytesSlice().reader()
            while (packed.hasRemaining()) {
                acc += packed.readSignedVarint64()
                out.add(acc)
            }
        } else {
            acc += r.readSignedVarint64()
            out.add(acc)
        }
        return acc
    }

    private fun readAndDecompressBlob(channel: FileChannel, entry: BlobEntry): ByteArray {
        val blobBytes = readFullyBytes(channel, entry.blobOffset, entry.blobSize)
        val r = ProtobufReader(blobBytes)
        var rawSlice: ByteSlice? = null
        var rawSize = -1
        var zlibSlice: ByteSlice? = null

        while (r.hasRemaining()) {
            val tag = r.readTag()
            when (ProtobufReader.fieldNumber(tag)) {
                1 -> rawSlice = r.readBytesSlice()
                2 -> rawSize = r.readVarint32()
                3 -> zlibSlice = r.readBytesSlice()
                4, 5, 6, 7 -> throw UnsupportedOperationException(
                    "Unsupported PBF Blob compression field ${ProtobufReader.fieldNumber(tag)} (only raw/zlib supported)"
                )
                else -> r.skipField(ProtobufReader.wireType(tag))
            }
        }

        rawSlice?.let { return it.data.copyOfRange(it.start, it.end) }
        val z = zlibSlice ?: throw IllegalArgumentException("PBF Blob contains neither raw nor zlib_data")
        if (rawSize <= 0 || rawSize > MAX_DECOMPRESSED_BLOB_BYTES) {
            throw IllegalArgumentException("Invalid PBF Blob raw_size=$rawSize")
        }
        val out = ByteArray(rawSize)
        val inflater = Inflater()
        try {
            inflater.setInput(z.data, z.start, z.length)
            var written = 0
            while (!inflater.finished() && written < rawSize) {
                val n = inflater.inflate(out, written, rawSize - written)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                written += n
            }
            if (written != rawSize) {
                throw IllegalStateException("PBF zlib inflate size mismatch: expected=$rawSize actual=$written")
            }
            return out
        } finally {
            inflater.end()
        }
    }

    private fun findNodeIndex(sortedIds: LongArray, target: Long, prevIdx: Int): Int {
        // Fast path for monotonic DenseNodes: check immediately following index first
        val next = prevIdx + 1
        if (next in sortedIds.indices) {
            val nextVal = sortedIds[next]
            if (nextVal == target) return next
            if (nextVal > target) {
                return if (prevIdx >= 0 && sortedIds[prevIdx] < target) -1 else Arrays.binarySearch(sortedIds, target)
            }
        }
        val lo = if (next in sortedIds.indices) next else 0
        return Arrays.binarySearch(sortedIds, lo, sortedIds.size, target)
    }

    private fun toE7(offsetNano: Long, granularity: Int, rawValue: Long): Int {
        val nano = offsetNano + granularity.toLong() * rawValue
        return Math.round(nano / 100.0).toInt()
    }

    private fun readFullyBytes(channel: FileChannel, offset: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        val buf = ByteBuffer.wrap(bytes)
        readFully(channel, offset, buf)
        return bytes
    }

    private fun readFully(channel: FileChannel, startOffset: Long, buf: ByteBuffer) {
        var pos = startOffset
        while (buf.hasRemaining()) {
            val read = channel.read(buf, pos)
            if (read < 0) throw EOFException("Unexpected EOF at offset $pos")
            pos += read
        }
    }

    companion object {
        private const val MAX_BLOB_HEADER_BYTES = 64 * 1024
        private const val MAX_BLOB_BYTES = 32 * 1024 * 1024
        private const val MAX_DECOMPRESSED_BLOB_BYTES = 64 * 1024 * 1024
        private const val MISSING_COORD = Int.MIN_VALUE
    }
}

internal data class CompactedNodeIds(
    val sortedNodeIds: LongArray,
    val junctionBits: BitSet
)

/**
 * Sharded open-addressing primitive hash table with optional external bucketed disk spill
 * mapping OSM `nodeId` (> 0) -> `isJunction` flag.
 *
 * Guarantees:
 * - Probes for duplicate `nodeId` BEFORE growing or spilling so duplicate references at threshold
 *   never trigger unnecessary allocations.
 * - Uses [shardCount] independent shards so individual rehashes allocate only `1 / shardCount` of
 *   the total table instead of a monolithic 2× heap cliff.
 * - Spills deduplicated chunks into 64 hash-partitioned temp files once in-memory entries reach
 *   [spillThresholdEntries], then performs per-bucket deduplication + 64-way k-merge directly into
 *   the final sorted `LongArray` + `BitSet` with identical junction semantics.
 */
internal class PrimitiveNodeRefTable(
    initialShardCapacity: Int = 64,
    private val shardCount: Int = DEFAULT_SHARD_COUNT,
    private val spillThresholdEntries: Int = DEFAULT_SPILL_THRESHOLD_ENTRIES,
    private val spillParentDir: Path? = null
) : AutoCloseable {

    init {
        require(shardCount > 0 && (shardCount and (shardCount - 1)) == 0) {
            "shardCount must be a power of 2, got $shardCount"
        }
        require(spillThresholdEntries > 0) { "spillThresholdEntries must be positive" }
    }

    private val shardMask = shardCount - 1
    private val initialCap = nextPowerOfTwo(initialShardCapacity)
    private val shards = Array(shardCount) { LongArray(initialCap) }
    private val shardSizes = IntArray(shardCount)
    private val shardThresholds = IntArray(shardCount) { thresholdFor(initialCap) }

    private var inMemorySize: Int = 0
    private var spillDir: Path? = null
    private var rawBucketFiles: Array<Path>? = null
    private var rawBucketStreams: Array<DataOutputStream?>? = null
    private var spilledBucketCounts: IntArray? = null

    internal var rehashCount: Int = 0
        private set
    internal var spillCount: Int = 0
        private set

    fun recordReference(nodeId: Long, isEndpoint: Boolean) {
        if (nodeId <= 0L) return
        val h = mix(nodeId)
        val shardIdx = (h ushr 24) and shardMask

        // 1. Always probe for an existing duplicate BEFORE checking rehash/spill thresholds!
        val table = shards[shardIdx]
        val mask = table.size - 1
        var slot = h and mask
        while (true) {
            val existing = table[slot]
            if (existing == 0L) break
            if ((existing ushr 1) == nodeId) {
                // Referenced by >= 2 ways (or loop vertex) -> pinned junction node!
                table[slot] = existing or 1L
                return
            }
            slot = (slot + 1) and mask
        }

        // 2. Genuinely new node in current in-memory chunk: spill first if over heap budget
        if (inMemorySize >= spillThresholdEntries) {
            spillInMemoryToDisk()
            insertNewIntoEmptyShardSlot(nodeId, isEndpoint, h, shardIdx)
            return
        }

        // 3. Rehash ONLY this shard if it reached its load threshold
        if (shardSizes[shardIdx] >= shardThresholds[shardIdx]) {
            rehashShard(shardIdx)
            insertNewIntoEmptyShardSlot(nodeId, isEndpoint, h, shardIdx)
            return
        }

        table[slot] = (nodeId shl 1) or (if (isEndpoint) 1L else 0L)
        shardSizes[shardIdx]++
        inMemorySize++
    }

    private fun insertNewIntoEmptyShardSlot(nodeId: Long, isEndpoint: Boolean, hash: Int, shardIdx: Int) {
        val table = shards[shardIdx]
        val mask = table.size - 1
        var slot = hash and mask
        while (table[slot] != 0L) {
            slot = (slot + 1) and mask
        }
        table[slot] = (nodeId shl 1) or (if (isEndpoint) 1L else 0L)
        shardSizes[shardIdx]++
        inMemorySize++
    }

    fun compactToSorted(): CompactedNodeIds {
        if (spillCount == 0) {
            return compactInMemory()
        }
        return compactFromSpillBuckets()
    }

    private fun compactInMemory(): CompactedNodeIds {
        val packed = LongArray(inMemorySize)
        var out = 0
        for (s in 0 until shardCount) {
            val table = shards[s]
            for (entry in table) {
                if (entry != 0L) {
                    packed[out++] = entry
                }
            }
            // Release each shard immediately as we copy to minimize peak heap
            shards[s] = LongArray(0)
            shardSizes[s] = 0
        }
        inMemorySize = 0
        // Because nodeId lives in bits 1..62 (positive), sorting packed longs sorts strictly by nodeId
        Arrays.sort(packed, 0, out)
        val junctionBits = BitSet(out)
        for (i in 0 until out) {
            val v = packed[i]
            if ((v and 1L) != 0L) junctionBits.set(i)
            packed[i] = v ushr 1
        }
        return CompactedNodeIds(if (out == packed.size) packed else packed.copyOf(out), junctionBits)
    }

    private fun spillInMemoryToDisk() {
        ensureSpillInitialized()
        val files = rawBucketFiles!!
        val streams = rawBucketStreams!!
        val counts = spilledBucketCounts!!

        for (s in 0 until shardCount) {
            val table = shards[s]
            for (entry in table) {
                if (entry == 0L) continue
                val bucket = mix(entry ushr 1) and (SPILL_BUCKETS - 1)
                val out = streams[bucket] ?: DataOutputStream(
                    BufferedOutputStream(Files.newOutputStream(files[bucket]), 16 * 1024)
                ).also { streams[bucket] = it }
                out.writeLong(entry)
                counts[bucket]++
            }
            shards[s] = LongArray(initialCap)
            shardSizes[s] = 0
            shardThresholds[s] = thresholdFor(initialCap)
        }
        inMemorySize = 0
        spillCount++
    }

    private fun compactFromSpillBuckets(): CompactedNodeIds {
        if (inMemorySize > 0) {
            spillInMemoryToDisk()
        }
        // Release all shard arrays completely before bucket compaction
        for (s in 0 until shardCount) {
            shards[s] = LongArray(0)
            shardSizes[s] = 0
        }
        val streams = rawBucketStreams!!
        for (b in streams.indices) {
            streams[b]?.let {
                it.flush()
                it.close()
                streams[b] = null
            }
        }

        val dir = spillDir!!
        val rawFiles = rawBucketFiles!!
        val rawCounts = spilledBucketCounts!!
        val sortedFiles = arrayOfNulls<Path>(SPILL_BUCKETS)
        val sortedCounts = IntArray(SPILL_BUCKETS)
        var totalUnique = 0

        try {
            // Pass A: sort and deduplicate one hash bucket at a time (~1/64th of total nodes in RAM)
            for (b in 0 until SPILL_BUCKETS) {
                val count = rawCounts[b]
                if (count == 0) continue
                val rawFile = rawFiles[b]
                val buf = LongArray(count)
                DataInputStream(BufferedInputStream(Files.newInputStream(rawFile), 32 * 1024)).use { input ->
                    for (i in 0 until count) {
                        buf[i] = input.readLong()
                    }
                }
                Files.deleteIfExists(rawFile)
                Arrays.sort(buf)

                // Merge duplicates across spill chunks; any duplicate nodeId becomes a pinned junction!
                var unique = 0
                for (i in 0 until count) {
                    val curr = buf[i]
                    val currId = curr ushr 1
                    if (unique > 0 && (buf[unique - 1] ushr 1) == currId) {
                        buf[unique - 1] = buf[unique - 1] or curr or 1L
                    } else {
                        buf[unique++] = curr
                    }
                }

                val sortedFile = dir.resolve("sorted-$b.bin")
                DataOutputStream(BufferedOutputStream(Files.newOutputStream(sortedFile), 32 * 1024)).use { out ->
                    for (i in 0 until unique) {
                        out.writeLong(buf[i])
                    }
                }
                sortedFiles[b] = sortedFile
                sortedCounts[b] = unique
                totalUnique += unique
            }

            // Pass B: 64-way k-merge directly into final sortedNodeIds + junctionBits (no 2x copy)
            val sortedNodeIds = LongArray(totalUnique)
            val junctionBits = BitSet(totalUnique)
            val activeStreams = ArrayList<DataInputStream>(SPILL_BUCKETS)
            val heapPacked = LongArray(SPILL_BUCKETS)
            val heapStreamIdx = IntArray(SPILL_BUCKETS)
            val streamRemaining = IntArray(SPILL_BUCKETS)
            var heapSize = 0

            fun siftUp(idxStart: Int) {
                var idx = idxStart
                while (idx > 0) {
                    val parent = (idx - 1) ushr 1
                    if (heapPacked[idx] < heapPacked[parent]) {
                        val tp = heapPacked[idx]; heapPacked[idx] = heapPacked[parent]; heapPacked[parent] = tp
                        val ts = heapStreamIdx[idx]; heapStreamIdx[idx] = heapStreamIdx[parent]; heapStreamIdx[parent] = ts
                        idx = parent
                    } else {
                        break
                    }
                }
            }

            fun siftDown(idxStart: Int) {
                var idx = idxStart
                while (true) {
                    val left = (idx shl 1) + 1
                    if (left >= heapSize) break
                    val right = left + 1
                    val smallest = if (right < heapSize && heapPacked[right] < heapPacked[left]) right else left
                    if (heapPacked[smallest] < heapPacked[idx]) {
                        val tp = heapPacked[idx]; heapPacked[idx] = heapPacked[smallest]; heapPacked[smallest] = tp
                        val ts = heapStreamIdx[idx]; heapStreamIdx[idx] = heapStreamIdx[smallest]; heapStreamIdx[smallest] = ts
                        idx = smallest
                    } else {
                        break
                    }
                }
            }

            try {
                for (b in 0 until SPILL_BUCKETS) {
                    val f = sortedFiles[b] ?: continue
                    val rem = sortedCounts[b]
                    if (rem <= 0) continue
                    val streamIdx = activeStreams.size
                    val dis = DataInputStream(BufferedInputStream(Files.newInputStream(f), 8 * 1024))
                    activeStreams += dis
                    val first = dis.readLong()
                    streamRemaining[streamIdx] = rem - 1
                    heapPacked[heapSize] = first
                    heapStreamIdx[heapSize] = streamIdx
                    siftUp(heapSize)
                    heapSize++
                }

                var outIdx = 0
                while (heapSize > 0) {
                    val packed = heapPacked[0]
                    val streamIdx = heapStreamIdx[0]
                    sortedNodeIds[outIdx] = packed ushr 1
                    if ((packed and 1L) != 0L) junctionBits.set(outIdx)
                    outIdx++

                    if (streamRemaining[streamIdx] > 0) {
                        heapPacked[0] = activeStreams[streamIdx].readLong()
                        streamRemaining[streamIdx]--
                        siftDown(0)
                    } else {
                        heapSize--
                        if (heapSize > 0) {
                            heapPacked[0] = heapPacked[heapSize]
                            heapStreamIdx[0] = heapStreamIdx[heapSize]
                            siftDown(0)
                        }
                    }
                }
                return CompactedNodeIds(sortedNodeIds, junctionBits)
            } finally {
                activeStreams.forEach { runCatching { it.close() } }
            }
        } finally {
            sortedFiles.forEach { f -> if (f != null) runCatching { Files.deleteIfExists(f) } }
            close()
        }
    }

    private fun ensureSpillInitialized() {
        if (spillDir != null) return
        val dir = if (spillParentDir != null) {
            Files.createDirectories(spillParentDir)
            Files.createTempDirectory(spillParentDir, "slim-noderef-spill-")
        } else {
            Files.createTempDirectory("slim-noderef-spill-")
        }
        spillDir = dir
        rawBucketFiles = Array(SPILL_BUCKETS) { idx -> dir.resolve("raw-$idx.bin") }
        rawBucketStreams = arrayOfNulls(SPILL_BUCKETS)
        spilledBucketCounts = IntArray(SPILL_BUCKETS)
    }

    private fun rehashShard(shardIdx: Int) {
        val old = shards[shardIdx]
        val newCap = old.size * 2
        val next = LongArray(newCap)
        val nextMask = newCap - 1
        for (entry in old) {
            if (entry == 0L) continue
            var slot = mix(entry ushr 1) and nextMask
            while (next[slot] != 0L) {
                slot = (slot + 1) and nextMask
            }
            next[slot] = entry
        }
        shards[shardIdx] = next
        shardThresholds[shardIdx] = thresholdFor(newCap)
        rehashCount++
    }

    override fun close() {
        rawBucketStreams?.forEachIndexed { idx, s ->
            if (s != null) {
                runCatching { s.close() }
                rawBucketStreams!![idx] = null
            }
        }
        rawBucketFiles?.forEach { runCatching { Files.deleteIfExists(it) } }
        spillDir?.let { dir ->
            if (Files.isDirectory(dir)) {
                runCatching {
                    Files.list(dir).use { stream ->
                        stream.forEach { runCatching { Files.deleteIfExists(it) } }
                    }
                }
                runCatching { Files.deleteIfExists(dir) }
            }
        }
        spillDir = null
        rawBucketFiles = null
        rawBucketStreams = null
        spilledBucketCounts = null
    }

    private fun thresholdFor(capacity: Int): Int = ((capacity * 0.65).toInt()).coerceAtLeast(1)

    private fun mix(x: Long): Int {
        var h = x
        h = (h xor (h ushr 33)) * -0xae502812aa7333L
        h = (h xor (h ushr 33)) * -0x3b314601e57a13adL
        return (h xor (h ushr 33)).toInt()
    }

    private fun nextPowerOfTwo(v: Int): Int {
        var n = v.coerceAtLeast(16) - 1
        n = n or (n ushr 1)
        n = n or (n ushr 2)
        n = n or (n ushr 4)
        n = n or (n ushr 8)
        n = n or (n ushr 16)
        return n + 1
    }

    companion object {
        const val DEFAULT_SHARD_COUNT: Int = 64
        const val SPILL_BUCKETS: Int = 64
        /**
         * 16M unique in-memory entries across 64 shards (~200–256 MiB peak) before spilling to
         * hash-partitioned disk buckets, eliminating the 2 GiB -> 4 GiB monolithic rehash cliff.
         */
        const val DEFAULT_SPILL_THRESHOLD_ENTRIES: Int = 16_000_000
    }
}

internal class LongList(initialCapacity: Int = 32) {
    private var data = LongArray(initialCapacity)
    var size: Int = 0
        private set

    fun add(value: Long) {
        if (size == data.size) {
            data = data.copyOf(data.size * 2)
        }
        data[size++] = value
    }

    operator fun get(index: Int): Long = data[index]

    fun clear() {
        size = 0
    }
}

internal class IntList(initialCapacity: Int = 16) {
    private var data = IntArray(initialCapacity)
    var size: Int = 0
        private set

    fun add(value: Int) {
        if (size == data.size) {
            data = data.copyOf(data.size * 2)
        }
        data[size++] = value
    }

    operator fun get(index: Int): Int = data[index]

    fun clear() {
        size = 0
    }
}
