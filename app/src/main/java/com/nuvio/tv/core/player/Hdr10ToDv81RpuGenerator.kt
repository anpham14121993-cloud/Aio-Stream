package com.nuvio.tv.core.player

import android.util.Log
import java.io.ByteArrayOutputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Synthesizes a valid Dolby Vision Profile 8.1 UNSPEC62 RPU NAL unit
 * (`0x7C 0x01 0x19 ...`) from HDR10 PQ metadata with a 1:1 identity
 * reshaping polynomial (identical to libdovi Profile 8.1 mode 2).
 *
 * Injecting this ~75-byte static RPU NAL into an HEVC HDR10 PQ stream and
 * signalling `video/dolby-vision` (`dvhe.08.06`) activates the display's
 * native hardware Dolby Vision Display Management (DM) engine at 0% GPU cost,
 * keeping MediaTek / Amlogic Zero-Copy 4K 10-bit hardware decoding intact
 * (no Media3 `setVideoEffects` / GLES SurfaceTexture detour).
 *
 * Lowering [targetPeakNits] (e.g. 400 or 200 nits on a laser projector such as
 * Formovie T1) lowers the RPU's `source_max_pq`, Level 1 `max_pq`, and Level 6
 * luminance metadata, instructing the hardware DV engine to apply less
 * aggressive highlight compression and lift dark HDR10 midtones cleanly.
 */
internal object Hdr10ToDv81RpuGenerator {

    private const val TAG = "Hdr10ToDv81Rpu"

    /** Sentinel value meaning: follow the source movie's CTA-861.3 hdrStaticInfo (fallback 1000 nits). */
    const val PEAK_NITS_SOURCE = 0
    const val DEFAULT_TARGET_PEAK_NITS = 400
    const val DV81_CODEC_STRING = "dvhe.08.06"

    private const val NAL_HEADER_BYTE0 = 0x7C // forbidden=0, nal_unit_type=62 (UNSPEC62), layer=0
    private const val NAL_HEADER_BYTE1 = 0x01 // nuh_temporal_id_plus1=1
    private const val RPU_NAL_PREFIX = 0x19   // 25

    // Standard ITU-R BT.2020 limited-range YCbCr -> full-range RGB (Q13 signed 16-bit),
    // matching libdovi VdrDmData::default_p81().
    private val YCC_TO_RGB_COEF_BT2020 = intArrayOf(
        9574, 0, 13802,
        9574, -1540, -5348,
        9574, 17610, 0
    )

    // Limited-range 10-bit YCbCr offsets (Q28 unsigned 32-bit: 16/256, 128/256, 128/256).
    private val YCC_TO_RGB_OFFSET_LIMITED = longArrayOf(
        16_777_216L,
        134_217_728L,
        134_217_728L
    )

    // BT.2020 RGB -> LMS matrix (Q14 signed 16-bit), matching libdovi VdrDmData::default_p81().
    private val RGB_TO_LMS_COEF_BT2020 = intArrayOf(
        7222, 8771, 390,
        2654, 12430, 1300,
        0, 422, 15962
    )

    data class Hdr10StaticMeta(
        val maxMasteringNits: Int,
        val minMastering0001Nits: Int,
        val maxCll: Int,
        val maxFall: Int
    )

    /**
     * Parses CTA-861.3 Static Metadata Descriptor Type 1 (25 bytes, little-endian),
     * as populated by Media3 in [androidx.media3.common.ColorInfo.hdrStaticInfo].
     */
    fun parseHdrStaticInfo(hdrStaticInfo: ByteArray?): Hdr10StaticMeta? {
        if (hdrStaticInfo == null || hdrStaticInfo.size < 25) return null
        if (hdrStaticInfo[0].toInt() != 0) return null
        val maxMastering = readU16Le(hdrStaticInfo, 17)
        val minMastering = readU16Le(hdrStaticInfo, 19)
        val maxCll = readU16Le(hdrStaticInfo, 21)
        val maxFall = readU16Le(hdrStaticInfo, 23)
        if (maxMastering <= 0 && maxCll <= 0) return null
        return Hdr10StaticMeta(
            maxMasteringNits = maxMastering,
            minMastering0001Nits = minMastering,
            maxCll = maxCll,
            maxFall = maxFall
        )
    }

