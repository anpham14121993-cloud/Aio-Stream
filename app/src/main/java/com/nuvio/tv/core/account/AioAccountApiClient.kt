package com.nuvio.tv.core.account

import android.content.Context
import android.os.Build
import com.nuvio.tv.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private val REVOCATION_ERROR_CODES = setOf(
    "UNAUTHORIZED",
    "SESSION_REVOKED",
    "ACCOUNT_NOT_FOUND",
    "ACCOUNT_DISABLED",
    "ACCOUNT_EXPIRED"
)

@Singleton
class AioAccountApiClient @Inject constructor(
    private val httpClient: OkHttpClient,
    private val sessionStore: AioAccountSessionStore,
    @param:ApplicationContext private val context: Context
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    val baseUrl: String
        get() = BuildConfig.AIO_ADMIN_BASE_URL.trimEnd('/')

    @Volatile
    var onSessionRevoked: ((errorCode: String, message: String) -> Unit)? = null

    private fun deviceName(): String {
        val m = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return if (model.startsWith(m, ignoreCase = true)) model else "$m $model".trim()
    }

    private fun buildRequest(
        path: String,
        method: String = "GET",
        jsonBody: String? = null,
        requiresAuth: Boolean = true
    ): Request {
        val builder = Request.Builder()
            .url("$baseUrl$path")
            .header("Accept", "application/json")
            .header("X-Device-Name", deviceName())
            .header("X-App-Version", BuildConfig.VERSION_NAME.ifBlank { "dev" })

        if (requiresAuth) {
            val token = sessionStore.token
                ?: throw AioSessionRevokedException("UNAUTHORIZED", "Chưa đăng nhập mã tài khoản")
            builder.header("Authorization", "Bearer $token")
        }

        val body = when {
            jsonBody != null -> jsonBody.toRequestBody(JSON_MEDIA_TYPE)
            method in setOf("POST", "PUT", "PATCH") -> "{}".toRequestBody(JSON_MEDIA_TYPE)
            else -> null
        }
        builder.method(method, body)
        return builder.build()
    }

    private fun parseError(rawBody: String, statusCode: Int): Pair<String, String> {
        val obj = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
        val code = obj?.get("error")?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "HTTP_$statusCode" }
        val message = obj?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank {
            when (statusCode) {
                401 -> "Phiên đăng nhập không hợp lệ hoặc đã bị thu hồi"
                403 -> "Mã tài khoản đã bị khóa hoặc hết hạn"
                404 -> "Mã tài khoản không tồn tại"
                else -> "Lỗi kết nối máy chủ ($statusCode)"
            }
        }
        return code to message
    }

    private suspend fun executeRaw(
        path: String,
        method: String = "GET",
        jsonBody: String? = null,
        requiresAuth: Boolean = true,
        allowConflictOverride: Boolean = false
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val request = buildRequest(path, method, jsonBody, requiresAuth)
        httpClient.newCall(request).execute().use { response ->
            val status = response.code
            val raw = response.body?.string().orEmpty()
            if (status in 200..299) return@withContext status to raw
            if (allowConflictOverride && status == 409) return@withContext status to raw
            val (code, msg) = parseError(raw, status)
            if (requiresAuth && (status == 401 || (status == 403 && code in REVOCATION_ERROR_CODES))) {
                onSessionRevoked?.invoke(code, msg)
                throw AioSessionRevokedException(code, msg)
            }
            throw AioApiException(status, code, msg)
        }
    }

    suspend fun redeem(code: String): AioRedeemResponse {
        val payload = buildJsonObject {
            put("code", code.trim().uppercase())
            put("device_id", sessionStore.deviceId)
            put("device_name", deviceName())
            put("platform", "android")
            put("app_version", BuildConfig.VERSION_NAME.ifBlank { "dev" })
        }
        val (_, raw) = executeRaw(
            path = "/api/client/redeem",
            method = "POST",
            jsonBody = payload.toString(),
            requiresAuth = false
        )
        return json.decodeFromString<AioRedeemResponse>(raw)
    }

    suspend fun me(): AioClientMeResponse {
        val (_, raw) = executeRaw("/api/client/me")
        return json.decodeFromString<AioClientMeResponse>(raw)
    }

    suspend fun bootstrap(): AioRedeemResponse {
        val (_, raw) = executeRaw("/api/client/bootstrap")
        return json.decodeFromString<AioRedeemResponse>(raw)
    }

    suspend fun getAddons(): AioAddonsSection {
        val (_, raw) = executeRaw("/api/client/addons")
        return json.decodeFromString<AioAddonsEnvelope>(raw).addons
    }

    suspend fun putAddons(
        items: List<AioAddonItem>,
        clientOverrideAt: Long
    ): AioPutResult<AioAddonsSection> {
        val payload = buildJsonObject {
            put("client_override_at", clientOverrideAt)
            put("items", json.encodeToJsonElement(items))
        }
        val (status, raw) = executeRaw(
            path = "/api/client/addons",
            method = "PUT",
            jsonBody = payload.toString(),
            allowConflictOverride = true
        )
        val env = json.decodeFromString<AioAddonsEnvelope>(raw)
        return if (status == 409) {
            AioPutResult.AdminOverride(env.addons)
        } else {
            AioPutResult.Success(env.addons)
        }
    }

    suspend fun getSettings(): AioJsonSection {
        val (_, raw) = executeRaw("/api/client/settings")
        return json.decodeFromString<AioSettingsEnvelope>(raw).settings
    }

    suspend fun putSettings(
        data: JsonObject,
        clientOverrideAt: Long
    ): AioPutResult<AioJsonSection> {
        val payload = buildJsonObject {
            put("client_override_at", clientOverrideAt)
            put("data", data)
        }
        val (status, raw) = executeRaw(
            path = "/api/client/settings",
            method = "PUT",
            jsonBody = payload.toString(),
            allowConflictOverride = true
        )
        val env = json.decodeFromString<AioSettingsEnvelope>(raw)
        return if (status == 409) {
            AioPutResult.AdminOverride(env.settings)
        } else {
            AioPutResult.Success(env.settings)
        }
    }

    suspend fun getHomeCatalog(): AioJsonSection {
        val (_, raw) = executeRaw("/api/client/home-catalog")
        return json.decodeFromString<AioHomeCatalogEnvelope>(raw).homeCatalog
    }

    suspend fun putHomeCatalog(
        data: JsonObject,
        clientOverrideAt: Long
    ): AioPutResult<AioJsonSection> {
        val payload = buildJsonObject {
            put("client_override_at", clientOverrideAt)
            put("data", data)
        }
        val (status, raw) = executeRaw(
            path = "/api/client/home-catalog",
            method = "PUT",
            jsonBody = payload.toString(),
            allowConflictOverride = true
        )
        val env = json.decodeFromString<AioHomeCatalogEnvelope>(raw)
        return if (status == 409) {
            AioPutResult.AdminOverride(env.homeCatalog)
        } else {
            AioPutResult.Success(env.homeCatalog)
        }
    }

    suspend fun getWatchProgress(since: Long? = null, limit: Int = 500): AioDeltaResponse {
        val query = if (since == null) "" else "?since=$since&limit=$limit"
        val (_, raw) = executeRaw("/api/client/watch-progress$query")
        return json.decodeFromString<AioDeltaResponse>(raw)
    }

    suspend fun postWatchProgress(
        upserts: List<Pair<String, JsonObject>>,
        deletes: List<String>,
        originClientId: String?
    ): AioBatchResponse {
        val payload = buildJsonObject {
            if (!originClientId.isNullOrBlank()) put("origin_client_id", originClientId)
            put("upserts", buildJsonArray {
                upserts.forEach { (key, data) ->
                    add(buildJsonObject {
                        put("content_key", key)
                        put("payload", data)
                    })
                }
            })
            put("deletes", json.encodeToJsonElement(deletes))
        }
        val (_, raw) = executeRaw("/api/client/watch-progress", method = "POST", jsonBody = payload.toString())
        return json.decodeFromString<AioBatchResponse>(raw)
    }

    suspend fun getWatched(since: Long? = null, limit: Int = 500): AioDeltaResponse {
        val query = if (since == null) "" else "?since=$since&limit=$limit"
        val (_, raw) = executeRaw("/api/client/watched$query")
        return json.decodeFromString<AioDeltaResponse>(raw)
    }

    suspend fun postWatched(
        upserts: List<Pair<String, JsonObject>>,
        deletes: List<String>,
        originClientId: String?
    ): AioBatchResponse {
        val payload = buildJsonObject {
            if (!originClientId.isNullOrBlank()) put("origin_client_id", originClientId)
            put("upserts", buildJsonArray {
                upserts.forEach { (key, data) ->
                    add(buildJsonObject {
                        put("item_key", key)
                        put("payload", data)
                    })
                }
            })
            put("deletes", json.encodeToJsonElement(deletes))
        }
        val (_, raw) = executeRaw("/api/client/watched", method = "POST", jsonBody = payload.toString())
        return json.decodeFromString<AioBatchResponse>(raw)
    }

    suspend fun getLibrary(since: Long? = null, limit: Int = 500): AioDeltaResponse {
        val query = if (since == null) "" else "?since=$since&limit=$limit"
        val (_, raw) = executeRaw("/api/client/library$query")
        return json.decodeFromString<AioDeltaResponse>(raw)
    }

    suspend fun postLibrary(
        upserts: List<Pair<String, JsonObject>>,
        deletes: List<String>,
        originClientId: String?
    ): AioBatchResponse {
        val payload = buildJsonObject {
            if (!originClientId.isNullOrBlank()) put("origin_client_id", originClientId)
            put("upserts", buildJsonArray {
                upserts.forEach { (key, data) ->
                    add(buildJsonObject {
                        put("item_key", key)
                        put("payload", data)
                    })
                }
            })
            put("deletes", json.encodeToJsonElement(deletes))
        }
        val (_, raw) = executeRaw("/api/client/library", method = "POST", jsonBody = payload.toString())
        return json.decodeFromString<AioBatchResponse>(raw)
    }

    suspend fun logout() {
        runCatching {
            executeRaw("/api/client/logout", method = "POST", jsonBody = "{}")
        }
    }
}
