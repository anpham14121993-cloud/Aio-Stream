package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.domain.model.*

internal data class DetailRatingState(val tmdb: Float?)
internal fun MetaDetailsUiState.ratingState() = DetailRatingState(tmdbRating)
internal data class DetailPeopleState(
    val cast: List<String>, val castMembers: List<MetaCastMember>,
    val companies: List<MetaCompany>, val networks: List<MetaCompany>)
internal fun MetaDetailsUiState.peopleState() = DetailPeopleState(
    meta?.cast.orEmpty(), meta?.castMembers.orEmpty(), meta?.productionCompanies.orEmpty(), meta?.networks.orEmpty())

/** Optional payloads are collected where displayed, without invalidating the navigation root. */
internal fun MetaDetailsUiState.entryState() = copy(
    meta = meta?.copy(cast = emptyList(), castMembers = emptyList(), productionCompanies = emptyList(), networks = emptyList()),
    tmdbRating = null)