    /**
     * SMPTE ST 2084 (PQ) OETF converting absolute luminance in nits (cd/m²)
     * into a 12-bit Dolby Vision PQ code value (`0..4095`).
     */
    fun nitsToPq12(nits: Double): Int {
        val l = (nits / 10000.0).coerceIn(0.0, 1.0)
        if (l <= 0.0) return 0
        val m1 = 0.1593017578125
        val m2 = 78.84375
        val c1 = 0.8359375
        val c2 = 18.8515625
        val c3 = 18.6875
        val lm1 = l.pow(m1)
        val e = ((c1 + c2 * lm1) / (1.0 + c3 * lm1)).pow(m2)
        return (e * 4095.0).roundToInt().coerceIn(0, 4095)
    }

    /**
     * Builds a Profile 8.1 UNSPEC62 RPU NAL (including its 2-byte `0x7C 0x01`
     * HEVC NAL header and RBSP emulation prevention bytes).
     */
    fun buildProfile81UnSpec62Nal(
        hdrStaticInfo: ByteArray? = null,
        targetPeakNits: Int = DEFAULT_TARGET_PEAK_NITS
    ): ByteArray {
        val sourceMeta = parseHdrStaticInfo(hdrStaticInfo)

        val effectivePeakNits = when {
            targetPeakNits > 0 -> targetPeakNits.coerceIn(100, 10000)
            sourceMeta != null && sourceMeta.maxMasteringNits in 100..10000 -> sourceMeta.maxMasteringNits
            sourceMeta != null && sourceMeta.maxCll in 100..10000 -> sourceMeta.maxCll
            else -> 1000
        }

        val minMaster0001 = when {
            sourceMeta != null && sourceMeta.minMastering0001Nits in 1..500 -> sourceMeta.minMastering0001Nits
            else -> 50 // 0.005 nits
        }
        val minNits = minMaster0001 / 10000.0
        val sourceMinPq = nitsToPq12(minNits).coerceIn(1, 200)
        val sourceMaxPq = nitsToPq12(effectivePeakNits.toDouble()).coerceIn(sourceMinPq + 1, 4095)

        val l1MinPq = sourceMinPq
        val l1MaxPq = sourceMaxPq
        val l1AvgNits = if (targetPeakNits <= 0 && sourceMeta != null && sourceMeta.maxFall in 5..effectivePeakNits) {
            sourceMeta.maxFall.toDouble()
        } else {
            (effectivePeakNits * 0.08).coerceIn(10.0, 100.0)
        }
        val l1AvgPq = nitsToPq12(l1AvgNits).coerceIn(l1MinPq, l1MaxPq)

        val l6MaxMaster = effectivePeakNits.coerceIn(100, 10000)
        val l6MaxCll = if (targetPeakNits <= 0 && sourceMeta != null && sourceMeta.maxCll > 0) {
            sourceMeta.maxCll.coerceIn(1, 10000)
        } else {
            effectivePeakNits.coerceIn(100, 10000)
        }
        val l6MaxFall = if (targetPeakNits <= 0 && sourceMeta != null && sourceMeta.maxFall > 0) {
            sourceMeta.maxFall.coerceIn(1, l6MaxCll)
        } else {
            l1AvgNits.roundToInt().coerceIn(10, l6MaxCll)
        }

        val bw = BitWriter()
        // 1. RPU prefix byte (0x19 = 25)
        bw.writeBits(RPU_NAL_PREFIX, 8)

        // 2. rpu_data_header (Profile 8.1 single-layer 10-bit BL, 12-bit VDR)
        bw.writeBits(2, 6)   // rpu_type = 2
        bw.writeBits(18, 11) // rpu_format = 18 -> first two payload bytes after 0x19 are 0x08, 0x09
        bw.writeBits(1, 4)   // vdr_rpu_profile = 1 (with disable_residual=1 -> Profile 8.1)
        bw.writeBits(0, 4)   // vdr_rpu_level = 0
        bw.writeBits(1, 1)   // vdr_seq_info_present_flag = 1
        bw.writeBits(0, 1)   // chroma_resampling_explicit_filter_flag = 0
        bw.writeBits(0, 2)   // coefficient_data_type = 0 (fixed-point)
        bw.writeUe(23)       // coefficient_log2_denom = 23
        bw.writeBits(1, 2)   // vdr_rpu_normalized_idc = 1
        bw.writeBits(0, 1)   // bl_video_full_range_flag = 0 (limited range HDR10)
        // (rpu_format & 0x700) == 0:
        bw.writeUe(2)        // bl_bit_depth_minus8 = 2 (10-bit)
        bw.writeUe(2)        // el_bit_depth_minus8 = 2 (10-bit)
        bw.writeUe(4)        // vdr_bit_depth_minus8 = 4 (12-bit)
        bw.writeBits(0, 1)   // spatial_resampling_filter_flag = 0
        bw.writeBits(0, 3)   // reserved_zero_3bits = 0
        bw.writeBits(0, 1)   // el_spatial_resampling_filter_flag = 0
        bw.writeBits(1, 1)   // disable_residual_flag = 1 (single-layer Profile 8.1)
        bw.writeBits(1, 1)   // vdr_dm_metadata_present_flag = 1
        bw.writeBits(0, 1)   // use_prev_vdr_rpu_flag = 0

        // 3. rpu_data_mapping (1:1 identity no-op polynomial across all 3 components)
        bw.writeUe(0)        // vdr_rpu_id = 0
        bw.writeUe(0)        // mapping_color_space = 0
        bw.writeUe(0)        // mapping_chroma_format_idc = 0
        for (c in 0 until 3) {
            bw.writeUe(0)          // num_pivots_minus2 = 0 (2 pivots -> 1 piece)
            bw.writeBits(0, 10)    // pred_pivot_value[0] = 0
            bw.writeBits(1023, 10) // pred_pivot_value[1] = 1023
        }
        // nlq is absent because disable_residual_flag == 1
        bw.writeUe(0)        // num_x_partitions_minus1 = 0
        bw.writeUe(0)        // num_y_partitions_minus1 = 0
        for (c in 0 until 3) {
            bw.writeUe(0)        // mapping_idc = 0 (polynomial)
            bw.writeUe(0)        // poly_order_minus1 = 0 (1st-order linear: c0 + c1 * x)
            bw.writeBits(0, 1)   // linear_interp_flag = 0
            // coef[0] = 0.0
            bw.writeSe(0)        // poly_coef_int[0] = 0
            bw.writeBits(0, 23)  // poly_coef[0] = 0
            // coef[1] = 1.0 (exact 1:1 identity)
            bw.writeSe(1)        // poly_coef_int[1] = +1
            bw.writeBits(0, 23)  // poly_coef[1] = 0
        }

        // 4. vdr_dm_data (CM v2.9, BT.2020 limited-range PQ)
        bw.writeUe(0) // affected_dm_metadata_id = 0
        bw.writeUe(0) // current_dm_metadata_id = 0
        bw.writeUe(0) // scene_refresh_flag = 0
        for (coef in YCC_TO_RGB_COEF_BT2020) {
            bw.writeSignedBits(coef, 16)
        }
        for (offset in YCC_TO_RGB_OFFSET_LIMITED) {
            bw.writeBitsLong(offset, 32)
        }
        for (coef in RGB_TO_LMS_COEF_BT2020) {
            bw.writeSignedBits(coef, 16)
        }
        bw.writeBits(0xFFFF, 16)       // signal_eotf = 65535 (ST 2084 PQ)
        bw.writeBits(0, 16)            // signal_eotf_param0 = 0
        bw.writeBits(0, 16)            // signal_eotf_param1 = 0
        bw.writeBitsLong(0L, 32)       // signal_eotf_param2 = 0
        bw.writeBits(12, 5)            // signal_bit_depth = 12
        bw.writeBits(0, 2)             // signal_color_space = 0 (YCbCr)
        bw.writeBits(0, 2)             // signal_chroma_format = 0 (4:2:0)
        bw.writeBits(1, 2)             // signal_full_range_flag = 1 (libdovi P8.1 default)
        bw.writeBits(sourceMinPq, 12)  // source_min_pq
        bw.writeBits(sourceMaxPq, 12)  // source_max_pq
        bw.writeBits(42, 10)           // source_diagonal = 42 inches

        // 5. ext_metadata_blocks (CM v2.9: Level 1 + Level 6)
        bw.writeUe(2) // num_ext_blocks = 2
        bw.alignToByte()

        // Block 1: Level 1 (min_pq, max_pq, avg_pq -> 5 bytes)
        bw.writeUe(5)
        bw.writeBits(1, 8)
        bw.writeBits(l1MinPq, 12)
        bw.writeBits(l1MaxPq, 12)
        bw.writeBits(l1AvgPq, 12)
        bw.writeBits(0, 4)

        // Block 2: Level 6 (mastering luminance + MaxCLL + MaxFALL -> 8 bytes)
        bw.writeUe(8)
        bw.writeBits(6, 8)
        bw.writeBits(l6MaxMaster, 16)
        bw.writeBits(minMaster0001, 16)
        bw.writeBits(l6MaxCll, 16)
        bw.writeBits(l6MaxFall, 16)

        // 6. Byte-align, append CRC-32/MPEG-2 over bytes after 0x19, and stop byte 0x80
        bw.alignToByte()
        val payloadWithoutCrc = bw.toByteArray()
        val crc = crc32Mpeg2(payloadWithoutCrc, 1, payloadWithoutCrc.size - 1)

        val unescaped = ByteArray(payloadWithoutCrc.size + 5)
        System.arraycopy(payloadWithoutCrc, 0, unescaped, 0, payloadWithoutCrc.size)
        val crcPos = payloadWithoutCrc.size
        unescaped[crcPos] = ((crc ushr 24) and 0xFF).toByte()
        unescaped[crcPos + 1] = ((crc ushr 16) and 0xFF).toByte()
        unescaped[crcPos + 2] = ((crc ushr 8) and 0xFF).toByte()
        unescaped[crcPos + 3] = (crc and 0xFF).toByte()
        unescaped[crcPos + 4] = 0x80.toByte()

        // 7. Apply HEVC RBSP emulation prevention and prepend UNSPEC62 NAL header (0x7C 0x01)
        val escaped = escapeRbsp(unescaped)
        val nal = ByteArray(2 + escaped.size)
        nal[0] = NAL_HEADER_BYTE0.toByte()
        nal[1] = NAL_HEADER_BYTE1.toByte()
        System.arraycopy(escaped, 0, nal, 2, escaped.size)
        return nal
    }

