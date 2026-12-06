package com.nuvio.tv.ui.screens.player.iec

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import com.nuvio.tv.data.local.IecAc3Eac3Mode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IecAc3Eac3SinkTest {

    @Before
    fun setUp() {
        LiveDirectAudioPlayback.resetForTest()
    }

    @After
    fun tearDown() {
        LiveDirectAudioPlayback.resetForTest()
    }

    @Test
    fun ac3_iec61937Mode_packs6144ByteBurstOnStereo48kTrack() {
        val factory = FakeTracks(ready48k = true, ready192k = false)
        val wrapped = FakeSink(supportedMimes = setOf(MimeTypes.AUDIO_AC3))
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            hbrIecEnabled = false,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.IEC_61937,
            ac3FallbackToEac3 = true
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()

        assertTrue(sink.supportsFormat(format))
        sink.configure(format, 0, null)
        assertTrue(sink.isIecActive)
        assertEquals(listOf(48_000 to 2), factory.opened)
        assertTrue(wrapped.configured.isEmpty())

        val frame = ByteArray(1536).apply {
            this[0] = 0x0B
            this[1] = 0x77
            this[5] = (8 shl 3).toByte()
        }
        assertTrue(sink.handleBuffer(ByteBuffer.wrap(frame), 0L, 1))
        assertEquals(Iec61937Packer.AC3_IEC_SIZE, factory.tracks.single().written)
        val hdr = ByteBuffer.wrap(factory.tracks.single().lastWritten).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, hdr.getShort(0))
        assertEquals(Iec61937Packer.TYPE_AC3.toShort(), (hdr.getShort(4).toInt() and 0xFF).toShort())
    }

    @Test
    fun eac3_iec61937Mode_opens192kStereoTrackAndPacks24576ByteBurst() {
        val factory = FakeTracks(ready48k = true, ready192k = true)
        val wrapped = FakeSink(supportedMimes = setOf(MimeTypes.AUDIO_E_AC3))
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            hbrIecEnabled = true,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.IEC_61937
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()

        assertTrue(sink.supportsFormat(format))
        sink.configure(format, 0, null)
        assertTrue(sink.isIecActive)
        assertEquals(listOf(192_000 to 2), factory.opened)

        val frame = ByteArray(768).apply {
            this[0] = 0x0B
            this[1] = 0x77
            this[4] = (3 shl 4).toByte() // 6 blocks
            this[5] = (16 shl 3).toByte()
        }
        assertTrue(sink.handleBuffer(ByteBuffer.wrap(frame), 0L, 1))
        assertEquals(Iec61937Packer.EAC3_IEC_SIZE, factory.tracks.single().written)
    }

    @Test
    fun ac3_autoMode_usesRawWhenWrappedSinkSupportsAc3() {
        val factory = FakeTracks(ready48k = true, ready192k = true)
        val wrapped = FakeSink(supportedMimes = setOf(MimeTypes.AUDIO_AC3))
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.AUTO,
            ac3FallbackToEac3 = true
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()

        sink.configure(format, 0, null)
        assertFalse(sink.isIecActive)
        assertEquals(listOf(MimeTypes.AUDIO_AC3), wrapped.configured.map { it.sampleMimeType })
    }

    @Test
    fun ac3_autoMode_fallsBackToEac3RawWhenAc3UnsupportedAndEac3Supported() {
        val factory = FakeTracks(ready48k = true, ready192k = true)
        val wrapped = FakeSink(supportedMimes = setOf(MimeTypes.AUDIO_E_AC3))
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.AUTO,
            ac3FallbackToEac3 = true
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()

        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(format))
        sink.configure(format, 0, null)
        assertFalse(sink.isIecActive)
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3), wrapped.configured.map { it.sampleMimeType })
    }

    @Test
    fun ac3_autoMode_fallsBackToIec61937WhenRawAc3AndEac3AreUnsupported() {
        val factory = FakeTracks(ready48k = true, ready192k = false)
        val wrapped = FakeSink(supportedMimes = emptySet())
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            hbrIecEnabled = false,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.AUTO,
            ac3FallbackToEac3 = true
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()

        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(format))
        sink.configure(format, 0, null)
        assertTrue(sink.isIecActive)
        assertEquals(listOf(48_000 to 2), factory.opened)
    }

    @Test
    fun ac3_iecMode_splitsConcatenatedSyncframesAndIgnoresEmptyBuffers() {
        val factory = FakeTracks(ready48k = true, ready192k = false)
        val wrapped = FakeSink(supportedMimes = setOf(MimeTypes.AUDIO_AC3))
        val sink = IecPassthroughAudioSink(
            sink = wrapped,
            trackFactory = factory,
            hbrIecEnabled = false,
            keepAliveEnabled = false,
            ac3Eac3IecMode = IecAc3Eac3Mode.IEC_61937
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()
        sink.configure(format, 0, null)
        sink.play()

        // 0-byte FIFO accumulation buffer must be a clean no-op
        assertTrue(sink.handleBuffer(ByteBuffer.allocate(0), 0L, 1))
        val track = factory.tracks.single()
        assertEquals(0, track.written)

        // Two concatenated 640 kbps 48 kHz AC-3 frames (2 * 2560 = 5120 bytes) -> 2 * 6144-byte bursts
        val twoFrames = ByteArray(5120)
        for (offset in intArrayOf(0, 2560)) {
            twoFrames[offset] = 0x0B
            twoFrames[offset + 1] = 0x77
            twoFrames[offset + 4] = 36.toByte() // 48 kHz, 640 kbps = 2560 bytes
        }
        assertTrue(sink.handleBuffer(ByteBuffer.wrap(twoFrames), 0L, 2))
        assertEquals(Iec61937Packer.AC3_IEC_SIZE * 2, track.written)
    }

    private class FakeTracks(
        var ready48k: Boolean = true,
        var ready192k: Boolean = true
    ) : IecAudioTrackFactory {
        val opened = mutableListOf<Pair<Int, Int>>()
        val tracks = mutableListOf<FakeTrack>()

        override fun open(sampleRate: Int, channelCount: Int, bufferSizeBytes: Int, sessionId: Int): IecAudioTrack {
            opened.add(sampleRate to channelCount)
            return FakeTrack(sampleRate, channelCount).also { tracks.add(it) }
        }

        override fun iec61937Ready(): Boolean = ready192k

        override fun iec48kReady(): Boolean = ready48k

        override fun iec61937ReadyAt(sampleRate: Int): Boolean = when (sampleRate) {
            192_000, 176_400 -> ready192k
            48_000, 44_100, 32_000 -> ready48k
            else -> false
        }
    }

    private class FakeTrack(override val sampleRate: Int, channels: Int) : IecAudioTrack {
        override val frameSizeBytes: Int = channels * 2
        override val payload: HbrPayload = HbrPayload.IEC_BURST
        override val bufferSizeBytes: Int = sampleRate * frameSizeBytes
        var written: Int = 0
            private set
        var lastWritten: ByteArray = ByteArray(0)
            private set

        override fun write(data: ByteArray, offset: Int, size: Int): Int {
            written += size
            lastWritten = data.copyOfRange(offset, offset + size)
            return size
        }

        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() = Unit
        override fun release() = Unit
        override fun playbackHeadFrames(): Long = (written / frameSizeBytes).toLong()
        override fun setVolume(volume: Float) = Unit
        override fun underrunCount(): Int = 0
    }

    private class FakeSink(private val supportedMimes: Set<String>) : AudioSink {
        val configured = mutableListOf<Format>()

        override fun setListener(listener: AudioSink.Listener) = Unit
        override fun supportsFormat(format: Format): Boolean =
            getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
        override fun getFormatSupport(format: Format): Int =
            if (format.sampleMimeType in supportedMimes) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            else AudioSink.SINK_FORMAT_UNSUPPORTED
        override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
            AudioOffloadSupport.DEFAULT_UNSUPPORTED
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            configured.add(inputFormat)
        }
        override fun play() = Unit
        override fun handleDiscontinuity() = Unit
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            buffer.position(buffer.limit())
            return true
        }
        override fun playToEndOfStream() = Unit
        override fun isEnded(): Boolean = false
        override fun hasPendingData(): Boolean = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit
        override fun getSkipSilenceEnabled(): Boolean = false
        override fun setAudioAttributes(audioAttributes: androidx.media3.common.AudioAttributes) = Unit
        override fun getAudioAttributes(): androidx.media3.common.AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) = Unit
        override fun setAuxEffectInfo(auxEffectInfo: androidx.media3.common.AuxEffectInfo) = Unit
        override fun enableTunnelingV21() = Unit
        override fun disableTunneling() = Unit
        override fun setVolume(volume: Float) = Unit
        override fun pause() = Unit
        override fun flush() = Unit
        override fun reset() = Unit
        override fun release() = Unit
    }
}
