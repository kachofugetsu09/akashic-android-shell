package com.akashic.shell

import org.junit.Test

class ActionContextTest {
    @Test fun diagnosticsSeparateRefreshFromMissingEvidence() {
        val summary = CaptureStats.summary()
        check(listOf("界面刷新", "无来源", "熄屏", "截断", "无线索", "未确认回执").all { it in summary })
        check("video_title" in ActionContext.titles.getValue(ActionContext.BILI))
        check(ActionContext.titles[ActionContext.X] == null)
        check(ArchivePolicy.MAX_BYTES == 2048)
    }
    @Test fun ackRequiresSpecificEvidence() {
        check(ArchivePolicy.activeReceipt("stored") == true)
        check(ArchivePolicy.activeReceipt("duplicate") == true)
        check(ArchivePolicy.activeReceipt("rejected") == false)
        check(ArchivePolicy.activeReceipt("conflict") == false)
        check(ArchivePolicy.activeReceipt(null) == null)
        check(ArchivePolicy.activeReceipt("ok") == null)
        check(ArchivePolicy.MAX_AGE == 86400000L)
    }
    @Test fun realPresetAndScopedDurations() {
        val b = ActionContext.BILI
        check(ActionContext.timer(b, "timing_stop_play_60", false, emptyList()) == ActionContext.Timer("duration_option", 60, "id"))
        for (s in listOf("60min", "60 min", "60 分钟", "定时关闭：60分钟", "1小时", "1 hour", "60分钟后停止播放")) {
            check(ActionContext.label(s) == s)
            check(ActionContext.timer(ActionContext.QD, "lstTTSMenuTime", false, listOf(s))?.minutes == 60)
        }
        check(ActionContext.timer(b, "timing_stop_play_disable", false, emptyList())?.action == "cancel_option")
        check(ActionContext.timer(b, null, true, listOf("本章结束"))?.action == "end_option")
    }
    @Test fun noAssumedSuccessOrUnrelatedDuration() {
        check(ActionContext.timer("com.tencent.mm", "timing_stop_play_60", true, listOf("60min")) == null)
        check(ActionContext.timer(ActionContext.BILI, null, false, listOf("60min"))?.action == "duration_unscoped")
        check(ActionContext.timer(ActionContext.QD, "timeRv", true, listOf("30分钟", "60分钟"))?.minutes == null)
        check(ActionContext.timer(ActionContext.QD, "tvTime", false, listOf("01:00:00")) == null)
        check(ActionContext.label("定时关闭：会议资料") == null)
    }
    @Test fun countdownNeedsTimerId() {
        check(ActionContext.countdown(ActionContext.BILI, "tv_timing_stop_play_clock", "59:58") == 3598)
        check(ActionContext.countdown(ActionContext.QD, "tv_close_time", "01:00:00") == 3600)
        check(ActionContext.countdown(ActionContext.QD, "tvTime", "59:59") == null)
        check(ActionContext.countdown(ActionContext.BILI, "timing_stop_play_60", "01:00:00") == null)
        check(ActionContext.countdown(ActionContext.BILI, "tv_timing_stop_play_clock", "60分钟") == null)
    }
    @Test fun narrowResultHeadersAndLinks() {
        check(ActionContext.phrase("神明模拟器") == "神明模拟器")
        check(ActionContext.phrase("DeepSeek V4.1") == "DeepSeek V4.1")
        listOf("123456", "登录验证码", "公司周报", "A@b.cc", "提交 https://x.com", "abc123456", "搜索", "token=foo").forEach { check(ActionContext.phrase(it) == null) }
        check(ActionContext.postId("https://x.com/test/status/123456789?s=20") == "123456789")
        check(ActionContext.postId("https://x.com/messages/123456789") == null)
        check(ActionContext.postId("https://x.com.example.com/a/status/123456789") == null)
    }
}
