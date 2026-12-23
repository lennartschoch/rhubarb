package dev.jwise.rhubarb.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.SearchBar
import androidx.compose.material3.Surface
import androidx.compose.material3.MediumFloatingActionButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.zIndex
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.rex.ConnState
import dev.jwise.rhubarb.rex.TERMINAL
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** A tab row held and being dragged: where it started, how far it's moved, and where it would land. */
private data class TabDrag(val sessionId: String, val blockId: String, val target: Int, val dy: Float, val height: Float)

private data class Pane(val sessionId: String, val windowId: String, val blockId: String, val session: String, val window: String, val label: String, val multi: Boolean)

/** A destructive action waiting for the user to confirm it. */
private class Confirm(val title: String, val text: String, val action: String, val run: suspend (dev.jwise.rhubarb.rex.RexHub) -> Unit)

@Composable
private fun MenuItem(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified
    DropdownMenuItem(
        text = { Text(text, color = color) },
        leadingIcon = { Icon(icon, null, tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) },
        onClick = onClick,
    )
}

/** What a rename dialog is renaming: a pane when [blockId] is set, a window when [windowId] is, else the session. */
private data class Rename(val sessionId: String, val windowId: String?, val current: String, val blockId: String? = null)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(onOpen: (String, String) -> Unit, onSettings: () -> Unit, onAddServer: () -> Unit, selected: String? = null) {
    val app = RexApp.instance
    val hub by app.hub.collectAsState()
    val sessions by (hub?.sessions ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val live by (hub?.live ?: remember { MutableStateFlow(emptyMap()) }).collectAsState()
    val conn by (hub?.state ?: remember { MutableStateFlow(ConnState.Idle) }).collectAsState()
    val hostLabel by app.settings.hostLabel.collectAsState()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var showHosts by remember { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val collapsed = rememberSaveable { mutableStateOf(setOf<String>()) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // null: no dialog; "": new session; a session ID: new tab (Rex window) in that session.
    var creating by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Rename?>(null) }
    fun rename(r: Rename, name: String) {
        val h = hub ?: return
        busy = true
        scope.launch {
            try {
                when {
                    r.blockId != null -> h.renameBlock(r.sessionId, r.blockId, name)
                    r.windowId != null -> h.renameWindow(r.sessionId, r.windowId, name)
                    else -> h.renameSession(r.sessionId, name)
                }
                renaming = null
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "Couldn't rename it: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            } finally { busy = false }
        }
    }
    // Long-press menus ("p:<block>" or "s:<session>") and the confirmation for closing things.
    var menuFor by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var reviewHostKey by remember { mutableStateOf<dev.jwise.rhubarb.ssh.SshHostKeyChallenge?>(null) }
    var pickCurrentServerKey by remember { mutableStateOf(false) }
    fun act(what: String, op: suspend (dev.jwise.rhubarb.rex.RexHub) -> Unit) {
        val h = hub ?: return
        menuFor = null
        scope.launch {
            try { op(h) } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "Couldn't $what: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    fun create(target: String, name: String, cwd: String?, run: String?) {
        val h = hub ?: return
        busy = true
        scope.launch {
            try {
                if (target.isEmpty()) { val (sid, bid) = h.createSession(name, cwd, run); creating = null; onOpen(sid, bid) }
                else { val bid = h.newWindow(target, name, cwd, run); creating = null; onOpen(target, bid) }
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "Couldn't create it: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            } finally { busy = false }
        }
    }

    val panes = sessions.flatMap { s ->
        s.windows.flatMap { w ->
            val terms = w.blocks.filter { it.creator == TERMINAL }
            terms.map { b -> Pane(s.sessionId, w.windowId, b.blockId, s.label, w.label, b.label, terms.size > 1) }
        }
    }
    val attention = panes.filter { live[it.blockId]?.top?.state == "blocked" }
    // Helper agents (split into a lead agent's tab, or working in a worktree of its folder) sit under it.
    val helperOf = remember(panes, live) {
        dev.jwise.rhubarb.agent.HelperAgents.parents(panes.map { p ->
            val l = live[p.blockId]
            dev.jwise.rhubarb.agent.HelperAgents.PaneInfo(p.blockId, p.sessionId, p.windowId, programOf(l).agent,
                dev.jwise.rhubarb.agent.HelperAgents.path(l?.pwd))
        })
    }
    val byId = panes.associateBy { it.blockId }
    /** "Helper of Rhubarb" for a helper agent, naming its lead's tab. */
    fun helperLine(p: Pane): String? = helperOf[p.blockId]?.let { byId[it] }?.let { lead ->
        "Helper of " + lead.window + if (lead.multi) " · ${lead.label}" else ""
    }
    fun nested(list: List<Pane>) = dev.jwise.rhubarb.agent.HelperAgents.nest(list, { it.blockId }, helperOf)
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val topScroll = androidx.compose.material3.TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    // The "Needs you" board: what each agent needs, grouped. Finished and failed work stays until
    // its pane is opened or its card cleared.
    val boardOn by app.settings.board.value.collectAsState()
    val answerOn by app.settings.answerButtons.value.collectAsState()
    val seen by app.settings.seen.collectAsState()
    val pinned by app.settings.pinned.collectAsState()
    var drag by remember { mutableStateOf<TabDrag?>(null) }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    // The demo banner can be put away until the app is next opened.
    var demoBannerHidden by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    fun unseen(p: Pane) = live[p.blockId]?.top?.let { seen[p.blockId] != it.updatedAt } == true
    /** Changed since you last opened it, in a way worth a look (asking, finished or failed). */
    fun unread(p: Pane) = unseen(p) && live[p.blockId]?.top?.state in setOf("blocked", "done", "error")
    /** The board group a pane belongs to by its state ("Idle" when it's on the board only because it's pinned). */
    fun groupOf(p: Pane) = when (live[p.blockId]?.top?.state) {
        "blocked" -> "Needs you"
        "error" -> if (unseen(p)) "Failed" else "Idle"
        "done" -> if (unseen(p)) "Finished" else "Idle"
        "working" -> "Working"
        else -> "Idle"
    }
    // Pinned agents first, whatever they're doing; the rest by what they need.
    val pinnedPanes = panes.filter { it.blockId in pinned }
    val groups = (listOf("Pinned" to nested(pinnedPanes)) + listOf("Needs you", "Failed", "Finished", "Working").map { g ->
        g to nested(panes.filter { it.blockId !in pinned && groupOf(it) == g })
    }).filter { it.second.isNotEmpty() }
    // Claude Code's menus in waiting panes, read off their screens for answer buttons.
    var prompts by remember { mutableStateOf(emptyMap<String, dev.jwise.rhubarb.agent.MenuPrompt>()) }
    val waitingKey = attention.map { it.blockId + "@" + live[it.blockId]?.top?.updatedAt }
    LaunchedEffect(waitingKey, answerOn, boardOn, hub) {
        val h = hub
        if (!answerOn || !boardOn || h == null) { prompts = emptyMap(); return@LaunchedEffect }
        prompts = attention.filter { programOf(live[it.blockId]).name in setOf("Claude Code", "Codex", "Antigravity", "Pi") }.mapNotNull { p ->
            val profile = dev.jwise.rhubarb.agent.AgentProfiles.forProgram(programOf(live[p.blockId]).name)
            dev.jwise.rhubarb.agent.PromptAnswers.awaitPrompt(h, p.sessionId, p.blockId, 3_000, profile)?.let { p.blockId to it }
        }.toMap()
    }
    var answeringIn by remember { mutableStateOf<String?>(null) }
    fun answer(p: Pane, mp: dev.jwise.rhubarb.agent.MenuPrompt, o: dev.jwise.rhubarb.agent.MenuOption) {
        val h = hub ?: return
        answeringIn = p.blockId
        scope.launch {
            val profile = dev.jwise.rhubarb.agent.AgentProfiles.forProgram(programOf(live[p.blockId]).name)
            val r = dev.jwise.rhubarb.agent.PromptAnswers.answer(h, p.sessionId, p.blockId, mp, o.number, profile)
            answeringIn = null
            when (r) {
                dev.jwise.rhubarb.agent.PromptAnswers.Result.ANSWERED -> prompts = prompts - p.blockId
                dev.jwise.rhubarb.agent.PromptAnswers.Result.CHANGED -> "Nothing pressed: the question changed"
                dev.jwise.rhubarb.agent.PromptAnswers.Result.UNREACHABLE -> "Nothing pressed: couldn't reach Rex"
                dev.jwise.rhubarb.agent.PromptAnswers.Result.UNCONFIRMED -> "Sent “${o.label}”; open the pane to check"
                dev.jwise.rhubarb.agent.PromptAnswers.Result.BUSY -> null
            }?.let { if (it is String) android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
    val title = hostLabel ?: app.defaultHostLabel()

    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            // The server's name, large, collapsing into a slim bar on scroll (as in Settings).
            // Tap it to switch hosts. The subtitle is the connection state.
            val (dot, text) = when (conn) {
                is ConnState.Connected -> "done" to "${plural(sessions.size, "session")} · ${plural(panes.size, "pane")}"
                is ConnState.Connecting -> "working" to "Connecting…"
                is ConnState.Failed -> "error" to "Offline · ${(conn as ConnState.Failed).reason}"
                ConnState.Idle -> null to "Idle"
            }
            androidx.compose.material3.LargeFlexibleTopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clip(MaterialTheme.shapes.medium).clickable { showHosts = true }) {
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        Icon(Sym.ArrowDropDown, "Switch host")
                    }
                },
                subtitle = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(dot); Spacer(Modifier.width(6.dp))
                        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                scrollBehavior = topScroll,
            )
        },
        // A docked bottom bar (M3): Settings, Needs you, New session in the middle, Hosts, Search.
        bottomBar = {
            androidx.compose.material3.FlexibleBottomAppBar(
                horizontalArrangement = androidx.compose.material3.BottomAppBarDefaults.FlexibleHorizontalArrangement,
            ) {
                IconButton(onClick = onSettings, shapes = androidx.compose.material3.IconButtonDefaults.shapes()) { Icon(Sym.Settings, "Settings") }
                androidx.compose.material3.IconToggleButton(checked = boardOn, onCheckedChange = { app.settings.board.set(it) },
                    shapes = androidx.compose.material3.IconButtonDefaults.toggleableShapes()) {
                    Icon(if (boardOn) Sym.VisibilityFilled else Sym.VisibilityOff,
                        if (boardOn) "Hide the Needs you board" else "Show the Needs you board")
                }
                androidx.compose.material3.FilledIconButton(
                    onClick = { if (conn is ConnState.Connected) creating = "" },
                    modifier = Modifier.size(56.dp),
                    // A rounded square that squeezes a little when pressed, like M3's docked toolbar FAB.
                    shapes = androidx.compose.material3.IconButtonShapes(
                        shape = MaterialTheme.shapes.large, pressedShape = MaterialTheme.shapes.medium),
                ) { Icon(Sym.Add, "New session") }
                IconButton(onClick = { showHosts = true }, shapes = androidx.compose.material3.IconButtonDefaults.shapes()) { Icon(Sym.Dns, "Hosts") }
                IconButton(onClick = { searching = true }, shapes = androidx.compose.material3.IconButtonDefaults.shapes()) { Icon(Sym.Search, "Search") }
            }
        },
    ) { pad ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { refreshing = true; hub?.refreshAll(); refreshing = false } },
            modifier = Modifier.padding(pad).fillMaxSize(),
        ) {
            LazyColumn(Modifier.fillMaxSize().nestedScroll(topScroll.nestedScrollConnection), state = listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
                // A fixed first row: rows that appear above the sessions later (the board) then show
                // instead of landing above the top of a list that hasn't been scrolled.
                item(key = "top") { Spacer(Modifier.height(1.dp)) }
                if (conn is ConnState.Failed && sessions.isEmpty()) {
                    val failed = conn as ConnState.Failed
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                        ) {
                            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Sym.CloudOff, null)
                                Text("Can't reach $title", style = MaterialTheme.typography.titleMedium)
                                Text(failed.reason, style = MaterialTheme.typography.bodyMedium)
                                if (failed.hostKeyChallenge != null) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        Button(onClick = { reviewHostKey = failed.hostKeyChallenge }) {
                                            Text(if (failed.hostKeyChallenge.changed) "Review New Key" else "Verify Host Key")
                                        }
                                    }
                                } else if (failed.fatal) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        if (dev.jwise.rhubarb.ssh.SshEndpoint.isSsh(app.serverUrl)) {
                                            TextButton(onClick = { pickCurrentServerKey = true }) { Text("SSH key") }
                                        }
                                        TextButton(onClick = onSettings) { Text("Settings") }
                                        Spacer(Modifier.width(8.dp))
                                        Button(onClick = { app.reconnectCurrentServer() }) { Text("Retry") }
                                    }
                                } else {
                                    val hint = if (dev.jwise.rhubarb.ssh.SshEndpoint.isSsh(app.serverUrl)) {
                                        "Check your network connection and SSH server reachability."
                                    } else {
                                        "Check that Tailscale is on, on this phone and the Mac."
                                    }
                                    Text(hint, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                } else if (sessions.isEmpty() && conn !is ConnState.Connected) {
                    item { Centered { ContainedLoadingIndicator() } }
                }

                // The demo says so, and offers the way to a real Mac.
                if (dev.jwise.rhubarb.rex.Demo.isDemo(app.serverUrl) && !demoBannerHidden) item(key = "demo") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        shape = MaterialTheme.shapes.extraLarge,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("You're trying the demo", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("These sessions are made up and nothing runs anywhere. Answer Claude's question, swipe a card, or open a pane and switch to chat.",
                                style = MaterialTheme.typography.bodyMedium)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { demoBannerHidden = true }) { Text("Hide") }
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = onAddServer) { Text("Connect your Mac") }
                            }
                        }
                    }
                }

                if (boardOn) for ((group, list) in groups) {
                    item(key = "g:$group") { SectionHeader("$group · ${list.size}") }
                    itemsIndexed(list, key = { _, p -> "b:$group:" + p.blockId }) { _, p ->
                        val cardGroup = groupOf(p)
                        val clearable = cardGroup == "Finished" || cardGroup == "Failed"
                        // Right: pin or unpin. Left: clear a finished or failed card; send Esc to an agent
                        // that's asking or working (declines the question, or stops it).
                        val canEsc = cardGroup == "Needs you" || cardGroup == "Working"
                        val isPinned = p.blockId in pinned
                        val swipe = androidx.compose.material3.rememberSwipeToDismissBoxState()
                        LaunchedEffect(swipe.currentValue) {
                            when (swipe.currentValue) {
                                androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd -> {
                                    app.settings.togglePin(p.blockId); swipe.reset()
                                }
                                androidx.compose.material3.SwipeToDismissBoxValue.EndToStart -> when {
                                    clearable -> { app.settings.markSeen(p.blockId, live[p.blockId]?.top?.updatedAt); if (isPinned) swipe.reset() }
                                    canEsc -> {
                                        hub?.let { h -> scope.launch { runCatching { h.write(p.sessionId, p.blockId, "\u001b") } } }
                                        android.widget.Toast.makeText(ctx, "Sent Esc to ${p.window}", android.widget.Toast.LENGTH_SHORT).show()
                                        swipe.reset()
                                    }
                                    else -> swipe.reset()
                                }
                                else -> Unit
                            }
                        }
                        androidx.compose.material3.SwipeToDismissBox(
                            modifier = Modifier.animateItem(
                                fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                                placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                                fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec()),
                            state = swipe, enableDismissFromEndToStart = clearable || canEsc,
                            backgroundContent = {
                                when (swipe.dismissDirection) {
                                    androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd ->
                                        SwipeBackground(Sym.PushPin, if (isPinned) "Unpin" else "Pin", MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer, atStart = true)
                                    androidx.compose.material3.SwipeToDismissBoxValue.EndToStart ->
                                        if (clearable) SwipeBackground(Sym.Check, "Clear", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                                        else SwipeBackground(Sym.Close, "Esc", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                                    else -> Unit
                                }
                            },
                        ) {
                        BoardCard(
                            p, live[p.blockId], cardGroup,
                            unread = unread(p), pinned = isPinned, helper = helperLine(p),
                            prompt = prompts[p.blockId].takeIf { cardGroup == "Needs you" },
                            busy = answeringIn == p.blockId,
                            onOpen = { onOpen(p.sessionId, p.blockId) },
                            onClear = { app.settings.markSeen(p.blockId, live[p.blockId]?.top?.updatedAt) },
                            onAnswer = { mp, o -> answer(p, mp, o) },
                        )
                        }
                    }
                }
                if (!boardOn && attention.isNotEmpty()) {
                    item { SectionHeader("Needs you") }
                    itemsIndexed(attention, key = { _, p -> "a" + p.blockId }) { _, p ->
                        val l = live[p.blockId]; val top = l?.top; val prog = programOf(l)
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                            shape = MaterialTheme.shapes.extraLarge,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    ProgramAvatar(prog, top)
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("${prog.name} · ${statusLabel(top)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                        Text("${p.session} › ${p.window}", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                                top?.msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    Button(onClick = { onOpen(p.sessionId, p.blockId) }) { Text("Open") }
                                }
                            }
                        }
                    }
                }

                for (s in sessions) {
                    // Pinned tabs first (on this phone only), then the session's own order.
                    val sPanes = nested(panes.filter { it.sessionId == s.sessionId }).let { l -> l.filter { it.blockId in pinned } + l.filterNot { it.blockId in pinned } }
                    val isCollapsed = s.sessionId in collapsed.value
                    item(key = "h" + s.sessionId) {
                        val rot by animateFloatAsState(if (isCollapsed) -90f else 0f, label = "chevron")
                        val si = sessions.indexOf(s)
                        androidx.compose.foundation.layout.Box {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().combinedClickable(
                                onClick = { collapsed.value = if (isCollapsed) collapsed.value - s.sessionId else collapsed.value + s.sessionId },
                                onLongClickLabel = "Session options",
                                onLongClick = { menuFor = "s:" + s.sessionId },
                            ).padding(start = 32.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
                        ) {
                            Text(s.label.ifBlank { "Session" }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                            val waiting = sPanes.count { live[it.blockId]?.top?.state == "blocked" }
                            if (waiting > 0 && isCollapsed) {
                                StatusDot("blocked"); Spacer(Modifier.width(6.dp))
                                Text("$waiting waiting", style = MaterialTheme.typography.labelMedium); Spacer(Modifier.width(8.dp))
                            }
                            IconButton(onClick = { creating = s.sessionId }, modifier = Modifier.size(36.dp)) {
                                Icon(Sym.Add, "New tab in ${s.label.ifBlank { "this session" }}", Modifier.size(20.dp))
                            }
                            Spacer(Modifier.width(4.dp))
                            Icon(Sym.ExpandMore, if (isCollapsed) "Expand" else "Collapse", modifier = Modifier.rotate(rot))
                        }
                        DropdownMenu(expanded = menuFor == "s:" + s.sessionId, onDismissRequest = { menuFor = null },
                            offset = androidx.compose.ui.unit.DpOffset(24.dp, 0.dp)) {
                            MenuItem("Rename session", Sym.Edit) { menuFor = null; renaming = Rename(s.sessionId, null, s.label) }
                            if (si > 0) MenuItem("Move up", Sym.ArrowUpward) {
                                act("move it") { it.moveSession(s.sessionId, sessions[si - 1].sessionId) }
                            }
                            if (si in 0 until sessions.size - 1) MenuItem("Move down", Sym.ArrowDownward) {
                                act("move it") { it.moveSession(s.sessionId, sessions.getOrNull(si + 2)?.sessionId) }
                            }
                            HorizontalDivider()
                            MenuItem("End session", Sym.DeleteForever, danger = true) {
                                menuFor = null
                                confirm = Confirm("End ${s.label.ifBlank { "this session" }}?",
                                    "Closes all its tabs and stops everything running in them, on every Rex client.", "End session") {
                                    it.destroySession(s.sessionId)
                                }
                            }
                        }
                        }
                    }
                    if (!isCollapsed) {
                        itemsIndexed(sPanes, key = { _, p -> p.blockId }) { i, p ->
                            val l = live[p.blockId]; val top = l?.top; val prog = programOf(l)
                            val wins = s.windows
                            val wi = wins.indexOfFirst { it.windowId == p.windowId }
                            // While a row is held and dragged: it follows the finger, and the rows it passes
                            // move out of its way.
                            val isDragged = drag?.blockId == p.blockId
                            val shift = drag?.takeIf { it.sessionId == s.sessionId && !isDragged }?.let { d ->
                                val from = sPanes.indexOfFirst { it.blockId == d.blockId }
                                when {
                                    from < 0 -> 0f
                                    i in (from + 1)..d.target -> -d.height
                                    i in d.target until from -> d.height
                                    else -> 0f
                                }
                            } ?: 0f
                            val shiftAnim by androidx.compose.animation.core.animateFloatAsState(shift, label = "make room")
                            androidx.compose.foundation.layout.Box(
                                (if (isDragged) Modifier else Modifier.animateItem(
                                    fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                                    placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                                    fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec()))
                                    .zIndex(if (isDragged) 1f else 0f)
                                    .graphicsLayer {
                                        // Read the drag here, not from composition: the layer can redraw after it ends.
                                        val d = drag?.takeIf { it.blockId == p.blockId }
                                        translationY = d?.dy ?: shiftAnim
                                        val lift = if (d != null) 1.02f else 1f
                                        scaleX = lift; scaleY = lift; shadowElevation = if (d != null) 12f else 0f
                                        shape = RoundedCornerShape(16.dp); clip = false
                                    }) {
                            // Swipe left to close the tab (asks first), as in Gmail; right to pin it. A pin swipe
                            // is refused, so the row springs back by itself and then moves to the top.
                            val isPinned = p.blockId in pinned
                            @Suppress("DEPRECATION")
                            val swipe = androidx.compose.material3.rememberSwipeToDismissBoxState(confirmValueChange = { v ->
                                if (v == androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd) { app.settings.togglePin(p.blockId); false } else true
                            })
                            LaunchedEffect(swipe.currentValue) {
                                if (swipe.currentValue == androidx.compose.material3.SwipeToDismissBoxValue.EndToStart) {
                                    confirm = Confirm("Close ${p.window}?",
                                        "Stops everything running in this tab, on every Rex client.", "Close tab") {
                                        it.closeWindow(p.sessionId, p.windowId)
                                    }
                                }
                            }
                            // Slide the row back once the confirmation closes.
                            LaunchedEffect(confirm) {
                                if (confirm == null && swipe.currentValue != androidx.compose.material3.SwipeToDismissBoxValue.Settled) swipe.reset()
                            }
                            androidx.compose.material3.SwipeToDismissBox(
                                state = swipe, gesturesEnabled = drag == null,
                                backgroundContent = {
                                    when (swipe.dismissDirection) {
                                        androidx.compose.material3.SwipeToDismissBoxValue.EndToStart ->
                                            SwipeBackground(Sym.Close, "Close tab", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                                        androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd ->
                                            SwipeBackground(Sym.PushPin, if (isPinned) "Unpin" else "Pin to top", MaterialTheme.colorScheme.primaryContainer,
                                                MaterialTheme.colorScheme.onPrimaryContainer, atStart = true)
                                        else -> Unit
                                    }
                                },
                            ) {
                            GroupItem(
                                index = i, count = sPanes.size,
                                selected = p.blockId == selected,
                                onClick = { onOpen(p.sessionId, p.blockId) },
                                // Hold and drag to move the tab (the Mac's order too); hold and let go for the menu.
                                gestures = Modifier.holdToMove(p.blockId,
                                    onLift = {
                                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                        val h0 = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == p.blockId }?.size?.toFloat() ?: 200f
                                        drag = TabDrag(s.sessionId, p.blockId, i, 0f, h0)
                                    },
                                    onMove = { dy ->
                                        val d = drag ?: return@holdToMove
                                        // Where the lifted row's middle is now, among this session's visible rows.
                                        val infos = listState.layoutInfo.visibleItemsInfo
                                        val me = infos.firstOrNull { it.key == p.blockId }
                                        val mid = (me?.offset ?: 0) + d.height / 2 + d.dy + dy
                                        val target = sPanes.indices.lastOrNull { k ->
                                            val info = infos.firstOrNull { it.key == sPanes[k].blockId } ?: return@lastOrNull false
                                            mid >= info.offset
                                        } ?: 0
                                        drag = d.copy(dy = d.dy + dy, target = target)
                                    },
                                    onDrop = { moved ->
                                        val d = drag; drag = null
                                        if (!moved) { menuFor = "p:" + p.blockId; return@holdToMove }
                                        if (d == null || d.target == i) return@holdToMove
                                        // Move the tab before the target row's tab (dropping lower: after it).
                                        val targetWin = sPanes[d.target].windowId
                                        if (targetWin == p.windowId) return@holdToMove
                                        val order = wins.map { it.windowId }
                                        val before = if (d.target > i) order.getOrNull(order.indexOf(targetWin) + 1) else targetWin
                                        act("move it") { it.moveWindow(p.sessionId, p.windowId, before) }
                                    }),
                                leading = {
                                    if (p.blockId in helperOf) Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Sym.SubdirectoryArrowRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(Modifier.width(6.dp)); ProgramAvatar(prog, top)
                                    } else ProgramAvatar(prog, top)
                                },
                                headline = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (unread(p)) { UnreadDot(); Spacer(Modifier.width(8.dp)) }
                                        Text(p.window + if (p.multi) " · ${p.label}" else "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false))
                                        if (isPinned) { Spacer(Modifier.width(6.dp)); Icon(Sym.PushPin, "Pinned", Modifier.size(16.dp)) }
                                    }
                                },
                                supporting = {
                                    val line = top?.msg ?: l?.title?.ifBlank { null } ?: l?.pwd?.removePrefix("file://")?.substringAfter("/Users/")?.let { "~/" + it.substringAfter('/') }
                                    Column {
                                        helperLine(p)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1) }
                                        line?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                        // A program's own progress (OSC 9;4), such as a build or download.
                                        l?.progress?.let { pct ->
                                            val c = if (l.progressError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                            val m = Modifier.padding(top = 6.dp).fillMaxWidth()
                                            if (pct < 0) androidx.compose.material3.LinearProgressIndicator(m, color = c)
                                            else androidx.compose.material3.LinearProgressIndicator(progress = { pct / 100f }, modifier = m, color = c)
                                        }
                                    }
                                },
                                trailing = { StatusTag(top) },
                            )
                            }
                            DropdownMenu(expanded = menuFor == "p:" + p.blockId, onDismissRequest = { menuFor = null },
                                offset = androidx.compose.ui.unit.DpOffset(32.dp, 0.dp)) {
                                MenuItem("Rename tab", Sym.Edit) { menuFor = null; renaming = Rename(p.sessionId, p.windowId, p.window) }
                                if (p.multi) MenuItem("Rename pane", Sym.Edit) { menuFor = null; renaming = Rename(p.sessionId, p.windowId, p.label, p.blockId) }
                                MenuItem(if (isPinned) "Unpin" else "Pin to top", Sym.PushPin) { menuFor = null; app.settings.togglePin(p.blockId) }
                                // Read / unread, as in a mail app: for a pane that asked, finished or failed.
                                if (unread(p)) MenuItem("Mark as read", Sym.Check) {
                                    menuFor = null; app.settings.markSeen(p.blockId, live[p.blockId]?.top?.updatedAt)
                                } else if (live[p.blockId]?.top?.state in setOf("blocked", "done", "error")) MenuItem("Mark as unread", Sym.MarkUnread) {
                                    menuFor = null; app.settings.markUnseen(p.blockId)
                                }
                                MenuItem("Share output", Sym.Share) {
                                    act("share it") { sharePaneText(ctx, it, p.sessionId, p.blockId, p.window) }
                                }
                                MenuItem("Clear screen", Sym.ClearAll) {
                                    act("clear it") { it.clearPane(p.sessionId, p.blockId) }
                                }
                                HorizontalDivider()
                                MenuItem("Close tab", Sym.Close, danger = true) {
                                    menuFor = null
                                    confirm = Confirm("Close ${p.window}?",
                                        "Stops everything running in this tab, on every Rex client.", "Close tab") {
                                        it.closeWindow(p.sessionId, p.windowId)
                                    }
                                }
                                Text("Hold and drag a tab to move it", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            }
                            }
                        }
                    }
                }
                if (sessions.isEmpty() && conn is ConnState.Connected) {
                    item { Centered { Text("No sessions on $title.") } }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    creating?.let { target ->
        val session = sessions.firstOrNull { it.sessionId == target }?.label?.ifBlank { null }
        // Folders are listed by a terminal on the Mac: one in this session, or any for a new session.
        val lister = (if (target.isEmpty()) panes.firstOrNull() else panes.firstOrNull { it.sessionId == target } ?: panes.firstOrNull())
        val h = hub
        NewSheet(
            title = if (target.isEmpty()) "New session" else "New tab",
            hint = if (target.isEmpty()) "Session name" else "Tab name",
            detail = if (target.isEmpty()) "Starts a new session and shell on $title."
                else "Start a new shell in ${session ?: "this session"}.",
            busy = busy,
            browse = if (lister != null && h != null) { path -> h.listDirs(lister.sessionId, lister.blockId, path) } else null,
            onCreate = { name, cwd, run -> create(target, name, cwd, run) },
            onDismiss = { if (!busy) creating = null },
        )
    }

    renaming?.let { r ->
        NewDialog(
            title = when { r.blockId != null -> "Rename pane"; r.windowId != null -> "Rename tab"; else -> "Rename session" },
            hint = when { r.blockId != null -> "Pane name"; r.windowId != null -> "Tab name"; else -> "Session name" },
            detail = "Shows on every Rex client.",
            busy = busy, initial = r.current, confirm = "Rename", icon = Sym.Edit,
            onCreate = { rename(r, it) },
            onDismiss = { if (!busy) renaming = null },
        )
    }

    confirm?.let { c ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(c.title) },
            text = { Text(c.text) },
            confirmButton = {
                TextButton(onClick = { confirm = null; act(c.action.lowercase()) { c.run(it) } },
                    colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(c.action) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }

    reviewHostKey?.let { ch ->
        HostKeyConfirmDialog(
            challenge = ch,
            onTrust = {
                app.sshKeys.pinHostKey(ch.hostKeyId, ch.algorithm, ch.fingerprint)
                reviewHostKey = null
                hub?.control?.stop()
                hub?.control?.start()
            },
            onReject = { reviewHostKey = null },
        )
    }

    if (showHosts) HostSheet(onDismiss = { showHosts = false }, onAddServer = onAddServer)

    if (pickCurrentServerKey) {
        val curUrl = app.serverUrl
        if (curUrl != null && dev.jwise.rhubarb.ssh.SshEndpoint.isSsh(curUrl)) {
            SshKeySheet(
                onDismiss = { pickCurrentServerKey = false },
                forServerUrl = curUrl,
                forServerLabel = title,
                selectedKeyId = app.sshKeys.assignedKeyId(curUrl),
                onSelectKey = { keyId ->
                    app.attachSshKeyToServer(curUrl, keyId)
                    pickCurrentServerKey = false
                },
            )
        } else {
            pickCurrentServerKey = false
        }
    }

    if (searching) {
        val q = query.trim().lowercase()
        val results = if (q.isEmpty()) emptyList() else nested(panes.filter { p ->
            val l = live[p.blockId]
            listOfNotNull(p.session, p.window, p.label, l?.title, l?.pwd, l?.top?.msg, l?.top?.app, programOf(l).name)
                .any { it.lowercase().contains(q) }
        })
        fun close() { searching = false; query = "" }
        SearchBar(
            inputField = {
                SearchBarDefaults.InputField(
                    query = query, onQueryChange = { query = it }, onSearch = {},
                    expanded = true, onExpandedChange = { if (!it) close() },
                    placeholder = { Text("Search sessions and panes") },
                    leadingIcon = { IconButton(onClick = { close() }) { Icon(Sym.ArrowBack, "Close search") } },
                    trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Sym.Close, "Clear") } },
                )
            },
            expanded = true,
            onExpandedChange = { if (!it) close() },
        ) {
            LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)) {
                if (q.isNotEmpty() && results.isEmpty()) item { Centered { Text("No matches") } }
                itemsIndexed(results, key = { _, p -> "s" + p.blockId }) { i, p ->
                    val l = live[p.blockId]; val top = l?.top
                    GroupItem(
                        i, results.size,
                        onClick = { close(); onOpen(p.sessionId, p.blockId) },
                        leading = { ProgramAvatar(programOf(l), top) },
                        headline = { Text(p.window + if (p.multi) " · ${p.label}" else "") },
                        supporting = { Text(listOfNotNull(helperLine(p), p.session, top?.msg ?: l?.title?.ifBlank { null }).joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        trailing = { statusLabel(top)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = statusColor(top?.state)) } },
                    )
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NewDialog(
    title: String, hint: String, detail: String, busy: Boolean,
    onCreate: (String) -> Unit, onDismiss: () -> Unit,
    initial: String = "", confirm: String = "Create", icon: androidx.compose.ui.graphics.vector.ImageVector = Sym.Add,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(icon, null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(detail, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(128) }, singleLine = true, enabled = !busy,
                    label = { Text(hint) }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (!busy) onCreate(name) }),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onCreate(name) }, enabled = !busy) {
                if (busy) LoadingIndicator(Modifier.size(20.dp)) else Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

/** "now", "4m", "2h", "3d" since an RFC 3339 time. */
private fun ago(stamp: String?): String? = try {
    val d = java.time.Duration.between(java.time.Instant.parse(stamp ?: return null), java.time.Instant.now())
    when {
        d.toMinutes() < 1 -> "now"
        d.toHours() < 1 -> "${d.toMinutes()}m"
        d.toDays() < 1 -> "${d.toHours()}h"
        else -> "${d.toDays()}d"
    }
} catch (e: Exception) { null }

/** One agent on the board: what it's doing or needs, and how long ago that changed. */
@Composable
private fun BoardCard(
    p: Pane, l: dev.jwise.rhubarb.rex.BlockLive?, group: String,
    unread: Boolean, pinned: Boolean, helper: String?,
    prompt: dev.jwise.rhubarb.agent.MenuPrompt?, busy: Boolean,
    onOpen: () -> Unit, onClear: () -> Unit,
    onAnswer: (dev.jwise.rhubarb.agent.MenuPrompt, dev.jwise.rhubarb.agent.MenuOption) -> Unit,
) {
    val top = l?.top; val prog = programOf(l)
    val container = when (group) {
        "Needs you" -> MaterialTheme.colorScheme.tertiaryContainer
        "Failed" -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        shape = MaterialTheme.shapes.extraLarge,
        // A helper sits indented under its lead.
        modifier = Modifier.fillMaxWidth().padding(start = if (helper != null) 40.dp else 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        onClick = onOpen,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProgramAvatar(prog, top)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (unread) { UnreadDot(); Spacer(Modifier.width(6.dp)) }
                        Text("${prog.name} · ${statusLabel(top) ?: group}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (pinned) { Spacer(Modifier.width(6.dp)); Icon(Sym.PushPin, "Pinned", Modifier.size(14.dp)) }
                    }
                    Text(listOfNotNull(helper ?: "${p.session} › ${p.window}", ago(top?.updatedAt)).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val msg = top?.msg?.ifBlank { null } ?: top?.title?.ifBlank { null }
            if (prompt == null) msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = if (group == "Working") 2 else 4, overflow = TextOverflow.Ellipsis) }
            l?.progress?.let { pct ->
                if (pct < 0) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                else androidx.compose.material3.LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
            }
            if (prompt != null && prompt.answers.isNotEmpty()) {
                prompt.permissionSummary?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Text(prompt.question ?: "${prog.name} is asking", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                prompt.answers.forEach { o ->
                    // The card's own text colour, so the buttons read on any tonal container.
                    val onCard = androidx.compose.material3.contentColorFor(container)
                    androidx.compose.material3.OutlinedButton(
                        onClick = { onAnswer(prompt, o) }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = onCard),
                        border = androidx.compose.foundation.BorderStroke(1.dp, onCard.copy(alpha = 0.5f)),
                    ) {
                        val label = if (prompt.numbered) "${o.number}. ${o.label}" else o.label
                        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            if (group == "Finished" || group == "Failed") Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                androidx.compose.material3.TextButton(onClick = onClear) { Text("Clear") }
                androidx.compose.material3.TextButton(onClick = onOpen) { Text("Open") }
            }
        }
    }
}

/** What shows under a row while it's swiped: a coloured strip with an icon and label at the end. */
@Composable
internal fun SwipeBackground(
    icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
    bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color, atStart: Boolean = false,
) {
    Row(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 1.dp)
            .background(bg, MaterialTheme.shapes.large).padding(horizontal = 24.dp),
        horizontalArrangement = if (atStart) Arrangement.Start else Arrangement.End, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (atStart) { Icon(icon, null, tint = fg); Spacer(Modifier.width(8.dp)); Text(label, color = fg, style = MaterialTheme.typography.labelLarge) }
        else { Text(label, color = fg, style = MaterialTheme.typography.labelLarge); Spacer(Modifier.width(8.dp)); Icon(icon, null, tint = fg) }
    }
}

/** Changed since you last looked (Herdr-style unread mark). */
@Composable
private fun UnreadDot() {
    // Blue like a mail app's unread mark, readable on the board's tinted cards in both themes.
    val blue = if (isDark()) androidx.compose.ui.graphics.Color(0xFF7DB4FF) else androidx.compose.ui.graphics.Color(0xFF1A63E8)
    androidx.compose.foundation.layout.Box(Modifier.size(9.dp).background(blue, androidx.compose.foundation.shape.CircleShape)
        .then(androidx.compose.ui.Modifier.semantics { contentDescription = "Unread" }))
}

/**
 * Hold to lift a row, drag to move it, let go to drop it ([onDrop] with moved = true); hold and let
 * go without moving gives moved = false (the row's menu). Placed inside the row's click handling,
 * it consumes the gesture after the hold, so the release isn't also a tap and neither the list nor
 * the swipe-to-close box moves.
 */
private fun Modifier.holdToMove(key: Any, onLift: () -> Unit, onMove: (Float) -> Unit, onDrop: (moved: Boolean) -> Unit) =
    this.then(Modifier.pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            held.consume()
            onLift()
            var total = 0f
            var moved = false
            try {
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) { ch.consume(); break }
                    val dy = ch.positionChange().y
                    total += dy
                    if (kotlin.math.abs(total) > viewConfiguration.touchSlop) moved = true
                    ch.consume()
                    if (moved) onMove(dy)
                }
            } finally { onDrop(moved) }
        }
    })
