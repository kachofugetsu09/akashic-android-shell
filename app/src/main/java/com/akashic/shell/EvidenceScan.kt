package com.akashic.shell

/** A live node. Read text only after checking the branch and the specific evidence rule. */
internal interface EvidenceNode {
    val visible: Boolean
    val safe: Boolean
    val resource: String?
    val className: CharSequence?
    val interactive: Boolean
    val scrollable: Boolean
    val role get() = Control.role(className, clickable, false, scrollable)
    val row: Int?
    val column: Int?
    fun parent(): EvidenceNode?
    val selected: Boolean
    val clickable: Boolean
    val checked: Boolean?
    val text: CharSequence?
    val description: CharSequence?
    val childCount: Int
    fun child(index: Int): EvidenceNode?
}

/** Only bounded control states are eligible for the existing interaction queue. */
internal class EvidenceScan(private val pkg: String, private val elapsed: () -> Long) {
    data class State(val role: String, val id: String?, val label: String?, val checked: Boolean?, val selected: Boolean)
    val states = mutableListOf<State>()
    val options = linkedSetOf<Int>()
    var timerSurface = false
        private set
    var countdown: Pair<String, Int>? = null
        private set
    var nodeLimit = false
        private set
    var timeLimit = false
        private set

    /** Count failed child reads against the same budget as visible controls. */
    fun scan(root: EvidenceNode) {
        val queue = ArrayDeque<EvidenceNode>()
        queue.add(root)
        var attempted = 1
        while (queue.isNotEmpty()) {
            // 1. State and duration are separate observations. An option never proves a selection.
            if (elapsed() >= 45) { timeLimit = true; return }
            val node = queue.removeFirst()
            if (!node.safe || !node.visible) continue
            val id = EventPrivacy.resourceId(node.resource, pkg)
            if (id != null && ActionContext.timerSurface(id)) {
                timerSurface = true
                val seconds = ActionContext.countdown(id, node.text) ?: ActionContext.countdown(id, node.description)
                if (seconds != null) countdown = id to seconds
                if (options.size < 8) ActionContext.timer(id, true, emptyList())?.minutes?.let(options::add)
            }
            val checked = node.checked
            if (states.size < 4 && (checked != null || node.selected)) {
                val label = setOfNotNull(ActionContext.label(node.text), ActionContext.label(node.description)).singleOrNull()
                states.add(State(node.role, id, label, checked, node.selected))
            }
            // 2. Drain children already read, even when no new reads fit.
            for (i in 0 until node.childCount) {
                if (attempted >= 72) { nodeLimit = true; break }
                if (elapsed() >= 45) { timeLimit = true; return }
                attempted++
                node.child(i)?.let(queue::addLast)
            }
        }
    }
}
