package dev.padear.audio

import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.net.NetworkInterface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackTest {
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
