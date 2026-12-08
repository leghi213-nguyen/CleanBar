package com.cleanbar.hider.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.cleanbar.hider.shizuku.ShizukuManager
import com.cleanbar.hider.util.AppLogger
import com.cleanbar.hider.util.PreferencesHelper

/**
 * Phát hiện thanh thông báo / trung tâm điều khiển vừa đóng lại
 * rồi nhờ KeepAliveService ẩn lại thanh trạng thái.
 * Chỉ nhìn kích thước và package của cửa sổ, không đọc nội dung màn hình.
 */
class ShadeWatcherService : AccessibilityService() {

    companion object {
        private const val TAG = "ShadeWatcher"
        private const val SYSTEMUI_PACKAGE = "com.android.systemui"
        private const val CHECK_DELAY_MS = 500L
        private const val MAX_CHECKS = 20 // ~10 giây, tránh chờ vô hạn

        /** Tự bật service này qua Shizuku (không cần vào Cài đặt > Trợ năng). */
        suspend fun ensureEnabled(context: Context) {
            if (!ShizukuManager.hasPermission()) return
            val cn = ComponentName(context, ShadeWatcherService::class.java)
            val full = cn.flattenToString()
            val short = cn.flattenToShortString()

            val current = ShizukuManager
                .executeCommand("settings get secure enabled_accessibility_services")
                .getOrDefault("").trim()
            val list = if (current.isEmpty() || current == "null") emptyList()
            else current.split(":").filter { it.isNotBlank() }

            if (!list.contains(full) && !list.contains(short)) {
                val newValue = (list + full).joinToString(":")
                ShizukuManager.executeCommand(
                    "settings put secure enabled_accessibility_services $newValue"
                )
                AppLogger.i(TAG, "Enabled accessibility service: $full")
            }
            ShizukuManager.executeCommand("settings put secure accessibility_enabled 1")
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val checkRunnable = Runnable { checkShade() }
    private var shadeSeen = false
    private var checkCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLogger.i(TAG, "Shade watcher connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!PreferencesHelper.isTargetHidden(this)) return

        val pkg = event.packageName?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg == SYSTEMUI_PACKAGE
        ) {
            shadeSeen = true
        }
        if (!shadeSeen) return

        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, CHECK_DELAY_MS)
    }

    override fun onInterrupt() {
        reset()
    }

    override fun onDestroy() {
        super.onDestroy()
        reset()
    }

    private fun reset() {
        shadeSeen = false
        checkCount = 0
        handler.removeCallbacks(checkRunnable)
    }

    private fun checkShade() {
        if (!PreferencesHelper.isTargetHidden(this)) {
            reset()
            return
        }
        val open = isShadeOpen()
        checkCount++
        if (open && checkCount < MAX_CHECKS) {
            handler.postDelayed(checkRunnable, CHECK_DELAY_MS)
            return
        }
        AppLogger.i(TAG, if (open) "Shade still 'open' after timeout, forcing reapply" else "Shade closed, reapplying hide")
        reset()
        KeepAliveService.requestReapply()
    }

    /** Có cửa sổ SystemUI cao hơn 30% màn hình = thanh thông báo / QS đang mở. */
    private fun isShadeOpen(): Boolean {
        return try {
            val screenH = resources.displayMetrics.heightPixels
            val rect = Rect()
            for (w in windows) {
                w.getBoundsInScreen(rect)
                if (rect.height() < screenH * 0.3) continue
                val root = w.root
                val pkg = root?.packageName?.toString()
                @Suppress("DEPRECATION")
                root?.recycle()
                if (pkg == SYSTEMUI_PACKAGE) return true
            }
            false
        } catch (e: Throwable) {
            AppLogger.e(TAG, "isShadeOpen failed", e)
            false
        }
    }
}
