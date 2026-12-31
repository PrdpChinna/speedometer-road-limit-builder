package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Pure-JDK deterministic POSIX USTAR `.tar` streaming writer.
 *
 * Uses zero external libraries, fixed mtime/uid/gid/mode for reproducible digests, and streams
 * file contents directly in 64 KiB chunks so multi-hundred-MB regional tile archives never buffer
 * in JVM heap.
 */
class TarArchiveWriter(outputStream: OutputStream) : Closeable {

    private val out = BufferedOutputStream(outputStream, 65536)
    private var closed = false

    fun writeFile(entryName: String, sourcePath: Path): String {
        check(!closed) { "TarArchiveWriter is already closed" }
        val expectedSize = Files.size(sourcePath)
        writeHeader(entryName, expectedSize)

        val md = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        Files.newInputStream(sourcePath).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                md.update(buf, 0, n)
                copied += n
            }
        }
        require(copied == expectedSize) {
            "File '$sourcePath' changed size while writing tar entry '$entryName' ($copied != $expectedSize)"
        }
        writePadding(expectedSize)
        return HexUtil.toHex(md.digest())
    }

    fun writeBytes(entryName: String, bytes: ByteArray): String {
        check(!closed) { "TarArchiveWriter is already closed" }
        writeHeader(entryName, bytes.size.toLong())
        out.write(bytes)
        writePadding(bytes.size.toLong())
        return HexUtil.sha256Hex(bytes)
    }

    override fun close() {
        if (closed) return
        closed = true
        // Standard POSIX tar EOF marker: two 512-byte zero blocks
        out.write(ByteArray(BLOCK_SIZE * 2))
        out.flush()
        out.close()
    }

    private fun writeHeader(entryName: String, size: Long) {
        require(size >= 0L && size <= MAX_USTAR_FILE_SIZE) {
            "Tar entry '$entryName' size $size out of POSIX USTAR bounds"
        }
        require(entryName.isNotEmpty() && !entryName.startsWith("/") && !entryName.contains('\\')) {
            "Invalid tar entry path '$entryName'"
        }
        require(entryName.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "Unsafe tar entry path '$entryName'"
        }
        for (ch in entryName) {
            require(ch.code in 0x20..0x7E) {
                "Tar entry path '$entryName' must be printable ASCII"
            }
        }

        val (prefix, name) = splitUstarPath(entryName)
        val header = ByteArray(BLOCK_SIZE)

        putAscii(header, 0, 100, name)
        putOctal(header, 100, 8, 0b110_100_100L) // 0644
        putOctal(header, 108, 8, 0L) // uid
        putOctal(header, 116, 8, 0L) // gid
        putOctal(header, 124, 12, size) // size (11 octal digits + NUL)
        putOctal(header, 136, 12, 0L) // deterministic mtime = epoch 0
        // Checksum field (bytes 148..155) filled with ASCII spaces during sum computation
        for (i in 148 until 156) header[i] = 0x20
        header[156] = '0'.code.toByte() // regular file
        putAscii(header, 257, 6, "ustar") // magic + NUL
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()
        if (prefix.isNotEmpty()) {
            putAscii(header, 345, 155, prefix)
        }

        var checksum = 0L
        for (b in header) {
            checksum += (b.toInt() and 0xFF)
        }
        putChecksum(header, checksum)
        out.write(header)
    }

    private fun writePadding(size: Long) {
        val remainder = (size % BLOCK_SIZE).toInt()
        if (remainder != 0) {
            out.write(ZERO_BLOCK, 0, BLOCK_SIZE - remainder)
        }
    }

    private fun splitUstarPath(path: String): Pair<String, String> {
        if (path.length <= 100) return "" to path
        var splitIdx = path.lastIndexOf('/')
        while (splitIdx > 0) {
            val prefix = path.substring(0, splitIdx)
            val name = path.substring(splitIdx + 1)
            if (prefix.length <= 155 && name.length in 1..100) {
                return prefix to name
            }
            splitIdx = path.lastIndexOf('/', splitIdx - 1)
        }
        throw IllegalArgumentException("Tar entry path exceeds POSIX USTAR 255-char split limits: '$path'")
    }

    private fun putAscii(buf: ByteArray, offset: Int, maxLen: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        require(bytes.size <= maxLen) { "Field '$value' exceeds max length $maxLen" }
        System.arraycopy(bytes, 0, buf, offset, bytes.size)
    }

    private fun putOctal(buf: ByteArray, offset: Int, width: Int, value: Long) {
        val octal = value.toString(8)
        require(octal.length <= width - 1) { "Octal value $value exceeds width $width" }
        val padded = octal.padStart(width - 1, '0')
        for (i in padded.indices) {
            buf[offset + i] = padded[i].code.toByte()
        }
        buf[offset + width - 1] = 0
    }

    private fun putChecksum(buf: ByteArray, checksum: Long) {
        val octal = checksum.toString(8).padStart(6, '0')
        for (i in 0 until 6) {
            buf[148 + i] = octal[i].code.toByte()
        }
        buf[154] = 0
        buf[155] = 0x20
    }

    companion object {
        const val BLOCK_SIZE = 512
        private const val MAX_USTAR_FILE_SIZE = 8_589_934_591L // 8 GiB - 1 (11 octal digits)
        private val ZERO_BLOCK = ByteArray(BLOCK_SIZE)
    }
}

