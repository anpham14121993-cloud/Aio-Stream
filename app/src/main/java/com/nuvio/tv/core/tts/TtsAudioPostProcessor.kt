package com.nuvio.tv.core.tts

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TTS PCM post-processing (`Ll26.e` silence trim + `Lqo4.t` normalization, soft-clipping & WAV export).
 */
object TtsAudioPostProcessor {
    // Punctuation-based silence gap constants (ms) and deterministic jitter fraction (±15%).
    const val PAUSE_COMMA_MS = 200
    const val PAUSE_NEWLINE_MS = 300
    const val PAUSE_PERIOD_MS = 400
    const val PAUSE_ELLIPSIS_MS = 600
    const val PAUSE_JITTER_FRACTION = 0.15f
    const val PAUSE_SEGMENT_EDGE_PAD_MS = 12
    const val PAUSE_SEGMENT_FADE_MS = 8

    // Google Translate Warm EQ & headroom/limiter constants (keep pitch untouched).
    const val GOOGLE_WARM_BASE_PITCH = 0.968f
    const val EQ_HPF_HZ = 70.0
    const val EQ_HPF_Q = 0.7071
    const val EQ_WARM_SHELF_HZ = 260.0
    const val EQ_WARM_SHELF_GAIN_DB = 3.2
    const val EQ_WARM_SHELF_SLOPE = 0.80
    const val EQ_MUD_CUT_HZ = 500.0
    const val EQ_MUD_CUT_GAIN_DB = -1.8
    const val EQ_MUD_CUT_Q = 1.15
    const val EQ_CLARITY_HZ = 2500.0
    const val EQ_CLARITY_GAIN_DB = 1.4
    const val EQ_CLARITY_Q = 1.25
    const val EQ_DEHARSH_HZ = 4200.0
    const val EQ_DEHARSH_GAIN_DB = -2.4
    const val EQ_DEHARSH_Q = 1.15
    const val EQ_AIR_SHELF_HZ = 6500.0
    const val EQ_AIR_SHELF_GAIN_DB = -2.0
    const val EQ_AIR_SHELF_SLOPE = 0.75
    const val WARM_HEADROOM_GAIN = 0.93f
    const val SOFT_LIMITER_KNEE = 0.78f

    // Light feed-forward vocal compressor constants (placed after EQ, before 0.93f headroom).
    const val COMPRESSOR_THRESHOLD_DB = -18.0
    const val COMPRESSOR_RATIO = 2.0
    const val COMPRESSOR_ATTACK_MS = 10.0
    const val COMPRESSOR_RELEASE_MS = 120.0
    const val COMPRESSOR_MAKEUP_GAIN_DB = 2.5

    enum class PauseDelimiter(val baseMs: Int) {
        NONE(0),
        COMMA(PAUSE_COMMA_MS),
        NEWLINE(PAUSE_NEWLINE_MS),
        PERIOD(PAUSE_PERIOD_MS),
        ELLIPSIS(PAUSE_ELLIPSIS_MS)
    }

    private const val SILENCE_THRESHOLD = 0.0052f
    private const val TARGET_PEAK = 0.85f
    private const val MAX_NORM_GAIN = 3.2f

    /**
     * Computes a deterministic pause duration in ms for [delimiter] using [seedKey] and
     * [segmentIndex], jittered within `±PAUSE_JITTER_FRACTION` (±15%).
     */
    fun computePauseDurationMs(
        delimiter: PauseDelimiter,
        seedKey: String,
        segmentIndex: Int
    ): Int {
        if (delimiter == PauseDelimiter.NONE || delimiter.baseMs <= 0) return 0
        var h = 0x811c9dc5.toInt()
        val combined = "$seedKey#$segmentIndex"
        for (ch in combined) {
            h = h xor ch.code
            h *= 0x01000193
        }
        h = h xor (h ushr 16)
        h *= 0x7feb352d
        h = h xor (h ushr 15)
        val u = ((h and 0xFFFF).toFloat() / 32767.5f) - 1.0f // [-1f, +1f]
        val jittered = delimiter.baseMs * (1.0f + u * PAUSE_JITTER_FRACTION)
        val minMs = kotlin.math.ceil(delimiter.baseMs * (1.0f - PAUSE_JITTER_FRACTION)).toInt()
        val maxMs = kotlin.math.floor(delimiter.baseMs * (1.0f + PAUSE_JITTER_FRACTION)).toInt()
        return jittered.roundToInt().coerceIn(minMs, maxMs)
    }

