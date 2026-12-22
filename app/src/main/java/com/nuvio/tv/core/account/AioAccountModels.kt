package com.nuvio.tv.core.account

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AioAccountInfo(
    val id: String,
    val code: String,
    val label: String = "",
    val status: String = "active",
    @SerialName("expires_at") val expiresAt: Long? = null,
    @SerialName("updated_at") val updatedAt: Long = 0L
)

@Serializable
data class AioAddonItem(
    val type: String = "url",
    val url: String? = null,
    @SerialName("addon_id") val addonId: String? = null,
    @SerialName("script_url") val scriptUrl: String? = null,
    @SerialName("repo_url") val repoUrl: String? = null,
    val name: String = "",
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0
)

@Serializable
data class AioAddonsSection(
    val items: List<AioAddonItem> = emptyList(),
    val version: Int = 1,
    @SerialName("admin_override_at") val adminOverrideAt: Long = 0L
)

@Serializable
data class AioJsonSection(
    val data: JsonObject = JsonObject(emptyMap()),
    val version: Int = 1,
    @SerialName("admin_override_at") val adminOverrideAt: Long = 0L
)

@Serializable
data class AioSectionMeta(
    val version: Int = 1,
    @SerialName("admin_override_at") val adminOverrideAt: Long = 0L
)

@Serializable
data class AioCursors(
    @SerialName("watch_progress") val watchProgress: Long = 0L,
    val watched: Long = 0L,
    val library: Long = 0L
)

@Serializable
data class AioSnapshotEntry(
    @SerialName("content_key") val contentKey: String? = null,
    @SerialName("item_key") val itemKey: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    @SerialName("updated_at") val updatedAt: Long = 0L
)

@Serializable
data class AioDeltaEvent(
    @SerialName("event_id") val eventId: Long,
    @SerialName("content_key") val contentKey: String? = null,
    @SerialName("item_key") val itemKey: String? = null,
    val op: String,
    val payload: JsonObject? = null,
    @SerialName("origin_client_id") val originClientId: String? = null,
    @SerialName("created_at") val createdAt: Long = 0L
)

@Serializable
data class AioRedeemResponse(
    val token: String,
    val account: AioAccountInfo,
    val addons: AioAddonsSection = AioAddonsSection(),
    val settings: AioJsonSection = AioJsonSection(),
    @SerialName("home_catalog") val homeCatalog: AioJsonSection = AioJsonSection(),
    val cursors: AioCursors = AioCursors(),
    @SerialName("watch_progress") val watchProgress: List<AioSnapshotEntry> = emptyList(),
    @SerialName("watched_items") val watchedItems: List<AioSnapshotEntry> = emptyList(),
    @SerialName("library_items") val libraryItems: List<AioSnapshotEntry> = emptyList()
)

@Serializable
data class AioClientMeResponse(
    val account: AioAccountInfo,
    @SerialName("addons_meta") val addonsMeta: AioSectionMeta = AioSectionMeta(),
    @SerialName("settings_meta") val settingsMeta: AioSectionMeta = AioSectionMeta(),
    @SerialName("home_catalog_meta") val homeCatalogMeta: AioSectionMeta = AioSectionMeta(),
    val cursors: AioCursors = AioCursors()
)

@Serializable
data class AioAddonsEnvelope(
    val addons: AioAddonsSection = AioAddonsSection()
)

@Serializable
data class AioSettingsEnvelope(
    val settings: AioJsonSection = AioJsonSection()
)

@Serializable
data class AioHomeCatalogEnvelope(
    @SerialName("home_catalog") val homeCatalog: AioJsonSection = AioJsonSection()
)

@Serializable
data class AioDeltaResponse(
    val mode: String = "delta",
    val cursor: Long = 0L,
    val items: List<AioSnapshotEntry> = emptyList(),
    val events: List<AioDeltaEvent> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false
)

@Serializable
data class AioBatchResponse(
    val ok: Boolean = true,
    val cursor: Long = 0L
)

@Serializable
data class AioBatchUpsert(
    @SerialName("content_key") val contentKey: String? = null,
    @SerialName("item_key") val itemKey: String? = null,
    val payload: JsonObject = JsonObject(emptyMap())
)

sealed class AioPutResult<out T> {
    data class Success<T>(val section: T) : AioPutResult<T>()
    data class AdminOverride<T>(val section: T) : AioPutResult<T>()
}

class AioApiException(
    val statusCode: Int,
    val errorCode: String,
    override val message: String
) : Exception(message)

class AioSessionRevokedException(
    val errorCode: String,
    override val message: String
) : Exception(message)
