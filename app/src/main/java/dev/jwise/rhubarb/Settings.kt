package dev.jwise.rhubarb

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ThemeMode { System, Light, Dark }
enum class TerminalColors { App, Mac }
enum class Renderer { Ghostty, Xterm }

/** User preferences, exposed as StateFlows so Compose recomposes when they change. */
class Settings(private val ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("rex", Context.MODE_PRIVATE)

    private fun <T> flow(v: T) = MutableStateFlow(v)

    private val _themeMode = flow(runCatching { ThemeMode.valueOf(p.getString("theme", "System")!!) }.getOrDefault(ThemeMode.System))
    val themeMode: StateFlow<ThemeMode> = _themeMode
    fun setThemeMode(v: ThemeMode) { p.edit().putString("theme", v.name).apply(); _themeMode.value = v }

    private val _dynamicColor = flow(p.getBoolean("dynamic", true))
    val dynamicColor: StateFlow<Boolean> = _dynamicColor
    fun setDynamicColor(v: Boolean) { p.edit().putBoolean("dynamic", v).apply(); _dynamicColor.value = v }

    private val _terminalColors = flow(runCatching { TerminalColors.valueOf(p.getString("term_colors", "App")!!) }.getOrDefault(TerminalColors.App))
    val terminalColors: StateFlow<TerminalColors> = _terminalColors
    fun setTerminalColors(v: TerminalColors) { p.edit().putString("term_colors", v.name).apply(); _terminalColors.value = v }

    /** The name the user gave the phone ("Josh's S25"), else its model ("Pixel 9", "Samsung SM-S931U"). */
    private fun defaultDeviceLabel(): String {
        val named = runCatching {
            android.provider.Settings.Global.getString(ctx.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
        }.getOrNull()?.trim()
        if (!named.isNullOrEmpty()) return named
        val model = android.os.Build.MODEL.trim()
        val maker = android.os.Build.MANUFACTURER.trim().replaceFirstChar { it.uppercase() }
        return when {
            model.isEmpty() -> "Android"
            maker.isEmpty() || model.startsWith(maker, ignoreCase = true) -> model
            else -> "$maker $model"
        }
    }

    private val _deviceLabel = flow(p.getString("device_label", null) ?: defaultDeviceLabel())
    /** How this phone names itself to Rex (shown in client lists), like the iPad's "iPad". */
    val deviceLabel: StateFlow<String> = _deviceLabel
    fun setDeviceLabel(v: String) { p.edit().putString("device_label", v).apply(); _deviceLabel.value = v }

    private val _hostLabel = flow(p.getString("host_label", null))
    /** The user's name for the current server, e.g. "Work - Mac Mini". */
    val hostLabel: StateFlow<String?> = _hostLabel
    fun setHostLabel(v: String?) { p.edit().putString("host_label", v).apply(); _hostLabel.value = v }

    private val _savedHosts = flow(decodeHosts(p.getString("hosts", null)))
    /** Every Rex server this phone has connected to, as (label, url). */
    val savedHosts: StateFlow<List<Pair<String, String>>> = _savedHosts
    fun rememberHost(label: String, url: String) {
        val key = hostKey(url)
        if (key in _hiddenHosts.value) {
            val hidden = _hiddenHosts.value - key
            p.edit().putStringSet("hidden_hosts", hidden).apply(); _hiddenHosts.value = hidden
        }
        val list = _savedHosts.value.filter { hostKey(it.second) != key } + (label to url)
        p.edit().putString("hosts", encodeHosts(list)).apply(); _savedHosts.value = list
    }
    /** Update an existing saved host's label and/or URL in place without leaving duplicates behind. */
    fun updateHost(oldUrl: String, newLabel: String, newUrl: String) {
        val oldKey = hostKey(oldUrl)
        val newKey = hostKey(newUrl)
        if (newKey in _hiddenHosts.value) {
            val hidden = _hiddenHosts.value - newKey
            p.edit().putStringSet("hidden_hosts", hidden).apply(); _hiddenHosts.value = hidden
        }
        val cur = _savedHosts.value
        val idx = cur.indexOfFirst { hostKey(it.second) == oldKey }
        val list = if (idx >= 0) {
            buildList {
                cur.forEachIndexed { i, item ->
                    when {
                        i == idx -> add(newLabel to newUrl)
                        hostKey(item.second) != newKey -> add(item)
                    }
                }
            }
        } else {
            cur.filter { hostKey(it.second) != newKey } + (newLabel to newUrl)
        }
        p.edit().putString("hosts", encodeHosts(list)).apply(); _savedHosts.value = list
    }
    /** Forget a host: drop it from this phone's list, and hide it if the server's own list has it. */
    fun forgetHost(url: String) {
        val list = _savedHosts.value.filter { hostKey(it.second) != hostKey(url) }
        val hidden = _hiddenHosts.value + hostKey(url)
        p.edit().putString("hosts", encodeHosts(list)).putStringSet("hidden_hosts", hidden).apply()
        _savedHosts.value = list; _hiddenHosts.value = hidden
    }

    private val _hiddenHosts = flow(p.getStringSet("hidden_hosts", emptySet())!!.toSet())
    /** Hosts (by [hostKey]) the user forgot, kept out of the server-provided list too. */
    val hiddenHosts: StateFlow<Set<String>> = _hiddenHosts

    private val _renderer = flow(runCatching { Renderer.valueOf(p.getString("renderer", "Ghostty")!!) }.getOrDefault(Renderer.Ghostty))
    /** Which terminal engine draws panes: Ghostty (native) or xterm.js (WebView). */
    val renderer: StateFlow<Renderer> = _renderer
    fun setRenderer(v: Renderer) { p.edit().putString("renderer", v.name).apply(); _renderer.value = v }

    private val _fitToPhone = flow(p.getBoolean("fit_to_phone", true))
    val fitToPhone: StateFlow<Boolean> = _fitToPhone
    fun setFitToPhone(v: Boolean) { p.edit().putBoolean("fit_to_phone", v).apply(); _fitToPhone.value = v }
    private val _notifyPrograms = flow(p.getBoolean("notify_programs", true))
    val notifyPrograms: StateFlow<Boolean> = _notifyPrograms
    fun setNotifyPrograms(v: Boolean) { p.edit().putBoolean("notify_programs", v).apply(); _notifyPrograms.value = v }

    // UnifiedPush (ntfy) state — mutually exclusive with persistent WatchService foreground connection.
    private val _upEnabled = flow(p.getBoolean("up_enabled", false))
    val upEnabled: StateFlow<Boolean> = _upEnabled
    fun setUnifiedPushEnabled(v: Boolean) { p.edit().putBoolean("up_enabled", v).apply(); _upEnabled.value = v }

    private val _upEndpoint = flow(p.getString("up_endpoint", null))
    val upEndpoint: StateFlow<String?> = _upEndpoint
    private val _upError = flow<String?>(null)
    val upError: StateFlow<String?> = _upError
    fun setUnifiedPushEndpoint(url: String?, error: String?) {
        p.edit().putString("up_endpoint", url).apply()
        _upEndpoint.value = url
        _upError.value = error
    }

    private val _upDistributor = flow(p.getString("up_distributor", null))
    val upDistributor: StateFlow<String?> = _upDistributor
    fun setUnifiedPushDistributor(pkg: String?) {
        p.edit().putString("up_distributor", pkg).apply()
        _upDistributor.value = pkg
    }

    /** A random ID for this install, to tell this phone's hidden helper panes from other devices'. */
    val installId: String = p.getString("install_id", null) ?: java.util.UUID.randomUUID().toString().take(8).also {
        p.edit().putString("install_id", it).apply()
    }

    /** A boolean preference as a StateFlow plus its setter. */
    inner class Flag(private val key: String, default: Boolean) {
        private val f = flow(p.getBoolean(key, default))
        val value: StateFlow<Boolean> = f
        fun set(v: Boolean) { p.edit().putBoolean(key, v).apply(); f.value = v }
    }

    /** Text a program copies (OSC 52) goes to the phone's clipboard while its pane is open. */
    val programClipboard = Flag("program_clipboard", true)
    /** A short vibration when a program in the open pane rings the bell. */
    val bellVibrate = Flag("bell_vibrate", true)
    /** Claude Code's permission and question menus as buttons, in the pane and in notifications. */
    val answerButtons = Flag("answer_buttons", true)
    /** Claude Code panes open as a conversation (read from the session's transcript) instead of the terminal. */
    val chatView = Flag("chat_view", false)
    /** The strip of Claude Code controls (mode, effort, slash commands) above the key bar. */
    val claudeBar = Flag("claude_bar", true)
    /** Panes open with the message box (autocorrect, dictation) instead of typing into the terminal. */
    val messageBox = Flag("message_box", true)
    /** Tapping the terminal opens the keyboard; off, only the keyboard key or the message box does. */
    val tapToType = Flag("tap_to_type", true)
    /** An ongoing notification (and Android 16 status-bar chip) while an agent works. */
    val liveProgress = Flag("live_progress", true)
    /** Home's "Needs you" board: agents grouped by what they need, above the session list. */
    val board = Flag("board", true)

    private val _pinned = flow(p.getString("pinned", null)?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet())
    /** Panes pinned to the top of Home's board (swipe a card right). */
    val pinned: StateFlow<Set<String>> = _pinned
    fun togglePin(blockId: String) {
        val s = if (blockId in _pinned.value) _pinned.value - blockId else _pinned.value + blockId
        p.edit().putString("pinned", s.joinToString(",")).apply(); _pinned.value = s
    }

    private val _seen = flow(decodeSeen(p.getString("seen", null)))
    /** For each pane, the status update the user has seen (opened the pane or cleared its card). */
    val seen: StateFlow<Map<String, String>> = _seen
    /** Shows the pane's last status as new again (Home's unread dot, and the board for finished work). */
    fun markUnseen(blockId: String) {
        if (blockId !in _seen.value) return
        val m = _seen.value - blockId
        p.edit().putString("seen", org.json.JSONObject(m).toString()).apply(); _seen.value = m
    }
    fun markSeen(blockId: String, stamp: String?) {
        if (stamp == null || _seen.value[blockId] == stamp) return
        val m = (_seen.value - blockId) + (blockId to stamp)
        val trimmed = if (m.size > 300) m.entries.drop(m.size - 300).associate { it.key to it.value } else m
        p.edit().putString("seen", org.json.JSONObject(trimmed).toString()).apply(); _seen.value = trimmed
    }

    companion object {
        /** Compare servers by normalized address, ignoring scheme, default SSH port 22, and trailing slashes. */
        fun hostKey(url: String): String {
            val canonical = dev.jwise.rhubarb.ssh.SshEndpoint.parse(url)?.canonicalUrl ?: url
            return canonical.trim().lowercase().substringAfter("://").substringBefore('/').trimEnd('/')
        }
        private fun decodeSeen(s: String?): Map<String, String> = try {
            val o = org.json.JSONObject(s ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (e: Exception) { emptyMap() }
        private fun encodeHosts(l: List<Pair<String, String>>) =
            org.json.JSONArray(l.map { org.json.JSONObject().put("label", it.first).put("url", it.second) }).toString()
        private fun decodeHosts(s: String?): List<Pair<String, String>> = try {
            val a = org.json.JSONArray(s ?: "[]")
            (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("label") to o.getString("url") } }
        } catch (e: Exception) { emptyList() }
    }
}
