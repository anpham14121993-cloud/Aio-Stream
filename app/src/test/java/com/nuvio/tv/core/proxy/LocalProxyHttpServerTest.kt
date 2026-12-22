package com.nuvio.tv.core.proxy

import com.nuvio.tv.domain.model.LocalProxyHints
import com.nuvio.tv.domain.model.LocalProxyMode
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LocalProxyHttpServerTest {

    private lateinit var upstream: MockWebServer
    private lateinit var server: LocalProxyHttpServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        upstream = MockWebServer()
        upstream.start()
        client = OkHttpClient.Builder().build()
        server = LocalProxyHttpServer { client }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        upstream.shutdown()
    }

    @Test
    fun hfXor256StreamsFullAndArbitraryRangesAfter302And401Refresh() {
        val plain = ByteArray(2048) { idx ->
            when (idx) {
                4 -> 'f'.code.toByte()
                5 -> 't'.code.toByte()
                6 -> 'y'.code.toByte()
                7 -> 'p'.code.toByte()
                else -> ((idx * 19 + 3) and 0xFF).toByte()
            }
        }
        val encryptedBody = plain.copyOf()
        HfXor256Transform().transformInPlace(encryptedBody, 0, encryptedBody.size, 0L)
        val fullObject = ByteArray(64) { 0x7A } + encryptedBody

        var refreshCount = 0
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/expired") -> MockResponse().setResponseCode(401)
                    path.startsWith("/meta.json") -> {
                        refreshCount++
                        val freshUrl = upstream.url("/redirect-hf").toString()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"url":"$freshUrl","headers":{"Authorization":"Bearer fresh_token"}}""")
                    }
                    path.startsWith("/redirect-hf") -> {
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", upstream.url("/cdn/object?X-Amz-Signature=sig123").toString())
                    }
                    path.startsWith("/cdn/object") -> {
                        // Cross-origin style presigned target should still serve content cleanly.
                        serveRangedBytes(request, fullObject, "application/octet-stream")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/expired").toString(),
            targetUrl = upstream.url("/expired").toString(),
            mode = LocalProxyMode.HF_XOR_256,
            headers = mapOf("Authorization" to "Bearer stale_token"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "hf-xor-256",
                autoKey = true,
                metadataUrl = upstream.url("/meta.json").toString()
            )
        )
        val proxyUrl = server.buildSessionEntryUrl(session, "media")

        // HEAD check reports decoded Content-Length (2048) with 0 body
        client.newCall(Request.Builder().url(proxyUrl).head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("2048", resp.header("Content-Length"))
            assertEquals("bytes", resp.header("Accept-Ranges"))
            assertEquals(0, resp.body?.bytes()?.size ?: 0)
        }
        assertEquals(1, refreshCount)

        // Full GET decrypts exact payload
        client.newCall(Request.Builder().url(proxyUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }

        // Mid-stream Range GET across 256-byte XOR cycle boundary
        client.newCall(
            Request.Builder().url(proxyUrl).addHeader("Range", "bytes=300-699").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes 300-699/2048", resp.header("Content-Range"))
            assertEquals("400", resp.header("Content-Length"))
            assertArrayEquals(plain.copyOfRange(300, 700), resp.body!!.bytes())
        }

        // Out-of-bounds Range returns 416
        client.newCall(
            Request.Builder().url(proxyUrl).addHeader("Range", "bytes=5000-5100").get().build()
        ).execute().use { resp ->
            assertEquals(416, resp.code)
            assertEquals("bytes */2048", resp.header("Content-Range"))
        }
    }

    @Test
    fun hfXor256MultiLaneStreams9MbMkvCachesCdnRedirectAndAutoDetectsKey() {
        val totalDecoded = 9 * 1024 * 1024 // > 6MB threshold triggers 4-lane pipeline (512KB + 2MB + 3MB + 3MB + tail)
        val customKey = ByteArray(256) { idx -> ((idx * 29 + 5) and 0xFF).toByte() }
        // Sparse zero-rich payload like MKV padding, plus real EBML signature at byte 0
        val plain = ByteArray(totalDecoded) { idx ->
            when {
                idx == 0 -> 0x1A
                idx == 1 -> 0x45
                idx == 2 -> 0xDF.toByte()
                idx == 3 -> 0xA3.toByte()
                idx % 97 == 0 -> ((idx * 7) and 0xFF).toByte()
                else -> 0
            }
        }
        val encrypted = plain.copyOf()
        HfXor256Transform(headerSize = 64, xorKey = customKey).transformInPlace(encrypted, 0, encrypted.size, 0L)
        val fullRaw = ByteArray(64) { 0x50 } + encrypted

        var redirectHits = 0
        var cdnRangeHits = 0
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/entry") -> {
                        redirectHits++
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", upstream.url("/fast-cdn/movie.pth").toString())
                    }
                    path.startsWith("/fast-cdn/movie.pth") -> {
                        cdnRangeHits++
                        serveRangedBytes(request, fullRaw, "application/octet-stream")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/entry").toString(),
            targetUrl = upstream.url("/entry").toString(),
            mode = LocalProxyMode.HF_XOR_256,
            headers = emptyMap(),
            hints = LocalProxyHints(enabled = true, mode = "hf-xor-256", autoKey = true)
        )
        // Single-stream profile ("smedia") enables adaptive multi-lane throughput pipeline
        val proxyUrl = server.buildSessionEntryUrl(session, "smedia")

        // Open-ended streaming GET exercises adaptive multi-lane pipeline & Matroska Content-Type inference
        client.newCall(Request.Builder().url(proxyUrl).addHeader("Range", "bytes=0-").get().build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/x-matroska", resp.header("Content-Type"))
            assertEquals(totalDecoded.toString(), resp.header("Content-Length"))
            val actual = resp.body!!.bytes()
            assertArrayEquals(plain, actual)
        }
        // 302 redirect only happened once during initial probe; all chunks hit cached CDN URL directly.
        assertEquals(1, redirectHits)
        assertTrue("Expected multi-chunk adaptive fetches, got $cdnRangeHits", cdnRangeHits >= 4)

        // Open-ended mid-file seek still works cleanly via adaptive pipeline without triggering another 302
        val seekStart = 4 * 1024 * 1024 + 123
        client.newCall(
            Request.Builder().url(proxyUrl).addHeader("Range", "bytes=$seekStart-").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(seekStart, plain.size), resp.body!!.bytes())
        }
        assertEquals(1, redirectHits)
    }

    @Test
    fun exoPlayerMediaProfileForwardsRanges1To1AndReusesHttp11KeepAlive() {
        val totalDecoded = 4 * 1024 * 1024
        val customKey = ByteArray(256) { idx -> ((idx * 17 + 11) and 0xFF).toByte() }
        val plain = ByteArray(totalDecoded) { idx ->
            when {
                idx == 0 -> 0x1A
                idx == 1 -> 0x45
                idx == 2 -> 0xDF.toByte()
                idx == 3 -> 0xA3.toByte()
                idx % 73 == 0 -> ((idx * 13) and 0xFF).toByte()
                else -> 0
            }
        }
        val encrypted = plain.copyOf()
        HfXor256Transform(headerSize = 64, xorKey = customKey).transformInPlace(encrypted, 0, encrypted.size, 0L)
        val fullRaw = ByteArray(64) { 0x41 } + encrypted

        val upstreamRangesAfterWarmup = CopyOnWriteArrayList<String>()
        var warmedUp = false
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/entry") -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", upstream.url("/fast-cdn/movie.pth").toString())
                    path.startsWith("/fast-cdn/movie.pth") -> {
                        if (warmedUp) {
                            upstreamRangesAfterWarmup += request.getHeader("Range").orEmpty()
                        }
                        serveRangedBytes(request, fullRaw, "application/octet-stream")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/entry").toString(),
            targetUrl = upstream.url("/entry").toString(),
            mode = LocalProxyMode.HF_XOR_256,
            headers = emptyMap(),
            hints = LocalProxyHints(enabled = true, mode = "hf-xor-256", autoKey = true)
        )
        // Adaptive ExoPlayer profile ("media") must stream 1:1 without hidden sub-splitting
        val mediaUrl = server.buildSessionEntryUrl(session, "media")
        val tcpConnects = AtomicInteger(0)
        val playerClient = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    tcpConnects.incrementAndGet()
                }
            })
            .build()

        try {
            // Chunk 1 triggers initial probe + autokey + first 1MB range
            playerClient.newCall(
                Request.Builder().url(mediaUrl).addHeader("Range", "bytes=0-1048575").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("keep-alive", resp.header("Connection")?.lowercase())
                assertArrayEquals(plain.copyOfRange(0, 1048576), resp.body!!.bytes())
            }
            warmedUp = true

            // Chunk 2 & 3 simulate ExoPlayer AutoSpeedup 1:1 range requests over the same Keep-Alive socket
            playerClient.newCall(
                Request.Builder().url(mediaUrl).addHeader("Range", "bytes=1048576-2097151").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("keep-alive", resp.header("Connection")?.lowercase())
                assertArrayEquals(plain.copyOfRange(1048576, 2097152), resp.body!!.bytes())
            }
            playerClient.newCall(
                Request.Builder().url(mediaUrl).addHeader("Range", "bytes=2097152-3145727").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("keep-alive", resp.header("Connection")?.lowercase())
                assertArrayEquals(plain.copyOfRange(2097152, 3145728), resp.body!!.bytes())
            }

            // Strictly 1:1 upstream Range forwarding (no sub-splitting on "media") and 1 reused socket
            assertEquals(
                listOf("bytes=1048640-2097215", "bytes=2097216-3145791"),
                upstreamRangesAfterWarmup
            )
            assertEquals(1, tcpConnects.get())
        } finally {
            playerClient.connectionPool.evictAll()
            playerClient.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun hlsProxyRewritesPlaylistsPreservesRefererAndUnwrapsPngTsSegments() {
        val tsPayload = ByteArray(188 * 4) { idx -> (idx and 0xFF).toByte() }.apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
            this[564] = 0x47
        }
        val disguisedSegment = "\u0089PNG\r\n\u001a\nHIDDEN_IMAGE_PREFIX".encodeToByteArray() + tsPayload
        val initSegment = byteArrayOf(0, 0, 0, 8) + "ftyp".encodeToByteArray()
        val aesKey = ByteArray(16) { (it + 1).toByte() }

        var segReferer: String? = null
        var keyCookie: String? = null

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/master.m3u8" -> MockResponse()
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=1200000
                            sub/variant.m3u8?auth=1
                            """.trimIndent()
                        )
                    "/sub/variant.m3u8?auth=1" -> MockResponse()
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-KEY:METHOD=AES-128,URI="secret.key"
                            #EXT-X-MAP:URI="init.mp4"
                            #EXTINF:5.0,
                            seg0.png
                            #EXT-X-ENDLIST
                            """.trimIndent()
                        )
                    "/sub/secret.key" -> {
                        keyCookie = request.getHeader("Cookie")
                        MockResponse()
                            .addHeader("Content-Type", "application/octet-stream")
                            .setBody(Buffer().write(aesKey))
                    }
                    "/sub/init.mp4" -> MockResponse()
                        .addHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(initSegment))
                    "/sub/seg0.png" -> {
                        segReferer = request.getHeader("Referer")
                        MockResponse()
                            .addHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(disguisedSegment))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/master.m3u8").toString(),
            targetUrl = upstream.url("/master.m3u8").toString(),
            mode = LocalProxyMode.HLS_REWRITE,
            headers = mapOf("Cookie" to "sid=999")
        )
        val masterProxyUrl = server.buildSessionEntryUrl(session, "hls")
        val rewrittenMaster = client.newCall(Request.Builder().url(masterProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }
        val variantProxyUrl = rewrittenMaster.lineSequence().first { it.startsWith("http://127.0.0.1:") }

        val rewrittenVariant = client.newCall(Request.Builder().url(variantProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }

        val keyProxyUrl = Regex("""URI="(http://127\.0\.0\.1:[^"]+/key[^"]+)"""").find(rewrittenVariant)!!.groupValues[1]
        val initProxyUrl = Regex("""URI="(http://127\.0\.0\.1:[^"]+/seg[^"]+)"""").find(rewrittenVariant)!!.groupValues[1]
        val segProxyUrl = rewrittenVariant.lineSequence().first { it.startsWith("http://127.0.0.1:") }

        client.newCall(Request.Builder().url(keyProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            assertArrayEquals(aesKey, it.body!!.bytes())
        }
        assertEquals("sid=999", keyCookie)

        client.newCall(Request.Builder().url(initProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            assertArrayEquals(initSegment, it.body!!.bytes())
        }

        client.newCall(Request.Builder().url(segProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            assertTrue(it.header("Content-Type").orEmpty().startsWith("video/mp2t"))
            assertArrayEquals(tsPayload, it.body!!.bytes())
        }
        assertEquals(upstream.url("/sub/variant.m3u8?auth=1").toString(), segReferer)
    }

    @Test
    fun corsOptionsPrefixSkipAndDrmBlockingWorkAsExpected() {
        val prefixed = ByteArray(100) { 0xEE.toByte() } + "REAL_PAYLOAD_DATA".encodeToByteArray()
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/prefixed.bin" -> serveRangedBytes(request, prefixed, "video/mp4")
                    "/drm.m3u8" -> MockResponse().setBody("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\nseg.ts")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val skipSession = server.registerSession(
            originalUrl = upstream.url("/prefixed.bin").toString(),
            targetUrl = upstream.url("/prefixed.bin").toString(),
            mode = LocalProxyMode.PREFIX_SKIP,
            headers = emptyMap(),
            hints = LocalProxyHints(enabled = true, mode = "prefix-skip", skipBytes = 100L)
        )
        val skipUrl = server.buildSessionEntryUrl(skipSession, "media")
        client.newCall(Request.Builder().url(skipUrl).method("OPTIONS", null).build()).execute().use { resp ->
            assertEquals(204, resp.code)
            assertEquals("*", resp.header("Access-Control-Allow-Origin"))
        }
        client.newCall(Request.Builder().url(skipUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("REAL_PAYLOAD_DATA", resp.body!!.string())
        }

        val drmSession = server.registerSession(
            originalUrl = upstream.url("/drm.m3u8").toString(),
            targetUrl = upstream.url("/drm.m3u8").toString(),
            mode = LocalProxyMode.HLS_REWRITE,
            headers = emptyMap()
        )
        val drmUrl = server.buildSessionEntryUrl(drmSession, "hls")
        client.newCall(Request.Builder().url(drmUrl).get().build()).execute().use { resp ->
            assertEquals(403, resp.code)
            assertTrue(resp.body!!.string().contains("DRM"))
        }
    }

    @Test
    fun dashProxyResolvesRelativeSegmentsWithHeaders() {
        val mpdBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <MPD type="static">
              <BaseURL>tracks/</BaseURL>
            </MPD>
        """.trimIndent()
        var segOrigin: String? = null
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/video/manifest.mpd" -> MockResponse().setBody(mpdBody)
                    "/video/tracks/seg-1.m4s" -> {
                        segOrigin = request.getHeader("Origin")
                        MockResponse().setBody("SEGMENT_1_BYTES")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/video/manifest.mpd").toString(),
            targetUrl = upstream.url("/video/manifest.mpd").toString(),
            mode = LocalProxyMode.DASH_REWRITE,
            headers = mapOf("Origin" to "https://player.example.com")
        )
        val mpdProxyUrl = server.buildSessionEntryUrl(session, "dash")
        val rewrittenMpd = client.newCall(Request.Builder().url(mpdProxyUrl).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }
        val baseUrlPrefix = Regex("""<BaseURL>(http://127\.0\.0\.1:[^<]+)</BaseURL>""").find(rewrittenMpd)!!.groupValues[1]
        client.newCall(Request.Builder().url("${baseUrlPrefix}seg-1.m4s").get().build()).execute().use {
            assertEquals(200, it.code)
            assertEquals("SEGMENT_1_BYTES", it.body!!.string())
        }
        assertEquals("https://player.example.com", segOrigin)
    }

    @Test
    fun hfXor256FlushesHeadersAndPartialBodyBeforeUpstreamCompletes() {
        val plain = ByteArray(16 * 1024) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        val encryptedBody = plain.copyOf()
        HfXor256Transform().transformInPlace(encryptedBody, 0, encryptedBody.size, 0L)
        val fullObject = ByteArray(64) { 0x55 } + encryptedBody

        val splitOffset = 4096
        val releaseTail = java.util.concurrent.CountDownLatch(1)
        val upstreamSocket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            try {
                while (!upstreamSocket.isClosed) {
                    val conn = upstreamSocket.accept()
                    Thread {
                        conn.use { s ->
                            val reader = s.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                            val requestLine = reader.readLine() ?: return@use
                            var reqRangeHeader: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) {
                                    reqRangeHeader = line.substringAfter(':').trim()
                                }
                            }
                            val os = s.getOutputStream()
                            if (requestLine.startsWith("HEAD ")) {
                                os.write(
                                    (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Content-Length: ${fullObject.size}\r\n" +
                                            "Connection: close\r\n\r\n"
                                        ).toByteArray(StandardCharsets.US_ASCII)
                                )
                                os.flush()
                            } else {
                                val (start, end) = reqRangeHeader
                                    ?.removePrefix("bytes=")
                                    ?.split('-')
                                    ?.let { parts ->
                                        val sPos = parts[0].toInt()
                                        val ePos = parts.getOrNull(1)?.toIntOrNull() ?: (fullObject.size - 1)
                                        sPos to minOf(ePos, fullObject.size - 1)
                                    } ?: (0 to (fullObject.size - 1))
                                val len = end - start + 1
                                os.write(
                                    (
                                        "HTTP/1.1 206 Partial Content\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Content-Range: bytes $start-$end/${fullObject.size}\r\n" +
                                            "Content-Length: $len\r\n" +
                                            "Connection: close\r\n\r\n"
                                        ).toByteArray(StandardCharsets.US_ASCII)
                                )
                                if (len <= splitOffset) {
                                    os.write(fullObject, start, len)
                                    os.flush()
                                } else {
                                    os.write(fullObject, start, splitOffset)
                                    os.flush()
                                    releaseTail.await(5, java.util.concurrent.TimeUnit.SECONDS)
                                    os.write(fullObject, start + splitOffset, len - splitOffset)
                                    os.flush()
                                }
                            }
                        }
                    }.start()
                }
            } catch (_: Throwable) {
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()

        try {
            val rawUrl = "http://127.0.0.1:${upstreamSocket.localPort}/slow-stream.bin"
            val session = server.registerSession(
                originalUrl = rawUrl,
                targetUrl = rawUrl,
                mode = LocalProxyMode.HF_XOR_256,
                headers = emptyMap(),
                hints = LocalProxyHints(enabled = true, mode = "hf-xor-256", autoKey = false, headerSize = 64)
            )
            val entryUrl = server.buildSessionEntryUrl(session, "media")
            client.newCall(
                Request.Builder().url(entryUrl).header("Range", "bytes=0-${plain.size - 1}").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                val bodyStream = resp.body!!.byteStream()
                val firstChunk = ByteArray(splitOffset - 64)
                var got = 0
                while (got < firstChunk.size) {
                    val r = bodyStream.read(firstChunk, got, firstChunk.size - got)
                    assertTrue(r > 0)
                    got += r
                }
                assertArrayEquals(plain.copyOfRange(0, firstChunk.size), firstChunk)
                releaseTail.countDown()
                val rest = bodyStream.readBytes()
                assertArrayEquals(plain.copyOfRange(firstChunk.size, plain.size), rest)
            }
        } finally {
            releaseTail.countDown()
            runCatching { upstreamSocket.close() }
        }
    }

    @Test
    fun filtersHlsMasterQualityAndUnwrapsPngDisguisedFmp4SegmentsAndServesLocalAddonManifest() {
        fun beBox(type: String, payloadSize: Int, brand: String? = null): ByteArray {
            val total = 8 + payloadSize
            val out = ByteArray(total) { 0x1A }
            out[0] = ((total ushr 24) and 0xFF).toByte()
            out[1] = ((total ushr 16) and 0xFF).toByte()
            out[2] = ((total ushr 8) and 0xFF).toByte()
            out[3] = (total and 0xFF).toByte()
            type.toByteArray(StandardCharsets.US_ASCII).copyInto(out, 4)
            brand?.toByteArray(StandardCharsets.US_ASCII)?.copyInto(out, 8)
            return out
        }

        val pngPrefix = ByteArray(67) { idx -> (idx + 1).toByte() }
        pngPrefix[0] = 0x89.toByte()
        pngPrefix[1] = 'P'.code.toByte()
        pngPrefix[2] = 'N'.code.toByte()
        pngPrefix[3] = 'G'.code.toByte()
        pngPrefix[4] = '\r'.code.toByte()
        pngPrefix[5] = '\n'.code.toByte()
        pngPrefix[6] = 0x1A.toByte()
        pngPrefix[7] = '\n'.code.toByte()

        val initFmp4 = beBox("ftyp", 16, "iso5") + beBox("moov", 40)
        val segFmp4 = beBox("styp", 16, "msdh") + beBox("sidx", 24) + beBox("moof", 48)
        val disguisedInit = pngPrefix + initFmp4
        val disguisedSeg = pngPrefix + segFmp4
        val subtitleBody = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nXin chao\n".toByteArray(StandardCharsets.UTF_8)

        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Tieng Viet",LANGUAGE="vie",DEFAULT=YES,AUTOSELECT=YES,URI="sub_vi.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="eng",DEFAULT=NO,AUTOSELECT=NO,URI="sub_en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,SUBTITLES="subs"
            4k/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,SUBTITLES="subs"
            1080/index.m3u8
        """.trimIndent()

        val variant4kPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="https://cdn.example.com/init.image"
            #EXTINF:6.0,
            https://cdn.example.com/seg1.image
            #EXT-X-ENDLIST
        """.trimIndent().replace("https://cdn.example.com", upstream.url("/cdn").toString().trimEnd('/'))

        val subViPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            vi.vtt
            #EXT-X-ENDLIST
        """.trimIndent()

        val segReferers = CopyOnWriteArrayList<String?>()
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/hls/pacific-rim/master.m3u8") -> {
                        assertTrue("Fragment must not leak to wire URL", request.requestUrl?.fragment == null)
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                            .setBody(masterPlaylist)
                    }
                    path.startsWith("/api/hls/pacific-rim/4k/index.m3u8") -> {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                            .setBody(variant4kPlaylist)
                    }
                    path.startsWith("/api/hls/pacific-rim/sub_vi.m3u8") -> {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                            .setBody(subViPlaylist)
                    }
                    path.startsWith("/api/hls/pacific-rim/vi.vtt") -> {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/vtt; charset=utf-8")
                            .setBody(Buffer().write(subtitleBody))
                    }
                    path.startsWith("/cdn/init.image") -> {
                        segReferers.add(request.getHeader("Referer"))
                        serveRangedBytes(request, disguisedInit, "image/png")
                    }
                    path.startsWith("/cdn/seg1.image") -> {
                        segReferers.add(request.getHeader("Referer"))
                        serveRangedBytes(request, disguisedSeg, "image/png")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val masterWithFragment = upstream.url("/api/hls/pacific-rim/master.m3u8").toString() + "#aio_quality=4k"
        val session = server.registerSession(
            originalUrl = masterWithFragment,
            targetUrl = masterWithFragment,
            mode = LocalProxyMode.HLS_REWRITE,
            headers = mapOf("Referer" to "https://fiml4k.fun/"),
            hints = LocalProxyHints(enabled = true, mode = "hls-rewrite", autoUnwrapTs = true)
        )
        val masterProxyUrl = server.buildSessionEntryUrl(session, "hls")
        val rewrittenMaster = client.newCall(Request.Builder().url(masterProxyUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            resp.body!!.string()
        }
        assertTrue(rewrittenMaster.contains("RESOLUTION=3840x2160"))
        assertTrue(!rewrittenMaster.contains("RESOLUTION=1920x1080"))
        assertTrue(rewrittenMaster.contains("LANGUAGE=\"vie\""))
        assertTrue(!rewrittenMaster.contains("LANGUAGE=\"eng\""))

        val variantProxyUrl = rewrittenMaster.lineSequence().first { it.trim().startsWith("http://127.0.0.1:") }.trim()
        val rewrittenVariant = client.newCall(Request.Builder().url(variantProxyUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            resp.body!!.string()
        }

        val mapProxyUrl = Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(rewrittenVariant)!!.groupValues[1]
        val segProxyUrl = rewrittenVariant.lineSequence().first {
            val t = it.trim()
            t.startsWith("http://127.0.0.1:") && t.contains("seg1.image")
        }.trim()

        client.newCall(Request.Builder().url(mapProxyUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertArrayEquals(initFmp4, resp.body!!.bytes())
        }

        client.newCall(Request.Builder().url(segProxyUrl).head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals(segFmp4.size.toString(), resp.header("Content-Length"))
        }

        client.newCall(
            Request.Builder().url(segProxyUrl).header("Range", "bytes=8-31").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("bytes 8-31/${segFmp4.size}", resp.header("Content-Range"))
            assertArrayEquals(segFmp4.copyOfRange(8, 32), resp.body!!.bytes())
        }

        // Explicit session headers take precedence over playlist referer fallback.
        assertTrue(segReferers.isNotEmpty() && segReferers.all { it == "https://fiml4k.fun/" })

        val subPlaylistUrl = Regex("""URI="(http://127\.0\.0\.1:[^"]+)"""").find(rewrittenMaster)!!.groupValues[1]
        val rewrittenSubPlaylist = client.newCall(Request.Builder().url(subPlaylistUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            resp.body!!.string()
        }
        val vttProxyUrl = rewrittenSubPlaylist.lineSequence().first { it.trim().startsWith("http://127.0.0.1:") }.trim()
        client.newCall(Request.Builder().url(vttProxyUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(resp.header("Content-Type").orEmpty().contains("text/vtt"))
            assertArrayEquals(subtitleBody, resp.body!!.bytes())
        }

        val tempDir = java.nio.file.Files.createTempDirectory("local_js_addon_srv_test").toFile()
        try {
            val jsStore = LocalJsAddonStore(tempDir)
            jsStore.save(
                meta = InstalledLocalJsAddon(
                    id = "community.test.local",
                    name = "Test GitHub Addon",
                    version = "1.0.3",
                    description = "Online addon",
                    scriptUrl = "https://raw.githubusercontent.com/org/repo/main/addons/test.js",
                    repoUrl = "https://github.com/org/repo",
                    manifestJson = """{"id":"community.test.local","name":"Test GitHub Addon","version":"1.0.3"}""",
                    updatedAtMs = 1L
                ),
                scriptCode = "// test"
            )
            server.localJsAddonHandler = LocalJsAddonHandler(
                store = jsStore,
                httpClientProvider = { client },
                scriptRunner = JsAddonScriptRunner { _, _, _, _ -> "{}" }
            )
            val manifestUrl = "http://127.0.0.1:${server.port}${LocalJsAddonHandler.BASE_PATH}/community.test.local/manifest.json"
            client.newCall(Request.Builder().url(manifestUrl).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body!!.string()
                assertTrue(body.contains("community.test.local"))
                assertTrue(body.contains("Test GitHub Addon"))
            }
        } finally {
            server.localJsAddonHandler = null
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun hfXor256MediaResumesSeamlesslyOnMidStreamDisconnectAndExpiredCdn() {
        val totalDecoded = 512 * 1024
        val plain = ByteArray(totalDecoded) { idx ->
            when (idx) {
                0 -> 0x1A
                1 -> 0x45
                2 -> 0xDF.toByte()
                3 -> 0xA3.toByte()
                else -> ((idx * 31 + 7) and 0xFF).toByte()
            }
        }
        val encrypted = plain.copyOf()
        HfXor256Transform().transformInPlace(encrypted, 0, encrypted.size, 0L)
        val fullRaw = ByteArray(64) { 0x62 } + encrypted

        val redirectCount = AtomicInteger(0)
        val cdnV1StreamCalls = AtomicInteger(0)
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/entry") -> {
                        val n = redirectCount.incrementAndGet()
                        val target = if (n == 1) "/cdn-v1/movie.h5" else "/cdn-v2/movie.h5"
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", upstream.url(target).toString())
                    }
                    path.startsWith("/cdn-v1/movie.h5") -> {
                        val range = request.getHeader("Range").orEmpty()
                        if (range == "bytes=0-511") {
                            serveRangedBytes(request, fullRaw, "application/octet-stream")
                        } else if (cdnV1StreamCalls.incrementAndGet() == 1) {
                            // Promise the full range then drop the TCP connection mid-body like HF CDN disconnect
                            val parsed = RangeHeaderParser.parse(range, fullRaw.size.toLong()) as RangeParseResult.SingleRange
                            val start = parsed.spec.start.toInt()
                            val end = (parsed.spec.endInclusive ?: (fullRaw.size - 1L)).toInt()
                            val fullSlice = fullRaw.copyOfRange(start, end + 1)
                            MockResponse()
                                .setResponseCode(206)
                                .addHeader("Accept-Ranges", "bytes")
                                .addHeader("Content-Range", "bytes $start-$end/${fullRaw.size}")
                                .setBody(Buffer().write(fullSlice))
                                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                        } else {
                            // Simulate presigned URL now expired after disconnect
                            MockResponse().setResponseCode(403)
                        }
                    }
                    path.startsWith("/cdn-v2/movie.h5") -> {
                        serveRangedBytes(request, fullRaw, "application/octet-stream")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/entry").toString(),
            targetUrl = upstream.url("/entry").toString(),
            mode = LocalProxyMode.HF_XOR_256,
            headers = emptyMap(),
            hints = LocalProxyHints(enabled = true, mode = "hf-xor-256")
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // Open-ended ExoPlayer Range request survives mid-stream disconnect + CDN expiry without breaking socket
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=0-").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals(totalDecoded.toString(), resp.header("Content-Length"))
            assertArrayEquals(plain, resp.body!!.bytes())
        }
        assertEquals(2, redirectCount.get())
    }

    @Test
    fun hfXor256MediaRetriesTransient503AndDoesNotExtendCdnTtlOnSameUrl() {
        val totalDecoded = 64 * 1024
        val plain = ByteArray(totalDecoded) { idx ->
            when (idx) {
                0 -> 0x1A
                1 -> 0x45
                2 -> 0xDF.toByte()
                3 -> 0xA3.toByte()
                else -> ((idx * 13 + 5) and 0xFF).toByte()
            }
        }
        val encrypted = plain.copyOf()
        HfXor256Transform().transformInPlace(encrypted, 0, encrypted.size, 0L)
        val fullRaw = ByteArray(64) { 0x33 } + encrypted

        val cdn503Left = AtomicInteger(2)
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/entry") -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", upstream.url("/cdn/movie.h5").toString())
                    path.startsWith("/cdn/movie.h5") -> {
                        val range = request.getHeader("Range").orEmpty()
                        if (range != "bytes=0-511" && cdn503Left.getAndDecrement() > 0) {
                            MockResponse().setResponseCode(503)
                        } else {
                            serveRangedBytes(request, fullRaw, "application/octet-stream")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/entry").toString(),
            targetUrl = upstream.url("/entry").toString(),
            mode = LocalProxyMode.HF_XOR_256,
            headers = emptyMap(),
            hints = LocalProxyHints(enabled = true, mode = "hf-xor-256")
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=0-65535").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }

        // Verify updateCdnTarget preserves original stamp when called again with the same URL
        val initialStamp = session.cachedCdnUrlAtMs
        assertTrue(initialStamp > 0L)
        Thread.sleep(15L)
        session.updateCdnTarget(session.cachedCdnUrl!!, session.cachedCdnHeaders)
        assertEquals(initialStamp, session.cachedCdnUrlAtMs)
    }

    @Test
    fun abyssCdnR2DecryptsHeadAndStitchesMultiplePartsWithEofClamp() {
        val totalLen = 200 * 1024
        val partSize = 80 * 1024
        val plain = ByteArray(totalLen) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        // Place valid MP4 ftypmp42 signature at offset 4..11
        "ftypmp42".toByteArray(StandardCharsets.US_ASCII).copyInto(plain, destinationOffset = 4)

        val filename = "efa3cc6e1a6f2052d4b994012697c.204800.5"
        val keyBytes = AbyssCdnCrypto.md5Utf8Hex(filename).toByteArray(StandardCharsets.US_ASCII)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            javax.crypto.spec.IvParameterSpec(keyBytes.copyOfRange(0, 16))
        )
        val part0 = plain.copyOfRange(0, partSize)
        val encHead = cipher.doFinal(part0.copyOfRange(0, AbyssCdnCrypto.HEAD_ENCRYPT_BYTES))
        encHead.copyInto(part0, destinationOffset = 0)
        val part1 = plain.copyOfRange(partSize, partSize * 2)
        val part2 = plain.copyOfRange(partSize * 2, totalLen)

        val headFetchCount = AtomicInteger(0)
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/7/5/f/$filename" -> {
                        if (request.getHeader("Range") == "bytes=0-65535") {
                            headFetchCount.incrementAndGet()
                        }
                        serveRangedBytes(request, part0, "application/octet-stream")
                    }
                    "/7/5/f/${filename}1" -> serveRangedBytes(request, part1, "application/octet-stream")
                    "/7/5/f/${filename}2" -> serveRangedBytes(request, part2, "application/octet-stream")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val r2BaseUrl = upstream.url("/7/5/f/$filename").toString()
        val session = server.registerSession(
            originalUrl = upstream.url("/fallback/sora").toString(),
            targetUrl = upstream.url("/fallback/sora").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "r2",
                totalSize = totalLen.toLong(),
                partSize = partSize.toLong(),
                baseUrl = r2BaseUrl,
                headDecryptKey = filename,
                contentType = "video/mp4"
            )
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // 1. HEAD returns exact totalSize with 0 upstream calls
        client.newCall(Request.Builder().url(mediaUrl).head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(totalLen.toString(), resp.header("Content-Length"))
            assertEquals("bytes", resp.header("Accept-Ranges"))
        }
        assertEquals(0, headFetchCount.get())

        // 2. Full GET returns 100% bit-identical decrypted + stitched MP4
        client.newCall(Request.Builder().url(mediaUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }
        assertEquals(1, headFetchCount.get())

        // 3. Second request to 0..1023 uses cached decrypted 64KB head (0 extra upstream head fetch)
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=0-1023").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(0, 1024), resp.body!!.bytes())
        }
        assertEquals(1, headFetchCount.get())

        // 4. Range crossing 64KB decrypt boundary (65000..66000)
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=65000-66000").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(65000, 66001), resp.body!!.bytes())
        }

        // 5. Range crossing R2 part boundary (81000..83000 across 81920)
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=81000-83000").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(81000, 83001), resp.body!!.bytes())
        }

        // 6. EOF overshoot Range (end >= totalLen) clamps cleanly per RFC 9110 -> 206, NO 416!
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=${totalLen - 512}-${totalLen + 99999}").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes ${totalLen - 512}-${totalLen - 1}/$totalLen", resp.header("Content-Range"))
            assertArrayEquals(plain.copyOfRange(totalLen - 512, totalLen), resp.body!!.bytes())
        }

        // 7. Single last byte Range -> 206
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=${totalLen - 1}-${totalLen - 1}").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(byteArrayOf(plain[totalLen - 1]), resp.body!!.bytes())
        }

        // 8. Start >= totalLen -> 416 with Content-Range: bytes */totalLen
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=$totalLen-${totalLen + 10}").get().build()
        ).execute().use { resp ->
            assertEquals(416, resp.code)
            assertEquals("bytes */$totalLen", resp.header("Content-Range"))
        }
    }

    @Test
    fun abyssCdnChunkModeWithFristDatasStitchesSeamlessly() {
        val totalLen = 256 * 1024
        val chunkSize = 64 * 1024
        val fdSize = 128 * 1024
        val md5Id = "32367513"
        val resId = 5
        val plain = ByteArray(totalLen) { idx -> ((idx * 17 + 13) and 0xFF).toByte() }
        "ftypisom".toByteArray(StandardCharsets.US_ASCII).copyInto(plain, destinationOffset = 4)

        val fdFilename = "d4034bcd513124731f25a159b1b1c.262144.5.fd"
        val fdKey = AbyssCdnCrypto.md5Utf8Hex(fdFilename).toByteArray(StandardCharsets.US_ASCII)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(fdKey, "AES"),
            javax.crypto.spec.IvParameterSpec(fdKey.copyOfRange(0, 16))
        )
        val fdData = plain.copyOfRange(0, fdSize)
        cipher.doFinal(fdData.copyOfRange(0, AbyssCdnCrypto.HEAD_ENCRYPT_BYTES))
            .copyInto(fdData, destinationOffset = 0)

        val expectedChunkPaths = (0 until 4).associate { pIdx ->
            val enc = AbyssCdnCrypto.encryptSoraPath(
                "/mp4/$md5Id/$resId/$totalLen/$chunkSize/$pIdx",
                totalLen.toLong()
            )
            "/sora/$totalLen/$enc" to plain.copyOfRange(pIdx * chunkSize, (pIdx + 1) * chunkSize)
        }

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                if (p == "/5/e/3/$fdFilename") {
                    return serveRangedBytes(request, fdData, "application/octet-stream")
                }
                val chunkBytes = expectedChunkPaths[p]
                if (chunkBytes != null) {
                    return serveRangedBytes(request, chunkBytes, "application/octet-stream")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val origin = upstream.url("/").toString().trimEnd('/')
        val session = server.registerSession(
            originalUrl = upstream.url("/fallback/sora").toString(),
            targetUrl = upstream.url("/fallback/sora").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "chunk",
                totalSize = totalLen.toLong(),
                partSize = chunkSize.toLong(),
                baseUrl = origin,
                abyssMd5Id = md5Id,
                abyssResId = resId,
                firstDataUrl = "$origin/5/e/3/$fdFilename",
                firstDataSize = fdSize.toLong(),
                contentType = "video/mp4"
            )
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // 1. Startup range [0..100000] served from fristDatas (64KB decrypted + 36KB raw)
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=0-100000").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(0, 100001), resp.body!!.bytes())
        }

        // 2. Range [100000..210000] crosses from fristDatas into chunk 2 and chunk 3
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=100000-210000").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(100000, 210001), resp.body!!.bytes())
        }

        // 3. Full GET across fristDatas + chunks 2..3 is 100% bit-identical
        client.newCall(Request.Builder().url(mediaUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }
    }

    @Test
    fun abyssCdnChunkPrefetcherDownloadsConcurrentlyAndDeduplicatesMisalignedRanges() {
        val chunkSize = 64 * 1024
        val numChunks = 4
        val totalLen = chunkSize * numChunks
        val md5Id = "99887766"
        val resId = 5
        val plain = ByteArray(totalLen) { idx -> ((idx * 23 + 11) and 0xFF).toByte() }
        "ftypisom".toByteArray(StandardCharsets.US_ASCII).copyInto(plain, destinationOffset = 4)

        val fetchCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val expectedChunkPaths = (0 until numChunks).associate { pIdx ->
            val enc = AbyssCdnCrypto.encryptSoraPath(
                "/mp4/$md5Id/$resId/$totalLen/$chunkSize/$pIdx",
                totalLen.toLong()
            )
            "/sora/$totalLen/$enc" to plain.copyOfRange(pIdx * chunkSize, (pIdx + 1) * chunkSize)
        }

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                val chunkBytes = expectedChunkPaths[p] ?: return MockResponse().setResponseCode(404)
                fetchCounts.computeIfAbsent(p) { AtomicInteger(0) }.incrementAndGet()
                // Simulate slow AbyssCDN origin (300ms per chunk) to verify parallel prefetch scaling
                return MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .addHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(chunkBytes))
            }
        }

        val origin = upstream.url("/").toString().trimEnd('/')
        val session = server.registerSession(
            originalUrl = upstream.url("/fallback/moana").toString(),
            targetUrl = upstream.url("/fallback/moana").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "chunk",
                totalSize = totalLen.toLong(),
                partSize = chunkSize.toLong(),
                baseUrl = origin,
                abyssMd5Id = md5Id,
                abyssResId = resId,
                contentType = "video/mp4"
            )
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // Full 4-chunk GET should finish in ~300-800ms (parallel), well under 4*300ms=1200ms sequential!
        val t0 = System.nanoTime()
        client.newCall(Request.Builder().url(mediaUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected parallel chunk prefetch (< 1100ms), got ${elapsedMs}ms", elapsedMs < 1100L)

        // Misaligned Range crossing chunk 0->1 and chunk 1->2 must hit cache with 0 duplicate upstream fetches!
        client.newCall(
            Request.Builder().url(mediaUrl).addHeader("Range", "bytes=60000-140000").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(60000, 140001), resp.body!!.bytes())
        }

        for ((path, count) in fetchCounts) {
            assertEquals("Chunk $path should be fetched exactly once", 1, count.get())
        }
    }

    @Test
    fun abyssCdnConcurrentMultiLaneRangesNeverEvictOrShortChunk() {
        val chunkSize = 64 * 1024
        val numChunks = 32
        val fdSize = 4 * chunkSize
        val totalLen = chunkSize * numChunks
        val md5Id = "55443322"
        val resId = 5
        val plain = ByteArray(totalLen) { idx -> ((idx * 29 + 3) and 0xFF).toByte() }
        "ftypisom".toByteArray(StandardCharsets.US_ASCII).copyInto(plain, destinationOffset = 4)

        val fdFilename = "multilane_test.2097152.5.fd"
        val fdKey = AbyssCdnCrypto.md5Utf8Hex(fdFilename).toByteArray(StandardCharsets.US_ASCII)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(fdKey, "AES"),
            javax.crypto.spec.IvParameterSpec(fdKey.copyOfRange(0, 16))
        )
        val fdData = plain.copyOfRange(0, fdSize)
        cipher.doFinal(fdData.copyOfRange(0, AbyssCdnCrypto.HEAD_ENCRYPT_BYTES))
            .copyInto(fdData, destinationOffset = 0)

        val expectedChunkPaths = (0 until numChunks).associate { pIdx ->
            val enc = AbyssCdnCrypto.encryptSoraPath(
                "/mp4/$md5Id/$resId/$totalLen/$chunkSize/$pIdx",
                totalLen.toLong()
            )
            "/sora/$totalLen/$enc" to plain.copyOfRange(pIdx * chunkSize, (pIdx + 1) * chunkSize)
        }

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                if (p == "/fd/$fdFilename") {
                    return serveRangedBytes(request, fdData, "application/octet-stream")
                }
                val chunkBytes = expectedChunkPaths[p] ?: return MockResponse().setResponseCode(404)
                return MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(60, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .addHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(chunkBytes))
            }
        }

        val origin = upstream.url("/").toString().trimEnd('/')
        val session = server.registerSession(
            originalUrl = upstream.url("/fallback/multilane").toString(),
            targetUrl = upstream.url("/fallback/multilane").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "chunk",
                totalSize = totalLen.toLong(),
                partSize = chunkSize.toLong(),
                baseUrl = origin,
                abyssMd5Id = md5Id,
                abyssResId = resId,
                firstDataUrl = "$origin/fd/$fdFilename",
                firstDataSize = fdSize.toLong(),
                contentType = "video/mp4"
            )
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // 3 concurrent wide Range requests spanning 24 chunks simultaneously (chunks 4..27)
        val ranges = listOf(
            (4 * chunkSize) to (12 * chunkSize - 1),
            (12 * chunkSize) to (20 * chunkSize - 1),
            (20 * chunkSize) to (28 * chunkSize - 1)
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val futures = ranges.map { (start, end) ->
                pool.submit<Pair<Int, ByteArray>> {
                    client.newCall(
                        Request.Builder().url(mediaUrl).addHeader("Range", "bytes=$start-$end").get().build()
                    ).execute().use { resp ->
                        resp.code to (resp.body?.bytes() ?: ByteArray(0))
                    }
                }
            }
            ranges.forEachIndexed { idx, (start, end) ->
                val (code, body) = futures[idx].get(15, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals("Lane $idx expected HTTP 206", 206, code)
                val expectedLen = end - start + 1
                assertEquals("Lane $idx exact byte length", expectedLen, body.size)
                assertArrayEquals("Lane $idx bit-identical payload", plain.copyOfRange(start, end + 1), body)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun abyssChunkPrefetcherPinsActiveReadersUnderTightCacheCap() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val prefetcher = AbyssChunkPrefetcher(
                totalChunks = 32L,
                prefetchAhead = 4,
                maxTotalConcurrent = 6,
                maxPrefetchConcurrent = 2,
                maxCachedChunks = 4
            )
            val gate = java.util.concurrent.CountDownLatch(1)
            val laneAReady = java.util.concurrent.CountDownLatch(1)

            val laneAFuture = pool.submit<ByteArray?> {
                prefetcher.getChunk(2L, pool) { p ->
                    if (p == 2L) {
                        laneAReady.countDown()
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    } else {
                        Thread.sleep(30L)
                    }
                    byteArrayOf(p.toByte())
                }
            }

            assertTrue("Lane A started chunk 2", laneAReady.await(3, java.util.concurrent.TimeUnit.SECONDS))

            // Lane B fetches far ahead (chunk 12) + triggers eviction well past maxCachedChunks=4
            val laneBBytes = prefetcher.getChunk(12L, pool) { p ->
                Thread.sleep(20L)
                byteArrayOf(p.toByte())
            }
            assertArrayEquals(byteArrayOf(12.toByte()), laneBBytes)

            // Release Lane A: must complete intact without cancellation or null!
            gate.countDown()
            val laneABytes = laneAFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertArrayEquals("Pinned active reader chunk 2 must never be evicted", byteArrayOf(2.toByte()), laneABytes)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun abyssCdnFallsBackFromBrokenFdMidStreamAndStreamsFirstUncachedChunkImmediately() {
        val chunkSize = 64 * 1024
        val numChunks = 4
        val fdSize = 2 * chunkSize
        val totalLen = numChunks * chunkSize
        val md5Id = "77665544"
        val resId = 5
        val plain = ByteArray(totalLen) { idx -> ((idx * 37 + 19) and 0xFF).toByte() }
        "ftypisom".toByteArray(StandardCharsets.US_ASCII).copyInto(plain, destinationOffset = 4)

        val fdFilename = "broken_fd_test.262144.5.fd"
        val fdKey = AbyssCdnCrypto.md5Utf8Hex(fdFilename).toByteArray(StandardCharsets.US_ASCII)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(fdKey, "AES"),
            javax.crypto.spec.IvParameterSpec(fdKey.copyOfRange(0, 16))
        )
        val fdData = plain.copyOfRange(0, fdSize)
        cipher.doFinal(fdData.copyOfRange(0, AbyssCdnCrypto.HEAD_ENCRYPT_BYTES))
            .copyInto(fdData, destinationOffset = 0)

        val expectedChunkPaths = (0 until numChunks).associate { pIdx ->
            val enc = AbyssCdnCrypto.encryptSoraPath(
                "/mp4/$md5Id/$resId/$totalLen/$chunkSize/$pIdx",
                totalLen.toLong()
            )
            "/sora/$totalLen/$enc" to plain.copyOfRange(pIdx * chunkSize, (pIdx + 1) * chunkSize)
        }

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                if (p == "/fd/$fdFilename") {
                    val range = request.getHeader("Range").orEmpty()
                    // Head [0..65535] succeeds; second half [65536..131071] fails with HTTP 500
                    return if (range == "bytes=0-65535") {
                        serveRangedBytes(request, fdData, "application/octet-stream")
                    } else {
                        MockResponse().setResponseCode(500)
                    }
                }
                val chunkBytes = expectedChunkPaths[p] ?: return MockResponse().setResponseCode(404)
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(chunkBytes))
            }
        }

        val origin = upstream.url("/").toString().trimEnd('/')
        val session = server.registerSession(
            originalUrl = upstream.url("/fallback/brokenfd").toString(),
            targetUrl = upstream.url("/fallback/brokenfd").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "chunk",
                totalSize = totalLen.toLong(),
                partSize = chunkSize.toLong(),
                baseUrl = origin,
                abyssMd5Id = md5Id,
                abyssResId = resId,
                firstDataUrl = "$origin/fd/$fdFilename",
                firstDataSize = fdSize.toLong(),
                contentType = "video/mp4"
            )
        )
        val mediaUrl = server.buildSessionEntryUrl(session, "media")

        // 1. Full GET must recover seamlessly at byte 65536 from broken fdUrl -> Chunk 2MB
        client.newCall(Request.Builder().url(mediaUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(plain, resp.body!!.bytes())
        }

        // 2. Cold uncached mid-file Range starting at chunk 2 (direct streaming + cache fill)
        val coldSession = server.registerSession(
            originalUrl = upstream.url("/fallback/coldstream").toString(),
            targetUrl = upstream.url("/fallback/coldstream").toString(),
            mode = LocalProxyMode.ABYSS_CDN,
            headers = mapOf("Referer" to "https://abysscdn.com/"),
            hints = LocalProxyHints(
                enabled = true,
                mode = "abyss-cdn",
                abyssType = "chunk",
                totalSize = totalLen.toLong(),
                partSize = chunkSize.toLong(),
                baseUrl = origin,
                abyssMd5Id = md5Id,
                abyssResId = resId,
                contentType = "video/mp4"
            )
        )
        val coldUrl = server.buildSessionEntryUrl(coldSession, "media")
        val start = 2 * chunkSize + 1234
        val end = 3 * chunkSize + 5678
        client.newCall(
            Request.Builder().url(coldUrl).addHeader("Range", "bytes=$start-$end").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertArrayEquals(plain.copyOfRange(start, end + 1), resp.body!!.bytes())
        }
        // Subsequent request to the same chunk 2 should hit the newly filled cache cleanly
        assertArrayEquals(
            plain.copyOfRange(2 * chunkSize, 3 * chunkSize),
            coldSession.abyssPrefetcher?.getIfReady(2L)
        )
    }

    @Test
    fun disguisedFmp4SeekSlicesCleanlyEvenWhenUpstreamIgnoresRangeAndHas0x47TailPairs() {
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
        fun box(type: String, payloadLen: Int): ByteArray {
            val sz = 8 + payloadLen
            val b = ByteArray(sz) { i -> ((i * 13 + 5) and 0xFF).toByte() }
            b[0] = ((sz ushr 24) and 0xFF).toByte()
            b[1] = ((sz ushr 16) and 0xFF).toByte()
            b[2] = ((sz ushr 8) and 0xFF).toByte()
            b[3] = (sz and 0xFF).toByte()
            System.arraycopy(type.encodeToByteArray(), 0, b, 4, 4)
            return b
        }
        val segFmp4 = box("styp", 16) + box("sidx", 44) + box("moof", 1000) + box("mdat", 8192)
        // Plant accidental 0x47 stride-188 bytes inside mdat near tail of 8KB window
        segFmp4[7850] = 0x47
        segFmp4[7850 + 188] = 0x47
        val disguisedSeg = pngHeader + segFmp4

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            /cdn/seg_norange.image
            #EXT-X-ENDLIST
        """.trimIndent()

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/playlist.m3u8") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(playlist)
                    path.startsWith("/cdn/seg_norange.image") -> MockResponse()
                        // Deliberately ignore Range header and always return full 200 OK
                        .setResponseCode(200)
                        .addHeader("Content-Type", "image/png")
                        .addHeader("Content-Length", disguisedSeg.size.toString())
                        .setBody(Buffer().write(disguisedSeg))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/playlist.m3u8").toString(),
            targetUrl = upstream.url("/playlist.m3u8").toString(),
            mode = LocalProxyMode.HLS_REWRITE,
            headers = mapOf("Referer" to "https://fiml4k.fun/"),
            hints = LocalProxyHints(enabled = true, mode = "hls-rewrite", autoUnwrapTs = true)
        )
        val playlistUrl = server.buildSessionEntryUrl(session, "hls")
        val rewritten = client.newCall(Request.Builder().url(playlistUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            resp.body!!.string()
        }
        val segUrl = rewritten.lineSequence().first { it.trim().startsWith("http://127.0.0.1:") }.trim()

        // 1. Seek / Range request directly before any full GET (uncached prefix) when upstream ignores Range
        client.newCall(
            Request.Builder().url(segUrl).header("Range", "bytes=16-79").get().build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("bytes 16-79/${segFmp4.size}", resp.header("Content-Range"))
            assertEquals("64", resp.header("Content-Length"))
            assertArrayEquals(segFmp4.copyOfRange(16, 80), resp.body!!.bytes())
        }

        // 2. Full GET must return exact unwrapped fMP4 starting with styp (never PNG, never chopped at 0x47)
        client.newCall(Request.Builder().url(segUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertArrayEquals(segFmp4, resp.body!!.bytes())
        }
    }

    @Test
    fun empty67BytePngSegmentStripsToCleanZeroByteMp4ForGetHeadAndRange0() {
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
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:20
            #EXTINF:20.0,
            /tt/empty_seg.image
            #EXT-X-ENDLIST
        """.trimIndent()

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/v.m3u8") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(playlist)
                    path.startsWith("/tt/empty_seg.image") -> serveRangedBytes(request, emptyPng, "image/png")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/v.m3u8").toString(),
            targetUrl = upstream.url("/v.m3u8").toString(),
            mode = LocalProxyMode.HLS_REWRITE,
            headers = mapOf("Referer" to "https://fiml4k.fun/"),
            hints = LocalProxyHints(enabled = true, mode = "hls-rewrite", autoUnwrapTs = true)
        )
        val rewritten = client.newCall(Request.Builder().url(server.buildSessionEntryUrl(session, "hls")).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }
        val segUrl = rewritten.lineSequence().first { it.trim().startsWith("http://127.0.0.1:") }.trim()

        // 1. Plain GET must return clean 0-byte video/mp4 (NOT 67-byte raw \x89PNG!)
        client.newCall(Request.Builder().url(segUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("0", resp.header("Content-Length"))
            assertEquals(0, resp.body!!.bytes().size)
        }

        // 2. HEAD must report Content-Length: 0
        client.newCall(Request.Builder().url(segUrl).head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("0", resp.header("Content-Length"))
        }

        // 3. Range: bytes=0- (e.g. seek/retry) must return clean 0-byte 200 OK instead of 416 or raw PNG
        client.newCall(Request.Builder().url(segUrl).header("Range", "bytes=0-").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("0", resp.header("Content-Length"))
            assertEquals(0, resp.body!!.bytes().size)
        }
    }

    @Test
    fun apngRaWaSegmentsStripLeadingApngAndTrailingCrcIendAcrossGetHeadAndRange() {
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
        val iend = pngChunk("IEND", ByteArray(0), byteArrayOf(0xAE.toByte(), 0x42, 0x60, 0x82.toByte()))
        // Trailing CRC32 values > Integer.MAX_VALUE that would otherwise trigger ExoPlayer
        // "Skipping atom with length >2147483647 (unsupported)" if not trimmed!
        val initCrc = byteArrayOf(0xF2.toByte(), 0xE2.toByte(), 0x36, 0x56)
        val segCrc = byteArrayOf(0xD9.toByte(), 0xC5.toByte(), 0x27, 0xDE.toByte())

        val initFmp4 = (byteArrayOf(0, 0, 0, 28) + "ftypisom".encodeToByteArray() + ByteArray(16)) +
            (byteArrayOf(0, 0, 0, 64) + "moov".encodeToByteArray() + ByteArray(56) { (it + 1).toByte() })
        val apngInit = apngHead + pngChunk("raWa", initFmp4, initCrc) + iend

        // Media segment > 64KB so GET spans both peekBuffer AND streaming copyUpToWithCancelCheck
        val styp = byteArrayOf(0, 0, 0, 24) + "stypmsdh".encodeToByteArray() + ByteArray(12)
        val mdatLen = 70 * 1024
        val mdat = ByteArray(mdatLen) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }.apply {
            this[0] = ((mdatLen ushr 24) and 0xFF).toByte()
            this[1] = ((mdatLen ushr 16) and 0xFF).toByte()
            this[2] = ((mdatLen ushr 8) and 0xFF).toByte()
            this[3] = (mdatLen and 0xFF).toByte()
            System.arraycopy("mdat".encodeToByteArray(), 0, this, 4, 4)
        }
        val segFmp4 = styp + mdat
        val apngSeg = apngHead + pngChunk("raWa", segFmp4, segCrc) + iend

        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:20
            #EXT-X-MAP:URI="/apng/init_token"
            #EXTINF:20.0,
            /apng/seg0_token
            #EXTINF:20.0,
            /apng/seg1_norange
            #EXT-X-ENDLIST
        """.trimIndent()

        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/v.m3u8") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(playlist)
                    path.startsWith("/apng/init_token") -> serveRangedBytes(request, apngInit, "image/png")
                    path.startsWith("/apng/seg0_token") -> serveRangedBytes(request, apngSeg, "image/png")
                    path.startsWith("/apng/seg1_norange") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(apngSeg))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val session = server.registerSession(
            originalUrl = upstream.url("/v.m3u8").toString(),
            targetUrl = upstream.url("/v.m3u8").toString(),
            mode = LocalProxyMode.HLS_REWRITE,
            headers = mapOf("Referer" to "https://fiml4k.fun/"),
            hints = LocalProxyHints(enabled = true, mode = "hls-rewrite", autoUnwrapTs = true)
        )
        val rewritten = client.newCall(Request.Builder().url(server.buildSessionEntryUrl(session, "hls")).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }
        val initUrl = Regex("""URI="(http://127\.0\.0\.1:[^"]+/seg[^"]+)"""").find(rewritten)!!.groupValues[1]
        val segUrls = rewritten.lineSequence().map { it.trim() }.filter { it.startsWith("http://127.0.0.1:") }.toList()
        val seg0Url = segUrls[0]
        val seg1NoRangeUrl = segUrls[1]

        // 1. Full GET on init (< 32KB peek): exact initFmp4, zero trailing CRC+IEND
        client.newCall(Request.Builder().url(initUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals(initFmp4.size.toString(), resp.header("Content-Length"))
            assertArrayEquals(initFmp4, resp.body!!.bytes())
        }

        // 2. Full GET on seg0 (> 64KB): exact segFmp4, zero trailing CRC+IEND
        client.newCall(Request.Builder().url(seg0Url).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals(segFmp4.size.toString(), resp.header("Content-Length"))
            assertArrayEquals(segFmp4, resp.body!!.bytes())
        }

        // 3. HEAD on seg0: reports exact decoded payload length (excludes 197B head AND 16B tail)
        client.newCall(Request.Builder().url(seg0Url).head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals(segFmp4.size.toString(), resp.header("Content-Length"))
        }

        // 4. Open-ended Range: bytes=0- on seg0: clamped to payload end, zero trailing CRC+IEND
        client.newCall(Request.Builder().url(seg0Url).header("Range", "bytes=0-").get().build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("bytes 0-${segFmp4.size - 1}/${segFmp4.size}", resp.header("Content-Range"))
            assertEquals(segFmp4.size.toString(), resp.header("Content-Length"))
            assertArrayEquals(segFmp4, resp.body!!.bytes())
        }

        // 5. Mid-segment seek Range: bytes=100-599
        client.newCall(Request.Builder().url(seg0Url).header("Range", "bytes=100-599").get().build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes 100-599/${segFmp4.size}", resp.header("Content-Range"))
            assertEquals("500", resp.header("Content-Length"))
            assertArrayEquals(segFmp4.copyOfRange(100, 600), resp.body!!.bytes())
        }

        // 6. Suffix Range: bytes=-32 returns last 32 bytes of fMP4 (never CRC+IEND!)
        client.newCall(Request.Builder().url(seg0Url).header("Range", "bytes=-32").get().build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes ${segFmp4.size - 32}-${segFmp4.size - 1}/${segFmp4.size}", resp.header("Content-Range"))
            assertEquals("32", resp.header("Content-Length"))
            assertArrayEquals(segFmp4.copyOfRange(segFmp4.size - 32, segFmp4.size), resp.body!!.bytes())
        }

        // 7. Out-of-bounds Range starting inside trailing CRC+IEND must return 416
        client.newCall(Request.Builder().url(seg0Url).header("Range", "bytes=${segFmp4.size}-").get().build()).execute().use { resp ->
            assertEquals(416, resp.code)
            assertEquals("bytes */${segFmp4.size}", resp.header("Content-Range"))
        }

        // 8. Range: bytes=0- against an upstream that ignores Range (200 OK fallback) still strips head + 16B tail
        client.newCall(Request.Builder().url(seg1NoRangeUrl).header("Range", "bytes=0-").get().build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("bytes 0-${segFmp4.size - 1}/${segFmp4.size}", resp.header("Content-Range"))
            assertEquals(segFmp4.size.toString(), resp.header("Content-Length"))
            assertArrayEquals(segFmp4, resp.body!!.bytes())
        }
    }

    private fun serveRangedBytes(
        request: RecordedRequest,
        data: ByteArray,
        contentType: String
    ): MockResponse {
        val total = data.size.toLong()
        val parsed = RangeHeaderParser.parse(request.getHeader("Range"), total)
        if (request.method.equals("HEAD", ignoreCase = true)) {
            return MockResponse()
                .setResponseCode(200)
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Length", total.toString())
                .addHeader("Content-Type", contentType)
        }
        return when (parsed) {
            is RangeParseResult.NoRange -> MockResponse()
                .setResponseCode(200)
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Type", contentType)
                .setBody(Buffer().write(data))
            is RangeParseResult.SingleRange -> {
                val start = parsed.spec.start.toInt()
                val end = (parsed.spec.endInclusive ?: (total - 1L)).toInt()
                val slice = data.copyOfRange(start, end + 1)
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("Content-Range", "bytes $start-$end/$total")
                    .addHeader("Content-Type", contentType)
                    .setBody(Buffer().write(slice))
            }
            is RangeParseResult.Unsatisfiable -> MockResponse()
                .setResponseCode(416)
                .addHeader("Content-Range", "bytes */$total")
        }
    }
}
