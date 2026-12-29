package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import com.nuvio.tv.core.tts.AiSubtitleAudioTapCollector
import com.nuvio.tv.core.tts.AiSubtitleJobStatus
import com.nuvio.tv.core.tts.AiSubtitleSourceLang
import com.nuvio.tv.core.tts.TapPcmChunk
import com.nuvio.tv.core.tts.VieNeuVpsTtsEngine
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.atomic.AtomicLong

private const val AI_SUB_POLL_INTERVAL_MS = 1_500L
private const val AI_SUB_PRIORITIZE_DEBOUNCE_MS = 3_000L
private const val AI_TAP_MAX_RETAINED_CUES = 200

internal fun PlayerRuntimeController.startAiVietnameseSubtitle(sourceLangCode: String = "auto") {
    val streamUrl = currentStreamUrl.trim()
    val ttsPrefs = ttsPreferences.current
    val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(ttsPrefs.vieNeuServerUrl)
    if (baseUrl.isEmpty()) {
        _uiState.update {
            it.copy(
                aiSubtitleGenerating = false,
                aiSubtitleError = "Chưa cấu hình URL máy chủ VPS VieNeu/TinyASR",
                aiSubtitleStatus = null
            )
        }
        return
    }

    val normalizedLang = AiSubtitleSourceLang.fromCode(sourceLangCode).code
    cancelAiVietnameseSubtitle(cancelRemote = true)

    val movieTitle = listOfNotNull(
        title.takeIf { it.isNotBlank() },
        currentEpisodeTitle?.takeIf { it.isNotBlank() }
    ).joinToString(" - ")

    if (!isLikelyPublicHttpUrl(streamUrl)) {
        startAiAudioTapFallback(
            sourceLangCode = normalizedLang,
            movieTitle = movieTitle,
            reasonPrefix = "Nguồn nội bộ • "
        )
        return
    }

    val startSec = (currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L) / 1000.0
    val episodePart = if (currentSeason != null || currentEpisode != null) {
        "S${currentSeason ?: 0}E${currentEpisode ?: 0}"
    } else {
        "movie"
    }
    val mediaKey = "${contentId ?: currentVideoId ?: title}|$episodePart|${streamUrl.hashCode()}"
    val audioIdx = _uiState.value.audioTracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)

    _uiState.update {
        it.copy(
            aiSubtitleActive = true,
            aiSubtitleGenerating = true,
            aiSubtitleSourceLang = normalizedLang,
            aiSubtitleError = null,
            aiSubtitleStatus = "Đang khởi tạo TinyASR trên VPS..."
        )
    }

    aiSubtitleJob = scope.launch {
        try {
            val createResult = aiSubtitleClient.createJob(
                serverUrl = baseUrl,
                apiKey = ttsPrefs.vieNeuApiKey,
                mediaKey = mediaKey,
                streamUrl = streamUrl,
                headers = currentHeaders,
                sourceLang = normalizedLang,
                startSec = startSec,
                audioStreamIndex = audioIdx,
                title = movieTitle
            )
            var status = createResult.getOrElse { err ->
                val msg = err.message.orEmpty()
                if (msg.contains("HTTP 400") || msg.contains("disallowed", ignoreCase = true) || msg.contains("invalid", ignoreCase = true)) {
                    Log.w(PlayerRuntimeController.TAG, "VPS rejected URL ($msg); falling back to ExoPlayer Audio-Tap")
                    startAiAudioTapFallback(
                        sourceLangCode = normalizedLang,
                        movieTitle = movieTitle,
                        reasonPrefix = "Link bị chặn VPS • "
                    )
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        aiSubtitleActive = false,
                        aiSubtitleGenerating = false,
                        aiSubtitleStatus = null,
                        aiSubtitleError = msg.ifBlank { "Không tạo được job TinyASR" }
                    )
                }
                return@launch
            }

            activeAiSubtitleJobId = status.jobId
            val syntheticSubtitle = Subtitle(
                id = "ai_vi_${status.jobId}",
                url = "$baseUrl/v1/subtitles/jobs/${status.jobId}.srt",
                lang = "vi",
                addonName = "TinyASR AI",
                addonLogo = null
            )
            var lastRevision = -1
            var appliedInitialChunk = false

            while (isActive) {
                if (status.revision > lastRevision && status.cueCount > 0) {
                    val srtRes = aiSubtitleClient.fetchSrt(baseUrl, ttsPrefs.vieNeuApiKey, status.jobId)
                    val srtBody = srtRes.getOrNull()
                    if (!srtBody.isNullOrBlank()) {
                        val isInitial = !appliedInitialChunk
                        if (isInitial) {
                            cancelAutomaticSubtitleSync()
                            ttsEmbeddedCueBridge.selectInternalTrack(null)
                            _exoPlayer?.let { player ->
                                player.trackSelectionParameters = player.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                            }
                            _uiState.update {
                                it.copy(
                                    selectedAddonSubtitle = syntheticSubtitle,
                                    selectedSubtitleTrackIndex = -1
                                )
                            }
                        }
                        val cueCount = applyProgressiveAiSidecarSrt(
                            subtitle = syntheticSubtitle,
                            rawSrt = srtBody,
                            isInitialChunk = isInitial
                        )
                        if (cueCount > 0) {
                            appliedInitialChunk = true
                            lastRevision = status.revision
                            if (ttsPreferences.current.enabled) {
                                ttsCoordinator.onPlaybackStateChanged(_exoPlayer?.isPlaying == true)
                            }
                        }
                    }
                }

                if (status.status == "completed") {
                    val langLabel = AiSubtitleSourceLang.fromCode(status.detectedLang).label
                    val prefix = if (status.cached) "Đã tải cache phụ đề Việt AI" else "Hoàn tất phụ đề Việt AI"
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = true,
                            aiSubtitleGenerating = false,
                            aiSubtitleError = null,
                            aiSubtitleStatus = "$prefix ($langLabel • ${status.cueCount} câu)"
                        )
                    }
                    break
                }

                if (status.status == "failed") {
                    if (!appliedInitialChunk && (status.retryableWithTap || status.error?.contains("ffmpeg", ignoreCase = true) == true)) {
                        Log.w(PlayerRuntimeController.TAG, "VPS ffmpeg failed (${status.error}); switching to Audio-Tap fallback")
                        activeAiSubtitleJobId = null
                        startAiAudioTapFallback(
                            sourceLangCode = normalizedLang,
                            movieTitle = movieTitle,
                            reasonPrefix = "Chuyển sang nghe trực tiếp • "
                        )
                        return@launch
                    }
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = appliedInitialChunk,
                            aiSubtitleGenerating = false,
                            aiSubtitleStatus = if (appliedInitialChunk) "Đã dừng tạo phần còn lại" else null,
                            aiSubtitleError = status.error ?: "Lỗi tạo phụ đề AI"
                        )
                    }
                    break
                }

                if (status.status == "cancelled") {
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = appliedInitialChunk,
                            aiSubtitleGenerating = false,
                            aiSubtitleStatus = if (appliedInitialChunk) "Đã dừng tạo phần còn lại" else null,
                            aiSubtitleError = "Đã hủy"
                        )
                    }
                    break
                }

                _uiState.update {
                    it.copy(
                        aiSubtitleGenerating = true,
                        aiSubtitleStatus = formatAiSubtitleProgress(status)
                    )
                }

                delay(AI_SUB_POLL_INTERVAL_MS)
                val pollRes = aiSubtitleClient.getJobStatus(baseUrl, ttsPrefs.vieNeuApiKey, status.jobId)
                status = pollRes.getOrElse { err ->
                    Log.w(PlayerRuntimeController.TAG, "TinyASR poll failed: ${err.message}")
                    delay(AI_SUB_POLL_INTERVAL_MS)
                    status
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(PlayerRuntimeController.TAG, "TinyASR flow failed", t)
            _uiState.update {
                it.copy(
                    aiSubtitleGenerating = false,
                    aiSubtitleError = t.message ?: "Lỗi kết nối TinyASR VPS"
                )
            }
        }
    }
}

