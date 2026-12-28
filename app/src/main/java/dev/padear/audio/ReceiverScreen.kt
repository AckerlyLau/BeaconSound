package dev.padear.audio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal val Teal = Color(0xff006855)
internal val Ink = Color(0xff132e34)
internal val Muted = Color(0xff52676a)
private val Mint = Color(0xff87f2c9)
private val Paper = Color(0xfff3f6f5)
private val CardShape = RoundedCornerShape(25.dp)

@Composable
internal fun ReceiverScreen(
    status: Status, bluetooth: Boolean, stable: Boolean,
    onTransport: (Boolean) -> Unit, onBuffer: (Boolean) -> Unit,
    onSettings: () -> Unit, onHelp: () -> Unit, onToggle: () -> Unit,
    batteryExempt: Boolean, onBatterySettings: () -> Unit,
    onReset: () -> Unit = {}, onResumeAudio: () -> Unit = {},
    rememberCode: Boolean = true, onRememberCode: (Boolean) -> Unit = {},
    version: String = "",
    volume: Float = 1f, onVolume: (Float) -> Unit = {},
    mixAudio: Boolean = true, onMixAudio: (Boolean) -> Unit = {},
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
        val wide = maxWidth >= 760.dp
        val pad = if (wide) 32.dp else 18.dp
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = if (wide) 1040.dp else 552.dp)
                .fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = pad)
                .padding(top = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_padear), null, Modifier.size(38.dp), tint = Color.Unspecified)
                Spacer(Modifier.width(11.dp))
                Text("声桥", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                val subtitle = if (version.isBlank()) "PadEar" else "PadEar  ·  v${version.removePrefix("v")}"
                Text(subtitle, Modifier.weight(1f).padding(start = 8.dp), color = Muted, fontSize = 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = onHelp) { Text("连接指南", color = Teal) }
            }
            val hero = @Composable { Monitor(status, bluetooth, stable, onToggle, onReset, onResumeAudio) }
            val controls = @Composable {
                Controls(status, bluetooth, stable, onTransport, onBuffer, onSettings,
                    batteryExempt, onBatterySettings, rememberCode, onRememberCode,
                    volume, onVolume, mixAudio, onMixAudio)
            }
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Box(Modifier.weight(1.1f)) { hero() }
                    Box(Modifier.weight(1f)) { controls() }
                }
            } else {
                hero()
                controls()
            }
        }
    }
}

