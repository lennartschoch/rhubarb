package dev.jwise.rhubarb.rex

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One block_event, for screens that follow a single pane (clipboard, bell…). */
data class BlockEvent(val sessionId: String, val blockId: String, val name: String, val payload: JsonObject?)

data class BlockInfo(val blockId: String, val label: String, val creator: String)
data class WindowInfo(val windowId: String, val label: String, val focusedBlockId: String?, val blocks: List<BlockInfo>)
data class SessionInfo(
    val sessionId: String,
    val label: String,
    val revision: Long = 0,
    val activeWindowId: String? = null,
    val windows: List<WindowInfo> = emptyList(),
)

/** One OSC 7501 status record a program (e.g. Claude Code) reported. */
data class ProgramStatus(
    val id: String,
    val state: String,          // idle | working | done | blocked | error
    val kind: String?,          // permission | question | auth (when blocked)
    val app: String?,
    val title: String?,
    val msg: String?,
    val progress: Int?,
    val updatedAt: String?,
)

data class BlockLive(
    val title: String = "",
    val pwd: String? = null,
    /** The foreground process: its PID, executable name, path, script (for node/python), and argv0. */
    val processName: String? = null,
    val processPath: String? = null,
    val processPid: Int? = null,
    val processScript: String? = null,
    val processArgv0: String? = null,
    val statuses: Map<String, ProgramStatus> = emptyMap(),
    /** OSC 9;4 progress: 0-100, -1 while busy with no known progress, null when not shown. */
    val progress: Int? = null,
    /** True if the last progress report was 'error' (drawn red) or 'pause'. */
    val progressError: Boolean = false,
    val progressPaused: Boolean = false,
) {
    /** The most attention-worthy record. */
    val top: ProgramStatus?
        get() = statuses.values.maxWithOrNull(compareBy<ProgramStatus>({ rank(it.state) }, { it.updatedAt ?: "" }))
    companion object {
        fun rank(s: String) = when (s) { "blocked" -> 5; "error" -> 4; "working" -> 3; "done" -> 2; else -> 1 }
    }
}

fun parseStatus(id: String, rec: JsonObject) = ProgramStatus(
    id = id,
    state = rec["state"]?.jsonPrimitive?.contentOrNull ?: "idle",
    kind = rec["kind"]?.jsonPrimitive?.contentOrNull,
    app = rec["effective_app"]?.jsonPrimitive?.contentOrNull ?: rec["app"]?.jsonPrimitive?.contentOrNull,
    title = rec["title"]?.jsonPrimitive?.contentOrNull,
    msg = rec["msg"]?.jsonPrimitive?.contentOrNull,
    progress = rec["progress"]?.jsonPrimitive?.intOrNull,
    updatedAt = rec["updated_at"]?.jsonPrimitive?.contentOrNull,
)

fun parseView(v: JsonObject): SessionInfo {
    val windows = (v["windows"] as? JsonArray ?: JsonArray(emptyList())).map { w ->
        val wo = w.jsonObject
        val blocks = mutableListOf<BlockInfo>()
        (wo["layers"] as? JsonArray)?.forEach { layer ->
            (layer.jsonObject["blocks"] as? JsonArray)?.forEach { b ->
                val bo = b.jsonObject
                blocks += BlockInfo(
                    bo["block_id"]!!.jsonPrimitive.content,
                    bo["label"]?.jsonPrimitive?.contentOrNull ?: "",
                    bo["creator_name"]?.jsonPrimitive?.contentOrNull ?: "",
                )
            }
        }
        WindowInfo(
            wo["window_id"]!!.jsonPrimitive.content,
            wo["label"]?.jsonPrimitive?.contentOrNull ?: "",
            wo["focused_block_id"]?.jsonPrimitive?.contentOrNull,
            blocks,
        )
    }
    return SessionInfo(
        sessionId = v["session_id"]!!.jsonPrimitive.content,
        label = v["label"]?.jsonPrimitive?.contentOrNull ?: "",
        revision = v["revision"]?.jsonPrimitive?.longOrNull ?: 0,
        activeWindowId = v["active_window_id"]?.jsonPrimitive?.contentOrNull,
        windows = windows,
    )
}

