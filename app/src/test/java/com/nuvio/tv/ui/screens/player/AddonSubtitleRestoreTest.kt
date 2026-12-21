package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonSubtitleRestoreTest {
    @Test
    fun `a restored subtitle drawn on top of the video shows while the film plays`() {
        assertTrue(addonSubtitleAttachIsSeamless(preAttached = false, drawnOnTop = true, playing = true))
    }

    @Test
    fun `a restored subtitle that needs a reload waits for a pause`() {
        assertFalse(addonSubtitleAttachIsSeamless(preAttached = false, drawnOnTop = false, playing = true))
        assertTrue(addonSubtitleAttachIsSeamless(preAttached = false, drawnOnTop = false, playing = false))
    }

    @Test
    fun `pre-attached subtitles always show at once`() {
        assertTrue(addonSubtitleAttachIsSeamless(preAttached = true, drawnOnTop = false, playing = true))
    }
}
