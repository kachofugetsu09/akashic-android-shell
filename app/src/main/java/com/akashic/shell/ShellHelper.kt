package com.akashic.shell

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.AppOpsManager
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ActivityInfo
import android.database.Cursor
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.system.exitProcess

internal class ShellContext private constructor(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE
    override fun getOpPackageName(): String = SHELL_PACKAGE
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PACKAGE).build()
    override fun getApplicationContext(): Context = this

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val SHELL_UID = 2000

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun create(): Context {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null) ?: newActivityThread(at)
            val system = at.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            val ctx = ShellContext(system)
            if (at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.get(thread) == null) {
                runCatching {
                    val app = Instrumentation.newApplication(Application::class.java, ctx)
                    at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(thread, app)
                }
            }
            return ctx
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
        private fun newActivityThread(at: Class<*>): Any {
            val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching {
                val cc = Class.forName("android.app.ConfigurationController")
                val internal = Class.forName("android.app.ActivityThreadInternal")
                val controller = cc.getDeclaredConstructor(internal).apply { isAccessible = true }.newInstance(thread)
                at.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, controller)
            }
            runCatching {
                val abd = Class.forName("android.app.ActivityThread\$AppBindData")
                val data = abd.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                abd.getDeclaredField("appInfo").apply { isAccessible = true }
                    .set(data, ApplicationInfo().apply { packageName = SHELL_PACKAGE })
                at.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(thread, data)
            }
            return thread
        }
    }
}

class AkashicShellService(private val allowedUid: Int) : IAkashicShell.Stub() {
    private val context: Context = ShellContext.create()
    private val displays = HashMap<Int, VirtualDisplay>()
    // 显示器 id → 从主屏借来的任务；释放显示器前归还主屏。由 displays 锁保护。
    private val borrowedTasks = HashMap<Int, LinkedHashSet<Int>>()
    private val lifecycle = Any()

