package com.nuvio.tv.core.player

import android.util.Log
import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Preset
import java.io.ByteArrayOutputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Aio-Stream VS10 Zero-GPU Dolby Vision RPU Engine.
 *
 * Performs two hardware-native, 0% GPU operations directly on Dolby Vision RPU
 * UNSPEC62 NAL units (`0x7C 0x01 0x19 ...`):
 *
 * 1. **HDR10 / HDR10+ PQ → Dolby Vision Profile 8.1 RPU synthesis:**
 *    Generates a compliant Profile 8.1 RPU with a 1:1 identity reshaping
 *    polynomial, BT.2020 limited-range DM matrices, Level 1 (static OR live
 *    dynamic from HDR10+ ST 2094-40 SEI!), dual Level 2 VS10 projector trims
 *    (100 nits & 600 nits targets), and Level 6 static mastering info.
 *
 * 2. **Native Dolby Vision (Profile 5 / 7→8.1 / 8.1) VS10 Trim Rewriting:**
 *    Preserves the source RPU's header, reshaping curves (e.g. P5 IPT-PQ),
 *    color matrices, Level 5 active-area crop, and dynamic L1 variations verbatim,
 *    while clamping high peak ceilings (`source_max_pq`, `L1 max_pq`) and
 *    replacing dark creative L2/L8 trims with calibrated CM v2.9 Level 2 VS10
 *    projector trims (`trim_slope`, `trim_offset`, `trim_power`,
 *    `trim_chroma_weight`, `trim_saturation_gain`, `ms_weight`).
 */
internal object Hdr10ToDv81RpuGenerator {

    private const val TAG = "AioVs10Rpu"

    const val DEFAULT_TARGET_PEAK_NITS = 400
    const val DV81_CODEC_STRING = "dvhe.08.06"

    private const val NAL_HEADER_BYTE0 = 0x7C // forbidden=0, nal_unit_type=62 (UNSPEC62), layer=0
    private const val NAL_HEADER_BYTE1 = 0x01 // nuh_temporal_id_plus1=1
    private const val RPU_NAL_PREFIX = 0x19   // 25

    // Triple Level 2 target display peaks (100, 600, and 1000 nits) so any projector/TV
    // whose internal VSVDB Tmax lies anywhere in [100..1000] nits applies 100% of the
    // VS10 trim without interpolating back toward neutral 2048.
    private const val L2_TARGET_100_NITS_PQ12 = 2081
    private const val L2_TARGET_600_NITS_PQ12 = 2851
    private const val L2_TARGET_1000_NITS_PQ12 = 3079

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

    // Fixed bit count of vdr_dm_data body (after 3 ue IDs, before ext_metadata_blocks)
    // matching dovi_rpu_guard.h:283.
    private const val VDR_DM_FIXED_BITS =
        9 * 16 + 3 * 32 + 9 * 16 + 3 * 16 + 32 + 5 + 2 + 2 + 2 + 12 + 12 + 10 // 509 bits
    private const val SOURCE_MAX_PQ_BIT_OFFSET = VDR_DM_FIXED_BITS - 22 // 12 bits before source_diagonal(10b)

    data class Vs10TrimParams(
        val targetPeakNits: Int,
        val trimSlope: Int,
        val trimOffset: Int,
        val trimPower: Int,
        val trimChromaWeight: Int,
        val trimSaturationGain: Int,
        val msWeight: Int,
        val bypassAdaptive: Boolean = false
    ) {
        companion object {
            val NEUTRAL_1_TO_1 = Vs10TrimParams(
                targetPeakNits = 1000,
                trimSlope = 2048,
                trimOffset = 2048,
                trimPower = 2048,
                trimChromaWeight = 2048,
                trimSaturationGain = 2048,
                msWeight = 2048,
                bypassAdaptive = true
            )

            fun fromPreset(preset: Vs10Preset): Vs10TrimParams = Vs10TrimParams(
                targetPeakNits = preset.targetPeakNits,
                trimSlope = preset.trimSlope,
                trimOffset = preset.trimOffset,
                trimPower = preset.trimPower,
                trimChromaWeight = preset.trimChromaWeight,
                trimSaturationGain = preset.trimSaturationGain,
                msWeight = preset.msWeight
            )

            fun fromCustom(
                peakNits: Int,
                shadowLift: Int,
                contrast: Int,
                saturation: Int
            ): Vs10TrimParams {
                val safePeak = peakNits.coerceIn(100, 1000)
                val safeShadow = shadowLift.coerceIn(-5, 10)
                val safeContrast = contrast.coerceIn(-5, 10)
                val safeSat = saturation.coerceIn(-5, 10)
                return Vs10TrimParams(
                    targetPeakNits = safePeak,
                    trimSlope = (2048 + safeContrast * 95).coerceIn(1450, 3050),
                    trimOffset = (2048 + (safeShadow * 16).coerceAtLeast(-64)).coerceIn(1984, 2240),
                    trimPower = (2048 - safeShadow * 95).coerceIn(1100, 2600),
                    trimChromaWeight = (2048 + safeSat * 85).coerceIn(1450, 2950),
                    trimSaturationGain = (2048 + safeSat * 105).coerceIn(1350, 3150),
                    msWeight = (2048 + safeContrast * 85).coerceIn(1500, 2950),
                    bypassAdaptive = true
                )
            }

            fun resolve(
                preset: Vs10Preset,
                custom: Vs10CustomValues = Vs10CustomValues()
            ): Vs10TrimParams = if (preset == Vs10Preset.CUSTOM) {
                fromCustom(custom.peakNits, custom.shadowLift, custom.contrast, custom.saturation)
            } else {
                fromPreset(preset)
            }
        }
    }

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
     * SMPTE ST 2084 (PQ) EOTF converting a 12-bit Dolby Vision PQ code value
     * (`0..4095`) back into absolute luminance in nits (cd/m²).
     */
    fun pq12ToNits(pq12: Int): Double = DoviBridge.pq12ToNits(pq12)

