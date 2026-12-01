package com.nuvio.tv.core.tts

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline Vietnamese phonetic transliterator for non-Vietnamese proper nouns, character names,
 * place names, acronyms, and non-Latin scripts (Korean Hangul, Japanese Kana) targeted at the
 * Piper VITS Vietnamese ONNX backend.
 *
 * Designed specifically for the Piper pipeline (kept separate from [VietnameseTextNormalizer] so
 * Google Translate online TTS continues to pronounce foreign names natively). Every emitted
 * syllable is guaranteed to be a valid Vietnamese syllable accepted by [VietnameseG2P].
 */
object ForeignWordTransliterator {

    private data class Lexicon(
        val phrases: Map<String, String>,
        val acronyms: Map<String, String>,
        val always: Map<String, String>,
        val contextProper: Map<String, String>,
        val koreanSyllables: Map<String, String>,
        val maxPhraseWords: Int
    )

    private val lexicon: Lexicon by lazy { loadLexicon() }
    private val customGlossary = ConcurrentHashMap<String, String>()

    // Android ICU4C-safe regexes (no unescaped '}' outside quantifiers or \p{...})
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val LEADING_PUNCT_REGEX = Regex("""^([^\p{L}\p{N}]+)(.*)$""")
    private val TRAILING_PUNCT_REGEX = Regex("""^(.*?)([^\p{L}\p{N}]+)$""")
    private val ALL_UPPER_ASCII_REGEX = Regex("""^[A-Z]{2,6}$""")
    private val MIXED_ALNUM_SEGMENT_REGEX = Regex("""([a-zA-Z]+|\d+)""")

    private val VN_INITIALS: Set<String> = setOf(
        "ngh", "nh", "ng", "gh", "gi", "ch", "kh", "ph", "th", "tr", "qu",
        "b", "c", "d", "đ", "g", "h", "k", "l", "m", "n", "p", "q", "r", "s", "t", "v", "x"
    )

    private val VN_SINGLE_VOWELS: Set<String> = setOf(
        "a", "ă", "â", "e", "ê", "i", "o", "ô", "ơ", "u", "ư", "y"
    )

    private val VN_COMPOUND_VOWELS: Set<String> = setOf(
        "ươi", "ười", "uôi", "uối", "iêu", "yêu", "ươu", "uây", "oai", "oay",
        "oeo", "uêu", "uya", "uyê", "oao", "uyu", "ươ", "uô", "iê", "yê",
        "ia", "ua", "ưa", "ai", "ao", "au", "âu", "ay", "ây", "eo", "êu",
        "iu", "oa", "oă", "oe", "oi", "ôi", "ơi", "oo", "ou", "ôô", "ui",
        "ưi", "uy", "uê", "uơ", "uâ", "ưu"
    )

    // Nuclei that may legally take a Vietnamese final consonant coda (excludes offglide diphthongs
    // like ai/ao/au/eo/oi/ui/ia/ua/ưa so foreign words such as Liam/Leon/Seong/Main/Rain are caught).
    private val VN_CLOSED_NUCLEI: Set<String> = setOf(
        "a", "ă", "â", "e", "ê", "i", "o", "ô", "ơ", "u", "ư", "y",
        "iê", "yê", "uô", "ươ", "oa", "oă", "oe", "uy", "uê", "uâ", "uơ", "uyê", "oo", "ôô"
    )

    private val VN_CODAS: Set<String> = setOf("nh", "ng", "ch", "c", "m", "n", "p", "t")
    private val VN_STOP_CODAS: Set<String> = setOf("p", "t", "c", "ch")
    private val VN_TONE_MARKS: Set<Char> = setOf('\u0300', '\u0301', '\u0309', '\u0303', '\u0323')

    private val VN_BASE_CHARS: Set<Char> = setOf(
        'a', 'ă', 'â', 'b', 'c', 'd', 'đ', 'e', 'ê', 'g', 'h', 'i', 'k', 'l',
        'm', 'n', 'o', 'ô', 'ơ', 'p', 'q', 'r', 's', 't', 'u', 'ư', 'v', 'x', 'y'
    )

    private val ENGLISH_CONTRACTIONS: Map<String, String> = mapOf(
        "don't" to "đôn",
        "doesn't" to "đa dần",
        "didn't" to "đít đần",
        "can't" to "can",
        "won't" to "uôn",
        "isn't" to "i dần",
        "aren't" to "a rần",
        "wasn't" to "oát dần",
        "weren't" to "uơ rần",
        "haven't" to "ha vần",
        "hasn't" to "ha dần",
        "hadn't" to "hát đần",
        "wouldn't" to "út đần",
        "couldn't" to "cút đần",
        "shouldn't" to "sút đần",
        "i'm" to "am",
        "you're" to "do",
        "he's" to "hi",
        "she's" to "si",
        "it's" to "ít",
        "we're" to "uy a",
        "they're" to "đây a",
        "that's" to "đát",
        "there's" to "đe",
        "what's" to "oát",
        "who's" to "hu",
        "let's" to "lét",
        "i'll" to "ai ồ",
        "you'll" to "iu ồ",
        "he'll" to "hiu",
        "she'll" to "siu",
        "we'll" to "uyu",
        "they'll" to "đây ồ",
        "i've" to "ai vờ",
        "you've" to "iu vờ",
        "we've" to "uy vờ",
        "they've" to "đây vờ",
        "o'clock" to "ơ cờ lốc",
        "rock'n'roll" to "róc en rôn"
    )

    private val LETTER_SPELLING_VN: Map<Char, String> = mapOf(
        'A' to "ây", 'B' to "bi", 'C' to "xi", 'D' to "đi", 'E' to "i",
        'F' to "ép", 'G' to "gi", 'H' to "hát", 'I' to "ai", 'J' to "giây",
        'K' to "cây", 'L' to "eo", 'M' to "em", 'N' to "en", 'O' to "ô",
        'P' to "pi", 'Q' to "quy", 'R' to "a", 'S' to "ét", 'T' to "ti",
        'U' to "iu", 'V' to "vi", 'W' to "đúp bờ liu", 'X' to "ích", 'Y' to "oai", 'Z' to "dét"
    )

    private val KOREAN_SIGNAL_SUBSTRINGS: List<String> = listOf(
        "gyeo", "kyeo", "myeo", "byeo", "hyeo", "pyeo", "seong", "jeong", "cheong",
        "seung", "jeung", "yeong", "hyung", "kyung", "myung", "byung", "joong",
        "hyun", "yeon", "yoon", "joon", "hoon", "kook", "wook", "sook", "seok",
        "jeok", "deok", "baek", "taek", "jaek", "kwon", "gwon", "hwang", "gwang",
        "kwang", "chae", "tae", "bae", "sae", "hye", "gyu", "ryu", "hyo", "kyo",
        "pyo", "yeo", "seo", "heo", "eun", "seul", "geun", "deuk", "eo", "eu"
    )

    private val KOREAN_SURNAMES: Set<String> = setOf(
        "kim", "park", "lee", "choi", "jung", "jeong", "kang", "cho", "jo",
        "yoon", "yun", "jang", "lim", "im", "han", "shin", "seo", "kwon",
        "hwang", "ahn", "song", "jeon", "hong", "yoo", "yu", "moon", "yang",
        "son", "bae", "baek", "heo", "noh", "roh", "nam", "shim", "ha", "joo",
        "koo", "gwak", "kwak", "cha", "woo", "seong", "ryu", "oh"
    )

    // Hangul Unicode Jamo tables (U+AC00..U+D7A3)
    private val HANGUL_INITIALS = arrayOf(
        "c", "c", "n", "t", "t", "r", "m", "b", "p", "x", "x", "", "ch", "ch", "ch", "kh", "th", "ph", "h"
    )
    private val HANGUL_CODAS = arrayOf(
        "", "c", "c", "c", "n", "n", "n", "t", "n", "c", "m", "p", "t", "t", "p", "t",
        "m", "p", "p", "t", "t", "ng", "t", "t", "c", "t", "p", "t"
    )

