package com.nuvio.tv.ui.screens.player

import androidx.media3.ui.CaptionStyleCompat
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.domain.model.SubtitleFont
import org.junit.Assert.*
import org.junit.Test

class SubtitleEdgePresentationTest {
    @Test fun `Media3 draws the outline pass for any outline and its drop shadow for a shadow alone`() {
        assertEquals(CaptionStyleCompat.EDGE_TYPE_NONE, exoSubtitleEdges(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.NONE)).edgeType)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_OUTLINE, exoSubtitleEdges(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE)).edgeType)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, exoSubtitleEdges(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW)).edgeType)
    }
    @Test fun `Media3 with a background draws the box and leaves the shadow out`() {
        for (alpha in listOf(0x20, 0x80, 0xB3, 0xFF)) {
            val background = (alpha shl 24) or 0x202020
            val style = SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW, backgroundColor = background)
            val edges = exoSubtitleEdges(style)
            assertEquals(background, edges.background)
            assertEquals(CaptionStyleCompat.EDGE_TYPE_NONE, edges.edgeType)
            assertNull(subtitleEdgeSpan(style))
        }
    }
    @Test fun `Media3 keeps per line backgrounds and the outline colour`() {
        val background = 0x80202020.toInt()
        for (edge in listOf(SubtitleEdgeStyle.NONE, SubtitleEdgeStyle.OUTLINE)) {
            val style = SubtitleStyleSettings(edgeStyle = edge, backgroundColor = background, outlineColor = 0xFF112233.toInt())
            assertEquals(background, exoSubtitleEdges(style).background)
            assertEquals(0xFF112233.toInt(), exoSubtitleEdges(style).edgeColor)
        }
        assertEquals(0xB3000000.toInt(), exoSubtitleEdges(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW)).edgeColor)
    }
    @Test fun `all font choices have distinct bundled Android resources`() {
        assertEquals(5, AppFont.entries.map { it.fontResource() }.toSet().size)
        assertEquals(SubtitleFont.entries.size, SubtitleFont.entries.map { it.fontResource() }.toSet().size)
    }
}
