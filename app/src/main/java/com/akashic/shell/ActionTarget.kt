package com.akashic.shell

/** Only bounded, permitted values leave the callback. Never hold a node or arbitrary event text. */
internal data class ActionTarget(
    val role: String,
    val labels: List<String>,
    val labelSource: String?,
    val childIds: Set<String>,
    val parentId: String?,
    val containerRole: String?,
    val containerId: String?,
    val row: Int?,
    val column: Int?,
) {
    companion object {
        /** Read a control's own labels, event text, and passive child labels within a small budget. */
        fun read(node: EvidenceNode, pkg: String, eventText: List<CharSequence>, elapsed: () -> Long): ActionTarget {
            val labels = linkedSetOf<String>()
            val childIds = linkedSetOf<String>()
            fun readLabels(n: EvidenceNode) {
                ActionContext.label(n.description)?.let(labels::add)
                ActionContext.label(n.text)?.let(labels::add)
            }

            // 1. Read the control's own text/description first, then fallback to event text or passive children.
            readLabels(node)
            var source = "node"
            if (labels.isEmpty() && eventText.isNotEmpty()) {
                for (t in eventText.take(6)) {
                    ActionContext.label(t)?.let(labels::add)
                }
                if (labels.isNotEmpty()) source = "event"
            }
            var remaining = 12
            fun visit(n: EvidenceNode, depth: Int): Boolean {
                if (n.childCount == 0) return true
                if (depth == 0) return true
                for (i in 0 until n.childCount) {
                    if (remaining == 0 || elapsed() >= 20 || labels.size >= 6) return false
                    remaining--
                    val child = n.child(i) ?: continue
                    if (!child.visible || !child.safe) continue
                    if (child.interactive) continue
                    readLabels(child)
                    EventPrivacy.resourceId(child.resource, pkg)?.let(childIds::add)
                    if (!visit(child, depth - 1)) return false
                }
                return true
            }
            if (labels.isEmpty()) {
                source = "child"
                visit(node, 3)
            }

            // 2. Attribute list position and the nearest actionable group.
            var row = node.row
            var column = node.column
            var parentId: String? = null
            var containerId: String? = null
            var containerRole: String? = null
            var current = node
            for (level in 1..3) {
                if (elapsed() >= 20) break
                val parent = current.parent() ?: break
                if (!parent.safe) break
                val id = EventPrivacy.resourceId(parent.resource, pkg)
                if (level == 1) parentId = id
                if (row == null && column == null) {
                    row = parent.row
                    column = parent.column
                }
                if (containerRole == null && (parent.interactive || parent.role == "list" || parent.row != null)) {
                    containerRole = parent.role
                    containerId = id
                }
                if (parent.role == "list" || (containerRole != null && row != null)) break
                current = parent
            }
            return ActionTarget(node.role, labels.toList(), source.takeIf { labels.isNotEmpty() },
                childIds, parentId, containerRole, containerId, row, column)
        }
    }
}

/** Compare observations only within a short, uninterrupted sequence for the same control. */
internal class ControlHistory {
    data class Key(val window: Int, val node: Int, val role: String, val id: String?,
                   val left: Int, val top: Int, val right: Int, val bottom: Int)
    data class State(val checked: Boolean?, val selected: Boolean)
    private var key: Key? = null
    private var last: State? = null
    private var time = 0L

    fun clear() {
        key = null
        last = null
    }

    fun observe(target: Key, state: State, at: Long, action: Boolean): State? {
        val previous = if (target == key && at - time in 1..2500) last else null
        if (action) {
            key = target
            time = at
        }
        if (action || previous != null) last = state
        return previous?.takeIf {
            it.selected != state.selected || (it.checked != null && state.checked != null && it.checked != state.checked)
        }
    }
}
