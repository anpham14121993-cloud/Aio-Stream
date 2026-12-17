package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Hdr10PlusVs10AdaptiveTest {

    private fun buildCta861StaticInfo(
        maxMasteringNits: Int,
        minMastering0001Nits: Int,
        maxCll: Int,
        maxFall: Int
    ): ByteArray {
        val bytes = ByteArray(25)
        bytes[0] = 0
        fun putU16Le(offset: Int, v: Int) {
            bytes[offset] = (v and 0xFF).toByte()
            bytes[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        putU16Le(17, maxMasteringNits)
        putU16Le(19, minMastering0001Nits)
        putU16Le(21, maxCll)
        putU16Le(23, maxFall)
        return bytes
    }

    @Test
    fun `pq12ToNits round trips key PQ luminances within tolerance`() {
        for (nits in doubleArrayOf(10.0, 100.0, 400.0, 1000.0, 4000.0)) {
            val pq = Hdr10ToDv81RpuGenerator.nitsToPq12(nits)
            val decoded = Hdr10ToDv81RpuGenerator.pq12ToNits(pq)
            val relErr = abs(decoded - nits) / nits
            assertTrue("Expected <2% round-trip error at $nits nits, got $decoded", relErr < 0.02)
        }
    }

    @Test
    fun `computeAdaptiveTrimParams relaxes toward 1to1 for bright headroom fitting scenes`() {
        val base = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromPreset(Vs10Preset.VS10_PUNCH)

        val highNitMixed = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(
            baseTrim = base,
            scenePeakNits = 1500.0,
            sceneAvgNits = 28.0
        )
        assertEquals(base.trimSlope, highNitMixed.trimSlope)
        assertEquals(base.trimOffset, highNitMixed.trimOffset)
        assertEquals(base.trimPower, highNitMixed.trimPower)
        assertEquals(base.trimSaturationGain, highNitMixed.trimSaturationGain)

        val brightFitting = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(
            baseTrim = base,
            scenePeakNits = 300.0,
            sceneAvgNits = 95.0
        )
        assertTrue(brightFitting.trimSlope in 2048 until base.trimSlope)
        assertTrue(brightFitting.trimOffset in 2048 until base.trimOffset)
        assertTrue(brightFitting.trimPower in (base.trimPower + 1)..2048)
        assertTrue(brightFitting.trimSaturationGain in 2048 until base.trimSaturationGain)
        assertTrue(brightFitting.trimChromaWeight in 2048 until base.trimChromaWeight)
    }

    @Test
    fun `computeAdaptiveTrimParams applies highlight saturation guard and dark black floor protection`() {
        val base = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromPreset(Vs10Preset.VS10_PUNCH)

        val brightHighPeak = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(
            baseTrim = base,
            scenePeakNits = 1800.0,
            sceneAvgNits = 120.0
        )
        assertEquals(base.trimSlope, brightHighPeak.trimSlope)
        assertEquals(base.trimPower, brightHighPeak.trimPower)
        assertTrue(brightHighPeak.trimSaturationGain < base.trimSaturationGain)
        assertTrue(brightHighPeak.trimChromaWeight < base.trimChromaWeight)

        val darkScene = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(
            baseTrim = base,
            scenePeakNits = 150.0,
            sceneAvgNits = 4.0
        )
        assertTrue(darkScene.trimOffset in 2048 until base.trimOffset)
        assertEquals(base.trimPower, darkScene.trimPower)
        assertEquals(base.trimSlope, darkScene.trimSlope)

        val autoMsBase = base.copy(msWeight = -1)
        val autoAdapted = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(autoMsBase, 300.0, 95.0)
        assertEquals(-1, autoAdapted.msWeight)
    }

    @Test
    fun `buildProfile81UnSpec62Nal honors MaxCLL MaxFALL and clamps 4000nit master`() {
        val darkMasterStatic = buildCta861StaticInfo(
            maxMasteringNits = 1000,
            minMastering0001Nits = 50,
            maxCll = 240,
            maxFall = 10
        )
        val darkNal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = darkMasterStatic,
            preset = Vs10Preset.VS10_PUNCH
        )
        val darkInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(darkNal)
        assertNotNull(darkInfo)
        assertEquals(8, darkInfo!!.profile)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(240.0), darkInfo.l1MaxPq)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(10.0), darkInfo.l1AvgPq)
        assertEquals(240, darkInfo.l6?.maxCll)
        assertEquals(10, darkInfo.l6?.maxFall)
        assertEquals(3, darkInfo.l2Blocks.size)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(1000.0), darkInfo.l2Blocks[2].targetMaxPq)
        assertTrue(darkInfo.l2Blocks[0].trimOffset < Vs10Preset.VS10_PUNCH.trimOffset)

        val brightMasterStatic = buildCta861StaticInfo(
            maxMasteringNits = 400,
            minMastering0001Nits = 50,
            maxCll = 320,
            maxFall = 110
        )
        val brightNal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = brightMasterStatic,
            preset = Vs10Preset.VS10_PUNCH
        )
        val brightInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(brightNal)!!
        assertEquals(8, brightInfo.profile)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(320.0), brightInfo.l1MaxPq)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(110.0), brightInfo.l1AvgPq)
        assertTrue(brightInfo.l2Blocks[0].trimSlope < Vs10Preset.VS10_PUNCH.trimSlope)

        val ultraMasterStatic = buildCta861StaticInfo(
            maxMasteringNits = 4000,
            minMastering0001Nits = 50,
            maxCll = 2500,
            maxFall = 40
        )
        val ultraNal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = ultraMasterStatic,
            preset = Vs10Preset.VS10_PUNCH
        )
        val ultraInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(ultraNal)!!
        assertEquals(8, ultraInfo.profile)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(350.0), ultraInfo.l1MaxPq)
        assertEquals(350, ultraInfo.l6?.maxMasteringNits)
        assertEquals(Vs10Preset.VS10_PUNCH.trimSlope, ultraInfo.l2Blocks[0].trimSlope)
        assertEquals(3, ultraInfo.l2Blocks.size)
    }

    @Test
    fun `rewriteExistingRpuWithVs10 applies content adaptive Level 2 trims`() {
        val neutralBase = Hdr10ToDv81RpuGenerator.Vs10TrimParams(
            targetPeakNits = 1000,
            trimSlope = 2048,
            trimOffset = 2048,
            trimPower = 2048,
            trimChromaWeight = 2048,
            trimSaturationGain = 2048,
            msWeight = 2048
        )
        val sourceBright = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            trim = neutralBase,
            dynamicPeakNits = 280.0,
            dynamicAvgNits = 100.0
        )
        val sourceMixed = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            trim = neutralBase,
            dynamicPeakNits = 950.0,
            dynamicAvgNits = 24.0
        )

        val rewrittenBright = Hdr10ToDv81RpuGenerator.rewriteExistingRpuWithVs10(
            sourceBright, 0, sourceBright.size, Vs10Preset.VS10_PUNCH
        )
        val rewrittenMixed = Hdr10ToDv81RpuGenerator.rewriteExistingRpuWithVs10(
            sourceMixed, 0, sourceMixed.size, Vs10Preset.VS10_PUNCH
        )
        assertNotNull(rewrittenBright)
        assertNotNull(rewrittenMixed)

        val brightInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rewrittenBright!!)!!
        val mixedInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rewrittenMixed!!)!!
        assertEquals(8, brightInfo.profile)
        assertEquals(8, mixedInfo.profile)
        assertTrue(brightInfo.l2Blocks[0].trimSlope < mixedInfo.l2Blocks[0].trimSlope)
        assertTrue(brightInfo.l2Blocks[0].trimPower > mixedInfo.l2Blocks[0].trimPower)
    }

    @Test
    fun `smoother tracks asymmetrical rise fall scene cuts bframe order and seek reset`() {
        val smoother = Hdr10PlusVs10RpuSmoother(preset = Vs10Preset.VS10_PUNCH)
        val fallback = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(preset = Vs10Preset.VS10_PUNCH)

        // Frame 0 initializes directly
        val n0 = smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(200.0, 25.0), 0L, fallback)
        assertEquals(8, Hdr10ToDv81RpuGenerator.verifyRpuProfile(n0))
        assertEquals(200.0, smoother.currentSmoothedPeakNits(), 0.01)

        // Tiny fluctuations inside hysteresis threshold reuse exact ByteArray cache
        val n1 = smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(201.0, 25.1), 41_667L, fallback)
        assertSame(n0, n1)

        // Within-scene asymmetric rise vs fall over identical elapsed window (200 ms):
        // Use modest avg change so hard scene-cut detector does not fire.
        val afterRise = smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(600.0, 27.0), 241_667L, fallback)
        assertNotSame(n0, afterRise)
        val peakAfterRise = smoother.currentSmoothedPeakNits()
        val riseFraction = (peakAfterRise - 200.0) / (600.0 - 200.0)

        // Snap up cleanly at 600 via seek discontinuity, then measure 200ms fall toward 200
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(600.0, 27.0), 5_000_000L, fallback)
        assertEquals(600.0, smoother.currentSmoothedPeakNits(), 0.01)
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(200.0, 25.0), 5_200_000L, fallback)
        val peakAfterFall = smoother.currentSmoothedPeakNits()
        val fallFraction = (600.0 - peakAfterFall) / (600.0 - 200.0)
        assertTrue(
            "Expected tauRise faster than tauFall (rise=$riseFraction vs fall=$fallFraction)",
            riseFraction > fallFraction * 2.5
        )

        // Decode-order backward B-frame timestamp (-41.6ms) must NOT seek-reset
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(200.0, 25.0), 8_000_000L, fallback)
        assertEquals(200.0, smoother.currentSmoothedPeakNits(), 0.01)
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(400.0, 26.0), 8_083_333L, fallback)
        val beforeB = smoother.currentSmoothedPeakNits()
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(400.0, 26.0), 8_041_667L, fallback)
        val afterB = smoother.currentSmoothedPeakNits()
        assertTrue(
            "Backward B-frame timestamp should keep smoothing upward slowly (beforeB=$beforeB afterB=$afterB)",
            afterB > beforeB && afterB < 395.0
        )

        // Hard scene cut from dark cave to sunlit desert snaps on frame 0
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(150.0, 6.0), 12_000_000L, fallback)
        assertEquals(150.0, smoother.currentSmoothedPeakNits(), 0.01)
        val desertNal = smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(900.0, 110.0), 12_041_667L, fallback)
        assertEquals(900.0, smoother.currentSmoothedPeakNits(), 0.01)
        assertEquals(110.0, smoother.currentSmoothedAvgNits(), 0.01)
        val desertInfo = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(desertNal)!!
        assertEquals(8, desertInfo.profile)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(350.0), desertInfo.l1MaxPq)
        assertEquals(Hdr10ToDv81RpuGenerator.nitsToPq12(110.0), desertInfo.l1AvgPq)

        // Seek discontinuity (>2s jump back) snaps immediately to target timestamp scene
        smoother.resolve(Hdr10PlusSeiParser.FrameLuminance(180.0, 12.0), 2_000_000L, fallback)
        assertEquals(180.0, smoother.currentSmoothedPeakNits(), 0.01)
        assertEquals(12.0, smoother.currentSmoothedAvgNits(), 0.01)
    }

    @Test
    fun `custom trim mapping covers neutral and extremes with valid DV81 RPU`() {
        val neutral = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(400, 0, 0, 0)
        assertEquals(2048, neutral.trimSlope)
        assertEquals(2048, neutral.trimOffset)
        assertEquals(2048, neutral.trimPower)
        assertEquals(2048, neutral.trimChromaWeight)
        assertEquals(2048, neutral.trimSaturationGain)
        assertEquals(2048, neutral.msWeight)

        val lowExtreme = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(100, -5, -5, -5)
        val highExtreme = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(1000, 10, 10, 10)
        for (params in listOf(neutral, lowExtreme, highExtreme)) {
            assertTrue(params.trimSlope in 0..4095)
            assertTrue(params.trimOffset in 0..4095)
            assertTrue(params.trimPower in 0..4095)
            assertTrue(params.trimChromaWeight in 0..4095)
            assertTrue(params.trimSaturationGain in 0..4095)
            assertTrue(params.msWeight in 0..4095)
            val nal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(trim = params)
            assertEquals(8, Hdr10ToDv81RpuGenerator.verifyRpuProfile(nal))
        }
    }

    @Test
    fun `liveConfig updates static cache and HDR10Plus smoother on the very next frame`() {
        val initialSnap = Vs10RuntimeSnapshot.from(
            mode = Vs10Mode.HDR_ONLY,
            preset = Vs10Preset.CINEMA,
            applyHdr10 = true,
            applyHdr10Plus = true
        )
        val liveConfig = Vs10LiveConfig(initialSnap)
        val fallback = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(trim = initialSnap.trim)

        // Static HDR10 cache reuses identical NAL on steady settings, then rebuilds on live update
        val staticCache = Hdr10StaticVs10RpuCache(liveConfig)
        staticCache.reset(null, fallback)
        val s1 = staticCache.resolve(fallback)
        val s2 = staticCache.resolve(fallback)
        assertSame(s1, s2)

        // Dynamic HDR10+ smoother tracks live trim swaps immediately on next frame
        val smoother = Hdr10PlusVs10RpuSmoother(liveConfig = liveConfig)
        val lum = Hdr10PlusSeiParser.FrameLuminance(800.0, 28.0)
        val d1 = smoother.resolve(lum, 0L, fallback)
        val d2 = smoother.resolve(lum, 41_667L, fallback)
        assertSame(d1, d2)

        liveConfig.update(
            Vs10RuntimeSnapshot.from(
                mode = Vs10Mode.HDR_ONLY,
                preset = Vs10Preset.CUSTOM,
                applyHdr10 = true,
                applyHdr10Plus = true,
                custom = Vs10CustomValues(peakNits = 350, shadowLift = 8, contrast = 7, saturation = 8)
            )
        )
        val s3 = staticCache.resolve(fallback)
        assertNotSame(s1, s3)
        val s3Info = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(s3)!!
        assertTrue(s3Info.l2Blocks[0].trimSlope > Vs10Preset.CINEMA.trimSlope)

        val d3 = smoother.resolve(lum, 83_333L, fallback)
        assertNotSame(d1, d3)
        val d3Info = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(d3)!!
        assertEquals(8, d3Info.profile)
        assertTrue(d3Info.l2Blocks[0].trimPower < Vs10Preset.CINEMA.trimPower)

        // Turning off applyHdr10Plus falls back to neutral 1:1 L2 while preserving dynamic L1
        liveConfig.update(
            Vs10RuntimeSnapshot.from(
                mode = Vs10Mode.HDR_ONLY,
                preset = Vs10Preset.CUSTOM,
                applyHdr10 = true,
                applyHdr10Plus = false,
                custom = Vs10CustomValues(peakNits = 350, shadowLift = 8, contrast = 7, saturation = 8)
            )
        )
        val d4 = smoother.resolve(lum, 125_000L, fallback)
        assertNotSame(d3, d4)
        val d4Info = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(d4)!!
        assertEquals(2048, d4Info.l2Blocks[0].trimSlope)
        assertEquals(2048, d4Info.l2Blocks[0].trimPower)
        assertEquals(2048, d4Info.l2Blocks[0].trimOffset)
    }

    @Test
    fun `custom preset bypasses adaptive attenuation across bright and dark scenes`() {
        val custom = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(
            peakNits = 450,
            shadowLift = 8,
            contrast = 6,
            saturation = 5
        )
        assertTrue(custom.bypassAdaptive)

        val brightAdapted = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(custom, 300.0, 95.0)
        assertEquals(custom, brightAdapted)

        val darkAdapted = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(custom, 150.0, 4.0)
        assertEquals(custom, darkAdapted)

        // Built RPU carries exact manual Custom trims even with bright mastering static metadata
        val brightStatic = buildCta861StaticInfo(
            maxMasteringNits = 1000,
            minMastering0001Nits = 1,
            maxCll = 400,
            maxFall = 110
        )
        val rpu = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = brightStatic,
            trim = custom
        )
        val info = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rpu)
        assertNotNull(info)
        val l2 = info!!.l2Blocks.first()
        assertEquals(custom.trimSlope, l2.trimSlope)
        assertEquals(custom.trimOffset, l2.trimOffset)
        assertEquals(custom.trimPower, l2.trimPower)

        // Non-custom presets still apply adaptive bright-scene relief
        val punch = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromPreset(Vs10Preset.VS10_PUNCH)
        assertTrue(!punch.bypassAdaptive)
        val adaptedPunch = Hdr10ToDv81RpuGenerator.computeAdaptiveTrimParams(punch, 300.0, 95.0)
        assertTrue(adaptedPunch.trimSlope < punch.trimSlope)
    }

    @Test
    fun `presets without hdrStaticInfo keep full L2 trims and distinct target peak ceilings`() {
        val peaks = listOf(
            Vs10Preset.CINEMA,
            Vs10Preset.PROJECTOR_BALANCED,
            Vs10Preset.VS10_PUNCH,
            Vs10Preset.VS10_BRIGHT
        ).map { preset ->
            val nal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(hdrStaticInfo = null, preset = preset)
            val info = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(nal)!!
            assertEquals(8, info.profile)
            assertEquals(3, info.l2Blocks.size)
            assertEquals("${preset.name} should keep full trimSlope without staticInfo", preset.trimSlope, info.l2Blocks[0].trimSlope)
            info.l1MaxPq!!
        }
        assertTrue("Expected strictly decreasing L1 peak PQ across CINEMA > BALANCED > PUNCH > BRIGHT ($peaks)",
            peaks[0] > peaks[1] && peaks[1] > peaks[2] && peaks[2] > peaks[3])
    }
}
