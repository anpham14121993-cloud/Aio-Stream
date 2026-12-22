package com.nuvio.tv.data.repository

import com.nuvio.tv.domain.model.MemberAccess
import com.nuvio.tv.domain.model.MemberTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

internal const val MemberAccessStaleAfterMs = 15 * 60 * 1000L

@Singleton
class MemberAccessRepository @Inject constructor() {
    private val _access = MutableStateFlow(MemberAccess.None)
    val access: StateFlow<MemberAccess> = _access.asStateFlow()

    fun refresh() = Unit
    fun refreshIfStale() = Unit
    fun requestRefreshIfStale() = Unit
    fun requestRefresh() = Unit
}

internal fun resolveMemberAccess(
    @Suppress("UNUSED_PARAMETER") isDebugBuild: Boolean,
    @Suppress("UNUSED_PARAMETER") debugTier: MemberTier
): MemberAccess = MemberAccess.None
