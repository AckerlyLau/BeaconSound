package dev.padear.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Phase { IDLE, STARTING, WAITING, PLAYING }
internal data class Status(
    val phase: Phase = Phase.IDLE,
    val message: String = "",
    val address: String = "",
    val code: String = "",
    val peer: String = "",
    val playingOn: String = "",
    val bluetooth: Boolean = false,
    val stable: Boolean = false,
    val deviceId: Int = 0,
    val paused: Boolean = false,
) {
    val running get() = phase != Phase.IDLE
}

class ReceiverService : Service() {
    companion object {
        const val STOP = "dev.padear.audio.STOP"
        const val DEVICE = "device"
        const val COMPUTER = "computer"
        const val STABLE = "stable"
        private const val CHANNEL = "audio"
        private const val NOTICE = 1
        private val state = MutableStateFlow(Status())
        internal val status = state.asStateFlow()
        internal val volume = MutableStateFlow(0.75f)
        private val levels = MutableStateFlow(List(40) { 0f })
        internal val history = levels.asStateFlow()
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    internal var localAddress = { getSystemService(ConnectivityManager::class.java)!!.lanAddress() }
    private var media: MediaSession? = null
    private var current: Session? = null
    private var routedId = 0
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (current != null) finish("耳机已断开，已停止接收")
        }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val session = current ?: return
            val status = state.value
            val lost = removed.firstOrNull { device ->
                if (status.deviceId != 0 || routedId != 0) {
                    device.id != 0 && (device.id == status.deviceId || device.id == routedId)
                } else {
                    // Before the first stream, a system-selected headset has no routed ID yet.
                    device.isSink && (device.route().bluetooth || device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || device.type == AudioDeviceInfo.TYPE_USB_HEADSET)
                }
            }?.route() ?: return
            if (lost.bluetooth) {
                fun switchedProfile(): Boolean {
                    val alternate = audio.outputs().firstOrNull { routeMatches(lost, it.route()) } ?: return false
                    routedId = alternate.id
                    return true
                }
                if (switchedProfile()) return
                // Output mutes during a profile switch. Recheck even if the sender stops meanwhile.
                if (status.phase == Phase.PLAYING && status.deviceId != 0) {
                    main.postDelayed({
                        if (current === session && !switchedProfile()) finish("选定的播放设备已断开")
                    }, 2500)
                    return
                }
            }
            finish("选定的播放设备已断开")
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "音频接收", NotificationManager.IMPORTANCE_LOW)
        )
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisy, filter)
        audio.registerAudioDeviceCallback(devices, main)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) {
            finish("")
        } else if (current == null) {
            val computer = intent.getStringExtra(COMPUTER)
            val config = Status(
                phase = Phase.STARTING, bluetooth = computer != null,
                stable = intent.getBooleanExtra(STABLE, false),
                deviceId = intent.getIntExtra(DEVICE, 0),
            )
            state.value = config
            try {
                val player = MediaSession(this, "PadEar")
                media = player
                player.setCallback(object : MediaSession.Callback() {
                    override fun onStop() { if (media === player) finish("") }
                    override fun onPause() = onStop()
                }, main)
                updateMedia("正在准备接收")
                player.isActive = true
                val notice = notification("正在准备接收")
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else startForeground(NOTICE, notice)
                val session = Session(config, computer)
                current = session
                thread(name = "PadEar receiver") { session.run() }
            } catch (e: Exception) {
                Log.e("PadEar", "Unable to start", e)
                finish("无法启动接收，请在前台打开应用后重试")
            }
        }
        return if (current != null) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    private fun updateMedia(text: String) {
        val player = media ?: return
        val status = state.value
        val playback = when {
            status.phase != Phase.PLAYING -> PlaybackState.STATE_BUFFERING
            status.paused -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_PLAYING
        }
        player.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE)
            .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (playback == PlaybackState.STATE_PLAYING) 1f else 0f)
            .build())
        player.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "声桥 PadEar")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, "声桥 PadEar")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, text)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, text)
            .build())
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val activity = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(this, 0, activity, flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(STOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle("声桥 PadEar")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                "停止接收", stop).build())
            .setStyle(Notification.MediaStyle().setMediaSession(checkNotNull(media).sessionToken)
                .setShowActionsInCompactView(0))
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun updateNotice(text: String) {
        try {
            updateMedia(text)
            notifications.notify(NOTICE, notification(text))
        } catch (e: RuntimeException) {
            Log.w("PadEar", "Notification update failed", e)
        }
    }

    private fun releaseMedia() {
        val player = media ?: return
        media = null
        player.isActive = false
        player.release()
    }

    private fun finish(message: String) {
        current?.close()
        current = null
        releaseMedia()
        routedId = 0
        state.value = Status(message = message)
        levels.value = List(40) { 0f }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(noisy)
        audio.unregisterAudioDeviceCallback(devices)
        if (current != null) finish("") else releaseMedia()
        super.onDestroy()
    }

    private inner class Session(val config: Status, val computer: String?) : Closeable {
        private val closed = AtomicBoolean(false)
        private val sockets = mutableListOf<Closeable>()
        private val packets = LivePackets(config.bluetooth, config.stable)
        private var playback: Playback? = null
        private var preferred: AudioRoute? = null

        private fun post(action: () -> Unit) {
            main.post { if (current === this) action() }
        }

        @Synchronized private fun <T : Closeable> own(socket: T): T {
            if (closed.get()) {
                socket.close()
                throw IOException("已停止")
            }
            sockets += socket
            return socket
        }

        private fun closeSocket(socket: Closeable) {
            try { socket.close() } catch (e: IOException) { Log.d("PadEar", "Socket closed", e) }
        }

        @Synchronized override fun close() {
            if (!closed.compareAndSet(false, true)) return
            sockets.forEach(::closeSocket)
        }

        @SuppressLint("WakelockTimeout") // A session can last hours. Closing its sockets unblocks both receive loops.
        fun run() {
            var result = "电脑已停止发送"
            try {
                val wake = getSystemService(PowerManager::class.java)!!
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PadEar:audio")
                wake.acquire()
                try {
                    if (config.deviceId != 0) {
                        preferred = checkNotNull(audio.outputs().find { it.id == config.deviceId }) {
                            "指定的播放设备已断开"
                        }.route()
                    }
                    if (computer == null) network() else bluetooth(computer)
                } finally {
                    wake.release()
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    Log.w("PadEar", "Receiver stopped", e)
                    result = when (e) {
                        is IllegalStateException -> e.message ?: "无法启动接收"
                        is SecurityException -> "缺少权限，请检查附近设备权限"
                        is java.net.BindException -> "端口被占用，请稍后重试"
                        else -> "连接已断开，请重新开始接收"
                    }
                }
            } finally {
                close()
                post { finish(result) }
            }
        }

        private fun waiting(ready: Status, reconnect: Boolean) = post {
            val message = if (reconnect) "电脑已断开，等待重新连接" else ""
            state.value = ready.copy(message = message)
            levels.value = List(40) { 0f }
            updateNotice(when {
                reconnect -> message
                ready.bluetooth -> "等待 ${ready.peer} 通过蓝牙连接"
                else -> "等待局域网连接 · ${ready.address}"
            })
        }

        @Suppress("DEPRECATION")
        private fun network() {
            val ip = checkNotNull(localAddress()) { "请连接同一 Wi-Fi、有线局域网或开启热点" }
            val lan = own(Lan(ip))
            val ready = config.copy(phase = Phase.WAITING, address = ip.hostAddress!!, code = lan.code)
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            val lock = wifi?.createWifiLock(mode, "PadEar:stream")
            try {
                try { lock?.acquire() } catch (e: RuntimeException) {
                    Log.w("PadEar", "Wi-Fi lock unavailable", e)
                }
                waiting(ready, false)
                while (!closed.get()) {
                    try {
                        lan.listen(::play, packets::add)
                    } finally {
                        stopStream()
                    }
                    if (closed.get()) break
                    lan.reset()
                    waiting(ready, true)
                }
            } finally {
                if (lock?.isHeld == true) lock.release()
            }
        }

        @SuppressLint("MissingPermission")
        private fun bluetooth(address: String) {
            check(Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            ) { "请允许访问附近设备" }
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            check(adapter?.isEnabled == true) { "请打开蓝牙" }
            val remote = adapter.getRemoteDevice(address)
            check(remote.bondState == BluetoothDevice.BOND_BONDED) { "请先与电脑配对" }
            val name = remote.name ?: address
            val server = own(adapter.listenUsingRfcommWithServiceRecord("PadEar", Stream.serviceId))
            val ready = config.copy(phase = Phase.WAITING, peer = name, address = adapter.name.orEmpty())
            waiting(ready, false)
            while (!closed.get()) {
                val client = own(server.accept())
                try {
                    if (client.remoteDevice != remote) continue
                    val input = DataInputStream(BufferedInputStream(client.inputStream))
                    val timeout = Runnable { closeSocket(client) }
                    main.postDelayed(timeout, 6000)
                    try {
                        Stream.readHello(input)
                    } finally {
                        main.removeCallbacks(timeout)
                    }
                    play(name)
                    client.outputStream.write(Stream.ready)
                    while (!closed.get()) packets.add(Stream.readPacket(input))
                } catch (_: IOException) {
                    // Only the accepted connection ended. The RFCOMM server remains open.
                } finally {
                    synchronized(this) { sockets.remove(client) }
                    closeSocket(client)
                    stopStream()
                }
                if (!closed.get()) waiting(ready, true)
            }
        }

        private fun play(name: String) {
            val stream = Playback(name)
            playback = stream
            stream.start()
        }

        private fun stopStream() {
            playback?.stop()
            playback = null
            packets.clear()
        }

        private inner class Playback(val name: String) {
            @Volatile private var streamActive = true
            @Volatile private var duck = 1f
            private var worker: Thread? = null
            private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(mediaAttributes)
                .setOnAudioFocusChangeListener(::focusChanged, main).build()

            private fun active() = streamActive && !closed.get()

            private fun focusChanged(change: Int) {
                if (current !== this@Session || !active()) return
                duck = when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> return finish("其他应用正在播放，接收已停止")
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> 0f
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 0.2f
                    AudioManager.AUDIOFOCUS_GAIN -> 1f
                    else -> return
                }
                if (state.value.phase == Phase.PLAYING && state.value.paused != (duck == 0f)) showPlaying()
            }

            private fun showPlaying() {
                state.value = state.value.copy(phase = Phase.PLAYING, peer = name, paused = duck == 0f, message = "")
                updateNotice(if (duck == 0f) "暂时静音 · $name" else "正在接收 · $name")
            }

            fun start() {
                check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    "未获得音频焦点，请结束通话后重试"
                }
                worker = thread(name = "PadEar output") {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                        val device = preferred?.let { target ->
                            val outputs = audio.outputs()
                            outputs.find { it.id == target.id && it.type == target.type }
                                ?: outputs.find { routeMatches(target, it.route()) }
                                ?: throw PlaybackError("指定的播放设备已断开")
                        }
                        Output(::active, { volume.value * duck }, ::report).use { output ->
                            output.start(device, config.bluetooth, config.stable)
                            post { if (active()) showPlaying() }
                            while (active()) packets.next()?.let(output::play)
                        }
                    } catch (e: Exception) {
                        Log.w("PadEar", "Playback failed", e)
                        val hint = (e as? PlaybackError)?.message
                        post { finish(hint ?: "播放失败，请检查耳机连接和系统媒体输出") }
                        this@Session.close()
                    } finally {
                        audio.abandonAudioFocusRequest(focus)
                    }
                }
            }

            private fun report(routed: AudioDeviceInfo?, peak: Float) {
                val label = routed?.label().orEmpty()
                post {
                    if (!active()) return@post
                    routedId = routed?.id ?: 0
                    if (state.value.playingOn != label) state.value = state.value.copy(playingOn = label)
                    levels.value = levels.value.drop(1) + peak
                }
            }

            fun stop() {
                streamActive = false
                worker?.join()
            }
        }
    }
}
