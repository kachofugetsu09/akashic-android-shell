package com.akashic.shell

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only immutable, bounded fields leave the callback. No key events or arbitrary page dumps. */
internal class InteractionObserver(
    private val prefs: ShellPrefs,
    private val canRead: () -> Boolean,
    private val root: (prefetch: Boolean) -> AccessibilityNodeInfo?,
) {
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "ControlStates").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    private val probes = ProbeQueue { delay, task -> worker.schedule(task, delay, TimeUnit.MILLISECONDS) }
    private var lastScroll = 0L
    private var lastScrollPackage = ""
    private var currentApp = ""
    private var currentWindow = -1
    private var lastAction = 0L
    private val history = ControlHistory()
    private var lastEvidence: Int? = null // worker only
    private var evidenceAt = 0L

    fun invalidate() {
        probes.invalidate()
        currentWindow = -1
        currentApp = ""
        history.clear()
        lastAction = 0L
    }
    fun checkWindow(pkg: String?, win: Int) {
        if (currentApp.isNotEmpty() && (pkg != currentApp || win != currentWindow)) invalidate()
    }

    fun close() { invalidate(); worker.shutdownNow() }

    private fun safe(n: AccessibilityNodeInfo, pkg: String, win: Int) = n.packageName?.toString() == pkg &&
        n.windowId == win && n.isVisibleToUser && !n.isEditable && !n.isPassword && !n.isTextEntryKey && n.inputType == 0 &&
        (Build.VERSION.SDK_INT < 34 || !n.isAccessibilityDataSensitive)

    private fun main(n: AccessibilityNodeInfo): Boolean {
        val w = n.window ?: return false
        return w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.displayId == Display.DEFAULT_DISPLAY && w.isActive
    }

    /** A missing source permits a bare action only when the active root confirms the window. */
    private fun withoutSource(event: AccessibilityEvent, pkg: String, kind: String) {
        if (kind !in setOf("click", "long_click", "context_click")) return
        CaptureStats.noSourceActions.incrementAndGet()
        invalidate()
        // No text, ID, inferred target or detail lookup. Exclude generic views and editable roles.
        if (event.className?.toString() !in setOf("android.widget.Button", "android.widget.ImageButton",
                "android.widget.Switch", "android.widget.CheckBox", "android.widget.RadioButton")) return
        val win = event.windowId
        val n = root(false) ?: return
        if (!safe(n, pkg, win) || !main(n) || !canRead() || !prefs.records(pkg)) return
        val payload = JSONObject().put("origin", "main_display").put("window_id", win)
            .put("event_only", true)
        CaptureStats.eventOnly.incrementAndGet()
        DeviceEventBroker.recordInteraction(pkg, kind, payload, event.eventTime)
    }

    /** Keep each action independent of delayed, coalesced page evidence. */
    fun observe(event: AccessibilityEvent, pkg: String, node: AccessibilityNodeInfo?) {
        val kind = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_CONTEXT_CLICKED -> "context_click"
            AccessibilityEvent.TYPE_VIEW_SELECTED -> "selection"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (event.contentChangeTypes and
                (AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION or AccessibilityEvent.CONTENT_CHANGE_TYPE_CHECKED) != 0) "state" else "content"
            else -> { CaptureStats.unsupported.incrementAndGet(); return }
        }
        val at = event.eventTime
        val win = event.windowId
        if (Build.VERSION.SDK_INT >= 33 && event.displayId > Display.DEFAULT_DISPLAY) {
            CaptureStats.nonMain.incrementAndGet(); return
        }
        if (win < 0 || event.isPassword || (Build.VERSION.SDK_INT >= 34 && event.isAccessibilityDataSensitive)) {
            CaptureStats.excluded.incrementAndGet(); return
        }
        if (node == null) {
            withoutSource(event, pkg, kind)
            return
        }
        if (!safe(node, pkg, win)) {
            CaptureStats.excluded.incrementAndGet(); return
        }
        if (!main(node)) { CaptureStats.nonMain.incrementAndGet(); return }
        checkWindow(pkg, win)
        val entering = currentApp.isEmpty()
        currentApp = pkg
        currentWindow = win
        val action = kind in setOf("click", "selection", "long_click", "context_click")
        if (kind == "window" || kind == "scroll") history.clear()
        if (action) lastAction = at
        val linked = lastAction.takeIf { it > 0 && at-it in 0..2500 }
        val id = EventPrivacy.resourceId(node.viewIdResourceName, pkg)
        val detail = prefs.details
        if (detail && (entering || action || kind == "window" || kind == "scroll" || linked != null)) {
            requestProbe(pkg, win, linked, action)
        }
        // State changes can arrive as a plain refresh. Compare only the same recent target.
        val state = ControlHistory.State(if (node.isCheckable) node.isChecked else null, node.isSelected)
        val previous = if (action || (linked != null && kind in setOf("state", "content"))) {
            val bounds = Rect().also(node::getBoundsInScreen)
            val key = ControlHistory.Key(win, node.hashCode(), LiveNode(node, pkg, win).role, id, bounds.left, bounds.top, bounds.right, bounds.bottom)
            history.observe(key, state, at, action)
        } else null
        if (kind == "content" && previous == null) { CaptureStats.refresh.incrementAndGet(); return }
        if (kind == "scroll" && lastScrollPackage == pkg && at - lastScroll in 0..349) {
            CaptureStats.sampled.incrementAndGet(); return
        }
        val payload = JSONObject().put("origin", "main_display").put("window_id", win)
            .put("selected", node.isSelected).put("clickable", node.isClickable)
        if (state.checked != null) payload.put("checked", state.checked)
        if (previous != null) {
            if (previous.checked != null && state.checked != null && previous.checked != state.checked) {
                payload.put("previous_observed_checked", previous.checked)
            }
            if (previous.selected != state.selected) payload.put("previous_observed_selected", previous.selected)
            CaptureStats.changed.incrementAndGet()
        }
        if (id != null) payload.put("control_id", id)
        if (kind == "scroll") {
            lastScroll = at; lastScrollPackage = pkg
            payload.put("dx", event.scrollDeltaX).put("dy", event.scrollDeltaY)
            if (event.fromIndex >= 0) payload.put("first_index", event.fromIndex)
            if (event.toIndex >= 0) payload.put("last_index", event.toIndex)
        } else if (kind != "window") {
            if (action) {
                val start = SystemClock.uptimeMillis()
                val target = ActionTarget.read(LiveNode(node, pkg, win), pkg, event.text) {
                    SystemClock.uptimeMillis() - start
                }
                appendTarget(payload, target, id)
            } else {
                val labels = setOfNotNull(ActionContext.label(node.contentDescription), ActionContext.label(node.text))
                labels.singleOrNull()?.let { payload.put("control", it) }
                if (labels.size > 1) payload.put("ambiguous_labels", labels.size)
            }
            ActionContext.label(node.stateDescription)?.let { payload.put("state", it) }
        }
        if (!action && linked != null) payload.put("near_action_ms", linked)
        DeviceEventBroker.recordInteraction(pkg, if (kind == "content") "state" else kind, payload, at)
    }

    private fun appendTarget(payload: JSONObject, target: ActionTarget, id: String?) {
        CaptureStats.actions.incrementAndGet()
        payload.put("role", target.role)
        val labels = target.labels
        if (labels.size == 1) {
            payload.put("control", labels.single()).put("control_source", target.labelSource)
            CaptureStats.named.incrementAndGet()
        }
        if (labels.size > 1) payload.put("ambiguous_labels", labels.size)
        if (id == null && labels.size != 1) {
            CaptureStats.unknownTarget.incrementAndGet()
            if (target.childIds.isNotEmpty()) payload.put("child_ids", JSONArray(target.childIds.take(3)))
        }
        target.parentId?.let { payload.put("parent_id", it) }
        target.containerRole?.let { payload.put("container_role", it) }
        target.containerId?.let { if (it != target.parentId) payload.put("container_id", it) }
        target.row?.let { payload.put("row_index", it) }
        target.column?.let { payload.put("column_index", it) }
        if (target.containerRole != null || target.row != null) CaptureStats.grouped.incrementAndGet()

        val scoped = ActionContext.timerSurface(target.parentId)
        if (scoped) payload.put("timer_parent", target.parentId)
        ActionContext.timer(id, scoped, labels)?.let {
            payload.put("timer_action", it.action).put("evidence", it.source)
            it.minutes?.let { m -> payload.put("minutes", m) }
        }
    }

    /** Bind delayed evidence to the original window and authorization, even during a read. */
    private fun requestProbe(pkg: String, win: Int, action: Long?, urgent: Boolean) {
        val server = prefs.serverUrl ?: return
        probes.request(SystemClock.uptimeMillis(), urgent) { current ->
            fun allowed(): Boolean {
                if (!current()) return false
                if (prefs.serverUrl == server && prefs.details && prefs.records(pkg) && canRead()) return true
                CaptureStats.invalidated.incrementAndGet()
                return false
            }
            if (!allowed()) return@request
            // 1. Root acquisition and traversal share the scan deadline.
            val start = SystemClock.uptimeMillis()
            CaptureStats.scans.incrementAndGet()
            try {
                val n = root(true)
                if (n == null || !safe(n, pkg, win) || !main(n)) {
                    CaptureStats.rootRejected.incrementAndGet()
                    return@request
                }
                val scan = EvidenceScan(pkg) { SystemClock.uptimeMillis() - start }
                scan.scan(LiveNode(n, pkg, win))
                // 2. Discard stale evidence before diagnostics, deduplication and enqueue.
                if (!current()) return@request
                if (!main(n)) {
                    CaptureStats.rootRejected.incrementAndGet()
                    return@request
                }
                if (!allowed()) return@request
                CaptureStats.recordScan(scan)
                val result = payload(scan)
                if (result.length() == 0) { CaptureStats.noEvidence.incrementAndGet(); return@request }
                val key = "$pkg:${n.windowId}:$result".hashCode()
                if (key == lastEvidence && start-evidenceAt in 0..4000 && !urgent) {
                    CaptureStats.sampled.incrementAndGet(); return@request
                }
                if (!current()) return@request
                lastEvidence = key; evidenceAt = start
                result.put("origin", "main_display").put("detail", true).put("detail_scope", "controls").put("window_id", n.windowId)
                if (action != null && start-action in 0..3000) result.put("near_action_ms",action)
                CaptureStats.contexts.incrementAndGet()
                DeviceEventBroker.recordInteraction(pkg,"context",result,start)
            } catch (_: IllegalStateException) { CaptureStats.failed.incrementAndGet() }
            catch (_: SecurityException) { CaptureStats.failed.incrementAndGet() }
            finally { CaptureStats.scanMillis.addAndGet(SystemClock.uptimeMillis()-start) }
        }
    }

    private inner class LiveNode(
        private val node: AccessibilityNodeInfo, private val pkg: String, private val win: Int,
    ) : EvidenceNode {
        override val visible get() = node.isVisibleToUser
        override val safe get() = safe(node, pkg, win)
        override val resource get() = node.viewIdResourceName
        override val className get() = node.className
        override val scrollable get() = node.isScrollable
        override val interactive get() = node.isClickable || node.isLongClickable || node.isCheckable ||
            node.isScrollable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        override val row get() = node.collectionItemInfo?.rowIndex?.takeIf { it >= 0 }
        override val column get() = node.collectionItemInfo?.columnIndex?.takeIf { it >= 0 }
        override fun parent(): LiveNode? {
            val parent = if (Build.VERSION.SDK_INT >= 33) node.getParent(0) else node.parent
            return parent?.let { LiveNode(it, pkg, win) }
        }
        override val selected get() = node.isSelected
        override val clickable get() = node.isClickable
        override val checked get() = if (node.isCheckable) node.isChecked else null
        override val text get() = node.text
        override val description get() = node.contentDescription
        override val childCount get() = node.childCount
        override fun child(index: Int) = node.getChild(index)?.let { LiveNode(it, pkg, win) }
    }

    private fun payload(scan: EvidenceScan): JSONObject {
        val out = JSONObject()
        if (scan.timerSurface) out.put("timer_surface", true)
        scan.countdown?.let { (id, seconds) -> out.put("timer_readout_id", id).put("remaining_seconds", seconds) }
        if (scan.options.isNotEmpty()) out.put("visible_options_minutes", JSONArray(scan.options))
        if (scan.states.isNotEmpty()) {
            val states = JSONArray()
            for (state in scan.states) {
                states.put(JSONObject().put("role", state.role).put("control_id", state.id)
                    .put("control", state.label).put("checked", state.checked).put("selected", state.selected))
            }
            out.put("observed_controls", states)
        }
        if (out.length() > 0 && (scan.nodeLimit || scan.timeLimit)) out.put("partial", true)
        return out
    }
}
