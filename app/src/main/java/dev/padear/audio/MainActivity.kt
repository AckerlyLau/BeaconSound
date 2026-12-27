package dev.padear.audio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private var outputs by mutableStateOf<List<AudioDeviceInfo>>(emptyList())
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { outputs = audio.outputs() }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { outputs = audio.outputs() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Teal, surface = Color.White)) {
                App()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        outputs = audio.outputs()
        audio.registerAudioDeviceCallback(devices, null)
    }

    override fun onStop() {
        audio.unregisterAudioDeviceCallback(devices)
        super.onStop()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun settings() {
        try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: Exception) { toast("请在系统设置中打开蓝牙") }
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
    private fun App() {
        val status by ReceiverService.status.collectAsStateWithLifecycle()
        var bluetooth by rememberSaveable { mutableStateOf(status.bluetooth) }
        var stable by rememberSaveable { mutableStateOf(status.stable) }
        var selected by rememberSaveable { mutableIntStateOf(status.deviceId) }
        var dialog by rememberSaveable { mutableStateOf("") }
        var paired by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
        val preferred = outputs.firstOrNull { it.id == selected }
        val active = status.running

        fun start(computer: String? = null) {
            if (selected != 0 && preferred == null) {
                toast("之前选定的播放设备已断开，请重新选择")
                dialog = "outputs"
                return
            }
            val service = Intent(this, ReceiverService::class.java)
                .putExtra(ReceiverService.STABLE, stable)
                .putExtra(ReceiverService.DEVICE, selected)
            if (computer != null) service.putExtra(ReceiverService.COMPUTER, computer)
            startForegroundService(service)
        }

        fun chooseSource() {
            if (!bluetooth) {
                if (Build.VERSION.SDK_INT >= 37 &&
                    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
                ) toast("请在系统应用设置中允许声桥访问本地网络")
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
                startService(Intent(this, ReceiverService::class.java).setAction(ReceiverService.STOP))
                return
            }
            val permissions = buildList {
                if (bluetooth && Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                if (!bluetooth && Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (permissions.isEmpty()) chooseSource() else ask.launch(permissions.toTypedArray())
        }

        ReceiverScreen(
            status, bluetooth, stable,
            if (selected == 0) "跟随系统" else preferred?.label() ?: "设备已断开",
            onTransport = { bluetooth = it }, onBuffer = { stable = it },
            onOutput = { dialog = "outputs" }, onSettings = ::settings,
            onHelp = { dialog = "help" }, onToggle = ::toggle,
        )

        if (dialog.isNotEmpty()) {
            val help = dialog == "help"
            val output = dialog == "outputs"
            AlertDialog(
                onDismissRequest = { dialog = "" },
                containerColor = Color.White,
                title = { Text(when { help -> "连接指南"; output -> "优先播放设备"; else -> "选择已配对的电脑" }) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        when {
                            help -> Text(
                                "1   在安卓系统中连接耳机，确认它能播放媒体声音。\n\n" +
                                "2   电脑与本机连入同一局域网，点「开始接收」。\n\n" +
                                "3   在 Windows 打开 PadEar.exe，输入这里显示的地址和连接码，点「开始发送」。\n\n" +
                                "电脑会同时播放当前默认输出的声音。如遇卡顿，可停止接收后改为「稳定」。\n\n" +
                                "没有局域网时，可先将电脑和本机蓝牙配对，再在两端选择「蓝牙直连」。",
                                lineHeight = 23.sp,
                            )
                            output -> {
                                Option("跟随系统", selected == 0) { selected = 0; dialog = "" }
                                outputs.forEach { device ->
                                    Option(device.label(), selected == device.id) {
                                        selected = device.id
                                        dialog = ""
                                    }
                                }
                                Text("系统决定最终播放位置。接收中可查看实际输出。", color = Muted, fontSize = 13.sp)
                            }
                            else -> {
                                if (paired.isEmpty()) Text("请先去蓝牙设置与电脑配对，返回后再次开始接收。")
                                paired.forEach { (name, mac) ->
                                    Option("$name  ·  ${mac.takeLast(5)}", false) {
                                        dialog = ""
                                        start(mac)
                                    }
                                }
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

@Composable
private fun Option(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), color = if (selected) Teal else Ink, fontSize = 16.sp)
        if (selected) Text("已选", color = Teal)
    }
}
