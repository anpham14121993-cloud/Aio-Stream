@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.DebridStreamAudioChannel
import com.nuvio.tv.domain.model.DebridStreamAudioTag
import com.nuvio.tv.domain.model.DebridStreamEncode
import com.nuvio.tv.domain.model.DebridStreamLanguage
import com.nuvio.tv.domain.model.DebridStreamPreferences
import com.nuvio.tv.domain.model.DebridStreamQuality
import com.nuvio.tv.domain.model.DebridStreamResolution
import com.nuvio.tv.domain.model.DebridStreamSortCriterion
import com.nuvio.tv.domain.model.DebridStreamSortDirection
import com.nuvio.tv.domain.model.DebridStreamSortKey
import com.nuvio.tv.domain.model.DebridStreamVisualTag
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.tvhybrid.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme

private const val QUALITY_RULES_FOCUS_FRAMES = 30

@Composable
fun DebridSettingsContent(
    viewModel: DebridSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null,
    qualityRulesPage: Boolean = true
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var activeStreamPicker by remember { mutableStateOf<DebridStreamPicker?>(null) }
    val context = LocalContext.current

    Column(
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.autoplay_quality_rules_title),
            subtitle = stringResource(R.string.debrid_section_filters)
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            SettingsGroupCard(modifier = Modifier.fillMaxSize()) {
                val state = rememberLazyListState()
                SettingsJumpScroll(state, SettingsCategory.PLAYBACK)
                var qualityRulesShown by remember { mutableStateOf(false) }
                val jumping = LocalSettingsJump.current?.target != null
                LaunchedEffect(initialFocusRequester) {
                    val requester = initialFocusRequester ?: return@LaunchedEffect
                    if (jumping) return@LaunchedEffect
                    // Coming back in from the menu starts at the first row again.
                    if (qualityRulesShown) state.scrollToItem(0)
                    qualityRulesShown = true
                    repeat(QUALITY_RULES_FOCUS_FRAMES) {
                        if (runCatching { requester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
                        withFrameNanos { }
                    }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = state,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = NuvioTheme.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "debrid_max_results") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_stream_max_results_title),
                                subtitle = stringResource(R.string.debrid_stream_max_results_subtitle),
                                value = streamMaxResultsLabel(uiState.streamPreferences.maxResults),
                                onClick = { activeStreamPicker = DebridStreamPicker.MAX_RESULTS },
                                modifier = if (initialFocusRequester != null) {
                                    Modifier.focusRequester(initialFocusRequester)
                                } else {
                                    Modifier
                                },
                                enabled = true
                            )
                        }

                        item(key = "debrid_sort_mode") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_stream_sort_title),
                                subtitle = stringResource(R.string.debrid_stream_sort_subtitle),
                                value = sortProfileLabel(uiState.streamPreferences.sortCriteria),
                                onClick = { activeStreamPicker = DebridStreamPicker.SORT_MODE },
                                enabled = true
                            )
                        }

                        item(key = "debrid_per_resolution_limit") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_stream_per_resolution_limit_title),
                                subtitle = stringResource(R.string.debrid_stream_per_resolution_limit_subtitle),
                                value = streamMaxResultsLabel(uiState.streamPreferences.maxPerResolution),
                                onClick = { activeStreamPicker = DebridStreamPicker.MAX_PER_RESOLUTION },
                                enabled = true
                            )
                        }

                        item(key = "debrid_per_quality_limit") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_stream_per_quality_limit_title),
                                subtitle = stringResource(R.string.debrid_stream_per_quality_limit_subtitle),
                                value = streamMaxResultsLabel(uiState.streamPreferences.maxPerQuality),
                                onClick = { activeStreamPicker = DebridStreamPicker.MAX_PER_QUALITY },
                                enabled = true
                            )
                        }

                        item(key = "debrid_size_range") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_stream_size_range_title),
                                subtitle = stringResource(R.string.debrid_stream_size_range_subtitle),
                                value = sizeRangeLabel(uiState.streamPreferences, context),
                                onClick = { activeStreamPicker = DebridStreamPicker.SIZE_RANGE },
                                enabled = true
                            )
                        }

                        debridRuleRows(uiState.streamPreferences, context) { picker, title, subtitle, value ->
                            item(key = "debrid_rule_${picker.name}") {
                                SettingsActionRow(
                                    title = title,
                                    subtitle = subtitle,
                                    value = value,
                                    onClick = { activeStreamPicker = picker },
                                    enabled = true
                                )
                            }
                        }

                        item(key = "debrid_filters_reset_defaults") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_filters_reset_title),
                                subtitle = stringResource(R.string.debrid_filters_reset_subtitle),
                                value = stringResource(R.string.layout_reset_default),
                                onClick = { viewModel.setStreamPreferences(DebridStreamPreferences()) },
                                enabled = true
                            )
                        }

                        item(key = "debrid_filters_show_everything") {
                            SettingsActionRow(
                                title = stringResource(R.string.debrid_filters_show_everything_title),
                                subtitle = stringResource(R.string.debrid_filters_show_everything_subtitle),
                                value = stringResource(R.string.debrid_filters_show_everything_action),
                                onClick = {
                                    viewModel.setStreamPreferences(
                                        DebridStreamPreferences(
                                            maxResults = 0,
                                            requiredResolutions = emptyList(),
                                            excludedQualities = emptyList(),
                                            excludedVisualTags = emptyList(),
                                            excludedEncodes = emptyList(),
                                            excludedReleaseGroups = emptyList()
                                        )
                                    )
                                },
                                enabled = true
                            )
                        }
                    }
                    SettingsVerticalScrollIndicators(state = state)
                }
            }
        }
    }

    when (activeStreamPicker) {
        DebridStreamPicker.MAX_RESULTS -> DebridMaxResultsDialog(
            selectedValue = uiState.streamPreferences.maxResults,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(maxResults = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.MAX_PER_RESOLUTION -> DebridMaxResultsDialog(
            selectedValue = uiState.streamPreferences.maxPerResolution,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(maxPerResolution = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.MAX_PER_QUALITY -> DebridMaxResultsDialog(
            selectedValue = uiState.streamPreferences.maxPerQuality,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(maxPerQuality = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.SORT_MODE -> DebridSortModeDialog(
            selectedValue = sortProfileFor(uiState.streamPreferences.sortCriteria),
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(sortCriteria = sortCriteriaForProfile(value)))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.SIZE_RANGE -> DebridSizeRangeDialog(
            selectedValue = uiState.streamPreferences.sizeMinGb to uiState.streamPreferences.sizeMaxGb,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(sizeMinGb = value.first, sizeMaxGb = value.second))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_RESOLUTIONS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_resolutions_preferred),
            selectedValues = uiState.streamPreferences.preferredResolutions,
            values = DebridStreamResolution.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredResolutions = value.ifEmpty { DebridStreamResolution.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_RESOLUTIONS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_resolutions_required),
            selectedValues = uiState.streamPreferences.requiredResolutions,
            values = DebridStreamResolution.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredResolutions = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_RESOLUTIONS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_resolutions_excluded),
            selectedValues = uiState.streamPreferences.excludedResolutions,
            values = DebridStreamResolution.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedResolutions = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_QUALITIES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_qualities_preferred),
            selectedValues = uiState.streamPreferences.preferredQualities,
            values = DebridStreamQuality.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredQualities = value.ifEmpty { DebridStreamQuality.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_QUALITIES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_qualities_required),
            selectedValues = uiState.streamPreferences.requiredQualities,
            values = DebridStreamQuality.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredQualities = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_QUALITIES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_qualities_excluded),
            selectedValues = uiState.streamPreferences.excludedQualities,
            values = DebridStreamQuality.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedQualities = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_VISUAL_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_visual_tags_preferred),
            selectedValues = uiState.streamPreferences.preferredVisualTags,
            values = DebridStreamVisualTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredVisualTags = value.ifEmpty { DebridStreamVisualTag.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_VISUAL_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_visual_tags_required),
            selectedValues = uiState.streamPreferences.requiredVisualTags,
            values = DebridStreamVisualTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredVisualTags = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_VISUAL_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_visual_tags_excluded),
            selectedValues = uiState.streamPreferences.excludedVisualTags,
            values = DebridStreamVisualTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedVisualTags = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_AUDIO_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_audio_tags_preferred),
            selectedValues = uiState.streamPreferences.preferredAudioTags,
            values = DebridStreamAudioTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredAudioTags = value.ifEmpty { DebridStreamAudioTag.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_AUDIO_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_audio_tags_required),
            selectedValues = uiState.streamPreferences.requiredAudioTags,
            values = DebridStreamAudioTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredAudioTags = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_AUDIO_TAGS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_audio_tags_excluded),
            selectedValues = uiState.streamPreferences.excludedAudioTags,
            values = DebridStreamAudioTag.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedAudioTags = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_AUDIO_CHANNELS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_channels_preferred),
            selectedValues = uiState.streamPreferences.preferredAudioChannels,
            values = DebridStreamAudioChannel.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredAudioChannels = value.ifEmpty { DebridStreamAudioChannel.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_AUDIO_CHANNELS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_channels_required),
            selectedValues = uiState.streamPreferences.requiredAudioChannels,
            values = DebridStreamAudioChannel.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredAudioChannels = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_AUDIO_CHANNELS -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_channels_excluded),
            selectedValues = uiState.streamPreferences.excludedAudioChannels,
            values = DebridStreamAudioChannel.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedAudioChannels = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_ENCODES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_encodes_preferred),
            selectedValues = uiState.streamPreferences.preferredEncodes,
            values = DebridStreamEncode.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredEncodes = value.ifEmpty { DebridStreamEncode.defaultOrder }))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_ENCODES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_encodes_required),
            selectedValues = uiState.streamPreferences.requiredEncodes,
            values = DebridStreamEncode.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredEncodes = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_ENCODES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_encodes_excluded),
            selectedValues = uiState.streamPreferences.excludedEncodes,
            values = DebridStreamEncode.defaultOrder,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedEncodes = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_LANGUAGES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_languages_preferred),
            selectedValues = uiState.streamPreferences.preferredLanguages,
            values = DebridStreamLanguage.entries,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredLanguages = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_LANGUAGES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_languages_required),
            selectedValues = uiState.streamPreferences.requiredLanguages,
            values = DebridStreamLanguage.entries,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredLanguages = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_LANGUAGES -> DebridMultiChoiceDialog(
            title = stringResource(R.string.debrid_stream_languages_excluded),
            selectedValues = uiState.streamPreferences.excludedLanguages,
            values = DebridStreamLanguage.entries,
            label = { it.label },
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedLanguages = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.PREFERRED_RELEASE_GROUPS -> DebridTextListDialog(
            title = stringResource(R.string.debrid_stream_release_groups_preferred),
            selectedValues = uiState.streamPreferences.preferredReleaseGroups,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(preferredReleaseGroups = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.REQUIRED_RELEASE_GROUPS -> DebridTextListDialog(
            title = stringResource(R.string.debrid_stream_release_groups_required),
            selectedValues = uiState.streamPreferences.requiredReleaseGroups,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(requiredReleaseGroups = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        DebridStreamPicker.EXCLUDED_RELEASE_GROUPS -> DebridTextListDialog(
            title = stringResource(R.string.debrid_stream_release_groups_excluded),
            selectedValues = uiState.streamPreferences.excludedReleaseGroups,
            onSelected = { value ->
                viewModel.setStreamPreferences(uiState.streamPreferences.copy(excludedReleaseGroups = value))
                activeStreamPicker = null
            },
            onDismiss = { activeStreamPicker = null }
        )
        null -> Unit
    }
}

@Composable
private fun DebridMaxResultsDialog(
    selectedValue: Int,
    onSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(0, 5, 10, 20, 50)

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.debrid_stream_max_results_title),
        options = options.map { value ->
            SettingsPickerOption(value, streamMaxResultsLabel(value))
        },
        selectedValue = selectedValue,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 420.dp,
        maxHeight = 360.dp
    )
}

@Composable
private fun DebridSortModeDialog(
    selectedValue: DebridSortProfile,
    onSelected: (DebridSortProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        DebridSortProfile.ORIGINAL,
        DebridSortProfile.BEST_QUALITY,
        DebridSortProfile.LARGEST,
        DebridSortProfile.SMALLEST,
        DebridSortProfile.AUDIO,
        DebridSortProfile.LANGUAGE
    )

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.debrid_stream_sort_title),
        options = options.map { value ->
            SettingsPickerOption(value, sortProfileLabel(value))
        },
        selectedValue = selectedValue,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 420.dp
    )
}

