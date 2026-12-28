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
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Phase { IDLE, STARTING, WAITING, STANDBY, PLAYING }
internal data class Status(
    val phase: Phase = Phase.IDLE,
    val message: String = "",
    val address: String = "",
    val code: String = "",
    val peer: String = "",
    val playingOn: String = "",
    val bufferMs: Int = -1,
    val outputLatencyMs: Int = -1,
    val bluetooth: Boolean = false,
    val stable: Boolean = false,
    val paused: Boolean = false,
    val yielded: Boolean = false,
    val request: PairRequest? = null,
) {
    val running get() = phase != Phase.IDLE
}

class ReceiverService : Service() {
    companion object {
        const val STOP = "dev.padear.audio.STOP"
        const val RESUME = "dev.padear.audio.RESUME"
        const val RESET = "dev.padear.audio.RESET"
        const val OVERLAY = "dev.padear.audio.OVERLAY"
        const val MIX_AUDIO = "dev.padear.audio.MIX_AUDIO"
        const val TEMP_CODE = "temporary_code"
        const val COMPUTER = "computer"
        const val STABLE = "stable"
        private const val CHANNEL = "audio"
        private const val NOTICE = 1
        private const val PAIR_CHANNEL = "pairing"
        private const val PAIR_NOTICE = 2
        @Volatile internal var appVisible = false
        private val state = MutableStateFlow(Status())
        internal val status = state.asStateFlow()
        internal val volume = MutableStateFlow(1f)
        private val levels = MutableStateFlow(List(40) { 0f })
        internal val history = levels.asStateFlow()
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    private val prefs by lazy { Prefs(this) }
    private val overlay by lazy { KeepAliveOverlay(this) }
    internal var localAddress = { getSystemService(ConnectivityManager::class.java)!!.lanAddress() }
    internal var openLan = { code: String -> Lan(code = code) }
    private var media: MediaSession? = null
    private var current: Session? = null

    override fun onCreate() {
        super.onCreate()
        volume.value = prefs.volume
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "音频接收", NotificationManager.IMPORTANCE_LOW)
        )
        notifications.createNotificationChannel(
            NotificationChannel(PAIR_CHANNEL, "电脑配对请求", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action in listOf(RESUME, RESET, OVERLAY, MIX_AUDIO)) {
            val session = current ?: run { stopSelf(startId); return START_NOT_STICKY }
            when (intent?.action) {
                RESUME -> session.yieldOutput(Pause.NONE)
                RESET -> session.resetCode()
                OVERLAY -> overlay.update(prefs.overlay)
                MIX_AUDIO -> session.updateMix()
            }
            return START_NOT_STICKY
        }
        if (intent == null || intent.action == STOP) {
            finish("")
        } else if (current == null) {
            prefs.detectInterrupted(false)
            prefs.started()
            val computer = intent.getStringExtra(COMPUTER)
            val config = Status(
                phase = Phase.STARTING, bluetooth = computer != null,
                stable = intent.getBooleanExtra(STABLE, false),
            )
            state.value = config
            try {
                val player = MediaSession(this, "PadEar")
                media = player
                player.setCallback(object : MediaSession.Callback() {
                    override fun onStop() { if (media === player) finish("") }
                    override fun onPause() { if (media === player) current?.yieldOutput(Pause.USER) }
                    override fun onPlay() { if (media === player) current?.yieldOutput(Pause.NONE) }
                }, main)
                updateMedia("正在准备接收")
                player.isActive = true
                val notice = notification("正在准备接收")
                if (Build.VERSION.SDK_INT >= 29) {
                    var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    if (Build.VERSION.SDK_INT >= 34) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    startForeground(NOTICE, notice, types)
                } else startForeground(NOTICE, notice)
                overlay.update(prefs.overlay)
                val code = when {
                    flags and START_FLAG_REDELIVERY != 0 -> prefs.pairingCode()
                    else -> intent.getStringExtra(TEMP_CODE) ?: prefs.pairingCode()
                }
                val session = Session(config, computer, code)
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
            status.phase == Phase.STANDBY || status.paused -> PlaybackState.STATE_PAUSED
            status.phase != Phase.PLAYING -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PLAYING
        }
        player.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY)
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

    private fun openApp(): PendingIntent {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val activity = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(this, 0, activity, flags)
    }

    private fun pairingNotice(request: PairRequest?) {
        try {
            if (request == null) notifications.cancel(PAIR_NOTICE)
            else if (!appVisible) notifications.notify(PAIR_NOTICE, Notification.Builder(this, PAIR_CHANNEL)
                .setSmallIcon(R.drawable.ic_wave)
                .setContentTitle("声桥 PadEar · 配对请求")
                .setContentText(request.name + " 请求连接，点此核对并确认")
                .setContentIntent(openApp())
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true).setTimeoutAfter(45_000).build())
        } catch (e: RuntimeException) {
            Log.w("PadEar", "Pairing notification unavailable", e)
        }
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(STOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle("声桥 PadEar")
            .setContentText(text)
            .setContentIntent(openApp())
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
        pairingNotice(null)
        overlay.remove()
        prefs.stopped(message.ifEmpty { "已停止接收" })
        releaseMedia()
        state.value = Status(message = message)
        levels.value = List(40) { 0f }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (current != null) finish("系统已结束接收，请检查后台保活设置") else releaseMedia()
        super.onDestroy()
    }

    private enum class Pause { NONE, USER, FOCUS }

    private inner class Session(@Volatile var config: Status, val computer: String?, @Volatile var code: String) : Closeable {
        private val closed = AtomicBoolean(false)
        private val sockets = mutableListOf<Closeable>()
        @Volatile private var packets = LivePackets(config.bluetooth, config.stable)
        @Volatile private var playback: Playback? = null
        @Volatile private var listener: Lan? = null
        @Volatile private var pause = Pause.NONE
        private val yielded get() = pause != Pause.NONE
        private val focusLock = Any()
        private var mixAudio = prefs.mixAudio
        @Volatile private var retryOutputAt = 0L
        private var peer = ""

        private fun post(action: () -> Unit) {
            main.post { if (current === this) action() }
        }

        @Synchronized fun resetCode() {
            if (config.bluetooth || state.value.phase != Phase.WAITING) return
            code = prefs.resetCode()
            pairingNotice(null)
            state.value = state.value.copy(code = code, request = null, message = "配对码已重置，请在电脑端重新配对")
            listener?.close()
        }

        // A late approval must never write an old pairing code back after reset or stop.
        @Synchronized private fun rememberPairing(approved: String) {
            if (!closed.get() && approved == code) prefs.remember(approved)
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
                        is SecurityException -> if (computer == null) "请允许声桥访问本地网络" else "请允许访问附近设备"
                        else -> "连接已断开，请重新开始接收"
                    }
                }
            } finally {
                close()
                post { finish(result) }
            }
        }

        private fun currentIp() = try { localAddress()?.hostAddress.orEmpty() }
            catch (_: IOException) { "" }
            catch (_: SecurityException) { "" }

        private fun waiting(ready: Status, reconnect: Boolean) = post {
            if (!ready.bluetooth && ready.code != code) return@post
            val message = if (reconnect) "电脑已断开，等待重新连接" else ""
            if (reconnect) prefs.record("电脑已断开或连接超时")
            state.value = ready.copy(message = message,
                address = if (ready.bluetooth) ready.address else currentIp())
            levels.value = List(40) { 0f }
            waitingNotice()
        }

        private fun waitingNotice() {
            val ready = state.value
            updateNotice(when {
                ready.bluetooth -> "等待 " + ready.peer + " 通过蓝牙连接"
                ready.address.isBlank() -> "等待 Wi-Fi、有线局域网或热点"
                ready.message.isNotEmpty() -> ready.message
                else -> "等待局域网连接 · " + ready.address
            })
        }

        private val networkChanges = object : ConnectivityManager.NetworkCallback() {
            private fun refresh() = post {
                val ip = currentIp()
                if (ip != state.value.address) {
                    state.value = state.value.copy(address = ip)
                    if (state.value.phase == Phase.WAITING) waitingNotice()
                }
            }
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
        }

        @Suppress("DEPRECATION")
        private fun network(upgraded: Lan? = null) {
            var handoff = upgraded
            val cm = getSystemService(ConnectivityManager::class.java)!!
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            val lock = wifi?.createWifiLock(mode, "PadEar:stream")
            val multicast = wifi?.createMulticastLock("PadEar:discovery")
            try {
                try { lock?.acquire() } catch (e: RuntimeException) {
                    Log.w("PadEar", "Wi-Fi lock unavailable", e)
                }
                try { multicast?.acquire() } catch (e: RuntimeException) {
                    Log.w("PadEar", "Multicast lock unavailable", e)
                }
                try { cm.registerNetworkCallback(request, networkChanges, main) }
                catch (e: RuntimeException) { Log.w("PadEar", "Address updates unavailable", e) }
                while (!closed.get()) {
                    val pairing = code
                    try {
                        val first = handoff
                        handoff = null
                        listen(pairing, first)
                    } catch (e: IOException) {
                        if (closed.get()) break
                        if (pairing != code) continue
                        post {
                            prefs.record("局域网暂时不可用，正在重新监听")
                            state.value = config.copy(phase = Phase.WAITING, code = code,
                                address = currentIp(), message = "网络波动，正在重新监听")
                            levels.value = List(40) { 0f }
                            waitingNotice()
                        }
                        Thread.sleep(750)
                    }
                }
            } finally {
                if (multicast?.isHeld == true) multicast.release()
                if (lock?.isHeld == true) lock.release()
                try { cm.unregisterNetworkCallback(networkChanges) }
                catch (_: IllegalArgumentException) { /* Registration failed or was already removed. */ }
            }
        }

        private fun listen(pairing: String, upgraded: Lan?) {
            val lan = upgraded ?: own(openLan(pairing))
            val requests = LanPairing(Build.MODEL, ::rememberPairing, prompt = { request ->
                post {
                    if (code == pairing && state.value.phase == Phase.WAITING) {
                        state.value = state.value.copy(request = request)
                        pairingNotice(request)
                    }
                }
            })
            listener = lan
            try {
                val ready = config.copy(phase = Phase.WAITING, code = pairing)
                var reconnect = false
                while (!closed.get() && pairing == code) {
                    if (upgraded == null || reconnect) waiting(ready, reconnect)
                    try {
                        lan.listen({ name -> if (pairing == code) connected(name) },
                            { frame -> if (pairing == code) audioFrame(frame) }, ::idle, requests, config.stable)
                    } finally {
                        stopStream()
                    }
                    if (closed.get() || pairing != code) break
                    lan.reset()
                    reconnect = true
                }
            } finally {
                listener = null
                synchronized(this) { sockets.remove(lan) }
                lan.close()
            }
        }

        // Only advertise credentials on the selected, bonded RFCOMM connection. Accept PLAY
        // concurrently, but do not start playback until Windows commits the handoff with W.
        private fun negotiate(input: DataInputStream, output: OutputStream, timeout: Runnable): Lan? {
            val allowed = Build.VERSION.SDK_INT < 37 ||
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
            val ip = if (allowed) currentIp() else ""
            val lan = try { if (ip.isEmpty()) null else own(openLan(code)) }
                catch (_: IOException) { null }
                catch (_: SecurityException) { null }
            var committed = false
            try {
                val probe = lan?.let {
                    FutureTask { it.accept() }.also { task ->
                        thread(name = "PadEar LAN probe", isDaemon = true) { task.run() }
                    }
                }
                output.write(if (lan == null) Stream.offer() else Stream.offer(ip, lan.localPort, code))
                main.postDelayed(timeout, 5000)
                if (!Stream.chooseWifi(input)) return null
                if (probe == null) throw IOException("LAN not offered")
                try { probe.get(500, TimeUnit.MILLISECONDS) }
                catch (e: ExecutionException) { throw IOException(e) }
                catch (e: TimeoutException) { throw IOException(e) }
                committed = true
                return lan
            } finally {
                main.removeCallbacks(timeout)
                if (!committed && lan != null) {
                    synchronized(this) { sockets.remove(lan) }
                    lan.close()
                }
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
                var upgraded: Lan? = null
                try {
                    if (client.remoteDevice != remote || remote.bondState != BluetoothDevice.BOND_BONDED) continue
                    val input = DataInputStream(BufferedInputStream(client.inputStream))
                    val timeout = Runnable { closeSocket(client) }
                    main.postDelayed(timeout, 6000)
                    val smart = try { Stream.readHello(input) } finally { main.removeCallbacks(timeout) }
                    if (smart) upgraded = negotiate(input, client.outputStream, timeout)
                    if (upgraded == null) {
                        if (!smart) client.outputStream.write(Stream.ready)
                        connected(name)
                        while (!closed.get()) {
                            val packet = Stream.readPacket(input)
                            if (packet.isEmpty()) idle() else audioFrame(packet)
                        }
                    }
                } catch (_: IOException) {
                    // Only the accepted connection ended. The RFCOMM server remains open.
                } finally {
                    synchronized(this) { sockets.remove(client) }
                    closeSocket(client)
                    stopStream()
                }
                if (upgraded != null) {
                    synchronized(this) { sockets.remove(server) }
                    closeSocket(server)
                    config = config.copy(bluetooth = false)
                    packets = LivePackets(false, config.stable)
                    return network(upgraded)
                }
                if (!closed.get()) waiting(ready, true)
            }
        }

        private fun connected(name: String) {
            peer = name
            pause = Pause.NONE
            post { standby() }
        }

        private fun standby(
            text: String = when (pause) {
                Pause.USER -> "已暂停接收"
                Pause.FOCUS -> "其他应用正在播放，已暂停接收"
                Pause.NONE -> "已连接 · 电脑静音中（已释放音频通道）"
            },
        ) {
            levels.value = List(40) { 0f }
            val current = state.value
            val source = if (current.bluetooth && !config.bluetooth) config.copy(code = code, address = currentIp()) else current
            state.value = source.copy(phase = Phase.STANDBY, peer = peer, playingOn = "",
                bufferMs = -1, outputLatencyMs = -1, yielded = yielded, paused = false, message = text)
            updateNotice(text)
        }

        // Media controls and focus callbacks run on main. Only the receiver thread joins a worker.
        fun yieldOutput(reason: Pause) {
            if (state.value.phase != Phase.PLAYING && state.value.phase != Phase.STANDBY) return
            if (pause == reason) return
            pause = reason
            if (yielded) {
                playback?.deactivate()
                packets.clear()
            }
            standby()
        }

        // Serialize a live switch with first-frame focus acquisition and worker cleanup.
        fun updateMix() = synchronized(focusLock) {
            mixAudio = prefs.mixAudio
            if (mixAudio && pause == Pause.FOCUS) yieldOutput(Pause.NONE)
            val stream = playback ?: return@synchronized
            if (!stream.active()) return@synchronized
            if (!stream.syncFocus()) yieldOutput(Pause.FOCUS)
            else if (state.value.phase == Phase.PLAYING) stream.showPlaying()
        }

        private fun idle() {
            if (playback == null && !yielded) return
            stopStream()
            pause = Pause.NONE
            post { standby() }
        }

        private fun audioFrame(packet: ByteArray) {
            if (yielded || closed.get()) return
            if (playback?.active() != true) {
                if (SystemClock.elapsedRealtime() < retryOutputAt) return
                stopStream()
                synchronized(focusLock) {
                    if (yielded || closed.get()) return
                    val stream = Playback(peer)
                    if (!stream.syncFocus()) {
                        pause = Pause.FOCUS
                        post { standby() }
                        return
                    }
                    playback = stream
                    stream.start()
                }
            }
            if (!yielded) packets.add(packet)
        }

        private fun stopStream() {
            playback?.stop()
            playback = null
            retryOutputAt = 0L
            packets.clear()
        }

        private inner class Playback(val name: String) {
            @Volatile private var streamActive = true
            @Volatile private var duck = 1f
            private var worker: Thread? = null
            @Volatile private var focus: AudioFocusRequest? = null

            fun active() = streamActive && !closed.get() && !yielded

            fun syncFocus(): Boolean {
                if (mixAudio) {
                    releaseFocus()
                    duck = 1f
                    return true
                }
                if (focus != null) return true
                lateinit var request: AudioFocusRequest
                request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(audioAttributes(config.stable))
                    .setOnAudioFocusChangeListener({ change ->
                        // A callback already queued for an abandoned request must stay inert.
                        if (focus === request) focusChanged(change)
                    }, main).build()
                val granted = try { audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
                    catch (_: RuntimeException) { false }
                if (granted) focus = request
                return granted
            }

            private fun releaseFocus() {
                val held = focus ?: return
                focus = null
                audio.abandonAudioFocusRequest(held)
            }

            private fun focusChanged(change: Int) {
                if (current !== this@Session || playback !== this || !active()) return
                duck = when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> return yieldOutput(Pause.FOCUS)
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> 0f
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 0.2f
                    AudioManager.AUDIOFOCUS_GAIN -> 1f
                    else -> return
                }
                if (state.value.phase == Phase.PLAYING && state.value.paused != (duck == 0f)) showPlaying()
            }

            fun showPlaying() {
                state.value = state.value.copy(phase = Phase.PLAYING, peer = name, paused = duck == 0f, yielded = false, message = "")
                updateNotice(if (duck == 0f) "暂时静音 · $name" else "正在接收 · $name")
            }

            fun start() {
                worker = thread(name = "PadEar output") {
                    try {
                        if (!active()) return@thread
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                        Output(::active, { volume.value * duck }, ::reportRoute, ::reportPeak, ::reportLatency).use { output ->
                            output.start(config.bluetooth, config.stable)
                            post { if (active()) showPlaying() }
                            while (active()) packets.next()?.let { output.play(it, packets.size()) }
                        }
                    } catch (e: Exception) {
                        if (!active()) return@thread
                        // Android can invalidate a track during a device change. Retry only the local
                        // output on subsequent audio, keeping the encrypted session and its ACKs alive.
                        Log.w("PadEar", "Media output unavailable, will retry", e)
                        retryOutputAt = SystemClock.elapsedRealtime() + 500
                        deactivate()
                        post {
                            if (playback === this && !yielded) standby("系统媒体输出暂不可用，正在重试")
                        }
                    } finally {
                        synchronized(focusLock) { releaseFocus() }
                    }
                }
            }

            private fun reportLatency(bufferMs: Int, outputMs: Int) = post {
                if (active() && state.value.phase == Phase.PLAYING)
                    state.value = state.value.copy(bufferMs = bufferMs, outputLatencyMs = outputMs)
            }

            private fun reportRoute(label: String) = post {
                if (active()) state.value = state.value.copy(playingOn = label)
            }

            private fun reportPeak(peak: Float) = post {
                if (active()) levels.value = levels.value.drop(1) + peak
            }

            fun deactivate() { streamActive = false }

            fun stop() {
                deactivate()
                worker?.join()
            }
        }
    }
}
