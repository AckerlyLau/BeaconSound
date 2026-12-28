package dev.padear.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class PlayoutControlTest {
    private fun packet(value: (Int) -> Int): ByteArray {
        val pcm = ByteBuffer.allocate(PCM_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        repeat(240) {
            pcm.putShort(value(it).toShort())
            pcm.putShort((-value(it)).toShort())
        }
        return pcm.array()
    }

    @Test fun gainLeavesQuietPlaybackUntouchedAndReusesTheBoostBuffer() {
        val stage = GainStage()
        val input = packet { it * 8 }
        val original = input.copyOf()
        for (gain in listOf(0f, 0.2f, 1f)) assertSame(input, stage.process(input, PCM_SIZE, gain))
        val result = stage.process(input, PCM_SIZE, 2f)
        assertNotSame(input, result)
        repeat(240) {
            assertEquals(it * 16, result.sample(it * 4))
            assertEquals(-it * 16, result.sample(it * 4 + 2))
        }
        assertSame(result, stage.process(input, 236 * 4, 4f))
        assertEquals(235 * 32, result.sample(235 * 4))
        assertEquals(236 * 16, result.sample(236 * 4)) // No write beyond the resampled packet.
        assertArrayEquals(original, input)
    }

    @Test fun softKneeIsContinuousMonotoneAndSymmetricEvenAtFourTimesGain() {
        val stage = GainStage()
        val stereo = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        var previous = 0
        for (i in 0..32767) {
            stereo.putShort(0, i.toShort()).putShort(2, (-i).toShort())
            val out = stage.process(stereo.array(), 4, 4f)
            val left = out.sample(0)
            assertEquals(-left, out.sample(2))
            assertTrue(left - previous in 0..4)
            if (i <= 6963) assertEquals(i * 4 * 32767f / 32768f, left.toFloat(), 0.51f)
            if (i == 8192) assertEquals(0.925f, left / 32767f, 0.00002f)
            previous = left
        }
        assertTrue(previous in 32000..32766)
        stereo.putShort(0, Short.MIN_VALUE)
        assertTrue(stage.process(stereo.array(), 4, 4f).sample(0) in -32767..-32000)
    }

    @Test fun decodedOpusUsesOnlyTheReadableRangeAndTheSameGainAsLan() {
        val stage = GainStage()
        val pcm = packet { it * 136 }
        val direct = ByteBuffer.allocateDirect(Stream.PCM_BYTES + 16)
        direct.position(8)
        repeat(4) { direct.put(pcm) }
        direct.flip().position(8)
        val decoded = direct.asReadOnlyBuffer()
        assertNull(stage.process(decoded, 1f))
        val lan = stage.process(pcm, pcm.size, 2.4f)
        val expected = lan.copyOf(PCM_SIZE)
        val boosted = stage.process(decoded, 2.4f)!!
        assertSame(lan, boosted)
        repeat(4) { assertArrayEquals(expected, boosted.copyOfRange(it * PCM_SIZE, (it + 1) * PCM_SIZE)) }
        assertEquals(8, decoded.position())
        assertEquals(Stream.PCM_BYTES, decoded.remaining())
        assertArrayEquals(pcm, ByteArray(PCM_SIZE).also { decoded.get(it) })
    }

    @Test fun resamplingPreservesStereoSlopeAcrossPacketAndRateChangesWithoutAllocating() {
        val resampler = MicroResampler()
        val first = packet { (it - 240) * 32 }
        assertSame(first, resampler.process(first, 240))
        var previous = -32
        var scratch: ByteArray? = null
        var samples = 0
        for ((index, frames) in listOf(239, 236, 239, 240).withIndex()) {
            val input = packet { (index * 240 + it) * 32 }
            val pcm = resampler.process(input, frames)
            if (frames == 240) assertSame(input, pcm)
            else if (scratch == null) scratch = pcm else assertSame(scratch, pcm)
            repeat(frames) { i ->
                val left = pcm.sample(i * 4)
                assertEquals(-left, pcm.sample(i * 4 + 2))
                assertTrue(abs(left - previous - 32 * 240.0 / frames) < 3.0)
                previous = left
                samples++
            }
        }
        assertEquals(954, samples)
        assertEquals(959 * 32, previous)
    }

    @Test fun interpolationIncludesThePriorTailAndTrimmingCrossfadesExactly120Samples() {
        val resampler = MicroResampler()
        val positive = packet { 24000 }
        val negative = packet { -24000 }
        resampler.process(positive, 240)
        val transition = resampler.process(negative, 236)
        assertTrue(transition.sample(0) in -23999..-22000)
        assertEquals(-24000, transition.sample(4))
        resampler.process(positive, 0)
        resampler.process(positive, 0)
        val resumed = resampler.process(positive, 240)
        assertEquals(-23600, resumed.sample(0))
        assertEquals(23600, resumed.sample(2))
        assertEquals(0, resumed.sample(59 * 4))
        assertEquals(24000, resumed.sample(119 * 4))
        assertEquals(-24000, resumed.sample(239 * 4 + 2))
        assertSame(positive, resampler.process(positive, 240))
    }

    @Test fun mixerSawtoothDoesNotTriggerCatchupAndOnlyPersistentExcessChangesRate() {
        val control = PlayoutRegulator(false)
        repeat(250) { i ->
            assertEquals(240, control.outputFrames(720L + (i % 8) * 240, 0, i * 5L))
        }
        fun afterWindow(excess: Int): Int {
            val queued = control.targetFrames + excess.toLong()
            repeat(49) { control.outputFrames(queued, 0, 1400) }
            return control.outputFrames(queued, 0, 1400)
        }
        assertEquals(240, afterWindow(480))
        assertEquals(239, afterWindow(481))
        assertEquals(239, afterWindow(1920))
        assertEquals(236, afterWindow(1921))
        assertEquals(236, afterWindow(5760))
        assertEquals(0, afterWindow(5761))
        assertEquals(0, control.outputFrames(960, 0, 1500))
        assertEquals(240, control.outputFrames(720, 0, 1505))
        assertEquals(240, control.outputFrames(8000, 0, 1510))
    }

    @Test fun aStalledHeadCannotSuppressWritesIndefinitely() {
        val regulator = PlayoutRegulator(false)
        repeat(49) { assertEquals(240, regulator.outputFrames(6720, 0, it * 5L)) }
        repeat(25) { assertEquals(0, regulator.outputFrames(6720, 0, 245 + it * 5L)) }
        assertEquals(240, regulator.outputFrames(6720, 0, 370))
    }

    @Test fun halfHourWithSlowReceiverAndBurstyMixerAvoidsHardDrops() {
        val regulator = PlayoutRegulator(false)
        var queued = 720L
        var adjusted = 0
        // Mixer consumes every 40 ms. The receiver clock loses one frame per 9600 (~104 ppm).
        repeat(30 * 60 * 200) { i ->
            val frames = regulator.outputFrames(queued, 0, i * 5L)
            assertTrue(frames == 240 || frames == 239)
            if (frames == 239) adjusted++
            queued += frames
            if (i % 8 == 7) queued -= 8 * 240
            if (i % 40 == 39) queued++
        }
        assertTrue(adjusted > 8000)
        assertTrue(queued in 720L..1250L)
    }

    @Test fun underrunsHaveWarmupCapsAndThirtySecondHysteresisInBothModes() {
        for (stable in listOf(false, true)) {
            val regulator = PlayoutRegulator(stable, 100)
            val base = if (stable) 2400 else 720
            val cap = if (stable) 4800 else 2400
            regulator.outputFrames(0, 4, 599)
            regulator.outputFrames(0, 4, 600)
            assertEquals(base, regulator.targetFrames)
            regulator.outputFrames(0, 5, 601)
            assertEquals(base + 240, regulator.targetFrames)
            repeat(25) { regulator.outputFrames(0, 6 + it, 1000L + it) }
            assertEquals(cap, regulator.targetFrames)
            regulator.outputFrames(0, 30, 31_023)
            assertEquals(cap, regulator.targetFrames)
            regulator.outputFrames(0, 30, 31_024)
            assertEquals(cap - 120, regulator.targetFrames)
            regulator.outputFrames(0, 30, 31_025)
            assertEquals(cap - 120, regulator.targetFrames)
            repeat(25) { regulator.outputFrames(0, 30, 61_024L + 30_000L * it) }
            assertEquals(base, regulator.targetFrames)
        }
    }

    @Test fun actualWritesQueueAndFreshTimestampsRemainConsistentAcrossUnsignedWrap() {
        val meter = PlayoutMeter()
        repeat(8) {
            meter.wrote(Int.MAX_VALUE - 3)
            assertEquals(240L, meter.queued((meter.writtenFrames - 240).toInt(), 0))
        }
        meter.wrote(952)
        meter.wrote(8)
        assertEquals(0x1_0000_0000L + 232, meter.writtenFrames)
        assertEquals(720L, meter.queued(-8, 2))
        assertEquals(192L, meter.queued(40, 0))
        val stamp = (meter.writtenFrames - 9600) and 0xffff_ffffL
        assertEquals(180, meter.outputLatencyMs(stamp, 1_000_000_000, 1_020_000_000))
        assertEquals(-1, meter.outputLatencyMs(stamp, 1_000_000_000, 3_000_000_000))
        assertEquals(-1, meter.outputLatencyMs(stamp, 0, 1))
        assertEquals(-1, meter.outputLatencyMs(stamp, 200, 100))
        assertEquals(-1, meter.outputLatencyMs(meter.writtenFrames, 100, 100))
        assertEquals(-1, meter.outputLatencyMs(meter.writtenFrames - 96048, 100, 100))
        assertEquals(0L, meter.queued(400, 0))
    }

    @Test fun bufferDisplaySmoothsBurstsAndUsesTwentyMsPerOpusPacket() {
        val meter = PlayoutMeter()
        assertEquals(-1, meter.bufferMs)
        assertEquals(1920L, meter.queued(0, 2, 960))
        assertEquals(40, meter.bufferMs)
        meter.queued(0, 0)
        assertTrue(meter.bufferMs in 35..39)
        repeat(200) { meter.queued(0, 1) }
        assertEquals(5, meter.bufferMs)
    }
}
