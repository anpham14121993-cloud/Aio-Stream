package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import com.nuvio.tv.core.tts.AiSubtitleJobStatus
import com.nuvio.tv.core.tts.AiSubtitleSourceLang
import com.nuvio.tv.core.tts.VieNeuVpsTtsEngine
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val AI_SUB_POLL_INTERVAL_MS = 1_500L
private const val AI_SUB_PRIORITIZE_DEBOUNCE_MS = 3_000L

internal fun PlayerRuntimeController.startAiVietnameseSubtitle(sourceLangCode: String = "auto") {
    val streamUrl = currentStreamUrl.trim()
    if (!streamUrl.startsWith("http://", ignoreCase = true) &&
        !streamUrl.startsWith("https://", ignoreCase = true)
    ) {
        _uiState.update {
            it.copy(
                aiSubtitleGenerating = false,
                aiSubtitleError = "Chỉ hỗ trợ luồng phim HTTP/HTTPS",
                aiSubtitleStatus = null
            )
        }
        return
    }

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

    val startSec = (currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L) / 1000.0
    val episodePart = if (currentSeason != null || currentEpisode != null) {
        "S${currentSeason ?: 0}E${currentEpisode ?: 0}"
    } else {
        "movie"
    }
    val mediaKey = "${contentId ?: currentVideoId ?: title}|$episodePart|${streamUrl.hashCode()}"
    val movieTitle = listOfNotNull(
        title.takeIf { it.isNotBlank() },
        currentEpisodeTitle?.takeIf { it.isNotBlank() }
    ).joinToString(" - ")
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
                _uiState.update {
                    it.copy(
                        aiSubtitleActive = false,
                        aiSubtitleGenerating = false,
                        aiSubtitleStatus = null,
                        aiSubtitleError = err.message ?: "Không tạo được job TinyASR"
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

                if (status.status == "failed" || status.status == "cancelled") {
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = appliedInitialChunk,
                            aiSubtitleGenerating = false,
                            aiSubtitleStatus = if (appliedInitialChunk) "Đã dừng tạo phần còn lại" else null,
                            aiSubtitleError = status.error ?: if (status.status == "cancelled") "Đã hủy" else "Lỗi tạo phụ đề AI"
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

internal fun PlayerRuntimeController.cancelAiVietnameseSubtitle(cancelRemote: Boolean = true) {
    aiSubtitleJob?.cancel()
    aiSubtitleJob = null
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
