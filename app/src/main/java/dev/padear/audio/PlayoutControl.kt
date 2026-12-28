package dev.padear.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.round

private const val PACKET_FRAMES = PCM_SIZE / 4
private const val FRAMES_PER_MS = Stream.RATE / 1000

/** All counters belong to one AudioTrack. The head and timestamp both wrap at 2^32 frames. */
internal class PlayoutMeter {
    var writtenFrames = 0L
        private set
    private var head = 0L
    private var average = -1.0
    val bufferMs get() = if (average < 0) -1 else (average / FRAMES_PER_MS + 0.5).toInt()

    fun wrote(bytes: Int) { writtenFrames += bytes / 4 }

    fun queued(rawHead: Int, packets: Int, packetFrames: Int = PACKET_FRAMES): Long {
        // Signed modular difference from the preceding reading. Ignore small backwards jumps.
        head += (rawHead - head.toInt()).coerceAtLeast(0)
        val total = (writtenFrames - head).coerceAtLeast(0) + packets * packetFrames.toLong()
        average = if (average < 0) total.toDouble() else average + (total - average) / 24
        return total
    }

    fun outputLatencyMs(position: Long, timeNs: Long, nowNs: Long): Int {
        val age = nowNs - timeNs
        if (timeNs <= 0 || age !in 0 until 2_000_000_000L) return -1
        // Select the timestamp epoch nearest the write cursor, even on opposite sides of a wrap.
        val presentedNow = writtenFrames + (position.toInt() - writtenFrames.toInt()) +
            age * Stream.RATE / 1_000_000_000L
        val ms = (writtenFrames - presentedNow) / FRAMES_PER_MS
        return if (ms in 1..2000) ms.toInt() else -1
    }
}

/** A mixer may drain tens of ms at once. Only a sustained rise in its trough is backlog. */
internal class PlayoutRegulator(stable: Boolean, private val startedMs: Long = 0) {
    private val base = if (stable) 2400 else 720
    private val limit = if (stable) 4800 else 2400
    var targetFrames = base
        private set
    private var lastUnderruns = 0
    private var quietSince = startedMs
    private val window = LongArray(50) // 250 ms of LAN packets. Zeros allow a full window for startup.
    private var cursor = 0
    private var skipsRemaining = 0L

    // Zero means skip this packet. The first surviving packet is crossfaded by MicroResampler.
    fun outputFrames(queued: Long, underruns: Int, nowMs: Long): Int {
        if (underruns > lastUnderruns) {
            quietSince = nowMs
            if (nowMs - startedMs >= 500) {
                targetFrames = minOf(limit, targetFrames + 240)
                window.fill(0)
                skipsRemaining = 0
            }
        } else if (targetFrames > base && nowMs - quietSince >= 30_000) {
            targetFrames = maxOf(base, targetFrames - 120)
            quietSince = nowMs
        }
        lastUnderruns = underruns
        if (skipsRemaining > 0) {
            if (queued > targetFrames) {
                skipsRemaining--
                return 0
            }
            skipsRemaining = 0
        }
        window[cursor] = queued
        cursor = (cursor + 1) % window.size
        var trough = queued
        for (level in window) if (level < trough) trough = level
        return when {
            trough <= targetFrames + 480 -> 240
            trough <= targetFrames + 1920 -> 239
            trough <= targetFrames + 5760 -> 236
            else -> {
                // Bound the discard even if a stalled device stops advancing its playback head.
                skipsRemaining = (trough - targetFrames - 1) / PACKET_FRAMES
                window.fill(0)
                0
            }
        }
    }
}

internal fun ByteArray.sample(offset: Int) =
    (this[offset].toInt() and 255) or (this[offset + 1].toInt() shl 8)

/** Keep the resampler's input and the decoder's read-only buffer intact. */
internal class GainStage {
    // One decoded Opus packet can contain up to 120 ms of stereo PCM16.
    private val scratch = ByteArray(120 * FRAMES_PER_MS * 4)

    fun process(input: ByteArray, bytes: Int, gain: Float): ByteArray {
        if (gain <= 1f) return input
        for (i in 0 until bytes step 2) {
            val x = input.sample(i) / 32768f * gain
            val d = abs(x) - 0.85f
            val y = if (d <= 0f) x else {
                val limited = 0.85f + 0.15f * d / (0.15f + d)
                if (x < 0f) -limited else limited
            }
            val sample = round(y * 32767f).toInt().coerceIn(-32768, 32767)
            scratch[i] = sample.toByte()
            scratch[i + 1] = (sample shr 8).toByte()
        }
        return scratch
    }

    /** Null lets AudioTrack consume the decoder buffer directly. */
    fun process(input: ByteBuffer, gain: Float): ByteArray? {
        if (gain <= 1f) return null
        val start = input.position()
        val bytes = input.remaining()
        input.get(scratch, 0, bytes)
        input.position(start)
        return process(scratch, bytes, gain)
    }
}

/** PCM16 stereo. The caller writes only the first frames * 4 bytes before the next packet. */
internal class MicroResampler {
    private val scratch = ByteBuffer.allocate(PCM_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private var prevLeft = 0
    private var prevRight = 0
    private var hasTail = false
    private var join = false

    fun process(input: ByteArray, frames: Int): ByteArray {
        if (frames == 0) {
            join = hasTail
            return input
        }
        val result = if (frames == PACKET_FRAMES && !join) input else {
            scratch.clear()
            if (join) {
                // Fade out the last played sample while fading in 2.5 ms of the new signal.
                for (i in 1..120) {
                    val offset = (i - 1) * 4
                    scratch.putShort(((prevLeft * (120 - i) + input.sample(offset) * i) / 120).toShort())
                    scratch.putShort(((prevRight * (120 - i) + input.sample(offset + 2) * i) / 120).toShort())
                }
                scratch.put(input, 480, PCM_SIZE - 480)
                join = false
            } else {
                // The first interpolation spans the previous tail and this packet's first sample.
                // Advance by exactly 240 / frames input samples, including across packet boundaries.
                var phase = frames - (PACKET_FRAMES - frames)
                repeat(frames) {
                    val offset = (phase / frames) * 4
                    val fraction = phase % frames
                    val left = if (offset == 0 && hasTail) prevLeft else input.sample(maxOf(0, offset - 4))
                    val right = if (offset == 0 && hasTail) prevRight else input.sample(maxOf(0, offset - 4) + 2)
                    scratch.putShort((left + (input.sample(offset) - left) * fraction / frames).toShort())
                    scratch.putShort((right + (input.sample(offset + 2) - right) * fraction / frames).toShort())
                    phase += PACKET_FRAMES
                }
            }
            scratch.array()
        }
        prevLeft = input.sample(PCM_SIZE - 4)
        prevRight = input.sample(PCM_SIZE - 2)
        hasTail = true
        return result
    }
}
