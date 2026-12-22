package com.nuvio.tv.data.repository

import com.nuvio.tv.data.remote.supabase.ClaimSyncResult
import com.nuvio.tv.data.remote.supabase.SupabaseLinkedDevice
import com.nuvio.tv.domain.repository.SyncRepository
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncRepositoryImpl @Inject constructor() : SyncRepository {
    override suspend fun generateSyncCode(pin: String): Result<String> =
        Result.failure(UnsupportedOperationException("Không sử dụng mã liên kết Nuvio"))

    override suspend fun getSyncCode(pin: String): Result<String> =
        Result.failure(UnsupportedOperationException("Không sử dụng mã liên kết Nuvio"))

    override suspend fun claimSyncCode(
        code: String,
        pin: String,
        deviceName: String?
    ): Result<ClaimSyncResult> =
        Result.failure(UnsupportedOperationException("Không sử dụng mã liên kết Nuvio"))

    override suspend fun unlinkDevice(deviceUserId: String): Result<Unit> = Result.success(Unit)

    override suspend fun getLinkedDevices(): Result<List<SupabaseLinkedDevice>> =
        Result.success(emptyList())
}
