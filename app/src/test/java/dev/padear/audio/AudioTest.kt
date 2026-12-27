package dev.padear.audio

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class AudioTest {
    @Test fun readsFragmentedStreamAndRejectsTruncation() {
        val input = DataInputStream(object : ByteArrayInputStream(
            "PEA1".toByteArray() + byteArrayOf(0, 0, 0, 3, 1, 2, 3, 0, 2, 4)
        ) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(1, len))
        })
        assertFalse(Stream.readHello(input))
        assertArrayEquals(ByteArray(0), Stream.readPacket(input))
        assertArrayEquals(byteArrayOf(1, 2, 3), Stream.readPacket(input))
        assertThrows(IOException::class.java) { Stream.readPacket(input) }
        for (bytes in listOf(byteArrayOf(4, -4), byteArrayOf(-1, -1))) {
            assertThrows(IOException::class.java) { Stream.readPacket(DataInputStream(bytes.inputStream())) }
        }
        assertThrows(IOException::class.java) { Stream.readHello(DataInputStream("PEA0".byteInputStream())) }
    }

    @Test fun smartBluetoothOffersOnlyCompleteCredentialsAndKeepsOpusFraming() {
        val code = "ABCDEFGHJKLM"
        val ip = "10.29.9.8"
        val wifi = DataInputStream("PEA2W".byteInputStream())
        assertTrue(Stream.readHello(wifi))
        assertArrayEquals("OK02".toByteArray() + byteArrayOf(9) + ip.toByteArray() +
            byteArrayOf(0xa7.toByte(), 0x74, 12) + code.toByteArray(), Stream.offer(ip, 42868, code))
        assertTrue(Stream.chooseWifi(wifi))
        val offline = "OK02".toByteArray() + ByteArray(4)
        assertArrayEquals(offline, Stream.offer("", 42868, code))
        assertArrayEquals(offline, Stream.offer(ip, 0, code))
        val bt = DataInputStream(("PEA2B".toByteArray() + byteArrayOf(0, 0, 0, 2, 9, 8)).inputStream())
        assertTrue(Stream.readHello(bt))
        assertFalse(Stream.chooseWifi(bt))
        assertArrayEquals(ByteArray(0), Stream.readPacket(bt))
        assertArrayEquals(byteArrayOf(9, 8), Stream.readPacket(bt))
        assertThrows(IOException::class.java) { Stream.chooseWifi(DataInputStream("X".byteInputStream())) }
    }

    @Test fun opusMetadataAndPcmMeter() {
        assertArrayEquals("OpusHead".toByteArray() + byteArrayOf(1, 2, 0, 0, -128, -69, 0, 0, 0, 0, 0),
            Stream.opusHeader().array())
        assertEquals(80_000_000L, Stream.nanos(80_000_000).long)
        val pcm = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        pcm.putShort(0).putShort(-32768).putShort(32).flip()
        assertEquals(1f, Stream.peak(pcm), 0f)
        assertEquals(0, pcm.position())
    }

    @Test fun queuesKeepTheNewestPacketsAtTheirModeLimit() {
        fun verify(bluetooth: Boolean, stable: Boolean, capacity: Int) {
            val packets = LivePackets(bluetooth, stable)
            repeat(32) { i -> packets.add(ByteArray(PCM_SIZE) { (i + 1).toByte() }) }
            assertEquals(capacity, packets.size())
            repeat(capacity) { i ->
                assertEquals(capacity - i, packets.size())
                assertEquals(33 - capacity + i, packets.next()!!.first().toInt())
            }
            assertEquals(0, packets.size())
            assertNull(packets.next())
        }
        verify(false, false, 6)
        verify(false, true, 20)
        verify(true, false, 8)
        verify(true, true, 8)
    }

    @Test fun quietPcmTrimsBacklogWithoutReplacingSpeechOrDroppingOpus() {
        val voice = ByteArray(PCM_SIZE) { 31 }
        val quiet = ByteArray(PCM_SIZE).also { it[0] = 8 }
        for ((stable, target) in listOf(false to 2, true to 12)) {
            val queue = LivePackets(bluetooth = false, stable = stable)
            repeat(target + 2) { queue.add(voice) }
            repeat(3) {
                queue.add(quiet)
                assertSame(voice, queue.next())
            }
            queue.add(quiet)
            repeat(target - 1) { assertSame(voice, queue.next()) }
            assertSame(quiet, queue.next())
            assertNull(queue.next())
        }
        val opus = LivePackets(bluetooth = true, stable = false)
        repeat(8) { opus.add(quiet) }
        repeat(8) { assertSame(quiet, opus.next()) }
    }
}
