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
            "PEA1".toByteArray() + byteArrayOf(0, 3, 1, 2, 3, 0, 2, 4)
        ) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(1, len))
        })
        Stream.readHello(input)
        assertArrayEquals(byteArrayOf(1, 2, 3), Stream.readPacket(input))
        assertThrows(IOException::class.java) { Stream.readPacket(input) }
        for (bytes in listOf(byteArrayOf(0, 0), byteArrayOf(4, -4), byteArrayOf(-1, -1))) {
            assertThrows(IOException::class.java) { Stream.readPacket(DataInputStream(bytes.inputStream())) }
        }
        assertThrows(IOException::class.java) { Stream.readHello(DataInputStream("PEA0".byteInputStream())) }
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

    @Test fun backlogIsBoundedToSixFrames() {
        val packets = LivePackets()
        repeat(40) { packets.add(byteArrayOf(it.toByte())) }
        repeat(6) { assertEquals(34 + it, packets.next()!!.single().toInt()) }
        assertNull(packets.next())
    }
}
