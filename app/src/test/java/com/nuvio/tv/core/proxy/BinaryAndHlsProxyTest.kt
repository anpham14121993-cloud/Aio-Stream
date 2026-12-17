package com.nuvio.tv.core.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BinaryAndHlsProxyTest {

    @Test
    fun detectsAndUnwrapsPngDisguisedMpegTs() {
        val tsPayload = ByteArray(188 * 3) { 0x11 }
        tsPayload[0] = 0x47
        tsPayload[188] = 0x47
        tsPayload[376] = 0x47

        val pngHeader = "\u0089PNG\r\n\u001a\nFAKE_IHDR_METADATA_BLOCK".encodeToByteArray()
        val disguised = pngHeader + tsPayload

        val offset = MpegTsSyncDetector.detectSyncOffset(disguised, disguised.size)
        assertEquals(pngHeader.size, offset)
        assertArrayEquals(tsPayload, MpegTsSyncDetector.unwrapSegmentBytes(disguised))
        assertEquals(0, MpegTsSyncDetector.detectSyncOffset(tsPayload, tsPayload.size))

        val noise = ByteArray(600) { 0x22 }
        assertEquals(-1, MpegTsSyncDetector.detectSyncOffset(noise, noise.size))
    }

    @Test
    fun pngDisguisedFmp4IgnoresAccidental0x47PairsNearBufferTail() {
        // Real 67-byte 1x1 PNG header ending with IEND + CRC
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
            0x42, 0x60, 0x82.toByte()
        )
        assertEquals(67, pngHeader.size)

        fun mp4Box(type: String, payloadSize: Int): ByteArray {
            val total = 8 + payloadSize
            val out = ByteArray(total)
            out[0] = ((total ushr 24) and 0xFF).toByte()
            out[1] = ((total ushr 16) and 0xFF).toByte()
            out[2] = ((total ushr 8) and 0xFF).toByte()
            out[3] = (total and 0xFF).toByte()
            val t = type.encodeToByteArray()
            System.arraycopy(t, 0, out, 4, 4)
            return out
        }

        val styp = mp4Box("styp", 16)
        val sidx = mp4Box("sidx", 44)
        val moof = mp4Box("moof", 1200)
        val mdat = mp4Box("mdat", 8192)
        val disguised = pngHeader + styp + sidx + moof + mdat

        // Plant a 2-byte 0x47 pair at stride 188 near the tail of an 8192-byte peek window
        // (previously triggered MpegTsSyncDetector false positive before IsobmffSyncDetector ran).
        disguised[7900] = 0x47
        disguised[7900 + 188] = 0x47

        val detected = DisguisedMediaDetector.detectPayload(disguised, 8192, "image/png")
        assertEquals(67, detected?.syncOffset)
        assertEquals("video/mp4", detected?.contentType)
    }

    @Test
    fun pngDisguisedFmp4DetectsLargeMoofExceedingPeekWindow() {
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
            0x42, 0x60, 0x82.toByte()
        )
        // Build a 12KB moof box (larger than 8KB peek) whose first child is a valid 16-byte mfhd box
        val moofSize = 12 * 1024
        val moof = ByteArray(moofSize)
        moof[0] = ((moofSize ushr 24) and 0xFF).toByte()
        moof[1] = ((moofSize ushr 16) and 0xFF).toByte()
        moof[2] = ((moofSize ushr 8) and 0xFF).toByte()
        moof[3] = (moofSize and 0xFF).toByte()
        System.arraycopy("moof".encodeToByteArray(), 0, moof, 4, 4)
        // Child box at offset 8: 16-byte mfhd
        moof[11] = 16
        System.arraycopy("mfhd".encodeToByteArray(), 0, moof, 12, 4)

        val disguised = pngHeader + moof
        val detected = DisguisedMediaDetector.detectPayload(disguised, 8192, "image/png")
        assertEquals(67, detected?.syncOffset)
        assertEquals("video/mp4", detected?.contentType)
    }

    @Test
    fun empty67BytePngPlaceholderIsFullyStrippedInsteadOfLeakingRawPng() {
        val emptyPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
            0x42, 0x60, 0x82.toByte()
        )
        assertEquals(67, emptyPng.size)
        val detected = DisguisedMediaDetector.detectPayload(emptyPng, emptyPng.size, "image/png", allowEmptyWrapper = true)
        assertEquals(67, detected?.syncOffset)
        assertEquals("video/mp4", detected?.contentType)
        // Before EOF, must not prematurely classify as empty wrapper
        assertEquals(null, DisguisedMediaDetector.detectPayload(emptyPng, emptyPng.size, "image/png", allowEmptyWrapper = false))
    }

    @Test
    fun detectsApngRaWaChunkWithExactBoundedPayloadLengthAndTrailingCrcIend() {
        fun pngChunk(type: String, data: ByteArray, crc: ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44)): ByteArray {
            val len = data.size
            val header = byteArrayOf(
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            ) + type.encodeToByteArray()
            return header + data + crc
        }

        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val apngHead = pngSig +
            pngChunk("IHDR", ByteArray(13)) +
            pngChunk("acTL", ByteArray(8)) +
            pngChunk("fcTL", ByteArray(26)) +
            pngChunk("IDAT", ByteArray(16)) +
            pngChunk("fcTL", ByteArray(26)) +
            pngChunk("fdAT", ByteArray(20))
        // Matches real Fiml4K `/apng/` header size (189 bytes before raWa length field -> 197 before fMP4)
        assertEquals(189, apngHead.size)

        val ftyp = byteArrayOf(0, 0, 0, 24) + "ftypisom".encodeToByteArray() + ByteArray(12)
        val moov = byteArrayOf(0, 0, 0, 16) + "moov".encodeToByteArray() + ByteArray(8)
        val initFmp4 = ftyp + moov
        // CRC with MSB set (> Integer.MAX_VALUE) to mirror real failing CRCs like 0xF2E23656
        val highBitCrc = byteArrayOf(0xF2.toByte(), 0xE2.toByte(), 0x36, 0x56)
        val iend = pngChunk("IEND", ByteArray(0), byteArrayOf(0xAE.toByte(), 0x42, 0x60, 0x82.toByte()))
        val apngInit = apngHead + pngChunk("raWa", initFmp4, highBitCrc) + iend

        val detectedInit = DisguisedMediaDetector.detectPayload(apngInit, apngInit.size, "image/png")
        assertEquals(197, detectedInit?.syncOffset)
        assertEquals("video/mp4", detectedInit?.contentType)
        assertEquals(initFmp4.size.toLong(), detectedInit?.payloadLength)

        // Large media segment where IEND lies far past the 32KB peek window: declared raWa length must still be returned
        val largePayloadLen = 9_155_582
        val rawaHeader = byteArrayOf(
            ((largePayloadLen ushr 24) and 0xFF).toByte(),
            ((largePayloadLen ushr 16) and 0xFF).toByte(),
            ((largePayloadLen ushr 8) and 0xFF).toByte(),
            (largePayloadLen and 0xFF).toByte()
        ) + "raWa".encodeToByteArray()
        val styp = byteArrayOf(0, 0, 0, 24) + "stypmsdh".encodeToByteArray() + ByteArray(12)
        val sidx = byteArrayOf(0, 0, 0, 52) + "sidx".encodeToByteArray() + ByteArray(44)
        val peekSample = apngHead + rawaHeader + styp + sidx + ByteArray(4096)

        val detectedMedia = DisguisedMediaDetector.detectPayload(peekSample, peekSample.size, "image/png", allowEmptyWrapper = false)
        assertEquals(197, detectedMedia?.syncOffset)
        assertEquals("video/mp4", detectedMedia?.contentType)
        assertEquals(largePayloadLen.toLong(), detectedMedia?.payloadLength)

        // Empty 0-byte raWa chunk
        val emptyRawa = apngHead + pngChunk("raWa", ByteArray(0), highBitCrc) + iend
        val detectedEmpty = DisguisedMediaDetector.detectPayload(emptyRawa, emptyRawa.size, "image/png")
        assertEquals(197, detectedEmpty?.syncOffset)
        assertEquals("video/mp4", detectedEmpty?.contentType)
        assertEquals(0L, detectedEmpty?.payloadLength)
    }

    @Test
    fun rewritesMasterAndMediaHlsPlaylistsCompletely() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Vietnamese",URI="audio/vi.m3u8"
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=400000,URI="iframes.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            720p/index.m3u8?token=abc
        """.trimIndent()

        val masterUrl = "https://cdn.example.com/hls/movie/master.m3u8?sig=xyz"
        val rewrittenMaster = HlsAndDashRewriter.rewriteHlsPlaylist(master, masterUrl) { kind, target, ref ->
            "http://127.0.0.1:4444/${kind.name.lowercase()}?u=${HlsAndDashRewriter.urlEncode(target)}&ref=${HlsAndDashRewriter.urlEncode(ref.orEmpty())}"
        }
        assertTrue(rewrittenMaster.contains("URI=\"http://127.0.0.1:4444/hls_playlist?u=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmovie%2Faudio%2Fvi.m3u8"))
        assertTrue(rewrittenMaster.contains("URI=\"http://127.0.0.1:4444/hls_playlist?u=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmovie%2Fiframes.m3u8"))
        assertTrue(rewrittenMaster.contains("http://127.0.0.1:4444/hls_playlist?u=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmovie%2F720p%2Findex.m3u8%3Ftoken%3Dabc&ref=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmovie%2Fmaster.m3u8%3Fsig%3Dxyz"))

        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=AES-128,URI="../keys/main.key",IV=0x01
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:6.0,
            seg_0001.png
            #EXT-X-PART:DURATION=1.0,URI="part_0002.ts"
            #EXT-X-ENDLIST
        """.trimIndent()
        val mediaUrl = "https://cdn.example.com/hls/movie/720p/index.m3u8"
        val rewrittenMedia = HlsAndDashRewriter.rewriteHlsPlaylist(media, mediaUrl) { kind, target, _ ->
            "http://127.0.0.1:4444/${kind.name.lowercase()}?u=$target"
        }
        assertTrue(rewrittenMedia.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"http://127.0.0.1:4444/hls_key?u=https://cdn.example.com/hls/movie/keys/main.key\",IV=0x01"))
        assertTrue(rewrittenMedia.contains("#EXT-X-MAP:URI=\"http://127.0.0.1:4444/hls_segment?u=https://cdn.example.com/hls/movie/720p/init.mp4\""))
        assertTrue(rewrittenMedia.contains("http://127.0.0.1:4444/hls_segment?u=https://cdn.example.com/hls/movie/720p/seg_0001.png"))
        assertTrue(rewrittenMedia.contains("#EXT-X-PART:DURATION=1.0,URI=\"http://127.0.0.1:4444/hls_segment?u=https://cdn.example.com/hls/movie/720p/part_0002.ts\""))
    }

    @Test(expected = DrmProtectedStreamException::class)
    fun refusesSampleAesHlsPlaylists() {
        val drmPlaylist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="https://license.example.com/fps",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:4.0,
            seg0.m4s
        """.trimIndent()
        assertTrue(HlsAndDashRewriter.containsHlsDrm(drmPlaylist))
        HlsAndDashRewriter.rewriteHlsPlaylist(drmPlaylist, "https://cdn.example.com/drm.m3u8") { _, target, _ -> target }
    }

    @Test
    fun rewritesNonDrmDashAndBlocksDrmDash() {
        val mpd = """
            <?xml version="1.0" encoding="utf-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
              <BaseURL>segments/</BaseURL>
              <Period><AdaptationSet/></Period>
            </MPD>
        """.trimIndent()
        val rewritten = HlsAndDashRewriter.rewriteDashManifest(mpd, "https://cdn.example.com/dash/manifest.mpd") { base ->
            "http://127.0.0.1:4444/rel/${HlsAndDashRewriter.encodeBase64Url(base)}/"
        }
        assertFalse(rewritten.contains("<BaseURL>segments/</BaseURL>"))
        assertTrue(rewritten.contains("http://127.0.0.1:4444/rel/"))

        val drmMpd = """
            <MPD><Period><AdaptationSet><ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/></AdaptationSet></Period></MPD>
        """.trimIndent()
        assertTrue(HlsAndDashRewriter.containsDashDrm(drmMpd))
        var threw = false
        try {
            HlsAndDashRewriter.rewriteDashManifest(drmMpd, "https://cdn.example.com/drm.mpd") { it }
        } catch (_: DrmProtectedStreamException) {
            threw = true
        }
        assertTrue(threw)
    }
}
