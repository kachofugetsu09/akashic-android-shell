package com.akashic.shell

/** A live node. App-level policy governs what may be collected. */
internal interface EvidenceNode {
    val visible: Boolean
    val safe: Boolean
    val resource: String?
    val className: CharSequence?
    val interactive: Boolean
    val editable: Boolean get() = false
    val focused: Boolean get() = false
    val scrollable: Boolean
    val role get() = Control.role(className, clickable, editable, scrollable)
    val row: Int?
    val column: Int?
    fun parent(): EvidenceNode?
    val selected: Boolean
    val clickable: Boolean
    val checked: Boolean?
    val text: CharSequence?
    val description: CharSequence?
    val hint: CharSequence? get() = null
    val childCount: Int
    fun child(index: Int): EvidenceNode?
}

/** Collect visible page text, inputs, control states and generic timer evidence within a soft budget. */
internal class EvidenceScan(private val pkg: String, private val elapsed: () -> Long) {
    data class State(val role: String, val id: String?, val label: String?, val checked: Boolean?, val selected: Boolean)
    data class InputValue(val id: String?, val hint: String?, val text: String, val focused: Boolean)

    val texts = linkedSetOf<String>()
    val inputs = mutableListOf<InputValue>()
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

    companion object {
        const val MAX_NODES = 256
        const val MAX_MS = 90L
        const val MAX_TEXT_ITEMS = 64
        const val MAX_TEXT_CHARS = 6000
    }

    /** Count failed child reads against the same budget as visible controls. */
    fun scan(root: EvidenceNode) {
        val queue = ArrayDeque<EvidenceNode>()
        queue.add(root)
        var attempted = 1
        var totalChars = 0
        while (queue.isNotEmpty()) {
            if (elapsed() >= MAX_MS) { timeLimit = true; return }
            val node = queue.removeFirst()
            if (!node.safe) continue
            val id = EventPrivacy.resourceId(node.resource, pkg)
            if (node.visible) {
                val rawText = EventPrivacy.cleanText(node.text, 240)
                val rawDesc = EventPrivacy.cleanText(node.description, 240)
                if (id != null && ActionContext.timerSurface(id)) {
                    timerSurface = true
                    val seconds = ActionContext.countdown(id, node.text) ?: ActionContext.countdown(id, node.description)
                    if (seconds != null) countdown = id to seconds
                    if (options.size < 8) ActionContext.timer(id, true, emptyList())?.minutes?.let(options::add)
                }
                if (node.editable && inputs.size < 8) {
                    val value = rawText ?: ""
                    val hintText = EventPrivacy.cleanText(node.hint, 80)
                    if (value.isNotEmpty() || hintText != null) {
                        inputs.add(InputValue(id, hintText, value, node.focused))
                    }
                }
                fun addText(s: String?) {
                    if (s == null || texts.size >= MAX_TEXT_ITEMS || totalChars >= MAX_TEXT_CHARS) return
                    if (texts.add(s)) totalChars += s.length
                }
                addText(rawText)
                if (rawDesc != rawText) addText(rawDesc)
                val checked = node.checked
                if (states.size < 12 && (checked != null || node.selected)) {
                    val label = rawText ?: rawDesc
                    states.add(State(node.role, id, label, checked, node.selected))
                }
            }
            for (i in 0 until node.childCount) {
                if (attempted >= MAX_NODES) { nodeLimit = true; break }
                if (elapsed() >= MAX_MS) { timeLimit = true; return }
                attempted++
                node.child(i)?.let(queue::addLast)
            }
        }
    }
}
