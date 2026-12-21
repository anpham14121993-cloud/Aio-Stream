package com.nuvio.tv.ui.components.posteroptions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.ExperimentalTvMaterial3Api
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.isSeriesLikeType
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.components.PanelActionRow

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun PosterOptionsDialog(
    title: String,
    isInLibrary: Boolean,
    isLibraryPending: Boolean,
    isWatched: Boolean,
    isWatchedPending: Boolean,
    onDismiss: () -> Unit,
    onDetails: () -> Unit,
    onToggleLibrary: () -> Unit,
    onToggleWatched: () -> Unit,
    scoutTitle: com.nuvio.tv.domain.model.ScoutTitle? = null,
    scoutAddonBaseUrl: String? = null,
    scoutAliasId: String? = null,
    onMoreLike: (() -> Unit)? = null,
    mixItem: com.nuvio.tv.domain.model.MetaPreview? = null
) {
    val primaryFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        primaryFocusRequester.requestFocus()
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = title,
        subtitle = stringResource(R.string.home_poster_dialog_subtitle)
    ) {
        PanelActionRow(
            label = stringResource(R.string.cw_action_go_to_details),
            onClick = onDetails,
            focusRequester = primaryFocusRequester
        )

        PanelActionRow(
            label = if (isInLibrary) {
                stringResource(R.string.hero_remove_from_library)
            } else {
                stringResource(R.string.hero_add_to_library)
            },
            onClick = onToggleLibrary,
            enabled = !isLibraryPending
        )

        PanelActionRow(
            label = if (isWatched) {
                stringResource(R.string.hero_mark_unwatched)
            } else {
                stringResource(R.string.hero_mark_watched)
            },
            onClick = onToggleWatched,
            enabled = !isWatchedPending
        )

        if (onMoreLike != null) {
            PanelActionRow(label = stringResource(R.string.scout_pick_more_like), onClick = onMoreLike)
        }

        scoutTitle?.let {
            com.nuvio.tv.ui.scout.ScoutPosterRateLine(it, addonBaseUrl = scoutAddonBaseUrl, aliasId = scoutAliasId, onDone = onDismiss)
        }
        mixItem?.let { com.nuvio.tv.ui.screens.scout.ScoutAddToMixLine(it, onDone = onDismiss) }
    }
}

@Composable
fun PosterOptionsHost(
    state: PosterOptionsState,
    controller: PosterOptionsController,
    onNavigateToDetail: (id: String, type: String, addonBaseUrl: String) -> Unit,
    onMoreLike: ((com.nuvio.tv.domain.model.MetaPreview) -> Unit)? = null
) {
    val target = state.target
    if (target != null) {
        val isSeries = isSeriesLikeType(target.apiType)
        PosterOptionsDialog(
            title = target.name,
            isInLibrary = state.isInLibrary,
            isLibraryPending = state.isLibraryPending,
            isWatched = state.isWatched,
            isWatchedPending = state.isWatchedPending,
            scoutTitle = com.nuvio.tv.domain.model.ScoutTitle(target.id, target.apiType, target.name, target.poster),
            scoutAddonBaseUrl = state.addonBaseUrl.takeIf { it.isNotBlank() },
            scoutAliasId = state.originalItemId,
            mixItem = target,
            onMoreLike = onMoreLike?.let { more -> { more(target); controller.dismiss() } },
            onDismiss = { controller.dismiss() },
            onDetails = {
                onNavigateToDetail(target.id, target.apiType, state.addonBaseUrl)
                controller.dismiss()
            },
            onToggleLibrary = {
                controller.toggleLibrary()
                controller.dismiss()
            },
            onToggleWatched = {
                if (isSeries) {
                    controller.toggleSeriesWatched()
                } else {
                    controller.toggleMovieWatched()
                }
                controller.dismiss()
            }
        )
    }
}
