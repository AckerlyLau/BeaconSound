package dev.padear.audio

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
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

class LanTest {
    private val local = InetAddress.getByName("127.0.0.1")
    @Test fun authenticatedSessionRejectsInvalidOrReplayedFramesAndFillsShortGaps() {
        Lan(local, 0).use { listener ->
            val data = mutableListOf<Int>()
            var peer = ""
            val run = FutureTask { listener.listen({ peer = it }, { data += it.first().toInt() }) }
            thread(isDaemon = true) { run.run() }
            DatagramSocket().use { client ->
                client.soTimeout = 2000
                fun send(bytes: ByteArray) = client.send(DatagramPacket(bytes, bytes.size, local, listener.localPort))
                fun receive(): ByteArray {
                    val pkt = DatagramPacket(ByteArray(128), 128)
                    client.receive(pkt)
                    return pkt.data.copyOf(pkt.length)
                }
                send("PEQ1".toByteArray())
                val reply = receive()
                assertEquals("PES1", String(reply, 0, 4))
                val key = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(
                    PBEKeySpec(listener.code.toCharArray(), reply.copyOfRange(4, 20), 120000, 128)
                ).encoded, "AES")
                fun packet(seq: Int, plain: ByteArray): ByteArray {
                    val nonce = ByteBuffer.allocate(12).putLong(723).putInt(seq).array()
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
                    return nonce + cipher.doFinal(plain)
                }
                send(ByteArray(32))
                send(packet(1, "PLAY".toByteArray()))
                assertArrayEquals(packet(1 or Int.MIN_VALUE, "OK01".toByteArray()), receive())
                val first = packet(2, ByteArray(PCM_SIZE) { 12 })
                send(first)
                send(first)
                send(packet(3, ByteArray(PCM_SIZE) { 22 }).also { it[13] = it[13].inc() })
                send(packet(4, ByteArray(PCM_SIZE) { 30 }))
                send(packet(12, ByteArray(PCM_SIZE) { 77 }))
                send(packet(13, "STOP".toByteArray()))
                run.get(3, TimeUnit.SECONDS)
                assertEquals("127.0.0.1", peer)
                assertEquals(listOf(12, 0, 30, 77), data)
            }
        }
    }

    @Test fun windowsSenderInterop() {
        val exe = System.getenv("PADEAR_PROBE")
        assumeTrue(!exe.isNullOrBlank())
        Lan(local).use { listener ->
            var count = 0
            var peak = 0f
            val run = FutureTask {
                listener.listen({}, {
                    count++
                    peak = maxOf(peak, Stream.peak(ByteBuffer.wrap(it)))
                })
            }
            thread(isDaemon = true) { run.run() }
            val process = ProcessBuilder(exe, local.hostAddress, listener.code).inheritIO().start()
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
                run.get(5, TimeUnit.SECONDS)
                assertEquals(800, count)
                assertTrue(peak in 0.09f..0.11f)
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
