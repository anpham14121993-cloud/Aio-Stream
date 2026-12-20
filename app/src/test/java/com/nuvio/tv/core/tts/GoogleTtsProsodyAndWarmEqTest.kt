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

        fun rmsOfTone(freqHz: Double): Double {
            val buf = FloatArray(count) { i ->
                (0.45 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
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

        val inputRms = 0.45 / sqrt(2.0)
        val warmRms = rmsOfTone(150.0)
        val mudRms = rmsOfTone(500.0)
        val clarityRms = rmsOfTone(2500.0)
        val harshRms = rmsOfTone(4200.0)
        val hissRms = rmsOfTone(9000.0)
        assertTrue(
            "150 Hz warm band ($warmRms) should be cleanly boosted above raw input ($inputRms) without boominess",
            warmRms > inputRms * 1.25 && warmRms < inputRms * 1.50
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should stay preserved near/above input ($inputRms)",
            clarityRms > inputRms * 0.90
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should cut above 500 Hz mud band ($mudRms)",
            clarityRms > mudRms * 1.15
        )
        assertTrue(
            "2500 Hz clarity band ($clarityRms) should stay crisper than 9000 Hz hiss band ($hissRms)",
            clarityRms > hissRms * 1.35
        )
        assertTrue(
            "4200 Hz harsh band ($harshRms) should be tamed below raw input ($inputRms)",
            harshRms < inputRms * 0.80
        )
        assertTrue(
            "150 Hz warm band ($warmRms) should be clearly warmer than 4200 Hz harsh band ($harshRms)",
            warmRms > harshRms * 1.75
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
