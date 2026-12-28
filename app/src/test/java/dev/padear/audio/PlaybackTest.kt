package dev.padear.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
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
import android.media.AudioTrack
import android.media.MediaFormat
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
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowBluetoothServerSocket
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaSession
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWifiManager
import org.robolectric.shadows.ShadowWindowManagerImpl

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

// Android's finalizer calls release again. Robolectric 4.16 subtracts even an already
// released lock, so only count explicit acquire/release calls by the service.
@Implements(WifiManager.MulticastLock::class)
class TestMulticastLock : ShadowWifiManager.ShadowMulticastLock() {
    @Implementation protected fun finalize() {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecordingSession::class, TestMulticastLock::class])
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

    private fun withReceiver(mixAudio: Boolean? = null, test: (ReceiverService, RecordingSession) -> Unit) {
        if (mixAudio != null) Prefs(RuntimeEnvironment.getApplication()).mixAudio = mixAudio
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        val service = controller.get()
        val wifi = shadowOf(service.applicationContext.getSystemService(WifiManager::class.java)!!)
        service.localAddress = { InetAddress.getByName("127.0.0.1") as Inet4Address }
        try {
            val start = Intent(service, ReceiverService::class.java)
            assertEquals(Service.START_REDELIVER_INTENT, service.onStartCommand(start, 0, 1))
            await { ReceiverService.status.value.phase == Phase.WAITING }
            val media = RecordingSession.latest
            assertTrue(media.live)
            assertEquals(PlaybackState.STATE_BUFFERING, media.state)
            assertEquals(2, wifi.activeLockCount)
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
        withReceiver(mixAudio = false) { service, media ->
            val status = ReceiverService.status
            val ready = status.value
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            TestSender(PORT).use { sender ->
                val first = sender.query(ready.code)
                val firstPlay = sender.play()
                await { status.value.phase == Phase.STANDBY }
                assertEquals(PlaybackState.STATE_PAUSED, media.state)
                assertNull(audio.lastAudioFocusRequest)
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
                sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 1 }))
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

    @Test fun backgroundPairingPromptsOnlyWhileWaitingAndApprovalPersistsTemporaryCode() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        prefs.rememberCode = false
        withReceiver { service, _ ->
            val status = ReceiverService.status
            val code = status.value.code
            val manager = service.getSystemService(NotificationManager::class.java)!!
            val notices = shadowOf(manager)
            val publicKey = java.security.KeyPairGenerator.getInstance("EC").apply {
                initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
            }.generateKeyPair().public.encoded.takeLast(64).toByteArray()
            TestSender(PORT).use { pc ->
                for (approve in listOf(false, true)) {
                    val id = ByteArray(8) { if (approve) 1 else 2 }
                    pc.send("PEP1".toByteArray() + id + publicKey + byteArrayOf(2) + "PC".toByteArray())
                    assertEquals("PEP2", String(pc.receive(), 0, 4))
                    await { status.value.request != null }
                    val notice = notices.allNotifications.single { it.channelId == "pairing" }
                    assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("pairing").importance)
                    assertEquals(MainActivity::class.java.name, shadowOf(notice.contentIntent).savedIntent.component!!.className)
                    assertEquals(45_000L, notice.timeoutAfter)
                    status.value.request!!.decide(approve)
                    assertEquals(if (approve) 41 else 13, pc.receive().size)
                    await { status.value.request == null }
                    assertFalse(notices.allNotifications.any { it.channelId == "pairing" })
                    assertEquals(approve, prefs.rememberCode)
                }
                assertEquals(code, prefs.pairingCode())
                pc.query(code)
                pc.play()
                await { status.value.phase == Phase.STANDBY }
                pc.send("PEB1".toByteArray())
                pc.send("PEP1".toByteArray() + ByteArray(8) + publicKey + byteArrayOf(2) + "PC".toByteArray())
                pc.send(pc.packet(2, "IDLE".toByteArray()))
                assertArrayEquals(pc.packet(2 or Int.MIN_VALUE, Stream.ready), pc.receive())
                assertNull(status.value.request)
            }
        }
    }

    private fun withBluetooth(test: (ReceiverService, TestRfcommServer, BluetoothDevice) -> Unit) {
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
            test(service, TestRfcommServer.latest, remote)
        } finally {
            val bluetooth = ReceiverService.status.value.bluetooth
            controller.destroy()
            // Robolectric's close() alone does not unblock the fake server's accept().
            if (bluetooth) TestRfcommServer.latest.deviceConnected(remote)
            await { !ShadowPowerManager.getLatestWakeLock().isHeld }
        }
    }

    @Test @Config(shadows = [RecordingSession::class, TestRfcommServer::class, TestMulticastLock::class])
    fun bluetoothPeerCanReconnectAfterEofWithoutRestartingReceiver() {
        withBluetooth { service, server, remote ->
            val media = RecordingSession.latest
            repeat(2) {
                val socket = shadowOf(server.deviceConnected(remote))
                socket.inputStreamFeeder.use { data ->
                    data.write("PEA1".toByteArray() + byteArrayOf(0, 0))
                    data.flush()
                    await { ReceiverService.status.value.phase == Phase.STANDBY }
                    assertEquals(PlaybackState.STATE_PAUSED, media.state)
                }
                await { ReceiverService.status.value.phase == Phase.WAITING }
                assertTrue(media.live)
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertEquals(PlaybackState.STATE_BUFFERING, media.state)
            }
        }
    }

    @Test @Config(shadows = [RecordingSession::class, TestRfcommServer::class, TestMulticastLock::class])
    fun bluetoothOfferCanFallBackOnTheSameSocketOrHandOffAnAuthenticatedLanStream() {
        withBluetooth { service, server, remote ->
            val code = Prefs(service).pairingCode()
            val status = ReceiverService.status
            for (mode in listOf("offline", "fallback", "upgrade")) {
                val offline = mode == "offline"
                service.localAddress = { if (offline) null else InetAddress.getByName("127.0.0.1") as Inet4Address }
                val socket = shadowOf(server.deviceConnected(remote))
                socket.inputStreamFeeder.use { data ->
                    data.write("PEA2".toByteArray())
                    data.flush()
                    val offer = if (offline) Stream.offer() else Stream.offer("127.0.0.1", PORT, code)
                    val reply = socket.outputStreamSink
                    await { reply.available() >= offer.size }
                    assertArrayEquals(offer, reply.readNBytes(offer.size))
                    assertEquals(Phase.WAITING, status.value.phase)
                    if (mode != "upgrade") {
                        data.write(byteArrayOf('B'.code.toByte(), 0, 0))
                        data.flush()
                        await { status.value.phase == Phase.STANDBY }
                        assertTrue(status.value.bluetooth)
                        if (!offline) Lan(port = PORT).close() // The unused UDP probe has been released.
                    } else {
                        TestSender(PORT).use { pc ->
                            pc.query(code, discover = true)
                            pc.play()
                            assertEquals(Phase.WAITING, status.value.phase)
                            data.write('W'.code)
                            data.flush()
                            await { status.value.phase == Phase.STANDBY && !status.value.bluetooth }
                            assertEquals(code, status.value.code)
                            pc.send(pc.packet(2, ByteArray(PCM_SIZE) { 11 }))
                            await { status.value.phase == Phase.PLAYING }
                            pc.send(pc.packet(3, "STOP".toByteArray()))
                        }
                    }
                }
                await { status.value.phase == Phase.WAITING }
                assertEquals(mode != "upgrade", status.value.bluetooth)
                assertFalse(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    private fun ReceiverService.setMix(enabled: Boolean) {
        Prefs(this).mixAudio = enabled
        onStartCommand(Intent(ReceiverService.MIX_AUDIO), 0, 2)
    }

    @Test fun defaultMixPlaysWithoutRequestingOrAbandoningFocusAndRespectsManualPause() {
        withReceiver { service, media ->
            val status = ReceiverService.status
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            TestSender(PORT).use { sender ->
                sender.query(status.value.code)
                sender.play()
                await { status.value.phase == Phase.STANDBY }
                sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 7 }))
                await { status.value.phase == Phase.PLAYING }
                assertNull(audio.lastAudioFocusRequest)
                media.controls.onPause()
                service.setMix(false)
                service.setMix(true)
                assertTrue(status.value.yielded)
                assertEquals(PlaybackState.STATE_PAUSED, media.state)
                media.controls.onPlay()
                sender.send(sender.packet(3, ByteArray(PCM_SIZE) { 7 }))
                await { status.value.phase == Phase.PLAYING }
                sender.send(sender.packet(4, "IDLE".toByteArray()))
                assertArrayEquals(sender.packet(4 or Int.MIN_VALUE, Stream.ready), sender.receive())
                await { status.value.phase == Phase.STANDBY }
                service.setMix(false)
                assertNull(audio.lastAudioFocusRequest)
                assertNull(audio.lastAbandonedAudioFocusRequest)
                assertTrue(media.live)
            }
        }
    }

    @Test fun switchingMixRestoresDuckedAudioAndIgnoresStaleFocusOnTheSameTrack() {
        Prefs(RuntimeEnvironment.getApplication()).volume = 2f
        withReceiver(mixAudio = false) { service, media ->
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            val status = ReceiverService.status
            val tracks = CopyOnWriteArrayList<AudioTrack>()
            val callback = ShadowAudioTrack.OnAudioDataWrittenListener { track, _, _ -> tracks.add(track) }
            ShadowAudioTrack.addAudioDataListener(callback)
            try {
                TestSender(PORT).use { sender ->
                    sender.query(status.value.code)
                    sender.play()
                    val pcm = ByteArray(PCM_SIZE) { if (it % 2 == 0) 0 else 32 } // 25% of full scale.
                    var seq = 1
                    fun frame(peak: Float) {
                        SystemClock.sleep(60)
                        sender.send(sender.packet(++seq, pcm))
                        await { tracks.size == seq - 1 && status.value.phase == Phase.PLAYING }
                        shadowOf(Looper.getMainLooper()).idle()
                        assertSame(tracks.first(), tracks.last())
                        assertEquals(peak, ReceiverService.history.value.last(), 0f)
                    }
                    frame(0.5f)
                    val original = audio.lastAudioFocusRequest
                    original.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                    frame(0.1f)
                    original.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                    frame(0.5f)
                    original.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                    frame(0f)
                    assertTrue(status.value.paused)
                    service.setMix(true)
                    assertSame(original.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                    assertFalse(status.value.paused)
                    assertEquals(PlaybackState.STATE_PLAYING, media.state)
                    original.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                    frame(0.5f)
                    service.setMix(false)
                    val current = audio.lastAudioFocusRequest
                    assertNotSame(original.audioFocusRequest, current.audioFocusRequest)
                    original.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                    frame(0.5f)
                    current.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                    frame(0.1f)
                    service.setMix(true)
                    frame(0.5f)
                    ReceiverService.volume.value = 4f
                    frame(30309 / 32768f) // 0.925 after limiting, quantized to PCM16.
                    ReceiverService.volume.value = 0f
                    frame(0f)
                }
            } finally {
                ShadowAudioTrack.removeAudioDataListener(callback)
            }
        }
    }

    @Test fun enablingMixResumesAfterFocusLossOrRefusalWithoutAnotherHandshake() {
        withReceiver(mixAudio = false) { service, media ->
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            val status = ReceiverService.status
            val code = status.value.code
            TestSender(PORT).use { sender ->
                sender.query(code)
                sender.play()
                fun sound(seq: Int) {
                    sender.send(sender.packet(seq, ByteArray(PCM_SIZE) { 1 }))
                    await { status.value.phase == Phase.PLAYING }
                    assertEquals(code, status.value.code)
                    assertFalse(status.value.yielded)
                }
                sound(2)
                val first = audio.lastAudioFocusRequest
                first.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                assertTrue(status.value.yielded)
                service.setMix(true)
                sound(3)
                assertSame(first.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                service.setMix(false)
                assertTrue(status.value.yielded)
                assertEquals(Phase.STANDBY, status.value.phase)
                assertEquals(PlaybackState.STATE_PAUSED, media.state)
                assertFalse(shadowOf(service).isStoppedBySelf)
                service.setMix(true)
                sound(4)
                sender.send(sender.packet(5, "IDLE".toByteArray()))
                assertArrayEquals(sender.packet(5 or Int.MIN_VALUE, Stream.ready), sender.receive())
                await { status.value.phase == Phase.STANDBY }
                assertSame(first.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                assertTrue(media.live)
            }
        }
    }

    @Test fun idleAndFocusLossReleaseOutputAndAllowPlaybackToResume() {
        withReceiver(mixAudio = false) { service, media ->
            val status = ReceiverService.status
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            TestSender(PORT).use { sender ->
                sender.query(status.value.code)
                sender.play()
                var seq = 1
                fun sound() {
                    sender.send(sender.packet(++seq, ByteArray(PCM_SIZE) { 1 }))
                    await { status.value.phase == Phase.PLAYING }
                    assertFalse(status.value.yielded)
                }
                fun idle() {
                    sender.send(sender.packet(++seq, "IDLE".toByteArray()))
                    sender.receive()
                    await { status.value.phase == Phase.STANDBY && !status.value.yielded }
                    assertEquals(PlaybackState.STATE_PAUSED, media.state)
                    assertSame(audio.lastAudioFocusRequest.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                }
                sound()
                idle()
                sound()
                media.controls.onPause()
                await { status.value.yielded && audio.lastAbandonedAudioFocusRequest === audio.lastAudioFocusRequest.audioFocusRequest }
                assertTrue(media.live)
                media.controls.onPlay()
                sound()
                audio.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                assertTrue(status.value.yielded)
                assertFalse(shadowOf(service).isStoppedBySelf)
                idle()
                sound()
                assertTrue(media.live)
                assertFalse(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Test fun focusDenialYieldsUntilResumedAndIdleReleasesTheActualTrack() {
        withReceiver(mixAudio = false) { service, media ->
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            val status = ReceiverService.status
            val written = AtomicReference<AudioTrack>()
            val callback = ShadowAudioTrack.OnAudioDataWrittenListener { track, _, _ -> written.set(track) }
            ShadowAudioTrack.addAudioDataListener(callback)
            try {
                TestSender(PORT).use { sender ->
                    sender.query(status.value.code)
                    sender.play()
                    audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                    sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 1 }))
                    await { status.value.yielded }
                    assertNull(written.get())
                    assertTrue(media.live)
                    audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    service.onStartCommand(Intent(ReceiverService.RESUME), 0, 2)
                    sender.send(sender.packet(3, ByteArray(PCM_SIZE) { 1 }))
                    await { status.value.phase == Phase.PLAYING && written.get() != null }
                    sender.send(sender.packet(4, "IDLE".toByteArray()))
                    await { status.value.phase == Phase.STANDBY }
                    assertEquals(AudioTrack.STATE_UNINITIALIZED, written.get().state)
                    assertSame(audio.lastAudioFocusRequest.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
                }
            } finally {
                ShadowAudioTrack.removeAudioDataListener(callback)
            }
        }
    }

    @Test fun addressChangeUpdatesWaitingScreenWithoutChangingCode() {
        withReceiver { service, media ->
            val status = ReceiverService.status
            val code = status.value.code
            service.localAddress = { InetAddress.getByName("10.29.1.23") as Inet4Address }
            val network = ShadowNetwork.newInstance(18)
            val callbacks = shadowOf(service.getSystemService(ConnectivityManager::class.java)!!).networkCallbacks
            callbacks.single().onLinkPropertiesChanged(network, LinkProperties())
            await { status.value.address == "10.29.1.23" }
            assertTrue(media.subtitle!!.contains("10.29.1.23"))
            assertEquals(code, status.value.code)
        }
    }

    @Test fun overlayRequiresBothUserConsentAndPermissionAndIsRemovedOnStop() {
        withReceiver { service, media ->
            val prefs = Prefs(service)
            val window = service.getSystemService(WindowManager::class.java)!!
            val manager = Shadow.extract<ShadowWindowManagerImpl>(window)
            fun refresh() { service.onStartCommand(Intent(ReceiverService.OVERLAY), 0, 2) }
            assertTrue(manager.views.isEmpty())
            prefs.overlay = true
            ShadowSettings.setCanDrawOverlays(false)
            refresh()
            assertTrue(manager.views.isEmpty())
            ShadowSettings.setCanDrawOverlays(true)
            refresh()
            refresh()
            val params = manager.views.single().layoutParams as WindowManager.LayoutParams
            assertEquals(1, params.width)
            assertEquals(1, params.height)
            assertEquals(0f, params.alpha, 0f)
            media.controls.onStop()
            assertTrue(manager.views.isEmpty())
        }
    }

    @Test fun volumeAndMixPreferencesSurviveRecreationAndClampOnReadAndWrite() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        assertEquals(1f, prefs.volume, 0f)
        assertTrue(prefs.mixAudio)
        val data = app.getSharedPreferences("padear", Service.MODE_PRIVATE)
        prefs.volume = -1f
        assertEquals(0f, data.getFloat("volume", -1f), 0f)
        prefs.volume = 8f
        assertEquals(4f, data.getFloat("volume", -1f), 0f)
        data.edit().putFloat("volume", 10f).apply()
        assertEquals(4f, Prefs(app).volume, 0f)
        data.edit().putFloat("volume", -1f).apply()
        assertEquals(0f, Prefs(app).volume, 0f)
        prefs.volume = 2.4f
        prefs.mixAudio = false
        assertFalse(Prefs(app).mixAudio)
        assertEquals(2.4f, Prefs(app).volume, 0f)
        withReceiver { _, _ -> assertEquals(2.4f, ReceiverService.volume.value, 0f) }
    }

    @Test fun interruptedProcessAndPairingPreferences() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        assertTrue(prefs.rememberCode)
        assertFalse(prefs.autoStart)
        assertFalse(prefs.overlay)
        val original = prefs.pairingCode()
        assertEquals(12, original.length)
        assertEquals(original, Prefs(app).pairingCode())
        val reset = prefs.resetCode()
        assertNotEquals(original, reset)
        assertEquals(reset, Prefs(app).pairingCode())
        prefs.rememberCode = false
        assertNotEquals(prefs.pairingCode(), Prefs(app).pairingCode())
        prefs.started()
        assertFalse(prefs.detectInterrupted(true))
        assertTrue(Prefs(app).detectInterrupted(false))
        assertTrue(prefs.lastStop.contains("上次进程被系统后台终止"))
        assertFalse(prefs.detectInterrupted(false))
        prefs.started()
        prefs.stopped("用户停止")
        assertFalse(prefs.detectInterrupted(false))
    }

    @Test fun listenerFailureRecoversWithSameCodeAndResetReplacesIt() {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        val service = controller.get()
        val status = ReceiverService.status
        val listeners = CopyOnWriteArrayList<Lan>()
        service.openLan = { code -> Lan(code = code).also { listeners += it } }
        try {
            service.onStartCommand(Intent(), 0, 1)
            await { status.value.phase == Phase.WAITING }
            val code = status.value.code
            TestSender(PORT).use { sender ->
                sender.query(code)
                sender.play()
                sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 2 }))
                await { status.value.phase == Phase.PLAYING }
                listeners.first().close()
                await { listeners.size == 2 && status.value.phase == Phase.WAITING }
                assertEquals(code, status.value.code)
                assertTrue(Prefs(service).lastStop.contains("局域网暂时不可用"))
                service.onStartCommand(Intent(ReceiverService.RESET), 0, 2)
                await { listeners.size == 3 && status.value.code != code }
                assertEquals(Prefs(service).pairingCode(), status.value.code)
                sender.query(status.value.code, discover = true)
                sender.play()
                await { status.value.phase == Phase.STANDBY }
                assertFalse(shadowOf(service).isStoppedBySelf)
            }
        } finally {
            controller.destroy()
            await { !ShadowPowerManager.getLatestWakeLock().isHeld }
        }
    }

    @Test fun headsetRemovalInStandbyAndDuringPlaybackKeepsTheSameComputerConnected() {
        withReceiver { service, media ->
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            val status = ReceiverService.status
            val code = status.value.code
            val headset = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
            val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
            fun unplug(phase: Phase) {
                service.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                audio.removeOutputDevice(headset, true)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(phase, status.value.phase)
                assertEquals(code, status.value.code)
                assertEquals("127.0.0.1", status.value.peer)
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertTrue(media.live)
            }
            TestSender(PORT).use { sender ->
                audio.addOutputDevice(headset, true)
                sender.query(code)
                sender.play()
                await { status.value.phase == Phase.STANDBY }
                unplug(Phase.STANDBY)
                assertNull(audio.lastAudioFocusRequest)
                sender.send(sender.packet(2, "IDLE".toByteArray()))
                assertArrayEquals(sender.packet(2 or Int.MIN_VALUE, Stream.ready), sender.receive())

                audio.addOutputDevice(headset, true)
                ShadowAudioTrack.setRoutedDevice(headset)
                sender.send(sender.packet(3, ByteArray(PCM_SIZE) { 1 }))
                await { status.value.phase == Phase.PLAYING && status.value.playingOn == headset.label() }
                val focus = audio.lastAudioFocusRequest
                unplug(Phase.PLAYING)
                ShadowAudioTrack.setRoutedDevice(null)
                await { status.value.playingOn.isEmpty() }
                ShadowAudioTrack.setRoutedDevice(speaker)
                await { status.value.playingOn == "内置扬声器" }
                assertEquals(PlaybackState.STATE_PLAYING, media.state)
                assertSame(focus, audio.lastAudioFocusRequest)
                assertNull(audio.lastAbandonedAudioFocusRequest)
                assertFalse(status.value.paused)
                assertFalse(status.value.yielded)

                // Same key and sequence space, with no second handshake after switching back.
                audio.addOutputDevice(headset, true)
                ShadowAudioTrack.setRoutedDevice(null)
                ShadowAudioTrack.setRoutedDevice(headset)
                await { status.value.playingOn == headset.label() }
                sender.send(sender.packet(4, ByteArray(PCM_SIZE) { 2 }))
                sender.send(sender.packet(5, "IDLE".toByteArray()))
                assertArrayEquals(sender.packet(5 or Int.MIN_VALUE, Stream.ready), sender.receive())
                await { status.value.phase == Phase.STANDBY }
                assertEquals("", status.value.playingOn)
                assertEquals(code, status.value.code)
                assertTrue(media.live)
            }
        }
    }

    @Test fun unavailableAudioTrackIsRetriedWithoutReconnecting() {
        withReceiver { service, media ->
            val status = ReceiverService.status
            val code = status.value.code
            TestSender(PORT).use { sender ->
                sender.query(code)
                sender.play()
                ShadowAudioTrack.enableIllegalStateOnPlay(true)
                try {
                    sender.send(sender.packet(2, ByteArray(PCM_SIZE) { 1 }))
                    await { status.value.message.contains("正在重试") }
                    assertTrue(media.live)
                    assertFalse(shadowOf(service).isStoppedBySelf)
                } finally {
                    ShadowAudioTrack.enableIllegalStateOnPlay(false)
                }
                SystemClock.sleep(510)
                sender.send(sender.packet(3, ByteArray(PCM_SIZE) { 2 }))
                await { status.value.phase == Phase.PLAYING }
                assertEquals(code, status.value.code)
                assertEquals(PlaybackState.STATE_PLAYING, media.state)
            }
        }
    }

    @Test fun mediaControlsAndServiceDestructionReleaseTheSession() {
        withReceiver { service, media ->
            media.controls.onPause()
            assertFalse(shadowOf(service).isStoppedBySelf)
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

    @Test fun gameAndStableAttributesAndLatencyFollowTheActiveTrack() {
        val low = audioAttributes(false)
        assertEquals(AudioAttributes.USAGE_GAME, low.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_UNKNOWN, low.contentType)
        assertEquals(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER, low.spatializationBehavior)
        val stable = audioAttributes(true)
        assertEquals(AudioAttributes.USAGE_MEDIA, stable.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, stable.contentType)
        withReceiver(mixAudio = false) { service, _ ->
            val status = ReceiverService.status
            val audio = shadowOf(service.getSystemService(AudioManager::class.java)!!)
            TestSender(PORT).use { pc ->
                pc.query(status.value.code)
                pc.play()
                pc.send(pc.packet(2, ByteArray(PCM_SIZE) { 12 }))
                await { status.value.phase == Phase.PLAYING }
                assertEquals(low.usage, audio.lastAudioFocusRequest.audioFocusRequest.audioAttributes.usage)
                SystemClock.sleep(550)
                pc.send(pc.packet(3, ByteArray(PCM_SIZE) { 12 }))
                await { status.value.bufferMs >= 0 }
                assertEquals(-1, status.value.outputLatencyMs)
                pc.send(pc.packet(4, "IDLE".toByteArray()))
                pc.receive()
                await { status.value.phase == Phase.STANDBY }
                assertEquals(-1, status.value.bufferMs)
                assertEquals(-1, status.value.outputLatencyMs)
            }
        }
    }

    @Test fun pcmReachesTheMediaTrackWithoutByteOrChannelChanges() {
        val received = ByteArrayOutputStream()
        var expected = audioAttributes(false)
        val callback = ShadowAudioTrack.OnAudioDataWrittenListener { player, bytes, format ->
            assertEquals(expected.usage, player.audioAttributes.usage)
            assertEquals(expected.contentType, player.audioAttributes.contentType)
            assertNull(player.preferredDevice)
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
                expected = audioAttributes(stable)
                Output({ true }, { 0.5f }, { label -> assertEquals(headset.label(), label) }, {}).use {
                    it.start(bluetooth = false, stable = stable)
                    it.play(packet)
                }
            }
            assertArrayEquals(packet + packet, received.toByteArray())
        } finally {
            ShadowAudioTrack.removeAudioDataListener(callback)
        }
    }

    @Test fun lanAndDecodedOpusWriteTheSameLimitedSamplesThenReturnToDirectPcm() {
        val opus = byteArrayOf(1, 2, 3)
        val pcm = ByteArray(Stream.PCM_BYTES) { if (it % 2 == 0) 0 else 32 }
        val received = ByteArrayOutputStream()
        val callback = ShadowAudioTrack.OnAudioDataWrittenListener { _, bytes, _ -> received.write(bytes) }
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_AUDIO_OPUS,
            ShadowMediaCodec.CodecConfig(1275, pcm.size) { input, output ->
                assertArrayEquals(opus, ByteArray(input.remaining()).also { input.get(it) })
                output.put(pcm)
            })
        ShadowAudioTrack.addAudioDataListener(callback)
        try {
            for (bluetooth in listOf(false, true)) {
                val bytes = if (bluetooth) pcm.size else PCM_SIZE
                val packet = if (bluetooth) opus else pcm.copyOf(bytes)
                val peaks = mutableListOf<Float>()
                var level = 4f
                received.reset()
                Output({ true }, { level }, {}, { peaks += it }).use {
                    it.start(bluetooth, stable = false)
                    SystemClock.sleep(60)
                    it.play(packet)
                    level = 0.5f
                    SystemClock.sleep(60)
                    it.play(packet)
                }
                val written = received.toByteArray()
                assertEquals(bytes * 2, written.size)
                for (i in 0 until bytes step 2) assertEquals(30309, written.sample(i))
                assertArrayEquals(pcm.copyOf(bytes), written.copyOfRange(bytes, written.size))
                assertEquals(listOf(30309 / 32768f, 0.125f), peaks)
            }
        } finally {
            ShadowAudioTrack.removeAudioDataListener(callback)
            ShadowMediaCodec.clearCodecs()
        }
    }

    @Test fun routingCallbackUpdatesOnlyTheLabelAndNeverChangesGain() {
        val main = shadowOf(Looper.getMainLooper())
        val classic = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val le = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLE_HEADSET).build()
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val labels = mutableListOf<String>()
        val peaks = mutableListOf<Float>()
        var gain = 0.5f
        val halfScale = ByteArray(PCM_SIZE) { if (it % 2 == 0) 0 else 64 }
        ShadowAudioTrack.setRoutedDevice(classic)
        Output({ true }, { gain }, { labels += it }, { peaks += it }).use { output ->
            output.start(bluetooth = false, stable = false)
            assertTrue(labels.last().startsWith("蓝牙 · "))
            main.idle()
            fun frame() {
                SystemClock.sleep(60)
                output.play(halfScale)
                assertEquals(gain * 0.5f, peaks.last(), 0f)
            }
            frame()
            ShadowAudioTrack.setRoutedDevice(null)
            main.idle()
            assertEquals("", labels.last())
            frame()
            SystemClock.sleep(3000)
            frame()
            ShadowAudioTrack.setRoutedDevice(speaker)
            main.idle()
            assertEquals("内置扬声器", labels.last())
            frame()
            gain = 0.75f
            ShadowAudioTrack.setRoutedDevice(null)
            ShadowAudioTrack.setRoutedDevice(le)
            main.idle()
            assertTrue(labels.last().startsWith("蓝牙 LE · "))
            frame()
            assertEquals(5, peaks.size)
        }
        main.idle()
        ShadowAudioTrack.setRoutedDevice(null)
        assertTrue(main.isIdle)
    }

    @Suppress("DEPRECATION")
    @Test fun foregroundServiceWaitsForMissingNetwork() {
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
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                service.foregroundServiceType)
            val intent = shadowOf(shadowOf(service).lastForegroundNotification.contentIntent).savedIntent
            val flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(flags, intent.flags and flags)
            await { ReceiverService.status.value.phase == Phase.WAITING }
            assertEquals("", ReceiverService.status.value.address)
            assertTrue(RecordingSession.latest.subtitle!!.contains("Wi-Fi"))
            val wake = ShadowPowerManager.getLatestWakeLock()
            assertEquals("PadEar:audio", shadowOf(wake).tag)
            assertEquals(1, shadowOf(wake).timesHeld)
            assertTrue(wake.isHeld)
            service.onStartCommand(Intent(ReceiverService.STOP), 0, 2)
            await { !wake.isHeld }
        } finally {
            controller.destroy()
        }
    }
}
