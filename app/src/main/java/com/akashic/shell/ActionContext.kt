package com.akashic.shell

/** Generic UI text and timer helpers without app-specific rules. */
internal object ActionContext {
    private val units = Regex("""(?:设置)?(?:睡眠定时器|定时关闭|定时停止播放|定时|sleep timer)?[ :：]*([1-9][0-9]{0,2})\s*(分钟|分|min(?:ute)?s?|小时|hours?|h)(?:后(?:自动)?(?:关闭|停止播放|暂停))?""", RegexOption.IGNORE_CASE)
    private val clock = Regex("""(?:剩余|定时关闭|定时|倒计时)?[ :：]*(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?:后(?:自动)?(?:关闭|停止播放|暂停))?""")
    private val wordBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|_+")
    fun words(id: String) = id.split(wordBoundary).map { it.lowercase() }

    fun timerSurface(id: String?) = id != null && timerSurface(words(id))
    fun timerSurface(parts: List<String>): Boolean {
        return parts.any { it == "timer" || it == "timing" || it == "countdown" } ||
            ("time" in parts && ("close" in parts || "sleep" in parts || "count" in parts))
    }

    fun minutes(label: String): Int? {
        val match = units.matchEntire(label) ?: return null
        val unit = match.groupValues[2]
        val scale = if (unit == "小时" || unit.startsWith("h", true)) 60 else 1
        return (match.groupValues[1].toInt() * scale).takeIf { it in 1..720 }
    }

    private val readouts = setOf("timer", "timing", "countdown", "clock", "time", "remaining", "tip")
    fun countdown(id: String, raw: CharSequence?): Int? {
        if (raw == null || raw.length > 40) return null
        val parts = words(id)
        if (!timerSurface(parts) || parts.last() !in readouts) return null
        val (h, m, s) = clock.matchEntire(raw.toString().trim())?.destructured ?: return null
        return ((h.toIntOrNull() ?: 0) * 3600 + m.toInt() * 60 + s.toInt()).takeIf { it in 1..43200 }
    }

    fun label(raw: CharSequence?): String? = EventPrivacy.cleanText(raw, 160)

    data class Timer(val action: String, val minutes: Int? = null, val source: String)
    fun timer(id: String?, scoped: Boolean, labels: List<String>): Timer? {
        val surface = timerSurface(id)
        if (surface && id != null) {
            val parts = words(id)
            if (parts.last() in setOf("disable", "cancel")) return Timer("cancel_option", source = "id")
            parts.last().toIntOrNull()?.takeIf { it in 1..720 }?.let { return Timer("duration_option", it, "id") }
        }
        val explicit = labels.any { it.contains("定时") || it.contains("timer", true) || it.contains("后关闭") || it.contains("后停止播放") }
        val context = scoped || surface || explicit
        val values = labels.mapNotNull(::minutes).distinct()
        if (values.size == 1) return Timer(if (context) "duration_option" else "duration_unscoped", values.single(), "label")
        if (labels.any { it in setOf("关闭定时", "取消定时", "取消定时关闭", "不定时", "不开定时") }) return Timer("cancel_option", source = "label")
        if (!context) return null
        if (labels.any { it.contains("本章") || it.contains("本集") || it == "当前章节结束" }) return Timer("end_option", source = "label")
        return Timer("timer_control", source = if (explicit) "label" else "id")
    }
}
