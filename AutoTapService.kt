package com.warung.hint

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

// Pengaturan ketuk otomatis (disimpan agar tetap setelah aplikasi ditutup).
object AutoPrefs {
    @Volatile
    var enabled: Boolean = false

    fun load(c: Context) {
        enabled = c.getSharedPreferences("warung_hint", Context.MODE_PRIVATE)
            .getBoolean("auto", false)
    }

    fun set(c: Context, v: Boolean) {
        enabled = v
        c.getSharedPreferences("warung_hint", Context.MODE_PRIVATE)
            .edit().putBoolean("auto", v).apply()
    }
}

// Layanan Aksesibilitas yang hanya dipakai untuk mengetuk satu titik di layar.
class AutoTapService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTapService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path()
        path.moveTo(x, y)
        val stroke = GestureDescription.StrokeDescription(path, 0L, 40L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }
}
