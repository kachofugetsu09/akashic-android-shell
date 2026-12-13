package com.akashic.shell

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

internal val tracePrefetch = if (Build.VERSION.SDK_INT >= 33) {
    AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST or AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE
} else 0

/** A number field and a text field can use the same variation bits for different purposes. */
internal fun passwordInput(type: Int): Boolean {
    val variation = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        else -> false
    }
}

/** Read visible facts, never app-specific fields or classifications. */
internal class TraceEvidence(
    private val node: AccessibilityNodeInfo,
    private val pkg: String,
    private val window: Int,
) : TraceNode {
    override val visible get() = node.isVisibleToUser
    override val allowed get() = node.windowId == window && node.packageName?.toString() == pkg &&
        !node.isPassword && !passwordInput(node.inputType) && !node.isTextEntryKey &&
        (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)
    override val childCount get() = node.childCount
    override fun child(index: Int): TraceEvidence? {
        val child = if (Build.VERSION.SDK_INT >= 33) {
            node.getChild(index, tracePrefetch or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS)
        } else node.getChild(index)
        return child?.let { TraceEvidence(it, pkg, window) }
    }

    /** Read the state of a control independently of its location in the hierarchy. */
    override fun fields(): Map<String, Any> {
        val row = linkedMapOf<String, Any>()
        val bounds = Rect().also(node::getBoundsInScreen)
        val actions = node.actionList
        val canClick = node.isClickable || actions.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        val role = Control.role(node.className, canClick, node.isEditable, node.isScrollable)
        row["role"] = role
        row["bounds"] = listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
        node.className?.let { row["class"] = it.toString() }
        node.viewIdResourceName?.let { row["id"] = it }

        // 1. The event stream never contains changed text, IME keys or focused field values.
        val editor = node.isEditable || role == "textbox" || node.inputType != 0
        if (editor) {
            row["editable"] = true
            row["input_type"] = node.inputType
        }
        val restricted = editor && (TraceText.restricted(node.hintText) ||
            TraceText.restricted(node.contentDescription) || TraceText.restricted(node.viewIdResourceName))
        // Even a displayed result can be marked editable. Its focus and value are separate facts.
        if (restricted) row["redacted"] = true
        val editing = editor && node.isFocused
        if (!restricted && !editing) TraceText.put(row, "text", node.text)
        if (!restricted && (!editing || node.text.isNullOrEmpty() || node.isShowingHintText)) {
            TraceText.put(row, "desc", node.contentDescription)
            TraceText.put(row, "state", node.stateDescription)
        }
        TraceText.put(row, "hint", node.hintText)
        TraceText.put(row, "pane", node.paneTitle)
        TraceText.put(row, "tooltip", node.tooltipText)

        // 2. Preserve independent state axes even for a control without a label.
        if (canClick) row["clickable"] = true
        if (node.isContextClickable) row["context_clickable"] = true
        if (node.isLongClickable) row["long_clickable"] = true
        if (node.isScrollable) row["scrollable"] = true
        if (node.isSelected) row["selected"] = true
        if (node.isHeading) row["heading"] = true
        if (node.isFocused) row["focused"] = true
        if (node.isShowingHintText) row["showing_hint"] = true
        if (!node.isEnabled) row["disabled"] = true
        if (node.isDismissable) row["dismissable"] = true
        if (actions.isNotEmpty()) row["actions"] = actions.map { it.id }
        if (!editor) {
            val labels = actions.mapNotNull { a ->
                a.label?.takeUnless(TraceText::restricted)?.let { a.id.toString() to it.take(256).toString() }
            }
            if (labels.isNotEmpty()) row["action_labels"] = labels.toMap()
        }
        if (node.isCheckable) {
            @Suppress("DEPRECATION")
            row["checked"] = if (Build.VERSION.SDK_INT < 36) node.isChecked else when (node.checked) {
                AccessibilityNodeInfo.CHECKED_STATE_PARTIAL -> "partial"
                else -> node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
            }
        }
        node.collectionItemInfo?.let { row["row"] = it.rowIndex; row["column"] = it.columnIndex }
        node.collectionInfo?.let { row["rows"] = it.rowCount; row["columns"] = it.columnCount }
        node.rangeInfo?.let {
            val range = listOf(it.min, it.current, it.max)
            if (range.all(Float::isFinite)) row["range"] = range
        }
        return row
    }
}

/** Capture immutable callback evidence even if the source disappears before the page can be read. */
internal fun eventFields(
    event: AccessibilityEvent, pkg: String, kind: String, inactive: Boolean,
    readSource: () -> AccessibilityNodeInfo?,
): Map<String, Any> {
    val row = linkedMapOf<String, Any>("type" to "event", "kind" to kind, "pkg" to pkg,
        "window" to event.windowId, "t" to event.eventTime, "android_type" to event.eventType)
    event.className?.let { row["class"] = it.toString() }
    if (event.action != 0) row["action"] = event.action
    if (event.contentChangeTypes != 0) row["changes"] = event.contentChangeTypes
    if (kind == "edit") return row
    if (event.itemCount >= 0) row["count"] = event.itemCount
    if (event.fromIndex >= 0) row["from"] = event.fromIndex
    if (event.toIndex >= 0) row["to"] = event.toIndex
    if (event.currentItemIndex >= 0) row["index"] = event.currentItemIndex
    if (kind == "scroll") {
        row["dx"] = event.scrollDeltaX
        row["dy"] = event.scrollDeltaY
        row["x"] = event.scrollX
        row["y"] = event.scrollY
        row["max_x"] = event.maxScrollX
        row["max_y"] = event.maxScrollY
    }
    // Content refreshes often reference a whole list. A frame, not its root label, describes it.
    if (kind == "content" && (event.contentChangeTypes and
            (AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_CHECKED)) == 0) return row
    val node = if (inactive) null else readSource()
    // A later input can already have changed the node by the time this binder call returns.
    if (node != null) row["source_at"] = SystemClock.uptimeMillis()
    val source = node?.let { TraceEvidence(it, pkg, event.windowId) }
    if (source != null && !source.allowed) {
        row["source_status"] = "excluded"
        return row
    }
    row["source_status"] = when {
        inactive -> "inactive_window"
        source == null -> "missing"
        !source.visible -> "not_visible"
        else -> "visible"
    }
    val fields = source?.takeIf { it.visible }?.fields()
    if (fields != null) row["source"] = fields
    if (fields?.get("editable") != true && event.className?.endsWith("EditText") != true &&
        kind != "focus" && kind != "scroll" && (kind != "content" || fields != null)) {
        val labels = event.text.take(16).filterNot { TraceText.restricted(it) }.map {
            if (it.length > 4096) row["clipped"] = true
            it.take(4096).toString()
        }
        if (event.text.size > 16) row["clipped"] = true
        if (labels.isNotEmpty()) row["labels"] = labels
        TraceText.put(row, "desc", event.contentDescription)
    }
    return row
}
