package dev.padear.audio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val prefs by lazy { Prefs(this) }
    @Suppress("DEPRECATION")
    private val version by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }
        catch (_: PackageManager.NameNotFoundException) { "" }
    }
    private var overlayEnabled by mutableStateOf(false)
    private var requestingOverlay = false
    private var batteryExempt by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        ReceiverService.volume.value = prefs.volume
        val interrupted = prefs.detectInterrupted(ReceiverService.status.value.running)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Teal, surface = Color.White)) {
                App(savedInstanceState == null || interrupted, interrupted)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ReceiverService.appVisible = true
    }

    override fun onStop() {
        ReceiverService.appVisible = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val allowed = Settings.canDrawOverlays(this)
        updateOverlay(allowed && (prefs.overlay || requestingOverlay))
        requestingOverlay = false
        batteryExempt = getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun settings() {
        try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: Exception) { toast("请在系统设置中打开蓝牙") }
    }

    private fun control(action: String) {
        startService(Intent(this, ReceiverService::class.java).setAction(action))
    }

    private fun appDetails() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        catch (_: RuntimeException) { toast("请在系统设置中打开声桥应用详情") }
    }

    private fun updateOverlay(enabled: Boolean) {
        overlayEnabled = enabled
        if (prefs.overlay == enabled) return
        prefs.overlay = enabled
        if (ReceiverService.status.value.running) control(ReceiverService.OVERLAY)
    }

    private fun changeOverlay(enabled: Boolean) {
        if (!enabled || Settings.canDrawOverlays(this)) return updateOverlay(enabled)
        try {
            requestingOverlay = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null)))
        } catch (_: RuntimeException) {
            requestingOverlay = false
            toast("请在系统设置中允许声桥显示在其他应用上层")
        }
    }

    @SuppressLint("BatteryLife")
    private fun batterySettings() {
        val app = Uri.fromParts("package", packageName, null)
        val choices = buildList {
            if (!batteryExempt) {
                add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app))
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
        }
        for (intent in choices) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Some device vendors omit the system battery settings screens.
            }
        }
        toast("请在系统应用设置中允许声桥后台运行")
    }

    @SuppressLint("MissingPermission")
    private fun computers(): List<Pair<String, String>> {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            toast("请先打开蓝牙并与电脑配对")
            return emptyList()
        }
        return adapter.bondedDevices.map { (it.name ?: it.address) to it.address }.sortedBy { it.first }
    }

    @Composable
    private fun App(opened: Boolean, interrupted: Boolean) {
        val status by ReceiverService.status.collectAsStateWithLifecycle()
        val volume by ReceiverService.volume.collectAsStateWithLifecycle()
        var mixAudio by remember { mutableStateOf(prefs.mixAudio) }
        var bluetooth by rememberSaveable { mutableStateOf(status.bluetooth) }
        var stable by rememberSaveable { mutableStateOf(status.stable) }
        var dialog by rememberSaveable { mutableStateOf("") }
        var rememberCode by remember(status.running) { mutableStateOf(prefs.rememberCode) }
        var autoStart by remember { mutableStateOf(prefs.autoStart) }
        var paired by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
        val active = status.running
        LaunchedEffect(active, status.bluetooth) { if (active) bluetooth = status.bluetooth }
        var idleCode by remember(active, rememberCode) {
            mutableStateOf(if (active) "" else prefs.pairingCode())
        }

        fun start(computer: String? = null) {
            val service = Intent(this, ReceiverService::class.java)
                .putExtra(ReceiverService.STABLE, stable)
            if (computer != null) service.putExtra(ReceiverService.COMPUTER, computer)
            else if (!rememberCode) service.putExtra(ReceiverService.TEMP_CODE, idleCode)
            try {
                startForegroundService(service)
            } catch (_: RuntimeException) {
                toast("无法启动接收，请回到应用前台并检查权限")
            }
        }

        fun localAllowed() = Build.VERSION.SDK_INT < 37 ||
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

        LaunchedEffect(Unit) {
            if (interrupted) dialog = "background"
            if (opened && autoStart && !active && localAllowed()) {
                bluetooth = false
                start()
            }
        }

        fun chooseSource() {
            if (!bluetooth) {
                if (!localAllowed()) toast("请在系统应用设置中允许声桥访问本地网络")
                else start()
            } else if (Build.VERSION.SDK_INT >= 31 &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                toast("蓝牙直连需要附近设备权限，局域网模式无需此权限")
            } else {
                paired = computers()
                dialog = "computers"
            }
        }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            chooseSource()
        }
        fun toggle() {
            if (active) {
                control(ReceiverService.STOP)
                return
            }
            val permissions = buildList {
                if (bluetooth && Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (permissions.isEmpty()) chooseSource() else ask.launch(permissions.toTypedArray())
        }

        ReceiverScreen(
            if (active) status else status.copy(code = idleCode), bluetooth, stable,
            onTransport = { bluetooth = it }, onBuffer = { stable = it },
            onSettings = ::settings,
            onHelp = { dialog = "help" }, onToggle = ::toggle,
            batteryExempt = batteryExempt, onBatterySettings = { dialog = "background" },
            onReset = { if (active) control(ReceiverService.RESET) else idleCode = prefs.resetCode() },
            onResumeAudio = { control(ReceiverService.RESUME) },
            version = version, rememberCode = rememberCode, onRememberCode = { prefs.rememberCode = it; rememberCode = it },
            volume = volume, onVolume = { ReceiverService.volume.value = it; prefs.volume = it },
            mixAudio = mixAudio, onMixAudio = {
                mixAudio = it
                prefs.mixAudio = it
                if (ReceiverService.status.value.running) control(ReceiverService.MIX_AUDIO)
            },
        )

        val request = status.request
        if (request != null) {
            key(request) { PairDialog(request, request::decide) }
        } else if (dialog == "background") {
            BackgroundDialog(batteryExempt, ::batterySettings, ::appDetails, autoStart,
                { prefs.autoStart = it; autoStart = it }, overlayEnabled, ::changeOverlay,
                prefs.lastStop, onDismiss = { dialog = "" })
        } else if (dialog.isNotEmpty()) {
            val help = dialog == "help"
            AlertDialog(
                onDismissRequest = { dialog = "" },
                containerColor = Color.White,
                title = { Text(if (help) "连接指南" else "选择已配对的电脑") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (help) {
                            Text(
                                "1   声音跟随本机系统媒体输出。可以随时切换耳机或扬声器，电脑连接会保持。\n\n" +
                                "2   电脑与本机连入同一局域网，点「开始接收」。\n\n" +
                                "3   电脑点「搜索配对」选择本机，或填本机地址点「请求配对」。核对两端 4 位数字，一致后点「允许并记住」。也可手动输入配对码。\n\n" +
                                "电脑停止发送后，本机会继续等待，配对码仍然有效。不再使用时请点「停止接收」以节省电量。\n\n" +
                                "两端记住配对码后可自动重连。重置配对码会让旧电脑失效。电脑无声时可自动释放音频通道。\n\n" +
                                "两端选择「蓝牙直连」并选中已配对的对方，声桥会通过蓝牙交换连接信息，优先使用局域网，不通时用蓝牙播放。",
                                lineHeight = 23.sp,
                            )
                        } else {
                            if (paired.isEmpty()) Text("请先去蓝牙设置与电脑配对，返回后再次开始接收。")
                            paired.forEach { (name, mac) ->
                                Text("$name  ·  ${mac.takeLast(5)}", color = Ink, fontSize = 16.sp,
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        dialog = ""
                                        start(mac)
                                    }.padding(vertical = 15.dp))
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = "" }) { Text("关闭") } },
                dismissButton = { TextButton(onClick = { dialog = ""; settings() }) { Text("蓝牙设置") } },
            )
        }
    }
}
