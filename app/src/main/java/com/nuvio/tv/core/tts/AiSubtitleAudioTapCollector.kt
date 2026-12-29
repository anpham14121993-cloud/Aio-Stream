package com.nuvio.tv.core.tts

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

data class TapPcmChunk(
    val startMediaMs: Long,
    val pcm16kMonoBytes: ByteArray,
    val durationMs: Long
)

/**
 * Downmixes and resamples ExoPlayer decoded PCM (`PCM_16BIT` or `PCM_FLOAT`, any channel count/rate)
 * into 16 kHz mono 16-bit little-endian PCM chunks for live TinyASR transcription when VPS `ffmpeg`
 * cannot fetch a stream directly.
 *
 * Cuts chunks cleanly on speech pauses (>= 280 ms silence after >= 2.6 s audio) or at 5.2 s hard cap,
 * and drops pure-silence stretches so quiet scenes send zero network traffic.
 */
class AiSubtitleAudioTapCollector(
    private val onChunkReady: (TapPcmChunk) -> Unit
) {
    private val lock = Any()
    private val outSamples = ShortArray(HARD_CAP_SAMPLES + 2048)
    private var outCount = 0
    private var chunkStartMediaMs = 0L
    private var chunkHasSpeech = false
    private var trailingSilenceSamples = 0
    private var resamplePhase = 0.0
    private var energySumSq = 0.0
    private var energyCount = 0

    fun reset() {
        synchronized(lock) {
            outCount = 0
            chunkStartMediaMs = 0L
            chunkHasSpeech = false
            trailingSilenceSamples = 0
            resamplePhase = 0.0
            energySumSq = 0.0
            energyCount = 0
        }
    }

    fun ingestPcm(
        buffer: ByteBuffer,
        sampleRate: Int,
        channels: Int,
        encoding: Int,
        mediaPositionMs: Long
    ) {
        if (sampleRate <= 0 || channels <= 0) return
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val frameBytes = bytesPerSample * channels
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val totalFrames = dup.remaining() / frameBytes
        if (totalFrames <= 0) return
        val startPos = dup.position()
        val step = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()

        var emitChunk: TapPcmChunk? = null
        synchronized(lock) {
            if (outCount == 0 && energyCount == 0) {
                chunkStartMediaMs = mediaPositionMs.coerceAtLeast(0L)
            }
            var phase = resamplePhase
            while (phase < totalFrames) {
                val frameIdx = phase.toInt().coerceIn(0, totalFrames - 1)
                val frameByteOffset = startPos + frameIdx * frameBytes
                var mono = 0f
                if (encoding == C.ENCODING_PCM_16BIT) {
                    for (ch in 0 until channels) {
                        mono += dup.getShort(frameByteOffset + ch * 2).toFloat() / 32768f
                    }
                } else {
                    for (ch in 0 until channels) {
                        mono += dup.getFloat(frameByteOffset + ch * 4)
                    }
                }
                mono = (mono / channels).coerceIn(-1f, 1f)

                val sample16 = (mono * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                if (outCount < outSamples.size) {
                    outSamples[outCount++] = sample16
                }

                energySumSq += (mono * mono).toDouble()
                energyCount++
                if (energyCount >= RMS_WINDOW_SAMPLES) {
                    val rms = sqrt(energySumSq / energyCount)
                    energySumSq = 0.0
                    energyCount = 0
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        chunkHasSpeech = true
                        trailingSilenceSamples = 0
                    } else {
                        trailingSilenceSamples += RMS_WINDOW_SAMPLES
                        if (!chunkHasSpeech && outCount >= SILENCE_DROP_SAMPLES) {
                            outCount = 0
                            trailingSilenceSamples = 0
                            chunkStartMediaMs = mediaPositionMs.coerceAtLeast(0L) +
                                ((frameIdx.toLong() * 1000L) / sampleRate)
                        }
                    }
                }

                val isPauseCut = outCount >= PAUSE_CUT_MIN_SAMPLES &&
                    chunkHasSpeech &&
                    trailingSilenceSamples >= TRAILING_SILENCE_SAMPLES
                val isHardCap = outCount >= HARD_CAP_SAMPLES

                if (isPauseCut || isHardCap) {
                    if (chunkHasSpeech) {
                        emitChunk = buildChunkLocked()
                    }
                    resetBufferOnlyLocked(mediaPositionMs)
                    if (emitChunk != null) {
                        // Emit outside lock below, keep processing remaining frames next call cleanly
                        resamplePhase = (phase + step) - totalFrames
                        if (resamplePhase < 0.0) resamplePhase = 0.0
                        break
                    }
                }
                phase += step
            }
            if (emitChunk == null) {
                resamplePhase = (phase - totalFrames).coerceAtLeast(0.0)
            }
        }

        if (emitChunk != null) {
            onChunkReady(emitChunk!!)
        }
    }

    private fun buildChunkLocked(): TapPcmChunk {
        val byteLen = outCount * 2
        val bytes = ByteArray(byteLen)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outCount) {
            bb.putShort(outSamples[i])
        }
        val durationMs = (outCount.toLong() * 1000L) / TARGET_SAMPLE_RATE
        return TapPcmChunk(
            startMediaMs = chunkStartMediaMs,
            pcm16kMonoBytes = bytes,
            durationMs = durationMs
        )
    }

    private fun resetBufferOnlyLocked(fallbackMediaMs: Long) {
        val nextStart = if (outCount > 0) {
            chunkStartMediaMs + (outCount.toLong() * 1000L) / TARGET_SAMPLE_RATE
        } else {
            fallbackMediaMs.coerceAtLeast(0L)
        }
        outCount = 0
        chunkStartMediaMs = nextStart.coerceAtLeast(0L)
        chunkHasSpeech = false
        trailingSilenceSamples = 0
        energySumSq = 0.0
        energyCount = 0
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 16_000
        private const val RMS_WINDOW_SAMPLES = 1_600 // 100 ms
        private const val SPEECH_RMS_THRESHOLD = 0.008
        private const val SILENCE_DROP_SAMPLES = 16_000 // 1.0 s
        private const val PAUSE_CUT_MIN_SAMPLES = 41_600 // 2.6 s
        private const val TRAILING_SILENCE_SAMPLES = 4_480 // 280 ms
        private const val HARD_CAP_SAMPLES = 83_200 // 5.2 s
    }
}