    /**
     * Content-adaptive CM v2.9 Level 2 VS10 trim computation ("1:1 wherever it fits"):
     *
     * 1. **Bright headroom-safe relief**: When a scene/film already fits comfortably
     *    inside [Vs10TrimParams.targetPeakNits] AND has high average picture level
     *    (`sceneAvgNits`), eases slope/offset/power/chroma/saturation back toward
     *    CM v2.9 neutral (`2048`) so bright shots aren't double-boosted or washed out.
     * 2. **Highlight saturation guard**: When high-luminance content compresses into
     *    a bright average frame, gently reigns in chroma/saturation boost to prevent
     *    clipped neon, fire, or orange skin tones.
     * 3. **Dark black-floor protection**: When a scene is very dark (`sceneAvgNits < 14`),
     *    tames `trimOffset` closer to `2048` to avoid grey raised blacks / fogged
     *    letterbox bars, while keeping `trimPower`/`trimSlope` shadow separation intact.
     */
    fun computeAdaptiveTrimParams(
        baseTrim: Vs10TrimParams,
        scenePeakNits: Double,
        sceneAvgNits: Double
    ): Vs10TrimParams {
        // Explicit user Custom sliders and Neutral 1:1 bypass adaptive scene attenuation
        // so manual adjustments keep 100% of their effect across bright and dark scenes.
        if (baseTrim.bypassAdaptive) return baseTrim
        val ceiling = baseTrim.targetPeakNits.coerceIn(100, 10000).toDouble()
        val safePeak = scenePeakNits.coerceIn(20.0, 10000.0)
        val safeAvg = sceneAvgNits.coerceIn(0.5, safePeak)

        // 1. How well the scene peak already fits inside the display/projector ceiling.
        val peakFit = when {
            safePeak <= ceiling * 0.90 -> 1.0
            safePeak >= ceiling * 1.65 -> 0.0
            else -> 1.0 - (safePeak - ceiling * 0.90) / (ceiling * 0.75)
        }.coerceIn(0.0, 1.0)

        // Bright average scenes don't need aggressive shadow/midtone boost; dark scenes (<25 nits) keep 0 relief.
        val brightAvgThreshold = maxOf(75.0, ceiling * 0.28)
        val avgBright = ((safeAvg - 25.0) / (brightAvgThreshold - 25.0).coerceAtLeast(10.0))
            .coerceIn(0.0, 1.0)
        val relief = (peakFit * avgBright * 0.85).coerceIn(0.0, 0.85)

        // 2. Highlight saturation guard on bright-average scenes exceeding display headroom.
        val satClipGuard = if (safePeak > ceiling * 0.85 && safeAvg > 45.0) {
            val peakExcess = ((safePeak - ceiling * 0.85) / (ceiling * 0.65)).coerceIn(0.0, 1.0)
            val avgHigh = ((safeAvg - 45.0) / 110.0).coerceIn(0.0, 1.0)
            (peakExcess * avgHigh * 0.35).coerceIn(0.0, 0.35)
        } else {
            0.0
        }

        // 3. Dark-scene black-floor guard: damp additive trimOffset while retaining S-curve power/slope.
        val darknessFactor = ((14.0 - safeAvg) / 11.0).coerceIn(0.0, 1.0)

        val adaptedSlope = lerpInt(baseTrim.trimSlope, 2048, relief * 0.85)
        val relievedOffset = lerpInt(baseTrim.trimOffset, 2048, relief * 0.95)
        val darkOffsetCap = 2048 + ((relievedOffset - 2048) * 0.45).roundToInt()
        val adaptedOffset = lerpInt(relievedOffset, darkOffsetCap, darknessFactor)
        val adaptedPower = lerpInt(baseTrim.trimPower, 2048, relief * 0.78)

        val colorRelief = maxOf(relief * 0.72, satClipGuard).coerceIn(0.0, 0.85)
        val adaptedChroma = lerpInt(baseTrim.trimChromaWeight, 2048, colorRelief)
        val adaptedSat = lerpInt(baseTrim.trimSaturationGain, 2048, colorRelief)
        val adaptedMsWeight = if (baseTrim.msWeight >= 0) {
            lerpInt(baseTrim.msWeight, 2048, relief * 0.70)
        } else {
            -1
        }

        return baseTrim.copy(
            trimSlope = adaptedSlope.coerceIn(0, 4095),
            trimOffset = adaptedOffset.coerceIn(0, 4095),
            trimPower = adaptedPower.coerceIn(0, 4095),
            trimChromaWeight = adaptedChroma.coerceIn(0, 4095),
            trimSaturationGain = adaptedSat.coerceIn(0, 4095),
            msWeight = adaptedMsWeight.coerceIn(-1, 4095)
        )
    }

    private fun lerpInt(a: Int, b: Int, t: Double): Int =
        (a + (b - a) * t.coerceIn(0.0, 1.0)).roundToInt()

    /**
     * Builds a Profile 8.1 UNSPEC62 RPU NAL (including `0x7C 0x01` HEVC header
     * and RBSP emulation prevention) with Level 1 (static or dynamic HDR10+),
     * dual Level 2 VS10 projector trims (100 nits & 600 nits), and Level 6.
     */
    fun buildProfile81UnSpec62Nal(
        hdrStaticInfo: ByteArray? = null,
        preset: Vs10Preset = Vs10Preset.VS10_PUNCH,
        dynamicPeakNits: Double? = null,
        dynamicAvgNits: Double? = null,
        sceneRefresh: Boolean = true
    ): ByteArray = buildProfile81UnSpec62Nal(
        hdrStaticInfo = hdrStaticInfo,
        trim = Vs10TrimParams.fromPreset(preset),
        dynamicPeakNits = dynamicPeakNits,
        dynamicAvgNits = dynamicAvgNits,
        sceneRefresh = sceneRefresh
    )

