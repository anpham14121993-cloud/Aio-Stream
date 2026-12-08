package com.nuvio.tv.core.tts

import android.content.Context
import com.nuvio.tv.core.network.IPv4FirstDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Online Microsoft Edge Read-Aloud Neural TTS client (free `speech.platform.bing.com` WebSocket).
 *
 * Uses `Sec-MS-GEC` v2 (`EdgeTtsDrm`), RFC 2616 `Date` clock-skew recovery on HTTP 403,
 * automatic retry with fresh `ConnectionId` / `muid` against Microsoft's transient
 * `ConnectionClosedBeforeAudio` drops, bounded concurrency, and striped disk caching.
 */
class EdgeTtsEngine(private val context: Context) {

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(7, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)
            .build()
    }

    private val cacheDir: File by lazy {
        File(context.cacheDir, "tts_cache").apply { mkdirs() }
    }

    private val stripedLocks = Array(32) { Mutex() }
    private val concurrencySemaphore = Semaphore(MAX_CONCURRENT_SOCKETS)
    private val writeCounter = AtomicInteger(0)

    private sealed interface AttemptResult {
        data class Success(val mp3Bytes: ByteArray) : AttemptResult
        data class ClockSkew403(val dateHeader: String?) : AttemptResult
        data class TransientError(val reason: String) : AttemptResult
    }

    suspend fun synthesizeToMp3(
        text: String,
        voiceFullName: String = DEFAULT_VI_FEMALE_VOICE,
        prosodyRate: String = "+0%",
        prosodyPitch: String = "+0Hz",
        prosodyVolume: String = "+0%",
        targetCacheKey: String? = null
    ): File? = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return@withContext null

        val key = targetCacheKey ?: sha256Short(
            "edge|$voiceFullName|$prosodyRate|$prosodyPitch|$prosodyVolume|$cleanText"
        )
        val outFile = File(cacheDir, "edge_$key.mp3")
        if (outFile.exists() && outFile.length() > MIN_VALID_MP3_BYTES) {
            runCatching { outFile.setLastModified(System.currentTimeMillis()) }
            return@withContext outFile
        }

        val lock = stripedLocks[(key.hashCode() and 0x7FFF_FFFF) % stripedLocks.size]
        lock.withLock {
            currentCoroutineContext().ensureActive()
            if (outFile.exists() && outFile.length() > MIN_VALID_MP3_BYTES) {
                runCatching { outFile.setLastModified(System.currentTimeMillis()) }
                return@withLock outFile
            }

            val chunks = splitIntoChunks(cleanText, MAX_CHUNK_CHARS)
            if (chunks.isEmpty()) return@withLock null

            val mergedAudio = ByteArrayOutputStream(chunks.size * 16_384)
            for (chunk in chunks) {
                currentCoroutineContext().ensureActive()
                val chunkBytes = synthesizeChunkWithRetry(
                    chunk = chunk,
                    voiceFullName = voiceFullName,
                    prosodyRate = prosodyRate,
                    prosodyPitch = prosodyPitch,
                    prosodyVolume = prosodyVolume
                ) ?: return@withLock null
                mergedAudio.write(chunkBytes)
            }

            val payload = mergedAudio.toByteArray()
            if (payload.size <= MIN_VALID_MP3_BYTES) return@withLock null

            val tmpFile = File(cacheDir, "edge_$key.mp3.tmp")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(payload)
                    fos.flush()
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.delete()
                    return@withLock null
                }
                maybePruneCache()
                outFile
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (_: Throwable) {
                tmpFile.delete()
                null
            }
        }
    }

    private suspend fun synthesizeChunkWithRetry(
        chunk: String,
        voiceFullName: String,
        prosodyRate: String,
        prosodyPitch: String,
        prosodyVolume: String
    ): ByteArray? {
        for (attempt in 1..MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val outcome = concurrencySemaphore.withPermit {
                synthesizeSingleSocketAttempt(
                    text = chunk,
                    voiceFullName = voiceFullName,
                    prosodyRate = prosodyRate,
                    prosodyPitch = prosodyPitch,
                    prosodyVolume = prosodyVolume
                )
            }
            when (outcome) {
                is AttemptResult.Success -> return outcome.mp3Bytes
                is AttemptResult.ClockSkew403 -> {
                    val adjusted = EdgeTtsDrm.adjustClockSkewFromDateHeader(outcome.dateHeader)
                    if (!adjusted && attempt >= MAX_ATTEMPTS) return null
                    delay(180L)
                }
                is AttemptResult.TransientError -> {
                    if (attempt >= MAX_ATTEMPTS) return null
                    delay(attempt * 240L)
                }
            }
        }
        return null
    }

    private suspend fun synthesizeSingleSocketAttempt(
        text: String,
        voiceFullName: String,
        prosodyRate: String,
        prosodyPitch: String,
        prosodyVolume: String
    ): AttemptResult {
        val connId = EdgeTtsDrm.generateConnectionId()
        val gec = EdgeTtsDrm.generateSecMsGecV2()
        val muid = EdgeTtsDrm.generateMuid()
        val url = "${EdgeTtsDrm.WSS_BASE_URL}" +
            "?TrustedClientToken=${EdgeTtsDrm.TRUSTED_CLIENT_TOKEN}" +
            "&ConnectionId=$connId" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}"

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", EdgeTtsDrm.EDGE_ORIGIN)
            .header("User-Agent", EdgeTtsDrm.EDGE_USER_AGENT)
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$muid;")
            .build()

        val deferred = CompletableDeferred<AttemptResult>()
        val audioOut = ByteArrayOutputStream(20_480)
        val escapedText = EdgeTtsDrm.escapeXml(text)
        val ssml = buildSsml(
            voiceFullName = voiceFullName,
            prosodyRate = prosodyRate,
            prosodyPitch = prosodyPitch,
            prosodyVolume = prosodyVolume,
            escapedText = escapedText
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = EdgeTtsDrm.edgeDateString()
                val speechConfig = buildString {
                    append("X-Timestamp:").append(ts).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append(SPEECH_CONFIG_JSON).append("\r\n")
                }
                val reqId = EdgeTtsDrm.generateConnectionId()
                val ssmlFrame = buildString {
                    append("X-RequestId:").append(reqId).append("\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:").append(ts).append("Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssml)
                }
                if (!webSocket.send(speechConfig) || !webSocket.send(ssmlFrame)) {
                    deferred.complete(AttemptResult.TransientError("ws_send_failed"))
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    val bytes = synchronized(audioOut) { audioOut.toByteArray() }
                    if (bytes.size > MIN_VALID_MP3_BYTES && looksLikeMp3Audio(bytes)) {
                        deferred.complete(AttemptResult.Success(bytes))
                    } else {
                        deferred.complete(AttemptResult.TransientError("empty_or_invalid_audio"))
                    }
                    runCatching { webSocket.close(1000, "done") }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val raw = bytes.toByteArray()
                if (raw.size < 2) return
                val headerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                val payloadStart = 2 + headerLen
                if (headerLen <= 0 || payloadStart >= raw.size) return
                val headerText = String(raw, 2, headerLen, Charsets.UTF_8)
                if (!headerText.contains("Path:audio")) return
                if (!headerText.contains("Content-Type:audio/mpeg")) return
                val audioLen = raw.size - payloadStart
                if (audioLen > 0) {
                    synchronized(audioOut) {
                        if (audioOut.size() + audioLen <= MAX_CLIP_BYTES) {
                            audioOut.write(raw, payloadStart, audioLen)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(code, reason) }
                if (!deferred.isCompleted) {
                    deferred.complete(AttemptResult.TransientError("closing_$code"))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    deferred.complete(AttemptResult.TransientError("closed_$code"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 403) {
                    deferred.complete(AttemptResult.ClockSkew403(response.header("Date")))
                } else {
                    deferred.complete(
                        AttemptResult.TransientError(
                            "${t.javaClass.simpleName}:${t.message ?: response?.code}"
                        )
                    )
                }
            }
        }

        val ws = wsClient.newWebSocket(request, listener)
        return try {
            val result = withTimeoutOrNull(ATTEMPT_TIMEOUT_MS) {
                deferred.await()
            }
            if (result == null) {
                ws.cancel()
                AttemptResult.TransientError("attempt_timeout")
            } else {
                result
            }
        } catch (e: CancellationException) {
            ws.cancel()
            throw e
        }
    }

    private fun buildSsml(
        voiceFullName: String,
        prosodyRate: String,
        prosodyPitch: String,
        prosodyVolume: String,
        escapedText: String
    ): String {
        // Microsoft Edge Read Aloud requires xml:lang='en-US' even for non-English voices.
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voiceFullName'>" +
            "<prosody pitch='$prosodyPitch' rate='$prosodyRate' volume='$prosodyVolume'>" +
            escapedText +
            "</prosody></voice></speak>"
    }

    private fun looksLikeMp3Audio(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        // ID3 tag or MPEG audio frame sync (0xFF 0xE0..0xFF)
        if (bytes[0] == 0x49.toByte() && bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte()) {
            return true
        }
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xE0) == 0xE0
    }

    private fun maybePruneCache() {
        if (writeCounter.incrementAndGet() % PRUNE_INTERVAL != 0) return
        val files = cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith("edge_") && file.name.endsWith(".mp3")
        } ?: return

        var totalBytes = files.sumOf { it.length() }
        if (files.size <= MAX_CACHE_FILES && totalBytes <= MAX_CACHE_BYTES) return

        val sorted = files.sortedBy { it.lastModified() }
        var remainingCount = sorted.size
        for (file in sorted) {
            if (remainingCount <= MAX_CACHE_FILES && totalBytes <= MAX_CACHE_BYTES) break
            val size = file.length()
            if (file.delete()) {
                remainingCount--
                totalBytes -= size
            }
        }
    }

    companion object {
        const val DEFAULT_VI_FEMALE_VOICE =
            "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)"
        const val DEFAULT_VI_MALE_VOICE =
            "Microsoft Server Speech Text to Speech Voice (vi-VN, NamMinhNeural)"

        private const val SPEECH_CONFIG_JSON =
            """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"true","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""

        private const val MAX_CHUNK_CHARS = 380
        private const val MAX_ATTEMPTS = 3
        private const val MAX_CONCURRENT_SOCKETS = 3
        private const val ATTEMPT_TIMEOUT_MS = 7_500L
        private const val MIN_VALID_MP3_BYTES = 256
        private const val MAX_CLIP_BYTES = 2 * 1024 * 1024
        private const val MAX_CACHE_FILES = 320
        private const val MAX_CACHE_BYTES = 24L * 1024L * 1024L
        private const val PRUNE_INTERVAL = 24

        internal fun splitIntoChunks(text: String, maxChars: Int): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (trimmed.length <= maxChars) return listOf(trimmed)

            val result = mutableListOf<String>()
            var remaining = trimmed
            while (remaining.length > maxChars) {
                var splitIdx = -1
                val minBreak = (maxChars * 0.45f).toInt()
                for (i in maxChars downTo minBreak) {
                    val c = remaining[i]
                    if (c == '.' || c == '!' || c == '?' || c == ';' || c == ',') {
                        splitIdx = i + 1
                        break
                    }
                }
                if (splitIdx < 0) {
                    splitIdx = remaining.lastIndexOf(' ', maxChars)
                }
                if (splitIdx <= 0) {
                    splitIdx = maxChars
                }
                val part = remaining.substring(0, splitIdx).trim()
                if (part.isNotEmpty()) result.add(part)
                remaining = remaining.substring(splitIdx).trim()
            }
            if (remaining.isNotEmpty()) result.add(remaining)
            return result
        }

        private fun sha256Short(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
