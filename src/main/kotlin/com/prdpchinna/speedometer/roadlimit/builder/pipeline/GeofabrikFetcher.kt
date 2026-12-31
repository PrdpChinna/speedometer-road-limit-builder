package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.model.ExtractSpec
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class DownloadedExtract(
    val spec: ExtractSpec,
    val pbfPath: Path,
    val md5Hex: String,
    val reusedCached: Boolean
)

/**
 * Downloads Geofabrik `.osm.pbf` extracts along with their `.md5` checksum files, verifying
 * integrity before committing the file atomically and skipping re-downloads when a cached local
 * `.osm.pbf` already matches the remote `.md5`.
 *
 * Resilient to real-world Geofabrik hosting quirks:
 * - If `<extract>-latest.osm.pbf.md5` returns HTTP 404 (e.g., frozen/dated extracts such as
 *   `canada/yukon` where `-latest.osm.pbf` redirects to `yukon-261201.osm.pbf` and only the dated
 *   `.md5` exists), resolves the redirected PBF URL via `HEAD` and fetches `<resolvedPbfUrl>.md5`.
 * - Retries transient HTTP `429`/`5xx`, I/O errors, stalled body reads (via an idle-read watchdog),
 *   and single rollover MD5 mismatches with exponential backoff.
 * - Logs periodic download progress for multi-minute extracts so long CI runs stay observable.
 */
