package com.nuvio.tv.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

data class TtsVoicePreviewState(
    val activeVoiceId: String? = null,
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Plays a short voice sample when user taps "Nghe thử".
 */
object TtsVoicePreviewPlayer {
    const val DEFAULT_PREVIEW_TEXT = "Xin chào, đây là giọng đọc thử của tôi."

    private val _state = MutableStateFlow(TtsVoicePreviewState())
    val state: StateFlow<TtsVoicePreviewState> = _state.asStateFlow()

    private val errorHandler = CoroutineExceptionHandler { _, _ ->
        _state.value = TtsVoicePreviewState(errorMessage = "Không thể phát mẫu giọng đọc")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errorHandler)

    private val handlerThread: HandlerThread by lazy {
        HandlerThread("TtsVoicePreviewPlayer", Process.THREAD_PRIORITY_AUDIO).apply { start() }
    }
    private val playerHandler: Handler by lazy { Handler(handlerThread.looper) }

    private val previewAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val previewPcmStream: PersistentTtsAudioStream by lazy {
        PersistentTtsAudioStream(
            audioAttributes = previewAttributes,
            initialVolumePercent = 100,
            hasQueuedNext = { false }
        )
    }

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    @Volatile
    private var activePcmToken: Any? = null

    @Volatile
    private var playbackGeneration = 0L

    fun togglePreview(
        context: Context,
        voiceId: String,
        speechSpeed: Float = 1.0f,
        previewText: String = DEFAULT_PREVIEW_TEXT
    ) {
        val current = _state.value
        if (current.activeVoiceId == voiceId && (current.isLoading || current.isPlaying)) {
            stop()
            return
        }

        val appContext = context.applicationContext
        val generation = synchronized(this) {
            playbackGeneration += 1L
            playbackGeneration
        }
        activeJob?.cancel()
        stopPlayerAsync()

        _state.value = TtsVoicePreviewState(
            activeVoiceId = voiceId,
            isLoading = true,
            isPlaying = false,
            errorMessage = null
        )

        activeJob = scope.launch {
            val resolved = resolvePreviewAudioFile(appContext, voiceId, speechSpeed, previewText)
            if (playbackGeneration != generation) return@launch

            val file = resolved.file
            if (file == null || !file.exists() || file.length() <= 64L) {
                val errMsg = resolved.errorMessage ?: "Chưa tải được mẫu nghe thử cho giọng này"
                TtsDiagnosticsState.statusMessage.value = errMsg
                _state.value = TtsVoicePreviewState(
                    activeVoiceId = null,
                    isLoading = false,
                    isPlaying = false,
                    errorMessage = errMsg
                )
                return@launch
            }

            playAudioFile(
                file = file,
                voiceId = voiceId,
                speechSpeed = if (resolved.alreadySpeedScaled) 1.0f else speechSpeed,
                applyWarmVoiceEq = resolved.applyWarmVoiceEq,
                generation = generation
            )
        }
    }

    fun stop() {
        synchronized(this) {
            playbackGeneration += 1L
        }
        activeJob?.cancel()
        activeJob = null
        stopPlayerAsync()
        _state.value = TtsVoicePreviewState()
    }

    private data class PreviewResolveResult(
        val file: File?,
        val errorMessage: String? = null,
        val alreadySpeedScaled: Boolean = false,
        val applyWarmVoiceEq: Boolean = false
    )

    private suspend fun resolvePreviewAudioFile(
        appContext: Context,
        voiceId: String,
        speechSpeed: Float,
        previewText: String
    ): PreviewResolveResult {
        val option = TtsVoiceCatalog.findVoice(voiceId)

        return when (option.backend) {
            TtsBackendType.VIENEU_VPS -> {
                val prefs = TtsPreferencesStore(appContext).current
                val engine = VieNeuVpsTtsEngine(appContext)
                val file = engine.synthesizeToWav(
                    text = previewText,
                    remoteVoiceId = option.remoteVoiceId ?: option.id,
                    serverUrl = prefs.vieNeuServerUrl,
                    apiKey = prefs.vieNeuApiKey,
                    targetCacheKey = "preview_${option.id}"
                )
                PreviewResolveResult(
                    file = file,
                    errorMessage = if (file == null) engine.lastErrorMessage() else null,
                    applyWarmVoiceEq = false
                )
            }
            TtsBackendType.GOOGLE_TRANSLATE -> {
                val google = GoogleTranslateTtsEngine(appContext)
                val warmEq = TtsPreferencesStore(appContext).current.expressiveVoiceEnabled
                PreviewResolveResult(
                    file = google.synthesizeToMp3(previewText, "preview_${option.id}"),
                    applyWarmVoiceEq = warmEq
                )
            }
        }
    }

    private fun playAudioFile(
        file: File,
        voiceId: String,
        speechSpeed: Float,
        applyWarmVoiceEq: Boolean,
        generation: Long
    ) {
        playerHandler.post {
            if (playbackGeneration != generation) return@post
            releaseActiveOnPlayerThread()

            val clampedSpeed = speechSpeed.coerceIn(0.7f, 2.0f)
            // Use the same persistent 48 kHz stereo PCM AudioTrack path as in-movie TTS playback for
            // .wav and .mp3 so OEM Android TV ROMs with broken MediaPlayer HALs never fail.
            val lowerName = file.name.lowercase()
            if (lowerName.endsWith(".wav") || lowerName.endsWith(".mp3")) {
                val pcmToken = Any()
                activePcmToken = pcmToken
                val accepted = previewPcmStream.submitAudioFile(
                    file = file,
                    speedRatio = clampedSpeed,
                    pitchShiftRatio = if (applyWarmVoiceEq) TtsAudioPostProcessor.GOOGLE_WARM_BASE_PITCH else 1.0f,
                    applyWarmVoiceEq = applyWarmVoiceEq,
                    internalPauseDeltaMs = if (applyWarmVoiceEq) 35 else 0,
                    headSoftAttackMs = if (applyWarmVoiceEq) 65 else 0,
                    onCompleted = {
                        playerHandler.post {
                            if (activePcmToken === pcmToken) {
                                activePcmToken = null
                            }
                            if (playbackGeneration == generation) {
                                _state.value = TtsVoicePreviewState()
                            }
                        }
                    },
                    onError = { err ->
                        playerHandler.post {
                            if (activePcmToken === pcmToken) {
                                activePcmToken = null
                            }
                            if (playbackGeneration == generation) {
                                _state.value = TtsVoicePreviewState(errorMessage = "Không thể phát mẫu giọng đọc: $err")
                            }
                        }
                    }
                )
                if (accepted) {
                    _state.value = TtsVoicePreviewState(
                        activeVoiceId = voiceId,
                        isLoading = false,
                        isPlaying = true,
                        errorMessage = null
                    )
                    return@post
                }
                if (activePcmToken === pcmToken) {
                    activePcmToken = null
                }
                if (applyWarmVoiceEq) {
                    TtsDiagnosticsState.statusMessage.value =
                        "Nghe thử rơi về MediaPlayer (không EQ: ${TtsWavPcmHelper.lastCompressedDecodeError ?: "unknown"})"
                }
            }

            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(previewAttributes)
                mp.setDataSource(file.absolutePath)
                mp.prepare()
                mp.setOnCompletionListener { finished ->
                    playerHandler.post {
                        if (activePlayer === finished) {
                            releaseActiveOnPlayerThread()
                        } else {
                            runCatching { finished.release() }
                        }
                        if (playbackGeneration == generation) {
                            _state.value = TtsVoicePreviewState()
                        }
                    }
                }
                mp.setOnErrorListener { errored, _, _ ->
                    playerHandler.post {
                        if (activePlayer === errored) {
                            releaseActiveOnPlayerThread()
                        } else {
                            runCatching { errored.release() }
                        }
                        if (playbackGeneration == generation) {
                            _state.value = TtsVoicePreviewState(errorMessage = "Không thể phát mẫu giọng đọc")
                        }
                    }
                    true
                }
                if (playbackGeneration != generation) {
                    runCatching { mp.release() }
                    return@post
                }
                activePlayer = mp
                mp.start()
                if (abs(clampedSpeed - 1.0f) > 0.02f) {
                    runCatching {
                        mp.playbackParams = PlaybackParams()
                            .setSpeed(clampedSpeed)
                            .setPitch(1.0f)
                    }
                }
                _state.value = TtsVoicePreviewState(
                    activeVoiceId = voiceId,
                    isLoading = false,
                    isPlaying = true,
                    errorMessage = null
                )
            } catch (t: Throwable) {
                runCatching { mp.release() }
                if (activePlayer === mp) activePlayer = null
                if (playbackGeneration == generation) {
                    _state.value = TtsVoicePreviewState(errorMessage = "Lỗi phát mẫu giọng đọc (${t.javaClass.simpleName})")
                }
            }
        }
    }

    private fun stopPlayerAsync() {
        if (activePcmToken != null) {
            runCatching { previewPcmStream.flushAndCancel() }
        }
        runCatching {
            playerHandler.post { releaseActiveOnPlayerThread() }
        }
    }

    private fun releaseActiveOnPlayerThread() {
        if (activePcmToken != null) {
            activePcmToken = null
            runCatching { previewPcmStream.flushAndCancel() }
        }
        activePlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        activePlayer = null
    }
}