    fun buildProfile81UnSpec62Nal(
        hdrStaticInfo: ByteArray? = null,
        trim: Vs10TrimParams,
        dynamicPeakNits: Double? = null,
        dynamicAvgNits: Double? = null,
        sceneRefresh: Boolean = true
    ): ByteArray {
        val sourceMeta = parseHdrStaticInfo(hdrStaticInfo)
        val ceilingNits = trim.targetPeakNits.coerceIn(100, 10000)

        val staticSourcePeak = when {
            sourceMeta != null && sourceMeta.maxCll in 80..10000 -> sourceMeta.maxCll.toDouble()
            sourceMeta != null && sourceMeta.maxMasteringNits in 100..10000 ->
                sourceMeta.maxMasteringNits.coerceAtMost(4000).toDouble()
            // Streams without CTA-861 hdrStaticInfo (including HLS .m3u8 TS/fMP4) are typically
            // 1000-nit HDR10 masters; defaulting to 1000 nits avoids falsely dampening L2 trims.
            else -> maxOf(1000.0, ceilingNits.toDouble())
        }

        val rawScenePeak = if (dynamicPeakNits != null && dynamicPeakNits > 10.0) {
            dynamicPeakNits.coerceIn(50.0, 10000.0)
        } else {
            staticSourcePeak
        }

        val effectivePeakNits = rawScenePeak.coerceIn(50.0, ceilingNits.toDouble())

        val minMaster0001 = when {
            sourceMeta != null && sourceMeta.minMastering0001Nits in 1..500 -> sourceMeta.minMastering0001Nits
            else -> 50 // 0.005 nits
        }
        val sourceMinPq = nitsToPq12(minMaster0001 / 10000.0).coerceIn(1, 200)
        val sourceMaxPq = nitsToPq12(ceilingNits.toDouble()).coerceIn(sourceMinPq + 1, 4095)

        val l1MinPq = sourceMinPq
        val l1MaxPq = nitsToPq12(effectivePeakNits).coerceIn(l1MinPq + 1, 4095)
        val rawSceneAvg = when {
            dynamicAvgNits != null && dynamicAvgNits > 0.5 -> dynamicAvgNits.coerceIn(1.0, rawScenePeak)
            sourceMeta != null && sourceMeta.maxFall in 1..2000 ->
                sourceMeta.maxFall.toDouble().coerceIn(4.0, (rawScenePeak * 0.65).coerceAtLeast(8.0))
            else -> (effectivePeakNits * 0.08).coerceIn(10.0, 100.0)
        }
        val maxSafeL1Avg = (effectivePeakNits * 0.65).coerceAtLeast(3.0)
        val l1AvgNits = rawSceneAvg.coerceIn(3.0, maxSafeL1Avg)
        val l1AvgPq = nitsToPq12(l1AvgNits).coerceIn(l1MinPq, l1MaxPq)

        val hasMeasuredLuminance = (dynamicPeakNits != null && dynamicPeakNits > 10.0) ||
            (sourceMeta != null && (
                sourceMeta.maxCll in 80..10000 ||
                    sourceMeta.maxFall in 1..2000 ||
                    sourceMeta.maxMasteringNits in 100..10000
                ))
        val adaptiveTrim = if (hasMeasuredLuminance) {
            computeAdaptiveTrimParams(
                baseTrim = trim,
                scenePeakNits = rawScenePeak,
                sceneAvgNits = rawSceneAvg
            )
        } else {
            trim
        }

        val l6MaxMaster = if (sourceMeta != null && sourceMeta.maxMasteringNits in 100..10000) {
            minOf(sourceMeta.maxMasteringNits, ceilingNits).coerceIn(100, 10000)
        } else {
            ceilingNits.coerceIn(100, 10000)
        }
        val l6MaxCll = effectivePeakNits.roundToInt().coerceIn(50, 10000)
        val l6MaxFall = l1AvgNits.roundToInt().coerceIn(3, l6MaxCll)

        val bw = BitWriter()
        // 1. RPU prefix byte (0x19 = 25)
        bw.writeBits(RPU_NAL_PREFIX, 8)

        // 2. rpu_data_header (Profile 8.1 single-layer 10-bit BL, 12-bit VDR)
        bw.writeBits(2, 6)   // rpu_type = 2
        bw.writeBits(18, 11) // rpu_format = 18 -> bytes 0x08, 0x09 after 0x19
        bw.writeBits(1, 4)   // vdr_rpu_profile = 1 (with disable_residual=1 -> Profile 8.1)
        bw.writeBits(0, 4)   // vdr_rpu_level = 0
        bw.writeBits(1, 1)   // vdr_seq_info_present_flag = 1
        bw.writeBits(0, 1)   // chroma_resampling_explicit_filter_flag = 0
        bw.writeBits(0, 2)   // coefficient_data_type = 0 (fixed-point)
        bw.writeUe(23)       // coefficient_log2_denom = 23
        bw.writeBits(1, 2)   // vdr_rpu_normalized_idc = 1
        bw.writeBits(0, 1)   // bl_video_full_range_flag = 0 (limited range HDR10)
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
        bw.writeUe(0)        // num_x_partitions_minus1 = 0
        bw.writeUe(0)        // num_y_partitions_minus1 = 0
        for (c in 0 until 3) {
            bw.writeUe(0)        // mapping_idc = 0 (polynomial)
            bw.writeUe(0)        // poly_order_minus1 = 0 (linear: c0 + c1 * x)
            bw.writeBits(0, 1)   // linear_interp_flag = 0
            bw.writeSe(0)        // poly_coef_int[0] = 0
            bw.writeBits(0, 23)  // poly_coef[0] = 0
            bw.writeSe(1)        // poly_coef_int[1] = +1 (exact 1:1 identity)
            bw.writeBits(0, 23)  // poly_coef[1] = 0
        }

        // 4. vdr_dm_data (CM v2.9, BT.2020 limited-range PQ)
        bw.writeUe(0) // affected_dm_metadata_id = 0
        bw.writeUe(0) // current_dm_metadata_id = 0
        bw.writeUe(if (sceneRefresh) 1 else 0) // scene_refresh_flag = 1 forces DV hardware DM to apply new L1/L2 immediately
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

        // 5. ext_metadata_blocks (CM v2.9: L1 + L2(100nits) + L2(600nits) + L2(1000nits) + L6)
        bw.writeUe(5) // num_ext_blocks = 5
        bw.alignToByte()

        // Block 1: Level 1 (min_pq, max_pq, avg_pq -> 5 bytes)
        bw.writeUe(5)
        bw.writeBits(1, 8)
        bw.writeBits(l1MinPq, 12)
        bw.writeBits(l1MaxPq, 12)
        bw.writeBits(l1AvgPq, 12)
        bw.writeBits(0, 4)

        // Block 2, 3 & 4: Level 2 adaptive VS10 trims at 100, 600, and 1000 nits (11 bytes each)
        writeLevel2Block(bw, L2_TARGET_100_NITS_PQ12, adaptiveTrim)
        writeLevel2Block(bw, L2_TARGET_600_NITS_PQ12, adaptiveTrim)
        writeLevel2Block(bw, L2_TARGET_1000_NITS_PQ12, adaptiveTrim)

        // Block 5: Level 6 (mastering luminance + MaxCLL + MaxFALL -> 8 bytes)
        bw.writeUe(8)
        bw.writeBits(6, 8)
        bw.writeBits(l6MaxMaster, 16)
        bw.writeBits(minMaster0001, 16)
        bw.writeBits(l6MaxCll, 16)
        bw.writeBits(l6MaxFall, 16)

        return finalizeUnSpec62Nal(bw)
    }

