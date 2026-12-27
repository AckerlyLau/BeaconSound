package dev.padear.audio

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TreeMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val PORT = 42868
internal const val PCM_SIZE = 240 * 2 * 2 // 5 ms, 48 kHz stereo, signed 16-bit little-endian.
private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
private val random = SecureRandom()
private val query = "PEQ1".toByteArray()
private val discovery = "PED1".toByteArray()
private val play = "PLAY".toByteArray()
private val stop = "STOP".toByteArray()
private val idle = "IDLE".toByteArray()

internal fun newPairingCode() = String(CharArray(12) { ALPHABET[random.nextInt(ALPHABET.length)] })

internal fun discoverTag(code: String): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(code.toByteArray(), algorithm))
    doFinal("PadEar-Discover-v1".toByteArray()).copyOf(16)
}

internal class SessionKey(pass: String, salt: ByteArray) {
    private val secret = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass.toCharArray(), salt, 120_000, 128)).encoded,
        "AES"
    )

    // Both are confined to the receive loop. Each datagram still gets its own nonce.
    private val decryptor = Cipher.getInstance("AES/GCM/NoPadding")
    private val encryptor = Cipher.getInstance("AES/GCM/NoPadding")

    fun decrypt(packet: ByteArray, size: Int): ByteArray? {
        return try {
            decryptor.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, packet, 0, 12))
            decryptor.doFinal(packet, 12, size - 12)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    // Requests and acknowledgements use disjoint nonce ranges. A sequence is accepted once.
    fun acknowledge(prefix: Long, sequence: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12).putLong(prefix).putInt(sequence or Int.MIN_VALUE).array()
        encryptor.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, nonce))
        return nonce + encryptor.doFinal(Stream.ready)
    }
}

/** In-order PCM bypasses the map. Hold gaps for one packet in low latency mode or two in stable mode. */
internal class PcmWindow(stable: Boolean = false, private val emit: (ByteArray) -> Unit) {
    private val waitNs = if (stable) 10_000_000L else 5_000_000L
    private val span = if (stable) 3 else 2
    private val early = TreeMap<Int, ByteArray>()
    private var previous = 0
    private var lastFrame: ByteArray? = null
    private var deadline = 0L

    fun seen(seq: Int) = seq <= previous || (early.isNotEmpty() && early.containsKey(seq))

    fun probe(seq: Int) {
        previous = seq
        early.clear()
        lastFrame = null
    }

    fun idle(seq: Int, now: Long, onIdle: () -> Unit) {
        // A wake-up PCM frame can overtake the last heartbeat. Keep it on the new side of the gap.
        val wake = if (early.isNotEmpty() && early.lastKey() > seq) {
            val newer = early.tailMap(seq)
            TreeMap(newer).also { newer.clear() }
        } else null
        flush()
        probe(seq)
        onIdle()
        wake?.forEach { (number, pcm) -> add(number, pcm, now) }
    }

    fun add(seq: Int, pcm: ByteArray, now: Long) {
        if (seq == previous + 1) {
            deliver(seq, pcm)
            while (early.isNotEmpty() && early.firstKey() == previous + 1) {
                val next = early.pollFirstEntry()!!
                deliver(next.key, next.value)
            }
        } else {
            if (early.isEmpty()) deadline = now + waitNs
            early[seq] = pcm
            if (seq - previous > span) flush()
        }
    }

    fun timeoutMs(now: Long): Int {
        if (early.isEmpty()) return 400
        val remaining = deadline - now
        if (remaining > 0) return ((remaining + 999_999) / 1_000_000).toInt()
        flush()
        return 400
    }

    fun flush() {
        early.forEach { (seq, pcm) -> deliver(seq, pcm) }
        early.clear()
    }

    private fun deliver(seq: Int, pcm: ByteArray) {
        val missing = seq - previous - 1
        if (missing in 1..3) {
            emit(fadeOut(lastFrame))
            repeat(missing - 1) { emit(ByteArray(PCM_SIZE)) }
        }
        emit(pcm)
        lastFrame = pcm
        previous = seq
    }

    private fun fadeOut(last: ByteArray?): ByteArray {
        val frame = ByteArray(PCM_SIZE)
        if (last == null) return frame
        val input = ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN)
        val left = input.getShort(PCM_SIZE - 4).toInt()
        val right = input.getShort(PCM_SIZE - 2).toInt()
        val output = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        // Ramp both channels independently over 2.5 ms, then leave the rest silent.
        for (i in 120 downTo 1) {
            output.putShort((left * i / 120).toShort())
            output.putShort((right * i / 120).toShort())
        }
        return frame
    }
}

