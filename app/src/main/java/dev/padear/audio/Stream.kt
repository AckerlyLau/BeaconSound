package dev.padear.audio

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** A secure RFCOMM byte stream. Packet boundaries can span any number of reads. */
internal object Stream {
    val serviceId: UUID = UUID.fromString("7ba51bb4-83c4-4bbc-b1a0-4b86c334c921")
    const val RATE = 48_000
    const val FRAME_US = 20_000L
    const val PCM_BYTES = 960 * 2 * 2
    val ready = "OK01".toByteArray()

    fun readHello(input: DataInputStream): Boolean = when (input.readInt()) {
        0x50454131 -> false // PEA1, direct Opus
        0x50454132 -> true  // PEA2, offer LAN first
        else -> throw IOException("Invalid Bluetooth hello")
    }

    fun offer(ip: String = "", port: Int = 0, code: String = ""): ByteArray {
        val address = ip.toByteArray()
        val key = code.toByteArray()
        if (address.isEmpty() || port == 0 || key.size != 12) return "OK02".toByteArray() + ByteArray(4)
        return ByteBuffer.allocate(8 + address.size + key.size)
            .put("OK02".toByteArray()).put(address.size.toByte()).put(address)
            .putShort(port.toShort()).put(key.size.toByte()).put(key).array()
    }

    fun chooseWifi(input: DataInputStream): Boolean = when (input.read()) {
        'W'.code -> true
        'B'.code -> false
        else -> throw IOException("Invalid transport choice")
    }

    fun readPacket(input: DataInputStream): ByteArray {
        val size = input.readUnsignedShort()
        if (size == 0) return ByteArray(0)
        if (size > 1275) throw IOException("Invalid Opus packet size")
        return ByteArray(size).also(input::readFully)
    }

    // OpusHead, version 1, stereo, zero initial skip, 48 kHz, unity gain, mapping family 0.
    fun opusHeader(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("OpusHead".toByteArray())
        put(1).put(2).putShort(0).putInt(RATE).putShort(0).put(0)
        flip()
    }

    fun nanos(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply { putLong(value); flip() }

    fun peak(pcm: ByteArray, bytes: Int = pcm.size): Float {
        var max = 0
        for (i in 0 until bytes step 2) max = maxOf(max, abs(pcm.sample(i)))
        return max / 32768f
    }

    fun peak(pcm: ByteBuffer): Float {
        var max = 0
        for (i in pcm.position() until pcm.limit() - 1 step 2) {
            val sample = (pcm.get(i).toInt() and 255) or (pcm.get(i + 1).toInt() shl 8)
            max = maxOf(max, abs(sample))
        }
        return max / 32768f
    }
}

/** Never let a slow output device build up seconds of stale sound. */
internal class LivePackets(private val bluetooth: Boolean, stable: Boolean) {
    private val queue = ArrayBlockingQueue<ByteArray>(when { bluetooth -> 8; stable -> 20; else -> 6 })
    private val target = if (stable) 12 else 2

    fun add(packet: ByteArray) {
        // Let the player catch up during silence. Opus packets are not PCM samples.
        if (!bluetooth && packet.size == PCM_SIZE && queue.size >= target &&
            Stream.peak(packet) < 0.002f
        ) return
        while (!queue.offer(packet)) queue.poll()
    }

    fun size() = queue.size
    fun next(): ByteArray? = queue.poll(40, TimeUnit.MILLISECONDS)
    fun clear() = queue.clear()
}
