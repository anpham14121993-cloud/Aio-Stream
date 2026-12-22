package com.nuvio.tv.core.sync

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.mediaserver.ServerRepository
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaServerSyncService @Inject constructor(
    private val profileManager: ProfileManager,
    private val repository: ServerRepository
) {
    suspend fun syncFromRemote(
        @Suppress("UNUSED_PARAMETER") profileId: Int = profileManager.activeProfileId.value
    ): Result<Boolean> = Result.success(false)

    suspend fun removeFromAccount(
        @Suppress("UNUSED_PARAMETER") profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> {
        repository.setSyncEnabled(false)
        return Result.success(Unit)
    }

    fun requestForegroundPull(@Suppress("UNUSED_PARAMETER") force: Boolean = false) = Unit
}
