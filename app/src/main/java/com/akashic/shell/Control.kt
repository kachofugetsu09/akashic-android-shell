package com.akashic.shell

/** Shared by interactive snapshots and private, text-free role classification. */
internal object Control {
    fun role(name: CharSequence?, clickable: Boolean, editable: Boolean, scrollable: Boolean): String {
        val cls = name?.toString()?.substringAfterLast('.')?.lowercase().orEmpty()
        return when {
            editable || "edittext" in cls -> "textbox"
            "checkbox" in cls -> "checkbox"
            "switch" in cls || "togglebutton" in cls -> "switch"
            "radiobutton" in cls -> "radio"
            "seekbar" in cls || "ratingbar" in cls -> "slider"
            "numberpicker" in cls -> "picker"
            "webview" in cls -> "webview"
            "tab" in cls -> "tab"
            scrollable || listOf("recyclerview", "listview", "gridview", "scrollview", "viewpager").any { it in cls } -> "list"
            "button" in cls -> "button"
            "image" in cls -> if (clickable) "button" else "image"
            clickable -> "item"
            else -> "text"
        }
    }
}
