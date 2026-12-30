package com.nuvio.tv.core.tts

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import com.nuvio.tv.ui.screens.player.SubtitleSyncCue
import com.nuvio.tv.ui.screens.player.TtsSubtitleTextDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import java.nio.ByteBuffer
import java.nio.ByteOrder

class TtsVoiceCatalogAndProcessorTest {

    @Test
    fun audioTapProcessorIsInactiveUntilDualVoiceTapEnabled() {
        val processor = TtsAudioTapProcessor(VoicePitchAnalyzer()) { 0L }
        assertFalse(processor.isTapActive)
        assertFalse(processor.isActive())
        processor.isTapActive = true
        // Without onConfigure having set a valid AudioFormat, BaseAudioProcessor.isActive() remains false.
        assertFalse(processor.isActive())
    }

    @Test
    fun assDialogueParserExtractsMkvBlockAndExternalScriptCues() {
        val rawBlock = "1,0,Default,,0,0,0,,{\\pos(100,200)\\i1}Xin chào{\\i0}\\Nbạn khỏe không?"
        assertEquals("Xin chào bạn khỏe không?", AssDialogueParser.parseMatroskaDialogueText(rawBlock))

        val script = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.00,0:00:08.50,Default,,0,0,0,,Dòng một\NDòng hai
            Dialogue: 0,0:00:05.05,0:00:09.00,Default,,0,0,0,,{\b1}Ghi chú{\b0}
            Dialogue: 0,0:00:10.00,0:00:12.25,Default,,0,0,0,,Câu tiếp theo
        """.trimIndent()
        val parsed = AssDialogueParser.parseAssScript(script)
        assertEquals(2, parsed.size)
        assertEquals(5000L, parsed[0].startTimeMs)
        assertEquals(9000L, parsed[0].endTimeMs)
        assertEquals("Dòng một Dòng hai\nGhi chú", parsed[0].text)
        assertEquals(10000L, parsed[1].startTimeMs)
        assertEquals(12250L, parsed[1].endTimeMs)
        assertEquals("Câu tiếp theo", parsed[1].text)
    }

    @Test
    fun mergeSimultaneousCuesCombinesOverlappingLines() {
        val cues = listOf(
            SubtitleSyncCue(1000L, 2500L, "Câu 1"),
            SubtitleSyncCue(1050L, 3000L, "Câu 2"),
            SubtitleSyncCue(5000L, 6000L, "Câu 3")
        )
        val merged = AssDialogueParser.mergeSimultaneousCues(cues)
        assertEquals(2, merged.size)
        assertEquals("Câu 1\nCâu 2", merged[0].text)
        assertEquals(3000L, merged[0].endTimeMs)
    }

    @Test
    fun androidIcuSafeRegexesAndNormalizationWork() {
        // Reflectively inspect all Regex patterns on TTS singletons so an accidental unescaped '}'
        // (valid on OpenJDK JVM, fatal PatternSyntaxException on Android ICU4C) fails CI immediately.
        val singletons = listOf<Any>(AssDialogueParser, VietnameseTextNormalizer, VietnameseAudioTrackDetector)
        val regexes = mutableListOf<Regex>()
        for (target in singletons) {
            for (field in target::class.java.declaredFields) {
                field.isAccessible = true
                when (val v = field.get(target)) {
                    is Regex -> regexes += v
                    is List<*> -> v.forEach { item ->
                        if (item is Pair<*, *> && item.first is Regex) {
                            regexes += item.first as Regex
                        }
                    }
                }
            }
        }
        assertFalse(regexes.isEmpty())
        for (rx in regexes) {
            val pat = rx.pattern
            for (i in pat.indices) {
                val c = pat[i]
                if (c == '}' && (i == 0 || pat[i - 1] != '\\')) {
                    val openIdx = pat.lastIndexOf('{', i - 1)
                    val prev = if (openIdx >= 0) pat.substring(openIdx + 1, i) else ""
                    val isQuantifier = prev.isNotEmpty() && prev.all { it.isDigit() || it == ',' }
                    val isUnicodeProp = openIdx >= 2 && pat[openIdx - 2] == '\\' && (pat[openIdx - 1] == 'p' || pat[openIdx - 1] == 'P')
                    assertFalse("Unescaped '}' breaks Android ICU regex in: $pat", !isQuantifier && !isUnicodeProp)
                }
            }
        }

        val normalizer = VietnameseTextNormalizer.parseAndCleanCue(
            "[F][D:100][E:happy] {\\pos(10,20)}Xin chào (cười) [nhạc] {note}"
        )
        assertEquals(SpeakerGender.FEMALE, normalizer.tagGender)
        assertEquals(100L, normalizer.delayMs)
        assertEquals("Xin chào", normalizer.speakableText)
    }

    @Test
    fun wavPcmHeaderParserAndResamplerHandle22050HzMonoAndExtraChunks() {
        val sampleCount = 441
        val dataSize = sampleCount * 2
        val junkPayload = ByteArray(10) { 0x55 }
        val totalBytes = 12 + 8 + 16 + 8 + junkPayload.size + 8 + dataSize
        val wav = ByteArray(totalBytes)
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(totalBytes - 8)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(1) // mono
        bb.putInt(22050)
        bb.putInt(22050 * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("JUNK".toByteArray(Charsets.US_ASCII))
        bb.putInt(junkPayload.size)
        bb.put(junkPayload)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataSize)
        for (i in 0 until sampleCount) {
            bb.putShort(((i % 100) * 150).toShort())
        }

        val parsed = TtsWavPcmHelper.parseWavHeader(wav)
        assertNotNull(parsed)
        assertEquals(22050, parsed!!.sampleRate)
        assertEquals(1, parsed.channelCount)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(dataSize, parsed.dataLength)

        val stereo48k = TtsWavPcmHelper.resamplePcm16To48kStereo(wav, parsed)
        val expectedFrames = ((sampleCount.toLong() * 48000L) / 22050L).toInt()
        assertEquals(expectedFrames * 4, stereo48k.size)
        assertNull(TtsWavPcmHelper.parseWavHeader("ID3\u0003\u0000".toByteArray()))
    }

    @Test
    fun rapidDialogueDeltaSlotAndCueScanPreventSkipsAndDrift() {
        // Incremental / rolling live caption diffing prevents reading the first line twice.
        assertEquals(
            "Tôi ra siêu thị.",
            TtsSubtitleCoordinator.extractDeltaLiveText(
                previousRawText = "Anh đi đâu vậy?",
                newRawText = "Anh đi đâu vậy?\nTôi ra siêu thị.",
                withinWindow = true
            )
        )
        assertEquals(
            "Mua ít đồ.",
            TtsSubtitleCoordinator.extractDeltaLiveText(
                previousRawText = "Anh đi đâu vậy?\nTôi ra siêu thị.",
                newRawText = "Tôi ra siêu thị.\nMua ít đồ.",
                withinWindow = true
            )
        )
        assertEquals(
            "",
            TtsSubtitleCoordinator.extractDeltaLiveText(
                previousRawText = "Anh đi đâu vậy?",
                newRawText = "Anh đi đâu vậy?",
                withinWindow = true
            )
        )

        val rapidA = SubtitleSyncCue(10_000L, 11_400L, "Câu 1")
        val rapidB = SubtitleSyncCue(11_400L, 12_600L, "Câu 2")
        val isolated = SubtitleSyncCue(15_000L, 16_200L, "Câu 3")
        assertEquals(1400L, TtsSubtitleCoordinator.computeTimelineSlotWindowMs(rapidA, rapidB.startTimeMs))
        assertEquals(1950L, TtsSubtitleCoordinator.computeTimelineSlotWindowMs(isolated, 25_000L))

        val cues = listOf(rapidA, rapidB, isolated)
        val triggered = mutableSetOf<String>()
        // Overlapping / pre-cached lead triggers rapidA 150ms ahead when cache is ready
        val firstDue = TtsSubtitleCoordinator.findDueTimelineIndices(
            cues = cues,
            posMs = 9_850L,
            leadMs = 180L,
            lateWindowMs = 2400L,
            triggeredKeys = triggered,
            hasPrefetchedClip = { it == TtsSubtitleCoordinator.cueKeyFor(rapidA, 0) }
        )
        assertEquals(listOf(0), firstDue)
        triggered += TtsSubtitleCoordinator.cueKeyFor(rapidA, 0)

        // When tick arrives right at rapidB while queue wasn't triggered earlier, chronological scan catches rapidB
        val secondDue = TtsSubtitleCoordinator.findDueTimelineIndices(
            cues = cues,
            posMs = 11_420L,
            leadMs = 180L,
            lateWindowMs = 2400L,
            triggeredKeys = triggered,
            hasPrefetchedClip = { true }
        )
        assertEquals(listOf(1), secondDue)

        // Streaming cue index shifts must not invalidate prefetched/triggered cue keys
        assertEquals(
            TtsSubtitleCoordinator.cueKeyFor(rapidB, 1),
            TtsSubtitleCoordinator.cueKeyFor(rapidB, 4)
        )
    }

    @Test
    fun silenceTailAdaptiveSpeedAndEmbeddedDecodingWork() {
        val rawPcm = ByteArray(100) { 0x12 }
        val padded = TtsWavPcmHelper.appendSilenceTail(
            pcmBytes = rawPcm,
            sampleRate = 22_050,
            channelCount = 1,
            tailMs = 96L
        )
        val expectedTailBytes = ((22_050L * 96L) / 1_000L).toInt() * 2
        assertEquals(rawPcm.size + expectedTailBytes, padded.size)
        for (i in rawPcm.size until padded.size) {
            assertEquals(0.toByte(), padded[i])
        }

        // Persistent 48kHz stereo decoder handles both 1.0x direct resample and WSOLA stretched WAVs
        val wav22kSampleCount = 4410 // 200ms @ 22050Hz mono
        val wav22kDataSize = wav22kSampleCount * 2
        val wav22k = ByteArray(44 + wav22kDataSize)
        val wbb = ByteBuffer.wrap(wav22k).order(ByteOrder.LITTLE_ENDIAN)
        wbb.put("RIFF".toByteArray(Charsets.US_ASCII))
        wbb.putInt(36 + wav22kDataSize)
        wbb.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        wbb.putInt(16)
        wbb.putShort(1)
        wbb.putShort(1)
        wbb.putInt(22050)
        wbb.putInt(22050 * 2)
        wbb.putShort(2)
        wbb.putShort(16)
        wbb.put("data".toByteArray(Charsets.US_ASCII))
        wbb.putInt(wav22kDataSize)
        for (i in 0 until wav22kSampleCount) {
            wbb.putShort((kotlin.math.sin(i * 0.15) * 12000).toInt().toShort())
        }
        val decodedNormal = TtsWavPcmHelper.decodeWavTo48kStereoPcm16(wav22k, speedRatio = 1.0f)
        assertNotNull(decodedNormal)
        assertEquals(((wav22kSampleCount.toLong() * 48_000L) / 22_050L).toInt() * 4, decodedNormal!!.size)
        val decodedFast = TtsWavPcmHelper.decodeWavTo48kStereoPcm16(wav22k, speedRatio = 1.30f)
        assertNotNull(decodedFast)
        assertTrue(decodedFast!!.size < decodedNormal.size)

        // Embedded MatroskaExtractor SUBRIP_PREFIX ("1\n00:00:00,000 --> 00:00:03,500\n...") strips index & timing and extracts duration
        val mkvSrt = "1\n00:00:00,000 --> 00:00:03,500\n<i>Xin chào</i>\nHẹn gặp lại!".toByteArray(Charsets.UTF_8)
        val srtCue = TtsSubtitleTextDecoder.decodeRawSample(
            mimeType = androidx.media3.common.MimeTypes.APPLICATION_SUBRIP,
            codecs = null,
            bytes = mkvSrt,
            offset = 0,
            length = mkvSrt.size,
            startTimeUs = 12_500_000L
        )
        assertNotNull(srtCue)
        assertEquals(12_500L, srtCue!!.startTimeMs)
        assertEquals(16_000L, srtCue.endTimeMs)
        assertEquals("Xin chào\nHẹn gặp lại!", srtCue.text)

        // Numeric dialogue lines AFTER timestamp must never be stripped as cue indices
        val numericSrt = "1\n00:00:00,000 --> 00:00:02,000\n100".toByteArray(Charsets.UTF_8)
        assertEquals(
            "100",
            TtsSubtitleTextDecoder.decodeRawSample(
                mimeType = androidx.media3.common.MimeTypes.APPLICATION_SUBRIP,
                codecs = null,
                bytes = numericSrt,
                offset = 0,
                length = numericSrt.size,
                startTimeUs = 1_000_000L
            )?.text
        )

        val vttBytes = "WEBVTT\n\n00:00:12.000 --> 00:00:14.000\n<c.cyan>Tất cả ổn chứ?</c>".toByteArray(Charsets.UTF_8)
        val vttCue = TtsSubtitleTextDecoder.decodeRawSample(
            mimeType = androidx.media3.common.MimeTypes.TEXT_VTT,
            codecs = null,
            bytes = vttBytes,
            offset = 0,
            length = vttBytes.size,
            startTimeUs = 12_000_000L
        )
        assertEquals("Tất cả ổn chứ?", vttCue?.text)

        // Both standard ASS Dialogue AND MatroskaExtractor SSA_PREFIX ("Dialogue: Start,End,ReadOrder,...") decode accurately
        val assDiag = "Dialogue: 0,0:00:10.00,0:00:13.00,Default,,0,0,0,,{\\an8}Không sao đâu\\NCố lên!".toByteArray(Charsets.UTF_8)
        val assCue = TtsSubtitleTextDecoder.decodeRawSample(
            mimeType = androidx.media3.common.MimeTypes.TEXT_SSA,
            codecs = null,
            bytes = assDiag,
            offset = 0,
            length = assDiag.size,
            startTimeUs = 10_000_000L
        )
        assertEquals("Không sao đâu Cố lên!", assCue?.text)
        assertEquals(13_000L, assCue?.endTimeMs)

        val mkvAssPrefix = "Dialogue: 0:00:00:00,0:00:02:50,1,0,Default,,0,0,0,,Đừng đi!".toByteArray(Charsets.UTF_8)
        val mkvAssCue = TtsSubtitleTextDecoder.decodeRawSample(
            mimeType = androidx.media3.common.MimeTypes.TEXT_SSA,
            codecs = null,
            bytes = mkvAssPrefix,
            offset = 0,
            length = mkvAssPrefix.size,
            startTimeUs = 5_000_000L
        )
        assertEquals("Đừng đi!", mkvAssCue?.text)
        assertEquals(7_500L, mkvAssCue?.endTimeMs)

        val txText = "Chào buổi tối".toByteArray(Charsets.UTF_8)
        val tx3g = ByteArray(2 + txText.size + 4)
        tx3g[0] = ((txText.size ushr 8) and 0xFF).toByte()
        tx3g[1] = (txText.size and 0xFF).toByte()
        System.arraycopy(txText, 0, tx3g, 2, txText.size)
        val txCue = TtsSubtitleTextDecoder.decodeRawSample(
            mimeType = androidx.media3.common.MimeTypes.APPLICATION_TX3G,
            codecs = null,
            bytes = tx3g,
            offset = 0,
            length = tx3g.size,
            startTimeUs = 5_000_000L
        )
        assertEquals("Chào buổi tối", txCue?.text)

        assertNull(
            TtsSubtitleTextDecoder.decodeRawSample(
                mimeType = androidx.media3.common.MimeTypes.APPLICATION_PGS,
                codecs = null,
                bytes = byteArrayOf(1, 2, 3, 4),
                offset = 0,
                length = 4,
                startTimeUs = 1_000_000L
            )
        )
    }

    @Test
    fun systemVoiceRemovedAndMaxSpeedRaisedToTwoX() {
        assertTrue(TtsVoiceCatalog.voices.none { it.id == "system_tts" })
        assertEquals(
            TtsVoiceCatalog.GOOGLE_VOICE_ID,
            TtsVoiceCatalog.findVoice("system_tts").id
        )
        assertEquals(
            TtsVoiceCatalog.GOOGLE_VOICE_ID,
            TtsVoiceCatalog.findVoice("ngoc_huyen_new").id
        )
        assertEquals(TtsBackendType.VIENEU_VPS, TtsVoiceCatalog.findVoice("vps_lac_phi_s2").backend)
        assertEquals("lac_phi_s2", TtsVoiceCatalog.findVoice("vps_lac_phi_s2").remoteVoiceId)
        assertEquals(TtsBackendType.VIENEU_VPS, TtsVoiceCatalog.findVoice("vps_truc_ly").backend)
        assertEquals("truc_ly", TtsVoiceCatalog.findVoice("vps_truc_ly").remoteVoiceId)
        assertEquals(TtsBackendType.VIENEU_VPS, TtsVoiceCatalog.findVoice("vps_hai_dang").backend)
        assertEquals("hai_dang", TtsVoiceCatalog.findVoice("vps_hai_dang").remoteVoiceId)
        assertEquals(0.7f, TtsPreferencesStore.MIN_SPEECH_SPEED, 0.001f)
        assertEquals(2.0f, TtsPreferencesStore.MAX_SPEECH_SPEED, 0.001f)

        // Both VieNeu VPS WAVs and Google MP3s play at user speed.
        assertEquals(1.5f, TtsSubtitleCoordinator.playbackBaseSpeedFor(TtsBackendType.VIENEU_VPS, 1.5f), 0.001f)
        assertEquals(2.0f, TtsSubtitleCoordinator.playbackBaseSpeedFor(TtsBackendType.GOOGLE_TRANSLATE, 2.0f), 0.001f)

        // VieNeu rawCleanedText keeps English names, acronyms, times and punctuation for sea-g2p.
        val mixedCue = VietnameseTextNormalizer.parseAndCleanCue("[M]{\\an8}<i>Tony Stark</i> gặp FBI lúc 21:45!")
        assertEquals(SpeakerGender.MALE, mixedCue.tagGender)
        assertTrue(mixedCue.rawCleanedText.contains("Tony Stark"))
        assertTrue(mixedCue.rawCleanedText.contains("FBI"))
        assertTrue(mixedCue.rawCleanedText.contains("21:45"))
        assertTrue(mixedCue.rawCleanedText.contains("!"))
        assertFalse(mixedCue.rawCleanedText.contains("<i>"))
        assertFalse(mixedCue.rawCleanedText.contains("\\an8"))

        // Single-lane prefetch planner picks strictly 1 cue at a time for VieNeu VPS.
        val vnCues = listOf(
            SubtitleSyncCue(1_000L, 2_500L, "Câu 1"),
            SubtitleSyncCue(3_000L, 4_500L, "Câu 2")
        )
        assertEquals(
            listOf(0),
            TtsSubtitleCoordinator.selectRollingPrefetchIndices(
                cues = vnCues,
                posMs = 0L,
                nowElapsedMs = 1_000L,
                lookaheadMs = 50_000L,
                maxWindowCues = 14,
                maxConcurrentPrefetches = 1,
                currentInFlightCount = 0,
                isSpeakable = { true },
                isReady = { false },
                isInFlight = { false },
                isTriggered = { false },
                retryAfterElapsedMs = { null }
            )
        )
        assertEquals(
            emptyList<Int>(),
            TtsSubtitleCoordinator.selectRollingPrefetchIndices(
                cues = vnCues,
                posMs = 0L,
                nowElapsedMs = 1_000L,
                lookaheadMs = 50_000L,
                maxWindowCues = 14,
                maxConcurrentPrefetches = 1,
                currentInFlightCount = 1,
                isSpeakable = { true },
                isReady = { false },
                isInFlight = { true },
                isTriggered = { false },
                retryAfterElapsedMs = { null }
            )
        )

        assertEquals(
            2.0f,
            TtsAudioPlayerQueue.computeEffectivePlaybackSpeed(baseSpeed = 2.0f, pendingCount = 0, latenessMs = 0L),
            0.001f
        )
        assertTrue(
            TtsAudioPlayerQueue.computeEffectivePlaybackSpeed(baseSpeed = 2.0f, pendingCount = 2, latenessMs = 1800L) in 2.0f..2.25f
        )
    }

    @Test
    fun googleRollingPrefetchSlidesWindowAndSkipsBackedOffFailures() {
        val cues = (0 until 20).map { idx ->
            val start = (idx + 1) * 1_500L
            SubtitleSyncCue(start, start + 1_200L, "Câu thoại số $idx")
        }
        val keys = cues.mapIndexed { idx, cue -> TtsSubtitleCoordinator.cueKeyFor(cue, idx) }

        val ready = mutableSetOf<String>()
        val inFlight = mutableSetOf<String>()
        val triggered = mutableSetOf<String>()
        val retryAfter = mutableMapOf<String, Long>()

        // Initial rolling wave fills up to 3 concurrent slots starting at cue 0.
        val wave1 = TtsSubtitleCoordinator.selectRollingPrefetchIndices(
            cues = cues,
            posMs = 0L,
            nowElapsedMs = 1_000L,
            lookaheadMs = 45_000L,
            maxWindowCues = 12,
            maxConcurrentPrefetches = 3,
            currentInFlightCount = inFlight.size,
            isSpeakable = { true },
            isReady = { it in ready },
            isInFlight = { it in inFlight },
            isTriggered = { it in triggered },
            retryAfterElapsedMs = { retryAfter[it] }
        )
        assertEquals(listOf(0, 1, 2), wave1)

        // Cue 0 completes, cue 1 fails (backed off until 2500ms), cue 2 still in flight -> window jumps to 3 & 4.
        ready += keys[0]
        retryAfter[keys[1]] = 2_500L
        inFlight += keys[2]
        val wave2 = TtsSubtitleCoordinator.selectRollingPrefetchIndices(
            cues = cues,
            posMs = 500L,
            nowElapsedMs = 1_200L,
            lookaheadMs = 45_000L,
            maxWindowCues = 12,
            maxConcurrentPrefetches = 3,
            currentInFlightCount = inFlight.size,
            isSpeakable = { true },
            isReady = { it in ready },
            isInFlight = { it in inFlight },
            isTriggered = { it in triggered },
            retryAfterElapsedMs = { retryAfter[it] }
        )
        assertEquals(listOf(3, 4), wave2)

        // Once backoff expires (nowElapsedMs = 2600ms) and slots open, cue 1 is cleanly retried.
        inFlight.clear()
        ready += keys[2]
        ready += keys[3]
        val retryWave = TtsSubtitleCoordinator.selectRollingPrefetchIndices(
            cues = cues,
            posMs = 1_000L,
            nowElapsedMs = 2_600L,
            lookaheadMs = 45_000L,
            maxWindowCues = 12,
            maxConcurrentPrefetches = 3,
            currentInFlightCount = 0,
            isSpeakable = { true },
            isReady = { it in ready },
            isInFlight = { it in inFlight },
            isTriggered = { it in triggered },
            retryAfterElapsedMs = { retryAfter[it] }
        )
        assertEquals(listOf(1, 4, 5), retryWave)

        // When cue 0 & 1 are triggered and consumed, rolling window of 12 slides forward to include cue 12 & 13.
        triggered += keys[0]
        triggered += keys[1]
        ready.remove(keys[0])
        ready.remove(keys[1])
        for (i in 2..11) ready += keys[i]
        val slidWave = TtsSubtitleCoordinator.selectRollingPrefetchIndices(
            cues = cues,
            posMs = 4_000L,
            nowElapsedMs = 4_000L,
            lookaheadMs = 45_000L,
            maxWindowCues = 12,
            maxConcurrentPrefetches = 3,
            currentInFlightCount = 0,
            isSpeakable = { true },
            isReady = { it in ready },
            isInFlight = { it in inFlight },
            isTriggered = { it in triggered },
            retryAfterElapsedMs = { retryAfter[it] }
        )
        assertEquals(listOf(12, 13), slidWave)
    }

    @Test
    fun automaticTtsDetectsVietnameseAudioAndDefaultsToHidingSubtitles() {
        // Default TTS settings must hide visual subtitles when narrating
        assertTrue(TtsSettingsState().hideSubtitlesOnTts)

        // ISO Vietnamese language codes suppress automatic TTS
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(
                    TtsAudioTrackDescriptor(language = "en", name = "English (AAC 2.0)"),
                    TtsAudioTrackDescriptor(language = "vi", name = "Vietnamese (AAC 2.0)")
                )
            )
        )
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = "vie", name = "Track 1"))
            )
        )
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = "vi-VN", name = "Track 1"))
            )
        )

        // Undetermined audio track with Vietnamese audio label suppresses automatic TTS
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = "und", title = "Thuyết Minh 5.1"))
            )
        )
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = null, name = "Tiếng Việt (AC3)"))
            )
        )

        // Foreign audio tracks enable automatic TTS (Vietsub is subtitles, NOT Vietnamese audio)
        assertFalse(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(
                    TtsAudioTrackDescriptor(language = "en", name = "English"),
                    TtsAudioTrackDescriptor(language = "ja", name = "Japanese")
                ),
                streamName = "Movie.2025.Vietsub.ThuyetMinh"
            )
        )
        assertFalse(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = "und", name = "Vietsub")),
                streamName = "Phim hay Vietsub HD"
            )
        )

        // Single-track web/HLS stream with "und" audio uses explicit Vietnamese dub stream hints
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = listOf(TtsAudioTrackDescriptor(language = "und", name = "Audio 1")),
                streamName = "Hành động 2026 - Thuyết Minh Full HD"
            )
        )
        assertTrue(
            VietnameseAudioTrackDetector.hasVietnameseAudio(
                audioTracks = emptyList(),
                streamDescription = "Nguồn VIP [LT] 1080p"
            )
        )
    }

    @Test
    fun aiSubtitleVpsClientBuildsPayloadAndParsesJobStatus() {
        assertEquals(AiSubtitleSourceLang.JA, AiSubtitleSourceLang.fromCode("ja"))
        assertEquals(AiSubtitleSourceLang.AUTO, AiSubtitleSourceLang.fromCode("unknown"))

        val body = AiSubtitleVpsClient.buildCreateJobJson(
            mediaKey = "tt1234567|S1E2|99",
            streamUrl = "https://example.com/video.mp4",
            headers = mapOf(
                "User-Agent" to "AioStream/1.0",
                "Referer" to "https://example.com/",
                "X-Custom-Token" to "abc",
                "Host" to "bad.example.com",
                "Connection" to "keep-alive"
            ),
            sourceLang = "ja",
            startSec = 125.5,
            audioStreamIndex = 1,
            title = "Attack on Titan - Episode 2"
        )
        assertTrue(body.contains("\"source_lang\":\"ja\""))
        assertTrue(body.contains("\"target_lang\":\"vi\""))
        assertTrue(body.contains("\"audio_stream_index\":1"))
        assertTrue(body.contains("User-Agent"))
        assertTrue(body.contains("X-Custom-Token"))
        assertFalse(body.contains("\"Host\""))
        assertFalse(body.contains("\"Connection\""))

        val parsed = AiSubtitleVpsClient.parseJobStatusJson(
            """
            {
              "job_id": "abc123def456",
              "status": "running",
              "detected_lang": "ja",
              "revision": 2,
              "cue_count": 48,
              "ready_from_sec": 180.0,
              "ready_to_sec": 360.0,
              "duration_sec": 1440.0,
              "completed_chunks": 2,
              "total_chunks": 8,
              "cached": false,
              "error": null,
              "retryable_with_tap": true
            }
            """.trimIndent()
        )
        assertEquals("abc123def456", parsed.jobId)
        assertEquals("running", parsed.status)
        assertEquals("ja", parsed.detectedLang)
        assertEquals(2, parsed.revision)
        assertEquals(48, parsed.cueCount)
        assertTrue(parsed.retryableWithTap)
        assertFalse(parsed.isTerminal)
        assertNull(parsed.error)

        val pcmResp = AiSubtitleVpsClient.parsePcmChunkResponseJson(
            """
            {
              "detected_lang": "en",
              "ms": 410,
              "cues": [
                {"start": 10.5, "end": 12.2, "text": "Xin chào."}
              ]
            }
            """.trimIndent()
        )
        assertEquals("en", pcmResp.detectedLang)
        assertEquals(410, pcmResp.ms)
        assertEquals(1, pcmResp.cues.size)
        assertEquals(10_500L, pcmResp.cues[0].startTimeMs)
        assertEquals(12_200L, pcmResp.cues[0].endTimeMs)
    }

    @Test
    fun aiSubtitleAudioTapCollectorResamplesDropsSilenceAndFlushesOnPause() {
        val emitted = ArrayList<TapPcmChunk>()
        val collector = AiSubtitleAudioTapCollector { emitted.add(it) }

        // 1. Pure silence (3s @ 48kHz stereo PCM16) must produce zero chunks
        val silenceFrames = 48_000 * 3
        val silBuf = ByteBuffer.allocate(silenceFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
        collector.ingestPcm(silBuf, 48_000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT, 0L)
        assertTrue(emitted.isEmpty())

        // 2. Speech (1.6s sine @ 48kHz stereo) followed by silence (0.4s) flushes on pause
        val speechFrames = (48_000 * 1.6).toInt()
        val tailSilFrames = (48_000 * 0.4).toInt()
        val buf = ByteBuffer.allocate((speechFrames + tailSilFrames) * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until speechFrames) {
            val s = (kotlin.math.sin(2.0 * Math.PI * 300.0 * i / 48_000.0) * 12_000.0).toInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        for (i in 0 until tailSilFrames) {
            buf.putShort(0)
            buf.putShort(0)
        }
        buf.flip()
        collector.ingestPcm(buf, 48_000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT, 5_000L)
        assertEquals(1, emitted.size)
        assertEquals(5_000L, emitted[0].startMediaMs)
        assertTrue(emitted[0].durationMs in 1_400L..2_200L)
        assertTrue(emitted[0].pcm16kMonoBytes.size % 2 == 0)

        collector.reset()
    }

    @Test
    fun buildSortedLiveAiTapTimedCuesKeepsBackwardSeekCuesVisible() {
        val outOfOrder = listOf(
            SubtitleSyncCue(474_000L, 476_500L, "Câu cũ trước khi tua"),
            SubtitleSyncCue(152_500L, 155_000L, "Câu mới sau khi tua lùi")
        )
        val timed = com.nuvio.tv.ui.screens.player.buildSortedLiveAiTapTimedCues(outOfOrder)
        assertEquals(2, timed.size)
        assertEquals(152_500_000L, timed[0].startTimeUs)
        assertEquals(474_000_000L, timed[1].startTimeUs)

        val activeAtNewPos = com.nuvio.tv.ui.screens.player.collectActiveSidecarCues(timed, 153_000_000L)
        assertEquals(listOf("Câu mới sau khi tua lùi"), activeAtNewPos.map { it.text?.toString() })
    }

    @Test
    fun hlsPrefetcherPicksAudioOrLowestBandwidthVariant() {
        val masterWithAudio = listOf(
            "#EXTM3U",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="alt",DEFAULT=NO,URI="audio_alt.m3u8"""",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="main",DEFAULT=YES,URI="audio_def.m3u8"""",
            "#EXT-X-STREAM-INF:BANDWIDTH=4000000",
            "1080p.m3u8"
        )
        assertEquals(
            "https://cdn.test/hls/audio_def.m3u8",
            AiSubtitleClientHlsPrefetcher.pickMasterVariant(masterWithAudio, "https://cdn.test/hls/master.m3u8")
        )

        val masterVideoOnly = listOf(
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=4500000",
            "1080p.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=750000",
            "360p.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=1800000",
            "720p.m3u8"
        )
        assertEquals(
            "https://cdn.test/hls/360p.m3u8",
            AiSubtitleClientHlsPrefetcher.pickMasterVariant(masterVideoOnly, "https://cdn.test/hls/master.m3u8")
        )
    }

    @Test
    fun hlsPrefetcherParsesVodPlaylistAndRejectsLive() {
        val vodLines = listOf(
            "#EXTM3U",
            "#EXT-X-VERSION:6",
            "#EXT-X-MEDIA-SEQUENCE:10",
            """#EXT-X-MAP:URI="init.mp4"""",
            """#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x0000000000000000000000000000000a""",
            "#EXT-X-BYTERANGE:1024@64",
            "#EXTINF:6.0,",
            "seg0.m4s",
            "#EXTINF:5.5,",
            "seg1.m4s",
            "#EXT-X-ENDLIST"
        )
        val parsed = AiSubtitleClientHlsPrefetcher.parseVodMediaPlaylist(vodLines, "https://cdn.test/v/index.m3u8")
        assertNotNull(parsed)
        assertEquals(10L, parsed!!.mediaSequence)
        assertEquals(true, parsed.isFmp4)
        assertEquals(2, parsed.segments.size)
        assertEquals("https://cdn.test/v/init.mp4", parsed.segments[0].mapUrl)
        assertEquals("https://cdn.test/v/key.bin", parsed.segments[0].keyUrl)
        assertEquals("AES-128", parsed.segments[0].keyMethod)
        assertEquals(64L to 1024L, parsed.segments[0].byteRange)
        assertEquals(6.0, parsed.segments[1].startSec, 0.001)
        assertEquals(11.5, parsed.totalDurationSec, 0.001)

