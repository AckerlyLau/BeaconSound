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
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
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
    private var current: Session? = null
    private var routedId = 0
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (state.value.phase == Phase.PLAYING) finish("耳机已断开，已停止播放")
        }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val status = state.value
            val lost = removed.firstOrNull {
                it.id != 0 && (it.id == status.deviceId || it.id == routedId)
            }?.route() ?: return
            if (status.phase == Phase.PLAYING && lost.bluetooth) {
                // A profile switch can remove the old port before the new one appears.
                // Output mutes a mismatched explicit route and enforces its own timeout.
                if (status.deviceId != 0 || audio.outputs().any { routeMatches(lost, it.route()) }) return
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
        return START_NOT_STICKY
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
            .addAction(Notification.Action.Builder(null, "停止接收", stop).build())
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun updateNotice(text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            notifications.notify(NOTICE, notification(text))
        } catch (e: RuntimeException) {
            Log.w("PadEar", "Notification update failed", e)
        }
    }

    private fun finish(message: String) {
        current?.close()
        current = null
        routedId = 0
        state.value = Status(message = message)
        levels.value = List(40) { 0f }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(noisy)
        audio.unregisterAudioDeviceCallback(devices)
        if (current != null) finish("")
        super.onDestroy()
    }

    private inner class Session(val config: Status, val computer: String?) : Closeable {
        private val closed = AtomicBoolean(false)
        private val sockets = mutableListOf<Closeable>()
        private val packets = LivePackets(config.bluetooth, config.stable)
        private var worker: Thread? = null
        @Volatile private var duck = 1f
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttributes)
            .setOnAudioFocusChangeListener({ change ->
                if (current === this) {
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS -> finish("其他应用正在播放，接收已停止")
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> duck = 0f
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck = 0.2f
                        AudioManager.AUDIOFOCUS_GAIN -> duck = 1f
                    }
                    if (current === this) state.value = state.value.copy(paused = duck == 0f)
                }
            }, main).build()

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
                worker?.join(1500)
                post { finish(result) }
            }
        }

        @Suppress("DEPRECATION")
        private fun network() {
            val ip = checkNotNull(getSystemService(ConnectivityManager::class.java)!!.lanAddress()) {
                "请连接同一 Wi-Fi、有线局域网或开启热点"
            }
            val lan = own(Lan(ip))
            post {
                state.value = config.copy(phase = Phase.WAITING, address = ip.hostAddress!!, code = lan.code)
                updateNotice("等待局域网连接 · ${ip.hostAddress}")
            }
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            val lock = wifi?.createWifiLock(mode, "PadEar:stream")
            try {
                lan.listen(onConnect = {
                    try { lock?.acquire() } catch (e: RuntimeException) {
                        Log.w("PadEar", "Wi-Fi lock unavailable", e)
                    }
                    play(it)
                }, onFrame = packets::add)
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
            post {
                state.value = config.copy(phase = Phase.WAITING, peer = name, address = adapter.name.orEmpty())
                updateNotice("等待 $name 通过蓝牙连接")
            }
            while (!closed.get()) {
                val client = server.accept()
                if (client.remoteDevice != remote) {
                    client.close()
                    continue
                }
                own(client)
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
                return
            }
        }

        private fun play(name: String) {
            check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                "未获得音频焦点，请结束通话后重试"
            }
            worker = thread(name = "PadEar output") {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    val device = if (config.deviceId == 0) null else checkNotNull(
                        audio.outputs().firstOrNull { it.id == config.deviceId }
                    ) { "指定的播放设备已断开" }
                    Output(
                        active = { !closed.get() },
                        gain = { volume.value * duck },
                        report = { routed, peak ->
                            val label = routed?.label().orEmpty()
                            post {
                                routedId = routed?.id ?: 0
                                if (state.value.playingOn != label) state.value = state.value.copy(playingOn = label)
                                levels.value = levels.value.drop(1) + peak
                            }
                        },
                    ).use { output ->
                        output.start(device, config.bluetooth, config.stable)
                        post {
                            state.value = state.value.copy(phase = Phase.PLAYING, peer = name, paused = duck == 0f)
                            updateNotice("正在接收 · $name")
                        }
                        while (!closed.get()) packets.next()?.let(output::play)
                    }
                } catch (e: Exception) {
                    Log.w("PadEar", "Playback failed", e)
                    val hint = (e as? PlaybackError)?.message
                    post { finish(hint ?: "播放失败，请检查耳机连接和系统媒体输出") }
                } finally {
                    audio.abandonAudioFocusRequest(focus)
                }
            }
        }
    }
}