class GeofabrikFetcher(
    private val baseUrl: String = ExtractSpec.GEOFABRIK_BASE_URL,
    private val userAgent: String = "speedometer-road-limit-builder/1.0 (+https://speedometer.prdplab.com)",
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(30))
        .build(),
    private val maxRetries: Int = 4,
    private val retryBackoffMillis: Long = 2_000L,
    private val idleReadTimeoutMillis: Long = 120_000L,
    private val progressLogIntervalMillis: Long = 60_000L
) {

    private data class ResolvedDownloadTarget(
        val pbfUrl: String,
        val md5Url: String,
        val expectedMd5: String
    )

    private class PermanentHttpException(val statusCode: Int, message: String) : IllegalStateException(message)

    fun downloadAndVerify(spec: ExtractSpec, downloadDir: Path): DownloadedExtract {
        Files.createDirectories(downloadDir)
        val normalizedBase = baseUrl.trimEnd('/')
        val defaultPbfUrl = "$normalizedBase/${spec.geofabrikPath}-latest.osm.pbf"
        val defaultMd5Url = "$normalizedBase/${spec.geofabrikPath}-latest.osm.pbf.md5"

        var target = resolveDownloadTarget(spec.id, defaultPbfUrl, defaultMd5Url)
        val targetPath = downloadDir.resolve("${spec.id}.osm.pbf")
        val md5MarkerPath = downloadDir.resolve("${spec.id}.osm.pbf.md5")

        if (Files.exists(targetPath)) {
            val localMd5 = HexUtil.md5Hex(targetPath)
            if (localMd5.equals(target.expectedMd5, ignoreCase = true)) {
                HexUtil.writeAtomicUtf8(md5MarkerPath, "${target.expectedMd5}  ${targetPath.fileName}\n")
                return DownloadedExtract(spec, targetPath, target.expectedMd5, reusedCached = true)
            }
        }

        val tmpPath = downloadDir.resolve("${spec.id}.osm.pbf.tmp.${ProcessHandle.current().pid()}")
        var md5MismatchRetried = false
        var attempt = 0
        var lastError: Throwable? = null
        try {
            while (attempt <= maxRetries) {
                attempt++
                Files.deleteIfExists(tmpPath)
                try {
                    val req = HttpRequest.newBuilder(URI.create(target.pbfUrl))
                        .header("User-Agent", userAgent)
                        .timeout(Duration.ofMinutes(5))
                        .GET()
                        .build()
                    val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
                    val code = resp.statusCode()
                    if (code !in 200..299) {
                        runCatching { resp.body().close() }
                        val msg = "Failed to download ${target.pbfUrl}: HTTP $code"
                        if (isRetryableStatus(code) && attempt <= maxRetries) {
                            lastError = IOException(msg)
                            sleepBackoff(attempt)
                            continue
                        }
                        throw PermanentHttpException(code, msg)
                    }

                    val contentLength = resp.headers().firstValueAsLong("content-length").orElse(-1L)
                    val actualMd5 = streamToFileWithMd5(
                        extractId = spec.id,
                        input = resp.body(),
                        target = tmpPath,
                        contentLength = contentLength
                    )
                    if (!actualMd5.equals(target.expectedMd5, ignoreCase = true)) {
                        // A single mismatch on a mutable -latest URL may happen during Geofabrik's
                        // daily rollover; re-resolve MD5 once before treating as corrupt.
                        if (!md5MismatchRetried && target.pbfUrl == defaultPbfUrl) {
                            val refreshed = resolveDownloadTarget(spec.id, defaultPbfUrl, defaultMd5Url)
                            if (!refreshed.expectedMd5.equals(target.expectedMd5, ignoreCase = true)) {
                                md5MismatchRetried = true
                                target = refreshed
                                println("[download] ${spec.id}: remote .md5 changed during download; retrying")
                                continue
                            }
                        }
                        throw IllegalStateException(
                            "MD5 checksum mismatch for ${spec.id} (${target.pbfUrl}): " +
                                "expected=${target.expectedMd5} actual=$actualMd5"
                        )
                    }
                    try {
                        Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: UnsupportedOperationException) {
                        Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                    }
                    HexUtil.writeAtomicUtf8(md5MarkerPath, "${target.expectedMd5}  ${targetPath.fileName}\n")
                    return DownloadedExtract(spec, targetPath, target.expectedMd5, reusedCached = false)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: PermanentHttpException) {
                    throw e
                } catch (e: IOException) {
                    lastError = e
                    if (attempt > maxRetries) {
                        throw IllegalStateException(
                            "Failed to download ${target.pbfUrl} after $attempt attempts: ${e.message}",
                            e
                        )
                    }
                    println("[download] ${spec.id}: transient download error (attempt $attempt/${maxRetries + 1}): ${e.message}; retrying")
                    sleepBackoff(attempt)
                }
            }
            throw IllegalStateException("Failed to download ${target.pbfUrl} after retries", lastError)
        } finally {
            Files.deleteIfExists(tmpPath)
        }
    }

    internal fun parseMd5File(text: String): String {
        val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Empty Geofabrik .md5 response")
        val hash = firstLine.split(Regex("""\s+""")).first().lowercase()
        require(hash.length == 32 && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Malformed MD5 checksum '$hash' in '$firstLine'"
        }
        return hash
    }

    private fun resolveDownloadTarget(
        extractId: String,
        pbfUrl: String,
        md5Url: String
    ): ResolvedDownloadTarget {
        val directMd5 = fetchExpectedMd5OrNullOn404(md5Url)
        if (directMd5 != null) {
            return ResolvedDownloadTarget(pbfUrl = pbfUrl, md5Url = md5Url, expectedMd5 = directMd5)
        }

        // Geofabrik occasionally pins an extract's -latest.osm.pbf via HTTP redirect to a dated
        // snapshot (e.g. yukon-261201.osm.pbf) whose dated .md5 exists even when -latest.osm.pbf.md5
        // returns HTTP 404. Follow the PBF redirect and verify against the resolved snapshot's .md5.
        val resolvedPbfUrl = resolvePbfRedirectUrl(pbfUrl)
        if (resolvedPbfUrl == null ||
            resolvedPbfUrl == pbfUrl ||
            !isSafeRedirectTarget(pbfUrl, resolvedPbfUrl)
        ) {
            throw IllegalStateException("Failed to fetch MD5 file $md5Url: HTTP 404")
        }
        val resolvedMd5Url = "$resolvedPbfUrl.md5"
        val resolvedMd5 = fetchExpectedMd5OrNullOn404(resolvedMd5Url)
            ?: throw IllegalStateException(
                "Failed to fetch MD5 file $md5Url (HTTP 404) and resolved redirect $resolvedMd5Url (HTTP 404)"
            )
        println("[download] $extractId: $md5Url returned HTTP 404; using redirect target $resolvedPbfUrl")
        return ResolvedDownloadTarget(pbfUrl = resolvedPbfUrl, md5Url = resolvedMd5Url, expectedMd5 = resolvedMd5)
    }

    private fun isSafeRedirectTarget(originalUrl: String, resolvedUrl: String): Boolean {
        val orig = runCatching { URI.create(originalUrl) }.getOrNull() ?: return false
        val target = runCatching { URI.create(resolvedUrl) }.getOrNull() ?: return false
        val sameHost = orig.host != null && orig.host.equals(target.host, ignoreCase = true)
        val samePort = orig.port == target.port
        val safeScheme = target.scheme.equals(orig.scheme, ignoreCase = true) ||
            (orig.scheme.equals("http", ignoreCase = true) && target.scheme.equals("https", ignoreCase = true))
        val path = target.path.orEmpty()
        return sameHost && samePort && safeScheme && path.endsWith(".osm.pbf")
    }

    private fun resolvePbfRedirectUrl(pbfUrl: String): String? {
        var attempt = 0
        while (attempt <= maxRetries) {
            attempt++
            try {
                val req = HttpRequest.newBuilder(URI.create(pbfUrl))
                    .header("User-Agent", userAgent)
                    .timeout(Duration.ofSeconds(30))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build()
                val resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding())
                val code = resp.statusCode()
                if (code in 200..299) {
                    return resp.uri().toString()
                }
                if (isRetryableStatus(code) && attempt <= maxRetries) {
                    sleepBackoff(attempt)
                    continue
                }
                return null
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (_: IOException) {
                if (attempt > maxRetries) return null
                sleepBackoff(attempt)
            }
        }
        return null
    }

    private fun fetchExpectedMd5OrNullOn404(md5Url: String): String? {
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt <= maxRetries) {
            attempt++
            try {
                val req = HttpRequest.newBuilder(URI.create(md5Url))
                    .header("User-Agent", userAgent)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build()
                val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
                val code = resp.statusCode()
                if (code == 404) {
                    return null
                }
                if (code in 200..299) {
                    return parseMd5File(resp.body())
                }
                val msg = "Failed to fetch MD5 file $md5Url: HTTP $code"
                if (isRetryableStatus(code) && attempt <= maxRetries) {
                    lastError = IOException(msg)
                    sleepBackoff(attempt)
                    continue
                }
                throw PermanentHttpException(code, msg)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: PermanentHttpException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (attempt > maxRetries) {
                    throw IllegalStateException("Failed to fetch MD5 file $md5Url after retries: ${e.message}", e)
                }
                sleepBackoff(attempt)
            }
        }
        throw IllegalStateException("Failed to fetch MD5 file $md5Url after retries", lastError)
    }

    private fun streamToFileWithMd5(
        extractId: String,
        input: InputStream,
        target: Path,
        contentLength: Long
    ): String {
        val md = MessageDigest.getInstance("MD5")
        val startNanos = System.nanoTime()
        val lastReadNanos = AtomicLong(startNanos)
        val timedOut = AtomicBoolean(false)
        val watchdog = if (idleReadTimeoutMillis > 0L) {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "geofabrik-read-watchdog").apply { isDaemon = true }
            }
        } else {
            null
        }
        val checkIntervalMs = (idleReadTimeoutMillis / 4L).coerceIn(50L, 5_000L)
        watchdog?.scheduleAtFixedRate(
            {
                val idleMs = (System.nanoTime() - lastReadNanos.get()) / 1_000_000L
                if (idleMs >= idleReadTimeoutMillis && timedOut.compareAndSet(false, true)) {
                    runCatching { input.close() }
                }
            },
            checkIntervalMs,
            checkIntervalMs,
            TimeUnit.MILLISECONDS
        )

        var totalBytes = 0L
        var lastLogNanos = startNanos
        if (progressLogIntervalMillis > 0L && contentLength >= 50L * 1024L * 1024L) {
            val totalMiB = contentLength / (1024.0 * 1024.0)
            println(String.format(Locale.US, "[download] %s: downloading %.1f MiB...", extractId, totalMiB))
        }
        try {
            input.use { src ->
                Files.newOutputStream(target).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        val now = System.nanoTime()
                        lastReadNanos.set(now)
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        totalBytes += n.toLong()
                        if (progressLogIntervalMillis > 0L &&
                            (now - lastLogNanos) >= progressLogIntervalMillis * 1_000_000L
                        ) {
                            lastLogNanos = now
                            val elapsedSec = ((now - startNanos) / 1_000_000_000.0).coerceAtLeast(0.001)
                            val doneMiB = totalBytes / (1024.0 * 1024.0)
                            val rateMiB = doneMiB / elapsedSec
                            if (contentLength > 0L) {
                                val totalMiB = contentLength / (1024.0 * 1024.0)
                                val pct = (totalBytes * 100.0 / contentLength).coerceIn(0.0, 100.0)
                                println(
                                    String.format(
                                        Locale.US,
                                        "[download] %s: %.1f / %.1f MiB (%.1f%%, %.2f MiB/s)",
                                        extractId,
                                        doneMiB,
                                        totalMiB,
                                        pct,
                                        rateMiB
                                    )
                                )
                            } else {
                                println(
                                    String.format(
                                        Locale.US,
                                        "[download] %s: %.1f MiB (%.2f MiB/s)",
                                        extractId,
                                        doneMiB,
                                        rateMiB
                                    )
                                )
                            }
                        }
                    }
                }
            }
            if (timedOut.get()) {
                throw IOException("Download stalled for ${idleReadTimeoutMillis}ms while reading $extractId")
            }
            if (contentLength > 0L && totalBytes != contentLength) {
                throw IOException(
                    "Truncated download for $extractId: expected=$contentLength bytes, actual=$totalBytes bytes"
                )
            }
            return HexUtil.toHex(md.digest())
        } catch (e: IOException) {
            if (timedOut.get()) {
                throw IOException("Download stalled for ${idleReadTimeoutMillis}ms while reading $extractId", e)
            }
            throw e
        } finally {
            watchdog?.shutdownNow()
        }
    }

    private fun isRetryableStatus(statusCode: Int): Boolean =
        statusCode == 429 || statusCode in 500..599

    private fun sleepBackoff(attempt: Int) {
        if (retryBackoffMillis <= 0L) return
        val factor = 1L shl (attempt - 1).coerceAtMost(4)
        Thread.sleep(retryBackoffMillis * factor)
    }
}