@Composable
private fun Monitor(
    status: Status, bluetooth: Boolean, stable: Boolean, toggle: () -> Unit,
    reset: () -> Unit, resumeAudio: () -> Unit,
) {
    val playing = status.phase == Phase.PLAYING
    val waiting = status.phase == Phase.WAITING
    val label = when (status.phase) {
        Phase.IDLE -> "准备接收"
        Phase.STARTING -> "正在启动"
        Phase.WAITING -> "等待电脑连接"
        Phase.STANDBY -> if (status.yielded) "已暂停接收" else "已连接"
        Phase.PLAYING -> if (status.paused) "暂时静音" else "正在接收"
    }
    Column(
        Modifier.fillMaxWidth().clip(CardShape)
            .background(Brush.linearGradient(listOf(Color(0xff112a33), Color(0xff123e40))))
            .padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(if (status.running) Mint else Color(0xff91aaa9), CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Text(if (bluetooth) "蓝牙直连" else "局域网", fontSize = 13.sp, color = Mint)
        }
        if (!bluetooth && (waiting || !status.running) && status.code.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                if (waiting) {
                    Text("本机地址", color = Color(0xffbed6d5), fontSize = 13.sp)
                    ConnectionField(status.address.ifBlank { "等待局域网" })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("手动配对码", Modifier.weight(1f), color = Color(0xffbed6d5), fontSize = 13.sp)
                    TextButton(onClick = reset) { Text("重置", color = Mint) }
                }
                ConnectionField(status.code.chunked(4).joinToString(" "))
            }
        } else {
            Wave(playing)
            Text(
                when {
                    playing || status.phase == Phase.STANDBY -> "来自 ${status.peer}"
                    waiting -> "本机 · ${status.address}"
                    bluetooth -> "通过蓝牙接收电脑声音"
                    else -> "在本机播放电脑声音"
                }, fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 20.sp,
                textAlign = TextAlign.Center,
            )
        }
        val hint = when {
            status.message.isNotEmpty() -> status.message
            playing && bluetooth -> "Opus  ·  48 kHz  ·  立体声"
            playing -> "PCM  ·  48 kHz  ·  立体声  ·  " + if (stable) "稳定" else "低延迟"
            waiting && bluetooth -> "在 ${status.peer} 上选择本机，优先局域网，不通时用蓝牙"
            waiting -> "可在电脑端直接搜索配对，或手动输入配对码"
            bluetooth -> "与电脑蓝牙配对后，优先用局域网，不通时自动用蓝牙"
            else -> "请将两台设备连入同一局域网"
        }
        Text(hint, color = if (status.message.isEmpty() || waiting) Color(0xffbed6d5) else Color(0xffffd5a7),
            fontSize = 14.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
        if (playing && status.bufferMs >= 0) {
            val output = if (status.outputLatencyMs > 0) "  ·  系统输出 ~${status.outputLatencyMs} ms" else ""
            Text("端内缓冲 ${status.bufferMs} ms$output", color = Mint, fontSize = 14.sp,
                textAlign = TextAlign.Center)
        }
        if (status.yielded) {
            Button(onClick = resumeAudio, colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Ink)) {
                Text("恢复接收")
            }
        }
        Button(
            onClick = toggle, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (status.running) Color(0x22ffffff) else Mint,
                contentColor = if (status.running) Color.White else Ink,
            ), shape = RoundedCornerShape(16.dp),
        ) {
            if (status.running) {
                Box(Modifier.size(12.dp).background(Color.White, RoundedCornerShape(3.dp)))
            } else Icon(painterResource(R.drawable.ic_wave), null, Modifier.size(21.dp))
            Spacer(Modifier.width(10.dp))
            Text(if (status.running) "停止接收" else "开始接收", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ConnectionField(value: String) {
    Text(value, color = Mint, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
        fontSize = 23.sp, lineHeight = 31.sp)
}

@Composable
private fun Wave(playing: Boolean) {
    val history by ReceiverService.history.collectAsStateWithLifecycle()
    Canvas(Modifier.fillMaxWidth().height(90.dp).padding(vertical = 6.dp)) {
        val step = size.width / history.size
        history.forEachIndexed { i, peak ->
            val x = (i + .5f) * step
            val t = (i + .5f) / history.size
            val envelope = 1f - abs(2f * t - 1f)
            val amplitude = if (playing) sqrt(peak) else
                envelope * (.3f + .65f * abs(sin(i * .51f))) * (.74f + .26f * sin(i * .82f))
            val h = maxOf(2.dp.toPx(), amplitude * size.height * .48f)
            drawLine(Mint.copy(alpha = if (playing) .93f else .32f + envelope * .68f),
                Offset(x, center.y - h), Offset(x, center.y + h), step * .45f, StrokeCap.Round)
        }
    }
}

@Composable
private fun Controls(
    status: Status, bluetooth: Boolean, stable: Boolean,
    onTransport: (Boolean) -> Unit, onBuffer: (Boolean) -> Unit,
    onSettings: () -> Unit,
    batteryExempt: Boolean, onBatterySettings: () -> Unit,
    rememberCode: Boolean, onRememberCode: (Boolean) -> Unit,
    volume: Float, onVolume: (Float) -> Unit,
    mixAudio: Boolean, onMixAudio: (Boolean) -> Unit,
) {
    val enabled = !status.running
    Column(Modifier.fillMaxWidth().background(Color.White, CardShape).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        Text("传输方式", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Choice("局域网", "蓝牙直连", bluetooth, enabled, onTransport)
        if (!bluetooth) {
            if (enabled) SettingSwitch("记住配对码", rememberCode, onRememberCode)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("播放缓冲", color = Muted, fontSize = 14.sp)
                Spacer(Modifier.width(20.dp))
                Choice("低延迟", "稳定", stable, enabled, onBuffer)
            }
        }
        HorizontalDivider(color = Color(0xffedf0ef))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (status.phase == Phase.PLAYING && status.playingOn.isNotBlank()) {
                    Text("当前输出", color = Muted, fontSize = 13.sp)
                    Text(status.playingOn, color = Ink, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    Text("输出设备跟随系统设置", color = Muted, fontSize = 14.sp)
                }
            }
            TextButton(onClick = onSettings) { Text("蓝牙设置", color = Teal) }
        }
        Column {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("应用音量", Modifier.weight(1f), color = Muted, fontSize = 14.sp)
                if (abs(volume - 1f) > 0.005f) {
                    TextButton(onClick = { onVolume(1f) }) { Text("默认 100%", color = Teal) }
                }
                val percent = "${(volume * 100).roundToInt()}%"
                Text(if (volume > 1f) "$percent · 增益" else percent, color = Ink, fontSize = 14.sp)
            }
            // Keep the thumb controlled by the same value as the percentage and reset button.
            @Suppress("DEPRECATION")
            Slider(value = volume, onValueChange = onVolume, valueRange = 0f..4f,
                colors = SliderDefaults.colors(thumbColor = Teal, activeTrackColor = Teal,
                    inactiveTrackColor = Color(0xffdbe8e5)))
        }
        SettingSwitch("与其他应用同时播放", mixAudio, onMixAudio,
            "不抢占也不让出音频焦点，可与平板应用同时出声")
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onBatterySettings).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("后台保活", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text(if (batteryExempt) "已忽略电池优化" else "建议允许后台运行，防锁屏断连",
                    color = Muted, fontSize = 13.sp)
            }
            Text("设置  ›", color = Teal, fontSize = 14.sp)
        }
    }
}

