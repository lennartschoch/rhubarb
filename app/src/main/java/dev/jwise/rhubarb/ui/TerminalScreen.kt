package dev.jwise.rhubarb.ui

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import dev.jwise.rhubarb.rex.RexUpload
import kotlinx.coroutines.Job
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.ghostty.SearchMatch
import dev.jwise.rhubarb.rex.RexHub
import dev.jwise.rhubarb.rex.TermEvent
import dev.jwise.rhubarb.rex.TerminalStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

private class Bridge(
    val onInput: (String) -> Unit,
    val ready: CompletableDeferred<Unit>,
    val log: (String) -> Unit,
    val tap: () -> Unit,
    val wheel: (lines: Int, col: Int, row: Int) -> Unit,
    val onScrolledBack: (Boolean) -> Unit = {},
) {
    @JavascriptInterface fun onData(s: String) = onInput(s)
    @JavascriptInterface fun onTap() = tap()
    @JavascriptInterface fun onWheel(lines: Int, col: Int, row: Int) = wheel(lines, col, row)
    @JavascriptInterface fun onReady() { ready.complete(Unit) }
    @JavascriptInterface fun onLog(s: String) = log(s)
    @JavascriptInterface fun onScrolledBack(scrolled: Boolean) = onScrolledBack.invoke(scrolled)
}