    @SuppressLint("PrivateApi")
    private val displayManager: DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)

    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }
    private val taskInfoClass: Class<*> by lazy { Class.forName("android.app.TaskInfo") }
    private val power = DisplayPower()
    private class ActiveShellExec(
        val proc: java.lang.Process,
        val pgidFile: java.io.File?,
        @Volatile var pgid: Long? = null,
    )

    // displayId -> 保活租约到期时间（uptimeMillis）
    private val awakeLeases = HashMap<Int, Long>()
    private val shellLifecycleLock = Any()
    private var shellServiceDestroyed = false
    private val activeShellExecs = HashSet<ActiveShellExec>()
    private val activeShellPgids = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val selfPid: Long = Process.myPid().toLong()
    private val selfPgid: Long = runCatching {
        val stat = java.io.File("/proc/$selfPid/stat").readText()
        ShellProcessWatchdog.parseProcStat(selfPid, stat, ShellProcessWatchdog.SHELL_UID)?.pgrp ?: selfPid
    }.getOrDefault(selfPid)
    @Volatile private var eventSink: IAkashicEventSink? = null
    private var observersStarted = false
    private val observerLock = Any()
    private var eventThread: HandlerThread? = null
    private var eventHandler: Handler? = null
    private var lastFgPackage: String? = null
    private var lastFgEnteredMs: Long = 0L

    init {
        Thread({ keepAwakeLoop() }, "AkashicKeepAwake").apply {
            isDaemon = true
            start()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION && Binder.getCallingUid() != allowedUid) {
            throw SecurityException("Caller ${Binder.getCallingUid()} not allowed")
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid(), IAkashicShell.TASK_TRANSFER_VERSION)

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        return try {
            createVirtualDisplay(surface, width, height, dpi)
        } catch (t: Throwable) {
            Log.e(TAG, "createDisplay failed", t)
            -1
        }
    }

    private fun createVirtualDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        var flags = (1 shl 0) or (1 shl 3) or (1 shl 6) or (1 shl 7) or (1 shl 8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            flags = flags or (1 shl 13)
            flags = flags or (1 shl 10) or (1 shl 11) or (1 shl 12)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // OWN_FOCUS (1<<14) + STEAL_TOP_FOCUS_DISABLED (1<<16)：独立焦点且绝不抢主屏焦点
            flags = flags or (1 shl 14) or (1 shl 16)
        }
        val vd = displayManager.createVirtualDisplay("akashic-agent", width, height, dpi, surface, flags)
        val id = vd.display.displayId
        try {
            check(id > Display.DEFAULT_DISPLAY && vd.display.flags and REQUIRED_DISPLAY_FLAGS == REQUIRED_DISPLAY_FLAGS) {
                "后台显示器缺少实际生效的隔离标志 (flags=${vd.display.flags})"
            }
            setFullscreenAndImePolicy(id)
        } catch (error: Exception) {
            vd.release()
            throw error
        }
        synchronized(displays) { displays[id] = vd }
        renewLease(id)
        return id
    }

    // 虚拟屏带 OWN_DISPLAY_GROUP，有独立电源组：主屏熄灭后它会按无操作超时单独休眠，之后只出黑帧。
    // 每次端侧操作续一次租约；恢复时只唤醒独立电源组，WAKEUP 按键会被系统路由到主屏。
    override fun keepAwake(displayId: Int): Boolean {
        if (synchronized(displays) { displayId !in displays }) return false
        val display = displayManager.getDisplay(displayId) ?: return false
        // Display.FLAG_OWN_DISPLAY_GROUP 是实际生效的标志，不是创建时请求的标志。
        if (displayId <= Display.DEFAULT_DISPLAY || display.flags and (1 shl 8) == 0) return false
        renewLease(displayId)
        power.userActivity(displayId)
        if (power.isInteractive(displayId)) return true
        power.wakeUp(displayId)
        repeat(10) {
            SystemClock.sleep(100L)
            if (power.isInteractive(displayId)) return true
        }
        return false
    }

    private fun renewLease(displayId: Int) {
        synchronized(awakeLeases) { awakeLeases[displayId] = SystemClock.uptimeMillis() + KEEP_AWAKE_LEASE_MS }
    }

    private fun keepAwakeLoop() {
        while (true) {
            SystemClock.sleep(KEEP_AWAKE_INTERVAL_MS)
            val now = SystemClock.uptimeMillis()
            val live = synchronized(awakeLeases) {
                awakeLeases.entries.removeAll { it.value <= now }
                awakeLeases.keys.toList()
            }
            live.forEach { id ->
                runCatching { power.userActivity(id) }
                    .onFailure { Log.w(TAG, "userActivity($id) failed", it) }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun setFullscreenAndImePolicy(displayId: Int) {
        val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
        runCatching { wm.javaClass.getMethod("setWindowingMode", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, displayId, 1) }
        wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, displayId, 0)
        check(wm.javaClass.getMethod("getDisplayImePolicy", Int::class.javaPrimitiveType).invoke(wm, displayId) == 0) {
            "后台显示器没有使用本地输入法，已拒绝创建"
        }
    }

    override fun releaseDisplay(displayId: Int) {
        synchronized(lifecycle) {
            runCatching { returnBorrowed(displayId) }.onFailure { Log.w(TAG, "return borrowed failed", it) }
            synchronized(awakeLeases) { awakeLeases.remove(displayId) }
            val vd = synchronized(displays) { displays.remove(displayId) }
            vd?.release()
        }
    }

    override fun releaseAll() {
        synchronized(lifecycle) {
            synchronized(displays) { borrowedTasks.keys.toList() }.forEach { id ->
                runCatching { returnBorrowed(id) }.onFailure { Log.w(TAG, "return borrowed failed", it) }
            }
            synchronized(awakeLeases) { awakeLeases.clear() }
            val all = synchronized(displays) { displays.values.toList().also { displays.clear() } }
            all.forEach { runCatching { it.release() } }
        }
    }

    override fun destroy() {
        val execsToKill: List<ActiveShellExec>
        synchronized(shellLifecycleLock) {
            shellServiceDestroyed = true
            execsToKill = activeShellExecs.toList()
            activeShellExecs.clear()
            activeShellPgids.clear()
        }
        execsToKill.forEach { exec ->
            // 只有主 shell 进程仍在运行才整组清理；若 waitFor() 已正常退出但尚未来得及拿锁移除，绝不误杀其后台子进程。
            if (exec.proc.isAlive) {
                val pgid = exec.pgid ?: resolveIsolatedPgid(exec.proc, exec.pgidFile)
                if (pgid != null) killProcessGroup(pgid)
                runCatching { if (exec.proc.isAlive) exec.proc.destroyForcibly() }
            }
            runCatching { exec.pgidFile?.delete() }
        }
        releaseAll()
        runCatching { eventThread?.quitSafely() }
        exitProcess(0)
    }

    override fun startApp(displayId: Int, packageName: String): Int {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return 2
        return startIntent(displayId, intent)
    }

    /** 在所属显示器启动目标，保留主屏现有任务。 */
    // 启动、登记借用与归还、释放共用一把锁，连接断开时的 releaseAll 不会漏掉刚借来的任务。
    override fun startIntent(displayId: Int, intent: Intent): Int = synchronized(lifecycle) { startIntentLocked(displayId, intent) }

    private fun startIntentLocked(displayId: Int, intent: Intent): Int {
        if (displayId == Display.DEFAULT_DISPLAY) {
            context.packageManager.resolveActivity(intent, 0)?.activityInfo ?: return 2
            val launch = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
            val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, launch, launch.resolveTypeIfNeeded(context.contentResolver), null, null,
                0, 0, null, options.toBundle(), -2,
            ) as Int
            return if (result in 0..99) 0 else 3
        }
        if (synchronized(displays) { displayId !in displays }) return 3
        // 1. 解析实际 Activity，并查询实时任务归属，不能用包名的第一个任务代替 owner。
        val info = context.packageManager.resolveActivity(intent, 0)?.activityInfo ?: return 2
        val tasks = allTasks()
        val displayField = taskInfoClass.getField("displayId")
        val idField = taskInfoClass.getField("taskId")
        val baseIntentField = taskInfoClass.getField("baseIntent")
        val realActivityField = taskInfoClass.getField("realActivity")
        val component = ComponentName(info.packageName, info.targetActivity ?: info.name)
        val matching = tasks.filter { task ->
            realActivityField.get(task) == component || (baseIntentField.get(task) as Intent).component == component
        }
        val owned = matching.firstOrNull { displayField.getInt(it) == displayId }
        val independent = info.launchMode in setOf(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.LAUNCH_SINGLE_TOP, ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK) &&
            info.documentLaunchMode != ActivityInfo.DOCUMENT_LAUNCH_NEVER
        // Android 16 跨显示器只选 component/document 的 ideal task，会把同一任务原样搬到目标显示器。
        // 只借主屏后台的那一个任务；主屏正显示（用户在用）或在别的显示器上则拒绝。
        val elsewhere = matching.filter { displayField.getInt(it) != displayId }
        var borrowedTask: Int? = null
        if (owned == null && !independent && elsewhere.isNotEmpty()) {
            val task = elsewhere.singleOrNull()
                ?.takeIf { displayField.getInt(it) == Display.DEFAULT_DISPLAY && !isTaskVisible(it) } ?: return 4
            borrowedTask = idField.getInt(task)
        }
        // 2. 优先复用 owned VD 的精确 launcher task；新实例明确使用 MULTIPLE_TASK。
        val launch = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        if (owned != null) {
            options.javaClass.getMethod("setLaunchTaskId", Int::class.javaPrimitiveType).invoke(options, idField.getInt(owned))
        } else if (independent) {
            launch.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
        val result = start.invoke(
            taskManager, null, ShellContext.SHELL_PACKAGE, null, launch, launch.resolveTypeIfNeeded(context.contentResolver), null, null,
            0, 0, null, options.toBundle(), -2,
        ) as Int
        // Android 16 ActivityManager.isStartResultSuccessful；100+ 是非致命启动错误。
        if (result !in 0..99) return 3
        val borrowed = borrowedTask ?: return 0
        // 核对任务确实到了后台显示器；没搬过去就不能声称成功。
        val landed = allTasks().firstOrNull { idField.getInt(it) == borrowed }?.let { displayField.getInt(it) }
        if (landed != displayId) {
            Log.w(TAG, "borrowed task $borrowed landed on display $landed")
            return 3
        }
        synchronized(displays) { borrowedTasks.getOrPut(displayId) { LinkedHashSet() }.add(borrowed) }
        return 5
    }

    private fun isTaskVisible(task: Any): Boolean = try {
        taskInfoClass.getField("isVisible").getBoolean(task)
    } catch (_: ReflectiveOperationException) {
        // 读不到可见性时按正在显示处理，宁可拒绝也不抢用户屏幕。
        true
    }

    // 1. 记下主屏当前前台 2. 逐个把仍在后台屏的借用任务移回主屏
    // 3. 只有主屏顶部仍是刚搬回的任务时才恢复原前台；用户期间切换过就不动。
    private fun returnBorrowed(displayId: Int) {
        val ids = synchronized(displays) { borrowedTasks.remove(displayId) } ?: return
        val displayField = taskInfoClass.getField("displayId")
        val idField = taskInfoClass.getField("taskId")
        fun mainTop(): Int? = allTasks().firstOrNull { displayField.getInt(it) == Display.DEFAULT_DISPLAY && isTaskVisible(it) }
            ?.let { idField.getInt(it) }
        val before = runCatching { mainTop() }.getOrNull()
        val move = taskManager.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val moved = ids.filter { id ->
            runCatching {
                val onDisplay = allTasks().any { idField.getInt(it) == id && displayField.getInt(it) == displayId }
                if (onDisplay) move.invoke(taskManager, id, Display.DEFAULT_DISPLAY)
                onDisplay
            }.onFailure { Log.w(TAG, "return borrowed task $id failed", it) }.getOrDefault(false)
        }
        if (before == null || before in moved || runCatching { mainTop() }.getOrNull() !in moved) return
        runCatching {
            taskManager.javaClass.methods.first { it.name == "moveTaskToFront" && it.parameterTypes.size == 5 }
                .invoke(taskManager, null, ShellContext.SHELL_PACKAGE, before, 0, null)
        }.onFailure { Log.w(TAG, "restore main foreground failed", it) }
    }

    /** 只选择助手拥有的显示器上的当前任务，绝不从主屏按包名挑选。 */
    override fun topTaskId(sourceDisplayId: Int): Int {
        if (synchronized(displays) { sourceDisplayId !in displays }) return -1
        return try {
            val displayField = taskInfoClass.getField("displayId")
            val topField = taskInfoClass.getField("topActivity")
            val task = allTasks().firstOrNull {
                displayField.getInt(it) == sourceDisplayId && topField.get(it) != null
            } ?: return -1
            taskInfoClass.getField("taskId").getInt(task)
        } catch (error: ReflectiveOperationException) {
            Log.e(TAG, "topTaskId failed", error)
            -1
        } catch (error: SecurityException) {
            Log.e(TAG, "topTaskId denied", error)
            -1
        }
    }

    /** 只移动记录的确切任务；已在目标可重复确认，第三屏或消失则拒绝。 */
    override fun moveTaskById(taskId: Int, expectedSourceDisplayId: Int, targetDisplayId: Int): Boolean {
        val sourceOwned = synchronized(displays) { expectedSourceDisplayId in displays }
        val targetOwned = synchronized(displays) { targetDisplayId in displays }
        if (!((sourceOwned && targetDisplayId == Display.DEFAULT_DISPLAY) ||
                    (expectedSourceDisplayId == Display.DEFAULT_DISPLAY && targetOwned))) return false
        return try {
            val idField = taskInfoClass.getField("taskId")
            val task = allTasks().firstOrNull { idField.getInt(it) == taskId } ?: return false
            val currentDisplay = taskInfoClass.getField("displayId").getInt(task)
            if (currentDisplay == targetDisplayId) return true
            if (currentDisplay != expectedSourceDisplayId) return false
            taskManager.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(taskManager, taskId, targetDisplayId)
            true
        } catch (error: ReflectiveOperationException) {
            Log.e(TAG, "moveTaskById failed", error)
            false
        } catch (error: SecurityException) {
            Log.e(TAG, "moveTaskById denied", error)
            false
        }
    }

    override fun topActivity(displayId: Int): String? = try {
        val dispField = taskInfoClass.getField("displayId")
        val topField = taskInfoClass.getField("topActivity")
        val onDisplay = allTasks().filter { dispField.getInt(it) == displayId }
        val chosen = if (displayId == Display.DEFAULT_DISPLAY) {
            onDisplay.firstOrNull { isTaskVisible(it) && topField.get(it) != null } ?: onDisplay.firstOrNull()
        } else {
            onDisplay.firstOrNull()
        }
        chosen?.let { (topField.get(it) as? ComponentName)?.flattenToShortString() }
    } catch (_: Throwable) {
        null
    }

    private fun allTasks(): List<Any> {
        val methods = taskManager.javaClass.methods.filter { it.name == "getTasks" }
        val m4 = methods.firstOrNull { it.parameterTypes.size == 4 }
        val list = if (m4 != null) m4.invoke(taskManager, Int.MAX_VALUE, false, false, Display.INVALID_DISPLAY)
        else methods.first { it.parameterTypes.size == 3 }.invoke(taskManager, Int.MAX_VALUE, false, false)
        @Suppress("UNCHECKED_CAST")
        return list as List<Any>
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        if (displayId > Display.DEFAULT_DISPLAY && synchronized(displays) { displayId !in displays }) return false
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
        val up = MotionEvent.obtain(now, now + 50L, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
        return try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            if (injectEvent(down, displayId, false)) {
                SystemClock.sleep(45L)
                injectEvent(up, displayId, false)
            } else {
                execCmd("input", "-d", "$displayId", "tap", "$x", "$y") == 0
            }
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    override fun injectSwipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        if (displayId > Display.DEFAULT_DISPLAY && synchronized(displays) { displayId !in displays }) return false
        val steps = (durationMs / 16).coerceIn(4, 60)
        val start = SystemClock.uptimeMillis()
        fun obtain(step: Int, action: Int): MotionEvent {
            val t = step.toFloat() / steps
            val cx = x1 + (x2 - x1) * t
            val cy = y1 + (y2 - y1) * t
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val coords = MotionEvent.PointerCoords().apply { x = cx; y = cy; pressure = 1f; size = 1f }
            return MotionEvent.obtain(start, start + (durationMs * t).toLong(), action, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        val d = obtain(0, MotionEvent.ACTION_DOWN)
        val okDown = try { injectEvent(d, displayId, false) } finally { d.recycle() }
        if (!okDown) return execCmd("input", "-d", "$displayId", "swipe", "$x1", "$y1", "$x2", "$y2", "$durationMs") == 0
        for (i in 1 until steps) {
            SystemClock.sleep((durationMs / steps).toLong().coerceAtLeast(8L))
            val m = obtain(i, MotionEvent.ACTION_MOVE)
            try { injectEvent(m, displayId, false) } finally { m.recycle() }
        }
        val u = obtain(steps, MotionEvent.ACTION_UP)
        return try { injectEvent(u, displayId, false) } finally { u.recycle() }
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        if (displayId > Display.DEFAULT_DISPLAY && synchronized(displays) { displayId !in displays }) return false
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
        return if (injectEvent(down, displayId, true)) {
            injectEvent(up, displayId, true)
        } else {
            execCmd("input", "-d", "$displayId", "keyevent", "$keyCode") == 0
        }
    }

    @SuppressLint("PrivateApi")
    private fun injectEvent(event: InputEvent, displayId: Int, isKey: Boolean): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
        val mgr = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!
        mgr.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(mgr, event, if (isKey) 1 else 0) as Boolean
    } catch (_: Throwable) {
        false
    }

    @Volatile private var contextualSearchTarget: String = ""

    override fun setContextualSearchOverride(enabled: Boolean): Boolean {
        val cmd = if (enabled) {
            listOf("cmd", "contextual_search", "set", "temporary-package", "com.akashic.shell", "120000")
        } else {
            listOf("cmd", "contextual_search", "set", "temporary-package")
        }
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            // Pixel Android 16 上 updateSecureSetting 会抛 Package android does not belong to 2000，
            // 但内存中的 temporary-package 改派与恢复均已实际生效。
            val applied = code == 0 || out.contains("Package android does not belong to 2000")
            if (applied) {
                contextualSearchTarget = if (enabled) "com.akashic.shell" else ""
            }
            applied
        } catch (_: Throwable) {
            false
        }
    }

    override fun contextualSearchPackage(): String = contextualSearchTarget

    private fun resolveAllowedFile(rawPath: String): java.io.File {
        val f = java.io.File(rawPath.trim())
        require(f.isAbsolute) { "路径必须是绝对路径" }
        val canonical = f.canonicalPath
        val allowed = canonical == "/sdcard" || canonical.startsWith("/sdcard/") ||
            canonical == "/storage/emulated/0" || canonical.startsWith("/storage/emulated/0/") ||
            canonical == "/data/local/tmp" || canonical.startsWith("/data/local/tmp/")
        require(allowed) { "只允许访问 /sdcard、/storage/emulated/0 或 /data/local/tmp 下的文件" }
        return java.io.File(canonical)
    }

    override fun execShell(command: String, timeoutMs: Int, maxBytes: Int): String {
        val clampedTimeout = timeoutMs.coerceIn(1_000, 60_000).toLong()
        val clampedMax = maxBytes.coerceIn(1024, 256 * 1024)
        val t0 = android.os.SystemClock.uptimeMillis()
        val pgidFile = runCatching {
            val tmpDir = java.io.File("/data/local/tmp")
            if (tmpDir.isDirectory && tmpDir.canWrite()) {
                java.io.File.createTempFile("akashic_pgid_", ".tmp", tmpDir)
            } else null
        }.getOrNull()
        val wrapper = if (pgidFile != null) {
            "printf '%s' \"\$\$\" > \"\$AKASHIC_PGID_FILE\" 2>/dev/null; exec /system/bin/sh -c \"\$1\""
        } else {
            "exec /system/bin/sh -c \"\$1\""
        }
        val pb = ProcessBuilder("/system/bin/setsid", "/system/bin/sh", "-c", wrapper, "akashic-sh", command)
            .redirectErrorStream(true)
        pb.environment()[ShellProcessWatchdog.EXEC_ENV_KEY] = "1"
        if (pgidFile != null) {
            pb.environment()["AKASHIC_PGID_FILE"] = pgidFile.absolutePath
        }
        val proc: java.lang.Process
        val execEntry: ActiveShellExec
        synchronized(shellLifecycleLock) {
            check(!shellServiceDestroyed) { "Helper 服务正在退出" }
            proc = pb.start()
            execEntry = ActiveShellExec(proc, pgidFile)
            activeShellExecs.add(execEntry)
        }
        var pgid: Long? = null
        val out = java.io.ByteArrayOutputStream()
        var truncated = false
        val readerThread = Thread {
            try {
                val buf = ByteArray(4096)
                val ins = proc.inputStream
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    val remain = clampedMax - out.size()
                    if (remain > 0) {
                        out.write(buf, 0, minOf(n, remain))
                    } else {
                        truncated = true
                    }
                }
            } catch (_: Throwable) {
            }
        }
        readerThread.start()
        var finished = false
        var exitCode = -1
        try {
            pgid = resolveIsolatedPgid(proc, pgidFile)
            execEntry.pgid = pgid
            if (pgid != null) {
                var abortRace = false
                synchronized(shellLifecycleLock) {
                    if (shellServiceDestroyed) abortRace = true else activeShellPgids.add(pgid)
                }
                if (abortRace) {
                    killProcessGroup(pgid)
                    proc.destroyForcibly()
                    error("Helper 服务正在退出")
                }
            }
            finished = proc.waitFor(clampedTimeout, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                pgid = pgid ?: resolveIsolatedPgid(proc, pgidFile)
                if (pgid != null) killProcessGroup(pgid)
                proc.destroyForcibly()
            } else {
                // 主命令已正常结束，立刻解除生命周期追踪，避免后续 reader join 期间被 destroy() 误杀后台子进程。
                synchronized(shellLifecycleLock) {
                    activeShellExecs.remove(execEntry)
                    if (pgid != null) activeShellPgids.remove(pgid)
                }
                exitCode = proc.exitValue()
            }
            readerThread.join(1_500L)
        } finally {
            val cleanupPgid = if (finished) pgid else (pgid ?: resolveIsolatedPgid(proc, pgidFile))
            synchronized(shellLifecycleLock) {
                activeShellExecs.remove(execEntry)
                if (cleanupPgid != null) activeShellPgids.remove(cleanupPgid)
            }
            if (!finished && proc.isAlive) {
                if (cleanupPgid != null) killProcessGroup(cleanupPgid)
                proc.destroyForcibly()
            }
            runCatching { pgidFile?.delete() }
        }
        val elapsed = android.os.SystemClock.uptimeMillis() - t0
        return org.json.JSONObject()
            .put("exit_code", exitCode)
            .put("output", out.toString("UTF-8"))
            .put("truncated", truncated)
            .put("timed_out", !finished)
            .put("elapsed_ms", elapsed)
            .toString()
    }

    private fun resolveIsolatedPgid(proc: java.lang.Process, pgidFile: java.io.File?): Long? {
        var candidate: Long? = null
        if (pgidFile != null) {
            val deadline = SystemClock.uptimeMillis() + 60L
            while (SystemClock.uptimeMillis() < deadline) {
                val parsed = runCatching { pgidFile.readText().trim().toLongOrNull() }.getOrNull()
                if (parsed != null && parsed > 1L) {
                    candidate = parsed
                    break
                }
                if (!proc.isAlive) break
                SystemClock.sleep(5L)
            }
            if (candidate == null) {
                candidate = runCatching { pgidFile.readText().trim().toLongOrNull() }.getOrNull()?.takeIf { it > 1L }
            }
        }
        if (candidate == null) {
            candidate = readProcessPid(proc)
        }
        val pgid = candidate ?: return null
        if (pgid <= 1L || pgid == selfPgid) return null
        // 若进程仍在运行，通过 /proc/<pid>/stat 验证 setsid 确实建立了独立进程组。
        val snap = ShellProcessWatchdog.readProcessSnapshot(pgid)
        if (snap != null && snap.pgrp != pgid) {
            Log.w(TAG, "setsid isolation check failed: pid=$pgid pgrp=${snap.pgrp}")
            return null
        }
        return pgid
    }

    private fun readProcessPid(proc: java.lang.Process): Long? {
        runCatching {
            val v = proc.javaClass.getMethod("pid").invoke(proc)
            if (v is Long && v > 0L) return v
            if (v is Int && v > 0) return v.toLong()
        }
        return runCatching {
            val f = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
            when (val v = f.get(proc)) {
                is Int -> v.toLong().takeIf { it > 0L }
                is Long -> v.takeIf { it > 0L }
                else -> null
            }
        }.getOrNull()
    }

    private fun killProcessGroup(pgid: Long) {
        if (pgid <= 1L || pgid == selfPgid) return
        if (!ShellProcessWatchdog.hasLiveProcessInGroup(pgid)) return
        runCatching { execCmd("/system/bin/kill", "-TERM", "-$pgid") }
        val deadline = SystemClock.uptimeMillis() + 180L
        while (SystemClock.uptimeMillis() < deadline && ShellProcessWatchdog.hasLiveProcessInGroup(pgid)) {
            SystemClock.sleep(30L)
        }
        if (ShellProcessWatchdog.hasLiveProcessInGroup(pgid)) {
            runCatching { execCmd("/system/bin/kill", "-KILL", "-$pgid") }
        }
    }

    override fun readFile(path: String, offset: Long, maxBytes: Int): String {
        val file = resolveAllowedFile(path)
        require(file.exists() && file.isFile) { "文件不存在或不是普通文件: ${file.path}" }
        val size = file.length()
        val start = offset.coerceAtLeast(0L).coerceAtMost(size)
        val limit = maxBytes.coerceIn(1024, 512 * 1024)
        val toRead = minOf(limit.toLong(), size - start).toInt()
        val bytes = ByteArray(toRead)
        if (toRead > 0) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                raf.readFully(bytes)
            }
        }
        val eof = (start + toRead) >= size
        return org.json.JSONObject()
            .put("path", file.path)
            .put("size", size)
            .put("offset", start)
            .put("read_bytes", toRead)
            .put("eof", eof)
            .put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            .toString()
    }

    override fun writeFile(path: String, base64Data: String, append: Boolean): String {
        val file = resolveAllowedFile(path)
        require(base64Data.length <= 720 * 1024) { "单次写入块过大（上限 512KB）" }
        val bytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
        require(bytes.size <= 512 * 1024) { "单次写入超过 512KB 上限" }
        file.parentFile?.mkdirs()
        java.io.FileOutputStream(file, append).use { fos ->
            fos.write(bytes)
        }
        return org.json.JSONObject()
            .put("path", file.path)
            .put("written_bytes", bytes.size)
            .put("size", file.length())
            .toString()
    }

    override fun registerEventSink(sink: IAkashicEventSink?) {
        eventSink = sink
        if (sink != null) {
            ensurePrivilegedObservers()
        }
    }

    private fun emitShellEvent(adapter: String, eventType: String, packageName: String, payload: JSONObject) {
        if (EventPrivacy.locked(packageName)) return
        val sink = eventSink ?: return
        val frame = JSONObject()
            .put("adapter", adapter)
            .put("event_type", eventType)
            .put("package_name", packageName)
            .put("ts_ms", System.currentTimeMillis())
            .put("payload", payload)
        runCatching {
            sink.onDeviceEvent(frame.toString())
        }.onFailure {
            Log.d(TAG, "eventSink delivery failed: ${it.message}")
        }
    }

    @SuppressLint("PrivateApi")
    private fun ensurePrivilegedObservers() {
        synchronized(observerLock) {
            if (observersStarted) return
            observersStarted = true
            val ht = HandlerThread("AkashicShellEvents").apply { isDaemon = true; start() }
            eventThread = ht
            eventHandler = Handler(ht.looper)
        }
        startForegroundObservers()
        startAppOpsObserver()
        startShellWatchdog()
    }

    private fun startShellWatchdog() {
        val h = eventHandler ?: return
        val watchdog = ShellProcessWatchdog()

        val task = object : Runnable {
            override fun run() {
                runCatching {
                    val monoMs = SystemClock.elapsedRealtime()
                    val snaps = ShellProcessWatchdog.scanShellProcesses()
                    val temp = ShellProcessWatchdog.readBatteryTempTenths()
                    val activeSnapshot = activeShellPgids.toSet()
                    val decision = watchdog.evaluate(monoMs, snaps, activeSnapshot, selfPid, selfPgid, temp)
                    for (finding in decision.findings) {
                        val p = finding.proc
                        val cpuStr = String.format(java.util.Locale.US, "%.1f", finding.cpuPct)
                        val cooldownKey = "${p.pid}:${p.startTimeTicks}"
                        when (finding.action) {
                            WatchdogAction.REAP_ORPHAN -> {
                                // SIGTERM 与 SIGKILL 前均做完整资格复核，避免 PID 复用或宽限期内 exec 成新进程后误杀。
                                if (!isEligibleReapTarget(p.pid, p.startTimeTicks)) {
                                    continue
                                }
                                Log.w(TAG, "Reaping orphan shell process pid=${p.pid} comm=${p.comm} cpu=$cpuStr%")
                                execCmd("/system/bin/kill", "-TERM", p.pid.toString())
                                val deadline = SystemClock.uptimeMillis() + 120L
                                while (SystemClock.uptimeMillis() < deadline) {
                                    val check = ShellProcessWatchdog.readProcessSnapshot(p.pid)
                                    if (check == null || check.state == 'Z' || check.startTimeTicks != p.startTimeTicks) break
                                    SystemClock.sleep(30L)
                                }
                                if (isEligibleReapTarget(p.pid, p.startTimeTicks)) {
                                    execCmd("/system/bin/kill", "-KILL", p.pid.toString())
                                    SystemClock.sleep(30L)
                                }
                                val after = ShellProcessWatchdog.readProcessSnapshot(p.pid)
                                val reaped = after == null || after.state == 'Z' || after.startTimeTicks != p.startTimeTicks
                                if (reaped) {
                                    val payload = JSONObject()
                                        .put("title", "端侧清理卡死进程：${p.comm}")
                                        .put("summary", "shell_health:orphan_reaped pid=${p.pid} comm=${p.comm} cpu=$cpuStr%")
                                        .put("cooldown_key", cooldownKey)
                                        .put("pid", p.pid)
                                        .put("comm", p.comm)
                                        .put("cpu_pct", Math.round(finding.cpuPct * 10.0) / 10.0)
                                        .put("flush", true)
                                    emitShellEvent("device", "shell_orphan_reaped", "", payload)
                                }
                            }
                            WatchdogAction.ALERT_ONLY -> {
                                val payload = JSONObject()
                                    .put("title", "手机 UID 2000 孤儿高占用：${p.comm}")
                                    .put("summary", "shell_health:high_cpu pid=${p.pid} comm=${p.comm} cpu=$cpuStr%")
                                    .put("cooldown_key", cooldownKey)
                                    .put("pid", p.pid)
                                    .put("comm", p.comm)
                                    .put("cpu_pct", Math.round(finding.cpuPct * 10.0) / 10.0)
                                    .put("flush", true)
                                emitShellEvent("device", "shell_orphan_high_cpu", "", payload)
                            }
                        }
                    }
                    decision.thermalAlertTempTenths?.let { t ->
                        val degStr = String.format(java.util.Locale.US, "%.1f", t / 10.0)
                        val payload = JSONObject()
                            .put("title", "手机电池持续高温：${degStr}°C")
                            .put("summary", "shell_health:thermal_high temp=${degStr}C")
                            .put("temp_tenths", t)
                            .put("flush", true)
                        emitShellEvent("device", "thermal_high", "", payload)
                    }
                }.onFailure {
                    Log.w(TAG, "shell watchdog tick failed", it)
                }
                h.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
        h.postDelayed(task, WATCHDOG_INITIAL_DELAY_MS)
    }

    private fun isEligibleReapTarget(pid: Long, expectedStartTime: Long): Boolean {
        val verified = ShellProcessWatchdog.readProcessSnapshot(pid) ?: return false
        return verified.state != 'Z' &&
            !ShellProcessWatchdog.isProtectedProcess(verified) &&
            verified.startTimeTicks == expectedStartTime &&
            verified.uid == ShellProcessWatchdog.SHELL_UID &&
            verified.ppid == 1L &&
            verified.hasAkashicMarker &&
            (verified.pgrp <= 1L || verified.pgrp !in activeShellPgids)
    }

    private fun readStaticField(cls: Class<*>, name: String): Any? =
        runCatching {
            cls.getDeclaredField(name).apply { isAccessible = true }.get(null)
        }.recoverCatching {
            cls.getField(name).get(null)
        }.getOrNull()

    private fun interfaceBinderProxy(itf: Class<*>, binder: Binder): Any =
        java.lang.reflect.Proxy.newProxyInstance(itf.classLoader, arrayOf(itf)) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "AkashicProxy(${itf.simpleName})"
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    java.lang.Short.TYPE -> 0.toShort()
                    java.lang.Byte.TYPE -> 0.toByte()
                    java.lang.Character.TYPE -> 0.toChar()
                    else -> null
                }
            }
        }

    @SuppressLint("PrivateApi")
    private fun startForegroundObservers() {
        val handler = eventHandler ?: return
        val checkRunnable = Runnable { checkForegroundChange() }
        fun scheduleCheck() {
            handler.removeCallbacks(checkRunnable)
            handler.postDelayed(checkRunnable, 150L)
        }

        // 1. ITaskStackListener (ActivityTaskManager)
        runCatching {
            val stubCls = Class.forName("android.app.ITaskStackListener\$Stub")
            val itf = Class.forName("android.app.ITaskStackListener")
            val desc = (readStaticField(stubCls, "DESCRIPTOR") as? String) ?: itf.name
            val txIds = listOf(
                "TRANSACTION_onTaskMovedToFront",
                "TRANSACTION_onTaskStackChanged",
                "TRANSACTION_onTaskFocusChanged",
            ).mapNotNull { (readStaticField(stubCls, it) as? Int)?.takeIf { id -> id > 0 } }.toSet()
            val listenerBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(desc)
                        return true
                    }
                    if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION && (txIds.isEmpty() || code in txIds)) {
                        runCatching { data.enforceInterface(desc) }
                        scheduleCheck()
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            val proxy = interfaceBinderProxy(itf, listenerBinder)
            taskManager.javaClass.getMethod("registerTaskStackListener", itf).invoke(taskManager, proxy)
            Log.i(TAG, "Registered ITaskStackListener (txIds=$txIds)")
        }.onFailure {
            Log.w(TAG, "registerTaskStackListener unavailable", it)
        }

        // 2. IProcessObserver (ActivityManager)
        runCatching {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
            val stubCls = Class.forName("android.app.IProcessObserver\$Stub")
            val itf = Class.forName("android.app.IProcessObserver")
            val desc = (readStaticField(stubCls, "DESCRIPTOR") as? String) ?: itf.name
            val txFg = (readStaticField(stubCls, "TRANSACTION_onForegroundActivitiesChanged") as? Int)?.takeIf { it > 0 } ?: -1
            val observerBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(desc)
                        return true
                    }
                    if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION && (txFg <= 0 || code == txFg)) {
                        runCatching { data.enforceInterface(desc) }
                        scheduleCheck()
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            val proxy = interfaceBinderProxy(itf, observerBinder)
            am.javaClass.getMethod("registerProcessObserver", itf).invoke(am, proxy)
            Log.i(TAG, "Registered IProcessObserver (txFg=$txFg)")
        }.onFailure {
            Log.w(TAG, "registerProcessObserver unavailable", it)
        }

        handler.post { checkForegroundChange() }
    }

    private fun checkForegroundChange() {
        val compStr = topActivity(Display.DEFAULT_DISPLAY) ?: return
        val pkg = compStr.substringBefore('/')
        if (pkg.isEmpty() || pkg == lastFgPackage) return
        val nowMs = System.currentTimeMillis()
        val prevPkg = lastFgPackage
        val prevEntered = lastFgEnteredMs
        lastFgPackage = pkg
        lastFgEnteredMs = nowMs

        if (prevPkg != null && prevEntered > 0L && prevPkg != "com.android.systemui") {
            val durationS = ((nowMs - prevEntered) / 1000L).toInt().coerceAtLeast(0)
            emitShellEvent(
                "foreground",
                "app_session",
                prevPkg,
                JSONObject()
                    .put("duration_s", durationS)
                    .put("entered_at_ms", prevEntered)
                    .put("exited_at_ms", nowMs)
                    .put("source", "uid2000_observer"),
            )
        }
        if (pkg != "com.android.systemui") {
            emitShellEvent(
                "foreground",
                "app_foreground",
                pkg,
                JSONObject().put("activity_name", compStr).put("source", "uid2000_observer"),
            )
        }
    }

    private fun startAppOpsObserver() {
        runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val ops = arrayOf(
                AppOpsManager.OPSTR_FINE_LOCATION,
                AppOpsManager.OPSTR_CAMERA,
                AppOpsManager.OPSTR_RECORD_AUDIO,
            )
            val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "AkashicAppOps").apply { isDaemon = true } }
            appOps.startWatchingActive(ops, exec, AppOpsManager.OnOpActiveChangedListener { op, _, pkg, active ->
                if (pkg == "com.android.shell" || pkg == "com.akashic.shell" || pkg == "android" || pkg == "com.google.android.gms") return@OnOpActiveChangedListener
                val shortOp = when (op) {
                    AppOpsManager.OPSTR_FINE_LOCATION -> "FINE_LOCATION"
                    AppOpsManager.OPSTR_CAMERA -> "CAMERA"
                    AppOpsManager.OPSTR_RECORD_AUDIO -> "RECORD_AUDIO"
                    else -> op
                }
                emitShellEvent(
                    "appops",
                    if (active) "op_start" else "op_stop",
                    pkg,
                    JSONObject().put("op", shortOp).put("active", active),
                )
            })
            Log.i(TAG, "Registered AppOpsManager.startWatchingActive")
        }.onFailure {
            Log.w(TAG, "AppOps startWatchingActive unavailable", it)
        }
    }


    fun enableEventPermissions(packageName: String) {
        execCmd("/system/bin/cmd", "notification", "allow_listener", "$packageName/$packageName.AkashicNotificationListenerService")
        execCmd("/system/bin/appops", "set", packageName, "GET_USAGE_STATS", "allow")
    }

    fun enableAppAccessibility(packageName: String) {
        runCatching {
            val curProc = ProcessBuilder("/system/bin/settings", "get", "secure", "enabled_accessibility_services")
                .redirectErrorStream(true)
                .start()
            val cur = curProc.inputStream.bufferedReader().readText().trim()
            curProc.waitFor(5, TimeUnit.SECONDS)
            val next = AccessibilityComponentMigration.merge(cur, packageName)
            if (next != cur) {
                execCmd("/system/bin/settings", "put", "secure", "enabled_accessibility_services", next)
            }
            execCmd("/system/bin/settings", "put", "secure", "accessibility_enabled", "1")
        }
    }

    private fun execCmd(vararg cmd: String): Int {
        var p: java.lang.Process? = null
        return try {
            p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            if (p.waitFor(8, TimeUnit.SECONDS)) p.exitValue() else { p.destroyForcibly(); -1 }
        } catch (_: Throwable) {
            -1
        } finally {
            if (p?.isAlive == true) p.destroyForcibly()
        }
    }

    companion object {
        private const val TAG = "AkashicShellService"
        // Display 的 TRUSTED、OWN_DISPLAY_GROUP、ALWAYS_UNLOCKED、OWN_FOCUS、STEAL_TOP_FOCUS_DISABLED。
        private const val REQUIRED_DISPLAY_FLAGS = (1 shl 7) or (1 shl 8) or (1 shl 9) or (1 shl 11) or (1 shl 12)
        private const val KEEP_AWAKE_INTERVAL_MS = 4_000L
        private const val KEEP_AWAKE_LEASE_MS = 5 * 60_000L
        private const val WATCHDOG_INITIAL_DELAY_MS = 30_000L
        private const val WATCHDOG_INTERVAL_MS = 180_000L
    }
}

