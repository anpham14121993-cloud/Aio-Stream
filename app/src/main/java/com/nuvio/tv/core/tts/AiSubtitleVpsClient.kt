package com.nuvio.tv.core.tts

import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.ui.screens.player.SubtitleSyncCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume

enum class AiSubtitleSourceLang(val code: String, val label: String) {
    AUTO("auto", "Tự động"),
    EN("en", "Tiếng Anh"),
    ZH("zh", "Tiếng Trung"),
    YUE("yue", "Quảng Đông"),
    JA("ja", "Tiếng Nhật"),
    KO("ko", "Tiếng Hàn"),
    TH("th", "Tiếng Thái"),
    FR("fr", "Tiếng Pháp"),
    DE("de", "Tiếng Đức"),
    RU("ru", "Tiếng Nga"),
    VI("vi", "Tiếng Việt");

    companion object {
        fun fromCode(code: String?): AiSubtitleSourceLang {
            val normalized = code?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.code == normalized } ?: AUTO
        }
    }
}

data class AiSubtitleJobStatus(
    val jobId: String,
    val status: String,
    val detectedLang: String,
    val revision: Int,
    val cueCount: Int,
    val readyFromSec: Double,
    val readyToSec: Double,
    val durationSec: Double,
    val completedChunks: Int,
    val totalChunks: Int,
    val cached: Boolean = false,
    val error: String? = null,
    val retryableWithTap: Boolean = false,
    val inlineSrt: String? = null,
    val cacheMiss: Boolean = false
) {
    val isTerminal: Boolean
        get() = status == "completed" || status == "failed" || status == "cancelled"
}

data class AiSubtitlePcmChunkResult(
    val detectedLang: String,
    val cues: List<SubtitleSyncCue>,
    val ms: Int
)

/**
 * HTTP client for the self-hosted `tinyasr-sub` progressive AI subtitle service.
 * Reuses the same HTTPS origin and Bearer API key configured for `VieNeu-TTS` VPS.
 */
