package com.nuvio.tv.core.proxy

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM/Android crypto & URL helpers for AbyssCDN (HX) direct Edge-CDN playback:
 * - Cloudflare R2 part URL resolution (`baseUrl`, `baseUrl + "1"`, ...)
 * - 2 MB Edge-CDN chunk URL signing (`/sora/<size>/<doubleBase64(AES-256-CTR(path))>`)
 * - 64 KB head decryption (`AES-256-CTR` keyed by lowercase MD5 hex of filename)
 */
internal object AbyssCdnCrypto {

    const val HEAD_ENCRYPT_BYTES: Int = 65_536
    const val DEFAULT_CHUNK_BYTES: Long = 2L * 1024L * 1024L

    private val hexChars = "0123456789abcdef".toCharArray()
    private val b64Chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

    fun md5Utf8Hex(input: String): String =
        md5BytesHex(input.toByteArray(StandardCharsets.UTF_8))

    /**
     * Replicates AbyssCDN's npm `md5(Number)` quirk where each decimal digit char
     * is hashed as its numeric value `0..9` rather than ASCII `0x30..0x39`.
     */
    fun md5NumberHex(size: Long): String {
        val digits = size.toString()
        val bytes = ByteArray(digits.length) { i ->
            val d = digits[i] - '0'
            (if (d in 0..9) d else 0).toByte()
        }
        return md5BytesHex(bytes)
    }

    private fun md5BytesHex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun encryptSoraPath(pathStr: String, totalSize: Long): String {
        val keyBytes = md5NumberHex(totalSize).toByteArray(StandardCharsets.US_ASCII)
        val ivBytes = keyBytes.copyOfRange(0, 16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val ct = cipher.doFinal(pathStr.toByteArray(StandardCharsets.UTF_8))
        val b1 = encodeBase64NoPad(ct)
        return encodeBase64NoPad(b1.toByteArray(StandardCharsets.US_ASCII))
    }

    fun hasMp4FtypSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return true
        }
        val lim = minOf(bytes.size, 1024)
        val headAscii = String(bytes, 0, lim, StandardCharsets.ISO_8859_1)
        return headAscii.contains("ftypisom") || headAscii.contains("ftypmp42")
    }

    fun decryptFirst64K(rawBytes: ByteArray, keyString: String?): ByteArray {
        if (rawBytes.isEmpty() || keyString.isNullOrBlank()) return rawBytes
        if (hasMp4FtypSignature(rawBytes)) return rawBytes
        val keyBytes = md5Utf8Hex(keyString).toByteArray(StandardCharsets.US_ASCII)
        val ivBytes = keyBytes.copyOfRange(0, 16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val dec = cipher.doFinal(rawBytes)
        return if (hasMp4FtypSignature(dec)) dec else rawBytes
    }

    fun buildR2PartUrl(baseUrl: String, partIndex: Long): String =
        if (partIndex <= 0L) baseUrl else "$baseUrl$partIndex"

    fun buildChunkUrl(
        baseOrigin: String,
        md5Id: String,
        resId: Int,
        totalSize: Long,
        chunkSize: Long,
        partIndex: Long
    ): String {
        val origin = baseOrigin.trimEnd('/')
        val path = "/mp4/$md5Id/$resId/$totalSize/$chunkSize/$partIndex"
        val enc = encryptSoraPath(path, totalSize)
        return "$origin/sora/$totalSize/$enc"
    }

    fun filenameOfUrl(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/')

    internal fun encodeBase64NoPad(input: ByteArray): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val has1 = i + 1 < input.size
            val has2 = i + 2 < input.size
            val b1 = if (has1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) input[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(b64Chars[(triple ushr 18) and 0x3F])
            sb.append(b64Chars[(triple ushr 12) and 0x3F])
            if (has1) sb.append(b64Chars[(triple ushr 6) and 0x3F])
            if (has2) sb.append(b64Chars[triple and 0x3F])
            i += 3
        }
        return sb.toString()
    }
}

/**
 * Parallel sliding-window prefetcher & bounded LRU cache for AbyssCDN 2 MB Edge-CDN chunks.
 *
 * Non-R2 AbyssCDN origins throttle single connections to ~150-220 KB/s on cold Cloudflare MISS,
 * while scaling linearly with concurrent chunk fetches (10 parallel lanes => 1.5-2.0 MB/s).
 * This prefetcher deduplicates overlapping Range requests across 2 MB boundaries, keeps up to
 * [prefetchAhead] chunks downloading concurrently ahead of playback, and caps memory strictly
 * to [maxCachedChunks] chunks (~28 MB max per active session).
 */