@Composable
private fun DebridSizeRangeDialog(
    selectedValue: Pair<Int, Int>,
    onSelected: (Pair<Int, Int>) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val options = listOf(
        0 to 0,
        0 to 5,
        0 to 10,
        5 to 20,
        10 to 50,
        20 to 100
    )

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.debrid_stream_size_range_title),
        options = options.map { value ->
            SettingsPickerOption(value, sizeRangeLabel(value.first, value.second, context))
        },
        selectedValue = selectedValue,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 420.dp,
        maxHeight = 320.dp
    )
}

@Composable
private fun <T> DebridMultiChoiceDialog(
    title: String,
    selectedValues: List<T>,
    values: List<T>,
    label: (T) -> String,
    onSelected: (List<T>) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsMultiChoiceDialog(
        title = title,
        options = values.map { value -> SettingsPickerOption(value, label(value)) },
        selectedValues = selectedValues,
        onValuesSelected = onSelected,
        onDismiss = onDismiss,
        width = 560.dp,
        maxHeight = 420.dp
    )
}

@Composable
private fun DebridTextListDialog(
    title: String,
    selectedValues: List<String>,
    onSelected: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember(selectedValues) { mutableStateOf(selectedValues.joinToString("\n")) }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val submit = {
        focusManager.clearFocus()
        keyboardController?.hide()
        onSelected(value.split('\n', ',').map { it.trim() }.filter { it.isNotBlank() }.distinct())
    }

    LaunchedEffect(Unit) {
        inputFocusRequester.requestFocus()
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = title,
        subtitle = stringResource(R.string.debrid_stream_release_groups_input_subtitle),
        width = 560.dp,
        suppressFirstKeyUp = false
    ) {
        Card(
            onClick = { inputFocusRequester.requestFocus() },
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.colors(
                containerColor = Color.Black.copy(alpha = 0.85f),
                focusedContainerColor = Color.Black.copy(alpha = 0.85f)
            ),
            shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
            scale = CardDefaults.scale(focusedScale = 1f)
        ) {
            Box(modifier = Modifier.padding(14.dp)) {
                BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp)
                        .focusRequester(inputFocusRequester)
                        .onKeyEvent { event ->
                            val native = event.nativeKeyEvent
                            if ((native.keyCode == KeyEvent.KEYCODE_ENTER || native.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                                native.action == KeyEvent.ACTION_DOWN
                            ) {
                                submit()
                                true
                            } else {
                                false
                            }
                        },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = NuvioTheme.colors.TextPrimary,
                        textDirection = TextDirection.Content
                    ),
                    cursorBrush = SolidColor(Color.White)
                )
            }
        }

        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = stringResource(R.string.action_clear),
                onClick = { value = "" }
            )
            SettingsDialogActionButton(
                text = stringResource(R.string.action_save),
                onClick = { submit() },
                primary = true
            )
        }
    }
}

