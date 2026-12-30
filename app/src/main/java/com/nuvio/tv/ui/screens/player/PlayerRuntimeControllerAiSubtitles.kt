package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.HlsManifest
import com.nuvio.tv.core.tts.AiSubtitleClientHlsPrefetcher
import com.nuvio.tv.core.tts.AiSubtitleJobStatus
import com.nuvio.tv.core.tts.AiSubtitleSourceLang
import com.nuvio.tv.core.tts.VieNeuVpsTtsEngine
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

private const val AI_SUB_FAST_POLL_INTERVAL_MS = 100L
private const val AI_SUB_POLL_INTERVAL_MS = 100L
private const val AI_SUB_LONG_POLL_WAIT_MS = 2_000
private const val AI_SUB_PRIORITIZE_DEBOUNCE_MS = 3_000L
private const val AI_PREFETCH_LOOKAHEAD_SEC = 90.0
private const val AI_PREFETCH_OPENING_SEC = 6.0
private const val AI_PREFETCH_CHUNK_SEC = 24.0
private const val AI_PREFETCH_MAX_ERRORS = 4
private const val AI_PREFETCH_UNSUPPORTED_ERROR =
    "Nguồn này chặn VPS và không hỗ trợ tải trước HLS — hãy chọn nguồn phim khác"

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

    val startSec = (currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L) / 1000.0
    val episodePart = if (currentSeason != null || currentEpisode != null) {
        "S${currentSeason ?: 0}E${currentEpisode ?: 0}"
    } else {
        "movie"
    }
    val mediaKey = "${contentId ?: currentVideoId ?: title}|$episodePart|${streamUrl.hashCode()}"
    val audioIdx = _uiState.value.audioTracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)
    val streamHeaders = currentHeaders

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
            val isLikelyBlocked = AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked(streamUrl)
            val createResult = aiSubtitleClient.createJob(
                serverUrl = baseUrl,
                apiKey = ttsPrefs.vieNeuApiKey,
                mediaKey = mediaKey,
                streamUrl = streamUrl,
                headers = streamHeaders,
                sourceLang = normalizedLang,
                startSec = startSec,
                audioStreamIndex = audioIdx,
                title = movieTitle,
                cacheOnly = isLikelyBlocked,
                includeSrt = true
            )
            var status = createResult.getOrElse { err ->
                val msg = err.message.orEmpty()
                if (isLikelyBlocked || msg.contains("HTTP 400") || msg.contains("disallowed", ignoreCase = true) || msg.contains("invalid", ignoreCase = true)) {
                    AiSubtitleClientHlsPrefetcher.markVpsBlocked(streamUrl)
                    Log.w(PlayerRuntimeController.TAG, "VPS rejected URL ($msg); switching to client HLS prefetch")
                    startAiClientHlsPrefetch(
                        sourceLangCode = normalizedLang,
                        movieTitle = movieTitle,
                        mediaKey = mediaKey,
                        streamUrl = streamUrl,
                        headers = streamHeaders,
                        audioStreamIndex = audioIdx,
                        reasonPrefix = "Tải trước HLS • "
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

            if (isLikelyBlocked && (status.cacheMiss || !status.cached)) {
                Log.i(PlayerRuntimeController.TAG, "Blocked-host fast-path cache miss; jumping straight to client HLS prefetch")
                startAiClientHlsPrefetch(
                    sourceLangCode = normalizedLang,
                    movieTitle = movieTitle,
                    mediaKey = mediaKey,
                    streamUrl = streamUrl,
                    headers = streamHeaders,
                    audioStreamIndex = audioIdx,
                    reasonPrefix = "Tải trước HLS • "
                )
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
                    val srtBody = status.inlineSrt?.takeIf { it.isNotBlank() }
                        ?: aiSubtitleClient.fetchSrt(baseUrl, ttsPrefs.vieNeuApiKey, status.jobId).getOrNull()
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
                        AiSubtitleClientHlsPrefetcher.markVpsBlocked(streamUrl)
                        Log.w(PlayerRuntimeController.TAG, "VPS ffmpeg failed (${status.error}); switching to client HLS prefetch")
                        activeAiSubtitleJobId = null
                        startAiClientHlsPrefetch(
                            sourceLangCode = normalizedLang,
                            movieTitle = movieTitle,
                            mediaKey = mediaKey,
                            streamUrl = streamUrl,
                            headers = streamHeaders,
                            audioStreamIndex = audioIdx,
                            reasonPrefix = "Tải trước HLS • "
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

                delay(if (!appliedInitialChunk) AI_SUB_FAST_POLL_INTERVAL_MS else AI_SUB_POLL_INTERVAL_MS)
                val pollRes = aiSubtitleClient.getJobStatus(
                    serverUrl = baseUrl,
                    apiKey = ttsPrefs.vieNeuApiKey,
                    jobId = status.jobId,
                    sinceRev = lastRevision,
                    waitMs = AI_SUB_LONG_POLL_WAIT_MS,
                    includeSrt = true
                )
                status = pollRes.getOrElse { err ->
                    Log.w(PlayerRuntimeController.TAG, "TinyASR poll failed: ${err.message}")
                    delay(1_000L)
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

@OptIn(UnstableApi::class)
private suspend fun PlayerRuntimeController.startAiClientHlsPrefetch(
    sourceLangCode: String,
    movieTitle: String,
    mediaKey: String,
    streamUrl: String,
    headers: Map<String, String>,
    audioStreamIndex: Int = 0,
    reasonPrefix: String = ""
) {
    val ttsPrefs = ttsPreferences.current
    val baseUrl = VieNeuVpsTtsEngine.normalizeBaseUrl(ttsPrefs.vieNeuServerUrl)
    if (baseUrl.isEmpty()) return

    _uiState.update {
        it.copy(
            aiSubtitleActive = true,
            aiSubtitleGenerating = true,
            aiSubtitleError = null,
            aiSubtitleStatus = "${reasonPrefix}Đang phân tích playlist HLS..."
        )
    }

    val hlsManifest = _exoPlayer?.currentManifest as? HlsManifest
    var plan: com.nuvio.tv.core.tts.ParsedVodHls? = null
    var videoPlan: com.nuvio.tv.core.tts.ParsedVodHls? = null
    var planSource = "http"

    if (hlsManifest != null) {
        val activeBaseUri = hlsManifest.mediaPlaylist.baseUri.orEmpty()
        val audioOnlyUrl = AiSubtitleClientHlsPrefetcher
            .pickAudioOnlyUrlFromMultivariant(hlsManifest.multivariantPlaylist)
            ?.takeIf { it.isNotBlank() && it != activeBaseUri }
        if (audioOnlyUrl != null) {
            val candPlan = aiSubtitleHlsPrefetcher
                .resolveVodHls(audioOnlyUrl, headers, readTimeoutSec = 3L)
                .getOrNull()
            if (candPlan != null) {
                plan = candPlan.copy(isAudioOnly = true)
                planSource = "exo-audio"
                val lowVideoUrl = AiSubtitleClientHlsPrefetcher
                    .pickLowestVideoUrlFromMultivariant(hlsManifest.multivariantPlaylist)
                    ?.takeIf { it.isNotBlank() }
                videoPlan = (
                    if (lowVideoUrl != null && lowVideoUrl != activeBaseUri) {
                        aiSubtitleHlsPrefetcher
                            .resolveVodHls(lowVideoUrl, headers, readTimeoutSec = 3L, preferVideoOnly = true)
                            .getOrNull()
                    } else {
                        null
                    }
                    ) ?: AiSubtitleClientHlsPrefetcher.extractParsedVodHlsFromMediaPlaylist(hlsManifest.mediaPlaylist)
            }
        }
        if (plan == null) {
            val ramPlan = AiSubtitleClientHlsPrefetcher.extractParsedVodHlsFromMediaPlaylist(hlsManifest.mediaPlaylist)
            if (ramPlan != null) {
                plan = ramPlan
                planSource = "exo-ram"
            }
        }
    }

    if (plan == null) {
        plan = aiSubtitleHlsPrefetcher.resolveVodHls(streamUrl, headers).getOrNull()
        planSource = "http"
        if (plan != null && plan.isAudioOnly) {
            videoPlan = aiSubtitleHlsPrefetcher
                .resolveVodHls(streamUrl, headers, readTimeoutSec = 3L, preferVideoOnly = true)
                .getOrNull()
        }
    }

    if (plan == null) {
        Log.w(PlayerRuntimeController.TAG, "Client HLS prefetch unsupported (no VOD HlsManifest or HTTP playlist)")
        _uiState.update {
            it.copy(
                aiSubtitleActive = false,
                aiSubtitleGenerating = false,
                aiSubtitleStatus = null,
                aiSubtitleError = AI_PREFETCH_UNSUPPORTED_ERROR
            )
        }
        return
    }
    Log.i(
        PlayerRuntimeController.TAG,
        "Client HLS prefetch plan ready source=$planSource segments=${plan.segments.size} isFmp4=${plan.isFmp4}"
    )

    val syntheticSubtitle = Subtitle(
        id = "ai_vi_prefetch",
        url = "$baseUrl/v1/subtitles/media-chunk",
        lang = "vi",
        addonName = "TinyASR AI (Tải trước)",
        addonLogo = null
    )
    aiSubtitleClientPrefetchActive = true
    aiSubtitlePrefetchSeekMs.set(-1L)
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
            aiSubtitleStatus = "${reasonPrefix}Đang tải trước đoạn mở đầu..."
        )
    }

    val doneIndices = HashSet<Int>()
    val mapCache = ConcurrentHashMap<String, ByteArray>()
    val keyCache = ConcurrentHashMap<String, ByteArray>()
    val videoMapCache = ConcurrentHashMap<String, ByteArray>()
    val videoKeyCache = ConcurrentHashMap<String, ByteArray>()
    val appCacheDir = runCatching { context.cacheDir }.getOrNull()
    var accumulatedCues = emptyList<SubtitleSyncCue>()
    var activeLang = sourceLangCode
    var appliedInitial = false
    var consecutiveErrors = 0
    var readyFromSec: Double? = null
    var readyToSec: Double? = null
    var lastStoryboardSec: Double? = null
    var prefetchedNext: Pair<List<Int>, Deferred<Result<com.nuvio.tv.core.tts.DownloadedMediaChunk>>>? = null

    try {
        while (kotlinx.coroutines.currentCoroutineContext().isActive && aiSubtitleClientPrefetchActive) {
            val seekTargetMs = aiSubtitlePrefetchSeekMs.getAndSet(-1L)
            if (seekTargetMs >= 0L) {
                prefetchedNext?.second?.cancel()
                prefetchedNext = null
            }
            val playPosSec = (
                if (seekTargetMs >= 0L) seekTargetMs
                else (currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L)
                ) / 1000.0

            val curSegIdx = plan.segments.indexOfFirst { (it.startSec + it.durationSec) > playPosSec }
                .let { if (it >= 0) it else plan.segments.lastIndex }

            // Measure contiguous prefetched coverage ahead of current playback position
            var coveredUntilSec = playPosSec
            for (i in curSegIdx until plan.segments.size) {
                if (i !in doneIndices) break
                val segEnd = plan.segments[i].startSec + plan.segments[i].durationSec
                if (segEnd > coveredUntilSec) coveredUntilSec = segEnd
            }

            val targetSec = if (!appliedInitial) AI_PREFETCH_OPENING_SEC else AI_PREFETCH_CHUNK_SEC
            val maxSegs = if (!appliedInitial) 3 else 6
            val nextSegs = AiSubtitleClientHlsPrefetcher.selectNextChunkSegments(
                segments = plan.segments,
                startIndex = curSegIdx,
                doneIndices = doneIndices,
                targetSec = targetSec,
                maxSegments = maxSegs
            )
            if (nextSegs.isEmpty()) {
                val langLabel = AiSubtitleSourceLang.fromCode(activeLang).label
                if (doneIndices.size == plan.segments.size && accumulatedCues.size >= 20 && consecutiveErrors == 0) {
                    val cuesSnapshot = accumulatedCues.toList()
                    val prefsNow = ttsPreferences.current
                    val langSnapshot = activeLang
                    scope.launch {
                        val saved = aiSubtitleClient.saveSharedCache(
                            serverUrl = prefsNow.vieNeuServerUrl,
                            apiKey = prefsNow.vieNeuApiKey,
                            mediaKey = mediaKey,
                            title = movieTitle,
                            sourceLang = langSnapshot,
                            audioStreamIndex = audioStreamIndex,
                            cues = cuesSnapshot,
                            complete = true
                        ).getOrDefault(false)
                        if (saved) {
                            Log.i(PlayerRuntimeController.TAG, "Saved Tier 2 shared cache (${cuesSnapshot.size} cues)")
                        }
                    }
                }
                _uiState.update {
                    it.copy(
                        aiSubtitleActive = appliedInitial,
                        aiSubtitleGenerating = false,
                        aiSubtitleError = null,
                        aiSubtitleStatus = "Hoàn tất phụ đề Việt AI ($langLabel • ${accumulatedCues.size} câu)"
                    )
                }
                break
            }

            if (appliedInitial && (coveredUntilSec - playPosSec) >= AI_PREFETCH_LOOKAHEAD_SEC) {
                delay(500L)
                continue
            }

            val nextIds = nextSegs.map { it.index }
            val wantSbNow = AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(
                appliedInitial = appliedInitial,
                chunkStartSec = nextSegs.first().startSec,
                lastStoryboardSec = lastStoryboardSec
            )
            val downloadRes = if (prefetchedNext?.first == nextIds) {
                val def = prefetchedNext!!.second
                prefetchedNext = null
                def.await()
            } else {
                prefetchedNext?.second?.cancel()
                prefetchedNext = null
                aiSubtitleHlsPrefetcher.downloadChunkPayload(
                    plan = plan,
                    chunkSegs = nextSegs,
                    headers = headers,
                    mapCache = mapCache,
                    keyCache = keyCache,
                    cacheDir = appCacheDir,
                    captureStoryboard = wantSbNow,
                    videoPlan = videoPlan,
                    videoMapCache = videoMapCache,
                    videoKeyCache = videoKeyCache
                )
            }
            val downloaded = downloadRes.getOrElse { err ->
                consecutiveErrors++
                Log.w(PlayerRuntimeController.TAG, "HLS prefetch download failed ($consecutiveErrors/$AI_PREFETCH_MAX_ERRORS): ${err.message}")
                if (consecutiveErrors >= AI_PREFETCH_MAX_ERRORS) {
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = appliedInitial,
                            aiSubtitleGenerating = false,
                            aiSubtitleError = if (!appliedInitial) AI_PREFETCH_UNSUPPORTED_ERROR else "Dừng tải trước HLS: ${err.message}"
                        )
                    }
                    break
                }
                delay(1_000L)
                continue
            }

            // Pipeline download of chunk N+1 in parallel while VPS decodes/translates chunk N
            val speculativeDone = HashSet<Int>(doneIndices.size + downloaded.segments.size).apply {
                addAll(doneIndices)
                downloaded.segments.forEach { add(it.index) }
            }
            val upcomingSegs = AiSubtitleClientHlsPrefetcher.selectNextChunkSegments(
                segments = plan.segments,
                startIndex = curSegIdx,
                doneIndices = speculativeDone,
                targetSec = AI_PREFETCH_CHUNK_SEC,
                maxSegments = 6
            )
            if (upcomingSegs.isNotEmpty() && (upcomingSegs.first().startSec - playPosSec) < AI_PREFETCH_LOOKAHEAD_SEC) {
                val upcomingIds = upcomingSegs.map { it.index }
                if (prefetchedNext?.first != upcomingIds) {
                    prefetchedNext?.second?.cancel()
                    val chunkStartForSpec = downloaded.segments.first().startSec
                    val specLastSbSec = if (downloaded.storyboardJpeg != null) chunkStartForSpec else lastStoryboardSec
                    val upcomingWantSb = AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(
                        appliedInitial = true,
                        chunkStartSec = upcomingSegs.first().startSec,
                        lastStoryboardSec = specLastSbSec
                    )
                    prefetchedNext = upcomingIds to scope.async(Dispatchers.IO) {
                        aiSubtitleHlsPrefetcher.downloadChunkPayload(
                            plan = plan,
                            chunkSegs = upcomingSegs,
                            headers = headers,
                            mapCache = mapCache,
                            keyCache = keyCache,
                            cacheDir = appCacheDir,
                            captureStoryboard = upcomingWantSb,
                            videoPlan = videoPlan,
                            videoMapCache = videoMapCache,
                            videoKeyCache = videoKeyCache
                        )
                    }
                }
            }

            val chunkStartSec = downloaded.segments.first().startSec
            val chunkEndSec = downloaded.segments.last().let { it.startSec + it.durationSec }
            val prefsNow = ttsPreferences.current
            val res = aiSubtitleClient.transcribeMediaChunk(
                serverUrl = prefsNow.vieNeuServerUrl,
                apiKey = prefsNow.vieNeuApiKey,
                mediaBytes = downloaded.bytes,
                ext = downloaded.ext,
                sourceLang = activeLang,
                startSec = chunkStartSec,
                title = movieTitle,
                mediaKey = mediaKey,
                isOpening = !appliedInitial,
                storyboardJpeg = downloaded.storyboardJpeg
            )
            val data = res.getOrElse { err ->
                consecutiveErrors++
                Log.w(PlayerRuntimeController.TAG, "HLS prefetch VPS chunk failed ($consecutiveErrors/$AI_PREFETCH_MAX_ERRORS): ${err.message}")
                if (consecutiveErrors >= AI_PREFETCH_MAX_ERRORS) {
                    _uiState.update {
                        it.copy(
                            aiSubtitleActive = appliedInitial,
                            aiSubtitleGenerating = false,
                            aiSubtitleError = err.message ?: "Lỗi xử lý đoạn HLS trên VPS"
                        )
                    }
                    break
                }
                delay(1_000L)
                continue
            }

            consecutiveErrors = 0
            if (downloaded.storyboardJpeg != null) {
                lastStoryboardSec = chunkStartSec
            }
            for (seg in downloaded.segments) {
                doneIndices.add(seg.index)
            }
            if (activeLang == "auto" && data.detectedLang.isNotBlank() && data.detectedLang != "auto") {
                activeLang = data.detectedLang
            }

            val windowStartMs = (chunkStartSec * 1000.0).toLong().coerceAtLeast(0L)
            val windowEndMs = (chunkEndSec * 1000.0).toLong().coerceAtLeast(windowStartMs + 1L)
            accumulatedCues = AiSubtitleClientHlsPrefetcher.mergePrefetchedCues(
                existing = accumulatedCues,
                incoming = data.cues,
                windowStartMs = windowStartMs,
                windowEndMs = windowEndMs
            )

            if (accumulatedCues.isNotEmpty()) {
                val isInitial = !appliedInitial
                val appliedCount = applyProgressiveAiCues(
                    subtitle = syntheticSubtitle,
                    cues = accumulatedCues,
                    isInitialChunk = isInitial
                )
                if (appliedCount > 0 && isInitial) {
                    appliedInitial = true
                    if (ttsPreferences.current.enabled) {
                        ttsCoordinator.onPlaybackStateChanged(_exoPlayer?.isPlaying == true)
                    }
                }
            }

            readyFromSec = readyFromSec?.let { minOf(it, chunkStartSec) } ?: chunkStartSec
            readyToSec = readyToSec?.let { maxOf(it, chunkEndSec) } ?: chunkEndSec
            val langLabel = AiSubtitleSourceLang.fromCode(activeLang).label
            _uiState.update {
                it.copy(
                    aiSubtitleGenerating = true,
                    aiSubtitleError = null,
                    aiSubtitleStatus = "TinyASR tải trước ($langLabel → Việt): sẵn sàng ${formatClockMmSs(readyFromSec ?: 0.0)}–${formatClockMmSs(readyToSec ?: 0.0)}"
                )
            }
        }
    } finally {
        prefetchedNext?.second?.cancel()
        prefetchedNext = null
        aiSubtitleClientPrefetchActive = false
        aiSubtitlePrefetchSeekMs.set(-1L)
    }
}

internal fun PlayerRuntimeController.cancelAiVietnameseSubtitle(cancelRemote: Boolean = true) {
    aiSubtitleJob?.cancel()
    aiSubtitleJob = null
    aiSubtitleClientPrefetchActive = false
    aiSubtitlePrefetchSeekMs.set(-1L)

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
    if (aiSubtitleClientPrefetchActive) {
        aiSubtitlePrefetchSeekMs.set(positionMs.coerceAtLeast(0L))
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
