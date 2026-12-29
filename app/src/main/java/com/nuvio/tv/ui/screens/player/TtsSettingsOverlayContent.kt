@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.tts.AiSubtitleSourceLang
import com.nuvio.tv.core.tts.SpeakerGender
import com.nuvio.tv.core.tts.TtsDiagnosticsState
import com.nuvio.tv.core.tts.TtsSettingsState
import com.nuvio.tv.core.tts.TtsVoiceCatalog
import com.nuvio.tv.core.tts.TtsVoicePreviewPlayer
import com.nuvio.tv.core.tts.TtsVoicePreviewState
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioColors
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.tvhybrid.Button
import com.nuvio.tv.ui.tvhybrid.IconButton
import com.nuvio.tv.ui.v2.appearance.LocalV2Appearance
import com.nuvio.tv.ui.v2.components.nuvioV2Focus
import com.nuvio.tv.ui.v2.player.v2PlayerPanel
import java.util.Locale
import kotlin.math.roundToInt

private enum class VoicePickerTarget {
    PRIMARY,
    MALE,
    FEMALE
}

/**
 * Dedicated player overlay for quick Subtitle Dubbing (TTS) controls triggered from the player deck.
 */
@Composable
internal fun TtsPlayerOverlay(
    visible: Boolean,
    ttsSettings: TtsSettingsState,
    ttsSuppressedByVietnameseAudio: Boolean = false,
    aiSubtitleGenerating: Boolean = false,
    aiSubtitleStatus: String? = null,
    aiSubtitleError: String? = null,
    aiSubtitleSourceLang: String = "auto",
    onEvent: (PlayerEvent) -> Unit,
    onDismiss: () -> Unit,
    onBackgroundDismiss: () -> Unit = onDismiss,
    modifier: Modifier = Modifier
) {
    val tvFocusMode = com.nuvio.tv.ui.monolith.isTvFocusMode()
    val panelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(visible, tvFocusMode) {
        if (!visible) {
            TtsVoicePreviewPlayer.stop()
            return@LaunchedEffect
        }
        if (!tvFocusMode) return@LaunchedEffect
        panelFocusRequester.requestFocusAfterFrames()
    }
    DisposableEffect(Unit) {
        onDispose { TtsVoicePreviewPlayer.stop() }
    }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxPanelWidth = (screenWidthDp - 32).coerceAtLeast(240).dp
    val compactOverlay = screenWidthDp < 600
    PlayerOverlayScaffold(
        visible = visible,
        onDismiss = onDismiss,
        modifier = modifier,
        captureKeys = false,
        dismissOnBackgroundClick = true,
        onBackgroundDismiss = onBackgroundDismiss,
        contentPadding = if (compactOverlay) {
            PaddingValues(horizontal = 16.dp, vertical = 16.dp)
        } else {
            PaddingValues(start = 44.dp, end = 44.dp, top = 28.dp, bottom = 28.dp)
        }
    ) {
        Column(
            modifier = Modifier
                .width(minOf(if (LocalV2Appearance.current != null) 400.dp else 320.dp, maxPanelWidth))
                .align(Alignment.BottomEnd)
                .heightIn(max = 620.dp)
                .v2PlayerPanel()
                .focusGroup()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            PanelEyebrow(text = stringResource(R.string.cd_tts_dubbing))
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
            TtsSettingsPanel(
                ttsSettings = ttsSettings,
                ttsSuppressedByVietnameseAudio = ttsSuppressedByVietnameseAudio,
                aiSubtitleGenerating = aiSubtitleGenerating,
                aiSubtitleStatus = aiSubtitleStatus,
                aiSubtitleError = aiSubtitleError,
                aiSubtitleSourceLang = aiSubtitleSourceLang,
                onEvent = onEvent,
                initialFocusRequester = if (tvFocusMode) panelFocusRequester else null
            )
        }
    }
}

/**
 * TV D-Pad & Mobile/Tablet touch compatible Subtitle Dubbing (TTS) settings & voice manager panel.
 */
