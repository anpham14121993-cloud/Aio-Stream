package com.nuvio.tv.core.tts

import kotlin.math.roundToInt

/**
 * Lightweight cue-level prosody analyzer derived from subtitle punctuation and optional
 * `[E:emotion]` metadata tags. Drives:
 *  - Hướng 1 DSP shaping on Google Translate MP3s (subtle speed, volume, pitch & warm voice EQ)
 *  - Native SSML `<prosody rate pitch volume>` on Microsoft Edge TTS Neural voices
 */
enum class CueMood {
    NEUTRAL,
    EXCITED_URGENT,
    QUESTION,
    SOFT_SAD,
    DRAMATIC_HEAVY
}

data class CueProsodyProfile(
    val mood: CueMood = CueMood.NEUTRAL,
    /** Relative playback speed multiplier applied on top of user's base speed. */
    val speedMultiplier: Float = 1.0f,
    /** Relative linear gain multiplier (e.g. 1.12f = +1 dB for urgent lines). */
    val gainMultiplier: Float = 1.0f,
    /** Subtle pitch ratio for DSP path (tightly bounded in 0.97..1.03 to avoid robotic artifacts). */
    val pitchShiftRatio: Float = 1.0f,
    /** SSML rate delta percentage for Edge TTS (e.g. +6 -> "+6%"). */
    val edgeRateDeltaPercent: Int = 0,
    /** SSML pitch delta in Hz for Edge TTS (e.g. +3 -> "+3Hz"). */
    val edgePitchDeltaHz: Int = 0,
    /** SSML volume delta percentage for Edge TTS (e.g. +8 -> "+8%"). */
    val edgeVolumeDeltaPercent: Int = 0
) {
    fun edgeRateAttr(baseSpeechSpeed: Float = 1.0f): String {
        val basePct = ((baseSpeechSpeed.coerceIn(0.6f, 2.0f) - 1.0f) * 100f).roundToInt()
        val total = (basePct + edgeRateDeltaPercent).coerceIn(-40, 100)
        return if (total >= 0) "+$total%" else "$total%"
    }

    fun edgePitchAttr(): String {
        val clamped = edgePitchDeltaHz.coerceIn(-12, 12)
        return if (clamped >= 0) "+${clamped}Hz" else "${clamped}Hz"
    }

    fun edgeVolumeAttr(): String {
        val clamped = edgeVolumeDeltaPercent.coerceIn(-25, 25)
        return if (clamped >= 0) "+$clamped%" else "$clamped%"
    }

    companion object {
        val NEUTRAL = CueProsodyProfile()
    }
}

object TtsCueProsodyAnalyzer {

    fun analyze(
        speakableText: String,
        emotionTag: String? = null,
        expressiveEnabled: Boolean = true
    ): CueProsodyProfile {
        if (!expressiveEnabled || speakableText.isBlank()) {
            return CueProsodyProfile.NEUTRAL
        }

        val mood = classifyMood(speakableText.trim(), emotionTag?.trim()?.lowercase())
        return when (mood) {
            CueMood.EXCITED_URGENT -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.06f,
                gainMultiplier = 1.12f,
                pitchShiftRatio = 1.024f,
                edgeRateDeltaPercent = 6,
                edgePitchDeltaHz = 3,
                edgeVolumeDeltaPercent = 8
            )
            CueMood.QUESTION -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.01f,
                gainMultiplier = 1.03f,
                pitchShiftRatio = 1.016f,
                edgeRateDeltaPercent = 1,
                edgePitchDeltaHz = 3,
                edgeVolumeDeltaPercent = 0
            )
            CueMood.SOFT_SAD -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.93f,
                gainMultiplier = 0.90f,
                pitchShiftRatio = 0.976f,
                edgeRateDeltaPercent = -7,
                edgePitchDeltaHz = -3,
                edgeVolumeDeltaPercent = -8
            )
            CueMood.DRAMATIC_HEAVY -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.96f,
                gainMultiplier = 1.04f,
                pitchShiftRatio = 0.982f,
                edgeRateDeltaPercent = -4,
                edgePitchDeltaHz = -2,
                edgeVolumeDeltaPercent = 4
            )
            CueMood.NEUTRAL -> CueProsodyProfile.NEUTRAL
        }
    }

    private fun classifyMood(text: String, emotion: String?): CueMood {
        if (!emotion.isNullOrEmpty()) {
            when {
                emotion.contains("angry") || emotion.contains("shout") ||
                    emotion.contains("excit") || emotion.contains("urgent") ||
                    emotion.contains("happy") || emotion.contains("cheer") -> return CueMood.EXCITED_URGENT
                emotion.contains("sad") || emotion.contains("whisper") ||
                    emotion.contains("soft") || emotion.contains("cry") ||
                    emotion.contains("calm") -> return CueMood.SOFT_SAD
                emotion.contains("fear") || emotion.contains("serious") ||
                    emotion.contains("tense") || emotion.contains("dark") -> return CueMood.DRAMATIC_HEAVY
                emotion.contains("curious") || emotion.contains("question") -> return CueMood.QUESTION
            }
        }

        val endsExclaim = text.endsWith("!") || text.contains("?!") || text.contains("!?")
        val endsQuestion = text.endsWith("?")
        val hasEllipsis = text.contains("...") || text.contains("…")

        return when {
            endsExclaim -> CueMood.EXCITED_URGENT
            endsQuestion -> CueMood.QUESTION
            hasEllipsis -> CueMood.SOFT_SAD
            else -> CueMood.NEUTRAL
        }
    }
}