    /**
     * Builds the Profile 8.1 RPU NAL and validates it against both our local
     * bitstream verifier (matching `dovi_rpu_guard.h`) and, when running on
     * device with `libdovi` loaded, against [DoviBridge.getRpuDmInfo].
     * Returns `null` if validation fails so the caller stays on safe HDR10.
     */
    fun buildAndValidateProfile81Nal(
        hdrStaticInfo: ByteArray? = null,
        targetPeakNits: Int = DEFAULT_TARGET_PEAK_NITS
    ): ByteArray? {
        val nal = buildProfile81UnSpec62Nal(hdrStaticInfo, targetPeakNits)
        val localProfile = verifyProfile81Rpu(nal)
        if (localProfile != 8) {
            Log.e(TAG, "Local RPU guard rejected generated Profile 8.1 NAL (profile=$localProfile)")
            return null
        }
        if (DoviBridge.isAvailable()) {
            val dm = DoviBridge.getRpuDmInfo(nal, 0, nal.size)
            if (dm == null || dm.guessedProfile != 8) {
                Log.e(TAG, "libdovi rejected generated Profile 8.1 NAL (dm=$dm)")
                return null
            }
            Log.i(
                TAG,
                "Generated & verified Profile 8.1 RPU (${nal.size}B, targetPeak=${targetPeakNits}nits, " +
                    "cm=v${dm.cmVersion}, levels=${dm.levelsLabel()}, " +
                    "L1=${dm.l1MinPq}/${dm.l1AvgPq}/${dm.l1MaxPq})"
            )
        }
        return nal
    }

