package com.nuvio.tv.core.sync

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CollectionSyncService @Inject constructor() {
    @Volatile
    var isSyncingFromRemote: Boolean = false

    suspend fun pushToRemote(): Result<Unit> = Result.success(Unit)
    suspend fun pullFromRemote(): Result<Boolean> = Result.success(false)
    fun triggerPush() = Unit
}
