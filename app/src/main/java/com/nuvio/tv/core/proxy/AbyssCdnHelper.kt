package com.nuvio.tv.core.proxy

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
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
 * Parallel sliding-window prefetcher & bounded cache for AbyssCDN 2 MB Edge-CDN chunks.
 *
 * Designed specifically for concurrent multi-lane Range callers (such as ExoPlayer's
 * `ParallelRangeDataSource` issuing 2-4 simultaneous 16 MB requests across different offsets):
 * - **Active-reader pinning:** chunks with active readers (`activeWaiters > 0`) or inside the
 *   span `[minActive - 1 .. maxActive + prefetchAhead + 2]` are NEVER cancelled or evicted,
 *   eliminating cross-lane cancellation livelocks and premature EOF (`Short chunk`) stalls.
 * - **Priority separation:** background prefetches acquire [prefetchGate] via `tryAcquire()`
 *   BEFORE inserting a future into [chunks], guaranteeing prefetches never park stub futures
 *   or starve foreground demand chunks waiting on [totalGate].
 */
internal class AbyssChunkPrefetcher(
    private val totalChunks: Long,
    private val prefetchAhead: Int = DEFAULT_PREFETCH_AHEAD,
    private val maxTotalConcurrent: Int = DEFAULT_MAX_TOTAL_CONCURRENT,
    private val maxPrefetchConcurrent: Int = DEFAULT_MAX_PREFETCH_CONCURRENT,
    private val maxCachedChunks: Int = DEFAULT_MAX_CACHED_CHUNKS
) {
    private val chunks = ConcurrentHashMap<Long, CompletableFuture<ByteArray?>>()
    private val activeWaiters = ConcurrentHashMap<Long, AtomicInteger>()
    private val totalGate = Semaphore(maxTotalConcurrent)
    private val prefetchGate = Semaphore(maxPrefetchConcurrent.coerceAtMost(maxTotalConcurrent))
    @Volatile private var closed = false

    /**
     * Triggers background prefetching of `[startPart .. min(totalChunks - 1, startPart + count - 1)]`
     * without blocking the caller or evicting active readers.
     */
    fun warmAhead(
        startPart: Long,
        count: Int,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ) {
        if (closed || totalChunks <= 0L || count <= 0) return
        val clampedStart = startPart.coerceAtLeast(0L)
        if (clampedStart >= totalChunks) return
        val endPart = minOf(totalChunks - 1L, clampedStart + count.toLong() - 1L)
        for (p in clampedStart..endPart) {
            ensureScheduled(p, isDemand = false, executor = executor, fetcher = fetcher)
        }
        evictSafely(clampedStart)
    }

    /**
     * Returns completed cached bytes for [partIdx] immediately if available, else `null`.
     */
    fun getIfReady(partIdx: Long): ByteArray? {
        if (closed || partIdx < 0L || partIdx >= totalChunks) return null
        val fut = chunks[partIdx] ?: return null
        if (!fut.isDone || fut.isCancelled) return null
        return fut.getNow(null)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Stores already-downloaded full chunk bytes into the bounded cache without blocking.
     */
    fun putCompleted(partIdx: Long, data: ByteArray) {
        if (closed || partIdx < 0L || partIdx >= totalChunks || data.isEmpty()) return
        val completed = CompletableFuture.completedFuture<ByteArray?>(data)
        chunks.compute(partIdx) { _, existing ->
            if (existing != null && existing.isDone && !existing.isCancelled && existing.getNow(null)?.isNotEmpty() == true) {
                existing
            } else {
                completed
            }
        }
        evictSafely(partIdx)
    }

    /**
     * Returns the full bytes of chunk [partIdx], pinning it against eviction while awaited,
     * deduplicating in-flight downloads, and scheduling up to [prefetchAhead] upcoming chunks
     * concurrently in the background.
     */
    fun getChunk(
        partIdx: Long,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ): ByteArray? {
        if (closed || partIdx < 0L || partIdx >= totalChunks) return null
        val counter = activeWaiters.computeIfAbsent(partIdx) { AtomicInteger(0) }
        counter.incrementAndGet()
        try {
            // Schedule upcoming chunks in background (non-blocking tryAcquire prevents backlog starvation)
            val lookaheadEnd = minOf(totalChunks - 1L, partIdx + prefetchAhead.toLong())
            for (p in (partIdx + 1L)..lookaheadEnd) {
                ensureScheduled(p, isDemand = false, executor = executor, fetcher = fetcher)
            }

            // Up to 2 attempts in case a stale pre-pin future was cancelled right before pinning
            for (attempt in 1..2) {
                if (closed) return null
                val targetFuture = ensureScheduled(partIdx, isDemand = true, executor = executor, fetcher = fetcher)
                    ?: return null
                evictSafely(partIdx)
                try {
                    val data = targetFuture.get()
                    if (data != null && data.isNotEmpty()) {
                        return data
                    }
                    chunks.remove(partIdx, targetFuture)
                } catch (_: CancellationException) {
                    chunks.remove(partIdx, targetFuture)
                    if (closed) return null
                } catch (_: Exception) {
                    chunks.remove(partIdx, targetFuture)
                    return null
                }
            }
            return null
        } finally {
            if (counter.decrementAndGet() <= 0) {
                activeWaiters.remove(partIdx, counter)
            }
        }
    }

    private fun ensureScheduled(
        partIdx: Long,
        isDemand: Boolean,
        executor: ExecutorService,
        fetcher: (Long) -> ByteArray?
    ): CompletableFuture<ByteArray?>? {
        var heldPrefetchPermit = false
        try {
            for (raceTry in 1..2) {
                chunks[partIdx]?.let { existing ->
                    if (!existing.isCancelled && !(existing.isDone && existing.getNow(null) == null)) {
                        return existing
                    }
                    chunks.remove(partIdx, existing)
                }

                if (!isDemand && !heldPrefetchPermit) {
                    if (!prefetchGate.tryAcquire()) return null
                    heldPrefetchPermit = true
                }

                val created = CompletableFuture<ByteArray?>()
                val prev = chunks.putIfAbsent(partIdx, created)
                if (prev != null) {
                    if (!prev.isCancelled && !(prev.isDone && prev.getNow(null) == null)) {
                        return prev
                    }
                    chunks.remove(partIdx, prev)
                    continue
                }

                val ownsPrefetchPermit = heldPrefetchPermit
                heldPrefetchPermit = false // Ownership transfers to worker task below
                try {
                    executor.execute {
                        if (closed || created.isCancelled) {
                            created.complete(null)
                            chunks.remove(partIdx, created)
                            if (ownsPrefetchPermit) prefetchGate.release()
                            return@execute
                        }
                        var acquiredTotal = false
                        try {
                            totalGate.acquire()
                            acquiredTotal = true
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
                            if (acquiredTotal) totalGate.release()
                            if (ownsPrefetchPermit) prefetchGate.release()
                        }
                    }
                } catch (_: Throwable) {
                    created.complete(null)
                    chunks.remove(partIdx, created)
                    if (ownsPrefetchPermit) prefetchGate.release()
                    return null
                }
                return created
            }
            return null
        } finally {
            if (heldPrefetchPermit) {
                prefetchGate.release()
            }
        }
    }

    /**
     * Evicts only unpinned completed chunks (or far-away unpinned prefetches on large seeks)
     * so concurrent `ParallelRangeDataSource` lanes NEVER cancel each other's active chunks.
     */
    private fun evictSafely(fallbackAnchor: Long) {
        if (chunks.size <= maxCachedChunks) return

        var minActive = fallbackAnchor
        var maxActive = fallbackAnchor
        for ((part, count) in activeWaiters) {
            if (count.get() > 0) {
                if (part < minActive) minActive = part
                if (part > maxActive) maxActive = part
            }
        }

        val minKeep = (minActive - 1L).coerceAtLeast(0L)
        val maxKeep = maxActive + prefetchAhead.toLong() + 2L

        fun isPinned(part: Long): Boolean = (activeWaiters[part]?.get() ?: 0) > 0

        // Pass 1: evict completed, unpinned chunks outside [minKeep .. maxKeep]
        for ((k, fut) in chunks) {
            if (chunks.size <= maxCachedChunks) return
            if (fut.isDone && !isPinned(k) && (k < minKeep || k > maxKeep)) {
                chunks.remove(k, fut)
            }
        }

        // Pass 2: evict far-away unpinned prefetches (e.g., after a large user seek)
        val farBefore = (minActive - 4L).coerceAtLeast(0L)
        val farAfter = maxActive + prefetchAhead.toLong() + 8L
        for ((k, fut) in chunks) {
            if (chunks.size <= maxCachedChunks) return
            if (!isPinned(k) && (k < farBefore || k > farAfter)) {
                if (chunks.remove(k, fut)) {
                    fut.cancel(false)
                }
            }
        }

        // Pass 3: if still above cap, drop oldest completed unpinned chunks (prefer behind minActive)
        if (chunks.size > maxCachedChunks) {
            val completedUnpinned = chunks.entries
                .filter { (k, fut) -> fut.isDone && !isPinned(k) }
                .sortedBy { (k, _) -> if (k < minActive) k - 1_000_000L else -kotlin.math.abs(k - minActive) }
            var toDrop = chunks.size - maxCachedChunks
            for ((k, fut) in completedUnpinned) {
                if (toDrop <= 0) break
                if (chunks.remove(k, fut)) toDrop--
            }
        }
    }

    fun clear() {
        closed = true
        for ((_, fut) in chunks) {
            fut.cancel(false)
        }
        chunks.clear()
        activeWaiters.clear()
    }

    companion object {
        const val DEFAULT_PREFETCH_AHEAD = 8
        const val DEFAULT_MAX_TOTAL_CONCURRENT = 12
        const val DEFAULT_MAX_PREFETCH_CONCURRENT = 6
        const val DEFAULT_MAX_CACHED_CHUNKS = 28
    }
}
