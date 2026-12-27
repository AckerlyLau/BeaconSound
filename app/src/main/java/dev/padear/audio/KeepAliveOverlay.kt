package dev.padear.audio

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams

internal class KeepAliveOverlay(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)!!
    private var view: View? = null

    fun update(enabled: Boolean) {
        if (!enabled || !Settings.canDrawOverlays(context)) {
            remove()
            return
        }
        if (view != null) return
        val params = LayoutParams(1, 1, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply { alpha = 0f }
        try {
            val overlay = View(context)
            windows.addView(overlay, params)
            view = overlay
        } catch (e: RuntimeException) {
            Log.w("PadEar", "Overlay unavailable", e)
        }
    }

    fun remove() {
        val overlay = view ?: return
        view = null
        try { windows.removeViewImmediate(overlay) }
        catch (_: IllegalArgumentException) { /* Already detached when permission was revoked. */ }
    }
}
