package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.media3.exoplayer.SeekParameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun PlayerRuntimeController.pauseForLifecycle() {
    // Mark we're in background so onPlayerError can defer recovery to onResume.
    isInBackground = true

    // Release the session while backgrounded so Bluetooth controls cannot resume playback.
    releaseMediaSession()

    // Mark as user-paused so autoplay logic doesn't resume playback.
    userPausedManually = true
    shouldEnforceAutoplayOnFirstReady = false
    finishSeekSettle(seek = false, reason = "background")

    _exoPlayer?.let { player ->
        player.playWhenReady = false
        player.pause()
    }
}

/**
 * Frees the hardware decoder once the app is no longer visible, so the next foreground app gets
 * it without a forced reclaim. Uses the same release and paused rebuild on resume as a decoder
 * that was reclaimed while in the background. Opt-in per device: on devices that never reclaim
 * the decoder it only turns a screensaver or a quick app switch into a full player rebuild.
 */
internal fun PlayerRuntimeController.releaseForBackground(atPause: Boolean = false) {
    if (pendingBackgroundCrashRecovery) return
    val player = _exoPlayer ?: return
    if (currentStreamUrl.isEmpty()) return
    val heldBytes = (_loadControl?.allocator as? androidx.media3.exoplayer.upstream.DefaultAllocator)
        ?.memoryFootprint?.toLong() ?: 0L
    // At the pause only a large buffer goes: the app being started in front needs that memory before Arc stops.
    if (!releasesOnLeavingApp(releaseDecoderOnBackground && !atPause, heldBytes)) return
    Log.i(PlayerRuntimeController.TAG, "BUFFER_MEMORY: player released on leaving the app heldMb=${heldBytes / (1024 * 1024)} " +
        "setting=$releaseDecoderOnBackground at=${if (atPause) "pause" else "stop"}")
    backgroundCrashSavedPositionMs = if (_uiState.value.isLive) 0L else player.currentPosition.coerceAtLeast(0L)
    // Pausing while buffering fires no isPlaying change, so save while the player still reports a position.
    saveWatchProgress()
    pendingBackgroundCrashRecovery = true
    errorRetryJob?.cancel()
    val stopTrim = (_loadControl as? com.nuvio.tv.core.player.BufferBudgetControl)?.stopTrim
    stopTrim?.trimUntilEmpty()
    releasePlayer(flushPlaybackState = false)
}

/**
 * A player holding a large buffer is released when the app leaves the foreground even with the setting off:
 * Android closes a background app that holds about a gigabyte. It comes back paused at the same position.
 */
internal fun releasesOnLeavingApp(settingOn: Boolean, heldBytes: Long): Boolean =
    settingOn || heldBytes >= BACKGROUND_RELEASE_HELD_BYTES

internal const val BACKGROUND_RELEASE_HELD_BYTES = 500L * 1024 * 1024

/** True when a player ON_STOP means the app left the foreground, not an in-app navigation or exit. */
internal fun isAppBackgroundStop(
    isFinishing: Boolean,
    isChangingConfigurations: Boolean,
    hostState: androidx.lifecycle.Lifecycle.State
): Boolean = !isFinishing &&
    !isChangingConfigurations &&
    !hostState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)

/** True when a player ON_PAUSE comes from the activity itself pausing (another app in front), not an in-app move. */
internal fun isAppBackgroundPause(
    isFinishing: Boolean,
    isChangingConfigurations: Boolean,
    hostState: androidx.lifecycle.Lifecycle.State
): Boolean = !isFinishing &&
    !isChangingConfigurations &&
    !hostState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)

internal fun PlayerRuntimeController.resumeForLifecycle() {
    isInBackground = false

    // If the codec crashed while in background, the player was released to free
    // resources. Rebuild it now with the saved position so the user comes back
    // to a clean, paused player ready to play.
    if (pendingBackgroundCrashRecovery) {
        pendingBackgroundCrashRecovery = false
        val savedPosition = backgroundCrashSavedPositionMs
        backgroundCrashSavedPositionMs = 0L
        if (savedPosition > 0L) {
            _uiState.update { it.copy(pendingSeekPosition = savedPosition) }
        }
        if (currentStreamUrl.isNotEmpty()) {
            reinitializeCurrentStream(startPaused = true)
        }
        return
    }

    val player = _exoPlayer
    if (player != null) {
        // Re-create the MediaSession so media controls work in the foreground.
        if (currentMediaSession == null) runCatching { installExoMediaSession(player) }
            .onFailure { it.printStackTrace() }
        schedulePassthroughReturnCheck("resume")
    }
}

