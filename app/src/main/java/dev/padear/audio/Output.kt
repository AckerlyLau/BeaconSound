package dev.padear.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.nio.ByteBuffer

// Newer device types are constants, only compared with types reported by this OS.
@SuppressLint("InlinedApi")
internal fun AudioManager.outputs() = getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
    it.type in setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_LINE_ANALOG,
    )
}

internal fun AudioDeviceInfo.label() = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "内置扬声器"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB · $productName"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙 · $productName"
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙 LE · $productName"
    else -> productName.toString()
}

internal data class AudioRoute(val id: Int, val type: Int, val name: String, val address: String = "") {
    val bluetooth get() = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }
}

internal fun AudioDeviceInfo.route() = AudioRoute(
    id, type, productName.toString().trim(), if (Build.VERSION.SDK_INT >= 28) address else "",
)

internal fun routeMatches(expected: AudioRoute?, actual: AudioRoute?): Boolean {
    if (expected == null) return true
    if (actual == null) return false
    if (expected.id == actual.id && expected.type == actual.type) return true
    return expected.bluetooth && actual.bluetooth &&
        ((expected.name.isNotBlank() && expected.name == actual.name) ||
            (expected.address.isNotBlank() && expected.address.equals(actual.address, ignoreCase = true)))
}

internal val mediaAttributes by lazy {
    AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
}

internal class PlaybackError(message: String) : Exception(message)

/** Playback reads a single snapshot published by the routing callback. */
internal class Output(
    private val active: () -> Boolean,
    private val gain: () -> Float,
    private val report: (AudioDeviceInfo?, Float) -> Unit,
) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private var decoder: MediaCodec? = null
    private var track: AudioTrack? = null
    private var timestampUs = 0L
    private var lastReport = 0L
    private var expected: AudioRoute? = null
    private data class Routing(val device: AudioDeviceInfo?, val matches: Boolean)
    @Volatile private var routing = Routing(null, false)
    private val listener = AudioRouting.OnRoutingChangedListener { updateRoute(it) }
    private var mismatchSince = 0L
    private var lastGain = -1f

    @Synchronized private fun updateRoute(source: AudioRouting) {
        if (source !== track) return
        val device = source.routedDevice
        routing = Routing(device, routeMatches(expected, device?.route()))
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

    fun start(device: AudioDeviceInfo?, bluetooth: Boolean, stable: Boolean) {
        if (bluetooth) startDecoder()
        val channels = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(Stream.RATE, channels, encoding)
        check(minimum > 0) { "当前设备不支持 48 kHz 立体声播放" }
        val player = AudioTrack.Builder()
            .setAudioAttributes(mediaAttributes)
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(Stream.RATE).setChannelMask(channels).setEncoding(encoding).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minimum, when {
                bluetooth -> 3 * Stream.PCM_BYTES
                stable -> 20 * PCM_SIZE
                else -> 4 * PCM_SIZE
            }))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = player
        if (device != null && !player.setPreferredDevice(device)) {
            throw PlaybackError("无法选择播放设备，请切换为跟随系统")
        }
        if (Build.VERSION.SDK_INT >= 31 && !bluetooth) {
            player.setStartThresholdInFrames(minOf(player.bufferSizeInFrames, if (stable) 2880 else 720))
        }
        expected = device?.route()
        // Do not send audible PCM to the speaker while a preferred headset is being routed.
        player.setVolume(if (device == null) gain() else 0f)
        player.play()
        player.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
        updateRoute(player)
    }

    fun play(packet: ByteArray) {
        val codec = decoder ?: return write(ByteBuffer.wrap(packet))
        val started = SystemClock.elapsedRealtime()
        while (active()) {
            val index = codec.dequeueInputBuffer(5_000)
            if (index >= 0) {
                checkNotNull(codec.getInputBuffer(index)).apply { clear(); put(packet) }
                codec.queueInputBuffer(index, 0, packet.size, timestampUs, 0)
                timestampUs += Stream.FRAME_US
                drain(codec, 5_000)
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
                            write(pcm)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    wait = 0
                }
            }
        }
    }

    private fun write(pcm: ByteBuffer) {
        val player = checkNotNull(track)
        val now = SystemClock.elapsedRealtime()
        val route = routing
        val wrongRoute = !route.matches
        if (wrongRoute) {
            if (mismatchSince == 0L) mismatchSince = now
            if (now - mismatchSince >= 2500) throw PlaybackError("系统未切换到指定设备，请检查媒体输出")
        } else mismatchSince = 0L
        val currentGain = if (wrongRoute) 0f else gain()
        if (lastGain != currentGain) {
            player.setVolume(currentGain)
            lastGain = currentGain
        }
        if (now - lastReport >= 50) {
            report(route.device, Stream.peak(pcm) * currentGain)
            lastReport = now
        }
        while (pcm.hasRemaining() && active()) {
            val written = player.write(pcm, pcm.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0) { "播放设备写入失败 ($written)" }
            if (written == 0) {
                check(SystemClock.elapsedRealtime() - now < 2000) { "播放设备无响应" }
                SystemClock.sleep(2)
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
