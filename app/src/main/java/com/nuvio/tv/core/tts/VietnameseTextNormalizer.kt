package com.nuvio.tv.core.tts

import java.text.Normalizer

data class ParsedSubtitleCueText(
    val speakableText: String,
    val tagGender: SpeakerGender = SpeakerGender.UNSPECIFIED,
    val delayMs: Long = 0L,
    val emotion: String? = null,
    val hasEllipsis: Boolean = false,
    val phrasedText: String = speakableText,
    val rawCleanedText: String = speakableText
)

/**
 * Subtitle cue sanitizer and Vietnamese text normalizer (`Lb36` / `Lmm` parity).
 * Extracts `[M]` / `[F]` / `[D:ms]` / `[E:emotion]` metadata tags, strips formatting markup,
 * and converts numbers, dates, times, percentages, currencies, and common abbreviations to spoken Vietnamese.
 */
object VietnameseTextNormalizer {
    private val LEADING_TAGS_REGEX =
        Regex("""^\s*(?:\[([MFmf])\]\s*)?(?:\[D:(\d+)\]\s*)?(?:\[E:([a-zA-Z\s\-]+)\]\s*)?""")
    private val HTML_TAG_REGEX = Regex("""<[^>]*>""")
    private val ASS_OVERRIDE_REGEX = Regex("""\{\\[^\}]*\}""")
    private val STAGE_NOTES_REGEX =
        Regex("""\[.*?\]|\(.*?\)|\{.*?\}|【.*?】|（.*?）""")
    private val MUSIC_SYMBOLS_REGEX = Regex("""[♪♫♩♬✦★☆•▪▫►◄◆◇■□●○※→←↑↓]""")
    private val SPEAKER_DASH_PREFIX_REGEX = Regex("""(?:^|\n)\s*[-–—]+\s*""")
    private val MULTI_WHITESPACE_REGEX = Regex("""\s+""")

