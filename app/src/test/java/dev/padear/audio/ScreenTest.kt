package dev.padear.audio

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun showsVersionAndOnlyAvailablePlaybackMeasurements() {
        val current = mutableStateOf(Status(phase = Phase.PLAYING, bufferMs = 18, outputLatencyMs = 180))
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(current.value, false, false, {}, {}, {}, {}, {}, false, {}, version = "1.4.0")
            }
        }
        ui.onNodeWithText("PadEar  ·  v1.4.0").assertIsDisplayed()
        ui.onNodeWithText("端内缓冲 18 ms  ·  系统输出 ~180 ms").assertIsDisplayed()
        ui.runOnIdle { current.value = current.value.copy(outputLatencyMs = -1) }
        ui.onNodeWithText("端内缓冲 18 ms").assertIsDisplayed()
        ui.onNodeWithText("系统输出", substring = true).assertDoesNotExist()
        ui.runOnIdle { current.value = current.value.copy(phase = Phase.STANDBY) }
        ui.onNodeWithText("端内缓冲", substring = true).assertDoesNotExist()
    }

    @Test fun volumeSliderTracksExternalChangesBoostAndResetDuringPlayback() {
        val volume = mutableFloatStateOf(1f)
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(Status(phase = Phase.PLAYING), false, false, {}, {}, {}, {}, {}, false, {},
                    volume = volume.floatValue, onVolume = { volume.floatValue = it })
            }
        }
        val slider = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.performScrollTo().assertRangeInfoEquals(ProgressBarRangeInfo(1f, 0f..4f))
        ui.onNodeWithText("100%").assertIsDisplayed()
        ui.onNodeWithText("默认 100%").assertDoesNotExist()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0f)) }
        ui.onNodeWithText("0%").assertIsDisplayed()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(4f)) }
        ui.onNodeWithText("400% · 增益").assertIsDisplayed()
        ui.runOnIdle { volume.floatValue = 2.4f }
        slider.assertRangeInfoEquals(ProgressBarRangeInfo(2.4f, 0f..4f))
        ui.onNodeWithText("240% · 增益").assertIsDisplayed()
        ui.onNodeWithText("默认 100%").performClick()
        slider.assertRangeInfoEquals(ProgressBarRangeInfo(1f, 0f..4f))
        ui.onNodeWithText("默认 100%").assertDoesNotExist()
        ui.onNodeWithText("100%").assertIsDisplayed()
    }

    @Test fun mixSwitchRemainsAvailableInStandbyAndPlayback() {
        val mixed = mutableStateOf(true)
        val phase = mutableStateOf(Phase.STANDBY)
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(Status(phase = phase.value), false, false, {}, {}, {}, {}, {}, false, {},
                    mixAudio = mixed.value, onMixAudio = { mixed.value = it })
            }
        }
        val toggle = ui.onNodeWithText("与其他应用同时播放")
        toggle.performScrollTo().assertIsOn().performClick()
        toggle.assertIsOff()
        ui.runOnIdle { phase.value = Phase.PLAYING }
        toggle.performScrollTo().assertIsOff().performClick()
        toggle.assertIsOn()
        ui.onNodeWithText("不抢占也不让出音频焦点，可与平板应用同时出声").assertIsDisplayed()
    }

    @Test fun activityRestoresAndSavesAudioControlsBeforeReceiving() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        prefs.volume = 2.4f
        prefs.mixAudio = false
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            ui.waitForIdle()
            assertEquals(2.4f, ReceiverService.volume.value, 0f)
            ui.onNodeWithText("240% · 增益").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("默认 100%").performClick()
            ui.onNodeWithText("与其他应用同时播放").performScrollTo().assertIsOff().performClick()
            ui.waitForIdle()
            assertEquals(1f, ReceiverService.volume.value, 0f)
            assertEquals(1f, Prefs(app).volume, 0f)
            assertTrue(Prefs(app).mixAudio)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun showsCodeAndLocksSettingsWhileWaiting() {
        var stop = false
        var settings = false
        var reset = false
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(
                    Status(phase = Phase.WAITING, address = "192.168.1.27", code = "ABCDEFGH2345"),
                    false, false, {}, {}, {}, {}, { stop = true },
                    batteryExempt = false, onBatterySettings = { settings = true }, onReset = { reset = true },
                )
            }
        }
        ui.onNodeWithText("可在电脑端直接搜索配对，或手动输入配对码").assertIsDisplayed()
        ui.onNodeWithText("192.168.1.27").assertIsDisplayed()
        ui.onNodeWithText("ABCD EFGH 2345").assertIsDisplayed()
        ui.onNodeWithText("重置").performClick()
        assertTrue(reset)
        ui.onNodeWithText("蓝牙直连").assertIsNotEnabled()
        ui.onNodeWithText("输出设备跟随系统设置").performScrollTo().assertHasNoClickAction()
        ui.onNodeWithText("后台保活").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("建议允许后台运行，防锁屏断连").performScrollTo().performClick()
        assertTrue(settings)
        ui.onNodeWithText("停止接收").performScrollTo().performClick()
        assertTrue(stop)
    }

    @Test fun pairingDialogShowsTheRequesterAndLeadingZerosAndForwardsBothChoices() {
        val answers = mutableListOf<Boolean>()
        ui.setContent {
            MaterialTheme {
                PairDialog(PairRequest("Desk", "10.29.1.2", "0482")) { answers.add(it) }
            }
        }
        ui.onNodeWithText("Desk（10.29.1.2）请求连接本机").assertIsDisplayed()
        ui.onNodeWithText("0482").assertIsDisplayed()
        ui.onNodeWithText("拒绝").performClick()
        ui.onNodeWithText("允许并记住").performClick()
        assertEquals(listOf(false, true), answers)
    }

    @Test fun autoStartIsOptInAndStartsLanOncePerLaunch() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        for (enabled in listOf(false, true)) {
            prefs.autoStart = enabled
            val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                ui.waitForIdle()
                val started = shadowOf(app).nextStartedService
                if (enabled) {
                    assertEquals(ReceiverService::class.java.name, started.component!!.className)
                    assertNull(started.getStringExtra(ReceiverService.COMPUTER))
                } else assertNull(started)
                activity.pause().resume()
                ui.waitForIdle()
                assertNull(shadowOf(app).nextStartedService)
            } finally {
                activity.pause().stop().destroy()
            }
        }
    }

    @Test fun pausedReceiverHasAResumeButtonWithoutStopping() {
        var resumed = false
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(
                    Status(phase = Phase.STANDBY, yielded = true, peer = "电脑"),
                    false, false, {}, {}, {}, {}, {},
                    batteryExempt = false, onBatterySettings = {}, onResumeAudio = { resumed = true },
                )
            }
        }
        ui.onNodeWithText("输出设备跟随系统设置").performScrollTo().assertHasNoClickAction()
        ui.onNodeWithText("恢复接收").performScrollTo().performClick()
        assertTrue(resumed)
        ui.onNodeWithText("停止接收").performScrollTo().assertIsDisplayed()
    }

    @Test fun backgroundDialogShowsStepsAndOptionalOverlay() {
        var details = false
        ui.setContent {
            MaterialTheme {
                BackgroundDialog(false, {}, { details = true }, false, {}, false, {}, "昨天 · 断开", {})
            }
        }
        for (label in listOf("昨天 · 断开", "申请忽略电池优化", "ColorOS 17 · 一加平板", "打开应用时自动开始接收",
            "1px 透明窗强力保活")) ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("打开应用详情").performScrollTo().performClick()
        assertTrue(details)
    }

    @Test @Config(qualifiers = "zh-rCN-w1080dp-h680dp-land-mdpi")
    fun tabletShowsReadOnlySystemOutputAndVolume() {
        var settings = false
        ui.setContent {
            MaterialTheme {
                ReceiverScreen(
                    Status(phase = Phase.PLAYING, peer = "192.168.1.91", playingOn = "蓝牙 · Headphones"),
                    false, false, {}, {}, { settings = true }, {}, {},
                    batteryExempt = true, onBatterySettings = {},
                )
            }
        }
        ui.onNodeWithText("播放缓冲").assertIsDisplayed()
        ui.onNodeWithText("当前输出").assertIsDisplayed()
        ui.onNodeWithText("蓝牙 · Headphones").assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithText("蓝牙设置").performClick()
        assertTrue(settings)
        ui.onNodeWithText("来自 192.168.1.91").assertIsDisplayed()
        ui.onNodeWithText("应用音量").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("已忽略电池优化").performScrollTo().assertIsDisplayed()
    }
}
