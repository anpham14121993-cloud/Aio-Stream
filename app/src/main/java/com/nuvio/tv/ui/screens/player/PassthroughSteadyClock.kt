package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioSink
import kotlin.math.abs

/**
 * Smooths ExoPlayer's passthrough audio clock when an Android TV / projector SPDIF HAL
 * (notably MediaTek MT9669/MT9617 devices such as Formovie T1 over Optical) reports
 * `AudioTrack.getPlaybackHeadPosition()` in coarse staircase jumps or stalls at zero
 * while the AC-3/DTS bitstream itself plays smoothly to the speakers.
 *
 * Without smoothing, a stalled audio head freezes ExoPlayer's `MediaClock` (freezing video),
 * and the subsequent jump causes video to burst forward repeatedly.
 *
 * Behavior:
 * - When [forceEnabled] is true, engages immediately on the first valid playing position.
 * - Otherwise auto-engages within ~1.2 s if the raw sink position repeatedly stalls
 *   (`posDelta <= 25 ms` over `>= 150 ms` of wall time while audio is flowing) or jumps
 *   (`|posDelta - expectedWall| >= 80 ms`).
 * - Once engaged, advances strictly monotonically from wall time with a gentle 1% PLL
 *   tracking healthy moving head samples so long movies stay lip-synced without ever
 *   reproducing staircase jumps or zero-head stalls.
 */
