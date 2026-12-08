package com.cleanbar.hider.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.cleanbar.hider.shizuku.ShizukuManager
import com.cleanbar.hider.util.AppLogger
import com.cleanbar.hider.util.PreferencesHelper

/**
 * Phát hiện thanh thông báo / trung tâm điều khiển vừa đóng
 * rồi nhờ KeepAliveService ẩn lại thanh trạng thái.
 * Chỉ nhìn loại, kích thước và package của cửa sổ, không đọc nội dung màn hình.
 */
class ShadeWatcherService : AccessibilityService() {

    companion object {
        private const val TAG = "ShadeWatcher"
        private const val SYSTEMUI_PACKAGE = "com.android.systemui"
        private const val CHECK_DELAY_MS = 120L     // gom các sự kiện dồn dập
        private const val POLL_MS = 250L            // hỏi lại khi bảng đang mở
        private const val MAX_OPEN_MS = 12_000L     // quá lâu coi như nhận diện sai
        private const val COOLDOWN_MS = 2_500L      // không tự kích hoạt bởi chính lệnh ẩn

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
    private val tick = Runnable { evaluate() }

    private var wasOpen = false      // đã thấy bảng mở thật sự
    private var touched = false      // SystemUI có động tĩnh (kéo nhanh có thể sót)
    private var openSince = 0L
    private var ignoreTouchUntil = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLogger.i(TAG, "Shade watcher connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!PreferencesHelper.isTargetHidden(this)) return

        val now = SystemClock.elapsedRealtime()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.packageName?.toString() == SYSTEMUI_PACKAGE &&
            now >= ignoreTouchUntil
        ) {
            touched = true
        }

        handler.removeCallbacks(tick)
        handler.postDelayed(tick, CHECK_DELAY_MS)
    }

    override fun onInterrupt() {
        reset()
    }

    override fun onDestroy() {
        super.onDestroy()
        reset()
    }

    private fun reset() {
        wasOpen = false
        touched = false
        handler.removeCallbacks(tick)
    }

    private fun evaluate() {
        if (!PreferencesHelper.isTargetHidden(this)) {
            reset()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val open = isPanelOpen()

        if (open) {
            if (!wasOpen) {
                wasOpen = true
                openSince = now
                AppLogger.d(TAG, "Panel opened: ${windowSummary()}")
            }
            if (now - openSince > MAX_OPEN_MS) {
                AppLogger.w(TAG, "Panel 'open' too long, forcing reapply")
                fire()
                return
            }
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, POLL_MS)
            return
        }

        if (wasOpen || touched) {
            AppLogger.i(TAG, "Panel closed (wasOpen=$wasOpen, touched=$touched)")
            fire()
        }
    }

    private fun fire() {
        wasOpen = false
        touched = false
        handler.removeCallbacks(tick)
        ignoreTouchUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
        KeepAliveService.requestReapply()
    }

    /**
     * Bảng thông báo / trung tâm điều khiển đang mở = có cửa sổ hệ thống
     * (hoặc của SystemUI) cao hơn 30% màn hình.
     */
    private fun isPanelOpen(): Boolean {
        return try {
            val screenH = resources.displayMetrics.heightPixels
            val rect = Rect()
            for (w in windows) {
                w.getBoundsInScreen(rect)
                if (rect.height() < screenH * 0.3) continue
                if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM) return true
                val root = w.root
                val pkg = root?.packageName?.toString()
                @Suppress("DEPRECATION")
                root?.recycle()
                if (pkg == SYSTEMUI_PACKAGE) return true
            }
            false
        } catch (e: Throwable) {
            AppLogger.e(TAG, "isPanelOpen failed", e)
            false
        }
    }

    private fun windowSummary(): String {
        return try {
            val rect = Rect()
            windows.joinToString(" | ") { w ->
                w.getBoundsInScreen(rect)
                val root = w.root
                val pkg = root?.packageName
                @Suppress("DEPRECATION")
                root?.recycle()
                "t${w.type}:h${rect.height()}:$pkg"
            }
        } catch (e: Throwable) {
            "n/a"
        }
    }
}