@Composable
private fun Choice(first: String, second: String, right: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(14.dp)).padding(4.dp)) {
        listOf(first, second).forEachIndexed { index, label ->
            val selected = (index == 1) == right
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                    .background(if (selected) Color(0xffc7f4e3) else Color.Transparent)
                    .clickable(enabled = enabled) { select(index == 1) }
                    .heightIn(min = 42.dp).padding(4.dp), contentAlignment = Alignment.Center,
            ) {
                Text(label, fontSize = 14.sp, color = if (selected) Teal else Muted,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun SettingSwitch(text: String, checked: Boolean, onChange: (Boolean) -> Unit, hint: String = "") {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(text, color = Ink, fontSize = 15.sp)
            if (hint.isNotEmpty()) Text(hint, color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun BackgroundDialog(
    batteryExempt: Boolean, onBattery: () -> Unit, onDetails: () -> Unit,
    autoStart: Boolean, onAutoStart: (Boolean) -> Unit,
    overlay: Boolean, onOverlay: (Boolean) -> Unit, lastStop: String, onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Color.White,
        title = { Text("后台保活") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (lastStop.isNotEmpty()) {
                    Text("上次停止 / 断开记录", color = Ink, fontWeight = FontWeight.Medium)
                    Text(lastStop, color = Muted)
                    HorizontalDivider()
                }
                if (batteryExempt) Text("已忽略电池优化", color = Teal)
                else OutlinedButton(onClick = onBattery) { Text("申请忽略电池优化") }
                Text("ColorOS 17 · 一加平板", fontWeight = FontWeight.Medium, color = Ink)
                Text("1  打开应用详情 → 耗电管理，允许完全后台行为。\n" +
                    "2  允许自启动。\n3  在最近任务中，点声桥卡片右上角锁定。", color = Muted)
                OutlinedButton(onClick = onDetails) { Text("打开应用详情") }
                HorizontalDivider()
                SettingSwitch("打开应用时自动开始接收", autoStart, onAutoStart)
                SettingSwitch("1px 透明窗强力保活", overlay, onOverlay)
                Text("可选，默认关闭。仅接收期间生效，系统可能提示“正在其他应用上方显示”。",
                    color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

@Composable
internal fun PairDialog(request: PairRequest, onDecision: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDecision(false) },
        containerColor = Color.White,
        title = { Text("确认电脑配对") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${request.name}（${request.ip}）请求连接本机", color = Ink, lineHeight = 22.sp)
                Text("核对码", color = Muted, modifier = Modifier.padding(top = 20.dp))
                Text(request.sas, fontSize = 40.sp, lineHeight = 52.sp, fontFamily = FontFamily.Monospace,
                    letterSpacing = 5.sp, fontWeight = FontWeight.Bold, color = Teal)
                Text("请核对电脑上的 4 位数字。仅在本人发起请求且数字一致时允许，配对后这台电脑可自动连接。",
                    color = Muted, lineHeight = 21.sp, modifier = Modifier.padding(top = 12.dp))
            }
        },
        dismissButton = { TextButton(onClick = { onDecision(false) }) { Text("拒绝") } },
        confirmButton = { Button(onClick = { onDecision(true) }) { Text("允许并记住") } },
    )
}
