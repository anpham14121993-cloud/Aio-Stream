package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset

/**
 * Immutable snapshot of VS10 runtime settings read on every frame by the extractor /
 * RPU transformer threads without blocking.
 */
internal data class Vs10RuntimeSnapshot(
    val mode: Vs10Mode,
    val preset: Vs10Preset,
    val trim: Hdr10ToDv81RpuGenerator.Vs10TrimParams,
    val applyHdr10: Boolean = true,
    val applyHdr10Plus: Boolean = true
) {
    val hdr10OrPlusActive: Boolean
        get() = mode != Vs10Mode.OFF && (applyHdr10 || applyHdr10Plus)

    val nativeDvActive: Boolean
        get() = mode == Vs10Mode.HDR_AND_DV

    companion object {
        fun from(
            mode: Vs10Mode,
            preset: Vs10Preset,
            applyHdr10: Boolean = true,
            applyHdr10Plus: Boolean = true,
            custom: Vs10CustomValues = Vs10CustomValues()
        ): Vs10RuntimeSnapshot = Vs10RuntimeSnapshot(
            mode = mode,
            preset = preset,
            trim = Hdr10ToDv81RpuGenerator.Vs10TrimParams.resolve(preset, custom),
            applyHdr10 = applyHdr10,
            applyHdr10Plus = applyHdr10Plus
        )
    }
}

/**
 * Thread-safe live configuration holder so UI / OSD sliders can update VS10 Level 1/2 trims
 * on the very next video frame with zero player re-initialization.
 */
internal class Vs10LiveConfig(initial: Vs10RuntimeSnapshot) {
    @Volatile
    var current: Vs10RuntimeSnapshot = initial
        private set

    fun update(snapshot: Vs10RuntimeSnapshot) {
        current = snapshot
    }
}

/**
 * Shared zero-allocation static HDR10 -> DV 8.1 RPU cache that immediately rebuilds once
 * whenever the user changes VS10 preset / custom parameters from the player OSD.
 */
internal class Hdr10StaticVs10RpuCache(
    private val liveConfig: Vs10LiveConfig
) {
    private var staticInfo: ByteArray? = null
    private var lastEffectiveTrim: Hdr10ToDv81RpuGenerator.Vs10TrimParams? = null
    private var cachedRpuNal: ByteArray? = null

    fun reset(hdrStaticInfo: ByteArray?, initialVerifiedNal: ByteArray?) {
        staticInfo = hdrStaticInfo?.copyOf()
        val snap = liveConfig.current
        lastEffectiveTrim = if (snap.applyHdr10) snap.trim else Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
        cachedRpuNal = initialVerifiedNal
    }

    /** Updates container/in-band SEI static metadata and invalidates the cached RPU on change. */
    fun updateStaticInfo(hdrStaticInfo: ByteArray?) {
        if (!staticInfo.contentEquals(hdrStaticInfo)) {
            staticInfo = hdrStaticInfo?.copyOf()
            cachedRpuNal = null
        }
    }

    fun resolve(fallbackStaticRpu: ByteArray): ByteArray {
        val snap = liveConfig.current
        val effectiveTrim = if (snap.applyHdr10) {
            snap.trim
        } else {
            Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
        }
        val cached = cachedRpuNal
        if (cached != null && effectiveTrim == lastEffectiveTrim) {
            return cached
        }
        val built = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = staticInfo,
            trim = effectiveTrim
        )
        if (Hdr10ToDv81RpuGenerator.verifyRpuProfile(built) != 8) {
            return fallbackStaticRpu
        }
        lastEffectiveTrim = effectiveTrim
        cachedRpuNal = built
        return built
    }
}