class AiSubtitleVpsClient {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(2, 60, TimeUnit.SECONDS))
            .followRedirects(true)
            .build()
    }

    suspend fun createJob(
        serverUrl: String,
        apiKey: String,
        mediaKey: String,
        streamUrl: String,
        headers: Map<String, String>,
        sourceLang: String,
        startSec: Double,
        audioStreamIndex: Int,
        title: String,
        description: String = "",
        cacheOnly: Boolean = false,
        includeSrt: Boolean = true
    ): Result<AiSubtitleJobStatus> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa cấu hình máy chủ VPS"))
        }
        val bodyStr = buildCreateJobJson(
            mediaKey = mediaKey,
            streamUrl = streamUrl,
            headers = headers,
            sourceLang = sourceLang,
            startSec = startSec,
            audioStreamIndex = audioStreamIndex,
            title = title,
            description = description,
            cacheOnly = cacheOnly,
            includeSrt = includeSrt
        )
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/jobs")
            .post(bodyStr.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        executeText(req).mapCatching { (code, text) ->
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IOException(
                    when (code) {
                        401, 403 -> "Sai hoặc thiếu API Key VPS (HTTP $code)"
                        else -> if (detail.isNotBlank()) "HTTP $code: $detail" else "HTTP $code từ máy chủ TinyASR"
                    }
                )
            }
            parseJobStatusJson(text)
        }
    }

    suspend fun getJobStatus(
        serverUrl: String,
        apiKey: String,
        jobId: String,
        sinceRev: Int = -1,
        waitMs: Int = 0,
        includeSrt: Boolean = false
    ): Result<AiSubtitleJobStatus> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        val queryParts = ArrayList<String>(3)
        if (sinceRev >= 0) queryParts.add("since_rev=$sinceRev")
        if (waitMs > 0) queryParts.add("wait_ms=${waitMs.coerceIn(0, 5000)}")
        if (includeSrt) queryParts.add("include_srt=1")
        val qs = if (queryParts.isNotEmpty()) "?${queryParts.joinToString("&")}" else ""
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/jobs/$jobId$qs")
            .get()
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        executeText(req).mapCatching { (code, text) ->
            if (code !in 200..299) {
                throw IOException("HTTP $code khi kiểm tra tiến độ TinyASR")
            }
            parseJobStatusJson(text)
        }
    }

    suspend fun saveSharedCache(
        serverUrl: String,
        apiKey: String,
        mediaKey: String,
        title: String,
        sourceLang: String,
        audioStreamIndex: Int,
        cues: List<SubtitleSyncCue>,
        complete: Boolean = true
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty() || !complete || cues.size < 20) {
            return@withContext Result.success(false)
        }
        val cuesArr = org.json.JSONArray()
        for (cue in cues) {
            val txt = cue.text.trim()
            if (txt.isEmpty()) continue
            cuesArr.put(
                JSONObject()
                    .put("start", cue.startTimeMs / 1000.0)
                    .put("end", cue.endTimeMs / 1000.0)
                    .put("text", txt)
            )
        }
        val body = JSONObject().apply {
            put("media_key", mediaKey)
            put("title", title.take(180))
            put("source_lang", sourceLang.ifBlank { "auto" })
            put("target_lang", "vi")
            put("audio_stream_index", audioStreamIndex.coerceAtLeast(0))
            put("complete", true)
            put("cues", cuesArr)
        }.toString()
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/cache-save")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        executeText(req).mapCatching { (code, text) ->
            if (code !in 200..299) {
                throw IOException("HTTP $code khi lưu cache TinyASR")
            }
            runCatching { JSONObject(text).optBoolean("saved", false) }.getOrDefault(false)
        }
    }

    suspend fun fetchSrt(
        serverUrl: String,
        apiKey: String,
        jobId: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/jobs/$jobId.srt")
            .get()
            .header("User-Agent", "AioStream/1.0")
            .header("Cache-Control", "no-store")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        executeText(req).mapCatching { (code, text) ->
            if (code !in 200..299) {
                throw IOException("HTTP $code khi tải phụ đề SRT AI")
            }
            text
        }
    }

    suspend fun prioritize(
        serverUrl: String,
        apiKey: String,
        jobId: String,
        atSec: Double
    ) = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty() || jobId.isBlank()) return@withContext
        val body = JSONObject().put("at_sec", atSec.coerceAtLeast(0.0)).toString()
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/jobs/$jobId/prioritize")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        runCatching { executeText(req) }
    }

    suspend fun cancelJob(
        serverUrl: String,
        apiKey: String,
        jobId: String
    ) = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty() || jobId.isBlank()) return@withContext
        val req = Request.Builder()
            .url("$baseUrl/v1/subtitles/jobs/$jobId")
            .delete()
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        runCatching { executeText(req) }
    }

    suspend fun transcribePcmChunk(
        serverUrl: String,
        apiKey: String,
        pcm16kMonoBytes: ByteArray,
        sourceLang: String,
        startSec: Double,
        title: String
    ): Result<AiSubtitlePcmChunkResult> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa cấu hình máy chủ VPS"))
        }
        val encLang = URLEncoder.encode(sourceLang.ifBlank { "auto" }, "UTF-8")
        val encTitle = URLEncoder.encode(title.take(120), "UTF-8")
        val startFormatted = String.format(java.util.Locale.US, "%.2f", startSec.coerceAtLeast(0.0))
        val url = "$baseUrl/v1/subtitles/pcm-chunk?lang=$encLang&target=vi&start_sec=$startFormatted&title=$encTitle"
        val gzBytes = ByteArrayOutputStream(pcm16kMonoBytes.size / 2).use { bos ->
            GZIPOutputStream(bos).use { gz -> gz.write(pcm16kMonoBytes) }
            bos.toByteArray()
        }
        val req = Request.Builder()
            .url(url)
            .post(gzBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
            .header("User-Agent", "AioStream/1.0")
            .header("Content-Encoding", "gzip")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        executeText(req).mapCatching { (code, text) ->
            if (code !in 200..299) {
                throw IOException("HTTP $code từ TinyASR pcm-chunk")
            }
            parsePcmChunkResponseJson(text)
        }
    }

    suspend fun transcribeMediaChunk(
        serverUrl: String,
        apiKey: String,
        mediaBytes: ByteArray,
        ext: String,
        sourceLang: String,
        startSec: Double,
        title: String,
        mediaKey: String,
        isOpening: Boolean,
        storyboardJpeg: ByteArray? = null
    ): Result<AiSubtitlePcmChunkResult> = withContext(Dispatchers.IO) {
        val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa cấu hình máy chủ VPS"))
        }
        val encLang = URLEncoder.encode(sourceLang.ifBlank { "auto" }, "UTF-8")
        val encTitle = URLEncoder.encode(title.take(120), "UTF-8")
        val encKey = URLEncoder.encode(mediaKey.take(180), "UTF-8")
        val encExt = URLEncoder.encode(ext.ifBlank { "ts" }.trim().lowercase(), "UTF-8")
        val startFormatted = String.format(java.util.Locale.US, "%.3f", startSec.coerceAtLeast(0.0))
        val openingFlag = if (isOpening) "1" else "0"
        val url = "$baseUrl/v1/subtitles/media-chunk?lang=$encLang&target=vi&start_sec=$startFormatted&ext=$encExt&opening=$openingFlag&title=$encTitle&media_key=$encKey"
        val reqBody = buildMediaChunkRequestBody(mediaBytes, ext, storyboardJpeg)
        val req = Request.Builder()
            .url(url)
            .post(reqBody)
            .header("User-Agent", "AioStream/1.0")
            .apply {
                val key = apiKey.trim()
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()
        val chunkClient = httpClient.newBuilder()
            .writeTimeout(25, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .build()
        executeText(req, chunkClient).mapCatching { (code, text) ->
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IOException(
                    if (detail.isNotBlank()) "HTTP $code: $detail" else "HTTP $code từ TinyASR media-chunk"
                )
            }
            parsePcmChunkResponseJson(text)
        }
    }

    private suspend fun executeText(request: Request, client: OkHttpClient = httpClient): Result<Pair<Int, String>> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            val text = resp.body?.string().orEmpty()
                            if (cont.isActive) cont.resume(Result.success(resp.code to text))
                        }
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resume(Result.failure(e))
                    }
                }
            })
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val JPEG_MEDIA_TYPE = "image/jpeg".toMediaType()

        internal fun buildMediaChunkRequestBody(
            mediaBytes: ByteArray,
            ext: String,
            storyboardJpeg: ByteArray?
        ): RequestBody {
            val safeExt = ext.ifBlank { "ts" }.trim().lowercase().removePrefix(".")
            if (storyboardJpeg != null && storyboardJpeg.size >= 1024) {
                return MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "audio",
                        "chunk.$safeExt",
                        mediaBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE)
                    )
                    .addFormDataPart(
                        "storyboard",
                        "storyboard.jpg",
                        storyboardJpeg.toRequestBody(JPEG_MEDIA_TYPE)
                    )
                    .build()
            }
            return mediaBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE)
        }
        private val HOP_BY_HOP_HEADERS = setOf(
            "host", "content-length", "connection", "transfer-encoding",
            "upgrade", "keep-alive", "te", "trailer"
        )

        internal fun buildCreateJobJson(
            mediaKey: String,
            streamUrl: String,
            headers: Map<String, String>,
            sourceLang: String,
            startSec: Double,
            audioStreamIndex: Int,
            title: String,
            description: String = "",
            cacheOnly: Boolean = false,
            includeSrt: Boolean = true
        ): String {
            val safeHeaders = JSONObject()
            for ((k, v) in headers) {
                val kl = k.trim().lowercase()
                if (kl.isNotEmpty() && kl !in HOP_BY_HOP_HEADERS && !kl.startsWith("proxy-") && v.isNotBlank()) {
                    safeHeaders.put(k.trim(), v.trim())
                }
            }
            return JSONObject().apply {
                put("media_key", mediaKey)
                put("stream_url", streamUrl)
                put("headers", safeHeaders)
                put("source_lang", sourceLang.ifBlank { "auto" })
                put("target_lang", "vi")
                put("start_sec", startSec.coerceAtLeast(0.0))
                put("audio_stream_index", audioStreamIndex.coerceAtLeast(0))
                put("title", title.take(180))
                put("description", description.take(400))
                if (cacheOnly) put("cache_only", true)
                if (includeSrt) put("include_srt", true)
            }.toString()
        }

        internal fun parseJobStatusJson(rawJson: String): AiSubtitleJobStatus {
            val obj = JSONObject(rawJson)
            val errStr = if (obj.isNull("error")) null else obj.optString("error").takeIf { it.isNotBlank() }
            val inlineSrt = if (obj.isNull("srt")) null else obj.optString("srt").takeIf { it.isNotBlank() }
            return AiSubtitleJobStatus(
                jobId = obj.optString("job_id", ""),
                status = obj.optString("status", "queued"),
                detectedLang = obj.optString("detected_lang", "auto"),
                revision = obj.optInt("revision", 0),
                cueCount = obj.optInt("cue_count", 0),
                readyFromSec = obj.optDouble("ready_from_sec", 0.0),
                readyToSec = obj.optDouble("ready_to_sec", 0.0),
                durationSec = obj.optDouble("duration_sec", 0.0),
                completedChunks = obj.optInt("completed_chunks", 0),
                totalChunks = obj.optInt("total_chunks", 0),
                cached = obj.optBoolean("cached", false),
                error = errStr,
                retryableWithTap = obj.optBoolean("retryable_with_tap", false),
                inlineSrt = inlineSrt,
                cacheMiss = obj.optBoolean("cache_miss", false)
            )
        }

        internal fun parsePcmChunkResponseJson(rawJson: String): AiSubtitlePcmChunkResult {
            val obj = JSONObject(rawJson)
            val detected = obj.optString("detected_lang", "auto")
            val ms = obj.optInt("ms", 0)
            val arr = obj.optJSONArray("cues")
            val cues = ArrayList<SubtitleSyncCue>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val text = item.optString("text", "").trim()
                    if (text.isEmpty()) continue
                    val startMs = (item.optDouble("start", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                    val endMs = (item.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(startMs + 400L)
                    cues.add(SubtitleSyncCue(startTimeMs = startMs, endTimeMs = endMs, text = text))
                }
            }
            return AiSubtitlePcmChunkResult(detectedLang = detected, cues = cues, ms = ms)
        }
    }
}
