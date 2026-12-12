package com.akashic.shell

import org.junit.Test

class EventPrivacyTest {
    @Test fun hardBlocksWin() {
        for (pkg in listOf("com.ss.android.lark", "com.ss.android.lark.beta", "com.larksuite.suite", "com.volcengine.corplink", "com.arraynetworks.authentication")) {
            check(EventPrivacy.mode(pkg, emptySet(), setOf(pkg)) == "locked")
        }
    }
    @Test fun optInOnly() {
        val p = "org.example.reader"
        check(EventPrivacy.mode(p, emptySet(), emptySet()) == "normal")
        check(EventPrivacy.mode(p, emptySet(), setOf(p)) == "record")
        check(EventPrivacy.mode(p, setOf(p), setOf(p)) == "blocked")
    }
    @Test fun noFreeText() {
        listOf("123456", "会议资料", "定时关闭：会议资料", "https://example.org", "").forEach { check(EventPrivacy.caption(it) == null) }
        listOf("定时关闭", "30分钟", "00:20:00", "暂停").forEach { check(EventPrivacy.caption(it) == it) }
        check(EventPrivacy.resourceId("other:id/button", "reader") == null)
        check(EventPrivacy.resourceId("reader:id/timer_button", "reader") == "timer_button")
    }
}
