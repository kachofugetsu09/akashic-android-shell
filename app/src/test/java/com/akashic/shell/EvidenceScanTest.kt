package com.akashic.shell

import org.junit.Test

class EvidenceScanTest {
    private val pkg = "org.example.reader"
    private class Node(
        id: String? = null,
        vararg children: Node?,
        val label: String? = null,
        override val description: String? = null,
        override val safe: Boolean = true,
        override val visible: Boolean = true,
        override val className: String = "android.view.View",
        override val row: Int? = null,
        override val column: Int? = null,
        override val scrollable: Boolean = false,
        override val selected: Boolean = false,
        override val clickable: Boolean = false,
        override val checked: Boolean? = null,
        override val resource: String? = id?.let { "org.example.reader:id/$it" },
    ) : EvidenceNode {
        val items = children.toMutableList()
        var owner: Node? = null
        override fun parent() = owner
        override val interactive get() = clickable || scrollable
        var reads = 0
        var textReads = 0
        override val text get() = label.also { textReads++ }

        override val childCount get() = items.size
        override fun child(index: Int): Node? {
            reads++
            return items[index]
        }
    }

    private fun scan(node: Node, elapsed: () -> Long = { 0L }) = EvidenceScan(pkg, elapsed).apply { scan(node) }

    @Test fun stateWithoutIdDoesNotCopyPageTextOrReadDeniedBranches() {
        val privateValue = Node(label = "播放", selected = true, safe = false)
        val text = Node(label = "无关正文", checked = false)
        val result = scan(Node(null, privateValue, text, Node(label = "暂停", selected = true)))
        check(privateValue.textReads == 0)
        check(result.states.size == 2)
        check(result.states.first().checked == false && result.states.first().label == null)
        check(result.states.last().selected && result.states.last().label == "暂停")
    }

    @Test fun budgetIncludesMissingChildrenAndRootReadTime() {
        val wide = Node().apply { repeat(120) { items.add(null) } }
        check(scan(wide).nodeLimit && wide.reads == 71)
        val slow = Node(label = "播放", selected = true)
        check(scan(slow) { 45 }.timeLimit && slow.textReads == 0)
    }

    @Test fun timerOptionsRemainSeparateFromReadouts() {
        val menu = scan(Node("timing_list", Node("timing_stop_play_60")))
        check(menu.timerSurface && menu.options.single() == 60 && menu.countdown == null)
        val timer = scan(Node("tv_timing_stop_play_clock", label = "59:58"))
        check(timer.options.isEmpty() && timer.countdown == ("tv_timing_stop_play_clock" to 3598))
    }

    @Test fun anonymousActionsFindAPassiveCaptionAndKeepGroupTextPrivate() {
        val child = Node(description = "喜欢")
        val target = Node(null, Node(null, child), clickable = true)
        val group = Node(label = "正文", clickable = true, row = 5)
        target.owner = group
        val item = ActionTarget.read(target, "org.example.unseen", emptyList()) { 0L }
        check(item.labels == listOf("喜欢") && item.labelSource == "child")
        check(item.row == 5 && item.containerRole == "item" && group.textReads == 0)
        val button = Node(className = "android.widget.Button", clickable = true)
        val event = ActionTarget.read(button, "org.example.other", listOf("收藏")) { 0L }
        check(event.role == "button" && event.labelSource == "event" && event.labels.single() == "收藏")
        check(ActionTarget.read(button, pkg, listOf("未授权的内容")) { 0L }.labels.isEmpty())
    }

    @Test fun ambiguousActionsDoNotBorrowAnOptionOrAnUnsafeLabel() {
        val denied = Node(label = "播放", safe = false)
        val inner = Node(label = "收藏", clickable = true)
        for (other in listOf(denied, inner, null)) {
            val source = Node(null, Node(label = "分享"), other)
            check(ActionTarget.read(source, pkg, listOf("分享")) { 0L }.labels.isEmpty())
        }
        check(denied.textReads == 0 && inner.textReads == 0)
        val choices = Node(null, Node(label = "播放"), Node(label = "暂停"))
        check(ActionTarget.read(choices, pkg, emptyList()) { 0L }.labels.size == 2)
        val wide = Node().apply { repeat(30) { items.add(Node()) } }
        check(ActionTarget.read(wide, pkg, emptyList()) { 0L }.labels.isEmpty() && wide.reads == 0)
        val slow = Node(null, Node(label = "分享"), Node(label = "收藏"))
        val partial = ActionTarget.read(slow, pkg, emptyList()) { if (slow.reads == 0) 0L else 13L }
        check(partial.labels.isEmpty() && slow.reads == 1)
    }

    @Test fun checkedAndSelectedChangesRequireTheSameRecentControl() {
        val history = ControlHistory()
        val key = ControlHistory.Key(1, 20, "switch", null, 0, 0, 25, 25)
        val off = ControlHistory.State(false, false)
        val on = ControlHistory.State(true, false)
        check(history.observe(key, off, 100, true) == null)
        check(history.observe(key.copy(window = 2), on, 110, false) == null)
        check(history.observe(key.copy(node = 21), on, 120, false) == null)
        check(history.observe(key.copy(top = 1), on, 130, false) == null)
        check(history.observe(key, on, 150, false) == off)
        check(history.observe(key, on, 160, false) == null)
        check(history.observe(key, on.copy(selected = true), 180, false) == on)
        check(history.observe(key, off, 2601, false) == null)
        history.observe(key, off, 2700, true)
        history.clear()
        check(history.observe(key, on, 2800, false) == null)
    }
}
