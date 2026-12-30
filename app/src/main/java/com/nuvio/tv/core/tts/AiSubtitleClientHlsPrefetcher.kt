package com.nuvio.tv.core.tts

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.ui.screens.player.SubtitleSyncCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

data class HlsSegment(
    val index: Int,
    val startSec: Double,
    val durationSec: Double,
    val url: String,
    val mapUrl: String? = null,
    val keyUrl: String? = null,
    val keyMethod: String? = null,
    val keyIvHex: String? = null,
    val byteRange: Pair<Long, Long>? = null
)

data class ParsedVodHls(
    val mediaUrl: String,
    val mediaSequence: Long,
    val segments: List<HlsSegment>,
    val totalDurationSec: Double,
    val isFmp4: Boolean
)

data class DownloadedMediaChunk(
    val bytes: ByteArray,
    val ext: String,
    val segments: List<HlsSegment>
)

/**
 * Client-side VOD HLS pre-fetcher used when the VPS cannot fetch the stream URL directly
 * (e.g. IP-locked CDNs like lightspeed.st or 127.0.0.1 localProxy URLs).
 * Downloads future low-bitrate/audio-only segments using the device's own IP and headers
 * so tinyasr-sub can decode & translate ahead of playback for 0.0s sync.
 */
class AiSubtitleClientHlsPrefetcher {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(2, 60, TimeUnit.SECONDS))
            .followRedirects(true)
            .build()
    }

    suspend fun resolveVodHls(
        streamUrl: String,
        headers: Map<String, String>,
        maxDepth: Int = 2
    ): Result<ParsedVodHls> = withContext(Dispatchers.IO) {
        if (maxDepth < 0 || streamUrl.isBlank()) {
            return@withContext Result.failure(IOException("URL HLS không hợp lệ"))
        }
        var currentUrl = streamUrl.trim()
        var depth = 0
        while (depth <= maxDepth) {
            val resp = fetchBytes(currentUrl, headers, null).getOrElse { return@withContext Result.failure(it) }
            val finalUrl = resp.first
            val text = resp.second.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.isEmpty() || !lines[0].startsWith("#EXTM3U")) {
                return@withContext Result.failure(IOException("Không phải playlist HLS (#EXTM3U)"))
            }
            val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:") }
            if (isMaster) {
                if (depth >= maxDepth) {
                    return@withContext Result.failure(IOException("Master HLS lồng quá sâu"))
                }
                val nextUrl = pickMasterVariant(lines, finalUrl)
                    ?: return@withContext Result.failure(IOException("Không tìm thấy biến thể audio/video trong master HLS"))
                currentUrl = nextUrl
                depth++
                continue
            }
            val parsed = parseVodMediaPlaylist(lines, finalUrl)
                ?: return@withContext Result.failure(IOException("Nguồn HLS trực tiếp (live) hoặc thiếu segment VOD"))
            return@withContext Result.success(parsed)
        }
        Result.failure(IOException("Không giải được playlist VOD HLS"))
    }

    suspend fun downloadChunkPayload(
        plan: ParsedVodHls,
        chunkSegs: List<HlsSegment>,
        headers: Map<String, String>,
        mapCache: MutableMap<String, ByteArray>,
        keyCache: MutableMap<String, ByteArray>
    ): Result<DownloadedMediaChunk> = withContext(Dispatchers.IO) {
        if (chunkSegs.isEmpty()) {
            return@withContext Result.failure(IOException("Danh sách segment rỗng"))
        }
        val out = ByteArrayOutputStream(512 * 1024)
        val included = ArrayList<HlsSegment>(chunkSegs.size)
        val targetMapUrl = chunkSegs[0].mapUrl
        val isFmp4 = plan.isFmp4 || !targetMapUrl.isNullOrBlank()

        if (isFmp4 && !targetMapUrl.isNullOrBlank()) {
            val initBytes = mapCache[targetMapUrl] ?: run {
                val fetched = fetchBytes(targetMapUrl, headers, null)
                    .getOrElse { return@withContext Result.failure(it) }
                val clean = unwrapDisguisedSegment(fetched.second, isFmp4 = true)
                mapCache[targetMapUrl] = clean
                clean
            }
            out.write(initBytes)
        }

        for (seg in chunkSegs) {
            if (included.isNotEmpty() && seg.mapUrl != targetMapUrl) break
            if (included.isNotEmpty() && out.size() >= MAX_CHUNK_BYTES) break

            val fetched = fetchBytes(seg.url, headers, seg.byteRange)
                .getOrElse { return@withContext Result.failure(it) }
            var segBytes = fetched.second

            if (seg.keyMethod.equals("AES-128", ignoreCase = true) && !seg.keyUrl.isNullOrBlank()) {
                val keyBytes = keyCache[seg.keyUrl] ?: run {
                    val kf = fetchBytes(seg.keyUrl, headers, null)
                        .getOrElse { return@withContext Result.failure(it) }
                    keyCache[seg.keyUrl] = kf.second
                    kf.second
                }
                segBytes = decryptAes128IfNeeded(
                    bytes = segBytes,
                    keyBytes = keyBytes,
                    ivHex = seg.keyIvHex,
                    seqNum = plan.mediaSequence + seg.index
                )
            }

            segBytes = unwrapDisguisedSegment(segBytes, isFmp4 = isFmp4)
            if (included.isNotEmpty() && out.size() + segBytes.size > MAX_CHUNK_BYTES) break
            out.write(segBytes)
            included.add(seg)
        }

        if (included.isEmpty() || out.size() < 256) {
            return@withContext Result.failure(IOException("Segment tải về rỗng"))
        }
        val ext = if (isFmp4) "mp4" else "ts"
        Result.success(DownloadedMediaChunk(bytes = out.toByteArray(), ext = ext, segments = included))
    }

    private suspend fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        byteRange: Pair<Long, Long>?
    ): Result<Pair<String, ByteArray>> = suspendCancellableCoroutine { cont ->
        val builder = Request.Builder().url(url).get()
        var hasUa = false
        for ((k, v) in headers) {
            val kl = k.trim().lowercase()
            if (kl.isEmpty() || kl in HOP_BY_HOP_HEADERS || kl.startsWith("proxy-") || v.isBlank()) continue
            if (kl == "user-agent") hasUa = true
            builder.header(k.trim(), v.trim())
        }
        if (!hasUa) {
            builder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        if (byteRange != null) {
            val (start, len) = byteRange
            val end = start + len - 1L
            if (len > 0L && start >= 0L) {
                builder.header("Range", "bytes=$start-$end")
            }
        }
        val call = httpClient.newCall(builder.build())
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resume(Result.failure(IOException("HTTP ${resp.code} khi tải segment HLS")))
                            }
                            return
                        }
                        val data = resp.body?.bytes() ?: ByteArray(0)
                        val finalUrl = resp.request.url.toString()
                        if (cont.isActive) cont.resume(Result.success(finalUrl to data))
                    }
                } catch (e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }
            }
        })
    }

    companion object {
        internal const val MAX_CHUNK_BYTES = 16 * 1024 * 1024
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val HOP_BY_HOP_HEADERS = setOf(
            "host", "content-length", "connection", "transfer-encoding",
            "upgrade", "keep-alive", "te", "trailer", "accept-encoding"
        )
        private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
        private val EXTINF_REGEX = Regex("""^#EXTINF:([0-9.]+)""")
        private val METHOD_REGEX = Regex("""METHOD=([A-Z0-9-]+)""", RegexOption.IGNORE_CASE)
        private val IV_REGEX = Regex("""IV=(0[xX][0-9a-fA-F]+)""")

        internal fun resolveUrl(baseUrl: String, candidate: String): String {
            return runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrDefault(candidate)
        }

        @OptIn(UnstableApi::class)
        internal fun extractParsedVodHlsFromMediaPlaylist(mp: HlsMediaPlaylist): ParsedVodHls? {
            if ((!mp.hasEndTag && mp.playlistType != HlsMediaPlaylist.PLAYLIST_TYPE_VOD) || mp.segments.isEmpty()) {
                return null
            }
            val baseUri = mp.baseUri.orEmpty()
            val segments = ArrayList<HlsSegment>(mp.segments.size)
            for (seg in mp.segments) {
                val durSec = seg.durationUs / 1_000_000.0
                if (durSec <= 0.0) continue
                val mapUrl = seg.initializationSegment?.url
                    ?.takeIf { it.isNotBlank() }
                    ?.let { resolveUrl(baseUri, it) }
                val keyUrl = seg.fullSegmentEncryptionKeyUri
                    ?.takeIf { it.isNotBlank() }
                    ?.let { resolveUrl(baseUri, it) }
                val byteRange = if (
                    seg.byteRangeLength != C.LENGTH_UNSET.toLong() &&
                    seg.byteRangeLength > 0L &&
                    seg.byteRangeOffset >= 0L
                ) {
                    seg.byteRangeOffset to seg.byteRangeLength
                } else {
                    null
                }
                segments.add(
                    HlsSegment(
                        index = segments.size,
                        startSec = (seg.relativeStartTimeUs / 1_000_000.0).coerceAtLeast(0.0),
                        durationSec = durSec,
                        url = resolveUrl(baseUri, seg.url),
                        mapUrl = mapUrl,
                        keyUrl = keyUrl,
                        keyMethod = if (keyUrl != null) "AES-128" else null,
                        keyIvHex = seg.encryptionIV?.takeIf { it.isNotBlank() },
                        byteRange = byteRange
                    )
                )
            }
            if (segments.isEmpty()) return null
            val totalDurationSec = (mp.durationUs / 1_000_000.0).takeIf { it > 0.0 }
                ?: segments.sumOf { it.durationSec }
            val isFmp4 = segments.any { !it.mapUrl.isNullOrBlank() }
            return ParsedVodHls(
                mediaUrl = baseUri,
                mediaSequence = mp.mediaSequence,
                segments = segments,
                totalDurationSec = totalDurationSec,
                isFmp4 = isFmp4
            )
        }

        @OptIn(UnstableApi::class)
        internal fun pickPreferredUrlsFromMultivariant(mvp: HlsMultivariantPlaylist?): List<String> {
            if (mvp == null) return emptyList()
            val out = ArrayList<String>(2)
            val audioCandidates = mvp.audios.filter { it.url != null }
            val defaultAudio = audioCandidates.firstOrNull { (it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }
            val chosenAudio = defaultAudio ?: audioCandidates.firstOrNull()
            if (chosenAudio?.url != null) {
                out.add(chosenAudio.url.toString())
            } else if (mvp.variants.size > 1) {
                val lowestVariant = mvp.variants
                    .filter { it.url != null && it.format.bitrate > 0 }
                    .minByOrNull { it.format.bitrate }
                if (lowestVariant?.url != null) {
                    out.add(lowestVariant.url.toString())
                }
            }
            return out
        }

        internal fun pickMasterVariant(lines: List<String>, baseUrl: String): String? {
            var audioDefault: String? = null
            var audioAny: String? = null
            for (line in lines) {
                if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO", ignoreCase = true)) {
                    val uri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1) ?: continue
                    val resolved = resolveUrl(baseUrl, uri)
                    if (line.contains("DEFAULT=YES", ignoreCase = true)) {
                        audioDefault = resolved
                        break
                    }
                    if (audioAny == null) audioAny = resolved
                }
            }
            if (audioDefault != null || audioAny != null) {
                return audioDefault ?: audioAny
            }

            var bestUrl: String? = null
            var bestBw = Long.MAX_VALUE
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val bw = BANDWIDTH_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: Long.MAX_VALUE
                    var j = i + 1
                    while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val cand = resolveUrl(baseUrl, lines[j])
                        if (bestUrl == null || bw < bestBw) {
                            bestBw = bw
                            bestUrl = cand
                        }
                    }
                    i = j + 1
                    continue
                }
                i++
            }
            return bestUrl
        }

        internal fun parseVodMediaPlaylist(lines: List<String>, baseUrl: String): ParsedVodHls? {
            if (lines.isEmpty()) return null
            val isVod = lines.any {
                it == "#EXT-X-ENDLIST" || it.startsWith("#EXT-X-PLAYLIST-TYPE:VOD", ignoreCase = true)
            }
            if (!isVod) return null

            var mediaSeq = 0L
            var curDur: Double? = null
            var curMapUrl: String? = null
            var curKeyMethod: String? = null
            var curKeyUrl: String? = null
            var curKeyIv: String? = null
            var curByteRange: Pair<Long, Long>? = null
            var lastByteRangeEnd = 0L
            var lastSegUrl = ""
            var cumSec = 0.0
            val segments = ArrayList<HlsSegment>()

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                        mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val uri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                        if (uri != null) curMapUrl = resolveUrl(baseUrl, uri)
                    }
                    line.startsWith("#EXT-X-KEY:") -> {
                        val method = METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.uppercase() ?: "NONE"
                        if (method == "NONE") {
                            curKeyMethod = null
                            curKeyUrl = null
                            curKeyIv = null
                        } else {
                            curKeyMethod = method
                            val uri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                            curKeyUrl = uri?.let { resolveUrl(baseUrl, it) }
                            curKeyIv = IV_REGEX.find(line)?.groupValues?.getOrNull(1)
                        }
                    }
                    line.startsWith("#EXT-X-BYTERANGE:") -> {
                        val spec = line.substringAfter(':').trim()
                        val parts = spec.split('@')
                        val len = parts.getOrNull(0)?.toLongOrNull()
                        val explicitOff = parts.getOrNull(1)?.toLongOrNull()
                        if (len != null && len > 0L) {
                            val off = explicitOff ?: lastByteRangeEnd
                            curByteRange = off to len
                        }
                    }
                    line.startsWith("#EXTINF:") -> {
                        curDur = EXTINF_REGEX.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                    }
                    line.startsWith("#") -> Unit
                    else -> {
                        val dur = curDur
                        if (dur != null && dur > 0.0) {
                            val segUrl = resolveUrl(baseUrl, line)
                            val br = curByteRange
                            if (br != null) {
                                lastByteRangeEnd = br.first + br.second
                            } else if (segUrl != lastSegUrl) {
                                lastByteRangeEnd = 0L
                            }
                            lastSegUrl = segUrl
                            segments.add(
                                HlsSegment(
                                    index = segments.size,
                                    startSec = cumSec,
                                    durationSec = dur,
                                    url = segUrl,
                                    mapUrl = curMapUrl,
                                    keyUrl = curKeyUrl,
                                    keyMethod = curKeyMethod,
                                    keyIvHex = curKeyIv,
                                    byteRange = br
                                )
                            )
                            cumSec += dur
                            curDur = null
                            curByteRange = null
                        }
                    }
                }
            }

            if (segments.isEmpty() || cumSec <= 0.5) return null
            val isFmp4 = segments.any { !it.mapUrl.isNullOrBlank() }
            return ParsedVodHls(
                mediaUrl = baseUrl,
                mediaSequence = mediaSeq,
                segments = segments,
                totalDurationSec = cumSec,
                isFmp4 = isFmp4
            )
        }

        internal fun unwrapDisguisedSegment(bytes: ByteArray, isFmp4: Boolean): ByteArray {
            if (bytes.size < 16) return bytes
            if (isFmp4) {
                val limit = minOf(4096, bytes.size - 4)
                for (i in 4..limit) {
                    val b0 = bytes[i]
                    val b1 = bytes[i + 1]
                    val b2 = bytes[i + 2]
                    val b3 = bytes[i + 3]
                    val isBox = (b0 == 'f'.code.toByte() && b1 == 't'.code.toByte() && b2 == 'y'.code.toByte() && b3 == 'p'.code.toByte()) ||
                        (b0 == 's'.code.toByte() && b1 == 't'.code.toByte() && b2 == 'y'.code.toByte() && b3 == 'p'.code.toByte()) ||
                        (b0 == 'm'.code.toByte() && b1 == 'o'.code.toByte() && b2 == 'o'.code.toByte() && b3 == 'f'.code.toByte())
                    if (isBox) {
                        val start = i - 4
                        val boxSize = ((bytes[start].toInt() and 0xFF) shl 24) or
                            ((bytes[start + 1].toInt() and 0xFF) shl 16) or
                            ((bytes[start + 2].toInt() and 0xFF) shl 8) or
                            (bytes[start + 3].toInt() and 0xFF)
                        if (boxSize in 8..16_777_216) {
                            return if (start == 0) bytes else bytes.copyOfRange(start, bytes.size)
                        }
                    }
                }
                return bytes
            }
            if (bytes.size < 377) return bytes
            val limit = minOf(4096, bytes.size - 377)
            for (off in 0..limit) {
                if (bytes[off] == 0x47.toByte() &&
                    bytes[off + 188] == 0x47.toByte() &&
                    bytes[off + 376] == 0x47.toByte()
                ) {
                    return if (off == 0) bytes else bytes.copyOfRange(off, bytes.size)
                }
            }
            return bytes
        }

        internal fun decryptAes128IfNeeded(
            bytes: ByteArray,
            keyBytes: ByteArray?,
            ivHex: String?,
            seqNum: Long
        ): ByteArray {
            if (keyBytes == null || keyBytes.size != 16 || bytes.isEmpty()) return bytes
            val iv = if (!ivHex.isNullOrBlank()) {
                val hex = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
                ByteArray(16) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
            } else {
                ByteBuffer.allocate(16).putLong(8, seqNum).array()
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(bytes)
        }

        internal fun selectNextChunkSegments(
            segments: List<HlsSegment>,
            startIndex: Int,
            doneIndices: Set<Int>,
            targetSec: Double,
            maxSegments: Int = 6
        ): List<HlsSegment> {
            if (segments.isEmpty()) return emptyList()
            val clampedStart = startIndex.coerceIn(0, segments.lastIndex)
            var firstUndone = -1
            for (i in clampedStart until segments.size) {
                if (i !in doneIndices) {
                    firstUndone = i
                    break
                }
            }
            if (firstUndone < 0) return emptyList()
            val selected = ArrayList<HlsSegment>(maxSegments)
            var accDur = 0.0
            val baseMap = segments[firstUndone].mapUrl
            for (i in firstUndone until segments.size) {
                if (i in doneIndices) break
                val seg = segments[i]
                if (selected.isNotEmpty() && seg.mapUrl != baseMap) break
                selected.add(seg)
                accDur += seg.durationSec
                if (accDur >= targetSec || selected.size >= maxSegments) break
            }
            return selected
        }

        internal fun mergePrefetchedCues(
            existing: List<SubtitleSyncCue>,
            incoming: List<SubtitleSyncCue>,
            windowStartMs: Long,
            windowEndMs: Long
        ): List<SubtitleSyncCue> {
            val kept = existing.filter { cue ->
                val mid = (cue.startTimeMs + cue.endTimeMs) / 2L
                mid < windowStartMs || mid >= windowEndMs
            }
            val combined = ArrayList<SubtitleSyncCue>(kept.size + incoming.size)
            combined.addAll(kept)
            combined.addAll(incoming)
            combined.sortBy { it.startTimeMs }
            return combined
        }
    }
}