@Composable
internal fun TtsSettingsPanel(
    ttsSettings: TtsSettingsState,
    ttsSuppressedByVietnameseAudio: Boolean = false,
    aiSubtitleGenerating: Boolean = false,
    aiSubtitleStatus: String? = null,
    aiSubtitleError: String? = null,
    aiSubtitleSourceLang: String = "auto",
    onEvent: (PlayerEvent) -> Unit,
    initialFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val tvFocusMode = com.nuvio.tv.ui.monolith.isTvFocusMode()
    val previewState by TtsVoicePreviewPlayer.state.collectAsState()
    val runtimeStatus by TtsDiagnosticsState.statusMessage.collectAsState()

    var activePicker by remember { mutableStateOf<VoicePickerTarget?>(null) }
    var aiLangPickerOpen by remember { mutableStateOf(false) }
    var lastOpenedPicker by remember { mutableStateOf<VoicePickerTarget?>(null) }
    var pendingRestoreFromPicker by remember { mutableStateOf(false) }

    val fallbackEnableRowFocusRequester = remember { FocusRequester() }
    val enableRowFocusRequester = initialFocusRequester ?: fallbackEnableRowFocusRequester
    val primaryRowFocusRequester = remember { FocusRequester() }
    val maleRowFocusRequester = remember { FocusRequester() }
    val femaleRowFocusRequester = remember { FocusRequester() }
    val pickerBackFocusRequester = remember { FocusRequester() }
    val pickerSelectedFocusRequester = remember { FocusRequester() }

    val mainListState = rememberLazyListState()
    val pickerListState = rememberLazyListState()

    BackHandler(enabled = activePicker != null || aiLangPickerOpen) {
        if (aiLangPickerOpen) {
            aiLangPickerOpen = false
        } else {
            pendingRestoreFromPicker = true
            activePicker = null
        }
    }

    DisposableEffect(activePicker) {
        onDispose { TtsVoicePreviewPlayer.stop() }
    }

    val currentTarget = activePicker
    val sortedPickerVoices = remember(currentTarget) {
        when (currentTarget) {
            VoicePickerTarget.MALE -> TtsVoiceCatalog.voices.sortedByDescending {
                it.gender == SpeakerGender.MALE
            }
            VoicePickerTarget.FEMALE -> TtsVoiceCatalog.voices.sortedByDescending {
                it.gender == SpeakerGender.FEMALE
            }
            VoicePickerTarget.PRIMARY, null -> TtsVoiceCatalog.voices
        }
    }
    val selectedVoiceIdForTarget = when (currentTarget) {
        VoicePickerTarget.PRIMARY -> ttsSettings.primaryVoiceId
        VoicePickerTarget.MALE -> ttsSettings.maleVoiceId
        VoicePickerTarget.FEMALE -> ttsSettings.femaleVoiceId
        null -> null
    }

    LaunchedEffect(currentTarget, tvFocusMode) {
        if (!tvFocusMode) return@LaunchedEffect
        if (currentTarget != null) {
            lastOpenedPicker = currentTarget
            val selectedIndex = sortedPickerVoices.indexOfFirst { it.id == selectedVoiceIdForTarget }
            val scrollItemIndex = if (selectedIndex >= 0) selectedIndex else 0
            pickerListState.scrollToItem(scrollItemIndex)
            val requester = if (selectedIndex >= 0) pickerSelectedFocusRequester else pickerBackFocusRequester
            requester.requestFocusAfterFrames()
        } else if (pendingRestoreFromPicker) {
            pendingRestoreFromPicker = false
            val restoreRequester = when (lastOpenedPicker) {
                VoicePickerTarget.PRIMARY -> primaryRowFocusRequester
                VoicePickerTarget.MALE -> maleRowFocusRequester
                VoicePickerTarget.FEMALE -> femaleRowFocusRequester
                null -> enableRowFocusRequester
            }
            if (!restoreRequester.requestFocusAfterFrames()) {
                enableRowFocusRequester.requestFocusAfterFrames()
            }
        }
    }

    if (aiLangPickerOpen) {
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.sm),
            modifier = modifier
                .heightIn(max = 460.dp)
                .fillMaxWidth()
                .focusGroup()
        ) {
            item(key = "ai_sub_lang_back") {
                PlayerPanelRow(
                    title = "‹ Quay lại · Ngôn ngữ phim gốc",
                    subtitle = "TinyASR tạo phụ đề tiếng Việt cuốn chiếu & đọc thuyết minh",
                    selected = false,
                    onClick = { aiLangPickerOpen = false }
                )
            }
            items(items = AiSubtitleSourceLang.entries, key = { "ai_lang_${it.code}" }) { lang ->
                val isSelected = aiSubtitleSourceLang == lang.code
                PlayerPanelRow(
                    title = lang.label,
                    subtitle = if (lang == AiSubtitleSourceLang.AUTO) "Tự nhận diện qua tinylid" else "Mã: ${lang.code}",
                    titleEnd = if (isSelected) "Đang chọn" else null,
                    selected = isSelected,
                    onClick = {
                        aiLangPickerOpen = false
                        onEvent(PlayerEvent.OnStartAiVietnameseSubtitle(lang.code))
                    }
                )
            }
        }
        return
    }

    if (currentTarget != null) {
        val selectedVoiceId = selectedVoiceIdForTarget.orEmpty()
        val title = when (currentTarget) {
            VoicePickerTarget.PRIMARY -> "‹ Quay lại · Chọn giọng đọc"
            VoicePickerTarget.MALE -> "‹ Quay lại · Chọn giọng Nam"
            VoicePickerTarget.FEMALE -> "‹ Quay lại · Chọn giọng Nữ"
        }

        val closePicker: () -> Unit = {
            pendingRestoreFromPicker = true
            activePicker = null
        }

        val applySelectedVoice: (String) -> Unit = { voiceId ->
            when (currentTarget) {
                VoicePickerTarget.PRIMARY -> onEvent(PlayerEvent.OnSelectTtsPrimaryVoice(voiceId))
                VoicePickerTarget.MALE -> onEvent(PlayerEvent.OnSelectTtsMaleVoice(voiceId))
                VoicePickerTarget.FEMALE -> onEvent(PlayerEvent.OnSelectTtsFemaleVoice(voiceId))
            }
        }

        LazyColumn(
            state = pickerListState,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.sm),
            modifier = modifier
                .heightIn(max = 460.dp)
                .fillMaxWidth()
                .focusGroup()
        ) {
            item(key = "tts_picker_back") {
                PlayerPanelRow(
                    title = title,
                    subtitle = "Bấm 'Nghe thử' để nghe giọng mẫu",
                    selected = false,
                    onClick = closePicker,
                    focusRequester = pickerBackFocusRequester
                )
            }
            previewState.errorMessage?.let { errMsg ->
                item(key = "tts_preview_error") {
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = NuvioColors.Secondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            items(items = sortedPickerVoices, key = { "voice_${it.id}" }) { voice ->
                val isSelected = selectedVoiceId == voice.id
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        PlayerPanelRow(
                            title = voice.displayName,
                            subtitle = voice.regionLabel,
                            titleEnd = if (isSelected) "Đang chọn" else null,
                            selected = isSelected,
                            focusRequester = if (isSelected) pickerSelectedFocusRequester else null,
                            onClick = {
                                applySelectedVoice(voice.id)
                                closePicker()
                            }
                        )
                    }
                    TtsOverlayPreviewButton(
                        voiceId = voice.id,
                        previewState = previewState,
                        tvFocusMode = tvFocusMode,
                        onClick = {
                            TtsVoicePreviewPlayer.togglePreview(
                                context = context,
                                voiceId = voice.id,
                                speechSpeed = ttsSettings.speechSpeed
                            )
                        }
                    )
                }
            }
        }
        return
    }

    LazyColumn(
        state = mainListState,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.sm),
        modifier = modifier
            .heightIn(max = 460.dp)
            .fillMaxWidth()
            .focusGroup()
    ) {
        item(key = "tts_ai_subtitle_generator") {
            val subtitleText = when {
                !aiSubtitleError.isNullOrBlank() -> aiSubtitleError
                !aiSubtitleStatus.isNullOrBlank() -> aiSubtitleStatus
                else -> "Phim chưa có sub: tạo phụ đề Việt cuốn chiếu rồi đọc VieNeu"
            }
            PlayerPanelRow(
                title = if (aiSubtitleGenerating) "Hủy tạo phụ đề Việt AI" else "Tạo phụ đề Việt AI (TinyASR)",
                subtitle = subtitleText,
                titleEnd = if (aiSubtitleGenerating) "Đang tạo" else "Chọn ngôn ngữ ›",
                selected = aiSubtitleGenerating,
                onClick = {
                    if (aiSubtitleGenerating) {
                        onEvent(PlayerEvent.OnCancelAiVietnameseSubtitle)
                    } else {
                        aiLangPickerOpen = true
                    }
                }
            )
        }

        item(key = "tts_toggle_enable") {
            PlayerPanelRow(
                title = "Thuyết minh phụ đề",
                subtitle = when {
                    !ttsSettings.enabled -> "Tắt • Không bao giờ đọc thuyết minh"
                    ttsSuppressedByVietnameseAudio -> "Tự động tắt • Phim đã có âm thanh tiếng Việt"
                    !runtimeStatus.isNullOrBlank() -> runtimeStatus
                    else -> "Tự động • Tự đọc khi phim không có âm thanh tiếng Việt"
                },
                titleEnd = if (ttsSettings.enabled) "Tự động" else "Tắt",
                selected = ttsSettings.enabled,
                onClick = { onEvent(PlayerEvent.OnSetTtsEnabled(!ttsSettings.enabled)) },
                focusRequester = enableRowFocusRequester
            )
        }

        if (ttsSettings.enabled) {
            item(key = "tts_toggle_dual_voice") {
                PlayerPanelRow(
                    title = "Lồng tiếng 2 giọng (Nam / Nữ)",
                    subtitle = "Tự phân tích cao độ giọng gốc & thẻ [M]/[F]",
                    titleEnd = if (ttsSettings.dualVoiceEnabled) "2 giọng" else "1 giọng",
                    selected = ttsSettings.dualVoiceEnabled,
                    onClick = { onEvent(PlayerEvent.OnSetTtsDualVoiceEnabled(!ttsSettings.dualVoiceEnabled)) }
                )
            }

            if (!ttsSettings.dualVoiceEnabled) {
                val primary = TtsVoiceCatalog.findVoice(ttsSettings.primaryVoiceId)
                item(key = "tts_primary_voice") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PlayerPanelRow(
                                title = "Giọng đọc chính",
                                subtitle = primary.displayName,
                                titleEnd = "Chọn ›",
                                selected = false,
                                focusRequester = primaryRowFocusRequester,
                                onClick = { activePicker = VoicePickerTarget.PRIMARY }
                            )
                        }
                        TtsOverlayPreviewButton(
                            voiceId = primary.id,
                            previewState = previewState,
                            tvFocusMode = tvFocusMode,
                            onClick = {
                                TtsVoicePreviewPlayer.togglePreview(
                                    context = context,
                                    voiceId = primary.id,
                                    speechSpeed = ttsSettings.speechSpeed
                                )
                            }
                        )
                    }
                }
            } else {
                val male = TtsVoiceCatalog.findVoice(ttsSettings.maleVoiceId)
                val female = TtsVoiceCatalog.findVoice(ttsSettings.femaleVoiceId)
                item(key = "tts_male_voice") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PlayerPanelRow(
                                title = "Giọng Nam",
                                subtitle = male.displayName,
                                titleEnd = "Chọn ›",
                                selected = false,
                                focusRequester = maleRowFocusRequester,
                                onClick = { activePicker = VoicePickerTarget.MALE }
                            )
                        }
                        TtsOverlayPreviewButton(
                            voiceId = male.id,
                            previewState = previewState,
                            tvFocusMode = tvFocusMode,
                            onClick = {
                                TtsVoicePreviewPlayer.togglePreview(
                                    context = context,
                                    voiceId = male.id,
                                    speechSpeed = ttsSettings.speechSpeed
                                )
                            }
                        )
                    }
                }
                item(key = "tts_female_voice") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PlayerPanelRow(
                                title = "Giọng Nữ",
                                subtitle = female.displayName,
                                titleEnd = "Chọn ›",
                                selected = false,
                                focusRequester = femaleRowFocusRequester,
                                onClick = { activePicker = VoicePickerTarget.FEMALE }
                            )
                        }
                        TtsOverlayPreviewButton(
                            voiceId = female.id,
                            previewState = previewState,
                            tvFocusMode = tvFocusMode,
                            onClick = {
                                TtsVoicePreviewPlayer.togglePreview(
                                    context = context,
                                    voiceId = female.id,
                                    speechSpeed = ttsSettings.speechSpeed
                                )
                            }
                        )
                    }
                }
            }

            item(key = "tts_speed_stepper") {
                TtsValueStepperRow(
                    label = "Tốc độ đọc",
                    valueText = String.format(Locale.US, "%.2fx", ttsSettings.speechSpeed),
                    canDecrease = ttsSettings.speechSpeed > 0.72f,
                    canIncrease = ttsSettings.speechSpeed < 1.98f,
                    tvFocusMode = tvFocusMode,
                    onDecrease = {
                        val next = (((ttsSettings.speechSpeed - 0.05f) * 20).roundToInt() / 20f).coerceAtLeast(0.7f)
                        onEvent(PlayerEvent.OnSetTtsSpeechSpeed(next))
                    },
                    onIncrease = {
                        val next = (((ttsSettings.speechSpeed + 0.05f) * 20).roundToInt() / 20f).coerceAtMost(2.0f)
                        onEvent(PlayerEvent.OnSetTtsSpeechSpeed(next))
                    }
                )
            }

            item(key = "tts_voice_volume_stepper") {
                TtsValueStepperRow(
                    label = "Âm lượng giọng đọc",
                    valueText = "${ttsSettings.ttsVolumePercent}%",
                    canDecrease = ttsSettings.ttsVolumePercent > 0,
                    canIncrease = ttsSettings.ttsVolumePercent < 150,
                    tvFocusMode = tvFocusMode,
                    onDecrease = {
                        onEvent(PlayerEvent.OnSetTtsVolumePercent((ttsSettings.ttsVolumePercent - 10).coerceAtLeast(0)))
                    },
                    onIncrease = {
                        onEvent(PlayerEvent.OnSetTtsVolumePercent((ttsSettings.ttsVolumePercent + 10).coerceAtMost(150)))
                    }
                )
            }

            item(key = "tts_movie_volume_stepper") {
                TtsValueStepperRow(
                    label = "Âm lượng phim khi đọc",
                    valueText = "${ttsSettings.movieVolumePercent}%",
                    canDecrease = ttsSettings.movieVolumePercent > 0,
                    canIncrease = ttsSettings.movieVolumePercent < 100,
                    tvFocusMode = tvFocusMode,
                    onDecrease = {
                        onEvent(PlayerEvent.OnSetTtsMovieVolumePercent((ttsSettings.movieVolumePercent - 10).coerceAtLeast(0)))
                    },
                    onIncrease = {
                        onEvent(PlayerEvent.OnSetTtsMovieVolumePercent((ttsSettings.movieVolumePercent + 10).coerceAtMost(100)))
                    }
                )
            }

            item(key = "tts_expressive_voice") {
                PlayerPanelRow(
                    title = "Giọng biểu cảm & ấm tiếng",
                    subtitle = if (ttsSettings.expressiveVoiceEnabled) {
                        "Google Dịch: EQ ấm tiếng rạp & nhấn nhá theo dấu câu (! ? ...)"
                    } else {
                        "Giữ giọng đọc nguyên bản, không thêm EQ ấm tiếng hay ngữ điệu"
                    },
                    titleEnd = if (ttsSettings.expressiveVoiceEnabled) "Bật" else "Tắt",
                    selected = ttsSettings.expressiveVoiceEnabled,
                    onClick = { onEvent(PlayerEvent.OnSetTtsExpressiveVoiceEnabled(!ttsSettings.expressiveVoiceEnabled)) }
                )
            }

            item(key = "tts_hide_subtitles") {
                PlayerPanelRow(
                    title = "Ẩn phụ đề khi thuyết minh",
                    subtitle = "Giấu chữ hiển thị trên màn hình nhưng vẫn đọc bình thường",
                    titleEnd = if (ttsSettings.hideSubtitlesOnTts) "Bật" else "Tắt",
                    selected = ttsSettings.hideSubtitlesOnTts,
                    onClick = { onEvent(PlayerEvent.OnSetHideSubtitlesOnTts(!ttsSettings.hideSubtitlesOnTts)) }
                )
            }

            item(key = "tts_preserve_passthrough") {
                PlayerPanelRow(
                    title = "Giữ Passthrough âm thanh TV",
                    subtitle = if (ttsSettings.preserveTvPassthrough) {
                        "Giữ HDMI AC3/DTS/Atmos (không tự giảm tiếng phim & không tách Nam/Nữ)"
                    } else {
                        "Tắt Passthrough để giải mã PCM để giảm tiếng phim & tách giọng Nam/Nữ"
                    },
                    titleEnd = if (ttsSettings.preserveTvPassthrough) "Giữ HDMI" else "PCM Mix",
                    selected = ttsSettings.preserveTvPassthrough,
                    onClick = { onEvent(PlayerEvent.OnSetPreserveTvPassthrough(!ttsSettings.preserveTvPassthrough)) }
                )
            }
        }
    }
}

