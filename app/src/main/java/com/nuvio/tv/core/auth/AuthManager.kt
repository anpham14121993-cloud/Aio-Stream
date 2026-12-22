package com.nuvio.tv.core.auth

import com.nuvio.tv.core.account.AioAccountApiClient
import com.nuvio.tv.core.account.AioAccountSessionStore
import com.nuvio.tv.core.account.AioRedeemResponse
import com.nuvio.tv.domain.model.AuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthManager @Inject constructor(
    private val apiClient: AioAccountApiClient,
    private val sessionStore: AioAccountSessionStore,
    private val accountLocalDataResetService: AccountLocalDataResetService
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val revokeMutex = Mutex()

    private val _authState = MutableStateFlow<AuthState>(AuthState.Loading)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _revocationNotice = MutableStateFlow<String?>(null)
    val revocationNotice: StateFlow<String?> = _revocationNotice.asStateFlow()

    init {
        apiClient.onSessionRevoked = { _, message ->
            scope.launch {
                handleSessionRevoked(message)
            }
        }
        _revocationNotice.value = sessionStore.revocationMessage
        _authState.value = buildAuthStateFromStore()
    }

    private fun buildAuthStateFromStore(): AuthState {
        val id = sessionStore.accountId
        val code = sessionStore.code
        val token = sessionStore.token
        return if (!id.isNullOrBlank() && !code.isNullOrBlank() && !token.isNullOrBlank()) {
            AuthState.FullAccount(userId = id, email = sessionStore.label.ifBlank { code })
        } else {
            AuthState.SignedOut
        }
    }

    val isAuthenticated: Boolean
        get() = _authState.value is AuthState.FullAccount

    val currentUserId: String?
        get() = (_authState.value as? AuthState.FullAccount)?.userId ?: sessionStore.accountId

    val currentAccountCode: String?
        get() = sessionStore.code

    val currentAccountLabel: String
        get() = sessionStore.label

    val currentAccountExpiresAt: Long?
        get() = sessionStore.expiresAt

    val lastSyncAtMs: Long
        get() = sessionStore.lastSyncAtMs

    fun hasLiveSession(): Boolean =
        isAuthenticated && !sessionStore.token.isNullOrBlank()

    suspend fun getEffectiveUserId(
        @Suppress("UNUSED_PARAMETER") fallbackToOwnIdOnFailure: Boolean = true
    ): String? = currentUserId

    suspend fun redeemAccountCode(rawCode: String): Result<AioRedeemResponse> {
        val normalized = rawCode.trim().uppercase()
        if (normalized.isBlank()) {
            return Result.failure(IllegalArgumentException("Vui lòng nhập mã tài khoản"))
        }
        return try {
            val response = apiClient.redeem(normalized)
            sessionStore.saveRedeem(response)
            _revocationNotice.value = null
            Result.success(response)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun publishAuthenticatedFromSession() {
        _revocationNotice.value = null
        sessionStore.revocationMessage = null
        _authState.value = buildAuthStateFromStore()
    }

    fun clearRevocationNotice() {
        _revocationNotice.value = null
        sessionStore.revocationMessage = null
    }

    suspend fun signOut(@Suppress("UNUSED_PARAMETER") explicit: Boolean = true) {
        revokeMutex.withLock {
            runCatching { apiClient.logout() }
            sessionStore.clearSession(revocationNotice = null)
            _revocationNotice.value = null
            runCatching { accountLocalDataResetService.clearAfterSignOut() }
            _authState.value = AuthState.SignedOut
        }
    }

    private suspend fun handleSessionRevoked(message: String) {
        revokeMutex.withLock {
            if (_authState.value is AuthState.SignedOut && !sessionStore.hasSession()) return
            sessionStore.clearSession(revocationNotice = message)
            _revocationNotice.value = message
            runCatching { accountLocalDataResetService.clearAfterSignOut() }
            _authState.value = AuthState.SignedOut
        }
    }

    suspend fun prepareForServerSwitch(): Result<Unit> = runCatching {
        signOut(explicit = true)
    }

    suspend fun continueWithoutAccount() {
        signOut(explicit = true)
    }

    suspend fun signUpWithEmail(
        @Suppress("UNUSED_PARAMETER") email: String,
        @Suppress("UNUSED_PARAMETER") password: String
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Sử dụng mã tài khoản do quản trị viên cấp"))

    suspend fun signInWithEmail(
        @Suppress("UNUSED_PARAMETER") email: String,
        @Suppress("UNUSED_PARAMETER") password: String
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Sử dụng mã tài khoản do quản trị viên cấp"))

    suspend fun refreshSessionIfJwtExpired(@Suppress("UNUSED_PARAMETER") error: Throwable): Boolean = false

    fun clearEffectiveUserIdCache() = Unit
}