    /**
     * Concatenates audio [segments] with exact silent gaps from [pausesMs] between them (zero
     * pitch change). Each segment's dead leading/trailing silence is trimmed to
     * [PAUSE_SEGMENT_EDGE_PAD_MS] with [PAUSE_SEGMENT_FADE_MS] half-cosine fades.
     */
    fun joinSegmentsWithPauses(
        segments: List<FloatArray>,
        pausesMs: List<Int>,
        sampleRate: Int
    ): FloatArray {
        if (segments.isEmpty()) return FloatArray(0)
        if (sampleRate < 8_000) return segments.first()

        val trimmedList = ArrayList<FloatArray>(segments.size)
        val frameSize = max((sampleRate * 10) / 1000, 64)
        val edgePad = (sampleRate * PAUSE_SEGMENT_EDGE_PAD_MS) / 1000
        val fadeSamplesBase = (sampleRate * PAUSE_SEGMENT_FADE_MS) / 1000

        for (seg in segments) {
            if (seg.isEmpty()) {
                trimmedList.add(seg)
                continue
            }
            var firstActive = -1
            var lastActive = -1
            var pos = 0
            while (pos < seg.size) {
                val end = min(pos + frameSize, seg.size)
                var sum = 0.0f
                for (i in pos until end) sum += abs(seg[i])
                if (sum / (end - pos).toFloat() > SILENCE_THRESHOLD) {
                    if (firstActive < 0) firstActive = pos
                    lastActive = end
                }
                pos = end
            }
            val slice = if (firstActive >= 0 && lastActive > firstActive) {
                val s = max(0, firstActive - edgePad)
                val e = min(seg.size, lastActive + edgePad)
                seg.copyOfRange(s, e)
            } else {
                seg.copyOf()
            }
            val fadeLen = min(fadeSamplesBase, slice.size / 4)
            if (fadeLen > 1) {
                for (i in 0 until fadeLen) {
                    val f = 0.5f * (1.0f - cos(PI * i / fadeLen).toFloat())
                    slice[i] *= f
                    slice[slice.lastIndex - i] *= f
                }
            }
            trimmedList.add(slice)
        }

        var totalSamples = 0
        for (i in trimmedList.indices) {
            totalSamples += trimmedList[i].size
            if (i < trimmedList.lastIndex) {
                val pauseMs = pausesMs.getOrElse(i) { 0 }.coerceAtLeast(0)
                totalSamples += ((pauseMs.toLong() * sampleRate) / 1000L).toInt()
            }
        }
        val merged = FloatArray(totalSamples)
        var writePos = 0
        for (i in trimmedList.indices) {
            val seg = trimmedList[i]
            System.arraycopy(seg, 0, merged, writePos, seg.size)
            writePos += seg.size
            if (i < trimmedList.lastIndex) {
                val pauseMs = pausesMs.getOrElse(i) { 0 }.coerceAtLeast(0)
                writePos += ((pauseMs.toLong() * sampleRate) / 1000L).toInt()
            }
        }
        return merged
    }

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

