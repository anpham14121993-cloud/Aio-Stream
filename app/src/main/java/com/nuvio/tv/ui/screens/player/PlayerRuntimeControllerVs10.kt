package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import com.nuvio.tv.core.player.Vs10RuntimeSnapshot
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val VS10_LIVE_FLUSH_DEBOUNCE_MS = 350L

internal fun PlayerRuntimeController.syncVs10UiStateFromSettings(settings: PlayerSettings) {
    _uiState.update { state ->
        state.copy(
            vs10State = Vs10PlayerState(
                mode = settings.vs10Mode,
                preset = settings.vs10Preset,
                applyHdr10 = settings.vs10ApplyHdr10,
                applyHdr10Plus = settings.vs10ApplyHdr10Plus,
                customPeakNits = settings.vs10CustomPeakNits,
                customShadowLift = settings.vs10CustomShadowLift,
                customContrast = settings.vs10CustomContrast,
                customSaturation = settings.vs10CustomSaturation,
                displayDvSupported = vs10DisplayDvSupported,
                blockedByDvStripOrFel = vs10BlockedByDvStripOrFel,
                isMpvEngine = isUsingMpvEngine()
            )
        )
    }
}

internal fun PlayerRuntimeController.openVs10Overlay() {
    _uiState.update { state ->
        state.copy(
            showVs10Overlay = true,
            showAudioOverlay = false,
            showSubtitleOverlay = false,
            showTtsOverlay = false,
            showSubtitleStylePanel = false,
            showMoreDialog = false,
            showSubtitleTimingDialog = false,
            showSubtitleDelayOverlay = false,
            showSpeedDialog = false,
            showEpisodesPanel = false,
            showChaptersPanel = false,
            showSourcesPanel = false,
            showPartyPanel = false,
            showStreamInfoOverlay = false,
            showControls = true,
            vs10State = state.vs10State.copy(
                displayDvSupported = vs10DisplayDvSupported,
                blockedByDvStripOrFel = vs10BlockedByDvStripOrFel,
                isMpvEngine = isUsingMpvEngine()
            )
        )
    }
    hideControlsJob?.cancel()
}

internal fun PlayerRuntimeController.dismissVs10Overlay() {
    _uiState.update { it.copy(showVs10Overlay = false) }
    scheduleHideControls()
}

internal fun PlayerRuntimeController.applyVs10ModeFromOsd(mode: Vs10Mode) {
    val prev = _uiState.value.vs10State
    if (prev.mode == mode) return
    val next = prev.copy(mode = mode)
    commitVs10OsdUpdate(next) {
        playerSettingsDataStore.setVs10Mode(mode)
    }
}

internal fun PlayerRuntimeController.applyVs10PresetFromOsd(preset: Vs10Preset) {
    val prev = _uiState.value.vs10State
    if (prev.preset == preset) return
    val next = prev.copy(preset = preset)
    commitVs10OsdUpdate(next) {
        playerSettingsDataStore.setVs10Preset(preset)
    }
}

internal fun PlayerRuntimeController.applyVs10Hdr10FromOsd(enabled: Boolean) {
    val prev = _uiState.value.vs10State
    if (prev.applyHdr10 == enabled) return
    val next = prev.copy(applyHdr10 = enabled)
    commitVs10OsdUpdate(next) {
        playerSettingsDataStore.setVs10ApplyHdr10(enabled)
    }
}

internal fun PlayerRuntimeController.applyVs10Hdr10PlusFromOsd(enabled: Boolean) {
    val prev = _uiState.value.vs10State
    if (prev.applyHdr10Plus == enabled) return
    val next = prev.copy(applyHdr10Plus = enabled)
    commitVs10OsdUpdate(next) {
        playerSettingsDataStore.setVs10ApplyHdr10Plus(enabled)
    }
}

