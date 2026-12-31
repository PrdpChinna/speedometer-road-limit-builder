package com.prdpchinna.speedometer.roadlimit.builder.osm

import java.io.EOFException

/**
 * Minimal zero-dependency protobuf wire-format decoder tailored for OSM `.osm.pbf` messages
 * (`BlobHeader`, `Blob`, `PrimitiveBlock`, `StringTable`, `PrimitiveGroup`, `DenseNodes`, `Node`, `Way`).
 *
 * Operates directly over a slice `[offset, end)` of a `ByteArray` without intermediate object
 * allocations.
 */
internal class ProtobufReader(
    private val data: ByteArray,
    start: Int = 0,
    private val end: Int = data.size
) {
    var pos: Int = start
        private set

    fun hasRemaining(): Boolean = pos < end

    fun readTag(): Int {
        if (pos >= end) return 0
        return readVarint32()
    }

    fun readVarint32(): Int = readVarint64().toInt()

    fun readVarint64(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= end) throw EOFException("Truncated varint at offset $pos")
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IllegalArgumentException("Malformed varint (> 10 bytes) at offset $pos")
    }

    fun readSignedVarint64(): Long = zigzagDecode64(readVarint64())

    fun readBytesSlice(): ByteSlice {
        val len = readVarint32()
        if (len < 0 || pos + len > end) {
            throw EOFException("Length-delimited field out of bounds: len=$len, pos=$pos, end=$end")
        }
        val sliceStart = pos
        pos += len
        return ByteSlice(data, sliceStart, sliceStart + len)
    }

    fun readBytes(): ByteArray {
        val slice = readBytesSlice()
        return data.copyOfRange(slice.start, slice.end)
    }

    fun readString(): String {
        val slice = readBytesSlice()
        return String(slice.data, slice.start, slice.length, Charsets.UTF_8)
    }

    fun skipField(wireType: Int) {
        when (wireType) {
            WIRE_VARINT -> readVarint64()
            WIRE_FIXED64 -> advance(8)
            WIRE_LENGTH_DELIMITED -> {
                val len = readVarint32()
                advance(len)
            }
            WIRE_FIXED32 -> advance(4)
            else -> throw IllegalArgumentException("Unsupported protobuf wire type: $wireType")
        }
    }

    private fun advance(count: Int) {
        if (count < 0 || pos + count > end) {
            throw EOFException("Field skip out of bounds: count=$count, pos=$pos, end=$end")
        }
        pos += count
    }

    companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5

        fun fieldNumber(tag: Int): Int = tag ushr 3
        fun wireType(tag: Int): Int = tag and 0x07

        fun zigzagDecode64(v: Long): Long = (v ushr 1) xor -(v and 1L)
        fun zigzagEncode64(v: Long): Long = (v shl 1) xor (v shr 63)

        fun zigzagDecode32(v: Int): Int = (v ushr 1) xor -(v and 1)
        fun zigzagEncode32(v: Int): Int = (v shl 1) xor (v shr 31)
    }
}

internal data class ByteSlice(val data: ByteArray, val start: Int, val end: Int) {
    val length: Int get() = end - start
    fun reader(): ProtobufReader = ProtobufReader(data, start, end)
}
