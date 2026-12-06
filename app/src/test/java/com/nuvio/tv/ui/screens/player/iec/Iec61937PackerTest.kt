package com.nuvio.tv.ui.screens.player.iec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Iec61937PackerTest {

    @Test
    fun packTrueHd_payloadMatchesAPairwiseSwap() {
        val random = java.util.Random(20260905L)
        val mat = ByteArray(Iec61937Packer.TRUEHD_IEC_SIZE).also { random.nextBytes(it) }
        val expected = mat.copyOf().also { pairwiseSwap(it, Iec61937Packer.DATA_OFFSET, it.size) }
        val packed = Iec61937Packer.packTrueHd(mat)
        assertArrayEquals(
            expected.copyOfRange(Iec61937Packer.DATA_OFFSET, expected.size),
            packed.copyOfRange(Iec61937Packer.DATA_OFFSET, packed.size)
        )
    }

    @Test
    fun packDtsHd_payloadUnswapsToTheStartCode() {
        val random = java.util.Random(20260906L)
        for (period in intArrayOf(512, 2048, 8192)) {
            for (auSize in intArrayOf(1, 7, 100, 513)) {
                val au = ByteArray(auSize).also { random.nextBytes(it) }
                val packed = Iec61937Packer.packDtsHd(au, period)
                val restored = packed.copyOf()
                pairwiseSwap(restored, Iec61937Packer.DATA_OFFSET, restored.size)
                val where = "period=$period auSize=$auSize"
                assertEquals(where, 0x01.toByte(), restored[Iec61937Packer.DATA_OFFSET])
                assertEquals(where, 0xFE.toByte(), restored[Iec61937Packer.DATA_OFFSET + 8])
                assertEquals(where, 0xFE.toByte(), restored[Iec61937Packer.DATA_OFFSET + 9])
                assertEquals(where, au[0], restored[Iec61937Packer.DATA_OFFSET + 12])
            }
        }
    }

    private fun pairwiseSwap(data: ByteArray, offset: Int, end: Int) {
        var i = offset
        while (i + 1 < end) {
            val tmp = data[i]
            data[i] = data[i + 1]
            data[i + 1] = tmp
            i += 2
        }
    }

    @Test
    fun packTrueHd_writesPreambleAndSwapsPayload() {
        val mat = ByteArray(Iec61937Packer.TRUEHD_IEC_SIZE)
        mat[8] = 0x12
        mat[9] = 0x34
        val packed = Iec61937Packer.packTrueHd(mat)
        val header = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, header.short)
        assertEquals(Iec61937Packer.PREAMBLE2, header.short)
        assertEquals(Iec61937Packer.TYPE_TRUEHD.toShort(), header.short)
        assertEquals(Iec61937Packer.TRUEHD_LENGTH_FIELD.toShort(), header.short)
        assertEquals(0x34.toByte(), packed[8])
        assertEquals(0x12.toByte(), packed[9])
    }

    @Test
    fun packDtsHd_eightChannelBurstIs32768() {
        val au = ByteArray(100) { 0xAB.toByte() }
        val period = Iec61937Packer.dtsHdIecPeriod(channelCount = 8, coreSampleCount = 512)
        assertEquals(8192, period)
        val packed = Iec61937Packer.packDtsHd(au, period)
        assertEquals(32768, packed.size)
        val header = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, header.short)
        assertEquals(Iec61937Packer.PREAMBLE2, header.short)
        val type = header.short.toInt() and 0xFFFF
        assertEquals(Iec61937Packer.TYPE_DTSHD, type and 0xFF)
        assertEquals(4, type shr 8)
    }

    @Test
    fun dtsHdPeriod_stereoUses2048() {
        assertEquals(2048, Iec61937Packer.dtsHdIecPeriod(channelCount = 2, coreSampleCount = 512))
    }

    @Test
    fun packTrueHdInPlace_matchesPackTrueHdAndReturnsTheSameArray() {
        val mat = ByteArray(Iec61937Packer.TRUEHD_IEC_SIZE) { i -> (i * 31 + 7).toByte() }
        for (i in 0 until Iec61937Packer.DATA_OFFSET) mat[i] = 0
        val expected = Iec61937Packer.packTrueHd(mat)
        val packed = Iec61937Packer.packTrueHdInPlace(mat)
        assertSame(mat, packed)
        assertArrayEquals(expected, packed)
    }

    @Test
    fun packDtsHdInto_matchesTheAllocatingPacker() {
        for (period in intArrayOf(512, 1024, 2048, 4096, 8192, 16384, 32768, 65536, 3000)) {
            val burstSize = period shl 2
            val sizes = listOf(
                0, 1, 5, 7, 8, 9, 100, 101,
                burstSize - 21, burstSize - 20, burstSize - 19,
                burstSize - 9, burstSize - 8, burstSize - 7, burstSize, burstSize + 33,
            )
            for (size in sizes) {
                val au = ByteArray(size) { i -> (i * 13 + period).toByte() }
                val expected = referencePackDtsHd(au, period)
                val out = ByteArray(burstSize) { 0x7E.toByte() }
                val buffer = ByteBuffer.wrap(au)
                Iec61937Packer.packDtsHdInto(buffer, period, out)
                assertArrayEquals("period=$period size=$size", expected, out)
                assertEquals("period=$period size=$size consumed", 0, buffer.remaining())
                assertArrayEquals("period=$period size=$size wrapper", expected, Iec61937Packer.packDtsHd(au, period))
            }
        }
    }

    private fun referencePackDtsHd(accessUnit: ByteArray, iecPeriod: Int): ByteArray {
        val startCode = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFE.toByte(), 0xFE.toByte())
        val wrappedSize = Iec61937Packer.DTSHD_START_CODE_SIZE + accessUnit.size
        val wrapped = ByteArray(wrappedSize)
        System.arraycopy(startCode, 0, wrapped, 0, startCode.size)
        wrapped[10] = ((accessUnit.size shr 8) and 0xFF).toByte()
        wrapped[11] = (accessUnit.size and 0xFF).toByte()
        System.arraycopy(accessUnit, 0, wrapped, Iec61937Packer.DTSHD_START_CODE_SIZE, accessUnit.size)
        val subtype = when (iecPeriod) {
            512 -> 0
            1024 -> 1
            2048 -> 2
            4096 -> 3
            8192 -> 4
            16384 -> 5
            32768 -> 6
            65536 -> 7
            else -> 4
        }
        val burstSize = iecPeriod shl 2
        val out = ByteArray(burstSize)
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, Iec61937Packer.PREAMBLE1)
        header.putShort(2, Iec61937Packer.PREAMBLE2)
        header.putShort(4, (Iec61937Packer.TYPE_DTSHD or (subtype shl 8)).toShort())
        val length = ((wrappedSize + 0x17) and 0xFFFFFFF0.toInt()) - 0x08
        header.putShort(6, length.toShort())
        val payloadBytes = wrappedSize + (wrappedSize and 1)
        val copy = payloadBytes.coerceAtMost(burstSize - Iec61937Packer.DATA_OFFSET)
        System.arraycopy(wrapped, 0, out, Iec61937Packer.DATA_OFFSET, copy.coerceAtMost(wrapped.size))
        val end = (Iec61937Packer.DATA_OFFSET + (copy and 0x7FFFFFFE)).coerceAtMost(out.size)
        var i = Iec61937Packer.DATA_OFFSET
        while (i + 1 < end) {
            val tmp = out[i]
            out[i] = out[i + 1]
            out[i + 1] = tmp
            i += 2
        }
        return out
    }

    @Test
    fun packAc3_writesPreambleBitstreamModeBitLengthAndSwapsPayload() {
        val frame = ByteArray(1536)
        frame[0] = 0x0B
        frame[1] = 0x77
        frame[5] = ((8 shl 3) or 0x05).toByte() // bsid=8, bsmod=5
        frame[6] = 0x12
        frame[7] = 0x34
        val packed = requireNotNull(Iec61937Packer.packAc3(frame))
        assertEquals(Iec61937Packer.AC3_IEC_SIZE, packed.size)
        val header = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, header.getShort(0))
        assertEquals(Iec61937Packer.PREAMBLE2, header.getShort(2))
        assertEquals((Iec61937Packer.TYPE_AC3 or (5 shl 8)).toShort(), header.getShort(4))
        assertEquals((frame.size shl 3).toShort(), header.getShort(6))
        // Sync word 0x0B 0x77 swapped to 0x77 0x0B at DATA_OFFSET
        assertEquals(0x77.toByte(), packed[8])
        assertEquals(0x0B.toByte(), packed[9])
        assertEquals(0x34.toByte(), packed[14])
        assertEquals(0x12.toByte(), packed[15])
        // Trailing bytes are zero-padded
        for (i in (8 + frame.size) until packed.size) {
            assertEquals(0.toByte(), packed[i])
        }
    }

    @Test
    fun packEac3_accumulatorCombinesFramesToSixBlocksWithByteLength() {
        // numblkscod=1 -> 2 blocks per frame -> needs 3 frames per burst
        fun eac3Frame(numblkscod: Int, payloadByte: Int): ByteArray = ByteArray(256).apply {
            this[0] = 0x0B
            this[1] = 0x77
            this[4] = (numblkscod shl 4).toByte() // fscod=0 (48kHz), numblkscod
            this[5] = (16 shl 3).toByte() // bsid=16 (E-AC-3)
            this[6] = payloadByte.toByte()
            this[7] = (payloadByte + 1).toByte()
        }
        assertEquals(6, Iec61937Packer.eac3FramesPerBurst(eac3Frame(0, 1)))
        assertEquals(3, Iec61937Packer.eac3FramesPerBurst(eac3Frame(1, 1)))
        assertEquals(2, Iec61937Packer.eac3FramesPerBurst(eac3Frame(2, 1)))
        assertEquals(1, Iec61937Packer.eac3FramesPerBurst(eac3Frame(3, 1)))

        val acc = Iec61937Packer.Eac3BurstAccumulator()
        val out = ByteArray(Iec61937Packer.EAC3_IEC_SIZE)
        assertEquals(false, acc.push(ByteBuffer.wrap(eac3Frame(1, 0x10)), out))
        assertEquals(false, acc.push(ByteBuffer.wrap(eac3Frame(1, 0x20)), out))
        assertEquals(true, acc.push(ByteBuffer.wrap(eac3Frame(1, 0x30)), out))

        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, header.getShort(0))
        assertEquals(Iec61937Packer.PREAMBLE2, header.getShort(2))
        assertEquals(Iec61937Packer.TYPE_EAC3.toShort(), header.getShort(4))
        // Pd is payload length in bytes (3 * 256 = 768)
        assertEquals(768.toShort(), header.getShort(6))
        assertEquals(0x77.toByte(), out[8])
        assertEquals(0x0B.toByte(), out[9])
    }

    @Test
    fun packPause_writesPauseHeaderAndRepeatsPeriodsWithGap() {
        val periodBytes = 12
        val periods = 4
        val out = ByteArray(periodBytes * periods)
        val written = Iec61937Packer.packPauseInto(out, periodBytes, periods, gapSamples = 1536)
        assertEquals(48, written)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Iec61937Packer.PREAMBLE1, buf.getShort(0))
        assertEquals(Iec61937Packer.PREAMBLE2, buf.getShort(2))
        assertEquals(Iec61937Packer.TYPE_PAUSE.toShort(), buf.getShort(4))
        assertEquals(32.toShort(), buf.getShort(6))
        assertEquals(1536.toShort(), buf.getShort(8))
        // Second repetition also carries pause preamble and zeroed gap
        assertEquals(Iec61937Packer.PREAMBLE1, buf.getShort(periodBytes))
        assertEquals(Iec61937Packer.TYPE_PAUSE.toShort(), buf.getShort(periodBytes + 4))
        assertEquals(0.toShort(), buf.getShort(periodBytes + 8))
    }

    @Test
    fun ac3SyncFrameSize_andCount_splitConcatenated640kFrames() {
        // 48 kHz (fscod=0), 640 kbps (frmsizecod=36 -> 1280 words = 2560 bytes)
        fun ac3Frame640k48k(): ByteArray = ByteArray(2560).apply {
            this[0] = 0x0B
            this[1] = 0x77
            this[4] = 36.toByte()
        }
        val two = ByteArray(5120)
        System.arraycopy(ac3Frame640k48k(), 0, two, 0, 2560)
        System.arraycopy(ac3Frame640k48k(), 0, two, 2560, 2560)

        val buf = ByteBuffer.wrap(two)
        assertEquals(2560, Iec61937Packer.ac3SyncFrameSize(buf, 0))
        assertEquals(2560, Iec61937Packer.ac3SyncFrameSize(buf, 2560))
        assertEquals(2, Iec61937Packer.countAc3SyncFrames(buf))
        assertEquals(0, buf.position())

        // 44.1 kHz (fscod=1), 640 kbps odd slot (frmsizecod=37 -> (1393 + 1) * 2 = 2788 bytes)
        val f44 = ByteArray(2788).apply {
            this[0] = 0x0B
            this[1] = 0x77
            this[4] = ((1 shl 6) or 37).toByte()
        }
        assertEquals(2788, Iec61937Packer.ac3SyncFrameSize(ByteBuffer.wrap(f44), 0))
        assertEquals(1, Iec61937Packer.countAc3SyncFrames(ByteBuffer.wrap(f44)))
    }
}
