package com.nuvio.tv.ui.screens.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.account.AioAccountApiClient
import com.nuvio.tv.core.account.AioAccountSessionStore
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AccountViewModel @Inject constructor(
    private val authManager: AuthManager,
    private val apiClient: AioAccountApiClient,
    private val sessionStore: AioAccountSessionStore,
    private val startupSyncService: StartupSyncService,
    private val addonPreferences: AddonPreferences,
    private val libraryRepository: LibraryRepository,
    private val watchProgressPreferences: WatchProgressPreferences,
    private val watchedItemsPreferences: WatchedItemsPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        AccountUiState(
            authState = authManager.authState.value,
            accountCode = sessionStore.code.orEmpty(),
            accountLabel = sessionStore.label,
            accountExpiresAt = sessionStore.expiresAt,
            lastSyncAtMs = sessionStore.lastSyncAtMs,
            serverUrl = apiClient.baseUrl,
            revocationNotice = authManager.revocationNotice.value
        )
    )
    val uiState: StateFlow<AccountUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(authManager.authState, authManager.revocationNotice) { auth, notice ->
                auth to notice
            }.collect { (auth, notice) ->
                _uiState.update {
                    it.copy(
                        authState = auth,
                        accountCode = sessionStore.code.orEmpty(),
                        accountLabel = sessionStore.label,
                        accountExpiresAt = sessionStore.expiresAt,
                        lastSyncAtMs = sessionStore.lastSyncAtMs,
                        serverUrl = apiClient.baseUrl,
                        revocationNotice = notice
                    )
                }
                if (auth is AuthState.FullAccount) {
                    refreshStats()
                }
            }
        }
    }

    fun redeemAccountCode(rawCode: String, onSuccess: () -> Unit = {}) {
        val code = rawCode.trim().uppercase()
        if (code.isBlank()) {
            _uiState.update { it.copy(error = "Vui lòng nhập mã tài khoản") }
            return
        }
        if (_uiState.value.isLoading) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    error = null,
                    infoMessage = null,
                    statusText = "Đang xác thực mã tài khoản..."
                )
            }
            val result = authManager.redeemAccountCode(code)
            result.fold(
                onSuccess = { redeem ->
                    _uiState.update {
                        it.copy(statusText = "Đang tải addon, cài đặt & tiến độ xem...")
                    }
                    runCatching { startupSyncService.applyInitialRedeem(redeem) }
                    authManager.publishAuthenticatedFromSession()
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            statusText = null,
                            error = null,
                            accountCode = redeem.account.code,
                            accountLabel = redeem.account.label,
                            accountExpiresAt = redeem.account.expiresAt,
                            lastSyncAtMs = sessionStore.lastSyncAtMs,
                            infoMessage = "Đã kích hoạt mã ${redeem.account.code}"
                        )
                    }
                    refreshStats()
                    onSuccess()
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            statusText = null,
                            error = err.message ?: "Không thể kích hoạt mã tài khoản"
                        )
                    }
                }
            )
        }
    }

    fun syncNow() {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, error = null, infoMessage = null) }
            try {
                val me = apiClient.me()
                sessionStore.updateAccountInfo(me.account)
                startupSyncService.requestSyncNow()
                sessionStore.lastSyncAtMs = System.currentTimeMillis()
                refreshStats()
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        accountCode = me.account.code,
                        accountLabel = me.account.label,
                        accountExpiresAt = me.account.expiresAt,
                        lastSyncAtMs = sessionStore.lastSyncAtMs,
                        infoMessage = "Đã gửi yêu cầu đồng bộ với máy chủ"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        error = e.message ?: "Không thể đồng bộ lúc này"
                    )
                }
            }
        }
    }

    fun refreshStats() {
        viewModelScope.launch {
            _uiState.update { it.copy(isStatsLoading = true) }
            val addonsCount = runCatching { addonPreferences.installedAddonUrls.first().size }.getOrDefault(0)
            val libCount = runCatching { libraryRepository.libraryItems.first().size }.getOrDefault(0)
            val wpCount = runCatching { watchProgressPreferences.getAllRawEntries(1).size }.getOrDefault(0)
            val watchedCount = runCatching { watchedItemsPreferences.getAllItems(1).size }.getOrDefault(0)
            _uiState.update {
                it.copy(
                    isStatsLoading = false,
                    lastSyncAtMs = sessionStore.lastSyncAtMs,
                    connectedStats = AccountConnectedStats(
                        addons = addonsCount,
                        library = libCount,
                        watchProgress = wpCount,
                        watchedItems = watchedCount
                    )
                )
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, infoMessage = null) }
            authManager.signOut(explicit = true)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    connectedStats = null,
                    infoMessage = null
                )
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun clearInfoMessage() {
        _uiState.update { it.copy(infoMessage = null) }
    }

    // Legacy compatibility no-ops
    fun loadLinkedDevices() = Unit
    fun generateSyncCode(@Suppress("UNUSED_PARAMETER") pin: String) = Unit
    fun claimSyncCode(@Suppress("UNUSED_PARAMETER") code: String, @Suppress("UNUSED_PARAMETER") pin: String) = Unit
    fun clearGeneratedSyncCode() = Unit
    fun clearSyncClaimSuccess() = Unit
}