    // Japanese Kana -> Vietnamese syllable mapping (Katakana & Hiragana share offset 0x60)
    private val KANA_YOON_MAP: Map<String, String> = mapOf(
        "きゃ" to "ki a", "きゅ" to "kiu", "きょ" to "ki ô",
        "しゃ" to "sa", "しゅ" to "su", "しょ" to "sô",
        "ちゃ" to "cha", "ちゅ" to "chu", "ちょ" to "chô",
        "にゃ" to "ni a", "にゅ" to "niu", "にょ" to "ni ô",
        "ひゃ" to "hi a", "ひゅ" to "hiu", "ひょ" to "hi ô",
        "みゃ" to "mi a", "みゅ" to "miu", "みょ" to "mi ô",
        "りゃ" to "ri a", "りゅ" to "riu", "りょ" to "ri ô",
        "ぎゃ" to "ghi a", "ぎゅ" to "ghiu", "ぎょ" to "ghi ô",
        "じゃ" to "gia", "じゅ" to "giu", "じょ" to "giô",
        "びゃ" to "bi a", "びゅ" to "biu", "びょ" to "bi ô",
        "ぴゃ" to "pi a", "ぴゅ" to "piu", "ぴょ" to "pi ô",
        "ふぁ" to "pha", "ふぃ" to "phi", "ふぇ" to "phê", "ふぉ" to "phô",
        "てぃ" to "ti", "でぃ" to "đi", "うぃ" to "uy", "うぇ" to "uê", "うぉ" to "uô",
        "ゔぁ" to "va", "ゔぃ" to "vi", "ゔぇ" to "vê", "ゔぉ" to "vô"
    )

    private val KANA_SINGLE_MAP: Map<Char, String> = mapOf(
        'あ' to "a", 'い' to "i", 'う' to "u", 'え' to "ê", 'お' to "ô",
        'か' to "ca", 'き' to "ki", 'く' to "cu", 'け' to "kê", 'こ' to "cô",
        'さ' to "xa", 'し' to "si", 'す' to "xu", 'せ' to "xê", 'そ' to "xô",
        'た' to "ta", 'ち' to "chi", 'つ' to "tư", 'て' to "tê", 'と' to "tô",
        'な' to "na", 'に' to "ni", 'ぬ' to "nu", 'ね' to "nê", 'の' to "nô",
        'は' to "ha", 'ひ' to "hi", 'ふ' to "phu", 'へ' to "hê", 'ほ' to "hô",
        'ま' to "ma", 'み' to "mi", 'む' to "mu", 'め' to "mê", 'も' to "mô",
        'や' to "da", 'ゆ' to "du", 'よ' to "dô",
        'ら' to "ra", 'り' to "ri", 'る' to "ru", 'れ' to "rê", 'ろ' to "rô",
        'わ' to "oa", 'を' to "ô", 'ん' to "n",
        'が' to "ga", 'ぎ' to "ghi", 'ぐ' to "gu", 'げ' to "ghê", 'ご' to "gô",
        'ざ' to "da", 'じ' to "gi", 'ず' to "du", 'ぜ' to "dê", 'ぞ' to "dô",
        'だ' to "đa", 'ぢ' to "gi", 'づ' to "du", 'で' to "đê", 'ど' to "đô",
        'ば' to "ba", 'び' to "bi", 'ぶ' to "bu", 'べ' to "bê", 'ぼ' to "bô",
        'ぱ' to "pa", 'ぴ' to "pi", 'ぷ' to "pu", 'ぺ' to "pê", 'ぽ' to "pô",
        'ゔ' to "vu",
        'ぁ' to "a", 'ぃ' to "i", 'ぅ' to "u", 'ぇ' to "ê", 'ぉ' to "ô",
        'ゃ' to "da", 'ゅ' to "du", 'ょ' to "dô"
    )

    // Japanese Romaji mora table (ordered longest-first for greedy segmentation)
    private val ROMAJI_MORA_MAP: Map<String, String> = linkedMapOf(
        "kya" to "ki a", "kyu" to "kiu", "kyo" to "ki ô",
        "sha" to "sa", "shu" to "su", "sho" to "sô", "shi" to "si",
        "cha" to "cha", "chu" to "chu", "cho" to "chô", "chi" to "chi",
        "tsu" to "tư",
        "nya" to "ni a", "nyu" to "niu", "nyo" to "ni ô",
        "hya" to "hi a", "hyu" to "hiu", "hyo" to "hi ô",
        "mya" to "mi a", "myu" to "miu", "myo" to "mi ô",
        "rya" to "ri a", "ryu" to "riu", "ryo" to "ri ô",
        "gya" to "ghi a", "gyu" to "ghiu", "gyo" to "ghi ô",
        "bya" to "bi a", "byu" to "biu", "byo" to "bi ô",
        "pya" to "pi a", "pyu" to "piu", "pyo" to "pi ô",
        "ja" to "gia", "ju" to "giu", "jo" to "giô", "ji" to "gi",
        "ka" to "ca", "ki" to "ki", "ku" to "cu", "ke" to "kê", "ko" to "cô",
        "sa" to "xa", "su" to "xu", "se" to "xê", "so" to "xô",
        "ta" to "ta", "te" to "tê", "to" to "tô",
        "na" to "na", "ni" to "ni", "nu" to "nu", "ne" to "nê", "no" to "nô",
        "ha" to "ha", "hi" to "hi", "fu" to "phu", "he" to "hê", "ho" to "hô",
        "ma" to "ma", "mi" to "mi", "mu" to "mu", "me" to "mê", "mo" to "mô",
        "ya" to "da", "yu" to "du", "yo" to "dô",
        "ra" to "ra", "ri" to "ri", "ru" to "ru", "re" to "rê", "ro" to "rô",
        "wa" to "oa", "wo" to "ô",
        "ga" to "ga", "gi" to "ghi", "gu" to "gu", "ge" to "ghê", "go" to "gô",
        "za" to "da", "zu" to "du", "ze" to "dê", "zo" to "dô",
        "da" to "đa", "de" to "đê", "do" to "đô",
        "ba" to "ba", "bi" to "bi", "bu" to "bu", "be" to "bê", "bo" to "bô",
        "pa" to "pa", "pi" to "pi", "pu" to "pu", "pe" to "pê", "po" to "pô",
        "a" to "a", "i" to "i", "u" to "u", "e" to "ê", "o" to "ô"
    )

    private val JAPANESE_MARKER_PATTERNS: List<String> = listOf(
        "shi", "chi", "tsu", "sha", "shu", "sho", "kya", "kyu", "kyo",
        "rya", "ryu", "ryo", "hya", "hyu", "hyo", "gya", "gyu", "gyo",
        "fu", "ji", "zu", "kk", "tt", "pp", "ss"
    )

    private val JAPANESE_ENDINGS: List<String> = listOf(
        "ko", "to", "ro", "no", "mo", "yo", "so", "ho", "go", "do", "bo", "po",
        "ku", "su", "ru", "mu", "nu", "gu", "bu", "pu",
        "ka", "ta", "ra", "na", "ma", "ha", "wa", "da", "ga", "ba", "sa", "pa",
        "ki", "mi", "ri", "ni", "hi", "gi", "bi", "pi",
        "ke", "te", "re", "ne", "me", "se", "de", "ge", "be", "pe",
        "shi", "chi", "tsu", "ji", "zu", "fu"
    )

    // Common English/European suffixes -> Vietnamese phonetic tails
    private val GENERIC_SUFFIX_RULES: List<Pair<String, String>> = listOf(
        "tious" to "sớt",
        "cious" to "sớt",
        "tions" to "sần",
        "sions" to "giần",
        "ation" to "ây sần",
        "ition" to "i sần",
        "otion" to "ô sần",
        "ution" to "u sần",
        "tion" to "sần",
        "sion" to "giần",
        "cian" to "sần",
        "shire" to "sai ơ",
        "bridge" to "bờ rít",
        "brook" to "bờ rúc",
        "stone" to "xờ tôn",
        "field" to "phiu",
        "worth" to "uớt",
        "stead" to "xờ tét",
        "ville" to "viu",
        "burgh" to "bớc",
        "berg" to "bớc",
        "burg" to "bớc",
        "land" to "lân",
        "wood" to "út",
        "ford" to "phót",
        "wick" to "uých",
        "ster" to "xờ tơ",
        "ment" to "mần",
        "ness" to "nét",
        "less" to "lét",
        "able" to "ây bồ",
        "ible" to "i bồ",
        "ight" to "ai",
        "ough" to "âu",
        "ton" to "tơn",
        "son" to "xơn",
        "man" to "men",
        "men" to "men",
        "ing" to "inh",
        "ful" to "phun",
        "ous" to "ớt",
        "ive" to "íp",
        "ist" to "ít",
        "ism" to "i dầm",
        "age" to "ết",
        "ard" to "át",
        "ert" to "ớt",
        "ort" to "ót",
        "art" to "át"
    )

