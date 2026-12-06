package com.nuvio.tv.ui.screens.player.tonemap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10

class ToneMapLuminanceTest {

    private fun cta861Blob(maxMaster: Int, minMaster: Int = 50, maxCll: Int = 0, maxFall: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0, 0) // Static Metadata Descriptor ID = 0
        buf.putShort(17, maxMaster.toShort())
        buf.putShort(19, minMaster.toShort())
        buf.putShort(21, maxCll.toShort())
        buf.putShort(23, maxFall.toShort())
        return buf.array()
    }

    @Test
    fun `missing or short CTA-861 static info yields empty metadata and 400-nit default`() {
        val empty = ToneMapLuminance.parseCta861StaticInfo(null)
        assertNull(empty.maxMasteringLuminanceNits)
        assertNull(empty.maxCllNits)
        assertNull(empty.maxFallNits)
        assertEquals(400f, ToneMapLuminance.computeReferenceLuminance(empty), 0.01f)

        val shortBlob = ToneMapLuminance.parseCta861StaticInfo(ByteArray(12))
        assertEquals(400f, ToneMapLuminance.computeReferenceLuminance(shortBlob), 0.01f)
    }

    @Test
    fun `parses 25-byte CTA-861 static info little-endian fields accurately`() {
        val meta = ToneMapLuminance.parseCta861StaticInfo(cta861Blob(maxMaster = 1000, maxCll = 1400, maxFall = 250))
        assertEquals(1000f, meta.maxMasteringLuminanceNits ?: 0f, 0.01f)
        assertEquals(1400, meta.maxCllNits)
        assertEquals(250, meta.maxFallNits)
    }

    @Test
    fun `computes Kodi weighted reference luminance when MaxCLL is present`() {
        // MaxCLL >= maxMaster: lum1 = 1000, lum2 = 4000, lum3 = 300 -> 0.5*1000 + 0.2*4000 + 0.3*300 = 1390
        val highCll = HdrStaticMetadata(maxMasteringLuminanceNits = 1000f, maxCllNits = 4000, maxFallNits = 300)
        assertEquals(1390f, ToneMapLuminance.computeReferenceLuminance(highCll), 0.01f)

        // MaxCLL < maxMaster: lum1 = 600, lum2 = 4000, lum3 = 200 -> 0.5*600 + 0.2*4000 + 0.3*200 = 1160
        val lowCll = HdrStaticMetadata(maxMasteringLuminanceNits = 4000f, maxCllNits = 600, maxFallNits = 200)
        assertEquals(1160f, ToneMapLuminance.computeReferenceLuminance(lowCll), 0.01f)
    }

    @Test
    fun `returns mastering display peak directly when MaxCLL is absent`() {
        val displayOnly = HdrStaticMetadata(maxMasteringLuminanceNits = 1000f, maxCllNits = null, maxFallNits = null)
        assertEquals(1000f, ToneMapLuminance.computeReferenceLuminance(displayOnly), 0.01f)
    }

    @Test
    fun `computes Kodi Reinhard white-point parameter and clamps userParam`() {
        val meta1000 = HdrStaticMetadata(maxMasteringLuminanceNits = 1000f, maxCllNits = 1000)
        val expectedBase = (log10(100.0) / log10(1000.0)).toFloat() // 2/3 = 0.6667
        assertEquals(expectedBase, ToneMapLuminance.reinhardParam(meta1000, 1.0f), 0.001f)
        assertEquals(expectedBase * 1.5f, ToneMapLuminance.reinhardParam(meta1000, 1.5f), 0.001f)

        val fallback = ToneMapLuminance.reinhardParam(HdrStaticMetadata(), 1.0f)
        assertEquals(ToneMapLuminance.DEFAULT_REINHARD_PARAM, fallback, 0.001f)
        assertTrue(ToneMapLuminance.reinhardParam(HdrStaticMetadata(), 99f) <= 10f)
    }

    @Test
    fun `fast1080pTargetHeight downscales 4K preserving aspect ratio and skips 1080p or smaller`() {
        assertEquals(1080, ToneMapLuminance.fast1080pTargetHeight(3840, 2160))
        assertEquals(800, ToneMapLuminance.fast1080pTargetHeight(3840, 1600))
        assertNull(ToneMapLuminance.fast1080pTargetHeight(1920, 1080))
        assertNull(ToneMapLuminance.fast1080pTargetHeight(1280, 720))
        assertNull(ToneMapLuminance.fast1080pTargetHeight(0, 0))
    }
}
