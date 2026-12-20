package com.nuvio.tv.core.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class WavPcmHeader(
    val sampleRate: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataLength: Int
)

/**
 * Direct [AudioTrack] PCM16 WAV player for TTS playback (`TtsAudioPlayerQueue` and `TtsVoicePreviewPlayer`).
 *
 * Plays uncompressed 16-bit PCM WAV files directly through AudioFlinger (`USAGE_MEDIA` +
 * `CONTENT_TYPE_SPEECH`) without OEM NuPlayer/MediaPlayer 22050 Hz mono WAV quirks, and
 * automatically resamples to 48 kHz stereo if a TV HAL rejects the source format.
 */
internal object TtsWavPcmHelper {
    private const val TARGET_FALLBACK_RATE = 48_000
    private const val MAX_DECODED_COMPRESSED_PCM_BYTES = 4 * 1024 * 1024
    private const val MAX_CODEC_DEQUEUE_LOOPS = 8_000

    @Volatile
    var lastCompressedDecodeError: String? = null

    private fun readLeShort(bytes: ByteArray, offset: Int): Int {
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    fun parseWavHeader(bytes: ByteArray): WavPcmHeader? {
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return null
        if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
            bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
        ) return null

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var audioFormat = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var hasFmt = false

        while (offset + 8 <= bytes.size) {
            val id0 = bytes[offset].toInt().toChar()
            val id1 = bytes[offset + 1].toInt().toChar()
            val id2 = bytes[offset + 2].toInt().toChar()
            val id3 = bytes[offset + 3].toInt().toChar()
            val chunkSizeLong = bb.getInt(offset + 4).toLong() and 0xFFFF_FFFFL
            val chunkStart = offset + 8
            if (chunkStart > bytes.size) break
            val available = (bytes.size - chunkStart).toLong()
            val boundedSize = min(chunkSizeLong, available).toInt().coerceAtLeast(0)

            if (id0 == 'f' && id1 == 'm' && id2 == 't' && id3 == ' ') {
                if (boundedSize < 16) return null
                audioFormat = bb.getShort(chunkStart).toInt() and 0xFFFF
                channels = bb.getShort(chunkStart + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(chunkStart + 4)
                bitsPerSample = bb.getShort(chunkStart + 14).toInt() and 0xFFFF
                hasFmt = true
            } else if (id0 == 'd' && id1 == 'a' && id2 == 't' && id3 == 'a') {
                if (!hasFmt) return null
                if (audioFormat != 1 || bitsPerSample != 16) return null
                if (channels != 1 && channels != 2) return null
                if (sampleRate !in 8000..192_000) return null
                val frameAlign = channels * 2
                val alignedLen = (boundedSize / frameAlign) * frameAlign
                if (alignedLen <= 0) return null
                return WavPcmHeader(
                    sampleRate = sampleRate,
                    channelCount = channels,
                    bitsPerSample = bitsPerSample,
                    dataOffset = chunkStart,
                    dataLength = alignedLen
                )
            }

            // RIFF chunks are word-aligned (odd sizes are followed by 1 pad byte).
            val paddedAdvance = chunkSizeLong + (chunkSizeLong and 1L)
            val next = chunkStart.toLong() + paddedAdvance
            if (next <= offset || next > bytes.size.toLong()) break
            offset = next.toInt()
        }
        return null
    }

    fun resamplePcm16To48kStereo(
        wavBytes: ByteArray,
        header: WavPcmHeader
    ): ByteArray = resampleRawPcm16To48kStereo(
        pcmBytes = wavBytes,
        dataOffset = header.dataOffset,
        dataLength = header.dataLength,
        sampleRate = header.sampleRate,
        channelCount = header.channelCount
    )

    internal fun resampleRawPcm16To48kStereo(
        pcmBytes: ByteArray,
        dataOffset: Int,
        dataLength: Int,
        sampleRate: Int,
        channelCount: Int
    ): ByteArray {
        val srcFrameSize = channelCount * 2
        if (srcFrameSize <= 0 || sampleRate <= 0) return ByteArray(0)
        val srcFrames = dataLength / srcFrameSize
        if (srcFrames <= 0) return ByteArray(0)

        if (sampleRate == TARGET_FALLBACK_RATE) {
            if (channelCount == 2) {
                return pcmBytes.copyOfRange(dataOffset, dataOffset + srcFrames * 4)
            }
            if (channelCount == 1) {
                val out = ByteArray(srcFrames * 4)
                var inOff = dataOffset
                var outOff = 0
                for (i in 0 until srcFrames) {
                    val lo = pcmBytes[inOff++]
                    val hi = pcmBytes[inOff++]
                    out[outOff++] = lo
                    out[outOff++] = hi
                    out[outOff++] = lo
                    out[outOff++] = hi
                }
                return out
            }
        }

        val dstFrames = ((srcFrames.toLong() * TARGET_FALLBACK_RATE) / sampleRate.toLong())
            .toInt()
            .coerceAtLeast(1)
        val out = ByteArray(dstFrames * 4)
        val stepFp = ((sampleRate.toLong() shl 32) + (TARGET_FALLBACK_RATE / 2L)) / TARGET_FALLBACK_RATE.toLong()
        var posFp = 0L
        val lastSrcIdx = srcFrames - 1
        var outOff = 0

        if (channelCount == 1) {
            for (i in 0 until dstFrames) {
                val idx0 = (posFp ushr 32).toInt().coerceAtMost(lastSrcIdx)
                val idx1 = if (idx0 < lastSrcIdx) idx0 + 1 else lastSrcIdx
                val frac15 = ((posFp ushr 17) and 0x7FFFL).toInt()
                val off0 = dataOffset + (idx0 shl 1)
                val off1 = dataOffset + (idx1 shl 1)
                val s0 = readLeShort(pcmBytes, off0)
                val s1 = readLeShort(pcmBytes, off1)
                val sample = (s0 + (((s1 - s0) * frac15) shr 15)).coerceIn(-32768, 32767)
                val lo = (sample and 0xFF).toByte()
                val hi = ((sample ushr 8) and 0xFF).toByte()
                out[outOff++] = lo
                out[outOff++] = hi
                out[outOff++] = lo
                out[outOff++] = hi
                posFp += stepFp
            }
        } else {
            for (i in 0 until dstFrames) {
                val idx0 = (posFp ushr 32).toInt().coerceAtMost(lastSrcIdx)
                val idx1 = if (idx0 < lastSrcIdx) idx0 + 1 else lastSrcIdx
                val frac15 = ((posFp ushr 17) and 0x7FFFL).toInt()
                val off0 = dataOffset + idx0 * srcFrameSize
                val off1 = dataOffset + idx1 * srcFrameSize
                val l0 = readLeShort(pcmBytes, off0)
                val l1 = readLeShort(pcmBytes, off1)
                val r0 = readLeShort(pcmBytes, off0 + 2)
                val r1 = readLeShort(pcmBytes, off1 + 2)
                val left = (l0 + (((l1 - l0) * frac15) shr 15)).coerceIn(-32768, 32767)
                val right = (r0 + (((r1 - r0) * frac15) shr 15)).coerceIn(-32768, 32767)
                out[outOff++] = (left and 0xFF).toByte()
                out[outOff++] = ((left ushr 8) and 0xFF).toByte()
                out[outOff++] = (right and 0xFF).toByte()
                out[outOff++] = ((right ushr 8) and 0xFF).toByte()
                posFp += stepFp
            }
        }
        return out
    }

    /**
     * Appends a short silent PCM16 zero tail after real speech frames so vendor Android TV Audio
     * HALs flush every spoken syllable cleanly while [ActiveWavAudioTrack] monitors drain without
     * calling `AudioTrack.stop()` prematurely.
     */
    internal fun appendSilenceTail(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channelCount: Int,
        tailMs: Long = 64L
    ): ByteArray {
        val frameSize = channelCount.coerceIn(1, 2) * 2
        val safeRate = sampleRate.coerceAtLeast(8_000)
        val tailFrames = ((safeRate * tailMs.coerceIn(0L, 250L)) / 1_000L).toInt()
        if (tailFrames <= 0) return pcmBytes
        return pcmBytes.copyOf(pcmBytes.size + tailFrames * frameSize)
    }

    /**
     * Decodes a PCM16 WAV payload, applies pure-Kotlin WSOLA speed scaling when `speedRatio != 1.0f`
     * (bypassing flaky OEM TV `AudioTrack.playbackParams` speed), and resamples to 48 kHz stereo PCM16.
     */
    internal fun decodeWavTo48kStereoPcm16(
        wavBytes: ByteArray,
        speedRatio: Float = 1.0f,
        pitchShiftRatio: Float = 1.0f,
        gainMultiplier: Float = 1.0f,
        applyWarmVoiceEq: Boolean = false,
        pitchContourDelta: Float = 0.0f,
        tailGainEnd: Float = 1.0f,
        internalPauseDeltaMs: Int = 0,
        headSoftAttackMs: Int = 0
    ): ByteArray? {
        val header = parseWavHeader(wavBytes) ?: return null
        return decodeRawPcm16To48kStereo(
            pcmBytes = wavBytes,
            dataOffset = header.dataOffset,
            dataLength = header.dataLength,
            sampleRate = header.sampleRate,
            channelCount = header.channelCount,
            speedRatio = speedRatio,
            pitchShiftRatio = pitchShiftRatio,
            gainMultiplier = gainMultiplier,
            applyWarmVoiceEq = applyWarmVoiceEq,
            pitchContourDelta = pitchContourDelta,
            tailGainEnd = tailGainEnd,
            internalPauseDeltaMs = internalPauseDeltaMs,
            headSoftAttackMs = headSoftAttackMs
        )
    }

    internal fun decodeRawPcm16To48kStereo(
        pcmBytes: ByteArray,
        dataOffset: Int,
        dataLength: Int,
        sampleRate: Int,
        channelCount: Int,
        speedRatio: Float = 1.0f,
        pitchShiftRatio: Float = 1.0f,
        gainMultiplier: Float = 1.0f,
        applyWarmVoiceEq: Boolean = false,
        pitchContourDelta: Float = 0.0f,
        tailGainEnd: Float = 1.0f,
        internalPauseDeltaMs: Int = 0,
        headSoftAttackMs: Int = 0
    ): ByteArray? {
        if (channelCount != 1 && channelCount != 2) return null
        if (sampleRate !in 8000..192_000) return null
        val srcFrames = dataLength / (channelCount * 2)
        if (srcFrames <= 0) return null

        val clampedPitch = pitchShiftRatio.coerceIn(0.92f, 1.08f)
        val clampedGain = gainMultiplier.coerceIn(0.75f, 1.35f)
        val clampedContour = pitchContourDelta.coerceIn(-0.08f, 0.08f)
        val clampedTailGain = tailGainEnd.coerceIn(0.80f, 1.15f)
        val needsDsp = applyWarmVoiceEq ||
            abs(speedRatio - 1.0f) > 0.03f ||
            abs(clampedPitch - 1.0f) > 0.005f ||
            abs(clampedGain - 1.0f) > 0.01f ||
            abs(clampedContour) > 0.003f ||
            abs(clampedTailGain - 1.0f) > 0.01f ||
            internalPauseDeltaMs != 0 ||
            headSoftAttackMs > 0

        if (!needsDsp) {
            return resampleRawPcm16To48kStereo(
                pcmBytes = pcmBytes,
                dataOffset = dataOffset,
                dataLength = dataLength,
                sampleRate = sampleRate,
                channelCount = channelCount
            )
        }

        val monoFloat = FloatArray(srcFrames)
        if (channelCount == 1) {
            var off = dataOffset
            for (i in 0 until srcFrames) {
                monoFloat[i] = readLeShort(pcmBytes, off) * (1.0f / 32768.0f)
                off += 2
            }
        } else {
            var off = dataOffset
            for (i in 0 until srcFrames) {
                val l = readLeShort(pcmBytes, off).toFloat()
                val r = readLeShort(pcmBytes, off + 2).toFloat()
                monoFloat[i] = (l + r) * (0.5f / 32768.0f)
                off += 4
            }
        }

        val shaped = if (applyWarmVoiceEq && internalPauseDeltaMs != 0) {
            TtsAudioPostProcessor.shapeNaturalPauses(monoFloat, sampleRate, internalPauseDeltaMs)
        } else {
            monoFloat
        }

        if (applyWarmVoiceEq) {
            TtsAudioPostProcessor.applyWarmVoiceEnhancement(
                samples = shaped,
                sampleRate = sampleRate,
                gainMultiplier = clampedGain,
                tailGainEnd = clampedTailGain,
                headSoftAttackMs = headSoftAttackMs
            )
        } else if (abs(clampedGain - 1.0f) > 0.01f) {
            for (i in shaped.indices) {
                shaped[i] = (shaped[i] * clampedGain).coerceIn(-1.0f, 1.0f)
            }
        }

        val wsolaSpeed = (speedRatio / clampedPitch).coerceIn(0.65f, 2.0f)
        val stretched = if (abs(wsolaSpeed - 1.0f) > 0.015f) {
            WsolaTimeStretcher.timeStretch(shaped, sampleRate, wsolaSpeed)
        } else {
            shaped
        }
        if (stretched.isEmpty()) return ByteArray(0)

        val effectiveSrcRate = (sampleRate * clampedPitch).roundToInt().coerceIn(8_000, 192_000)
        val dstFrames = ((stretched.size.toLong() * TARGET_FALLBACK_RATE) / effectiveSrcRate.toLong())
            .toInt()
            .coerceAtLeast(1)
        val lastIdx = stretched.lastIndex

        if (abs(clampedContour) > 0.003f && stretched.size > 32) {
            val baseStep = effectiveSrcRate.toDouble() / TARGET_FALLBACK_RATE.toDouble()
            val lastIdxD = lastIdx.toDouble().coerceAtLeast(1.0)
            val maxOutFrames = ((dstFrames * 12L) / 10L + 32L).toInt()
            val out = ByteArray(maxOutFrames * 4)
            var pos = 0.0
            var outOff = 0
            var outFrames = 0
            while (pos < lastIdxD && outFrames < maxOutFrames) {
                val idx0 = pos.toInt().coerceAtMost(lastIdx)
                val idx1 = if (idx0 < lastIdx) idx0 + 1 else lastIdx
                val frac = (pos - idx0).toFloat()
                val sampleFloat = stretched[idx0] + (stretched[idx1] - stretched[idx0]) * frac
                val pcm16 = (sampleFloat * 32767.0f).toInt().coerceIn(-32768, 32767)
                val lo = (pcm16 and 0xFF).toByte()
                val hi = ((pcm16 ushr 8) and 0xFF).toByte()
                out[outOff++] = lo
                out[outOff++] = hi
                out[outOff++] = lo
                out[outOff++] = hi

                val progress = pos / lastIdxD
                val contourFactor = if (progress > 0.62) {
                    val t = (progress - 0.62) / 0.38
                    val smooth = t * t * (3.0 - 2.0 * t)
                    1.0 + clampedContour.toDouble() * smooth
                } else {
                    1.0
                }
                pos += baseStep * contourFactor
                outFrames++
            }
            return out.copyOf(outOff)
        }

        val out = ByteArray(dstFrames * 4)
        val stepFp = ((effectiveSrcRate.toLong() shl 32) + (TARGET_FALLBACK_RATE / 2L)) / TARGET_FALLBACK_RATE.toLong()
        var posFp = 0L
        var outOff = 0
        for (i in 0 until dstFrames) {
            val idx0 = (posFp ushr 32).toInt().coerceAtMost(lastIdx)
            val idx1 = if (idx0 < lastIdx) idx0 + 1 else lastIdx
            val frac = ((posFp ushr 16) and 0xFFFFL).toFloat() * (1.0f / 65536.0f)
            val sampleFloat = stretched[idx0] + (stretched[idx1] - stretched[idx0]) * frac
            val pcm16 = (sampleFloat * 32767.0f).toInt().coerceIn(-32768, 32767)
            val lo = (pcm16 and 0xFF).toByte()
            val hi = ((pcm16 ushr 8) and 0xFF).toByte()
            out[outOff++] = lo
            out[outOff++] = hi
            out[outOff++] = lo
            out[outOff++] = hi
            posFp += stepFp
        }
        return out
    }

    /**
     * Decodes a compressed audio file (e.g. Google TTS `.mp3`) into mono float PCM and its
     * native sample rate for segment-level pause insertion & phrase pacing.
     */
    internal fun decodeCompressedAudioToMonoFloat(file: File): Pair<FloatArray, Int>? {
        val isMp3 = file.name.endsWith(".mp3", ignoreCase = true)
        val decoderNames: List<String?> = if (isMp3) {
            listOf(null, "c2.android.mp3.decoder", "OMX.google.mp3.decoder")
        } else {
            listOf(null)
        }
        var lastError: String? = null
        for (decoderName in decoderNames) {
            val res = decodeCompressedAudioToRawPcm(file, decoderName)
            if (res.rawPcm != null && res.rawPcm.isNotEmpty()) {
                val srcFrames = res.rawPcm.size / (res.channelCount * 2)
                if (srcFrames > 0) {
                    val mono = FloatArray(srcFrames)
                    if (res.channelCount == 1) {
                        var off = 0
                        for (i in 0 until srcFrames) {
                            mono[i] = readLeShort(res.rawPcm, off) * (1.0f / 32768.0f)
                            off += 2
                        }
                    } else {
                        var off = 0
                        for (i in 0 until srcFrames) {
                            val l = readLeShort(res.rawPcm, off).toFloat()
                            val r = readLeShort(res.rawPcm, off + 2).toFloat()
                            mono[i] = (l + r) * (0.5f / 32768.0f)
                            off += 4
                        }
                    }
                    lastCompressedDecodeError = null
                    return mono to res.sampleRate
                }
            }
            if (!res.error.isNullOrBlank()) lastError = res.error
            if (decoderName == null && !isMp3 && res.mime != "audio/mpeg") break
        }
        lastCompressedDecodeError = lastError ?: "decode failed"
        return null
    }

    private data class RawCompressedDecodeResult(
        val rawPcm: ByteArray? = null,
        val sampleRate: Int = 24_000,
        val channelCount: Int = 1,
        val mime: String? = null,
        val error: String? = null
    )

    private fun decodeCompressedAudioToRawPcm(
        file: File,
        forcedDecoderName: String?
    ): RawCompressedDecodeResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var resolvedMime: String? = null
        try {
            try {
                java.io.FileInputStream(file).use { fis -> extractor.setDataSource(fis.fd) }
            } catch (_: Throwable) {
                extractor.setDataSource(file.absolutePath)
            }
            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    resolvedMime = mime
                    break
                }
            }
            if (audioTrackIdx < 0 || trackFormat == null) {
                return RawCompressedDecodeResult(error = "no audio track")
            }
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: return RawCompressedDecodeResult(error = "no mime")
            resolvedMime = mime
            extractor.selectTrack(audioTrackIdx)

            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                24_000
            }
            var channelCount = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            val decoder = if (forcedDecoderName != null) {
                MediaCodec.createByCodecName(forcedDecoderName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val pcmOut = ByteArrayOutputStream(32 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var scratch = ByteArray(8 * 1024)
            var inputDone = false
            var outputDone = false
            var loops = 0
            while (!outputDone && loops < MAX_CODEC_DEQUEUE_LOOPS) {
                loops++
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime.coerceAtLeast(0L), 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            val enc = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            if (enc != AudioFormat.ENCODING_PCM_16BIT) {
                                return RawCompressedDecodeResult(mime = mime, error = "pcm_enc=$enc")
                            }
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val size = bufferInfo.size
                        if (size > 0) {
                            val outBuf = decoder.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                if (scratch.size < size) scratch = ByteArray(size)
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + size)
                                outBuf.get(scratch, 0, size)
                                if (pcmOut.size() + size > MAX_DECODED_COMPRESSED_PCM_BYTES) {
                                    decoder.releaseOutputBuffer(outIdx, false)
                                    return RawCompressedDecodeResult(mime = mime, error = "pcm overflow")
                                }
                                pcmOut.write(scratch, 0, size)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            if (!outputDone) return RawCompressedDecodeResult(mime = mime, error = "timeout")
            if (pcmOut.size() <= 0) return RawCompressedDecodeResult(mime = mime, error = "empty pcm")
            if (channelCount != 1 && channelCount != 2) return RawCompressedDecodeResult(mime = mime, error = "channels=$channelCount")
            return RawCompressedDecodeResult(
                rawPcm = pcmOut.toByteArray(),
                sampleRate = sampleRate,
                channelCount = channelCount,
                mime = mime
            )
        } catch (t: Throwable) {
            return RawCompressedDecodeResult(mime = resolvedMime, error = "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Decodes a short compressed audio clip (e.g. Google Translate `.mp3`) via
     * [MediaExtractor] + [MediaCodec] directly into 48 kHz stereo PCM16 so [PersistentTtsAudioStream]
     * can play it with optional Warm Cinema Voice EQ and subtle cue-level pitch/speed prosody.
     *
     * Tries the platform default decoder first, and falls back to Android's software MP3 decoders
     * (`c2.android.mp3.decoder`, `OMX.google.mp3.decoder`) if an OEM TV hardware codec fails.
     */
    internal fun decodeCompressedAudioTo48kStereoPcm16(
        file: File,
        speedRatio: Float = 1.0f,
        pitchShiftRatio: Float = 1.0f,
        gainMultiplier: Float = 1.0f,
        applyWarmVoiceEq: Boolean = false,
        pitchContourDelta: Float = 0.0f,
        tailGainEnd: Float = 1.0f,
        internalPauseDeltaMs: Int = 0,
        headSoftAttackMs: Int = 0
    ): ByteArray? {
        val isMp3 = file.name.endsWith(".mp3", ignoreCase = true)
        val decoderNames: List<String?> = if (isMp3) {
            listOf(null, "c2.android.mp3.decoder", "OMX.google.mp3.decoder")
        } else {
            listOf(null)
        }
        var lastError: String? = null
        for (decoderName in decoderNames) {
            val result = decodeCompressedAudioAttempt(
                file = file,
                forcedDecoderName = decoderName,
                speedRatio = speedRatio,
                pitchShiftRatio = pitchShiftRatio,
                gainMultiplier = gainMultiplier,
                applyWarmVoiceEq = applyWarmVoiceEq,
                pitchContourDelta = pitchContourDelta,
                tailGainEnd = tailGainEnd,
                internalPauseDeltaMs = internalPauseDeltaMs,
                headSoftAttackMs = headSoftAttackMs
            )
            if (result.pcm != null) {
                lastCompressedDecodeError = null
                return result.pcm
            }
            if (!result.error.isNullOrBlank()) {
                lastError = result.error
            }
            // If it isn't an MP3 stream (or default failed with non-MP3 MIME), don't try MP3 decoders.
            if (decoderName == null && !isMp3 && result.mime != "audio/mpeg") {
                break
            }
        }
        lastCompressedDecodeError = lastError ?: "decode failed"
        return null
    }

    private data class CompressedDecodeResult(
        val pcm: ByteArray? = null,
        val mime: String? = null,
        val error: String? = null
    )

    private fun decodeCompressedAudioAttempt(
        file: File,
        forcedDecoderName: String?,
        speedRatio: Float,
        pitchShiftRatio: Float,
        gainMultiplier: Float,
        applyWarmVoiceEq: Boolean,
        pitchContourDelta: Float,
        tailGainEnd: Float,
        internalPauseDeltaMs: Int,
        headSoftAttackMs: Int
    ): CompressedDecodeResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var resolvedMime: String? = null
        try {
            try {
                java.io.FileInputStream(file).use { fis ->
                    extractor.setDataSource(fis.fd)
                }
            } catch (_: Throwable) {
                extractor.setDataSource(file.absolutePath)
            }
            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    resolvedMime = mime
                    break
                }
            }
            if (audioTrackIdx < 0 || trackFormat == null) {
                return CompressedDecodeResult(error = "no audio track")
            }
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: return CompressedDecodeResult(error = "no mime")
            resolvedMime = mime
            extractor.selectTrack(audioTrackIdx)

            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                24_000
            }
            var channelCount = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            val decoder = if (forcedDecoderName != null) {
                MediaCodec.createByCodecName(forcedDecoderName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val pcmOut = ByteArrayOutputStream(32 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var scratch = ByteArray(8 * 1024)
            var inputDone = false
            var outputDone = false
            var loops = 0

            while (!outputDone && loops < MAX_CODEC_DEQUEUE_LOOPS) {
                loops++
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            val enc = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            if (enc != AudioFormat.ENCODING_PCM_16BIT) {
                                return CompressedDecodeResult(mime = mime, error = "pcm_enc=$enc")
                            }
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val size = bufferInfo.size
                        if (size > 0) {
                            val outBuf = decoder.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                if (scratch.size < size) {
                                    scratch = ByteArray(size)
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + size)
                                outBuf.get(scratch, 0, size)
                                if (pcmOut.size() + size > MAX_DECODED_COMPRESSED_PCM_BYTES) {
                                    decoder.releaseOutputBuffer(outIdx, false)
                                    return CompressedDecodeResult(mime = mime, error = "pcm overflow")
                                }
                                pcmOut.write(scratch, 0, size)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (!outputDone) {
                return CompressedDecodeResult(mime = mime, error = "timeout")
            }
            if (pcmOut.size() <= 0) {
                return CompressedDecodeResult(mime = mime, error = "empty pcm")
            }
            val rawPcm = pcmOut.toByteArray()
            val decoded = decodeRawPcm16To48kStereo(
                pcmBytes = rawPcm,
                dataOffset = 0,
                dataLength = rawPcm.size,
                sampleRate = sampleRate,
                channelCount = channelCount,
                speedRatio = speedRatio,
                pitchShiftRatio = pitchShiftRatio,
                gainMultiplier = gainMultiplier,
                applyWarmVoiceEq = applyWarmVoiceEq,
                pitchContourDelta = pitchContourDelta,
                tailGainEnd = tailGainEnd,
                internalPauseDeltaMs = internalPauseDeltaMs,
                headSoftAttackMs = headSoftAttackMs
            )
            return if (decoded != null) {
                CompressedDecodeResult(pcm = decoded, mime = mime)
            } else {
                CompressedDecodeResult(mime = mime, error = "resample failed")
            }
        } catch (t: Throwable) {
            return CompressedDecodeResult(
                mime = resolvedMime,
                error = "${t.javaClass.simpleName}: ${t.message}"
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}

/**
 * Non-blocking [Handler]-driven [AudioTrack] playback controller for one PCM16 WAV clip.
 * All methods must be invoked on the owner [Handler]'s Looper thread.
 */
internal class ActiveWavAudioTrack(
    private val handler: Handler,
    private val audioAttributes: AudioAttributes,
    file: File,
    private val effectiveSpeed: Float,
    volumePercent: Int,
    private val onCompleted: () -> Unit,
    private val onError: (String) -> Unit
) {
    private val track: AudioTrack
    private val pcmData: ByteArray
    private val audioFrames: Int
    private val totalFrames: Int
    private val sampleRate: Int
    private val bufferSizeBytes: Int
    private var activeSpeed: Float = 1.0f
    private var totalClipMs: Long
    private var enhancer: LoudnessEnhancer? = null

    private var writtenBytes = 0
    private var drainStartMs = -1L
    private var drainBudgetMs = -1L
    private var activePlayedMs = 0L
    private var activeResumeUptimeMs = -1L
    private var paused = false
    private var stoppedOrReleased = false

    private val pumpRunnable = object : Runnable {
        override fun run() {
            pumpOnHandlerThread()
        }
    }

    init {
        val rawBytes = file.readBytes()
        val header = TtsWavPcmHelper.parseWavHeader(rawBytes)
            ?: throw IllegalArgumentException("Not an uncompressed 16-bit PCM WAV")

        val nativeMask = if (header.channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val nativeMinBuf = AudioTrack.getMinBufferSize(
            header.sampleRate,
            nativeMask,
            AudioFormat.ENCODING_PCM_16BIT
        )

        var chosenRate = header.sampleRate
        var chosenChannels = header.channelCount
        var chosenMask = nativeMask
        var chosenPcm = rawBytes.copyOfRange(header.dataOffset, header.dataOffset + header.dataLength)

        var builtResult = tryBuildTrack(
            rate = chosenRate,
            mask = chosenMask,
            minBuf = nativeMinBuf,
            frameSize = chosenChannels * 2
        )

        if (builtResult == null) {
            chosenRate = 48_000
            chosenChannels = 2
            chosenMask = AudioFormat.CHANNEL_OUT_STEREO
            chosenPcm = TtsWavPcmHelper.resamplePcm16To48kStereo(rawBytes, header)
            val fallbackMinBuf = AudioTrack.getMinBufferSize(
                chosenRate,
                chosenMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            builtResult = tryBuildTrack(
                rate = chosenRate,
                mask = chosenMask,
                minBuf = fallbackMinBuf,
                frameSize = 4
            )
        }

        val pair = builtResult ?: throw IllegalStateException("AudioTrack init failed (${header.sampleRate}Hz ${header.channelCount}ch)")
        track = pair.first
        bufferSizeBytes = pair.second
        val paddedPcm = TtsWavPcmHelper.appendSilenceTail(
            pcmBytes = chosenPcm,
            sampleRate = chosenRate,
            channelCount = chosenChannels,
            tailMs = 96L
        )
        pcmData = paddedPcm
        sampleRate = chosenRate
        audioFrames = chosenPcm.size / (chosenChannels * 2)
        totalFrames = paddedPcm.size / (chosenChannels * 2)
        totalClipMs = ((audioFrames * 1000.0) / sampleRate).toLong()

        updateVolumePercent(volumePercent)
    }

    private fun tryBuildTrack(
        rate: Int,
        mask: Int,
        minBuf: Int,
        frameSize: Int
    ): Pair<AudioTrack, Int>? {
        if (minBuf <= 0) return null
        val targetBuf = max(minBuf, (rate / 8) * frameSize)
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(mask)
            .build()
        return try {
            val candidate = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (candidate.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { candidate.release() }
                null
            } else {
                candidate to targetBuf
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun start() {
        if (stoppedOrReleased) return
        paused = false
        // Prefill up to the hardware buffer before play() to eliminate initial startup silence/underrun.
        val initialChunk = min(bufferSizeBytes, pcmData.size)
        if (initialChunk > 0) {
            val prewrote = track.write(pcmData, 0, initialChunk, AudioTrack.WRITE_NON_BLOCKING)
            if (prewrote > 0) {
                writtenBytes += prewrote
            }
        }
        activeResumeUptimeMs = android.os.SystemClock.elapsedRealtime()
        track.play()
        val targetSpeed = effectiveSpeed.coerceIn(0.6f, 2.0f)
        activeSpeed = if (abs(targetSpeed - 1.0f) > 0.02f) {
            val applied = runCatching {
                track.playbackParams = PlaybackParams()
                    .setSpeed(targetSpeed)
                    .setPitch(1.0f)
                track.playbackParams.speed
            }.getOrNull()
            if (applied != null && abs(applied - targetSpeed) < 0.25f) applied else 1.0f
        } else {
            1.0f
        }
        totalClipMs = ((audioFrames * 1000.0) / (sampleRate * activeSpeed)).toLong()
        if (writtenBytes >= pcmData.size) {
            markWrittenComplete()
        }
        pumpOnHandlerThread()
    }

    fun setPaused(pausePlayback: Boolean) {
        if (stoppedOrReleased) return
        if (paused == pausePlayback) return
        paused = pausePlayback
        handler.removeCallbacks(pumpRunnable)
        if (pausePlayback) {
            if (activeResumeUptimeMs >= 0L) {
                activePlayedMs += (android.os.SystemClock.elapsedRealtime() - activeResumeUptimeMs).coerceAtLeast(0L)
                activeResumeUptimeMs = -1L
            }
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
            }
            drainStartMs = -1L
        } else {
            activeResumeUptimeMs = android.os.SystemClock.elapsedRealtime()
            runCatching { track.play() }
            pumpOnHandlerThread()
        }
    }

    fun updateVolumePercent(percent: Int) {
        if (stoppedOrReleased) return
        val ratio = (percent / 100.0f).coerceIn(0.0f, 1.5f)
        val vol = ratio.coerceAtMost(1.0f)
        runCatching { track.setVolume(vol) }

        if (ratio > 1.01f) {
            val gainMb = ((ratio - 1.0f) * 2800.0f).roundToInt().coerceIn(0, 1400)
            runCatching {
                val active = enhancer ?: LoudnessEnhancer(track.audioSessionId).also { enhancer = it }
                active.setTargetGain(gainMb)
                active.enabled = true
            }
        } else {
            runCatching { enhancer?.enabled = false }
        }
    }

    fun release() {
        if (stoppedOrReleased) return
        stoppedOrReleased = true
        handler.removeCallbacks(pumpRunnable)
        runCatching { enhancer?.release() }
        enhancer = null
        runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                track.pause()
                track.flush()
                track.stop()
            }
        }
        runCatching { track.release() }
    }

    private fun markWrittenComplete() {
        // Never call track.stop() immediately after play(): vendor Android TV Audio HALs cancel
        // or mute short MODE_STREAM buffers in STATE_STOPPING before MixerThread drains them.
        // Keep PLAYSTATE_PLAYING while trailing silence drains and stop() only in release().
        val headNow = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        val remainingFrames = (totalFrames - headNow).coerceAtLeast(0L)
        drainBudgetMs = ((remainingFrames * 1000.0) / (sampleRate * activeSpeed)).toLong() + 480L
        drainStartMs = android.os.SystemClock.elapsedRealtime()
    }

    private fun pumpOnHandlerThread() {
        if (stoppedOrReleased || paused) return
        try {
            if (writtenBytes < pcmData.size) {
                val chunk = min(16_384, pcmData.size - writtenBytes)
                val wrote = track.write(pcmData, writtenBytes, chunk, AudioTrack.WRITE_NON_BLOCKING)
                if (wrote < 0) {
                    val err = "AudioTrack write error=$wrote"
                    release()
                    onError(err)
                    return
                }
                if (wrote > 0) {
                    writtenBytes += wrote
                }
                if (writtenBytes >= pcmData.size) {
                    markWrittenComplete()
                }
                handler.postDelayed(pumpRunnable, if (wrote > 0 && writtenBytes < pcmData.size) 8L else 20L)
                return
            }

            val head = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
            val now = android.os.SystemClock.elapsedRealtime()
            if (drainStartMs < 0L) {
                val remNow = (totalFrames - head).coerceAtLeast(0L)
                drainBudgetMs = ((remNow * 1000.0) / (sampleRate * activeSpeed)).toLong() + 480L
                drainStartMs = now
            }
            val remainingAudioFrames = (audioFrames - head).coerceAtLeast(0L)
            val totalActiveMs = activePlayedMs + if (activeResumeUptimeMs >= 0L) {
                (now - activeResumeUptimeMs).coerceAtLeast(0L)
            } else {
                0L
            }

            if (remainingAudioFrames <= 0L ||
                (now - drainStartMs) >= drainBudgetMs ||
                totalActiveMs >= totalClipMs + 520L
            ) {
                release()
                onCompleted()
            } else {
                handler.postDelayed(pumpRunnable, 20L)
            }
        } catch (t: Throwable) {
            release()
            onError(t.message ?: t.javaClass.simpleName)
        }
    }
}

/**
 * Persistent single-stream 48 kHz stereo PCM16 [AudioTrack] writer for consecutive movie TTS playback.
 *
 * Unlike [ActiveWavAudioTrack], which creates and destroys an `AudioTrack` on every sentence (used
 * for one-shot voice previews), this stream keeps one 48 kHz stereo AudioFlinger sink open for the
 * duration of playback so Android TV Audio HALs never drop alternating sentences or trigger HDMI
 * re-lock mutes between consecutive dialogue lines.
 */
internal class PersistentTtsAudioStream(
    private val audioAttributes: AudioAttributes,
    initialVolumePercent: Int,
    private val hasQueuedNext: () -> Boolean
) {
    private data class QueuedPcmClip(
        val pcm48kStereo: ByteArray,
        val generation: Long,
        val postPauseMs: Int = DEFAULT_INTER_CLIP_PAUSE_MS,
        val onCompleted: () -> Unit,
        val onError: (String) -> Unit
    )

    private val lock = Object()
    private val trackLock = Object()
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var volumePercent: Int = initialVolumePercent.coerceIn(0, 150)

    @Volatile
    private var paused = false

    @Volatile
    private var released = false

    private var pendingClip: QueuedPcmClip? = null
    private var track: AudioTrack? = null
    private var enhancer: LoudnessEnhancer? = null

    private val writerThread = Thread({ writerLoop() }, "TtsPcmStreamWriter").apply {
        isDaemon = true
        start()
    }

    fun submitAudioFile(
        file: File,
        speedRatio: Float,
        pitchShiftRatio: Float = 1.0f,
        gainMultiplier: Float = 1.0f,
        applyWarmVoiceEq: Boolean = false,
        pitchContourDelta: Float = 0.0f,
        tailGainEnd: Float = 1.0f,
        internalPauseDeltaMs: Int = 0,
        headSoftAttackMs: Int = 0,
        postPauseMs: Int = DEFAULT_INTER_CLIP_PAUSE_MS,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (released || !file.exists() || file.length() < 44L) return false
        val pcm48k = if (file.name.endsWith(".wav", ignoreCase = true)) {
            val wavBytes = runCatching { file.readBytes() }.getOrNull() ?: return false
            TtsWavPcmHelper.decodeWavTo48kStereoPcm16(
                wavBytes = wavBytes,
                speedRatio = speedRatio,
                pitchShiftRatio = pitchShiftRatio,
                gainMultiplier = gainMultiplier,
                applyWarmVoiceEq = applyWarmVoiceEq,
                pitchContourDelta = pitchContourDelta,
                tailGainEnd = tailGainEnd,
                internalPauseDeltaMs = internalPauseDeltaMs,
                headSoftAttackMs = headSoftAttackMs
            )
        } else {
            TtsWavPcmHelper.decodeCompressedAudioTo48kStereoPcm16(
                file = file,
                speedRatio = speedRatio,
                pitchShiftRatio = pitchShiftRatio,
                gainMultiplier = gainMultiplier,
                applyWarmVoiceEq = applyWarmVoiceEq,
                pitchContourDelta = pitchContourDelta,
                tailGainEnd = tailGainEnd,
                internalPauseDeltaMs = internalPauseDeltaMs,
                headSoftAttackMs = headSoftAttackMs
            )
        } ?: return false
        if (pcm48k.isEmpty()) return false

        // Pre-verify AudioTrack can initialize on this device before committing away from MediaPlayer fallback.
        if (ensureTrack() == null) return false

        synchronized(lock) {
            if (released) return false
            pendingClip = QueuedPcmClip(
                pcm48kStereo = pcm48k,
                generation = generation.get(),
                postPauseMs = postPauseMs,
                onCompleted = onCompleted,
                onError = onError
            )
            lock.notifyAll()
        }
        return true
    }

    fun submitWav(
        file: File,
        speedRatio: Float,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ): Boolean = submitAudioFile(
        file = file,
        speedRatio = speedRatio,
        onCompleted = onCompleted,
        onError = onError
    )

    fun updateVolumePercent(percent: Int) {
        volumePercent = percent.coerceIn(0, 150)
        synchronized(trackLock) {
            track?.let { applyVolumeToTrack(it, volumePercent) }
        }
    }

    fun setPaused(pausePlayback: Boolean) {
        synchronized(lock) {
            if (released || paused == pausePlayback) return
            paused = pausePlayback
            lock.notifyAll()
        }
        synchronized(trackLock) {
            val activeTrack = track ?: return
            runCatching {
                if (pausePlayback) {
                    if (activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        activeTrack.pause()
                    }
                } else {
                    if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        activeTrack.play()
                    }
                }
            }
        }
    }

    fun flushAndCancel() {
        generation.incrementAndGet()
        synchronized(lock) {
            pendingClip = null
            lock.notifyAll()
        }
        synchronized(trackLock) {
            val activeTrack = track ?: return
            runCatching {
                if (activeTrack.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    activeTrack.pause()
                    activeTrack.flush()
                }
            }
        }
    }

    fun release() {
        generation.incrementAndGet()
        synchronized(lock) {
            if (released) return
            released = true
            pendingClip = null
            lock.notifyAll()
        }
        releaseTrackResources()
        runCatching { writerThread.join(250L) }
    }

    private fun ensureTrack(): AudioTrack? {
        synchronized(trackLock) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.let { return it }
            releaseTrackLocked()
            val minBuf = AudioTrack.getMinBufferSize(
                TARGET_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return null
            val targetBuf = max(minBuf, (TARGET_RATE / 5) * 4)
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(TARGET_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val built = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } ?: return null
            track = built
            applyVolumeToTrack(built, volumePercent)
            return built
        }
    }

    private fun releaseTrackResources() {
        synchronized(trackLock) {
            releaseTrackLocked()
        }
    }

    private fun releaseTrackLocked() {
        runCatching { enhancer?.release() }
        enhancer = null
        val old = track
        track = null
        if (old != null) {
            runCatching {
                if (old.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    old.pause()
                    old.flush()
                    old.stop()
                }
            }
            runCatching { old.release() }
        }
    }

    private fun applyVolumeToTrack(target: AudioTrack, percent: Int) {
        val ratio = (percent / 100.0f).coerceIn(0.0f, 1.5f)
        runCatching { target.setVolume(ratio.coerceAtMost(1.0f)) }
        if (ratio > 1.01f) {
            val gainMb = ((ratio - 1.0f) * 2800.0f).roundToInt().coerceIn(0, 1400)
            runCatching {
                val active = enhancer ?: LoudnessEnhancer(target.audioSessionId).also { enhancer = it }
                active.setTargetGain(gainMb)
                active.enabled = true
            }
        } else {
            runCatching { enhancer?.enabled = false }
        }
    }

    private fun writerLoop() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        val silenceChunk = ByteArray(WRITE_CHUNK_BYTES)
        while (true) {
            val clip: QueuedPcmClip? = synchronized(lock) {
                while (!released && (paused || pendingClip == null)) {
                    lock.wait(500L)
                }
                if (released) null else pendingClip?.also { pendingClip = null }
            }
            if (clip == null) break
            if (clip.generation != generation.get()) continue

            playClipOnTrack(clip, silenceChunk)
        }
    }

    private fun playClipOnTrack(clip: QueuedPcmClip, silenceChunk: ByteArray) {
        var activeTrack: AudioTrack = ensureTrack() ?: run {
            clip.onError("AudioTrack 48k stereo init failed")
            return
        }
        runCatching {
            if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                activeTrack.play()
            }
        }.onFailure {
            clip.onError(it.message ?: it.javaClass.simpleName)
            return
        }

        val data = clip.pcm48kStereo
        var offset = 0
        var retriedDead = false
        while (offset < data.size) {
            if (released || clip.generation != generation.get()) return
            if (paused) {
                synchronized(lock) {
                    while (!released && paused && clip.generation == generation.get()) {
                        lock.wait(250L)
                    }
                }
                if (released || clip.generation != generation.get()) return
                activeTrack = ensureTrack() ?: return
                runCatching {
                    if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        activeTrack.play()
                    }
                }
            }

            val len = min(WRITE_CHUNK_BYTES, data.size - offset)
            val wrote = try {
                activeTrack.write(data, offset, len, AudioTrack.WRITE_BLOCKING)
            } catch (t: Throwable) {
                clip.onError(t.message ?: t.javaClass.simpleName)
                return
            }
            if (wrote < 0) {
                if (!retriedDead && !released && clip.generation == generation.get()) {
                    retriedDead = true
                    releaseTrackResources()
                    val rebuilt = ensureTrack()
                    if (rebuilt != null) {
                        activeTrack = rebuilt
                        runCatching { activeTrack.play() }
                        continue
                    }
                }
                clip.onError("AudioTrack write error=$wrote")
                return
            }
            if (wrote == 0) {
                Thread.sleep(8L)
            } else {
                offset += wrote
            }
        }

        if (released || clip.generation != generation.get()) return

        // Write natural breathing pause before waking the next clip.
        val interPauseBytes = (((clip.postPauseMs.coerceIn(36, 320).toLong() * TARGET_RATE) / 1000L).toInt()) * 4
        writeSilenceBytes(activeTrack, silenceChunk, interPauseBytes, clip.generation, interruptOnPending = false)

        // Dispatch completion on owner queue BEFORE writing the longer HDMI drain tail if idle.
        clip.onCompleted()

        if (released || clip.generation != generation.get()) return
        val moreSoon = synchronized(lock) {
            if (pendingClip == null && !hasQueuedNext() && !released && !paused) {
                lock.wait(30L)
            }
            pendingClip != null || hasQueuedNext()
        }
        if (!moreSoon && !released && !paused && clip.generation == generation.get()) {
            writeSilenceBytes(activeTrack, silenceChunk, IDLE_TAIL_SILENCE_BYTES, clip.generation, interruptOnPending = true)
        }
    }

    private fun writeSilenceBytes(
        activeTrack: AudioTrack,
        zeros: ByteArray,
        totalBytes: Int,
        clipGen: Long,
        interruptOnPending: Boolean
    ) {
        var remaining = totalBytes
        while (remaining > 0 && !released && !paused && clipGen == generation.get()) {
            if (interruptOnPending) {
                val hasNext = synchronized(lock) { pendingClip != null } || hasQueuedNext()
                if (hasNext) break
            }
            val n = min(zeros.size, remaining)
            val w = runCatching { activeTrack.write(zeros, 0, n, AudioTrack.WRITE_BLOCKING) }.getOrDefault(-1)
            if (w <= 0) break
            remaining -= w
        }
    }

    private companion object {
        const val TARGET_RATE = 48_000
        const val WRITE_CHUNK_BYTES = 4_096
        const val DEFAULT_INTER_CLIP_PAUSE_MS = 48
        const val IDLE_TAIL_SILENCE_BYTES = 46_080 // ~240ms @ 48kHz stereo
    }
}