data class TarEntryInfo(
    val name: String,
    val sizeBytes: Long,
    val sha256Hex: String
)

/**
 * Pure-JDK POSIX USTAR `.tar` reader used to verify archive integrity and entries in tests.
 */
object TarArchiveReader {

    fun listEntries(tarPath: Path): List<TarEntryInfo> {
        val entries = ArrayList<TarEntryInfo>()
        BufferedInputStream(Files.newInputStream(tarPath), 65536).use { input ->
            val header = ByteArray(TarArchiveWriter.BLOCK_SIZE)
            val copyBuf = ByteArray(65536)
            while (true) {
                val read = readFullyOrEof(input, header)
                if (read == 0) break
                require(read == TarArchiveWriter.BLOCK_SIZE) {
                    "Truncated tar header ($read bytes) in $tarPath"
                }
                if (header.all { it == 0.toByte() }) {
                    break
                }
                verifyHeaderChecksum(header, tarPath)
                val namePart = readCString(header, 0, 100)
                val prefixPart = readCString(header, 345, 155)
                val fullName = if (prefixPart.isNotEmpty()) "$prefixPart/$namePart" else namePart
                val size = parseOctal(header, 124, 12)
                val md = MessageDigest.getInstance("SHA-256")
                var remaining = size
                while (remaining > 0L) {
                    val toRead = minOf(remaining, copyBuf.size.toLong()).toInt()
                    val n = input.read(copyBuf, 0, toRead)
                    if (n < 0) throw EOFException("Unexpected EOF inside tar entry '$fullName'")
                    md.update(copyBuf, 0, n)
                    remaining -= n
                }
                val padding = ((TarArchiveWriter.BLOCK_SIZE - (size % TarArchiveWriter.BLOCK_SIZE)) % TarArchiveWriter.BLOCK_SIZE).toInt()
                if (padding > 0) {
                    val padBuf = ByteArray(padding)
                    if (readFullyOrEof(input, padBuf) != padding) {
                        throw EOFException("Truncated tar padding after entry '$fullName'")
                    }
                }
                entries += TarEntryInfo(
                    name = fullName,
                    sizeBytes = size,
                    sha256Hex = HexUtil.toHex(md.digest())
                )
            }
        }
        return entries
    }

