package com.nuvio.tv.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor
import com.nuvio.tv.data.local.Vs10CustomValues
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset
import io.mockk.mockk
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
    fun `generated VS10 Profile 8_1 UNSPEC62 RPU with dual L2 trims passes guard and H265 RBSP escaping for all presets`() {
        val staticInfo4000 = buildCta861HdrStaticInfo(
            maxMasterNits = 4000,
            minMaster0001Nits = 50,
            maxCll = 1500,
            maxFall = 120
        )

        for (preset in Vs10Preset.entries) {
            val nal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
                hdrStaticInfo = staticInfo4000,
                preset = preset
            )
            assertValidUnSpec62Rpu(nal, expectedProfile = 8, label = "preset=${preset.name}")
        }
    }

    @Test
    fun `rewriteExistingRpuWithVs10 rewrites native DV RPU cleanly and preserves validity`() {
        // Start with a 1000-nit Profile 8.1 RPU (simulating native DV input)
        val sourceRpu = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = null,
            preset = Vs10Preset.CINEMA
        )
        assertValidUnSpec62Rpu(sourceRpu, expectedProfile = 8, label = "source")

        for (preset in Vs10Preset.entries) {
            val rewritten = Hdr10ToDv81RpuGenerator.rewriteExistingRpuWithVs10(
                data = sourceRpu,
                offset = 0,
                len = sourceRpu.size,
                preset = preset
            )
            assertNotNull("Rewrite must succeed for ${preset.name}", rewritten)
            assertValidUnSpec62Rpu(rewritten!!, expectedProfile = 8, label = "rewritten-${preset.name}")
        }
    }

    @Test
    fun `Hdr10PlusSeiParser extracts dynamic scene peak and average from ST 2094-40 SEI`() {
        val t35 = buildSyntheticHdr10PlusT35(
            maxScl01Nits = 12000, // 1200.0 nits
            avgMaxRgb01Nits = 450, // 45.0 nits
            p99Val01Nits = 8500 // 850.0 nits
        )
        val parsed = Hdr10PlusSeiParser.parseSt2094App4(t35, 0, t35.size)
        assertNotNull("Expected ST 2094-40 payload to parse", parsed)
        assertEquals(850.0, parsed!!.peakNits, 0.2)
        assertEquals(45.0, parsed.avgNits, 0.2)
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
    fun `mkv transformer injects VS10 Profile 8_1 RPU for HEVC HDR10 PQ and rewrites native DV in HDR_AND_DV mode`() {
        val transformer = DolbyVisionMatroskaTransformer(
            config = DolbyVisionConversionConfig(active = false),
            stripRpuOnly = false,
            stripHdr10PlusSei = false,
            injectHdr10Sei = false,
            vs10Mode = Vs10Mode.HDR_AND_DV,
            vs10Preset = Vs10Preset.VS10_PUNCH
        )

        // SDR / HLG / AV1 / already-DV must be rejected for HDR10->DV injection
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_SDR, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_HLG, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_DOLBY_VISION, "dvhe.08.06", C.COLOR_TRANSFER_ST2084, null))
        assertFalse(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_AV1, "av01.0.08M.10", C.COLOR_TRANSFER_ST2084, null))

        // Native DV track should be transformed in HDR_AND_DV mode
        assertTrue(transformer.shouldTransform("dvhe.08.06", null))

        // Plain HEVC HDR10 PQ must be accepted
        assertTrue(transformer.shouldInjectHdr10ToDv81(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", C.COLOR_TRANSFER_ST2084, null))
        val dvCodecs = transformer.configureHdr10ToDv81Track(null)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, dvCodecs)
        assertTrue(transformer.shouldTransform(dvCodecs, null))

        // Build a synthetic 4-byte length-delimited HEVC IDR VCL NAL (type 19 -> 0x26 0x01)
        val vclPayload = byteArrayOf(0x26, 0x01, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val sample = wrapLengthDelimitedNal(vclPayload)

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
        assertValidUnSpec62Rpu(extractedRpu, expectedProfile = 8, label = "mkv-injected")
        assertTrue(Hdr10ToDv81RpuGenerator.hasUnSpec62LengthDelimited(out, outLen, 4))

        // Feeding an already-RPU-bearing HDR10 sample must not double-append another RPU
        val secondPass = transformer.transformHevcSample(out.copyOf(outLen), outLen, 4, null, null)
        assertEquals(outLen, transformer.lastTransformedSampleLength())
        assertNotNull(secondPass)
    }

    @Test
    fun `HDR_ONLY mode leaves native DV tracks untouched`() {
        val transformer = DolbyVisionMatroskaTransformer(
            config = DolbyVisionConversionConfig(active = false),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.VS10_PUNCH
        )
        assertFalse("HDR_ONLY must not transform native DV8.1", transformer.shouldTransform("dvhe.08.06", null))
        assertFalse("HDR_ONLY must not transform native DV5", transformer.shouldTransform("dvhe.05.06", null))
    }

    @Test
    fun `mkv transformer rewrites native DV8 and DV5 RPUs when dolbyVisionConfigBytes is null and tracks live trims`() {
        val initialTrim = Vs10CustomValues(peakNits = 400, shadowLift = 8, contrast = 7, saturation = 6)
        val updatedTrim = Vs10CustomValues(peakNits = 300, shadowLift = -2, contrast = 3, saturation = -1)
        val vclWrapped = wrapLengthDelimitedNal(byteArrayOf(0x26, 0x01, 0xAA.toByte(), 0xBB.toByte()))
        val neutralRpu = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            trim = Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
        )
        val inputSample = vclWrapped + wrapLengthDelimitedNal(neutralRpu)

        for (codec in listOf("dvhe.08.06", "dvhe.05.06")) {
            val liveConfig = Vs10LiveConfig(
                Vs10RuntimeSnapshot.from(
                    mode = Vs10Mode.HDR_AND_DV,
                    preset = Vs10Preset.CUSTOM,
                    custom = initialTrim
                )
            )
            val transformer = DolbyVisionMatroskaTransformer(
                config = DolbyVisionConversionConfig(active = false),
                vs10Mode = Vs10Mode.HDR_AND_DV,
                vs10Preset = Vs10Preset.CUSTOM,
                vs10LiveConfig = liveConfig
            )
            assertTrue("Expected transform enabled for $codec without dvvC", transformer.shouldTransform(codec, null))

            val out1 = transformer.transformHevcSample(inputSample.copyOf(), inputSample.size, 4, null, null)!!
            val out1Len = transformer.lastTransformedSampleLength()
            val rpu1 = out1.copyOfRange(vclWrapped.size + 4, out1Len)
            val info1 = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rpu1)!!
            val expected1 = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(400, 8, 7, 6)
            assertEquals("$codec L2 slope", expected1.trimSlope, info1.l2Blocks[0].trimSlope)
            assertEquals("$codec L2 offset", expected1.trimOffset, info1.l2Blocks[0].trimOffset)
            assertEquals("$codec L2 power", expected1.trimPower, info1.l2Blocks[0].trimPower)
            assertEquals("$codec L2 sat", expected1.trimSaturationGain, info1.l2Blocks[0].trimSaturationGain)

            liveConfig.update(
                Vs10RuntimeSnapshot.from(
                    mode = Vs10Mode.HDR_AND_DV,
                    preset = Vs10Preset.CUSTOM,
                    custom = updatedTrim
                )
            )
            val out2 = transformer.transformHevcSample(inputSample.copyOf(), inputSample.size, 4, null, null)!!
            val out2Len = transformer.lastTransformedSampleLength()
            val rpu2 = out2.copyOfRange(vclWrapped.size + 4, out2Len)
            val info2 = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rpu2)!!
            val expected2 = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(300, -2, 3, -1)
            assertEquals("$codec updated slope", expected2.trimSlope, info2.l2Blocks[0].trimSlope)
            assertEquals("$codec updated power", expected2.trimPower, info2.l2Blocks[0].trimPower)
        }
    }

    @Test
    fun `mp4 factory promotes plain HEVC HDR10 without colr atom via SPS ST2084 fallback`() {
        val hdr10Sps = "00000001420101022000000300900000030000030099a001e020021c4d9657924c226a12201201"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        class TestMp4Extractor : Extractor {
            lateinit var track: TrackOutput
            override fun init(output: ExtractorOutput) { track = output.track(0, C.TRACK_TYPE_VIDEO) }
            override fun sniff(input: ExtractorInput) = true
            override fun read(input: ExtractorInput, seekPosition: PositionHolder) = C.RESULT_END_OF_INPUT
            override fun seek(position: Long, timeUs: Long) {}
            override fun release() {}
        }

        val downstreamBytes = java.io.ByteArrayOutputStream()
        var capturedFormat: Format? = null
        val downstreamTrack = object : TrackOutput {
            override fun format(format: Format) { capturedFormat = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                val buf = ByteArray(length)
                data.readBytes(buf, 0, length)
                downstreamBytes.write(buf)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
        }
        val downstreamOutput = object : ExtractorOutput {
            override fun track(id: Int, type: Int) = downstreamTrack
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }

        val custom = Vs10CustomValues(peakNits = 420, shadowLift = 5, contrast = 4, saturation = 3)
        val liveConfig = Vs10LiveConfig(
            Vs10RuntimeSnapshot.from(mode = Vs10Mode.HDR_ONLY, preset = Vs10Preset.CUSTOM, custom = custom)
        )
        val source = TestMp4Extractor()
        val factory = DolbyVisionExtractorsFactory(
            delegate = ExtractorsFactory { arrayOf(source) },
            config = DolbyVisionConversionConfig(active = false),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.CUSTOM,
            vs10LiveConfig = liveConfig
        )
        factory.createExtractors().single().init(downstreamOutput)

        val noColrHevc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setInitializationData(listOf(hdr10Sps))
            .build()
        source.track.format(noColrHevc)

        assertNotNull(capturedFormat)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, capturedFormat!!.sampleMimeType)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, capturedFormat!!.codecs)
        assertEquals(C.COLOR_TRANSFER_ST2084, capturedFormat!!.colorInfo?.colorTransfer)

        val vclWrapped = wrapLengthDelimitedNal(byteArrayOf(0x26, 0x01, 0x11, 0x22, 0x33))
        source.track.sampleData(ParsableByteArray(vclWrapped), vclWrapped.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        source.track.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, vclWrapped.size, 0, null)

        val emitted = downstreamBytes.toByteArray()
        assertTrue(emitted.size > vclWrapped.size)
        val injectedRpu = emitted.copyOfRange(vclWrapped.size + 4, emitted.size)
        val inspected = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(injectedRpu)!!
        val expected = Hdr10ToDv81RpuGenerator.Vs10TrimParams.fromCustom(420, 5, 4, 3)
        assertEquals(expected.trimSlope, inspected.l2Blocks[0].trimSlope)
        assertEquals(expected.trimPower, inspected.l2Blocks[0].trimPower)
        assertEquals(expected.trimOffset, inspected.l2Blocks[0].trimOffset)
    }

    @Test
    fun `mp4 factory infers ST2084 from BT2020 plus CTA-861 static info and records VS10 status`() {
        class TestMp4Extractor : Extractor {
            lateinit var track: TrackOutput
            override fun init(output: ExtractorOutput) { track = output.track(0, C.TRACK_TYPE_VIDEO) }
            override fun sniff(input: ExtractorInput) = true
            override fun read(input: ExtractorInput, seekPosition: PositionHolder) = C.RESULT_END_OF_INPUT
            override fun seek(position: Long, timeUs: Long) {}
            override fun release() {}
        }

        val stats = DolbyVisionStatsSession()
        var capturedFormat: Format? = null
        val downstreamTrack = object : TrackOutput {
            override fun format(format: Format) { capturedFormat = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                data.skipBytes(length)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
        }
        val downstreamOutput = object : ExtractorOutput {
            override fun track(id: Int, type: Int) = downstreamTrack
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }

        val liveConfig = Vs10LiveConfig(
            Vs10RuntimeSnapshot.from(mode = Vs10Mode.HDR_ONLY, preset = Vs10Preset.VS10_PUNCH)
        )
        val source = TestMp4Extractor()
        val factory = DolbyVisionExtractorsFactory(
            delegate = ExtractorsFactory { arrayOf(source) },
            config = DolbyVisionConversionConfig(active = false, stats = stats),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.VS10_PUNCH,
            vs10LiveConfig = liveConfig
        )
        factory.createExtractors().single().init(downstreamOutput)

        val staticInfo = buildCta861HdrStaticInfo(1000, 50, 900, 120)
        val unsetTransferHevc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setColorInfo(
                ColorInfo.Builder()
                    .setColorSpace(C.COLOR_SPACE_BT2020)
                    .setColorRange(C.COLOR_RANGE_LIMITED)
                    .setColorTransfer(Format.NO_VALUE)
                    .setHdrStaticInfo(staticInfo)
                    .build()
            )
            .build()
        source.track.format(unsetTransferHevc)

        assertNotNull(capturedFormat)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, capturedFormat!!.sampleMimeType)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, capturedFormat!!.codecs)
        assertEquals(C.COLOR_TRANSFER_ST2084, capturedFormat!!.colorInfo?.colorTransfer)
        assertEquals("HDR10 → DV 8.1", stats.getVs10Status())
    }

    @Test
    fun `mkv transformer records VS10 status and static cache retains neutral initial RPU`() {
        val stats = DolbyVisionStatsSession()
        val liveConfig = Vs10LiveConfig(
            Vs10RuntimeSnapshot.from(
                mode = Vs10Mode.HDR_ONLY,
                preset = Vs10Preset.VS10_PUNCH,
                applyHdr10 = false,
                applyHdr10Plus = true
            )
        )
        val staticInfo = buildCta861HdrStaticInfo(1000, 50, 800, 100)
        val initialNal = Hdr10ToDv81RpuGenerator.buildProfile81UnSpec62Nal(
            hdrStaticInfo = staticInfo,
            trim = Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
        )
        val cache = Hdr10StaticVs10RpuCache(liveConfig)
        cache.reset(staticInfo, initialNal)
        assertTrue(cache.resolve(ByteArray(0)) === initialNal)

        val transformer = DolbyVisionMatroskaTransformer(
            config = DolbyVisionConversionConfig(active = false, stats = stats),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.VS10_PUNCH,
            vs10LiveConfig = liveConfig
        )
        assertNotNull(transformer.configureHdr10ToDv81Track(staticInfo))
        assertEquals("HDR10 → DV 8.1", stats.getVs10Status())

        val t35 = buildSyntheticHdr10PlusT35(maxScl01Nits = 6000, avgMaxRgb01Nits = 800, p99Val01Nits = 5500)
        val seiPayload = ByteArray(2 + 2 + t35.size + 1)
        seiPayload[0] = 0x4E; seiPayload[1] = 0x01 // PREFIX_SEI_NUT (39)
        seiPayload[2] = 0x04 // user_data_registered_itu_t_t35
        seiPayload[3] = t35.size.toByte()
        System.arraycopy(t35, 0, seiPayload, 4, t35.size)
        seiPayload[seiPayload.lastIndex] = 0x80.toByte()
        val vcl = byteArrayOf(0x26, 0x01, 0x11, 0x22)
        val sample = wrapLengthDelimitedNal(seiPayload) + wrapLengthDelimitedNal(vcl)
        transformer.onSampleTimeUs(0L)
        transformer.transformHevcSample(sample, sample.size, 4, null, null)
        assertEquals("HDR10+ → DV 8.1", stats.getVs10Status())
    }

    @Test
    fun `hls factory injects Profile 8_1 RPU into HEVC HDR10 TS stream and preserves wrap across recreate`() {
        class FakeTsChunkExtractor : HlsMediaChunkExtractor {
            lateinit var track: TrackOutput
            override fun init(extractorOutput: ExtractorOutput) {
                track = extractorOutput.track(0, C.TRACK_TYPE_VIDEO)
            }
            override fun read(extractorInput: ExtractorInput) = false
            override fun isPackedAudioExtractor() = false
            override fun isReusable() = true
            override fun recreate(): HlsMediaChunkExtractor = FakeTsChunkExtractor()
            override fun onTruncatedSegmentParsed() {}
        }

        val createdDelegates = mutableListOf<FakeTsChunkExtractor>()
        val delegateFactory = HlsExtractorFactory { _, _, _, _, _, _, _ ->
            FakeTsChunkExtractor().also { createdDelegates += it }
        }
        val stats = DolbyVisionStatsSession()
        val liveConfig = Vs10LiveConfig(
            Vs10RuntimeSnapshot.from(mode = Vs10Mode.HDR_ONLY, preset = Vs10Preset.VS10_PUNCH)
        )
        val hlsFactory = DolbyVisionHlsExtractorFactory(
            delegate = delegateFactory,
            config = DolbyVisionConversionConfig(active = false, stats = stats),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.VS10_PUNCH,
            vs10LiveConfig = liveConfig,
            nalFormatResolver = { NalFormat.ANNEX_B }
        )

        val dummyInput = object : ExtractorInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = C.RESULT_END_OF_INPUT
            override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = false
            override fun readFully(target: ByteArray, offset: Int, length: Int) {}
            override fun skip(length: Int) = 0
            override fun skipFully(length: Int, allowEndOfInput: Boolean) = false
            override fun skipFully(length: Int) {}
            override fun peek(target: ByteArray, offset: Int, length: Int) = 0
            override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = false
            override fun peekFully(target: ByteArray, offset: Int, length: Int) {}
            override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean) = false
            override fun advancePeekPosition(length: Int) {}
            override fun resetPeekPosition() {}
            override fun getPeekPosition() = 0L
            override fun getPosition() = 0L
            override fun getLength() = C.LENGTH_UNSET.toLong()
            override fun <E : Throwable> setRetryPosition(position: Long, e: E) { throw e }
        }

        val dummyUri = mockk<Uri>(relaxed = true)
        val chunkExtractor = hlsFactory.createExtractor(
            dummyUri,
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
            null,
            TimestampAdjuster(0L),
            emptyMap(),
            dummyInput,
            PlayerId.UNSET
        )

        val downstreamBytes = java.io.ByteArrayOutputStream()
        var capturedFormat: Format? = null
        val downstreamTrack = object : TrackOutput {
            override fun format(format: Format) { capturedFormat = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                val buf = ByteArray(length)
                data.readBytes(buf, 0, length)
                downstreamBytes.write(buf)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
        }
        val downstreamOutput = object : ExtractorOutput {
            override fun track(id: Int, type: Int) = downstreamTrack
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }

        chunkExtractor.init(downstreamOutput)
        val hdr10Format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setColorInfo(
                ColorInfo.Builder()
                    .setColorSpace(C.COLOR_SPACE_BT2020)
                    .setColorRange(C.COLOR_RANGE_LIMITED)
                    .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                    .build()
            )
            .build()
        createdDelegates.single().track.format(hdr10Format)

        assertNotNull(capturedFormat)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, capturedFormat!!.sampleMimeType)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, capturedFormat!!.codecs)
        assertEquals("HDR10 → DV 8.1", stats.getVs10Status())

        val annexBFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x11, 0x22, 0x33)
        createdDelegates.single().track.sampleData(
            ParsableByteArray(annexBFrame),
            annexBFrame.size,
            TrackOutput.SAMPLE_DATA_PART_MAIN
        )
        createdDelegates.single().track.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, annexBFrame.size, 0, null)

        val emitted = downstreamBytes.toByteArray()
        assertTrue("HLS TS sample must have Annex-B RPU appended", emitted.size > annexBFrame.size + 4)
        assertTrue(Hdr10ToDv81RpuGenerator.hasUnSpec62AnnexB(emitted, emitted.size))
        val injectedRpu = emitted.copyOfRange(annexBFrame.size + 4, emitted.size)
        assertEquals(8, Hdr10ToDv81RpuGenerator.verifyRpuProfile(injectedRpu))

        // Verify recreate() preserves Dolby Vision wrapping on subsequent HLS chunks.
        val recreated = chunkExtractor.recreate()
        assertFalse(recreated is FakeTsChunkExtractor)
    }

    @Test
    fun `hls factory detects real BundledHlsMediaChunkExtractor for TS and fMP4`() {
        val tsBundled = BundledHlsMediaChunkExtractor(
            TsExtractor(SubtitleParser.Factory.UNSUPPORTED),
            Format.Builder().build(),
            TimestampAdjuster(0L)
        )
        val fmp4Bundled = BundledHlsMediaChunkExtractor(
            FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
            Format.Builder().build(),
            TimestampAdjuster(0L)
        )
        val liveConfig = Vs10LiveConfig(
            Vs10RuntimeSnapshot.from(mode = Vs10Mode.HDR_ONLY, preset = Vs10Preset.VS10_PUNCH)
        )
        val dummyInput = object : ExtractorInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = C.RESULT_END_OF_INPUT
            override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = false
            override fun readFully(target: ByteArray, offset: Int, length: Int) {}
            override fun skip(length: Int) = 0
            override fun skipFully(length: Int, allowEndOfInput: Boolean) = false
            override fun skipFully(length: Int) {}
            override fun peek(target: ByteArray, offset: Int, length: Int) = 0
            override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = false
            override fun peekFully(target: ByteArray, offset: Int, length: Int) {}
            override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean) = false
            override fun advancePeekPosition(length: Int) {}
            override fun resetPeekPosition() {}
            override fun getPeekPosition() = 0L
            override fun getPosition() = 0L
            override fun getLength() = C.LENGTH_UNSET.toLong()
            override fun <E : Throwable> setRetryPosition(position: Long, e: E) { throw e }
        }
        val tsFactory = DolbyVisionHlsExtractorFactory(
            delegate = HlsExtractorFactory { _, _, _, _, _, _, _ -> tsBundled },
            config = DolbyVisionConversionConfig(active = false),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10LiveConfig = liveConfig
        )
        val fmp4Factory = DolbyVisionHlsExtractorFactory(
            delegate = HlsExtractorFactory { _, _, _, _, _, _, _ -> fmp4Bundled },
            config = DolbyVisionConversionConfig(active = false),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10LiveConfig = liveConfig
        )
        val dummyUri = mockk<Uri>(relaxed = true)
        val wrappedTs = tsFactory.createExtractor(
            dummyUri, Format.Builder().build(), null, TimestampAdjuster(0L), emptyMap(), dummyInput, PlayerId.UNSET
        )
        val wrappedFmp4 = fmp4Factory.createExtractor(
            dummyUri, Format.Builder().build(), null, TimestampAdjuster(0L), emptyMap(), dummyInput, PlayerId.UNSET
        )
        assertTrue("Bundled TS HLS extractor must be wrapped", wrappedTs !== tsBundled)
        assertTrue("Bundled fMP4 HLS extractor must be wrapped", wrappedFmp4 !== fmp4Bundled)
    }

    @Test
    fun `Hdr10StaticSeiParser round-trips MDCV and CLLI in Annex-B, length-delimited, and combined RBSP-escaped SEI`() {
        val mdcvNal = Hdr10SeiInjector.buildMdcvSeiNal(
            sourceMinPq = Hdr10ToDv81RpuGenerator.nitsToPq12(0.005),
            sourceMaxPq = Hdr10ToDv81RpuGenerator.nitsToPq12(4000.0)
        )
        val clliNal = Hdr10SeiInjector.buildClliSeiNal(maxCll = 1500, maxFall = 135)!!
        val dummyVcl = byteArrayOf(0x26, 0x01, 0xAA.toByte(), 0xBB.toByte()) // IDR_W_RADL (type 19)

        // 1. Separate Annex-B PREFIX_SEI NALs
        val annexB = byteArrayOf(0, 0, 0, 1) + mdcvNal + byteArrayOf(0, 0, 0, 1) + clliNal + byteArrayOf(0, 0, 0, 1) + dummyVcl
        val parsedAnnexB = Hdr10StaticSeiParser.extractAnnexB(annexB, annexB.size)
        assertNotNull("Annex-B MDCV+CLLI must parse", parsedAnnexB)
        assertTrue("Expected ~4000 nits master, got ${parsedAnnexB!!.maxMasteringNits}", abs(parsedAnnexB.maxMasteringNits - 4000) <= 25)
        assertTrue("Expected ~50 min (0.005 nits), got ${parsedAnnexB.minMastering0001Nits}", abs(parsedAnnexB.minMastering0001Nits - 50) <= 5)
        assertEquals(1500, parsedAnnexB.maxCll)
        assertEquals(135, parsedAnnexB.maxFall)

        // 2. Separate length-delimited PREFIX_SEI NALs
        val ld = wrapLengthDelimitedNal(mdcvNal) + wrapLengthDelimitedNal(clliNal) + wrapLengthDelimitedNal(dummyVcl)
        val parsedLd = Hdr10StaticSeiParser.extractLengthDelimited(ld, ld.size, 4)
        assertNotNull("Length-delimited MDCV+CLLI must parse", parsedLd)
        assertTrue(abs(parsedLd!!.maxMasteringNits - 4000) <= 25)
        assertEquals(1500, parsedLd.maxCll)
        assertEquals(135, parsedLd.maxFall)

        // 3. Single combined PREFIX_SEI NAL containing both MDCV (with 00 00 03 escaping) and CLLI
        val rawMdcvRbsp = ByteArray(26)
        rawMdcvRbsp[0] = 137.toByte()
        rawMdcvRbsp[1] = 24.toByte()
        // max lum = 1000.0000 nits = 10_000_000 (0x00989680), min lum = 0.0001 nits = 1 (0x00000001)
        rawMdcvRbsp[18] = 0x00; rawMdcvRbsp[19] = 0x98.toByte(); rawMdcvRbsp[20] = 0x96.toByte(); rawMdcvRbsp[21] = 0x80.toByte()
        rawMdcvRbsp[22] = 0x00; rawMdcvRbsp[23] = 0x00; rawMdcvRbsp[24] = 0x00; rawMdcvRbsp[25] = 0x01
        val rawClliRbsp = byteArrayOf(144.toByte(), 4, 0x03, 0xE8.toByte(), 0x00, 0x64) // MaxCLL=1000, MaxFALL=100
        val unescaped = rawMdcvRbsp + rawClliRbsp + byteArrayOf(0x80.toByte())
        val escaped = java.io.ByteArrayOutputStream()
        var zeros = 0
        for (b in unescaped) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 0x03) {
                escaped.write(0x03)
                zeros = 0
            }
            escaped.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        val combinedSei = byteArrayOf(0x4E, 0x01) + escaped.toByteArray()
        val combinedSample = wrapLengthDelimitedNal(combinedSei) + wrapLengthDelimitedNal(dummyVcl)
        val parsedCombined = Hdr10StaticSeiParser.extractLengthDelimited(combinedSample, combinedSample.size, 4)
        assertNotNull("Combined escaped PREFIX_SEI must parse", parsedCombined)
        assertEquals(1000, parsedCombined!!.maxMasteringNits)
        assertEquals(1, parsedCombined.minMastering0001Nits)
        assertEquals(1000, parsedCombined.maxCll)
        assertEquals(100, parsedCombined.maxFall)

        // Round-trip into 25-byte CTA-861.3 static info
        val mergedCta = Hdr10StaticSeiParser.mergeIntoCta861StaticInfo(null, parsedCombined)
        assertNotNull(mergedCta)
        val roundTrip = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(mergedCta)
        assertNotNull(roundTrip)
        assertEquals(1000, roundTrip!!.maxMasteringNits)
        assertEquals(1, roundTrip.minMastering0001Nits)
        assertEquals(1000, roundTrip.maxCll)
        assertEquals(100, roundTrip.maxFall)
        assertNull("Re-merging identical metadata must return null", Hdr10StaticSeiParser.mergeIntoCta861StaticInfo(mergedCta, parsedCombined))
    }

    @Test
    fun `Hdr10StaticSeiParser fills missing CLLI without overwriting valid container mastering metadata`() {
        val partialContainer = buildCta861HdrStaticInfo(
            maxMasterNits = 4000,
            minMaster0001Nits = 50,
            maxCll = 0,
            maxFall = 0
        )
        assertFalse(Hdr10StaticSeiParser.hasCompleteMetadata(partialContainer))

        val seiMeta = Hdr10ToDv81RpuGenerator.Hdr10StaticMeta(
            maxMasteringNits = 1000, // container's 4000 should win
            minMastering0001Nits = 1,
            maxCll = 1600,
            maxFall = 110
        )
        val merged = Hdr10StaticSeiParser.mergeIntoCta861StaticInfo(partialContainer, seiMeta)
        assertNotNull(merged)
        assertTrue(Hdr10StaticSeiParser.hasCompleteMetadata(merged))
        val parsed = Hdr10ToDv81RpuGenerator.parseHdrStaticInfo(merged)!!
        assertEquals(4000, parsed.maxMasteringNits)
        assertEquals(50, parsed.minMastering0001Nits)
        assertEquals(1600, parsed.maxCll)
        assertEquals(110, parsed.maxFall)
    }

    @Test
    fun `DolbyVisionExtractorsFactory updates HLS Annex-B VS10 RPU from in-band MDCV and CLLI SEI when hdrStaticInfo is null`() {
        class FakeTsExtractor : Extractor {
            lateinit var output: ExtractorOutput
            override fun init(output: ExtractorOutput) { this.output = output }
            override fun sniff(input: ExtractorInput) = true
            override fun read(input: ExtractorInput, seekPosition: PositionHolder) = Extractor.RESULT_END_OF_INPUT
            override fun seek(position: Long, timeUs: Long) {}
            override fun release() {}
        }

        val stats = DolbyVisionStatsSession()
        val fakeTs = FakeTsExtractor()
        val factory = DolbyVisionExtractorsFactory(
            delegate = ExtractorsFactory { arrayOf(fakeTs) },
            config = DolbyVisionConversionConfig(active = false, stats = stats),
            vs10Mode = Vs10Mode.HDR_ONLY,
            vs10Preset = Vs10Preset.CINEMA // targetPeakNits = 1000 so CLLI=1500/FALL=135 clearly differs from fallback avg=80
        )

        val emittedSamples = ArrayList<ByteArray>()
        var emittedFormat: Format? = null
        val sinkTrack = object : TrackOutput {
            private val buf = java.io.ByteArrayOutputStream()
            override fun format(format: Format) { emittedFormat = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = 0
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                val arr = ByteArray(length)
                data.readBytes(arr, 0, length)
                buf.write(arr)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                val bytes = buf.toByteArray()
                emittedSamples.add(bytes.copyOfRange(0, size.coerceAtMost(bytes.size)))
                buf.reset()
            }
        }
        val sinkOutput = object : ExtractorOutput {
            override fun track(id: Int, type: Int) = sinkTrack
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }

        val wrapped = factory.createExtractors()[0]
        wrapped.init(sinkOutput)
        val videoTrack = fakeTs.output.track(1, C.TRACK_TYPE_VIDEO)

        // Typical HLS .m3u8 HEVC HDR10 format: BT.2020 + ST2084, but hdrStaticInfo = null
        val hlsFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setColorInfo(
                ColorInfo.Builder()
                    .setColorSpace(C.COLOR_SPACE_BT2020)
                    .setColorRange(C.COLOR_RANGE_LIMITED)
                    .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                    .build()
            )
            .build()
        videoTrack.format(hlsFormat)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, emittedFormat?.sampleMimeType)
        assertEquals(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING, emittedFormat?.codecs)

        val mdcvNal = Hdr10SeiInjector.buildMdcvSeiNal(
            sourceMinPq = Hdr10ToDv81RpuGenerator.nitsToPq12(0.005),
            sourceMaxPq = Hdr10ToDv81RpuGenerator.nitsToPq12(4000.0)
        )
        val clliNal = Hdr10SeiInjector.buildClliSeiNal(maxCll = 1500, maxFall = 135)!!
        val dummyVcl = byteArrayOf(0x26, 0x01, 0x11, 0x22, 0x33, 0x44)
        val keyframe = byteArrayOf(0, 0, 0, 1) + mdcvNal + byteArrayOf(0, 0, 0, 1) + clliNal + byteArrayOf(0, 0, 0, 1) + dummyVcl

        videoTrack.sampleData(ParsableByteArray(keyframe), keyframe.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        videoTrack.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, keyframe.size, 0, null)

        assertEquals(1, emittedSamples.size)
        val outSample = emittedSamples[0]
        val rpuSpan = HevcDvRpuStripper.findRpuNalAnnexB(outSample, outSample.size)
        assertNotNull("Output Annex-B sample must carry appended Profile 8.1 RPU", rpuSpan)
        val rpuNal = outSample.copyOfRange(rpuSpan!!.first, rpuSpan.first + rpuSpan.second)
        val dm = Hdr10ToDv81RpuGenerator.verifyAndInspectRpu(rpuNal)
        assertNotNull("Appended RPU must parse cleanly", dm)
        assertEquals(8, dm!!.profile)
        assertEquals(1000, dm.l6!!.maxMasteringNits) // min(4000 master, 1000 CINEMA ceiling)
        assertEquals(135, dm.l6!!.maxFall)
        val expectedAvgPq = Hdr10ToDv81RpuGenerator.nitsToPq12(135.0)
        assertTrue(
            "Expected L1 avgPq ~$expectedAvgPq (135 nits from in-band CLLI), got ${dm.l1AvgPq}",
            abs(dm.l1AvgPq!! - expectedAvgPq) <= 10
        )
        assertEquals("HDR10 → DV 8.1 (CLL 1500)", stats.getVs10Status())
    }

    private fun assertValidUnSpec62Rpu(nal: ByteArray, expectedProfile: Int, label: String) {
        assertEquals("$label: NAL header byte 0 (UNSPEC62)", 0x7C, nal[0].toInt() and 0xFF)
        assertEquals("$label: NAL header byte 1", 0x01, nal[1].toInt() and 0xFF)
        assertEquals("$label: RPU prefix 0x19", 0x19, nal[2].toInt() and 0xFF)
        assertEquals("$label: rpu_type=2 byte", 0x08, nal[3].toInt() and 0xFF)
        assertEquals("$label: rpu_format=18 byte", 0x09, nal[4].toInt() and 0xFF)
        assertEquals(
            "$label: dovi_rpu_guard mirror must accept as Profile $expectedProfile",
            expectedProfile,
            Hdr10ToDv81RpuGenerator.verifyRpuProfile(nal)
        )
        // Verify H.265 §7.4.1 RBSP escaping
        var zeros = 0
        for (i in 2 until nal.size) {
            val b = nal[i].toInt() and 0xFF
            assertFalse(
                "$label: Forbidden H.265 sequence 00 00 0${b.toString(16)} at index $i",
                zeros >= 2 && b <= 0x02
            )
            if (zeros >= 2 && b == 0x03) {
                assertTrue("$label: Stray 00 00 03 at end of NAL", i + 1 < nal.size)
                val next = nal[i + 1].toInt() and 0xFF
                assertTrue("$label: 00 00 03 must precede 0x00..0x03", next <= 0x03)
            }
            zeros = if (b == 0) zeros + 1 else 0
        }
    }

    private fun wrapLengthDelimitedNal(payload: ByteArray): ByteArray {
        val out = ByteArray(4 + payload.size)
        out[0] = ((payload.size ushr 24) and 0xFF).toByte()
        out[1] = ((payload.size ushr 16) and 0xFF).toByte()
        out[2] = ((payload.size ushr 8) and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    private fun buildSyntheticHdr10PlusT35(
        maxScl01Nits: Int,
        avgMaxRgb01Nits: Int,
        p99Val01Nits: Int
    ): ByteArray {
        val bits = ArrayList<Int>(256)
        fun put(v: Int, n: Int) {
            for (i in n - 1 downTo 0) bits.add((v ushr i) and 1)
        }
        // T.35 header: B5 00 3C 00 01 04
        put(0xB5, 8); put(0x00, 8); put(0x3C, 8); put(0x00, 8); put(0x01, 8); put(0x04, 8)
        put(1, 8)  // application_version = 1
        put(1, 2)  // num_windows = 1
        put(400, 27) // targeted_system_display_maximum_luminance
        put(0, 1)  // targeted_system_display_actual_peak_luminance_flag = 0
        put(maxScl01Nits, 17); put(maxScl01Nits, 17); put(maxScl01Nits, 17)
        put(avgMaxRgb01Nits, 17)
        put(2, 4)  // num_distribution_maxrgb_percentiles = 2
        put(50, 7); put(avgMaxRgb01Nits, 17)
        put(99, 7); put(p99Val01Nits, 17)
        while (bits.size % 8 != 0) bits.add(0)
        val out = ByteArray(bits.size / 8)
        for (i in out.indices) {
            var b = 0
            for (k in 0 until 8) b = (b shl 1) or bits[i * 8 + k]
            out[i] = b.toByte()
        }
        return out
    }

    private fun buildCta861HdrStaticInfo(
        maxMasterNits: Int,
        minMaster0001Nits: Int,
        maxCll: Int,
        maxFall: Int
    ): ByteArray {
        val data = ByteArray(25)
        data[0] = 0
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