private fun PlayerRuntimeController.startAiAudioTapFallback(
    sourceLangCode: String,
    movieTitle: String,
    reasonPrefix: String = ""
) {
    val ttsPrefs = ttsPreferences.current
    val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(ttsPrefs.vieNeuServerUrl)
    if (baseUrl.isEmpty()) return

    val channel = Channel<TapPcmChunk>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val collector = AiSubtitleAudioTapCollector { chunk ->
        channel.trySend(chunk)
    }
    val receivedPcmFrames = AtomicLong(0L)
    aiSubtitleTapCollector = collector
    aiSubtitleTapSeekReset.set(false)
    aiSubtitleAudioTapActive = true
    updateTtsPlaybackClock(
        mediaMs = currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L,
        isPlaying = _exoPlayer?.isPlaying == true
    )
    ttsCoordinator.clearStreamingTimelineCues()
    ttsCoordinator.audioTapProcessor.isAiSubtitleTapActive = false
    ttsCoordinator.audioTapProcessor.aiSubtitleTapListener = null
    playbackSpeedAwareAudioSink?.aiSubtitlePcmTapListener = { buf, sr, ch, enc, _ ->
        val count = receivedPcmFrames.incrementAndGet()
        if (count == 1L) {
            _uiState.update {
                it.copy(
                    aiSubtitleGenerating = true,
                    aiSubtitleError = null,
                    aiSubtitleStatus = "Đang nghe âm thanh phim (TinyASR)..."
                )
            }
        }
        val realPosMs = currentTtsPlaybackPositionMs().coerceAtLeast(0L)
        collector.ingestPcm(buf, sr, ch, enc, realPosMs)
    }
    applyTtsForcePcm(!ttsPrefs.preserveTvPassthrough)

    val syntheticSubtitle = Subtitle(
        id = "ai_vi_tap",
        url = "$baseUrl/v1/subtitles/pcm-chunk",
        lang = "vi",
        addonName = "TinyASR Trực tiếp",
        addonLogo = null
    )
    cancelAutomaticSubtitleSync()
    ttsEmbeddedCueBridge.selectInternalTrack(null)
    _exoPlayer?.let { player ->
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }
    _uiState.update {
        it.copy(
            selectedAddonSubtitle = syntheticSubtitle,
            selectedSubtitleTrackIndex = -1,
            aiSubtitleActive = true,
            aiSubtitleGenerating = true,
            aiSubtitleSourceLang = sourceLangCode,
            aiSubtitleError = null,
            aiSubtitleStatus = "${reasonPrefix}Nghe trực tiếp từ trình phát (TinyASR)..."
        )
    }

    aiSubtitleJob = scope.launch {
        val watchdogJob = launch {
            delay(8_000L)
            if (isActive && aiSubtitleAudioTapActive && receivedPcmFrames.get() == 0L && _exoPlayer?.isPlaying == true) {
                _uiState.update {
                    it.copy(
                        aiSubtitleStatus = "Không nhận được PCM (hãy tắt 'Giữ Passthrough HDMI' trong Thuyết minh nếu phim đang xuất AC3/DTS)"
                    )
                }
            }
        }
        var activeLang = sourceLangCode
        val retainedCues = ArrayList<SubtitleSyncCue>(AI_TAP_MAX_RETAINED_CUES)
        var lastDisplayEndMs = 0L
        try {
            for (chunk in channel) {
                if (!isActive || !aiSubtitleAudioTapActive) break
                val prefsNow = ttsPreferences.current
                val res = aiSubtitleClient.transcribePcmChunk(
                    serverUrl = prefsNow.vieNeuServerUrl,
                    apiKey = prefsNow.vieNeuApiKey,
                    pcm16kMonoBytes = chunk.pcm16kMonoBytes,
                    sourceLang = activeLang,
                    startSec = chunk.startMediaMs / 1000.0,
                    title = movieTitle
                )
                val data = res.getOrElse { err ->
                    Log.w(PlayerRuntimeController.TAG, "TinyASR tap chunk failed: ${err.message}")
                    continue
                }
                if (activeLang == "auto" && data.detectedLang.isNotBlank() && data.detectedLang != "auto") {
                    activeLang = data.detectedLang
                }
                if (data.cues.isEmpty()) continue

                val effectiveNowMs = if (_exoPlayer != null) {
                    effectiveSidecarPositionMs()
                } else {
                    chunk.startMediaMs.coerceAtLeast(0L)
                }
                if (aiSubtitleTapSeekReset.getAndSet(false) || lastDisplayEndMs > effectiveNowMs + 6_000L) {
                    retainedCues.clear()
                    lastDisplayEndMs = 0L
                }
                val displayCues = scheduleLiveTapDisplayCues(
                    rawCues = data.cues,
                    nowPosMs = (effectiveNowMs - 80L).coerceAtLeast(0L),
                    previousEndMs = lastDisplayEndMs
                )
                lastDisplayEndMs = displayCues.lastOrNull()?.endTimeMs ?: lastDisplayEndMs

                retainedCues.addAll(displayCues)
                while (retainedCues.size > AI_TAP_MAX_RETAINED_CUES) {
                    retainedCues.removeAt(0)
                }
                applyLiveAiTapCues(syntheticSubtitle, retainedCues.toList())

                val langLabel = AiSubtitleSourceLang.fromCode(activeLang).label
                _uiState.update {
                    it.copy(
                        aiSubtitleGenerating = true,
                        aiSubtitleError = null,
                        aiSubtitleStatus = "Nghe trực tiếp ($langLabel → Việt • ${data.ms}ms)"
                    )
                }

                if (prefsNow.enabled && !_uiState.value.ttsSuppressedByVietnameseAudio) {
                    val spoken = displayCues.joinToString(" ") { it.text.replace('\n', ' ').trim() }.trim()
                    if (spoken.isNotEmpty()) {
                        ttsCoordinator.onLiveCueText(spoken, effectiveNowMs, force = true)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            watchdogJob.cancel()
            channel.close()
        }
    }
}

internal fun scheduleLiveTapDisplayCues(
    rawCues: List<SubtitleSyncCue>,
    nowPosMs: Long,
    previousEndMs: Long
): List<SubtitleSyncCue> {
    if (rawCues.isEmpty()) return emptyList()
    val safeNow = nowPosMs.coerceAtLeast(0L)
    var cursor = previousEndMs.coerceIn(safeNow, safeNow + 1_200L)
    return rawCues.map { cue ->
        val rawDur = (cue.endTimeMs - cue.startTimeMs).coerceIn(1_800L, 3_800L)
        val startMs = cursor
        val endMs = startMs + rawDur
        cursor = endMs + 60L
        cue.copy(startTimeMs = startMs, endTimeMs = endMs)
    }
}

internal fun PlayerRuntimeController.cancelAiVietnameseSubtitle(cancelRemote: Boolean = true) {
    aiSubtitleJob?.cancel()
    aiSubtitleJob = null

    if (aiSubtitleAudioTapActive) {
        aiSubtitleAudioTapActive = false
        aiSubtitleTapSeekReset.set(false)
        playbackSpeedAwareAudioSink?.aiSubtitlePcmTapListener = null
        ttsCoordinator.audioTapProcessor.isAiSubtitleTapActive = false
        ttsCoordinator.audioTapProcessor.aiSubtitleTapListener = null
        aiSubtitleTapCollector?.reset()
        aiSubtitleTapCollector = null
        val state = _uiState.value
        applyTtsForcePcm(state.isTtsEffectivelyActive && !state.ttsSettings.preserveTvPassthrough)
    }

    val jobId = activeAiSubtitleJobId
    activeAiSubtitleJobId = null
    if (cancelRemote && !jobId.isNullOrBlank()) {
        val prefs = ttsPreferences.current
        if (prefs.vieNeuServerUrl.isNotBlank()) {
            scope.launch {
                aiSubtitleClient.cancelJob(prefs.vieNeuServerUrl, prefs.vieNeuApiKey, jobId)
            }
        }
    }
    _uiState.update {
        it.copy(
            aiSubtitleActive = false,
            aiSubtitleGenerating = false,
            aiSubtitleStatus = null,
            aiSubtitleError = null
        )
    }
}

internal fun PlayerRuntimeController.notifyAiSubtitleSeek(positionMs: Long) {
    if (aiSubtitleAudioTapActive) {
        aiSubtitleTapCollector?.reset()
        aiSubtitleTapSeekReset.set(true)
        return
    }
    val state = _uiState.value
    val jobId = activeAiSubtitleJobId
    if (!state.aiSubtitleGenerating || jobId.isNullOrBlank()) return
    val now = SystemClock.elapsedRealtime()
    if (now - aiSubtitleLastPrioritizeAtMs < AI_SUB_PRIORITIZE_DEBOUNCE_MS) return
    aiSubtitleLastPrioritizeAtMs = now
    val prefs = ttsPreferences.current
    if (prefs.vieNeuServerUrl.isBlank()) return
    scope.launch {
        aiSubtitleClient.prioritize(prefs.vieNeuServerUrl, prefs.vieNeuApiKey, jobId, positionMs / 1000.0)
    }
}

private fun isLikelyPublicHttpUrl(url: String): Boolean {
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
        return false
    }
    val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
    if (host.isBlank() || host == "localhost" || host == "127.0.0.1" || host == "::1") return false
    if (host.startsWith("10.") || host.startsWith("192.168.")) return false
    if (host.startsWith("172.")) {
        val second = host.split('.').getOrNull(1)?.toIntOrNull() ?: 0
        if (second in 16..31) return false
    }
    return true
}

private fun formatAiSubtitleProgress(status: AiSubtitleJobStatus): String {
    val langLabel = AiSubtitleSourceLang.fromCode(status.detectedLang).label
    if (status.cueCount <= 0) {
        return "Đang nhận diện thoại ($langLabel)..."
    }
    val fromStr = formatClockMmSs(status.readyFromSec)
    val toStr = formatClockMmSs(status.readyToSec)
    val chunkPart = if (status.totalChunks > 0) " • ${status.completedChunks}/${status.totalChunks}" else ""
    return "TinyASR ($langLabel → Việt): sẵn sàng $fromStr–$toStr$chunkPart"
}

private fun formatClockMmSs(sec: Double): String {
    val total = sec.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
