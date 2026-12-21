package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceFailoverSelectionTest {
    private val key = "series|tt1:1:2|1|2"

    private fun stream(
        url: String? = null,
        infoHash: String? = null,
        externalUrl: String? = null,
        clientResolve: StreamClientResolve? = null,
        name: String = "entry"
    ) = Stream(
        name = name,
        title = null,
        description = null,
        url = url,
        ytId = null,
        infoHash = infoHash,
        fileIdx = null,
        externalUrl = externalUrl,
        behaviorHints = null,
        addonName = "Addon",
        addonLogo = null,
        clientResolve = clientResolve
    )

    private fun usenetResolve() = StreamClientResolve(
        type = "usenet",
        infoHash = "abcdef0123456789abcdef0123456789abcdef01",
        fileIdx = 3,
        magnetUri = null,
        sources = null,
        torrentName = "Show S01",
        filename = "Show.S01E02.mkv",
        mediaType = "series",
        mediaId = "tt1",
        mediaOnlyId = "tt1",
        title = "Show",
        season = 1,
        episode = 2,
        service = "nzbdav",
        serviceIndex = 0,
        serviceExtension = null,
        isCached = true
    )

    private fun playable(stream: Stream) = SourceFailoverSelection.isAutoFailoverPlayable(stream, 1, 2)

    @Test
    fun `a direct http link is playable`() {
        assertTrue(playable(stream(url = "https://cdn.example/show.s01e02.mkv")))
        assertTrue(playable(stream(url = "http://cdn.example/show.s01e02.mkv")))
    }

    @Test
    fun `torrent entries are skipped`() {
        assertFalse(playable(stream(infoHash = "abcdef0123456789abcdef0123456789abcdef01")))
        assertFalse(playable(stream(url = "magnet:?xt=urn:btih:abcdef0123456789abcdef0123456789abcdef01")))
        assertFalse(playable(stream(url = "torrent://abcdef0123456789abcdef0123456789abcdef01/3")))
    }

    @Test
    fun `external links are skipped`() {
        val external = stream(externalUrl = "https://www.example.com/watch")
        assertTrue(external.isExternal())
        assertFalse(playable(external))
        assertFalse(playable(stream(url = "ftp://cdn.example/a.mkv")))
        assertFalse(playable(stream()))
    }

    @Test
    fun `a list loaded for another episode gives no source`() {
        val streams = listOf(stream(url = "https://cdn.example/a.mkv"), stream(url = "https://cdn.example/b.mkv"))
        assertNull(SourceFailoverSelection.selectNext(streams, 0, "series|tt1:1:1|1|1", key, emptySet(), 1, 2))
        assertNull(SourceFailoverSelection.selectNext(streams, 0, null, key, emptySet(), 1, 2))
        assertNull(SourceFailoverSelection.selectNext(streams, 0, key, null, emptySet(), 1, 2))
    }

    @Test
    fun `the next playable entry is taken in list order, skipping dead and unplayable ones`() {
        val current = stream(url = "https://cdn.example/current.mkv", name = "current")
        val torrent = stream(infoHash = "abcdef0123456789abcdef0123456789abcdef01", name = "torrent")
        val dead = stream(url = "https://cdn.example/dead.mkv", name = "dead")
        val external = stream(externalUrl = "https://www.example.com/watch", name = "external")
        val good = stream(url = "https://cdn.example/good.mkv", name = "good")
        val later = stream(url = "https://cdn.example/later.mkv", name = "later")
        val streams = listOf(current, torrent, dead, external, good, later)

        val deadKeys = setOf("https://cdn.example/current.mkv", "https://cdn.example/dead.mkv")
        assertSame(good, SourceFailoverSelection.selectNext(streams, 0, key, key, deadKeys, 1, 2))
    }

    @Test
    fun `failover key uses the stream url`() {
        assertEquals("https://cdn.example/a.mkv", SourceFailoverSelection.failoverKey(stream(url = "https://cdn.example/a.mkv")))
        assertNull(SourceFailoverSelection.failoverKey(stream()))
    }

    @Test
    fun `without the playing entry in the list the search starts at the top and skips dead links`() {
        val first = stream(url = "https://cdn.example/first.mkv")
        val second = stream(url = "https://cdn.example/second.mkv")
        val next = SourceFailoverSelection.selectNext(
            listOf(first, second), -1, key, key, setOf("https://cdn.example/first.mkv"), 1, 2
        )
        assertEquals(second, next)
    }

    @Test
    fun `no playable entry after the current one gives no source`() {
        val streams = listOf(
            stream(url = "https://cdn.example/a.mkv"),
            stream(infoHash = "abcdef0123456789abcdef0123456789abcdef01"),
            stream(externalUrl = "https://www.example.com/watch")
        )
        assertNull(SourceFailoverSelection.selectNext(streams, 0, key, key, emptySet(), 1, 2))
    }

    @Test
    fun anAutomaticSwitchOpensTheNextSourceAtTheCarriedPosition() {
        assertEquals(1_234_000L, SourceFailoverSelection.startPositionMs(automatic = true, carriedPositionMs = 1_234_000L))
    }

    @Test
    fun aPickByTheUserOrNoPositionKeepsTheNormalStart() {
        assertNull(SourceFailoverSelection.startPositionMs(automatic = false, carriedPositionMs = 1_234_000L))
        assertNull(SourceFailoverSelection.startPositionMs(automatic = true, carriedPositionMs = null))
        assertNull(SourceFailoverSelection.startPositionMs(automatic = true, carriedPositionMs = 0L))
    }

    @Test
    fun usenetEntriesAreNeverPickedAutomatically() {
        val marked = stream(url = "http://192.168.1.10:3100/api/v1/debrid/playback/eyJ0IjoiYSJ9",
            clientResolve = usenetResolve())
        val byLink = stream(url = "https://aio.example/usenet/abc/file.mkv")
        val byName = stream(url = "http://192.168.1.10:3100/api/v1/debrid/playback/eyJ0IjoiYSJ9", name = "[AIO⚡] NZBgeek 2160p")
        val torboxUsenet = stream(url = "https://example.com/dl/1.mkv", name = "TorBox Usenet 1080p")
        val plain = stream(url = "https://example.com/a.mkv", name = "Silo · 2160p")
        for (s in listOf(marked, byLink, byName, torboxUsenet)) {
            assertTrue(SourceFailoverSelection.isUsenet(s))
            assertFalse(SourceFailoverSelection.isAutoFailoverPlayable(s, season = null, episode = null))
        }
        assertFalse(SourceFailoverSelection.isUsenet(plain))
        val streams = listOf(plain, byName, marked, plain.copy(url = "https://example.com/b.mkv"))
        assertSame(streams[3], SourceFailoverSelection.selectNext(streams, 0, key, key, emptySet(), null, null))
        // Only Usenet left: nothing is picked, so the error shows and the user chooses.
        assertNull(SourceFailoverSelection.selectNext(streams.take(3), 0, key, key, emptySet(), null, null))
    }
}