@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TerminalScreen(
    sessionId: String,
    blockId: String,
    onBack: () -> Unit,
    onOpenPane: (String, String) -> Unit = { _, _ -> },
) {
    val app = RexApp.instance
    val hub by app.hub.collectAsState()
    val h = hub ?: run { Text("Not connected"); return }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val live by h.live.collectAsState()
    val sessions by h.sessions.collectAsState()
    val window = sessions.firstOrNull { it.sessionId == sessionId }?.windows?.firstOrNull { w -> w.blocks.any { it.blockId == blockId } }
    val bl = live[blockId]
    val dark = isDark()
    val termColors by app.settings.terminalColors.collectAsState()
    val palette = if (dark) TermDark else TermLight
    val ghostty = remember { dev.jwise.rhubarb.ghostty.GhosttyTerminal(app.scope) }
    // Chosen when the pane opens; switching renderers applies to the next pane opened.
    val useGhostty = remember { app.settings.renderer.value == dev.jwise.rhubarb.Renderer.Ghostty && ghostty.available }
    var canvasGrid by remember { mutableStateOf<IntArray?>(null) } // cols, rows, cellW, cellH at the canvas's font

    var status by remember { mutableStateOf<String?>("connecting…") }
    val mods = remember { KeyMods() }
    var input by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue("")) }
    // The message box: open unless turned off in Settings (Settings → Terminal → Message box).
    var compose by remember { mutableStateOf(app.settings.messageBox.value.value) }
    val messageFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    // Plain holder (not Compose state): assigning state during composition would loop.
    val jumpToLiveRef = remember { arrayOf<() -> Unit>({}) }
    fun jumpToLive() = jumpToLiveRef[0]()
    val onLocalInputEditedRef = remember { arrayOf<(String) -> Unit>({}) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var owned by remember { mutableStateOf(false) }
    var paneOwner by remember { mutableStateOf<String?>(null) } // from Rex's size messages
    val autoFit by app.settings.fitToPhone.collectAsState()
    var gridSize by remember { mutableStateOf("") }

    // Serialize writes: the server runs block methods concurrently, so keystrokes must be
    // sent one call at a time to stay in order.
    // Keys and wheel scrolls share one queue so they reach the program in order.
    val inputs = remember { Channel<suspend () -> Unit>(Channel.UNLIMITED) }
    LaunchedEffect(h) {
        for (op in inputs) try { op() } catch (e: Exception) { status = "input failed: ${e.message}" }
    }
    fun send(s: String) { inputs.trySend { h.write(sessionId, blockId, s) } }
    // Wheel deltas for xterm.js fallback use block.event coalescing; Ghostty encodes exact
    // N-line SGR/X10/cursor-key bursts via Ghostty's active mode and writes them pipelined to
    // the PTY (avoiding Rex's 1-click-per-RPC wheel squashing and per-RTT serialization stalls).
    val wheelCoalescer = remember { dev.jwise.rhubarb.ghostty.RemoteWheelCoalescer() }
    val remoteWheelGen = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    val remoteJumpGen = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    var scrollToBottomTick by remember { mutableStateOf(0) }
    var remoteJumpResetTick by remember { mutableStateOf(0) }
    var remoteReanchorBottomTick by remember { mutableStateOf(0) }
    var terminalScrolledBack by remember { mutableStateOf(false) }
    var jumpToBottomPending by remember { mutableStateOf(false) }
    var jumpToBottomJob by remember { mutableStateOf<Job?>(null) }
    val remoteScrollStatusRef = remember { arrayOf(dev.jwise.rhubarb.ghostty.RemoteScrollStatus()) }
    fun scheduleWheelDrain() {
        inputs.trySend {
            val batch = wheelCoalescer.takeBatch() ?: return@trySend
            var failed = false
            try {
                h.control.call("block.event", buildJsonObject {
                    put("session_id", sessionId); put("block_id", blockId)
                    put("event", buildJsonObject {
                        put("type", "wheel")
                        put("payload", buildJsonObject {
                            put("x", batch.col); put("y", batch.row)
                            put("delta_y", batch.lines); put("delta_mode", "line")
                        })
                    })
                })
            } catch (e: Exception) {
                failed = true
                wheelCoalescer.cancel()
                throw e
            } finally {
                if (!failed && wheelCoalescer.markBatchDoneAndCheckMore()) scheduleWheelDrain()
            }
        }
    }
    fun cancelRemoteWheel() {
        remoteWheelGen.incrementAndGet()
        wheelCoalescer.cancel()
    }
    fun wheel(lines: Int, col: Int, row: Int) {
        if (lines == 0) return
        if (useGhostty) {
            val gen = remoteWheelGen.get()
            scope.launch {
                val bytes = ghostty.encodeRemoteScrollBytes(lines, col, row) ?: return@launch
                if (remoteWheelGen.get() != gen) return@launch
                runCatching { h.write(sessionId, blockId, String(bytes, Charsets.UTF_8)) }
            }
        } else {
            wheelCoalescer.enqueue(lines, col, row, ::scheduleWheelDrain)
        }
    }
    fun key(s: String) {
        jumpToLive()
        send(mods.apply(s))
    }

    // Images sent to the Mac (Rex types their paths into this pane when they arrive).
    var upload by remember { mutableStateOf<RexUpload.Progress?>(null) }
    var uploadJob by remember { mutableStateOf<Job?>(null) }
    fun sendImages(uris: List<Pair<Uri, String?>>) {
        if (uris.isEmpty() || uploadJob?.isActive == true) return
        upload = RexUpload.Progress.Sending(0, uris.size, 0f)
        uploadJob = app.scope.launch {
            try {
                val items = withContext(Dispatchers.IO) { uris.map { (u, mime) -> RexUpload.describe(ctx, u, mime) } }
                RexUpload.send(ctx, h.control, sessionId, blockId, items) { upload = it }
                delay(1500)
                upload = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                upload = null; throw e
            } catch (e: Exception) {
                val code = (e as? dev.jwise.rhubarb.rex.RexError)?.code
                upload = RexUpload.Progress.Failed(when (code) {
                    "method_not_found" -> "This Rex server is too old to receive files; update Rex"
                    "too_large" -> e.message ?: "Too large"
                    else -> e.message ?: "Couldn't send the image"
                })
            }
        }
    }
    fun pasteText(text: String) {
        jumpToLive()
        inputs.trySend {
            h.control.call("block.event", buildJsonObject {
                put("session_id", sessionId); put("block_id", blockId)
                put("event", buildJsonObject { put("type", "paste"); put("payload", buildJsonObject { put("text", text) }) })
            })
        }
    }

    // Text or images shared from another app to this pane: pasted (not sent), or uploaded.
    val shareTick by ShareInbox.deliveries.collectAsState()
    LaunchedEffect(shareTick) {
        val share = ShareInbox.take(blockId) ?: return@LaunchedEffect
        share.text?.let(::pasteText)
        if (share.images.isNotEmpty()) sendImages(share.images)
    }

    // Whatever the pane's program reports while it's open counts as seen (for Home's board).
    LaunchedEffect(bl?.top?.updatedAt) { app.settings.markSeen(blockId, bl?.top?.updatedAt) }

    // Events from this pane's program: clipboard copies (OSC 52) and the bell.
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(h) {
        h.blockEvents.collect { ev ->
            if (ev.blockId != blockId || !app.foreground) return@collect
            when (ev.name) {
                "clipboard_written" -> {
                    if (!app.settings.programClipboard.value.value) return@collect
                    val p = ev.payload
                    val text = p?.get("text")?.jsonPrimitive?.contentOrNull ?: run {
                        val bytes = p?.get("bytes")?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                        if (bytes <= 0) return@collect
                        runCatching { h.clipboardText(sessionId, blockId, p?.get("id")?.jsonPrimitive?.content?.toLongOrNull()) }.getOrNull()
                    } ?: return@collect
                    if (text.isEmpty()) return@collect
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Terminal", text))
                    // Android 13 and later show their own "copied" confirmation.
                    if (android.os.Build.VERSION.SDK_INT < 33)
                        android.widget.Toast.makeText(ctx, "Copied from the terminal", android.widget.Toast.LENGTH_SHORT).show()
                }
                "bell" -> if (app.settings.bellVibrate.value.value)
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    // At a password prompt (sudo, ssh) the keyboard becomes a password field. Rex has no event
    // for this, so ask every second or so while the pane is open.
    var passwordPrompt by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    // A file path long-pressed in the terminal: the download sheet opens on it.
    var downloadPath by remember { mutableStateOf<String?>(null) }

    // Find in scrollback (Ghostty renderer): matches oldest first; the newest is shown first.
    var finding by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var matches by remember { mutableStateOf(emptyList<SearchMatch>()) }
    var matchIndex by remember { mutableStateOf(-1) }
    LaunchedEffect(finding, findQuery) {
        if (!finding || findQuery.isEmpty()) { matches = emptyList(); matchIndex = -1; return@LaunchedEffect }
        delay(150)
        val found = ghostty.search(findQuery)
        matches = found; matchIndex = found.lastIndex
        found.lastOrNull()?.let(ghostty::reveal)
    }
    fun stepMatch(d: Int) {
        if (matches.isEmpty()) return
        matchIndex = (matchIndex + d).mod(matches.size)
        ghostty.reveal(matches[matchIndex])
    }
    fun closeFind() { finding = false; findQuery = ""; ghostty.scrollToBottom() }

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        sendImages(uris.map { it to null })
    }
    // Any file, sent to the pane's machine the same way as images (Rex types its path).
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        sendImages(uris.map { it to null })
    }
    // Android's own speech-to-text: it records, Rhubarb only gets the words, which land in the box.
    val dictate = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { t ->
            val next = if (input.text.isBlank()) t else input.text.trimEnd() + " " + t
            input = androidx.compose.ui.text.input.TextFieldValue(next, androidx.compose.ui.text.TextRange(next.length))
            onLocalInputEditedRef[0](next)
        }
    }

    val ready = remember { CompletableDeferred<Unit>() }
    val inputView = remember { TermInputView(ctx, send = { s -> key(s) }, onImage = { u, mime -> sendImages(listOf(u to mime)) }) }
    LaunchedEffect(h) {
        while (true) {
            if (app.foreground) {
                val p = h.atPasswordPrompt(sessionId, blockId) == true
                if (p != passwordPrompt) { passwordPrompt = p; inputView.secret = p }
            }
            delay(1200)
        }
    }

    var rx by remember { mutableStateOf(0L) }
    var jsLog by remember { mutableStateOf<String?>(null) }

    // Claude Code panes: read the bottom of the screen after output settles, for the answer card,
    // the controls strip and the message box.
    val prog = programOf(bl)
    val isClaude = prog.name == "Claude Code"
    val isPi = prog.name == "Pi"
    val agentProfile = dev.jwise.rhubarb.agent.AgentProfiles.forProgram(prog.name)

    // Chat view (Claude Code, Antigravity, Pi): normalized NDJSON v1 stream from `rex-sidecar`
    // running inside an ephemeral detached Rex block (compatible with --no-fs).
    val chatPref by app.settings.chatView.value.collectAsState()
    val chatSupported = dev.jwise.rhubarb.agent.TranscriptFollower.supportsChat(prog.name, prog.agent)
    val agentHint = dev.jwise.rhubarb.agent.TranscriptFollower.agentHintFor(prog.name)
    val follower = remember(chatSupported, agentHint) {
        if (chatSupported) {
            dev.jwise.rhubarb.agent.ChatFollowers.get("$sessionId/$blockId/$agentHint") {
                dev.jwise.rhubarb.agent.TranscriptFollower(h, sessionId, app.scope, app.settings.installId, agentHint, blockId)
            }
        } else null
    }
    // Remembered with the reader, so it survives leaving the app.
    var chatChoice by remember(follower) { mutableStateOf(follower?.choice) }
    val showChat = chatSupported && (chatChoice ?: chatPref)
    // The reader stops with the screen (its helper is closed) but keeps what it has shown.
    DisposableEffect(follower) { onDispose { follower?.stop() } }
    // Whenever the pane comes back on screen, make sure the chat reader is running (start() does
    // nothing if it is); it's closed while the app is away.
    var resumed by remember { mutableStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumed++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    suspend fun resolvePaneCwdAndPid(): Pair<String?, Int?> {
        val fg = runCatching {
            h.control.blockCall(sessionId, blockId, "com.superlogical.terminal.process")?.jsonObject
                ?.get("foreground")?.jsonObject
        }.getOrNull()
        val cwd = fg?.get("cwd")?.jsonPrimitive?.contentOrNull
            ?: bl?.pwd?.let { p -> if (p.startsWith("file://")) "/" + p.removePrefix("file://").substringAfter('/') else p }
        val pid = fg?.get("pid")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: bl?.processPid
        return cwd to pid
    }
    LaunchedEffect(follower, showChat, h, resumed) {
        if (follower == null || !showChat) return@LaunchedEffect
        val (cwd, pid) = resolvePaneCwdAndPid()
        if (cwd != null) follower.start(cwd, pid, h)
    }
    val chatItems by (follower?.items ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val chatStatus by (follower?.status ?: remember { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }).collectAsState()
    val sidecarMeta by (follower?.meta ?: remember { kotlinx.coroutines.flow.MutableStateFlow(dev.jwise.rhubarb.agent.SidecarMeta()) }).collectAsState()
    val sidecarPrompt by (follower?.prompt ?: remember { kotlinx.coroutines.flow.MutableStateFlow<dev.jwise.rhubarb.agent.MenuPrompt?>(null) }).collectAsState()
    val sidecarPiConfig by (follower?.piConfig ?: remember { kotlinx.coroutines.flow.MutableStateFlow<dev.jwise.rhubarb.agent.PiConfig?>(null) }).collectAsState()
    val answerOn by app.settings.answerButtons.value.collectAsState()
    val stripOn by app.settings.claudeBar.value.collectAsState()
    var claude by remember { mutableStateOf<dev.jwise.rhubarb.agent.ClaudeScreen?>(null) }
    var readTick by remember { mutableStateOf(0) }

    // Pi native controls state: merges live footer + sidecar stream + on-demand `pi-config`/`pi-set`.
    var piSheetTab by remember { mutableStateOf<PiSheetTab?>(null) }
    var piRenameOpen by remember { mutableStateOf(false) }
    var piCompactOpen by remember { mutableStateOf(false) }
    var fetchedPiConfig by remember { mutableStateOf<dev.jwise.rhubarb.agent.PiConfig?>(null) }
    var piConfigLoading by remember { mutableStateOf(false) }
    var piSettingsSaving by remember { mutableStateOf(false) }
    var piConfigError by remember { mutableStateOf<String?>(null) }
    var piNeedsReload by remember { mutableStateOf(false) }
    var optimisticPiModel by remember { mutableStateOf<Pair<String?, String>?>(null) }
    var optimisticPiThinking by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(sidecarPiConfig) {
        if (sidecarPiConfig != null) {
            fetchedPiConfig = sidecarPiConfig
            piConfigError = null
        }
    }
    LaunchedEffect(optimisticPiModel) {
        if (optimisticPiModel != null) {
            delay(4000)
            optimisticPiModel = null
        }
    }
    LaunchedEffect(optimisticPiThinking) {
        if (optimisticPiThinking != null) {
            delay(4000)
            optimisticPiThinking = null
        }
    }
    val effectivePiConfig = fetchedPiConfig ?: sidecarPiConfig
    val piEffectiveState = remember(claude, sidecarMeta, effectivePiConfig, optimisticPiModel, optimisticPiThinking, isPi) {
        if (isPi) {
            dev.jwise.rhubarb.agent.PiEffectiveState.resolve(
                screen = claude,
                meta = sidecarMeta,
                config = effectivePiConfig,
                optimisticModel = optimisticPiModel,
                optimisticThinking = optimisticPiThinking,
            )
        } else null
    }
    fun refreshPiConfig() {
        if (piConfigLoading) return
        piConfigLoading = true
        piConfigError = null
        scope.launch {
            val (cwd, pid) = resolvePaneCwdAndPid()
            val dir = cwd ?: "~"
            dev.jwise.rhubarb.agent.PiSidecarClient.fetchConfig(
                hub = h, sessionId = sessionId, cwd = dir, pid = pid,
                scope = app.scope, installId = app.settings.installId, paneId = blockId,
            ).onSuccess { cfg ->
                fetchedPiConfig = cfg
                piConfigError = null
            }.onFailure { err ->
                piConfigError = err.message ?: "Couldn't load Pi config"
            }
            piConfigLoading = false
        }
    }
    fun patchPiSettings(patch: JsonObject, markReload: Boolean) {
        if (piSettingsSaving) return
        piSettingsSaving = true
        piConfigError = null
        scope.launch {
            val (cwd, _) = resolvePaneCwdAndPid()
            val dir = cwd ?: "~"
            dev.jwise.rhubarb.agent.PiSidecarClient.updateSettings(
                hub = h, sessionId = sessionId, cwd = dir, patch = patch,
                scope = app.scope, installId = app.settings.installId, paneId = blockId,
            ).onSuccess { updated ->
                val base = fetchedPiConfig ?: sidecarPiConfig ?: dev.jwise.rhubarb.agent.PiConfig()
                val nextScoped = if ("enabled_models" in patch) updated.enabledModels else base.scopedModels
                fetchedPiConfig = base.copy(settings = updated, scopedModels = nextScoped)
                if (markReload) piNeedsReload = true
            }.onFailure { err ->
                val msg = err.message ?: "Couldn't save Pi setting"
                piConfigError = msg
                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
            }
            piSettingsSaving = false
        }
    }
    LaunchedEffect(isPi, h, blockId, showChat) {
        if (isPi && !showChat && effectivePiConfig == null && !piConfigLoading) {
            delay(300)
            if (effectivePiConfig == null && !piConfigLoading) refreshPiConfig()
        }
    }
    LaunchedEffect(piSheetTab, isPi) {
        if (isPi && piSheetTab != null && effectivePiConfig == null && !piConfigLoading) {
            refreshPiConfig()
        }
    }
    LaunchedEffect(bl?.top?.state, bl?.top?.updatedAt) { readTick++ }
    LaunchedEffect(agentProfile, h) {
        val profile = agentProfile ?: run { claude = null; return@LaunchedEffect }
        var seenRx = -1L; var seenTick = -1; var last = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val waitingForPrompt = h.live.value[blockId]?.top?.state == "blocked" && claude?.prompt == null
            if (app.foreground && (rx != seenRx || readTick != seenTick || waitingForPrompt || now - last > 5000)) {
                seenRx = rx; seenTick = readTick; last = now
                dev.jwise.rhubarb.agent.PromptAnswers.read(h, sessionId, blockId, profile)?.let { claude = it }
            }
            delay(450)
        }
    }
    var answering by remember { mutableStateOf(false) }
    fun answer(p: dev.jwise.rhubarb.agent.MenuPrompt, o: dev.jwise.rhubarb.agent.MenuOption) {
        answering = true
        scope.launch {
            val r = dev.jwise.rhubarb.agent.PromptAnswers.answer(h, sessionId, blockId, p, o.number, agentProfile)
            answering = false; readTick++
            when (r) {
                dev.jwise.rhubarb.agent.PromptAnswers.Result.CHANGED -> "Nothing pressed: the question changed"
                dev.jwise.rhubarb.agent.PromptAnswers.Result.UNREACHABLE -> "Nothing pressed: couldn't reach Rex"
                else -> null
            }?.let { android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
    val activePrompt = claude?.prompt ?: sidecarPrompt
    val agentWorking = activePrompt == null && (claude?.working == true || bl?.top?.state == "working" || sidecarMeta.state == "working")

    // Sync unsent draft text from Pi/Antigravity's terminal input box into Rhubarb's message box
    // so users can inspect, edit, or delete text they started typing on their computer, and
    // override the terminal editor cleanly on send or clear.
    val draftSyncSupported = useGhostty && dev.jwise.rhubarb.agent.TerminalDraftReader.supports(prog.name)
    val draftSync = remember(blockId) { dev.jwise.rhubarb.agent.TerminalDraftSyncState() }
    val currentActivePrompt = androidx.compose.runtime.rememberUpdatedState(activePrompt)
    var pendingRemoteClearTick by remember { mutableStateOf(0) }
    onLocalInputEditedRef[0] = { newText ->
        if (draftSyncSupported) {
            draftSync.onLocalEdit(newText)
            if (draftSync.pendingRemoteClear) pendingRemoteClearTick++
        }
    }
    LaunchedEffect(draftSyncSupported, prog.name, blockId) {
        if (!draftSyncSupported) return@LaunchedEffect
        var lastCheckedSnap: dev.jwise.rhubarb.ghostty.TerminalSnapshot? = null
        while (true) {
            val nowMs = android.os.SystemClock.uptimeMillis()
            val snap = ghostty.snapshot.value
            if (snap != null && snap !== lastCheckedSnap && currentActivePrompt.value == null && !draftSync.isSuppressed(nowMs)) {
                lastCheckedSnap = snap
                val draft = dev.jwise.rhubarb.agent.TerminalDraftReader.read(snap, prog.name)
                val updated = draftSync.onRemoteDraft(draft, input.text, nowMs)
                if (updated != null) {
                    input = androidx.compose.ui.text.input.TextFieldValue(
                        updated,
                        androidx.compose.ui.text.TextRange(updated.length),
                    )
                }
            }
            delay(200L)
        }
    }
    fun clearRemoteDraftIfPresent(): Boolean {
        if (!draftSyncSupported || activePrompt != null) return false
        val liveDraft = dev.jwise.rhubarb.agent.TerminalDraftReader.read(ghostty.snapshot.value, prog.name)
        val lines = draftSync.remoteLinesToClearForOverride(liveDraft ?: draftSync.lastRemoteDraft)
        if (lines <= 0) return false
        val clearSeq = dev.jwise.rhubarb.agent.TerminalDraftSyncState.buildClearEditorSequence(lines)
        draftSync.onOutgoingOverrideStarted(android.os.SystemClock.uptimeMillis(), suppressMs = 900L)
        jumpToLive()
        inputs.trySend {
            h.write(sessionId, blockId, clearSeq)
            delay(80)
            draftSync.onOutgoingOverrideFinished(android.os.SystemClock.uptimeMillis())
        }
        return true
    }
    LaunchedEffect(pendingRemoteClearTick) {
        if (pendingRemoteClearTick <= 0 || !draftSyncSupported) return@LaunchedEffect
        delay(500L)
        if (input.text.isEmpty() && draftSync.pendingRemoteClear) {
            clearRemoteDraftIfPresent()
        }
    }
    fun sendWithOverride(text: String, submitSeq: String, useDirectWrite: Boolean = false) {
        val liveDraft = if (draftSyncSupported) {
            dev.jwise.rhubarb.agent.TerminalDraftReader.read(ghostty.snapshot.value, prog.name)
        } else null
        val linesToClear = if (draftSyncSupported && activePrompt == null) {
            draftSync.remoteLinesToClearForOverride(liveDraft ?: draftSync.lastRemoteDraft)
        } else 0
        val clearSeq = if (linesToClear > 0) {
            dev.jwise.rhubarb.agent.TerminalDraftSyncState.buildClearEditorSequence(linesToClear)
        } else null
        if (draftSyncSupported) {
            draftSync.onOutgoingOverrideStarted(android.os.SystemClock.uptimeMillis())
        }
        jumpToLive()
        inputs.trySend {
            if (clearSeq != null) {
                h.write(sessionId, blockId, clearSeq)
                delay(80)
            }
            if (useDirectWrite) {
                h.write(sessionId, blockId, text)
                delay(120)
            } else {
                h.control.call("block.event", buildJsonObject {
                    put("session_id", sessionId); put("block_id", blockId)
                    put("event", buildJsonObject { put("type", "paste"); put("payload", buildJsonObject { put("text", text) }) })
                })
                delay(150)
            }
            h.write(sessionId, blockId, submitSeq)
            if (draftSyncSupported) {
                draftSync.onOutgoingOverrideFinished(android.os.SystemClock.uptimeMillis())
            }
        }
    }
    /** Send the message box: clear any synced remote draft, paste, then Enter. Empty: clear pending draft, stop agent, or Enter. */
    fun sendMessage() {
        if (input.text.isNotEmpty()) {
            if (activePrompt != null) {
                android.widget.Toast.makeText(ctx, "Answer the question first", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val text = input.text; input = androidx.compose.ui.text.input.TextFieldValue("")
            sendWithOverride(text, "\r")
        } else if (draftSync.pendingRemoteClear && clearRemoteDraftIfPresent()) {
            return
        } else if (agentWorking) send("\u001b") else key("\r")
    }
    /** Queue a follow-up message in Pi while it is streaming (Alt+Enter). */
    fun queuePiFollowUp() {
        if (input.text.isEmpty()) return
        val text = input.text; input = androidx.compose.ui.text.input.TextFieldValue("")
        sendWithOverride(text, KeyMods.NEW_LINE)
        android.widget.Toast.makeText(ctx, "Queued follow-up", android.widget.Toast.LENGTH_SHORT).show()
    }
    fun command(c: String, forceTerminal: Boolean = false) {
        val baseCmd = c.substringBefore(' ')
        if ((forceTerminal || (agentProfile != null && baseCmd in agentProfile.terminalCommands)) && showChat) {
            chatChoice = false
            follower?.choice = false
        }
        if (draftSyncSupported && activePrompt == null) {
            input = androidx.compose.ui.text.input.TextFieldValue("")
            sendWithOverride(c, "\r", useDirectWrite = agentProfile?.pasteCommands != true)
        } else {
            jumpToLive()
            if (agentProfile?.pasteCommands == true) {
                pasteText(c)
                inputs.trySend { delay(150); h.write(sessionId, blockId, "\r") }
            } else {
                send(c)
                inputs.trySend { delay(120); h.write(sessionId, blockId, "\r") }
            }
        }
        readTick++
        scope.launch {
            delay(350); readTick++
            delay(650); readTick++
        }
    }
    val webView = remember {
        WebView(ctx).apply {
            // Without explicit MATCH_PARENT, AndroidView gives the WebView WRAP_CONTENT and it
            // collapses to the page's content height, which is 0 for an absolutely positioned page.
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            setBackgroundColor(android.graphics.Color.parseColor("#" + palette.bg))
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                    if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) jsLog = "js: ${m.message()}"
                    return true
                }
            }
            addJavascriptInterface(Bridge(
                onInput = { s -> send(s) },
                ready = ready,
                log = { s -> android.util.Log.i("TermJS", s); if (s.startsWith("js error") || s.startsWith("waiting")) jsLog = s },
                tap = { post { if (!app.settings.tapToType.value.value) Unit else if (compose) runCatching { messageFocus.requestFocus() } else inputView.showKeyboard() } },
                wheel = { n, c, r -> wheel(n, c, r) },
                onScrolledBack = { scrolled -> post { if (!useGhostty) terminalScrolledBack = scrolled } },
            ), "Android")
            // Only the xterm.js renderer uses the page; with Ghostty it would sit unsized and log.
            if (!useGhostty) loadUrl("file:///android_asset/term/index.html")
        }
    }
    // Calls made before the page is ready are queued, in order, and run once it is.
    val jsQueue = remember { Channel<String>(Channel.UNLIMITED) }
    LaunchedEffect(webView) {
        ready.await()
        for (code in jsQueue) webView.evaluateJavascript(code, null)
    }
    fun js(code: String) { jsQueue.trySend(code) }
    var macTheme by remember { mutableStateOf<String?>(null) }
    // Apply the phone's palette (or the Mac's) whenever the theme or the choice changes.
    LaunchedEffect(dark, termColors, macTheme) {
        if (useGhostty) ghostty.setColors(ghosttyColors(palette, macTheme.takeIf { termColors == dev.jwise.rhubarb.TerminalColors.Mac }))
        if (termColors == dev.jwise.rhubarb.TerminalColors.App || macTheme == null) {
            js("rex.theme(${palette.toJson()})")
            webView.setBackgroundColor(android.graphics.Color.parseColor("#" + palette.bg))
        } else js("rex.theme($macTheme)")
    }
    fun cancelRemoteJumpToBottom() {
        remoteJumpGen.incrementAndGet()
        jumpToBottomJob?.cancel()
        jumpToBottomJob = null
        jumpToBottomPending = false
    }

    suspend fun awaitSnapshotUpdate(
        previous: dev.jwise.rhubarb.ghostty.TerminalSnapshot?,
        timeoutMs: Long,
        stopWhen: (dev.jwise.rhubarb.ghostty.TerminalSnapshot) -> Boolean = { true },
    ): Pair<dev.jwise.rhubarb.ghostty.TerminalSnapshot?, Boolean> {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        var sawChange = false
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val cur = ghostty.snapshot.value
            if (cur != null && cur !== previous) {
                sawChange = true
                if (stopWhen(cur)) return cur to true
            }
            delay(20L)
        }
        return ghostty.snapshot.value to sawChange
    }

    suspend fun performRemoteJumpToBottom(
        gen: Int,
        progName: String,
        initialSnapshot: dev.jwise.rhubarb.ghostty.TerminalSnapshot,
        initialStatus: dev.jwise.rhubarb.ghostty.RemoteScrollStatus,
        initialIndicator: dev.jwise.rhubarb.ghostty.RemoteScrollIndicator?,
    ) {
        suspend fun clickIndicator(ind: dev.jwise.rhubarb.ghostty.RemoteScrollIndicator): Boolean {
            val bytes = ghostty.encodeRemoteMouseClickBytes(ind.col, ind.row) ?: return false
            if (remoteJumpGen.get() != gen) return false
            runCatching { h.write(sessionId, blockId, String(bytes, Charsets.UTF_8)) }
            return true
        }

        val isPiTarget = progName == "Pi" || initialIndicator?.kind == dev.jwise.rhubarb.ghostty.RemoteScrollIndicator.Kind.Pi
        val isAgyTarget = progName == "Antigravity" || initialIndicator?.kind == dev.jwise.rhubarb.ghostty.RemoteScrollIndicator.Kind.Antigravity

        when {
            isPiTarget -> {
                val before = ghostty.snapshot.value ?: initialSnapshot
                // Pi fullscreen binds `tui.altScreen.bottom` to Ctrl+End by default (1-RTT jump + re-enable follow-end).
                runCatching { h.write(sessionId, blockId, "\u001b[1;5F") }
                val (afterCtrlEnd, _) = awaitSnapshotUpdate(before, timeoutMs = 300L) { cur ->
                    dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(cur, "Pi") == null
                }
                if (remoteJumpGen.get() != gen) return
                // Fallback if the user rebound `tui.altScreen.bottom`: click Pi's scroll-to-end pill directly.
                val stillInd = afterCtrlEnd?.let { dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(it, "Pi") }
                if (stillInd != null && clickIndicator(stillInd)) {
                    awaitSnapshotUpdate(afterCtrlEnd, timeoutMs = 300L) { cur ->
                        dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(cur, "Pi") == null
                    }
                }
            }
            isAgyTarget -> {
                var curSnap = ghostty.snapshot.value ?: initialSnapshot
                var clickedPos: Pair<Int, Int>? = null
                val firstInd = initialIndicator ?: dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(
                    curSnap, "Antigravity", initialStatus.scrollBottomRow,
                )
                if (firstInd != null && clickIndicator(firstInd)) {
                    clickedPos = firstInd.col to firstInd.row
                    val (afterClick, _) = awaitSnapshotUpdate(curSnap, timeoutMs = 350L) { cur ->
                        dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(cur, "Antigravity") == null
                    }
                    if (remoteJumpGen.get() != gen) return
                    curSnap = afterClick ?: curSnap
                    if (dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(curSnap, "Antigravity") == null) {
                        if (remoteJumpGen.get() == gen) remoteReanchorBottomTick++
                        return
                    }
                }
                // Fallback when badge wasn't visible yet or didn't clear: page down until bottom is reached.
                for (attempt in 0 until 12) {
                    if (remoteJumpGen.get() != gen) return
                    val ind = dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(curSnap, "Antigravity")
                    if (ind != null && (ind.col to ind.row) != clickedPos && clickIndicator(ind)) {
                        clickedPos = ind.col to ind.row
                        val (afterClick, _) = awaitSnapshotUpdate(curSnap, timeoutMs = 300L) { cur ->
                            dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(cur, "Antigravity") == null
                        }
                        curSnap = afterClick ?: curSnap
                        if (dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(curSnap, "Antigravity") == null) break
                    }
                    val before = curSnap
                    runCatching { h.write(sessionId, blockId, "\u001b[6~") }
                    val (afterPgDn, changed) = awaitSnapshotUpdate(before, timeoutMs = 180L)
                    curSnap = afterPgDn ?: curSnap
                    if (!changed) break
                    if (firstInd != null && dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(curSnap, "Antigravity") == null) {
                        break
                    }
                }
            }
            else -> {
                // Generic alt-screen / mouse-reporting TUI: send bounded wheel-down bursts inside the scroll region.
                var remaining = maxOf(initialStatus.remoteRowsAboveBottom, initialSnapshot.rows).coerceIn(24, 256)
                var curSnap = ghostty.snapshot.value ?: initialSnapshot
                for (attempt in 0 until 4) {
                    if (remoteJumpGen.get() != gen || remaining <= 0) break
                    val step = remaining.coerceAtMost(64)
                    remaining -= step
                    val bytes = ghostty.encodeRemoteScrollBytes(step, initialStatus.scrollCol, initialStatus.scrollRow)
                        ?: break
                    if (remoteJumpGen.get() != gen) return
                    val before = curSnap
                    runCatching { h.write(sessionId, blockId, String(bytes, Charsets.UTF_8)) }
                    val (afterWheel, changed) = awaitSnapshotUpdate(before, timeoutMs = 160L)
                    curSnap = afterWheel ?: curSnap
                    if (!changed) break
                }
            }
        }
        if (remoteJumpGen.get() == gen) {
            remoteReanchorBottomTick++
        }
    }

    /** Explicit tap on the Jump-to-bottom button: scrolls both local scrollback and remote alt-screen TUIs to bottom. */
    fun jumpToBottom() {
        cancelRemoteWheel()
        cancelRemoteJumpToBottom()
        if (!useGhostty) {
            scrollToBottomTick++
            js("rex.scrollToBottom()")
            terminalScrolledBack = false
            return
        }
        val snap = ghostty.snapshot.value
        if (snap == null || !snap.remoteScroll) {
            scrollToBottomTick++
            ghostty.scrollToBottom()
            return
        }
        val status = remoteScrollStatusRef[0]
        val indicator = dev.jwise.rhubarb.ghostty.findRemoteScrollIndicator(snap, prog.name, status.scrollBottomRow)
        if (status.remoteRowsAboveBottom <= 0 && !status.hasInFlightScroll && indicator == null) {
            // Only scrolled inside client-side pre-warm cache; remote viewport is already at bottom.
            remoteReanchorBottomTick++
            return
        }
        remoteJumpResetTick++
        ghostty.scrollToBottom()
        val gen = remoteJumpGen.incrementAndGet()
        jumpToBottomPending = true
        jumpToBottomJob = scope.launch {
            try {
                performRemoteJumpToBottom(gen, prog.name, snap, status, indicator)
            } finally {
                if (remoteJumpGen.get() == gen) {
                    jumpToBottomPending = false
                    jumpToBottomJob = null
                }
            }
        }
    }

    // Called on keystrokes/paste/commands: cancels active fling and returns local scrollback to live
    // without injecting synthetic jump keys into alt-screen TUIs.
    jumpToLiveRef[0] = {
        cancelRemoteWheel()
        cancelRemoteJumpToBottom()
        scrollToBottomTick++
        if (useGhostty) ghostty.scrollToBottom() else js("rex.scrollToBottom()")
    }

    DisposableEffect(blockId) {
        app.visibleBlockId = blockId
        app.notifier.cancel(blockId)
        val stream = TerminalStream(h.control, sessionId, blockId, app.scope, if (useGhostty) ghostty::restore else null)
        val pending = ByteArrayOutputStream()
        // Subscribe before the stream starts: the events flow has no replay, so anything
        // emitted before collection begins (the screen seed!) would be lost.
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            launch {
                // Flush batched output ~60x/s so a busy program doesn't flood the JS bridge.
                while (true) {
                    delay(16)
                    val bytes = synchronized(pending) { if (pending.size() == 0) null else pending.toByteArray().also { pending.reset() } }
                    if (bytes != null) js("rex.write('${Base64.encodeToString(bytes, Base64.NO_WRAP)}')")
                }
            }
            stream.events.collect { ev ->
                when (ev) {
                    is TermEvent.Reset -> if (useGhostty) ghostty.reset() else { synchronized(pending) { pending.reset() }; js("rex.reset()") }
                    is TermEvent.Output -> { rx += ev.bytes.size; if (useGhostty) ghostty.write(ev.bytes) else synchronized(pending) { pending.write(ev.bytes) } }
                    is TermEvent.Resize -> { gridSize = "${ev.cols}×${ev.rows}"; paneOwner = ev.owner; if (useGhostty) ghostty.resize(ev.cols, ev.rows) else js("rex.resize(${ev.cols}, ${ev.rows})") }
                    // The Mac's colors arrive in the stream; use them only if the user chose to.
                    is TermEvent.Theme -> { macTheme = ev.json.toString(); if (app.settings.terminalColors.value == dev.jwise.rhubarb.TerminalColors.Mac) js("rex.theme($macTheme)") }
                    is TermEvent.ChildExited -> status = "program exited (${ev.code})"
                    is TermEvent.Status -> status = ev.text
                    TermEvent.Closed -> status = "closed"
                }
            }
        }
        stream.start()
        onDispose {
            cancelRemoteWheel()
            cancelRemoteJumpToBottom()
            job.cancel(); stream.stop(); ghostty.close()
            if (app.visibleBlockId == blockId) app.visibleBlockId = null
            if (owned) app.scope.launch { release(h, sessionId, blockId) }
            webView.destroy()
        }
    }

    suspend fun phoneGrid(): PhoneGrid? =
        if (useGhostty) canvasGrid?.let { g -> PhoneGrid(g[0], g[1], g[2], g[3]) } else xtermPhoneGrid(webView)

    // Fit to phone on open (and again when the canvas changes size, e.g. the keyboard opens),
    // unless turned off in Settings.
    // If another device (the Mac) takes the pane while the phone has it, hand it over: forget
    // the saved size (the Mac sets its own now) and go back to the pane list.
    val conn by h.control.state.collectAsState()
    val myId = (conn as? dev.jwise.rhubarb.rex.ConnState.Connected)?.clientId
    LaunchedEffect(paneOwner, owned, myId) {
        val other = paneOwner
        if (!owned || myId.isNullOrEmpty() || other.isNullOrEmpty() || other == myId) return@LaunchedEffect
        owned = false
        forgetMacSize(blockId)
        android.widget.Toast.makeText(ctx, "Another device took this pane", android.widget.Toast.LENGTH_SHORT).show()
        onBack()
    }

    // The chat hides the terminal, so while it shows the pane goes back to the Mac's size; switching
    // back to the terminal fits it to the phone again (if Fit to phone is on).
    LaunchedEffect(canvasGrid?.toList(), autoFit, showChat) {
        if (showChat) {
            if (owned) { owned = false; release(h, sessionId, blockId) }
            return@LaunchedEffect
        }
        if (!autoFit) return@LaunchedEffect
        delay(300)
        repeat(10) {
            if (takeOver(h, sessionId, blockId) { phoneGrid() }) { owned = true; return@LaunchedEffect }
            delay(500)
        }
    }

    // The pane runs edge to edge: the bars take the terminal's own background.
    val termBg = androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor("#" + palette.bg))
    val termFg = androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor("#" + palette.fg))
    Scaffold(
        containerColor = termBg,
        topBar = {
            TopAppBar(
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = termBg, scrolledContainerColor = termBg, titleContentColor = termFg,
                    navigationIconContentColor = termFg, actionIconContentColor = termFg,
                ),
                navigationIcon = { IconButton(onClick = onBack) { Icon(Sym.ArrowBack, "Back") } },
                title = {
                    Column {
                        val paneLabel = window?.blocks?.takeIf { it.size > 1 }?.firstOrNull { it.blockId == blockId }?.label
                        Text(listOfNotNull(window?.label ?: "Terminal", paneLabel).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(
                            jsLog.takeIf { !useGhostty },
                            status,
                            "password prompt".takeIf { passwordPrompt },
                            (conn as? dev.jwise.rhubarb.rex.ConnState.Failed)?.reason,
                            statusLabel(bl?.top)?.let { "${prog.name.takeIf { prog.agent } ?: ""} $it".trim() },
                            bl?.title?.ifBlank { null },
                        ).joinToString(" · ")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (bl?.top != null) { StatusDot(bl.top?.state); Spacer(Modifier.width(6.dp)) }
                            Text(sub, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = termFg.copy(alpha = 0.7f))
                        }
                    }
                },
                actions = {
                    if (chatSupported) IconButton(onClick = { chatChoice = !showChat; follower?.choice = chatChoice }) {
                        if (showChat) Icon(Sym.Terminal, "Show the terminal") else Icon(Sym.Chat, "Show the conversation")
                    }
                    var paneMenu by remember { mutableStateOf(false) }
                    androidx.compose.foundation.layout.Box {
                        IconButton(onClick = { paneMenu = true }) { Icon(Sym.MoreVert, "More") }
                        DropdownMenu(expanded = paneMenu, onDismissRequest = { paneMenu = false }) {
                            fun run(what: String, op: suspend () -> Unit) {
                                paneMenu = false
                                scope.launch {
                                    try { op() } catch (e: Exception) {
                                        android.widget.Toast.makeText(ctx, "Couldn't $what: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                            if (useGhostty && !showChat) DropdownMenuItem(text = { Text("Find") }, leadingIcon = { Icon(Sym.Search, null) },
                                onClick = { paneMenu = false; compose = false; finding = true })
                            // Zoom only applies when the pane keeps the Mac's size (Fit to phone off).
                            if (!owned && !showChat) {
                                DropdownMenuItem(text = { Text("Larger text") }, leadingIcon = { Icon(Sym.ZoomIn, null) },
                                    onClick = { zoom = (zoom * 1.15f).coerceAtMost(4f); if (!useGhostty) js("rex.zoom($zoom)") })
                                DropdownMenuItem(text = { Text("Smaller text") }, leadingIcon = { Icon(Sym.ZoomOut, null) },
                                    onClick = { zoom = (zoom / 1.15f).coerceAtLeast(0.5f); if (!useGhostty) js("rex.zoom($zoom)") })
                            }
                            if (isPi) DropdownMenuItem(text = { Text("Pi controls") }, leadingIcon = { Icon(Sym.Tune, null) },
                                onClick = { paneMenu = false; piSheetTab = PiSheetTab.Model })
                            DropdownMenuItem(text = { Text("Send an image") }, leadingIcon = { Icon(Sym.AddPhotoAlternate, null) },
                                onClick = { paneMenu = false; pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                            if (h.control.apiRevision >= dev.jwise.rhubarb.rex.RexDownload.MIN_REVISION)
                                DropdownMenuItem(text = { Text("Download a file") }, leadingIcon = { Icon(Sym.Download, null) },
                                    onClick = { paneMenu = false; downloading = true })
                            DropdownMenuItem(text = { Text("Share output") }, leadingIcon = { Icon(Sym.Share, null) },
                                onClick = { run("share it") { sharePaneText(ctx, h, sessionId, blockId, window?.label ?: "Terminal") } })
                            DropdownMenuItem(text = { Text("Clear screen") }, leadingIcon = { Icon(Sym.ClearAll, null) },
                                onClick = { run("clear it") { h.clearPane(sessionId, blockId) } })
                            DropdownMenuItem(text = { Text("Reset terminal") }, leadingIcon = { Icon(Sym.RestartAlt, null) },
                                onClick = { run("reset it") { h.resetPane(sessionId, blockId) } })
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding().navigationBarsPadding()) {
            // OSC 9;4 progress from the program, under the title bar.
            bl?.progress?.let { pct ->
                val color = when {
                    bl.progressError -> MaterialTheme.colorScheme.error
                    bl.progressPaused -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.primary
                }
                if (pct < 0) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth(), color = color)
                else androidx.compose.material3.LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth(), color = color)
            }
            androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxWidth()) {
                if (useGhostty) {
                    GhosttyPane(
                        ghostty = ghostty, zoom = zoom, fitToWidth = !owned, background = palette.bg,
                        // With the message box, a tap puts the cursor there; the key bar's Keyboard
                        // chip still types straight into the terminal (vim, htop, menus).
                        // With Tap to type off, only the keyboard key or the message box opens the keyboard.
                        onTap = { if (finding || !app.settings.tapToType.value.value) Unit else if (compose) runCatching { messageFocus.requestFocus() } else inputView.showKeyboard() },
                        searchMatches = matches,
                        currentMatch = matches.getOrNull(matchIndex),
                        onRemoteWheel = ::wheel,
                        onCancelRemoteWheel = ::cancelRemoteWheel,
                        enableRemotePreWarm = isPi && owned,
                        programName = prog.name,
                        scrollToBottomTick = scrollToBottomTick,
                        remoteJumpResetTick = remoteJumpResetTick,
                        remoteReanchorBottomTick = remoteReanchorBottomTick,
                        onScrolledBackChange = { terminalScrolledBack = it },
                        onRemoteScrollStatus = { remoteScrollStatusRef[0] = it },
                        onUserTouchDown = ::cancelRemoteJumpToBottom,
                        onCanvasGrid = { canvasGrid = it },
                        onDownload = { p -> downloadPath = p; downloading = true },
                    )
                } else {
                    AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
                }
                if (showChat) ChatView(chatItems, chatStatus, agentWorking, termBg, termFg, Modifier.fillMaxSize(),
                    anchor = follower?.anchor, onAnchor = { follower?.anchor = it })
                // Invisible owner of the soft keyboard; tapping the terminal focuses it.
                AndroidView(factory = { inputView }, modifier = Modifier.size(1.dp))
                upload?.let { p ->
                    UploadPill(p, Modifier.align(Alignment.BottomStart).padding(12.dp),
                        onCancel = { uploadJob?.cancel(); upload = null })
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = terminalScrolledBack && !jumpToBottomPending && !showChat,
                    enter = androidx.compose.animation.scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()) + androidx.compose.animation.fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                    exit = androidx.compose.animation.scaleOut(MaterialTheme.motionScheme.fastSpatialSpec()) + androidx.compose.animation.fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) {
                    androidx.compose.material3.SmallFloatingActionButton(onClick = { jumpToBottom() }) {
                        Icon(Sym.ArrowDownward, "Jump to bottom")
                    }
                }
            }
            if (!finding && (agentProfile != null || sidecarPrompt != null)) {
                activePrompt?.takeIf { answerOn && it.answers.isNotEmpty() }?.let { p ->
                    AnswerCard(p, answering) { o -> answer(p, o) }
                }
                if (stripOn && agentProfile != null) AgentStrip(
                    profile = agentProfile,
                    screen = claude,
                    working = agentWorking,
                    piState = piEffectiveState,
                    onOpenPiSheet = if (isPi) ({ tab -> piSheetTab = tab }) else null,
                    onPiRename = if (isPi) ({ piRenameOpen = true }) else null,
                    onKeys = { k -> jumpToLive(); send(k); scope.launch { delay(400); readTick++ } },
                    onCommand = { c -> command(c) },
                )
            }
            if (finding) FindBar(
                query = findQuery, onQuery = { findQuery = it },
                count = matches.size, position = if (matchIndex < 0) 0 else matches.size - matchIndex,
                onOlder = { stepMatch(-1) }, onNewer = { stepMatch(1) }, onClose = ::closeFind,
            ) else KeyBar(
                mods, onKey = ::key,
                compose = compose,
                onKeyboard = { inputView.showKeyboard() },
                onCompose = { compose = !compose; if (!compose) inputView.showKeyboard() },
                onPaste = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    val imageUri = clip?.getItemAt(0)?.uri?.takeIf { clip.description.hasMimeType("image/*") }
                    if (imageUri != null) {
                        sendImages(listOf(imageUri to clip.description.getMimeType(0)))
                    } else clip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.let(::pasteText)
                },
            )
            if (compose) {
                // Optional message box: useful for voice typing or autocorrected prose.
                // One wide pill, like the Claude and Messages apps: + to attach, then the text,
                // then Enter/Send/Stop and the mic inside it.
                var attachMenu by remember { mutableStateOf(false) }
                val stop = input.text.isEmpty() && agentWorking
                androidx.compose.material3.TextField(
                    value = input, onValueChange = { input = it; onLocalInputEditedRef[0](it.text) },
                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)
                        .focusRequester(messageFocus),
                    placeholder = { Text(when { prog.agent -> "Message ${prog.name}"; else -> "Type a command" }) },
                    textStyle = MaterialTheme.typography.bodyLarge,
                    maxLines = 5,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
                    colors = androidx.compose.material3.TextFieldDefaults.colors(
                        focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        disabledIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                    leadingIcon = {
                        androidx.compose.foundation.layout.Box {
                            IconButton(onClick = { attachMenu = true }, shapes = androidx.compose.material3.IconButtonDefaults.shapes()) { Icon(Sym.Add, "Attach") }
                            DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                                DropdownMenuItem(text = { Text("Photo") }, leadingIcon = { Icon(Sym.AddPhotoAlternate, null) },
                                    onClick = { attachMenu = false; pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                                DropdownMenuItem(text = { Text("File") }, leadingIcon = { Icon(Sym.AttachFile, null) },
                                    onClick = { attachMenu = false; pickFiles.launch(arrayOf("*/*")) })
                            }
                        }
                    },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isPi && agentWorking && input.text.isNotEmpty()) {
                                IconButton(
                                    onClick = ::queuePiFollowUp,
                                    shapes = androidx.compose.material3.IconButtonDefaults.shapes(),
                                ) {
                                    Icon(Sym.SubdirectoryArrowRight, "Queue follow-up (Alt+Enter)", tint = MaterialTheme.colorScheme.secondary)
                                }
                            }
                            IconButton(onClick = ::sendMessage, shapes = androidx.compose.material3.IconButtonDefaults.shapes()) {
                                when {
                                    input.text.isNotEmpty() -> Icon(Sym.Send, if (isPi && agentWorking) "Steer now" else "Send", tint = MaterialTheme.colorScheme.primary)
                                    stop -> Icon(Sym.Stop, "Stop", tint = MaterialTheme.colorScheme.error)
                                    else -> Icon(Sym.KeyboardReturn, "Press Enter")
                                }
                            }
                            IconButton(shapes = androidx.compose.material3.IconButtonDefaults.shapes(), onClick = {
                                val i = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, if (isClaude) "Message Claude" else "Message")
                                try { dictate.launch(i) } catch (e: android.content.ActivityNotFoundException) {
                                    android.widget.Toast.makeText(ctx, "No speech recognizer on this phone", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }) { Icon(Sym.Mic, "Dictate") }
                        }
                    },
                    // Agents get sentences; shells get commands, which shouldn't start with a capital.
                    // Autocorrect and suggestions stay on either way.
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Send, autoCorrectEnabled = true,
                        capitalization = if (prog.agent) androidx.compose.ui.text.input.KeyboardCapitalization.Sentences
                            else androidx.compose.ui.text.input.KeyboardCapitalization.None,
                    ),
                    keyboardActions = KeyboardActions(onSend = { sendMessage() }),
                )
            }
        }
    }
    if (downloading) DownloadSheet(h, sessionId, blockId, downloadPath ?: bl?.pwd, onDismiss = { downloading = false; downloadPath = null })
    if (isPi && piSheetTab != null && piEffectiveState != null) {
        PiControlsSheet(
            initialTab = piSheetTab!!,
            state = piEffectiveState,
            config = effectivePiConfig,
            loading = piConfigLoading,
            saving = piSettingsSaving,
            error = piConfigError,
            working = agentWorking,
            needsReload = piNeedsReload,
            onRefresh = ::refreshPiConfig,
            onSelectModel = { provider, modelId, saveAsDefault ->
                val ref = if (!provider.isNullOrBlank()) "$provider/$modelId" else modelId
                optimisticPiModel = provider to modelId
                val picked = effectivePiConfig?.models?.firstOrNull {
                    it.id.equals(modelId, ignoreCase = true) && (provider == null || it.provider.equals(provider, ignoreCase = true))
                }
                if (picked?.reasoning == false) optimisticPiThinking = "off"
                command("/model $ref")
                if (saveAsDefault && !provider.isNullOrBlank()) {
                    patchPiSettings(
                        buildJsonObject {
                            put("default_provider", provider)
                            put("default_model", modelId)
                        },
                        markReload = false,
                    )
                }
                piSheetTab = null
                val note = if (saveAsDefault && !provider.isNullOrBlank()) "Model: $modelId (saved as default)" else "Model: $modelId"
                android.widget.Toast.makeText(ctx, note, android.widget.Toast.LENGTH_SHORT).show()
            },
            onSelectThinking = { level, applyScope ->
                optimisticPiThinking = level
                command("/thinking $level")
                when (applyScope) {
                    ThinkingApplyScope.Session -> Unit
                    ThinkingApplyScope.ModelDefault -> {
                        val prov = piEffectiveState.provider
                        val mid = piEffectiveState.modelId
                        if (!prov.isNullOrBlank() && !mid.isNullOrBlank()) {
                            patchPiSettings(
                                buildJsonObject {
                                    put("model_thinking_levels", buildJsonObject { put("$prov/$mid", level) })
                                },
                                markReload = false,
                            )
                        }
                    }
                    ThinkingApplyScope.GlobalDefault -> {
                        patchPiSettings(buildJsonObject { put("default_thinking_level", level) }, markReload = false)
                    }
                }
                piSheetTab = null
                val note = when (applyScope) {
                    ThinkingApplyScope.Session -> "Thinking: $level"
                    ThinkingApplyScope.ModelDefault -> "Thinking: $level (default for ${piEffectiveState.modelId})"
                    ThinkingApplyScope.GlobalDefault -> "Thinking: $level (global default)"
                }
                android.widget.Toast.makeText(ctx, note, android.widget.Toast.LENGTH_SHORT).show()
            },
            onClearModelThinkingOverride = { modelKey ->
                patchPiSettings(clearModelThinkingPatch(modelKey), markReload = false)
                android.widget.Toast.makeText(ctx, "Cleared model thinking override", android.widget.Toast.LENGTH_SHORT).show()
            },
            onCycleThinking = {
                jumpToLive()
                send("\u001b[Z")
                scope.launch {
                    delay(350); readTick++
                    delay(650); readTick++
                }
            },
            onRunCommand = { cmd ->
                when (cmd.trim()) {
                    "/name" -> piRenameOpen = true
                    else -> command(cmd)
                }
            },
            onPrefillCommand = { text ->
                compose = true
                input = androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
                onLocalInputEditedRef[0](text)
                scope.launch {
                    delay(120)
                    runCatching { messageFocus.requestFocus() }
                }
            },
            onUpdateSettings = { patch -> patchPiSettings(patch, markReload = true) },
            onReloadPi = {
                piNeedsReload = false
                piSheetTab = null
                command("/reload")
                android.widget.Toast.makeText(ctx, "Reloading Pi…", android.widget.Toast.LENGTH_SHORT).show()
            },
            onOpenTerminalCommand = { cmd -> command(cmd, forceTerminal = true) },
            onOpenSessionInNewTab = { sess ->
                scope.launch {
                    try {
                        val (cwd, _) = resolvePaneCwdAndPid()
                        val runCmd = "pi --session ${dev.jwise.rhubarb.agent.PiCommandFilter.shellQuote(sess.path)}"
                        val newBid = h.newWindow(sessionId, sess.displayTitle.take(40), cwd, runCmd)
                        onOpenPane(sessionId, newBid)
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(ctx, "Couldn't open session: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            },
            onRenameSession = { piSheetTab = null; piRenameOpen = true },
            onCompactWithInstructions = { piSheetTab = null; piCompactOpen = true },
            onDismiss = { piSheetTab = null },
        )
    }
    if (isPi && piRenameOpen) {
        PiRenameSessionDialog(
            currentName = piEffectiveState?.sessionName,
            onConfirm = { newName ->
                piRenameOpen = false
                command("/name $newName")
                fetchedPiConfig = (fetchedPiConfig ?: sidecarPiConfig)?.copy(sessionName = newName)
            },
            onDismiss = { piRenameOpen = false },
        )
    }
    if (isPi && piCompactOpen) {
        PiCompactDialog(
            onConfirm = { instructions ->
                piCompactOpen = false
                command(if (instructions != null) "/compact $instructions" else "/compact")
            },
            onDismiss = { piCompactOpen = false },
        )
    }
}

data class PhoneGrid(val cols: Int, val rows: Int, val cellW: Int, val cellH: Int)

/** The phone-sized grid the xterm.js page computes at a readable font size. */
private suspend fun xtermPhoneGrid(webView: WebView): PhoneGrid? = try {
    val grid = CompletableDeferred<String>()
    withContext(Dispatchers.Main) { webView.evaluateJavascript("rex.phoneGrid(12)") { grid.complete(it) } }
    // evaluateJavascript returns a JSON-encoded string literal.
    val g = kotlinx.serialization.json.Json.parseToJsonElement(
        kotlinx.serialization.json.Json.parseToJsonElement(grid.await()).jsonPrimitive.content
    ).jsonObject
    PhoneGrid(g["cols"]!!.jsonPrimitive.int, g["rows"]!!.jsonPrimitive.int, g["cw"]!!.jsonPrimitive.int, g["ch"]!!.jsonPrimitive.int)
} catch (e: Exception) { null }

/**
 * The size each pane had before the phone took it over. Rex.app doesn't own its panes; it sets a
 * size only when its window lays out, so a pane the phone lets go of would otherwise keep the
 * phone's size. Kept for the app's lifetime so a quick reopen doesn't record the phone's size.
 */
private val macSizes = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()

private fun forgetMacSize(blockId: String) { macSizes.remove(blockId) }

/** Claim the block so its size follows this phone, then size it to [grid]. */
private suspend fun takeOver(h: RexHub, sessionId: String, blockId: String, grid: suspend () -> PhoneGrid?): Boolean = try {
    val g = grid() ?: throw IllegalStateException("no grid")
    if (!macSizes.containsKey(blockId)) {
        runCatching {
            val cur = h.control.blockCall(sessionId, blockId, "com.superlogical.terminal.size")?.jsonObject
            if (cur != null) macSizes[blockId] = buildJsonObject {
                for (k in listOf("columns", "rows", "cell_width_px", "cell_height_px")) cur[k]?.let { put(k, it) }
            }
        }
    }
    h.control.call("session.own_block", buildJsonObject {
        put("session_id", sessionId); put("block_ids", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(blockId)) }); put("mode", "take")
    })
    h.control.blockCall(sessionId, blockId, "com.superlogical.terminal.resize", buildJsonObject {
        put("columns", g.cols); put("rows", g.rows); put("cell_width_px", g.cellW); put("cell_height_px", g.cellH)
    })
    true
} catch (e: Exception) { false }

/** Give up the block and put back the size it had before [takeOver] (applies at once with no owner). */
private suspend fun release(h: RexHub, sessionId: String, blockId: String) {
    try {
        h.control.call("session.disown_block", buildJsonObject {
            put("session_id", sessionId); put("block_ids", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(blockId)) })
        })
        macSizes[blockId]?.let { size ->
            h.control.blockCall(sessionId, blockId, "com.superlogical.terminal.resize", size)
            macSizes.remove(blockId)
        }
    } catch (_: Exception) {}
}

@Suppress("unused") private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