    private val GENERIC_ONSET_MAP: Map<String, Pair<String, String>> = linkedMapOf(
        // cluster -> (prefixSyllables, finalVietnameseInitial)
        "spr" to ("xờ pờ" to "r"),
        "str" to ("xờ" to "tr"),
        "scr" to ("xờ cờ" to "r"),
        "spl" to ("xờ pờ" to "l"),
        "shr" to ("sờ" to "r"),
        "thr" to ("thờ" to "r"),
        "chr" to ("cờ" to "r"),
        "sch" to ("" to "s"),
        "squ" to ("xờ" to "qu"),
        "sph" to ("xờ" to "ph"),
        "br" to ("bờ" to "r"),
        "cr" to ("cờ" to "r"),
        "dr" to ("đờ" to "r"),
        "fr" to ("phờ" to "r"),
        "gr" to ("gờ" to "r"),
        "pr" to ("pờ" to "r"),
        "tr" to ("" to "tr"),
        "bl" to ("bờ" to "l"),
        "cl" to ("cờ" to "l"),
        "fl" to ("phờ" to "l"),
        "gl" to ("gờ" to "l"),
        "pl" to ("pờ" to "l"),
        "sl" to ("xờ" to "l"),
        "sm" to ("xờ" to "m"),
        "sn" to ("xờ" to "n"),
        "sp" to ("xờ" to "p"),
        "st" to ("xờ" to "t"),
        "sk" to ("xờ" to "c"),
        "sc" to ("xờ" to "c"),
        "sw" to ("xờ" to "w"),
        "tw" to ("tờ" to "w"),
        "dw" to ("đờ" to "w"),
        "gw" to ("gờ" to "w"),
        "kw" to ("" to "qu"),
        "qu" to ("" to "qu"),
        "ch" to ("" to "ch"),
        "sh" to ("" to "s"),
        "th" to ("" to "th"),
        "ph" to ("" to "ph"),
        "wh" to ("" to "w"),
        "kn" to ("" to "n"),
        "gn" to ("" to "n"),
        "wr" to ("" to "r"),
        "ps" to ("" to "x"),
        "gh" to ("" to "g"),
        "ck" to ("" to "c"),
        "kh" to ("" to "kh"),
        "ng" to ("" to "ng"),
        "nh" to ("" to "nh"),
        "dj" to ("" to "gi"),
        "dg" to ("" to "gi"),
        "ts" to ("" to "x"),
        "tz" to ("" to "x"),
        "zh" to ("" to "gi")
    )

    private val ACUTE_TONE_VOWEL_MAP: Map<Char, Char> = mapOf(
        'a' to 'á', 'ă' to 'ắ', 'â' to 'ấ',
        'e' to 'é', 'ê' to 'ế', 'i' to 'í',
        'o' to 'ó', 'ô' to 'ố', 'ơ' to 'ớ',
        'u' to 'ú', 'ư' to 'ứ', 'y' to 'ý'
    )

    private val WESTERN_ACCENT_FOLD: Map<Char, String> = mapOf(
        'á' to "a", 'à' to "a", 'â' to "a", 'ä' to "a", 'ã' to "a", 'å' to "a", 'ā' to "a", 'æ' to "ae",
        'é' to "e", 'è' to "e", 'ê' to "e", 'ë' to "e", 'ē' to "e",
        'í' to "i", 'ì' to "i", 'î' to "i", 'ï' to "i", 'ī' to "i",
        'ó' to "o", 'ò' to "o", 'ô' to "o", 'ö' to "o", 'õ' to "o", 'ø' to "o", 'ō' to "o", 'œ' to "oe",
        'ú' to "u", 'ù' to "u", 'û' to "u", 'ü' to "u", 'ū' to "u",
        'ý' to "y", 'ÿ' to "y",
        'ñ' to "n", 'ç' to "c", 'ß' to "ss",
        'š' to "sh", 'ž' to "z", 'č' to "ch", 'ř' to "r", 'ł' to "l", 'đ' to "d", 'ć' to "c", 'ś' to "s", 'ź' to "z", 'ż' to "z"
    )

    private data class SplitToken(
        val raw: String,
        val leadingPunct: String,
        val core: String,
        val trailingPunct: String
    ) {
        val coreNormalized: String = core.replace('’', '\'').replace('‘', '\'')
        val coreLower: String = coreNormalized.lowercase(Locale.ROOT)
        val hasTrailingBreak: Boolean = trailingPunct.any { it == '.' || it == ',' || it == '!' || it == '?' || it == ';' || it == ':' }
        val hasLeadingBreak: Boolean = leadingPunct.any { it == '(' || it == '[' || it == '"' || it == '“' }
        val isCapitalized: Boolean = coreNormalized.isNotEmpty() && coreNormalized[0].isUpperCase()
    }

