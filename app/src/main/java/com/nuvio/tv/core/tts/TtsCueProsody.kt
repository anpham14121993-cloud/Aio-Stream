package com.nuvio.tv.core.tts

/**
 * Lightweight cue-level prosody analyzer derived from subtitle punctuation and optional
 * `[E:emotion]` metadata tags. Drives client-side DSP shaping on Google Translate MP3s
 * (subtle speed, volume, pitch & warm cinema voice EQ).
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
    val pitchShiftRatio: Float = 1.0f
) {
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
                pitchShiftRatio = 1.024f
            )
            CueMood.QUESTION -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.01f,
                gainMultiplier = 1.03f,
                pitchShiftRatio = 1.016f
            )
            CueMood.SOFT_SAD -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.93f,
                gainMultiplier = 0.90f,
                pitchShiftRatio = 0.976f
            )
            CueMood.DRAMATIC_HEAVY -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.96f,
                gainMultiplier = 1.04f,
                pitchShiftRatio = 0.982f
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