// IPowerManager 按显示查询与上报用户活动（隐藏接口，UID 2000 有权限；做法同 scrcpy --keep-active）。
@SuppressLint("PrivateApi")
internal class DisplayPower {
    private val service: Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "power") as IBinder
        Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.getOrNull()
    private val userActivityMethod = runCatching {
        service!!.javaClass.getMethod(
            "userActivity", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
    }.getOrNull()
    private val interactiveMethod = runCatching {
        service!!.javaClass.getMethod("isDisplayInteractive", Int::class.javaPrimitiveType)
    }.getOrNull()

    private val wakeMethod = runCatching {
        service!!.javaClass.getMethod(
            "wakeUpWithDisplayId", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            String::class.java, String::class.java, Int::class.javaPrimitiveType,
        )
    }.getOrNull()

    fun userActivity(displayId: Int) {
        checkNotNull(userActivityMethod) { "设备不支持按显示器上报用户活动" }
            .invoke(service, displayId, SystemClock.uptimeMillis(), 0, 0)
    }

    fun isInteractive(displayId: Int): Boolean =
        checkNotNull(interactiveMethod) { "设备不支持查询显示器电源状态" }
            .invoke(service, displayId) as Boolean

    fun wakeUp(displayId: Int) {
        checkNotNull(wakeMethod) { "设备不支持独立唤醒后台显示器，未唤醒主屏" }
            .invoke(service, SystemClock.uptimeMillis(), 2, "akashic:phone-display", ShellContext.SHELL_PACKAGE, displayId)
    }

}

