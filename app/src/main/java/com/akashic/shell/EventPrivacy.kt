package com.akashic.shell

/** Local policy takes precedence over every remote subscription. */
internal object EventPrivacy {
    private val protected = setOf(
        "com.ss.android.lark", "com.larksuite.suite", "com.bytedance.lark",
        "com.volcengine.corplink", "com.arraynetworks.authentication",
        "com.tencent.wework", "com.alibaba.android.rimet", "com.microsoft.teams",
        "com.didi.es.psngr", "com.tencent.wemeet.app", "com.azure.authenticator",
        "com.google.android.apps.authenticator2",
    )
    fun locked(pkg: String) = protected.any { pkg == it || pkg.startsWith("$it.") || pkg.startsWith("$it:") }

    fun blocked(pkg: String, denied: Set<String>) = pkg.substringBefore(':') in denied || locked(pkg)

    fun mode(pkg: String, denied: Set<String>, allowed: Set<String>, defaultRecord: Boolean): String = when {
        locked(pkg) -> "locked"
        pkg.substringBefore(':') in denied -> "blocked"
        pkg.isBlank() -> "normal"
        defaultRecord || pkg in allowed -> "record"
        else -> "normal"
    }

    // Never serialize arbitrary text, even for a selected app. Only these whole control
    // captions and bounded durations are meaningful without surrounding screen content.
    private val caption = Regex("(?:定时(?:关闭|停止|播放|关机)?|关闭定时|取消定时|睡眠定时器|播放|暂停|停止|继续|开启|打开|关闭|取消|确定|确认|完成|保存|删除|启用|停用|稍后提醒|本章结束|播完本章|播完本集|[1-9][0-9]{0,2}\\s*(?:分钟|小时|分|章|集|min|minutes?)|[0-5]?[0-9]:[0-5][0-9](?::[0-5][0-9])?|sleep timer|timer|play|pause|stop|cancel|save|done|ok)", RegexOption.IGNORE_CASE)
    fun caption(value: CharSequence?): String? = value?.takeIf { it.length in 1..32 }
        ?.toString()?.trim()?.takeIf { caption.matches(it) }

    private val resource = Regex("[A-Za-z_][A-Za-z_0-9]{0,63}")
    fun resourceId(value: String?, pkg: String): String? = value?.takeIf {
        it.startsWith("$pkg:id/") || it.startsWith("android:id/")
    }?.substringAfter(":id/")?.takeIf { resource.matches(it) }
}
