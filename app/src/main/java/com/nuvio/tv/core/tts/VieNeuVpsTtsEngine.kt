package com.nuvio.tv.core.tts

import android.content.Context
import com.nuvio.tv.core.network.IPv4FirstDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Client for self-hosted `VieNeu-TTS-Rust` HTTP API (`POST /v1/audio/speech`, `GET /health`, `GET /v1/voices`).
 * Requests 48 kHz mono PCM WAV directly so `PersistentTtsAudioStream` plays with zero MediaCodec decode overhead.
 */
class VieNeuVpsTtsEngine(private val context: Context) {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(3, 60, TimeUnit.SECONDS))
            .followRedirects(true)
            .build()
    }

    private val cacheDir: File by lazy {
        File(context.cacheDir, "tts_cache").apply { mkdirs() }
    }

    private val stripedLocks = Array(32) { Mutex() }
    private val writeCounter = AtomicInteger(0)

    @Volatile
    private var lastError: String? = null

    fun lastErrorMessage(): String? = lastError

    private sealed interface FetchOutcome {
        data class Success(val bytes: ByteArray) : FetchOutcome
        data class HttpError(val code: Int) : FetchOutcome
        data class NetworkError(val error: IOException) : FetchOutcome
        data object InvalidPayload : FetchOutcome
    }

    suspend fun synthesizeToWav(
        text: String,
        remoteVoiceId: String,
        serverUrl: String,
        apiKey: String,
        cloneCandidates: Int = 1,
        targetCacheKey: String? = null
    ): File? = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        val baseUrl = normalizeBaseUrl(serverUrl)
        if (cleanText.isEmpty() || baseUrl.isEmpty() || remoteVoiceId.isBlank()) {
            return@withContext null
        }

        val safeCandidates = cloneCandidates.coerceIn(1, 4)
        val key = targetCacheKey ?: sha256Short("vn1|$baseUrl|$remoteVoiceId|$safeCandidates|$cleanText")
        val outFile = File(cacheDir, "vn_$key.wav")
        if (isValidCachedWav(outFile)) {
            runCatching { outFile.setLastModified(System.currentTimeMillis()) }
            lastError = null
            return@withContext outFile
        }

        val lock = stripedLocks[(key.hashCode() and 0x7FFF_FFFF) % stripedLocks.size]
        lock.withLock {
            currentCoroutineContext().ensureActive()
            if (isValidCachedWav(outFile)) {
                runCatching { outFile.setLastModified(System.currentTimeMillis()) }
                lastError = null
                return@withLock outFile
            }

            val payload = requestSpeechWithRetry(
                baseUrl = baseUrl,
                apiKey = apiKey.trim(),
                remoteVoiceId = remoteVoiceId,
                text = cleanText,
                cloneCandidates = safeCandidates
            ) ?: return@withLock null

            val tmpFile = File(cacheDir, "vn_$key.wav.tmp")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(payload)
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.delete()
                    lastError = "Không lưu được cache WAV VieNeu"
                    return@withLock null
                }
                lastError = null
                if (writeCounter.incrementAndGet() % PRUNE_INTERVAL_WRITES == 0) {
                    pruneDiskCacheLocked()
                }
                outFile
            } catch (ce: CancellationException) {
                tmpFile.delete()
                throw ce
            } catch (t: Throwable) {
                tmpFile.delete()
                lastError = t.message ?: "Lỗi ghi file WAV"
                null
            }
        }
    }

    suspend fun checkHealth(serverUrl: String, apiKey: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val baseUrl = normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty()) {
            return@withContext false to "Chưa nhập địa chỉ máy chủ VPS"
        }

        val healthReq = Request.Builder()
            .url("$baseUrl/health")
            .get()
            .header("User-Agent", "AioStream/1.0")
            .build()

        val healthOutcome = executeRequestBytes(healthReq)
        if (healthOutcome !is FetchOutcome.Success) {
            val reason = when (healthOutcome) {
                is FetchOutcome.HttpError -> "HTTP ${healthOutcome.code}"
                is FetchOutcome.NetworkError -> healthOutcome.error.javaClass.simpleName
                FetchOutcome.InvalidPayload -> "Phản hồi rỗng"
                is FetchOutcome.Success -> ""
            }
            return@withContext false to "Không kết nối được /health ($reason)"
        }

        val versionLabel = runCatching {
            val json = JSONObject(String(healthOutcome.bytes, Charsets.UTF_8))
            val ver = json.optString("version", "").takeIf { it.isNotBlank() }?.let { "v$it" } ?: "OK"
            val sr = json.optInt("sample_rate", 48000)
            "$ver • ${sr / 1000}kHz"
        }.getOrDefault("OK")

        val voicesReqBuilder = Request.Builder()
            .url("$baseUrl/v1/voices")
            .get()
            .header("User-Agent", "AioStream/1.0")
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isNotEmpty()) {
            voicesReqBuilder.header("Authorization", "Bearer $trimmedKey")
        }

        return@withContext when (val voicesOutcome = executeRequestBytes(voicesReqBuilder.build())) {
            is FetchOutcome.Success -> {
                val count = runCatching {
                    val raw = String(voicesOutcome.bytes, Charsets.UTF_8).trim()
                    if (raw.startsWith("[")) {
                        JSONArray(raw).length()
                    } else {
                        val obj = JSONObject(raw)
                        obj.optJSONArray("voices")?.length() ?: obj.optJSONArray("data")?.length() ?: 0
                    }
                }.getOrDefault(0)
                val suffix = if (count > 0) " • $count giọng" else ""
                true to "Kết nối tốt ($versionLabel$suffix)"
            }
            is FetchOutcome.HttpError -> {
                if (voicesOutcome.code == 401 || voicesOutcome.code == 403) {
                    false to "Sai hoặc thiếu API Key (HTTP ${voicesOutcome.code})"
                } else {
                    false to "Lỗi /v1/voices (HTTP ${voicesOutcome.code})"
                }
            }
            is FetchOutcome.NetworkError -> false to "Lỗi mạng khi kiểm tra /v1/voices (${voicesOutcome.error.javaClass.simpleName})"
            FetchOutcome.InvalidPayload -> false to "Phản hồi /v1/voices không hợp lệ"
        }
    }

    private suspend fun requestSpeechWithRetry(
        baseUrl: String,
        apiKey: String,
        remoteVoiceId: String,
        text: String,
        cloneCandidates: Int
    ): ByteArray? {
        val bodyJson = JSONObject().apply {
            put("model", "q8")
            put("input", text)
            put("voice", remoteVoiceId)
            put("response_format", "wav")
            put("speed", 1.0)
            put("prosody", "auto")
            put("clone_candidates", cloneCandidates)
        }.toString()

        val reqBuilder = Request.Builder()
            .url("$baseUrl/v1/audio/speech")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "AioStream/1.0")
            .header("Accept", "audio/wav")
        if (apiKey.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }
        val request = reqBuilder.build()

        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            currentCoroutineContext().ensureActive()
            when (val outcome = executeRequestBytes(request)) {
                is FetchOutcome.Success -> {
                    if (isValidWavBytes(outcome.bytes)) {
                        return outcome.bytes
                    }
                    lastError = "Dữ liệu WAV từ VPS không hợp lệ"
                    return null
                }
                is FetchOutcome.HttpError -> {
                    if (outcome.code == 401 || outcome.code == 403) {
                        lastError = "Sai hoặc thiếu API Key VieNeu VPS (HTTP ${outcome.code})"
                        return null
                    }
                    if (outcome.code in 500..599 && attempt < MAX_TRANSIENT_RETRIES) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }
                    lastError = "HTTP ${outcome.code} từ VieNeu VPS"
                    return null
                }
                is FetchOutcome.NetworkError -> {
                    if (attempt < MAX_TRANSIENT_RETRIES) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }
                    lastError = "Lỗi mạng VPS (${outcome.error.javaClass.simpleName})"
                    return null
                }
                FetchOutcome.InvalidPayload -> {
                    lastError = "Phản hồi rỗng từ VieNeu VPS"
                    return null
                }
            }
        }
        return null
    }

    private suspend fun executeRequestBytes(request: Request): FetchOutcome =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(FetchOutcome.NetworkError(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resume(FetchOutcome.HttpError(resp.code))
                                return
                            }
                            val bytes = resp.body?.bytes()
                            if (bytes == null || bytes.isEmpty()) {
                                if (cont.isActive) cont.resume(FetchOutcome.InvalidPayload)
                            } else {
                                if (cont.isActive) cont.resume(FetchOutcome.Success(bytes))
                            }
                        }
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resume(FetchOutcome.NetworkError(e))
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(FetchOutcome.InvalidPayload)
                    }
                }
            })
        }

    private fun pruneDiskCacheLocked() {
        runCatching {
            val now = System.currentTimeMillis()
            val files = cacheDir.listFiles() ?: return
            val wavFiles = ArrayList<File>()
            var totalBytes = 0L
            for (file in files) {
                val name = file.name
                if (name.startsWith("vn_") && name.endsWith(".tmp")) {
                    if (now - file.lastModified() > 60_000L) {
                        file.delete()
                    }
                } else if (name.startsWith("vn_") && name.endsWith(".wav")) {
                    wavFiles.add(file)
                    totalBytes += file.length()
                }
            }
            if (wavFiles.size <= MAX_CACHED_FILES && totalBytes <= MAX_CACHE_BYTES) return

            wavFiles.sortBy { it.lastModified() }
            var remainingCount = wavFiles.size
            var remainingBytes = totalBytes
            val targetCount = (MAX_CACHED_FILES * 3) / 4
            val targetBytes = (MAX_CACHE_BYTES * 3L) / 4L
            for (file in wavFiles) {
                if (remainingCount <= targetCount && remainingBytes <= targetBytes) break
                val len = file.length()
                if (file.delete()) {
                    remainingCount--
                    remainingBytes -= len
                }
            }
        }
    }

    private fun isValidCachedWav(file: File): Boolean =
        file.exists() && file.length() > MIN_VALID_WAV_BYTES

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = CharArray(24)
        for (i in 0 until 12) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MIN_VALID_WAV_BYTES = 256L
        private const val MAX_TRANSIENT_RETRIES = 1
        private const val RETRY_DELAY_MS = 280L
        private const val PRUNE_INTERVAL_WRITES = 20
        private const val MAX_CACHED_FILES = 140
        private const val MAX_CACHE_BYTES = 48L * 1024L * 1024L
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )

        internal fun normalizeBaseUrl(raw: String): String =
            raw.trim().trimEnd('/')

        internal fun isValidWavBytes(bytes: ByteArray): Boolean =
            bytes.size > MIN_VALID_WAV_BYTES &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() &&
                bytes[11] == 'E'.code.toByte()
    }
}