    /**
     * Rewrites an existing Dolby Vision UNSPEC62 RPU NAL (Profile 5, Profile 7→8.1,
     * or Profile 8.1) in-place to apply Aio-Stream VS10 projector brightness & color
     * trims:
     *  - Preserves header, reshaping curves (P5 IPT-PQ / P8), color matrices,
     *    Level 5 active-area crop, and per-scene dynamic Level 1 variations verbatim.
     *  - Clamps `source_max_pq` and Level 1 `max_pq` to [preset.targetPeakNits].
     *  - Replaces existing Level 2 (and drops CM v4.0 Level 8/9/10/254 overrides)
     *    with calibrated CM v2.9 Level 2 VS10 trims (100 nits & 600 nits targets).
     *
     * Returns `null` on any unrecognized/unparseable RPU so the caller keeps the
     * original untouched RPU safely.
     */
    fun rewriteExistingRpuWithVs10(
        data: ByteArray,
        offset: Int,
        len: Int,
        preset: Vs10Preset
    ): ByteArray? = rewriteExistingRpuWithVs10(data, offset, len, Vs10TrimParams.fromPreset(preset))

    fun rewriteExistingRpuWithVs10(
        data: ByteArray,
        offset: Int,
        len: Int,
        trim: Vs10TrimParams
    ): ByteArray? {
        if (len < 25 || offset < 0 || offset + len > data.size || len > 16384) return null
        val startRel = rpuStartOffset(data, offset, len)
        if (startRel < 0) return null

        // Unescape RBSP starting at 0x19
        val srcLen = len - startRel
        val buf = ByteArray(srcLen)
        var n = 0
        for (i in 0 until srcLen) {
            val b = data[offset + startRel + i].toInt() and 0xFF
            if (i >= 2 &&
                (data[offset + startRel + i - 2].toInt() and 0xFF) == 0 &&
                (data[offset + startRel + i - 1].toInt() and 0xFF) == 0 &&
                b == 3
            ) {
                continue
            }
            buf[n++] = b.toByte()
        }
        var end = n
        while (end > 0 && buf[end - 1].toInt() == 0) end--
        if (end < 10 || (buf[end - 1].toInt() and 0xFF) != 0x80) return null

        val storedCrc =
            ((buf[end - 5].toInt() and 0xFF) shl 24) or
                ((buf[end - 4].toInt() and 0xFF) shl 16) or
                ((buf[end - 3].toInt() and 0xFF) shl 8) or
                (buf[end - 2].toInt() and 0xFF)
        if (crc32Mpeg2(buf, 1, end - 6) != storedCrc) return null

        val payloadBytes = end - 5
        val r = BitReader(buf, payloadBytes)
        if (r.bits(8) != 25L) return null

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
        var disableResidual = false
        if (seqInfo) {
            r.bit()
            coefDataType = r.bits(2)
            if (coefDataType == 0L) log2Denom = r.ue()
            r.bits(2)
            r.bit() // full_range
            if ((rpuFormat and 0x700L) == 0L) {
                blBdM8 = r.ue()
                elBdM8 = r.ue() and 0xFFL
                vdrBdM8 = r.ue()
                r.bit()
                reserved3 = r.bits(3)
                r.bit() // el_spatial
                disableResidual = r.bit()
            }
            if (r.failed || coefDataType > 1L) return null
        }
        val dmPresent = r.bit()
        val usePrev = r.bit()
        if (usePrev) r.ue()
        if (r.failed || !dmPresent) return null
        if (rpuType != 2L || vdrRpuLevel != 0L || blBdM8 != 2L || elBdM8 != 2L ||
            vdrBdM8 > 6L || log2Denom > 23L
        ) {
            return null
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
                if (r.failed || pivotsM2 > 7L) return null
                pieces[i] = pivotsM2 + 1L
                r.skip(((pivotsM2 + 2L) * blBits).toInt())
            }
            val nlq = (rpuFormat and 0x700L) == 0L && !disableResidual
            if (nlq) {
                if (r.bits(3) != 0L) return null
                r.skip(2 * blBits)
            }
            r.ue(); r.ue()
            for (count in pieces) {
                for (p in 0 until count) {
                    val mappingIdc = r.ue()
                    if (r.failed) return null
                    when (mappingIdc) {
                        0L -> {
                            val orderM1 = r.ue()
                            if (r.failed || orderM1 > 1L) return null
                            if (orderM1 == 0L && r.bit()) return null
                            for (k in 0 until orderM1 + 2L) {
                                if (cdt0) r.ue()
                                r.skip(coefBits)
                            }
                        }
                        1L -> {
                            val orderM1 = r.bits(2)
                            if (r.failed || orderM1 > 2L) return null
                            if (cdt0) r.ue()
                            r.skip(coefBits)
                            for (k in 0 until (orderM1 + 1L) * 7L) {
                                if (cdt0) r.ue()
                                r.skip(coefBits)
                            }
                        }
                        else -> return null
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
            if (r.failed) return null
        }

        // Now at start of vdr_dm_data
        r.ue(); r.ue(); r.ue()
        val dmFixedStartBit = r.position()
        val hasFixedDmBlock = reserved3 != 1L
        if (hasFixedDmBlock) {
            r.skip(VDR_DM_FIXED_BITS)
        }
        val extStartBit = r.position()
        if (r.failed) return null

        // Parse existing CM v2.9 ext_metadata_blocks
        val origBlockCount = r.ue().toInt()
        if (r.failed || origBlockCount < 0 || origBlockCount > 255) return null
        r.align()

        val targetMaxPq = nitsToPq12(trim.targetPeakNits.coerceIn(100, 10000).toDouble())
        val keptBlocks = ArrayList<Pair<Int, ByteArray>>(origBlockCount + 2)
        var sawLevel1 = false
        var origScenePeakNits: Double? = null
        var origSceneAvgNits: Double? = null

        for (i in 0 until origBlockCount) {
            val blockLen = r.ue().toInt()
            val blockLevel = r.bits(8).toInt()
            if (r.failed || blockLen < 0 || blockLen > r.remaining() / 8) return null
            val payload = ByteArray(blockLen)
            for (b in 0 until blockLen) {
                payload[b] = r.bits(8).toByte()
            }
            if (r.failed) return null

            when {
                // Drop existing Level 2 blocks (replaced by calibrated VS10 trims)
                blockLevel == 2 -> Unit
                // Clamp Level 1 max_pq & avg_pq against target ceiling while preserving dynamic L1
                blockLevel == 1 && blockLen == 5 -> {
                    sawLevel1 = true
                    val minPq = ((payload[0].toInt() and 0xFF) shl 4) or ((payload[1].toInt() and 0xF0) ushr 4)
                    val maxPq = ((payload[1].toInt() and 0x0F) shl 8) or (payload[2].toInt() and 0xFF)
                    val avgPq = ((payload[3].toInt() and 0xFF) shl 4) or ((payload[4].toInt() and 0xF0) ushr 4)
                    origScenePeakNits = pq12ToNits(maxPq)
                    origSceneAvgNits = pq12ToNits(avgPq)
                    val newMaxPq = minOf(maxPq, targetMaxPq).coerceAtLeast(minPq + 1)
                    val newAvgPq = minOf(avgPq, newMaxPq).coerceIn(minPq, newMaxPq)
                    val patched = ByteArray(5)
                    patched[0] = ((minPq ushr 4) and 0xFF).toByte()
                    patched[1] = (((minPq and 0x0F) shl 4) or ((newMaxPq ushr 8) and 0x0F)).toByte()
                    patched[2] = (newMaxPq and 0xFF).toByte()
                    patched[3] = ((newAvgPq ushr 4) and 0xFF).toByte()
                    patched[4] = (((newAvgPq and 0x0F) shl 4) or (payload[4].toInt() and 0x0F)).toByte()
                    keptBlocks.add(1 to patched)
                }
                // Preserve Level 3, 4, 5 (active area!), 6, 11, etc. verbatim
                else -> keptBlocks.add(blockLevel to payload)
            }
        }

        // Reassemble output bitstream:
        // 1. Copy every bit from bit 0 up to extStartBit verbatim, clamping ONLY source_max_pq if present
        val bw = BitWriter()
        var origSourceMaxNitsFallback: Double? = null
        if (hasFixedDmBlock) {
            val sourceMaxBitPos = dmFixedStartBit + SOURCE_MAX_PQ_BIT_OFFSET
            bw.copyBitsFrom(buf, 0, sourceMaxBitPos)
            val origSourceMaxPq = readBitsAt(buf, sourceMaxBitPos, 12)
            origSourceMaxNitsFallback = pq12ToNits(origSourceMaxPq)
            val clampedSourceMaxPq = minOf(origSourceMaxPq, targetMaxPq).coerceIn(200, 4095)
            bw.writeBits(clampedSourceMaxPq, 12)
            bw.copyBitsFrom(buf, sourceMaxBitPos + 12, extStartBit - (sourceMaxBitPos + 12))
        } else {
            bw.copyBitsFrom(buf, 0, extStartBit)
        }

        // 2. Write CM v2.9 ext_metadata_blocks: kept blocks + optional synthetic L1 + triple L2 VS10 trims
        val addSyntheticL1 = !sawLevel1
        val totalBlocks = keptBlocks.size + (if (addSyntheticL1) 1 else 0) + 3
        bw.writeUe(totalBlocks)
        bw.alignToByte()

        if (addSyntheticL1) {
            val avgPq = nitsToPq12((trim.targetPeakNits * 0.08).coerceIn(10.0, 100.0)).coerceIn(62, targetMaxPq)
            bw.writeUe(5)
            bw.writeBits(1, 8)
            bw.writeBits(62, 12)
            bw.writeBits(targetMaxPq, 12)
            bw.writeBits(avgPq, 12)
            bw.writeBits(0, 4)
        }
        for ((lvl, payload) in keptBlocks) {
            bw.writeUe(payload.size)
            bw.writeBits(lvl, 8)
            for (b in payload) {
                bw.writeBits(b.toInt() and 0xFF, 8)
            }
        }
        val scenePeakForTrim = (origScenePeakNits ?: origSourceMaxNitsFallback ?: maxOf(1000.0, trim.targetPeakNits.toDouble()))
            .coerceAtLeast(50.0)
        val sceneAvgForTrim = (origSceneAvgNits ?: (scenePeakForTrim * 0.08).coerceIn(10.0, 100.0))
            .coerceAtLeast(1.0)
        val adaptiveTrim = computeAdaptiveTrimParams(trim, scenePeakForTrim, sceneAvgForTrim)
        writeLevel2Block(bw, L2_TARGET_100_NITS_PQ12, adaptiveTrim)
        writeLevel2Block(bw, L2_TARGET_600_NITS_PQ12, adaptiveTrim)
        writeLevel2Block(bw, L2_TARGET_1000_NITS_PQ12, adaptiveTrim)

        val rewritten = finalizeUnSpec62Nal(bw)
        val verifiedProfile = verifyRpuProfile(rewritten)
        if (verifiedProfile !in intArrayOf(5, 7, 8) && vdrRpuProfile <= 1L) {
            return null
        }
        return rewritten
    }

    /**
     * Builds the Profile 8.1 RPU NAL and validates it against both our local
     * bitstream verifier (matching `dovi_rpu_guard.h`) and, when running on
     * device with `libdovi` loaded, against [DoviBridge.getRpuDmInfo].
     * Returns `null` if validation fails so the caller stays on safe HDR10.
     */
    fun buildAndValidateProfile81Nal(
        hdrStaticInfo: ByteArray? = null,
        preset: Vs10Preset = Vs10Preset.VS10_PUNCH
    ): ByteArray? = buildAndValidateProfile81Nal(
        hdrStaticInfo = hdrStaticInfo,
        trim = Vs10TrimParams.fromPreset(preset),
        label = "${preset.name}, peak=${preset.targetPeakNits}nits"
    )

    fun buildAndValidateProfile81Nal(
        hdrStaticInfo: ByteArray? = null,
        trim: Vs10TrimParams,
        label: String = "peak=${trim.targetPeakNits}nits"
    ): ByteArray? {
        val nal = buildProfile81UnSpec62Nal(hdrStaticInfo = hdrStaticInfo, trim = trim)
        val localProfile = verifyRpuProfile(nal)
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
                "Generated & verified VS10 Profile 8.1 RPU (${nal.size}B, $label, " +
                    "cm=v${dm.cmVersion}, levels=${dm.levelsLabel()}, " +
                    "L1=${dm.l1MinPq}/${dm.l1AvgPq}/${dm.l1MaxPq})"
            )
        }
        return nal
    }

