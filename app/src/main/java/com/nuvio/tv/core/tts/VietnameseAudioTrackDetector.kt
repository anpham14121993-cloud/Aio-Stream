package com.nuvio.tv.core.tts

import java.text.Normalizer
import java.util.Locale

data class TtsAudioTrackDescriptor(
    val language: String?,
    val title: String? = null,
    val name: String? = null,
    val isSelected: Boolean = false
)

/**
 * Pure policy that determines whether the currently loaded movie/episode already provides a
 * Vietnamese audio track (or Vietnamese dub/narration stream), used by automatic TTS mode to
 * suppress subtitle narration when Vietnamese audio is already present.
 */
object VietnameseAudioTrackDetector {
    private val UNKNOWN_LANGUAGE_CODES = setOf("und", "unknown", "zxx", "mul", "qaa", "none", "n/a")
    private val SUBTITLE_NOISE_REGEX = Regex("""\b(vietsub|viet\s*[-_]?\s*sub|sub\s*viet|phu\s*de\s*viet)\b""")
    private val AUDIO_TRACK_VIET_WORD_REGEX = Regex("""\b(viet|vie|vn)\b""")
    private val STREAM_DUB_TAG_REGEX = Regex("""(\[|\()\s*(tm|lt)\s*(\]|\))""")

    fun isVietnameseLanguageCode(language: String?): Boolean {
        val norm = language?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-') ?: return false
        if (norm.isEmpty()) return false
        return norm == "vi" ||
            norm == "vie" ||
            norm == "viet" ||
            norm == "vietnamese" ||
            norm.startsWith("vi-")
    }

    fun isExplicitLanguageCode(language: String?): Boolean {
        val norm = language?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (norm.isEmpty()) return false
        return norm !in UNKNOWN_LANGUAGE_CODES
    }

    fun isVietnameseAudioLabel(label: String?): Boolean {
        val folded = foldAsciiLower(label) ?: return false
        val cleaned = SUBTITLE_NOISE_REGEX.replace(folded, " ")
        if (containsVietnameseAudioPhrase(cleaned)) return true
        return AUDIO_TRACK_VIET_WORD_REGEX.containsMatchIn(cleaned)
    }

    fun isVietnameseAudioTrack(track: TtsAudioTrackDescriptor): Boolean {
        if (isVietnameseLanguageCode(track.language)) return true
        if (isVietnameseAudioLabel(track.title)) return true
        if (isVietnameseAudioLabel(track.name)) return true
        return false
    }

    fun hasVietnameseDubStreamHint(
        streamName: String? = null,
        streamDescription: String? = null,
        filename: String? = null
    ): Boolean {
        val combined = listOfNotNull(streamName, streamDescription, filename)
            .joinToString(" ")
        val folded = foldAsciiLower(combined) ?: return false
        val cleaned = SUBTITLE_NOISE_REGEX.replace(folded, " ")
        if (containsVietnameseDubPhrase(cleaned)) return true
        return STREAM_DUB_TAG_REGEX.containsMatchIn(cleaned)
    }

    /**
     * Returns `true` when the movie/stream already has a Vietnamese audio stream so automatic TTS
     * should stay dormant; returns `false` when no Vietnamese audio is detected so automatic TTS
     * should narrate subtitles.
     */
    fun hasVietnameseAudio(
        audioTracks: List<TtsAudioTrackDescriptor>,
        streamName: String? = null,
        streamDescription: String? = null,
        filename: String? = null
    ): Boolean {
        if (audioTracks.any { isVietnameseAudioTrack(it) }) {
            return true
        }
        // When the container declares explicit non-Vietnamese audio language codes (e.g. "en", "ja"),
        // trust the container's audio tracks rather than noisy release/addon names.
        val hasExplicitAudioLanguage = audioTracks.any { isExplicitLanguageCode(it.language) }
        if (audioTracks.isNotEmpty() && hasExplicitAudioLanguage) {
            return false
        }
        // Single-track web/HLS streams often tag audio as "und"/null; fall back to explicit Vietnamese
        // dub/narration markers in the stream metadata so we don't narrate over an already-dubbed movie.
        return hasVietnameseDubStreamHint(
            streamName = streamName,
            streamDescription = streamDescription,
            filename = filename
        )
    }

    private fun containsVietnameseAudioPhrase(text: String): Boolean =
        "tieng viet" in text ||
            "vietnamese" in text ||
            containsVietnameseDubPhrase(text)

    private fun containsVietnameseDubPhrase(text: String): Boolean =
        "thuyet minh" in text ||
            "thuyetminh" in text ||
            "long tieng" in text ||
            "longtieng" in text ||
            "vietdub" in text ||
            "viet dub" in text ||
            "audio viet" in text ||
            "giong viet" in text

    private fun foldAsciiLower(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val nfd = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (ch in nfd) {
            if (ch in '\u0300'..'\u036f') continue
            when (ch) {
                'đ', 'Đ' -> sb.append('d')
                else -> sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
    }
}
