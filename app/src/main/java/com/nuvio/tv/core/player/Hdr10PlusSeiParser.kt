package com.nuvio.tv.core.player

import java.io.ByteArrayOutputStream

/**
 * Lightweight parser for dynamic HDR10+ (SMPTE ST 2094-40) SEI metadata embedded
 * in HEVC Prefix/Suffix SEI NAL units (types 39/40, ITU-T T.35 payloadType=4,
 * country=0xB5, provider=0x003C, provider_oriented_code=0x0001, app_id=0x04).
 *
 * Extracts per-scene peak luminance (`distribution_maxrgb` 99th percentile or
 * `maxscl`) and average luminance (`average_maxrgb`) so Aio-Stream VS10 can
 * convert HDR10+ streams into true frame-by-frame dynamic Dolby Vision 8.1
 * Level 1 RPU metadata at 0% GPU cost.
 */
internal object Hdr10PlusSeiParser {

    private const val NAL_TYPE_PREFIX_SEI = 39
    private const val NAL_TYPE_SUFFIX_SEI = 40
    private const val SEI_PAYLOAD_TYPE_USER_DATA_REGISTERED = 4

    data class FrameLuminance(
        val peakNits: Double,
        val avgNits: Double
    )

    fun extractLengthDelimited(
        sample: ByteArray,
        sampleLen: Int,
        nalLengthFieldLength: Int
    ): FrameLuminance? {
        if (nalLengthFieldLength !in 1..4 || sampleLen < nalLengthFieldLength + 8) return null
        var pos = 0
        while (pos + nalLengthFieldLength <= sampleLen) {
            var nalSize = 0
            for (i in 0 until nalLengthFieldLength) {
                nalSize = (nalSize shl 8) or (sample[pos + i].toInt() and 0xFF)
            }
            val nalStart = pos + nalLengthFieldLength
            if (nalSize <= 0 || nalStart + nalSize > sampleLen) return null
            val nalType = (sample[nalStart].toInt() ushr 1) and 0x3F
            if (nalType == NAL_TYPE_PREFIX_SEI || nalType == NAL_TYPE_SUFFIX_SEI) {
                parseSeiNal(sample, nalStart, nalSize)?.let { return it }
            }
            pos = nalStart + nalSize
        }
        return null
    }

    fun extractAnnexB(sample: ByteArray, sampleLen: Int): FrameLuminance? {
        var scan = 0
        while (scan + 4 < sampleLen) {
            val sc = findStartCode(sample, scan, sampleLen)
            if (sc < 0) return null
            val scLen = if (sc + 3 < sampleLen && sample[sc + 2].toInt() == 0 && sample[sc + 3].toInt() == 1) 4 else 3
            val nalStart = sc + scLen
            if (nalStart + 2 >= sampleLen) return null
            val nextSc = findStartCode(sample, nalStart + 2, sampleLen)
            val nalEnd = if (nextSc < 0) sampleLen else nextSc
            val nalType = (sample[nalStart].toInt() ushr 1) and 0x3F
            if (nalType == NAL_TYPE_PREFIX_SEI || nalType == NAL_TYPE_SUFFIX_SEI) {
                parseSeiNal(sample, nalStart, nalEnd - nalStart)?.let { return it }
            }
            scan = nalEnd
        }
        return null
    }

    internal fun parseSeiNal(data: ByteArray, nalOffset: Int, nalSize: Int): FrameLuminance? {
        if (nalSize < 14) return null
        val end = nalOffset + nalSize
        if (!containsT35Signature(data, nalOffset + 2, end)) return null

        // Unescape RBSP bytes after 2-byte HEVC NAL header
        val rbsp = ByteArrayOutputStream(nalSize)
        var i = nalOffset + 2
        while (i < end) {
            if (i + 2 < end &&
                data[i].toInt() == 0 &&
                data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 3
            ) {
                rbsp.write(0)
                rbsp.write(0)
                i += 3
            } else {
                rbsp.write(data[i].toInt() and 0xFF)
                i++
            }
        }
        val buf = rbsp.toByteArray()
        var pos = 0
        while (pos < buf.size) {
            if ((buf[pos].toInt() and 0xFF) == 0x80 && pos == buf.size - 1) break
            var payloadType = 0
            while (pos < buf.size && (buf[pos].toInt() and 0xFF) == 0xFF) {
                payloadType += 255
                pos++
            }
            if (pos >= buf.size) break
            payloadType += buf[pos++].toInt() and 0xFF

            var payloadSize = 0
            while (pos < buf.size && (buf[pos].toInt() and 0xFF) == 0xFF) {
                payloadSize += 255
                pos++
            }
            if (pos >= buf.size) break
            payloadSize += buf[pos++].toInt() and 0xFF

            if (payloadSize < 0 || pos + payloadSize > buf.size) break
            if (payloadType == SEI_PAYLOAD_TYPE_USER_DATA_REGISTERED && payloadSize >= 12) {
                parseSt2094App4(buf, pos, payloadSize)?.let { return it }
            }
            pos += payloadSize
        }
        return null
    }

