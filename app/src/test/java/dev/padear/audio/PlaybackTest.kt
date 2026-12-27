package dev.padear.audio

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.net.ConnectivityManager
import android.os.Looper
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack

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

    @Test fun foregroundServiceStopsAndExplainsMissingNetwork() {
        val controller = Robolectric.buildService(ReceiverService::class.java).create()
        try {
            val service = controller.get()
            shadowOf(service.getSystemService(ConnectivityManager::class.java)!!).clearAllNetworks()
            service.onStartCommand(Intent(service, ReceiverService::class.java), 0, 1)
            val deadline = System.nanoTime() + 2_000_000_000
            while (ReceiverService.status.value.running && System.nanoTime() < deadline) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(Phase.IDLE, ReceiverService.status.value.phase)
            assertTrue(ReceiverService.status.value.message.contains("Wi-Fi"))
        } finally {
            controller.destroy()
        }
    }
}
