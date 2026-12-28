package dev.padear.audio

import android.content.Context
import androidx.core.content.edit
import java.text.DateFormat
import java.util.Date

internal class Prefs(context: Context) {
    private val data = context.getSharedPreferences("padear", Context.MODE_PRIVATE)

    var volume: Float
        get() = data.getFloat("volume", 1f).coerceIn(0f, 4f)
        set(value) = data.edit { putFloat("volume", value.coerceIn(0f, 4f)) }
    var mixAudio: Boolean
        get() = data.getBoolean("mix_audio", true)
        set(value) = data.edit { putBoolean("mix_audio", value) }

    var rememberCode: Boolean
        get() = data.getBoolean("remember_code", true)
        set(value) = data.edit {
            putBoolean("remember_code", value)
            if (!value) remove("pairing_code")
        }
    var autoStart: Boolean
        get() = data.getBoolean("auto_start", false)
        set(value) = data.edit { putBoolean("auto_start", value) }
    var overlay: Boolean
        get() = data.getBoolean("keep_alive_overlay", false)
        set(value) = data.edit { putBoolean("keep_alive_overlay", value) }

    fun pairingCode(): String = data.getString("pairing_code", null) ?: resetCode()

    fun remember(code: String) = data.edit {
        putBoolean("remember_code", true)
        putString("pairing_code", code)
    }

    fun resetCode(): String = newPairingCode().also { code ->
        if (rememberCode) data.edit { putString("pairing_code", code) }
    }

    val lastStop: String get() = data.getString("last_stop_reason", "").orEmpty()

    fun detectInterrupted(running: Boolean): Boolean {
        if (running || !data.getBoolean("was_running", false)) return false
        stopped("上次进程被系统后台终止，请检查 ColorOS 后台保活设置")
        return true
    }

    fun started() = data.edit { putBoolean("was_running", true) }

    fun stopped(reason: String) = record(reason, stopped = true)

    fun record(reason: String, stopped: Boolean = false) {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date())
        data.edit {
            putString("last_stop_reason", "$time · $reason")
            if (stopped) putBoolean("was_running", false)
        }
    }
}