    /**
     * Pure-Kotlin mirror of `app/src/main/cpp/dovi_rpu_guard.h::check(..., escaped=true)`
     * for unit tests and pre-flight verification. Returns the parsed Dolby Vision
     * profile (`8` for valid Profile 8.1) or `-1` on any error.
     */
    internal fun verifyProfile81Rpu(nal: ByteArray): Int {
        if (nal.size < 25) return -1
        if ((nal[0].toInt() and 0xFF) != NAL_HEADER_BYTE0 ||
            (nal[1].toInt() and 0xFF) != NAL_HEADER_BYTE1 ||
            (nal[2].toInt() and 0xFF) != RPU_NAL_PREFIX ||
            (nal[3].toInt() and 0xFF) != 8 ||
            (nal[4].toInt() and 0xFF) != 9
        ) {
            return -1
        }
        // Unescape RBSP starting at index 2 (after 0x7C 0x01)
        val buf = ByteArray(nal.size - 2)
        var n = 0
        val srcLen = nal.size - 2
        for (i in 0 until srcLen) {
            val b = nal[2 + i].toInt() and 0xFF
            if (i >= 2 &&
                (nal[2 + i - 2].toInt() and 0xFF) == 0 &&
                (nal[2 + i - 1].toInt() and 0xFF) == 0 &&
                b == 3
            ) {
                continue
            }
            buf[n++] = b.toByte()
        }
        var end = n
        while (end > 0 && buf[end - 1].toInt() == 0) end--
        if (end < 10 || (buf[end - 1].toInt() and 0xFF) != 0x80) return -1

        val storedCrc =
            ((buf[end - 5].toInt() and 0xFF) shl 24) or
                ((buf[end - 4].toInt() and 0xFF) shl 16) or
                ((buf[end - 3].toInt() and 0xFF) shl 8) or
                (buf[end - 2].toInt() and 0xFF)
        if (crc32Mpeg2(buf, 1, end - 6) != storedCrc) return -1

        val r = BitReader(buf, end - 5)
        if (r.bits(8) != 25L) return -1
        val rpuType = r.bits(6)
        val rpuFormat = r.bits(11)
        val vdrRpuProfile = r.bits(4)
        val vdrRpuLevel = r.bits(4)
        val seqInfo = r.bit()
        var coefDataType = 0L
        var log2Denom = 0L
        var blBdM8 = 0L
        var elBdM8 = 0L
        var vdrBdM8 = 0L
        var reserved3 = 0L
        var fullRange = false
        var elSpatial = false
        var disableResidual = false
        if (seqInfo) {
            r.bit() // chroma_resampling_explicit_filter_flag
            coefDataType = r.bits(2)
            if (coefDataType == 0L) log2Denom = r.ue()
            r.bits(2) // vdr_rpu_normalized_idc
            fullRange = r.bit()
            if ((rpuFormat and 0x700L) == 0L) {
                blBdM8 = r.ue()
                elBdM8 = r.ue() and 0xFFL
                vdrBdM8 = r.ue()
                r.bit() // spatial_resampling_filter_flag
                reserved3 = r.bits(3)
                elSpatial = r.bit()
                disableResidual = r.bit()
            }
            if (r.failed || coefDataType > 1L) return -1
        }
        val dmPresent = r.bit()
        val usePrev = r.bit()
        if (usePrev) r.ue()
        if (r.failed) return -1
        if (rpuType != 2L || vdrRpuLevel != 0L || blBdM8 != 2L || elBdM8 != 2L ||
            vdrBdM8 > 6L || log2Denom > 23L
        ) {
            return -1
        }

        val profile = when (vdrRpuProfile) {
            0L -> if (fullRange) 5 else 0
            1L -> if (elSpatial && !disableResidual) (if (vdrBdM8 == 4L) 7 else 4) else 8
            else -> 0
        }

        val coefBits = if (coefDataType == 0L) log2Denom.toInt() else 32
        val cdt0 = coefDataType == 0L
        val blBits = blBdM8.toInt() + 8
        val elBits = elBdM8.toInt() + 8

        if (!usePrev) {
            r.ue(); r.ue(); r.ue()
            val pieces = LongArray(3)
            for (i in 0 until 3) {
                val pivotsM2 = r.ue()
                if (r.failed || pivotsM2 > 7L) return -1
                pieces[i] = pivotsM2 + 1L
                r.skip(((pivotsM2 + 2L) * blBits).toInt())
            }
            val nlq = (rpuFormat and 0x700L) == 0L && !disableResidual
            if (nlq) {
                if (r.bits(3) != 0L) return -1
                r.skip(2 * blBits)
            }
            r.ue(); r.ue()
            for (count in pieces) {
                for (p in 0 until count) {
                    val mappingIdc = r.ue()
                    if (r.failed) return -1
                    if (mappingIdc == 0L) {
                        val orderM1 = r.ue()
                        if (r.failed || orderM1 > 1L) return -1
                        if (orderM1 == 0L && r.bit()) return -1
                        for (k in 0 until orderM1 + 2L) {
                            if (cdt0) r.ue()
                            r.skip(coefBits)
                        }
                    } else {
                        return -1
                    }
                }
            }
            if (nlq) {
                for (c in 0 until 3) {
                    r.skip(elBits)
                    for (k in 0 until 3) {
                        if (cdt0) r.ue()
                        r.skip(coefBits)
                    }
                }
            }
            if (r.failed) return -1
        }

        if (dmPresent) {
            r.ue(); r.ue(); r.ue()
            if (reserved3 != 1L) {
                r.skip(9 * 16 + 3 * 32 + 9 * 16 + 3 * 16 + 32 + 5 + 2 + 2 + 2 + 12 + 12 + 10)
            }
            if (r.failed) return -1
            val blockCount = r.ue()
            if (r.failed || blockCount > 255L) return -1
            r.align()
            for (i in 0 until blockCount) {
                val length = r.ue()
                r.bits(8) // level
                if (r.failed || length > (r.remaining() / 8).toLong()) return -1
                r.skip((length * 8L).toInt())
            }
            // Ensure no stray CM v4.0 block is accidentally triggered
            if (r.remaining() + 40 >= 56) return -1
        }
        return if (r.failed) -1 else profile
    }

