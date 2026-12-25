@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.tts.SpeakerGender
import com.nuvio.tv.core.tts.TtsPreferencesStore
import com.nuvio.tv.core.tts.TtsVoiceCatalog
import com.nuvio.tv.core.tts.TtsVoicePreviewPlayer
import com.nuvio.tv.core.tts.TtsVoicePreviewState
import com.nuvio.tv.core.tts.VieNeuVpsTtsEngine
import kotlinx.coroutines.launch
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.tvhybrid.Button
import com.nuvio.tv.ui.v2.components.nuvioV2Focus
import java.util.Locale
import kotlin.math.roundToInt

private enum class PlaybackTtsVoiceTarget {
    PRIMARY,
    MALE,
    FEMALE
}

@Composable
internal fun PlaybackTtsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { TtsPreferencesStore(context) }
    val ttsSettings by prefs.state.collectAsState()
    val previewState by TtsVoicePreviewPlayer.state.collectAsState()
    var activeDialogTarget by remember { mutableStateOf<PlaybackTtsVoiceTarget?>(null) }
    var showVieNeuDialog by remember { mutableStateOf(false) }
    var advancedTtsExpanded by remember { mutableStateOf(false) }

    DisposableEffect(activeDialogTarget) {
        onDispose { TtsVoicePreviewPlayer.stop() }
    }

    DisposableEffect(Unit) {
        onDispose { TtsVoicePreviewPlayer.stop() }
    }

    SettingsSectionLabel(text = "Cài đặt thuyết minh")

    SettingsToggleRow(
        title = "Thuyết minh phụ đề (Tự động / Tắt)",
        subtitle = if (ttsSettings.enabled) {
            "Tự động • Đọc khi phim không có âm thanh tiếng Việt, phim có tiếng Việt sẽ tự tắt"
        } else {
            "Tắt • Không bao giờ đọc thuyết minh"
        },
        checked = ttsSettings.enabled,
        onToggle = { prefs.setEnabled(!ttsSettings.enabled) }
    )

    if (!ttsSettings.dualVoiceEnabled) {
        val primary = TtsVoiceCatalog.findVoice(ttsSettings.primaryVoiceId)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.weight(1f)) {
                SettingsActionRow(
                    title = "Giọng đọc chính",
                    subtitle = primary.regionLabel,
                    value = primary.displayName,
                    onClick = { activeDialogTarget = PlaybackTtsVoiceTarget.PRIMARY }
                )
            }
            SettingsTtsPreviewButton(
                voiceId = primary.id,
                previewState = previewState,
                onClick = {
                    TtsVoicePreviewPlayer.togglePreview(
                        context = context,
                        voiceId = primary.id,
                        speechSpeed = ttsSettings.speechSpeed
                    )
                }
            )
        }
    } else {
        val male = TtsVoiceCatalog.findVoice(ttsSettings.maleVoiceId)
        val female = TtsVoiceCatalog.findVoice(ttsSettings.femaleVoiceId)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.weight(1f)) {
                SettingsActionRow(
                    title = "Giọng Nam",
                    subtitle = male.regionLabel,
                    value = male.displayName,
                    onClick = { activeDialogTarget = PlaybackTtsVoiceTarget.MALE }
                )
            }
            SettingsTtsPreviewButton(
                voiceId = male.id,
                previewState = previewState,
                onClick = {
                    TtsVoicePreviewPlayer.togglePreview(
                        context = context,
                        voiceId = male.id,
                        speechSpeed = ttsSettings.speechSpeed
                    )
                }
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.weight(1f)) {
                SettingsActionRow(
                    title = "Giọng Nữ",
                    subtitle = female.regionLabel,
                    value = female.displayName,
                    onClick = { activeDialogTarget = PlaybackTtsVoiceTarget.FEMALE }
                )
            }
            SettingsTtsPreviewButton(
                voiceId = female.id,
                previewState = previewState,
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

    SliderSettingsItem(
        title = "Tốc độ đọc",
        value = (ttsSettings.speechSpeed * 100f).roundToInt(),
        valueText = String.format(Locale.US, "%.2fx", ttsSettings.speechSpeed),
        minValue = 70,
        maxValue = 200,
        step = 5,
        onValueChange = { percent -> prefs.setSpeechSpeed(percent / 100f) }
    )

    SliderSettingsItem(
        title = "Âm lượng giọng đọc",
        subtitle = "Trên 100% sẽ khuếch đại thêm bằng LoudnessEnhancer",
        value = ttsSettings.ttsVolumePercent,
        valueText = "${ttsSettings.ttsVolumePercent}%",
        minValue = 0,
        maxValue = 150,
        step = 10,
        onValueChange = { percent -> prefs.setTtsVolumePercent(percent) }
    )

    SliderSettingsItem(
        title = "Âm lượng phim khi đọc",
        subtitle = "Tự giảm êm tiếng phim khi đọc và hồi phục khi ngắt câu",
        value = ttsSettings.movieVolumePercent,
        valueText = "${ttsSettings.movieVolumePercent}%",
        minValue = 0,
        maxValue = 100,
        step = 10,
        onValueChange = { percent -> prefs.setMovieVolumePercent(percent) }
    )

    SettingsSectionLabel(text = "Hiển thị & Âm thanh TV")

    SettingsToggleRow(
        title = "Giọng biểu cảm & ấm tiếng (Google Dịch)",
        subtitle = if (ttsSettings.expressiveVoiceEnabled) {
            "Lọc ấm tiếng rạp (EQ) & nhấn nhá nhẹ tốc độ, cao độ, âm lượng theo dấu câu (! ? ...)"
        } else {
            "Đọc nguyên bản không thêm EQ ấm tiếng và không đổi ngữ điệu theo câu"
        },
        checked = ttsSettings.expressiveVoiceEnabled,
        onToggle = { prefs.setExpressiveVoiceEnabled(!ttsSettings.expressiveVoiceEnabled) }
    )

    SettingsToggleRow(
        title = "Ẩn phụ đề hiển thị khi thuyết minh",
        subtitle = "Mặc định bật: ẩn chữ phụ đề khi đang thuyết minh, vẫn hiện bình thường khi không đọc",
        checked = ttsSettings.hideSubtitlesOnTts,
        onToggle = { prefs.setHideSubtitlesOnTts(!ttsSettings.hideSubtitlesOnTts) }
    )

    SettingsCollapsibleSection(
        title = "Cài đặt giọng đọc nâng cao",
        description = "Máy chủ VieNeu VPS, 2 giọng Nam/Nữ & giữ HDMI Passthrough",
        expanded = advancedTtsExpanded,
        onToggle = { advancedTtsExpanded = !advancedTtsExpanded }
    ) {
        val keyStatus = if (ttsSettings.vieNeuApiKey.isNotBlank()) "Đã cấu hình API Key" else "Chưa nhập API Key"
        SettingsActionRow(
            title = "Máy chủ VieNeu VPS (48 kHz WAV)",
            subtitle = "${ttsSettings.vieNeuServerUrl.ifBlank { "Chưa nhập URL" }} • $keyStatus",
            value = "Cấu hình",
            onClick = { showVieNeuDialog = true }
        )
        SettingsToggleRow(
            title = "Lồng tiếng 2 giọng (Nam / Nữ)",
            subtitle = "Tự phân tích cao độ giọng gốc trong phim & thẻ [M]/[F]",
            checked = ttsSettings.dualVoiceEnabled,
            onToggle = { prefs.setDualVoiceEnabled(!ttsSettings.dualVoiceEnabled) }
        )
        SettingsToggleRow(
            title = "Giữ Passthrough âm thanh TV",
            subtitle = if (ttsSettings.preserveTvPassthrough) {
                "Giữ nguyên HDMI AC3/DTS/Atmos ra AVR/Soundbar (không giảm tiếng phim & không tách Nam/Nữ)"
            } else {
                "Tắt Passthrough để giải mã PCM: vừa giảm tiếng phim vừa tách giọng Nam/Nữ chính xác"
            },
            checked = ttsSettings.preserveTvPassthrough,
            onToggle = { prefs.setPreserveTvPassthrough(!ttsSettings.preserveTvPassthrough) }
        )
    }

    if (showVieNeuDialog) {
        val scope = rememberCoroutineScope()
        var urlDraft by remember(ttsSettings.vieNeuServerUrl) { mutableStateOf(ttsSettings.vieNeuServerUrl) }
        var keyDraft by remember(ttsSettings.vieNeuApiKey) { mutableStateOf(ttsSettings.vieNeuApiKey) }
        var testStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        var isTesting by remember { mutableStateOf(false) }
        val inputShape = RoundedCornerShape(10.dp)

        NuvioDialog(
            onDismiss = { showVieNeuDialog = false },
            title = "Cấu hình VieNeu VPS",
            subtitle = "Giọng AI tiếng Việt 48 kHz WAV qua VPS cá nhân",
            width = 620.dp
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Địa chỉ server (HTTPS URL)",
                    style = MaterialTheme.typography.labelMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
                BasicTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NuvioTheme.colors.BackgroundCard, inputShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                )
                Text(
                    text = "API Key (Bearer token)",
                    style = MaterialTheme.typography.labelMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
                BasicTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NuvioTheme.colors.BackgroundCard, inputShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                )
                testStatus?.let { (ok, msg) ->
                    SettingsNote(
                        text = msg,
                        tone = if (ok) SettingsNoteTone.Info else SettingsNoteTone.Warning
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
                            if (isTesting) return@Button
                            isTesting = true
                            testStatus = null
                            scope.launch {
                                val res = VieNeuVpsTtsEngine(context).checkHealth(urlDraft, keyDraft)
                                testStatus = res
                                isTesting = false
                            }
                        },
                        enabled = !isTesting,
                        shape = ButtonDefaults.shape(shape = inputShape),
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioTheme.colors.BackgroundCard,
                            contentColor = NuvioTheme.colors.TextPrimary,
                            focusedContainerColor = Color.White,
                            focusedContentColor = Color.Black
                        )
                    ) {
                        Text(if (isTesting) "Đang kiểm tra..." else "Kiểm tra kết nối")
                    }
                    Button(
                        onClick = {
                            prefs.setVieNeuServerUrl(urlDraft)
                            prefs.setVieNeuApiKey(keyDraft)
                            showVieNeuDialog = false
                        },
                        shape = ButtonDefaults.shape(shape = inputShape),
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioTheme.colors.Secondary.copy(alpha = 0.85f),
                            contentColor = Color.White,
                            focusedContainerColor = Color.White,
                            focusedContentColor = Color.Black
                        )
                    ) {
                        Text("Lưu")
                    }
                    Button(
                        onClick = { showVieNeuDialog = false },
                        shape = ButtonDefaults.shape(shape = inputShape),
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioTheme.colors.BackgroundCard,
                            contentColor = NuvioTheme.colors.TextPrimary,
                            focusedContainerColor = Color.White,
                            focusedContentColor = Color.Black
                        )
                    ) {
                        Text("Đóng")
                    }
                }
            }
        }
    }

    activeDialogTarget?.let { target ->
        val dialogTitle = when (target) {
            PlaybackTtsVoiceTarget.PRIMARY -> "Chọn giọng đọc chính"
            PlaybackTtsVoiceTarget.MALE -> "Chọn giọng Nam"
            PlaybackTtsVoiceTarget.FEMALE -> "Chọn giọng Nữ"
        }
        val selectedVoiceId = when (target) {
            PlaybackTtsVoiceTarget.PRIMARY -> ttsSettings.primaryVoiceId
            PlaybackTtsVoiceTarget.MALE -> ttsSettings.maleVoiceId
            PlaybackTtsVoiceTarget.FEMALE -> ttsSettings.femaleVoiceId
        }
        val voicesList = remember(target) {
            when (target) {
                PlaybackTtsVoiceTarget.MALE -> TtsVoiceCatalog.voices.sortedByDescending {
                    it.gender == SpeakerGender.MALE
                }
                PlaybackTtsVoiceTarget.FEMALE -> TtsVoiceCatalog.voices.sortedByDescending {
                    it.gender == SpeakerGender.FEMALE
                }
                PlaybackTtsVoiceTarget.PRIMARY -> TtsVoiceCatalog.voices
            }
        }
        val tvFocusMode = com.nuvio.tv.ui.monolith.isTvFocusMode()
        val selectedIndex = remember(voicesList, selectedVoiceId) {
            voicesList.indexOfFirst { it.id == selectedVoiceId }.coerceAtLeast(0)
        }
        val dialogListState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
        val dialogFocusRequester = remember(target) { FocusRequester() }

        LaunchedEffect(target, tvFocusMode) {
            if (!tvFocusMode) return@LaunchedEffect
            dialogListState.scrollToItem(selectedIndex)
            dialogFocusRequester.requestFocusAfterFrames()
        }

        NuvioDialog(
            onDismiss = { activeDialogTarget = null },
            title = dialogTitle,
            subtitle = "Bấm 'Nghe thử' để nghe giọng mẫu • Chạm vào dòng giọng để chọn",
            width = 680.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                previewState.errorMessage?.let { errMsg ->
                    SettingsNote(text = errMsg, tone = SettingsNoteTone.Warning)
                }
                LazyColumn(
                    state = dialogListState,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                ) {
                    items(items = voicesList, key = { it.id }) { voice ->
                        val isInitialFocus = voicesList.getOrNull(selectedIndex)?.id == voice.id
                        val valueBadge = if (selectedVoiceId == voice.id) "Đang dùng" else "Chọn"
                        val applyTargetVoice: () -> Unit = {
                            when (target) {
                                PlaybackTtsVoiceTarget.PRIMARY -> prefs.setPrimaryVoiceId(voice.id)
                                PlaybackTtsVoiceTarget.MALE -> prefs.setMaleVoiceId(voice.id)
                                PlaybackTtsVoiceTarget.FEMALE -> prefs.setFemaleVoiceId(voice.id)
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                SettingsActionRow(
                                    title = voice.displayName,
                                    subtitle = voice.regionLabel,
                                    value = valueBadge,
                                    jumpAnchor = false,
                                    modifier = if (isInitialFocus) Modifier.focusRequester(dialogFocusRequester) else Modifier,
                                    onClick = {
                                        applyTargetVoice()
                                        activeDialogTarget = null
                                    }
                                )
                            }
                            SettingsTtsPreviewButton(
                                voiceId = voice.id,
                                previewState = previewState,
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
            }
        }
    }
}

@Composable
private fun SettingsTtsPreviewButton(
    voiceId: String,
    previewState: TtsVoicePreviewState,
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
    val tvFocusMode = com.nuvio.tv.ui.monolith.isTvFocusMode()
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Button(
        onClick = onClick,
        shape = ButtonDefaults.shape(shape = shape),
        colors = ButtonDefaults.colors(
            containerColor = if (isPlaying) NuvioTheme.colors.Secondary.copy(alpha = 0.28f) else NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextPrimary,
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
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        modifier = Modifier
            .defaultMinSize(minWidth = 86.dp, minHeight = 42.dp)
            .nuvioV2Focus(isFocused && tvFocusMode, shape, stationary = true)
            .onFocusChanged { isFocused = it.isFocused }
    ) {
        Icon(
            imageVector = if (isPlaying) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = label,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
