package com.nuvio.tv.core.tts

/**
 * Lightweight cue-level prosody analyzer derived from subtitle punctuation, Vietnamese
 * conversational cues, and optional `[E:emotion]` metadata tags. Drives client-side DSP shaping
 * on Google Translate MP3s (speed, volume, pitch, end-of-sentence intonation contour & EQ).
 */
enum class CueMood {
    NEUTRAL,
    LIVELY_SHORT,
    EXCITED_URGENT,
    QUESTION,
    SOFT_SAD,
    DRAMATIC_HEAVY
}

data class CueProsodyProfile(
    val mood: CueMood = CueMood.NEUTRAL,
    /** Relative playback speed multiplier applied on top of user's base speed. */
    val speedMultiplier: Float = 1.0f,
    /** Relative linear gain multiplier (e.g. 1.18f = +1.4 dB for urgent lines). */
    val gainMultiplier: Float = 1.0f,
    /** Subtle pitch ratio for DSP path (combined with base warmth pitch within safe bounds). */
    val pitchShiftRatio: Float = 1.0f,
    /** Smooth end-of-sentence pitch glide over the final ~38% of the clip (`[-0.08, +0.08]`). */
    val pitchContourDelta: Float = 0.0f,
    /** Smooth end-of-sentence volume contour target over the final ~35% of the clip. */
    val tailGainEnd: Float = 1.0f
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
                speedMultiplier = 1.12f,
                gainMultiplier = 1.18f,
                pitchShiftRatio = 1.065f,
                pitchContourDelta = 0.025f,
                tailGainEnd = 1.06f
            )
            CueMood.QUESTION -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.03f,
                gainMultiplier = 1.08f,
                pitchShiftRatio = 1.045f,
                pitchContourDelta = 0.055f,
                tailGainEnd = 1.06f
            )
            CueMood.SOFT_SAD -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.87f,
                gainMultiplier = 0.86f,
                pitchShiftRatio = 0.955f,
                pitchContourDelta = -0.045f,
                tailGainEnd = 0.84f
            )
            CueMood.DRAMATIC_HEAVY -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.91f,
                gainMultiplier = 1.10f,
                pitchShiftRatio = 0.960f,
                pitchContourDelta = -0.030f,
                tailGainEnd = 0.92f
            )
            CueMood.LIVELY_SHORT -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.04f,
                gainMultiplier = 1.05f,
                pitchShiftRatio = 1.020f,
                pitchContourDelta = 0.012f,
                tailGainEnd = 1.02f
            )
            CueMood.NEUTRAL -> CueProsodyProfile(
                mood = CueMood.NEUTRAL,
                pitchContourDelta = -0.015f,
                tailGainEnd = 0.96f
            )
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

        when {
            endsExclaim -> return CueMood.EXCITED_URGENT
            endsQuestion -> return CueMood.QUESTION
            hasEllipsis -> return CueMood.SOFT_SAD
        }

        val cleanLower = text.lowercase().trimEnd('.', ',', ':').trim()
        if (DRAMATIC_PHRASES.any { cleanLower.contains(it) }) {
            return CueMood.DRAMATIC_HEAVY
        }
        if (SOFT_SAD_PHRASES.any { cleanLower.contains(it) }) {
            return CueMood.SOFT_SAD
        }
        if (QUESTION_ENDINGS.any { cleanLower.endsWith(it) }) {
            return CueMood.QUESTION
        }
        if (cleanLower.length in 2..20 && !cleanLower.contains('\n')) {
            return CueMood.LIVELY_SHORT
        }
        return CueMood.NEUTRAL
    }

    private val DRAMATIC_PHRASES = listOf(
        "nguy hiểm",
        "cẩn thận",
        "dừng lại",
        "không thể nào",
        "chết tiệt",
        "chạy mau",
        "cứu với"
    )

    private val SOFT_SAD_PHRASES = listOf(
        "xin lỗi",
        "đừng lo",
        "tạm biệt",
        "vĩnh biệt",
        "nhớ anh",
        "nhớ em",
        "buồn quá",
        "đáng tiếc"
    )

    private val QUESTION_ENDINGS = listOf(
        " phải không",
        " được không",
        " có phải",
        " sao",
        " hả",
        " à",
        " nhỉ",
        " thế à",
        " vậy à",
        " gì vậy",
        " ai vậy",
        " đâu rồi"
    )
}
