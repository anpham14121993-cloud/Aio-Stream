package com.nuvio.tv.data.repository

import com.nuvio.tv.domain.model.MembershipOverview
import com.nuvio.tv.domain.model.MembershipOverviewState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MembershipOverviewRepository @Inject constructor() {
    private val _state = MutableStateFlow(
        MembershipOverviewState(
            overview = MembershipOverview(),
            isLoading = false
        )
    )
    val state: StateFlow<MembershipOverviewState> = _state.asStateFlow()

    fun refresh() = Unit
}
