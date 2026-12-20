package com.nuvio.tv.core.player

import java.io.ByteArrayOutputStream

/**
 * Lightweight parser for static HDR10 HEVC Prefix SEI metadata (Rec. ITU-T H.265):
 * - D.2.28 Mastering Display Colour Volume (`MDCV`, payloadType = 137, 24 bytes)
 * - D.2.35 Content Light Level Info (`CLLI`, payloadType = 144, 4 bytes)
 *
 * Allows Aio-Stream VS10 to extract real `MaxCLL`, `MaxFALL`, and mastering display
 * luminance directly from the video elementary stream on HLS `.m3u8` (TS / fMP4),
 * MP4, and container-less MKV streams where `ColorInfo.hdrStaticInfo` is null or partial.
 */
internal object Hdr10StaticSeiParser {

    private const val NAL_TYPE_PREFIX_SEI = 39
    private const val VCL_NAL_MAX_TYPE = 31
    private const val SEI_TYPE_MDCV = 137
    private const val SEI_TYPE_CLLI = 144

    // BT.2020 primaries & D65 white point in CTA-861.3 units (coordinate * 50000),
    // ordered G, B, R, White (matching Hdr10SeiInjector).
    private val DEFAULT_BT2020_PRIMARIES = intArrayOf(
        8500, 39850,
        6550, 2300,
        35400, 14600,
        15635, 16450
    )

    private class Accumulator {
        var maxMasteringNits = 0
        var minMastering0001Nits = 0
        var maxCll = 0
        var maxFall = 0

        val isComplete: Boolean
            get() = maxMasteringNits > 0 && (maxCll > 0 || maxFall > 0)

        fun toMetaOrNull(): Hdr10ToDv81RpuGenerator.Hdr10StaticMeta? {
            if (maxMasteringNits <= 0 && maxCll <= 0 && maxFall <= 0) return null
            return Hdr10ToDv81RpuGenerator.Hdr10StaticMeta(
                maxMasteringNits = maxMasteringNits,
                minMastering0001Nits = minMastering0001Nits,
                maxCll = maxCll,
                maxFall = maxFall
            )
        }
    }

    /** Extracts MDCV/CLLI from a length-delimited HEVC sample (stops at first VCL NAL). */
    fun extractLengthDelimited(
        sample: ByteArray,
        sampleLen: Int,
        nalLengthFieldLength: Int
    ): Hdr10ToDv81RpuGenerator.Hdr10StaticMeta? {
        if (nalLengthFieldLength !in 1..4 || sampleLen < nalLengthFieldLength + 6) return null
        val acc = Accumulator()
        var pos = 0
        while (pos + nalLengthFieldLength <= sampleLen) {
            var nalSize = 0
            for (i in 0 until nalLengthFieldLength) {
                nalSize = (nalSize shl 8) or (sample[pos + i].toInt() and 0xFF)
            }
            val nalStart = pos + nalLengthFieldLength
            if (nalSize <= 0 || nalStart + nalSize > sampleLen) break
            val nalType = (sample[nalStart].toInt() ushr 1) and 0x3F
            if (nalType <= VCL_NAL_MAX_TYPE) break
            if (nalType == NAL_TYPE_PREFIX_SEI) {
                parsePrefixSeiNal(sample, nalStart, nalSize, acc)
                if (acc.isComplete) break
            }
            pos = nalStart + nalSize
        }
        return acc.toMetaOrNull()
    }

    /** Extracts MDCV/CLLI from an Annex-B HEVC sample (stops at first VCL NAL). */
    fun extractAnnexB(sample: ByteArray, sampleLen: Int): Hdr10ToDv81RpuGenerator.Hdr10StaticMeta? {
        if (sampleLen < 8) return null
        val acc = Accumulator()
        var scan = 0
        while (scan + 4 < sampleLen) {
            val sc = findStartCode(sample, scan, sampleLen)
            if (sc < 0) break
            val scLen = if (sc + 3 < sampleLen && sample[sc + 2].toInt() == 0 && sample[sc + 3].toInt() == 1) 4 else 3
            val nalStart = sc + scLen
            if (nalStart + 2 >= sampleLen) break
            val nextSc = findStartCode(sample, nalStart + 2, sampleLen)
            val nalEnd = if (nextSc < 0) sampleLen else nextSc
            val nalType = (sample[nalStart].toInt() ushr 1) and 0x3F
            if (nalType <= VCL_NAL_MAX_TYPE) break
            if (nalType == NAL_TYPE_PREFIX_SEI) {
                parsePrefixSeiNal(sample, nalStart, nalEnd - nalStart, acc)
                if (acc.isComplete) break
            }
            scan = nalEnd
        }
        return acc.toMetaOrNull()
    }

