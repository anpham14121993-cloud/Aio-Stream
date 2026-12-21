package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.LibrarySyncService
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.repository.LibraryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LibraryRepositoryImpl @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val libraryPreferences: LibraryPreferences,
    private val librarySyncService: LibrarySyncService,
    private val authManager: AuthManager,
    private val metaRepository: MetaRepository,
    private val profileManager: ProfileManager
) : LibraryRepository {

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hydratedLogoIds = mutableSetOf<String>()
    private var syncJob: Job? = null
    private val _isSyncingFromRemote = MutableStateFlow(false)
    var isSyncingFromRemote: Boolean
        get() = _isSyncingFromRemote.value
        set(value) { _isSyncingFromRemote.value = value }
    @Volatile
    var hasCompletedInitialPull = false

    private fun triggerRemoteSync(profileId: Int) {
        if (!hasCompletedInitialPull) return
        if (!authManager.isAuthenticated) return
        syncJob?.cancel()
        syncJob = syncScope.launch {
            delay(500)
            librarySyncService.pushToRemote(profileId)
        }
    }

    override val isSyncing: Flow<Boolean> = _isSyncingFromRemote
        .distinctUntilChanged()

    override val libraryItems: Flow<List<LibraryEntry>> = libraryPreferences.libraryItems
        .map { items ->
            items.map { saved ->
                LibraryEntry(
                    id = saved.id,
                    type = saved.type,
                    name = saved.name,
                    poster = saved.poster,
                    posterShape = saved.posterShape,
                    background = saved.background,
                    logo = saved.logo,
                    description = saved.description,
                    releaseInfo = saved.releaseInfo,
                    imdbRating = saved.imdbRating,
                    genres = saved.genres,
                    addonBaseUrl = saved.addonBaseUrl,
                    listedAt = saved.addedAt,
                    rawPosterUrl = saved.poster
                )
            }
        }
        .distinctUntilChanged()

    override fun isInLibrary(itemId: String, itemType: String): Flow<Boolean> {
        return libraryPreferences.isInLibrary(itemId = itemId, itemType = itemType)
            .distinctUntilChanged()
    }

    override fun isInWatchlist(itemId: String, itemType: String): Flow<Boolean> {
        return libraryPreferences.isInLibrary(itemId = itemId, itemType = itemType)
            .distinctUntilChanged()
    }

    override suspend fun toggleDefault(item: LibraryEntryInput): Boolean {
        val profileId = profileManager.activeProfileId.value
        val isInLocal = libraryPreferences.containsItem(
            itemId = item.itemId,
            itemType = item.itemType,
            profileId = profileId
        )
        if (isInLocal) {
            libraryPreferences.removeItem(
                itemId = item.itemId,
                itemType = item.itemType,
                profileId = profileId
            )
        } else {
            libraryPreferences.addItem(
                item = item.toSavedLibraryItem(),
                profileId = profileId
            )
        }
        triggerRemoteSync(profileId)
        return !isInLocal
    }

    private fun LibraryEntryInput.toSavedLibraryItem(): SavedLibraryItem {
        return SavedLibraryItem(
            id = itemId,
            type = itemType,
            name = title,
            poster = poster,
            posterShape = posterShape,
            background = background,
            description = description,
            releaseInfo = releaseInfo,
            imdbRating = imdbRating,
            genres = genres,
            addonBaseUrl = addonBaseUrl,
            logo = logo
        )
    }

    private suspend fun hydrateLibraryLogos(items: List<LibraryEntry>) {
        items.take(20).forEach { entry ->
            hydratedLogoIds.add(entry.id)
            runCatching {
                val result = metaRepository.getMetaFromPrimaryAddon(entry.type, entry.id)
                    .firstOrNull { it is NetworkResult.Success }
                val logo = (result as? NetworkResult.Success)?.data?.logo
                if (logo != null) {
                    libraryPreferences.updateLogo(entry.id, entry.type, logo)
                }
            }.onFailure { Log.w("LibraryRepo", "Logo hydration failed for ${entry.id}", it) }
        }
    }
}
