package dev.jwise.rhubarb.agent

import dev.jwise.rhubarb.rex.RexHub
import dev.jwise.rhubarb.rex.TermEvent
import dev.jwise.rhubarb.rex.TerminalStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

/** Descriptions shown in Pi's thinking level selector. */
val PI_THINKING_DESCRIPTIONS = mapOf(
    "off" to "No reasoning",
    "minimal" to "Very brief reasoning (~1k tokens)",
    "low" to "Light reasoning (~2k tokens)",
    "medium" to "Moderate reasoning (~8k tokens)",
    "high" to "Deep reasoning (~16k tokens)",
    "xhigh" to "Extra-high reasoning (~32k tokens)",
    "max" to "Maximum reasoning",
)

data class PiModel(
    val provider: String,
    val id: String,
    val name: String? = null,
    val contextWindow: String? = null,
    val maxOutput: String? = null,
    val reasoning: Boolean = false,
    val images: Boolean = false,
    val thinkingLevels: List<String> = if (reasoning) AgentProfiles.PI_THINKING_LEVELS else listOf("off"),
) {
    /** Exact reference accepted by Pi's `/model <provider/id>` without opening a TUI overlay. */
    val key: String get() = "$provider/$id"

    companion object {
        fun fromJson(o: JsonObject): PiModel? {
            val provider = o["provider"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val id = o["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val reasoning = o["reasoning"]?.jsonPrimitive?.booleanOrNull == true
            val levels = (o["thinking_levels"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                ?.filter { it in AgentProfiles.PI_THINKING_LEVELS }
                ?.takeIf { it.isNotEmpty() }
                ?: if (reasoning) AgentProfiles.PI_THINKING_LEVELS else listOf("off")
            return PiModel(
                provider = provider,
                id = id,
                name = o["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                contextWindow = o["context_window"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                maxOutput = o["max_output"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                reasoning = reasoning,
                images = o["images"]?.jsonPrimitive?.booleanOrNull == true,
                thinkingLevels = levels,
            )
        }
    }
}

data class PiSessionStats(
    val sessionId: String? = null,
    val filePath: String? = null,
    val totalMessages: Int = 0,
    val userMessages: Int = 0,
    val assistantMessages: Int = 0,
    val toolCalls: Int = 0,
    val compactions: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val totalTokens: Long = 0,
    val cacheHitPercent: Double? = null,
    val costUsd: Double = 0.0,
) {
    companion object {
        fun fromJson(o: JsonObject): PiSessionStats = PiSessionStats(
            sessionId = o["session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            filePath = o["file_path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            totalMessages = o["total_messages"]?.jsonPrimitive?.intOrNull ?: 0,
            userMessages = o["user_messages"]?.jsonPrimitive?.intOrNull ?: 0,
            assistantMessages = o["assistant_messages"]?.jsonPrimitive?.intOrNull ?: 0,
            toolCalls = o["tool_calls"]?.jsonPrimitive?.intOrNull ?: 0,
            compactions = o["compactions"]?.jsonPrimitive?.intOrNull ?: 0,
            inputTokens = o["input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L,
            outputTokens = o["output_tokens"]?.jsonPrimitive?.longOrNull ?: 0L,
            cacheReadTokens = o["cache_read_tokens"]?.jsonPrimitive?.longOrNull ?: 0L,
            cacheWriteTokens = o["cache_write_tokens"]?.jsonPrimitive?.longOrNull ?: 0L,
            totalTokens = o["total_tokens"]?.jsonPrimitive?.longOrNull ?: 0L,
            cacheHitPercent = o["cache_hit_percent"]?.jsonPrimitive?.doubleOrNull,
            costUsd = o["cost_usd"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        )

        fun formatTokens(n: Long): String = when {
            n >= 1_000_000L -> "%.1fM".format(n / 1_000_000.0)
            n >= 10_000L -> "${n / 1_000L}k"
            n >= 1_000L -> "%.1fk".format(n / 1_000.0)
            else -> n.toString()
        }
    }
}

data class PiSessionSummary(
    val id: String,
    val path: String,
    val name: String? = null,
    val preview: String? = null,
    val model: String? = null,
    val messageCount: Int = 0,
    val updatedAtMs: Long = 0L,
    val isCurrent: Boolean = false,
) {
    val displayTitle: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: preview?.takeIf { it.isNotBlank() }
            ?: id.take(12)

    companion object {
        fun fromJson(o: JsonObject): PiSessionSummary? {
            val id = o["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val path = o["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            return PiSessionSummary(
                id = id,
                path = path,
                name = o["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                preview = o["preview"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                model = o["model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                messageCount = o["message_count"]?.jsonPrimitive?.intOrNull ?: 0,
                updatedAtMs = o["updated_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                isCurrent = o["is_current"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
    }
}

data class PiCommand(
    val command: String,
    val kind: String, // "prompt" | "skill" | "builtin"
    val description: String? = null,
    val argumentHint: String? = null,
    val source: String? = null,
) {
    /** Prompts, skills, and commands with argument hints benefit from prefilling into the composer. */
    val prefersComposer: Boolean
        get() = kind == "prompt" || kind == "skill" || !argumentHint.isNullOrBlank()

    companion object {
        fun fromJson(o: JsonObject): PiCommand? {
            val command = o["command"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val kind = o["kind"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "builtin"
            return PiCommand(
                command = command,
                kind = kind,
                description = o["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                argumentHint = o["argument_hint"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                source = o["source"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            )
        }
    }
}

data class PiSettings(
    val defaultProvider: String? = null,
    val defaultModel: String? = null,
    val defaultThinkingLevel: String = "medium",
    val enabledModels: List<String> = emptyList(),
    val modelThinkingLevels: Map<String, String> = emptyMap(),
    val autoCompact: Boolean = true,
    val steeringMode: String = "one-at-a-time",
    val followUpMode: String = "one-at-a-time",
    val hideThinkingBlock: Boolean = false,
    val cacheWarming: String = "idle",
    val transport: String = "auto",
    val autoResizeImages: Boolean = true,
    val blockImages: Boolean = false,
    val enableSkillCommands: Boolean = true,
    val defaultProjectTrust: String = "ask",
    val doubleEscapeAction: String = "tree",
    val treeFilterMode: String = "default",
    val showTerminalProgress: Boolean = false,
    val quietStartup: String = "false",
) {
    companion object {
        fun fromJson(o: JsonObject): PiSettings = PiSettings(
            defaultProvider = o["default_provider"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            defaultModel = o["default_model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            defaultThinkingLevel = o["default_thinking_level"]?.jsonPrimitive?.contentOrNull?.lowercase()
                ?.takeIf { it in AgentProfiles.PI_THINKING_LEVELS } ?: "medium",
            enabledModels = (o["enabled_models"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }.orEmpty(),
            modelThinkingLevels = (o["model_thinking_levels"] as? JsonObject)
                ?.entries
                ?.mapNotNull { (k, v) ->
                    val lvl = v.jsonPrimitive.contentOrNull?.lowercase()
                    if (k.isNotBlank() && lvl != null && lvl in AgentProfiles.PI_THINKING_LEVELS) k to lvl else null
                }
                ?.toMap()
                .orEmpty(),
            autoCompact = o["auto_compact"]?.jsonPrimitive?.booleanOrNull ?: true,
            steeringMode = o["steering_mode"]?.jsonPrimitive?.contentOrNull ?: "one-at-a-time",
            followUpMode = o["follow_up_mode"]?.jsonPrimitive?.contentOrNull ?: "one-at-a-time",
            hideThinkingBlock = o["hide_thinking_block"]?.jsonPrimitive?.booleanOrNull ?: false,
            cacheWarming = o["cache_warming"]?.jsonPrimitive?.contentOrNull ?: "idle",
            transport = o["transport"]?.jsonPrimitive?.contentOrNull ?: "auto",
            autoResizeImages = o["auto_resize_images"]?.jsonPrimitive?.booleanOrNull ?: true,
            blockImages = o["block_images"]?.jsonPrimitive?.booleanOrNull ?: false,
            enableSkillCommands = o["enable_skill_commands"]?.jsonPrimitive?.booleanOrNull ?: true,
            defaultProjectTrust = o["default_project_trust"]?.jsonPrimitive?.contentOrNull ?: "ask",
            doubleEscapeAction = o["double_escape_action"]?.jsonPrimitive?.contentOrNull ?: "tree",
            treeFilterMode = o["tree_filter_mode"]?.jsonPrimitive?.contentOrNull ?: "default",
            showTerminalProgress = o["show_terminal_progress"]?.jsonPrimitive?.booleanOrNull ?: false,
            quietStartup = o["quiet_startup"]?.jsonPrimitive?.contentOrNull ?: "false",
        )
    }
}

data class PiConfig(
    val models: List<PiModel> = emptyList(),
    val settings: PiSettings = PiSettings(),
    val scopedModels: List<String> = emptyList(),
    val currentProvider: String? = null,
    val currentModel: String? = null,
    val currentThinking: String? = null,
    val sessionName: String? = null,
    val sessionStats: PiSessionStats? = null,
    val recentSessions: List<PiSessionSummary> = emptyList(),
    val commands: List<PiCommand> = emptyList(),
) {
    companion object {
        fun fromJson(o: JsonObject): PiConfig? {
            val modelsArr = o["models"] as? JsonArray
            val settingsObj = o["settings"] as? JsonObject
            if (modelsArr == null && settingsObj == null) return null
            val models = modelsArr?.mapNotNull { (it as? JsonObject)?.let(PiModel::fromJson) }.orEmpty()
            val settings = settingsObj?.let(PiSettings::fromJson) ?: PiSettings()
            val scoped = (o["scoped_models"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }.orEmpty()
            val stats = (o["session_stats"] as? JsonObject)?.let(PiSessionStats::fromJson)
            val recent = (o["recent_sessions"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(PiSessionSummary::fromJson) }.orEmpty()
            val commands = (o["commands"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(PiCommand::fromJson) }.orEmpty()
            return PiConfig(
                models = models,
                settings = settings,
                scopedModels = scoped,
                currentProvider = o["current_provider"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                currentModel = o["current_model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                currentThinking = o["current_thinking"]?.jsonPrimitive?.contentOrNull?.lowercase()?.takeIf { it.isNotBlank() },
                sessionName = o["session_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                sessionStats = stats,
                recentSessions = recent,
                commands = commands,
            )
        }
    }
}

/** Merged live Pi state combining terminal footer, sidecar stream metadata, and config catalog. */
data class PiEffectiveState(
    val provider: String?,
    val modelId: String?,
    val thinkingLevel: String?,
    val contextUsage: String?,
    val sessionName: String?,
    val activeModel: PiModel?,
    val availableThinkingLevels: List<String>,
) {
    /** Short display label for the Model chip on the agent strip. */
    val modelChipLabel: String get() = modelId ?: "Model"

    /** Full human-readable model label for the controls sheet header. */
    val modelDisplay: String
        get() = when {
            provider != null && modelId != null -> "$provider / $modelId"
            modelId != null -> modelId
            else -> "No model"
        }

    companion object {
        fun splitProviderModel(raw: String?): Pair<String?, String?> {
            val t = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null to null
            val slash = t.indexOf('/')
            return if (slash > 0 && slash < t.lastIndex) {
                t.substring(0, slash) to t.substring(slash + 1)
            } else {
                null to t
            }
        }

        fun resolve(
            screen: ClaudeScreen?,
            meta: SidecarMeta,
            config: PiConfig?,
            optimisticModel: Pair<String?, String>? = null,
            optimisticThinking: String? = null,
        ): PiEffectiveState {
            val (metaProv, metaModel) = splitProviderModel(meta.model)

            val modelId = optimisticModel?.second
                ?: screen?.model
                ?: metaModel
                ?: config?.currentModel
                ?: config?.settings?.defaultModel

            var provider = optimisticModel?.first
                ?: screen?.provider
                ?: (if (metaModel == modelId) metaProv else null)
                ?: (if (config?.currentModel == modelId) config?.currentProvider else null)
                ?: (if (config?.settings?.defaultModel == modelId) config?.settings?.defaultProvider else null)

            val models = config?.models.orEmpty()
            val activeModel = when {
                modelId == null -> null
                provider != null -> models.firstOrNull {
                    it.provider.equals(provider, ignoreCase = true) && it.id.equals(modelId, ignoreCase = true)
                }
                else -> {
                    val matches = models.filter { it.id.equals(modelId, ignoreCase = true) }
                    if (matches.size == 1) {
                        provider = matches[0].provider
                        matches[0]
                    } else {
                        matches.firstOrNull { it.provider.equals(config?.settings?.defaultProvider, ignoreCase = true) }
                            ?: matches.firstOrNull()
                    }
                }
            }

            val thinkingLevel = optimisticThinking
                ?: screen?.effort
                ?: meta.effort
                ?: config?.currentThinking
                ?: (if (activeModel?.reasoning == false) "off" else config?.settings?.defaultThinkingLevel)

            val availableLevels = activeModel?.thinkingLevels
                ?: AgentProfiles.PI_THINKING_LEVELS

            return PiEffectiveState(
                provider = provider,
                modelId = modelId,
                thinkingLevel = thinkingLevel,
                contextUsage = screen?.contextUsage,
                sessionName = config?.sessionName ?: meta.title,
                activeModel = activeModel,
                availableThinkingLevels = availableLevels,
            )
        }
    }
}

/** Filtering & sorting helpers for the Pi Model picker (pure and unit-tested). */
object PiModelFilter {
    /** Match a model against Pi's `--models` / `enabledModels` glob or substring patterns. */
    fun matchesPattern(model: PiModel, rawPattern: String): Boolean {
        val pattern = rawPattern.trim().substringBeforeLast(':').trim()
        if (pattern.isEmpty()) return false
        val full = model.key.lowercase()
        val id = model.id.lowercase()
        val p = pattern.lowercase()
        if (p.contains('*') || p.contains('?')) {
            val regexSrc = buildString {
                append('^')
                for (ch in p) when (ch) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    else -> append(Regex.escape(ch.toString()))
                }
                append('$')
            }
            val regex = Regex(regexSrc, RegexOption.IGNORE_CASE)
            return regex.matches(full) || (!p.contains('/') && regex.matches(id))
        }
        return if (p.contains('/')) {
            full == p || full.contains(p)
        } else {
            id == p || id.contains(p) || full.contains(p)
        }
    }

    fun matchesAnyScope(model: PiModel, patterns: List<String>): Boolean =
        patterns.isNotEmpty() && patterns.any { matchesPattern(model, it) }

    /** Ordered list of distinct providers, putting the active and default providers first. */
    fun orderedProviders(
        models: List<PiModel>,
        activeProvider: String?,
        defaultProvider: String?,
    ): List<String> = models
        .map { it.provider }
        .distinct()
        .sortedWith(
            compareBy<String>(
                { !it.equals(activeProvider, ignoreCase = true) },
                { !it.equals(defaultProvider, ignoreCase = true) },
                { it.lowercase() },
            ),
        )

    fun filterAndSort(
        models: List<PiModel>,
        query: String,
        providerFilter: String?,
        scopedOnly: Boolean,
        scopedPatterns: List<String>,
        activeProvider: String?,
        activeModelId: String?,
        defaultProvider: String?,
        defaultModelId: String?,
    ): List<PiModel> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return models
            .asSequence()
            .filter { m -> !scopedOnly || matchesAnyScope(m, scopedPatterns) }
            .filter { m -> providerFilter == null || m.provider.equals(providerFilter, ignoreCase = true) }
            .filter { m ->
                if (tokens.isEmpty()) return@filter true
                val haystack = buildString {
                    append(m.provider).append(' ')
                    append(m.id).append(' ')
                    append(m.key).append(' ')
                    if (m.name != null) append(m.name).append(' ')
                    if (m.provider.equals(defaultProvider, ignoreCase = true) &&
                        m.id.equals(defaultModelId, ignoreCase = true)
                    ) {
                        append("default")
                    }
                }.lowercase()
                tokens.all { tok -> haystack.contains(tok) }
            }
            .sortedWith(
                compareBy<PiModel>(
                    { !(it.id.equals(activeModelId, ignoreCase = true) && (activeProvider == null || it.provider.equals(activeProvider, ignoreCase = true))) },
                    { !(it.id.equals(defaultModelId, ignoreCase = true) && it.provider.equals(defaultProvider, ignoreCase = true)) },
                    { it.provider.lowercase() },
                    { it.id.lowercase() },
                ),
            )
            .toList()
    }
}

/** Filtering helper for the Pi Commands / Prompts / Skills palette. */
object PiCommandFilter {
    fun filter(commands: List<PiCommand>, query: String, kindFilter: String?): List<PiCommand> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return commands.filter { c ->
            if (kindFilter != null && !c.kind.equals(kindFilter, ignoreCase = true)) return@filter false
            if (tokens.isEmpty()) return@filter true
            val hay = buildString {
                append(c.command).append(' ')
                if (c.description != null) append(c.description).append(' ')
                if (c.source != null) append(c.source).append(' ')
                append(c.kind)
            }.lowercase()
            tokens.all { tok -> hay.contains(tok) }
        }
    }

    /** Shell-safe single-quoting for launching `pi --session <path>` in a new Rex tab. */
    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}

/**
 * One-shot helper invoking `rex-sidecar pi-config` or `rex-sidecar pi-set` inside a short-lived
 * detached Rex terminal block (works with `--no-fs` and over SSH multiplexing).
 */
object PiSidecarClient {
    private const val FIND_BIN_SH = """BIN="${'$'}{REX_SIDECAR:-}"
if [ -z "${'$'}BIN" ]; then
  if [ -x "${'$'}HOME/.local/bin/rex-sidecar" ]; then BIN="${'$'}HOME/.local/bin/rex-sidecar"
  elif command -v rex-sidecar >/dev/null 2>&1; then BIN="$(command -v rex-sidecar)"
  elif [ -x "/usr/local/bin/rex-sidecar" ]; then BIN="/usr/local/bin/rex-sidecar"
  fi
fi"""

    private const val PI_CONFIG_SH = """$FIND_BIN_SH
if [ -z "${'$'}BIN" ]; then
  stty -echo 2>/dev/null; read go
  printf '\n{"ok":false,"error":"rex-sidecar is not installed on the host (~/.local/bin/rex-sidecar)."}\n'
  exit 0
fi
if ! "${'$'}BIN" pi-config --help >/dev/null 2>&1; then
  stty -echo 2>/dev/null; read go
  printf '\n{"ok":false,"error":"rex-sidecar on the host is older and does not support pi-config yet. Update rex-sidecar or use /model in terminal."}\n'
  exit 0
fi
exec "${'$'}BIN" pi-config --cwd "${'$'}1" --pid "${'$'}2" --wait-ready"""

    private const val PI_SET_SH = """$FIND_BIN_SH
if [ -z "${'$'}BIN" ]; then
  stty -echo 2>/dev/null; read go
  printf '\n{"ok":false,"error":"rex-sidecar is not installed on the host (~/.local/bin/rex-sidecar)."}\n'
  exit 0
fi
if ! "${'$'}BIN" pi-set --help >/dev/null 2>&1; then
  stty -echo 2>/dev/null; read go
  printf '\n{"ok":false,"error":"rex-sidecar on the host is older and does not support pi-set yet. Update rex-sidecar or use /settings in terminal."}\n'
  exit 0
fi
exec "${'$'}BIN" pi-set --json "${'$'}1" --wait-ready"""

    suspend fun fetchConfig(
        hub: RexHub,
        sessionId: String,
        cwd: String,
        pid: Int?,
        scope: CoroutineScope,
        installId: String,
        paneId: String,
    ): Result<PiConfig> = runCatching {
        val obj = runOneShot(
            hub = hub,
            sessionId = sessionId,
            cwd = cwd,
            label = "rhubarb-pi-cfg:$installId:$paneId",
            args = listOf("/bin/sh", "-c", PI_CONFIG_SH, "sh", cwd, (pid ?: 0).toString()),
            scope = scope,
        )
        if (obj["ok"]?.jsonPrimitive?.booleanOrNull == false) {
            throw IllegalStateException(obj["error"]?.jsonPrimitive?.contentOrNull ?: "Failed to load Pi config")
        }
        PiConfig.fromJson(obj) ?: throw IllegalStateException("Unexpected pi-config response")
    }

    suspend fun updateSettings(
        hub: RexHub,
        sessionId: String,
        cwd: String,
        patch: JsonObject,
        scope: CoroutineScope,
        installId: String,
        paneId: String,
    ): Result<PiSettings> = runCatching {
        val obj = runOneShot(
            hub = hub,
            sessionId = sessionId,
            cwd = cwd,
            label = "rhubarb-pi-set:$installId:$paneId",
            args = listOf("/bin/sh", "-c", PI_SET_SH, "sh", patch.toString()),
            scope = scope,
        )
        if (obj["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            throw IllegalStateException(obj["error"]?.jsonPrimitive?.contentOrNull ?: "Couldn't update Pi settings")
        }
        val settingsObj = obj["settings"] as? JsonObject
            ?: throw IllegalStateException("Missing settings payload in pi-set response")
        PiSettings.fromJson(settingsObj)
    }

    private suspend fun runOneShot(
        hub: RexHub,
        sessionId: String,
        cwd: String,
        label: String,
        args: List<String>,
        scope: CoroutineScope,
        timeoutMs: Long = 12_000L,
    ): JsonObject = withContext(Dispatchers.IO) {
        val r = hub.control.call(
            "session.new_block",
            buildJsonObject {
                put("session_id", sessionId)
                put("flavor", "com.superlogical.terminal.shell")
                put("label", label)
                put("options", buildJsonObject {
                    put("cwd", cwd)
                    put("command", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
                })
            },
        )?.jsonObject ?: throw IllegalStateException("Could not start helper block")
        val bid = r["block_id"]!!.jsonPrimitive.content
        val stream = TerminalStream(hub.control, sessionId, bid, scope, null)
        val result = CompletableDeferred<JsonObject>()
        val lineBuf = ByteArrayOutputStream(8192)
        var readySent = false

        val collectJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            stream.events.collect { ev ->
                when (ev) {
                    is TermEvent.Resize -> if (!readySent) {
                        readySent = true
                        launch { delay(200); runCatching { hub.write(sessionId, bid, "\r") } }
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
                            val parsed = runCatching {
                                Json.parseToJsonElement(line.substring(brace)).jsonObject
                            }.getOrNull() ?: continue
                            if (!result.isCompleted) result.complete(parsed)
                        }
                    }
                    is TermEvent.ChildExited, TermEvent.Closed -> {
                        // Try parsing any remaining buffer without trailing newline.
                        val rem = String(lineBuf.toByteArray(), Charsets.UTF_8).trim()
                        val brace = rem.indexOf('{')
                        if (brace >= 0 && !result.isCompleted) {
                            runCatching { Json.parseToJsonElement(rem.substring(brace)).jsonObject }
                                .getOrNull()?.let { result.complete(it) }
                        }
                        if (!result.isCompleted) {
                            result.completeExceptionally(IllegalStateException("Helper exited without JSON output"))
                        }
                    }
                    else -> Unit
                }
            }
        }
        try {
            stream.start()
            withTimeoutOrNull(timeoutMs) { result.await() }
                ?: throw IllegalStateException("Timed out waiting for rex-sidecar")
        } finally {
            collectJob.cancel()
            stream.stop()
            scope.launch {
                runCatching {
                    hub.control.call(
                        "block.close",
                        buildJsonObject {
                            put("session_id", sessionId)
                            put("block_id", bid)
                        },
                    )
                }
            }
        }
    }
}
