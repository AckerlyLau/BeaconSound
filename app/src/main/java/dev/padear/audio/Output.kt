package dev.padear.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.nio.ByteBuffer

internal fun AudioDeviceInfo.label() = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "内置扬声器"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB · $productName"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙 · $productName"
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙 LE · $productName"
    else -> productName.toString()
}

internal fun audioAttributes(stable: Boolean): AudioAttributes = AudioAttributes.Builder().apply {
    setUsage(if (stable) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_GAME)
    setContentType(if (stable) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_UNKNOWN)
    if (!stable && Build.VERSION.SDK_INT >= 32)
        setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
}.build()

/** The system owns media routing. Route notifications only update the display. */
internal class Output(
    private val active: () -> Boolean,
    private val gain: () -> Float,
    private val onRoute: (String) -> Unit,
    private val onPeak: (Float) -> Unit,
    private val onLatency: (Int, Int) -> Unit = { _, _ -> },
) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private var decoder: MediaCodec? = null
    private var track: AudioTrack? = null
    private var timestampUs = 0L
    private var lastReport = 0L
    private var lastLatency = 0L
    private val stamp = AudioTimestamp()
    private val meter = PlayoutMeter()
    private val resampler = MicroResampler()
    private val stage = GainStage()
    private lateinit var regulator: PlayoutRegulator
    private val listener = AudioRouting.OnRoutingChangedListener { updateRoute(it) }
    private var lastGain = -1f

    @Synchronized private fun updateRoute(source: AudioRouting) {
        if (source === track) onRoute(source.routedDevice?.label().orEmpty())
    }

    private fun startDecoder() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Stream.RATE, 2).apply {
            setByteBuffer("csd-0", Stream.opusHeader())
            setByteBuffer("csd-1", Stream.nanos(0))
            setByteBuffer("csd-2", Stream.nanos(80_000_000))
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        decoder = codec
        codec.configure(format, null, null, 0)
        codec.start()
    }

    fun start(bluetooth: Boolean, stable: Boolean) {
        if (bluetooth) startDecoder()
        val channels = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(Stream.RATE, channels, encoding)
        check(minimum > 0) { "当前设备不支持 48 kHz 立体声播放" }
        val player = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes(stable))
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(Stream.RATE).setChannelMask(channels).setEncoding(encoding).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minimum, when {
                bluetooth -> 3 * Stream.PCM_BYTES
                // Leave room for underrun recovery. Limit the effective size below.
                stable -> (4800 + 960) * 4
                else -> (2400 + 960) * 4
            }))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = player
        if (!bluetooth) {
            val capacity = player.bufferCapacityInFrames
            val desired = if (stable) capacity.coerceIn(3840, 5760) else capacity.coerceIn(1440, 2400)
            player.setBufferSizeInFrames(desired)
            if (Build.VERSION.SDK_INT >= 31)
                player.setStartThresholdInFrames(minOf(player.bufferSizeInFrames, if (stable) 2400 else 480))
        }
        lastGain = gain().coerceAtMost(1f)
        player.setVolume(lastGain)
        player.play()
        lastLatency = SystemClock.elapsedRealtime()
        if (!bluetooth) regulator = PlayoutRegulator(stable, lastLatency)
        player.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
        updateRoute(player)
    }

    fun play(packet: ByteArray, queuePackets: Int = 0) {
        val player = checkNotNull(track)
        val codec = decoder
        val started = SystemClock.elapsedRealtime()
        if (codec == null) {
            val queued = meter.queued(player.playbackHeadPosition, queuePackets)
            val previous = regulator.targetFrames
            val frames = regulator.outputFrames(queued, player.underrunCount, started)
            if (regulator.targetFrames > previous) {
                val needed = regulator.targetFrames + 960
                if (player.bufferSizeInFrames < needed) player.setBufferSizeInFrames(needed)
            }
            val pcm = resampler.process(packet, frames)
            if (frames > 0) {
                val level = gain()
                writePcm(player, stage.process(pcm, frames * 4, level), frames * 4, level)
            }
            reportLatency(player, started)
            return
        }
        meter.queued(player.playbackHeadPosition, queuePackets, Stream.PCM_BYTES / 4)
        while (active()) {
            val index = codec.dequeueInputBuffer(5_000)
            if (index >= 0) {
                checkNotNull(codec.getInputBuffer(index)).apply { clear(); put(packet) }
                codec.queueInputBuffer(index, 0, packet.size, timestampUs, 0)
                timestampUs += Stream.FRAME_US
                drain(codec, 5_000)
                reportLatency(player, started)
                return
            }
            drain(codec, 0)
            check(SystemClock.elapsedRealtime() - started < 2000) { "解码器无响应" }
        }
    }

    private fun drain(codec: MediaCodec, firstWaitUs: Long) {
        var wait = firstWaitUs
        while (active()) {
            val index = codec.dequeueOutputBuffer(info, wait)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == Stream.RATE &&
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2 &&
                        (!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                    ) { "设备返回了不兼容的音频格式" }
                }
                index < 0 -> return
                else -> {
                    try {
                        if (info.size > 0) {
                            val pcm = checkNotNull(codec.getOutputBuffer(index))
                            pcm.position(info.offset)
                            pcm.limit(info.offset + info.size)
                            val player = checkNotNull(track)
                            val level = gain()
                            val boosted = stage.process(pcm, level)
                            if (boosted != null) writePcm(player, boosted, info.size, level)
                            else write(player, info.size, level, { Stream.peak(pcm) }) { _, size ->
                                player.write(pcm, size, AudioTrack.WRITE_NON_BLOCKING)
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    wait = 0
                }
            }
        }
    }

    private fun reportLatency(player: AudioTrack, now: Long) {
        if (now - lastLatency < 500) return
        lastLatency = now
        val available = try { player.getTimestamp(stamp) } catch (_: IllegalStateException) { false }
        val output = if (available) meter.outputLatencyMs(stamp.framePosition, stamp.nanoTime, System.nanoTime()) else -1
        onLatency(meter.bufferMs, output)
    }

    private fun writePcm(player: AudioTrack, pcm: ByteArray, bytes: Int, level: Float) {
        write(player, bytes, level, { Stream.peak(pcm, bytes) }) { offset, size ->
            player.write(pcm, offset, size, AudioTrack.WRITE_NON_BLOCKING)
        }
    }

    private inline fun write(
        player: AudioTrack, bytes: Int, level: Float, peak: () -> Float, transfer: (Int, Int) -> Int,
    ) {
        val now = SystemClock.elapsedRealtime()
        val currentGain = level.coerceAtMost(1f)
        if (lastGain != currentGain) {
            player.setVolume(currentGain)
            lastGain = currentGain
        }
        if (now - lastReport >= 50) {
            onPeak((peak() * currentGain).coerceIn(0f, 1f))
            lastReport = now
        }
        var offset = 0
        while (offset < bytes && active()) {
            val written = transfer(offset, bytes - offset)
            check(written >= 0) { "播放设备写入失败 ($written)" }
            if (written == 0) {
                check(SystemClock.elapsedRealtime() - now < 2000) { "播放设备无响应" }
                SystemClock.sleep(2)
            } else {
                offset += written
                meter.wrote(written)
            }
        }
    }

    @Synchronized override fun close() {
        track?.removeOnRoutingChangedListener(listener)
        track?.release()
        track = null
        decoder?.release()
    }
}
