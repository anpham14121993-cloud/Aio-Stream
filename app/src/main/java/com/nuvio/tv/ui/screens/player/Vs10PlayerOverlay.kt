@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.tv.material3.Border
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.tvhybrid.Card
import com.nuvio.tv.ui.v2.appearance.LocalV2Appearance
import com.nuvio.tv.ui.v2.player.v2PlayerPanel

/**
 * Translucent side-docked OSD panel ("Cách B") allowing the user to toggle VS10 per HDR format,
 * switch presets, or tune Target Nits / L2 parameters live while watching the picture update.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Vs10PlayerOverlay(
    visible: Boolean,
    vs10State: Vs10PlayerState,
    isHdrVideo: Boolean,
    onEvent: (PlayerEvent) -> Unit,
    onDismiss: () -> Unit,
    onBackgroundDismiss: () -> Unit = onDismiss,
    modifier: Modifier = Modifier
) {
    val tvFocusMode = com.nuvio.tv.ui.monolith.isTvFocusMode()
    val firstModeFocus = remember { FocusRequester() }
    LaunchedEffect(visible, tvFocusMode) {
        if (visible && tvFocusMode) {
            firstModeFocus.requestFocusAfterFrames()
        }
    }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxPanelWidth = (screenWidthDp - 32).coerceAtLeast(260).dp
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
                .width(minOf(if (LocalV2Appearance.current != null) 420.dp else 360.dp, maxPanelWidth))
                .align(Alignment.BottomEnd)
                .heightIn(max = 640.dp)
                .v2PlayerPanel()
                .focusGroup()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            PanelEyebrow(text = stringResource(R.string.vs10_osd_eyebrow))

            val statusBanner = when {
                vs10State.isMpvEngine -> stringResource(R.string.vs10_osd_mpv_warning)
                !vs10State.displayDvSupported -> stringResource(R.string.vs10_osd_no_dv_warning)
                vs10State.blockedByDvStripOrFel -> stringResource(R.string.vs10_osd_blocked_warning)
                vs10State.mode == Vs10Mode.OFF -> stringResource(R.string.vs10_osd_off_notice)
                !vs10State.applyHdr10 && !vs10State.applyHdr10Plus && vs10State.mode == Vs10Mode.HDR_ONLY ->
                    stringResource(R.string.vs10_osd_formats_disabled_warning)
                !isHdrVideo -> stringResource(R.string.vs10_osd_sdr_notice)
                else -> stringResource(R.string.vs10_osd_active_hint)
            }
            val isBannerWarning = vs10State.isMpvEngine ||
                !vs10State.displayDvSupported ||
                vs10State.blockedByDvStripOrFel ||
                (vs10State.mode == Vs10Mode.HDR_ONLY && !vs10State.applyHdr10 && !vs10State.applyHdr10Plus)
            Text(
                text = statusBanner,
                style = MaterialTheme.typography.bodySmall,
                color = if (isBannerWarning) {
                    Color(0xFFFFD166)
                } else {
                    Color.White.copy(alpha = 0.72f)
                }
            )

            Text(
                text = stringResource(R.string.vs10_osd_mode_section),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.88f)
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Vs10OptionChip(
                    label = stringResource(R.string.playback_vs10_mode_off),
                    selected = vs10State.mode == Vs10Mode.OFF,
                    focusRequester = firstModeFocus,
                    onClick = { onEvent(PlayerEvent.OnSetVs10Mode(Vs10Mode.OFF)) }
                )
                Vs10OptionChip(
                    label = stringResource(R.string.playback_vs10_mode_hdr_only),
                    selected = vs10State.mode == Vs10Mode.HDR_ONLY,
                    onClick = { onEvent(PlayerEvent.OnSetVs10Mode(Vs10Mode.HDR_ONLY)) }
                )
                Vs10OptionChip(
                    label = stringResource(R.string.playback_vs10_mode_hdr_and_dv),
                    selected = vs10State.mode == Vs10Mode.HDR_AND_DV,
                    onClick = { onEvent(PlayerEvent.OnSetVs10Mode(Vs10Mode.HDR_AND_DV)) }
                )
            }

            if (vs10State.mode != Vs10Mode.OFF) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Vs10ToggleChip(
                        label = stringResource(R.string.vs10_osd_hdr10_chip),
                        checked = vs10State.applyHdr10,
                        onClick = { onEvent(PlayerEvent.OnSetVs10ApplyHdr10(!vs10State.applyHdr10)) }
                    )
                    Vs10ToggleChip(
                        label = stringResource(R.string.vs10_osd_hdr10_plus_chip),
                        checked = vs10State.applyHdr10Plus,
                        onClick = { onEvent(PlayerEvent.OnSetVs10ApplyHdr10Plus(!vs10State.applyHdr10Plus)) }
                    )
                    Vs10ToggleChip(
                        label = stringResource(R.string.vs10_osd_dv_chip),
                        checked = vs10State.mode == Vs10Mode.HDR_AND_DV,
                        onClick = {
                            val nextMode = if (vs10State.mode == Vs10Mode.HDR_AND_DV) {
                                Vs10Mode.HDR_ONLY
                            } else {
                                Vs10Mode.HDR_AND_DV
                            }
                            onEvent(PlayerEvent.OnSetVs10Mode(nextMode))
                        }
                    )
                }

                Text(
                    text = stringResource(R.string.vs10_osd_presets_section),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.88f)
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Vs10OptionChip(
                        label = stringResource(R.string.playback_vs10_preset_cinema),
                        selected = vs10State.preset == Vs10Preset.CINEMA,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.CINEMA)) }
                    )
                    Vs10OptionChip(
                        label = stringResource(R.string.playback_vs10_preset_balanced),
                        selected = vs10State.preset == Vs10Preset.PROJECTOR_BALANCED,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.PROJECTOR_BALANCED)) }
                    )
                    Vs10OptionChip(
                        label = stringResource(R.string.playback_vs10_preset_punch),
                        selected = vs10State.preset == Vs10Preset.VS10_PUNCH,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.VS10_PUNCH)) }
                    )
                    Vs10OptionChip(
                        label = stringResource(R.string.playback_vs10_preset_bright),
                        selected = vs10State.preset == Vs10Preset.VS10_BRIGHT,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.VS10_BRIGHT)) }
                    )
                    Vs10OptionChip(
                        label = stringResource(R.string.playback_vs10_preset_custom),
                        selected = vs10State.preset == Vs10Preset.CUSTOM,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.CUSTOM)) }
                    )
                }

                val liveBase: Vs10CustomValues = if (vs10State.preset == Vs10Preset.CUSTOM) {
                    Vs10CustomValues(
                        peakNits = vs10State.customPeakNits,
                        shadowLift = vs10State.customShadowLift,
                        contrast = vs10State.customContrast,
                        saturation = vs10State.customSaturation
                    )
                } else {
                    vs10State.preset.customSeedValues()
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.vs10_osd_live_tuning_section),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.88f)
                    )
                    Vs10OptionChip(
                        label = stringResource(R.string.vs10_osd_reset_seed),
                        selected = false,
                        onClick = { onEvent(PlayerEvent.OnSetVs10Preset(Vs10Preset.VS10_PUNCH)) }
                    )
                }

                Vs10StepperRow(
                    title = stringResource(R.string.playback_vs10_custom_peak),
                    valueText = "${liveBase.peakNits} nits",
                    canDecrease = liveBase.peakNits > 100,
                    canIncrease = liveBase.peakNits < 1000,
                    atMin = liveBase.peakNits <= 150,
                    atMax = liveBase.peakNits >= 950,
                    onDecrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = (liveBase.peakNits - 50).coerceAtLeast(100),
                                shadowLift = liveBase.shadowLift,
                                contrast = liveBase.contrast,
                                saturation = liveBase.saturation
                            )
                        )
                    },
                    onIncrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = (liveBase.peakNits + 50).coerceAtMost(1000),
                                shadowLift = liveBase.shadowLift,
                                contrast = liveBase.contrast,
                                saturation = liveBase.saturation
                            )
                        )
                    }
                )

                Vs10StepperRow(
                    title = stringResource(R.string.playback_vs10_custom_shadow),
                    valueText = formatSignedStep(liveBase.shadowLift),
                    canDecrease = liveBase.shadowLift > -5,
                    canIncrease = liveBase.shadowLift < 10,
                    atMin = liveBase.shadowLift <= -4,
                    atMax = liveBase.shadowLift >= 9,
                    onDecrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = (liveBase.shadowLift - 1).coerceAtLeast(-5),
                                contrast = liveBase.contrast,
                                saturation = liveBase.saturation
                            )
                        )
                    },
                    onIncrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = (liveBase.shadowLift + 1).coerceAtMost(10),
                                contrast = liveBase.contrast,
                                saturation = liveBase.saturation
                            )
                        )
                    }
                )

                Vs10StepperRow(
                    title = stringResource(R.string.playback_vs10_custom_contrast),
                    valueText = formatSignedStep(liveBase.contrast),
                    canDecrease = liveBase.contrast > -5,
                    canIncrease = liveBase.contrast < 10,
                    atMin = liveBase.contrast <= -4,
                    atMax = liveBase.contrast >= 9,
                    onDecrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = liveBase.shadowLift,
                                contrast = (liveBase.contrast - 1).coerceAtLeast(-5),
                                saturation = liveBase.saturation
                            )
                        )
                    },
                    onIncrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = liveBase.shadowLift,
                                contrast = (liveBase.contrast + 1).coerceAtMost(10),
                                saturation = liveBase.saturation
                            )
                        )
                    }
                )

                Vs10StepperRow(
                    title = stringResource(R.string.playback_vs10_custom_saturation),
                    valueText = formatSignedStep(liveBase.saturation),
                    canDecrease = liveBase.saturation > -5,
                    canIncrease = liveBase.saturation < 10,
                    atMin = liveBase.saturation <= -4,
                    atMax = liveBase.saturation >= 9,
                    onDecrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = liveBase.shadowLift,
                                contrast = liveBase.contrast,
                                saturation = (liveBase.saturation - 1).coerceAtLeast(-5)
                            )
                        )
                    },
                    onIncrease = {
                        onEvent(
                            PlayerEvent.OnSetVs10CustomParams(
                                peakNits = liveBase.peakNits,
                                shadowLift = liveBase.shadowLift,
                                contrast = liveBase.contrast,
                                saturation = (liveBase.saturation + 1).coerceAtMost(10)
                            )
                        )
                    }
                )
            }
        }
    }
}

private fun formatSignedStep(v: Int): String = if (v > 0) "+$v" else "$v"

@Composable
private fun Vs10OptionChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier,
        colors = CardDefaults.colors(
            containerColor = if (selected) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
            focusedContainerColor = Color.White.copy(alpha = 0.28f)
        ),
        shape = CardDefaults.shape(RoundedCornerShape(NuvioTheme.radii.sm)),
        border = CardDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, if (selected) Color.White.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.14f)),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, Color.White),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            )
        ),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun Vs10ToggleChip(
    label: String,
    checked: Boolean,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.colors(
            containerColor = if (checked) Color(0xFF1F6FEB).copy(alpha = 0.42f) else Color.White.copy(alpha = 0.06f),
            focusedContainerColor = if (checked) Color(0xFF1F6FEB).copy(alpha = 0.60f) else Color.White.copy(alpha = 0.18f)
        ),
        shape = CardDefaults.shape(RoundedCornerShape(NuvioTheme.radii.sm)),
        border = CardDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, if (checked) Color(0xFF79C0FF) else Color.White.copy(alpha = 0.16f)),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, Color.White),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            )
        ),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.width(14.dp).height(14.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (checked) Color.White else Color.White.copy(alpha = 0.68f),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun Vs10StepperRow(
    title: String,
    valueText: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    atMin: Boolean,
    atMax: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    val minusFocus = remember { FocusRequester() }
    val plusFocus = remember { FocusRequester() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(NuvioTheme.radii.sm))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.90f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge,
                color = Color.White
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Vs10StepButton(
                icon = Icons.Default.Remove,
                contentDescription = stringResource(R.string.cd_decrease),
                enabled = canDecrease,
                focusRequester = minusFocus,
                onClick = {
                    if (atMin && canIncrease) runCatching { plusFocus.requestFocus() }
                    onDecrease()
                }
            )
            Vs10StepButton(
                icon = Icons.Default.Add,
                contentDescription = stringResource(R.string.cd_increase),
                enabled = canIncrease,
                focusRequester = plusFocus,
                onClick = {
                    if (atMax && canDecrease) runCatching { minusFocus.requestFocus() }
                    onIncrease()
                }
            )
        }
    }
}

@Composable
private fun Vs10StepButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit
) {
    Card(
        onClick = { if (enabled) onClick() },
        modifier = Modifier
            .width(38.dp)
            .focusRequester(focusRequester)
            .focusProperties { canFocus = enabled },
        colors = CardDefaults.colors(
            containerColor = if (enabled) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.04f),
            focusedContainerColor = Color.White.copy(alpha = 0.28f)
        ),
        shape = CardDefaults.shape(RoundedCornerShape(NuvioTheme.radii.sm)),
        border = CardDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, if (enabled) Color.White.copy(alpha = 0.22f) else Color.Transparent),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, if (enabled) Color.White else Color.Transparent),
                shape = RoundedCornerShape(NuvioTheme.radii.sm)
            )
        ),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (enabled) Color.White else Color.White.copy(alpha = 0.30f)
            )
        }
    }
}