object HelperMain {
    private const val TAG = "AkashicHelperMain"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) exitProcess(2)
        val packageName = args[0]
        val appUid = args[1].toIntOrNull() ?: exitProcess(2)
        Looper.prepareMainLooper()
        val service = AkashicShellService(appUid)
        deliverBinder(packageName, appUid, service)
        service.enableAppAccessibility(packageName)
        service.enableEventPermissions(packageName)
        Log.i(TAG, "HelperMain entered Looper.loop() for $packageName ($appUid)")
        Looper.loop()
    }

    @SuppressLint("PrivateApi")
    private fun deliverBinder(packageName: String, appUid: Int, service: AkashicShellService) {
        val authority = "$packageName.helper"
        val userId = appUid / 100_000
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val token = Binder()
        val holder = try {
            am.javaClass.getMethod(
                "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
                IBinder::class.java, String::class.java,
            ).invoke(am, authority, userId, token, "AkashicHelper")
        } catch (t: Throwable) {
            Log.e(TAG, "getContentProviderExternal failed", t)
            null
        } ?: exitProcess(1)
        try {
            val providerField = holder.javaClass.getDeclaredField("provider").apply { isAccessible = true }
            val provider = providerField.get(holder) ?: run {
                Log.e(TAG, "holder.provider is null")
                exitProcess(1)
            }
            val extras = Bundle().apply {
                putBinder("binder", service)
                putInt("uid", Process.myUid())
                putInt("pid", Process.myPid())
            }
            val call = provider.javaClass.methods.first {
                it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == AttributionSource::class.java
            }
            val caller = AttributionSource.Builder(Process.myUid()).setPackageName(ShellContext.SHELL_PACKAGE).build()
            val res = call.invoke(provider, caller, authority, "attach", null, extras) as? Bundle
            if (res?.containsKey("accepted") == true && !res.getBoolean("accepted")) {
                Log.i(TAG, "Existing helper kept; duplicate handoff rejected")
                exitProcess(0)
            }
            val appToken = res?.getBinder("token") ?: run {
                Log.e(TAG, "provider.call returned null or missing token: $res")
                exitProcess(0)
            }
            Log.i(TAG, "Successfully delivered IAkashicShell binder to $packageName")
            appToken.linkToDeath({
                runCatching { service.releaseAll() }
                exitProcess(0)
            }, 0)
        } catch (t: Throwable) {
            Log.e(TAG, "deliverBinder failed", t)
            exitProcess(1)
        } finally {
            runCatching {
                am.javaClass.getMethod(
                    "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
                ).invoke(am, authority, token, userId)
            }
        }
    }
}

class HelperHandoffProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callerUid = Binder.getCallingUid()
        if (method != "attach" || (callerUid != 2000 && callerUid != 0)) return null
        val binder = extras?.getBinder("binder") ?: return null
        return ShellHelperHub.acceptBinder(binder)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}

object ShellHelperHub {
    private const val TAG = "AkashicShellHub"
    private val appToken = Binder()
    @Volatile var shell: IAkashicShell? = null
        private set
    @Volatile var statusText: String = "未配对（当前为普通无障碍模式）"
        private set
    @Volatile var pairingInProgress: Boolean = false
    @Volatile var navHandleOverrideActive: Boolean = false
    @Volatile var navHandleStatusText: String = "未接管（默认圈定即搜）"
        private set
    @Volatile private var handoffLatch: CountDownLatch? = null
    private val startLock = Any()
    private var startTask: FutureTask<Unit>? = null

    /** 原子保留唯一活助手，拒绝的进程不获得 appToken。 */
    fun acceptBinder(binder: IBinder): Bundle {
        val iface = IAkashicShell.Stub.asInterface(binder)
        val reply = Bundle().apply { putBoolean("accepted", false) }
        var changed = false
        synchronized(startLock) {
            // 1. 活 owner 不被重复进程替换；只有确认死亡后才允许接替。
            val current = shell
            if (current != null && current.asBinder().isBinderAlive) return reply
            if (current != null) {
                shell = null
                statusText = "助手已断开"
                changed = true
            }
            val death = IBinder.DeathRecipient {
                val cleared = synchronized(startLock) {
                    if (shell !== iface) false else {
                        shell = null
                        statusText = "助手已断开"
                        true
                    }
                }
                if (cleared) {
                    ShellStatus.notifyChanged()
                    PhoneBridgeController.notifyStateChanged()
                }
            }
            try {
                binder.linkToDeath(death, 0)
            } catch (error: RemoteException) {
                Log.w(TAG, "Helper binder was already dead during handoff", error)
                return@synchronized
            }
            if (!binder.isBinderAlive) {
                Log.w(TAG, "Helper binder died during handoff")
                return@synchronized
            }
            // 2. 与死亡清理共享短临界区，不让链接后的死亡回调错过本次发布。
            shell = iface
            statusText = "已激活 UID 2000 后台独立虚拟屏"
            reply.putBoolean("accepted", true)
            reply.putBinder("token", appToken)
            handoffLatch?.countDown()
            changed = true
        }
        if (changed) {
            DeviceEventBroker.attachShell(iface)
            ShellStatus.notifyChanged()
            PhoneBridgeController.notifyStateChanged()
        }
        return reply
    }

