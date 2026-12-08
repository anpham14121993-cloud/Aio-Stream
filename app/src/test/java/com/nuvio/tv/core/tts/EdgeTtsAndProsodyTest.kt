package com.nuvio.tv.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class EdgeTtsAndProsodyTest {

    @Test
    fun secMsGecV2MatchesReferenceVector() {
        // Reference vector independently verified against rany2/edge-tts v7.3.0 drm.py and live Bing endpoint.
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeTtsDrm.generateSecMsGecV2(1_700_000_000L)
        )
        // Within the same 5-minute (300s) Windows-tick bucket, token must stay identical.
        assertEquals(
            EdgeTtsDrm.generateSecMsGecV2(1_700_000_100L),
            EdgeTtsDrm.generateSecMsGecV2(1_700_000_399L)
        )
    }

    @Test
    fun edgeDrmDateParsingEscapingAndHelpersWork() {
        val parsed = EdgeTtsDrm.parseRfc2616DateSeconds("Tue, 08 Dec 2026 16:19:31 GMT")
        assertNotNull(parsed)
        assertTrue(parsed!! > 1_700_000_000L)

        val dateStr = EdgeTtsDrm.edgeDateString(1_700_000_000_000L)
        assertTrue(dateStr.endsWith("GMT+0000 (Coordinated Universal Time)"))
        assertEquals(32, EdgeTtsDrm.generateConnectionId().length)
        assertEquals(32, EdgeTtsDrm.generateMuid().length)

        assertEquals(
            "A &amp; B &lt;C&gt; &quot;D&quot; &apos;E&apos;",
            EdgeTtsDrm.escapeXml("A & B <C> \"D\" 'E'")
        )
    }

    @Test
    fun edgeChunkSplitterPreservesAllWordsWithinLimit() {
        val longText = "Xin chào các bạn, đây là một câu phụ đề rất dài dùng để kiểm tra việc tách đoạn. " +
            "Khi phụ đề quá dài, hệ thống cần cắt theo dấu câu hoặc khoảng trắng để đọc mượt mà hơn!"
        val chunks = EdgeTtsEngine.splitIntoChunks(longText, maxChars = 70)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 70 })
        val joined = chunks.joinToString(" ")
        assertTrue(joined.contains("Xin chào"))
        assertTrue(joined.contains("mượt mà hơn!"))
    }

    @Test
    fun cueProsodyAnalyzerClassifiesPunctuationAndEmotionTags() {
        val urgent = TtsCueProsodyAnalyzer.analyze("Chạy mau lên!", emotionTag = null, expressiveEnabled = true)
        assertEquals(CueMood.EXCITED_URGENT, urgent.mood)
        assertTrue(urgent.speedMultiplier > 1.0f)
        assertTrue(urgent.pitchShiftRatio > 1.0f)
        assertTrue(urgent.edgeRateAttr().startsWith("+"))
        assertTrue(urgent.edgePitchAttr().startsWith("+"))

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

        val warmRms = rmsOfTone(200.0)
        val harshRms = rmsOfTone(3600.0)
        assertTrue("200 Hz warm band ($warmRms) should be stronger than 3600 Hz harsh band ($harshRms)", warmRms > harshRms * 1.25)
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
    fun voiceCatalogIncludesEdgeNeuralVoicesWithProperMetadata() {
        val female = TtsVoiceCatalog.findVoice(TtsVoiceCatalog.EDGE_FEMALE_VOICE_ID)
        val male = TtsVoiceCatalog.findVoice(TtsVoiceCatalog.EDGE_MALE_VOICE_ID)
        assertEquals(TtsBackendType.EDGE_TTS, female.backend)
        assertEquals(SpeakerGender.FEMALE, female.gender)
        assertEquals(EdgeTtsEngine.DEFAULT_VI_FEMALE_VOICE, TtsVoiceCatalog.edgeVoiceFullName(female.id))

        assertEquals(TtsBackendType.EDGE_TTS, male.backend)
        assertEquals(SpeakerGender.MALE, male.gender)
        assertEquals(EdgeTtsEngine.DEFAULT_VI_MALE_VOICE, TtsVoiceCatalog.edgeVoiceFullName(male.id))

        assertFalse(TtsVoiceCatalog.piperVoices.any { it.backend == TtsBackendType.EDGE_TTS })
        assertEquals(1.35f, TtsSubtitleCoordinator.playbackBaseSpeedFor(TtsBackendType.EDGE_TTS, 1.35f), 0.001f)
    }
}
