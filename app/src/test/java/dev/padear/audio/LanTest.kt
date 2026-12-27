package dev.padear.audio

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

internal class TestSender(port: Int) : Closeable {
    private val client = DatagramSocket().apply {
        connect(InetAddress.getByName("127.0.0.1"), port)
        soTimeout = 2000
    }
    private lateinit var key: SecretKeySpec
    private var prefix = 0L

    fun send(bytes: ByteArray) = client.send(DatagramPacket(bytes, bytes.size))

    fun receive(): ByteArray {
        val pkt = DatagramPacket(ByteArray(128), 128)
        client.receive(pkt)
        return pkt.data.copyOf(pkt.length)
    }

    fun query(code: String, id: Long = 723, discover: Boolean = false): ByteArray {
        send(if (discover) "PED1".toByteArray() + discoverTag(code) else "PEQ1".toByteArray())
        val reply = receive()
        assertEquals(20, reply.size)
        assertEquals("PES1", String(reply, 0, 4))
        val salt = reply.copyOfRange(4, 20)
        prefix = id
        key = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(
            PBEKeySpec(code.toCharArray(), salt, 120000, 128)
        ).encoded, "AES")
        return salt
    }

    fun packet(seq: Int, plain: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putLong(prefix).putInt(seq).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(plain)
    }

    fun play(): ByteArray {
        val request = packet(1, "PLAY".toByteArray())
        send(request)
        assertArrayEquals(packet(1 or Int.MIN_VALUE, Stream.ready), receive())
        return request
    }

    override fun close() = client.close()
}

class LanTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun withSender(port: Int, test: TestSender.() -> Unit) = TestSender(port).use(test)

    @Test fun wildcardDiscoveryRequiresTheCodeAndIdleAcknowledgesBeforePcmResumes() {
        val code = "ABCDEFGHJKLM"
        assertEquals("8abc48dd6652094e0a3ab1e76b65061f", discoverTag(code).joinToString("") { "%02x".format(it) })
        Lan(port = 0, code = code).use { listener ->
            val events = mutableListOf<String>()
            val run = FutureTask {
                listener.listen({ events += "connected" }, { events += it.first().toString() }, { events += "idle" })
            }
            thread(isDaemon = true) { run.run() }
            DatagramSocket().use { socket ->
                socket.soTimeout = 180
                val wrong = "PED1".toByteArray() + discoverTag("ABCDEFGHJKLN")
                socket.send(DatagramPacket(wrong, wrong.size, local, listener.localPort))
                assertThrows(java.net.SocketTimeoutException::class.java) {
                    socket.receive(DatagramPacket(ByteArray(32), 32))
                }
            }
            withSender(listener.localPort) {
                query(code, discover = true)
                play()
                send(packet(2, ByteArray(PCM_SIZE) { 7 }))
                val idle = packet(3, "IDLE".toByteArray())
                send(idle)
                assertArrayEquals(packet(3 or Int.MIN_VALUE, Stream.ready), receive())
                send(idle)
                send(packet(4, ByteArray(PCM_SIZE) { 8 }))
                send(packet(5, "STOP".toByteArray()))
                run.get(3, TimeUnit.SECONDS)
                assertEquals(listOf("connected", "7", "idle", "8"), events)
            }
        }
    }

    @Test fun cipherReuseSurvivesAnInvalidPacketBetweenValidPackets() {
        val session = SessionKey("ABCDEFGHJKLM", ByteArray(16))
        for (seq in 1..100) {
            val ack = session.acknowledge(723, seq)
            if (seq == 50) {
                ack[12] = ack[12].inc()
                assertNull(session.decrypt(ack, ack.size))
            } else {
                assertArrayEquals(Stream.ready, session.decrypt(ack, ack.size))
            }
        }
    }

    @Test fun authenticatedSessionRejectsInvalidOrReplayedFramesAndFillsShortGaps() {
        Lan(local, 0).use { listener ->
            val data = mutableListOf<Int>()
            var peer = ""
            val run = FutureTask { listener.listen({ peer = it }, { data += it.first().toInt() }) }
            thread(isDaemon = true) { run.run() }
            withSender(listener.localPort) {
                query(listener.code)
                send(ByteArray(32))
                play()
                // Prepare both before sending so the adjacent swap does not depend on cipher setup time.
                val first = packet(2, ByteArray(PCM_SIZE) { 12 })
                val second = packet(3, ByteArray(PCM_SIZE) { 22 })
                send(second)
                send(second)
                send(first)
                send(first)
                send(packet(4, ByteArray(PCM_SIZE) { 11 }).also { it[13] = it[13].inc() })
                send(packet(5, ByteArray(PCM_SIZE) { 30 }))
                send(packet(12, ByteArray(PCM_SIZE) { 77 }))
                // Packet 40 and the exact ACK interval boundary (41) were lost.
                send(packet(42, ByteArray(PCM_SIZE) { 42 }))
                assertArrayEquals(packet(42 or Int.MIN_VALUE, "OK01".toByteArray()), receive())
                send(packet(82, ByteArray(PCM_SIZE) { 82 }))
                assertArrayEquals(packet(82 or Int.MIN_VALUE, "OK01".toByteArray()), receive())
                send(packet(83, "STOP".toByteArray()))
                run.get(3, TimeUnit.SECONDS)
                assertEquals("127.0.0.1", peer)
                assertEquals(listOf(12, 22, 22, 30, 77, 42, 82), data)
            }
        }
    }

    @Test fun resetKeepsCodeAndRejectsPacketsFromThePreviousKey() {
        Lan(local, 0).use { listener ->
            val code = listener.code
            val frames = mutableListOf<Int>()
            var connections = 0
            fun listen() = FutureTask {
                listener.listen({ connections++ }, { frames.add(it.first().toInt()) })
            }.also { thread(isDaemon = true) { it.run() } }
            withSender(listener.localPort) {
                val first = listen()
                val salt = query(code)
                val oldPlay = play()
                val oldFrame = packet(2, ByteArray(PCM_SIZE) { 11 })
                val oldStop = packet(3, "STOP".toByteArray())
                send(oldFrame)
                send(oldStop)
                first.get(3, TimeUnit.SECONDS)

                listener.reset()
                assertEquals(code, listener.code)
                val second = listen()
                assertFalse(salt.contentEquals(query(code)))
                // Force even the sender prefix and sequence to repeat. Only the new key may authenticate.
                send(oldPlay)
                val newPlay = play()
                assertFalse(oldPlay.contentEquals(newPlay))
                send(oldFrame)
                send(oldStop)
                send(packet(2, ByteArray(PCM_SIZE) { 22 }))
                send(packet(3, "STOP".toByteArray()))
                second.get(3, TimeUnit.SECONDS)
            }
            assertEquals(2, connections)
            assertEquals(listOf(11, 22), frames)
        }
    }

    @Test fun pcmOvertakingAnIdleHeartbeatStillWakesTheOutputExactlyOnce() {
        val events = mutableListOf<String>()
        val window = PcmWindow { events += "pcm" }
        window.probe(1)
        window.add(3, ByteArray(PCM_SIZE), 0)
        window.idle(2, 1_000_000) { events += "idle" }
        assertEquals(listOf("idle", "pcm"), events)
        assertTrue(window.seen(3))
    }

    @Test fun twoEarlyFramesWaitForPredecessorAndDrainInOrder() {
        val received = mutableListOf<Int>()
        val window = PcmWindow { received.add(it.first().toInt()) }
        window.probe(1)
        window.add(4, ByteArray(PCM_SIZE) { 4 }, 0)
        window.add(3, ByteArray(PCM_SIZE) { 3 }, 5_000_000)
        assertTrue(window.seen(3))
        assertTrue(received.isEmpty())
        assertEquals(1, window.timeoutMs(9_100_000))
        window.add(2, ByteArray(PCM_SIZE) { 2 }, 9_500_000)
        assertEquals(listOf(2, 3, 4), received)
        assertTrue(window.seen(2))
        window.add(25, ByteArray(PCM_SIZE) { 25 }, 10_000_000)
        assertEquals(listOf(2, 3, 4, 25), received)
    }

    @Test fun missingStereoFramesFadeToSilenceAtTheDeadline() {
        val frames = mutableListOf<ByteArray>()
        val window = PcmWindow { frames.add(it) }
        val tail = ByteBuffer.allocate(PCM_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        tail.putShort(PCM_SIZE - 4, 12000).putShort(PCM_SIZE - 2, -6000)
        val next = ByteArray(PCM_SIZE) { 33 }
        window.probe(1)
        window.add(2, tail.array(), 0)
        window.add(5, next, 20_000_000)
        assertEquals(1, frames.size)
        window.timeoutMs(30_000_000)
        assertEquals(4, frames.size)
        val faded = ByteBuffer.wrap(frames[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(12000, faded.short.toInt())
        assertEquals(-6000, faded.short.toInt())
        assertEquals(6000, faded.getShort(60 * 4).toInt())
        assertEquals(-3000, faded.getShort(60 * 4 + 2).toInt())
        assertTrue(frames[1].drop(480).all { it == 0.toByte() })
        assertArrayEquals(ByteArray(PCM_SIZE), frames[2])
        assertSame(next, frames[3])
    }

    @Test fun windowsSenderInterop() {
        val exe = System.getenv("PADEAR_PROBE")
        assumeTrue(!exe.isNullOrBlank())
        Lan(local).use { listener ->
            var count = 0
            val idleAt = mutableListOf<Int>()
            var peak = 0f
            val run = FutureTask {
                listener.listen({}, {
                    count++
                    peak = maxOf(peak, Stream.peak(ByteBuffer.wrap(it)))
                }, { idleAt += count })
            }
            thread(isDaemon = true) { run.run() }
            val process = ProcessBuilder(exe, local.hostAddress, listener.code).inheritIO().start()
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
                run.get(5, TimeUnit.SECONDS)
                assertEquals(listOf(0, 400), idleAt)
                assertEquals(800, count)
                assertTrue(peak in 0.09f..0.11f)
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
