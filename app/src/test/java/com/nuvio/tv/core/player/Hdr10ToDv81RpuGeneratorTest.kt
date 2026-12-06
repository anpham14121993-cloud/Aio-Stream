package com.nuvio.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Hdr10ToDv81RpuGeneratorTest {

    @Test
    fun `nitsToPq12 round-trips against SMPTE ST 2084 EOTF`() {
        val samples = listOf(0.005 to 62, 100.0 to 2081, 400.0 to 2674, 1000.0 to 3079, 4000.0 to 3696)
        for ((nits, expectedPq12) in samples) {
            val pq = Hdr10ToDv81RpuGenerator.nitsToPq12(nits)
            assertTrue("PQ12 for $nits nits was $pq (expected ~$expectedPq12)", abs(pq - expectedPq12) <= 2)
            val roundTripNits = DoviBridge.pq12ToNits(pq)
            val tol = (nits * 0.02).coerceAtLeast(0.001)
            assertTrue("Round-trip nits $roundTripNits vs $nits", abs(roundTripNits - nits) <= tol)
        }
    }

    @Test
    fun `generated Profile 8_1 UNSPEC62 RPU passes guard, CRC-32, and RBSP escaping for all presets`() {
        val staticInfo4000 = buildCta861HdrStaticInfo(
            maxMasterNits = 4000,
            minMaster0001Nits = 50,
            maxCll = 1500,
            maxFall = 120
        )

        val cases = listOf(
            null to 0,
            staticInfo4000 to 0,
            staticInfo4000 to 1000,
            staticInfo4000 to 600,
            staticInfo4000 to 400,
            staticInfo4000 to 200
        )

        for ((staticInfo, peak) in cases) {
            val nal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
                hdrStaticInfo = staticInfo,
                targetPeakNits = peak
            )
            // Exact dovi_rpu_guard.h start pattern: 0x7C 0x01 0x19 0x08 0x09
            assertEquals("NAL header byte 0 (UNSPEC62)", 0x7C, nal[0].toInt() and 0xFF)
            assertEquals("NAL header byte 1", 0x01, nal[1].toInt() and 0xFF)
            assertEquals("RPU prefix 0x19", 0x19, nal[2].toInt() and 0xFF)
            assertEquals("rpu_type=2 header byte 0", 0x08, nal[3].toInt() and 0xFF)
            assertEquals("rpu_format=18 header byte 1", 0x09, nal[4].toInt() and 0xFF)

            // Must pass exact mirror of dovi_rpu_guard.h and resolve to Profile 8
            assertEquals(
                "dovi_rpu_guard mirror must accept peak=$peak as Profile 8",
                8,
                Hdr10ToDv81RpuGenerator.verifyProfile81Rpu(nal)
            )

            // Verify H.265 §7.4.1 RBSP escaping: 00 00 00, 00 00 01, 00 00 02 are forbidden,
            // and any 00 00 03 emulation prevention byte must be followed by 0x00..0x03.
            var zeros = 0
            for (i in 2 until nal.size) {
                val b = nal[i].toInt() and 0xFF
                assertFalse(
                    "Forbidden H.265 start-code sequence 00 00 0${b.toString(16)} at index $i for peak=$peak",
                    zeros >= 2 && b <= 0x02
                )
                if (zeros >= 2 && b == 0x03) {
                    assertTrue(
                        "Stray 00 00 03 at end of NAL for peak=$peak",
                        i + 1 < nal.size
                    )
                    val next = nal[i + 1].toInt() and 0xFF
                    assertTrue(
                        "00 00 03 must precede 0x00..0x03 (got 0x${next.toString(16)}) for peak=$peak",
                        next <= 0x03
                    )
                }
                zeros = if (b == 0) zeros + 1 else 0
            }
        }
    }

    @Test
    fun `parseHdrStaticInfo extracts CTA-861_3 luminance fields`() {
        val staticInfo = buildCta861HdrStaticInfo(
            maxMasterNits = 4000,
            minMaster0001Nits = 50,
            maxCll = 1450,
            maxFall = 115
        )
        val parsed = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(staticInfo)
        assertNotNull(parsed)
        assertEquals(4000, parsed!!.maxMasteringNits)
        assertEquals(50, parsed.minMastering0001Nits)
        assertEquals(1450, parsed.maxCll)
        assertEquals(115, parsed.maxFall)
        assertNull(Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(ByteArray(10)))
    }

    @Test
    fun `mkv transformer injects Profile 8_1 RPU only for HEVC HDR10 PQ samples`() {
        val transformer = DolbyVisionMatroskaTransformer(
            config = DolbyVisionConversionConfig(active = false),
            stripRpuOnly = false,
            stripHdr10PlusSei = false,
            injectHdr10Sei = false,
            hdr10ToDv81Enabled = true,
            hdr10ToDv81PeakNits = 400
        )

        // SDR / HLG / already-DV must be rejected
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_SDR, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_HLG, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_DOLBY_VISION, "dvhe.08.06", C.COLOR_TRANSFER_ST2084, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_AV1, "av01.0.08M.10", C.COLOR_TRANSFER_ST2084, null))

        // Plain HEVC HDR10 PQ must be accepted
        assertTrue(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_ST2084, null))
        val dvCodecs = transformer.configureHdr10ToDv81Track(null)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, dvCodecs)

        // Build a synthetic 4-byte length-delimited HEVC IDR VCL NAL (type 19 -> 0x26 0x01)
        val vclPayload = byteArrayOf(0x26, 0x01, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val sample = ByteArray(4 + vclPayload.size)
        sample[3] = vclPayload.size.toByte()
        System.arraycopy(vclPayload, 0, sample, 4, vclPayload.size)

        val out = transformer.transformHevcSample(sample, sample.size, 4, null, null)
        assertNotNull(out)
        val outLen = transformer.lastTransformedSampleLength()
        assertTrue("Transformed sample should be larger than original", outLen > sample.size)

        // Original VCL NAL bytes must be preserved intact at offset 0
        for (i in sample.indices) {
            assertEquals("Original sample byte $i altered", sample[i], out!![i])
        }

        // Appended NAL must be a valid Profile 8.1 UNSPEC62 RPU
        val rpuSize = ((out!![sample.size].toInt() and 0xFF) shl 24) or
            ((out[sample.size + 1].toInt() and 0xFF) shl 16) or
            ((out[sample.size + 2].toInt() and 0xFF) shl 8) or
            (out[sample.size + 3].toInt() and 0xFF)
        assertEquals(outLen - sample.size - 4, rpuSize)
        val extractedRpu = out.copyOfRange(sample.size + 4, outLen)
        assertEquals(8, Hdr10ToDv81RpuGenerator.verifyProfile81Rpu(extractedRpu))
        assertTrue(Hdr10ToDv81RpuGenerator.hasUnSpec62LengthDelimited(out, outLen, 4))

        // Feeding an already-RPU-bearing sample must not double-append another RPU
        val secondPass = transformer.transformHevcSample(out.copyOf(outLen), outLen, 4, null, null)
        assertEquals(outLen, transformer.lastTransformedSampleLength())
        assertNotNull(secondPass)
    }

    private fun buildCta861HdrStaticInfo(
        maxMasterNits: Int,
        minMaster0001Nits: Int,
        maxCll: Int,
        maxFall: Int
    ): ByteArray {
        val data = ByteArray(25)
        data[0] = 0 // Static Metadata Descriptor Type 1
        putU16Le(data, 17, maxMasterNits)
        putU16Le(data, 19, minMaster0001Nits)
        putU16Le(data, 21, maxCll)
        putU16Le(data, 23, maxFall)
        return data
    }

    private fun putU16Le(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