internal class AbyssChunkPrefetcher(
    private val totalChunks: Long,
    private val prefetchAhead: Int = DEFAULT_PREFETCH_AHEAD,
    private val maxConcurrentFetches: Int = DEFAULT_MAX_CONCURRENT,
    private val maxCachedChunks: Int = DEFAULT_MAX_CACHED_CHUNKS
) {
    private val chunks = ConcurrentHashMap<Long, CompletableFuture<ByteArray?>>()
    private val concurrencyGate = Semaphore(maxConcurrentFetches)
    @Volatile private var closed = false
    @Volatile private var lastAnchorPart: Long = 0L

    /**
     * Triggers background prefetching of `[startPart .. min(totalChunks - 1, startPart + count - 1)]`
     * without blocking the caller.
     */
    fun warmAhead(
        startPart: Long,
        count: Int,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ) {
        if (closed || totalChunks <= 0L) return
        val clampedStart = startPart.coerceAtLeast(0L)
        if (clampedStart >= totalChunks) return
        lastAnchorPart = clampedStart
        val endPart = minOf(totalChunks - 1L, clampedStart + count.toLong() - 1L)
        for (p in clampedStart..endPart) {
            ensureScheduled(p, executor, fetcher)
        }
        evictOutsideWindow(clampedStart)
    }

    /**
     * Returns the full bytes of chunk [partIdx], deduplicating in-flight downloads and
     * automatically scheduling up to [prefetchAhead] upcoming chunks in parallel.
     */
    fun getChunk(
        partIdx: Long,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ): ByteArray? {
        if (closed || partIdx < 0L || partIdx >= totalChunks) return null
        lastAnchorPart = partIdx
        val targetFuture = ensureScheduled(partIdx, executor, fetcher)
        val lookaheadEnd = minOf(totalChunks - 1L, partIdx + prefetchAhead.toLong())
        for (p in (partIdx + 1L)..lookaheadEnd) {
            ensureScheduled(p, executor, fetcher)
        }
        evictOutsideWindow(partIdx)
        return try {
            val data = targetFuture.get()
            if (data == null) {
                chunks.remove(partIdx, targetFuture)
            }
            data
        } catch (_: Exception) {
            chunks.remove(partIdx, targetFuture)
            null
        }
    }

    private fun ensureScheduled(
        partIdx: Long,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ): CompletableFuture<ByteArray?> {
        chunks[partIdx]?.let { existing ->
            if (!existing.isCancelled && !(existing.isDone && existing.getNow(null) == null)) {
                return existing
            }
            chunks.remove(partIdx, existing)
        }
        val created = CompletableFuture<ByteArray?>()
        val prev = chunks.putIfAbsent(partIdx, created)
        if (prev != null) return prev

        try {
            executor.execute {
                if (closed || created.isCancelled) {
                    created.complete(null)
                    chunks.remove(partIdx, created)
                    return@execute
                }
                var acquired = false
                try {
                    concurrencyGate.acquire()
                    acquired = true
                    if (closed || created.isCancelled || !chunks.containsKey(partIdx)) {
                        created.complete(null)
                        chunks.remove(partIdx, created)
                        return@execute
                    }
                    val bytes = fetcher(partIdx)
                    if (bytes != null && bytes.isNotEmpty() && !closed) {
                        created.complete(bytes)
                    } else {
                        created.complete(null)
                        chunks.remove(partIdx, created)
                    }
                } catch (_: Throwable) {
                    created.complete(null)
                    chunks.remove(partIdx, created)
                } finally {
                    if (acquired) concurrencyGate.release()
                }
            }
        } catch (_: Throwable) {
            // Executor rejected (e.g. shutting down) -> clean up
            created.complete(null)
            chunks.remove(partIdx, created)
        }
        return created
    }

    private fun evictOutsideWindow(anchorPart: Long) {
        if (chunks.size <= maxCachedChunks) return
        val minKeep = (anchorPart - 1L).coerceAtLeast(0L)
        val maxKeep = anchorPart + prefetchAhead.toLong() + 2L
        for ((k, fut) in chunks) {
            if (k < minKeep || k > maxKeep) {
                if (chunks.remove(k, fut)) {
                    fut.cancel(false)
                }
            }
        }
        // Hard cap fallback if window still exceeds maxCachedChunks
        if (chunks.size > maxCachedChunks) {
            val victims = chunks.keys
                .filter { it != anchorPart }
                .sortedByDescending { kotlin.math.abs(it - anchorPart) }
            var toDrop = chunks.size - maxCachedChunks
            for (k in victims) {
                if (toDrop <= 0) break
                chunks.remove(k)?.cancel(false)
                toDrop--
            }
        }
    }

    fun clear() {
        closed = true
        for ((_, fut) in chunks) {
            fut.cancel(false)
        }
        chunks.clear()
    }

    companion object {
        const val DEFAULT_PREFETCH_AHEAD = 10
        const val DEFAULT_MAX_CONCURRENT = 10
        const val DEFAULT_MAX_CACHED_CHUNKS = 14
    }
}
