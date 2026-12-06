@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.DisplayCapabilities
import com.nuvio.tv.core.player.amlfel.AmlDvOutput
import com.nuvio.tv.core.player.amlfel.AmlFelSupport
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.HdrToneMapMethod
import com.nuvio.tv.data.local.HdrToneMapScope
import com.nuvio.tv.data.local.MpvHardwareDecodeMode
import com.nuvio.tv.data.local.MpvDirectDecodeMode
import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PlaybackVideoSection(
    settings: PlayerSettings,
    transparentLetterbox: Boolean,
    onUpdate: PlaybackSettingsUpdate,
    onOpenDialog: (PlaybackDialog) -> Unit
) {
    val enabled = settings.playerPreference != PlayerPreference.EXTERNAL

    SettingsToggleRow(
        title = stringResource(R.string.playback_dim_hdr_overlays),
        subtitle = stringResource(R.string.playback_dim_hdr_overlays_sub),
        checked = settings.dimHdrOverlays,
        onToggle = { onUpdate { setDimHdrOverlays(!settings.dimHdrOverlays) } },
        enabled = enabled
    )
    if (settings.dimHdrOverlays) {
        SettingsActionRow(
            title = stringResource(R.string.playback_hdr_overlay_brightness),
            subtitle = stringResource(R.string.playback_hdr_overlay_brightness_sub),
            value = hdrOverlayBrightnessLabel(settings.hdrOverlayBrightnessPercent),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.HDR_OVERLAY_BRIGHTNESS) }
        )
    }

    SettingsSectionLabel(text = stringResource(R.string.playback_hdr_tonemap_section))
    if (settings.usesExoPlayerEngine) {
        SettingsToggleRow(
            title = stringResource(R.string.playback_hdr10_to_dv81),
            subtitle = stringResource(R.string.playback_hdr10_to_dv81_sub),
            checked = settings.hdr10ToDv81Enabled,
            onToggle = { onUpdate { setHdr10ToDv81Enabled(!settings.hdr10ToDv81Enabled) } },
            enabled = enabled
        )
        if (settings.hdr10ToDv81Enabled) {
            SettingsActionRow(
                title = stringResource(R.string.playback_hdr10_to_dv81_peak),
                subtitle = stringResource(R.string.playback_hdr10_to_dv81_peak_sub),
                value = hdr10ToDv81PeakLabel(settings.hdr10ToDv81PeakNits),
                enabled = enabled,
                onClick = { onOpenDialog(PlaybackDialog.HDR10_TO_DV81_PEAK) }
            )
        }
    }
    SettingsActionRow(
        title = stringResource(R.string.playback_hdr_tonemap_method),
        subtitle = stringResource(R.string.playback_hdr_tonemap_method_sub),
        value = hdrToneMapMethodLabel(settings.hdrToneMapMethod),
        enabled = enabled,
        onClick = { onOpenDialog(PlaybackDialog.HDR_TONE_MAP_METHOD) }
    )
    if (settings.hdrToneMapMethod != HdrToneMapMethod.OFF) {
        SettingsActionRow(
            title = stringResource(R.string.playback_hdr_tonemap_scope),
            subtitle = stringResource(R.string.playback_hdr_tonemap_scope_sub),
            value = hdrToneMapScopeLabel(settings.hdrToneMapScope),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.HDR_TONE_MAP_SCOPE) }
        )
        SettingsActionRow(
            title = stringResource(R.string.playback_hdr_tonemap_param),
            subtitle = stringResource(R.string.playback_hdr_tonemap_param_sub),
            value = hdrToneMapParamLabel(settings.hdrToneMapParam),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.HDR_TONE_MAP_PARAM) }
        )
        SettingsActionRow(
            title = stringResource(R.string.playback_hdr_tonemap_target_peak),
            subtitle = stringResource(R.string.playback_hdr_tonemap_target_peak_sub),
            value = hdrToneMapTargetPeakLabel(settings.hdrToneMapTargetPeakNits),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.HDR_TONE_MAP_TARGET_PEAK) }
        )
        if (settings.usesExoPlayerEngine) {
            SettingsToggleRow(
                title = stringResource(R.string.playback_hdr_tonemap_fast_1080p),
                subtitle = stringResource(R.string.playback_hdr_tonemap_fast_1080p_sub),
                checked = settings.hdrToneMapFast1080p,
                onToggle = { onUpdate { setHdrToneMapFast1080p(!settings.hdrToneMapFast1080p) } },
                enabled = enabled
            )
        }
        if (settings.usesMpvEngine) {
            SettingsToggleRow(
                title = stringResource(R.string.playback_hdr_tonemap_dynamic_peak),
                subtitle = stringResource(R.string.playback_hdr_tonemap_dynamic_peak_sub),
                checked = settings.hdrToneMapDynamicPeak,
                onToggle = { onUpdate { setHdrToneMapDynamicPeak(!settings.hdrToneMapDynamicPeak) } },
                enabled = enabled
            )
        }
    }

    if (com.nuvio.tv.ui.monolith.isTvFormFactor()) {
        val displayCapabilities = rememberDisplayCapabilities()
        val frameRateFocusRequester = remember { FocusRequester() }
        val resolutionSwitchingSupported = !displayCapabilities.apiSupported ||
            displayCapabilities.supportsResolutionSwitching
        val showAfrWarning = (settings.frameRateMatchingMode != FrameRateMatchingMode.OFF &&
            displayCapabilities.apiSupported &&
            !displayCapabilities.supportsFrameRateSwitching) ||
            (settings.resolutionMatchingEnabled && !resolutionSwitchingSupported)

        SettingsSectionLabel(text = stringResource(R.string.playback_auto_frame_rate))
        SettingsActionRow(
            title = stringResource(R.string.playback_afr_mode),
            subtitle = null,
            value = frameRateMatchingLabel(settings.frameRateMatchingMode),
            titleTrailingIcon = if (showAfrWarning) Icons.Default.Warning else null,
            titleTrailingIconTint = NuvioTheme.colors.Warning,
            enabled = enabled,
            modifier = Modifier.focusRequester(frameRateFocusRequester),
            onClick = { onOpenDialog(PlaybackDialog.FRAME_RATE_MATCHING) }
        )
        SettingsToggleRow(
            title = stringResource(R.string.playback_resolution_matching),
            subtitle = stringResource(
                if (resolutionSwitchingSupported) R.string.playback_resolution_matching_sub
                else R.string.playback_resolution_matching_unsupported_sub
            ),
            checked = settings.resolutionMatchingEnabled,
            onToggle = { onUpdate { setResolutionMatchingEnabled(!settings.resolutionMatchingEnabled) } },
            titleTrailingIcon = if (settings.resolutionMatchingEnabled && !resolutionSwitchingSupported) {
                Icons.Default.Warning
            } else {
                null
            },
            titleTrailingIconTint = NuvioTheme.colors.Warning,
            enabled = enabled
        )
        if (settings.frameRateMatchingMode != FrameRateMatchingMode.OFF && displayCapabilities.offersSeamlessRates) {
            SettingsToggleRow(
                title = stringResource(R.string.playback_afr_seamless_switch),
                subtitle = stringResource(R.string.playback_afr_seamless_switch_sub),
                checked = settings.afrAllowSeamlessSwitch,
                onToggle = { onUpdate { setAfrAllowSeamlessSwitch(!settings.afrAllowSeamlessSwitch) } },
                enabled = enabled
            )
        }
        if (settings.frameRateMatchingMode != FrameRateMatchingMode.OFF) {
            SettingsActionRow(
                title = stringResource(R.string.playback_afr_settle_delay),
                subtitle = stringResource(R.string.playback_afr_settle_delay_sub),
                value = afrSettleDelayLabel(settings.afrSettleDelaySeconds),
                enabled = enabled,
                onClick = { onOpenDialog(PlaybackDialog.AFR_SETTLE_DELAY) }
            )
            SettingsToggleRow(
                title = stringResource(R.string.playback_afr_allow_low_rates),
                subtitle = stringResource(R.string.playback_afr_allow_low_rates_sub),
                checked = settings.afrAllowLowRates,
                onToggle = { onUpdate { setAfrAllowLowRates(!settings.afrAllowLowRates) } },
                enabled = enabled
            )
        }
        AfrCapabilityWarningCard(
            snapshot = displayCapabilities,
            afrModeOn = settings.frameRateMatchingMode != FrameRateMatchingMode.OFF,
            resolutionMatchingOn = settings.resolutionMatchingEnabled,
            onDisableAll = { onUpdate { disableAfrAndResolution() } },
            onDisableAfrOnly = { onUpdate { setFrameRateMatchingMode(FrameRateMatchingMode.OFF) } },
            onDisableResolutionOnly = { onUpdate { setResolutionMatchingEnabled(false) } },
            focusAfterDisable = frameRateFocusRequester
        )
    }

    if (settings.usesExoPlayerEngine) {
        val dv81Conversion = settings.dv7HandlingMode == Dv7HandlingMode.DV81_LIBDOVI
        SettingsSectionLabel(text = stringResource(R.string.playback_dv_hdr_label))
        SettingsActionRow(
            title = stringResource(R.string.dv7_handling_title),
            subtitle = null,
            value = dv7HandlingModeLabel(dv7ModeShown(settings.dv7HandlingMode, rememberNativeFelUsable())),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.DV7_HANDLING_MODE) }
        )
        if (rememberDvOutputRowShown()) {
            SettingsActionRow(
                title = stringResource(R.string.dv_output_title),
                subtitle = stringResource(R.string.dv_output_sub),
                value = stringResource(if (settings.dvOutputBoxHdr10) R.string.dv_output_box else R.string.dv_output_tv_short),
                enabled = enabled,
                onClick = { onOpenDialog(PlaybackDialog.DV_OUTPUT) }
            )
        }
        if (dv81Conversion) {
            SettingsToggleRow(
                title = stringResource(R.string.audio_dv5_to_dv81_title),
                subtitle = stringResource(R.string.audio_dv5_to_dv81_sub),
                checked = settings.dv5ToDv81Enabled,
                onToggle = { onUpdate { setDv5ToDv81Enabled(!settings.dv5ToDv81Enabled) } },
                enabled = enabled
            )
        }
        SettingsToggleRow(
            title = stringResource(R.string.audio_strip_hdr10plus_title),
            subtitle = stringResource(R.string.audio_strip_hdr10plus_sub),
            checked = settings.stripHdr10PlusSei,
            onToggle = { onUpdate { setStripHdr10PlusSei(!settings.stripHdr10PlusSei) } },
            enabled = enabled
        )
        SettingsToggleRow(
            title = stringResource(R.string.audio_inject_hdr10_sei_title),
            subtitle = stringResource(R.string.audio_inject_hdr10_sei_sub),
            checked = settings.injectHdr10MetadataOnStrip,
            onToggle = { onUpdate { setInjectHdr10MetadataOnStrip(!settings.injectHdr10MetadataOnStrip) } },
            enabled = enabled && (
                settings.dv7HandlingMode == Dv7HandlingMode.STRIP_DV ||
                    settings.dv7HandlingMode == Dv7HandlingMode.HDR10_BASE_LAYER
                )
        )
        SettingsToggleRow(
            title = stringResource(R.string.playback_true_black_letterbox),
            subtitle = stringResource(R.string.playback_true_black_letterbox_sub),
            checked = transparentLetterbox,
            onToggle = { onUpdate { setTransparentLetterbox(!transparentLetterbox) } },
            enabled = enabled
        )

    }

    if (settings.usesMpvEngine) {
        SettingsSectionLabel(text = stringResource(R.string.playback_mpv_decoding_label))
        SettingsActionRow(
            title = stringResource(R.string.audio_mpv_hwdec_title),
            subtitle = null,
            value = mpvHardwareDecodeModeLabel(settings.mpvHardwareDecodeMode),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.MPV_HARDWARE_DECODE_MODE) }
        )
        SettingsActionRow(
            title = stringResource(R.string.mpv_direct_decode_title),
            subtitle = stringResource(R.string.mpv_direct_decode_subtitle),
            value = mpvDirectDecodeModeLabel(settings.mpvDirectDecodeMode),
            enabled = enabled,
            onClick = { onOpenDialog(PlaybackDialog.MPV_DIRECT_DECODE_MODE) }
        )
        SettingsToggleRow(
            title = stringResource(R.string.audio_mpv_hi10p_gnext_sw_title),
            subtitle = stringResource(R.string.audio_mpv_hi10p_gnext_sw_subtitle),
            checked = settings.mpvHi10pGnextSoftwareFallbackEnabled,
            onToggle = {
                onUpdate { setMpvHi10pGnextSoftwareFallbackEnabled(!settings.mpvHi10pGnextSoftwareFallbackEnabled) }
            },
            enabled = enabled
        )
    }
}

