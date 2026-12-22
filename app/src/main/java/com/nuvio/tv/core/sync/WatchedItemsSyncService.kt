package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.core.account.AioAccountApiClient
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.WatchedItemsGeneration
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.remote.supabase.SupabaseWatchedItemEvent
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.model.WatchedMutationKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WatchedItemsSyncService"
private const val WATCHED_ITEMS_PAGE_SIZE = 900
private const val WATCHED_ITEMS_DELTA_PAGE_SIZE = 900
private const val WATCHED_ITEM_EVENT_UPSERT = "upsert"
private const val WATCHED_ITEM_EVENT_DELETE = "delete"

data class WatchedItemsRemoteSyncResult(
    val upsertedItems: Int,
    val deletedItems: Int,
    val usedSnapshot: Boolean,
    val preservedLocalItems: Boolean
)

@Singleton
class WatchedItemsSyncService @Inject constructor(
    private val authManager: AuthManager,
    private val apiClient: AioAccountApiClient,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val profileManager: ProfileManager,
    private val syncClientIdentity: SyncClientIdentity,
    private val mutationStore: WatchStateMutationStore
) {
    private val deltaSyncMutex = Mutex()
    private val outboundSyncMutexes = ConcurrentHashMap<Int, Mutex>()

    private fun outboundSyncMutex(profileId: Int): Mutex =
        outboundSyncMutexes.computeIfAbsent(profileId) { Mutex() }

    private suspend fun markPushSucceeded(profileId: Int, generation: WatchedItemsGeneration) {
        val now = System.currentTimeMillis()
        watchedItemsPreferences.advanceLastSuccessfulPushMs(now, profileId, generation)
    }

    private suspend fun <T> withJwtRefreshRetry(block: suspend () -> T): T {
        // Without a session the request would go out as an anonymous caller.
        if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
        return try {
            block()
        } catch (e: Exception) {
            if (!authManager.refreshSessionIfJwtExpired(e)) throw e
            block()
        }
    }

    private fun shouldUseSupabaseWatchProgressSync(profileId: Int): Boolean = true

    private fun watchedItemKey(contentId: String, season: Int?, episode: Int?): String =
        "$contentId|${season ?: ""}|${episode ?: ""}"

    private suspend fun fetchDeltaCursor(profileId: Int): Long {
        if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
        return apiClient.me().cursors.watched.also { cursor ->
            Log.d(TAG, "fetchDeltaCursor: cursor=$cursor for profile $profileId")
        }
    }

    private suspend fun pullDeltaPage(profileId: Int, cursor: Long): List<SupabaseWatchedItemEvent> {
        if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
        val resp = apiClient.getWatched(since = cursor, limit = WATCHED_ITEMS_DELTA_PAGE_SIZE)
        return resp.events.mapNotNull { event ->
            val keyParts = event.itemKey.orEmpty().split("|")
            val p = event.payload
            val contentId = p?.get("content_id")?.jsonPrimitive?.contentOrNull ?: keyParts.getOrNull(0).orEmpty()
            if (contentId.isBlank()) return@mapNotNull null
            SupabaseWatchedItemEvent(
                eventId = event.eventId,
                operation = event.op,
                contentId = contentId,
                contentType = p?.get("content_type")?.jsonPrimitive?.contentOrNull ?: "movie",
                title = p?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty(),
                season = p?.get("season")?.jsonPrimitive?.intOrNull ?: keyParts.getOrNull(1)?.toIntOrNull(),
                episode = p?.get("episode")?.jsonPrimitive?.intOrNull ?: keyParts.getOrNull(2)?.toIntOrNull(),
                watchedAt = p?.get("watched_at")?.jsonPrimitive?.longOrNull ?: event.createdAt
            )
        }
    }

    suspend fun pushToRemote(profileId: Int = profileManager.activeProfileId.value): Result<Unit> = withContext(Dispatchers.IO) {
        outboundSyncMutex(profileId).withLock {
            pushToRemoteLocked(profileId)
        }
    }

    private suspend fun pushToRemoteLocked(profileId: Int): Result<Unit> {
        return try {
            val pendingDeletes = mutationStore.pendingWatchedDeletes(profileId)
            if (pendingDeletes.isNotEmpty()) {
                deleteKeysFromRemoteLocked(pendingDeletes, profileId).getOrElse { throw it }
            }
            val items = mutationStore.pendingWatchedUpserts(profileId).values
            Log.d(TAG, "pushToRemote: ${items.size} pending watched items to push for profile $profileId")
            pushItemsToRemoteLocked(items, updateLastSuccessfulPush = true, profileId = profileId).getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to push watched items to remote", e.forLog())
            Result.failure(e)
        }
    }

    suspend fun pushItemsToRemote(
        items: Collection<WatchedItem>,
        updateLastSuccessfulPush: Boolean = false,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        outboundSyncMutex(profileId).withLock {
            pushItemsToRemoteLocked(items, updateLastSuccessfulPush, profileId)
        }
    }

    private suspend fun pushItemsToRemoteLocked(
        items: Collection<WatchedItem>,
        updateLastSuccessfulPush: Boolean,
        profileId: Int
    ): Result<Unit> {
        return try {
            val items = items.filterNot { ServerItemRef.isServerId(it.contentId) }
            if (items.isEmpty()) return Result.success(Unit)
            val generation = watchedItemsPreferences.captureGeneration(profileId)
            Log.d(TAG, "pushItemsToRemote: ${items.size} watched items to push")
            if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
            apiClient.postWatched(
                upserts = items.map { item ->
                    val key = watchedItemKey(item.contentId, item.season, item.episode)
                    val payload = buildJsonObject {
                        put("content_id", item.contentId)
                        put("content_type", item.contentType)
                        put("title", item.title)
                        if (item.season != null) put("season", item.season)
                        else put("season", JsonPrimitive(null as Int?))
                        if (item.episode != null) put("episode", item.episode)
                        else put("episode", JsonPrimitive(null as Int?))
                        put("watched_at", item.watchedAt)
                    }
                    key to payload
                },
                deletes = emptyList(),
                originClientId = syncClientIdentity.currentClientId()
            )

            mutationStore.acknowledgeWatchedUpserts(items, profileId)
            Log.d(TAG, "Pushed ${items.size} watched items to remote for profile $profileId")
            if (updateLastSuccessfulPush) {
                markPushSucceeded(profileId, generation)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to push watched item batch to remote", e.forLog())
            Result.failure(e)
        }
    }

    suspend fun pullFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<List<WatchedItem>> = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "pullFromRemote: starting full watched items snapshot for profile $profileId")
            if (!shouldUseSupabaseWatchProgressSync(profileId)) {
                Log.d(TAG, "Using tracking provider watch progress, skipping watched items pull")
                return@withContext Result.success(emptyList())
            }
            if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
            val response = apiClient.getWatched(since = null)
            val allItems = response.items.mapNotNull { entry ->
                val p = entry.payload
                val keyParts = entry.itemKey.orEmpty().split("|")
                val contentId = p["content_id"]?.jsonPrimitive?.contentOrNull ?: keyParts.getOrNull(0).orEmpty()
                if (contentId.isBlank()) return@mapNotNull null
                WatchedItem(
                    contentId = contentId,
                    contentType = p["content_type"]?.jsonPrimitive?.contentOrNull ?: "movie",
                    title = p["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    season = p["season"]?.jsonPrimitive?.intOrNull ?: keyParts.getOrNull(1)?.toIntOrNull(),
                    episode = p["episode"]?.jsonPrimitive?.intOrNull ?: keyParts.getOrNull(2)?.toIntOrNull(),
                    watchedAt = p["watched_at"]?.jsonPrimitive?.longOrNull ?: entry.updatedAt
                )
            }

            Log.d(TAG, "pullFromRemote: fetched ${allItems.size} total watched items from Supabase for profile $profileId")
            Result.success(allItems)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items from remote", e.forLog())
            Result.failure(e)
        }
    }

    suspend fun syncDeltaFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchedItemsRemoteSyncResult> = withContext(Dispatchers.IO) {
        val generation = watchedItemsPreferences.captureGeneration(profileId)
        deltaSyncMutex.withLock {
            syncDeltaFromRemoteLocked(profileId, generation)
        }
    }

    suspend fun syncSnapshotFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchedItemsRemoteSyncResult> = withContext(Dispatchers.IO) {
        val generation = watchedItemsPreferences.captureGeneration(profileId)
        deltaSyncMutex.withLock {
            syncSnapshotFromRemoteLocked(profileId, generation)
        }
    }

    private suspend fun syncSnapshotFromRemoteLocked(
        profileId: Int,
        generation: WatchedItemsGeneration
    ): Result<WatchedItemsRemoteSyncResult> {
        return try {
            if (!shouldUseSupabaseWatchProgressSync(profileId)) {
                Log.d(TAG, "Using tracking provider watch progress, skipping watched items snapshot pull")
                return Result.success(WatchedItemsRemoteSyncResult(0, 0, usedSnapshot = false, preservedLocalItems = false))
            }
            val cursorBeforeSnapshot = try {
                fetchDeltaCursor(profileId)
            } catch (e: Exception) {
                Log.w(TAG, "syncSnapshotFromRemote: delta cursor unavailable, applying snapshot without initialized cursor for profile $profileId", e.forLog())
                null
            }
            val result = pullSnapshotFromRemote(profileId, resetDeltaState = cursorBeforeSnapshot == null, generation = generation)
            if (cursorBeforeSnapshot != null) {
                watchedItemsPreferences.setDeltaState(cursorBeforeSnapshot, initialized = true, profileId = profileId, generation = generation)
            }
            Result.success(result)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items snapshot from remote", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun syncDeltaFromRemoteLocked(
        profileId: Int,
        generation: WatchedItemsGeneration
    ): Result<WatchedItemsRemoteSyncResult> {
        return try {
            val deltaInitialized = watchedItemsPreferences.isDeltaInitialized(profileId, generation)
            val deltaCursor = watchedItemsPreferences.getDeltaCursor(profileId, generation)
            val localCount = watchedItemsPreferences.getAllItems(profileId, generation).size
            Log.d(
                TAG,
                "syncDeltaFromRemote: start profile=$profileId localCount=$localCount deltaInitialized=$deltaInitialized cursor=$deltaCursor"
            )
            if (!shouldUseSupabaseWatchProgressSync(profileId)) {
                Log.d(TAG, "Using tracking provider watch progress, skipping watched items delta pull")
                return Result.success(WatchedItemsRemoteSyncResult(0, 0, usedSnapshot = false, preservedLocalItems = false))
            }

            if (!deltaInitialized) {
                Log.d(TAG, "syncDeltaFromRemote: delta not initialized, taking one full snapshot for profile $profileId")
                val cursorBeforeSnapshot = try {
                    fetchDeltaCursor(profileId)
                } catch (e: Exception) {
                    Log.w(TAG, "syncDeltaFromRemote: delta cursor unavailable, falling back to snapshot for profile $profileId", e.forLog())
                    val fallbackResult = pullSnapshotFromRemote(profileId, resetDeltaState = true, generation = generation)
                    return Result.success(fallbackResult)
                }
                val snapshotResult = pullSnapshotFromRemote(profileId, resetDeltaState = false, generation = generation)
                watchedItemsPreferences.setDeltaState(cursorBeforeSnapshot, initialized = true, profileId = profileId, generation = generation)
                Log.d(TAG, "syncDeltaFromRemote: initialized cursor $cursorBeforeSnapshot after watched items snapshot for profile $profileId")
                return Result.success(snapshotResult)
            }

            var cursor = watchedItemsPreferences.getDeltaCursor(profileId, generation)
            var totalUpserts = 0
            var totalDeletes = 0
            var page = 1

            while (true) {
                Log.d(TAG, "syncDeltaFromRemote: pulling delta page $page from cursor $cursor for profile $profileId")
                val events = try {
                    pullDeltaPage(profileId, cursor)
                } catch (e: Exception) {
                    Log.w(TAG, "syncDeltaFromRemote: watched items delta pull unavailable, falling back to snapshot for profile $profileId", e.forLog())
                    val fallbackResult = pullSnapshotFromRemote(profileId, resetDeltaState = true, generation = generation)
                    return Result.success(fallbackResult)
                }
                if (events.isEmpty()) {
                    Log.d(TAG, "syncDeltaFromRemote: no watched item delta events for profile $profileId at cursor $cursor")
                    break
                }

                val upserts = events
                    .filter { it.operation.equals(WATCHED_ITEM_EVENT_UPSERT, ignoreCase = true) }
                    .map { event ->
                        WatchedItem(
                            contentId = event.contentId,
                            contentType = event.contentType,
                            title = event.title,
                            season = event.season,
                            episode = event.episode,
                            watchedAt = event.watchedAt
                        )
                    }
                val deletes = events
                    .filter { it.operation.equals(WATCHED_ITEM_EVENT_DELETE, ignoreCase = true) }
                    .map { event ->
                        Triple(event.contentId, event.season, event.episode)
                    }

                val pendingUpsertKeys = mutationStore.pendingWatchedUpserts(profileId).keys
                val pendingDeleteKeys = mutationStore.pendingWatchedDeletes(profileId)
                watchedItemsPreferences.applyRemoteChanges(
                    upserts = upserts,
                    deletes = deletes,
                    pendingUpsertKeys = pendingUpsertKeys,
                    pendingDeleteKeys = pendingDeleteKeys,
                    profileId = profileId,
                    generation = generation
                )
                cursor = maxOf(cursor, events.maxOf { it.eventId })
                watchedItemsPreferences.setDeltaState(cursor, initialized = true, profileId = profileId, generation = generation)
                totalUpserts += upserts.size
                totalDeletes += deletes.size
                Log.d(TAG, "syncDeltaFromRemote: applied page $page for profile $profileId newCursor=$cursor pageUpserts=${upserts.size} pageDeletes=${deletes.size}")

                if (events.size < WATCHED_ITEMS_DELTA_PAGE_SIZE) break
                page++
            }

            val finalLocalCount = watchedItemsPreferences.getAllItems(profileId, generation).size
            Log.d(TAG, "syncDeltaFromRemote: finished profile=$profileId appliedUpserts=$totalUpserts appliedDeletes=$totalDeletes cursor=$cursor finalLocalCount=$finalLocalCount")
            Result.success(
                WatchedItemsRemoteSyncResult(
                    upsertedItems = totalUpserts,
                    deletedItems = totalDeletes,
                    usedSnapshot = false,
                    preservedLocalItems = mutationStore.hasPendingWatchedMutations(profileId)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items delta from remote", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun pullSnapshotFromRemote(
        profileId: Int,
        resetDeltaState: Boolean,
        generation: WatchedItemsGeneration
    ): WatchedItemsRemoteSyncResult {
        val remoteWatchedItems = pullFromRemote(profileId).getOrElse { throw it }
        Log.d(TAG, "pullSnapshotFromRemote: snapshot returned ${remoteWatchedItems.size} watched items for profile $profileId")
        val pendingUpsertKeys = mutationStore.pendingWatchedUpserts(profileId).keys
        val pendingDeleteKeys = mutationStore.pendingWatchedDeletes(profileId)
        val hadUnsyncedItems = watchedItemsPreferences.replaceWithRemoteItems(
            remoteWatchedItems,
            pendingUpsertKeys = pendingUpsertKeys,
            pendingDeleteKeys = pendingDeleteKeys,
            profileId = profileId,
            generation = generation
        )
        if (resetDeltaState) {
            watchedItemsPreferences.setDeltaState(0L, initialized = false, profileId = profileId, generation = generation)
        }
        val finalLocalCount = watchedItemsPreferences.getAllItems(profileId, generation).size
        Log.d(TAG, "pullSnapshotFromRemote: applied ${remoteWatchedItems.size} snapshot items for profile $profileId finalLocalCount=$finalLocalCount preservedLocal=$hadUnsyncedItems resetDeltaState=$resetDeltaState")
        return WatchedItemsRemoteSyncResult(
            upsertedItems = remoteWatchedItems.size,
            deletedItems = 0,
            usedSnapshot = true,
            preservedLocalItems = hadUnsyncedItems || mutationStore.hasPendingWatchedMutations(profileId)
        )
    }

    suspend fun deleteFromRemote(
        contentId: String,
        season: Int?,
        episode: Int?,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        outboundSyncMutex(profileId).withLock {
            deleteKeysFromRemoteLocked(
                keys = listOf(WatchedMutationKey(contentId, season, episode)),
                profileId = profileId
            )
        }
    }

    suspend fun deleteFromRemoteBatch(
        contentId: String,
        episodes: List<Pair<Int, Int>>,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        outboundSyncMutex(profileId).withLock {
            deleteKeysFromRemoteLocked(
                keys = episodes.map { (season, episode) ->
                    WatchedMutationKey(contentId, season, episode)
                },
                profileId = profileId
            )
        }
    }

    private suspend fun deleteKeysFromRemoteLocked(
        keys: Collection<WatchedMutationKey>,
        profileId: Int
    ): Result<Unit> {
        return try {
            val distinctKeys = keys.filterNot { ServerItemRef.isServerId(it.contentId) }.toSet()
            if (distinctKeys.isEmpty()) return Result.success(Unit)

            if (!authManager.hasLiveSession()) throw IllegalStateException("No signed-in session for watched items sync")
            apiClient.postWatched(
                upserts = emptyList(),
                deletes = distinctKeys.map { watchedItemKey(it.contentId, it.season, it.episode) },
                originClientId = syncClientIdentity.currentClientId()
            )

            mutationStore.acknowledgeWatchedDeletes(distinctKeys, profileId)
            Log.d(TAG, "Deleted ${distinctKeys.size} watched items from remote for profile $profileId")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete watched items from remote", e.forLog())
            Result.failure(e)
        }
    }
}