internal fun PlayerRuntimeController.applyVs10CustomParamsFromOsd(
    peakNits: Int,
    shadowLift: Int,
    contrast: Int,
    saturation: Int
) {
    val clampedPeak = peakNits.coerceIn(100, 1000)
    val clampedShadow = shadowLift.coerceIn(-5, 10)
    val clampedContrast = contrast.coerceIn(-5, 10)
    val clampedSat = saturation.coerceIn(-5, 10)
    val next = _uiState.value.vs10State.copy(
        preset = Vs10Preset.CUSTOM,
        customPeakNits = clampedPeak,
        customShadowLift = clampedShadow,
        customContrast = clampedContrast,
        customSaturation = clampedSat
    )
    commitVs10OsdUpdate(next) {
        playerSettingsDataStore.setVs10CustomParams(
            peakNits = clampedPeak,
            shadowLift = clampedShadow,
            contrast = clampedContrast,
            saturation = clampedSat,
            selectCustomPreset = true
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.commitVs10OsdUpdate(
    next: Vs10PlayerState,
    persist: suspend () -> Unit
) {
    _uiState.update { it.copy(vs10State = next) }

    val effectiveMode = if (
        next.mode != Vs10Mode.OFF &&
        vs10DisplayDvSupported &&
        !vs10BlockedByDvStripOrFel
    ) {
        next.mode
    } else {
        Vs10Mode.OFF
    }

    val snapshot = Vs10RuntimeSnapshot.from(
        mode = effectiveMode,
        preset = next.preset,
        applyHdr10 = next.applyHdr10,
        applyHdr10Plus = next.applyHdr10Plus,
        custom = Vs10CustomValues(
            peakNits = next.customPeakNits,
            shadowLift = next.customShadowLift,
            contrast = next.customContrast,
            saturation = next.customSaturation
        )
    )
    vs10LiveConfig?.update(snapshot)

    val canUseVs10Pipeline = !isUsingMpvEngine() &&
        vs10DisplayDvSupported &&
        !vs10BlockedByDvStripOrFel &&
        currentStreamUrl.isNotBlank()

    val currentVideoFormat = _exoPlayer?.videoFormat
    val streamMayCarryHdrOrDv = _uiState.value.isHdrVideo ||
        currentVideoFormat == null ||
        currentVideoFormat.sampleMimeType == MimeTypes.VIDEO_H265 ||
        currentVideoFormat.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
        isHdrVideoFormat(currentVideoFormat)

    val pipelineFormatChanged = snapshot.hdr10OrPlusActive != vs10PipelineEffectiveHdrActive ||
        snapshot.nativeDvActive != vs10PipelineEffectiveNativeDv

    val needsReload = canUseVs10Pipeline && streamMayCarryHdrOrDv && pipelineFormatChanged

    if (needsReload) {
        vs10FlushSeekJob?.cancel()
        vs10FlushSeekJob = null
    } else if (
        canUseVs10Pipeline &&
        streamMayCarryHdrOrDv &&
        (vs10PipelineEffectiveHdrActive || vs10PipelineEffectiveNativeDv)
    ) {
        scheduleVs10SampleQueueFlush()
    }

    scope.launch {
        runCatching { persist() }
        if (needsReload) {
            Log.i(
                PlayerRuntimeController.TAG,
                "AIO_VS10: OSD format toggle requires ExoPlayer reload at current position (mode=${next.mode}, hdr10=${next.applyHdr10}, hdr10+=${next.applyHdr10Plus})"
            )
            reloadExoPlayerForVs10Toggle()
        } else {
            Log.d(
                PlayerRuntimeController.TAG,
                "AIO_VS10: live trim update applied immediately (preset=${next.preset}, peak=${snapshot.trim.targetPeakNits}nits)"
            )
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerRuntimeController.scheduleVs10SampleQueueFlush() {
    vs10FlushSeekJob?.cancel()
    vs10FlushSeekJob = scope.launch(Dispatchers.Main.immediate) {
        delay(VS10_LIVE_FLUSH_DEBOUNCE_MS)
        val player = _exoPlayer ?: return@launch
        if (isUsingMpvEngine()) return@launch
        val state = player.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) {
            return@launch
        }
        val pos = player.currentPosition.coerceAtLeast(0L)
        val wasPlayWhenReady = player.playWhenReady
        val mediaSource = activeExoMediaSource
        if (mediaSource != null) {
            // ExoPlayer's seekTo(pos) takes the seekInsideBufferUs() fast-path on both
            // ProgressiveMediaPeriod and HlsSampleStreamWrapper, playing 30-60s of stale
            // pre-extracted RPUs. Re-setting the MediaSource at pos destroys the old
            // SampleQueues immediately (without entering STATE_IDLE or tearing down the
            // Surface) so fresh RPUs with the updated VS10 trims take effect right away.
            Log.i(
                PlayerRuntimeController.TAG,
                "AIO_VS10: re-preparing MediaSource at ${pos}ms to hard-flush SampleQueue for live trim update"
            )
            player.setMediaSource(mediaSource, pos)
            player.playWhenReady = wasPlayWhenReady
            player.prepare()
        } else if (player.isCurrentMediaItemSeekable) {
            Log.i(
                PlayerRuntimeController.TAG,
                "AIO_VS10: reloading ExoPlayer at ${pos}ms for live trim update"
            )
            reloadExoPlayerForVs10Toggle()
        }
    }
}

internal fun PlayerRuntimeController.reloadExoPlayerForVs10Toggle() {
    if (currentStreamUrl.isBlank() || isUsingMpvEngine()) return
    val currentPosition = currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L
    if (currentPosition > 0L) {
        pendingResumeProgress = null
        _uiState.update { it.copy(pendingSeekPosition = currentPosition) }
    }
    rememberCurrentTrackPreferenceForEngineSwitch()
    _uiState.update {
        it.copy(
            error = null,
            showPauseOverlay = false,
            showLoadingOverlay = it.loadingOverlayEnabled
        )
    }
    releasePlayer(flushPlaybackState = true, keepTorrentStream = true)
    initializePlayer(
        url = currentStreamUrl,
        headers = currentHeaders,
        overrideInternalPlayerEngine = currentInternalPlayerEngine,
        allowEngineFailover = false
    )
}
