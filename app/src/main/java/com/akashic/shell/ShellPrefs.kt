package com.akashic.shell

import android.content.Context
import org.json.JSONObject

// 壳只保存平台状态：服务器地址、通知游标和引导进度，不保存任何聊天内容。
class ShellPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shell", Context.MODE_PRIVATE)

    val serverUrl: String? get() = prefs.getString(KEY_SERVER, null)
    val autoConnect: Boolean get() = prefs.getBoolean(KEY_AUTO_CONNECT, false)
    val notificationCursor: JSONObject? get() = prefs.getString(KEY_CURSOR, null)?.let(::JSONObject)
    val onboardingDone: Boolean get() = prefs.getBoolean(KEY_ONBOARDING, false)
    val notificationsWanted: Boolean get() = prefs.getBoolean(KEY_WANTED, false)
    val notificationAsked: Boolean get() = prefs.getBoolean(KEY_ASKED, false)
    val phoneUseEnabled: Boolean get() = prefs.getBoolean(KEY_PHONE_USE, true)
    val foregroundControlEnabled: Boolean get() = prefs.getBoolean(KEY_FOREGROUND_CONTROL, true)
    private val blocked get() = prefs.getStringSet("blocked_event_apps", emptySet()).orEmpty()
    private val recorded get() = prefs.getStringSet("interaction_apps", emptySet()).orEmpty()
    private val ownPackage = context.packageName
    private val bound get() = serverUrl?.let { it == prefs.getString("interaction_server", null) } == true
    val defaultRecord get() = bound && prefs.getBoolean(KEY_DEFAULT_RECORD, false)
    val details get() = bound && prefs.getBoolean("player_details", BuildConfig.OWNER_INTERACTION_TRIAL && defaultRecord)
    fun setDetails(enabled: Boolean) = synchronized(prefs) {
        if (bound) prefs.edit().putBoolean("player_details",enabled).apply()
    }
    val blockedCount get() = blocked.size
    fun eventMode(pkg: String) = EventPrivacy.mode(pkg, blocked, recorded, defaultRecord)
    fun blocks(pkg: String) = EventPrivacy.blocked(pkg, blocked)
    fun records(pkg: String) = phoneUseEnabled && bound && pkg != ownPackage && eventMode(pkg) == "record"

    fun setDefaultRecord(enabled: Boolean) = synchronized(prefs) {
        val server = serverUrl ?: return@synchronized
        prefs.edit().putBoolean(KEY_DEFAULT_RECORD, enabled).putString("interaction_server", server).apply()
    }

    fun startOwnerTrial() = synchronized(prefs) {
        if (BuildConfig.OWNER_INTERACTION_TRIAL && !prefs.contains(KEY_DEFAULT_RECORD) && phoneUseEnabled) {
            setDefaultRecord(true)
        }
    }

    fun setEventMode(pkg: String, mode: String) = synchronized(prefs) {
        if (pkg.isBlank() || EventPrivacy.locked(pkg) || mode !in setOf("blocked", "normal", "record")) return@synchronized
        if (defaultRecord && mode == "normal") return@synchronized
        prefs.edit().putStringSet("blocked_event_apps", if (mode == "blocked") blocked + pkg else blocked - pkg)
            .putStringSet("interaction_apps", if (mode == "blocked") recorded - pkg else if (defaultRecord) recorded else if (mode == "record") recorded + pkg else recorded - pkg)
            .putString("interaction_server", serverUrl).apply()
    }

    val adbPaired: Boolean get() = prefs.getBoolean(KEY_ADB_PAIRED, false)
    val lastAdbConnectPort: Int get() = prefs.getInt(KEY_ADB_PORT, 0)
    val navHandleAssistEnabled: Boolean get() = prefs.getBoolean(KEY_NAV_HANDLE_ASSIST, false)
    val navHandleOwnedByUs: Boolean get() = prefs.getBoolean(KEY_NAV_HANDLE_OWNED, false)

    // Activity 与 Service 共用同一个 SharedPreferences 锁，切换地址与保存进度不能交错。
    fun selectServer(url: String, autoConnect: Boolean) = synchronized(prefs) {
        val edit = prefs.edit().putString(KEY_SERVER, url).putBoolean(KEY_AUTO_CONNECT, autoConnect)
        if (url != serverUrl) edit.remove(KEY_CURSOR).putBoolean("player_details",false).putBoolean(KEY_DEFAULT_RECORD, false).remove("interaction_apps").remove("interaction_server")
        check(edit.commit()) { "服务器地址保存失败" }
    }

    fun setAutoConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }

    fun saveCursor(server: String, cursor: JSONObject) = synchronized(prefs) {
        if (server != serverUrl) return@synchronized
        check(prefs.edit().putString(KEY_CURSOR, cursor.toString()).commit()) { "通知进度保存失败" }
    }

    fun advanceCursor(server: String, session: String, seq: Long) = synchronized(prefs) {
        if (server != serverUrl) return@synchronized
        val cursor = notificationCursor ?: error("缺少通知起始进度")
        if (seq <= cursor.optLong(session, -1)) return@synchronized
        cursor.put(session, seq)
        saveCursor(server, cursor)
    }

    fun finishOnboarding(wantNotifications: Boolean) {
        prefs.edit().putBoolean(KEY_ONBOARDING, true).putBoolean(KEY_WANTED, wantNotifications).apply()
    }

    fun setNotificationsWanted(wanted: Boolean) {
        prefs.edit().putBoolean(KEY_WANTED, wanted).apply()
    }

    fun markNotificationAsked() {
        prefs.edit().putBoolean(KEY_ASKED, true).apply()
    }

    fun setPhoneUseEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PHONE_USE, enabled).apply()
    }

    fun setForegroundControlEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FOREGROUND_CONTROL, enabled).apply()
    }

    fun setAdbPaired(paired: Boolean) {
        prefs.edit().putBoolean(KEY_ADB_PAIRED, paired).apply()
    }

    fun setLastAdbConnectPort(port: Int) {
        prefs.edit().putInt(KEY_ADB_PORT, port).apply()
    }

    fun setNavHandleAssistEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NAV_HANDLE_ASSIST, enabled).apply()
    }

    fun setNavHandleOwnedByUs(owned: Boolean) {
        prefs.edit().putBoolean(KEY_NAV_HANDLE_OWNED, owned).apply()
    }

    private companion object {
        const val KEY_DEFAULT_RECORD = "default_record"
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val KEY_SERVER = "server_url"
        const val KEY_CURSOR = "notification_sequences"
        const val KEY_ONBOARDING = "onboarding_done"
        const val KEY_WANTED = "notifications_wanted"
        const val KEY_ASKED = "notification_asked"
        const val KEY_PHONE_USE = "phone_use_enabled"
        const val KEY_FOREGROUND_CONTROL = "foreground_control_enabled"
        const val KEY_ADB_PAIRED = "adb_paired"
        const val KEY_ADB_PORT = "adb_connect_port"
        const val KEY_NAV_HANDLE_ASSIST = "nav_handle_assist_enabled"
        const val KEY_NAV_HANDLE_OWNED = "nav_handle_owned_by_us"
    }
}
