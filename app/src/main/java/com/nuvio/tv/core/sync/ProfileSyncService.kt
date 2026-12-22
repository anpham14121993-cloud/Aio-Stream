package com.nuvio.tv.core.sync

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.remote.supabase.SupabaseProfilePinVerifyResult
import com.nuvio.tv.domain.model.UserProfile
import javax.inject.Inject
import javax.inject.Singleton

sealed class SetProfilePinResult {
    object Success : SetProfilePinResult()
    object CurrentPinRequired : SetProfilePinResult()
    data class Failure(val throwable: Throwable) : SetProfilePinResult()
}

@Singleton
class ProfileSyncService @Inject constructor(
    private val profileManager: ProfileManager
) {
    suspend fun pushToRemote(): Result<Unit> = Result.success(Unit)

    suspend fun pullFromRemote(@Suppress("UNUSED_PARAMETER") force: Boolean = false): Result<List<UserProfile>> =
        Result.success(profileManager.profiles.value)

    suspend fun deleteProfileData(@Suppress("UNUSED_PARAMETER") profileId: Int): Result<Unit> =
        Result.success(Unit)

    suspend fun pullProfileLockStates(): Result<Map<Int, Boolean>> =
        Result.success(emptyMap())

    suspend fun setProfilePin(
        @Suppress("UNUSED_PARAMETER") profileId: Int,
        @Suppress("UNUSED_PARAMETER") pin: String,
        @Suppress("UNUSED_PARAMETER") currentPin: String? = null
    ): SetProfilePinResult = SetProfilePinResult.Success

    suspend fun clearProfilePin(
        @Suppress("UNUSED_PARAMETER") profileId: Int,
        @Suppress("UNUSED_PARAMETER") currentPin: String? = null
    ): Result<Unit> = Result.success(Unit)

    suspend fun verifyProfilePin(
        @Suppress("UNUSED_PARAMETER") profileId: Int,
        @Suppress("UNUSED_PARAMETER") pin: String
    ): Result<SupabaseProfilePinVerifyResult> =
        Result.success(SupabaseProfilePinVerifyResult(unlocked = true, retryAfterSeconds = 0))
}
