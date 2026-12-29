package com.nuvio.tv.ui.screens.player

import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.extractor.Ac3Util
import com.nuvio.tv.core.player.AudioPassthroughPolicy
import com.nuvio.tv.core.player.dvmkv.DtsStreamType
import com.nuvio.tv.ui.screens.player.iec.HbrPayload
import com.nuvio.tv.ui.screens.player.iec.IecPassthroughAudioSink
import java.nio.ByteBuffer

/**
 * Audio sink wrapper that forces a decode-to-PCM path when:
 * - Playback speed != 1x for bitstream formats that cannot be tempo-adjusted in passthrough, or
 * - Bluetooth media output is active (Media3 policy: Bluetooth only supports PCM).
 *
 * Bluetooth cannot carry TrueHD / Atmos / DTS-HD passthrough. Forcing PCM lets MediaCodec/FFmpeg
 * decode to the format the BT stack actually accepts; the system then encodes to SBC/AAC/aptX/LDAC.
 */
internal class PlaybackSpeedAwareAudioSink(
    sink: AudioSink,
    initialForcePcm: Boolean = false,
    forcePcmForBluetooth: Boolean = false,
    forcePcmForTts: Boolean = false,
    passthroughPolicy: AudioPassthroughPolicy = AudioPassthroughPolicy.ALLOW_ALL,
    private val onDiagnosticEvent: ((String) -> Unit)? = null,
    // Claims AC-3 up to 5.1 whatever the platform reports, for Force AC-3 and for
    // denied formats that are transcoded.
    private val forceAc3Support: Boolean = false,
    // Test harness: refuses the first passthrough buffer of this MIME as a failed open.
    private val faultInjectRejectMime: String? = null,
    reducedStartThresholdFrames: Int = 0,
    platformSink: DefaultAudioSink? = null,
    // Encodings the platform sink was pinned to when built; null when it follows the output live.
    val pinnedOutputEncodings: Set<Int>? = null
) : ForwardingAudioSink(sink) {

    // Set when the sink is built with forcePcm (error recovery). Don't clear on speed reset.
    private val startedWithForcedPcm: Boolean = initialForcePcm

    @Volatile
    private var playbackSpeed: Float = 1f

    @Volatile
    private var forcePcmForCurrentSession: Boolean = initialForcePcm

    @Volatile
    private var bluetoothForcePcm: Boolean = forcePcmForBluetooth

    @Volatile
    private var ttsForcePcm: Boolean = forcePcmForTts

    @Volatile
    private var passthroughPolicy: AudioPassthroughPolicy = passthroughPolicy

    @Volatile
    private var currentInputFormat: Format? = null

    val activeInputFormat: Format?
        get() = currentInputFormat

    @Volatile
    var currentTunnelAudioClass: String? = null
        private set

    @Volatile
    private var listener: AudioSink.Listener? = null

    @Volatile
    var aiSubtitlePcmTapListener: ((ByteBuffer, Int, Int, Int, Long) -> Unit)? = null

    private val passthroughPacer = PassthroughWaterLevelPacer(onDiagnosticEvent)
    private val steadyClock = PassthroughSteadyClock(
        onEngaged = { detail ->
            Log.i(TAG, "PASSTHROUGH_STEADY_CLOCK engaged ($detail) mime=${currentInputFormat?.sampleMimeType}")
            onDiagnosticEvent?.invoke("passthrough_steady_clock_engaged $detail")
        }
    )
    private val iecSink: IecPassthroughAudioSink? = sink as? IecPassthroughAudioSink
    private val monitor = PlaybackAudioSinkMonitor(platformSink, iecSink, reducedStartThresholdFrames)

    @Volatile
    private var isCurrentlyPassthrough: Boolean = false

    private var faultInjectFiredForCurrentConfig: Boolean = false

    private var forwardAnchorPending: Boolean = false
    private var forwardUnsyncedChunks: Int = 0
    private var forwardFirstPtsUs: Long = C.TIME_UNSET
    private var forwardLastEvaluatedPtsUs: Long = C.TIME_UNSET
    private var forwardForceResync: Boolean = false
    private var forwardArmedBy: String = "configure"

    fun setInitialPlaybackSpeed(speed: Float) {
        playbackSpeed = normalizeSpeed(speed)
        markPcmFallbackIfNeeded(currentInputFormat, playbackSpeed)
    }

    /**
     * Update Bluetooth policy without rebuilding the player.
     * Call [notifyAudioProcessingRequirementChanged] after a change so Media3 reselects
     * decode-to-PCM vs passthrough on the live renderer.
     *
     * @return true when the effective PCM/passthrough policy changed.
     */
    fun setBluetoothForcePcm(enabled: Boolean): Boolean {
        val wasBluetoothForce = bluetoothForcePcm
        val wasSessionForce = forcePcmForCurrentSession
        bluetoothForcePcm = enabled
        if (enabled) {
            forcePcmForCurrentSession = true
        } else if (!startedWithForcedPcm && !ttsForcePcm && playbackSpeed == 1f) {
            // Session was not built as PCM-only; leaving Bluetooth can restore passthrough.
            forcePcmForCurrentSession = false
        }
        return wasBluetoothForce != bluetoothForcePcm || wasSessionForce != forcePcmForCurrentSession
    }

    fun setTtsForcePcm(enabled: Boolean): Boolean {
        val wasTtsForce = ttsForcePcm
        val wasSessionForce = forcePcmForCurrentSession
        ttsForcePcm = enabled
        if (enabled) {
            forcePcmForCurrentSession = true
        } else if (!startedWithForcedPcm && !bluetoothForcePcm && playbackSpeed == 1f) {
            forcePcmForCurrentSession = false
        }
        return wasTtsForce != ttsForcePcm || wasSessionForce != forcePcmForCurrentSession
    }

    fun isBluetoothForcePcm(): Boolean = bluetoothForcePcm

    @Volatile
    private var ac3TranscodeMimes: Set<String> = emptySet()

    @Volatile
    private var stereoUpmixToAc3: Boolean = false

    fun setAc3TranscodeMimes(mimeTypes: Set<String>) {
        ac3TranscodeMimes = mimeTypes
    }

    fun setStereoUpmixToAc3(enabled: Boolean) {
        stereoUpmixToAc3 = enabled
    }

    fun setPassthroughSteadyClockForced(enabled: Boolean) {
        steadyClock.forceEnabled = enabled
    }

    fun isPassthroughSteadyClockEngaged(): Boolean = steadyClock.engaged

    /** Surround AAC goes to the FFmpeg renderer, which sends it on as Dolby Digital 5.1. */
    fun isSurroundAacTranscodedToAc3(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.AUDIO_AAC &&
            format.channelCount > 2 &&
            format.cryptoType == C.CRYPTO_TYPE_NONE &&
            format.initializationData.isNotEmpty() &&
            format.codecs?.contains("mp4a.40.42") != true &&
            MimeTypes.AUDIO_AAC in ac3TranscodeMimes

    /** Stereo tracks routed to FFmpeg when the user enables Stereo (2.0) -> AC-3 5.1 upmix. */
    fun isStereoUpmixTranscodedToAc3(format: Format): Boolean {
        if (!stereoUpmixToAc3 || shouldForcePcmForFormat(format)) return false
        if (format.channelCount != 2 || format.cryptoType != C.CRYPTO_TYPE_NONE) return false
        val mime = format.sampleMimeType ?: return false
        if (mime == MimeTypes.AUDIO_AC3 || mime == MimeTypes.AUDIO_RAW) return false
        if (mime == MimeTypes.AUDIO_AAC && (format.initializationData.isEmpty() || format.codecs?.contains("mp4a.40.42") == true)) {
            return false
        }
        return ac3TranscodeMimes.isNotEmpty() || !passthroughPolicy.allowEac3 || !passthroughPolicy.allowTrueHd
    }

    fun setPassthroughPolicy(policy: AudioPassthroughPolicy): Boolean {
        if (policy == passthroughPolicy) return false
        passthroughPolicy = policy
        return true
    }

    fun isIecHbrActive(): Boolean = iecSink?.isIecActive == true

    fun iecHbrPayload(): HbrPayload? = iecSink?.iecPayload()

    fun iecInvolved(): Boolean = iecSink?.iecInvolved == true

    fun isDirectPlaybackActive(): Boolean = isCurrentlyPassthrough

    fun setPlaybackActive(active: Boolean) = monitor.setPlaybackActive(active)

    fun audioClockJitter(): AudioClockJitter? = monitor.audioClockJitter()

    fun lastAudioPositionMs(): Long? = monitor.lastAudioPositionMs()

    fun nativeAudioTrackUnderrunCount(): Int? = monitor.nativeAudioTrackUnderrunCount()

    fun iecFillerWhilePlaying(): Long? = monitor.iecFillerWhilePlaying()

    /** Underruns of Arc's own high-bitrate output, which the player's own counter never sees; null on any other path. */
    fun iecUnderruns(): Int? = if (monitor.iecActive()) monitor.nativeAudioTrackUnderrunCount() else null

    fun takeIecQueueLowMs(): Int? = monitor.takeIecQueueLowMs()

    fun iecClockSteadied(): Boolean = monitor.iecClockSteadied()

    fun iecClockReading(): com.nuvio.tv.ui.screens.player.iec.IecClockReading? = monitor.iecClockReading()

    fun sampleAudioRoute(): AudioRouteSnapshot? = monitor.sampleAudioRoute()

    fun platformOutputTimestamp(): AudioOutputTimestamp? = monitor.platformOutputTimestamp()

    fun demandsNonTunnelledVideo(format: Format): Boolean = iecSink?.claimsHbr(format) == true

    fun hbrDemandsNonTunnelledVideo(format: Format): Boolean =
        IecPassthroughAudioSink.isHbrPassthrough(format)

    fun tunnelAudioClass(format: Format): String {
        val mime = format.sampleMimeType ?: return TUNNEL_AUDIO_CLASS_PCM
        if (mime == MimeTypes.AUDIO_RAW) return TUNNEL_AUDIO_CLASS_PCM
        return if (getFormatSupport(format) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            mime
        } else {
            TUNNEL_AUDIO_CLASS_PCM
        }
    }

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        super.setListener(listener)
    }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        currentInputFormat = inputFormat
        passthroughPacer.onFormat(inputFormat, nowMs())
        steadyClock.onTrackChanged()
        markPcmFallbackIfNeeded(inputFormat, playbackSpeed)
        currentTunnelAudioClass = tunnelAudioClass(inputFormat)
        isCurrentlyPassthrough =
            isEncodedPassthroughCandidate(inputFormat) && !shouldRejectDirectPlayback(inputFormat)
        faultInjectFiredForCurrentConfig = false
        monitor.onTrackReset()
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        passthroughPacer.setIecPacked(iecSink?.isIecActive == true)
        armForwardAnchor(armedBy = "configure")
    }

    override fun play() {
        passthroughPacer.onPlay(nowMs())
        steadyClock.onPlay()
        super.play()
    }

    override fun pause() {
        passthroughPacer.onPause(nowMs())
        steadyClock.onPause()
        super.pause()
    }

    override fun flush() {
        passthroughPacer.onTimelineReset(nowMs())
        steadyClock.onTimelineReset()
        monitor.onTrackReset()
        super.flush()
        armForwardAnchor(armedBy = "flush")
    }

    override fun reset() {
        passthroughPacer.onReset()
        steadyClock.onReset()
        super.reset()
    }

    override fun playToEndOfStream() {
        val iecWasActive = iecSink?.isIecActive == true
        super.playToEndOfStream()
        noteIecFallbackIfFlipped(iecWasActive)
    }

    override fun handleDiscontinuity() {
        passthroughPacer.onTimelineReset(nowMs())
        steadyClock.onTimelineReset()
        super.handleDiscontinuity()
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (!buffer.hasRemaining() && currentInputFormat?.sampleMimeType == MimeTypes.AUDIO_AC3) return true
        if (isCurrentlyPassthrough) {
            monitor.maybeApplyStartThreshold()
            maybeInjectOpenFailure()
        }
        if (forwardAnchorPending && presentationTimeUs != forwardLastEvaluatedPtsUs) {
            forwardLastEvaluatedPtsUs = presentationTimeUs
            evaluateForwardAnchor(buffer, presentationTimeUs)
        }
        val passthrough = passthroughPacer.appliesTo(currentInputFormat)
        if (passthrough &&
            !passthroughPacer.shouldAcceptBuffer(presentationTimeUs, nowMs(), playbackSpeed)
        ) {
            return false
        }
        val encodedBytes = if (currentInputFormat?.sampleMimeType != MimeTypes.AUDIO_RAW) {
            buffer.remaining()
        } else {
            0
        }
        val effectiveAccessUnitCount = if (
            encodedAccessUnitCount == 1 &&
            currentInputFormat?.sampleMimeType == MimeTypes.AUDIO_AC3
        ) {
            com.nuvio.tv.ui.screens.player.iec.Iec61937Packer.countAc3SyncFrames(buffer)
        } else {
            encodedAccessUnitCount
        }
        val iecWasActive = iecSink?.isIecActive == true
        val startPos = buffer.position()
        val tapSlice = if (aiSubtitlePcmTapListener != null && !isCurrentlyPassthrough) {
            buffer.asReadOnlyBuffer()
        } else {
            null
        }
        val handled = super.handleBuffer(buffer, presentationTimeUs, effectiveAccessUnitCount)
        if (tapSlice != null) {
            val consumed = buffer.position() - startPos
            val listener = aiSubtitlePcmTapListener
            val fmt = currentInputFormat
            if (consumed > 0 &&
                listener != null &&
                fmt != null &&
                fmt.sampleMimeType == MimeTypes.AUDIO_RAW &&
                (fmt.pcmEncoding == C.ENCODING_PCM_16BIT || fmt.pcmEncoding == C.ENCODING_PCM_FLOAT)
            ) {
                val endPos = minOf(startPos + consumed, tapSlice.limit())
                if (endPos > startPos) {
                    tapSlice.position(startPos)
                    tapSlice.limit(endPos)
                    runCatching {
                        listener.invoke(
                            tapSlice,
                            fmt.sampleRate,
                            fmt.channelCount,
                            fmt.pcmEncoding,
                            (presentationTimeUs / 1000L).coerceAtLeast(0L)
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "AI_TAP_LISTENER_ERROR: ${err.message}")
                    }
                }
            }
        }
        noteIecFallbackIfFlipped(iecWasActive)
        if (handled && passthrough) {
            val acceptedPtsUs = if (effectiveAccessUnitCount > 1 && presentationTimeUs != C.TIME_UNSET) {
                val sr = currentInputFormat?.sampleRate?.takeIf { it > 0 } ?: 48_000
                presentationTimeUs + ((effectiveAccessUnitCount - 1L) * 1_536L * 1_000_000L) / sr
            } else {
                presentationTimeUs
            }
            passthroughPacer.onBufferAccepted(acceptedPtsUs)
            steadyClock.onBufferAccepted(acceptedPtsUs)
        }
        if (handled && encodedBytes > 0) {
            PlayerAudioBitrateMeter.record(encodedBytes, presentationTimeUs)
        }
        return handled
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val sinkPositionUs = super.getCurrentPositionUs(sourceEnded)
        monitor.onPositionRead(sinkPositionUs, playbackSpeed)
        if (!passthroughPacer.appliesTo(currentInputFormat)) {
            return sinkPositionUs
        }
        val clampedUs = passthroughPacer.clampPositionUs(sinkPositionUs, nowMs(), playbackSpeed)
        return steadyClock.smoothPositionUs(clampedUs, playbackSpeed)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        playbackSpeed = normalizeSpeed(playbackParameters.speed)
        var shouldNotify = markPcmFallbackIfNeeded(currentInputFormat, playbackSpeed)
        // Going above 1x latches forcePcm for the session. Clear it when back at 1.0x
        // so passthrough can recover (unless recovery built us with forcePcm).
        if (playbackSpeed == 1f && forcePcmForCurrentSession && !startedWithForcedPcm) {
            forcePcmForCurrentSession = false
            shouldNotify = true
        }
        currentInputFormat?.let { currentTunnelAudioClass = tunnelAudioClass(it) }
        super.setPlaybackParameters(playbackParameters)
        if (shouldNotify) {
            listener?.onAudioCapabilitiesChanged()
        }
    }

    fun notifyAudioProcessingRequirementChanged() {
        listener?.onAudioCapabilitiesChanged()
    }

    override fun getFormatSupport(format: Format): Int {
        if (shouldRejectDirectPlayback(format)) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        val support = super.getFormatSupport(format)
        if (forceAc3Support &&
            support == AudioSink.SINK_FORMAT_UNSUPPORTED &&
            format.sampleMimeType == MimeTypes.AUDIO_AC3 &&
            format.channelCount <= 6
        ) {
            return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        }
        return support
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
        if (shouldRejectDirectPlayback(format)) {
            return AudioOffloadSupport.DEFAULT_UNSUPPORTED
        }
        return super.getFormatOffloadSupport(format)
    }

    fun shouldForcePcmForFormat(format: Format): Boolean {
        return shouldRejectDirectPlayback(format)
    }

    private fun shouldRejectDirectPlayback(format: Format): Boolean {
        if (!isEncodedPassthroughCandidate(format)) {
            return false
        }
        // Bluetooth or TTS PCM mix: decode to PCM instead of IEC/raw passthrough.
        if (bluetoothForcePcm || ttsForcePcm || forcePcmForCurrentSession) {
            return true
        }
        // Non-1x speed cannot be applied to bitstream passthrough tracks.
        if (playbackSpeed != 1f) {
            return true
        }
        return isPolicyDeniedPassthrough(format)
    }

    fun isPolicyDeniedPassthrough(format: Format): Boolean {
        return passthroughPolicy.deniesPassthrough(format.sampleMimeType) ||
            (passthroughPolicy.softwareDecodersAvailable && DtsStreamType.of(format) == DtsStreamType.EXPRESS)
    }

    private fun markPcmFallbackIfNeeded(format: Format?, speed: Float): Boolean {
        if (format == null || !isEncodedPassthroughCandidate(format)) {
            return false
        }
        if (bluetoothForcePcm) {
            val wasForcingPcm = forcePcmForCurrentSession
            forcePcmForCurrentSession = true
            return !wasForcingPcm
        }
        if (speed == 1f) {
            return false
        }
        val wasForcingPcm = forcePcmForCurrentSession
        forcePcmForCurrentSession = true
        return !wasForcingPcm
    }

    private fun normalizeSpeed(speed: Float): Float {
        return speed.takeIf { it > 0f } ?: 1f
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    /**
     * Formats that devices may try to play via passthrough/offload and that Bluetooth cannot carry.
     * Matches Media3 surround encodings that need decode-to-PCM on A2DP/LE Audio.
     */
    private fun isEncodedPassthroughCandidate(format: Format): Boolean {
        if (PassthroughWaterLevelPacer.isPassthroughMime(format.sampleMimeType)) return true
        val codecs = format.codecs
        if (codecs != null) {
            return codecs.contains("ac-3", ignoreCase = true) ||
                codecs.contains("ac-4", ignoreCase = true) ||
                codecs.contains("ec-3", ignoreCase = true) ||
                codecs.contains("dts", ignoreCase = true) ||
                codecs.contains("truehd", ignoreCase = true) ||
                codecs.contains("dtshd", ignoreCase = true)
        }
        return false
    }

    private fun maybeInjectOpenFailure() {
        val rejectMime = faultInjectRejectMime ?: return
        val format = currentInputFormat ?: return
        if (faultInjectFiredForCurrentConfig || format.sampleMimeType != rejectMime) return
        faultInjectFiredForCurrentConfig = true
        Log.w(TAG, "FAULT_INJECT: refusing passthrough AudioTrack for $rejectMime (simulated HAL rejection)")
        throw AudioSink.InitializationException(
            "AudioTrack init failed ${AudioTrack.STATE_UNINITIALIZED} fault-injected $rejectMime",
            AudioTrack.STATE_UNINITIALIZED,
            format,
            true,
            null
        )
    }

    private fun noteIecFallbackIfFlipped(iecWasActive: Boolean) {
        if (iecWasActive && iecSink?.isIecActive == false) {
            com.nuvio.tv.core.report.PlaybackRecorder.event(com.nuvio.tv.core.report.RecorderEvent.AUDIO_PATH, "iec_stopped_to_pcm")
            passthroughPacer.setIecPacked(false)
            armForwardAnchor(armedBy = "fallback", forceResync = true)
        }
    }

    private fun armForwardAnchor(armedBy: String, forceResync: Boolean = false) {
        forwardAnchorPending =
            currentInputFormat?.sampleMimeType == MimeTypes.AUDIO_TRUEHD &&
                iecSink?.isIecActive != true
        forwardUnsyncedChunks = 0
        forwardFirstPtsUs = C.TIME_UNSET
        forwardLastEvaluatedPtsUs = C.TIME_UNSET
        forwardForceResync = forwardAnchorPending && forceResync
        forwardArmedBy = armedBy
    }

    private fun evaluateForwardAnchor(buffer: ByteBuffer, presentationTimeUs: Long) {
        if (presentationTimeUs == C.TIME_UNSET) return
        if (forwardFirstPtsUs == C.TIME_UNSET) forwardFirstPtsUs = presentationTimeUs
        if (Ac3Util.findTrueHdSyncframeOffset(buffer) == C.INDEX_UNSET) {
            forwardUnsyncedChunks++
            return
        }
        val deltaUs = presentationTimeUs - forwardFirstPtsUs
        val resynced = forwardUnsyncedChunks > 0 || forwardForceResync
        if (resynced) {
            handleDiscontinuity()
        }
        val line = "forward_anchor mime=true-hd droppedChunks=$forwardUnsyncedChunks " +
            "deltaUs=$deltaUs resynced=$resynced armedBy=$forwardArmedBy"
        onDiagnosticEvent?.invoke(line)
        Log.i(TAG, line)
        forwardAnchorPending = false
        forwardForceResync = false
    }

    companion object {
        const val TUNNEL_AUDIO_CLASS_PCM = "pcm"
        private const val TAG = "PassthroughSink"
    }
}
