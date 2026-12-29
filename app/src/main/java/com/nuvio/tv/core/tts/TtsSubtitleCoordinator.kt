package com.nuvio.tv.core.tts

import android.content.Context
import android.os.SystemClock
import com.nuvio.tv.ui.screens.player.SubtitleSyncCue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Orchestrates subtitle dubbing:
 * - Timeline mode (55 ms tick + immediate event-driven refill, rolling sliding-window prefetch)
 * - Live-cue fallback (for embedded ExoPlayer / MPV tracks without advance cue lists, with rolling pre-warming)
 * - Asymmetric movie audio ducking (180 ms duck down, 900 ms smooth restore)
 * - Shared single-flight synthesis (`inFlightPrefetches`).
 */
class TtsSubtitleCoordinator(
    context: Context,
    val preferences: TtsPreferencesStore,
    private val positionProviderMs: () -> Long,
    private val onDuckVolumeChanged: (Float) -> Unit,
    private val subtitleOffsetMsProvider: () -> Long = { 0L }
) {
    private val appContext = context.applicationContext
    private val ttsErrorHandler = CoroutineExceptionHandler { _, _ ->
        // Non-fatal TTS synthesis/network errors must never tear down video playback.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + ttsErrorHandler)

    val pitchAnalyzer = VoicePitchAnalyzer()
    val audioTapProcessor = TtsAudioTapProcessor(pitchAnalyzer, positionProviderMs)

    private val vieNeuEngine = VieNeuVpsTtsEngine(appContext)
    private val googleEngine = GoogleTranslateTtsEngine(appContext)

    private val _runtimeStatus = MutableStateFlow<String?>(null)
    val runtimeStatus: StateFlow<String?> = _runtimeStatus.asStateFlow()

    private fun publishRuntimeStatus(msg: String?) {
        _runtimeStatus.value = msg
        TtsDiagnosticsState.statusMessage.value = msg
    }

    private data class SynthesizedClipResult(
        val file: File,
        val backend: TtsBackendType
    )

    private data class PrefetchedClip(
        val key: String,
        val cueStartMs: Long,
        val cueEndMs: Long,
        val file: File,
        val backend: TtsBackendType,
        val voiceId: String,
        val resolvedGender: SpeakerGender,
        val usedPitchHint: Boolean,
        val speakableText: String,
        val emotionTag: String? = null,
        val hasEllipsis: Boolean = false
    )

    private data class PrefetchFailureState(
        val failures: Int,
        val retryAfterElapsedMs: Long
    )

    private data class PendingLiveCue(
        val cueKey: String,
        val text: String,
        val positionMs: Long,
        val gender: SpeakerGender,
        val voiceId: String,
        val speechSpeed: Float,
        val ttsVolumePercent: Int,
        val force: Boolean,
        val emotionTag: String? = null,
        val hasEllipsis: Boolean = false,
        val onlinePrefetchDeferred: Deferred<SynthesizedClipResult?>? = null
    )

    private val prefetchedClips = ConcurrentHashMap<String, PrefetchedClip>()
    private val inFlightPrefetches = ConcurrentHashMap<String, Deferred<SynthesizedClipResult?>>()
    private val prefetchFailures = ConcurrentHashMap<String, PrefetchFailureState>()
    private val refillSignal = Channel<Unit>(Channel.CONFLATED)
    private val timelineLock = Any()
    private val lookaheadLock = Any()
    private val triggeredLock = Any()
    private val triggeredCueKeys = LinkedHashSet<String>(128)
    private val parsedCueCacheLock = Any()
    private val parsedCueCache = object : LinkedHashMap<String, ParsedSubtitleCueText>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedSubtitleCueText>?): Boolean =
            size > MAX_PARSED_CUE_CACHE
    }
    private val liveQueueLock = Any()
    private val livePendingQueue = ArrayDeque<PendingLiveCue>()
    private val streamingTimelineBuffer = ArrayList<SubtitleSyncCue>(256)
    private var streamingTimelineDirty = false
    private val released = AtomicBoolean(false)

    @Volatile
    private var timelineCues: List<SubtitleSyncCue> = emptyList()

    @Volatile
    private var lastTimelinePosMs: Long = -1L

    @Volatile
    private var lastLiveRawText: String? = null

    @Volatile
    private var lastLiveCueText: String? = null

    @Volatile
    private var lastLiveTriggerAtMs: Long = 0L

    @Volatile
    private var lastSynthesisSignature: String? = null

    @Volatile
    private var isPlayerPlaying = false

    @Volatile
    private var isSpeaking = false

    @Volatile
    private var suppressedByVietnameseAudio = false

    private var lookaheadJob: Job? = null
    private var liveWorkerJob: Job? = null
    private var duckAnimJob: Job? = null
    private var currentDuckFactor = 1.0f

    @Volatile
    private var lastPlaybackPathTag: String? = null

    private val urgentSynthWaiters = AtomicInteger(0)
    private val playedCount = AtomicInteger(0)
    private val skippedLateCount = AtomicInteger(0)

    private val playerQueue = TtsAudioPlayerQueue(
        context = appContext,
        onSpeakingStateChanged = { speaking ->
            isSpeaking = speaking
            scheduleDuckTransition()
        },
        onPlaybackError = { err ->
            publishRuntimeStatus("Lỗi phát âm thanh TTS ($err)")
        },
        currentPositionMsProvider = {
            (positionProviderMs() + subtitleOffsetMsProvider()).coerceAtLeast(0L)
        },
        onItemSkipped = { _ ->
            skippedLateCount.incrementAndGet()
        },
        onItemPlayed = {
            playedCount.incrementAndGet()
        },
        onPlaybackPathResolved = { pathTag ->
            lastPlaybackPathTag = pathTag
            val currentSettings = effectiveSettings()
            if (currentSettings.enabled) {
                val activeVoice = TtsVoiceCatalog.findVoice(resolveVoiceId(currentSettings, SpeakerGender.UNSPECIFIED))
                if (activeVoice.backend == TtsBackendType.GOOGLE_TRANSLATE) {
                    publishGoogleStatus(voice = activeVoice)
                }
            }
        }
    )

    private fun effectiveSettings(base: TtsSettingsState = preferences.current): TtsSettingsState =
        if (suppressedByVietnameseAudio && base.enabled) base.copy(enabled = false) else base

    fun setSuppressedByVietnameseAudio(suppressed: Boolean) {
        if (released.get()) return
        val changed = suppressedByVietnameseAudio != suppressed
        suppressedByVietnameseAudio = suppressed
        if (changed) {
            onSettingsUpdated(preferences.current)
        }
    }

    fun onSettingsUpdated(rawSettings: TtsSettingsState) {
        val settings = effectiveSettings(rawSettings)
        audioTapProcessor.isTapActive = settings.enabled && settings.dualVoiceEnabled && !settings.preserveTvPassthrough
        playerQueue.updateVolumePercent(settings.ttsVolumePercent)

        if (!settings.enabled) {
            clearLiveQueue()
            stopLookahead()
            playerQueue.clearAndStop()
            cancelAllPrefetches()
            clearTriggeredKeys()
            pitchAnalyzer.reset()
            publishRuntimeStatus(
                if (rawSettings.enabled && suppressedByVietnameseAudio) {
                    "Tự động tắt • Phim đã có âm thanh tiếng Việt"
                } else {
                    null
                }
            )
        } else {
            val sig = synthesisSignatureFor(settings)
            val prevSig = lastSynthesisSignature
            lastSynthesisSignature = sig
            if (prevSig != null && prevSig != sig) {
                cancelAllPrefetches()
                clearTriggeredKeys()
                lastLiveCueText = null
                lastLiveRawText = null
            }
            ensureLookaheadRunningIfNeeded()
            requestRollingRefill()
            val activeVoice = TtsVoiceCatalog.findVoice(resolveVoiceId(settings, SpeakerGender.UNSPECIFIED))
            if (isVieNeuActive(settings)) {
                publishVieNeuStatus(activeVoice)
            } else {
                publishGoogleStatus(voice = activeVoice)
            }
        }
        scheduleDuckTransition()
    }

    private fun parseCueCached(rawText: String): ParsedSubtitleCueText {
        synchronized(parsedCueCacheLock) {
            parsedCueCache[rawText]?.let { return it }
        }
        val parsed = VietnameseTextNormalizer.parseAndCleanCue(rawText)
        synchronized(parsedCueCacheLock) {
            parsedCueCache[rawText] = parsed
        }
        return parsed
    }

    private fun clearParsedCueCache() {
        synchronized(parsedCueCacheLock) {
            parsedCueCache.clear()
        }
    }

    private fun isVieNeuActive(settings: TtsSettingsState): Boolean {
        if (settings.vieNeuServerUrl.isBlank()) return false
        val primary = TtsVoiceCatalog.findVoice(settings.primaryVoiceId).backend == TtsBackendType.VIENEU_VPS
        if (!settings.dualVoiceEnabled) return primary
        return primary ||
            TtsVoiceCatalog.findVoice(settings.maleVoiceId).backend == TtsBackendType.VIENEU_VPS ||
            TtsVoiceCatalog.findVoice(settings.femaleVoiceId).backend == TtsBackendType.VIENEU_VPS
    }

    private fun synthesisSignatureFor(settings: TtsSettingsState): String =
        "${settings.dualVoiceEnabled}|${settings.primaryVoiceId}|${settings.maleVoiceId}|${settings.femaleVoiceId}|" +
            "${settings.vieNeuServerUrl}|${settings.vieNeuApiKey.hashCode()}"

    fun updateTimelineCues(cues: List<SubtitleSyncCue>) {
        if (released.get()) return
        val merged = AssDialogueParser.mergeSimultaneousCues(cues)
        synchronized(timelineLock) {
            streamingTimelineBuffer.clear()
            streamingTimelineDirty = false
            timelineCues = merged
        }
        clearTriggeredKeys()
        clearParsedCueCache()
        lastTimelinePosMs = -1L
        cancelAllPrefetches()
        ensureLookaheadRunningIfNeeded()
        requestRollingRefill()
    }

    /**
     * Incrementally replaces the timeline cue list as progressive AI subtitles arrive
     * without resetting triggered keys, parsed cache, or in-flight VieNeu TTS prefetches.
     */
    fun mergeProgressiveTimelineCues(cues: List<SubtitleSyncCue>) {
        if (released.get()) return
        val merged = AssDialogueParser.mergeSimultaneousCues(cues)
        synchronized(timelineLock) {
            streamingTimelineBuffer.clear()
            streamingTimelineDirty = false
            timelineCues = merged
        }
        ensureLookaheadRunningIfNeeded()
        requestRollingRefill()
    }

    /**
     * Incrementally ingests ASS/SSA cues extracted on-the-fly from MKV containers when `useLibass = true`.
     * Bounded and O(1) amortized under [timelineLock]; snapshot sorting/copying happens lazily on read.
     */
    fun appendStreamingTimelineCue(cue: SubtitleSyncCue) {
        if (released.get()) return
        val parsed = parseCueCached(cue.text)
        if (parsed.speakableText.isBlank()) return

        val shouldStartLookahead = synchronized(timelineLock) {
            val lastIdx = streamingTimelineBuffer.lastIndex
            if (lastIdx >= 0) {
                val last = streamingTimelineBuffer[lastIdx]
                if (kotlin.math.abs(last.startTimeMs - cue.startTimeMs) <= 120L) {
                    if (last.text == cue.text) return
                    streamingTimelineBuffer[lastIdx] = last.copy(
                        endTimeMs = maxOf(last.endTimeMs, cue.endTimeMs),
                        text = "${last.text}\n${cue.text}"
                    )
                    streamingTimelineDirty = true
                    return@synchronized streamingTimelineBuffer.size == 1
                }
            }
            if (streamingTimelineBuffer.size >= MAX_STREAMING_TIMELINE_CUES) {
                return
            }
            if (lastIdx < 0 || cue.startTimeMs >= streamingTimelineBuffer[lastIdx].startTimeMs) {
                streamingTimelineBuffer.add(cue)
            } else {
                val insertAt = findInsertionIndex(streamingTimelineBuffer, cue.startTimeMs)
                streamingTimelineBuffer.add(insertAt, cue)
            }
            streamingTimelineDirty = true
            streamingTimelineBuffer.size == 1 || lookaheadJob?.isActive != true
        }
        if (effectiveSettings().enabled) {
            if (shouldStartLookahead) {
                refreshStreamingTimelineSnapshot()
                ensureLookaheadRunningIfNeeded()
            }
            requestRollingRefill()
        }
    }

    fun clearStreamingTimelineCues() {
        val hadCues = synchronized(timelineLock) {
            val nonEmpty = streamingTimelineBuffer.isNotEmpty() || timelineCues.isNotEmpty()
            streamingTimelineBuffer.clear()
            streamingTimelineDirty = false
            timelineCues = emptyList()
            nonEmpty
        }
        if (hadCues) {
            clearTriggeredKeys()
            clearParsedCueCache()
            lastTimelinePosMs = -1L
            cancelAllPrefetches()
            stopLookahead()
        }
    }

    private fun refreshStreamingTimelineSnapshot(): List<SubtitleSyncCue> {
        synchronized(timelineLock) {
            if (streamingTimelineDirty) {
                timelineCues = if (streamingTimelineBuffer.isEmpty()) {
                    emptyList()
                } else {
                    ArrayList(streamingTimelineBuffer)
                }
                streamingTimelineDirty = false
            }
            return timelineCues
        }
    }

    private fun findInsertionIndex(list: List<SubtitleSyncCue>, startTimeMs: Long): Int {
        var lo = 0
        var hi = list.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].startTimeMs <= startTimeMs) {
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return lo
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        val changed = isPlayerPlaying != isPlaying
        isPlayerPlaying = isPlaying
        playerQueue.setMoviePaused(!isPlaying)
        if (!isPlaying) {
            isSpeaking = false
        }
        if (changed) {
            scheduleDuckTransition()
            if (isPlaying) requestRollingRefill()
        }
    }

    fun onSeek(newPosMs: Long) {
        playerQueue.clearAndStop()
        clearTriggeredKeys()
        clearLiveQueue()
        lastLiveRawText = null
        lastLiveCueText = null
        cancelAllPrefetches()
        pitchAnalyzer.reset()

        val effectivePosMs = (newPosMs + subtitleOffsetMsProvider()).coerceAtLeast(0L)
        lastTimelinePosMs = effectivePosMs
        val cues = refreshStreamingTimelineSnapshot()
        if (cues.isNotEmpty()) {
            val idx = findActiveCueIndex(cues, effectivePosMs - 600L)
            if (idx >= 0) {
                markCueTriggered(cueKey(cues[idx], idx))
            }
        }
        requestRollingRefill()
    }

    /**
     * Live cue entry point for embedded ExoPlayer / MPV subtitle text (or immediate trigger when toggling TTS ON).
     * Diffs incremental multi-line updates and preserves rapid back-to-back dialogue via a bounded FIFO worker
     * instead of dropping sentences mid-synthesis.
     */
    fun onLiveCueText(rawText: String, positionMs: Long, force: Boolean = false) {
        val settings = effectiveSettings()
        if (!settings.enabled) return
        if (!isPlayerPlaying && !force) return
        if (timelineCues.isNotEmpty() && !force) return

        val now = System.currentTimeMillis()
        val prevRaw = lastLiveRawText
        val deltaText = if (force) {
            rawText
        } else {
            extractDeltaLiveText(
                previousRawText = prevRaw,
                newRawText = rawText,
                withinWindow = prevRaw != null && (now - lastLiveTriggerAtMs) <= LIVE_DELTA_WINDOW_MS
            )
        }
        lastLiveRawText = rawText
        if (deltaText.isBlank()) return

        val parsed = VietnameseTextNormalizer.parseAndCleanCue(deltaText)
        if (parsed.speakableText.isBlank()) return

        if (!force && parsed.speakableText == lastLiveCueText && (now - lastLiveTriggerAtMs) < LIVE_DEDUP_MS) {
            return
        }
        lastLiveCueText = parsed.speakableText
        lastLiveTriggerAtMs = now

        val cueKey = "live_${positionMs}_${sha256Short(parsed.speakableText)}"
        val targetGender = resolveGenderForSpan(settings, parsed.tagGender, positionMs - 800L, positionMs + 800L)
        val voiceId = resolveVoiceId(settings, targetGender)

        val voiceOption = TtsVoiceCatalog.findVoice(voiceId)
        val onlinePrefetch = scope.async {
            if (voiceOption.backend == TtsBackendType.VIENEU_VPS && settings.vieNeuServerUrl.isNotBlank()) {
                vieNeuEngine.synthesizeToWav(
                    text = parsed.rawCleanedText,
                    remoteVoiceId = voiceOption.remoteVoiceId ?: voiceOption.id,
                    serverUrl = settings.vieNeuServerUrl,
                    apiKey = settings.vieNeuApiKey
                )?.let { SynthesizedClipResult(it, TtsBackendType.VIENEU_VPS) }
            } else {
                googleEngine.synthesizeToMp3(parsed.phrasedText)?.let {
                    SynthesizedClipResult(it, TtsBackendType.GOOGLE_TRANSLATE)
                }
            }
        }

        val item = PendingLiveCue(
            cueKey = cueKey,
            text = parsed.speakableText,
            positionMs = positionMs,
            gender = targetGender,
            voiceId = voiceId,
            speechSpeed = settings.speechSpeed,
            ttsVolumePercent = settings.ttsVolumePercent,
            force = force,
            emotionTag = parsed.emotion,
            hasEllipsis = parsed.hasEllipsis,
            onlinePrefetchDeferred = onlinePrefetch
        )

        synchronized(liveQueueLock) {
            if (livePendingQueue.lastOrNull()?.text == item.text) {
                onlinePrefetch?.cancel()
                return
            }
            while (livePendingQueue.size >= MAX_PENDING_LIVE_CUES) {
                livePendingQueue.removeFirst().onlinePrefetchDeferred?.cancel()
            }
            livePendingQueue.addLast(item)
        }
        ensureLiveWorkerRunning()
    }

    private fun ensureLiveWorkerRunning() {
        synchronized(liveQueueLock) {
            if (released.get() || liveWorkerJob?.isActive == true) return
            liveWorkerJob = scope.launch {
                while (isActive && !released.get()) {
                    val nextItem = synchronized(liveQueueLock) {
                        if (livePendingQueue.isEmpty()) null else livePendingQueue.removeFirst()
                    } ?: break

                    val currentSettings = effectiveSettings()
                    if (!currentSettings.enabled) {
                        nextItem.onlinePrefetchDeferred?.cancel()
                        continue
                    }
                    if (!isPlayerPlaying && !nextItem.force) {
                        nextItem.onlinePrefetchDeferred?.cancel()
                        continue
                    }

                    val prewarmedOnline = nextItem.onlinePrefetchDeferred?.let { deferred ->
                        runCatching { deferred.await() }.getOrNull()
                    }
                    val result = if (prewarmedOnline != null && prewarmedOnline.file.exists() && prewarmedOnline.file.length() > 64L) {
                        val activeVoice = TtsVoiceCatalog.findVoice(nextItem.voiceId)
                        when (prewarmedOnline.backend) {
                            TtsBackendType.VIENEU_VPS -> publishVieNeuStatus(activeVoice)
                            TtsBackendType.GOOGLE_TRANSLATE -> publishGoogleStatus(voice = activeVoice)
                        }
                        prewarmedOnline
                    } else {
                        synthesizeClipWithFallback(
                            cueKey = nextItem.cueKey,
                            text = nextItem.text,
                            voiceId = nextItem.voiceId,
                            gender = nextItem.gender,
                            speechSpeed = nextItem.speechSpeed,
                            ttsVolumePercent = nextItem.ttsVolumePercent,
                            targetWindowMs = null,
                            shouldAbort = {
                                released.get() ||
                                    !effectiveSettings().enabled ||
                                    (!isPlayerPlaying && !nextItem.force)
                            }
                        )
                    } ?: continue

                    val latestSettings = effectiveSettings()
                    if (latestSettings.enabled && (isPlayerPlaying || nextItem.force)) {
                        playerQueue.enqueue(
                            buildPlaybackItem(
                                cueKey = nextItem.cueKey,
                                audioFile = result.file,
                                backend = result.backend,
                                speakableText = nextItem.text,
                                emotionTag = nextItem.emotionTag,
                                hasEllipsis = nextItem.hasEllipsis,
                                settings = latestSettings,
                                cueStartMs = nextItem.positionMs,
                                cueEndMs = nextItem.positionMs + 2200L
                            )
                        )
                    }
                }
            }
        }
    }

    private fun clearLiveQueue() {
        synchronized(liveQueueLock) {
            while (livePendingQueue.isNotEmpty()) {
                livePendingQueue.removeFirst().onlinePrefetchDeferred?.cancel()
            }
            liveWorkerJob?.cancel()
            liveWorkerJob = null
        }
    }

    private fun markCueTriggered(key: String) {
        synchronized(triggeredLock) {
            if (triggeredCueKeys.size >= MAX_TRIGGERED_KEYS) {
                val it = triggeredCueKeys.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            triggeredCueKeys.add(key)
        }
    }

    private fun isCueTriggered(key: String): Boolean = synchronized(triggeredLock) {
        key in triggeredCueKeys
    }

    private fun clearTriggeredKeys() {
        synchronized(triggeredLock) {
            triggeredCueKeys.clear()
        }
    }

    private fun requestRollingRefill() {
        if (!released.get()) {
            refillSignal.trySend(Unit)
        }
    }

    private fun ensureLookaheadRunningIfNeeded() {
        val settings = effectiveSettings()
        val cues = refreshStreamingTimelineSnapshot()
        if (released.get() || !settings.enabled || cues.isEmpty()) {
            stopLookahead()
            return
        }
        synchronized(lookaheadLock) {
            if (released.get() || lookaheadJob?.isActive == true) return
            lookaheadJob = scope.launch {
                while (isActive && !released.get() && effectiveSettings().enabled) {
                    val currentCues = refreshStreamingTimelineSnapshot()
                    if (currentCues.isEmpty()) break
                    val posMs = (positionProviderMs() + subtitleOffsetMsProvider()).coerceAtLeast(0L)
                    processTimelineTick(posMs, effectiveSettings(), triggerPlayback = isPlayerPlaying)
                    withTimeoutOrNull(LOOKAHEAD_TICK_MS) {
                        refillSignal.receive()
                    }
                }
            }
        }
    }

    private fun stopLookahead() {
        synchronized(lookaheadLock) {
            lookaheadJob?.cancel()
            lookaheadJob = null
        }
    }

    private fun processTimelineTick(
        posMs: Long,
        settings: TtsSettingsState,
        triggerPlayback: Boolean
    ) {
        val cues = refreshStreamingTimelineSnapshot()
        if (cues.isEmpty()) return

        if (lastTimelinePosMs >= 0L && posMs + 1500L < lastTimelinePosMs) {
            clearTriggeredKeys()
        }
        lastTimelinePosMs = posMs

        if (settings.dualVoiceEnabled && !settings.preserveTvPassthrough) {
            pitchAnalyzer.refreshEstimation()
        }

        // Prune expired prefetched clips so stale synthesis never accumulates.
        val iterator = prefetchedClips.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.cueEndMs + PLAY_LATE_TOLERANCE_MS < posMs) {
                iterator.remove()
            }
        }
        if (prefetchFailures.size > MAX_TRIGGERED_KEYS) {
            prefetchFailures.clear()
        }

        // 1. Trigger all due chronological cues ONLY when actively playing.
        if (triggerPlayback) {
            val triggeredSnapshot = synchronized(triggeredLock) { triggeredCueKeys.toSet() }
            val dueIndices = findDueTimelineIndices(
                cues = cues,
                posMs = posMs,
                leadMs = if (playerQueue.queueDepth() == 0) TRIGGER_LEAD_MS else 90L,
                lateWindowMs = MAX_LATE_TRIGGER_MS,
                triggeredKeys = triggeredSnapshot,
                hasPrefetchedClip = { key -> prefetchedClips.containsKey(key) },
                maxResults = 3
            )
            for (idx in dueIndices) {
                val cue = cues[idx]
                val key = cueKey(cue, idx)
                markCueTriggered(key)
                val nextCueStartMs = cues.getOrNull(idx + 1)?.startTimeMs
                triggerTimelineCue(cue, key, nextCueStartMs, settings)
            }
        }

        // 2. Rolling prefetch ("tải trước cuốn chiếu"):
        //    - VieNeu VPS uses strict single-lane prefetch (1p x 4t measured +60% faster than 2 concurrent).
        //    - Google Online uses bounded concurrent HTTP downloads.
        val vieNeuMode = isVieNeuActive(settings)
        if (vieNeuMode && urgentSynthWaiters.get() > 0) {
            return
        }
        val activePrefetchCap = if (vieNeuMode) VIENEU_MAX_CONCURRENT_PREFETCHES else GOOGLE_MAX_CONCURRENT_PREFETCHES
        val maxWindowCues = if (vieNeuMode) VIENEU_ROLLING_WINDOW_CUES else GOOGLE_ROLLING_WINDOW_CUES
        val lookaheadMs = if (vieNeuMode) VIENEU_ROLLING_LOOKAHEAD_MS else GOOGLE_ROLLING_LOOKAHEAD_MS

        // Dual-voice pitch correction: if an already-prefetched clip's gender flipped before playback, invalidate & re-fetch it.
        if (settings.dualVoiceEnabled) {
            val horizonMs = posMs + lookaheadMs
            val firstScanIdx = findWindowStartIndexIn(cues, posMs)
            for (i in firstScanIdx until cues.size) {
                if (vieNeuMode && urgentSynthWaiters.get() > 0) return
                if (inFlightPrefetches.size >= activePrefetchCap) break
                val cue = cues[i]
                if (cue.startTimeMs > horizonMs) break
                if (cue.endTimeMs < posMs) continue
                val key = cueKey(cue, i)
                val existing = prefetchedClips[key] ?: continue
                val parsed = parseCueCached(cue.text)
                if (parsed.speakableText.isBlank()) continue
                val desiredGender = resolveGenderForSpan(settings, parsed.tagGender, cue.startTimeMs, cue.endTimeMs)
                val desiredVoiceId = resolveVoiceId(settings, desiredGender)
                if (parsed.tagGender == SpeakerGender.UNSPECIFIED &&
                    desiredGender != SpeakerGender.UNSPECIFIED &&
                    existing.voiceId != desiredVoiceId &&
                    posMs < cue.startTimeMs - 150L
                ) {
                    prefetchedClips.remove(key)
                    val nextCueStartMs = cues.getOrNull(i + 1)?.startTimeMs
                    getOrStartPrefetch(cue, key, parsed.speakableText, desiredVoiceId, desiredGender, nextCueStartMs, parsed.emotion, parsed.hasEllipsis, settings, parsed.phrasedText, parsed.rawCleanedText)
                }
            }
        }

        val nowElapsedMs = SystemClock.elapsedRealtime()
        val triggeredSnapshot = synchronized(triggeredLock) { triggeredCueKeys.toSet() }
        val toLaunch = selectRollingPrefetchIndices(
            cues = cues,
            posMs = posMs,
            nowElapsedMs = nowElapsedMs,
            lookaheadMs = lookaheadMs,
            maxWindowCues = maxWindowCues,
            maxConcurrentPrefetches = activePrefetchCap,
            currentInFlightCount = inFlightPrefetches.size,
            isSpeakable = { cue -> parseCueCached(cue.text).speakableText.isNotBlank() },
            isReady = { key -> prefetchedClips.containsKey(key) },
            isInFlight = { key -> inFlightPrefetches.containsKey(key) },
            isTriggered = { key -> key in triggeredSnapshot },
            retryAfterElapsedMs = { key -> prefetchFailures[key]?.retryAfterElapsedMs }
        )

        for (idx in toLaunch) {
            if (vieNeuMode && urgentSynthWaiters.get() > 0) break
            val cue = cues[idx]
            val key = cueKey(cue, idx)
            val parsed = parseCueCached(cue.text)
            if (parsed.speakableText.isBlank()) continue
            val desiredGender = resolveGenderForSpan(settings, parsed.tagGender, cue.startTimeMs, cue.endTimeMs)
            val desiredVoiceId = resolveVoiceId(settings, desiredGender)
            val nextCueStartMs = cues.getOrNull(idx + 1)?.startTimeMs
            getOrStartPrefetch(cue, key, parsed.speakableText, desiredVoiceId, desiredGender, nextCueStartMs, parsed.emotion, parsed.hasEllipsis, settings, parsed.phrasedText, parsed.rawCleanedText)
        }
    }

    private fun triggerTimelineCue(
        cue: SubtitleSyncCue,
        key: String,
        nextCueStartMs: Long?,
        settings: TtsSettingsState
    ) {
        val ready = prefetchedClips.remove(key)
        if (ready != null && ready.file.exists()) {
            playerQueue.enqueue(
                buildPlaybackItem(
                    cueKey = key,
                    audioFile = ready.file,
                    backend = ready.backend,
                    speakableText = ready.speakableText,
                    emotionTag = ready.emotionTag,
                    hasEllipsis = ready.hasEllipsis,
                    settings = settings,
                    cueStartMs = cue.startTimeMs,
                    cueEndMs = cue.endTimeMs
                )
            )
            // Slide rolling prefetch window forward immediately after consuming this clip.
            requestRollingRefill()
            return
        }

        val parsed = parseCueCached(cue.text)
        if (parsed.speakableText.isBlank()) return
        val gender = resolveGenderForSpan(settings, parsed.tagGender, cue.startTimeMs, cue.endTimeMs)
        val voiceId = resolveVoiceId(settings, gender)

        val trackUrgent = isVieNeuActive(settings)
        if (trackUrgent) urgentSynthWaiters.incrementAndGet()
        val deferred = getOrStartPrefetch(cue, key, parsed.speakableText, voiceId, gender, nextCueStartMs, parsed.emotion, parsed.hasEllipsis, settings, parsed.phrasedText, parsed.rawCleanedText)

        scope.launch {
            val result = try {
                deferred.await()
            } finally {
                if (trackUrgent) urgentSynthWaiters.decrementAndGet()
            } ?: return@launch
            prefetchedClips.remove(key)
            requestRollingRefill()

            val latestSettings = effectiveSettings()
            if (latestSettings.enabled && isPlayerPlaying) {
                val nowPos = (positionProviderMs() + subtitleOffsetMsProvider()).coerceAtLeast(0L)
                val queueDepth = playerQueue.queueDepth()
                // Never discard a completed utterance if the audio queue is empty or only playing 1 item.
                val withinWindow = nowPos <= cue.endTimeMs + PLAY_LATE_TOLERANCE_MS || queueDepth <= 1
                if (withinWindow && queueDepth < MAX_PLAYER_QUEUE_DEPTH) {
                    playerQueue.enqueue(
                        buildPlaybackItem(
                            cueKey = key,
                            audioFile = result.file,
                            backend = result.backend,
                            speakableText = parsed.speakableText,
                            emotionTag = parsed.emotion,
                            hasEllipsis = parsed.hasEllipsis,
                            settings = latestSettings,
                            cueStartMs = cue.startTimeMs,
                            cueEndMs = cue.endTimeMs
                        )
                    )
                } else {
                    skippedLateCount.incrementAndGet()
                    publishRuntimeStatus(
                        "Xử lý chậm hơn phụ đề (${(nowPos - cue.endTimeMs).coerceAtLeast(0L)}ms • Đọc:${playedCount.get()} Bỏ:${skippedLateCount.get()})"
                    )
                }
            }
        }
    }

    private fun buildPlaybackItem(
        cueKey: String,
        audioFile: File,
        backend: TtsBackendType,
        speakableText: String,
        emotionTag: String?,
        hasEllipsis: Boolean = false,
        settings: TtsSettingsState,
        cueStartMs: Long,
        cueEndMs: Long
    ): TtsPlaybackItem {
        val base = playbackBaseSpeedFor(backend, settings.speechSpeed)
        return when (backend) {
            TtsBackendType.VIENEU_VPS -> TtsPlaybackItem(
                cueKey = cueKey,
                audioFile = audioFile,
                baseSpeed = base,
                cueStartMs = cueStartMs,
                cueEndMs = cueEndMs,
                pitchShiftRatio = 1.0f,
                applyWarmVoiceEq = false,
                postPauseMs = 48
            )
            TtsBackendType.GOOGLE_TRANSLATE -> {
                val expressive = settings.expressiveVoiceEnabled
                val activeProsody = TtsCueProsodyAnalyzer.analyze(
                    speakableText = speakableText,
                    emotionTag = emotionTag,
                    expressiveEnabled = expressive,
                    hasEllipsis = hasEllipsis
                )
                val speed = if (expressive) {
                    (base * activeProsody.speedMultiplier).coerceIn(0.7f, 2.0f)
                } else {
                    base
                }
                val pitch = if (expressive) {
                    (TtsAudioPostProcessor.GOOGLE_WARM_BASE_PITCH * activeProsody.pitchShiftRatio)
                        .coerceIn(0.92f, 1.08f)
                } else {
                    1.0f
                }
                val hasPrebuiltPauses = audioFile.name.endsWith(".wav", ignoreCase = true)
                TtsPlaybackItem(
                    cueKey = cueKey,
                    audioFile = audioFile,
                    baseSpeed = speed,
                    cueStartMs = cueStartMs,
                    cueEndMs = cueEndMs,
                    pitchShiftRatio = pitch,
                    gainMultiplier = if (expressive) activeProsody.gainMultiplier else 1.0f,
                    applyWarmVoiceEq = expressive,
                    pitchContourDelta = if (expressive) activeProsody.pitchContourDelta else 0.0f,
                    tailGainEnd = if (expressive) activeProsody.tailGainEnd else 1.0f,
                    internalPauseDeltaMs = if (expressive && !hasPrebuiltPauses) activeProsody.internalPauseDeltaMs else 0,
                    postPauseMs = if (expressive) activeProsody.postPauseMs else 48,
                    headSoftAttackMs = if (expressive) activeProsody.headSoftAttackMs else 0
                )
            }
        }
    }

    private fun getOrStartPrefetch(
        cue: SubtitleSyncCue,
        key: String,
        text: String,
        voiceId: String,
        gender: SpeakerGender,
        nextCueStartMs: Long?,
        emotionTag: String?,
        hasEllipsis: Boolean,
        settings: TtsSettingsState,
        googlePhrasedText: String = text,
        rawCleanedText: String = text
    ): Deferred<SynthesizedClipResult?> {
        inFlightPrefetches[key]?.let { existing ->
            if (existing.isActive || existing.isCompleted) return existing
        }

        val deferred = scope.async(start = CoroutineStart.LAZY) {
            try {
                val shouldAbortPrefetch = {
                    val nowPos = (positionProviderMs() + subtitleOffsetMsProvider()).coerceAtLeast(0L)
                    released.get() ||
                        !effectiveSettings().enabled ||
                        nowPos > cue.endTimeMs + PLAY_LATE_TOLERANCE_MS
                }
                if (shouldAbortPrefetch()) return@async null

                val slotMs = computeTimelineSlotWindowMs(cue, nextCueStartMs)
                val result = synthesizeClipWithFallback(
                    cueKey = key,
                    text = text,
                    voiceId = voiceId,
                    gender = gender,
                    speechSpeed = settings.speechSpeed,
                    ttsVolumePercent = settings.ttsVolumePercent,
                    targetWindowMs = slotMs,
                    shouldAbort = shouldAbortPrefetch,
                    googleText = googlePhrasedText,
                    rawCleanedText = rawCleanedText
                )
                if (result != null) {
                    prefetchFailures.remove(key)
                    prefetchedClips[key] = PrefetchedClip(
                        key = key,
                        cueStartMs = cue.startTimeMs,
                        cueEndMs = cue.endTimeMs,
                        file = result.file,
                        backend = result.backend,
                        voiceId = voiceId,
                        resolvedGender = gender,
                        usedPitchHint = settings.dualVoiceEnabled,
                        speakableText = text,
                        emotionTag = emotionTag,
                        hasEllipsis = hasEllipsis
                    )
                } else if (!shouldAbortPrefetch()) {
                    recordPrefetchFailure(key)
                }
                result
            } finally {
                val self = this.coroutineContext[Job] as? Deferred<*>
                if (self != null) {
                    inFlightPrefetches.remove(key, self)
                } else {
                    inFlightPrefetches.remove(key)
                }
                requestRollingRefill()
            }
        }
        val raced = inFlightPrefetches.putIfAbsent(key, deferred)
        if (raced != null) {
            deferred.cancel()
            return raced
        }
        deferred.start()
        return deferred
    }

    private fun recordPrefetchFailure(key: String) {
        val prev = prefetchFailures[key]?.failures ?: 0
        val nextFailures = prev + 1
        val retryAfter = if (nextFailures >= GOOGLE_MAX_PREFETCH_FAILURES) {
            Long.MAX_VALUE
        } else {
            val backoff = min(
                GOOGLE_PREFETCH_BACKOFF_INITIAL_MS shl (nextFailures - 1),
                GOOGLE_PREFETCH_BACKOFF_MAX_MS
            )
            SystemClock.elapsedRealtime() + backoff
        }
        prefetchFailures[key] = PrefetchFailureState(
            failures = nextFailures,
            retryAfterElapsedMs = retryAfter
        )
    }

    private suspend fun synthesizeClipWithFallback(
        cueKey: String,
        text: String,
        voiceId: String,
        gender: SpeakerGender,
        speechSpeed: Float,
        ttsVolumePercent: Int,
        targetWindowMs: Long?,
        shouldAbort: () -> Boolean = { false },
        googleText: String = text,
        rawCleanedText: String = text
    ): SynthesizedClipResult? {
        if (shouldAbort()) return null
        val settings = effectiveSettings()
        val voice = TtsVoiceCatalog.findVoice(voiceId)
        val attempts: List<TtsBackendType> =
            if (voice.backend == TtsBackendType.VIENEU_VPS && settings.vieNeuServerUrl.isNotBlank()) {
                listOf(TtsBackendType.VIENEU_VPS, TtsBackendType.GOOGLE_TRANSLATE)
            } else {
                listOf(TtsBackendType.GOOGLE_TRANSLATE)
            }

        var vieNeuErr: String? = null
        for (backend in attempts) {
            if (shouldAbort()) return null
            val backendText = when (backend) {
                TtsBackendType.VIENEU_VPS -> rawCleanedText
                TtsBackendType.GOOGLE_TRANSLATE -> googleText
            }
            val result = synthesizeWithBackend(
                backend = backend,
                voice = voice,
                text = backendText,
                settings = settings
            )
            if (result != null && result.exists() && result.length() > 64L) {
                when (backend) {
                    TtsBackendType.VIENEU_VPS -> publishVieNeuStatus(voice)
                    TtsBackendType.GOOGLE_TRANSLATE -> publishGoogleStatus(voice = voice, fallbackError = vieNeuErr)
                }
                return SynthesizedClipResult(result, backend)
            }
            if (backend == TtsBackendType.VIENEU_VPS && !shouldAbort()) {
                vieNeuErr = vieNeuEngine.lastErrorMessage()
            }
        }

        if (!shouldAbort()) {
            publishRuntimeStatus(vieNeuErr ?: "Không tạo được giọng đọc (kiểm tra kết nối mạng)")
        }
        return null
    }

    private fun publishVieNeuStatus(voice: TtsVoiceOption) {
        val bufferedCount = prefetchedClips.size + inFlightPrefetches.size
        val statusMsg = if (bufferedCount > 0) {
            "Đang đọc • ${voice.displayName} (VPS 48kHz) • Đệm:$bufferedCount • Đọc:${playedCount.get()}"
        } else {
            "Đang đọc • ${voice.displayName} (VPS 48kHz)"
        }
        publishRuntimeStatus(statusMsg)
    }

    private fun publishGoogleStatus(voice: TtsVoiceOption, fallbackError: String? = null) {
        val bufferedCount = prefetchedClips.size + inFlightPrefetches.size
        val warmTag = if (effectiveSettings().expressiveVoiceEnabled) "Ấm+EQ" else "Online"
        val pathSuffix = lastPlaybackPathTag?.let { " • $it" }.orEmpty()
        val statusMsg = when {
            fallbackError != null ->
                "VieNeu VPS lỗi ($fallbackError) • Dùng Google Dịch$pathSuffix"
            bufferedCount > 0 ->
                "Đang đọc • Google Dịch ($warmTag$pathSuffix) • Đệm:$bufferedCount • Đọc:${playedCount.get()}"
            else ->
                "Đang đọc • Google Dịch ($warmTag$pathSuffix)"
        }
        publishRuntimeStatus(statusMsg)
    }

    private suspend fun synthesizeWithBackend(
        backend: TtsBackendType,
        voice: TtsVoiceOption,
        text: String,
        settings: TtsSettingsState
    ): File? {
        return try {
            when (backend) {
                TtsBackendType.VIENEU_VPS -> vieNeuEngine.synthesizeToWav(
                    text = text,
                    remoteVoiceId = voice.remoteVoiceId ?: voice.id,
                    serverUrl = settings.vieNeuServerUrl,
                    apiKey = settings.vieNeuApiKey
                )
                TtsBackendType.GOOGLE_TRANSLATE -> {
                    // Cache purely by normalized Vietnamese text so speed/volume/prosody adjustments hit disk cache immediately.
                    googleEngine.synthesizeToMp3(text)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveGenderForSpan(
        settings: TtsSettingsState,
        tagGender: SpeakerGender,
        startMs: Long,
        endMs: Long
    ): SpeakerGender {
        if (!settings.dualVoiceEnabled) return SpeakerGender.UNSPECIFIED
        if (tagGender != SpeakerGender.UNSPECIFIED) return tagGender
        return pitchAnalyzer.estimateGenderForSpan(startMs, endMs)
    }

    private fun resolveVoiceId(settings: TtsSettingsState, gender: SpeakerGender): String {
        if (!settings.dualVoiceEnabled) return settings.primaryVoiceId
        return when (gender) {
            SpeakerGender.MALE -> settings.maleVoiceId
            SpeakerGender.FEMALE -> settings.femaleVoiceId
            SpeakerGender.UNSPECIFIED -> settings.primaryVoiceId
        }
    }

    private fun scheduleDuckTransition() {
        if (released.get()) return
        val settings = effectiveSettings()
        val targetDuck = if (settings.enabled && !settings.preserveTvPassthrough && isSpeaking) {
            (settings.movieVolumePercent / 100.0f).coerceIn(0.0f, 1.0f)
        } else {
            1.0f
        }

        duckAnimJob?.cancel()
        val startDuck = currentDuckFactor
        if (kotlin.math.abs(startDuck - targetDuck) < 0.01f) {
            currentDuckFactor = targetDuck
            scope.launch(Dispatchers.Main) { onDuckVolumeChanged(targetDuck) }
            return
        }

        val durationMs = if (targetDuck < startDuck) DUCK_DOWN_MS else DUCK_RESTORE_MS
        duckAnimJob = scope.launch {
            val startTime = System.currentTimeMillis()
            while (isActive) {
                val elapsed = (System.currentTimeMillis() - startTime).coerceAtMost(durationMs)
                val t = elapsed.toFloat() / durationMs.toFloat()
                val smooth = t * t * (3.0f - 2.0f * t)
                val value = startDuck + (targetDuck - startDuck) * smooth
                currentDuckFactor = value
                withContext(Dispatchers.Main) {
                    onDuckVolumeChanged(value)
                }
                if (elapsed >= durationMs) break
                delay(24L)
            }
        }
    }

    private fun findActiveCueIndex(cues: List<SubtitleSyncCue>, posMs: Long): Int =
        findActiveCueIndexIn(cues, posMs)

    private fun cueKey(cue: SubtitleSyncCue, index: Int): String =
        cueKeyFor(cue, index)

    private fun cancelAllPrefetches() {
        inFlightPrefetches.values.forEach { it.cancel() }
        inFlightPrefetches.clear()
        prefetchedClips.clear()
        prefetchFailures.clear()
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        val hex = CharArray(24)
        for (i in 0 until 12) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        clearLiveQueue()
        stopLookahead()
        refillSignal.close()
        duckAnimJob?.cancel()
        cancelAllPrefetches()
        clearTriggeredKeys()
        clearParsedCueCache()
        playerQueue.release()
        publishRuntimeStatus(null)
        runCatching { onDuckVolumeChanged(1.0f) }
        scope.cancel()
    }

    companion object {
        private const val LOOKAHEAD_TICK_MS = 55L
        private const val VIENEU_ROLLING_LOOKAHEAD_MS = 50_000L
        private const val VIENEU_ROLLING_WINDOW_CUES = 14
        private const val VIENEU_MAX_CONCURRENT_PREFETCHES = 1
        private const val GOOGLE_ROLLING_LOOKAHEAD_MS = 45_000L
        private const val GOOGLE_ROLLING_WINDOW_CUES = 12
        private const val GOOGLE_MAX_CONCURRENT_PREFETCHES = 3
        private const val GOOGLE_PREFETCH_BACKOFF_INITIAL_MS = 1_500L
        private const val GOOGLE_PREFETCH_BACKOFF_MAX_MS = 6_000L
        private const val GOOGLE_MAX_PREFETCH_FAILURES = 3
        private const val TRIGGER_LEAD_MS = 240L
        private const val MAX_LATE_TRIGGER_MS = 7_000L
        private const val PLAY_LATE_TOLERANCE_MS = 8_000L
        private const val MAX_PLAYER_QUEUE_DEPTH = 6
        private const val MAX_PENDING_LIVE_CUES = 6
        private const val MAX_TRIGGERED_KEYS = 512
        private const val LIVE_DEDUP_MS = 350L
        private const val LIVE_DELTA_WINDOW_MS = 8000L
        private const val DUCK_DOWN_MS = 180L
        private const val DUCK_RESTORE_MS = 900L
        private const val MAX_STREAMING_TIMELINE_CUES = 12_000
        private const val MAX_PARSED_CUE_CACHE = 512
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )

        /**
         * Key deliberately omits the list index so out-of-order streaming cue insertions never
         * invalidate already-prefetched clips or duplicate already-triggered dialogue lines.
         */
        internal fun cueKeyFor(cue: SubtitleSyncCue, index: Int): String =
            "${cue.startTimeMs}_${cue.text.hashCode()}"

        /**
         * Both VieNeu VPS WAVs and Google Online MP3s are synthesized at 1.0x so changing reading speed
         * on the device never invalidates the disk cache; playback queue scales dynamically to [speechSpeed].
         */
        internal fun playbackBaseSpeedFor(backend: TtsBackendType, speechSpeed: Float): Float =
            when (backend) {
                TtsBackendType.VIENEU_VPS,
                TtsBackendType.GOOGLE_TRANSLATE -> speechSpeed.coerceIn(0.7f, 2.0f)
            }

        /**
         * Pure sliding-window ("cuốn chiếu") planner: picks the earliest untriggered cues within
         * [maxWindowCues] / [lookaheadMs] ahead of [posMs] up to [maxConcurrentPrefetches], skipping
         * already-ready, in-flight, and temporarily backed-off cues so one transient failure never
         * stalls subsequent cues.
         */
        internal fun selectRollingPrefetchIndices(
            cues: List<SubtitleSyncCue>,
            posMs: Long,
            nowElapsedMs: Long,
            lookaheadMs: Long,
            maxWindowCues: Int,
            maxConcurrentPrefetches: Int,
            currentInFlightCount: Int,
            isSpeakable: (SubtitleSyncCue) -> Boolean,
            isReady: (String) -> Boolean,
            isInFlight: (String) -> Boolean,
            isTriggered: (String) -> Boolean,
            retryAfterElapsedMs: (String) -> Long?
        ): List<Int> {
            if (cues.isEmpty() || maxWindowCues <= 0 || currentInFlightCount >= maxConcurrentPrefetches) {
                return emptyList()
            }
            val horizonMs = posMs + lookaheadMs
            val firstScanIdx = findWindowStartIndexIn(cues, posMs)
            val slotsAvailable = maxConcurrentPrefetches - currentInFlightCount
            val selected = ArrayList<Int>(slotsAvailable)
            var windowCount = 0

            for (i in firstScanIdx until cues.size) {
                val cue = cues[i]
                if (cue.startTimeMs > horizonMs) break
                if (cue.endTimeMs < posMs) continue
                val key = cueKeyFor(cue, i)
                if (isTriggered(key)) continue
                if (!isSpeakable(cue)) continue

                windowCount++
                if (windowCount > maxWindowCues) break

                if (isReady(key) || isInFlight(key)) continue
                val retryAt = retryAfterElapsedMs(key)
                if (retryAt != null && nowElapsedMs < retryAt) continue

                selected.add(i)
                if (selected.size >= slotsAvailable) break
            }
            return selected
        }

        private fun findWindowStartIndexIn(cues: List<SubtitleSyncCue>, posMs: Long): Int =
            max(0, findActiveCueIndexIn(cues, posMs - 200L).let {
                if (it >= 0) it else findInsertionPointByStartIn(cues, posMs)
            })

        private fun findActiveCueIndexIn(cues: List<SubtitleSyncCue>, posMs: Long): Int {
            var lo = 0
            var hi = cues.lastIndex
            var candidate = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cue = cues[mid]
                if (cue.startTimeMs <= posMs) {
                    candidate = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return if (candidate >= 0 && posMs <= cues[candidate].endTimeMs) candidate else -1
        }

        private fun findInsertionPointByStartIn(cues: List<SubtitleSyncCue>, posMs: Long): Int {
            var lo = 0
            var hi = cues.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (cues[mid].startTimeMs < posMs) {
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return lo
        }

        internal fun extractDeltaLiveText(
            previousRawText: String?,
            newRawText: String,
            withinWindow: Boolean
        ): String {
            if (!withinWindow || previousRawText.isNullOrBlank()) return newRawText
            val prevLines = previousRawText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val currLines = newRawText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (prevLines.isEmpty() || currLines.isEmpty()) return newRawText
            if (prevLines == currLines) return ""

            val maxOverlap = min(prevLines.size, currLines.size)
            for (k in maxOverlap downTo 1) {
                if (prevLines.subList(prevLines.size - k, prevLines.size) == currLines.subList(0, k)) {
                    val delta = currLines.subList(k, currLines.size)
                    return delta.joinToString("\n")
                }
            }
            return newRawText
        }

        internal fun computeTimelineSlotWindowMs(
            cue: SubtitleSyncCue,
            nextCueStartMs: Long?
        ): Long? {
            val cueDur = (cue.endTimeMs - cue.startTimeMs).takeIf { it > 350L } ?: return null
            if (nextCueStartMs == null) return cueDur
            val gapToNext = (nextCueStartMs - cue.startTimeMs).coerceAtLeast(350L)
            return if (gapToNext <= cueDur + 250L) {
                min(cueDur, gapToNext)
            } else {
                // Idle pause after this cue: allow slightly more breathing room without rushing speech.
                val extra = min(750L, (gapToNext - cueDur) / 2L)
                cueDur + extra
            }
        }

        internal fun findDueTimelineIndices(
            cues: List<SubtitleSyncCue>,
            posMs: Long,
            leadMs: Long,
            lateWindowMs: Long,
            triggeredKeys: Set<String>,
            hasPrefetchedClip: (String) -> Boolean,
            maxResults: Int = 2
        ): List<Int> {
            if (cues.isEmpty()) return emptyList()
            var lo = 0
            var hi = cues.lastIndex
            var firstCandidate = cues.size
            val earliestStartBound = posMs - 12_000L
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (cues[mid].startTimeMs >= earliestStartBound) {
                    firstCandidate = mid
                    hi = mid - 1
                } else {
                    lo = mid + 1
                }
            }
            if (firstCandidate >= cues.size) return emptyList()

            val result = ArrayList<Int>(maxResults)
            for (i in firstCandidate until cues.size) {
                val cue = cues[i]
                if (cue.startTimeMs > posMs + leadMs) break
                val key = cueKeyFor(cue, i)
                if (key in triggeredKeys) continue
                val effectiveLead = if (leadMs > 0L && hasPrefetchedClip(key)) leadMs else 0L
                val isDue = cue.startTimeMs <= posMs + effectiveLead &&
                    posMs <= cue.startTimeMs + lateWindowMs &&
                    posMs <= cue.endTimeMs + lateWindowMs
                if (isDue) {
                    result.add(i)
                    if (result.size >= maxResults) break
                }
            }
            return result
        }
    }
}

object TtsDiagnosticsState {
    val statusMessage = MutableStateFlow<String?>(null)
}