@Composable
private fun rememberDisplayCapabilities(): DisplayCapabilities.Snapshot {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var snapshot by remember { mutableStateOf(DisplayCapabilities.Snapshot.Unknown) }
    LaunchedEffect(activity) {
        if (activity != null) {
            snapshot = DisplayCapabilities.detect(activity)
            DisplayCapabilities.logSummary(snapshot)
        } else {
            android.util.Log.w("DisplayCapabilities", "Settings: could not resolve host Activity from LocalContext")
        }
    }
    return snapshot
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Native FEL only works on the AM9 FEL kernel. Elsewhere a saved choice plays as Auto, so it shows as Auto and stays saved. */
internal fun dv7ModeShown(saved: Dv7HandlingMode, nativeFelUsable: Boolean?): Dv7HandlingMode =
    if (saved == Dv7HandlingMode.NATIVE_FEL && nativeFelUsable == false) Dv7HandlingMode.AUTO else saved

internal fun dv7ModeChoices(nativeFelUsable: Boolean?): List<Dv7HandlingMode> =
    Dv7HandlingMode.entries.filter { it != Dv7HandlingMode.NATIVE_FEL || nativeFelUsable == true }

@Composable
private fun rememberDvOutputRowShown(): Boolean {
    val context = LocalContext.current
    val available by produceState(initialValue = AmlDvOutput.availableCached()) {
        if (value == null) value = withContext(Dispatchers.IO) { AmlDvOutput.isAvailable() }
    }
    val tvTakesDv by produceState<Boolean?>(initialValue = null, available) {
        if (available == true) value = withContext(Dispatchers.IO) { AmlDvOutput.tvTakesDolbyVision(context) }
    }
    return AmlDvOutput.rowShown(available, tvTakesDv)
}

@Composable
private fun rememberNativeFelUsable(): Boolean? {
    val usable by produceState(initialValue = AmlFelSupport.nativeFelUsableCached()) {
        if (value == null) value = withContext(Dispatchers.IO) { AmlFelSupport.nativeFelUsableOnce() }
    }
    return usable
}

@Composable
private fun frameRateMatchingLabel(mode: FrameRateMatchingMode): String = when (mode) {
    FrameRateMatchingMode.OFF -> stringResource(R.string.playback_afr_off)
    FrameRateMatchingMode.START -> stringResource(R.string.playback_afr_on_start)
    FrameRateMatchingMode.START_STOP -> stringResource(R.string.playback_afr_on_start_stop)
}

@Composable
private fun dv7HandlingModeLabel(mode: Dv7HandlingMode): String = when (mode) {
    Dv7HandlingMode.AUTO -> stringResource(R.string.dv7_mode_auto)
    Dv7HandlingMode.HDR10_BASE_LAYER -> stringResource(R.string.dv7_mode_hdr10_base_layer)
    Dv7HandlingMode.DV81_LIBDOVI -> stringResource(R.string.dv7_mode_dv81_libdovi)
    Dv7HandlingMode.STRIP_DV -> stringResource(R.string.dv7_mode_strip_dv)
    Dv7HandlingMode.OFF -> stringResource(R.string.dv7_mode_off)
    Dv7HandlingMode.NATIVE_FEL -> stringResource(R.string.dv7_mode_native_fel)
}

@Composable
private fun mpvHardwareDecodeModeLabel(mode: MpvHardwareDecodeMode): String = when (mode) {
    MpvHardwareDecodeMode.LEGACY_DIRECT_COPY -> stringResource(R.string.audio_mpv_hwdec_legacy_direct_copy)
    MpvHardwareDecodeMode.AUTO_SAFE -> stringResource(R.string.audio_mpv_hwdec_auto_safe)
    MpvHardwareDecodeMode.HARDWARE_COPY -> stringResource(R.string.audio_mpv_hwdec_hardware_copy)
    MpvHardwareDecodeMode.HARDWARE_DIRECT -> stringResource(R.string.audio_mpv_hwdec_hardware_direct)
    MpvHardwareDecodeMode.DISABLED -> stringResource(R.string.audio_mpv_hwdec_disabled)
}

@Composable
private fun mpvDirectDecodeModeLabel(mode: MpvDirectDecodeMode): String = when (mode) {
    MpvDirectDecodeMode.AUTOMATIC -> stringResource(R.string.mpv_direct_decode_automatic)
    MpvDirectDecodeMode.ALWAYS -> stringResource(R.string.mpv_direct_decode_always)
    MpvDirectDecodeMode.OFF -> stringResource(R.string.mpv_direct_decode_off)
}

@Composable
private fun AfrCapabilityWarningCard(
    snapshot: DisplayCapabilities.Snapshot,
    afrModeOn: Boolean,
    resolutionMatchingOn: Boolean,
    onDisableAll: () -> Unit,
    onDisableAfrOnly: () -> Unit,
    onDisableResolutionOnly: () -> Unit,
    focusAfterDisable: FocusRequester
) {
    if (!snapshot.apiSupported) return

    val afrProblem = afrModeOn && !snapshot.supportsFrameRateSwitching
    val resProblem = resolutionMatchingOn && !snapshot.supportsResolutionSwitching
    if (!afrProblem && !resProblem) return

    val bodyRes = when {
        afrProblem && resProblem -> R.string.playback_afr_capability_both_problem_body
        afrProblem -> R.string.playback_afr_capability_only_afr_unsupported_body
        else -> R.string.playback_afr_capability_only_res_unsupported_body
    }
    val buttonRes = when {
        afrProblem && resProblem -> R.string.playback_afr_capability_disable_both_button
        afrProblem -> R.string.playback_afr_capability_disable_button
        else -> R.string.playback_afr_capability_disable_resolution_button
    }
    val onDisable: () -> Unit = when {
        afrProblem && resProblem -> onDisableAll
        afrProblem -> onDisableAfrOnly
        else -> onDisableResolutionOnly
    }
    val warningTone = NuvioTheme.colors.Warning

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(SettingsSecondaryCardRadius))
            .background(NuvioTheme.colors.BackgroundCard)
            .border(
                width = NuvioTheme.spacing.hairline,
                color = warningTone.copy(alpha = 0.55f),
                shape = RoundedCornerShape(SettingsSecondaryCardRadius)
            )
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = warningTone,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.playback_afr_capability_unsupported_title),
                style = MaterialTheme.typography.titleSmall,
                color = NuvioTheme.colors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(bodyRes),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary
        )
        Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
        SettingsActionRow(
            title = stringResource(buttonRes),
            subtitle = null,
            onClick = {
                runCatching { focusAfterDisable.requestFocus() }
                onDisable()
            }
        )
    }
}

