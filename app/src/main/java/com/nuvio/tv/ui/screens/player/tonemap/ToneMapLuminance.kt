package com.nuvio.tv.ui.screens.player.tonemap

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10

/**
 * Parsed CTA-861.3 static HDR10 mastering & content light metadata from [androidx.media3.common.ColorInfo.hdrStaticInfo].
 */
internal data class HdrStaticMetadata(
    val maxMasteringLuminanceNits: Float? = null,
    val maxCllNits: Int? = null,
    val maxFallNits: Int? = null
)

/**
 * Direct Kotlin port of Kodi 21.2-Omega's `CToneMappers::GetLuminanceValue` (`ToneMappers.cpp`)
 * and Reinhard parameter calculation (`YUV2RGBShaderGLES.cpp` / `WinVideoFilter.cpp`).
 */
internal object ToneMapLuminance {

    const val DEFAULT_LUMINANCE_NITS = 400.0f
    const val DEFAULT_REINHARD_PARAM = 0.72f // log10(100) / log10(600)

    /**
     * Parses a 25-byte CTA-861.3 static HDR10 info blob (same wire layout as Android `KEY_HDR_STATIC_INFO`
     * and Media3 `ColorInfo.hdrStaticInfo`).
     *
     * Layout (little-endian):
     * - byte 0: static metadata descriptor id (0)
     * - bytes 1..16: display primaries & white point (8 * uint16)
     * - bytes 17..18: max display mastering luminance (uint16, cd/m^2)
     * - bytes 19..20: min display mastering luminance (uint16, 0.0001 cd/m^2)
     * - bytes 21..22: MaxCLL (uint16, cd/m^2)
     * - bytes 23..24: MaxFALL (uint16, cd/m^2)
     */
    fun parseCta861StaticInfo(hdrStaticInfo: ByteArray?): HdrStaticMetadata {
        if (hdrStaticInfo == null || hdrStaticInfo.size < 25) return HdrStaticMetadata()
        val buf = ByteBuffer.wrap(hdrStaticInfo).order(ByteOrder.LITTLE_ENDIAN)
        val maxMaster = buf.getShort(17).toInt() and 0xFFFF
        val maxCll = buf.getShort(21).toInt() and 0xFFFF
        val maxFall = buf.getShort(23).toInt() and 0xFFFF
        return HdrStaticMetadata(
            maxMasteringLuminanceNits = maxMaster.takeIf { it > 0 }?.toFloat(),
            maxCllNits = maxCll.takeIf { it > 0 },
            maxFallNits = maxFall.takeIf { it > 0 }
        )
    }

    /**
     * Exact port of Kodi `CToneMappers::GetLuminanceValue()`:
     * - Default: 400 nits when metadata is missing/invalid.
     * - When MaxCLL is present: sorts `(maxMaster, MaxCLL)` as `(lum1 <= lum2)` and computes
     *   `0.5 * lum1 + 0.2 * lum2 + 0.3 * MaxFALL`.
     * - Otherwise when only display mastering luminance is present: returns `maxMaster`.
     */
    fun computeReferenceLuminance(meta: HdrStaticMetadata): Float {
        val maxMaster = meta.maxMasteringLuminanceNits?.takeIf { it > 0f } ?: DEFAULT_LUMINANCE_NITS
        val maxCll = meta.maxCllNits?.takeIf { it > 0 }
        if (maxCll != null) {
            val cllF = maxCll.toFloat()
            val lum1: Float
            val lum2: Float
            if (cllF >= maxMaster) {
                lum1 = maxMaster
                lum2 = cllF
            } else {
                lum1 = cllF
                lum2 = maxMaster
            }
            val lum3 = (meta.maxFallNits ?: 0).toFloat()
            return (lum1 * 0.5f + lum2 * 0.2f + lum3 * 0.3f).coerceAtLeast(100f)
        }
        return if (meta.maxMasteringLuminanceNits != null && meta.maxMasteringLuminanceNits > 0f) {
            meta.maxMasteringLuminanceNits
        } else {
            DEFAULT_LUMINANCE_NITS
        }
    }

    /**
     * Exact port of Kodi Reinhard white-point parameter `log10(100) / log10(peak) * userParam`,
     * sanitized to `[0.1, 5.0]` before multiplying by [userParam].
     */
    fun reinhardParam(meta: HdrStaticMetadata, userParam: Float): Float {
        val sourcePeak = meta.maxCllNits?.takeIf { it > 1 }?.toDouble()
            ?: meta.maxMasteringLuminanceNits?.takeIf { it > 1f }?.toDouble()
        var param = if (sourcePeak != null) {
            (log10(100.0) / log10(sourcePeak)).toFloat()
        } else {
            DEFAULT_REINHARD_PARAM
        }
        if (param.isNaN() || param.isInfinite() || param < 0.1f || param > 5.0f) {
            param = DEFAULT_REINHARD_PARAM
        }
        return (param * userParam.coerceIn(0.5f, 2.0f)).coerceIn(0.05f, 10.0f)
    }

    /**
     * Computes an even 1080p-bounded target height for GPU VideoEffects on 4K HDR streams
     * (4x less GPU memory bandwidth on Mali-G52 / TV Box GPUs, hardware-upscaled back to 4K by HWC).
     * Returns null when the input is already <= 1920x1080.
     */
    fun fast1080pTargetHeight(width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0) return null
        if (width <= 1920 && height <= 1080) return null
        val byWidth = (height.toLong() * 1920L / width.toLong()).toInt()
        val target = minOf(1080, byWidth).coerceAtLeast(360)
        return target and 1.inv()
    }
}