    /** 多次同步只预留一个后台启动任务。 */
    fun tryAutoStartIfPaired(context: Context) {
        // 先预留启动任务，重复 sync 不再创建等待同一次启动的线程。
        synchronized(startLock) {
            if (shell != null || startTask != null) return
            val task = newStart(context)
            var started = false
            try {
                Thread({ runCatching { runStart(task) } }, "AkashicHelperAutoStart").start()
                started = true
            } finally {
                if (!started) task.cancel(false)
            }
        }
    }

    fun pairAndStart(context: Context, rawCode: String, manualPort: Int?, onDone: (Boolean, String) -> Unit) {
        val code = rawCode.trim()
        if (!code.matches(Regex("\\d{6}"))) {
            onDone(false, "请输入 6 位数字配对码")
            return
        }
        pairingInProgress = true
        statusText = "正在搜索本机无线调试配对端口…"
        ShellStatus.notifyChanged()
        Thread({
            try {
                val port = manualPort?.takeIf { it in 1..65535 }
                    ?: AdbWireless.findPorts(context, AdbWireless.SERVICE_PAIRING, 8_000L).firstOrNull()
                    ?: error("未发现无线调试配对弹窗（打开配对码窗口后请勿切回本应用，直接下拉通知栏输入配对码）")
                statusText = "正在与端口 $port 配对…"
                ShellStatus.notifyChanged()
                AdbWireless.pair(context, port, code)
                ShellPrefs(context).setAdbPaired(true)
                statusText = "配对成功，正在启动 UID 2000 虚拟屏助手…"
                ShellStatus.notifyChanged()
                launchHelperOverAdb(context)
                onDone(true, "配对成功！后台独立焦点虚拟屏已激活")
            } catch (t: Throwable) {
                val msg = t.message ?: "配对失败"
                statusText = msg
                onDone(false, msg)
            } finally {
                pairingInProgress = false
                ShellStatus.notifyChanged()
            }
        }, "AkashicAdbPair").start()
    }