    /**
     * Safely extracts a POSIX USTAR `.tar` archive into [targetDir], rejecting non-regular file
     * entries, path traversal (`..`, absolute paths, backslashes), hidden dotfiles, and duplicate
     * entries.
     */
    fun extractTo(tarPath: Path, targetDir: Path): List<TarEntryInfo> {
        val normalizedTarget = targetDir.toAbsolutePath().normalize()
        Files.createDirectories(normalizedTarget)
        val entries = ArrayList<TarEntryInfo>()
        val seenNames = HashSet<String>()
        BufferedInputStream(Files.newInputStream(tarPath), 65536).use { input ->
            val header = ByteArray(TarArchiveWriter.BLOCK_SIZE)
            val copyBuf = ByteArray(65536)
            while (true) {
                val read = readFullyOrEof(input, header)
                if (read == 0) break
                require(read == TarArchiveWriter.BLOCK_SIZE) {
                    "Truncated tar header ($read bytes) in $tarPath"
                }
                if (header.all { it == 0.toByte() }) {
                    break
                }
                verifyHeaderChecksum(header, tarPath)
                val typeFlag = header[156].toInt().toChar()
                require(typeFlag == '0' || typeFlag == '\u0000') {
                    "Unsupported tar entry type '$typeFlag' in $tarPath (only regular files are allowed)"
                }
                val namePart = readCString(header, 0, 100)
                val prefixPart = readCString(header, 345, 155)
                val fullName = if (prefixPart.isNotEmpty()) "$prefixPart/$namePart" else namePart
                validateSafeExtractPath(fullName)
                require(seenNames.add(fullName)) {
                    "Duplicate tar entry '$fullName' in $tarPath"
                }
                val size = parseOctal(header, 124, 12)
                require(size >= 0L) { "Negative tar entry size for '$fullName'" }

                val dst = normalizedTarget.resolve(fullName).normalize()
                require(dst.startsWith(normalizedTarget) && dst != normalizedTarget) {
                    "Tar entry '$fullName' escapes extraction directory '$normalizedTarget'"
                }
                dst.parent?.let { Files.createDirectories(it) }

                val md = MessageDigest.getInstance("SHA-256")
                var remaining = size
                BufferedOutputStream(Files.newOutputStream(dst), 65536).use { out ->
                    while (remaining > 0L) {
                        val toRead = minOf(remaining, copyBuf.size.toLong()).toInt()
                        val n = input.read(copyBuf, 0, toRead)
                        if (n < 0) throw EOFException("Unexpected EOF inside tar entry '$fullName'")
                        out.write(copyBuf, 0, n)
                        md.update(copyBuf, 0, n)
                        remaining -= n
                    }
                }
                val padding = ((TarArchiveWriter.BLOCK_SIZE - (size % TarArchiveWriter.BLOCK_SIZE)) % TarArchiveWriter.BLOCK_SIZE).toInt()
                if (padding > 0) {
                    val padBuf = ByteArray(padding)
                    if (readFullyOrEof(input, padBuf) != padding) {
                        throw EOFException("Truncated tar padding after entry '$fullName'")
                    }
                }
                entries += TarEntryInfo(
                    name = fullName,
                    sizeBytes = size,
                    sha256Hex = HexUtil.toHex(md.digest())
                )
            }
        }
        return entries
    }

    private fun validateSafeExtractPath(entryName: String) {
        require(entryName.isNotEmpty() && !entryName.startsWith("/") && !entryName.contains('\\')) {
            "Unsafe tar entry path '$entryName'"
        }
        val segments = entryName.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") }) {
            "Unsafe or hidden tar entry path '$entryName'"
        }
    }

    private fun readFullyOrEof(input: BufferedInputStream, target: ByteArray): Int {
        var offset = 0
        while (offset < target.size) {
            val n = input.read(target, offset, target.size - offset)
            if (n < 0) return offset
            offset += n
        }
        return offset
    }

    private fun verifyHeaderChecksum(header: ByteArray, tarPath: Path) {
        val stored = parseOctal(header, 148, 8)
        var computed = 0L
        for (i in header.indices) {
            val b = if (i in 148 until 156) 0x20 else (header[i].toInt() and 0xFF)
            computed += b
        }
        require(computed == stored) {
            "Corrupt tar header checksum in $tarPath: stored=$stored computed=$computed"
        }
    }

    private fun readCString(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        val limit = offset + len
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.US_ASCII)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        val raw = readCString(buf, offset, len).trim()
        if (raw.isEmpty()) return 0L
        return raw.toLong(8)
    }
}
