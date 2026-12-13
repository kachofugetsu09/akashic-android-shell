package com.akashic.shell

import org.junit.Test

class EvidenceScanTest {
    private val pkg = "org.example.reader"
    private class Node(
        id: String? = null,
        vararg children: Node?,
        val label: String? = null,
        override val description: String? = null,
        override val hint: CharSequence? = null,
        override val safe: Boolean = true,
        override val visible: Boolean = true,
        override val editable: Boolean = false,
        override val focused: Boolean = false,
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

    @Test fun collectsVisibleTextsInputsAndStatesAcrossInvisibleWrappers() {
        val crossPkg = Node(label = "别的包", selected = true, safe = false)
        val input = Node("search_box", label = "Akashic watch", hint = "搜索", editable = true, focused = true)
        val text = Node(label = "《神明模拟器》最新章", checked = false)
        val wrapper = Node(null, Node(label = "暂停", selected = true), visible = false)
        val result = scan(Node(null, crossPkg, input, text, wrapper))
        check(crossPkg.textReads == 0)
        check(result.texts.containsAll(listOf("Akashic watch", "《神明模拟器》最新章", "暂停")))
        check(result.inputs.size == 1 && result.inputs.single().text == "Akashic watch" && result.inputs.single().hint == "搜索")
        check(result.states.size == 2)
        check(result.states.first().checked == false && result.states.first().label == "《神明模拟器》最新章")
        check(result.states.last().selected && result.states.last().label == "暂停")
    }

    @Test fun budgetIncludesMissingChildrenAndRootReadTime() {
        val wide = Node().apply { repeat(300) { items.add(null) } }
        check(scan(wide).nodeLimit && wide.reads == EvidenceScan.MAX_NODES - 1)
        val slow = Node(label = "播放", selected = true)
        check(scan(slow) { EvidenceScan.MAX_MS }.timeLimit && slow.textReads == 0)
    }

    @Test fun timerOptionsRemainSeparateFromReadouts() {
        val menu = scan(Node("timing_list", Node("timer_preset_60")))
        check(menu.timerSurface && menu.options.single() == 60 && menu.countdown == null)
        val timer = scan(Node("sleep_timer_clock", label = "59:58"))
        check(timer.options.isEmpty() && timer.countdown == ("sleep_timer_clock" to 3598))
    }

    @Test fun actionsExtractFreeTextAndMultiLabelCards() {
        val child = Node(description = "自定义卡片标题")
        val target = Node(null, Node(null, child), clickable = true)
        val group = Node(label = "外层容器", clickable = true, row = 5)
        target.owner = group
        val item = ActionTarget.read(target, "org.example.unseen", emptyList()) { 0L }
        check(item.labels == listOf("自定义卡片标题") && item.labelSource == "child")
        check(item.row == 5 && item.containerRole == "item" && group.textReads == 0)

        val button = Node(className = "android.widget.Button", clickable = true)
        val event = ActionTarget.read(button, "org.example.other", listOf("任意自由按钮名")) { 0L }
        check(event.role == "button" && event.labelSource == "event" && event.labels.single() == "任意自由按钮名")

        val card = Node(null, Node(label = "标题"), Node(label = "副标题"), clickable = true)
        val multi = ActionTarget.read(card, pkg, emptyList()) { 0L }
        check(multi.labels == listOf("标题", "副标题") && multi.labelSource == "child")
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
