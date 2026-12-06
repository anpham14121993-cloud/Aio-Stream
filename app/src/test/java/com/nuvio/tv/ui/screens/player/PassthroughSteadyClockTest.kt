package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PassthroughSteadyClockTest {

    @Test
    fun `healthy smooth clock never engages auto steady clock`() {
        var nowUs = 1_000_000L
        val clock = PassthroughSteadyClock(nowUsProvider = { nowUs })
        clock.onPlay()
        clock.onBufferAccepted(5_000_000L)

        var posUs = 0L
        repeat(20) {
            val out = clock.smoothPositionUs(posUs, 1f)
            assertEquals(posUs, out)
            nowUs += 160_000L
            posUs += 160_000L
        }
        assertFalse(clock.engaged)
    }

    @Test
    fun `stalled MediaTek SPDIF head auto-engages within half a second and advances smoothly`() {
        var nowUs = 1_000_000L
        val clock = PassthroughSteadyClock(nowUsProvider = { nowUs })
        clock.onPlay()
        clock.onBufferAccepted(10_000_000L)

        // Simulate MediaTek MT9669 SPDIF AudioTrack head stuck at 0 while audio plays.
        clock.smoothPositionUs(0L, 1f)
        repeat(3) {
            nowUs += 160_000L
            clock.smoothPositionUs(0L, 1f)
        }
        assertTrue(clock.engaged)

        val anchorOut = clock.smoothPositionUs(0L, 1f)
        nowUs += 40_000L
        val nextOut = clock.smoothPositionUs(0L, 1f)
        assertEquals(anchorOut + 40_000L, nextOut)
    }

    @Test
    fun `forced mode engages immediately and absorbs 500ms staircase jumps without freezing video`() {
        var nowUs = 1_000_000L
        val clock = PassthroughSteadyClock(nowUsProvider = { nowUs })
        clock.forceEnabled = true
        clock.onPlay()
        clock.onBufferAccepted(10_000_000L)

        assertEquals(100_000L, clock.smoothPositionUs(100_000L, 1f))
        assertTrue(clock.engaged)

        // 500ms staircase: raw sink position stays frozen at 100ms, then jumps to 600ms.
        var lastOut = 100_000L
        for (step in 1..25) {
            nowUs += 20_000L
            val rawPos = if (step < 25) 100_000L else 600_000L
            val out = clock.smoothPositionUs(rawPos, 1f)
            assertTrue("Expected monotonic advance at step=$step: $out vs $lastOut", out >= lastOut + 15_000L)
            assertTrue("Expected smooth advance without jump at step=$step: $out vs $lastOut", out <= lastOut + 25_000L)
            lastOut = out
        }
    }

    @Test
    fun `steady clock caps lead above last written PTS and resets cleanly on flush`() {
        var nowUs = 0L
        val clock = PassthroughSteadyClock(nowUsProvider = { nowUs })
        clock.forceEnabled = true
        clock.onPlay()
        clock.onBufferAccepted(200_000L)

        assertEquals(0L, clock.smoothPositionUs(0L, 1f))
        nowUs = 2_000_000L // 2s elapsed, but audio stopped arriving at 200ms
        assertEquals(200_000L + PassthroughSteadyClock.WRITTEN_LEAD_CAP_US, clock.smoothPositionUs(0L, 1f))

        // Seek / flush re-anchors cleanly at new seek PTS
        clock.onTimelineReset()
        clock.onBufferAccepted(60_000_000L)
        nowUs = 3_000_000L
        assertEquals(60_000_000L, clock.smoothPositionUs(60_000_000L, 1f))
    }
}
