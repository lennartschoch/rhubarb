package dev.jwise.rhubarb.agent

import dev.jwise.rhubarb.rex.RexHub
import dev.jwise.rhubarb.rex.TermEvent
import dev.jwise.rhubarb.rex.TerminalStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

/** Normalized chat items rendered by [dev.jwise.rhubarb.ui.ChatView], produced by `rex-sidecar` (NDJSON v1). */
sealed interface ChatItem {
    val key: String

    data class User(override val key: String, val text: String, val images: Int = 0) : ChatItem
    data class Assistant(override val key: String, val text: String) : ChatItem
    /** Collapsible reasoning / thinking block emitted by Claude Code, Antigravity, or Pi. */
    data class Thinking(override val key: String, val text: String) : ChatItem
    /** A slash command the user ran, like "/effort high". */
    data class Command(override val key: String, val text: String) : ChatItem
    data class Note(override val key: String, val text: String) : ChatItem
    data class Error(override val key: String, val text: String) : ChatItem
    /** Consecutive tool calls, shown as one collapsible row ("Ran 2 commands, read 1 file"). */
    data class Tools(override val key: String, val calls: List<ToolCall>) : ChatItem
}

/** Normalized tool call; `kind` and `summary` come pre-normalized from `rex-sidecar`. */
data class ToolCall(
    val id: String,
    val name: String,
    val kind: String,
    val summary: String,
    val input: JsonObject? = null,
    val result: String? = null,
    val error: Boolean = false,
)

/** Live agent metadata reported by `rex-sidecar` `hello` and `status` events. */
data class SidecarMeta(
    val agent: String? = null,
    val sessionId: String? = null,
    val title: String? = null,
    val state: String? = null,
    val model: String? = null,
    val mode: String? = null,
    val effort: String? = null,
)

/** "Ran 2 commands, read 1 file" for a group of normalized tool calls. */
fun toolsTitle(calls: List<ToolCall>): String {
    val counts = calls.groupingBy { it.kind }.eachCount()
    fun n(k: String, one: String, many: String) = counts[k]?.let { if (it == 1) "1 $one" else "$it $many" }
    val parts = listOfNotNull(
        n("command", "command", "commands")?.let { "ran $it" },
        n("read", "file", "files")?.let { "read $it" },
        n("edit", "file", "files")?.let { "edited $it" },
        n("search", "search", "searches")?.let { "made $it" },
        n("fetch", "page", "pages")?.let { "fetched $it" },
        n("ask", "question", "questions")?.let { "asked $it" },
        n("tool", "tool", "tools")?.let { "used $it" },
    )
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() }.ifEmpty { "Used tools" }
}

/**
 * Thin consumer of `rex-sidecar` normalized NDJSON v1 events (`hello`, `backlog_end`, `reset`,
 * `message`, `thinking`, `tool_call`, `tool_result`, `prompt`, `status`).
 *
 * Contains zero agent-specific transcript parsing logic.
 */
class ChatModel {
    private sealed interface Entry {
        data class Item(val item: ChatItem) : Entry
        data class Call(val call: ToolCall) : Entry
    }

    private val entries = ArrayList<Entry>()
    private val results = HashMap<String, Pair<String, Boolean>>()
    private val seen = HashSet<String>()
    private var syntheticSeq = 0

    var meta: SidecarMeta = SidecarMeta()
        private set
    var activePrompt: MenuPrompt? = null
        private set
    var piConfig: PiConfig? = null
        private set
    var statusMessage: String? = null
        private set
    var backlogComplete: Boolean = false
        private set

    @Synchronized
    fun clear() {
        entries.clear()
        results.clear()
        seen.clear()
        activePrompt = null
        backlogComplete = false
    }

