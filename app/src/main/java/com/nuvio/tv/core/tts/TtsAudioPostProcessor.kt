package com.nuvio.tv.core.tts

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TTS PCM post-processing (`Ll26.e` silence trim + `Lqo4.t` normalization, soft-clipping & WAV export).
 */
object TtsAudioPostProcessor {
    private const val SILENCE_THRESHOLD = 0.0052f
    private const val TARGET_PEAK = 0.85f
    private const val MAX_NORM_GAIN = 3.2f

    /**
     * Trims leading/trailing silence beyond `0.0052f` average amplitude in 10ms windows,
     * preserving 45ms padding and applying 12ms half-cosine fade in/out.
     */
    fun trimSilence(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty()) return samples

        val windowSize = max((sampleRate * 10) / 1000, 64)
        if (samples.size <= windowSize * 2) return samples

        var firstActiveIdx = -1
        var lastActiveIdx = -1

        var pos = 0
        while (pos < samples.size) {
            val end = min(pos + windowSize, samples.size)
            var absSum = 0.0f
            for (i in pos until end) {
                absSum += abs(samples[i])
            }
            val meanAbs = absSum / (end - pos).toFloat()
            if (meanAbs > SILENCE_THRESHOLD) {
                if (firstActiveIdx < 0) firstActiveIdx = pos
                lastActiveIdx = end
            }
            pos = end
        }

        if (firstActiveIdx < 0 || lastActiveIdx <= firstActiveIdx) {
            return samples
        }

        val padSamples = (sampleRate * 22) / 1000
        val start = max(0, firstActiveIdx - padSamples)
        val end = min(samples.size, lastActiveIdx + padSamples)
        val trimmed = samples.copyOfRange(start, end)

        val fadeSamples = min((sampleRate * 8) / 1000, trimmed.size / 3)
        if (fadeSamples > 1) {
            for (i in 0 until fadeSamples) {
                val fadeIn = 0.5f * (1.0f - cos(PI * i / fadeSamples).toFloat())
                trimmed[i] *= fadeIn
                val tailIdx = trimmed.lastIndex - i
                trimmed[tailIdx] *= fadeIn
            }
        }

