package com.akashic.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import java.io.File
import java.io.IOException

/** Record only an explicit session within the Shell's current application policy. */
internal class LocalTrace(
    private val service: AkashicAccessibilityService,
    private val prefs: ShellPrefs,
    private val readable: () -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { stop("timeout") }
    private val checkWindow = Runnable {
        val session = run ?: return@Runnable
        if (!readable()) { stop("locked"); return@Runnable }
        // During a transition the root can be absent even inside one app. This is not an exit.
        val node = foreground() ?: return@Runnable
        val pkg = node.packageName?.toString() ?: return@Runnable
        val now = SystemClock.uptimeMillis()
        if (!allows(session, pkg)) {
            session.leave(now)
        } else if (session.active?.window != node.windowId || session.active?.pkg != pkg) {
            session.observe(pkg, node.windowId, "foreground", now, now, mapOf("type" to "event",
                "kind" to "foreground", "pkg" to pkg, "window" to node.windowId, "t" to now))
        }
    }
    @Volatile private var run: TraceRun? = null
    private var indicator: Button? = null
    private var oldTimeout = 0L
    private var oldEvents = 0
    val recording get() = run != null
    @Volatile var saving = false
        private set
    @Volatile var status = ""
        private set
    private val windows get() = service.windows
    private var receiverRegistered = false
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stop("screen_off") }
    }

    private fun allows(session: TraceRun, pkg: String) =
        prefs.records(pkg) && (session.defaultRecord || pkg in session.packages)

    /** Require a visible, tappable stop control before accepting any event. */
    fun start(packages: Set<String>, defaultRecord: Boolean = prefs.defaultRecord) {
        check(!recording && !saving && (defaultRecord || packages.isNotEmpty()) && packages.all(prefs::records))
        if (!readable()) { status = "请解锁屏幕并结束前台操控后再试"; return }
        val info = service.serviceInfo ?: run {
            status = "无障碍服务尚未就绪"
            return
        }
        val button = object : Button(service) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                // Outside DOWN is only a time marker. Let Button handle its own clicks normally.
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) markTouch(event.eventTime)
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            setText(R.string.trace_overlay)
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(160, 32, 43))
            setOnClickListener { stop("user") }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH, PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.END }
        try {
            val wm = service.getSystemService(WindowManager::class.java)
            wm.addView(button, params)
            indicator = button
            service.registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF))
            receiverRegistered = true
            lateinit var session: TraceRun
            val directory = traceDirectory(service)
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create trace folder")
            session = TraceRun(directory, packages, defaultRecord, ::activeRoot, readable) { reason ->
                main.post { if (run === session) stop(reason) }
            }
            // Save the service configuration so ordinary phone control keeps its own cadence.
            oldTimeout = info.notificationTimeout
            oldEvents = info.eventTypes
            info.notificationTimeout = 0
            info.eventTypes = oldEvents or AccessibilityEvent.TYPE_VIEW_FOCUSED
            service.serviceInfo = info
            run = session
            status = if (defaultRecord) "本地记录中 · 黑名单外全部应用" else "本地记录中 · ${packages.size} 个应用"
            main.postDelayed(timeout, 15 * 60_000L)
        } catch (_: Throwable) {
            removeIndicator()
            status = "无法启动本地记录"
        }
    }

    private fun activeRoot(fresh: Boolean): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT < 33) return service.rootInActiveWindow
        if (fresh) service.clearCache()
        return service.getRootInActiveWindow(tracePrefetch)
    }

    private fun foreground(): AccessibilityNodeInfo? {
        val node = if (Build.VERSION.SDK_INT >= 33) service.getRootInActiveWindow(0) else service.rootInActiveWindow
        val w = node?.window ?: return null
        return node.takeIf { w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.displayId == 0 && w.isActive }
    }

    /** A dialog can disappear without sending a view click. Keep the marker separate from clicks. */
    private fun markTouch(at: Long) {
        val session = run ?: return
        val seen = SystemClock.uptimeMillis()
        if (at < session.started || !readable() || windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return
        val node = foreground() ?: return
        val pkg = node.packageName?.toString() ?: return
        if (!allows(session, pkg)) return
        session.observe(pkg, node.windowId, "touch", at, seen, mapOf(
            "type" to "event", "kind" to "touch", "pkg" to pkg, "window" to node.windowId, "t" to at,
        ))
    }

    fun stop(reason: String) {
        val session = run ?: return
        saving = true
        run = null
        removeIndicator()
        service.serviceInfo?.let {
            it.notificationTimeout = oldTimeout
            it.eventTypes = oldEvents
            service.serviceInfo = it
        }
        status = "正在保存"
        session.stop(reason) { end ->
            main.post {
                saving = false
                status = when (end) {
                    "user" -> "已停止"
                    "policy" -> "应用权限改变，已停止"
                    "timeout" -> "已达到 15 分钟"
                    "screen_off", "locked" -> "熄屏或锁屏，已停止"
                    "control" -> "前台操控开始，已停止"
                    "size_limit" -> "文件达到上限，记录不完整"
                    "write_failed", "close_failed", "backlog" -> "保存不完整 · $end"
                    else -> "已停止 · $end"
                }
                ShellStatus.notifyChanged()
            }
        }
        ShellStatus.notifyChanged()
    }

    private fun removeIndicator() {
        main.removeCallbacks(timeout)
        main.removeCallbacks(checkWindow)
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { service.unregisterReceiver(screen) }
        }
        indicator?.let { runCatching { service.getSystemService(WindowManager::class.java).removeView(it) } }
        indicator = null
    }

    fun observe(event: AccessibilityEvent, source: () -> AccessibilityNodeInfo?) {
        val session = run ?: return
        val seen = SystemClock.uptimeMillis()
        if (event.eventTime < session.started) return
        if (!readable()) { stop("locked"); return }
        if (Build.VERSION.SDK_INT >= 33 && event.displayId > 0) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
                    AccessibilityEvent.WINDOWS_CHANGE_FOCUSED) != 0) {
                main.removeCallbacks(checkWindow)
                main.postDelayed(checkWindow, 100)
            }
            return
        }
        val pkg = event.packageName?.toString()
        val kind = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_CONTEXT_CLICKED -> "context_click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_SELECTED -> "selection"
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> "focus"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "edit"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "content"
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window"
            else -> return
        }
        if (pkg == null || !allows(session, pkg)) {
            if (kind == "window" && session.active != null) {
                val current = foreground()?.packageName?.toString()
                if (current != null && !allows(session, current)) session.leave(event.eventTime)
            }
            return
        }
        // A dialog's background can keep reporting newer updates in the very same package.
        val conflict = session.active?.window?.let { it != event.windowId } == true
        val inactive = conflict && windows.any { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
            it.displayId == 0 && it.id != event.windowId }
        val data = eventFields(event, pkg, kind, inactive, source)
        session.observe(pkg, event.windowId, kind, event.eventTime, seen, data, inactive)
    }
}

internal fun traceDirectory(context: Context) = File(context.noBackupFilesDir, "traces")
