package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.Vs10Preset
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Temporal asymmetrical EMA smoother + hard scene-cut detector for HDR10+ ST 2094-40
 * dynamic luminance -> Dolby Vision Profile 8.1 RPU synthesis.
 *
 * Applies key open HDR Dynamic Tone Mapping (DTM) temporal principles at zero GPU cost:
 * - **Fast upward attack** (`TAU_RISE_SEC = 0.25 s`) when brightness increases so sunlit
 *   highlights never clip.
 * - **Slow downward decay** (`TAU_FALL_SEC = 2.0 s`) when brightness drops so brief
 *   flashes/strobes or B-frame jitter never pump or breathe in dark scenes.
 * - **Hard scene-cut snap**: detects shot cuts via log-luminance deltas and snaps to
 *   the new scene's peak/average on frame 0 without transition lag.
 * - **Seek & decode-order B-frame resilience**: resets state on `|dt| > 2 s` seeks while
 *   advancing smoothly across out-of-order B-frames.
 * - **PQ12 hysteresis RPU cache**: avoids per-frame RPU allocation on steady shots by
 *   reusing the last Profile 8.1 NAL while luminance stays within [HYSTERESIS_PQ12_DELTA].
 */
internal class Hdr10PlusVs10RpuSmoother(
    private val preset: Vs10Preset = Vs10Preset.VS10_PUNCH,
    hdrStaticInfo: ByteArray? = null,
    private val liveConfig: Vs10LiveConfig? = null
) {
    constructor(
        liveConfig: Vs10LiveConfig,
        hdrStaticInfo: ByteArray? = null
    ) : this(
        preset = liveConfig.current.preset,
        hdrStaticInfo = hdrStaticInfo,
        liveConfig = liveConfig
    )

    private var staticInfo: ByteArray? = hdrStaticInfo?.copyOf()
    private var smoothPeakNits: Double = Double.NaN
    private var smoothAvgNits: Double = Double.NaN
    private var lastTimeUs: Long = TIME_UNSET
    private var lastBuiltPeakPq: Int = -1
    private var lastBuiltAvgPq: Int = -1
    private var lastBuiltTrim: Hdr10ToDv81RpuGenerator.Vs10TrimParams? = null
    private var cachedRpuNal: ByteArray? = null

    fun reset(hdrStaticInfo: ByteArray? = this.staticInfo) {
        staticInfo = hdrStaticInfo?.copyOf()
        smoothPeakNits = Double.NaN
        smoothAvgNits = Double.NaN
        lastTimeUs = TIME_UNSET
        lastBuiltPeakPq = -1
        lastBuiltAvgPq = -1
        lastBuiltTrim = null
        cachedRpuNal = null
    }

    /**
     * Updates container/in-band SEI static metadata while preserving temporal EMA continuity.
     * Clears [lastBuiltTrim] so the next emitted RPU sets `scene_refresh_flag = 1`.
     */
    fun updateStaticInfo(hdrStaticInfo: ByteArray?) {
        if (!staticInfo.contentEquals(hdrStaticInfo)) {
            staticInfo = hdrStaticInfo?.copyOf()
            cachedRpuNal = null
            lastBuiltTrim = null
        }
    }

    /**
     * Smooths [lum] at media timestamp [timeUs] (microseconds, or [Long.MIN_VALUE] if unset)
     * and returns a verified Profile 8.1 UNSPEC62 NAL (or [fallbackStaticRpu] if verification fails).
     */
    fun resolve(
        lum: Hdr10PlusSeiParser.FrameLuminance,
        timeUs: Long,
        fallbackStaticRpu: ByteArray
    ): ByteArray {
        val rawPeak = lum.peakNits.coerceIn(MIN_PEAK_NITS, MAX_PEAK_NITS)
        val rawAvg = lum.avgNits.coerceIn(MIN_AVG_NITS, rawPeak)

        val prevTimeUs = lastTimeUs
        val hasValidTime = timeUs != TIME_UNSET
        val isSeekDiscontinuity = hasValidTime && prevTimeUs != TIME_UNSET &&
            abs(timeUs - prevTimeUs) > SEEK_DISCONTINUITY_US

        if (smoothPeakNits.isNaN() || smoothAvgNits.isNaN() || isSeekDiscontinuity) {
            smoothPeakNits = rawPeak
            smoothAvgNits = rawAvg
            cachedRpuNal = null
        } else {
            val dtUs = if (hasValidTime && prevTimeUs != TIME_UNSET) timeUs - prevTimeUs else 0L
            val isBackwardBFrame =
                hasValidTime && prevTimeUs != TIME_UNSET && dtUs < -BFRAME_REORDER_TOLERANCE_US
            val dtSec = when {
                !hasValidTime || prevTimeUs == TIME_UNSET || dtUs <= 0L -> NOMINAL_FRAME_STEP_SEC
                else -> (dtUs / 1_000_000.0).coerceIn(MIN_DT_SEC, MAX_DT_SEC)
            }

            if (!isBackwardBFrame && isHardSceneCut(rawPeak, rawAvg, smoothPeakNits, smoothAvgNits)) {
                smoothPeakNits = rawPeak
                smoothAvgNits = rawAvg
                cachedRpuNal = null
            } else {
                val tauPeak = if (rawPeak >= smoothPeakNits) TAU_RISE_SEC else TAU_FALL_SEC
                val alphaPeak = 1.0 - exp(-dtSec / tauPeak)
                smoothPeakNits += (rawPeak - smoothPeakNits) * alphaPeak

                val tauAvg = if (rawAvg >= smoothAvgNits) TAU_RISE_SEC else TAU_FALL_SEC
                val alphaAvg = 1.0 - exp(-dtSec / tauAvg)
                smoothAvgNits += (rawAvg - smoothAvgNits) * alphaAvg
            }
        }

        if (hasValidTime && (prevTimeUs == TIME_UNSET || isSeekDiscontinuity || timeUs >= prevTimeUs)) {
            lastTimeUs = timeUs
        }

        val snapshot = liveConfig?.current
        val effectiveTrim = when {
            snapshot == null -> Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromPreset(preset)
            !snapshot.applyHdr10Plus -> Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
            else -> snapshot.trim
        }

        val unclampedPeakPq = Hdr10ToDv81RpuGenerator.nitsToPq12(smoothPeakNits)
        val unclampedAvgPq = Hdr10ToDv81RpuGenerator.nitsToPq12(smoothAvgNits)
        val cached = cachedRpuNal
        if (cached != null &&
            effectiveTrim == lastBuiltTrim &&
            abs(unclampedPeakPq - lastBuiltPeakPq) < HYSTERESIS_PQ12_DELTA &&
            abs(unclampedAvgPq - lastBuiltAvgPq) < HYSTERESIS_PQ12_DELTA
        ) {
            return cached
        }

        val trimChanged = lastBuiltTrim == null || effectiveTrim != lastBuiltTrim
        val built = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = staticInfo,
            trim = effectiveTrim,
            dynamicPeakNits = smoothPeakNits,
            dynamicAvgNits = smoothAvgNits,
            sceneRefresh = trimChanged
        )
        if (Hdr10ToDv81RpuGenerator.verifyRpuProfile(built) != 8) {
            return fallbackStaticRpu
        }
        lastBuiltPeakPq = unclampedPeakPq
        lastBuiltAvgPq = unclampedAvgPq
        lastBuiltTrim = effectiveTrim
        cachedRpuNal = built
        return built
    }

    internal fun currentSmoothedPeakNits(): Double = smoothPeakNits
    internal fun currentSmoothedAvgNits(): Double = smoothAvgNits

    private fun isHardSceneCut(
        rawPeak: Double,
        rawAvg: Double,
        curPeak: Double,
        curAvg: Double
    ): Boolean {
        val avgLogRatio = abs(ln(rawAvg / curAvg.coerceAtLeast(MIN_AVG_NITS)))
        if (avgLogRatio >= 0.75 && abs(rawAvg - curAvg) >= 12.0) {
            return true
        }
        val peakLogRatio = abs(ln(rawPeak / curPeak.coerceAtLeast(MIN_PEAK_NITS)))
        return peakLogRatio >= 0.85 && avgLogRatio >= 0.45 && abs(rawPeak - curPeak) >= 80.0
    }

    companion object {
        private const val TIME_UNSET = Long.MIN_VALUE
        private const val SEEK_DISCONTINUITY_US = 2_000_000L
        private const val BFRAME_REORDER_TOLERANCE_US = 100_000L
        private const val TAU_RISE_SEC = 0.25
        private const val TAU_FALL_SEC = 2.0
        private const val NOMINAL_FRAME_STEP_SEC = 1.0 / 24.0
        private const val MIN_DT_SEC = 0.005
        private const val MAX_DT_SEC = 0.5
        private const val MIN_PEAK_NITS = 50.0
        private const val MAX_PEAK_NITS = 10_000.0
        private const val MIN_AVG_NITS = 1.0
        private const val HYSTERESIS_PQ12_DELTA = 6
    }
}
