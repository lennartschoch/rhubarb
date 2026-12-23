package dev.jwise.rhubarb.ui

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.jwise.rhubarb.BuildConfig
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.TerminalColors
import dev.jwise.rhubarb.ThemeMode
import dev.jwise.rhubarb.service.DistributorInfo
import dev.jwise.rhubarb.service.UnifiedPushManager
import dev.jwise.rhubarb.service.WatchService
import dev.jwise.rhubarb.ssh.SshEndpoint
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onChangeServer: () -> Unit) {
    val app = RexApp.instance
    val st = app.settings
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val themeMode by st.themeMode.collectAsState()
    val dynamic by st.dynamicColor.collectAsState()
    val termColors by st.terminalColors.collectAsState()
    val deviceLabel by st.deviceLabel.collectAsState()
    val hostLabel by st.hostLabel.collectAsState()
    val notifyPrograms by st.notifyPrograms.collectAsState()
    val upEnabled by st.upEnabled.collectAsState()
    val upEndpoint by st.upEndpoint.collectAsState()
    val upError by st.upError.collectAsState()
    var pickDistributor by remember { mutableStateOf<List<DistributorInfo>?>(null) }
    var noDistributorDialog by remember { mutableStateOf(false) }
    var watch by remember { mutableStateOf(app.watchEnabled && !upEnabled) }
    var notifyDone by remember { mutableStateOf(app.notifyDone) }
    var editing by remember { mutableStateOf<String?>(null) } // "host" | "device"
    var showSshKeys by remember { mutableStateOf(false) }
    var editingHost by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pickingKeyForHost by remember { mutableStateOf<Pair<String, String>?>(null) }
    var addingServer by remember { mutableStateOf(false) }
    val sshKeys by app.sshKeys.keys.collectAsState()
    val sshDefaultKeyId by app.sshKeys.defaultKeyId.collectAsState()
    val sshServerKeyIds by app.sshKeys.serverKeyIds.collectAsState()
    val activeSshKey = remember(sshKeys, sshDefaultKeyId) { app.sshKeys.activeKey() }
    val currentServerKey = remember(sshKeys, sshDefaultKeyId, sshServerKeyIds, app.serverUrl) {
        app.serverUrl?.takeIf(SshEndpoint::isSsh)?.let { app.sshKeys.effectiveKey(it) }
    }
    var forgetting by remember { mutableStateOf<Pair<String, String>?>(null) }
    val hub by app.hub.collectAsState()
    var serverInfo by remember { mutableStateOf<Map<String, String>?>(null) }
    androidx.compose.runtime.LaunchedEffect(hub) {
        serverInfo = null
        serverInfo = runCatching { hub?.serverInfo() }.getOrNull().orEmpty()
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Sym.ArrowBack, "Back") } },
                scrollBehavior = scroll,
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            SectionHeader("Connection")
            GroupItem(0, 4, onClick = { editing = "host" },
                leading = { Icon(Sym.Computer, null) },
                headline = { Text("Host name") },
                supporting = { Text(hostLabel ?: app.defaultHostLabel()) })
            GroupItem(1, 4, onClick = onChangeServer,
                leading = { Icon(Sym.Link, null) },
                headline = { Text("Server") },
                supporting = { Text(app.serverUrl?.let(::displayAddress) ?: "Not set", maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
            GroupItem(2, 4, onClick = { showSshKeys = true },
                leading = { Icon(Sym.Key, null) },
                headline = { Text("SSH keys & host keys") },
                supporting = {
                    val curUrl = app.serverUrl
                    val detail = when {
                        curUrl != null && SshEndpoint.isSsh(curUrl) && currentServerKey != null -> {
                            val assigned = app.sshKeys.assignedKeyId(curUrl) != null
                            val scopeTag = if (assigned) "this server" else "default"
                            "${currentServerKey.label} ($scopeTag) · ${plural(sshKeys.size, "key")}"
                        }
                        activeSshKey != null -> "${plural(sshKeys.size, "key")} · default: ${activeSshKey.label}"
                        else -> "Generate Ed25519 or P-256 key"
                    }
                    Text(detail, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                })
            GroupItem(3, 4, onClick = { editing = "device" },
                leading = { Icon(Sym.Badge, null) },
                headline = { Text("Device name") },
                supporting = { Text(deviceLabel) })

            SectionHeader("Hosts")
            val hosts = rememberKnownHosts()
            hosts.forEachIndexed { i, (label, url) ->
                val current = isCurrentHost(url)
                val isSsh = SshEndpoint.isSsh(url)
                // Swipe a saved host left to forget it (asks first), like closing a tab on Home.
                val swipe = androidx.compose.material3.rememberSwipeToDismissBoxState()
                androidx.compose.runtime.LaunchedEffect(swipe.currentValue) {
                    if (swipe.currentValue == androidx.compose.material3.SwipeToDismissBoxValue.EndToStart) forgetting = label to url
                }
                // Slide the row back once the confirmation closes (Cancel, or it was forgotten).
                androidx.compose.runtime.LaunchedEffect(forgetting) {
                    if (forgetting == null && swipe.currentValue != androidx.compose.material3.SwipeToDismissBoxValue.Settled) swipe.reset()
                }
                androidx.compose.material3.SwipeToDismissBox(
                    state = swipe, enableDismissFromStartToEnd = false, gesturesEnabled = !current,
                    backgroundContent = {
                        if (swipe.dismissDirection != androidx.compose.material3.SwipeToDismissBoxValue.Settled)
                            SwipeBackground(Sym.DeleteForever, "Forget", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                    },
                ) {
                GroupItem(i, hosts.size + 1,
                    onClick = { if (!current) app.switchServer(url, label) },
                    // Hold a saved host (not the one in use) to forget it.
                    onLongClick = if (!current) ({ forgetting = label to url }) else null,
                    leading = {
                        if (current) Icon(Sym.CheckCircleFilled, "Connected", tint = MaterialTheme.colorScheme.primary)
                        else Icon(Sym.Dns, null)
                    },
                    headline = { Text(label, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                    supporting = {
                        Column {
                            Text(displayAddress(url), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            if (isSsh) {
                                ServerKeyChip(
                                    url = url,
                                    keys = sshKeys,
                                    defaultKeyId = sshDefaultKeyId,
                                    serverKeyIds = sshServerKeyIds,
                                    onClick = { pickingKeyForHost = label to url },
                                )
                            }
                        }
                    },
                    trailing = {
                        IconButton(onClick = { editingHost = label to url }) {
                            Icon(Sym.Edit, "Edit $label")
                        }
                    })
                }
            }
            GroupItem(
                hosts.size,
                hosts.size + 1,
                onClick = { addingServer = true },
                leading = { Icon(Sym.Add, null, tint = MaterialTheme.colorScheme.primary) },
                headline = { Text("Add server", color = MaterialTheme.colorScheme.primary) },
                supporting = { Text("Pair a server address with its SSH key") },
            )
            if (hosts.any { (_, u) -> !isCurrentHost(u) }) {
                Text("Swipe a host left to forget it", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 32.dp, top = 6.dp))
            }

            SectionHeader("Notifications")
            val notifCount = if (upEnabled && !upEndpoint.isNullOrBlank()) 6 else 5
            GroupItem(0, notifCount,
                leading = { Icon(Sym.NotificationsActive, null) },
                headline = { Text("UnifiedPush (ntfy)") },
                supporting = {
                    val detail = when {
                        upError != null -> upError!!
                        upEnabled && !upEndpoint.isNullOrBlank() -> "Active · disables background Rex socket to save battery"
                        upEnabled -> "Registering with UnifiedPush distributor…"
                        else -> "Receive alerts via ntfy app without keeping a socket open"
                    }
                    Text(detail, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
                trailing = {
                    Switch(upEnabled, onCheckedChange = { want ->
                        if (want) {
                            val dists = UnifiedPushManager.listDistributors(ctx)
                            when {
                                dists.isEmpty() -> noDistributorDialog = true
                                dists.size == 1 -> {
                                    watch = false
                                    UnifiedPushManager.enable(ctx, dists.first().packageName)
                                }
                                else -> pickDistributor = dists
                            }
                        } else {
                            UnifiedPushManager.disable(ctx)
                        }
                    })
                })
            if (upEnabled && !upEndpoint.isNullOrBlank()) {
                val ep = upEndpoint!!
                GroupItem(1, notifCount,
                    onClick = {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("UnifiedPush endpoint", ep))
                        android.widget.Toast.makeText(ctx, "Copied UnifiedPush endpoint", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    leading = { Icon(Sym.ContentCopy, null) },
                    headline = { Text("Push endpoint (tap to copy)") },
                    supporting = { Text(ep, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
            }
            val off = if (upEnabled && !upEndpoint.isNullOrBlank()) 2 else 1
            GroupItem(off, notifCount,
                leading = { Icon(Sym.Lan, null) },
                headline = { Text("Background (WatchService)") },
                supporting = {
                    Text(if (upEnabled) "Disabled while UnifiedPush is active (saves battery)"
                        else "Keep a persistent foreground Rex connection")
                },
                trailing = {
                    Switch(watch && !upEnabled, enabled = !upEnabled, onCheckedChange = {
                        watch = it; app.watchEnabled = it
                        if (it) WatchService.start(ctx) else WatchService.stop(ctx)
                    })
                })
            FlagItem(off + 1, notifCount, st.liveProgress, Sym.Timelapse, "Live progress", "While an agent works")
            GroupItem(off + 2, notifCount,
                leading = { Icon(Sym.DoneAll, null) },
                headline = { Text("Finished") },
                supporting = { Text("When an agent is done") },
                trailing = { Switch(notifyDone, onCheckedChange = { notifyDone = it; app.notifyDone = it }) })
            GroupItem(off + 3, notifCount,
                leading = { Icon(Sym.Sms, null) },
                headline = { Text("Program alerts") },
                supporting = { Text("Sent by terminal programs") },
                trailing = { Switch(notifyPrograms, onCheckedChange = { st.setNotifyPrograms(it) }) })

            SectionHeader("Appearance")
            val dynCount = if (Build.VERSION.SDK_INT >= 31) 3 else 2
            GroupItem(0, dynCount,
                leading = { Icon(Sym.DarkMode, null) },
                headline = { Text("Theme") },
                supporting = {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        ThemeMode.entries.forEachIndexed { i, m ->
                            SegmentedButton(
                                selected = themeMode == m, onClick = { st.setThemeMode(m) },
                                shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size),
                            ) { Text(m.name) }
                        }
                    }
                })
            if (Build.VERSION.SDK_INT >= 31) {
                GroupItem(1, dynCount,
                    leading = { Icon(Sym.Palette, null) },
                    headline = { Text("Dynamic color") },
                    supporting = { Text("Match your wallpaper") },
                    trailing = { Switch(dynamic, onCheckedChange = { st.setDynamicColor(it) }) })
            }
            GroupItem(dynCount - 1, dynCount,
                leading = { Icon(Sym.Terminal, null) },
                headline = { Text("Terminal colors") },
                supporting = {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        listOf(TerminalColors.App to "App", TerminalColors.Mac to "Mac").forEachIndexed { i, (v, label) ->
                            SegmentedButton(
                                selected = termColors == v, onClick = { st.setTerminalColors(v) },
                                shape = SegmentedButtonDefaults.itemShape(i, 2),
                            ) { Text(label) }
                        }
                    }
                })

            SectionHeader("Agents")
            FlagItem(0, 3, st.chatView, Sym.Chat, "Chat view", "Show Claude Code, Antigravity, and Pi as a conversation")
            FlagItem(1, 3, st.answerButtons, Sym.TouchApp, "Answer buttons", "Tap to answer prompts")
            FlagItem(2, 3, st.claudeBar, Sym.Tune, "Agent controls", "Mode, model and commands")

            SectionHeader("Terminal")
            val renderer by st.renderer.collectAsState()
            val fitToPhone by st.fitToPhone.collectAsState()
            FlagItem(0, 6, st.messageBox, Sym.Edit, "Message box", "Type with autocorrect")
            FlagItem(1, 6, st.tapToType, Sym.Keyboard, "Tap to type", "Tapping the terminal opens the keyboard")
            GroupItem(2, 6,
                leading = { Icon(Sym.PhoneAndroid, null) },
                headline = { Text("Fit to phone") },
                supporting = { Text("Resize panes while open") },
                trailing = { Switch(fitToPhone, onCheckedChange = { st.setFitToPhone(it) }) })
            FlagItem(3, 6, st.programClipboard, Sym.ContentCopy, "Clipboard", "Let programs copy to this phone")
            FlagItem(4, 6, st.bellVibrate, Sym.Vibration, "Bell", "Vibrate")
            GroupItem(5, 6,
                leading = { Icon(Sym.Code, null) },
                headline = { Text("Renderer") },
                supporting = {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        listOf(dev.jwise.rhubarb.Renderer.Ghostty to "Ghostty", dev.jwise.rhubarb.Renderer.Xterm to "xterm.js").forEachIndexed { i, (v, label) ->
                            SegmentedButton(selected = renderer == v, onClick = { st.setRenderer(v) },
                                shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
                        }
                    }
                })

            SectionHeader("Server")
            val info = serverInfo
            if (info == null) {
                GroupItem(0, 1, leading = { Icon(Sym.Info, null) }, headline = { Text("Loading…") })
            } else if (info.isEmpty()) {
                GroupItem(0, 1, leading = { Icon(Sym.Info, null) }, headline = { Text("Not connected") })
            } else {
                val rows = info.entries.toList()
                rows.forEachIndexed { i, (k, v) ->
                    GroupItem(i, rows.size,
                        headline = { Text(k) },
                        supporting = { Text(v, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                }
            }

            SectionHeader("About")
            GroupItem(0, 1,
                leading = { Icon(Sym.Info, null) },
                headline = { Text("Rhubarb ${BuildConfig.VERSION_NAME}") },
                supporting = { Text("Unofficial Android client for Rex") })
        }
    }

    if (showSshKeys) {
        SshKeySheet(onDismiss = { showSshKeys = false })
    }

    editingHost?.let { (label, url) ->
        AddServerSheet(
            title = "Edit server",
            initialUrl = url,
            initialLabel = label,
            editingUrl = url,
            onDismiss = { editingHost = null },
            onSaved = { editingHost = null },
        )
    }

    pickingKeyForHost?.let { (label, url) ->
        val currentAssigned = app.sshKeys.assignedKeyId(url)
        SshKeySheet(
            onDismiss = { pickingKeyForHost = null },
            forServerUrl = url,
            forServerLabel = label,
            selectedKeyId = currentAssigned,
            onSelectKey = { keyId ->
                app.attachSshKeyToServer(url, keyId)
                pickingKeyForHost = null
            },
        )
    }

    if (addingServer) {
        AddServerSheet(
            title = "Add server",
            initialUrl = "",
            onDismiss = { addingServer = false },
            onSaved = { addingServer = false },
        )
    }

    pickDistributor?.let { dists ->
        AlertDialog(
            onDismissRequest = { pickDistributor = null },
            title = { Text("Choose UnifiedPush distributor") },
            text = {
                Column {
                    dists.forEach { d ->
                        TextButton(
                            onClick = {
                                pickDistributor = null
                                watch = false
                                UnifiedPushManager.enable(ctx, d.packageName)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("${d.label} (${d.packageName})") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pickDistributor = null }) { Text("Cancel") } },
        )
    }

    if (noDistributorDialog) {
        AlertDialog(
            onDismissRequest = { noDistributorDialog = false },
            title = { Text("Install ntfy for UnifiedPush") },
            text = {
                Text("No UnifiedPush distributor is installed on this phone. Install the open-source ntfy app " +
                    "(from F-Droid or Google Play), sign in to your ntfy server (or ntfy.sh), then enable UnifiedPush here.")
            },
            confirmButton = { TextButton(onClick = { noDistributorDialog = false }) { Text("OK") } },
        )
    }

    forgetting?.let { (label, url) ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text("Forget $label?") },
            text = { Text("You can add it again later.") },
            confirmButton = { TextButton(onClick = { app.forgetServer(url); forgetting = null }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text("Cancel") } },
        )
    }

    editing?.let { which ->
        val isHost = which == "host"
        var text by remember(which) { mutableStateOf(if (isHost) hostLabel ?: app.defaultHostLabel() else deviceLabel) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (isHost) "Host name" else "Device name") },
            text = {
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                    supportingText = { Text(if (isHost) "Shown on Home" else "Shown to other Rex clients") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = text.isNotBlank(), onClick = {
                    if (isHost) { st.setHostLabel(text.trim()); app.serverUrl?.let { st.rememberHost(text.trim(), it) } }
                    else { st.setDeviceLabel(text.trim()); scope.launch { app.hub.value?.setLabel(text.trim()) } }
                    editing = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }
}

/** A settings row with a switch bound to a [dev.jwise.rhubarb.Settings.Flag]. */
@Composable
private fun FlagItem(index: Int, count: Int, flag: dev.jwise.rhubarb.Settings.Flag, icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, detail: String) {
    val on by flag.value.collectAsState()
    GroupItem(index, count, onClick = { flag.set(!on) },
        leading = { Icon(icon, null) },
        headline = { Text(title) },
        supporting = { Text(detail) },
        trailing = { Switch(on, onCheckedChange = { flag.set(it) }) })
}
