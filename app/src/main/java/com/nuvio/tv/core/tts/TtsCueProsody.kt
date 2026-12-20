package com.nuvio.tv.core.tts

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Lightweight cue-level prosody analyzer derived from subtitle punctuation, Vietnamese
 * conversational cues, and optional `[E:emotion]` metadata tags. Drives client-side DSP shaping
 * on Google Translate MP3s (speed, volume, natural pauses, gentle onset, pitch & EQ).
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
    /** Relative linear gain multiplier (e.g. 1.16f = +1.3 dB for urgent lines). */
    val gainMultiplier: Float = 1.0f,
    /** Subtle pitch ratio for DSP path (combined with base warmth pitch within safe bounds). */
    val pitchShiftRatio: Float = 1.0f,
    /** Smooth end-of-sentence pitch glide over the final ~38% of the clip (`[-0.08, +0.08]`). */
    val pitchContourDelta: Float = 0.0f,
    /** Smooth end-of-sentence volume contour target over the final ~35% of the clip. */
    val tailGainEnd: Float = 1.0f,
    /** Milliseconds to expand (`> 0`) or tighten (`< 0`) internal quiet valleys between clauses. */
    val internalPauseDeltaMs: Int = 0,
    /** Natural breathing pause appended after this clip before the next sentence begins. */
    val postPauseMs: Int = 48,
    /** Gentle conversational attack envelope duration (ms) at the start of the utterance. */
    val headSoftAttackMs: Int = 0
) {
    companion object {
        val NEUTRAL = CueProsodyProfile()
    }
}

object TtsCueProsodyAnalyzer {
    // Subtle deterministic per-sentence variation constants (zero pitch change).
    const val SENTENCE_SPEED_VARIATION_MAX = 0.0125f // ±1.25% (within ±1–1.5%)
    const val SENTENCE_GAIN_VARIATION_MAX_DB = 0.5f  // ±0.5 dB

    fun analyze(
        speakableText: String,
        emotionTag: String? = null,
        expressiveEnabled: Boolean = true,
        hasEllipsis: Boolean = false
    ): CueProsodyProfile {
        if (!expressiveEnabled || speakableText.isBlank()) {
            return CueProsodyProfile.NEUTRAL
        }

        val trimmed = speakableText.trim()
        val mood = classifyMood(
            text = trimmed,
            emotion = emotionTag?.trim()?.lowercase(),
            hasEllipsis = hasEllipsis
        )

        // Deterministic FNV-1a seeded variation from text content (same sentence => same result).
        val h1 = fnv1aMixed(trimmed)
        val h2 = mixHash(h1 xor 0x517cc1b7)
        val h3 = mixHash(h2 xor 0x27d4eb2d.toInt())
        val u = unitSigned(h1)
        val v = unitSigned(h2)
        val w = unitSigned(h3)

        val speedFactor = 1.0f + u * SENTENCE_SPEED_VARIATION_MAX
        val gainDbDelta = v * SENTENCE_GAIN_VARIATION_MAX_DB
        val gainFactor = 10.0.pow(gainDbDelta.toDouble() / 20.0).toFloat()

        val base = when (mood) {
            CueMood.EXCITED_URGENT -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.09f,
                gainMultiplier = 1.16f,
                pitchShiftRatio = 1.025f,
                pitchContourDelta = 0.016f,
                tailGainEnd = 1.06f,
                internalPauseDeltaMs = -25,
                postPauseMs = 85,
                headSoftAttackMs = 35
            )
            CueMood.QUESTION -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.02f,
                gainMultiplier = 1.06f,
                pitchShiftRatio = 1.016f,
                pitchContourDelta = 0.030f,
                tailGainEnd = 1.05f,
                internalPauseDeltaMs = 45,
                postPauseMs = 195,
                headSoftAttackMs = 65
            )
            CueMood.SOFT_SAD -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.91f,
                gainMultiplier = 0.90f,
                pitchShiftRatio = 0.980f,
                pitchContourDelta = -0.024f,
                tailGainEnd = 0.87f,
                internalPauseDeltaMs = 85,
                postPauseMs = 245,
                headSoftAttackMs = 90
            )
            CueMood.DRAMATIC_HEAVY -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 0.93f,
                gainMultiplier = 1.08f,
                pitchShiftRatio = 0.984f,
                pitchContourDelta = -0.020f,
                tailGainEnd = 0.93f,
                internalPauseDeltaMs = 75,
                postPauseMs = 215,
                headSoftAttackMs = 90
            )
            CueMood.LIVELY_SHORT -> CueProsodyProfile(
                mood = mood,
                speedMultiplier = 1.03f,
                gainMultiplier = 1.04f,
                pitchShiftRatio = 1.010f,
                pitchContourDelta = 0.008f,
                tailGainEnd = 1.02f,
                internalPauseDeltaMs = 15,
                postPauseMs = 105,
                headSoftAttackMs = 35
            )
            CueMood.NEUTRAL -> CueProsodyProfile(
                mood = CueMood.NEUTRAL,
                pitchContourDelta = -0.010f,
                tailGainEnd = 0.97f,
                internalPauseDeltaMs = 35,
                postPauseMs = 135,
                headSoftAttackMs = 65
            )
        }

        val pauseJitter = when (mood) {
            CueMood.EXCITED_URGENT -> 12
            CueMood.LIVELY_SHORT -> 14
            CueMood.QUESTION -> 18
            CueMood.NEUTRAL -> 18
            CueMood.SOFT_SAD, CueMood.DRAMATIC_HEAVY -> 20
        }

        return base.copy(
            speedMultiplier = (base.speedMultiplier * speedFactor).coerceIn(0.86f, 1.14f),
            gainMultiplier = (base.gainMultiplier * gainFactor).coerceIn(0.84f, 1.24f),
            postPauseMs = (base.postPauseMs + (w * pauseJitter).roundToInt()).coerceIn(60, 300)
        )
    }

    private fun fnv1aMixed(text: String): Int {
        var h = 0x811c9dc5.toInt()
        for (ch in text) {
            h = h xor ch.code
            h *= 0x01000193
        }
        return mixHash(h)
    }

    private fun mixHash(x: Int): Int {
        var h = x
        h = h xor (h ushr 16)
        h *= 0x7feb352d
        h = h xor (h ushr 15)
        h *= -0x7b935975 // 0x846ca68b
        h = h xor (h ushr 16)
        return h
    }

    private fun unitSigned(hash: Int): Float =
        ((hash and 0xFFFF).toFloat() / 32767.5f) - 1.0f

    private fun classifyMood(text: String, emotion: String?, hasEllipsis: Boolean): CueMood {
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
        val ellipsisDetected = hasEllipsis || text.contains("...") || text.contains("…")

        when {
            endsExclaim -> return CueMood.EXCITED_URGENT
            endsQuestion -> return CueMood.QUESTION
            ellipsisDetected -> return CueMood.SOFT_SAD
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