internal class PassthroughSteadyClock(
    private val nowUsProvider: () -> Long = { android.os.SystemClock.elapsedRealtimeNanos() / 1_000L },
    private val onEngaged: ((String) -> Unit)? = null
) {
    @Volatile
    var forceEnabled: Boolean = false

    @Volatile
    var engaged: Boolean = false
        private set

    private var playing: Boolean = false
    private var hasReceivedAudio: Boolean = false
    private var lastWrittenPtsUs: Long = C.TIME_UNSET

    // Auto-detect state
    private var watchWallUs: Long = C.TIME_UNSET
    private var watchPosUs: Long = C.TIME_UNSET
    private val recentBad = ArrayDeque<Boolean>()

    // Engaged steady-clock state
    private var anchorWallUs: Long = C.TIME_UNSET
    private var anchorPosUs: Long = C.TIME_UNSET
    private var lastOutputUs: Long = C.TIME_UNSET
    private var lastPllWallUs: Long = C.TIME_UNSET
    private var lastRawPosUs: Long = C.TIME_UNSET
    private var rawPosStuckSinceUs: Long = C.TIME_UNSET

    fun onPlay() {
        if (playing) return
        playing = true
        resetTimelineAnchors()
    }

    fun onPause() {
        playing = false
        resetTimelineAnchors()
    }

    fun onBufferAccepted(lastFramePtsUs: Long) {
        hasReceivedAudio = true
        if (lastFramePtsUs != C.TIME_UNSET) {
            if (lastWrittenPtsUs == C.TIME_UNSET || lastFramePtsUs > lastWrittenPtsUs) {
                lastWrittenPtsUs = lastFramePtsUs
            }
        }
    }

    fun onTimelineReset() {
        hasReceivedAudio = false
        lastWrittenPtsUs = C.TIME_UNSET
        resetTimelineAnchors()
    }

    fun onTrackChanged() {
        engaged = false
        recentBad.clear()
        onTimelineReset()
    }

    fun onReset() {
        playing = false
        onTrackChanged()
    }

    fun smoothPositionUs(rawSinkPosUs: Long, playbackSpeed: Float): Long {
        if (rawSinkPosUs == C.TIME_UNSET || rawSinkPosUs == AudioSink.CURRENT_POSITION_NOT_SET) {
            return rawSinkPosUs
        }
        val speed = if (playbackSpeed > 0f) playbackSpeed else 1f
        val nowUs = nowUsProvider()

        if (!playing) {
            lastOutputUs = rawSinkPosUs
            return rawSinkPosUs
        }

        if (!engaged) {
            if (forceEnabled) {
                engaged = true
                anchor(nowUs, rawSinkPosUs)
                onEngaged?.invoke("reason=forced posUs=$rawSinkPosUs")
                return rawSinkPosUs
            }
            observeForAutoEngage(nowUs, rawSinkPosUs, speed)
            if (!engaged) {
                return rawSinkPosUs
            }
            anchor(nowUs, rawSinkPosUs)
            return rawSinkPosUs
        }

        if (anchorWallUs == C.TIME_UNSET) {
            anchor(nowUs, rawSinkPosUs)
            return rawSinkPosUs
        }

        val elapsedUs = (nowUs - anchorWallUs).coerceAtLeast(0L)
        var predictedUs = anchorPosUs + (elapsedUs * speed.toDouble()).toLong()

        // Track whether the underlying hardware head is actually moving or completely frozen.
        if (lastRawPosUs == C.TIME_UNSET || rawSinkPosUs != lastRawPosUs) {
            lastRawPosUs = rawSinkPosUs
            rawPosStuckSinceUs = nowUs
        }
        val rawMoving = nowUs - rawPosStuckSinceUs < RAW_STUCK_THRESHOLD_US

        // Gentle PLL: when the hardware head is moving and reasonably close to our wall-clock
        // prediction, nudge the anchor by 1% every 200ms (max ±3ms) to prevent long-term drift
        // while absorbing coarse MediaTek/SPDIF staircase jumps completely.
        if (rawMoving && nowUs - lastPllWallUs >= PLL_INTERVAL_US) {
            lastPllWallUs = nowUs
            val errorUs = rawSinkPosUs - predictedUs
            if (abs(errorUs) in PLL_DEADBAND_US..PLL_MAX_ERROR_US) {
                val nudgeUs = (errorUs / 100L).coerceIn(-PLL_MAX_NUDGE_US, PLL_MAX_NUDGE_US)
                anchorPosUs += nudgeUs
                predictedUs += nudgeUs
            }
        }

        // Prevent clock from running away indefinitely if network stalls before ExoPlayer pauses.
        val writtenCap = lastWrittenPtsUs
        if (writtenCap != C.TIME_UNSET && predictedUs > writtenCap + WRITTEN_LEAD_CAP_US) {
            predictedUs = writtenCap + WRITTEN_LEAD_CAP_US
            anchor(nowUs, predictedUs)
        }

        val monotonicUs = if (lastOutputUs != C.TIME_UNSET) {
            maxOf(lastOutputUs, predictedUs)
        } else {
            predictedUs
        }
        lastOutputUs = monotonicUs
        return monotonicUs
    }

    private fun observeForAutoEngage(nowUs: Long, rawPosUs: Long, speed: Float) {
        if (!hasReceivedAudio) return
        if (watchWallUs == C.TIME_UNSET) {
            watchWallUs = nowUs
            watchPosUs = rawPosUs
            return
        }
        val wallDeltaUs = nowUs - watchWallUs
        if (wallDeltaUs < WATCH_INTERVAL_US) return

        val posDeltaUs = rawPosUs - watchPosUs
        watchWallUs = nowUs
        watchPosUs = rawPosUs

        // Ignore huge gaps (e.g. debugger pause or seek race).
        if (wallDeltaUs > MAX_WATCH_GAP_US) return

        val expectedUs = (wallDeltaUs * speed.toDouble()).toLong()
        val driftUs = abs(posDeltaUs - expectedUs)
        val stalled = posDeltaUs <= STALL_POS_DELTA_US && expectedUs >= WATCH_INTERVAL_US
        val jumpy = driftUs >= JUMP_DRIFT_US && driftUs <= MAX_PLAUSIBLE_DRIFT_US
        val bad = stalled || jumpy

        recentBad.addLast(bad)
        while (recentBad.size > WATCH_WINDOW_SIZE) recentBad.removeFirst()

        if (recentBad.count { it } >= BAD_INTERVALS_TO_ENGAGE) {
            engaged = true
            onEngaged?.invoke(
                "reason=auto stalled=$stalled jumpy=$jumpy wallDeltaUs=$wallDeltaUs " +
                    "posDeltaUs=$posDeltaUs driftUs=$driftUs"
            )
        }
    }

    private fun anchor(nowUs: Long, posUs: Long) {
        anchorWallUs = nowUs
        anchorPosUs = posUs
        lastOutputUs = posUs
        lastPllWallUs = nowUs
        lastRawPosUs = posUs
        rawPosStuckSinceUs = nowUs
    }

    private fun resetTimelineAnchors() {
        watchWallUs = C.TIME_UNSET
        watchPosUs = C.TIME_UNSET
        anchorWallUs = C.TIME_UNSET
        anchorPosUs = C.TIME_UNSET
        lastOutputUs = C.TIME_UNSET
        lastPllWallUs = C.TIME_UNSET
        lastRawPosUs = C.TIME_UNSET
        rawPosStuckSinceUs = C.TIME_UNSET
    }

    companion object {
        const val WATCH_INTERVAL_US = 150_000L
        const val MAX_WATCH_GAP_US = 1_500_000L
        const val STALL_POS_DELTA_US = 25_000L
        const val JUMP_DRIFT_US = 80_000L
        const val MAX_PLAUSIBLE_DRIFT_US = 2_000_000L
        const val WATCH_WINDOW_SIZE = 5
        const val BAD_INTERVALS_TO_ENGAGE = 3
        const val PLL_INTERVAL_US = 200_000L
        const val PLL_DEADBAND_US = 15_000L
        const val PLL_MAX_ERROR_US = 1_000_000L
        const val PLL_MAX_NUDGE_US = 3_000L
        const val RAW_STUCK_THRESHOLD_US = 600_000L
        const val WRITTEN_LEAD_CAP_US = 300_000L
    }
}