        val liveLines = listOf("#EXTM3U", "#EXTINF:6.0,", "seg0.ts")
        assertNull(AiSubtitleClientHlsPrefetcher.parseVodMediaPlaylist(liveLines, "https://cdn.test/live.m3u8"))
    }

    @Test
    fun hlsPrefetcherUnwrapsDisguisedTsAndFmp4Segments() {
        val fakePngPrefix = ByteArray(100) { 0x11 }
        val tsPayload = ByteArray(564)
        tsPayload[0] = 0x47
        tsPayload[188] = 0x47
        tsPayload[376] = 0x47
        val unwrappedTs = AiSubtitleClientHlsPrefetcher.unwrapDisguisedSegment(fakePngPrefix + tsPayload, isFmp4 = false)
        assertEquals(564, unwrappedTs.size)
        assertEquals(0x47.toByte(), unwrappedTs[0])

        val fmp4Payload = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(40)
        val unwrappedMp4 = AiSubtitleClientHlsPrefetcher.unwrapDisguisedSegment(fakePngPrefix + fmp4Payload, isFmp4 = true)
        assertEquals(fmp4Payload.size, unwrappedMp4.size)
        assertEquals('f'.code.toByte(), unwrappedMp4[4])
    }

    @Test
    fun hlsPrefetcherSelectsContiguousSegmentsAndMergesWindow() {
        val segs = (0 until 5).map { idx ->
            HlsSegment(idx, idx * 6.0, 6.0, "https://cdn.test/$idx.ts")
        }
        val first = AiSubtitleClientHlsPrefetcher.selectNextChunkSegments(segs, 1, emptySet(), targetSec = 12.0)
        assertEquals(listOf(1, 2), first.map { it.index })

        val afterDone = AiSubtitleClientHlsPrefetcher.selectNextChunkSegments(segs, 1, setOf(1, 2), targetSec = 12.0)
        assertEquals(listOf(3, 4), afterDone.map { it.index })

        val merged = AiSubtitleClientHlsPrefetcher.mergePrefetchedCues(
            existing = listOf(
                SubtitleSyncCue(1_000L, 3_000L, "Cũ giữ lại"),
                SubtitleSyncCue(6_500L, 9_000L, "Cũ trong cửa sổ")
            ),
            incoming = listOf(SubtitleSyncCue(6_200L, 8_800L, "Mới thay thế")),
            windowStartMs = 6_000L,
            windowEndMs = 12_000L
        )
        assertEquals(listOf("Cũ giữ lại", "Mới thay thế"), merged.map { it.text })
    }

    @Test
    @OptIn(UnstableApi::class)
    fun hlsPrefetcherExtractsSegmentsFromInMemoryExoMediaPlaylist() {
        val initSeg = HlsMediaPlaylist.Segment("init.mp4", 0L, 1024L, null, null)
        val seg0 = HlsMediaPlaylist.Segment(
            "seg0.m4s",
            initSeg,
            "",
            6_000_000L,
            0,
            0L,
            null,
            "enc.key",
            "0x01",
            64L,
            2048L,
            false,
            emptyList()
        )
        val seg1 = HlsMediaPlaylist.Segment(
            "seg1.m4s",
            initSeg,
            "",
            5_000_000L,
            0,
            6_000_000L,
            null,
            "enc.key",
            "0x02",
            C.LENGTH_UNSET.toLong(),
            C.LENGTH_UNSET.toLong(),
            false,
            emptyList()
        )
        val control = HlsMediaPlaylist.ServerControl(C.TIME_UNSET, false, C.TIME_UNSET, C.TIME_UNSET, false)
        val vodMp = HlsMediaPlaylist(
            HlsMediaPlaylist.PLAYLIST_TYPE_VOD,
            "https://cdn.example/hls/index.m3u8",
            emptyList(),
            0L,
            false,
            0L,
            false,
            0,
            5L,
            6,
            6_000_000L,
            C.TIME_UNSET,
            false,
            true,
            false,
            null,
            listOf(seg0, seg1),
            emptyList(),
            control,
            emptyMap(),
            emptyList()
        )
        val parsed = AiSubtitleClientHlsPrefetcher.extractParsedVodHlsFromMediaPlaylist(vodMp)
        assertNotNull(parsed)
        assertEquals(5L, parsed!!.mediaSequence)
        assertEquals(true, parsed.isFmp4)
        assertEquals(2, parsed.segments.size)
        assertEquals(11.0, parsed.totalDurationSec, 0.001)
        assertEquals("https://cdn.example/hls/init.mp4", parsed.segments[0].mapUrl)
        assertEquals("https://cdn.example/hls/seg0.m4s", parsed.segments[0].url)
        assertEquals("https://cdn.example/hls/enc.key", parsed.segments[0].keyUrl)
        assertEquals("AES-128", parsed.segments[0].keyMethod)
        assertEquals("0x01", parsed.segments[0].keyIvHex)
        assertEquals(64L to 2048L, parsed.segments[0].byteRange)
        assertNull(parsed.segments[1].byteRange)
        assertEquals(6.0, parsed.segments[1].startSec, 0.001)

        val liveMp = HlsMediaPlaylist(
            HlsMediaPlaylist.PLAYLIST_TYPE_UNKNOWN,
            "https://cdn.example/live/index.m3u8",
            emptyList(),
            0L,
            false,
            0L,
            false,
            0,
            1L,
            6,
            6_000_000L,
            C.TIME_UNSET,
            false,
            false,
            false,
            null,
            listOf(seg0),
            emptyList(),
            control,
            emptyMap(),
            emptyList()
        )
        assertNull(AiSubtitleClientHlsPrefetcher.extractParsedVodHlsFromMediaPlaylist(liveMp))
    }

    @Test
    fun mpegTsAudioStripperDropsVideoPacketsAndPreservesPatPmtAudio() {
        fun makeTsPacket(pid: Int, pusi: Boolean, payload: ByteArray): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47.toByte()
            pkt[1] = (((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = 0x10.toByte()
            val copyLen = minOf(payload.size, 184)
            System.arraycopy(payload, 0, pkt, 4, copyLen)
            return pkt
        }

        // PAT pointing program 1 -> PMT PID 0x1000
        val patPayload = byteArrayOf(
            0x00, // pointer_field
            0x00, // table_id PAT
            0xB0.toByte(), 0x0D, // section_length = 13
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xF0.toByte(), 0x00, // program 1 -> PID 0x1000
            0x00, 0x00, 0x00, 0x00 // CRC placeholder
        )
        // PMT declaring H.264 video (0x1B) on PID 0x0100 and AAC audio (0x0F) on PID 0x0101
        val pmtPayload = byteArrayOf(
            0x00, // pointer_field
            0x02, // table_id PMT
            0xB0.toByte(), 0x17, // section_length = 23
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0xE1.toByte(), 0x00, // PCR PID
            0xF0.toByte(), 0x00, // program_info_length = 0
            0x1B, 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00, // video 0x0100
            0x0F, 0xE1.toByte(), 0x01, 0xF0.toByte(), 0x00, // audio 0x0101
            0x00, 0x00, 0x00, 0x00 // CRC placeholder
        )

        val stream = java.io.ByteArrayOutputStream()
        stream.write(makeTsPacket(0x0000, true, patPayload))
        stream.write(makeTsPacket(0x1000, true, pmtPayload))
        repeat(20) { stream.write(makeTsPacket(0x0100, false, byteArrayOf(1, 2, 3, 4))) }
        repeat(6) { stream.write(makeTsPacket(0x0101, false, byteArrayOf(5, 6, 7, 8))) }

        val fullTs = stream.toByteArray()
        val stripped = AiSubtitleClientHlsPrefetcher.stripVideoFromMpegTs(fullTs)
        assertNotNull(stripped)
        // Expected: 1 PAT + 1 PMT + 6 audio = 8 packets (1504 bytes) vs 28 packets (5264 bytes)
        assertEquals(8 * 188, stripped!!.size)
        for (i in 0 until 8) {
            val off = i * 188
            val pid = ((stripped[off + 1].toInt() and 0x1F) shl 8) or (stripped[off + 2].toInt() and 0xFF)
            assertTrue("Unexpected video PID leaked: $pid", pid != 0x0100)
        }
    }

    @Test
    fun blockedHostCacheAndVpsClientOptimizationFieldsWork() {
        AiSubtitleClientHlsPrefetcher.clearBlockedHostsForTests()
        assertTrue(AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked("http://127.0.0.1:8888/proxy.m3u8"))
        assertTrue(AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked("http://192.168.1.50:8080/a.m3u8"))
        assertFalse(AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked("https://cdn.lightspeed.st/ep1/master.m3u8", nowMs = 1_000L))

        AiSubtitleClientHlsPrefetcher.markVpsBlocked("https://cdn.lightspeed.st/ep1/master.m3u8", nowMs = 1_000L)
        assertTrue(AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked("https://cdn.lightspeed.st/ep2/master.m3u8", nowMs = 2_000L))
        assertFalse(
            AiSubtitleClientHlsPrefetcher.isLikelyVpsBlocked(
                "https://cdn.lightspeed.st/ep2/master.m3u8",
                nowMs = 1_000L + AiSubtitleClientHlsPrefetcher.BLOCKED_HOST_TTL_MS + 1L
            )
        )

        val json = AiSubtitleVpsClient.buildCreateJobJson(
            mediaKey = "tt1|S1E1|1",
            streamUrl = "https://cdn.lightspeed.st/ep1/master.m3u8",
            headers = emptyMap(),
            sourceLang = "auto",
            startSec = 0.0,
            audioStreamIndex = 0,
            title = "Manifest - Ep 1",
            cacheOnly = true,
            includeSrt = true
        )
        assertTrue(json.contains("\"cache_only\":true"))
        assertTrue(json.contains("\"include_srt\":true"))

        val parsed = AiSubtitleVpsClient.parseJobStatusJson(
            """
            {
              "job_id": "",
              "status": "cache_miss",
              "cached": false,
              "cache_miss": true,
              "srt": "1\n00:00:01,000 --> 00:00:02,000\nXin chào"
            }
            """.trimIndent()
        )
        assertTrue(parsed.cacheMiss)
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nXin chào", parsed.inlineSrt)
    }

    @Test
    fun tier2StoryboardHelpersAndMultipartRequestBodyWork() {
        assertEquals("00:00:00", AiSubtitleClientHlsPrefetcher.formatStoryboardClock(0.0))
        assertEquals("00:05:12", AiSubtitleClientHlsPrefetcher.formatStoryboardClock(312.7))
        assertEquals("01:01:05", AiSubtitleClientHlsPrefetcher.formatStoryboardClock(3665.0))

        // Opening slice: never capture storyboard (0ms overhead)
        assertFalse(AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(false, 0.0, null))
        // First regular chunk anchors storyboard
        assertTrue(AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(true, 6.0, null))
        // Sparse cadence: skip +26s, capture at >= +48s (e.g. +50s every 2 chunks) or on seek
        assertFalse(AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(true, 32.0, 6.0))
        assertTrue(AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(true, 56.0, 6.0))
        assertTrue(AiSubtitleClientHlsPrefetcher.shouldCaptureTier2Storyboard(true, 120.0, 300.0))

        // Request body: raw octet-stream when no storyboard; multipart when valid JPEG provided
        val audio = ByteArray(2048) { 0x47 }
        val rawBody = AiSubtitleVpsClient.buildMediaChunkRequestBody(audio, "m4a", null)
        assertEquals("application/octet-stream", rawBody.contentType()?.toString())

        val fakeJpeg = ByteArray(1500) { 0x11 }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
        }
        val mpBody = AiSubtitleVpsClient.buildMediaChunkRequestBody(audio, "m4a", fakeJpeg)
        assertTrue(mpBody is okhttp3.MultipartBody)
        val mp = mpBody as okhttp3.MultipartBody
        assertEquals(2, mp.parts.size)
        val disp0 = mp.parts[0].headers?.get("Content-Disposition").orEmpty()
        val disp1 = mp.parts[1].headers?.get("Content-Disposition").orEmpty()
        assertTrue(disp0.contains("name=\"audio\""))
        assertTrue(disp1.contains("name=\"storyboard\""))

        // pickLowestVideoVariant ignores separate audio renditions and selects lowest bandwidth video
        val master = listOf(
            "#EXTM3U",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio.m3u8"""",
            """#EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="aud"""",
            "1080p.m3u8",
            """#EXT-X-STREAM-INF:BANDWIDTH=600000,AUDIO="aud"""",
            "360p.m3u8"
        )
        assertEquals("https://cdn.example.com/v/360p.m3u8", AiSubtitleClientHlsPrefetcher.pickLowestVideoVariant(master, "https://cdn.example.com/v/master.m3u8"))
        val (pickedUrl, isAudioOnly) = AiSubtitleClientHlsPrefetcher.pickMasterVariantWithKind(master, "https://cdn.example.com/v/master.m3u8")
        assertEquals("https://cdn.example.com/v/audio.m3u8", pickedUrl)
        assertTrue(isAudioOnly)
    }
}
