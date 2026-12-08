package com.nuvio.tv.core.proxy

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM/Android crypto & URL helpers for AbyssCDN (HX) direct Edge-CDN playback:
 * - Cloudflare R2 part URL resolution (`baseUrl`, `baseUrl + "1"`, ...)
 * - 2 MB Edge-CDN chunk URL signing (`/sora/<size>/<doubleBase64(AES-256-CTR(path))>`)
 * - 64 KB head decryption (`AES-256-CTR` keyed by lowercase MD5 hex of filename)
 */
internal object AbyssCdnCrypto {

    const val HEAD_ENCRYPT_BYTES: Int = 65_536
    const val DEFAULT_CHUNK_BYTES: Long = 2L * 1024L * 1024L

    private val hexChars = "0123456789abcdef".toCharArray()
    private val b64Chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

    fun md5Utf8Hex(input: String): String =
        md5BytesHex(input.toByteArray(StandardCharsets.UTF_8))

    /**
     * Replicates AbyssCDN's npm `md5(Number)` quirk where each decimal digit char
     * is hashed as its numeric value `0..9` rather than ASCII `0x30..0x39`.
     */
    fun md5NumberHex(size: Long): String {
        val digits = size.toString()
        val bytes = ByteArray(digits.length) { i ->
            val d = digits[i] - '0'
            (if (d in 0..9) d else 0).toByte()
        }
        return md5BytesHex(bytes)
    }

    private fun md5BytesHex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun encryptSoraPath(pathStr: String, totalSize: Long): String {
        val keyBytes = md5NumberHex(totalSize).toByteArray(StandardCharsets.US_ASCII)
        val ivBytes = keyBytes.copyOfRange(0, 16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val ct = cipher.doFinal(pathStr.toByteArray(StandardCharsets.UTF_8))
        val b1 = encodeBase64NoPad(ct)
        return encodeBase64NoPad(b1.toByteArray(StandardCharsets.US_ASCII))
    }

    fun hasMp4FtypSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return true
        }
        val lim = minOf(bytes.size, 1024)
        val headAscii = String(bytes, 0, lim, StandardCharsets.ISO_8859_1)
        return headAscii.contains("ftypisom") || headAscii.contains("ftypmp42")
    }

    fun decryptFirst64K(rawBytes: ByteArray, keyString: String?): ByteArray {
        if (rawBytes.isEmpty() || keyString.isNullOrBlank()) return rawBytes
        if (hasMp4FtypSignature(rawBytes)) return rawBytes
        val keyBytes = md5Utf8Hex(keyString).toByteArray(StandardCharsets.US_ASCII)
        val ivBytes = keyBytes.copyOfRange(0, 16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val dec = cipher.doFinal(rawBytes)
        return if (hasMp4FtypSignature(dec)) dec else rawBytes
    }

    fun buildR2PartUrl(baseUrl: String, partIndex: Long): String =
        if (partIndex <= 0L) baseUrl else "$baseUrl$partIndex"

    fun buildChunkUrl(
        baseOrigin: String,
        md5Id: String,
        resId: Int,
        totalSize: Long,
        chunkSize: Long,
        partIndex: Long
    ): String {
        val origin = baseOrigin.trimEnd('/')
        val path = "/mp4/$md5Id/$resId/$totalSize/$chunkSize/$partIndex"
        val enc = encryptSoraPath(path, totalSize)
        return "$origin/sora/$totalSize/$enc"
    }

    fun filenameOfUrl(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/')

    internal fun encodeBase64NoPad(input: ByteArray): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val has1 = i + 1 < input.size
            val has2 = i + 2 < input.size
            val b1 = if (has1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) input[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(b64Chars[(triple ushr 18) and 0x3F])
            sb.append(b64Chars[(triple ushr 12) and 0x3F])
            if (has1) sb.append(b64Chars[(triple ushr 6) and 0x3F])
            if (has2) sb.append(b64Chars[triple and 0x3F])
            i += 3
        }
        return sb.toString()
    }
}