internal fun PlayerRuntimeController.currentPlaybackPositionMs(): Long? = _exoPlayer?.currentPosition

internal fun PlayerRuntimeController.currentPlaybackDurationMs(): Long = _exoPlayer?.duration ?: 0L

internal fun PlayerRuntimeController.isPlaybackCurrentlyPlaying(): Boolean = _exoPlayer?.isPlaying == true

/**
 * Play intent survives transient states: ExoPlayer reports isPlaying=false while buffering,
 * but pausing on a route change then would strand playback stopped once buffering ends.
 */
internal fun PlayerRuntimeController.hasActivePlayIntent(): Boolean = _exoPlayer?.playWhenReady == true

internal fun PlayerRuntimeController.seekPlaybackTo(
    positionMs: Long,
    seekParameters: SeekParameters = SeekParameters.CLOSEST_SYNC,
    @Suppress("UNUSED_PARAMETER") exact: Boolean = false
) {
    updateTtsPlaybackClock(mediaMs = positionMs)
    ttsCoordinator.onSeek(positionMs)
    notifyAiSubtitleSeek(positionMs)
    _exoPlayer?.let { player ->
        if (NuvioExoPlayerPerformanceHelper.enabled) {
            val currentPos = player.currentPosition
            val isForwardSeek = positionMs >= currentPos
            val inBuffer = isForwardSeek && NuvioExoPlayerPerformanceHelper.isSeekInBuffer(player, positionMs)
            if (inBuffer) {
                suppressBufferingUiForSeek = true
                scheduleSeekSuppressTimeout()
            } else {
                // Out of buffer or backward seek: show spinner immediately
                seekBufferingUiDeferred = false
                suppressBufferingUiForSeek = false
                seekBufferingUiJob?.cancel()
                _uiState.update { it.copy(isBuffering = true) }
            }
        }
        player.setSeekParameters(seekParameters)
        player.seekTo(positionMs)
        // SeekParameters is persistent player state. Restore the default so
        // the raw player.seekTo() sites (audio-track-change nudge, long-pause
        // resume, error recovery, resume progress, stall watchdog) do not
        // inherit the direction of the user's last seek: a stale NEXT_SYNC
        // turns the "seek back 1ms to unstick buffering" nudge into a forward
        // jump of up to a full GOP on every audio-track change. Set/seek/reset
        // messages are processed in order on the playback thread, so the
        // requested seek still uses [seekParameters].
        player.setSeekParameters(SeekParameters.DEFAULT)
    }
}

internal fun PlayerRuntimeController.setPlaybackSpeedInternal(speed: Float) {
    _exoPlayer?.setPlaybackSpeed(speed)
}

internal fun PlayerRuntimeController.setPlaybackPaused(paused: Boolean) {
    currentPlaybackPositionMs()?.let { pos ->
        updateTtsPlaybackClock(mediaMs = pos, isPlaying = !paused)
    } ?: updateTtsPlaybackClock(mediaMs = currentTtsPlaybackPositionMs(), isPlaying = !paused)
    ttsCoordinator.onPlaybackStateChanged(!paused)
    _exoPlayer?.let { player ->
        if (paused) player.pause() else player.play()
    }
}

internal fun PlayerRuntimeController.pauseForStillWatchingPrompt() {
    setPlaybackPaused(true)
}

/**
 * After an in-buffer seek, automatically clear the buffering-UI suppression
 * flag after a short timeout so normal buffering states resume if the seek
 * takes longer than expected.
 */
internal fun PlayerRuntimeController.scheduleSeekSuppressTimeout() {
    scope.launch {
        delay(NuvioExoPlayerPerformanceHelper.SEEK_SUPPRESS_TIMEOUT_MS)
        suppressBufferingUiForSeek = false
    }
}
