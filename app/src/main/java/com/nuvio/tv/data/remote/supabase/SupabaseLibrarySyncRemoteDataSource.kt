package com.nuvio.tv.data.remote.supabase

import com.nuvio.tv.core.account.AioAccountApiClient
import com.nuvio.tv.core.sync.SyncClientIdentity
import com.nuvio.tv.core.sync.library.LIBRARY_MUTATION_BATCH_SIZE
import com.nuvio.tv.core.sync.library.LibrarySyncRemoteDataSource
import com.nuvio.tv.core.sync.library.forEachMutationBatch
import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.encodeToJsonElement
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SupabaseLibrarySyncRemoteDataSource @Inject constructor(
    private val apiClient: AioAccountApiClient,
    private val syncClientIdentity: SyncClientIdentity
) : LibrarySyncRemoteDataSource {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun pullSnapshot(
        profileId: Int,
        pageSize: Int
    ): List<SavedLibraryItem> {
        val resp = apiClient.getLibrary(since = null, limit = pageSize)
        return resp.items.mapNotNull { entry ->
            runCatching {
                json.decodeFromJsonElement(LibraryMutationDto.serializer(), entry.payload).toSavedLibraryItem()
            }.getOrNull()
        }
    }

    override suspend fun getDeltaCursor(profileId: Int): Long {
        return apiClient.me().cursors.library
    }

    override suspend fun pullDelta(
        profileId: Int,
        sinceEventId: Long,
        limit: Int
    ): List<LibraryDeltaEvent> {
        val resp = apiClient.getLibrary(since = sinceEventId, limit = limit)
        return resp.events.mapNotNull { event ->
            val key = event.itemKey.orEmpty()
            val item = if (event.op.equals("upsert", ignoreCase = true) && event.payload != null) {
                runCatching {
                    json.decodeFromJsonElement(LibraryMutationDto.serializer(), event.payload).toSavedLibraryItem()
                }.getOrNull()
            } else {
                val contentType = key.substringBefore(':', missingDelimiterValue = "movie")
                val contentId = key.substringAfter(':', missingDelimiterValue = key)
                SavedLibraryItem(
                    id = contentId,
                    type = contentType,
                    name = "",
                    poster = null,
                    posterShape = PosterShape.POSTER,
                    background = null,
                    description = null,
                    releaseInfo = null,
                    imdbRating = null,
                    genres = emptyList(),
                    addonBaseUrl = null,
                    addedAt = 0L
                )
            } ?: return@mapNotNull null

            LibraryDeltaEvent(
                eventId = event.eventId,
                operation = event.op,
                item = item
            )
        }
    }

    override suspend fun pushItems(
        profileId: Int,
        items: Collection<SavedLibraryItem>
    ) {
        forEachMutationBatch(items, LIBRARY_MUTATION_BATCH_SIZE) { batch ->
            val upserts = batch.map { item ->
                val key = "${item.type}:${item.id}"
                val payload = json.encodeToJsonElement(LibraryMutationDto.serializer(), item.toMutationDto()).jsonObject
                key to payload
            }
            apiClient.postLibrary(
                upserts = upserts,
                deletes = emptyList(),
                originClientId = syncClientIdentity.currentClientId()
            )
        }
    }

    override suspend fun deleteItems(
        profileId: Int,
        keys: Collection<LibrarySyncKey>
    ) {
        forEachMutationBatch(keys, LIBRARY_MUTATION_BATCH_SIZE) { batch ->
            apiClient.postLibrary(
                upserts = emptyList(),
                deletes = batch.map { "${it.contentType}:${it.contentId}" },
                originClientId = syncClientIdentity.currentClientId()
            )
        }
    }
}

@Serializable
private data class LibraryMutationDto(
    @SerialName("content_id") val contentId: String,
    @SerialName("content_type") val contentType: String,
    val name: String = "",
    val poster: String? = null,
    @SerialName("poster_shape") val posterShape: String = "POSTER",
    val background: String? = null,
    val description: String? = null,
    @SerialName("release_info") val releaseInfo: String? = null,
    @SerialName("imdb_rating") val imdbRating: Float? = null,
    val genres: List<String> = emptyList(),
    @SerialName("addon_base_url") val addonBaseUrl: String? = null,
    @SerialName("added_at") val addedAt: Long = 0L
)

private fun LibraryMutationDto.toSavedLibraryItem(): SavedLibraryItem = SavedLibraryItem(
    id = contentId,
    type = contentType,
    name = name,
    poster = poster,
    posterShape = runCatching { PosterShape.valueOf(posterShape.trim().uppercase()) }.getOrDefault(PosterShape.POSTER),
    background = background,
    description = description,
    releaseInfo = releaseInfo,
    imdbRating = imdbRating,
    genres = genres,
    addonBaseUrl = addonBaseUrl,
    addedAt = addedAt
)

private fun SavedLibraryItem.toMutationDto(): LibraryMutationDto = LibraryMutationDto(
    contentId = id,
    contentType = type,
    name = name,
    poster = poster,
    posterShape = posterShape.name,
    background = background,
    description = description,
    releaseInfo = releaseInfo,
    imdbRating = imdbRating,
    genres = genres,
    addonBaseUrl = addonBaseUrl,
    addedAt = addedAt
)