@Composable
private fun streamMaxResultsLabel(value: Int): String {
    return if (value <= 0) {
        stringResource(R.string.debrid_stream_max_results_all)
    } else {
        stringResource(R.string.debrid_stream_max_results_count, value)
    }
}

@Composable
private fun sortProfileLabel(value: DebridSortProfile): String {
    return when (value) {
        DebridSortProfile.ORIGINAL -> stringResource(R.string.debrid_stream_sort_original)
        DebridSortProfile.BEST_QUALITY -> stringResource(R.string.debrid_stream_sort_best_quality)
        DebridSortProfile.LARGEST -> stringResource(R.string.debrid_stream_sort_largest)
        DebridSortProfile.SMALLEST -> stringResource(R.string.debrid_stream_sort_smallest)
        DebridSortProfile.AUDIO -> stringResource(R.string.debrid_stream_sort_best_audio)
        DebridSortProfile.LANGUAGE -> stringResource(R.string.debrid_stream_sort_language)
    }
}

private fun LazyListScope.debridRuleRows(
    preferences: DebridStreamPreferences,
    context: Context,
    row: LazyListScope.(DebridStreamPicker, String, String?, String) -> Unit
) {
    row(
        DebridStreamPicker.PREFERRED_RESOLUTIONS,
        context.getString(R.string.debrid_picker_preferred_resolutions_title),
        context.getString(R.string.debrid_picker_preferred_resolutions_subtitle),
        selectionCountLabel(preferences.preferredResolutions, context)
    )
    row(
        DebridStreamPicker.REQUIRED_RESOLUTIONS,
        context.getString(R.string.debrid_picker_required_resolutions_title),
        context.getString(R.string.debrid_picker_required_resolutions_subtitle),
        selectionCountLabel(preferences.requiredResolutions, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_RESOLUTIONS,
        context.getString(R.string.debrid_picker_excluded_resolutions_title),
        context.getString(R.string.debrid_picker_excluded_resolutions_subtitle),
        selectionCountLabel(preferences.excludedResolutions, context)
    )
    row(
        DebridStreamPicker.PREFERRED_QUALITIES,
        context.getString(R.string.debrid_picker_preferred_qualities_title),
        context.getString(R.string.debrid_picker_preferred_qualities_subtitle),
        selectionCountLabel(preferences.preferredQualities, context)
    )
    row(
        DebridStreamPicker.REQUIRED_QUALITIES,
        context.getString(R.string.debrid_picker_required_qualities_title),
        context.getString(R.string.debrid_picker_required_qualities_subtitle),
        selectionCountLabel(preferences.requiredQualities, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_QUALITIES,
        context.getString(R.string.debrid_picker_excluded_qualities_title),
        context.getString(R.string.debrid_picker_excluded_qualities_subtitle),
        selectionCountLabel(preferences.excludedQualities, context)
    )
    row(
        DebridStreamPicker.PREFERRED_VISUAL_TAGS,
        context.getString(R.string.debrid_picker_preferred_visual_tags_title),
        context.getString(R.string.debrid_picker_preferred_visual_tags_subtitle),
        selectionCountLabel(preferences.preferredVisualTags, context)
    )
    row(
        DebridStreamPicker.REQUIRED_VISUAL_TAGS,
        context.getString(R.string.debrid_picker_required_visual_tags_title),
        context.getString(R.string.debrid_picker_required_visual_tags_subtitle),
        selectionCountLabel(preferences.requiredVisualTags, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_VISUAL_TAGS,
        context.getString(R.string.debrid_picker_excluded_visual_tags_title),
        context.getString(R.string.debrid_picker_excluded_visual_tags_subtitle),
        selectionCountLabel(preferences.excludedVisualTags, context)
    )
    row(
        DebridStreamPicker.PREFERRED_AUDIO_TAGS,
        context.getString(R.string.debrid_picker_preferred_audio_tags_title),
        context.getString(R.string.debrid_picker_preferred_audio_tags_subtitle),
        selectionCountLabel(preferences.preferredAudioTags, context)
    )
    row(
        DebridStreamPicker.REQUIRED_AUDIO_TAGS,
        context.getString(R.string.debrid_picker_required_audio_tags_title),
        context.getString(R.string.debrid_picker_required_audio_tags_subtitle),
        selectionCountLabel(preferences.requiredAudioTags, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_AUDIO_TAGS,
        context.getString(R.string.debrid_picker_excluded_audio_tags_title),
        context.getString(R.string.debrid_picker_excluded_audio_tags_subtitle),
        selectionCountLabel(preferences.excludedAudioTags, context)
    )
    row(
        DebridStreamPicker.PREFERRED_AUDIO_CHANNELS,
        context.getString(R.string.debrid_picker_preferred_audio_channels_title),
        context.getString(R.string.debrid_picker_preferred_audio_channels_subtitle),
        selectionCountLabel(preferences.preferredAudioChannels, context)
    )
    row(
        DebridStreamPicker.REQUIRED_AUDIO_CHANNELS,
        context.getString(R.string.debrid_picker_required_audio_channels_title),
        context.getString(R.string.debrid_picker_required_audio_channels_subtitle),
        selectionCountLabel(preferences.requiredAudioChannels, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_AUDIO_CHANNELS,
        context.getString(R.string.debrid_picker_excluded_audio_channels_title),
        context.getString(R.string.debrid_picker_excluded_audio_channels_subtitle),
        selectionCountLabel(preferences.excludedAudioChannels, context)
    )
    row(
        DebridStreamPicker.PREFERRED_ENCODES,
        context.getString(R.string.debrid_picker_preferred_encodes_title),
        context.getString(R.string.debrid_picker_preferred_encodes_subtitle),
        selectionCountLabel(preferences.preferredEncodes, context)
    )
    row(
        DebridStreamPicker.REQUIRED_ENCODES,
        context.getString(R.string.debrid_picker_required_encodes_title),
        context.getString(R.string.debrid_picker_required_encodes_subtitle),
        selectionCountLabel(preferences.requiredEncodes, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_ENCODES,
        context.getString(R.string.debrid_picker_excluded_encodes_title),
        context.getString(R.string.debrid_picker_excluded_encodes_subtitle),
        selectionCountLabel(preferences.excludedEncodes, context)
    )
    row(
        DebridStreamPicker.PREFERRED_LANGUAGES,
        context.getString(R.string.debrid_picker_preferred_languages_title),
        context.getString(R.string.debrid_picker_preferred_languages_subtitle),
        selectionCountLabel(preferences.preferredLanguages, context)
    )
    row(
        DebridStreamPicker.REQUIRED_LANGUAGES,
        context.getString(R.string.debrid_picker_required_languages_title),
        context.getString(R.string.debrid_picker_required_languages_subtitle),
        selectionCountLabel(preferences.requiredLanguages, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_LANGUAGES,
        context.getString(R.string.debrid_picker_excluded_languages_title),
        context.getString(R.string.debrid_picker_excluded_languages_subtitle),
        selectionCountLabel(preferences.excludedLanguages, context)
    )
    row(
        DebridStreamPicker.PREFERRED_RELEASE_GROUPS,
        context.getString(R.string.debrid_picker_preferred_release_groups_title),
        context.getString(R.string.debrid_picker_preferred_release_groups_subtitle),
        selectionCountLabel(preferences.preferredReleaseGroups, context)
    )
    row(
        DebridStreamPicker.REQUIRED_RELEASE_GROUPS,
        context.getString(R.string.debrid_picker_required_release_groups_title),
        context.getString(R.string.debrid_picker_required_release_groups_subtitle),
        selectionCountLabel(preferences.requiredReleaseGroups, context)
    )
    row(
        DebridStreamPicker.EXCLUDED_RELEASE_GROUPS,
        context.getString(R.string.debrid_picker_excluded_release_groups_title),
        context.getString(R.string.debrid_picker_excluded_release_groups_subtitle),
        selectionCountLabel(preferences.excludedReleaseGroups, context)
    )
}

private fun selectionCountLabel(values: List<*>, context: Context): String {
    return if (values.isEmpty()) {
        context.getString(R.string.debrid_selection_count_any)
    } else {
        context.resources.getQuantityString(
            R.plurals.debrid_selection_count_value,
            values.size,
            values.size
        )
    }
}

private fun sizeRangeLabel(preferences: DebridStreamPreferences, context: Context): String {
    return sizeRangeLabel(preferences.sizeMinGb, preferences.sizeMaxGb, context)
}

private fun sizeRangeLabel(minGb: Int, maxGb: Int, context: Context): String {
    return when {
        minGb <= 0 && maxGb <= 0 -> context.getString(R.string.debrid_size_range_any)
        minGb <= 0 -> context.getString(R.string.debrid_size_range_up_to, maxGb)
        maxGb <= 0 -> context.getString(R.string.debrid_size_range_min_plus, minGb)
        else -> context.getString(R.string.debrid_size_range_min_max, minGb, maxGb)
    }
}

private fun sortProfileFor(criteria: List<DebridStreamSortCriterion>): DebridSortProfile {
    val normalized = criteria.map { it.key to it.direction }
    val bestQuality = DebridStreamSortCriterion.defaultOrder.map { it.key to it.direction }
    val legacyQuality = listOf(
        DebridStreamSortKey.RESOLUTION to DebridStreamSortDirection.DESC,
        DebridStreamSortKey.QUALITY to DebridStreamSortDirection.DESC,
        DebridStreamSortKey.SIZE to DebridStreamSortDirection.DESC
    )
    return when {
        normalized.isEmpty() -> DebridSortProfile.ORIGINAL
        normalized == bestQuality || normalized == legacyQuality -> DebridSortProfile.BEST_QUALITY
        normalized == listOf(DebridStreamSortKey.SIZE to DebridStreamSortDirection.DESC) -> DebridSortProfile.LARGEST
        normalized == listOf(DebridStreamSortKey.SIZE to DebridStreamSortDirection.ASC) -> DebridSortProfile.SMALLEST
        normalized.take(2) == listOf(
            DebridStreamSortKey.AUDIO_TAG to DebridStreamSortDirection.DESC,
            DebridStreamSortKey.AUDIO_CHANNEL to DebridStreamSortDirection.DESC
        ) -> DebridSortProfile.AUDIO
        normalized.firstOrNull() == DebridStreamSortKey.LANGUAGE to DebridStreamSortDirection.DESC -> DebridSortProfile.LANGUAGE
        else -> DebridSortProfile.BEST_QUALITY
    }
}

@Composable
private fun sortProfileLabel(criteria: List<DebridStreamSortCriterion>): String {
    return sortProfileLabel(sortProfileFor(criteria))
}

private fun sortCriteriaForProfile(profile: DebridSortProfile): List<DebridStreamSortCriterion> {
    return when (profile) {
        DebridSortProfile.ORIGINAL -> DebridStreamSortCriterion.originalOrder
        DebridSortProfile.BEST_QUALITY -> DebridStreamSortCriterion.defaultOrder
        DebridSortProfile.LARGEST -> listOf(DebridStreamSortCriterion(DebridStreamSortKey.SIZE, DebridStreamSortDirection.DESC))
        DebridSortProfile.SMALLEST -> listOf(DebridStreamSortCriterion(DebridStreamSortKey.SIZE, DebridStreamSortDirection.ASC))
        DebridSortProfile.AUDIO -> listOf(
            DebridStreamSortCriterion(DebridStreamSortKey.AUDIO_TAG, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.AUDIO_CHANNEL, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.RESOLUTION, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.QUALITY, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.SIZE, DebridStreamSortDirection.DESC)
        )
        DebridSortProfile.LANGUAGE -> listOf(
            DebridStreamSortCriterion(DebridStreamSortKey.LANGUAGE, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.RESOLUTION, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.QUALITY, DebridStreamSortDirection.DESC),
            DebridStreamSortCriterion(DebridStreamSortKey.SIZE, DebridStreamSortDirection.DESC)
        )
    }
}

private enum class DebridSortProfile {
    ORIGINAL,
    BEST_QUALITY,
    LARGEST,
    SMALLEST,
    AUDIO,
    LANGUAGE
}

private enum class DebridStreamPicker {
    MAX_RESULTS,
    MAX_PER_RESOLUTION,
    MAX_PER_QUALITY,
    SORT_MODE,
    SIZE_RANGE,
    PREFERRED_RESOLUTIONS,
    REQUIRED_RESOLUTIONS,
    EXCLUDED_RESOLUTIONS,
    PREFERRED_QUALITIES,
    REQUIRED_QUALITIES,
    EXCLUDED_QUALITIES,
    PREFERRED_VISUAL_TAGS,
    REQUIRED_VISUAL_TAGS,
    EXCLUDED_VISUAL_TAGS,
    PREFERRED_AUDIO_TAGS,
    REQUIRED_AUDIO_TAGS,
    EXCLUDED_AUDIO_TAGS,
    PREFERRED_AUDIO_CHANNELS,
    REQUIRED_AUDIO_CHANNELS,
    EXCLUDED_AUDIO_CHANNELS,
    PREFERRED_ENCODES,
    REQUIRED_ENCODES,
    EXCLUDED_ENCODES,
    PREFERRED_LANGUAGES,
    REQUIRED_LANGUAGES,
    EXCLUDED_LANGUAGES,
    PREFERRED_RELEASE_GROUPS,
    REQUIRED_RELEASE_GROUPS,
    EXCLUDED_RELEASE_GROUPS
}
