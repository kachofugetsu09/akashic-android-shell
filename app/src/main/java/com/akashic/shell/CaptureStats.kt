package com.akashic.shell

import java.util.concurrent.atomic.AtomicLong

/** Process-local totals, never event contents. Queue depth is read separately from SQLite. */
internal object CaptureStats {
    val received = AtomicLong()
    val noSource = AtomicLong()
    val excluded = AtomicLong()
    val inactive = AtomicLong()
    val refresh = AtomicLong()
    val nonMain = AtomicLong()
    val unsupported = AtomicLong()
    val noEvidence = AtomicLong()
    val unknownTarget = AtomicLong()
    val sampled = AtomicLong()
    val scans = AtomicLong()
    val scanMillis = AtomicLong()
    val truncated = AtomicLong()
    val contexts = AtomicLong()
    val changed = AtomicLong()
    val failed = AtomicLong()
    val stored = AtomicLong()
    val duplicate = AtomicLong()
    val rejected = AtomicLong()
    val unconfirmed = AtomicLong()
    val expired = AtomicLong()
    val overflow = AtomicLong()
    val uploadFailures = AtomicLong()
    val bytes = AtomicLong()
    val lastAck = AtomicLong()
    fun summary() = "本次运行 · 候选 $received · 熄屏或锁定等 $inactive · 无来源 $noSource\n" +
        "非主应用窗口 $nonMain · 过滤 $excluded · 界面刷新 $refresh · 其他 $unsupported\n" +
        "扫描 $scans 次 / $scanMillis ms · 截断 $truncated · 无线索 $noEvidence\n" +
        "归档确认 ${stored.get()+duplicate.get()}（重复 ${duplicate.get()}） · 拒收 $rejected · 未确认回执 $unconfirmed\n" +
        "目标不明 $unknownTarget · 合并/限频 $sampled · 界面补充 $contexts\n" +
        "过期 $expired · 溢出 $overflow · 处理失败 $failed · 请求失败 $uploadFailures"
    fun dump() = "eligible=$received noSource=$noSource excluded=$excluded unknownTarget=$unknownTarget sampled=$sampled " +
        "inactive=$inactive nonMain=$nonMain refresh=$refresh unsupported=$unsupported noEvidence=$noEvidence " +
        "scans=$scans scanMs=$scanMillis truncated=$truncated contexts=$contexts transitions=$changed errors=$failed\n" +
        "    stored=$stored duplicate=$duplicate rejected=$rejected missingAck=$unconfirmed expired=$expired overflow=$overflow " +
        "uploadFailures=$uploadFailures interactionBytes=$bytes lastAckMs=$lastAck"
}

internal object ArchivePolicy {
    const val MAX_AGE = 24L * 3600 * 1000
    const val MAX_BYTES = 2048 // serialized bytes per row; 1000 rows < 2 MiB (excl SQLite pages)
    fun activeReceipt(status: String?) = when (status) {
        "stored", "duplicate" -> true
        "rejected", "conflict" -> false
        else -> null
    }
}