    /**
     * Parses a SMPTE ST 2094-40 Application 4 T.35 payload starting at [offset].
     * Header bytes: 0xB5 (country), 0x00 0x3C (provider), 0x00 0x01 (oriented code), 0x04 (app_id).
     */
    internal fun parseSt2094App4(buf: ByteArray, offset: Int, length: Int): FrameLuminance? {
        if (length < 16) return null
        if ((buf[offset].toInt() and 0xFF) != 0xB5 ||
            (buf[offset + 1].toInt() and 0xFF) != 0x00 ||
            (buf[offset + 2].toInt() and 0xFF) != 0x3C ||
            (buf[offset + 3].toInt() and 0xFF) != 0x00 ||
            (buf[offset + 4].toInt() and 0xFF) != 0x01 ||
            (buf[offset + 5].toInt() and 0xFF) != 0x04
        ) {
            return null
        }

        val r = BitCursor(buf, offset + 6, length - 6)
        val appVersion = r.bits(8)
        if (appVersion > 1) return null
        val numWindows = r.bits(2)
        if (numWindows == 0) return null

        // Window coordinates are only present for windows 1..(numWindows - 1)
        for (w in 1 until numWindows) {
            r.skip(16 + 16 + 16 + 16 + 16 + 16 + 16 + 16 + 8 + 1)
        }

        // targeted_system_display_maximum_luminance (27b)
        r.skip(27)
        val actualPeakFlag = r.bits(1)
        if (actualPeakFlag != 0) {
            val rows = r.bits(5)
            val cols = r.bits(5)
            r.skip(rows * cols * 4)
        }
        if (r.failed) return null

        // Window 0: maxscl[0..2] (3 x 17 bits, in units of 0.1 nits -> / 10.0)
        val maxR = r.bits(17)
        val maxG = r.bits(17)
        val maxB = r.bits(17)
        val maxSclNits = maxOf(maxR, maxG, maxB) / 10.0

        // average_maxrgb (17 bits, in units of 0.1 nits -> / 10.0)
        val avgMaxRgbNits = r.bits(17) / 10.0

        val numDist = r.bits(4)
        var p99Nits = 0.0
        var highestPct = -1
        var highestPctNits = 0.0
        for (i in 0 until numDist) {
            val pct = r.bits(7)
            val val01Nits = r.bits(17)
            if (r.failed) return null
            val nits = val01Nits / 10.0
            if (pct == 99) p99Nits = nits
            if (pct >= highestPct) {
                highestPct = pct
                highestPctNits = nits
            }
        }
        if (r.failed) return null

        val peakNits = when {
            p99Nits in 10.0..10000.0 -> p99Nits
            highestPctNits in 10.0..10000.0 -> highestPctNits
            maxSclNits in 10.0..10000.0 -> maxSclNits
            else -> return null
        }
        val avgNits = if (avgMaxRgbNits in 0.5..peakNits) {
            avgMaxRgbNits
        } else {
            (peakNits * 0.10).coerceIn(5.0, peakNits)
        }
        return FrameLuminance(peakNits = peakNits, avgNits = avgNits)
    }

    private fun containsT35Signature(data: ByteArray, start: Int, end: Int): Boolean {
        val limit = end - 6
        var i = start
        while (i <= limit) {
            if ((data[i].toInt() and 0xFF) == 0xB5 &&
                data[i + 1].toInt() == 0x00 &&
                (data[i + 2].toInt() and 0xFF) == 0x3C &&
                data[i + 3].toInt() == 0x00 &&
                data[i + 4].toInt() == 0x01 &&
                data[i + 5].toInt() == 0x04
            ) {
                return true
            }
            i++
        }
        return false
    }

    private fun findStartCode(data: ByteArray, from: Int, len: Int): Int {
        var i = from
        while (i + 3 < len) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) return i
                if (data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) return i
            }
            i++
        }
        return -1
    }

    private class BitCursor(
        private val data: ByteArray,
        private val byteOffset: Int,
        byteLen: Int
    ) {
        private val totalBits = byteLen * 8
        private var pos = 0
        var failed = false
            private set

        fun bits(count: Int): Int {
            if (failed || count < 0 || pos + count > totalBits) {
                failed = true
                return 0
            }
            var v = 0
            for (i in 0 until count) {
                val b = data[byteOffset + (pos ushr 3)].toInt()
                v = (v shl 1) or ((b ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }

        fun skip(count: Int) {
            if (failed || count < 0 || pos + count > totalBits) {
                failed = true
                return
            }
            pos += count
        }
    }
}