    /**
     * Consistent warm + crisp cinema voiceover EQ and dynamic end-of-sentence leveling for online
     * TTS voices (e.g. Google Translate). Runs in-place on a mono float PCM buffer:
     * 1. 70 Hz 2nd-order Butterworth high-pass (cleans rumble without starving warmth)
     * 2. +3.2 dB low-shelf @ 260 Hz, S=0.80 (balanced warmth across 100-200 Hz)
     * 3. -1.8 dB peaking EQ @ 500 Hz, Q=1.15 (keeps words clean and non-boxy)
     * 4. +1.4 dB peaking EQ @ 2500 Hz, Q=1.25 (preserves consonant clarity)
     * 5. -2.4 dB peaking EQ @ 4200 Hz, Q=1.15 (tames upper-mid digital harshness)
     * 6. -2.0 dB high-shelf @ 6500 Hz, S=0.75 (smooths MP3 sibilance without dulling)
     * 7. Optional smooth onset/tail contour + headroom (`0.93f`) + soft-knee limiter.
     */
    /**
     * Shapes Google TTS phrasing pauses without changing pitch:
     * 1. Trims inconsistent MP3 leading/trailing dead air to crisp 24 ms / 32 ms pads.
     * 2. Detects internal quiet valleys (>= 80 ms, mean |x| <= 0.007) strictly between active
     *    speech regions and extends (`> 0`) or tightens (`< 0`) them cleanly with 6 ms fades/crossfade.
     */
    fun shapeNaturalPauses(
        samples: FloatArray,
        sampleRate: Int,
        internalPauseDeltaMs: Int
    ): FloatArray {
        if (samples.isEmpty() || sampleRate < 8_000) return samples
        val frameSize = max((sampleRate * 10) / 1000, 64)
        if (samples.size <= frameSize * 4) return samples

        // 1. Consistent leading/trailing dead-air trim (24ms head, 32ms tail, 8ms cosine fades).
        val edgeThresh = 0.006f
        var firstActive = -1
        var lastActive = -1
        var pos = 0
        while (pos < samples.size) {
            val end = min(pos + frameSize, samples.size)
            var sum = 0.0f
            for (i in pos until end) sum += abs(samples[i])
            if (sum / (end - pos).toFloat() > edgeThresh) {
                if (firstActive < 0) firstActive = pos
                lastActive = end
            }
            pos = end
        }
        val trimmed = if (firstActive >= 0 && lastActive > firstActive) {
            val headPad = (sampleRate * 24) / 1000
            val tailPad = (sampleRate * 32) / 1000
            val s = max(0, firstActive - headPad)
            val e = min(samples.size, lastActive + tailPad)
            val slice = samples.copyOfRange(s, e)
            val fadeSamples = min((sampleRate * 8) / 1000, slice.size / 4)
            if (fadeSamples > 1) {
                for (i in 0 until fadeSamples) {
                    val f = 0.5f * (1.0f - cos(PI * i / fadeSamples).toFloat())
                    slice[i] *= f
                    slice[slice.lastIndex - i] *= f
                }
            }
            slice
        } else {
            samples
        }

        if (internalPauseDeltaMs == 0 || trimmed.size <= (sampleRate * 250) / 1000) {
            return trimmed
        }

        // 2. Scan internal quiet valleys (>= 80ms contiguous) strictly between active speech.
        val numFrames = trimmed.size / frameSize
        if (numFrames < 10) return trimmed
        val isQuiet = BooleanArray(numFrames)
        val valleyThresh = 0.007f
        var firstSpeechFrame = -1
        var lastSpeechFrame = -1
        for (f in 0 until numFrames) {
            val fStart = f * frameSize
            val fEnd = min(fStart + frameSize, trimmed.size)
            var sum = 0.0f
            for (i in fStart until fEnd) sum += abs(trimmed[i])
            val quiet = (sum / (fEnd - fStart).toFloat()) <= valleyThresh
            isQuiet[f] = quiet
            if (!quiet) {
                if (firstSpeechFrame < 0) firstSpeechFrame = f
                lastSpeechFrame = f
            }
        }
        if (firstSpeechFrame < 0 || lastSpeechFrame - firstSpeechFrame < 10) {
            return trimmed
        }

        val minValleyFrames = 8 // 80ms @ 10ms/frame
        val fadeLen = max((sampleRate * 6) / 1000, 16)
        val out = ArrayList<Float>(trimmed.size + max(0, (sampleRate * internalPauseDeltaMs) / 1000) * 3)
        var readPos = 0
        var f = firstSpeechFrame
        while (f <= lastSpeechFrame) {
            if (!isQuiet[f]) {
                f++
                continue
            }
            val vStartFrame = f
            while (f <= lastSpeechFrame && isQuiet[f]) f++
            val vEndFrame = f // exclusive
            val vLenFrames = vEndFrame - vStartFrame
            if (vLenFrames < minValleyFrames) continue

            val vStartSample = vStartFrame * frameSize
            val vEndSample = min(vEndFrame * frameSize, trimmed.size)
            val gapSamples = vEndSample - vStartSample
            val gapMs = (gapSamples * 1000) / sampleRate
            val targetMs = (gapMs + internalPauseDeltaMs).coerceIn(65, 520)
            val deltaSamples = ((targetMs - gapMs) * sampleRate) / 1000
            if (deltaSamples == 0) continue

            val mid = vStartSample + gapSamples / 2
            if (deltaSamples > 0) {
                // Copy up to midpoint, gently fade out tail, insert zeros, gently fade in head.
                for (i in readPos until mid) out.add(trimmed[i])
                val outTailFade = min(fadeLen, out.size)
                for (i in 0 until outTailFade) {
                    val idx = out.size - outTailFade + i
                    val gain = 1.0f - (i.toFloat() / outTailFade.toFloat())
                    out[idx] = out[idx] * gain
                }
                repeat(deltaSamples) { out.add(0.0f) }
                readPos = mid
            } else {
                // Tighten by removing (-deltaSamples) around midpoint with a 6ms crossfade.
                val removeSamples = min(-deltaSamples, gapSamples - fadeLen * 2)
                if (removeSamples <= 0) continue
                val cutStart = mid - removeSamples / 2
                val cutEnd = cutStart + removeSamples
                val xfade = min(fadeLen, min(cutStart - readPos, trimmed.size - cutEnd))
                val preEnd = cutStart - xfade
                for (i in readPos until preEnd) out.add(trimmed[i])
                for (i in 0 until xfade) {
                    val t = i.toFloat() / max(1, xfade).toFloat()
                    out.add(trimmed[preEnd + i] * (1.0f - t) + trimmed[cutEnd - xfade + i] * t)
                }
                readPos = cutEnd
            }
        }
        if (readPos == 0) return trimmed
        for (i in readPos until trimmed.size) out.add(trimmed[i])

        val result = FloatArray(out.size)
        for (i in out.indices) result[i] = out[i]
        return result
    }

