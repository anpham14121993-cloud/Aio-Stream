package com.nuvio.tv.core.tts

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForeignWordTransliteratorTest {

    @After
    fun tearDown() {
        ForeignWordTransliterator.clearCustomGlossary()
    }

    @Test
    fun `preserves pure Vietnamese sentences including capitalized and all-caps text`() {
        val samples = listOf(
            "Xin chào, hôm nay trời rất đẹp!",
            "May quá, con đi theo anh ăn thịt heo ở Hồ Chí Minh.",
            "Song song với nhau, các bạn nam và nữ đều vui vẻ.",
            "XIN CHÀO, DỪNG LẠI NGAY!",
            "Nguyễn Quốc Huyền đi qua đường Hoàng Hoa Thám."
        )
        for (sentence in samples) {
            assertEquals(
                "Pure Vietnamese sentence must remain untouched: $sentence",
                sentence,
                ForeignWordTransliterator.transliterate(sentence)
            )
        }
    }

    @Test
    fun `transliterates English and Western character names places phrases and possessives`() {
        assertEquals(
            "Chào anh giôn, tôi là mai cồ ở niu oóc.",
            ForeignWordTransliterator.transliterate("Chào anh John, tôi là Michael ở New York.")
        )
        assertEquals(
            "sơ lốc hôm sống tại luân đôn còn uôn tơ oai ở oa sinh tơn.",
            ForeignWordTransliterator.transliterate("Sherlock Holmes sống tại London còn Walter White ở Washington.")
        )
        assertEquals(
            "ê li da bét bay tới lốt an giơ lét và xan phờ ran xít cô.",
            ForeignWordTransliterator.transliterate("Elizabeth bay tới Los Angeles và San Francisco.")
        )
        assertEquals(
            "Xe của giôn rất đẹp.",
            ForeignWordTransliterator.transliterate("Xe của John's rất đẹp.")
        )
        // Western accented Latin names
        assertEquals(
            "hô xê và phờ răng xoa thích pô kê mon.",
            ForeignWordTransliterator.transliterate("José và François thích Pokémon.")
        )
    }

    @Test
    fun `transliterates Korean names places hyphenated compounds and Hangul`() {
        assertEquals(
            "pắc chi xâng và xon hưng min đến từ xơ un và bu xan.",
            ForeignWordTransliterator.transliterate("Park Ji-sung và Son Heung-min đến từ Seoul và Busan.")
        )
        assertEquals(
            "châng cúc và chi min ở cang nam, in chơn.",
            ForeignWordTransliterator.transliterate("Jungkook và Jimin ở Gangnam, Incheon.")
        )
        // Unseen Korean Romanized compounds via DP Korean syllabifier
        assertEquals("xâng nam", ForeignWordTransliterator.transliterate("Seongnam"))
        assertEquals("châng chu", ForeignWordTransliterator.transliterate("Cheongju"))
        assertEquals("béc hiên", ForeignWordTransliterator.transliterate("Baekhyun"))
        assertEquals("te diên", ForeignWordTransliterator.transliterate("Taeyeon"))

        // Native Hangul script (previously muted completely by VietnameseG2P)
        val seoulHangul = ForeignWordTransliterator.transliterate("서울")
        assertTrue("Expected valid Vietnamese syllables for 서울, got '$seoulHangul'", seoulHangul.split(" ").size == 2)
        assertTrue(seoulHangul.split(" ").all { ForeignWordTransliterator.isValidVietnameseWord(it) })

        val busanHangul = ForeignWordTransliterator.transliterate("부산")
        assertTrue("Expected valid Vietnamese syllables for 부산, got '$busanHangul'", busanHangul.split(" ").size == 2)
        assertTrue(busanHangul.split(" ").all { ForeignWordTransliterator.isValidVietnameseWord(it) })

        val kimMinJi = ForeignWordTransliterator.transliterate("김민지")
        assertTrue("Expected 3 syllables for 김민지, got '$kimMinJi'", kimMinJi.split(" ").size == 3)
        assertTrue(kimMinJi.split(" ").all { ForeignWordTransliterator.isValidVietnameseWord(it) })
    }

    @Test
    fun `transliterates Japanese Romaji and Kana names and places`() {
        assertEquals(
            "na ru tô và xa xu kê đến tô ki ô và ki ô tô.",
            ForeignWordTransliterator.transliterate("Naruto và Sasuke đến Tokyo và Kyoto.")
        )
        // Unseen Japanese Romaji names
        assertEquals("ta ca ha si", ForeignWordTransliterator.transliterate("Takahashi"))
        assertEquals("oa ta na bê", ForeignWordTransliterator.transliterate("Watanabe"))
        assertEquals("cu rô xa ki", ForeignWordTransliterator.transliterate("Kurosaki"))

        // Native Japanese Katakana / Hiragana
        assertEquals("na ru tô", ForeignWordTransliterator.transliterate("ナルト"))
        assertEquals("xa xu kê", ForeignWordTransliterator.transliterate("サスケ"))
        val tokyoKana = ForeignWordTransliterator.transliterate("とうきょう")
        assertTrue(tokyoKana.split(" ").all { ForeignWordTransliterator.isValidVietnameseWord(it) })
    }

    @Test
    fun `transliterates acronyms mixed alphanumeric codes and context-sensitive names`() {
        assertEquals("bi ti ét", ForeignWordTransliterator.transliterate("BTS"))
        assertEquals("na xa", ForeignWordTransliterator.transliterate("NASA"))
        assertEquals("en oai pi đi", ForeignWordTransliterator.transliterate("NYPD"))
        assertEquals("pi ét năm", ForeignWordTransliterator.transliterate("PS5"))
        assertEquals("ép một", ForeignWordTransliterator.transliterate("F1"))
        assertEquals("vi ti vi", ForeignWordTransliterator.transliterate("VTV"))

        // Context-sensitive short proper nouns trigger next to foreign words, not in Vietnamese phrases
        assertEquals("tôm cờ ru", ForeignWordTransliterator.transliterate("Tom Cruise"))
        assertEquals("mây pác cơ", ForeignWordTransliterator.transliterate("May Parker"))
        assertEquals("xông hê ki ô", ForeignWordTransliterator.transliterate("Song Hye-kyo"))
        assertEquals("kinh a thơ", ForeignWordTransliterator.transliterate("King Arthur"))
        assertEquals("May quá!", ForeignWordTransliterator.transliterate("May quá!"))
        assertEquals("Song song với nhau", ForeignWordTransliterator.transliterate("Song song với nhau"))
    }

    @Test
    fun `rule-based fallback produces valid Vietnamese syllables for unseen fantasy and sci-fi names`() {
        val unseenNames = listOf(
            "Stormtrooper",
            "Starkiller",
            "Brightwood",
            "Blackstone",
            "Silverbridge",
            "Dragonspire",
            "Shadowmere",
            "Valkyria",
            "Krystopher",
            "Gwyneth"
        )
        for (name in unseenNames) {
            val transliterated = ForeignWordTransliterator.transliterate(name)
            assertFalse("Expected non-blank transliteration for $name", transliterated.isBlank())
            val syllables = transliterated.split(" ").filter { it.isNotEmpty() }
            assertTrue("Expected >= 2 syllables for $name, got '$transliterated'", syllables.size >= 2)
            for (syl in syllables) {
                assertTrue(
                    "Fallback syllable '$syl' (from $name -> '$transliterated') must be valid Vietnamese",
                    ForeignWordTransliterator.isValidVietnameseWord(syl)
                )
            }
            val ipa = VietnameseG2P.textToIpa(name)
            assertTrue("Expected multi-syllable IPA for $name, got '$ipa'", ipa.split(" ").size >= 2)
        }
    }

    @Test
    fun `VietnameseG2P integrates transliteration cleanly for foreign names`() {
        val johnIpa = VietnameseG2P.textToIpa("John")
        // Previously collapsed to "ˈɔ"; now maps via "giôn" -> "zˈon"
        assertTrue("Expected initial z and coda n for John, got '$johnIpa'", johnIpa.startsWith("z") && johnIpa.endsWith("n"))

        val washingtonIpa = VietnameseG2P.textToIpa("Washington")
        assertEquals("Expected 3 IPA syllables for Washington, got '$washingtonIpa'", 3, washingtonIpa.split(" ").size)

        val jungkookIpa = VietnameseG2P.textToIpa("Jungkook")
        assertEquals("Expected 2 IPA syllables for Jungkook, got '$jungkookIpa'", 2, jungkookIpa.split(" ").size)

        val hangulIpa = VietnameseG2P.textToIpa("서울")
        assertTrue("Expected non-empty IPA for Hangul 서울, got '$hangulIpa'", hangulIpa.isNotBlank())
    }

    @Test
    fun `every bundled lexicon entry emits only valid VietnameseG2P syllables`() {
        val stream = ForeignWordTransliterator::class.java.getResourceAsStream("/tts/foreign_lexicon.tsv")
        assertTrue("Bundled /tts/foreign_lexicon.tsv resource must exist", stream != null)
        var checked = 0
        stream!!.bufferedReader(Charsets.UTF_8).use { reader ->
            reader.forEachLine { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("[")) return@forEachLine
                val parts = line.split('\t')
                assertEquals("Expected key<TAB>value format on line: $line", 2, parts.size)
                val syllables = parts[1].trim().split(Regex("""\s+"""))
                for (syl in syllables) {
                    assertTrue(
                        "Invalid Vietnamese syllable '$syl' in lexicon entry '${parts[0]} -> ${parts[1]}'",
                        ForeignWordTransliterator.isValidVietnameseWord(syl)
                    )
                    assertTrue(
                        "VietnameseG2P returned empty IPA for '$syl' in '${parts[0]} -> ${parts[1]}'",
                        VietnameseG2P.convertSingleWord(syl).isNotEmpty()
                    )
                }
                checked++
            }
        }
        assertTrue("Expected rich bundled lexicon (>2000 entries), got $checked", checked > 2000)
    }

    @Test
    fun `custom user glossary overrides bundled entries and can be cleared`() {
        ForeignWordTransliterator.setCustomGlossary(
            mapOf(
                "john" to "giôn đặc biệt",
                "xylar" to "xai la"
            )
        )
        assertEquals("giôn đặc biệt gặp xai la", ForeignWordTransliterator.transliterate("John gặp Xylar"))

        ForeignWordTransliterator.clearCustomGlossary()
        assertEquals("giôn", ForeignWordTransliterator.transliterate("John"))
    }
}