    /** Returns true if a length-delimited HEVC sample already carries an UNSPEC62 RPU NAL. */
    fun hasUnSpec62LengthDelimited(sample: ByteArray, sampleLen: Int, nalLengthFieldLength: Int): Boolean {
        if (nalLengthFieldLength !in 1..4) return false
        var offset = 0
        while (offset + nalLengthFieldLength <= sampleLen) {
            var nalSize = 0
            for (i in 0 until nalLengthFieldLength) {
                nalSize = (nalSize shl 8) or (sample[offset + i].toInt() and 0xFF)
            }
            offset += nalLengthFieldLength
            if (nalSize < 0 || offset + nalSize > sampleLen) return false
            if (nalSize >= 2 && ((sample[offset].toInt() ushr 1) and 0x3F) == 62) return true
            offset += nalSize
        }
        return false
    }

    /** Returns true if an Annex-B HEVC sample already carries an UNSPEC62 RPU NAL. */
    fun hasUnSpec62AnnexB(sample: ByteArray, sampleLen: Int): Boolean {
        var i = 0
        while (i + 4 < sampleLen) {
            if (sample[i].toInt() == 0 && sample[i + 1].toInt() == 0) {
                val headerIdx = when {
                    sample[i + 2].toInt() == 1 -> i + 3
                    sample[i + 2].toInt() == 0 && sample[i + 3].toInt() == 1 -> i + 4
                    else -> -1
                }
                if (headerIdx in 0 until sampleLen) {
                    val nalType = (sample[headerIdx].toInt() ushr 1) and 0x3F
                    if (nalType == 62) return true
                    i = headerIdx + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    internal fun crc32Mpeg2(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1 // 0xFFFFFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            for (k in 0 until 8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    private fun escapeRbsp(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 8)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 0x03) {
                out.write(0x03)
                zeros = 0
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun readU16Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private class BitWriter {
        private val out = ByteArrayOutputStream(96)
        private var currentByte = 0
        private var bitsInCurrent = 0

        fun writeBits(value: Int, count: Int) {
            for (i in (count - 1) downTo 0) {
                val bit = (value ushr i) and 1
                currentByte = (currentByte shl 1) or bit
                bitsInCurrent++
                if (bitsInCurrent == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitsInCurrent = 0
                }
            }
        }

        fun writeBitsLong(value: Long, count: Int) {
            for (i in (count - 1) downTo 0) {
                val bit = ((value ushr i) and 1L).toInt()
                currentByte = (currentByte shl 1) or bit
                bitsInCurrent++
                if (bitsInCurrent == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitsInCurrent = 0
                }
            }
        }

        fun writeSignedBits(value: Int, count: Int) {
            val mask = if (count >= 32) -1 else (1 shl count) - 1
            writeBits(value and mask, count)
        }

        fun writeUe(value: Int) {
            require(value >= 0) { "ue(v) requires non-negative value, got $value" }
            val codeNum = value + 1
            var leadingZeros = 0
            var tmp = codeNum
            while (tmp > 1) {
                tmp = tmp ushr 1
                leadingZeros++
            }
            if (leadingZeros > 0) writeBits(0, leadingZeros)
            writeBits(codeNum, leadingZeros + 1)
        }

        fun writeSe(value: Int) {
            val mapped = if (value <= 0) -2 * value else 2 * value - 1
            writeUe(mapped)
        }

        fun alignToByte() {
            if (bitsInCurrent > 0) {
                writeBits(0, 8 - bitsInCurrent)
            }
        }

        fun toByteArray(): ByteArray {
            alignToByte()
            return out.toByteArray()
        }
    }

    private class BitReader(private val data: ByteArray, byteLen: Int) {
        private val totalBits = byteLen * 8
        private var pos = 0
        var failed = false
            private set

        fun remaining(): Int = totalBits - pos

        fun bits(n: Int): Long {
            if (failed || n > remaining()) {
                fail()
                return 0L
            }
            var v = 0L
            for (i in 0 until n) {
                val bit = ((data[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1).toLong()
                v = (v shl 1) or bit
                pos++
            }
            return v
        }

        fun bit(): Boolean = bits(1) != 0L

        fun ue(): Long {
            var zeros = 0
            while (!failed && bits(1) == 0L) {
                if (++zeros > 32) {
                    fail()
                    return 0L
                }
            }
            if (failed) return 0L
            return ((1L shl zeros) - 1L) + bits(zeros)
        }

        fun skip(n: Int) {
            if (failed || n < 0 || n > remaining()) {
                fail()
                return
            }
            pos += n
        }

        fun align() {
            skip((8 - (pos and 7)) and 7)
        }

        private fun fail() {
            failed = true
            pos = totalBits
        }
    }
}
