package com.akashic.shell

import android.graphics.Rect
import android.os.SystemClock.uptimeMillis
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/** Single writer. Actions are queued individually. Only requests to rescan a page can merge. */
internal class TraceRun(
    directory: File,
    val packages: Set<String>,
    val defaultRecord: Boolean,
    private val root: (fresh: Boolean) -> AccessibilityNodeInfo?,
    private val readable: () -> Boolean,
    private val onFailure: (String) -> Unit,
) {
    val started = uptimeMillis()
    private val id = UUID.randomUUID().toString()
    private val file = File(directory, "$id.jsonl.gz")
    private val output = GZIPOutputStream(file.outputStream(), 8192, false)
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var bytes = 0
    private var unflushedBytes = 0
    private var lastFlushAt = started
    private var failure: String? = null
    private var frame = 0
    private var previous: TracePage? = null
    private var previousFrame = 0
    private var previousWindow: TraceWindow? = null
    private var pending: ScheduledFuture<*>? = null
    private var lastRead = 0L
    private var lastAttempt: TraceWindow? = null
    private var settleAfter = 0L
    private var seq = 0
    private val order = TraceOrder()
    private val sampling = TraceSampling()
    val active get() = order.active

    init {
        val header = mapOf("type" to "start", "schema" to 1, "session" to id, "origin" to "shell_local",
            "version" to BuildConfig.VERSION_NAME, "sdk" to android.os.Build.VERSION.SDK_INT,
            "wall_ms" to System.currentTimeMillis(), "t" to started, "packages" to packages.toList(),
            "mode" to if (defaultRecord) "blacklist" else "allowlist")
        worker.execute { write(header) }
    }

    /** Call on the main thread. A return to the same window starts a new segment after a gap. */
    fun observe(pkg: String, window: Int, kind: String, at: Long, seen: Long, data: Map<String, Any>,
                inactive: Boolean = false) {
        if (worker.queue.size >= 512) { onFailure("backlog"); return }
        val scope = if (window < 0 || inactive) null else order.enter(pkg, window, at)
        val number = ++seq
        worker.execute {
            val event = data + mapOf("seq" to number, "seen" to seen)
            if (scope == null) {
                val reason = when {
                    window < 0 -> "missing_window"
                    inactive -> "inactive_window"
                    else -> "late_window"
                }
                write(event + ("unbound" to reason))
                return@execute
            }
            write(event + ("segment" to scope.segment))
            if (active != scope || failure != null) return@execute
            // 1. Capture early on entry and after discrete actions, even during event bursts.
            pending?.cancel(false)
            val age = uptimeMillis() - lastRead
            if (sampling.passive(kind, seen, lastAttempt != scope)) {
                // Anchor to the last read. Continuous animation cannot push the next one away.
                if (age >= 3000) scan(scope, number, "settled")
                else pending = worker.schedule({ scan(scope, number, "settled") }, 3000 - age, TimeUnit.MILLISECONDS)
                return@execute
            }
            if (lastAttempt != scope || kind == "window") settleAfter = seen + 600
            if (sampling.early(kind, at, lastAttempt != scope, age)) {
                scan(scope, number, "early")
            }
            // 2. A second look after the UI settles also catches the end of a scroll.
            // Window animation transforms may be cached past the last accessibility event.
            val delay = maxOf(220L, settleAfter - uptimeMillis())
            pending = worker.schedule({ scan(scope, number, "settled") }, delay, TimeUnit.MILLISECONDS)
        }
    }

    fun leave(time: Long) {
        val old = order.leave(time) ?: return
        worker.execute {
            pending?.cancel(false)
            previous = null
            previousWindow = null
            write(mapOf("type" to "leave", "segment" to old.segment, "t" to time))
        }
    }

    /** End exactly once, after queued callbacks. Never restart a recording on service reconnect. */
    fun stop(reason: String, finished: (String) -> Unit) {
        order.leave(Long.MAX_VALUE)
        val time = uptimeMillis()
        worker.execute {
            pending?.cancel(false)
            write(mapOf("type" to "end", "reason" to (failure ?: reason), "events" to seq, "frames" to frame,
                "t" to time), ending = true)
            try {
                output.close()
            } catch (_: IOException) {
                failure = "close_failed"
            }
            worker.shutdown()
            finished(failure ?: reason)
        }
    }

    /** Check the foreground window at both ends. A disappearing tree is evidence of a gap. */
    private fun scan(scope: TraceWindow, trigger: Int, phase: String) {
        if (active != scope || failure != null) return
        val start = uptimeMillis()
        lastAttempt = scope
        lastRead = start
        val row = linkedMapOf<String, Any>("type" to "gap", "segment" to scope.segment,
            "trigger" to trigger, "phase" to phase, "t" to start)
        fun matches(n: AccessibilityNodeInfo?): Boolean {
            if (n == null || n.windowId != scope.window || n.packageName?.toString() != scope.pkg) return false
            val w = n.window ?: return false
            val bounds = Rect().also(w::getBoundsInScreen)
            if (w.id == scope.window) row["window_bounds"] = listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
            return w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.displayId == Display.DEFAULT_DISPLAY &&
                w.isActive && readable()
        }
        fun gap(reason: String) {
            write(row + mapOf("reason" to reason, "until" to uptimeMillis()))
        }
        try {
            // 1. Read at most one window. Never attach another app's new page to the old action.
            val first = root(phase == "settled")
            if (!matches(first)) return gap("no_active_root")
            val page = TracePage.read(TraceEvidence(checkNotNull(first), scope.pkg, scope.window)) {
                active != scope || uptimeMillis() - start >= if (phase == "early") 240 else 650
            }
            if (active != scope || !matches(root(false))) return gap("window_changed")
            // 2. Duplicate observations still carry their own timing and triggering sequence.
            row["until"] = uptimeMillis()
            row["type"] = "frame"
            row["frame"] = ++frame
            row["visited"] = page.visited
            row["omissions"] = page.omissions
            val base = previous?.takeIf { scope == previousWindow }
            if (page == base) {
                row["same_as"] = previousFrame
            } else {
                if (base != null) row["base_frame"] = previousFrame
                row["nodes"] = if (base == null) page.nodes else page.encodeAgainst(base)
                previousFrame = frame
                previous = page
                previousWindow = scope
            }
            write(row)
        } catch (_: IllegalStateException) {
            gap("stale_tree")
        } catch (_: SecurityException) {
            gap("access_denied")
        }
    }

    private fun write(row: Map<String, Any>, ending: Boolean = false) {
        if (failure != null && !ending) return
        try {
            val line = (JSONObject(row).toString() + "\n").toByteArray()
            // Bound disk use and the work needed to decompress an exported recording.
            if (!ending && (bytes + line.size > 64 * 1024 * 1024 ||
                    file.length() + line.size + 4096 > 16 * 1024 * 1024)) {
                failure = "size_limit"
                onFailure("size_limit")
                return
            }
            output.write(line)
            bytes += line.size
            unflushedBytes += line.size
            val now = uptimeMillis()
            if (ending || unflushedBytes >= 32 * 1024 || now - lastFlushAt >= 5_000L) {
                output.flush()
                unflushedBytes = 0
                lastFlushAt = now
            }
        } catch (_: IOException) {
            failure = "write_failed"
            onFailure("write_failed")
        }
    }
}
