package dev.padear.audio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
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
    status: Status, bluetooth: Boolean, stable: Boolean, preferred: String,
    onTransport: (Boolean) -> Unit, onBuffer: (Boolean) -> Unit, onOutput: () -> Unit,
    onSettings: () -> Unit, onHelp: () -> Unit, onToggle: () -> Unit,
    batteryExempt: Boolean, onBatterySettings: () -> Unit,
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
                Text("  PadEar", color = Muted, fontSize = 17.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onHelp) { Text("连接指南", color = Teal) }
            }
            val hero = @Composable { Monitor(status, bluetooth, stable, onToggle) }
            val controls = @Composable {
                Controls(status, bluetooth, stable, preferred, onTransport, onBuffer, onOutput, onSettings,
                    batteryExempt, onBatterySettings)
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
private fun Monitor(status: Status, bluetooth: Boolean, stable: Boolean, toggle: () -> Unit) {
    val playing = status.phase == Phase.PLAYING
    val waiting = status.phase == Phase.WAITING
    val label = when (status.phase) {
        Phase.IDLE -> "准备接收"
        Phase.STARTING -> "正在启动"
        Phase.WAITING -> "等待电脑连接"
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
        if (waiting && !bluetooth) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                ConnectionField("本机地址", status.address)
                Spacer(Modifier.height(12.dp))
                ConnectionField("本次连接码", status.code.chunked(4).joinToString(" "))
            }
        } else {
            Wave(playing)
            Text(
                when {
                    playing -> "来自 ${status.peer}"
                    waiting -> "本机 · ${status.address}"
                    bluetooth -> "通过蓝牙接收电脑声音"
                    else -> "让电脑声音在耳机里播放"
                }, fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 20.sp,
                textAlign = TextAlign.Center,
            )
        }
        val hint = when {
            status.message.isNotEmpty() -> status.message
            playing && bluetooth -> "Opus  ·  48 kHz  ·  立体声"
            playing -> "PCM  ·  48 kHz  ·  立体声  ·  " + if (stable) "稳定" else "低延迟"
            waiting && bluetooth -> "在 ${status.peer} 上打开 PadEar，选择本机"
            waiting -> "在 Windows 版 PadEar 中输入以上信息"
            bluetooth -> "先在蓝牙设置中与 Windows 电脑配对"
            else -> "请将两台设备连入同一局域网"
        }
        Text(hint, color = if (status.message.isEmpty() || waiting) Color(0xffbed6d5) else Color(0xffffd5a7),
            fontSize = 14.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(1.dp))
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
private fun ConnectionField(label: String, value: String) {
    Text(label, color = Color(0xffbed6d5), fontSize = 13.sp)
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
    status: Status, bluetooth: Boolean, stable: Boolean, preferred: String,
    onTransport: (Boolean) -> Unit, onBuffer: (Boolean) -> Unit,
    onOutput: () -> Unit, onSettings: () -> Unit,
    batteryExempt: Boolean, onBatterySettings: () -> Unit,
) {
    val enabled = !status.running
    val volume by ReceiverService.volume.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().background(Color.White, CardShape).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        Text("传输方式", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Choice("局域网", "蓝牙直连", bluetooth, enabled, onTransport)
        if (!bluetooth) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("播放缓冲", color = Muted, fontSize = 14.sp)
                Spacer(Modifier.width(20.dp))
                Choice("低延迟", "稳定", stable, enabled, onBuffer)
            }
        }
        HorizontalDivider(color = Color(0xffedf0ef))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onOutput).heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (status.playingOn.isEmpty()) "播放到" else "实际输出", color = Muted, fontSize = 13.sp)
                Text(status.playingOn.ifEmpty { preferred }, color = Ink, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (enabled) Text("更改  ›", color = Teal, fontSize = 14.sp)
        }
        Column {
            Row {
                Text("应用音量", Modifier.weight(1f), color = Muted, fontSize = 14.sp)
                Text("${(volume * 100).roundToInt()}%", color = Ink, fontSize = 14.sp)
            }
            val slider = remember { SliderState(volume) }
            Slider(state = slider, onValueChange = {
                slider.value = it
                ReceiverService.volume.value = it
            },
                colors = SliderDefaults.colors(thumbColor = Teal, activeTrackColor = Teal,
                    inactiveTrackColor = Color(0xffdbe8e5)))
        }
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (enabled) "先连接耳机，再开始接收" else "停止接收后可更改播放设备",
                Modifier.weight(1f), color = Muted, fontSize = 13.sp)
            TextButton(onClick = onSettings) { Text("蓝牙设置", color = Teal) }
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
