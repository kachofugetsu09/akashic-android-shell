package com.akashic.shell

import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

/** Runs on the accessibility callback thread. Never keep a live node or walk a page. */
internal class InteractionObserver {
    private var lastScroll = 0L
    private var lastScrollPackage = ""

    fun observe(event: AccessibilityEvent, pkg: String, node: AccessibilityNodeInfo) {
        val kind = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_SELECTED -> "selection"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION == 0) return
                "state"
            }
            else -> return
        }
        if (kind == "scroll" && lastScrollPackage == pkg && event.eventTime - lastScroll in 0..1999) return
        if (event.isPassword || node.packageName?.toString() != pkg || node.isPassword || node.isEditable ||
            node.inputType != 0 || !node.isVisibleToUser || node.windowId != event.windowId) return
        if (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) return
        val window = node.window ?: return
        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || window.displayId != Display.DEFAULT_DISPLAY || !window.isActive) return
        if (kind == "scroll") {
            lastScroll = event.eventTime
            lastScrollPackage = pkg
        }
        val payload = JSONObject().put("origin", "main_display").put("selected", node.isSelected)
        if (node.isCheckable) payload.put("checked", node.isChecked)
        val id = EventPrivacy.resourceId(node.viewIdResourceName, pkg)
        if (id != null) payload.put("control_id", id)
        if (kind != "scroll" && kind != "window") {
            val label = EventPrivacy.caption(node.contentDescription) ?: EventPrivacy.caption(node.text)
            if (label != null) payload.put("control", label)
            EventPrivacy.caption(node.stateDescription)?.let { payload.put("state", it) }
        }
        DeviceEventBroker.recordInteraction(pkg, kind, payload)
    }
}
