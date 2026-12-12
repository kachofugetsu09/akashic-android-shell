package com.akashic.shell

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
import java.util.concurrent.atomic.AtomicLong

/** Only immutable, bounded fields leave the callback. No key events or arbitrary page dumps. */
internal class InteractionObserver(
    private val prefs: ShellPrefs,
    private val canRead: () -> Boolean,
    private val root: () -> AccessibilityNodeInfo?,
) {
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "PlayerEvidence").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    private val generation = AtomicLong()
    private var queued: java.util.concurrent.ScheduledFuture<*>? = null
    private var lastScroll = 0L
    private var lastScrollPackage = ""
    private var lastProbe = 0L
    private var currentApp = ""
    private var lastAction = 0L
    private var lastTarget: String? = null
    private var lastChecked: Boolean? = null
    private var lastCheckedAt = 0L
    private var lastEvidence: Int? = null // worker only
    private var evidenceAt = 0L

    fun invalidate() {
        generation.incrementAndGet()
        queued?.cancel(false)
        queued = null
        currentApp = ""
        lastTarget = null
        lastAction = 0L
    }
    fun close() { invalidate(); worker.shutdownNow() }

    private fun safe(n: AccessibilityNodeInfo, pkg: String, win: Int) = n.packageName?.toString() == pkg &&
        n.windowId == win && n.isVisibleToUser && !n.isEditable && !n.isPassword && n.inputType == 0 &&
        (Build.VERSION.SDK_INT < 34 || !n.isAccessibilityDataSensitive)

    private fun main(n: AccessibilityNodeInfo): Boolean {
        val w = n.window ?: return false
        return w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.displayId == Display.DEFAULT_DISPLAY && w.isActive
    }

    fun observe(event: AccessibilityEvent, pkg: String, node: AccessibilityNodeInfo) {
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
        if (event.isPassword || !safe(node, pkg, win)) {
            CaptureStats.excluded.incrementAndGet(); return
        }
        if (!main(node)) { CaptureStats.nonMain.incrementAndGet(); return }
        val entering = pkg != currentApp
        if (entering) { invalidate(); currentApp = pkg }
        val action = kind in setOf("click", "selection", "long_click", "context_click")
        if (action) lastAction = at
        val linked = lastAction.takeIf { it > 0 && at-it in 0..2500 }
        val id = EventPrivacy.resourceId(node.viewIdResourceName, pkg)
        val detail = prefs.details && (pkg == ActionContext.BILI || pkg == ActionContext.QD || pkg == ActionContext.X)
        if (detail && (entering || action || kind == "window" || kind == "scroll" || linked != null)) {
            requestProbe(pkg, linked, action)
        }
        if (kind == "content") { CaptureStats.refresh.incrementAndGet(); return }
        if (kind == "scroll" && lastScrollPackage == pkg && at - lastScroll in 0..349) {
            CaptureStats.sampled.incrementAndGet(); return
        }
        val payload = JSONObject().put("origin", "main_display").put("window_id", win)
            .put("selected", node.isSelected).put("clickable", node.isClickable)
        if (node.isCheckable) payload.put("checked", node.isChecked)
        if (id != null) payload.put("control_id", id)
        if (kind == "scroll") {
            lastScroll = at; lastScrollPackage = pkg
            payload.put("dx", event.scrollDeltaX).put("dy", event.scrollDeltaY)
            if (event.fromIndex >= 0) payload.put("first_index", event.fromIndex)
            if (event.toIndex >= 0) payload.put("last_index", event.toIndex)
        } else if (kind != "window") {
            val labels = linkedSetOf<String>()
            val childIds = linkedSetOf<String>()
            fun read(n: AccessibilityNodeInfo) {
                ActionContext.label(n.contentDescription)?.let(labels::add)
                ActionContext.label(n.text)?.let(labels::add)
            }
            read(node)
            if (action && labels.isEmpty() && node.childCount in 1..6) {
                // Direct non-interactive children only. Never take a sibling option as a selection.
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    if (safe(child,pkg,win) && !child.isClickable && !child.isCheckable) {
                        read(child)
                        EventPrivacy.resourceId(child.viewIdResourceName, pkg)?.let(childIds::add)
                    }
                }
            }
            if (labels.size == 1) payload.put("control", labels.first())
            if (labels.size > 1) payload.put("ambiguous_labels", labels.size)
            ActionContext.label(node.stateDescription)?.let { payload.put("state", it) }
            val unresolved = action && id == null && labels.size != 1
            val mediaAction = action && pkg in ActionContext.media
            val parentId = if (unresolved || mediaAction) {
                val parent = node.parent?.takeIf { safe(it,pkg,win) }
                EventPrivacy.resourceId(parent?.viewIdResourceName, pkg)
            } else null
            if (unresolved) {
                // Structural hints only, not the identity of the clicked control.
                CaptureStats.unknownTarget.incrementAndGet()
                if (parentId != null) payload.put("parent_id", parentId)
                if (childIds.isNotEmpty()) payload.put("child_ids", JSONArray(childIds.take(3)))
                node.collectionItemInfo?.let { item ->
                    if (item.rowIndex >= 0) payload.put("row_index", item.rowIndex)
                    if (item.columnIndex >= 0) payload.put("column_index", item.columnIndex)
                }
            }
            if (mediaAction) {
                val scoped = ActionContext.timerSurface(pkg, parentId)
                if (scoped) payload.put("timer_parent", parentId)
                ActionContext.timer(pkg,id,scoped,labels.toList())?.let {
                    payload.put("timer_action", it.action).put("evidence", it.source)
                    it.minutes?.let { m -> payload.put("minutes", m) }
                }
            }
            if (node.isCheckable && id != null) {
                val key = "$pkg:$win:$id:${node.hashCode()}"
                if (lastTarget == key && at-lastCheckedAt in 1..2500 && lastChecked != node.isChecked) {
                    payload.put("previous_observed_checked", lastChecked)
                    CaptureStats.changed.incrementAndGet()
                }
                lastTarget = key; lastChecked = node.isChecked; lastCheckedAt = at
            }
        }
        if (!action && linked != null) payload.put("near_action_ms", linked)
        DeviceEventBroker.recordInteraction(pkg, kind, payload, at)
    }

    // One settling sample per burst. A later action supersedes a still-pending read.
    private fun requestProbe(pkg: String, action: Long?, urgent: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (!urgent && (queued?.isDone == false || now-lastProbe < 650)) return
        val token = generation.incrementAndGet()
        queued?.cancel(false)
        lastProbe = now
        val server = prefs.serverUrl ?: return
        fun allowed() = generation.get() == token && prefs.serverUrl == server && prefs.details && prefs.records(pkg) && canRead()
        queued = worker.schedule({
            if (!allowed()) return@schedule
            val start = SystemClock.uptimeMillis()
            CaptureStats.scans.incrementAndGet()
            try {
                val n = root() ?: return@schedule
                if (!safe(n,pkg,n.windowId) || !main(n)) return@schedule
                val result = extract(n,pkg,start,action != null && start-action in 0..3000)
                if (!allowed()) return@schedule
                if (result.length() == 0) { CaptureStats.noEvidence.incrementAndGet(); return@schedule }
                val key = "$pkg:${n.windowId}:$result".hashCode()
                if (key == lastEvidence && start-evidenceAt in 0..4000 && !urgent) {
                    CaptureStats.sampled.incrementAndGet(); return@schedule
                }
                lastEvidence = key; evidenceAt = start
                result.put("origin","main_display").put("detail",true).put("window_id",n.windowId)
                if (action != null && start-action in 0..3000) result.put("near_action_ms",action)
                CaptureStats.contexts.incrementAndGet()
                DeviceEventBroker.recordInteraction(pkg,"context",result,start)
            } catch (_: RuntimeException) { CaptureStats.failed.incrementAndGet() }
            finally { CaptureStats.scanMillis.addAndGet(SystemClock.uptimeMillis()-start) }
        }, 320, TimeUnit.MILLISECONDS)
    }

    private fun extract(root: AccessibilityNodeInfo, pkg: String, start: Long, afterAction: Boolean): JSONObject {
        val out = JSONObject()
        val page = ActionContext.results[pkg]
        var resultsVisible = false
        var feed = false
        val headers = linkedSetOf<String>()
        val titles = linkedSetOf<String>()
        val posts = linkedSetOf<String>()
        val options = linkedSetOf<Int>()
        val nodes = ArrayDeque<AccessibilityNodeInfo>()
        // Deep player controls often fall beyond the BFS budget. Spend at most
        // two ID lookups inside the same deadline; never search arbitrary text.
        if (afterAction) {
            val targets = ActionContext.timerReadouts[pkg].orEmpty().take(1) + ActionContext.titles[pkg].orEmpty().take(1)
            for (id in targets) {
                if (SystemClock.uptimeMillis() - start >= 30) break
                root.findAccessibilityNodeInfosByViewId("$pkg:id/$id").take(2).forEach { node ->
                    if (safe(node, pkg, root.windowId)) nodes.add(node)
                }
            }
        }
        nodes.add(root)
        var seen = 0
        while (nodes.isNotEmpty()) {
            if (seen++ >= 72 || SystemClock.uptimeMillis()-start > 45) {
                out.put("partial", true); break
            }
            val n = nodes.removeFirst()
            if (!safe(n,pkg,root.windowId)) continue
            val id = EventPrivacy.resourceId(n.viewIdResourceName,pkg)
            if (pkg == ActionContext.X) {
                // Timeline evidence only; do not collect body text, handles, DMs or arbitrary URLs.
                val label = n.contentDescription ?: n.text
                if (label != null && label.length <= 24) when (label.toString()) {
                    "Messages", "Direct Messages", "私信", "发私信" -> if (n.isSelected) return JSONObject()
                    "For you", "Following", "为你推荐", "正在关注", "推荐", "关注" -> if (n.isSelected) feed = true
                }
                ActionContext.postId(n.text)?.let(posts::add)
                ActionContext.postId(n.contentDescription)?.let(posts::add)
            } else if (id != null) {
                if (id in page?.markers.orEmpty()) resultsVisible = true
                if (id in page?.headers.orEmpty()) ActionContext.phrase(n.text)?.let(headers::add)
                if (id in ActionContext.titles[pkg].orEmpty()) ActionContext.phrase(n.text)?.let(titles::add)
                if (ActionContext.timerSurface(pkg,id)) {
                    out.put("timer_surface",true)
                    val seconds = ActionContext.countdown(pkg,id,n.text) ?: ActionContext.countdown(pkg,id,n.contentDescription)
                    if (seconds != null) out.put("timer_readout_id",id).put("remaining_seconds",seconds)
                    ActionContext.timer(pkg,id,true,emptyList())?.minutes?.let(options::add)
                }
            }
            for (i in 0 until n.childCount.coerceAtMost(72)) {
                if (nodes.size + seen >= 72 || SystemClock.uptimeMillis()-start > 45) {
                    out.put("partial",true); break
                }
                n.getChild(i)?.let(nodes::addLast)
            }
        }
        if (out.has("partial")) CaptureStats.truncated.incrementAndGet()
        if (resultsVisible && headers.size == 1) out.put("result_header",headers.first())
        if (titles.isNotEmpty()) out.put("visible_titles",JSONArray(titles.take(2)))
        if (options.isNotEmpty()) out.put("visible_options_minutes",JSONArray(options))
        if (feed && posts.isNotEmpty()) out.put("visible_status_ids", JSONArray(posts.take(4)))
        if (out.length() == 1 && out.has("partial")) out.remove("partial")
        return out
    }
}