@Composable
internal fun VideoSettingsDialogs(
    dialog: PlaybackDialog?,
    settings: PlayerSettings,
    onUpdate: PlaybackSettingsUpdate,
    onDismiss: () -> Unit
) {
    when (dialog) {
        PlaybackDialog.FRAME_RATE_MATCHING -> FrameRateMatchingDialog(
            selectedMode = settings.frameRateMatchingMode,
            onModeSelected = { mode ->
                onUpdate { setFrameRateMatchingMode(mode) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR_OVERLAY_BRIGHTNESS -> HdrOverlayBrightnessDialog(
            selectedPercent = settings.hdrOverlayBrightnessPercent,
            onSelected = { percent ->
                onUpdate { setHdrOverlayBrightnessPercent(percent) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR_TONE_MAP_METHOD -> HdrToneMapMethodDialog(
            selectedMethod = settings.hdrToneMapMethod,
            onMethodSelected = { method ->
                onUpdate { setHdrToneMapMethod(method) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR_TONE_MAP_SCOPE -> HdrToneMapScopeDialog(
            selectedScope = settings.hdrToneMapScope,
            onScopeSelected = { scope ->
                onUpdate { setHdrToneMapScope(scope) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR_TONE_MAP_PARAM -> HdrToneMapParamDialog(
            selectedParam = settings.hdrToneMapParam,
            onParamSelected = { param ->
                onUpdate { setHdrToneMapParam(param) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR_TONE_MAP_TARGET_PEAK -> HdrToneMapTargetPeakDialog(
            selectedPeakNits = settings.hdrToneMapTargetPeakNits,
            onPeakSelected = { peak ->
                onUpdate { setHdrToneMapTargetPeakNits(peak) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.HDR10_TO_DV81_PEAK -> Hdr10ToDv81PeakDialog(
            selectedPeakNits = settings.hdr10ToDv81PeakNits,
            onPeakSelected = { peak ->
                onUpdate { setHdr10ToDv81PeakNits(peak) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.AFR_SETTLE_DELAY -> AfrSettleDelayDialog(
            selectedSeconds = settings.afrSettleDelaySeconds,
            onSelected = { seconds ->
                onUpdate { setAfrSettleDelaySeconds(seconds) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.DV7_HANDLING_MODE -> Dv7HandlingModeDialog(
            selectedMode = settings.dv7HandlingMode,
            nativeFelUsable = rememberNativeFelUsable(),
            onModeSelected = { mode ->
                onUpdate { setDv7HandlingMode(mode) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.DV_OUTPUT -> DvOutputDialog(
            boxHdr10 = settings.dvOutputBoxHdr10,
            onSelected = { box ->
                onUpdate { setDvOutputBoxHdr10(box) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.MPV_HARDWARE_DECODE_MODE -> MpvHardwareDecodeModeDialog(
            selectedMode = settings.mpvHardwareDecodeMode,
            onModeSelected = { mode ->
                onUpdate { setMpvHardwareDecodeMode(mode) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        PlaybackDialog.MPV_DIRECT_DECODE_MODE -> MpvDirectDecodeModeDialog(
            selectedMode = settings.mpvDirectDecodeMode,
            onModeSelected = { mode ->
                onUpdate { setMpvDirectDecodeMode(mode) }
                onDismiss()
            },
            onDismiss = onDismiss
        )
        else -> Unit
    }
}

private val HDR_OVERLAY_BRIGHTNESS_PRESETS = listOf(0, 15, 30, 45, 58, 70, 85, 100)

@Composable
private fun hdrOverlayBrightnessLabel(percent: Int): String {
    val clamped = percent.coerceIn(0, 100)
    val effectivePct = ((0.7f * clamped + 30f)).toInt()
    return when (clamped) {
        com.nuvio.tv.ui.screens.player.DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT ->
            stringResource(R.string.playback_hdr_overlay_brightness_default, clamped, effectivePct)
        else -> stringResource(R.string.playback_hdr_overlay_brightness_value, clamped, effectivePct)
    }
}

@Composable
private fun HdrOverlayBrightnessDialog(
    selectedPercent: Int,
    onSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr_overlay_brightness),
        subtitle = stringResource(R.string.playback_hdr_overlay_brightness_sub),
        options = HDR_OVERLAY_BRIGHTNESS_PRESETS.map { pct ->
            SettingsPickerOption(pct, hdrOverlayBrightnessLabel(pct))
        },
        selectedValue = HDR_OVERLAY_BRIGHTNESS_PRESETS.minByOrNull { kotlin.math.abs(it - selectedPercent) }
            ?: com.nuvio.tv.ui.screens.player.DEFAULT_HDR_OVERLAY_BRIGHTNESS_PERCENT,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 460.dp
    )
}

private val HDR_TONE_MAP_PARAM_PRESETS = listOf(0.5f, 0.7f, 0.85f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)
private val HDR_TONE_MAP_TARGET_PEAK_PRESETS = listOf(0, 80, 100, 120, 150, 200, 250, 300, 400)

@Composable
private fun hdrToneMapMethodLabel(method: HdrToneMapMethod): String = when (method) {
    HdrToneMapMethod.OFF -> stringResource(R.string.playback_hdr_tonemap_method_off)
    HdrToneMapMethod.BT2390 -> stringResource(R.string.playback_hdr_tonemap_method_bt2390)
    HdrToneMapMethod.SPLINE -> stringResource(R.string.playback_hdr_tonemap_method_spline)
    HdrToneMapMethod.HABLE -> stringResource(R.string.playback_hdr_tonemap_method_hable)
    HdrToneMapMethod.ACES -> stringResource(R.string.playback_hdr_tonemap_method_aces)
    HdrToneMapMethod.REINHARD -> stringResource(R.string.playback_hdr_tonemap_method_reinhard)
}

@Composable
private fun hdrToneMapScopeLabel(scope: HdrToneMapScope): String = when (scope) {
    HdrToneMapScope.SDR_DISPLAY_ONLY -> stringResource(R.string.playback_hdr_tonemap_scope_sdr)
    HdrToneMapScope.ALL_DISPLAYS_PROJECTOR -> stringResource(R.string.playback_hdr_tonemap_scope_projector)
}

@Composable
private fun hdrToneMapParamLabel(param: Float): String {
    val formatted = java.lang.String.format(java.util.Locale.US, "%.2f", param.coerceIn(0.5f, 2.0f))
    return if (kotlin.math.abs(param - 1.0f) < 0.01f) {
        stringResource(R.string.playback_hdr_tonemap_param_default, formatted)
    } else {
        formatted
    }
}

@Composable
private fun hdrToneMapTargetPeakLabel(peakNits: Int): String = when {
    peakNits <= 0 -> stringResource(R.string.playback_hdr_tonemap_target_peak_auto)
    peakNits == 150 -> stringResource(R.string.playback_hdr_tonemap_target_peak_projector_default, peakNits)
    else -> stringResource(R.string.playback_hdr_tonemap_target_peak_value, peakNits)
}

@Composable
private fun HdrToneMapMethodDialog(
    selectedMethod: HdrToneMapMethod,
    onMethodSelected: (HdrToneMapMethod) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            HdrToneMapMethod.OFF,
            stringResource(R.string.playback_hdr_tonemap_method_off),
            stringResource(R.string.playback_hdr_tonemap_method_off_desc)
        ),
        SettingsPickerOption(
            HdrToneMapMethod.BT2390,
            stringResource(R.string.playback_hdr_tonemap_method_bt2390),
            stringResource(R.string.playback_hdr_tonemap_method_bt2390_desc)
        ),
        SettingsPickerOption(
            HdrToneMapMethod.SPLINE,
            stringResource(R.string.playback_hdr_tonemap_method_spline),
            stringResource(R.string.playback_hdr_tonemap_method_spline_desc)
        ),
        SettingsPickerOption(
            HdrToneMapMethod.ACES,
            stringResource(R.string.playback_hdr_tonemap_method_aces),
            stringResource(R.string.playback_hdr_tonemap_method_aces_desc)
        ),
        SettingsPickerOption(
            HdrToneMapMethod.HABLE,
            stringResource(R.string.playback_hdr_tonemap_method_hable),
            stringResource(R.string.playback_hdr_tonemap_method_hable_desc)
        ),
        SettingsPickerOption(
            HdrToneMapMethod.REINHARD,
            stringResource(R.string.playback_hdr_tonemap_method_reinhard),
            stringResource(R.string.playback_hdr_tonemap_method_reinhard_desc)
        )
    )
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr_tonemap_method),
        subtitle = stringResource(R.string.playback_hdr_tonemap_method_sub),
        options = options,
        selectedValue = selectedMethod,
        onOptionSelected = onMethodSelected,
        onDismiss = onDismiss,
        width = 480.dp,
        maxHeight = 460.dp
    )
}

@Composable
private fun HdrToneMapScopeDialog(
    selectedScope: HdrToneMapScope,
    onScopeSelected: (HdrToneMapScope) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            HdrToneMapScope.SDR_DISPLAY_ONLY,
            stringResource(R.string.playback_hdr_tonemap_scope_sdr),
            stringResource(R.string.playback_hdr_tonemap_scope_sdr_desc)
        ),
        SettingsPickerOption(
            HdrToneMapScope.ALL_DISPLAYS_PROJECTOR,
            stringResource(R.string.playback_hdr_tonemap_scope_projector),
            stringResource(R.string.playback_hdr_tonemap_scope_projector_desc)
        )
    )
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr_tonemap_scope),
        subtitle = stringResource(R.string.playback_hdr_tonemap_scope_sub),
        options = options,
        selectedValue = selectedScope,
        onOptionSelected = onScopeSelected,
        onDismiss = onDismiss,
        width = 480.dp,
        maxHeight = 340.dp
    )
}

@Composable
private fun HdrToneMapParamDialog(
    selectedParam: Float,
    onParamSelected: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    val closest = HDR_TONE_MAP_PARAM_PRESETS.minByOrNull { kotlin.math.abs(it - selectedParam) } ?: 1.0f
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr_tonemap_param),
        subtitle = stringResource(R.string.playback_hdr_tonemap_param_sub),
        options = HDR_TONE_MAP_PARAM_PRESETS.map { value ->
            SettingsPickerOption(value, hdrToneMapParamLabel(value))
        },
        selectedValue = closest,
        onOptionSelected = onParamSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 460.dp
    )
}

@Composable
private fun HdrToneMapTargetPeakDialog(
    selectedPeakNits: Int,
    onPeakSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val closest = HDR_TONE_MAP_TARGET_PEAK_PRESETS.minByOrNull { kotlin.math.abs(it - selectedPeakNits) } ?: 150
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr_tonemap_target_peak),
        subtitle = stringResource(R.string.playback_hdr_tonemap_target_peak_sub),
        options = HDR_TONE_MAP_TARGET_PEAK_PRESETS.map { peak ->
            SettingsPickerOption(peak, hdrToneMapTargetPeakLabel(peak))
        },
        selectedValue = closest,
        onOptionSelected = onPeakSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 460.dp
    )
}

private val HDR10_TO_DV81_PEAK_PRESETS = listOf(0, 1000, 600, 400, 200)

@Composable
private fun hdr10ToDv81PeakLabel(peakNits: Int): String = when (peakNits) {
    0 -> stringResource(R.string.playback_hdr10_to_dv81_peak_source)
    1000 -> stringResource(R.string.playback_hdr10_to_dv81_peak_standard)
    600 -> stringResource(R.string.playback_hdr10_to_dv81_peak_mild)
    400 -> stringResource(R.string.playback_hdr10_to_dv81_peak_projector)
    200 -> stringResource(R.string.playback_hdr10_to_dv81_peak_bright)
    else -> stringResource(R.string.playback_hdr_tonemap_target_peak_value, peakNits)
}

@Composable
private fun Hdr10ToDv81PeakDialog(
    selectedPeakNits: Int,
    onPeakSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val selected = if (selectedPeakNits in HDR10_TO_DV81_PEAK_PRESETS) selectedPeakNits else 400
    val options = listOf(
        SettingsPickerOption(
            0,
            stringResource(R.string.playback_hdr10_to_dv81_peak_source),
            stringResource(R.string.playback_hdr10_to_dv81_peak_source_desc)
        ),
        SettingsPickerOption(
            1000,
            stringResource(R.string.playback_hdr10_to_dv81_peak_standard),
            stringResource(R.string.playback_hdr10_to_dv81_peak_standard_desc)
        ),
        SettingsPickerOption(
            600,
            stringResource(R.string.playback_hdr10_to_dv81_peak_mild),
            stringResource(R.string.playback_hdr10_to_dv81_peak_mild_desc)
        ),
        SettingsPickerOption(
            400,
            stringResource(R.string.playback_hdr10_to_dv81_peak_projector),
            stringResource(R.string.playback_hdr10_to_dv81_peak_projector_desc)
        ),
        SettingsPickerOption(
            200,
            stringResource(R.string.playback_hdr10_to_dv81_peak_bright),
            stringResource(R.string.playback_hdr10_to_dv81_peak_bright_desc)
        )
    )
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_hdr10_to_dv81_peak),
        subtitle = stringResource(R.string.playback_hdr10_to_dv81_peak_sub),
        options = options,
        selectedValue = selected,
        onOptionSelected = onPeakSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 460.dp
    )
}

@Composable
private fun FrameRateMatchingDialog(
    selectedMode: FrameRateMatchingMode,
    onModeSelected: (FrameRateMatchingMode) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            FrameRateMatchingMode.OFF,
            stringResource(R.string.playback_afr_off),
            stringResource(R.string.playback_afr_off_sub)
        ),
        SettingsPickerOption(
            FrameRateMatchingMode.START,
            stringResource(R.string.playback_afr_on_start),
            stringResource(R.string.playback_afr_on_start_sub)
        ),
        SettingsPickerOption(
            FrameRateMatchingMode.START_STOP,
            stringResource(R.string.playback_afr_on_start_stop),
            stringResource(R.string.playback_afr_on_start_stop_sub)
        )
    )

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_afr_mode),
        options = options,
        selectedValue = selectedMode,
        onOptionSelected = onModeSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 320.dp
    )
}

private val AFR_SETTLE_DELAY_CHOICES = listOf(0, 3, 4, 5, 6, 8, 10)

@Composable
private fun afrSettleDelayLabel(seconds: Int): String =
    if (seconds <= 0) stringResource(R.string.playback_afr_settle_delay_auto)
    else stringResource(R.string.playback_afr_settle_delay_seconds, seconds)

@Composable
private fun AfrSettleDelayDialog(
    selectedSeconds: Int,
    onSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = AFR_SETTLE_DELAY_CHOICES.map { seconds ->
        SettingsPickerOption(
            seconds,
            afrSettleDelayLabel(seconds),
            if (seconds == 0) stringResource(R.string.playback_afr_settle_delay_auto_sub) else null
        )
    }
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.playback_afr_settle_delay),
        options = options,
        selectedValue = if (selectedSeconds in AFR_SETTLE_DELAY_CHOICES) selectedSeconds else 0,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 420.dp
    )
}

@Composable
private fun Dv7HandlingModeDialog(
    selectedMode: Dv7HandlingMode,
    nativeFelUsable: Boolean?,
    onModeSelected: (Dv7HandlingMode) -> Unit,
    onDismiss: () -> Unit
) {
    val choices = dv7ModeChoices(nativeFelUsable)
    val options = listOf(
        SettingsPickerOption(
            Dv7HandlingMode.AUTO,
            stringResource(R.string.dv7_mode_auto),
            stringResource(R.string.dv7_mode_auto_desc)
        ),
        SettingsPickerOption(
            Dv7HandlingMode.HDR10_BASE_LAYER,
            stringResource(R.string.dv7_mode_hdr10_base_layer),
            stringResource(R.string.dv7_mode_hdr10_base_layer_desc)
        ),
        SettingsPickerOption(
            Dv7HandlingMode.DV81_LIBDOVI,
            stringResource(R.string.dv7_mode_dv81_libdovi),
            stringResource(R.string.dv7_mode_dv81_libdovi_desc)
        ),
        SettingsPickerOption(
            Dv7HandlingMode.STRIP_DV,
            stringResource(R.string.dv7_mode_strip_dv),
            stringResource(R.string.dv7_mode_strip_dv_desc)
        ),
        SettingsPickerOption(
            Dv7HandlingMode.OFF,
            stringResource(R.string.dv7_mode_off),
            stringResource(R.string.dv7_mode_off_desc)
        ),
        SettingsPickerOption(
            Dv7HandlingMode.NATIVE_FEL,
            stringResource(R.string.dv7_mode_native_fel),
            stringResource(R.string.dv7_mode_native_fel_desc)
        )
    ).filter { it.value in choices }

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.dv7_handling_title),
        subtitle = stringResource(R.string.dv7_handling_dialog_subtitle),
        options = options,
        selectedValue = dv7ModeShown(selectedMode, nativeFelUsable),
        onOptionSelected = onModeSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 360.dp
    )
}

@Composable
private fun DvOutputDialog(
    boxHdr10: Boolean,
    onSelected: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            false,
            stringResource(R.string.dv_output_tv),
            stringResource(R.string.dv_output_tv_desc)
        ),
        SettingsPickerOption(
            true,
            stringResource(R.string.dv_output_box),
            stringResource(R.string.dv_output_box_desc),
            warning = stringResource(R.string.dv_output_box_warning)
        )
    )
    SettingsSingleChoiceDialog(
        title = stringResource(R.string.dv_output_title),
        options = options,
        selectedValue = boxHdr10,
        onOptionSelected = onSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 360.dp
    )
}

@Composable
private fun MpvHardwareDecodeModeDialog(
    selectedMode: MpvHardwareDecodeMode,
    onModeSelected: (MpvHardwareDecodeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            MpvHardwareDecodeMode.AUTO_SAFE,
            stringResource(R.string.audio_mpv_hwdec_auto_safe),
            stringResource(R.string.audio_mpv_hwdec_auto_safe_desc)
        ),
        SettingsPickerOption(
            MpvHardwareDecodeMode.HARDWARE_COPY,
            stringResource(R.string.audio_mpv_hwdec_hardware_copy),
            stringResource(R.string.audio_mpv_hwdec_hardware_copy_desc)
        ),
        SettingsPickerOption(
            MpvHardwareDecodeMode.HARDWARE_DIRECT,
            stringResource(R.string.audio_mpv_hwdec_hardware_direct),
            stringResource(R.string.audio_mpv_hwdec_hardware_direct_desc)
        ),
        SettingsPickerOption(
            MpvHardwareDecodeMode.DISABLED,
            stringResource(R.string.audio_mpv_hwdec_disabled),
            stringResource(R.string.audio_mpv_hwdec_disabled_desc)
        ),
        SettingsPickerOption(
            MpvHardwareDecodeMode.LEGACY_DIRECT_COPY,
            stringResource(R.string.audio_mpv_hwdec_legacy_direct_copy),
            stringResource(R.string.audio_mpv_hwdec_legacy_direct_copy_desc)
        )
    )

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.audio_mpv_hwdec_title),
        subtitle = stringResource(R.string.audio_mpv_hwdec_dialog_subtitle),
        options = options,
        selectedValue = selectedMode,
        onOptionSelected = onModeSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 360.dp
    )
}

@Composable
private fun MpvDirectDecodeModeDialog(
    selectedMode: MpvDirectDecodeMode,
    onModeSelected: (MpvDirectDecodeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        SettingsPickerOption(
            MpvDirectDecodeMode.AUTOMATIC,
            stringResource(R.string.mpv_direct_decode_automatic),
            stringResource(R.string.mpv_direct_decode_automatic_desc)
        ),
        SettingsPickerOption(
            MpvDirectDecodeMode.ALWAYS,
            stringResource(R.string.mpv_direct_decode_always),
            stringResource(R.string.mpv_direct_decode_always_desc)
        ),
        SettingsPickerOption(
            MpvDirectDecodeMode.OFF,
            stringResource(R.string.mpv_direct_decode_off),
            stringResource(R.string.mpv_direct_decode_off_desc)
        )
    )

    SettingsSingleChoiceDialog(
        title = stringResource(R.string.mpv_direct_decode_title),
        subtitle = stringResource(R.string.mpv_direct_decode_dialog_subtitle),
        options = options,
        selectedValue = selectedMode,
        onOptionSelected = onModeSelected,
        onDismiss = onDismiss,
        width = 460.dp,
        maxHeight = 360.dp
    )
}
