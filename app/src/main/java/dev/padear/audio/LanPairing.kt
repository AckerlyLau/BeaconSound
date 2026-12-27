package dev.padear.audio

import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class PairRequest(val name: String, val ip: String, val sas: String) {
    // A delayed click can only answer the particular request the user saw.
    @Volatile var decision: Boolean? = null
        private set
    @Synchronized fun decide(allow: Boolean) { if (decision == null) decision = allow }
}

private fun coordinate(value: BigInteger): ByteArray {
    val bytes = value.toByteArray()
    return ByteArray(32).also { bytes.copyInto(it, maxOf(0, 32 - bytes.size), maxOf(0, bytes.size - 32)) }
}

private fun encodedName(name: String): ByteArray {
    val buffer = ByteBuffer.allocate(48)
    Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(name.trim().ifEmpty { "PadEar" }), buffer, true)
    return byteArrayOf(buffer.position().toByte()) + buffer.array().copyOf(buffer.position())
}

/** Owned by the UDP receive loop. Only the user's choice crosses threads. */
internal class LanPairing(
    model: String,
    private val remember: (String) -> Unit,
    private val prompt: (PairRequest?) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val name = encodedName(model)
    private var nextBeacon = Long.MIN_VALUE
    private class Pending(
        val source: InetSocketAddress, val hello: ByteArray, val response: ByteArray,
        val request: PairRequest, val key: SecretKeySpec, val deadline: Long,
    )
    private class Reply(val source: InetSocketAddress, val packet: ByteArray, val until: Long)
    private var pending: Pending? = null
    private var reply: Reply? = null

    private fun prepare(source: InetSocketAddress, hello: ByteArray, computer: String): Pending {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val local = pair.public as ECPublicKey
        val publicBytes = coordinate(local.w.affineX) + coordinate(local.w.affineY)
        val point = ECPoint(BigInteger(1, hello.copyOfRange(12, 44)), BigInteger(1, hello.copyOfRange(44, 76)))
        val remote = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, local.params))
        // Complete provider validation and key agreement before publishing any prompt or reply.
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(remote, true)
            generateSecret()
        }
        val transcript = hello.copyOfRange(4, 76) + publicBytes
        val digest = MessageDigest.getInstance("SHA-256").digest("PadEar-Pair-SAS-v1".toByteArray() + transcript)
        val sas = (ByteBuffer.wrap(digest).int.toUInt() % 10000u).toString().padStart(4, '0')
        val key = try {
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(secret, algorithm))
                SecretKeySpec(doFinal("PadEar-Pair-Key-v1".toByteArray() + transcript), 0, 16, "AES")
            }
        } finally {
            secret.fill(0)
        }
        val response = "PEP2".toByteArray() + hello.copyOfRange(4, 12) + publicBytes + name
        val request = PairRequest(computer, source.address.hostAddress.orEmpty(), sas)
        return Pending(source, hello, response, request, key, nowMs() + 45_000)
    }

    fun handle(source: InetSocketAddress, data: ByteArray): ByteArray? {
        if (data.size < 4) return null
        val now = nowMs()
        when (String(data, 0, 4, Charsets.US_ASCII)) {
            "PEB1" -> {
                if (data.size != 4 || now < nextBeacon) return null
                nextBeacon = now + 100
                return "PEB2".toByteArray() + name
            }
            "PEPW" -> {
                val cached = reply ?: return null
                if (data.size != 12 || cached.source != source || now >= cached.until ||
                    !(4..11).all { data[it] == cached.packet[it] }) return null
                return cached.packet
            }
            "PEP1" -> {
                if (data.size !in 78..125 || data[76].toInt() != data.size - 77) return null
                if (reply?.let { last -> last.source == source && now < last.until &&
                        (4..11).all { data[it] == last.packet[it] } } == true) return null
                pending?.let {
                    return if (it.source == source && data.contentEquals(it.hello)) it.response else null
                }
                val computer = try {
                    data.decodeToString(77, data.size, throwOnInvalidSequence = true).trim()
                } catch (_: java.nio.charset.CharacterCodingException) { return null }
                if (computer.isEmpty() || computer.any { it.isISOControl() || it.category == CharCategory.FORMAT })
                    return null
                val next = try { prepare(source, data, computer) }
                    catch (_: GeneralSecurityException) { return null }
                    catch (_: java.security.ProviderException) { return null }
                    catch (_: IllegalArgumentException) { return null }
                pending = next
                prompt(next.request)
                return next.response
            }
            else -> return null
        }
    }

    fun tick(code: String, send: (ByteArray, InetSocketAddress) -> Unit) {
        val now = nowMs()
        if (reply?.let { now >= it.until } == true) reply = null
        val p = pending ?: return
        val approved = if (now >= p.deadline) false else p.request.decision ?: return
        val id = p.hello.copyOfRange(4, 12)
        val header = "PEP3".toByteArray() + id
        val packet = if (approved) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, p.key, GCMParameterSpec(128, id + byteArrayOf(0, 0, 0, 1)))
            cipher.updateAAD(header)
            val encrypted = cipher.doFinal(code.toByteArray())
            remember(code)
            header + 1.toByte() + encrypted
        } else header + 0.toByte()
        pending = null
        prompt(null)
        // Retransmit the original bytes, never re-encrypt with the same nonce.
        reply = Reply(p.source, packet, now + 5_000)
        send(packet, p.source)
    }

    fun clear() {
        if (pending != null) prompt(null)
        pending = null
        reply = null
    }
}