    /** Feed one NDJSON v1 object; returns true if the rendered item list changed. */
    @Synchronized
    fun feed(o: JsonObject): Boolean {
        val type = o["type"]?.jsonPrimitive?.contentOrNull ?: return false
        return when (type) {
            "hello" -> {
                meta = meta.copy(
                    agent = o["agent"]?.jsonPrimitive?.contentOrNull ?: meta.agent,
                    sessionId = o["session_id"]?.jsonPrimitive?.contentOrNull ?: meta.sessionId,
                    title = o["title"]?.jsonPrimitive?.contentOrNull ?: meta.title,
                )
                statusMessage = null
                false
            }
            "backlog_end" -> {
                backlogComplete = true
                true
            }
            "reset" -> {
                clear()
                meta = meta.copy(sessionId = o["session_id"]?.jsonPrimitive?.contentOrNull ?: meta.sessionId)
                true
            }
            "status" -> {
                val st = o["state"]?.jsonPrimitive?.contentOrNull
                meta = meta.copy(
                    state = st ?: meta.state,
                    model = o["model"]?.jsonPrimitive?.contentOrNull ?: meta.model,
                    mode = o["mode"]?.jsonPrimitive?.contentOrNull ?: meta.mode,
                    effort = o["effort"]?.jsonPrimitive?.contentOrNull ?: meta.effort,
                )
                statusMessage = when (st) {
                    "not_found" -> o["detail"]?.jsonPrimitive?.contentOrNull ?: "No agent conversation found for this folder yet."
                    "error" -> o["detail"]?.jsonPrimitive?.contentOrNull
                    else -> null
                }
                false
            }
            "message" -> {
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: ("m#" + (syntheticSeq++))
                if (!seen.add(id)) return false
                val role = o["role"]?.jsonPrimitive?.contentOrNull ?: return false
                val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val images = o["images"]?.jsonPrimitive?.intOrNull ?: 0
                val item: ChatItem = when (role) {
                    "user" -> ChatItem.User(id, text, images)
                    "assistant" -> ChatItem.Assistant(id, text)
                    "command" -> ChatItem.Command(id, text)
                    "note" -> ChatItem.Note(id, text)
                    "error" -> ChatItem.Error(id, text)
                    else -> return false
                }
                entries += Entry.Item(item)
                statusMessage = null
                true
            }
            "thinking" -> {
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: ("th#" + (syntheticSeq++))
                if (!seen.add(id)) return false
                val text = o["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return false
                entries += Entry.Item(ChatItem.Thinking(id, text))
                true
            }
            "tool_call" -> {
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: ("tc#" + (syntheticSeq++))
                if (!seen.add("call:$id")) return false
                val name = o["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val summary = o["summary"]?.jsonPrimitive?.contentOrNull ?: name
                val input = o["input"] as? JsonObject
                entries += Entry.Call(ToolCall(id = id, name = name, kind = kind, summary = summary, input = input))
                statusMessage = null
                true
            }
            "tool_result" -> {
                val callId = o["call_id"]?.jsonPrimitive?.contentOrNull ?: return false
                val output = o["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val isError = o["is_error"]?.jsonPrimitive?.booleanOrNull == true
                results[callId] = output to isError
                true
            }
            "prompt" -> {
                val active = o["active"]?.jsonPrimitive?.booleanOrNull == true
                if (!active) {
                    activePrompt = null
                } else {
                    val question = o["question"]?.jsonPrimitive?.contentOrNull
                    val ctx = (o["context"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    val opts = (o["options"] as? JsonArray)?.mapIndexedNotNull { idx, el ->
                        val po = el as? JsonObject ?: return@mapIndexedNotNull null
                        val label = po["label"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null
                        val keyNum = po["key"]?.jsonPrimitive?.intOrNull ?: (idx + 1)
                        MenuOption(number = keyNum, label = label, detail = null, selected = idx == 0)
                    }.orEmpty()
                    activePrompt = if (opts.isNotEmpty()) MenuPrompt(question, ctx, opts) else null
                }
                false
            }
            "pi_config" -> {
                (o["config"] as? JsonObject)?.let(PiConfig::fromJson)?.let { piConfig = it }
                false
            }
            else -> false // forward-compatible: skip unknown future v1 event types
        }
    }

    /** Conversation items so far, with consecutive tool calls folded into collapsible groups. */
    @Synchronized
    fun items(): List<ChatItem> {
        val out = ArrayList<ChatItem>()
        var group = ArrayList<ToolCall>()
        fun flush() {
            if (group.isNotEmpty()) {
                out += ChatItem.Tools("tools:" + group.first().id, group)
                group = ArrayList()
            }
        }
        for (e in entries) when (e) {
            is Entry.Call -> group += results[e.call.id]?.let { (x, err) -> e.call.copy(result = x, error = err) } ?: e.call
            is Entry.Item -> {
                flush()
                out += e.item
            }
        }
        flush()
        return out
    }
}

/**
 * Follows an agent pane's transcript by spawning `rex-sidecar stream` inside an ephemeral detached
 * Rex terminal block (`com.superlogical.terminal.shell`). Works with `--no-fs` enabled on the Rex
 * server and streams normalized NDJSON v1 over the existing Rex data WebSocket.
 */
class TranscriptFollower(
    private var h: RexHub,
    private val sessionId: String,
    private val scope: CoroutineScope,
    installId: String,
    private val agentHint: String = "auto",
    paneId: String = "",
) {
    /** Scroll anchor kept across Terminal <-> Chat switches and app backgrounding. Null = at latest. */
    var anchor: Pair<String, Int>? = null
    /** Terminal or Chat, as last chosen for this pane (null: Settings decides). */
    var choice: Boolean? = null

    private val label = "rhubarb-chat:$installId" + (if (paneId.isNotEmpty()) ":$paneId" else "")

    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    val items: StateFlow<List<ChatItem>> = _items

    private val _status = MutableStateFlow<String?>("Loading the conversation…")
    val status: StateFlow<String?> = _status

    private val _meta = MutableStateFlow(SidecarMeta())
    val meta: StateFlow<SidecarMeta> = _meta

    private val _prompt = MutableStateFlow<MenuPrompt?>(null)
    val prompt: StateFlow<MenuPrompt?> = _prompt

    private val _piConfig = MutableStateFlow<PiConfig?>(null)
    val piConfig: StateFlow<PiConfig?> = _piConfig

    private var job: Job? = null
    private var blockId: String? = null
    private var stream: TerminalStream? = null
    private val model = ChatModel()

    private var lastCwd: String? = null
    private var lastPid: Int? = null
    private var paused = false
    private var restart: Job? = null
    private var lastRestart = 0L

    fun start(cwd: String, pid: Int? = null, hub: RexHub = h) {
        paused = false
        if (job?.isActive == true && hub === h) return
        if (job != null) stop()
        h = hub
        lastCwd = cwd
        lastPid = pid
        val activeHub = hub
        val guard = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            android.util.Log.w("Transcript", "sidecar stream failed", e)
            _status.value = "The conversation reader stopped: ${e.message ?: e::class.simpleName}"
        }
        job = scope.launch(guard + kotlinx.coroutines.SupervisorJob()) {
            try {
                // Clean up any leftover detached helper for this install + pane.
                runCatching {
                    (activeHub.control.call("session.list_blocks", buildJsonObject { put("session_id", sessionId) })
                        ?.jsonObject?.get("blocks") as? JsonArray)
                        ?.map { it.jsonObject }
                        ?.filter {
                            it["placement"]?.jsonPrimitive?.contentOrNull == "detached" &&
                                it["label"]?.jsonPrimitive?.contentOrNull == label
                        }
                        ?.forEach { b ->
                            activeHub.control.call(
                                "block.close",
                                buildJsonObject {
                                    put("session_id", sessionId)
                                    put("block_id", b["block_id"]!!.jsonPrimitive.content)
                                },
                            )
                        }
                }

                val r = activeHub.control.call(
                    "session.new_block",
                    buildJsonObject {
                        put("session_id", sessionId)
                        put("flavor", "com.superlogical.terminal.shell")
                        put("label", label)
                        put("options", buildJsonObject {
                            put("cwd", cwd)
                            put("command", buildJsonArray {
                                add(JsonPrimitive("/bin/sh"))
                                add(JsonPrimitive("-c"))
                                add(JsonPrimitive(SIDECAR_LAUNCHER_SH))
                                add(JsonPrimitive("sh"))
                                add(JsonPrimitive(cwd))
                                add(JsonPrimitive((pid ?: 0).toString()))
                                add(JsonPrimitive(agentHint))
                            })
                        })
                    },
                )!!.jsonObject
                val bid = r["block_id"]!!.jsonPrimitive.content
                blockId = bid
                val s = TerminalStream(activeHub.control, sessionId, bid, scope, null)
                stream = s

                val lineBuf = ByteArrayOutputStream(8192)
                var started = false
                var dirty = false
                var shown = _items.value.isNotEmpty()
                val began = System.currentTimeMillis()

                launch {
                    while (true) {
                        delay(100)
                        val now = System.currentTimeMillis()
                        if (!shown && (model.backlogComplete || now - began > 10_000)) shown = true
                        if (dirty && shown) {
                            dirty = false
                            _items.value = model.items()
                            _meta.value = model.meta
                            _prompt.value = model.activePrompt
                            _piConfig.value = model.piConfig
                            _status.value = model.statusMessage
                        }
                    }
                }

                launch(start = CoroutineStart.UNDISPATCHED) {
                    s.events.collect { ev ->
                        when (ev) {
                            is TermEvent.Resize -> if (!started) {
                                started = true
                                launch { delay(250); activeHub.write(sessionId, bid, "\r") }
                            }
                            is TermEvent.Output -> {
                                lineBuf.write(ev.bytes)
                                val all = lineBuf.toByteArray()
                                val lastNl = all.lastIndexOf('\n'.code.toByte())
                                if (lastNl < 0) return@collect
                                val done = String(all, 0, lastNl, Charsets.UTF_8)
                                lineBuf.reset()
                                if (lastNl + 1 < all.size) {
                                    lineBuf.write(all, lastNl + 1, all.size - (lastNl + 1))
                                }
                                for (raw in done.split('\n')) {
                                    val line = raw.trim()
                                    val brace = line.indexOf('{')
                                    if (brace < 0) continue
                                    val obj = runCatching { Json.parseToJsonElement(line.substring(brace)).jsonObject }.getOrNull()
                                        ?: continue
                                    if (runCatching { model.feed(obj) }.getOrDefault(false)) {
                                        dirty = true
                                    }
                                    // Always reflect status / meta / prompt / config updates promptly.
                                    _meta.value = model.meta
                                    _prompt.value = model.activePrompt
                                    _piConfig.value = model.piConfig
                                    if (model.statusMessage != null && _items.value.isEmpty()) {
                                        _status.value = model.statusMessage
                                    }
                                    if (model.backlogComplete && !shown) {
                                        shown = true
                                        dirty = false
                                        _items.value = model.items()
                                        _status.value = model.statusMessage
                                    }
                                }
                            }
                            TermEvent.Closed -> {
                                if (blockId == bid) blockId = null
                                restartLater(bid)
                            }
                            else -> Unit
                        }
                    }
                }
                s.start()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = "Couldn't read the conversation: ${e.message}"
            }
        }
    }

    fun stop() {
        stopped()
        val bid = blockId ?: return
        blockId = null
        val hub = h
        scope.launch {
            runCatching {
                hub.control.call("block.close", buildJsonObject { put("session_id", sessionId); put("block_id", bid) })
            }
        }
    }

    private fun stopped() {
        job?.cancel(); job = null
        restart?.cancel(); restart = null
        _status.value = if (_items.value.isEmpty()) "Loading the conversation…" else null
        stream?.stop(); stream = null
    }

    suspend fun closeNow(hub: RexHub) {
        if (hub !== h || job == null) return
        paused = true
        stopped()
        val bid = blockId ?: return
        blockId = null
        runCatching {
            hub.control.call("block.close", buildJsonObject { put("session_id", sessionId); put("block_id", bid) })
        }
    }

    fun resume(hub: RexHub) {
        if (!paused || hub !== h) return
        paused = false
        lastCwd?.let { start(it, lastPid, hub) }
    }

    private fun restartLater(ended: String) {
        val cwd = lastCwd ?: return
        if (_status.value?.contains("not installed", ignoreCase = true) == true) return
        val now = System.currentTimeMillis()
        if (now - lastRestart < 30_000) {
            _status.value = if (_items.value.isEmpty()) "The conversation reader stopped." else null
            return
        }
        lastRestart = now
        val hub = h
        restart = scope.launch {
            delay(1500)
            if (h !== hub || (blockId != null && blockId != ended)) return@launch
            job?.cancel(); job = null
            stream?.stop(); stream = null
            start(cwd, lastPid, hub)
        }
    }

    companion object {
        /**
         * Locate `rex-sidecar` on the host and exec `rex-sidecar stream` with `--wait-ready`.
         * If the sidecar binary is missing on the remote machine, emits a v1 `status` error frame.
         */
        internal const val SIDECAR_LAUNCHER_SH =
            """BIN="${'$'}{REX_SIDECAR:-}"
if [ -z "${'$'}BIN" ]; then
  if [ -x "${'$'}HOME/.local/bin/rex-sidecar" ]; then BIN="${'$'}HOME/.local/bin/rex-sidecar"
  elif command -v rex-sidecar >/dev/null 2>&1; then BIN="$(command -v rex-sidecar)"
  elif [ -x "/usr/local/bin/rex-sidecar" ]; then BIN="/usr/local/bin/rex-sidecar"
  fi
fi
if [ -z "${'$'}BIN" ]; then
  stty -echo 2>/dev/null; read go
  printf '{"v":1,"seq":1,"type":"status","state":"error","detail":"rex-sidecar is not installed on the host (~/.local/bin/rex-sidecar)."}\n'
  printf '{"v":1,"seq":2,"type":"backlog_end"}\n'
  exit 0
fi
exec "${'$'}BIN" stream --cwd "${'$'}1" --pid "${'$'}2" --agent "${'$'}3" --wait-ready --max-lifetime 7200"""

        /** Map Rhubarb's detected program display name to `rex-sidecar --agent` hint. */
        fun agentHintFor(programName: String): String = when (programName) {
            "Claude Code" -> "claude_code"
            "Antigravity" -> "antigravity"
            "Pi" -> "pi"
            else -> "auto"
        }

        /** Whether Chat View is offered by default for this detected program. */
        fun supportsChat(programName: String, isAgent: Boolean): Boolean =
            isAgent || programName in setOf("Claude Code", "Antigravity", "Pi", "Codex")
    }
}

/** Keeps the most recently opened panes' sidecar readers so scroll & mode survive switching tabs. */
object ChatFollowers {
    private val kept = object : LinkedHashMap<String, TranscriptFollower>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, TranscriptFollower>?): Boolean =
            (size > 6).also { if (it) e?.value?.stop() }
    }

    @Synchronized
    fun get(key: String, make: () -> TranscriptFollower): TranscriptFollower = kept.getOrPut(key, make)

    /** Pre-seed Terminal/Chat view mode for a deep-link before opening the pane. */
    @Synchronized
    fun preferView(sessionId: String, blockId: String, chat: Boolean) {
        val prefix = "$sessionId/$blockId/"
        kept.entries.firstOrNull { it.key.startsWith(prefix) }?.value?.choice = chat
    }

    fun resumeAll(hub: RexHub) {
        val all = synchronized(this) { kept.values.toList() }
        for (f in all) f.resume(hub)
    }

    suspend fun closeAll(hub: RexHub) {
        if (dev.jwise.rhubarb.RexApp.instance.foreground) return
        val all = synchronized(this) { kept.values.toList() }
        for (f in all) f.closeNow(hub)
        if (dev.jwise.rhubarb.RexApp.instance.foreground) resumeAll(hub)
    }
}
