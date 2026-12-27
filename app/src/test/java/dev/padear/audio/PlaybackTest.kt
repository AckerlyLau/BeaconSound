package dev.padear.audio

import android.Manifest
import android.app.Notification
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowBluetoothServerSocket
import org.robolectric.shadows.ShadowMediaSession
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers

// Robolectric's default MediaSession shadow has no system media service behind it.
@Implements(MediaSession::class)
class RecordingSession : ShadowMediaSession() {
    companion object { lateinit var latest: RecordingSession }
    init { latest = this }
    var live = false
    var releases = 0
    var state = PlaybackState.STATE_NONE
    var subtitle: String? = null
    lateinit var controls: MediaSession.Callback

    @Implementation fun setActive(value: Boolean) { live = value }
    @Implementation fun release() { releases++ }
    @Implementation fun setPlaybackState(value: PlaybackState) { state = value.state }
    @Implementation fun setMetadata(value: MediaMetadata) {
        assertEquals("声桥 PadEar", value.getString(MediaMetadata.METADATA_KEY_TITLE))
        subtitle = value.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
    }
    @Implementation fun setCallback(callback: MediaSession.Callback, handler: Handler) {
        assertSame(Looper.getMainLooper(), handler.looper)
        controls = callback
    }
}

@Implements(BluetoothServerSocket::class)
class TestRfcommServer : ShadowBluetoothServerSocket() {
    companion object { lateinit var latest: TestRfcommServer }
    init { latest = this }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecordingSession::class])
