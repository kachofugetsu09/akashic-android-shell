package com.akashic.shell

internal data class TraceWindow(val pkg: String, val window: Int, val segment: Int)

/** Late splash and dismissal callbacks must not replace a more recent foreground window. */
internal class TraceOrder {
    private var latest = Long.MIN_VALUE
    private var segment = 0
    @Volatile var active: TraceWindow? = null
        private set

    fun enter(pkg: String, window: Int, at: Long): TraceWindow? {
        val current = active
        if (at < latest && (current?.pkg != pkg || current.window != window)) return null
        latest = maxOf(at, latest)
        if (current?.pkg == pkg && current.window == window) return current
        return TraceWindow(pkg, window, ++segment).also { active = it }
    }

    fun leave(at: Long): TraceWindow? {
        if (at < latest) return null
        latest = at
        return active.also { active = null }
    }
}

/** A page path is positional and is valid only within its frame. */
internal interface TraceNode {
    val visible: Boolean
    val allowed: Boolean
    val childCount: Int
    fun child(index: Int): TraceNode?
    fun fields(): Map<String, Any>
}

internal data class TracePage(
    val nodes: List<Map<String, Any>>,
    val visited: Int,
    val omissions: Map<String, Int>,
) {
    /** An unchanged node may move in the array when a sibling subtree changes size. */
    fun encodeAgainst(previous: TracePage): List<Any> {
        val byPath = previous.nodes.indices.associateBy { previous.nodes[it].getValue("path") }
        return nodes.map { node ->
            val index = byPath[node.getValue("path")]
            if (index != null && previous.nodes[index] == node) index else node
        }
    }

    companion object {
        /** Visit in screen tree order. Keep empty parents, repeated labels and controls without IDs. */
        fun read(root: TraceNode, expired: () -> Boolean): TracePage {
            val nodes = mutableListOf<Map<String, Any>>()
            val omissions = linkedMapOf<String, Int>()
            var visited = 0
            var chars = 0
            fun omit(reason: String) { omissions[reason] = (omissions[reason] ?: 0) + 1 }
            fun visit(node: TraceNode, path: String, depth: Int): Boolean {
                visited++
                if (!node.allowed) {
                    omit("excluded")
                    return true
                }
                // 1. A virtual parent may be invisible while its children are visible.
                if (node.visible) {
                    val row = linkedMapOf<String, Any>("path" to path)
                    for ((key, value) in node.fields()) {
                        if (value is String) {
                            chars += value.length
                            if (chars > 131072) { omit("text_limit"); return false }
                        }
                        row[key] = value
                    }
                    if (row["clipped"] == true) omit("clipped")
                    nodes.add(row)
                }
                // 2. Bound attempts as well as successful reads, including stale child links.
                if (depth >= 64 && node.childCount > 0) { omit("depth"); return true }
                for (i in 0 until node.childCount) {
                    if (visited >= 1024) { omit("node_limit"); return false }
                    if (expired()) { omit("timeout"); return false }
                    val child = node.child(i)
                    if (child == null) { visited++; omit("missing_child") }
                    else if (!visit(child, "$path.$i", depth + 1)) return false
                }
                return true
            }
            visit(root, "0", 0)
            return TracePage(nodes, visited, omissions)
        }
    }
}

/** Keep a burst of passive refreshes from reading an animated page at every tick. */
internal class TraceSampling {
    private var activeUntil = 0L
    private var lastSignal = 0L
    private var lastAction: Long? = null

    fun passive(kind: String, seen: Long, entering: Boolean): Boolean {
        // New pages, inputs, scrolls and the first refresh after a quiet period get both reads.
        if (entering || kind != "content" || seen - lastSignal > 2000) activeUntil = seen + 3000
        lastSignal = seen
        return seen > activeUntil
    }

    /** Give live source reads priority over repeated whole-page reads during a burst. */
    fun early(kind: String, at: Long, entering: Boolean, age: Long): Boolean {
        if (entering || kind == "window") lastAction = null
        val action = kind == "click" || kind == "long_click" || kind == "context_click" || kind == "selection"
        val rapid = action && lastAction?.let { at - it in 0L..100L } == true
        if (action) lastAction = at
        return entering || kind == "window" || (action && !rapid) || (kind != "edit" && age >= 800)
    }
}

/** Keep UI wording verbatim, but never use a sign-in prompt as a text source. */
internal object TraceText {
    private val secret = Regex(
        """(?i)密码|口令|验证码|校验码|动态码|安全码|助记词|私钥|pass(word|code|phrase)|one[ -]?time[ -]?(code|password)|verification code|\b(otp|pin|cvv|cvc)\b|\b(bearer|basic)\s+[A-Za-z0-9+/_.-]{12,}""",
    )
    fun restricted(value: CharSequence?) = value != null && secret.containsMatchIn(value)

    fun put(row: MutableMap<String, Any>, key: String, value: CharSequence?) {
        if (value.isNullOrEmpty()) return
        if (restricted(value)) { row["redacted"] = true; return }
        var end = minOf(value.length, 16384)
        if (end < value.length) {
            if (value[end - 1].isHighSurrogate()) end--
            row["clipped"] = true
        }
        row[key] = value.subSequence(0, end).toString()
    }
}