@Composable
private fun TtsValueStepperRow(
    label: String,
    valueText: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    tvFocusMode: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    val decreaseFocusRequester = remember { FocusRequester() }
    val increaseFocusRequester = remember { FocusRequester() }
    var decreaseFocused by remember { mutableStateOf(false) }
    var increaseFocused by remember { mutableStateOf(false) }

    // Keep TV focus inside the stepper if a boundary becomes disabled while focused.
    LaunchedEffect(canDecrease, canIncrease, tvFocusMode) {
        if (!tvFocusMode) return@LaunchedEffect
        if (!canDecrease && decreaseFocused && canIncrease) {
            increaseFocusRequester.requestFocusAfterFrames(1)
        } else if (!canIncrease && increaseFocused && canDecrease) {
            decreaseFocusRequester.requestFocusAfterFrames(1)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioColors.TextPrimary
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = NuvioColors.Secondary
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onDecrease,
                enabled = canDecrease,
                colors = IconButtonDefaults.colors(
                    containerColor = NuvioColors.BackgroundCard,
                    contentColor = NuvioColors.TextPrimary,
                    focusedContainerColor = Color.White,
                    focusedContentColor = Color.Black
                ),
                border = IconButtonDefaults.border(
                    focusedBorder = if (tvFocusMode) {
                        Border(border = BorderStroke(2.dp, Color.White), shape = CircleShape)
                    } else {
                        Border.None
                    }
                ),
                shape = IconButtonDefaults.shape(shape = CircleShape),
                modifier = Modifier
                    .size(34.dp)
                    .focusRequester(decreaseFocusRequester)
                    .nuvioV2Focus(decreaseFocused && tvFocusMode, CircleShape, stationary = true)
                    .onFocusChanged { decreaseFocused = it.isFocused }
            ) {
                Icon(Icons.Default.Remove, contentDescription = "Giảm $label", modifier = Modifier.size(16.dp))
            }
            IconButton(
                onClick = onIncrease,
                enabled = canIncrease,
                colors = IconButtonDefaults.colors(
                    containerColor = NuvioColors.BackgroundCard,
                    contentColor = NuvioColors.TextPrimary,
                    focusedContainerColor = Color.White,
                    focusedContentColor = Color.Black
                ),
                border = IconButtonDefaults.border(
                    focusedBorder = if (tvFocusMode) {
                        Border(border = BorderStroke(2.dp, Color.White), shape = CircleShape)
                    } else {
                        Border.None
                    }
                ),
                shape = IconButtonDefaults.shape(shape = CircleShape),
                modifier = Modifier
                    .size(34.dp)
                    .focusRequester(increaseFocusRequester)
                    .nuvioV2Focus(increaseFocused && tvFocusMode, CircleShape, stationary = true)
                    .onFocusChanged { increaseFocused = it.isFocused }
            ) {
                Icon(Icons.Default.Add, contentDescription = "Tăng $label", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun TtsOverlayPreviewButton(
    voiceId: String,
    previewState: TtsVoicePreviewState,
    tvFocusMode: Boolean,
    onClick: () -> Unit
) {
    val isActive = previewState.activeVoiceId == voiceId
    val isLoading = isActive && previewState.isLoading
    val isPlaying = isActive && previewState.isPlaying
    val label = when {
        isLoading -> "Đang tải"
        isPlaying -> "Dừng"
        else -> "Nghe thử"
    }
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Button(
        onClick = onClick,
        shape = ButtonDefaults.shape(shape = shape),
        colors = ButtonDefaults.colors(
            containerColor = if (isPlaying) NuvioColors.Secondary.copy(alpha = 0.30f) else Color.White.copy(alpha = 0.14f),
            contentColor = Color.White,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black
        ),
        border = ButtonDefaults.border(
            focusedBorder = if (tvFocusMode) {
                Border(border = BorderStroke(2.dp, Color.White), shape = shape)
            } else {
                Border.None
            }
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        modifier = Modifier
            .defaultMinSize(minWidth = 74.dp, minHeight = 36.dp)
            .nuvioV2Focus(isFocused && tvFocusMode, shape, stationary = true)
            .onFocusChanged { isFocused = it.isFocused }
    ) {
        Icon(
            imageVector = if (isPlaying) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = label,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
