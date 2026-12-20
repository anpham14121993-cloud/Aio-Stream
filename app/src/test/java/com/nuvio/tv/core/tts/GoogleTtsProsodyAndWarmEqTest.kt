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
        val warmRms = rmsOfTone(200.0)
        val harshRms = rmsOfTone(3000.0)
        assertTrue(
            "200 Hz warm band ($warmRms) must be boosted well above raw input ($inputRms)",
            warmRms > inputRms * 1.30
        )
        assertTrue(
            "3000 Hz harsh band ($harshRms) must be clearly attenuated below raw input ($inputRms)",
            harshRms < inputRms * 0.70
        )
        assertTrue(
            "200 Hz warm band ($warmRms) should be >6 dB stronger than 3000 Hz harsh band ($harshRms)",
            warmRms > harshRms * 2.0
        )
    }

    @Test
    fun warmBasePitchCombinedWithAllMoodsStaysWithinNaturalBounds() {
        val samples = listOf(
            "Xin chào bạn." to null,
            "Chạy mau lên!" to null,
            "Anh đi đâu vậy?" to null,
            "Thôi được rồi..." to null,
            "Hắn đang ở phía sau" to "tense"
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
                "Combined pitch $rawCombined for '$text' must stay within [0.92, 1.08]",
                rawCombined in 0.92f..1.08f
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