    private val DATE_DMY_REGEX = Regex("""\b(\d{1,2})[/\-](\d{1,2})[/\-](\d{2,4})\b""")
    private val DATE_DM_REGEX = Regex("""\b(\d{1,2})/(\d{1,2})\b""")
    private val TIME_HMS_REGEX = Regex("""\b(\d{1,2}):(\d{2})(?::(\d{2}))?\b""")
    private val TIME_VH_REGEX = Regex("""\b(\d{1,2})[hH](\d{2})?\b""")
    private val CURRENCY_PREFIX_REGEX = Regex("""([\$€£¥₫])\s*(\d+(?:[.,]\d+)?)""")
    private val CURRENCY_SUFFIX_REGEX =
        Regex("""(\d+(?:[.,]\d+)?)\s*(USD|EUR|VND|VNĐ|đ|₫|triệu|tỷ|k)\b""", RegexOption.IGNORE_CASE)
    private val PERCENT_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*%""")
    private val DECIMAL_REGEX = Regex("""\b(\d+)[.,](\d+)\b""")
    private val NUMBER_REGEX = Regex("""(-?\d+)""")

    private val ONES = arrayOf(
        "không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín"
    )

    private val DIGIT_UNIT_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("""(\d+)\s*km/h\b""", RegexOption.IGNORE_CASE) to "$1 ki lô mét trên giờ",
        Regex("""(\d+)\s*m/s\b""", RegexOption.IGNORE_CASE) to "$1 mét trên giây",
        Regex("""(\d+)\s*°C\b""", RegexOption.IGNORE_CASE) to "$1 độ xê",
        Regex("""(\d+)\s*°F\b""", RegexOption.IGNORE_CASE) to "$1 độ ép",
        Regex("""(\d+)\s*km\b""", RegexOption.IGNORE_CASE) to "$1 ki lô mét",
        Regex("""(\d+)\s*cm\b""", RegexOption.IGNORE_CASE) to "$1 xen ti mét",
        Regex("""(\d+)\s*mm\b""", RegexOption.IGNORE_CASE) to "$1 mi li mét",
        Regex("""(\d+)\s*kg\b""", RegexOption.IGNORE_CASE) to "$1 ki lô gam",
        Regex("""(\d+)\s*GB\b""", RegexOption.IGNORE_CASE) to "$1 ghi ga bai",
        Regex("""(\d+)\s*MB\b""", RegexOption.IGNORE_CASE) to "$1 mê ga bai",
        Regex("""(\d+)\s*KB\b""", RegexOption.IGNORE_CASE) to "$1 ki lô bai",
        Regex("""(\d+)\s*kHz\b""", RegexOption.IGNORE_CASE) to "$1 ki lô héc",
        Regex("""(\d+)\s*Hz\b""", RegexOption.IGNORE_CASE) to "$1 héc"
    )

    private val TEXT_UNIT_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("""\bTP\.?\s*HCM\b""", RegexOption.IGNORE_CASE) to "thành phố Hồ Chí Minh",
        Regex("""\bTp\.\s*""", RegexOption.IGNORE_CASE) to "thành phố ",
        Regex("""\bDr\.\s*""", RegexOption.IGNORE_CASE) to "Bác sĩ ",
        Regex("""\bMr\.\s*""", RegexOption.IGNORE_CASE) to "Ông ",
        Regex("""\bMrs\.\s*""", RegexOption.IGNORE_CASE) to "Bà ",
        Regex("""\bMs\.\s*""", RegexOption.IGNORE_CASE) to "Cô ",
        Regex("""\s*&\s*""") to " và ",
        Regex("""\s*\+\s*""") to " cộng "
    )

    private val LOANWORD_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("""\bOK\b""", RegexOption.IGNORE_CASE) to "ô kê",
        Regex("""\bFBI\b""") to "ép bi ai",
        Regex("""\bCIA\b""") to "xi ai ây",
        Regex("""\bDNA\b""", RegexOption.IGNORE_CASE) to "đi en ây",
        Regex("""\bCEO\b""") to "xi i ô",
        Regex("""\bVIP\b""") to "víp",
        Regex("""\bTV\b""") to "ti vi",
        Regex("""\bAI\b""") to "ây ai",
        Regex("""\bGPS\b""") to "gi pi ét"
    )

    fun parseAndCleanCue(rawText: String): ParsedSubtitleCueText {
        if (rawText.isBlank()) return ParsedSubtitleCueText("")

        var tagGender = SpeakerGender.UNSPECIFIED
        var delayMs = 0L
        var emotion: String? = null
        var body = rawText

        val tagMatch = LEADING_TAGS_REGEX.find(body)
        if (tagMatch != null && tagMatch.value.isNotEmpty()) {
            tagGender = when (tagMatch.groupValues[1].uppercase()) {
                "M" -> SpeakerGender.MALE
                "F" -> SpeakerGender.FEMALE
                else -> SpeakerGender.UNSPECIFIED
            }
            delayMs = tagMatch.groupValues[2].toLongOrNull() ?: 0L
            emotion = tagMatch.groupValues[3].trim().takeIf { it.isNotEmpty() }
            body = body.substring(tagMatch.range.last + 1)
        }

        val cleaned = cleanSubtitleFormatting(body)
        if (cleaned.isEmpty()) {
            return ParsedSubtitleCueText("", tagGender, delayMs, emotion)
        }

        val hadEllipsis = cleaned.contains("...") || cleaned.contains("…")
        val normalized = normalizeForSpeech(cleaned)
        val phrased = buildPhrasedText(body)
        return ParsedSubtitleCueText(
            speakableText = normalized,
            tagGender = tagGender,
            delayMs = delayMs,
            emotion = emotion,
            hasEllipsis = hadEllipsis,
            phrasedText = phrased.ifBlank { normalized },
            rawCleanedText = cleaned.ifBlank { normalized }
        )
    }

    /**
     * Builds a spoken phrasing variant preserving `\n` subtitle line breaks and `...` ellipses
     * so downstream silence-pause assembly can insert exact pauses (comma/newline/period/ellipsis).
     */
    private fun buildPhrasedText(rawBody: String): String {
        var text = if (Normalizer.isNormalized(rawBody, Normalizer.Form.NFC)) {
            rawBody
        } else {
            Normalizer.normalize(rawBody, Normalizer.Form.NFC)
        }
        if ('{' in text) text = ASS_OVERRIDE_REGEX.replace(text, " ")
        if ('<' in text) text = HTML_TAG_REGEX.replace(text, " ")
        if (text.any { it == '[' || it == '(' || it == '{' || it == '【' || it == '（' }) {
            text = STAGE_NOTES_REGEX.replace(text, " ")
        }
        text = MUSIC_SYMBOLS_REGEX.replace(text, " ")
        text = text.replace("…", "...").replace('“', '"').replace('”', '"')

        val outLines = ArrayList<String>(4)
        for (rawLine in text.replace('\r', '\n').split('\n')) {
            var line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith('-') || line.startsWith('–') || line.startsWith('—')) {
                line = line.trimStart('-', '–', '—', ' ', '\t')
            }
            if (line.isEmpty() || !line.any { it.isLetterOrDigit() }) continue
            val sentinel = "\u0007"
            val protected = line.replace("...", sentinel)
            val normalizedLine = normalizeForSpeech(protected).replace(sentinel, "...")
            if (normalizedLine.any { it.isLetterOrDigit() }) {
                outLines.add(normalizedLine.trim())
            }
        }
        return outLines.joinToString("\n")
    }

    fun cleanSubtitleFormatting(rawText: String): String {
        var text = if (Normalizer.isNormalized(rawText, Normalizer.Form.NFC)) {
            rawText
        } else {
            Normalizer.normalize(rawText, Normalizer.Form.NFC)
        }
        if ('{' in text) {
            text = ASS_OVERRIDE_REGEX.replace(text, " ")
        }
        if ('<' in text) {
            text = HTML_TAG_REGEX.replace(text, " ")
        }
        if (text.any { it == '[' || it == '(' || it == '{' || it == '【' || it == '（' }) {
            text = STAGE_NOTES_REGEX.replace(text, " ")
        }
        text = MUSIC_SYMBOLS_REGEX.replace(text, " ")

        val rawLines = text.replace('\r', '\n').split('\n')
        val joined = StringBuilder(text.length + 8)
        var prevLineText = ""
        var prevWordCount = 0
        for (rawLine in rawLines) {
            var line = rawLine.trim()
            if (line.isEmpty()) continue
            val hadDash = line.startsWith('-') || line.startsWith('–') || line.startsWith('—')
            if (hadDash) {
                line = line.trimStart('-', '–', '—', ' ', '\t')
            }
            if (line.isEmpty()) continue

            if (joined.isNotEmpty()) {
                val prevEnd = prevLineText.lastOrNull()
                val prevHasPunct = prevEnd == '.' || prevEnd == '!' || prevEnd == '?' ||
                    prevEnd == ',' || prevEnd == ';' || prevEnd == ':' || prevEnd == '…'
                val startsUpper = line.firstOrNull()?.isUpperCase() == true
                when {
                    prevHasPunct -> joined.append(' ')
                    hadDash -> joined.append(". ")
                    prevWordCount >= 4 && startsUpper -> joined.append(", ")
                    else -> joined.append(' ')
                }
            }
            joined.append(line)
            prevLineText = line
            prevWordCount = line.split(' ').count { it.isNotBlank() }
        }

        text = joined.toString()
        text = text.replace("…", "...").replace('“', '"').replace('”', '"')
        text = MULTI_WHITESPACE_REGEX.replace(text, " ").trim().trimStart(',', '.', ' ')

        val hasAlphanumeric = text.any { it.isLetterOrDigit() }
        return if (hasAlphanumeric) text else ""
    }

    fun normalizeForSpeech(text: String): String {
        if (text.isBlank()) return ""
        var out = if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) {
            text
        } else {
            Normalizer.normalize(text, Normalizer.Form.NFC)
        }

        // Normalize ellipsis before numeric rules
        if ("..." in out) {
            out = out.replace("...", " , ")
        }

        val hasDigit = out.any { it in '0'..'9' }
        if (hasDigit) {
            // Dates dd/mm/yyyy or dd-mm-yyyy
            out = DATE_DMY_REGEX.replace(out) { m ->
                val d = m.groupValues[1].toIntOrNull()
                val mo = m.groupValues[2].toIntOrNull()
                val y = m.groupValues[3].toIntOrNull()
                if (d != null && mo != null && y != null && d in 1..31 && mo in 1..12) {
                    val fullYear = if (y < 100) 2000 + y else y
                    "ngày $d tháng $mo năm $fullYear"
                } else {
                    m.value
                }
            }

            // Dates dd/mm
            out = DATE_DM_REGEX.replace(out) { m ->
                val d = m.groupValues[1].toIntOrNull()
                val mo = m.groupValues[2].toIntOrNull()
                if (d != null && mo != null && d in 1..31 && mo in 1..12) {
                    "ngày $d tháng $mo"
                } else {
                    m.value
                }
            }

            // Times HH:MM(:SS) and XhYY
            out = TIME_HMS_REGEX.replace(out) { m ->
                val h = m.groupValues[1]
                val min = m.groupValues[2].toIntOrNull() ?: 0
                val sec = m.groupValues[3].toIntOrNull()
                if (sec != null) "$h giờ $min phút $sec giây" else "$h giờ $min phút"
            }
            out = TIME_VH_REGEX.replace(out) { m ->
                val h = m.groupValues[1]
                val min = m.groupValues[2]
                if (min.isNotEmpty()) "$h giờ $min" else "$h giờ"
            }

            // Currencies
            out = CURRENCY_PREFIX_REGEX.replace(out) { m ->
                val unit = when (m.groupValues[1]) {
                    "$" -> "đô la"
                    "€" -> "ơ rô"
                    "£" -> "bảng Anh"
                    "¥" -> "yên"
                    else -> "đồng"
                }
                "${m.groupValues[2]} $unit"
            }
            out = CURRENCY_SUFFIX_REGEX.replace(out) { m ->
                val unit = when (m.groupValues[2].lowercase()) {
                    "usd" -> "đô la"
                    "eur" -> "ơ rô"
                    "k" -> "nghìn"
                    "triệu" -> "triệu"
                    "tỷ" -> "tỷ"
                    else -> "đồng"
                }
                "${m.groupValues[1]} $unit"
            }

            // Percentages and decimals
            out = PERCENT_REGEX.replace(out) { m -> "${m.groupValues[1]} phần trăm" }
            out = DECIMAL_REGEX.replace(out) { m -> "${m.groupValues[1]} phẩy ${m.groupValues[2]}" }

            // Digit-bearing units (km/h, °C, GB, ...)
            for ((regex, replacement) in DIGIT_UNIT_REPLACEMENTS) {
                out = regex.replace(out, replacement)
            }
        }

        // Titles, symbols, loanwords
        for ((regex, replacement) in TEXT_UNIT_REPLACEMENTS) {
            out = regex.replace(out, replacement)
        }
        for ((regex, replacement) in LOANWORD_REPLACEMENTS) {
            out = regex.replace(out, replacement)
        }

        // Numbers -> Vietnamese spoken words
        if (hasDigit) {
            out = NUMBER_REGEX.replace(out) { m ->
                val value = m.groupValues[1].toLongOrNull()
                if (value != null) numberToVietnameseWords(value) else m.value
            }
        }

        // Normalize punctuation spacing
        out = out.replace('–', ',').replace('—', ',').replace('/', ' ')
        out = MULTI_WHITESPACE_REGEX.replace(out, " ").trim()
        return out
    }

    /**
     * Converts integers (up to `triệu tỷ`) to natural Vietnamese spoken words.
     */
    fun numberToVietnameseWords(value: Long): String {
        if (value == 0L) return "không"
        if (value < 0L) {
            if (value == Long.MIN_VALUE) return "âm vô cực"
            return "âm ${numberToVietnameseWords(-value)}"
        }

        val scaleNames = arrayOf("", "nghìn", "triệu", "tỷ", "nghìn tỷ", "triệu tỷ")
        val groups = ArrayList<Int>(6)
        var remaining = value
        while (remaining > 0L) {
            groups.add((remaining % 1000L).toInt())
            remaining /= 1000L
        }

        val parts = ArrayList<String>()
        val topIndex = groups.lastIndex
        for (i in topIndex downTo 0) {
            val triplet = groups[i]
            if (triplet == 0) continue
            val isHighest = (i == topIndex)
            val tripletText = readTriplet(triplet, readZeroHundreds = !isHighest)
            val scale = scaleNames.getOrElse(i) { "" }
            if (scale.isNotEmpty()) {
                parts.add("$tripletText $scale")
            } else {
                parts.add(tripletText)
            }
        }
        return parts.joinToString(" ")
    }

    private fun readTriplet(value: Int, readZeroHundreds: Boolean): String {
        val hundreds = value / 100
        val tens = (value % 100) / 10
        val units = value % 10
        val out = ArrayList<String>(5)

        if (hundreds > 0 || readZeroHundreds) {
            out.add(ONES[hundreds])
            out.add("trăm")
        }

        when {
            tens > 1 -> {
                out.add(ONES[tens])
                out.add("mươi")
                when (units) {
                    1 -> out.add("mốt")
                    4 -> out.add("tư")
                    5 -> out.add("lăm")
                    in 2..9 -> out.add(ONES[units])
                }
            }
            tens == 1 -> {
                out.add("mười")
                when (units) {
                    5 -> out.add("lăm")
                    in 1..9 -> out.add(ONES[units])
                }
            }
            else -> {
                if (units > 0) {
                    if (out.isNotEmpty()) {
                        out.add("lẻ")
                    }
                    out.add(ONES[units])
                }
            }
        }
        return out.joinToString(" ")
    }
}
