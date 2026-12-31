package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object HexUtil {

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    fun sha256Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = toHex(sha256Bytes(data))

    fun sha256Hex(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    fun md5Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    fun md5Hex(data: ByteArray): String = toHex(md5Bytes(data))

    fun md5Hex(path: Path): String {
        val md = MessageDigest.getInstance("MD5")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    fun hmacSha256(key: ByteArray, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
    }

    fun writeAtomic(target: Path, bytes: ByteArray) {
        val parent = target.parent
        if (parent != null) Files.createDirectories(parent)
        val tmp = target.resolveSibling("${target.fileName}.tmp.${UUID.randomUUID()}")
        try {
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun writeAtomicUtf8(target: Path, content: String) {
        writeAtomic(target, content.toByteArray(Charsets.UTF_8))
    }

    const val BUILDER_OWNERSHIP_MARKER = ".slim-builder-owned"

    /**
     * Atomically replaces a builder-owned [targetDir] with a freshly built sibling [stagingDir] so
     * stale builder artifacts from earlier CLI runs never leak into a reused directory
     * while NEVER deleting unrelated user files (`notes.txt`, `archive/backup.slim.gz`, etc.).
     *
     * Safety rules:
     * - Stamps `stagingDir/.slim-builder-owned` with `kind=<ownerKind>`.
     * - If [targetDir] already exists and is non-empty, validates any existing ownership marker
     *   AND walks every non-directory entry verifying that its relative path under [targetDir]
     *   satisfies [isOwnedRelativePath].
     * - Refuses with [IllegalStateException] (deleting nothing) if any foreign entry is found.
     */
    fun replaceOwnedDirectoryFromStaging(
        stagingDir: Path,
        targetDir: Path,
        ownerKind: String,
        isOwnedRelativePath: (Path) -> Boolean = { false }
    ) {
        require(ownerKind.isNotBlank()) { "ownerKind must not be blank" }
        val absTarget = targetDir.toAbsolutePath().normalize()
        val parent = absTarget.parent
            ?: throw IllegalArgumentException("Cannot replace directory without a parent: $absTarget")
        Files.createDirectories(parent)

        if (Files.exists(absTarget)) {
            if (!Files.isDirectory(absTarget)) {
                throw IllegalStateException(
                    "Refusing to replace non-directory path '$absTarget' with builder output ($ownerKind)."
                )
            }
            verifyDirectorySafeToReplace(absTarget, ownerKind, isOwnedRelativePath)
        }

        writeAtomicUtf8(stagingDir.resolve(BUILDER_OWNERSHIP_MARKER), "kind=$ownerKind\n")

        var backupDir: Path? = null
        if (Files.exists(absTarget)) {
            val backup = parent.resolve(".${absTarget.fileName}.old-${UUID.randomUUID()}")
            movePath(absTarget, backup)
            backupDir = backup
        }

        try {
            movePath(stagingDir, absTarget)
        } catch (t: Throwable) {
            if (backupDir != null && Files.exists(backupDir) && !Files.exists(absTarget)) {
                runCatching { movePath(backupDir, absTarget) }
            }
            throw t
        }

        if (backupDir != null) {
            runCatching { deleteRecursively(backupDir) }
        }
    }

    private fun verifyDirectorySafeToReplace(
        targetDir: Path,
        expectedOwnerKind: String,
        isOwnedRelativePath: (Path) -> Boolean
    ) {
        val isEmpty = Files.list(targetDir).use { stream -> !stream.findFirst().isPresent }
        if (isEmpty) return

        val marker = targetDir.resolve(BUILDER_OWNERSHIP_MARKER).toAbsolutePath().normalize()
        if (Files.isRegularFile(marker)) {
            val content = Files.readString(marker, Charsets.UTF_8).trim()
            if (content != "kind=$expectedOwnerKind") {
                throw IllegalStateException(
                    "Refusing to replace directory '$targetDir': ownership marker '$content' does not match " +
                        "expected 'kind=$expectedOwnerKind'."
                )
            }
        }

        // Always scan for unrelated files even when the ownership marker is present so user files
        // added inside a marked directory (e.g. `tiles/preserve.txt` or `tiles/archive/backup.slim.gz`)
        // are NEVER silently deleted.
        var foreignEntry: Path? = null
        Files.walk(targetDir).use { stream ->
            val it = stream.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (Files.isDirectory(p)) continue
                val norm = p.toAbsolutePath().normalize()
                if (norm == marker) continue
                val rel = targetDir.relativize(norm)
                if (!isOwnedRelativePath(rel)) {
                    foreignEntry = p
                    break
                }
            }
        }
        if (foreignEntry != null) {
            throw IllegalStateException(
                "Refusing to replace nonempty directory '$targetDir': found unrelated file '$foreignEntry'. " +
                    "Use a dedicated directory or remove unrelated files first."
            )
        }
    }

    fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { path ->
                Files.deleteIfExists(path)
            }
        }
    }

    private fun movePath(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: UnsupportedOperationException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
