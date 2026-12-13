package com.akashic.shell

import org.junit.Test

class EventPrivacyTest {
    @Test fun hardBlocksWin() {
        for (pkg in listOf("com.ss.android.lark", "com.ss.android.lark.beta", "com.larksuite.suite", "com.volcengine.corplink", "com.arraynetworks.authentication", "com.tencent.wemeet.app", "com.didi.es.psngr", "com.ss.android.lark:push")) {
            check(EventPrivacy.mode(pkg, emptySet(), setOf(pkg), true) == "locked")
        }
    }
    @Test fun blacklistCoversNewAppsAndRespectsExclusions() {
        val p = "org.example.unseen"
        check(EventPrivacy.mode(p, emptySet(), emptySet(), true) == "record")
        check(EventPrivacy.mode(p, setOf(p), emptySet(), true) == "blocked")
        check(EventPrivacy.mode("$p:process", setOf(p), setOf(p), true) == "blocked")
        check(EventPrivacy.mode("", emptySet(), emptySet(), true) == "normal")
        check(EventPrivacy.mode("com.ss.android.larkalike", emptySet(), emptySet(), true) == "record")
    }
    @Test fun optInOnly() {
        val p = "org.example.reader"
        check(EventPrivacy.mode(p, emptySet(), emptySet(), false) == "normal")
        check(EventPrivacy.mode(p, emptySet(), setOf(p), false) == "record")
        check(EventPrivacy.mode(p, setOf(p), setOf(p), false) == "blocked")
    }
    @Test fun appLevelTextAndResourceIds() {
        check(EventPrivacy.caption("") == null)
        check(EventPrivacy.caption("   ") == null)
        for (text in listOf("定时关闭", "30分钟", "00:20:00", "暂停", "任意按钮名称", "验证码 123456", "https://example.org")) {
            check(EventPrivacy.caption(text) == text)
        }
        check(EventPrivacy.cleanText("a".repeat(300), 160)?.length == 160)
        check(EventPrivacy.resourceId("other:id/button", "reader") == null)
        check(EventPrivacy.resourceId("reader:id/timer_button", "reader") == "timer_button")
    }
}
