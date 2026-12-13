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

    // App-level policy controls collection. Normalize visible control text without keyword redaction.
    fun cleanText(value: CharSequence?, maxLen: Int = 256): String? {
        if (value == null) return null
        val text = value.toString().trim()
        if (text.isEmpty()) return null
        if (text.length <= maxLen) return text
        var end = maxLen
        if (text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }

    fun caption(value: CharSequence?): String? = cleanText(value, 160)

    private val resource = Regex("[A-Za-z_][A-Za-z_0-9]{0,63}")
    fun resourceId(value: String?, pkg: String): String? = value?.takeIf {
        it.startsWith("$pkg:id/") || it.startsWith("android:id/")
    }?.substringAfter(":id/")?.takeIf { resource.matches(it) }
}