    data class RpuL2Snapshot(
        val targetMaxPq: Int,
        val trimSlope: Int,
        val trimOffset: Int,
        val trimPower: Int,
        val trimChromaWeight: Int,
        val trimSaturationGain: Int,
        val msWeight: Int
    )

    data class RpuL6Snapshot(
        val maxMasteringNits: Int,
        val minMastering0001Nits: Int,
        val maxCll: Int,
        val maxFall: Int
    )

    data class RpuDmInspection(
        val profile: Int,
        val l1MinPq: Int?,
        val l1MaxPq: Int?,
        val l1AvgPq: Int?,
        val l2Blocks: List<RpuL2Snapshot>,
        val l6: RpuL6Snapshot?
    )

    /**
     * Pure-Kotlin mirror of `app/src/main/cpp/dovi_rpu_guard.h::check(..., escaped=true)`
     * for unit tests and pre-flight verification. Returns the parsed Dolby Vision
     * profile (`5`, `7`, `8`, ...) or `-1` on any error.
     */
    internal fun verifyRpuProfile(nal: ByteArray): Int =
        verifyAndInspectRpu(nal)?.profile ?: -1

    internal fun verifyAndInspectRpu(nal: ByteArray): RpuDmInspection? {
        if (nal.size < 25) return null
        if ((nal[0].toInt() and 0xFF) != NAL_HEADER_BYTE0 ||
            (nal[1].toInt() and 0xFF) != NAL_HEADER_BYTE1 ||
            (nal[2].toInt() and 0xFF) != RPU_NAL_PREFIX ||
            (nal[3].toInt() and 0xFF) != 8 ||
            (nal[4].toInt() and 0xFF) != 9
        ) {
            return null
        }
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
        if (end < 10 || (buf[end - 1].toInt() and 0xFF) != 0x80) return null

        val storedCrc =
            ((buf[end - 5].toInt() and 0xFF) shl 24) or
                ((buf[end - 4].toInt() and 0xFF) shl 16) or
                ((buf[end - 3].toInt() and 0xFF) shl 8) or
                (buf[end - 2].toInt() and 0xFF)
        if (crc32Mpeg2(buf, 1, end - 6) != storedCrc) return null

        val r = BitReader(buf, end - 5)
        if (r.bits(8) != 25L) return null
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
            r.bit()
            coefDataType = r.bits(2)
            if (coefDataType == 0L) log2Denom = r.ue()
            r.bits(2)
            fullRange = r.bit()
            if ((rpuFormat and 0x700L) == 0L) {
                blBdM8 = r.ue()
                elBdM8 = r.ue() and 0xFFL
                vdrBdM8 = r.ue()
                r.bit()
                reserved3 = r.bits(3)
                elSpatial = r.bit()
                disableResidual = r.bit()
            }
            if (r.failed || coefDataType > 1L) return null
        }
        val dmPresent = r.bit()
        val usePrev = r.bit()
        if (usePrev) r.ue()
        if (r.failed) return null
        if (rpuType != 2L || vdrRpuLevel != 0L || blBdM8 != 2L || elBdM8 != 2L ||
            vdrBdM8 > 6L || log2Denom > 23L
        ) {
            return null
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
                if (r.failed || pivotsM2 > 7L) return null
                pieces[i] = pivotsM2 + 1L
                r.skip(((pivotsM2 + 2L) * blBits).toInt())
            }
            val nlq = (rpuFormat and 0x700L) == 0L && !disableResidual
            if (nlq) {
                if (r.bits(3) != 0L) return null
                r.skip(2 * blBits)
            }
            r.ue(); r.ue()
            for (count in pieces) {
                for (p in 0 until count) {
                    val mappingIdc = r.ue()
                    if (r.failed) return null
                    when (mappingIdc) {
                        0L -> {
                            val orderM1 = r.ue()
                            if (r.failed || orderM1 > 1L) return null
                            if (orderM1 == 0L && r.bit()) return null
                            for (k in 0 until orderM1 + 2L) {
                                if (cdt0) r.ue()
                                r.skip(coefBits)
                            }
                        }
                        1L -> {
                            val orderM1 = r.bits(2)
                            if (r.failed || orderM1 > 2L) return null
                            if (cdt0) r.ue()
                            r.skip(coefBits)
                            for (k in 0 until (orderM1 + 1L) * 7L) {
                                if (cdt0) r.ue()
                                r.skip(coefBits)
                            }
                        }
                        else -> return null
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
            if (r.failed) return null
        }

        var l1MinPq: Int? = null
        var l1MaxPq: Int? = null
        var l1AvgPq: Int? = null
        val l2Blocks = ArrayList<RpuL2Snapshot>(2)
        var l6Block: RpuL6Snapshot? = null

        if (dmPresent) {
            r.ue(); r.ue(); r.ue()
            if (reserved3 != 1L) {
                r.skip(VDR_DM_FIXED_BITS)
            }
            if (r.failed) return null
            val blockCount = r.ue()
            if (r.failed || blockCount > 255L) return null
            r.align()
            for (i in 0 until blockCount) {
                val length = r.ue()
                val level = r.bits(8).toInt()
                if (r.failed || length > (r.remaining() / 8).toLong()) return null
                when {
                    level == 1 && length == 5L -> {
                        l1MinPq = r.bits(12).toInt()
                        l1MaxPq = r.bits(12).toInt()
                        l1AvgPq = r.bits(12).toInt()
                        r.skip(4)
                    }
                    level == 2 && length == 11L -> {
                        val targetMaxPq = r.bits(12).toInt()
                        val trimSlope = r.bits(12).toInt()
                        val trimOffset = r.bits(12).toInt()
                        val trimPower = r.bits(12).toInt()
                        val trimChromaWeight = r.bits(12).toInt()
                        val trimSaturationGain = r.bits(12).toInt()
                        val rawMs = r.bits(13).toInt()
                        val msWeight = if ((rawMs and 0x1000) != 0) rawMs or -0x2000 else rawMs
                        r.skip(3)
                        l2Blocks.add(
                            RpuL2Snapshot(
                                targetMaxPq = targetMaxPq,
                                trimSlope = trimSlope,
                                trimOffset = trimOffset,
                                trimPower = trimPower,
                                trimChromaWeight = trimChromaWeight,
                                trimSaturationGain = trimSaturationGain,
                                msWeight = msWeight
                            )
                        )
                    }
                    level == 6 && length == 8L -> {
                        l6Block = RpuL6Snapshot(
                            maxMasteringNits = r.bits(16).toInt(),
                            minMastering0001Nits = r.bits(16).toInt(),
                            maxCll = r.bits(16).toInt(),
                            maxFall = r.bits(16).toInt()
                        )
                    }
                    else -> r.skip((length * 8L).toInt())
                }
            }
            // Ensure no stray CM v4.0 block is accidentally triggered
            if (r.remaining() + 40 >= 56) return null
        }
        return if (r.failed) null else RpuDmInspection(profile, l1MinPq, l1MaxPq, l1AvgPq, l2Blocks, l6Block)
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

    /**
     * Rewrites any in-band UNSPEC62 RPU NAL inside a length-delimited HEVC sample
     * using [rewriteExistingRpuWithVs10]. Returns `true` when at least one RPU was
     * rewritten into [out]; returns `false` (leaving [out] untouched) if no RPU was
     * modified.
     */
    fun rewriteInBandRpuLengthDelimited(
        sample: ByteArray,
        sampleLen: Int,
        nalLengthFieldLength: Int,
        preset: Vs10Preset,
        out: ExposedByteArrayOutputStream
    ): Boolean = rewriteInBandRpuLengthDelimited(
        sample = sample,
        sampleLen = sampleLen,
        nalLengthFieldLength = nalLengthFieldLength,
        trim = Vs10TrimParams.fromPreset(preset),
        out = out
    )

    fun rewriteInBandRpuLengthDelimited(
        sample: ByteArray,
        sampleLen: Int,
        nalLengthFieldLength: Int,
        trim: Vs10TrimParams,
        out: ExposedByteArrayOutputStream
    ): Boolean {
        if (nalLengthFieldLength !in 1..4) return false
        var offset = 0
        var changed = false
        while (offset + nalLengthFieldLength <= sampleLen) {
            var nalSize = 0
            for (i in 0 until nalLengthFieldLength) {
                nalSize = (nalSize shl 8) or (sample[offset + i].toInt() and 0xFF)
            }
            val nalStart = offset + nalLengthFieldLength
            if (nalSize < 0 || nalStart + nalSize > sampleLen) return false
            val nalType = if (nalSize >= 2) ((sample[nalStart].toInt() ushr 1) and 0x3F) else -1
            if (nalType == 62) {
                val rewritten = rewriteExistingRpuWithVs10(sample, nalStart, nalSize, trim)
                if (rewritten != null) {
                    if (!changed) {
                        changed = true
                        out.reset()
                        out.write(sample, 0, offset)
                    }
                    writeBeLength(out, rewritten.size, nalLengthFieldLength)
                    out.write(rewritten, 0, rewritten.size)
                    offset = nalStart + nalSize
                    continue
                }
            }
            if (changed) {
                out.write(sample, offset, nalLengthFieldLength + nalSize)
            }
            offset = nalStart + nalSize
        }
        return changed && offset == sampleLen
    }

    /**
     * Rewrites any in-band UNSPEC62 RPU NAL inside an Annex-B HEVC sample using
     * [rewriteExistingRpuWithVs10]. Returns `true` when rewritten into [out].
     */
    fun rewriteInBandRpuAnnexB(
        sample: ByteArray,
        sampleLen: Int,
        preset: Vs10Preset,
        out: ExposedByteArrayOutputStream
    ): Boolean = rewriteInBandRpuAnnexB(
        sample = sample,
        sampleLen = sampleLen,
        trim = Vs10TrimParams.fromPreset(preset),
        out = out
    )

    fun rewriteInBandRpuAnnexB(
        sample: ByteArray,
        sampleLen: Int,
        trim: Vs10TrimParams,
        out: ExposedByteArrayOutputStream
    ): Boolean {
        var scan = 0
        var changed = false
        while (scan < sampleLen) {
            val sc = findStartCode(sample, scan, sampleLen)
            if (sc < 0) {
                if (changed) out.write(sample, scan, sampleLen - scan)
                break
            }
            val scLen = if (sc + 3 < sampleLen && sample[sc + 2].toInt() == 0 && sample[sc + 3].toInt() == 1) 4 else 3
            val nalStart = sc + scLen
            val nextSc = findStartCode(sample, nalStart + 2, sampleLen)
            val nalEnd = if (nextSc < 0) sampleLen else nextSc
            val nalSize = nalEnd - nalStart
            val nalType = if (nalSize >= 2) ((sample[nalStart].toInt() ushr 1) and 0x3F) else -1
            if (nalType == 62) {
                val rewritten = rewriteExistingRpuWithVs10(sample, nalStart, nalSize, trim)
                if (rewritten != null) {
                    if (!changed) {
                        changed = true
                        out.reset()
                        out.write(sample, 0, sc)
                    }
                    out.write(sample, sc, scLen)
                    out.write(rewritten, 0, rewritten.size)
                    scan = nalEnd
                    continue
                }
            }
            if (changed) {
                out.write(sample, scan, nalEnd - scan)
            }
            scan = nalEnd
        }
        return changed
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

    private fun writeLevel2Block(bw: BitWriter, targetMaxPq: Int, trim: Vs10TrimParams) {
        // Level 2 block = 11 bytes (88 bits):
        // target_max_pq(12) + slope(12) + offset(12) + power(12) + chroma(12) + sat(12) + ms_weight(13) + pad(3)
        bw.writeUe(11)
        bw.writeBits(2, 8)
        bw.writeBits(targetMaxPq.coerceIn(0, 4095), 12)
        bw.writeBits(trim.trimSlope.coerceIn(0, 4095), 12)
        bw.writeBits(trim.trimOffset.coerceIn(0, 4095), 12)
        bw.writeBits(trim.trimPower.coerceIn(0, 4095), 12)
        bw.writeBits(trim.trimChromaWeight.coerceIn(0, 4095), 12)
        bw.writeBits(trim.trimSaturationGain.coerceIn(0, 4095), 12)
        bw.writeSignedBits(trim.msWeight.coerceIn(-1, 4095), 13)
        bw.writeBits(0, 3)
    }

    private fun finalizeUnSpec62Nal(bw: BitWriter): ByteArray {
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

        val escaped = escapeRbsp(unescaped)
        val nal = ByteArray(2 + escaped.size)
        nal[0] = NAL_HEADER_BYTE0.toByte()
        nal[1] = NAL_HEADER_BYTE1.toByte()
        System.arraycopy(escaped, 0, nal, 2, escaped.size)
        return nal
    }

    private fun rpuStartOffset(d: ByteArray, o: Int, len: Int): Int {
        if (len < 5) return -1
        val b0 = d[o].toInt() and 0xFF
        val b1 = d[o + 1].toInt() and 0xFF
        val b2 = d[o + 2].toInt() and 0xFF
        val b3 = d[o + 3].toInt() and 0xFF
        val b4 = d[o + 4].toInt() and 0xFF
        if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1 && b4 == 25) return 4
        if (b0 == 0 && b1 == 0 && b2 == 1 && b3 == 25 && b4 == 8) return 3
        if ((b0 == 0 || b0 == 124) && b1 == 1 && b2 == 25 && b3 == 8 && b4 == 9) return 2
        if (b0 == 1 && b1 == 25 && b2 == 8 && b3 == 9) return 1
        if (b0 == 25 && b1 == 8 && b2 == 9) return 0
        return -1
    }

    private fun readBitsAt(data: ByteArray, bitPos: Int, count: Int): Int {
        var v = 0
        for (i in 0 until count) {
            val p = bitPos + i
            val bit = (data[p ushr 3].toInt() ushr (7 - (p and 7))) and 1
            v = (v shl 1) or bit
        }
        return v
    }

    private fun writeBeLength(out: ByteArrayOutputStream, value: Int, lengthBytes: Int) {
        for (shift in (lengthBytes - 1) downTo 0) {
            out.write((value ushr (shift * 8)) and 0xFF)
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
        private val out = ByteArrayOutputStream(128)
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

        fun copyBitsFrom(src: ByteArray, startBit: Int, count: Int) {
            for (i in 0 until count) {
                val p = startBit + i
                val bit = (src[p ushr 3].toInt() ushr (7 - (p and 7))) and 1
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

        fun position(): Int = pos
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
