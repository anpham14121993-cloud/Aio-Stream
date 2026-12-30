package com.nuvio.tv.core.tts

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.ui.screens.player.SubtitleSyncCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.math.abs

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
    val isFmp4: Boolean,
    val isAudioOnly: Boolean = false
)

data class DownloadedMediaChunk(
    val bytes: ByteArray,
    val ext: String,
    val segments: List<HlsSegment>,
    val storyboardJpeg: ByteArray? = null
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
            .connectionPool(ConnectionPool(4, 60, TimeUnit.SECONDS))
            .followRedirects(true)
            .build()
    }

    suspend fun resolveVodHls(
        streamUrl: String,
        headers: Map<String, String>,
        maxDepth: Int = 2,
        readTimeoutSec: Long = 25L,
        preferVideoOnly: Boolean = false
    ): Result<ParsedVodHls> = withContext(Dispatchers.IO) {
        if (maxDepth < 0 || streamUrl.isBlank()) {
            return@withContext Result.failure(IOException("URL HLS không hợp lệ"))
        }
        val client = if (readTimeoutSec == 25L) {
            httpClient
        } else {
            httpClient.newBuilder()
                .connectTimeout(readTimeoutSec.coerceAtMost(8L), TimeUnit.SECONDS)
                .readTimeout(readTimeoutSec.coerceAtLeast(2L), TimeUnit.SECONDS)
                .build()
        }
        var currentUrl = streamUrl.trim()
        var depth = 0
        var pickedAudioOnly = false
        while (depth <= maxDepth) {
            val resp = fetchBytes(currentUrl, headers, null, client).getOrElse { return@withContext Result.failure(it) }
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
                val nextUrl = if (preferVideoOnly) {
                    pickLowestVideoVariant(lines, finalUrl)
                } else {
                    val (url, isAudio) = pickMasterVariantWithKind(lines, finalUrl)
                    if (isAudio) pickedAudioOnly = true
                    url
                } ?: return@withContext Result.failure(IOException("Không tìm thấy biến thể audio/video trong master HLS"))
                currentUrl = nextUrl
                depth++
                continue
            }
            val parsed = parseVodMediaPlaylist(lines, finalUrl)
                ?: return@withContext Result.failure(IOException("Nguồn HLS trực tiếp (live) hoặc thiếu segment VOD"))
            return@withContext Result.success(parsed.copy(isAudioOnly = if (preferVideoOnly) false else pickedAudioOnly))
        }
        Result.failure(IOException("Không giải được playlist VOD HLS"))
    }

    suspend fun downloadChunkPayload(
        plan: ParsedVodHls,
        chunkSegs: List<HlsSegment>,
        headers: Map<String, String>,
        mapCache: MutableMap<String, ByteArray>,
        keyCache: MutableMap<String, ByteArray>,
        cacheDir: File? = null,
        stripVideo: Boolean = true,
        captureStoryboard: Boolean = false,
        videoPlan: ParsedVodHls? = null,
        videoMapCache: MutableMap<String, ByteArray>? = null,
        videoKeyCache: MutableMap<String, ByteArray>? = null
    ): Result<DownloadedMediaChunk> = withContext(Dispatchers.IO) {
        if (chunkSegs.isEmpty()) {
            return@withContext Result.failure(IOException("Danh sách segment rỗng"))
        }
        val targetMapUrl = chunkSegs[0].mapUrl
        val isFmp4 = plan.isFmp4 || !targetMapUrl.isNullOrBlank()
        val sameMapSegs = chunkSegs.takeWhile { it.mapUrl == targetMapUrl }
        if (sameMapSegs.isEmpty()) {
            return@withContext Result.failure(IOException("Danh sách segment rỗng"))
        }

        val initBytes = if (isFmp4 && !targetMapUrl.isNullOrBlank()) {
            mapCache[targetMapUrl] ?: run {
                val fetched = fetchBytes(targetMapUrl, headers, null)
                    .getOrElse { return@withContext Result.failure(it) }
                val clean = unwrapDisguisedSegment(fetched.second, isFmp4 = true)
                mapCache[targetMapUrl] = clean
                clean
            }
        } else {
            null
        }

        val missingKeyUrls = sameMapSegs
            .filter { it.keyMethod.equals("AES-128", ignoreCase = true) && !it.keyUrl.isNullOrBlank() }
            .mapNotNull { it.keyUrl }
            .distinct()
            .filter { !keyCache.containsKey(it) }
        if (missingKeyUrls.isNotEmpty()) {
            val keyResults = coroutineScope {
                missingKeyUrls.map { ku ->
                    async { ku to fetchBytes(ku, headers, null) }
                }.awaitAll()
            }
            for ((ku, kr) in keyResults) {
                val kf = kr.getOrElse { return@withContext Result.failure(it) }
                keyCache[ku] = kf.second
            }
        }

        val fetchedByIdx = HashMap<Int, ByteArray>(sameMapSegs.size)
        for (wave in sameMapSegs.chunked(3)) {
            val waveResults = coroutineScope {
                wave.map { seg ->
                    async { seg.index to fetchBytes(seg.url, headers, seg.byteRange) }
                }.awaitAll()
            }
            for ((idx, res) in waveResults) {
                val data = res.getOrElse { return@withContext Result.failure(it) }.second
                fetchedByIdx[idx] = data
            }
        }

        val out = ByteArrayOutputStream(512 * 1024)
        if (initBytes != null) {
            out.write(initBytes)
        }
        val included = ArrayList<HlsSegment>(sameMapSegs.size)
        for (seg in sameMapSegs) {
            if (included.isNotEmpty() && out.size() >= MAX_CHUNK_BYTES) break
            var segBytes = fetchedByIdx[seg.index] ?: break
            if (seg.keyMethod.equals("AES-128", ignoreCase = true) && !seg.keyUrl.isNullOrBlank()) {
                val keyBytes = keyCache[seg.keyUrl]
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
        val rawBytes = out.toByteArray()
        val rawExt = if (isFmp4) "mp4" else "ts"
        val chunkStartSec = included.first().startSec
        val chunkDurSec = included.sumOf { it.durationSec }.coerceAtLeast(1.0)
        val sbJpeg = if (captureStoryboard) {
            if (!plan.isAudioOnly) {
                extractStoryboardJpeg(rawBytes, rawExt, chunkStartSec, chunkDurSec, cacheDir)
            } else if (videoPlan != null && videoMapCache != null && videoKeyCache != null) {
                captureSparseVideoStoryboard(
                    videoPlan = videoPlan,
                    chunkStartSec = chunkStartSec,
                    chunkDurationSec = chunkDurSec,
                    headers = headers,
                    videoMapCache = videoMapCache,
                    videoKeyCache = videoKeyCache,
                    cacheDir = cacheDir
                )
            } else {
                null
            }
        } else {
            null
        }
        val (finalBytes, finalExt) = if (stripVideo) {
            stripVideoIfHelpful(rawBytes, rawExt, cacheDir)
        } else {
            rawBytes to rawExt
        }
        Result.success(
            DownloadedMediaChunk(
                bytes = finalBytes,
                ext = finalExt,
                segments = included,
                storyboardJpeg = sbJpeg
            )
        )
    }

    suspend fun captureSparseVideoStoryboard(
        videoPlan: ParsedVodHls,
        chunkStartSec: Double,
        chunkDurationSec: Double,
        headers: Map<String, String>,
        videoMapCache: MutableMap<String, ByteArray>,
        videoKeyCache: MutableMap<String, ByteArray>,
        cacheDir: File?
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (cacheDir == null || videoPlan.segments.isEmpty()) return@withContext null
        runCatching {
            val t1 = chunkStartSec + 1.0
            val t2 = chunkStartSec + (chunkDurationSec * 0.55)
            val idx1 = videoPlan.segments.indexOfFirst { (it.startSec + it.durationSec) > t1 }
                .takeIf { it >= 0 } ?: return@runCatching null
            val idx2 = videoPlan.segments.indexOfFirst { (it.startSec + it.durationSec) > t2 }
                .takeIf { it >= 0 } ?: idx1
            val picked = ArrayList<HlsSegment>(2)
            picked.add(videoPlan.segments[idx1])
            if (idx2 != idx1 && videoPlan.segments[idx2].mapUrl == videoPlan.segments[idx1].mapUrl) {
                picked.add(videoPlan.segments[idx2])
            }
            val mapUrl = picked[0].mapUrl
            val isFmp4 = videoPlan.isFmp4 || !mapUrl.isNullOrBlank()
            val out = ByteArrayOutputStream(512 * 1024)
            if (isFmp4 && !mapUrl.isNullOrBlank()) {
                val initBytes = videoMapCache[mapUrl] ?: run {
                    val fetched = fetchBytes(mapUrl, headers, null).getOrNull() ?: return@runCatching null
                    val clean = unwrapDisguisedSegment(fetched.second, isFmp4 = true)
                    videoMapCache[mapUrl] = clean
                    clean
                }
                if (initBytes.size > MAX_VIDEO_SB_BYTES) return@runCatching null
                out.write(initBytes)
            }
            val usedSegs = ArrayList<HlsSegment>(2)
            for (seg in picked) {
                if (seg.keyMethod.equals("AES-128", ignoreCase = true) && !seg.keyUrl.isNullOrBlank()) {
                    if (!videoKeyCache.containsKey(seg.keyUrl)) {
                        val kf = fetchBytes(seg.keyUrl, headers, null).getOrNull() ?: return@runCatching null
                        videoKeyCache[seg.keyUrl] = kf.second
                    }
                }
                val fetched = fetchBytes(seg.url, headers, seg.byteRange).getOrNull() ?: break
                var segBytes = fetched.second
                if (seg.keyMethod.equals("AES-128", ignoreCase = true) && !seg.keyUrl.isNullOrBlank()) {
                    segBytes = decryptAes128IfNeeded(
                        bytes = segBytes,
                        keyBytes = videoKeyCache[seg.keyUrl],
                        ivHex = seg.keyIvHex,
                        seqNum = videoPlan.mediaSequence + seg.index
                    )
                }
                segBytes = unwrapDisguisedSegment(segBytes, isFmp4 = isFmp4)
                if (out.size() + segBytes.size > MAX_VIDEO_SB_BYTES) break
                out.write(segBytes)
                usedSegs.add(seg)
            }
            if (usedSegs.isEmpty() || out.size() < 4096) return@runCatching null
            val sbStart = usedSegs.first().startSec
            val sbDur = usedSegs.sumOf { it.durationSec }.coerceAtLeast(1.0)
            extractStoryboardJpeg(
                mediaBytes = out.toByteArray(),
                ext = if (isFmp4) "mp4" else "ts",
                chunkStartSec = sbStart,
                chunkDurationSec = sbDur,
                cacheDir = cacheDir
            )
        }.getOrNull()
    }

    private suspend fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        byteRange: Pair<Long, Long>?,
        client: OkHttpClient = httpClient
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
        val call = client.newCall(builder.build())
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
        internal const val BLOCKED_HOST_TTL_MS = 30L * 60L * 1000L
        internal const val STORYBOARD_INTERVAL_SEC = 48.0
        private const val MAX_VIDEO_SB_BYTES = 3 * 1024 * 1024
        private const val SB_CELL_W = 256
        private const val SB_CELL_H = 144
        private const val TS_PACKET_SIZE = 188
        private val TS_AUDIO_STREAM_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87)
        private val blockedHostExpiryMs = ConcurrentHashMap<String, Long>()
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

        internal fun extractHost(url: String): String? {
            return runCatching { URI(url.trim()).host?.trim()?.lowercase() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }

        internal fun isPrivateOrLoopbackHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]") return true
            if (host.startsWith("10.") || host.startsWith("192.168.")) return true
            if (host.startsWith("172.")) {
                val second = host.split('.').getOrNull(1)?.toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }

        internal fun isLikelyVpsBlocked(url: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            val host = extractHost(url) ?: return false
            if (isPrivateOrLoopbackHost(host)) return true
            val expiry = blockedHostExpiryMs[host] ?: return false
            if (expiry <= nowMs) {
                blockedHostExpiryMs.remove(host, expiry)
                return false
            }
            return true
        }

        internal fun markVpsBlocked(url: String, nowMs: Long = System.currentTimeMillis()) {
            val host = extractHost(url) ?: return
            if (isPrivateOrLoopbackHost(host)) return
            blockedHostExpiryMs[host] = nowMs + BLOCKED_HOST_TTL_MS
        }

        internal fun clearBlockedHostsForTests() {
            blockedHostExpiryMs.clear()
        }

        /**
         * Pure-Kotlin MPEG-TS audio-only PID filter. Drops video packets while keeping PAT, PMT, and audio PIDs
         * so upload shrinks ~10-20x without decoding or temp files.
         */
        internal fun stripVideoFromMpegTs(bytes: ByteArray): ByteArray? {
            if (bytes.size < TS_PACKET_SIZE * 4 || bytes[0] != 0x47.toByte()) return null
            val totalPackets = bytes.size / TS_PACKET_SIZE
            var pmtPid = -1

            // Pass 1: find PMT PID from PAT (PID 0x0000)
            for (p in 0 until totalPackets) {
                val off = p * TS_PACKET_SIZE
                if (bytes[off] != 0x47.toByte()) continue
                val b1 = bytes[off + 1].toInt() and 0xFF
                val b2 = bytes[off + 2].toInt() and 0xFF
                val pusi = (b1 and 0x40) != 0
                val pid = ((b1 and 0x1F) shl 8) or b2
                if (pid != 0x0000 || !pusi) continue
                val sec = tsSectionStart(bytes, off) ?: continue
                if (sec + 8 >= off + TS_PACKET_SIZE || (bytes[sec].toInt() and 0xFF) != 0x00) continue
                val secLen = ((bytes[sec + 1].toInt() and 0x0F) shl 8) or (bytes[sec + 2].toInt() and 0xFF)
                val end = minOf(sec + 3 + secLen - 4, off + TS_PACKET_SIZE)
                var pos = sec + 8
                while (pos + 4 <= end) {
                    val progNum = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                    val candPid = ((bytes[pos + 2].toInt() and 0x1F) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                    if (progNum != 0 && candPid in 0x0010..0x1FFE) {
                        pmtPid = candPid
                        break
                    }
                    pos += 4
                }
                if (pmtPid >= 0) break
            }
            if (pmtPid < 0) return null

            // Pass 2: collect audio PIDs from PMT
            val audioPids = HashSet<Int>()
            for (p in 0 until totalPackets) {
                val off = p * TS_PACKET_SIZE
                if (bytes[off] != 0x47.toByte()) continue
                val b1 = bytes[off + 1].toInt() and 0xFF
                val b2 = bytes[off + 2].toInt() and 0xFF
                val pusi = (b1 and 0x40) != 0
                val pid = ((b1 and 0x1F) shl 8) or b2
                if (pid != pmtPid || !pusi) continue
                val sec = tsSectionStart(bytes, off) ?: continue
                if (sec + 12 >= off + TS_PACKET_SIZE || (bytes[sec].toInt() and 0xFF) != 0x02) continue
                val secLen = ((bytes[sec + 1].toInt() and 0x0F) shl 8) or (bytes[sec + 2].toInt() and 0xFF)
                val progInfoLen = ((bytes[sec + 10].toInt() and 0x0F) shl 8) or (bytes[sec + 11].toInt() and 0xFF)
                val end = minOf(sec + 3 + secLen - 4, off + TS_PACKET_SIZE)
                var pos = sec + 12 + progInfoLen
                while (pos + 5 <= end) {
                    val streamType = bytes[pos].toInt() and 0xFF
                    val elemPid = ((bytes[pos + 1].toInt() and 0x1F) shl 8) or (bytes[pos + 2].toInt() and 0xFF)
                    val esInfoLen = ((bytes[pos + 3].toInt() and 0x0F) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    if (streamType in TS_AUDIO_STREAM_TYPES) {
                        audioPids.add(elemPid)
                    }
                    pos += 5 + esInfoLen
                }
                if (audioPids.isNotEmpty()) break
            }
            if (audioPids.isEmpty()) return null

            // Pass 3: copy PAT + PMT + audio PID packets
            val out = ByteArrayOutputStream(minOf(bytes.size, 512 * 1024))
            var audioPackets = 0
            for (p in 0 until totalPackets) {
                val off = p * TS_PACKET_SIZE
                if (bytes[off] != 0x47.toByte()) continue
                val b1 = bytes[off + 1].toInt() and 0xFF
                val b2 = bytes[off + 2].toInt() and 0xFF
                val pid = ((b1 and 0x1F) shl 8) or b2
                if (pid == 0x0000 || pid == pmtPid || pid in audioPids) {
                    out.write(bytes, off, TS_PACKET_SIZE)
                    if (pid in audioPids) audioPackets++
                }
            }
            if (audioPackets < 4 || out.size() >= (bytes.size * 7L / 10L)) return null
            return out.toByteArray()
        }

        private fun tsSectionStart(bytes: ByteArray, pktOff: Int): Int? {
            val afc = (bytes[pktOff + 3].toInt() ushr 4) and 0x03
            if ((afc and 0x01) == 0) return null
            var pos = pktOff + 4
            if ((afc and 0x02) != 0) {
                if (pos >= pktOff + TS_PACKET_SIZE) return null
                val afLen = bytes[pos].toInt() and 0xFF
                pos += 1 + afLen
            }
            if (pos >= pktOff + TS_PACKET_SIZE) return null
            val ptr = bytes[pos].toInt() and 0xFF
            val sec = pos + 1 + ptr
            return if (sec < pktOff + TS_PACKET_SIZE) sec else null
        }

        internal fun extractAudioOnlyM4a(bytes: ByteArray, ext: String, cacheDir: File?): Pair<ByteArray, String>? {
            if (cacheDir == null || bytes.size < 350_000) return null
            val uid = UUID.randomUUID().toString().replace("-", "").take(12)
            val inFile = File(cacheDir, "ai_strip_$uid.$ext")
            val outFile = File(cacheDir, "ai_strip_$uid.m4a")
            var extractor: MediaExtractor? = null
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            return try {
                inFile.writeBytes(bytes)
                extractor = MediaExtractor()
                extractor.setDataSource(inFile.absolutePath)
                var audioTrackIdx = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                    if (mime == "audio/mp4a-latm" || mime == "audio/mpeg") {
                        audioTrackIdx = i
                        audioFormat = fmt
                        break
                    }
                }
                if (audioTrackIdx < 0 || audioFormat == null) return null
                extractor.selectTrack(audioTrackIdx)
                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val outTrack = muxer.addTrack(audioFormat)
                muxer.start()
                muxerStarted = true

                val bufSize = runCatching {
                    audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 512 * 1024)
                }.getOrDefault(256 * 1024)
                val buffer = ByteBuffer.allocate(bufSize)
                val info = MediaCodec.BufferInfo()
                var basePts = Long.MIN_VALUE
                var lastPts = 0L
                while (true) {
                    buffer.clear()
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    val rawPts = extractor.sampleTime
                    if (basePts == Long.MIN_VALUE) basePts = rawPts
                    val normPts = maxOf(lastPts, (rawPts - basePts).coerceAtLeast(0L))
                    lastPts = normPts
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = normPts
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(outTrack, buffer, info)
                    extractor.advance()
                }
                muxer.stop()
                muxerStarted = false
                if (!outFile.exists()) return null
                val m4aBytes = outFile.readBytes()
                if (m4aBytes.size in 512 until (bytes.size * 8L / 10L).toInt()) {
                    m4aBytes to "m4a"
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            } finally {
                if (muxerStarted) {
                    runCatching { muxer?.stop() }
                }
                runCatching { muxer?.release() }
                runCatching { extractor?.release() }
                runCatching { inFile.delete() }
                runCatching { outFile.delete() }
            }
        }

        internal fun stripVideoIfHelpful(bytes: ByteArray, ext: String, cacheDir: File?): Pair<ByteArray, String> {
            if (ext.equals("ts", ignoreCase = true)) {
                val stripped = stripVideoFromMpegTs(bytes)
                if (stripped != null) return stripped to "ts"
            }
            val m4a = runCatching { extractAudioOnlyM4a(bytes, ext, cacheDir) }.getOrNull()
            if (m4a != null) return m4a
            return bytes to ext
        }

        @OptIn(UnstableApi::class)
        internal fun pickAudioOnlyUrlFromMultivariant(mvp: HlsMultivariantPlaylist?): String? {
            if (mvp == null) return null
            val audioCandidates = mvp.audios.filter { it.url != null }
            val defaultAudio = audioCandidates.firstOrNull { (it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }
            return (defaultAudio ?: audioCandidates.firstOrNull())?.url?.toString()
        }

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

        internal fun formatStoryboardClock(sec: Double): String {
            val total = sec.coerceAtLeast(0.0).toLong()
            val h = total / 3600L
            val m = (total % 3600L) / 60L
            val s = total % 60L
            return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        }

        internal fun shouldCaptureTier2Storyboard(
            appliedInitial: Boolean,
            chunkStartSec: Double,
            lastStoryboardSec: Double?,
            intervalSec: Double = STORYBOARD_INTERVAL_SEC
        ): Boolean {
            if (!appliedInitial) return false
            if (lastStoryboardSec == null) return true
            return abs(chunkStartSec - lastStoryboardSec) >= intervalSec
        }

        internal fun extractStoryboardJpeg(
            mediaBytes: ByteArray,
            ext: String,
            chunkStartSec: Double,
            chunkDurationSec: Double,
            cacheDir: File?
        ): ByteArray? {
            if (cacheDir == null || mediaBytes.size < 4096) return null
            val uid = UUID.randomUUID().toString().replace("-", "").take(12)
            val safeExt = ext.trim().lowercase().ifBlank { "ts" }
            val tempFile = File(cacheDir, "ai_sb_$uid.$safeExt")
            var retriever: MediaMetadataRetriever? = null
            var gridBitmap: Bitmap? = null
            return try {
                tempFile.writeBytes(mediaBytes)
                val mmr = MediaMetadataRetriever()
                retriever = mmr
                mmr.setDataSource(tempFile.absolutePath)
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                    ?: (chunkDurationSec * 1000.0).toLong().coerceAtLeast(1000L)
                val baseUs = (chunkStartSec * 1_000_000.0).toLong().coerceAtLeast(0L)
                val fracs = doubleArrayOf(0.10, 0.35, 0.65, 0.90)

                fun grabFrame(timeUs: Long): Bitmap? {
                    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        runCatching {
                            mmr.getScaledFrameAtTime(
                                timeUs,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                SB_CELL_W,
                                SB_CELL_H
                            )
                        }.getOrNull()
                    } else {
                        runCatching {
                            mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }.getOrNull()
                    }
                }

                val outW = SB_CELL_W * 2
                val outH = SB_CELL_H * 2
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565)
                gridBitmap = bmp
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.BLACK)

                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(170, 0, 0, 0)
                    style = Paint.Style.FILL
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 15f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                }
                val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val fm = textPaint.fontMetrics
                var decodedCount = 0

                for (slot in fracs.indices) {
                    val offsetMs = (durMs * fracs[slot]).toLong().coerceIn(0L, maxOf(0L, durMs - 100L))
                    val localUs = offsetMs * 1000L
                    var frame = grabFrame(localUs)
                        ?: if (baseUs > 0L) grabFrame(baseUs + localUs) else null
                    if (frame == null && slot == 0) {
                        frame = grabFrame(-1L)
                    }
                    if (frame == null) continue
                    val col = slot % 2
                    val row = slot / 2
                    val cellLeft = col * SB_CELL_W
                    val cellTop = row * SB_CELL_H
                    try {
                        val srcW = frame.width.coerceAtLeast(1)
                        val srcH = frame.height.coerceAtLeast(1)
                        val scale = minOf(SB_CELL_W.toFloat() / srcW, SB_CELL_H.toFloat() / srcH)
                        val drawW = (srcW * scale).toInt().coerceAtLeast(1)
                        val drawH = (srcH * scale).toInt().coerceAtLeast(1)
                        val dstLeft = cellLeft + (SB_CELL_W - drawW) / 2
                        val dstTop = cellTop + (SB_CELL_H - drawH) / 2
                        canvas.drawBitmap(
                            frame,
                            Rect(0, 0, srcW, srcH),
                            Rect(dstLeft, dstTop, dstLeft + drawW, dstTop + drawH),
                            imgPaint
                        )
                        val label = formatStoryboardClock(chunkStartSec + (offsetMs / 1000.0))
                        val tw = textPaint.measureText(label)
                        val padX = 5f
                        val padY = 3f
                        val rect = RectF(
                            cellLeft + 4f,
                            cellTop + 4f,
                            cellLeft + 4f + tw + padX * 2f,
                            cellTop + 4f + (fm.descent - fm.ascent) + padY * 2f
                        )
                        canvas.drawRoundRect(rect, 3f, 3f, bgPaint)
                        canvas.drawText(label, rect.left + padX, rect.top + padY - fm.ascent, textPaint)
                        decodedCount++
                    } finally {
                        runCatching { frame.recycle() }
                    }
                }
                if (decodedCount == 0) return null
                val bos = ByteArrayOutputStream(32 * 1024)
                val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 68, bos)
                if (!ok) return null
                val jpeg = bos.toByteArray()
                if (jpeg.size in 1024..220_000 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) {
                    jpeg
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { gridBitmap?.recycle() }
                runCatching { retriever?.release() }
                runCatching { tempFile.delete() }
            }
        }

        @OptIn(UnstableApi::class)
        internal fun pickLowestVideoUrlFromMultivariant(mvp: HlsMultivariantPlaylist?): String? {
            if (mvp == null) return null
            val valid = mvp.variants.filter { it.url != null }
            if (valid.isEmpty()) return null
            val lowest = valid.filter { it.format.bitrate > 0 }.minByOrNull { it.format.bitrate }
                ?: valid.first()
            return lowest.url.toString()
        }

        internal fun pickLowestVideoVariant(lines: List<String>, baseUrl: String): String? {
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

        internal fun pickMasterVariantWithKind(lines: List<String>, baseUrl: String): Pair<String?, Boolean> {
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
                return (audioDefault ?: audioAny) to true
            }
            return pickLowestVideoVariant(lines, baseUrl) to false
        }

        internal fun pickMasterVariant(lines: List<String>, baseUrl: String): String? {
            return pickMasterVariantWithKind(lines, baseUrl).first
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
