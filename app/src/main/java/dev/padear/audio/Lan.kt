package dev.padear.audio

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val PORT = 42868
internal const val PCM_SIZE = 240 * 2 * 2 // 5 ms, 48 kHz stereo, signed 16-bit little-endian.
private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
private val random = SecureRandom()
private val query = "PEQ1".toByteArray()
private val play = "PLAY".toByteArray()
private val stop = "STOP".toByteArray()

internal class SessionKey(pass: String, salt: ByteArray) {
    private val secret = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass.toCharArray(), salt, 120_000, 128)).encoded,
        "AES"
    )

    fun decrypt(packet: ByteArray, size: Int): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, packet, 0, 12))
            cipher.doFinal(packet, 12, size - 12)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    // Requests and acknowledgements use disjoint nonce ranges. A sequence is accepted once.
    fun acknowledge(prefix: Long, sequence: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12).putLong(prefix).putInt(sequence or Int.MIN_VALUE).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(Stream.ready)
    }
}

/** One password, one authenticated sender and one stream per listener lifetime. */
internal class Lan(address: InetAddress, port: Int = PORT) : Closeable {
    val code = String(CharArray(12) { ALPHABET[random.nextInt(ALPHABET.length)] })
    private val salt = ByteArray(16).also(random::nextBytes)
    private val announcement = "PES1".toByteArray() + salt
    private val key = SessionKey(code, salt)
    private val socket = DatagramSocket(InetSocketAddress(address, port)).apply { soTimeout = 400 }
    val localPort: Int get() = socket.localPort
    private var peer: SocketAddress? = null
    private var prefix = 0L
    private var previous = 0
    private var lastData = 0L

    /** Blocking network loop. No call into the audio driver is made on this thread. */
    fun listen(onConnect: (String) -> Unit, onFrame: (ByteArray) -> Unit) {
        // One extra byte distinguishes an oversized, truncated datagram from a valid frame.
        val bytes = ByteArray(PCM_SIZE + 29)
        val packet = DatagramPacket(bytes, bytes.size)
        var lastAnnouncement = 0L
        while (!socket.isClosed) {
            val now = System.nanoTime()
            if (peer != null && now - lastData > 4_000_000_000L) throw IOException("电脑连接超时")
            try {
                packet.length = bytes.size
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val source = packet.socketAddress
            if (peer != null && peer != source) continue
            if (packet.length == 4 && peer == null && bytes.copyOf(4).contentEquals(query)) {
                if (lastAnnouncement == 0L || now - lastAnnouncement > 100_000_000L) {
                    send(announcement, source)
                    lastAnnouncement = now
                }
                continue
            }
            if (packet.length != 32 && packet.length != PCM_SIZE + 28) continue
            val header = ByteBuffer.wrap(bytes)
            val id = header.long
            val seq = header.int
            if (seq <= previous || (peer != null && id != prefix)) continue
            if (peer == null && packet.length != 32) continue
            val clear = key.decrypt(bytes, packet.length) ?: continue
            val probe = clear.contentEquals(play)
            if (peer == null) {
                if (!probe) continue
                peer = source
                prefix = id
                onConnect(packet.address.hostAddress ?: "Windows")
            }
            if (clear.contentEquals(stop)) return
            if (!probe && clear.size != PCM_SIZE) continue
            lastData = System.nanoTime()
            if (probe || seq % 40 == 0) send(key.acknowledge(prefix, seq), source)
            if (!probe) {
                // Conceal short gaps. After a long stall jump directly to the live frame.
                val missing = seq - previous - 1
                if (missing in 1..3) repeat(missing) { onFrame(ByteArray(PCM_SIZE)) }
                onFrame(clear)
            }
            previous = seq
        }
    }

    private fun send(bytes: ByteArray, to: SocketAddress) =
        socket.send(DatagramPacket(bytes, bytes.size, to))

    override fun close() = socket.close()
}