/** The code belongs to the listener. Each connection gets a fresh key and sequence space. */
internal class Lan(address: InetAddress? = null, port: Int = PORT, val code: String = newPairingCode()) : Closeable {
    private val tag = discoverTag(code)
    private class Credentials(code: String) {
        private val salt = ByteArray(16).also(random::nextBytes)
        val announcement = "PES1".toByteArray() + salt
        val key = SessionKey(code, salt)
    }
    private var credentials = Credentials(code)
    private val socket = DatagramSocket(if (address == null) InetSocketAddress(port)
        else InetSocketAddress(address, port)).apply {
        try { trafficClass = 0xB8 } catch (_: Exception) { /* DSCP EF is optional. */ }
    }
    val localPort: Int get() = socket.localPort

    private class Peer(val address: InetSocketAddress, val prefix: Long, val sequence: Int)
    private var accepted: Peer? = null

    fun reset() {
        accepted = null
        credentials = Credentials(code)
    }

    /** Also used for the initial Wi-Fi probe while RFCOMM awaits the transport choice. */
    fun accept(pairing: LanPairing? = null) {
        val bytes = ByteArray(126) // One more than the largest valid PEP1.
        val packet = DatagramPacket(bytes, bytes.size)
        var lastAnnouncement = 0L
        socket.soTimeout = 200
        try {
            while (true) {
                pairing?.tick(code, ::send)
                try {
                    packet.length = bytes.size
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) { continue }
                val source = packet.socketAddress as InetSocketAddress
                when {
                    packet.length == 4 && bytes.copyOf(4).contentEquals(query) ||
                        packet.length == 20 && bytes.copyOf(4).contentEquals(discovery) &&
                        MessageDigest.isEqual(tag, bytes.copyOfRange(4, 20)) -> {
                        val received = System.nanoTime()
                        if (lastAnnouncement == 0L || received - lastAnnouncement >= 100_000_000L) {
                            send(credentials.announcement, source)
                            lastAnnouncement = received
                        }
                    }
                    packet.length == 32 -> {
                        val header = ByteBuffer.wrap(bytes)
                        val id = header.long
                        val seq = header.int
                        if (seq <= 0 || !credentials.key.decrypt(bytes, 32).contentEquals(play)) continue
                        send(credentials.key.acknowledge(id, seq), source)
                        accepted = Peer(source, id, seq)
                        return
                    }
                    else -> pairing?.handle(source, bytes.copyOf(packet.length))?.let { send(it, source) }
                }
            }
        } finally {
            pairing?.clear()
        }
    }

    fun listen(
        onConnect: (String) -> Unit, onFrame: (ByteArray) -> Unit, onIdle: () -> Unit = {},
        pairing: LanPairing? = null, stable: Boolean = false,
    ) {
        if (accepted == null) accept(pairing)
        val peer = checkNotNull(accepted)
        val prefix = peer.prefix
        val bytes = ByteArray(PCM_SIZE + 29)
        val packet = DatagramPacket(bytes, bytes.size)
        val window = PcmWindow(stable, onFrame)
        window.probe(peer.sequence)
        var lastAckedSeq = peer.sequence
        var lastData = System.nanoTime()
        var timeout = socket.soTimeout
        onConnect(peer.address.address.hostAddress ?: "Windows")
        while (true) {
            val now = System.nanoTime()
            if (now - lastData >= 4_000_000_000L) return
            val nextTimeout = window.timeoutMs(now)
            if (timeout != nextTimeout) {
                socket.soTimeout = nextTimeout
                timeout = nextTimeout
            }
            try {
                packet.length = bytes.size
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val source = packet.socketAddress
            if (peer.address != source || (packet.length != 32 && packet.length != PCM_SIZE + 28)) continue
            val header = ByteBuffer.wrap(bytes)
            val id = header.long
            val seq = header.int
            if (id != prefix || window.seen(seq)) continue
            val clear = credentials.key.decrypt(bytes, packet.length) ?: continue
            val probe = clear.contentEquals(play)
            if (clear.contentEquals(stop)) {
                window.flush()
                return
            }
            val sleeping = clear.contentEquals(idle)
            if (!probe && !sleeping && clear.size != PCM_SIZE) continue
            lastData = System.nanoTime()
            if (probe || sleeping || seq - lastAckedSeq >= 40) {
                send(credentials.key.acknowledge(prefix, seq), source)
                lastAckedSeq = seq
            }
            when {
                probe -> window.probe(seq)
                sleeping -> window.idle(seq, lastData, onIdle)
                else -> window.add(seq, clear, lastData)
            }
        }
    }

    private fun send(bytes: ByteArray, to: SocketAddress) =
        socket.send(DatagramPacket(bytes, bytes.size, to))

    override fun close() = socket.close()
}
