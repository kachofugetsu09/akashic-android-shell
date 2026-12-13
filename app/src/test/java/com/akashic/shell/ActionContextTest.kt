package com.akashic.shell

import org.junit.Test

class ActionContextTest {
    @Test fun diagnosticsSeparateRefreshFromMissingEvidence() {
        val summary = CaptureStats.summary()
        check(listOf("界面刷新", "无来源", "熄屏", "截断", "无线索", "未确认回执").all { it in summary })
        check(ArchivePolicy.MAX_BYTES == 16384)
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
    @Test fun genericPresetAndScopedDurations() {
        check(ActionContext.timer("timer_preset_60", false, emptyList()) == ActionContext.Timer("duration_option", 60, "id"))
        for (s in listOf("60min", "60 min", "60 分钟", "定时关闭：60分钟", "1小时", "1 hour", "60分钟后停止播放")) {
            check(ActionContext.label(s) == s)
            check(ActionContext.timer("timerMenu", false, listOf(s))?.minutes == 60)
        }
        check(ActionContext.timer("sleep_timer_disable", false, emptyList())?.action == "cancel_option")
        check(ActionContext.timer(null, true, listOf("本章结束"))?.action == "end_option")
    }
    @Test fun preservesFreeTextAndUnscopedDurations() {
        check(ActionContext.timer("play_60", false, emptyList()) == null)
        check(ActionContext.timer(null, false, listOf("60min"))?.action == "duration_unscoped")
        check(ActionContext.timer("timeRv", true, listOf("30分钟", "60分钟"))?.minutes == null)
        check(ActionContext.timer("tvTime", false, listOf("01:00:00")) == null)
        check(ActionContext.label("任意中文标题") == "任意中文标题")
    }
    @Test fun countdownNeedsGenericTimerId() {
        check(ActionContext.countdown("sleep_timer_clock", "59:58") == 3598)
        check(ActionContext.countdown("tv_close_time", "01:00:00") == 3600)
        check(ActionContext.countdown("tvTime", "59:59") == null)
        check(ActionContext.countdown("timer_60", "01:00:00") == null)
        check(ActionContext.countdown("sleep_timer_clock", "60分钟") == null)
    }
}
