package com.nuvio.tv.ui.screens.player.iec

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object Iec61937Packer {
    const val PREAMBLE1: Short = 0xF872.toShort()
    const val PREAMBLE2: Short = 0x4E1F
    const val TYPE_AC3 = 0x01
    const val TYPE_PAUSE = 0x03
    const val TYPE_DTS1 = 0x0B
    const val TYPE_DTS2 = 0x0C
    const val TYPE_DTS3 = 0x0D
    const val TYPE_DTSHD = 0x11
    const val TYPE_EAC3 = 0x15
    const val TYPE_TRUEHD = 0x16
    const val DATA_OFFSET = 8
    const val AC3_FRAME_SAMPLES = 1536
    const val AC3_IEC_SIZE = AC3_FRAME_SAMPLES * 4 // 6144 bytes (stereo 16-bit)
    const val EAC3_FRAME_SAMPLES = 6144
    const val EAC3_IEC_SIZE = EAC3_FRAME_SAMPLES * 4 // 24576 bytes (stereo 16-bit at 4x rate)
    const val EAC3_MAX_PAYLOAD_SIZE = EAC3_IEC_SIZE - DATA_OFFSET
    const val TRUEHD_IEC_SIZE = 61440
    const val TRUEHD_LENGTH_FIELD = 61424
    const val DTSHD_START_CODE_SIZE = 12

    private val dtsHdStartCode = byteArrayOf(
        0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFE.toByte(), 0xFE.toByte()
    )

    fun packTrueHd(matFrame: ByteArray): ByteArray {
        require(matFrame.size == TRUEHD_IEC_SIZE) {
            "MAT frame must be $TRUEHD_IEC_SIZE bytes, was ${matFrame.size}"
        }
        return packTrueHdInPlace(matFrame.copyOf())
    }

    fun packTrueHdInPlace(matFrame: ByteArray): ByteArray {
        require(matFrame.size == TRUEHD_IEC_SIZE) {
            "MAT frame must be $TRUEHD_IEC_SIZE bytes, was ${matFrame.size}"
        }
        val header = ByteBuffer.wrap(matFrame).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, PREAMBLE1)
        header.putShort(2, PREAMBLE2)
        header.putShort(4, TYPE_TRUEHD.toShort())
        header.putShort(6, TRUEHD_LENGTH_FIELD.toShort())
        swapEndian16(matFrame, DATA_OFFSET, matFrame.size - DATA_OFFSET)
        return matFrame
    }

    fun packDtsHd(accessUnit: ByteArray, iecPeriod: Int): ByteArray {
        val out = ByteArray(iecPeriod shl 2)
        packDtsHdInto(ByteBuffer.wrap(accessUnit), iecPeriod, out)
        return out
    }

    fun packDtsHdInto(accessUnit: ByteBuffer, iecPeriod: Int, out: ByteArray) {
        val burstSize = iecPeriod shl 2
        require(out.size == burstSize) {
            "DTS-HD burst must be $burstSize bytes, was ${out.size}"
        }
        out.fill(0)
        val accessUnitSize = accessUnit.remaining()
        val wrappedSize = DTSHD_START_CODE_SIZE + accessUnitSize

        val subtype = dtsHdBurstSubtype(iecPeriod)
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, PREAMBLE1)
        header.putShort(2, PREAMBLE2)
        header.putShort(4, (TYPE_DTSHD or (subtype shl 8)).toShort())
        val length = ((wrappedSize + 0x17) and 0xFFFFFFF0.toInt()) - 0x08
        header.putShort(6, length.toShort())
        val payloadBytes = wrappedSize + (wrappedSize and 1)
        val copy = payloadBytes.coerceAtMost(burstSize - DATA_OFFSET)
        val wrappedCopy = copy.coerceAtMost(wrappedSize)
        System.arraycopy(
            dtsHdStartCode, 0, out, DATA_OFFSET, wrappedCopy.coerceAtMost(dtsHdStartCode.size)
        )
        if (wrappedCopy > 10) out[DATA_OFFSET + 10] = ((accessUnitSize shr 8) and 0xFF).toByte()
        if (wrappedCopy > 11) out[DATA_OFFSET + 11] = (accessUnitSize and 0xFF).toByte()
        val accessUnitCopy = (wrappedCopy - DTSHD_START_CODE_SIZE).coerceAtLeast(0)
        accessUnit.get(out, DATA_OFFSET + DTSHD_START_CODE_SIZE, accessUnitCopy)
        accessUnit.position(accessUnit.limit())
        swapEndian16(out, DATA_OFFSET, copy)
    }

    /** Burst size in bytes for a plain DTS frame of this many samples, 0 when IEC 61937 has no burst type for it. */
    fun dtsCoreBurstBytes(sampleCount: Int): Int = if (dtsCoreBurstType(sampleCount) != null) sampleCount shl 2 else 0

    fun dtsCoreBurstType(sampleCount: Int): Int? = when (sampleCount) {
        512 -> TYPE_DTS1
        1024 -> TYPE_DTS2
        2048 -> TYPE_DTS3
        else -> null
    }

    /**
     * Packs one plain DTS frame into a stereo IEC 61937 burst. A frame that fills the burst exactly goes without a
     * header, as in IEC 61937-5. False when the frame does not fit, or the sample count has no burst type.
     */
    fun packDtsCoreInto(frame: ByteBuffer, sampleCount: Int, littleEndian: Boolean, out: ByteArray): Boolean {
        val type = dtsCoreBurstType(sampleCount) ?: return false
        val burstSize = sampleCount shl 2
        require(out.size == burstSize) {
            "DTS burst must be $burstSize bytes, was ${out.size}"
        }
        val size = frame.remaining()
        val dataStart = when {
            size == burstSize -> 0
            size <= burstSize - DATA_OFFSET -> DATA_OFFSET
            else -> return false
        }
        out.fill(0)
        if (dataStart == DATA_OFFSET) {
            val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            header.putShort(0, PREAMBLE1)
            header.putShort(2, PREAMBLE2)
            header.putShort(4, type.toShort())
            header.putShort(6, (size shl 3).toShort())
        }
        frame.get(out, dataStart, size)
        if (!littleEndian) swapEndian16(out, dataStart, size + (size and 1))
        return true
    }

    fun dtsHdIecPeriod(channelCount: Int, coreSampleCount: Int): Int {
        val samples = if (coreSampleCount > 0) coreSampleCount else 512
        return if (channelCount > 2) samples * 16 else samples * 4
    }

    fun dtsHdChannelMask(channelCount: Int): Int {
        return if (channelCount > 2) 8 else 2
    }

    /**
     * The HDMI carrier a DTS-HD unit needs, from the first component of its extension substream:
     * lossless takes 8 channels, High Resolution and Express take 2. Null when the unit does not say.
     */
    fun dtsHdCarrierChannels(accessUnit: ByteBuffer): Int? {
        val end = accessUnit.limit()
        var carrier: Int? = null
        var i = accessUnit.position()
        while (i + DTS_EXSS_MIN_SIZE <= end) {
            if (accessUnit.get(i) == DTS_EXSS_FIRST_BYTE && bigEndianWordAt(accessUnit, i) == DTS_EXSS_SYNC) {
                val component = i + dtsExssHeaderSize(accessUnit, i)
                if (component + 4 <= end) {
                    when (bigEndianWordAt(accessUnit, component)) {
                        DTS_XLL_SYNC -> return 8
                        DTS_LBR_SYNC, DTS_XBR_SYNC, DTS_XXCH_SYNC, DTS_X96_SYNC, DTS_XCH_SYNC -> carrier = 2
                    }
                }
            }
            i++
        }
        return carrier
    }

    private fun dtsExssHeaderSize(data: ByteBuffer, exss: Int): Int {
        val bits = ((data.get(exss + 5).toInt() and 0xFF) shl 16) or
            ((data.get(exss + 6).toInt() and 0xFF) shl 8) or
            (data.get(exss + 7).toInt() and 0xFF)
        val wideSizeFields = bits and (1 shl 21) != 0
        return (if (wideSizeFields) (bits shr 9) and 0xFFF else (bits shr 13) and 0xFF) + 1
    }

    private fun bigEndianWordAt(data: ByteBuffer, index: Int): Int =
        ((data.get(index).toInt() and 0xFF) shl 24) or
            ((data.get(index + 1).toInt() and 0xFF) shl 16) or
            ((data.get(index + 2).toInt() and 0xFF) shl 8) or
            (data.get(index + 3).toInt() and 0xFF)

    fun dtsHdBurstSubtype(iecPeriod: Int): Int = when (iecPeriod) {
        512 -> 0
        1024 -> 1
        2048 -> 2
        4096 -> 3
        8192 -> 4
        16384 -> 5
        32768 -> 6
        65536 -> 7
        else -> 4
    }

    /**
     * Packs one AC-3 sync frame into a 6144-byte stereo IEC 61937 burst (IEC 61937-3 / Kodi PackAC3).
     * Length field Pd is in bits (`size << 3`); bitstream_mode from byte 5 goes into Pc high byte.
     */
    fun packAc3Into(frame: ByteBuffer, out: ByteArray): Boolean {
        require(out.size == AC3_IEC_SIZE) {
            "AC-3 burst must be $AC3_IEC_SIZE bytes, was ${out.size}"
        }
        val size = frame.remaining()
        if (size < 6 || size > AC3_IEC_SIZE - DATA_OFFSET) return false
        out.fill(0)
        val pos = frame.position()
        val bitstreamMode = frame.get(pos + 5).toInt() and 0x07
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, PREAMBLE1)
        header.putShort(2, PREAMBLE2)
        header.putShort(4, (TYPE_AC3 or (bitstreamMode shl 8)).toShort())
        header.putShort(6, (size shl 3).toShort())
        frame.get(out, DATA_OFFSET, size)
        swapEndian16(out, DATA_OFFSET, size + (size and 1))
        return true
    }

    fun packAc3(frame: ByteArray): ByteArray? {
        val out = ByteArray(AC3_IEC_SIZE)
        return if (packAc3Into(ByteBuffer.wrap(frame), out)) out else null
    }

    /**
     * Parses the size in bytes of an ATSC A/52 AC-3 syncframe starting at [offset] in [buffer],
     * or returns -1 if the syncword or header fields are invalid.
     */
    fun ac3SyncFrameSize(buffer: ByteBuffer, offset: Int): Int {
        if (offset < 0 || offset + 5 > buffer.limit()) return -1
        val b0 = buffer.get(offset).toInt() and 0xFF
        val b1 = buffer.get(offset + 1).toInt() and 0xFF
        if (b0 != 0x0B || b1 != 0x77) return -1
        val b4 = buffer.get(offset + 4).toInt() and 0xFF
        val fscod = (b4 ushr 6) and 0x03
        val frmsizecod = b4 and 0x3F
        val idx = frmsizecod ushr 1
        if (idx >= AC3_WORDS_48K.size) return -1
        val words = when (fscod) {
            0 -> AC3_WORDS_48K[idx]
            1 -> AC3_WORDS_44K1[idx] + (frmsizecod and 1)
            2 -> AC3_WORDS_32K[idx]
            else -> return -1
        }
        return words * 2
    }

    /** Counts complete AC-3 syncframes in the remaining bytes of [buffer] without advancing its position. */
    fun countAc3SyncFrames(buffer: ByteBuffer): Int {
        var offset = buffer.position()
        val limit = buffer.limit()
        var count = 0
        while (offset + 5 <= limit) {
            val size = ac3SyncFrameSize(buffer, offset)
            if (size <= 0 || offset + size > limit) return 1
            offset += size
            count++
        }
        return if (offset == limit && count > 0) count else 1
    }

    private val AC3_WORDS_48K = intArrayOf(
        64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 640, 768, 896, 1024, 1152, 1280
    )
    private val AC3_WORDS_44K1 = intArrayOf(
        69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696, 835, 975, 1114, 1253, 1393
    )
    private val AC3_WORDS_32K = intArrayOf(
        96, 120, 144, 168, 192, 240, 288, 336, 384, 480, 576, 672, 768, 960, 1152, 1344, 1536, 1728, 1920
    )

    /**
     * Packs an accumulated E-AC-3 burst payload (6 audio blocks) into a 24576-byte stereo IEC 61937 burst
     * (IEC 61937-3 / Kodi PackEAC3). Length field Pd is in bytes.
     */
    fun packEac3Into(payload: ByteArray, size: Int, out: ByteArray): Boolean {
        require(out.size == EAC3_IEC_SIZE) {
            "E-AC-3 burst must be $EAC3_IEC_SIZE bytes, was ${out.size}"
        }
        if (size <= 0 || size > EAC3_MAX_PAYLOAD_SIZE || size > payload.size) return false
        out.fill(0)
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, PREAMBLE1)
        header.putShort(2, PREAMBLE2)
        header.putShort(4, TYPE_EAC3.toShort())
        header.putShort(6, size.toShort())
        System.arraycopy(payload, 0, out, DATA_OFFSET, size)
        swapEndian16(out, DATA_OFFSET, size + (size and 1))
        return true
    }

    /**
     * Returns how many E-AC-3 frames must be concatenated to reach 6 audio blocks per IEC 61937-3 burst
     * (Kodi CAEStreamParser::TrySyncAC3: `MAX_EAC3_BLOCKS / blocks`). Defaults to 1 if header is unrecognized.
     */
    fun eac3FramesPerBurst(header: ByteArray, offset: Int = 0, length: Int = header.size - offset): Int {
        if (length < 6 || offset < 0 || offset + length > header.size) return 1
        val b0 = header[offset].toInt() and 0xFF
        val b1 = header[offset + 1].toInt() and 0xFF
        if (b0 != 0x0B || b1 != 0x77) return 1
        val bsid = (header[offset + 5].toInt() and 0xFF) ushr 3
        if (bsid <= 10) return 1
        val b4 = header[offset + 4].toInt() and 0xFF
        val fscod = (b4 ushr 6) and 0x03
        val numblkscod = (b4 ushr 4) and 0x03
        val blocks = if (fscod == 0x03) {
            6
        } else {
            when (numblkscod) {
                0 -> 1
                1 -> 2
                2 -> 3
                else -> 6
            }
        }
        return 6 / blocks
    }

    /**
     * Accumulates E-AC-3 frames until 6 audio blocks are collected, then emits a 24576-byte IEC 61937 burst
     * (mirrors Kodi CAEBitstreamPacker::PackEAC3).
     */
    class Eac3BurstAccumulator {
        private val staging = ByteArray(EAC3_MAX_PAYLOAD_SIZE)
        private var stagedSize = 0
        private var framesCount = 0
        private var framesPerBurst = 1

        fun reset() {
            stagedSize = 0
            framesCount = 0
            framesPerBurst = 1
        }

        fun hasStagedData(): Boolean = stagedSize > 0

        /**
         * Feeds one E-AC-3 frame buffer. Consumes [frame] and returns a packed 24576-byte burst when ready,
         * or null if more frames are needed to complete 6 audio blocks.
         */
        fun push(frame: ByteBuffer, out: ByteArray): Boolean {
            val size = frame.remaining()
            if (size <= 0 || size > EAC3_MAX_PAYLOAD_SIZE) return false
            val pos = frame.position()
            val head = ByteArray(size.coerceAtMost(6))
            frame.get(head)
            frame.position(pos)
            val needed = eac3FramesPerBurst(head)
            if (needed != framesPerBurst) {
                stagedSize = 0
                framesCount = 0
                framesPerBurst = needed
            }
            if (framesPerBurst == 1) {
                frame.get(staging, 0, size)
                return packEac3Into(staging, size, out)
            }
            val overrun = stagedSize + size > EAC3_MAX_PAYLOAD_SIZE
            if (!overrun) {
                frame.get(staging, stagedSize, size)
                stagedSize += size
                framesCount++
            }
            if (framesCount >= framesPerBurst || overrun) {
                val packed = packEac3Into(staging, stagedSize, out)
                stagedSize = 0
                framesCount = 0
                if (overrun) {
                    // Carry the frame that didn't fit into the next burst.
                    frame.get(staging, 0, size)
                    stagedSize = size
                    framesCount = 1
                }
                return packed
            }
            return false
        }
    }

    /**
     * Builds an IEC 61937 Pause Burst sequence (Pc = 0x0003, Pd = 32 bits, mirrors Kodi CAEPackIEC61937::PackPause).
     * Each repetition period is [periodBytes] bytes (must be >= 12); writes [periods] repetitions into [out]
     * and returns total bytes written.
     */
    fun packPauseInto(out: ByteArray, periodBytes: Int, periods: Int, gapSamples: Int): Int {
        if (periodBytes < DATA_OFFSET + 4 || periods <= 0) return 0
        val total = periodBytes * periods
        require(out.size >= total) {
            "Pause burst buffer too small: need $total, was ${out.size}"
        }
        out.fill(0, 0, total)
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, PREAMBLE1)
        header.putShort(2, PREAMBLE2)
        header.putShort(4, TYPE_PAUSE.toShort())
        header.putShort(6, 32.toShort())
        for (i in 1 until periods) {
            System.arraycopy(out, 0, out, i * periodBytes, periodBytes)
        }
        header.putShort(DATA_OFFSET, (gapSamples and 0xFFFF).toShort())
        return total
    }

    /** Convenience helper creating a keep-alive IEC 61937 Pause Burst buffer of [totalBytes] bytes. */
    fun pauseBurst(
        periodBytes: Int,
        totalBytes: Int,
        encodedSampleRate: Int,
        carrierSampleRate: Int
    ): ByteArray {
        val periods = (totalBytes / periodBytes).coerceAtLeast(1)
        val durationMs = (periods.toLong() * periodBytes / 4L) * 1000L / carrierSampleRate.coerceAtLeast(1)
        val gapSamples = (encodedSampleRate.toLong() * durationMs / 1000L).toInt().coerceAtLeast(0)
        val out = ByteArray(periods * periodBytes)
        packPauseInto(out, periodBytes, periods, gapSamples)
        return out
    }

    private fun swapEndian16(data: ByteArray, offset: Int, length: Int) {
        val end = (offset + (length and 0x7FFFFFFE)).coerceAtMost(data.size)
        var i = offset
        val wordEnd = end - ((end - i) % Long.SIZE_BYTES)
        if (wordEnd > i) {
            val words = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            while (i < wordEnd) {
                val v = words.getLong(i)
                words.putLong(
                    i,
                    ((v and LOW_BYTE_OF_EACH_SHORT) shl 8) or ((v ushr 8) and LOW_BYTE_OF_EACH_SHORT)
                )
                i += Long.SIZE_BYTES
            }
        }
        while (i + 1 < end) {
            val tmp = data[i]
            data[i] = data[i + 1]
            data[i + 1] = tmp
            i += 2
        }
    }

    private const val LOW_BYTE_OF_EACH_SHORT = 0x00FF00FF00FF00FFL
    private const val DTS_EXSS_MIN_SIZE = 8
    private const val DTS_EXSS_FIRST_BYTE: Byte = 0x64
    private const val DTS_EXSS_SYNC = 0x64582025
    private const val DTS_XLL_SYNC = 0x41A29547
    private const val DTS_LBR_SYNC = 0x0A801921
    private const val DTS_XBR_SYNC = 0x655E315E
    private const val DTS_XXCH_SYNC = 0x47004A03
    private const val DTS_X96_SYNC = 0x1D95F262
    private const val DTS_XCH_SYNC = 0x5A5A5A5A
}