    /**
     * Registers optional user-supplied pronunciation overrides (`key -> Vietnamese syllables`).
     */
    fun setCustomGlossary(entries: Map<String, String>) {
        customGlossary.clear()
        for ((k, v) in entries) {
            val cleanKey = k.trim().lowercase(Locale.ROOT)
            val cleanVal = v.trim()
            if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                customGlossary[cleanKey] = cleanVal
            }
        }
    }

    fun clearCustomGlossary() {
        customGlossary.clear()
    }

    /**
     * Converts non-Vietnamese proper nouns, character names, place names, acronyms, and non-Latin
     * words in [text] into valid Vietnamese phonetic syllables ready for [VietnameseG2P].
     * Pure Vietnamese words and punctuation are preserved verbatim.
     */
    fun transliterate(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""

        val nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC)
        val rawTokens = nfc.split(WHITESPACE_REGEX)
        if (rawTokens.isEmpty()) return ""

        val tokens = ArrayList<SplitToken>(rawTokens.size)
        for (raw in rawTokens) {
            if (raw.isEmpty()) continue
            tokens.add(splitPunctuation(raw))
        }
        if (tokens.isEmpty()) return ""

        val lex = lexicon

        // Pass 1: Pre-compute which individual tokens are clearly foreign so context-sensitive
        // short proper nouns (e.g. "May Parker", "Song Hye-kyo", "Tom Cruise") can detect neighbors.
        val clearlyForeign = BooleanArray(tokens.size) { idx ->
            val t = tokens[idx]
            if (t.coreNormalized.isEmpty()) false else isClearlyForeignToken(t, lex)
        }

        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val cur = tokens[i]
            if (cur.coreNormalized.isEmpty()) {
                out.add(cur.raw)
                i++
                continue
            }

            // Pass 2: Multi-word phrase lookup (custom glossary first, then bundled [PHRASE]).
            var matchedPhraseLen = 0
            var matchedPhraseVal: String? = null
            val maxLen = minOf(lex.maxPhraseWords, tokens.size - i)
            for (len in maxLen downTo 2) {
                if (!canJoinPhrase(tokens, i, len)) continue
                val phraseKey = buildPhraseKey(tokens, i, len)
                val replacement = customGlossary[phraseKey] ?: lex.phrases[phraseKey]
                if (replacement != null) {
                    matchedPhraseLen = len
                    matchedPhraseVal = replacement
                    break
                }
            }

            if (matchedPhraseLen >= 2 && matchedPhraseVal != null) {
                val first = tokens[i]
                val last = tokens[i + matchedPhraseLen - 1]
                out.add(first.leadingPunct + matchedPhraseVal + last.trailingPunct)
                i += matchedPhraseLen
                continue
            }

            // Pass 3: Single-token transliteration with neighbor context awareness.
            val prevForeign = i > 0 && !tokens[i - 1].hasTrailingBreak && !cur.hasLeadingBreak &&
                (clearlyForeign[i - 1] || isCapitalizedKoreanSurname(tokens[i - 1]))
            val nextForeign = i + 1 < tokens.size && !cur.hasTrailingBreak && !tokens[i + 1].hasLeadingBreak &&
                (clearlyForeign[i + 1] || isCapitalizedKoreanSurname(tokens[i + 1]))
            val hasForeignNeighbor = prevForeign || nextForeign

            val converted = transliterateSingleToken(cur, lex, hasForeignNeighbor)
            if (converted != null && converted != cur.coreNormalized) {
                out.add(cur.leadingPunct + converted + cur.trailingPunct)
            } else {
                out.add(cur.raw)
            }
            i++
        }

        return out.joinToString(" ")
    }

    private fun canJoinPhrase(tokens: List<SplitToken>, start: Int, len: Int): Boolean {
        for (k in start until start + len) {
            if (tokens[k].coreNormalized.isEmpty()) return false
            if (k < start + len - 1 && tokens[k].hasTrailingBreak) return false
            if (k > start && tokens[k].hasLeadingBreak) return false
        }
        return true
    }

    private fun buildPhraseKey(tokens: List<SplitToken>, start: Int, len: Int): String {
        val sb = StringBuilder(len * 8)
        for (k in start until start + len) {
            if (k > start) sb.append(' ')
            val part = tokens[k].coreLower.replace('-', ' ').removeSuffix("'s")
            sb.append(part)
        }
        return sb.toString()
    }

    private fun isCapitalizedKoreanSurname(t: SplitToken): Boolean {
        return t.isCapitalized && t.coreLower in KOREAN_SURNAMES
    }

    private fun isClearlyForeignToken(t: SplitToken, lex: Lexicon): Boolean {
        val core = t.coreNormalized
        if (core.isEmpty()) return false
        if (containsHangul(core) || containsKana(core)) return true

        val lower = t.coreLower
        if (customGlossary.containsKey(lower)) return true
        if (core == core.uppercase(Locale.ROOT) && core in lex.acronyms) return true
        if (lower in lex.always) return true
        if (lower in ENGLISH_CONTRACTIONS) return true

        val baseWithoutPossessive = stripEnglishPossessive(lower)
        if (baseWithoutPossessive != lower && baseWithoutPossessive in lex.always) return true

        if ('-' in core) {
            val parts = core.split('-').filter { it.isNotEmpty() }
            if (parts.any { !isValidVietnameseWord(it) || it.lowercase(Locale.ROOT) in lex.always }) {
                return true
            }
        }

        if (lower.any { it.isDigit() } && lower.any { it.isLetter() }) return true
        return !isValidVietnameseWord(baseWithoutPossessive)
    }

    private fun transliterateSingleToken(
        t: SplitToken,
        lex: Lexicon,
        hasForeignNeighbor: Boolean
    ): String? {
        val core = t.coreNormalized
        if (core.isEmpty()) return null
        val lower = t.coreLower

        // 0. User custom glossary
        customGlossary[lower]?.let { return it }

        // 1. Non-Latin scripts: Korean Hangul & Japanese Kana
        if (containsHangul(core)) {
            return transliterateHangulText(core)
        }
        if (containsKana(core)) {
            return transliterateKanaText(core)
        }

        // 2. English contractions (don't, can't, it's, ...)
        ENGLISH_CONTRACTIONS[lower]?.let { return it }

        // 3. Possessive 's (John's, Michael's, McDonald's)
        val noPossessive = stripEnglishPossessive(core)
        if (noPossessive != core && noPossessive.isNotEmpty()) {
            val innerToken = SplitToken(noPossessive, "", noPossessive, "")
            val innerResult = transliterateSingleToken(innerToken, lex, hasForeignNeighbor = true)
            if (innerResult != null) return innerResult
        }

        // 4. Hyphenated compounds (Spider-Man, Ji-sung, Min-ji, K-Pop, X-Men)
        if ('-' in core) {
            val spaceJoined = lower.replace('-', ' ')
            customGlossary[spaceJoined]?.let { return it }
            lex.phrases[spaceJoined]?.let { return it }

            val parts = core.split('-').filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                val lowerParts = parts.map { it.lowercase(Locale.ROOT) }
                val anyNonVnOrForeign = lowerParts.any {
                    !isValidVietnameseWord(it) || it in lex.always || it in lex.contextProper
                }
                if (anyNonVnOrForeign) {
                    // Check if this is a Romanized Korean hyphenated name (e.g. Ji-sung, Min-ji, Hye-kyo, Gi-hun)
                    val allKoreanSyllables = lowerParts.all { it in lex.koreanSyllables }
                    val hasKoreanEvidence = hasForeignNeighbor ||
                        lowerParts.any { it in lex.always || !isValidVietnameseWord(it) || hasKoreanSignal(it) }
                    if (allKoreanSyllables && hasKoreanEvidence) {
                        return lowerParts.mapNotNull { lex.koreanSyllables[it] }.joinToString(" ")
                    }

                    val translatedParts = parts.map { part ->
                        val pt = SplitToken(part, "", part, "")
                        transliterateSingleToken(pt, lex, hasForeignNeighbor = true) ?: part
                    }
                    return translatedParts.joinToString(" ")
                }
            }
            return null
        }

        // 5. Exact uppercase acronyms (NASA, BTS, NYPD, FBI, PS5, ...)
        val isAllUpper = core.length >= 2 && core.any { it.isLetter() } && core == core.uppercase(Locale.ROOT)
        if (isAllUpper) {
            lex.acronyms[core]?.let { return it }
            // Also check dotted acronyms like S.H.I.E.L.D. / U.S.A.
            val undotted = core.replace(".", "")
            if (undotted != core) {
                lex.acronyms[undotted]?.let { return it }
            }
        }

        // 6. Mixed alphanumeric codes (F1, AK47, M4A1, C3PO, R2D2, PS5)
        if (core.any { it.isDigit() } && core.any { it.isLetter() }) {
            val upper = core.uppercase(Locale.ROOT)
            lex.acronyms[upper]?.let { return it }
            return transliterateMixedAlphanumeric(core)
        }

        // 7. Unambiguous foreign dictionary ([ALWAYS])
        lex.always[lower]?.let { return it }

        // 8. Context-sensitive short proper nouns (Tom, May, Seo, Song, Cho, King, Red...)
        if (t.isCapitalized && hasForeignNeighbor) {
            lex.contextProper[lower]?.let { return it }
            if (lower in lex.koreanSyllables && (hasKoreanSignal(lower) || !isValidVietnameseWord(lower))) {
                return lex.koreanSyllables[lower]
            }
        }

        // 9. Valid Vietnamese syllable protection — NEVER alter valid Vietnamese words!
        if (isValidVietnameseWord(core)) {
            return null
        }

        // 10. Fold Western European accents (José -> jose, François -> francois, Müller -> muller)
        val folded = foldWesternAccents(lower)
        if (folded != lower) {
            customGlossary[folded]?.let { return it }
            lex.always[folded]?.let { return it }
        }

        // 11. All-caps consonant-only or short unknown acronyms (e.g. KGB, VTV, FPT, SQL, HTML, CSS)
        if (ALL_UPPER_ASCII_REGEX.matches(core)) {
            val hasAsciiVowel = core.any { it in "AEIOUY" }
            if (!hasAsciiVowel || (core.length <= 3 && folded !in lex.always)) {
                return spellAsciiLetters(core)
            }
        }

        // Only continue Latin rule-based transliteration for alphabetic Latin tokens
        val cleanLatin = folded.filter { it in 'a'..'z' }
        if (cleanLatin.isEmpty()) return null

        // 12. Korean Romanized multi-syllable compound (e.g. Seongnam, Cheongju, Gyeongbokgung, Baekhyun)
        if (hasKoreanSignal(cleanLatin) || (hasForeignNeighbor && cleanLatin.length in 4..14)) {
            tryTransliterateKoreanCompound(cleanLatin, lex.koreanSyllables, requireSignal = !hasForeignNeighbor)?.let {
                return it
            }
        }

        // 13. Japanese Romaji word (e.g. Takahashi, Watanabe, Kurosaki, Inuyasha, Shinjuku)
        tryTransliterateJapaneseRomaji(cleanLatin)?.let { return it }

        // 14. Generic English / European rule-based syllabifier & Vietnamese transliterator
        return transliterateGenericLatin(cleanLatin)
    }

    /**
     * Validates whether [word] is a legal single Vietnamese syllable under [VietnameseG2P]'s exact
     * phonology (`initial + valid_nucleus + legal_coda`), ensuring zero false positives on real
     * Vietnamese words while catching foreign words like `John`, `Michael`, `Liam`, `Seong`, `Moon`.
     */
    internal fun isValidVietnameseWord(word: String): Boolean {
        if (word.isBlank()) return false
        val lower = word.lowercase(Locale.ROOT)
        if (lower.any { it.isDigit() }) return false

        val nfd = Normalizer.normalize(lower, Normalizer.Form.NFD)
        var toneCount = 0
        val baseBuilder = StringBuilder(nfd.length)
        for (ch in nfd) {
            if (ch in VN_TONE_MARKS) {
                toneCount++
                if (toneCount > 1) return false
            } else {
                baseBuilder.append(ch)
            }
        }

        val toneless = Normalizer.normalize(baseBuilder.toString(), Normalizer.Form.NFC)
        if (toneless.isEmpty()) return false
        if (!toneless.all { it in VN_BASE_CHARS }) return false

        var initialKey = ""
        var remainder = toneless

        if (toneless.startsWith("gi")) {
            initialKey = "gi"
            val afterGi = toneless.substring(2)
            remainder = when {
                afterGi.isEmpty() -> "i"
                afterGi.startsWith("ê") -> "i$afterGi"
                afterGi[0].toString() in VN_SINGLE_VOWELS -> afterGi
                else -> "i$afterGi"
            }
        } else {
            for (len in 3 downTo 1) {
                if (toneless.length >= len) {
                    val candidate = toneless.substring(0, len)
                    if (candidate in VN_INITIALS) {
                        initialKey = candidate
                        remainder = toneless.substring(len)
                        break
                    }
                }
            }
        }

        if (remainder.isEmpty()) return false

        var vowelKey = remainder
        var codaKey = ""
        for (codaLen in 2 downTo 1) {
            if (remainder.length > codaLen) {
                val codaCandidate = remainder.takeLast(codaLen)
                if (codaCandidate in VN_CODAS) {
                    val vowelPart = remainder.dropLast(codaLen)
                    if (vowelPart.isNotEmpty() && vowelPart.all { it.toString() in VN_SINGLE_VOWELS }) {
                        vowelKey = vowelPart
                        codaKey = codaCandidate
                        break
                    }
                }
            }
        }

        if (initialKey == "qu" && vowelKey == "ô" && codaKey == "c") {
            vowelKey = "uô"
        }

        if (vowelKey !in VN_SINGLE_VOWELS && vowelKey !in VN_COMPOUND_VOWELS) {
            return false
        }

        if (initialKey == "q" && !toneless.startsWith("qu")) return false

        // Vietnamese phonological constraints on closed syllables:
        if (codaKey.isNotEmpty()) {
            if (vowelKey !in VN_CLOSED_NUCLEI) return false
            // "oo" / "ôô" only occur before velar codas (-ng, -c) in Vietnamese (xoong, boong, soóc)
            if ((vowelKey == "oo" || vowelKey == "ôô") && codaKey != "ng" && codaKey != "c") {
                return false
            }
        } else {
            // Standalone unaccented "oo" (e.g. "soo", "yoo", "joo") is non-Vietnamese
            if (vowelKey == "oo" && toneCount == 0) return false
        }

        return true
    }

    private fun stripEnglishPossessive(word: String): String {
        return when {
            word.length > 2 && (word.endsWith("'s") || word.endsWith("'S")) -> word.dropLast(2)
            word.length > 2 && word.endsWith("s'") -> word.dropLast(1)
            else -> word
        }
    }

    private fun foldWesternAccents(lower: String): String {
        var changed = false
        val sb = StringBuilder(lower.length)
        for (ch in lower) {
            val mapped = WESTERN_ACCENT_FOLD[ch]
            if (mapped != null) {
                sb.append(mapped)
                changed = true
            } else {
                sb.append(ch)
            }
        }
        return if (changed) sb.toString() else lower
    }

    private fun spellAsciiLetters(upper: String): String {
        return upper.mapNotNull { LETTER_SPELLING_VN[it] }.joinToString(" ")
    }

    private fun transliterateMixedAlphanumeric(core: String): String {
        val parts = ArrayList<String>()
        for (match in MIXED_ALNUM_SEGMENT_REGEX.findAll(core)) {
            val seg = match.value
            if (seg[0].isDigit()) {
                val num = seg.toLongOrNull()
                if (num != null) {
                    parts.add(VietnameseTextNormalizer.numberToVietnameseWords(num))
                }
            } else {
                val upper = seg.uppercase(Locale.ROOT)
                val lower = seg.lowercase(Locale.ROOT)
                val hit = lexicon.acronyms[upper] ?: lexicon.always[lower]
                if (hit != null) {
                    parts.add(hit)
                } else if (seg.length <= 3) {
                    parts.add(spellAsciiLetters(upper))
                } else {
                    parts.add(transliterateGenericLatin(lower))
                }
            }
        }
        return parts.joinToString(" ").trim()
    }

    // ==================== NON-LATIN: KOREAN HANGUL ====================

    private fun containsHangul(s: String): Boolean = s.any { it in '\uAC00'..'\uD7A3' }

    internal fun transliterateHangulText(text: String): String {
        val syllables = ArrayList<String>(text.length)
        val latinBuf = StringBuilder()

        fun flushLatin() {
            if (latinBuf.isNotEmpty()) {
                val part = latinBuf.toString()
                latinBuf.clear()
                val pt = SplitToken(part, "", part, "")
                syllables.add(transliterateSingleToken(pt, lexicon, hasForeignNeighbor = true) ?: part)
            }
        }

        for (ch in text) {
            if (ch in '\uAC00'..'\uD7A3') {
                flushLatin()
                val code = ch.code - 0xAC00
                val initialIdx = code / 588
                val vowelIdx = (code % 588) / 28
                val codaIdx = code % 28
                val rawSyl = hangulJamoToVietnamese(initialIdx, vowelIdx, codaIdx)
                if (rawSyl.isNotEmpty()) syllables.add(rawSyl)
            } else if (ch.isLetterOrDigit()) {
                latinBuf.append(ch)
            }
        }
        flushLatin()
        return syllables.joinToString(" ")
    }

    private fun hangulJamoToVietnamese(initialIdx: Int, vowelIdx: Int, codaIdx: Int): String {
        val baseInit = HANGUL_INITIALS[initialIdx]
        val coda = HANGUL_CODAS[codaIdx]
        val hasCoda = coda.isNotEmpty()

        // Split y-glide Hangul vowels (ㅑ,ㅒ,ㅕ,ㅖ,ㅛ,ㅠ) cleanly for silent ㅇ vs consonant initials
        if (baseInit.isEmpty()) {
            return when (vowelIdx) {
                0 -> buildVietnameseSyllable("", "a", coda)
                1 -> buildVietnameseSyllable("", "e", coda)
                2 -> buildVietnameseSyllable("d", "a", coda)
                3 -> buildVietnameseSyllable("d", "e", coda)
                4 -> buildVietnameseSyllable("", if (coda == "ng") "â" else "ơ", coda)
                5 -> buildVietnameseSyllable("", "ê", coda)
                6 -> buildVietnameseSyllable("d", if (hasCoda) "iê" else "ơ", coda)
                7 -> buildVietnameseSyllable("d", "ê", coda)
                8 -> buildVietnameseSyllable("", "ô", coda)
                9 -> buildVietnameseSyllable("", "oa", coda)
                10 -> buildVietnameseSyllable("", "oe", coda)
                11 -> buildVietnameseSyllable("", "uê", coda)
                12 -> buildVietnameseSyllable("d", "ô", coda)
                13 -> buildVietnameseSyllable("", "u", coda)
                14 -> buildVietnameseSyllable("", "uô", coda)
                15 -> buildVietnameseSyllable("", "uê", coda)
                16 -> buildVietnameseSyllable("", "uy", coda)
                17 -> buildVietnameseSyllable("d", "u", coda)
                18 -> buildVietnameseSyllable("", if (hasCoda) "â" else "ư", coda)
                19 -> buildVietnameseSyllable("", if (hasCoda) "i" else "ưi", coda)
                else -> buildVietnameseSyllable("", "i", coda)
            }
        }

        return when (vowelIdx) {
            0 -> buildVietnameseSyllable(baseInit, "a", coda)
            1 -> buildVietnameseSyllable(baseInit, "e", coda)
            2 -> buildVietnameseSyllable(baseInit, if (hasCoda) "a" else "ia", coda)
            3 -> buildVietnameseSyllable(baseInit, "e", coda)
            4 -> buildVietnameseSyllable(baseInit, if (coda == "ng") "â" else "ơ", coda)
            5 -> buildVietnameseSyllable(baseInit, "ê", coda)
            6 -> buildVietnameseSyllable(baseInit, if (hasCoda) "iê" else "ơ", coda)
            7 -> buildVietnameseSyllable(baseInit, "ê", coda)
            8 -> buildVietnameseSyllable(baseInit, "ô", coda)
            9 -> buildVietnameseSyllable(baseInit, "oa", coda)
            10 -> buildVietnameseSyllable(baseInit, "oe", coda)
            11 -> buildVietnameseSyllable(baseInit, "uê", coda)
            12 -> if (hasCoda) {
                buildVietnameseSyllable(baseInit, "ô", coda)
            } else {
                "${buildVietnameseSyllable(baseInit, "i", "")} ô"
            }
            13 -> buildVietnameseSyllable(baseInit, "u", coda)
            14 -> buildVietnameseSyllable(baseInit, "uô", coda)
            15 -> buildVietnameseSyllable(baseInit, "uê", coda)
            16 -> buildVietnameseSyllable(baseInit, "uy", coda)
            17 -> buildVietnameseSyllable(baseInit, if (hasCoda) "u" else "iu", coda)
            18 -> buildVietnameseSyllable(baseInit, if (hasCoda) "â" else "ư", coda)
            19 -> buildVietnameseSyllable(baseInit, "i", coda)
            else -> buildVietnameseSyllable(baseInit, "i", coda)
        }
    }

    // ==================== NON-LATIN: JAPANESE KANA ====================

    private fun containsKana(s: String): Boolean = s.any { it in '\u3040'..'\u30FF' }

    private fun toHiragana(ch: Char): Char {
        return if (ch in '\u30A1'..'\u30F6') (ch.code - 0x60).toChar() else ch
    }

    internal fun transliterateKanaText(text: String): String {
        val syllables = ArrayList<String>(text.length)
        var i = 0
        while (i < text.length) {
            val rawCh = text[i]
            if (rawCh == 'ー' || rawCh == 'っ' || rawCh == 'ッ') {
                i++
                continue
            }
            val hira = toHiragana(rawCh)
            // Check 2-char yoon combo (きゃ, しゃ, じゃ, ...)
            if (i + 1 < text.length) {
                val nextHira = toHiragana(text[i + 1])
                val combo = "$hira$nextHira"
                val yoon = KANA_YOON_MAP[combo]
                if (yoon != null) {
                    syllables.add(yoon)
                    i += 2
                    continue
                }
            }
            if (hira == 'ん') {
                // Attach 'n' coda to previous open syllable when valid
                if (syllables.isNotEmpty()) {
                    val last = syllables.last()
                    val combined = tryAppendCoda(last, "n")
                    if (combined != null) {
                        syllables[syllables.lastIndex] = combined
                    } else {
                        syllables.add("ân")
                    }
                } else {
                    syllables.add("ân")
                }
                i++
                continue
            }
            val single = KANA_SINGLE_MAP[hira]
            if (single != null) {
                syllables.add(single)
            }
            i++
        }
        return syllables.joinToString(" ")
    }

    // ==================== KOREAN ROMANIZED DECOMPOSER ====================

    private fun hasKoreanSignal(lower: String): Boolean {
        return KOREAN_SIGNAL_SUBSTRINGS.any { it in lower }
    }

    private fun tryTransliterateKoreanCompound(
        word: String,
        koreanMap: Map<String, String>,
        requireSignal: Boolean
    ): String? {
        if (word.length < 3 || word.length > 20) return null
        if (requireSignal && !hasKoreanSignal(word)) return null
        if (word.any { it == 'f' || it == 'v' || it == 'x' || it == 'z' || it == 'q' }) return null

        // DP segmentation maximizing preference for longer multi-char Korean syllables (fewer total chunks)
        val n = word.length
        val bestCost = IntArray(n + 1) { Int.MAX_VALUE / 4 }
        val prevIdx = IntArray(n + 1) { -1 }
        val chosenVal = arrayOfNulls<String>(n + 1)
        bestCost[0] = 0

        for (i in 0 until n) {
            if (bestCost[i] >= Int.MAX_VALUE / 8) continue
            val maxEnd = minOf(n, i + 6)
            for (end in maxEnd downTo i + 1) {
                val sub = word.substring(i, end)
                val mapped = koreanMap[sub] ?: continue
                // Penalize 1-char splits slightly so "seok + jin" beats "se + o + k..."
                val stepCost = if (sub.length == 1) 4 else if (sub.length == 2) 2 else 1
                val candCost = bestCost[i] + stepCost
                if (candCost < bestCost[end]) {
                    bestCost[end] = candCost
                    prevIdx[end] = i
                    chosenVal[end] = mapped
                }
            }
        }

        if (prevIdx[n] < 0) return null
        val result = ArrayList<String>()
        var cur = n
        while (cur > 0) {
            val v = chosenVal[cur] ?: return null
            result.add(v)
            cur = prevIdx[cur]
        }
        result.reverse()
        return if (result.size in 1..5) result.joinToString(" ") else null
    }

    // ==================== JAPANESE ROMAJI DECOMPOSER ====================

    private fun tryTransliterateJapaneseRomaji(word: String): String? {
        if (word.length < 4 || word.length > 18) return null
        // Exclude letters that never occur in standard Hepburn Romaji
        if (word.any { it == 'l' || it == 'v' || it == 'q' || it == 'x' }) return null
        // 'c' in Hepburn Romaji only appears in "ch"
        for (idx in word.indices) {
            if (word[idx] == 'c' && (idx + 1 >= word.length || word[idx + 1] != 'h')) return null
        }

        val syllables = ArrayList<String>()
        var i = 0
        var moraCount = 0
        while (i < word.length) {
            // Geminate consonant (kk, tt, pp, ss, cc in "tch")
            if (i + 1 < word.length && word[i] == word[i + 1] && word[i] in "kstpch") {
                i++
                continue
            }
            // Syllabic 'n' before a consonant (other than y) or at end of word
            if (word[i] == 'n' && (i + 1 == word.length || word[i + 1] !in "aeiouy")) {
                if (syllables.isNotEmpty()) {
                    val combined = tryAppendCoda(syllables.last(), "n")
                    if (combined != null) {
                        syllables[syllables.lastIndex] = combined
                    } else {
                        syllables.add("ân")
                    }
                } else {
                    return null
                }
                i++
                continue
            }

            var matched = false
            for (len in 3 downTo 1) {
                if (i + len <= word.length) {
                    val sub = word.substring(i, i + len)
                    val mapped = ROMAJI_MORA_MAP[sub]
                    if (mapped != null) {
                        syllables.add(mapped)
                        i += len
                        moraCount++
                        matched = true
                        break
                    }
                }
            }
            if (!matched) return null
        }

        if (moraCount < 2) return null
        val hasJpMarker = JAPANESE_MARKER_PATTERNS.any { it in word }
        val hasJpEnding = JAPANESE_ENDINGS.any { word.endsWith(it) }
        if (!hasJpMarker && !(moraCount >= 3 && hasJpEnding)) return null

        return syllables.joinToString(" ")
    }

    // ==================== GENERIC ENGLISH / EUROPEAN RULE ENGINE ====================

    internal fun transliterateGenericLatin(word: String): String {
        if (word.isEmpty()) return ""
        var stem = word.lowercase(Locale.ROOT)
        val suffixSyllables = ArrayList<String>()

        // Peel off at most one recognized English/European suffix when stem remains >= 3 chars
        for ((suffix, vnTail) in GENERIC_SUFFIX_RULES) {
            if (stem.length >= suffix.length + 3 && stem.endsWith(suffix)) {
                stem = stem.dropLast(suffix.length)
                suffixSyllables.add(vnTail)
                break
            }
        }

        // Handle trailing "-le" after a consonant (e.g. "Muggle", "Riddle", "Waffle")
        if (stem.length >= 4 && stem.endsWith("le") && !isLatinVowel(stem[stem.length - 3])) {
            val prevCons = stem[stem.length - 3]
            stem = stem.dropLast(2)
            val tailOnset = mapSingleConsonantOnset(prevCons, 'o')
            // Drop duplicate consonant if doubled (e.g. "Ridd-le" -> "Ridd" -> "Rid")
            if (stem.length >= 2 && stem.last() == prevCons) {
                stem = stem.dropLast(1)
            }
            suffixSyllables.add(0, buildVietnameseSyllable(tailOnset, "ô", "", forceTone = '\u0300'))
        }

        // Detect magic silent final 'e' on VC+e endings (e.g. "Drake", "Blake", "Zane", "Kite")
        var hasSilentFinalE = false
        if (stem.length >= 4 && stem.endsWith("e") && !stem.endsWith("ee") && !stem.endsWith("oe") &&
            !stem.endsWith("ie") && !stem.endsWith("ye") && !isLatinVowel(stem[stem.length - 2]) &&
            isLatinVowel(stem[stem.length - 3])
        ) {
            stem = stem.dropLast(1)
            hasSilentFinalE = true
        }

        val syllables = syllabifyAndConvertLatin(stem, hasSilentFinalE)
        syllables.addAll(suffixSyllables)
        val cleaned = syllables.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        return if (cleaned.isNotEmpty()) cleaned.joinToString(" ") else spellAsciiLetters(word.uppercase(Locale.ROOT))
    }

    private fun syllabifyAndConvertLatin(stem: String, hasSilentFinalE: Boolean): MutableList<String> {
        val out = ArrayList<String>()
        val n = stem.length
        var i = 0

        // Handle consonant-only stem cleanly
        if (stem.none { isLatinVowel(it) || it == 'y' }) {
            return mutableListOf(spellAsciiLetters(stem.uppercase(Locale.ROOT)))
        }

        while (i < n) {
            // 1. Read consonant onset
            val onsetStart = i
            while (i < n && !isLatinVowel(stem[i]) && !(stem[i] == 'y' && i > onsetStart)) {
                i++
            }
            val rawOnset = stem.substring(onsetStart, i)

            // Trailing consonants after the last vowel (no more vowels left)
            if (i >= n) {
                if (rawOnset.isNotEmpty()) {
                    appendTrailingConsonants(out, rawOnset)
                }
                break
            }

            // 2. Read vowel nucleus (up to 2-3 vowel chars)
            val vowelStart = i
            val firstV = stem[i]
            i++
            if (i < n && isLatinVowelGroup(firstV, stem[i])) {
                i++
                // Handle trigraphs like "eau", "iou"
                if (i < n && isLatinVowel(stem[i]) && stem.substring(vowelStart, i + 1) in setOf("eau", "iou", "igh")) {
                    i++
                }
            }
            // Handle "igh"
            if (firstV == 'i' && i + 1 < n && stem[i] == 'g' && stem[i + 1] == 'h') {
                i += 2
            }
            val rawVowel = stem.substring(vowelStart, i)

            // 3. Peek ahead at consonants before next vowel to split coda vs next onset
            val consStart = i
            var consEnd = i
            while (consEnd < n && !isLatinVowel(stem[consEnd]) && !(stem[consEnd] == 'y' && consEnd > consStart)) {
                consEnd++
            }
            val interCons = stem.substring(consStart, consEnd)
            val isFinalSyllable = (consEnd >= n)

            var rawCoda = ""
            if (isFinalSyllable) {
                rawCoda = interCons
                i = consEnd
            } else if (interCons.length >= 2) {
                // Keep cohesive digraphs/blends as next onset, attach earlier consonant as coda
                val splitAt = chooseConsonantSplit(interCons)
                rawCoda = interCons.substring(0, splitAt)
                i = consStart + splitAt
            }

            // 4. Convert (rawOnset, rawVowel, rawCoda) -> valid Vietnamese syllable(s)
            val isLongVowel = isFinalSyllable && hasSilentFinalE
            val isClosed = rawCoda.isNotEmpty()
            val (prefixSyls, vnInitial) = mapOnset(rawOnset, rawVowel.firstOrNull() ?: 'a')
            if (prefixSyls.isNotEmpty()) {
                out.addAll(prefixSyls.split(' '))
            }

            val (vnVowel, extraTailAfterVowel) = mapNucleus(
                rawVowel = rawVowel,
                isClosed = isClosed,
                isLong = isLongVowel,
                isFinal = isFinalSyllable,
                codaPreview = rawCoda
            )

            // Handle 'r' coloring (ar, or, er, ir, ur)
            val effectiveCoda = if (rawCoda.startsWith("r") && rawVowel.length == 1 && !isLongVowel) {
                rawCoda.drop(1)
            } else {
                rawCoda
            }

            val (vnCoda, trailingExtra) = mapCoda(effectiveCoda, vnVowel)
            val mainSyl = buildVietnameseSyllable(
                initial = vnInitial,
                vowel = vnVowel,
                coda = vnCoda
            )
            if (mainSyl.isNotEmpty()) {
                out.add(mainSyl)
            }
            if (extraTailAfterVowel.isNotEmpty()) {
                out.add(extraTailAfterVowel)
            }
            if (trailingExtra.isNotEmpty()) {
                out.add(trailingExtra)
            }
        }

        return out
    }

    private fun chooseConsonantSplit(cluster: String): Int {
        if (cluster.length == 2) {
            if (cluster[0] == cluster[1]) return 1 // double consonant: "nn", "ll", "tt", "ss"
            if (cluster in setOf("ch", "sh", "th", "ph", "wh", "qu", "gh", "kn", "wr", "tr", "dr", "br", "cr", "fr", "gr", "pr", "bl", "cl", "fl", "gl", "pl")) {
                return 0
            }
            return 1
        }
        // Length >= 3: keep last 2 if they form a valid onset blend, else keep last 1
        val tail2 = cluster.takeLast(2)
        return if (tail2 in setOf("ch", "sh", "th", "ph", "tr", "dr", "br", "cr", "fr", "gr", "pr", "bl", "cl", "fl", "gl", "pl", "st", "sp", "sk")) {
            cluster.length - 2
        } else {
            cluster.length - 1
        }
    }

    private fun mapOnset(rawOnset: String, nextVowel: Char): Pair<String, String> {
        if (rawOnset.isEmpty()) return "" to ""
        val clean = collapseDoubleChars(rawOnset)

        GENERIC_ONSET_MAP[clean]?.let { return it }

        if (clean.length == 1) {
            return "" to mapSingleConsonantOnset(clean[0], nextVowel)
        }

        // Fallback for uncommon consonant clusters: turn leading consonants into light "Xờ" syllables
        val tail2 = clean.takeLast(2)
        val tailMapped = GENERIC_ONSET_MAP[tail2]
        val (head, finalPair) = if (tailMapped != null) {
            clean.dropLast(2) to tailMapped
        } else {
            clean.dropLast(1) to ("" to mapSingleConsonantOnset(clean.last(), nextVowel))
        }

        val prefixes = ArrayList<String>()
        for (ch in head) {
            val init = mapSingleConsonantOnset(ch, 'ơ')
            if (init.isNotEmpty() && init != "w") {
                prefixes.add(buildVietnameseSyllable(init, "ơ", "", forceTone = '\u0300'))
            }
        }
        if (finalPair.first.isNotEmpty()) {
            prefixes.add(finalPair.first)
        }
        return prefixes.joinToString(" ") to finalPair.second
    }

    private fun mapSingleConsonantOnset(ch: Char, nextVowel: Char): String {
        return when (ch) {
            'b' -> "b"
            'c' -> if (nextVowel in "eiy") "x" else "c"
            'd' -> "đ"
            'f' -> "ph"
            'g' -> if (nextVowel in "eiy") "gi" else "g"
            'h' -> "h"
            'j' -> "gi"
            'k' -> "c"
            'l' -> "l"
            'm' -> "m"
            'n' -> "n"
            'p' -> "p"
            'q' -> "qu"
            'r' -> "r"
            's' -> "x"
            't' -> "t"
            'v' -> "v"
            'w' -> "w"
            'x' -> "x"
            'y' -> "d"
            'z' -> "d"
            else -> ""
        }
    }

    private fun mapNucleus(
        rawVowel: String,
        isClosed: Boolean,
        isLong: Boolean,
        isFinal: Boolean,
        codaPreview: String
    ): Pair<String, String> {
        val beforeR = codaPreview.startsWith("r") && !isLong
        if (beforeR && rawVowel.length == 1) {
            return when (rawVowel) {
                "a" -> "a" to ""
                "o" -> "o" to ""
                "e", "i", "u", "y" -> "ơ" to ""
                else -> "ơ" to ""
            }
        }
        return when (rawVowel) {
            "ee", "ea", "ie" -> "i" to ""
            "oo" -> "u" to ""
            "ou", "ow" -> if (isClosed) "ao" to "" else "âu" to ""
            "au", "aw" -> "o" to ""
            "ai", "ay", "ei", "ey" -> "ây" to ""
            "oi", "oy" -> "oi" to ""
            "oa", "oe", "eau" -> "ô" to ""
            "ue", "ui" -> "u" to ""
            "eu", "ew" -> "iu" to ""
            "igh" -> "ai" to ""
            "ia" -> "i" to "a"
            "io" -> "i" to "ô"
            "iu" -> "iu" to ""
            "ua" -> "u" to "a"
            "uo" -> "u" to "ô"
            "a" -> when {
                isLong -> "ây" to ""
                isClosed -> "a" to ""
                else -> "a" to ""
            }
            "e" -> when {
                isLong -> "i" to ""
                isClosed -> "e" to ""
                else -> "ê" to ""
            }
            "i" -> when {
                isLong -> "ai" to ""
                else -> "i" to ""
            }
            "o" -> when {
                isLong -> "ô" to ""
                isClosed -> "o" to ""
                else -> "ô" to ""
            }
            "u" -> when {
                isLong -> "iu" to ""
                isClosed -> "â" to ""
                else -> "u" to ""
            }
            "y" -> when {
                isFinal -> "i" to ""
                isLong -> "ai" to ""
                else -> "i" to ""
            }
            else -> "a" to ""
        }
    }

    private fun mapCoda(rawCoda: String, vnVowel: String): Pair<String, String> {
        if (rawCoda.isEmpty()) return "" to ""
        val clean = collapseDoubleChars(rawCoda)

        // Cannot attach Vietnamese coda to an offglide diphthong (ai, ao, âu, ây, eo, oi, iu...)
        val vowelAcceptsCoda = vnVowel in VN_CLOSED_NUCLEI

        val primaryCoda = when {
            clean == "ng" || clean == "nk" -> "ng"
            clean == "nh" -> "nh"
            clean == "ch" || clean == "tch" -> "ch"
            clean == "sh" -> "t"
            clean == "th" -> "t"
            clean == "ck" || clean == "k" || clean == "c" || clean == "g" || clean == "gh" -> "c"
            clean == "m" || clean == "mb" || clean == "mn" -> "m"
            clean == "n" || clean == "nd" || clean == "nt" -> "n"
            clean == "p" || clean == "b" || clean == "f" || clean == "ph" || clean == "v" -> "p"
            clean == "t" || clean == "d" || clean == "s" || clean == "z" -> "t"
            clean == "x" -> "c"
            clean == "l" || clean == "ld" || clean == "lt" -> "n"
            clean == "r" -> ""
            else -> {
                // Multi-consonant coda like "st", "sk", "ct", "pt", "mp", "rk", "rn", "rm", "rt", "rd", "lm", "ln"
                when {
                    clean.startsWith("n") -> "n"
                    clean.startsWith("m") -> "m"
                    clean.startsWith("l") -> "n"
                    clean.startsWith("r") -> mapSingleCodaChar(clean.last())
                    else -> mapSingleCodaChar(clean.first())
                }
            }
        }

        if (clean == "l" && !vowelAcceptsCoda) {
            return "" to "ồ"
        }
        if (primaryCoda.isEmpty()) return "" to ""
        return if (vowelAcceptsCoda) {
            primaryCoda to ""
        } else {
            // For offglide vowels + final stop/fricative (e.g. "Mike", "Jake", "Chase"), keep clean vowel
            "" to ""
        }
    }

    private fun mapSingleCodaChar(ch: Char): String {
        return when (ch) {
            'm' -> "m"
            'n', 'l' -> "n"
            'p', 'b', 'f', 'v' -> "p"
            't', 'd', 's', 'z' -> "t"
            'k', 'c', 'g', 'x' -> "c"
            else -> ""
        }
    }

    private fun appendTrailingConsonants(out: MutableList<String>, rawCons: String) {
        if (out.isEmpty()) return
        val (coda, extra) = mapCoda(rawCons, "a")
        if (coda.isNotEmpty()) {
            val combined = tryAppendCoda(out.last(), coda)
            if (combined != null) {
                out[out.lastIndex] = combined
                if (extra.isNotEmpty()) out.add(extra)
                return
            }
        }
        if (extra.isNotEmpty()) out.add(extra)
    }

    /**
     * Assembles a guaranteed-valid Vietnamese syllable with proper spelling rules (`k/gh/ngh`,
     * labial `w -> oa/oe/uy/uê/uô`, and acute tone on checked `-p/-t/-c/-ch` codas for crisp Piper prosody).
     */
    private fun buildVietnameseSyllable(
        initial: String,
        vowel: String,
        coda: String,
        forceTone: Char? = null
    ): String {
        var init = initial
        var v = vowel
        var c = coda

        // Handle labial glide 'w' -> Vietnamese medial vowel
        if (init == "w") {
            init = ""
            v = when (v) {
                "a", "ă" -> "oa"
                "e" -> "oe"
                "ê" -> "uê"
                "i" -> "uy"
                "o", "ô" -> "uô"
                "â", "ơ" -> "uâ"
                "ai", "ây" -> "oai"
                else -> "u"
            }
        }

        // Avoid invalid vowel+coda combos
        if (c.isNotEmpty() && v !in VN_CLOSED_NUCLEI) {
            c = ""
        }
        if ((v == "oo" || v == "ôô") && c != "ng" && c != "c") {
            v = "ô"
        }

        // Vietnamese orthography rules before front vowels (e, ê, i, y)
        val startsFront = v.isNotEmpty() && v[0] in "eêiy"
        if (init == "c" && startsFront) init = "k"
        if (init == "g" && startsFront) init = "gh"
        if (init == "ng" && startsFront) init = "ngh"
        if (init == "gi" && v.startsWith("i")) {
            init = "g"
        }
        if (init == "qu" && v.startsWith("u") && v.length > 1) {
            v = v.substring(1)
        }
        if (init == "qu" && v == "u") {
            init = "c"
        }

        // Prevent empty nucleus except "gi"
        if (v.isEmpty() && init != "gi") {
            v = "ơ"
        }

        // Apply tone: forced tone (e.g. huyền on light cluster syllables "cờ", "xờ", "bờ")
        // OR automatic sắc tone on checked stop-coda syllables (-p, -t, -c, -ch) so Piper VITS
        // pronounces them naturally (Vietnamese checked syllables always carry sắc or nặng).
        val toneToApply = forceTone ?: if (c in VN_STOP_CODAS) '\u0301' else null
        val accentedVowel = if (toneToApply != null && v.isNotEmpty()) {
            applyToneToVowel(v, toneToApply)
        } else {
            v
        }

        val candidate = init + accentedVowel + c
        return if (isValidVietnameseWord(candidate)) {
            candidate
        } else {
            // Safe fallback: strip coda or fall back to simple open syllable
            val openFallback = init + applyToneToVowel(v.take(1).ifEmpty { "ơ" }, forceTone)
            if (isValidVietnameseWord(openFallback)) openFallback else ""
        }
    }

    private fun applyToneToVowel(vowel: String, tone: Char?): String {
        if (tone == null || vowel.isEmpty()) return vowel
        // Choose main vowel index (prefer accented base vowels or second char of rising diphthongs)
        val targetIdx = when {
            vowel.length == 1 -> 0
            vowel in setOf("oa", "oă", "oe", "uy", "uê", "uâ", "uơ", "iê", "yê", "uô", "ươ") -> 1
            vowel == "uyê" -> 2
            else -> 0
        }
        val baseChar = vowel[targetIdx]
        val accented = if (tone == '\u0301') {
            ACUTE_TONE_VOWEL_MAP[baseChar]?.toString() ?: Normalizer.normalize("$baseChar$tone", Normalizer.Form.NFC)
        } else {
            Normalizer.normalize("$baseChar$tone", Normalizer.Form.NFC)
        }
        return vowel.substring(0, targetIdx) + accented + vowel.substring(targetIdx + 1)
    }

    private fun tryAppendCoda(existingSyllable: String, coda: String): String? {
        if (coda !in VN_CODAS) return null
        val candidate = existingSyllable + coda
        return if (isValidVietnameseWord(candidate)) candidate else null
    }

    private fun isLatinVowel(ch: Char): Boolean = ch in "aeiou"

    private fun isLatinVowelGroup(a: Char, b: Char): Boolean {
        val pair = "$a$b"
        return pair in setOf(
            "ee", "ea", "oo", "ou", "ow", "au", "aw", "ai", "ay",
            "ei", "ey", "oi", "oy", "ie", "oa", "oe", "ue", "ui", "eu", "ew",
            "ia", "io", "iu", "ua", "uo"
        )
    }

    private fun collapseDoubleChars(s: String): String {
        if (s.length <= 1) return s
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (sb.isEmpty() || sb[sb.length - 1] != ch) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun splitPunctuation(raw: String): SplitToken {
        var token = raw
        var leading = ""
        var trailing = ""
        LEADING_PUNCT_REGEX.find(token)?.let { m ->
            leading = m.groupValues[1]
            token = m.groupValues[2]
        }
        if (token.isNotEmpty()) {
            TRAILING_PUNCT_REGEX.find(token)?.let { m ->
                token = m.groupValues[1]
                trailing = m.groupValues[2]
            }
        }
        return SplitToken(raw = raw, leadingPunct = leading, core = token, trailingPunct = trailing)
    }

    private fun loadLexicon(): Lexicon {
        val phrases = HashMap<String, String>(256)
        val acronyms = HashMap<String, String>(256)
        val always = HashMap<String, String>(2048)
        val contextProper = HashMap<String, String>(256)
        val korean = HashMap<String, String>(600)
        var maxPhraseWords = 3

        val stream = ForeignWordTransliterator::class.java.getResourceAsStream("/tts/foreign_lexicon.tsv")
        if (stream != null) {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                var section = ""
                reader.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    if (line.startsWith("[") && line.endsWith("]")) {
                        section = line
                        return@forEachLine
                    }
                    val tabIdx = line.indexOf('\t')
                    if (tabIdx <= 0 || tabIdx >= line.length - 1) return@forEachLine
                    val key = line.substring(0, tabIdx).trim()
                    val value = line.substring(tabIdx + 1).trim()
                    if (key.isEmpty() || value.isEmpty()) return@forEachLine
                    when (section) {
                        "[PHRASE]" -> {
                            val k = key.lowercase(Locale.ROOT)
                            phrases[k] = value
                            val wc = k.count { it == ' ' } + 1
                            if (wc > maxPhraseWords) maxPhraseWords = wc
                        }
                        "[ACRONYM]" -> acronyms[key.uppercase(Locale.ROOT)] = value
                        "[ALWAYS]" -> always[key.lowercase(Locale.ROOT)] = value
                        "[CONTEXT_PROPER]" -> contextProper[key.lowercase(Locale.ROOT)] = value
                        "[KOREAN]" -> korean[key.lowercase(Locale.ROOT)] = value
                    }
                }
            }
        }

        return Lexicon(
            phrases = phrases,
            acronyms = acronyms,
            always = always,
            contextProper = contextProper,
            koreanSyllables = korean,
            maxPhraseWords = maxPhraseWords
        )
    }
}
