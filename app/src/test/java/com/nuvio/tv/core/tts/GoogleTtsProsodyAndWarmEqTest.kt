package com.nuvio.tv.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class GoogleTtsProsodyAndWarmEqTest {

    @Test
    fun cueProsodyAnalyzerClassifiesPunctuationAndEmotionTags() {
        val urgent = TtsCueProsodyAnalyzer.analyze("Chạy mau lên!", emotionTag = null, expressiveEnabled = true)
        assertEquals(CueMood.EXCITED_URGENT, urgent.mood)
        assertTrue(urgent.speedMultiplier > 1.0f)
        assertTrue(urgent.pitchShiftRatio > 1.0f)
        assertTrue(urgent.gainMultiplier > 1.0f)

        val question = TtsCueProsodyAnalyzer.analyze("Anh đi đâu vậy?", emotionTag = null, expressiveEnabled = true)
        assertEquals(CueMood.QUESTION, question.mood)
        assertTrue(question.pitchShiftRatio > 1.0f)

        val reflective = TtsCueProsodyAnalyzer.analyze("Thôi được rồi...", emotionTag = null, expressiveEnabled = true)
        assertEquals(CueMood.SOFT_SAD, reflective.mood)
        assertTrue(reflective.speedMultiplier < 1.0f)
        assertTrue(reflective.pitchShiftRatio < 1.0f)

        val sadTag = TtsCueProsodyAnalyzer.analyze("Mọi chuyện đã kết thúc", emotionTag = "sad", expressiveEnabled = true)
        assertEquals(CueMood.SOFT_SAD, sadTag.mood)

        val dramaticTag = TtsCueProsodyAnalyzer.analyze("Hắn đang ở phía sau", emotionTag = "tense", expressiveEnabled = true)
        assertEquals(CueMood.DRAMATIC_HEAVY, dramaticTag.mood)

        val disabled = TtsCueProsodyAnalyzer.analyze("Chạy mau lên!", emotionTag = "angry", expressiveEnabled = false)
        assertEquals(CueProsodyProfile.NEUTRAL, disabled)
    }

    @Test
    fun warmVoiceEnhancementWarmsLowMidAndTamesHarshBandWithoutClipping() {
        val sampleRate = 24_000
        val count = sampleRate // 1 second

        fun rmsOfTone(freqHz: Double, amplitude: Double): Double {
            val buf = FloatArray(count) { i ->
                (amplitude * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
            }
            TtsAudioPostProcessor.applyWarmVoiceEnhancement(buf, sampleRate, gainMultiplier = 1.0f)
            var sumSq = 0.0
            for (s in buf) {
                assertTrue("Sample must be finite", s.isFinite())
                assertTrue("Sample must not clip", abs(s) <= 1.0f)
                sumSq += s.toDouble() * s.toDouble()
            }
            return sqrt(sumSq / count)
        }

        // Probe EQ curve below the -18 dB compressor threshold so ratios reflect pure EQ shaping.
        val probeAmp = 0.08
        val ref1000Rms = rmsOfTone(1000.0, probeAmp)
        val warmRms = rmsOfTone(150.0, probeAmp)
        val mudRms = rmsOfTone(500.0, probeAmp)
        val clarityRms = rmsOfTone(2500.0, probeAmp)
        val harshRms = rmsOfTone(4200.0, probeAmp)
        val hissRms = rmsOfTone(9000.0, probeAmp)
        assertTrue(
            "150 Hz warm band ($warmRms) should stay boosted above 1 kHz reference ($ref1000Rms)",
            warmRms > ref1000Rms * 1.18
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should stay slightly above 1 kHz reference ($ref1000Rms)",
            clarityRms > ref1000Rms * 1.01
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should cut above 500 Hz mud band ($mudRms)",
            clarityRms > mudRms * 1.18
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should stay crisper than 9000 Hz hiss band ($hissRms)",
            clarityRms > hissRms * 1.22
        )
        assertTrue(
            "4200 Hz harsh band ($harshRms) should be tamed below 1 kHz reference ($ref1000Rms)",
            harshRms < ref1000Rms * 0.85
        )
        assertTrue(
            "150 Hz warm band ($warmRms) should be clearly warmer than 4200 Hz harsh band ($harshRms)",
            warmRms > harshRms * 1.55
        )

        // Ensure loud signals pass through compressor + limiter without clipping.
        val loudRms = rmsOfTone(1000.0, 0.75)
        assertTrue("Loud processed output must remain finite and positive", loudRms > 0.1)
    }

    @Test
    fun lightCompressorCompressesLoudPeaksMoreThanQuietSignal() {
        val sr = 24_000
        val count = sr
        fun gainRatio(amplitude: Double): Double {
            val buf = FloatArray(count) { i ->
                (amplitude * sin(2.0 * PI * 1000.0 * i / sr)).toFloat()
            }
            val inRms = amplitude / sqrt(2.0)
            TtsAudioPostProcessor.applyWarmVoiceEnhancement(buf, sr, gainMultiplier = 1.0f)
            var sumSq = 0.0
            for (s in buf) {
                assertTrue("Sample must be finite", s.isFinite())
                assertTrue("Sample must not clip", abs(s) <= 1.0f)
                sumSq += s.toDouble() * s.toDouble()
            }
            return sqrt(sumSq / count) / inRms
        }

        val quietRatio = gainRatio(0.08) // below -18 dB threshold
        val loudRatio = gainRatio(0.60)  // well above -18 dB threshold
        assertTrue(
            "Loud signal ratio ($loudRatio) should be compressed well below quiet ratio ($quietRatio)",
            loudRatio < quietRatio * 0.65
        )
    }

    @Test
    fun vietnamesePhraseProsodyAndContourDecodingWork() {
        assertEquals(
            CueMood.QUESTION,
            TtsCueProsodyAnalyzer.analyze("Anh đi đâu rồi", expressiveEnabled = true).mood
        )
        assertEquals(
            CueMood.SOFT_SAD,
            TtsCueProsodyAnalyzer.analyze("Xin lỗi em", expressiveEnabled = true).mood
        )
        assertEquals(
            CueMood.DRAMATIC_HEAVY,
            TtsCueProsodyAnalyzer.analyze("Cẩn thận phía sau", expressiveEnabled = true).mood
        )
        assertEquals(
            CueMood.LIVELY_SHORT,
            TtsCueProsodyAnalyzer.analyze("Được rồi.", expressiveEnabled = true).mood
        )

        val sr = 24_000
        val frames = sr / 2
        val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 300.0 * i / sr) * 16000.0).toInt().toShort()
            pcm.putShort(s)
        }
        val bytes = pcm.array()

        val rising = TtsWavPcmHelper.decodeRawPcm16To48kStereo(
            pcmBytes = bytes,
            dataOffset = 0,
            dataLength = bytes.size,
            sampleRate = sr,
            channelCount = 1,
            speedRatio = 1.0f,
            pitchShiftRatio = 1.0f,
            gainMultiplier = 1.05f,
            applyWarmVoiceEq = true,
            pitchContourDelta = 0.055f,
            tailGainEnd = 1.06f
        )
        val falling = TtsWavPcmHelper.decodeRawPcm16To48kStereo(
            pcmBytes = bytes,
            dataOffset = 0,
            dataLength = bytes.size,
            sampleRate = sr,
            channelCount = 1,
            speedRatio = 1.0f,
            pitchShiftRatio = 1.0f,
            gainMultiplier = 0.90f,
            applyWarmVoiceEq = true,
            pitchContourDelta = -0.045f,
            tailGainEnd = 0.84f
        )
        assertNotNull(rising)
        assertNotNull(falling)
        val risingFrames = rising!!.size / 4
        val fallingFrames = falling!!.size / 4
        assertTrue("Rising contour frames ($risingFrames) out of bounds", risingFrames in 20_000..28_000)
        assertTrue("Falling contour frames ($fallingFrames) out of bounds", fallingFrames in 20_000..28_000)
    }

    @Test
    fun warmBasePitchCombinedWithAllMoodsStaysWithinNaturalBounds() {
        val samples = listOf(
            "Xin chào bạn." to null,
            "Chạy mau lên!" to null,
            "Anh đi đâu vậy?" to null,
            "Thôi được rồi..." to null,
            "Hắn đang ở phía sau" to "tense",
            "Được rồi." to null
        )
        val sr = 24_000
        val frames = sr / 2
        val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 300.0 * i / sr) * 16000.0).toInt().toShort()
            pcm.putShort(s)
        }
        val bytes = pcm.array()

        for ((text, tag) in samples) {
            val profile = TtsCueProsodyAnalyzer.analyze(text, emotionTag = tag, expressiveEnabled = true)
            assertEquals(0.968f, TtsAudioPostProcessor.GOOGLE_WARM_BASE_PITCH, 0.0001f)
            val combinedPitch = (TtsAudioPostProcessor.GOOGLE_WARM_BASE_PITCH * profile.pitchShiftRatio)
                .coerceIn(0.92f, 1.08f)
            val rawCombined = TtsAudioPostProcessor.GOOGLE_WARM_BASE_PITCH * profile.pitchShiftRatio
            assertTrue(
                "Combined pitch $rawCombined for '$text' must stay within [0.94, 1.01] for consistent narrator tone",
                rawCombined in 0.94f..1.01f
            )
            val out = TtsWavPcmHelper.decodeRawPcm16To48kStereo(
                pcmBytes = bytes,
                dataOffset = 0,
                dataLength = bytes.size,
                sampleRate = sr,
                channelCount = 1,
                speedRatio = profile.speedMultiplier,
                pitchShiftRatio = combinedPitch,
                gainMultiplier = profile.gainMultiplier,
                applyWarmVoiceEq = true
            )
            assertNotNull(out)
            val outFrames = out!!.size / 4
            val expectedFrames = (24_000f / profile.speedMultiplier).toInt()
            assertTrue(
                "Expected ~$expectedFrames frames for '$text' (speed=${profile.speedMultiplier}), got $outFrames",
                outFrames in (expectedFrames - 4_500)..(expectedFrames + 4_500)
            )
        }
    }

    @Test
    fun naturalPhrasingAddsClauseCommasWithoutTouchingShortSentences() {
        val longLine = "Nếu anh không nói cho tôi biết sự thật ngay bây giờ nhưng tôi vẫn chờ anh ở đây"
        val phrased = GoogleTranslateTtsEngine.prepareForNaturalSpeech(longLine)
        assertTrue("Expected natural comma before 'nhưng' in: $phrased", phrased.contains("giờ, nhưng"))

        val shortLine = "Chúng ta đi thôi."
        assertEquals(shortLine, GoogleTranslateTtsEngine.prepareForNaturalSpeech(shortLine))

        val punctuated = "Anh đến rồi, mời ngồi."
        assertEquals(punctuated, GoogleTranslateTtsEngine.prepareForNaturalSpeech(punctuated))
    }

    @Test
    fun normalizerPreservesEllipsisFlagAndAddsTurnTakingPause() {
        val ellipsisParsed = VietnameseTextNormalizer.parseAndCleanCue("Thôi được rồi...")
        assertTrue("hasEllipsis must be preserved before '...' becomes comma", ellipsisParsed.hasEllipsis)
        val ellipsisProsody = TtsCueProsodyAnalyzer.analyze(
            speakableText = ellipsisParsed.speakableText,
            emotionTag = ellipsisParsed.emotion,
            expressiveEnabled = true,
            hasEllipsis = ellipsisParsed.hasEllipsis
        )
        assertEquals(CueMood.SOFT_SAD, ellipsisProsody.mood)
        assertTrue(ellipsisProsody.postPauseMs >= 200)
        assertTrue(ellipsisProsody.internalPauseDeltaMs >= 70)

        val turnTaking = VietnameseTextNormalizer.parseAndCleanCue("- Xin chào\n- Chào anh")
        assertEquals("Xin chào. Chào anh", turnTaking.speakableText)
    }

    @Test
    fun neutralCuesShowDeterministicNonPitchVariationWhilePitchStaysLocked() {
        val sentences = listOf(
            "Hôm nay trời khá mát và có nhiều mây trên bầu trời thành phố",
            "Anh ấy quay lại căn phòng cũ để tìm chiếc chìa khóa màu bạc",
            "Bọn họ quyết định chờ thêm một lúc nữa trước khi rời khỏi nhà ga",
            "Cô giáo đặt quyển sách dày lên bàn rồi bắt đầu giảng bài mới"
        )
        val profiles = sentences.map { TtsCueProsodyAnalyzer.analyze(it, expressiveEnabled = true) }
        val repeat = TtsCueProsodyAnalyzer.analyze(sentences[0], expressiveEnabled = true)
        assertEquals("Same sentence seed must produce identical speed", profiles[0].speedMultiplier, repeat.speedMultiplier, 0.0f)
        assertEquals("Same sentence seed must produce identical gain", profiles[0].gainMultiplier, repeat.gainMultiplier, 0.0f)
        assertEquals("Same sentence seed must produce identical pitch", profiles[0].pitchShiftRatio, repeat.pitchShiftRatio, 0.0f)
        assertEquals("Same sentence seed must produce identical postPause", profiles[0].postPauseMs, repeat.postPauseMs)

        assertTrue("All long plain sentences should be NEUTRAL", profiles.all { it.mood == CueMood.NEUTRAL })
        assertTrue("Pitch ratio must stay locked at 1.0f for NEUTRAL", profiles.all { it.pitchShiftRatio == 1.0f })
        assertTrue("Pitch contour must remain unchanged at -0.010f", profiles.all { it.pitchContourDelta == -0.010f })
        assertTrue("Speed should vary subtly", profiles.map { it.speedMultiplier }.distinct().size >= 2)
        assertTrue("Gain should vary subtly", profiles.map { it.gainMultiplier }.distinct().size >= 2)
        assertTrue("Post-pause should vary subtly", profiles.map { it.postPauseMs }.distinct().size >= 2)
        assertTrue("Speed must stay within ±1.5%", profiles.all { it.speedMultiplier in 0.985f..1.015f })
        assertTrue("Gain must stay within ±0.5 dB", profiles.all { it.gainMultiplier in 0.943f..1.060f })
        assertTrue("Post-pause must stay natural", profiles.all { it.postPauseMs in 110..160 })
    }

    @Test
    fun shapeNaturalPausesExtendsAndTightensInternalValleysCleanly() {
        val sr = 24_000
        val speechLen = (sr * 250) / 1000 // 250ms
        val valleyLen = (sr * 140) / 1000 // 140ms silence valley
        val total = speechLen + valleyLen + speechLen
        val signal = FloatArray(total) { i ->
            when {
                i < speechLen || i >= speechLen + valleyLen -> (0.35 * sin(2.0 * PI * 280.0 * i / sr)).toFloat()
                else -> 0.0f
            }
        }

        val extended = TtsAudioPostProcessor.shapeNaturalPauses(signal, sr, internalPauseDeltaMs = 80)
        val expectedExtended = total + (sr * 80) / 1000
        assertTrue(
            "Extended length (${extended.size}) should be close to $expectedExtended",
            abs(extended.size - expectedExtended) <= (sr * 25) / 1000
        )
        assertTrue("Extended audio must be finite and bounded", extended.all { it.isFinite() && abs(it) <= 1.0f })

        val tightened = TtsAudioPostProcessor.shapeNaturalPauses(signal, sr, internalPauseDeltaMs = -25)
        val expectedTightened = total - (sr * 25) / 1000
        assertTrue(
            "Tightened length (${tightened.size}) should be close to $expectedTightened",
            abs(tightened.size - expectedTightened) <= (sr * 25) / 1000
        )
        assertTrue("Tightened audio must be finite and bounded", tightened.all { it.isFinite() && abs(it) <= 1.0f })
    }

    @Test
    fun punctuationPauseDurationsStayWithin15PercentAndJoinCleanly() {
        val cases = listOf(
            TtsAudioPostProcessor.PauseDelimiter.COMMA to (170..230),
            TtsAudioPostProcessor.PauseDelimiter.NEWLINE to (255..345),
            TtsAudioPostProcessor.PauseDelimiter.PERIOD to (340..460),
            TtsAudioPostProcessor.PauseDelimiter.ELLIPSIS to (510..690)
        )
        for ((delim, range) in cases) {
            val first = TtsAudioPostProcessor.computePauseDurationMs(delim, "Câu mẫu kiểm tra", 0)
            val repeat = TtsAudioPostProcessor.computePauseDurationMs(delim, "Câu mẫu kiểm tra", 0)
            assertEquals("Same seed must produce identical pause for $delim", first, repeat)
            for (idx in 0 until 20) {
                val ms = TtsAudioPostProcessor.computePauseDurationMs(delim, "Câu mẫu $idx", idx)
                assertTrue("Pause $ms ms for $delim out of ±15% range $range", ms in range)
            }
        }
        assertEquals(0, TtsAudioPostProcessor.computePauseDurationMs(TtsAudioPostProcessor.PauseDelimiter.NONE, "x", 0))

        val sr = 24_000
        val seg = FloatArray((sr * 120) / 1000) { i -> (0.3f * sin(2.0 * PI * 300.0 * i / sr)).toFloat() }
        val joined = TtsAudioPostProcessor.joinSegmentsWithPauses(listOf(seg, seg), listOf(200), sr)
        val expected = seg.size * 2 + (sr * 200) / 1000
        assertTrue("Joined length (${joined.size}) should match ~${expected}", abs(joined.size - expected) <= (sr * 15) / 1000)
        assertTrue("Joined audio must be finite and bounded", joined.all { it.isFinite() && abs(it) <= 1.0f })

        val parsed = VietnameseTextNormalizer.parseAndCleanCue("Chào anh...\nAnh khỏe không?")
        val segs = GoogleTranslateTtsEngine.segmentByPunctuation(parsed.phrasedText)
        assertEquals(2, segs.size)
        assertEquals(TtsAudioPostProcessor.PauseDelimiter.ELLIPSIS, segs[0].delimiterAfter)
    }

    @Test
    fun longSentencesSplitAtCommasWithPacingAndStayUnder200Chars() {
        val longCommaLine = "Sáng nay trời rất đẹp, chúng ta cùng nhau đi dạo bên bờ sông, rồi ghé quán cà phê quen thuộc"
        val segments = GoogleTranslateTtsEngine.buildSpeechSegments(longCommaLine)
        assertEquals(3, segments.size)
        assertEquals(TtsAudioPostProcessor.PauseDelimiter.COMMA, segments[0].delimiterAfter)
        assertEquals(TtsAudioPostProcessor.PauseDelimiter.COMMA, segments[1].delimiterAfter)
        assertEquals(TtsAudioPostProcessor.PauseDelimiter.NONE, segments[2].delimiterAfter)
        assertEquals(GoogleTranslateTtsEngine.FIRST_PHRASE_SPEED_MULTIPLIER, segments[0].speedFactor, 0.0001f)
        assertEquals(1.0f, segments[1].speedFactor, 0.0001f)
        assertEquals(GoogleTranslateTtsEngine.LAST_PHRASE_SPEED_MULTIPLIER, segments[2].speedFactor, 0.0001f)

        val giantNoComma = List(45) { "những bước chân chậm rãi" }.joinToString(" ")
        val bounded = GoogleTranslateTtsEngine.buildSpeechSegments(giantNoComma)
        assertTrue("Giant sentence must split into multiple requests", bounded.size >= 2)
        assertTrue(
            "Every request must stay <= ${GoogleTranslateTtsEngine.GOOGLE_MAX_REQUEST_CHARS} chars",
            bounded.all { it.text.length <= GoogleTranslateTtsEngine.GOOGLE_MAX_REQUEST_CHARS }
        )

        val keyA = GoogleTranslateTtsEngine.buildSegmentCacheKey(segments)
        val keyARepeat = GoogleTranslateTtsEngine.buildSegmentCacheKey(segments)
        val keyB = GoogleTranslateTtsEngine.buildSegmentCacheKey(bounded)
        assertEquals(keyA, keyARepeat)
        assertTrue("Distinct segment lists must yield distinct cache keys", keyA != keyB)
    }

    @Test
    fun decodeRawPcmWithWarmEqAndPitchShiftPreservesDurationAndBounds() {
        val sr = 24_000
        val frames = sr / 2 // 500ms
        val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 300.0 * i / sr) * 16000.0).toInt().toShort()
            pcm.putShort(s)
        }
        val bytes = pcm.array()

        val out = TtsWavPcmHelper.decodeRawPcm16To48kStereo(
            pcmBytes = bytes,
            dataOffset = 0,
            dataLength = bytes.size,
            sampleRate = sr,
            channelCount = 1,
            speedRatio = 1.0f,
            pitchShiftRatio = 1.025f,
            gainMultiplier = 1.06f,
            applyWarmVoiceEq = true
        )
        assertNotNull(out)
        val outFrames = out!!.size / 4 // 48kHz stereo PCM16
        val expectedFrames = 24_000 // ~500ms at 48kHz
        assertTrue(
            "Expected ~500ms (~24000 frames) at 1.0x speed with +2.5% pitch shift, got $outFrames",
            outFrames in (expectedFrames - 4_000)..(expectedFrames + 4_000)
        )
    }

    @Test
    fun legacyRemovedVoiceIdsFallBackToGoogleOnlineInCatalog() {
        val fallbackFemale = TtsVoiceCatalog.findVoice("edge_hoaimy")
        val fallbackMale = TtsVoiceCatalog.findVoice("edge_namminh")
        assertEquals(TtsVoiceCatalog.GOOGLE_VOICE_ID, fallbackFemale.id)
        assertEquals(TtsVoiceCatalog.GOOGLE_VOICE_ID, fallbackMale.id)
        assertEquals(TtsBackendType.GOOGLE_TRANSLATE, fallbackFemale.backend)
    }
}
