package com.akashic.shell

import android.text.InputType
import org.junit.Assert.*
import org.junit.Test

class TracePageTest {
    private class Node(
        private val label: String,
        override val visible: Boolean = true,
        override val allowed: Boolean = true,
        val children: List<TraceNode?> = emptyList(),
    ) : TraceNode {
        override val childCount get() = children.size
        override fun child(index: Int) = children[index]
        override fun fields(): Map<String, Any> {
            check(visible && allowed)
            return mutableMapOf<String, Any>().apply { TraceText.put(this, "text", label) }
        }
    }

    @Test fun invisibleWrapperDoesNotHideVisibleChildrenOrChangeTheirPaths() {
        val page = TracePage.read(Node("wrapper", visible = false, children = listOf(
            Node("Open"), null, Node("Open"), Node("private", allowed = false, children = listOf(Node("nested"))),
        ))) { false }
        assertEquals(listOf("0.0", "0.2"), page.nodes.map { it["path"] })
        assertEquals(listOf("Open", "Open"), page.nodes.map { it["text"] })
        assertEquals(mapOf("missing_child" to 1, "excluded" to 1), page.omissions)
    }

    @Test fun partialReadHasAReasonAndNeverChangesTheOriginalWording() {
        val title = "第 2026 期（“日落”）\n🌙"
        val page = TracePage.read(Node(title, children = listOf(Node("later")))) { true }
        assertEquals(title, page.nodes.single()["text"])
        assertEquals(1, page.omissions["timeout"])
        val wide = TracePage.read(Node("wide", children = List(3000) { null })) { false }
        assertEquals(1024, wide.visited)
        assertEquals(1, wide.omissions["node_limit"])
    }

    @Test fun unchangedSiblingCanMoveButAReusedBoxWithNewTextCannotBeShared() {
        val before = TracePage.read(Node("root", children = listOf(
            Node("old", children = listOf(Node("extra"))), Node("same"),
        ))) { false }
        val after = TracePage.read(Node("root", children = listOf(Node("new"), Node("same")))) { false }
        assertEquals(listOf(0, after.nodes[1], 3), after.encodeAgainst(before))
    }

    @Test fun continuousRefreshesSlowDownUntilTheNextActionOrNewWindow() {
        val reads = TraceSampling()
        assertFalse(reads.passive("content", 1000, entering = true))
        for (t in 2L..4L) assertFalse(reads.passive("content", t * 1000, entering = false))
        assertTrue(reads.passive("content", 4200, entering = false))
        assertFalse(reads.passive("touch", 4205, entering = false))
        assertFalse(reads.passive("content", 5600, entering = false))
        assertTrue(reads.passive("content", 7300, entering = false))
        assertFalse(reads.passive("content", 7400, entering = true))
        assertFalse(reads.passive("content", 11200, entering = false))
    }

    @Test fun rapidTapsDeferOnlyRedundantScansAndStillSampleLongBursts() {
        val reads = TraceSampling()
        assertTrue(reads.early("click", 500, entering = false, age = 12))
        assertFalse(reads.early("click", 531, entering = false, age = 31))
        assertTrue(reads.early("click", 639, entering = false, age = 139))
        assertTrue(reads.early("click", 653, entering = true, age = 14))
        for (t in 1L..19L) assertFalse(reads.early("click", 653 + t * 40, entering = false, age = t * 40))
        assertTrue(reads.early("click", 1453, entering = false, age = 800))
    }

    @Test fun preservesTextWithoutRedactionAndClipsUnicodeAtTheSizeLimit() {
        val page = TracePage.read(Node("验证码 123456", children = listOf(
            Node("a".repeat(16383) + "🌙"), Node("a".repeat(16382) + "🌙"),
        ))) { false }
        assertEquals("验证码 123456", page.nodes[0]["text"])
        assertEquals("a".repeat(16383), page.nodes[1]["text"])
        assertTrue((page.nodes[2]["text"] as String).endsWith("🌙"))
        assertEquals(1, page.omissions["clipped"])
    }

    @Test fun inputVariationsDependOnTheFieldClassAndIgnorePresentationFlags() {
        assertTrue(passwordInput(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        assertTrue(passwordInput(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(passwordInput(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI))
        assertFalse(passwordInput(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL))
        assertFalse(passwordInput(InputType.TYPE_NULL))
    }

    @Test fun lateSplashCannotCancelAValidWindowAndLeavingBreaksContinuity() {
        val order = TraceOrder()
        val scope = order.enter("test", 36, 28994690)
        assertNull(order.enter("test", 35, 28994378))
        assertNull(order.leave(28994000))
        assertEquals(scope, order.active)
        assertEquals(scope, order.enter("test", 36, 28994685))
        assertEquals(scope, order.leave(28996000))
        assertNull(order.enter("test", 36, 28995900))
        val next = order.enter("test", 36, 28997000)
        assertNotEquals(scope, next)
        assertNotEquals(next, order.enter("other", 36, 28998000))
    }
}
