package com.akashic.shell

/** UI evidence, not inferred intent. IDs are scoped to the app that owns them. */
internal object ActionContext {
    const val BILI = "tv.danmaku.bili"
    const val QD = "com.qidian.QDReader"
    const val X = "com.twitter.android"
    val media = setOf(BILI, QD, "com.netease.cloudmusic", "com.google.android.apps.youtube.music", "com.google.android.youtube")
    private val preset = Regex("timing_stop_play_(15|30|60)")
    private val units = Regex("""(?:设置)?(?:睡眠定时器|定时关闭|定时停止播放|定时|sleep timer)?[ :：]*([1-9][0-9]{0,2})\s*(分钟|分|min(?:ute)?s?|小时|hours?|h)(?:后(?:自动)?(?:关闭|停止播放|暂停))?""", RegexOption.IGNORE_CASE)
    private val clock = Regex("""(?:剩余|定时关闭|定时|倒计时)?[ :：]*(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?:后(?:自动)?(?:关闭|停止播放|暂停))?""")
    private val actions = setOf("定时停止播放", "定时暂停", "定时关机", "不定时", "不开启", "不启用", "关闭计时", "不开定时", "停止计时", "取消定时关闭", "播完当前章节", "当前章节结束", "听完本章", "本集结束", "播放至本集结束", "自定义", "倍速", "上一章", "下一章", "下一集", "选集", "目录", "书架", "加入书架", "听书", "继续听书", "搜索", "展开", "展开全文", "显示更多", "收藏", "取消收藏", "点赞", "取消点赞", "转发", "分享", "评论", "关注", "取消关注", "加入书签", "移除书签", "书签", "回复", "查看回复", "Show more", "Like", "Unlike", "Bookmark", "Repost", "Reply", "Follow", "Search")
    private val speed = Regex("""[0-3](?:[.]\d{1,2})?\s*(?:倍速|倍|[xX×])""")
    val timerReadouts = mapOf(
        BILI to listOf("tv_timing_stop_play_clock", "tv_timing_stop_play_tip", "player_widget_timer", "gemini_halfscreen_listen_timer"),
        QD to listOf("tv_close_time", "new_audio_tv_header_count_timetitle", "new_audio_tv_header_time", "layoutTTSMenuTime", "tv_timing"),
    )
    private val timerMenu = mapOf(
        BILI to setOf("timing_list", "timing_button", "timing_stop_play_rg", "timing_stop_play_custom", "timing_stop_play_disable", "menu_item_timing_layout"),
        QD to setOf("layoutCloseTime", "layoutTTSMenuTimeRoot", "lstTTSMenuTime", "layoutTTSMenuTime", "layoutCountTimer"),
    )
    fun timerSurface(pkg: String, id: String?) = id != null && (id in timerMenu[pkg].orEmpty() ||
        id in timerReadouts[pkg].orEmpty() || (pkg == BILI && preset.matches(id)))

    fun minutes(label: String): Int? {
        val match = units.matchEntire(label) ?: return null
        val unit = match.groupValues[2]
        val scale = if (unit == "小时" || unit.startsWith("h", true)) 60 else 1
        return (match.groupValues[1].toInt() * scale).takeIf { it in 1..720 }
    }
    fun countdown(pkg: String, id: String, raw: CharSequence?): Int? {
        if (id !in timerReadouts[pkg].orEmpty() || raw == null || raw.length > 40) return null
        val (h, m, s) = clock.matchEntire(raw.toString().trim())?.destructured ?: return null
        return ((h.toIntOrNull() ?: 0) * 3600 + m.toInt() * 60 + s.toInt()).takeIf { it in 1..43200 }
    }
    fun label(raw: CharSequence?): String? {
        if (raw == null || raw.length !in 1..40) return null
        val text = raw.toString().trim()
        return EventPrivacy.caption(text) ?: text.takeIf { it in actions || minutes(it) != null || speed.matches(it) }
    }
    data class Timer(val action: String, val minutes: Int? = null, val source: String)
    fun timer(pkg: String, id: String?, scoped: Boolean, labels: List<String>): Timer? {
        if (pkg !in media) return null
        if (pkg == BILI && id != null) {
            if (id == "timing_stop_play_disable") return Timer("cancel_option", source = "id")
            preset.matchEntire(id)?.let { return Timer("duration_option", it.groupValues[1].toInt(), "id") }
        }
        val explicit = labels.any { it.contains("定时") || it.contains("timer", true) || it.contains("后关闭") || it.contains("后停止播放") }
        val context = scoped || timerSurface(pkg, id) || explicit
        val values = labels.mapNotNull(::minutes).distinct()
        if (values.size == 1) return Timer(if (context) "duration_option" else "duration_unscoped", values.single(), "label")
        if (labels.any { it in setOf("关闭定时", "取消定时", "取消定时关闭", "不定时", "不开定时") }) return Timer("cancel_option", source = "label")
        if (!context) return null
        if (labels.any { it.contains("本章") || it.contains("本集") || it == "当前章节结束" }) return Timer("end_option", source = "label")
        return Timer("timer_control", source = if (explicit) "label" else "id")
    }

    data class ResultPage(val markers: List<String>, val headers: List<String>)
    // Non-editable result headers only. A displayed query need not have been typed.
    val results = mapOf(
        BILI to ResultPage(listOf("search_result_rv", "fragment_search_result", "search_result_layout"), listOf("search_text", "search_bar_content", "search_tv")),
        QD to ResultPage(listOf("svSearchResult", "llSearchResult", "layoutSearchResultFilter"), listOf("tvSearchText", "keyword")),
    )
    val titles = mapOf(
        QD to setOf("bookName", "tvBookName", "bookNameTxt", "bookshelf_bookname", "newAudioCommonTvBookName", "new_audio_tv_header_title"),
        BILI to setOf("player_widget_title", "player_v3_web_shell_title_text", "video_title", "tv_video_title", "dy_video_title", "listen_card_title"),
    )
    private val sensitive = Regex("""\d{4,}|验证码|口令|密码|支付|登录|令牌|密钥|飞书|飞连|公司|工号|内部|字节跳动|会议|周报|需求文档|lark|feishu|bytedance|password|passcode|token|secret|otp|https?://|[a-zA-Z0-9_-]{24,}""", RegexOption.IGNORE_CASE)
    private val phrase = Regex("""[\p{L}\p{N}\p{Zs}《》、，。！？：·（）()\-.+?!]{1,64}""")
    fun phrase(raw: CharSequence?): String? {
        if (raw == null || raw.length !in 1..64) return null
        return raw.toString().trim().takeIf { it.any(Char::isLetter) && phrase.matches(it) && !sensitive.containsMatchIn(it) && it !in setOf("搜索", "搜索视频", "搜索书名", "取消", "Search") }
    }
    private val post = Regex("""https://(?:www\.|mobile\.)?(?:twitter\.com|x\.com)/(?:[A-Za-z0-9_]{1,15}|i/web)/status/([0-9]{8,21})(?:[/?#][^\s]*)?""")
    fun postId(raw: CharSequence?): String? = raw?.takeIf { it.length in 20..320 }?.let { post.matchEntire(it.toString().trim())?.groupValues?.get(1) }
}