    fun applyWarmVoiceEnhancement(
        samples: FloatArray,
        sampleRate: Int,
        gainMultiplier: Float = 1.0f,
        tailGainEnd: Float = 1.0f,
        headSoftAttackMs: Int = 0
    ) {
        if (samples.isEmpty() || sampleRate < 8_000) return
        val sr = sampleRate.toDouble()
        val nyquist = sr * 0.45

        val hpf = Biquad.highPass(sr, min(EQ_HPF_HZ, nyquist), EQ_HPF_Q)
        val warmShelf = Biquad.lowShelf(sr, min(EQ_WARM_SHELF_HZ, nyquist), EQ_WARM_SHELF_GAIN_DB, EQ_WARM_SHELF_SLOPE)
        val mudCut = if (EQ_MUD_CUT_HZ < nyquist) {
            Biquad.peakingEq(sr, EQ_MUD_CUT_HZ, EQ_MUD_CUT_GAIN_DB, EQ_MUD_CUT_Q)
        } else {
            null
        }
        val clarityBoost = if (EQ_CLARITY_HZ < nyquist) {
            Biquad.peakingEq(sr, EQ_CLARITY_HZ, EQ_CLARITY_GAIN_DB, EQ_CLARITY_Q)
        } else {
            null
        }
        val deHarsh = if (EQ_DEHARSH_HZ < nyquist) {
            Biquad.peakingEq(sr, EQ_DEHARSH_HZ, EQ_DEHARSH_GAIN_DB, EQ_DEHARSH_Q)
        } else {
            null
        }
        val airSoften = if (EQ_AIR_SHELF_HZ < nyquist) {
            Biquad.highShelf(sr, EQ_AIR_SHELF_HZ, EQ_AIR_SHELF_GAIN_DB, EQ_AIR_SHELF_SLOPE)
        } else {
            null
        }

        val effectiveGain = gainMultiplier.coerceIn(0.75f, 1.35f) * WARM_HEADROOM_GAIN
        val clampedTail = tailGainEnd.coerceIn(0.80f, 1.15f)
        val applyTailEnv = abs(clampedTail - 1.0f) > 0.01f && samples.size > 16
        val lastIdxFloat = (samples.size - 1).coerceAtLeast(1).toFloat()
        val attackSamples = if (headSoftAttackMs > 0 && samples.size > 16) {
            min(samples.size / 4, (sampleRate * headSoftAttackMs.coerceIn(0, 140)) / 1000)
        } else {
            0
        }

        // Feed-forward compressor state (2:1, -18 dB threshold, ~10 ms attack / ~120 ms release).
        val compAttackCoeff = exp(-1.0 / (sr * (COMPRESSOR_ATTACK_MS / 1000.0)))
        val compReleaseCoeff = exp(-1.0 / (sr * (COMPRESSOR_RELEASE_MS / 1000.0)))
        val compMakeupLinear = 10.0.pow(COMPRESSOR_MAKEUP_GAIN_DB / 20.0)
        val compSlope = 1.0 - (1.0 / COMPRESSOR_RATIO)
        var compEnv = 0.0

        for (i in samples.indices) {
            var y = samples[i].toDouble()
            if (!y.isFinite()) {
                samples[i] = 0f
                continue
            }
            y = hpf.process(y)
            y = warmShelf.process(y)
            if (mudCut != null) y = mudCut.process(y)
            if (clarityBoost != null) y = clarityBoost.process(y)
            if (deHarsh != null) y = deHarsh.process(y)
            if (airSoften != null) y = airSoften.process(y)

            // Light compressor after EQ, strictly before headroom (0.93f) and existing limiter.
            val level = abs(y)
            val compCoeff = if (level > compEnv) compAttackCoeff else compReleaseCoeff
            compEnv = compCoeff * compEnv + (1.0 - compCoeff) * level
            val envDb = 20.0 * log10(max(compEnv, 1e-6))
            val compGain = if (envDb > COMPRESSOR_THRESHOLD_DB) {
                val excessDb = envDb - COMPRESSOR_THRESHOLD_DB
                val reductionDb = excessDb * compSlope
                10.0.pow(-reductionDb / 20.0)
            } else {
                1.0
            }
            y *= compGain * compMakeupLinear

            val attackEnv = if (i < attackSamples) {
                val t = i.toFloat() / attackSamples.toFloat()
                val smooth = t * t * (3.0f - 2.0f * t)
                0.90f + 0.10f * smooth
            } else {
                1.0f
            }

            val tailEnv = if (applyTailEnv) {
                val progress = i.toFloat() / lastIdxFloat
                if (progress > 0.65f) {
                    val t = (progress - 0.65f) / 0.35f
                    val smooth = t * t * (3.0f - 2.0f * t)
                    1.0f + (clampedTail - 1.0f) * smooth
                } else {
                    1.0f
                }
            } else {
                1.0f
            }

            val scaled = (y * effectiveGain * attackEnv * tailEnv).toFloat()
            // Gentle soft-knee limiter only above SOFT_LIMITER_KNEE to preserve natural dynamics.
            val absScaled = abs(scaled)
            samples[i] = if (absScaled > SOFT_LIMITER_KNEE) {
                val sign = if (scaled >= 0f) 1f else -1f
                sign * (SOFT_LIMITER_KNEE + 0.20f * fastTanh((absScaled - SOFT_LIMITER_KNEE) * 3.2f))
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
