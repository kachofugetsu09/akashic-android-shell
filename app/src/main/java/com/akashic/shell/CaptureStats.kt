package com.akashic.shell

import java.util.concurrent.atomic.AtomicLong

/** Process-local totals, never event contents. Queue depth is read separately from SQLite. */
internal object CaptureStats {
    val received = AtomicLong()
    val noSource = AtomicLong()
    val noSourceActions = AtomicLong()
    val eventOnly = AtomicLong()
    val actions = AtomicLong()
    val named = AtomicLong()
    val grouped = AtomicLong()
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
    val throttled = AtomicLong()
    val superseded = AtomicLong()
    val invalidated = AtomicLong()
    val rootRejected = AtomicLong()
    private val nodeLimit = AtomicLong()
    private val timeLimit = AtomicLong()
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

    fun recordScan(scan: EvidenceScan) {
        if (scan.nodeLimit || scan.timeLimit) truncated.incrementAndGet()
        if (scan.nodeLimit) nodeLimit.incrementAndGet()
        if (scan.timeLimit) timeLimit.incrementAndGet()
    }

    fun summary() = "本次运行 · 候选 $received · 熄屏或锁定等 $inactive · 无来源 $noSource\n" +
        "有来源动作 $actions · 有名称 $named · 有容器或位置 $grouped · 状态变化 $changed\n" +
        "无来源点击类 $noSourceActions · 仅记动作 $eventOnly\n" +
        "非主应用窗口 $nonMain · 过滤 $excluded · 界面刷新 $refresh · 其他 $unsupported\n" +
        "扫描 $scans 次 / $scanMillis ms · 截断 $truncated · 无线索 $noEvidence\n" +
        "限频 $throttled · 动作替换 $superseded · 失效 $invalidated · 根不可用 $rootRejected\n" +
        "节点上限 $nodeLimit · 超时 $timeLimit\n" +
        "归档确认 ${stored.get()+duplicate.get()}（重复 ${duplicate.get()}） · 拒收 $rejected · 未确认回执 $unconfirmed\n" +
        "目标不明 $unknownTarget · 合并/限频 $sampled · 界面补充 $contexts\n" +
        "过期 $expired · 溢出 $overflow · 处理失败 $failed · 请求失败 $uploadFailures"
    fun dump() = "eligible=$received noSource=$noSource excluded=$excluded unknownTarget=$unknownTarget sampled=$sampled " +
        "inactive=$inactive nonMain=$nonMain refresh=$refresh unsupported=$unsupported noEvidence=$noEvidence " +
        "actions=$actions named=$named grouped=$grouped noSourceActions=$noSourceActions eventOnly=$eventOnly " +
        "scans=$scans scanMs=$scanMillis truncated=$truncated contexts=$contexts transitions=$changed errors=$failed\n" +
        "    throttled=$throttled superseded=$superseded invalidated=$invalidated rootRejected=$rootRejected " +
        "nodeLimit=$nodeLimit timeLimit=$timeLimit\n" +
        "    stored=$stored duplicate=$duplicate rejected=$rejected missingAck=$unconfirmed expired=$expired overflow=$overflow " +
        "uploadFailures=$uploadFailures interactionBytes=$bytes lastAckMs=$lastAck"
}

internal object ArchivePolicy {
    const val MAX_AGE = 24L * 3600 * 1000
    const val MAX_BYTES = 16384 // serialized bytes per row; bounded by 1000-row outbox and 24h expiry
    fun activeReceipt(status: String?) = when (status) {
        "stored", "duplicate" -> true
        "rejected", "conflict" -> false
        else -> null
    }
}