const val TERMINAL = "com.superlogical.terminal"

/**
 * Keeps a live picture of a Rex server: every session's layout plus each terminal's
 * title and program status. Used by both the UI and the background watcher.
 *
 * [onBlockEvent] sees every block_event (bell, desktop_notification, program_status_changed…)
 * with the hub's state already updated.
 */
class RexHub(
    baseUrl: String,
    private val scope: CoroutineScope,
    clientName: String,
    clientLabel: () -> String? = { null },
    private val onBlockEvent: (sessionId: String, blockId: String, name: String, payload: JsonObject?, hub: RexHub) -> Unit = { _, _, _, _, _ -> },
) {
    private val _sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    val sessions: StateFlow<List<SessionInfo>> = _sessions
    private val _live = MutableStateFlow<Map<String, BlockLive>>(emptyMap())
    val live: StateFlow<Map<String, BlockLive>> = _live

    private val _blockEvents = MutableSharedFlow<BlockEvent>(extraBufferCapacity = 64)
    /** Every block_event as it arrives (no replay). */
    val blockEvents: SharedFlow<BlockEvent> = _blockEvents

    val control = RexControl(baseUrl, scope, clientName, clientLabel, onConnected = { c, st -> onConnected(c, st) })
    val state get() = control.state
    private var eventsJob: Job? = null

    fun start() {
        if (eventsJob == null) eventsJob = scope.launch { control.events.collect { handleEvent(it) } }
        control.start()
    }

    fun stop() { control.stop(); eventsJob?.cancel(); eventsJob = null }

    private suspend fun onConnected(c: RexControl, st: ConnState.Connected) {
        if (st.resumed) return // server kept our attachments; events lost while away are refreshed below anyway
        // event_scope=all also delivers block_event from every session (statuses, bells, notifications).
        c.callNow("session.attach_all", buildJsonObject { put("event_scope", "all") })
        val list = c.callNow("session.list")!!.jsonObject["sessions"]!!.jsonArray
        val sessions = mutableListOf<SessionInfo>()
        for (s in list) {
            val sid = s.jsonObject["session_id"]!!.jsonPrimitive.content
            // Full attach is needed for data connections (terminal output) later.
            val att = c.callNow("session.attach", buildJsonObject { put("session_id", sid) })!!.jsonObject
            sessions += parseView(att["view"]!!.jsonObject)
        }
        _sessions.value = sessions
        scope.launch { refreshAllLive() }
    }

    /** Re-read every session and terminal (pull to refresh). */
    suspend fun refreshAll() {
        try {
            val list = control.call("session.list")!!.jsonObject["sessions"]!!.jsonArray
            val sessions = mutableListOf<SessionInfo>()
            for (s in list) {
                val sid = s.jsonObject["session_id"]!!.jsonPrimitive.content
                val att = control.call("session.attach", buildJsonObject { put("session_id", sid) })!!.jsonObject
                sessions += parseView(att["view"]!!.jsonObject)
            }
            _sessions.value = sessions
            refreshAllLive()
        } catch (e: Exception) { Log.w("RexHub", "refreshAll: ${e.message}") }
    }

    /** A shell starting in [cwd] (Rex's default, home, if null) that types [run] once it starts. */
    private fun shellLayout(cwd: String? = null, run: String? = null) = buildJsonObject {
        put("block", buildJsonObject {
            put("flavor", "com.superlogical.terminal.shell")
            if (!cwd.isNullOrBlank() || !run.isNullOrBlank()) put("options", buildJsonObject {
                if (!cwd.isNullOrBlank()) put("cwd", cwd)
                if (!run.isNullOrBlank()) put("initial_input", run + "\r")
            })
        })
    }

    /** Re-read one session's windows and panes into [sessions]. */
    private suspend fun reattach(sid: String) {
        val att = control.call("session.attach", buildJsonObject { put("session_id", sid) })!!.jsonObject
        val v = parseView(att["view"]!!.jsonObject)
        _sessions.update { l -> if (l.any { it.sessionId == sid }) l.map { if (it.sessionId == sid) v else it } else l + v }
    }

    /** Close a window (a tab) and everything running in it. */
    suspend fun closeWindow(sid: String, windowId: String) {
        control.call("session.close_window", buildJsonObject { put("session_id", sid); put("window_id", windowId) })
        reattach(sid)
    }

    /** End a session and everything running in it. */
    suspend fun destroySession(sid: String) {
        control.call("session.destroy", buildJsonObject { put("session_id", sid) })
        _sessions.update { l -> l.filter { it.sessionId != sid } }
    }

    /** Move a window to just before [beforeWindowId], or to the end when null. */
    suspend fun moveWindow(sid: String, windowId: String, beforeWindowId: String?) {
        control.call("session.move_window", buildJsonObject {
            put("session_id", sid); put("window_id", windowId)
            if (beforeWindowId != null) put("before_window_id", beforeWindowId)
        })
        reattach(sid)
    }

    /** Move a session to just before [beforeSessionId], or to the end when null. */
    suspend fun moveSession(sid: String, beforeSessionId: String?) {
        control.call("session.move", buildJsonObject {
            put("session_id", sid)
            if (beforeSessionId != null) put("before_session_id", beforeSessionId)
        })
        val order = control.call("session.list")!!.jsonObject["sessions"]!!.jsonArray
            .map { it.jsonObject["session_id"]!!.jsonPrimitive.content }
        _sessions.update { l -> l.sortedBy { s -> order.indexOf(s.sessionId).let { if (it < 0) Int.MAX_VALUE else it } } }
    }

    /** Subdirectories of [path] on the Mac, resolved as the terminal [blockId] would. */
    suspend fun listDirs(sid: String, blockId: String, path: String): Pair<String, List<String>> {
        val r = control.blockCall(sid, blockId, "$TERMINAL.list_dir", buildJsonObject { put("path", path) })!!.jsonObject
        val dirs = (r["entries"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e.jsonObject
            if (o["file"]?.jsonPrimitive?.contentOrNull == "true") null else o["name"]?.jsonPrimitive?.contentOrNull
        }.sortedBy { it.lowercase() }
        return (r["path"]?.jsonPrimitive?.contentOrNull ?: path) to dirs
    }

    /** A pane's screen and scrollback as plain text, reading it in parts if it's large. */
    suspend fun paneText(sid: String, blockId: String): String {
        val first = control.blockCall(sid, blockId, "$TERMINAL.format", buildJsonObject {
            put("format", "text"); put("trim", true); put("unwrap", true); put("max_bytes", 512 * 1024)
        })!!.jsonObject
        val out = StringBuilder(first["content"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val id = first["id"]?.jsonPrimitive?.contentOrNull ?: return out.toString().trimEnd()
        // The rest is read by byte offset (UTF-8) into the result, continuing after what came back.
        var offset = out.toString().toByteArray().size.toLong()
        var guard = 0
        while (guard++ < 256) {
            val part = control.blockCall(sid, blockId, "$TERMINAL.blob_read", buildJsonObject {
                put("id", id); put("offset", offset); put("max_bytes", 512 * 1024)
            })!!.jsonObject
            val data = part["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
            out.append(data)
            offset += data.toByteArray().size
            if (part["eof"]?.jsonPrimitive?.contentOrNull == "true" || data.isEmpty()) break
        }
        return out.toString().trimEnd()
    }

    suspend fun clearPane(sid: String, blockId: String) { control.blockCall(sid, blockId, "$TERMINAL.clear") }
    suspend fun resetPane(sid: String, blockId: String) { control.blockCall(sid, blockId, "$TERMINAL.reset") }

    /** Rex's version and the server's Tailscale name, for Settings. */
    suspend fun serverInfo(): Map<String, String> {
        val v = control.call("server.version")?.jsonObject
        val st = control.call("server.status")?.jsonObject
        val ts = st?.get("tailscale") as? JsonObject
        return buildMap {
            v?.get("rex_version")?.jsonPrimitive?.contentOrNull?.let { put("Rex version", it) }
            v?.get("built_at")?.jsonPrimitive?.contentOrNull?.let { put("Built", it.take(10)) }
            v?.get("platform")?.jsonPrimitive?.contentOrNull?.let { put("Platform", it.replace('_', ' ')) }
            v?.get("api_revision")?.jsonPrimitive?.contentOrNull?.let { put("API revision", it) }
            ts?.get("dns_name")?.jsonPrimitive?.contentOrNull?.let { put("Tailscale name", it) }
            st?.get("started_at")?.jsonPrimitive?.contentOrNull?.let { put("Running since", it.take(16).replace('T', ' ') + " UTC") }
            st?.get("session_count")?.jsonPrimitive?.contentOrNull?.let { put("Sessions", it) }
        }
    }

    /** Rename a window (an empty label restores Rex's default). */
    suspend fun renameWindow(sid: String, windowId: String, label: String) {
        control.call("session.set_window_label", buildJsonObject { put("session_id", sid); put("window_id", windowId); put("label", label.trim()) })
        reattach(sid)
    }

    /** Rename a session (an empty label restores the name Rex gave it). */
    suspend fun renameSession(sid: String, label: String) {
        control.call("session.set_label", buildJsonObject { put("session_id", sid); put("label", label.trim()) })
        reattach(sid)
    }

    /** Start a session with one shell. Returns its session and block IDs. */
    suspend fun createSession(label: String?, cwd: String? = null, run: String? = null): Pair<String, String> {
        val r = control.call("session.create", buildJsonObject {
            if (!label.isNullOrBlank()) put("label", label.trim())
            put("initial_windows", kotlinx.serialization.json.buildJsonArray { add(buildJsonObject { put("layout", shellLayout(cwd, run)) }) })
        })!!.jsonObject
        val sid = r["session_id"]!!.jsonPrimitive.content
        val bid = r["initial_windows"]!!.jsonArray[0].jsonObject["block_ids"]!!.jsonArray[0].jsonPrimitive.content
        reattach(sid)
        return sid to bid
    }

    /**
     * Add a window with one shell to [sid]. It doesn't become the Mac's active window, so the
     * Mac isn't switched away from what it shows. Returns the new block's ID.
     */
    suspend fun newWindow(sid: String, label: String?, cwd: String? = null, run: String? = null): String {
        val r = control.call("session.new_window", buildJsonObject {
            put("session_id", sid)
            if (!label.isNullOrBlank()) put("window_label", label.trim())
            put("layout", shellLayout(cwd, run))
            put("focus", false)
        })!!.jsonObject
        val bid = r["block_ids"]!!.jsonArray[0].jsonPrimitive.content
        reattach(sid)
        return bid
    }

    /** Other Rex servers this server knows about (Rex's "hosts"), as label to https endpoint. */
    suspend fun hosts(): List<Pair<String, String>> = try {
        (control.call("hosts.list")?.jsonObject?.get("hosts") as? JsonArray)?.mapNotNull { h ->
            val o = h.jsonObject
            val label = o["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val ep = (o["endpoints"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.firstOrNull { it.startsWith("https://") || it.startsWith("wss://") } ?: return@mapNotNull null
            label to ep
        } ?: emptyList()
    } catch (e: Exception) { emptyList() }

    /** Rename this client live, without reconnecting. */
    suspend fun setLabel(label: String) {
        try { control.call("client.set_label", buildJsonObject { put("label", label) }) } catch (_: Exception) {}
    }

    suspend fun refreshAllLive() {
        for (s in _sessions.value) for (w in s.windows) for (b in w.blocks) if (b.creator == TERMINAL) refreshBlock(s.sessionId, b.blockId)
    }

    suspend fun refreshBlock(sessionId: String, blockId: String) {
        try {
            val title = control.blockCall(sessionId, blockId, "$TERMINAL.title")?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull ?: ""
            val recs = control.blockCall(sessionId, blockId, "$TERMINAL.program_status")?.jsonObject?.get("records") as? JsonArray
            val statuses = recs?.associate { r ->
                val ro = r.jsonObject; val id = ro["id"]?.jsonPrimitive?.contentOrNull ?: ""
                id to parseStatus(id, ro)
            } ?: emptyMap()
            val pwd = try {
                control.blockCall(sessionId, blockId, "$TERMINAL.pwd")?.jsonObject?.get("pwd")?.jsonPrimitive?.contentOrNull
            } catch (e: Exception) { null }
            val fg = try {
                control.blockCall(sessionId, blockId, "$TERMINAL.process")?.jsonObject?.get("foreground") as? JsonObject
            } catch (e: Exception) { null }
            _live.update {
                it + (blockId to BlockLive(
                    title, pwd,
                    processName = fg?.get("name")?.jsonPrimitive?.contentOrNull,
                    processPath = fg?.get("path")?.jsonPrimitive?.contentOrNull,
                    processPid = fg?.get("pid")?.jsonPrimitive?.intOrNull,
                    processScript = fg?.get("script")?.jsonPrimitive?.contentOrNull,
                    processArgv0 = fg?.get("argv0")?.jsonPrimitive?.contentOrNull,
                    statuses = statuses,
                ))
            }
        } catch (e: Exception) {
            Log.w("RexHub", "refresh $blockId: ${e.message}")
        }
    }

    private suspend fun refreshView(sessionId: String, minRevision: Long) {
        val cur = _sessions.value.firstOrNull { it.sessionId == sessionId }
        if (cur != null && cur.revision >= minRevision) return
        try {
            val v = control.call("session.view", buildJsonObject { put("session_id", sessionId) })!!.jsonObject
            val view = parseView(v["view"]?.jsonObject ?: v)
            _sessions.update { list -> list.map { if (it.sessionId == sessionId) view else it } }
            for (w in view.windows) for (b in w.blocks) if (b.creator == TERMINAL && _live.value[b.blockId] == null) refreshBlock(sessionId, b.blockId)
        } catch (e: Exception) { Log.w("RexHub", "view: ${e.message}") }
    }

    private fun updateLive(blockId: String, f: (BlockLive) -> BlockLive) =
        _live.update { it + (blockId to f(it[blockId] ?: BlockLive())) }

    /** One event; one the app doesn't understand (a newer Rex, odd data) is logged and skipped. */
    private fun handleEvent(ev: JsonObject) {
        try { handleEventUnsafe(ev) } catch (e: Exception) {
            android.util.Log.w("RexHub", "skipped event ${ev["type"]}", e)
        }
    }

    private fun handleEventUnsafe(ev: JsonObject) {
        val type = ev["type"]?.jsonPrimitive?.contentOrNull
        val payload = ev["payload"] as? JsonObject
        when (type) {
            "session_created" -> {
                val sid = payload?.get("session")?.jsonObject?.get("session_id")?.jsonPrimitive?.contentOrNull ?: return
                scope.launch {
                    try {
                        val att = control.call("session.attach", buildJsonObject { put("session_id", sid) })!!.jsonObject
                        val v = parseView(att["view"]!!.jsonObject)
                        _sessions.update { l -> l.filter { it.sessionId != sid } + v }
                    } catch (e: Exception) { Log.w("RexHub", "attach new: ${e.message}") }
                }
            }
            "session_destroyed" -> {
                val sid = payload?.get("session_id")?.jsonPrimitive?.contentOrNull ?: return
                _sessions.update { l -> l.filter { it.sessionId != sid } }
            }
            "session_event" -> {
                val sid = payload?.get("session_id")?.jsonPrimitive?.contentOrNull ?: return
                val inner = payload["event"]?.jsonObject ?: return
                val itype = inner["type"]?.jsonPrimitive?.contentOrNull
                val ip = inner["payload"] as? JsonObject
                when (itype) {
                    "session_view_changed" -> scope.launch { refreshView(sid, ip?.get("revision")?.jsonPrimitive?.longOrNull ?: Long.MAX_VALUE) }
                    "session_label_changed" -> _sessions.update { l -> l.map { if (it.sessionId == sid) it.copy(label = ip?.get("label")?.jsonPrimitive?.contentOrNull ?: it.label) else it } }
                    "block_event" -> {
                        val bid = ip?.get("block_id")?.jsonPrimitive?.contentOrNull ?: return
                        val name = ip["name"]?.jsonPrimitive?.contentOrNull ?: return
                        val bp = ip["payload"] as? JsonObject
                        when (name) {
                            "program_status_changed" -> {
                                val id = bp?.get("id")?.jsonPrimitive?.contentOrNull ?: ""
                                val rec = bp?.get("record")?.jsonObject
                                if (rec != null) updateLive(bid) { it.copy(statuses = it.statuses + (id to parseStatus(id, rec))) }
                            }
                            "program_status_removed" -> {
                                val ids = (bp?.get("ids") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                                updateLive(bid) { it.copy(statuses = it.statuses - ids.toSet()) }
                            }
                            "title_changed" -> updateLive(bid) { it.copy(title = bp?.get("title")?.jsonPrimitive?.contentOrNull ?: "") }
                            "process_changed" -> {
                                val fg = bp?.get("foreground") as? JsonObject
                                updateLive(bid) {
                                    it.copy(
                                        processName = fg?.get("name")?.jsonPrimitive?.contentOrNull,
                                        processPath = fg?.get("path")?.jsonPrimitive?.contentOrNull,
                                        processPid = fg?.get("pid")?.jsonPrimitive?.intOrNull,
                                        processScript = fg?.get("script")?.jsonPrimitive?.contentOrNull,
                                        processArgv0 = fg?.get("argv0")?.jsonPrimitive?.contentOrNull,
                                    )
                                }
                            }
                            "pwd_changed" -> updateLive(bid) { it.copy(pwd = bp?.get("pwd")?.jsonPrimitive?.contentOrNull ?: it.pwd) }
                            "progress_report" -> {
                                val st = bp?.get("state")?.jsonPrimitive?.contentOrNull
                                val pct = bp?.get("progress")?.jsonPrimitive?.intOrNull?.coerceIn(0, 100)
                                updateLive(bid) {
                                    when (st) {
                                        "remove", null -> it.copy(progress = null, progressError = false, progressPaused = false)
                                        "indeterminate" -> it.copy(progress = -1, progressError = false, progressPaused = false)
                                        else -> it.copy(progress = pct ?: it.progress ?: -1, progressError = st == "error", progressPaused = st == "pause")
                                    }
                                }
                            }
                            "child_exited" -> updateLive(bid) { it.copy(progress = null) }
                        }
                        _blockEvents.tryEmit(BlockEvent(sid, bid, name, bp))
                        onBlockEvent(sid, bid, name, bp, this)
                    }
                }
            }
        }
    }

    // ---- lookups for UI / notifications ----
    fun sessionOf(blockId: String) = _sessions.value.firstOrNull { s -> s.windows.any { w -> w.blocks.any { it.blockId == blockId } } }
    fun windowOf(blockId: String) = _sessions.value.firstNotNullOfOrNull { s -> s.windows.firstOrNull { w -> w.blocks.any { it.blockId == blockId } } }
    fun describe(blockId: String): String {
        val s = sessionOf(blockId); val w = windowOf(blockId)
        return listOfNotNull(s?.label?.ifBlank { null }, w?.label?.ifBlank { null }).joinToString(" › ").ifBlank { "Rex" }
    }

    /** Text a program copied (OSC 52) too large to fit in its clipboard_written event. */
    suspend fun clipboardText(sid: String, blockId: String, id: Long?): String {
        val out = StringBuilder()
        var copy = id ?: 0L
        var offset = 0L
        var guard = 0
        while (guard++ < 64) {
            val r = control.blockCall(sid, blockId, "$TERMINAL.clipboard_read", buildJsonObject {
                put("id", copy); put("offset", offset); put("max_bytes", 512 * 1024)
            })!!.jsonObject
            copy = r["id"]?.jsonPrimitive?.longOrNull ?: copy
            val data = r["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
            out.append(data); offset += data.toByteArray().size
            if (r["eof"]?.jsonPrimitive?.contentOrNull == "true" || data.isEmpty()) break
        }
        return out.toString()
    }

    /** Rename a pane (block); an empty label restores Rex's default. */
    suspend fun renameBlock(sid: String, blockId: String, label: String) {
        control.call("session.set_block_label", buildJsonObject { put("session_id", sid); put("block_id", blockId); put("label", label.trim()) })
        reattach(sid)
    }

    /**
     * True at a password prompt: echo off while input still comes a line at a time (sudo, ssh).
     * Full-screen programs (vim, Claude Code) turn echo off too, but read keys one by one.
     * Null if the server can't tell (Windows, or an older server).
     */
    suspend fun atPasswordPrompt(sid: String, blockId: String): Boolean? = try {
        val m = control.blockCall(sid, blockId, "$TERMINAL.input_mode")?.jsonObject
        val echo = m?.get("echo")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        val canonical = m?.get("canonical")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        if (echo == null || canonical == null) null else !echo && canonical
    } catch (e: Exception) { null }

    /** A directory on the pane's machine with its subfolders and files, for the download browser. */
    data class Listing(val path: String, val home: String, val status: String, val dirs: List<String>, val files: List<String>, val truncated: Boolean)

    suspend fun listDir(sid: String, blockId: String, path: String): Listing {
        val r = control.blockCall(sid, blockId, "$TERMINAL.list_dir", buildJsonObject { put("path", path); put("files", true) })!!.jsonObject
        val dirs = mutableListOf<String>(); val files = mutableListOf<String>()
        (r["entries"] as? JsonArray).orEmpty().forEach { e ->
            val o = e.jsonObject
            val n = o["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            if (o["file"]?.jsonPrimitive?.contentOrNull == "true") files += n else dirs += n
        }
        return Listing(
            r["path"]?.jsonPrimitive?.contentOrNull ?: path,
            r["home"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            r["status"]?.jsonPrimitive?.contentOrNull ?: "ok",
            dirs.sortedBy { it.lowercase() }, files.sortedBy { it.lowercase() },
            r["truncated"]?.jsonPrimitive?.contentOrNull == "true",
        )
    }

    /**
     * The last [rows] lines of a pane's screen as plain text, read without the whole history:
     * a one-byte format call gives the total length, then blob_read fetches only the end.
     */
    suspend fun screenTail(sid: String, blockId: String, rows: Int? = null): List<String> {
        val n = (rows ?: control.blockCall(sid, blockId, "$TERMINAL.size")?.jsonObject?.get("rows")?.jsonPrimitive?.intOrNull ?: 50)
            .coerceAtLeast(40)
        val first = control.blockCall(sid, blockId, "$TERMINAL.format", buildJsonObject {
            put("format", "text"); put("trim", true); put("max_bytes", 1)
        })!!.jsonObject
        val id = first["id"]?.jsonPrimitive?.longOrNull
        val total = first["total"]?.jsonPrimitive?.longOrNull ?: 0L
        val want = (n * 400L).coerceIn(4096, 64 * 1024)
        val offset = if (id == null) 0L else (total - want).coerceAtLeast(0)
        val text = if (id == null) first["content"]?.jsonPrimitive?.contentOrNull.orEmpty() else
            control.blockCall(sid, blockId, "$TERMINAL.blob_read", buildJsonObject {
                put("id", id); put("offset", offset); put("max_bytes", want + 1024)
            })?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull.orEmpty()
        val lines = text.split('\n')
        // A tail that starts mid-history begins with a partial line; drop it.
        return (if (offset > 0) lines.drop(1) else lines).dropLastWhile { it.isBlank() }.takeLast(n)
    }

    // ---- input ----
    suspend fun write(sessionId: String, blockId: String, data: String) {
        control.blockCall(sessionId, blockId, "$TERMINAL.write", buildJsonObject { put("data", data) })
    }
}