    /** True when CTA-861.3 static metadata already contains both mastering peak and CLLI. */
    fun hasCompleteMetadata(hdrStaticInfo: ByteArray?): Boolean {
        val meta = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(hdrStaticInfo) ?: return false
        return meta.maxMasteringNits > 0 && (meta.maxCll > 0 || meta.maxFall > 0)
    }

    /**
     * Merges [extracted] SEI fields into an optional 25-byte CTA-861.3 descriptor, preserving
     * valid container values and filling only missing (`<= 0`) fields.
     *
     * Returns `null` when nothing changed so callers skip redundant RPU rebuilds.
     */
    fun mergeIntoCta861StaticInfo(
        existing: ByteArray?,
        extracted: Hdr10ToDv81RpuGenerator.Hdr10StaticMeta
    ): ByteArray? {
        val prev = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(existing)
        val mergedMaxMaster = when {
            prev != null && prev.maxMasteringNits > 0 -> prev.maxMasteringNits
            extracted.maxMasteringNits > 0 -> extracted.maxMasteringNits
            else -> 0
        }
        val mergedMinMaster = when {
            prev != null && prev.minMastering0001Nits > 0 -> prev.minMastering0001Nits
            extracted.minMastering0001Nits > 0 -> extracted.minMastering0001Nits
            else -> 0
        }
        val mergedMaxCll = when {
            prev != null && prev.maxCll > 0 -> prev.maxCll
            extracted.maxCll > 0 -> extracted.maxCll
            else -> 0
        }
        val mergedMaxFall = when {
            prev != null && prev.maxFall > 0 -> prev.maxFall
            extracted.maxFall > 0 -> extracted.maxFall
            else -> 0
        }

        if (mergedMaxMaster <= 0 && mergedMaxCll <= 0 && mergedMaxFall <= 0) return null
        if (prev != null &&
            mergedMaxMaster == prev.maxMasteringNits &&
            mergedMinMaster == prev.minMastering0001Nits &&
            mergedMaxCll == prev.maxCll &&
            mergedMaxFall == prev.maxFall
        ) {
            return null
        }

        val out = ByteArray(25)
        out[0] = 0 // Static Metadata Descriptor Type 1
        if (existing != null && existing.size >= 17 && existing[0].toInt() == 0) {
            System.arraycopy(existing, 1, out, 1, 16)
        } else {
            for (i in DEFAULT_BT2020_PRIMARIES.indices) {
                putU16Le(out, 1 + i * 2, DEFAULT_BT2020_PRIMARIES[i])
            }
        }
        putU16Le(out, 17, mergedMaxMaster.coerceIn(0, 65535))
        putU16Le(out, 19, mergedMinMaster.coerceIn(0, 65535))
        putU16Le(out, 21, mergedMaxCll.coerceIn(0, 65535))
        putU16Le(out, 23, mergedMaxFall.coerceIn(0, 65535))
        return out
    }

    /** Compact diagnostic tag for the HUD VS10 status row (e.g. `CLL 1500` or `4000n`). */
    fun formatDiagnosticTag(hdrStaticInfo: ByteArray?): String? {
        val meta = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(hdrStaticInfo) ?: return null
        return when {
            meta.maxCll > 0 -> "CLL ${meta.maxCll}"
            meta.maxMasteringNits > 0 -> "${meta.maxMasteringNits}n"
            else -> null
        }
    }

    private fun parsePrefixSeiNal(data: ByteArray, nalOffset: Int, nalSize: Int, acc: Accumulator) {
        if (nalSize < 8) return
        val end = nalOffset + nalSize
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
            when (payloadType) {
                SEI_TYPE_MDCV -> if (payloadSize >= 24) {
                    val maxLum0001 = readU32Be(buf, pos + 16)
                    val minLum0001 = readU32Be(buf, pos + 20)
                    val maxMasterNits = ((maxLum0001 + 5_000L) / 10_000L).toInt()
                    if (maxMasterNits in 100..10000) {
                        acc.maxMasteringNits = maxMasterNits
                    }
                    if (minLum0001 in 1L..65535L) {
                        acc.minMastering0001Nits = minLum0001.toInt()
                    }
                }
                SEI_TYPE_CLLI -> if (payloadSize >= 4) {
                    val maxCll = readU16Be(buf, pos)
                    val maxFall = readU16Be(buf, pos + 2)
                    if (maxCll in 1..10000) {
                        acc.maxCll = maxCll
                    }
                    if (maxFall in 1..10000) {
                        acc.maxFall = maxFall
                    }
                }
            }
            pos += payloadSize
        }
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

    private fun readU16Be(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun readU32Be(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)

    private fun putU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
