package io.github.epiklal.jfclite.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class StartMode { SHUFFLE, SORTED }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class Prefs(
    val autoplay: Boolean = true,
    val startMode: StartMode = StartMode.SHUFFLE,
    val showCover: Boolean = true,
    val showLyrics: Boolean = true,
    val reportPlayback: Boolean = true,
    /** Andere Jellyfin-Apps dürfen dieses Handy steuern (WebSocket zum Server bleibt offen) */
    val allowRemoteControl: Boolean = true,
    val downloadOnWifiOnly: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val pureBlack: Boolean = false,
    val dynamicColor: Boolean = true,
)

data class Login(val serverUrl: String, val userId: String, val token: String, val userName: String)

/** Einstellungen und Anmeldung, gespeichert in den SharedPreferences der App. */
class Settings(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Bleibt pro Installation gleich: Jellyfin erkennt das Gerät daran wieder. */
    val deviceId: String = sp.getString("device_id", null) ?: UUID.randomUUID().toString().also {
        sp.edit().putString("device_id", it).apply()
    }

    private val _prefs = MutableStateFlow(readPrefs())
    val prefs: StateFlow<Prefs> = _prefs.asStateFlow()

    private val _login = MutableStateFlow(readLogin())
    val login: StateFlow<Login?> = _login.asStateFlow()

    private fun readPrefs() = Prefs(
        autoplay = sp.getBoolean("autoplay", true),
        startMode = if (sp.getString("start_mode", "shuffle") == "sorted") StartMode.SORTED else StartMode.SHUFFLE,
        showCover = sp.getBoolean("show_cover", true),
        showLyrics = sp.getBoolean("show_lyrics", true),
        reportPlayback = sp.getBoolean("report_playback", true),
        allowRemoteControl = sp.getBoolean("allow_remote_control", true),
        downloadOnWifiOnly = sp.getBoolean("download_wifi_only", true),
        themeMode = when (sp.getString("theme", "system")) {
            "light" -> ThemeMode.LIGHT
            "dark" -> ThemeMode.DARK
            else -> ThemeMode.SYSTEM
        },
        pureBlack = sp.getBoolean("pure_black", false),
        dynamicColor = sp.getBoolean("dynamic_color", true),
    )

    private fun readLogin(): Login? {
        val url = sp.getString("server_url", null) ?: return null
        val user = sp.getString("user_id", null) ?: return null
        val token = sp.getString("access_token", null) ?: return null
        return Login(url, user, token, sp.getString("user_name", "") ?: "")
    }

    fun update(change: (Prefs) -> Prefs) {
        val p = change(_prefs.value)
        sp.edit()
            .putBoolean("autoplay", p.autoplay)
            .putString("start_mode", if (p.startMode == StartMode.SORTED) "sorted" else "shuffle")
            .putBoolean("show_cover", p.showCover)
            .putBoolean("show_lyrics", p.showLyrics)
            .putBoolean("report_playback", p.reportPlayback)
            .putBoolean("allow_remote_control", p.allowRemoteControl)
            .putBoolean("download_wifi_only", p.downloadOnWifiOnly)
            .putString("theme", p.themeMode.name.lowercase())
            .putBoolean("pure_black", p.pureBlack)
            .putBoolean("dynamic_color", p.dynamicColor)
            .apply()
        _prefs.value = p
    }

    fun saveLogin(login: Login?) {
        val e = sp.edit()
        if (login == null) {
            e.remove("user_id").remove("access_token").remove("user_name")
        } else {
            e.putString("server_url", login.serverUrl).putString("user_id", login.userId)
                .putString("access_token", login.token).putString("user_name", login.userName)
        }
        e.apply()
        _login.value = login
    }

    /** Zuletzt benutzte Adresse, auch nach dem Abmelden (Vorschlag in der Einrichtung). */
    val lastServerUrl: String get() = sp.getString("server_url", "") ?: ""
}