    /** 配对与自动启动共享任务，等待不占用启动锁。 */
    fun launchHelperOverAdb(context: Context) {
        val task = synchronized(startLock) {
            if (shell != null) return
            startTask ?: newStart(context)
        }
        // 发现、ADB 和 Binder 交接均在锁外，acceptBinder 可以正常完成交接。
        runStart(task)
    }

    /** 调用方持有 startLock；FutureTask 只执行一次，所有入口共享结果。 */
    private fun newStart(context: Context): FutureTask<Unit> {
        val appContext = context.applicationContext
        return object : FutureTask<Unit>({ startHelperOverAdb(appContext) }) {
            override fun done() {
                synchronized(startLock) {
                    if (startTask === this) startTask = null
                }
            }
        }.also { startTask = it }
    }

    /** 执行或加入同一次启动，并保留原始错误类型。 */
    private fun runStart(task: FutureTask<Unit>) {
        task.run()
        try {
            task.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    @SuppressLint("PrivateApi")
    private fun startHelperOverAdb(context: Context) {
        if (shell != null) return
        val prefs = ShellPrefs(context)
        val candidates = LinkedHashSet<Int>()
        // 优先尝试 tcpip 端口：它不依赖 Wi-Fi，用流量时也监听 127.0.0.1。
        candidates.add(LOOPBACK_ADB_PORT)
        prefs.lastAdbConnectPort.takeIf { it > 0 }?.let { candidates.add(it) }
        runCatching {
            val prop = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "service.adb.tls.port") as? String
            prop?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { candidates.add(it) }
        }
        runCatching {
            val tcpProp = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "service.adb.tcp.port") as? String
            tcpProp?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { candidates.add(it) }
        }
        if (prefs.adbPaired) {
            candidates.addAll(AdbWireless.findPorts(context, AdbWireless.SERVICE_CONNECT, 3_500L))
        }

        var lastErr: Throwable? = null
        for (port in candidates) {
            try {
                val opened = AdbConnection.open(context, port, timeoutMs = if (port == LOOPBACK_ADB_PORT) 2_500 else 6_000)
                if (port != LOOPBACK_ADB_PORT) prefs.setLastAdbConnectPort(port)
                prefs.setAdbPaired(true)
                val target = if (port == LOOPBACK_ADB_PORT) opened else switchToLoopback(context, opened)
                target.use { conn ->
                    val latch = CountDownLatch(1)
                    handoffLatch = latch
                    val apk = context.applicationInfo.sourceDir
                    val pkg = context.packageName
                    val uid = Process.myUid()
                    val cleanup = ShellProcessWatchdog.buildHelperCleanupCommand(pkg)
                    val cmd = "($cleanup; CLASSPATH='$apk' nohup setsid app_process /system/bin --nice-name='$pkg:helper' com.akashic.shell.HelperMain '$pkg' $uid >/dev/null 2>&1 &); sleep 1"
                    conn.exec(cmd).use { _ ->
                        latch.await(8, TimeUnit.SECONDS)
                    }
                    if (shell != null) { syncNavHandleAssist(context); return }
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        if (prefs.adbPaired) {
            throw lastErr ?: IllegalStateException("无法连接本机无线调试端口")
        }
    }

    // 无线调试只在 Wi-Fi 下监听；经它切到 tcpip 后，127.0.0.1:5555 保持到手机重启，换成流量也能重启助手。
    // adbd 切换会杀掉它拉起的进程，所以先切换，再经新端口启动助手。
    private fun switchToLoopback(context: Context, wireless: AdbConnection): AdbConnection {
        wireless.use { conn -> runCatching { conn.open("tcpip:$LOOPBACK_ADB_PORT").use { Thread.sleep(500) } } }
        var lastErr: Throwable? = null
        repeat(20) {
            Thread.sleep(500)
            try {
                return AdbConnection.open(context, LOOPBACK_ADB_PORT, timeoutMs = 2_500)
            } catch (t: java.net.ConnectException) {
                // adbd 重启中，端口尚未监听；其余错误（如手机上拒绝授权）直接上抛。
                lastErr = t
            }
        }
        throw IllegalStateException("adbd 未切到 127.0.0.1:$LOOPBACK_ADB_PORT", lastErr)
    }

    private val navHandleExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "AkashicNavHandle").apply { isDaemon = true }
    }

    fun syncNavHandleAssist(context: Context) {
        val appContext = context.applicationContext
        val prefs = ShellPrefs(appContext)
        val want = prefs.navHandleAssistEnabled
        val owned = prefs.navHandleOwnedByUs
        // 从未由本应用接管且期望为关时，不动系统状态，避免误清其他所有者的临时改派。
        if (!want && !owned) {
            navHandleOverrideActive = false
            navHandleStatusText = "未接管（默认圈定即搜）"
            ShellStatus.notifyChanged()
            return
        }
        setNavHandleAssist(appContext, want) { _, _ -> }
    }

    fun setNavHandleAssist(context: Context, enabled: Boolean, onDone: (Boolean, String) -> Unit) {
        val appContext = context.applicationContext
        navHandleExecutor.execute {
            val prefs = ShellPrefs(appContext)
            val s = shell
            if (s == null || !s.asBinder().isBinderAlive) {
                val owned = prefs.navHandleOwnedByUs
                navHandleOverrideActive = false
                navHandleStatusText = when {
                    enabled -> "等待 UID 2000 助手上线后自动接管"
                    owned -> "待恢复：助手离线（重连后自动恢复，或重启手机复原）"
                    else -> "未接管（默认圈定即搜）"
                }
                ShellStatus.notifyChanged()
                onDone(false, if (enabled) "请先配对并启动 UID 2000 助手" else if (owned) "助手离线，重连后将自动恢复" else "未接管")
                return@execute
            }
            if (!enabled && !prefs.navHandleOwnedByUs) {
                navHandleOverrideActive = false
                navHandleStatusText = "未接管（默认圈定即搜）"
                ShellStatus.notifyChanged()
                onDone(true, "未接管")
                return@execute
            }
            val ok = runCatching { s.setContextualSearchOverride(enabled) }.getOrDefault(false)
            if (ok) {
                prefs.setNavHandleOwnedByUs(enabled)
                navHandleOverrideActive = enabled
                navHandleStatusText = if (enabled) "已接管：按住底部横条唤起 Akashic" else "已恢复为系统圈定即搜"
                ShellStatus.notifyChanged()
                onDone(true, if (enabled) "已接管底部横条" else "已恢复系统圈定即搜")
            } else {
                navHandleStatusText = if (enabled) "接管失败（可尝试设为默认数字助理）" else "恢复失败（重启手机可复原）"
                ShellStatus.notifyChanged()
                onDone(false, navHandleStatusText)
            }
        }
    }

    private const val LOOPBACK_ADB_PORT = 5555
}