        return trimmed
    }

    /**
     * Applies peak normalization (up to 3.2x -> 0.85 peak), volume boost above 100%,
     * hyperbolic soft-clipping when gain > 1.02x, and writes a 16-bit LE mono WAV file atomically.
     */
    fun writeNormalizedWav(
        samples: FloatArray,
        sampleRate: Int,
        ttsVolumePercent: Int,
        outFile: File
    ): Boolean {
        if (samples.isEmpty()) return false

        var peak = 0.0f
        for (sample in samples) {
            val a = abs(sample)
            if (a > peak) peak = a
        }

        val normGain = if (peak in 0.005f..TARGET_PEAK) {
            min(TARGET_PEAK / peak, MAX_NORM_GAIN)
        } else {
            1.0f
        }

        val extraOver100 = (ttsVolumePercent.coerceIn(0, 200) - 100).coerceAtLeast(0)
        val boostGain = 1.0f + (extraOver100 / 50.0f) * 1.35f
        val totalGain = normGain * boostGain
        val useSoftClip = totalGain > 1.02f

        val pcmDataSize = samples.size * 2
        val header = buildWavHeader(sampleRate = sampleRate, dataByteCount = pcmDataSize)
        val pcmBytes = ByteArray(pcmDataSize)

        var outIdx = 0
        if (useSoftClip) {
            for (s in samples) {
                val x = 0.92f * (s * totalGain)
                val limited = 0.98f * fastTanh(x)
                val pcm16 = (limited * 32767.0f).toInt().coerceIn(-32768, 32767)
                pcmBytes[outIdx++] = (pcm16 and 0xFF).toByte()
                pcmBytes[outIdx++] = ((pcm16 ushr 8) and 0xFF).toByte()
            }
        } else {
            for (s in samples) {
                val limited = (s * totalGain).coerceIn(-1.0f, 1.0f)
                val pcm16 = (limited * 32767.0f).toInt().coerceIn(-32768, 32767)
                pcmBytes[outIdx++] = (pcm16 and 0xFF).toByte()
                pcmBytes[outIdx++] = ((pcm16 ushr 8) and 0xFF).toByte()
            }
        }

        outFile.parentFile?.mkdirs()
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
        return try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(header)
                fos.write(pcmBytes)
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.delete()
                return false
            }
            true
        } catch (_: Throwable) {
            tmpFile.delete()
            false
        }
    }

    private fun fastTanh(x: Float): Float {
        if (x >= 3.0f) return 1.0f
        if (x <= -3.0f) return -1.0f
        val x2 = x * x
        return x * (27.0f + x2) / (27.0f + 9.0f * x2)
    }

    private fun buildWavHeader(sampleRate: Int, dataByteCount: Int): ByteArray {
        val totalDataLen = dataByteCount + 36
        val byteRate = sampleRate * 2 // mono 16-bit
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1.toShort()) // PCM format
            putShort(1.toShort()) // mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2.toShort()) // block align
            putShort(16.toShort()) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataByteCount)
        }.array()
    }

    const val GOOGLE_WARM_BASE_PITCH = 0.96f

    /**
     * Warm cinema voice EQ + gentle leveling for thin/nasal online TTS voices (e.g. Google Translate).
     * Runs in-place on a mono float PCM buffer:
     * 1. 65 Hz 2nd-order Butterworth high-pass (cleans rumble/DC offset without starving warmth)
     * 2. +5.5 dB low-shelf @ 300 Hz, S=0.80 (adds ~+3.5 to +4.7 dB chest warmth across 100-250 Hz)
     * 3. -4.5 dB peaking EQ @ 3000 Hz, Q=0.90 (broadly tames robotic/nasal 2-4.5 kHz edge)
     * 4. -3.5 dB high-shelf @ 6000 Hz, S=0.75 (softens digital sibilance/MP3 artifacts)
     * 5. Optional cue-level prosody gain + smooth hyperbolic soft-clipper so output stays in [-1, 1].
     */
    fun applyWarmVoiceEnhancement(
        samples: FloatArray,
        sampleRate: Int,
        gainMultiplier: Float = 1.0f
    ) {
        if (samples.isEmpty() || sampleRate < 8_000) return
        val sr = sampleRate.toDouble()
        val nyquist = sr * 0.45

        val hpf = Biquad.highPass(sr, min(65.0, nyquist), 0.7071)
        val warmShelf = Biquad.lowShelf(sr, min(300.0, nyquist), 5.5, 0.80)
        val deHarsh = if (3000.0 < nyquist) {
            Biquad.peakingEq(sr, 3000.0, -4.5, 0.90)
        } else {
            null
        }
        val airSoften = if (6000.0 < nyquist) {
            Biquad.highShelf(sr, 6000.0, -3.5, 0.75)
        } else {
            null
        }

        val effectiveGain = gainMultiplier.coerceIn(0.75f, 1.35f) * 0.92f
        for (i in samples.indices) {
            var y = samples[i].toDouble()
            if (!y.isFinite()) {
                samples[i] = 0f
                continue
            }
            y = hpf.process(y)
            y = warmShelf.process(y)
            if (deHarsh != null) y = deHarsh.process(y)
            if (airSoften != null) y = airSoften.process(y)

            val scaled = (y * effectiveGain).toFloat()
            // Gentle soft-knee limiter only above 0.78 to preserve natural dynamics while preventing clipping.
            val absScaled = abs(scaled)
            samples[i] = if (absScaled > 0.78f) {
                val sign = if (scaled >= 0f) 1f else -1f
                sign * (0.78f + 0.20f * fastTanh((absScaled - 0.78f) * 3.2f))
            } else {
                scaled
            }
        }
    }

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            fun highPass(sampleRate: Double, freqHz: Double, q: Double): Biquad {
                val w0 = 2.0 * PI * freqHz / sampleRate
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 + cosW0) * 0.5) / a0,
                    b1 = -(1.0 + cosW0) / a0,
                    b2 = ((1.0 + cosW0) * 0.5) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
                )
            }

            fun lowShelf(sampleRate: Double, freqHz: Double, gainDb: Double, slope: Double): Biquad {
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * freqHz / sampleRate
                val cosW0 = cos(w0)
                val sinW0 = sin(w0)
                val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
                return Biquad(
                    b0 = (a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0,
                    b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)) / a0,
                    b2 = (a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0,
                    a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cosW0)) / a0,
                    a2 = ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0
                )
            }

            fun highShelf(sampleRate: Double, freqHz: Double, gainDb: Double, slope: Double): Biquad {
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * freqHz / sampleRate
                val cosW0 = cos(w0)
                val sinW0 = sin(w0)
                val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
                return Biquad(
                    b0 = (a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0,
                    b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0,
                    b2 = (a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0,
                    a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0,
                    a2 = ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0
                )
            }

            fun peakingEq(sampleRate: Double, freqHz: Double, gainDb: Double, q: Double): Biquad {
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * freqHz / sampleRate
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha / a
                return Biquad(
                    b0 = (1.0 + alpha * a) / a0,
                    b1 = (-2.0 * cosW0) / a0,
                    b2 = (1.0 - alpha * a) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha / a) / a0
                )
            }
        }
    }
}
