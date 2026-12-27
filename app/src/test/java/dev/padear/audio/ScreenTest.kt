package dev.padear.audio

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun showsCodeAndLocksSettingsWhileWaiting() {
        var stop = false
        var settings = false
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(
                    Status(phase = Phase.WAITING, address = "192.168.1.27", code = "ABCDEFGH2345"),
                    false, false, "跟随系统", {}, {}, {}, {}, {}, { stop = true },
                    batteryExempt = false, onBatterySettings = { settings = true },
                )
            }
        }
        ui.onNodeWithText("192.168.1.27").assertIsDisplayed()
        ui.onNodeWithText("ABCD EFGH 2345").assertIsDisplayed()
        ui.onNodeWithText("蓝牙直连").assertIsNotEnabled()
        ui.onNodeWithText("后台保活").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("建议允许后台运行，防锁屏断连").performScrollTo().performClick()
        assertTrue(settings)
        ui.onNodeWithText("停止接收").performScrollTo().performClick()
        assertTrue(stop)
    }

    @Test @Config(qualifiers = "zh-rCN-w1080dp-h680dp-land-mdpi")
    fun tabletShowsRouteAndVolume() {
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(
                    Status(phase = Phase.PLAYING, peer = "192.168.1.91", playingOn = "蓝牙 · Headphones"),
                    false, false, "跟随系统", {}, {}, {}, {}, {}, {},
                    batteryExempt = true, onBatterySettings = {},
                )
            }
        }
        ui.onNodeWithText("播放缓冲").assertIsDisplayed()
        ui.onNodeWithText("蓝牙 · Headphones").assertIsDisplayed()
        ui.onNodeWithText("来自 192.168.1.91").assertIsDisplayed()
        ui.onNodeWithText("应用音量").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("已忽略电池优化").performScrollTo().assertIsDisplayed()
    }
}
