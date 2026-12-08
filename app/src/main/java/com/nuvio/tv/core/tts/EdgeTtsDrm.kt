package com.nuvio.tv.core.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Exact Kotlin port of upstream `rany2/edge-tts` (v7.3.0+) `drm.py` and `protocol.py` helpers.
 *
 * Implements the `Sec-MS-GEC` v2 authentication token (`<16-hex CS64>-<64-hex salted SHA-256>`)
 * with RFC 2616 `Date`-header clock-skew correction and random MUID cookie generation.
 */
object EdgeTtsDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val CHROMIUM_MAJOR_VERSION = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    const val WSS_BASE_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
    const val EDGE_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 " +
            "Safari/537.36 Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"

    private const val WIN_EPOCH_SECONDS = 11_644_473_600L
    private const val TICKS_PER_SECOND = 10_000_000L

    private val SHA256_INITIAL = intArrayOf(
        0x6A09E667,
        0xBB67AE85.toInt(),
        0x3C6EF372,
        0xA54FF53A.toInt(),
        0x510E527F,
        0x9B05688C.toInt(),
        0x1F83D9AB,
        0x5BE0CD19
    )

    private val SHA256_STATE = intArrayOf(
        0xFD9FBEA2.toInt(),
        0x91243CE7.toInt(),
        0xBE499094.toInt(),
        0xCD2E1E0A.toInt(),
        0x6C006F49,
        0x04BD35AB,
        0xFEB0A7E4.toInt(),
        0x03EFFBD2
    )

    private val SHA256_SCHEDULE = intArrayOf(
        0xEB24BF9E.toInt(),
        0x1558691F,
        0xA0C09EE2.toInt(),
        0x0CFA32BA,
        0xA622EE8C.toInt(),
        0xD1DD9491.toInt(),
        0xC0DD25A0.toInt(),
        0xF9E70AB6.toInt(),
        0xF0C31573.toInt(),
        0x7058CE4E,
        0x7188E606,
        0x00E5AB33,
        0xD258B060.toInt(),
        0x72766564
    )

    private val SHA256_ROUND_CONSTANTS = intArrayOf(
        0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
        0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
        0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
        0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
        0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
        0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
        0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
        0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
        0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
        0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
        0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
        0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt()
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
    private val SHA256_BLOCK_CONSTANTS = IntArray(64) { idx ->
        if (idx == 14) SHA256_ADJUSTMENT else SHA256_ROUND_CONSTANTS[idx]
    }
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0

    private val CS64_COEFF = intArrayOf(
        0xE82E91B1.toInt(), 0x44DE24C6, 0x3BEB65BC, 0xC89C5933.toInt(),
        0x8D1EC211.toInt(), 0x314EF5D5, 0xE92491B1.toInt(), 0xF0A5B9D5.toInt(),
        0x06064CF3, 0xDA79FA60.toInt(), 0xBED20560.toInt(), 0x89F9C9F8.toInt(),
        0x35FA38C6, 0xCB49E3C6.toInt()
    )

    private val CS64_OFFSET = intArrayOf(
        0xB32700D0.toInt(), 0x88DFF51D.toInt(), 0x29514038, 0xB328CBDF.toInt(),
        0xD405B4D5.toInt(), 0x26E55F3C, 0x607801C6, 0x82B2C1FB.toInt(),
        0xFA51A3DA.toInt(), 0x207CC464, 0x3C3C74F3, 0xD2D14B61.toInt(),
        0xBB04A2C1.toInt(), 0xC5626167.toInt()
    )

    private const val CS64_FACTOR = 0x82893933.toInt()
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1A.toInt()
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000

    private val secureRandom = SecureRandom()

    @Volatile
    private var clockSkewSeconds: Long = 0L

    fun currentUnixSeconds(): Long = (System.currentTimeMillis() / 1000L) + clockSkewSeconds

    fun adjustClockSkewFromDateHeader(dateHeader: String?): Boolean {
        val serverUnix = parseRfc2616DateSeconds(dateHeader) ?: return false
        val localNow = System.currentTimeMillis() / 1000L
        clockSkewSeconds = serverUnix - localNow
        return true
    }

    internal fun resetClockSkewForTest() {
        clockSkewSeconds = 0L
    }

    fun parseRfc2616DateSeconds(dateHeader: String?): Long? {
        val raw = dateHeader?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(raw)
            }.getOrNull()
            if (parsed != null) {
                return parsed.time / 1000L
            }
        }
        return null
    }

    fun generateSecMsGecV2(unixSeconds: Long = currentUnixSeconds()): String {
        var ticks = unixSeconds + WIN_EPOCH_SECONDS
        ticks -= Math.floorMod(ticks, 300L)
        ticks *= TICKS_PER_SECOND
        val payload = "${ticks}${TRUSTED_CLIENT_TOKEN}".toByteArray(Charsets.US_ASCII)
        val sha = sha256Digest(payload)
        val cs64 = cs64DigestHex(payload, sha)
        return "$cs64-${bytesToHexUpper(sha)}"
    }

    fun generateConnectionId(): String = UUID.randomUUID().toString().replace("-", "")

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToHexUpper(bytes)
    }

    fun edgeDateString(nowMillis: Long = System.currentTimeMillis() + clockSkewSeconds * 1000L): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return "${fmt.format(Date(nowMillis))} GMT+0000 (Coordinated Universal Time)"
    }

    fun escapeXml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    val code = ch.code
                    if (code in 0x00..0x08 || code == 0x0B || code == 0x0C || code in 0x0E..0x1F) {
                        sb.append(' ')
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun rotr(v: Int, n: Int): Int = (v ushr n) or (v shl (32 - n))

    private fun rol16(v: Int): Int = (v shl 16) or (v ushr 16)

    private fun sigma0(v: Int): Int = rotr(v, 7) xor rotr(v, 18) xor (v ushr 3)

    private fun sigma1(v: Int): Int = rotr(v, 17) xor rotr(v, 19) xor (v ushr 10)

    private fun expandSchedule(words: IntArray, firstWord: Int) {
        for (i in firstWord until 64) {
            words[i] = sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]
        }
    }

    private fun sha256Rounds(state: IntArray, words: IntArray, firstRound: Int): IntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
        for (i in firstRound until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + s1 + ch + constants[i] + words[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        return intArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(data: ByteArray): IntArray {
        val words = IntArray(64)
        words[14] = ((data[0].toInt() and 0xFF) shl 16) or
            ((data[1].toInt() and 0xFF) shl 8) or
            (data[2].toInt() and 0xFF)
        words[15] = ((data[3].toInt() and 0xFF) shl 24) or
            ((data[4].toInt() and 0xFF) shl 16) or
            ((data[5].toInt() and 0xFF) shl 8) or
            (data[6].toInt() and 0xFF)

        for (i in 16 until 30) {
            var v = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                v += if (i == 16) {
                    sigma1(words[i - 2]) xor SHA256_SIGMA1_ADJUSTMENT
                } else {
                    sigma1(words[i - 2])
                }
            }
            if (i - 7 >= 14) {
                v += words[i - 7]
            }
            if (i - 15 >= 14) {
                v += if (i == 29) {
                    sigma0(words[i - 15]) xor SHA256_SIGMA0_ADJUSTMENT
                } else {
                    sigma0(words[i - 15])
                }
            }
            words[i] = v
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return IntArray(8) { idx -> SHA256_INITIAL[idx] + working[idx] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least seven bytes" }
        val totalLen = 57 + data.size
        val zeroPad = Math.floorMod(55 - totalLen, 64)
        val tailLen = data.size - 7
        val padded = ByteArray(tailLen + 1 + zeroPad + 8)
        System.arraycopy(data, 7, padded, 0, tailLen)
        padded[tailLen] = 0x80.toByte()
        val bitLen = totalLen.toLong() * 8L
        val lenOff = padded.size - 8
        for (i in 0 until 8) {
            padded[lenOff + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
        }

        var state = sha256Init(data)
        val words = IntArray(64)
        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                words[i] = ((padded[p].toInt() and 0xFF) shl 24) or
                    ((padded[p + 1].toInt() and 0xFF) shl 16) or
                    ((padded[p + 2].toInt() and 0xFF) shl 8) or
                    (padded[p + 3].toInt() and 0xFF)
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            for (i in 0 until 8) {
                state[i] = state[i] + working[i]
            }
            off += 64
        }

        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (word in state) {
            out.putInt(word)
        }
        return out.array()
    }

    private fun readLeInt(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun wordsLe4Even(data: ByteArray): IntArray {
        val rawLen = 1 + data.size // leading 0x00 byte + data
        val paddedBytesLen = ((rawLen + 3) / 4) * 4
        var wordCount = paddedBytesLen / 4
        if (wordCount % 2 == 1) wordCount++
        val padded = ByteArray(wordCount * 4)
        // padded[0] stays 0x00
        System.arraycopy(data, 0, padded, 1, data.size)
        return IntArray(wordCount) { i -> readLeInt(padded, i * 4) }
    }

    private fun cs64DigestHex(data: ByteArray, digest: ByteArray): String {
        val keyA = readLeInt(digest, 0) or 1
        val keyB = readLeInt(digest, 4) or 1
        val factor0 = keyA * CS64_FACTOR
        val factor1 = keyB * CS64_FACTOR

        val dataWords = wordsLe4Even(data)
        val totalTerms = CS64_COEFF.size + dataWords.size
        val terms = IntArray(totalTerms)
        val offsets = IntArray(totalTerms)

        for (i in CS64_COEFF.indices) {
            terms[i] = CS64_COEFF[i] * if ((i and 1) == 0) factor0 else factor1
            offsets[i] = CS64_OFFSET[i]
        }

        for (i in dataWords.indices) {
            val w = dataWords[i]
            val isEven = (i and 1) == 0
            var term = w * if (isEven) keyA else keyB
            var off = rol16(w) * if (isEven) 0xEF0569FB.toInt() else 0xC31713DB.toInt()
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factor0
                off += CS64_ADJUSTMENT1
            }
            terms[CS64_COEFF.size + i] = term
            offsets[CS64_COEFF.size + i] = off
        }

        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0

        var i = 0
        while (i < totalTerms) {
            val x = terms[i]
            val y = terms[i + 1]

            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q

            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state

            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state

            i += 2
        }

        val out = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(swapLast xor state)
            .putInt(swapAcc xor acc)
            .array()
        return bytesToHexUpper(out)
    }

    private fun bytesToHexUpper(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