class PlaybackTest {
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 7_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.nanoTime() >= deadline) fail("Timed out in " + ReceiverService.status.value.phase)
            Thread.sleep(10)
        }
    }

    private fun withReceiver(device: AudioDeviceInfo? = null, test: (ReceiverService, RecordingSession) -> Unit) {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        val service = controller.get()
        val wifi = shadowOf(service.applicationContext.getSystemService(WifiManager::class.java)!!)
        service.localAddress = { InetAddress.getByName("127.0.0.1") as Inet4Address }
        try {
            val start = Intent(service, ReceiverService::class.java)
            if (device != null) {
                shadowOf(service.getSystemService(AudioManager::class.java)!!).setOutputDevices(listOf(device))
                start.putExtra(ReceiverService.DEVICE, device.id)
            }
            assertEquals(Service.START_REDELIVER_INTENT, service.onStartCommand(start, 0, 1))
            await { ReceiverService.status.value.phase == Phase.WAITING }
            val media = RecordingSession.latest
            assertTrue(media.live)
            assertEquals(PlaybackState.STATE_BUFFERING, media.state)
            assertEquals(1, wifi.activeLockCount)
            val notice = shadowOf(service).lastForegroundNotification
            assertEquals(Notification.MediaStyle::class.java.name, notice.extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals(ReceiverService.STOP, shadowOf(notice.actions.single().actionIntent).savedIntent.action)
            test(service, media)
        } finally {
            controller.destroy()
            await { wifi.activeLockCount == 0 && !ShadowPowerManager.getLatestWakeLock().isHeld }
        }
        assertFalse(RecordingSession.latest.live)
        assertEquals(1, RecordingSession.latest.releases)
        assertEquals("", ReceiverService.status.value.code)
    }

    @Test fun disconnectAndTimeoutReturnToStandbyWithSameCodeButNoOldFocusOrFrames() {
        withReceiver { service, media ->
            val status = ReceiverService.status
            val ready = status.value
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            TestSender(PORT).use { sender ->
                val first = sender.query(ready.code)
                val firstPlay = sender.play()
                sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 1 }))
                await { status.value.phase == Phase.PLAYING }
                assertEquals(PlaybackState.STATE_PLAYING, media.state)
                assertTrue(media.subtitle!!.contains("127.0.0.1"))
                val focus = audio.lastAudioFocusRequest
                focus.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                assertEquals(PlaybackState.STATE_PAUSED, media.state)
                assertTrue(status.value.paused)
                sender.send(sender.packet(3, "STOP".toByteArray()))
                await { status.value.phase == Phase.WAITING }
                assertSame(focus.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                assertEquals(ready.copy(message = "电脑已断开，等待重新连接"), status.value)
                assertTrue(ReceiverService.history.value.all { it == 0f })
                assertEquals(PlaybackState.STATE_BUFFERING, media.state)
                assertTrue(media.live)
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertFalse(first.contentEquals(sender.query(ready.code, 724)))
                val nextPlay = sender.play()
                assertNotEquals(firstPlay.take(12), nextPlay.take(12))
                await { status.value.phase == Phase.PLAYING }
                focus.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                assertFalse(status.value.paused)
                assertEquals(PlaybackState.STATE_PLAYING, media.state)
                await { status.value.phase == Phase.WAITING } // No STOP. Let the peer time out.
                assertEquals(ready.code, status.value.code)
                assertTrue(media.live)
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertEquals(Service.START_NOT_STICKY,
                    service.onStartCommand(Intent(ReceiverService.STOP), 0, 2))
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertFalse(media.live)
            }
        }
    }

    @Test @Config(shadows = [RecordingSession::class, TestRfcommServer::class])
    fun bluetoothPeerCanReconnectAfterEofWithoutRestartingReceiver() {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        val service = controller.get()
        shadowOf(service.application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = service.getSystemService(BluetoothManager::class.java)!!.adapter!!
        shadowOf(adapter).setEnabled(true)
        val remote = adapter.getRemoteDevice("12:34:56:78:90:AB")
        shadowOf(remote).setBondState(BluetoothDevice.BOND_BONDED)
        try {
            val intent = Intent().putExtra(ReceiverService.COMPUTER, remote.address)
            assertEquals(Service.START_REDELIVER_INTENT, service.onStartCommand(intent, 0, 1))
            await { ReceiverService.status.value.phase == Phase.WAITING }
            val server = TestRfcommServer.latest
            val media = RecordingSession.latest
            repeat(2) {
                val socket = shadowOf(server.deviceConnected(remote))
                socket.inputStreamFeeder.use { data ->
                    data.write("PEA1".toByteArray())
                    data.flush()
                    await { ReceiverService.status.value.phase == Phase.PLAYING }
                    assertEquals(PlaybackState.STATE_PLAYING, media.state)
                }
                await { ReceiverService.status.value.phase == Phase.WAITING }
                assertTrue(media.live)
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertEquals(PlaybackState.STATE_BUFFERING, media.state)
            }
        } finally {
            controller.destroy()
            // Robolectric's close() alone does not unblock the fake server's accept().
            TestRfcommServer.latest.deviceConnected(remote)
            await { !ShadowPowerManager.getLatestWakeLock().isHeld }
        }
    }

    @Test fun unplugAndPermanentFocusLossEndReception() {
        for (unplug in listOf(true, false)) withReceiver { service, media ->
            TestSender(PORT).use { sender ->
                sender.query(ReceiverService.status.value.code)
                sender.play()
                await { ReceiverService.status.value.phase == Phase.PLAYING }
                if (unplug) service.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                else shadowOf(service.getSystemService(AudioManager::class.java)!!)
                    .lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                await { ReceiverService.status.value.phase == Phase.IDLE }
                assertFalse(media.live)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Test fun losingHeadsetWhileWaitingOrOpeningOutputInvalidatesCode() {
        val headset = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        // The fixture builder otherwise gives all ports ID 0, reserved for system routing.
        val port = ReflectionHelpers.getField<Any>(headset, "mPort")
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", 21)
        ReflectionHelpers.setField(port, "mRole", 2) // AudioPort.ROLE_SINK
        withReceiver { service, _ ->
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            audio.addOutputDevice(headset, true)
            audio.removeOutputDevice(headset, true)
            await { ReceiverService.status.value.phase == Phase.IDLE }
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
        withReceiver(headset) { service, _ ->
            // The route disappears before the system posts its removal callback.
            shadowOf(service.getSystemService(AudioManager::class.java)!!).setOutputDevices(emptyList())
            TestSender(PORT).use { sender ->
                sender.query(ReceiverService.status.value.code)
                sender.send(sender.packet(1, "PLAY".toByteArray()))
                await { ReceiverService.status.value.phase == Phase.IDLE }
                assertEquals("指定的播放设备已断开", ReceiverService.status.value.message)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Test fun mediaControlsAndServiceDestructionReleaseTheSession() {
        withReceiver { service, media ->
            media.controls.onPause()
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
        withReceiver { service, media ->
            media.controls.onStop()
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
        withReceiver { _, media -> assertTrue(media.live) }
    }

    @Test fun restrictedForegroundRestartReleasesMediaAndDoesNotRetry() {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        try {
            val service = controller.get()
            shadowOf(service).setThrowInStartForeground(SecurityException("background restriction"))
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), Service.START_FLAG_REDELIVERY, 1))
            assertFalse(RecordingSession.latest.live)
            assertEquals(1, RecordingSession.latest.releases)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test fun clearingPacketsDropsAllAudioBeforeReconnect() {
        val frames = LivePackets(bluetooth = false, stable = true)
        repeat(10) { frames.add(ByteArray(PCM_SIZE) { 2 }) }
        frames.clear()
        val next = ByteArray(PCM_SIZE) { 3 }
        frames.add(next)
        assertSame(next, frames.next())
        assertNull(frames.next())
    }

    @Test fun pcmReachesTheMediaTrackWithoutByteOrChannelChanges() {
        val received = ByteArrayOutputStream()
        val callback = ShadowAudioTrack.OnAudioDataWrittenListener { player, bytes, format ->
            assertEquals(AudioAttributes.USAGE_MEDIA, player.audioAttributes.usage)
            assertEquals(48_000, format.sampleRate)
            assertEquals(AudioFormat.CHANNEL_OUT_STEREO, format.channelMask)
            assertEquals(AudioFormat.ENCODING_PCM_16BIT, format.encoding)
            received.write(bytes)
        }
        ShadowAudioTrack.addAudioDataListener(callback)
        try {
            val headset = AudioDeviceInfoBuilder.newBuilder()
                .setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
            ShadowAudioTrack.setRoutedDevice(headset)
            val packet = ByteArray(PCM_SIZE) { it.toByte() }
            for (stable in listOf(false, true)) {
                Output({ true }, { 0.5f }) { route, _ -> assertEquals(headset, route) }.use {
                    it.start(null, bluetooth = false, stable = stable)
                    it.play(packet)
                }
            }
            assertArrayEquals(packet + packet, received.toByteArray())
        } finally {
            ShadowAudioTrack.removeAudioDataListener(callback)
        }
    }

    @Test fun switchingBluetoothProfileIsSafeButSpeakerFallbackIsNot() {
        val classic = AudioRoute(1, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Buds", "AA:BB")
        val le = AudioRoute(2, AudioDeviceInfo.TYPE_BLE_HEADSET, "Buds")
        assertTrue(routeMatches(classic, le))
        assertTrue(routeMatches(le, classic))
        assertTrue(routeMatches(classic, le.copy(name = "Alias", address = "aa:bb")))
        assertTrue(routeMatches(classic, classic))
        assertFalse(routeMatches(classic, null))
        assertFalse(routeMatches(classic, le.copy(name = "Other")))
        assertFalse(routeMatches(classic, le.copy(type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, address = "AA:BB")))
        assertFalse(routeMatches(le, classic.copy(name = "Other", address = "")))
        assertTrue(routeMatches(null, le))
    }

    @Test fun routingUsesCallbacksAndUnregistersOnClose() {
        val main = shadowOf(Looper.getMainLooper())
        val classic = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val le = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLE_HEADSET).build()
        assertTrue(classic.label().startsWith("蓝牙 · "))
        assertTrue(le.label().startsWith("蓝牙 LE · "))
        val reports = mutableListOf<AudioDeviceInfo?>()
        ShadowAudioTrack.setRoutedDevice(classic)
        val packet = ByteArray(PCM_SIZE)
        Output({ true }, { 1f }) { route, _ -> reports.add(route) }.use { output ->
            output.start(null, bluetooth = false, stable = false)
            fun frame() {
                SystemClock.sleep(60)
                output.play(packet)
            }
            frame()
            assertSame(classic, reports.last())
            main.idle()
            ShadowAudioTrack.setRoutedDevice(null)
            ShadowAudioTrack.setRoutedDevice(le)
            frame()
            assertSame(classic, reports.last()) // callback not dispatched yet
            main.idle()
            frame()
            assertSame(le, reports.last())
        }
        main.idle()
        ShadowAudioTrack.setRoutedDevice(null)
        assertTrue(main.isIdle)
    }

    @Suppress("DEPRECATION")
    @Test fun foregroundServiceStopsAndExplainsMissingNetwork() {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        try {
            val service = controller.get()
            // Model VPN-only interfaces so the host machine's actual NICs cannot become hotspots.
            val cm = service.getSystemService(ConnectivityManager::class.java)!!
            val info = cm.activeNetworkInfo!!
            shadowOf(cm).clearAllNetworks()
            val vpn = ShadowNetworkCapabilities.newInstance()
            shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            NetworkInterface.getNetworkInterfaces().toList().forEachIndexed { i, nic ->
                val net = ShadowNetwork.newInstance(i + 10)
                shadowOf(cm).addNetwork(net, info)
                shadowOf(cm).setNetworkCapabilities(net, vpn)
                shadowOf(cm).setLinkProperties(net, LinkProperties().apply { interfaceName = nic.name })
            }
            ShadowPowerManager.clearWakeLocks()
            service.onStartCommand(Intent(service, ReceiverService::class.java), 0, 1)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, service.foregroundServiceType)
            val intent = shadowOf(shadowOf(service).lastForegroundNotification.contentIntent).savedIntent
            val flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(flags, intent.flags and flags)
            val deadline = System.nanoTime() + 2_000_000_000
            while (ReceiverService.status.value.running && System.nanoTime() < deadline) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(Phase.IDLE, ReceiverService.status.value.phase)
            assertTrue(ReceiverService.status.value.message.contains("Wi-Fi"))
            val wake = ShadowPowerManager.getLatestWakeLock()
            assertEquals("PadEar:audio", shadowOf(wake).tag)
            assertEquals(1, shadowOf(wake).timesHeld)
            assertFalse(wake.isHeld)
        } finally {
            controller.destroy()
        }
    }
}
