package dev.jwise.rhubarb.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.rex.ConnState
import dev.jwise.rhubarb.rex.RexControl
import dev.jwise.rhubarb.ssh.SshEndpoint
import dev.jwise.rhubarb.ssh.SshHostKeyChallenge
import dev.jwise.rhubarb.ssh.SshKeyKind
import dev.jwise.rhubarb.ssh.SshTunnelPool
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * First run: a welcome with what Rhubarb does and the three steps to get going, then the server
 * form in a sheet ("Connect your Mac") or the camera straight away ("Scan pairing code").
 */
@Composable
fun ServerScreen(onSaved: () -> Unit) {
    var sheet by remember { mutableStateOf<Boolean?>(null) } // null: closed; true: scan first
    // Short phones get a smaller icon and heading, so all three steps fit above the buttons.
    val compact = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 800
    Scaffold { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 28.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(if (compact) 16.dp else 32.dp))
                AppIcon(Modifier.size(if (compact) 64.dp else 80.dp))
                Spacer(Modifier.height(if (compact) 18.dp else 24.dp))
                Text("Rex terminals\non the go.", style = if (compact) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                Text("Reach your Rex terminals on the go: new sessions, agent updates, and more.",
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(if (compact) 20.dp else 28.dp))
                Step(1, "Run Rex.", "Download and start Rex Server from Superlogical.")
                Step(2, "Connect this device.", "Connect via SSH (ssh://user@host:port), Tailscale, or local IP.")
                Step(3, "Add your server.", "Scan the Rex QR code or enter the URL manually.")
                Spacer(Modifier.height(24.dp))
            }
            Button(onClick = { sheet = false }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(56.dp)) {
                Text("Connect your Mac", style = MaterialTheme.typography.titleMedium)
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp), horizontalArrangement = Arrangement.Center) {
                TextButton(onClick = { sheet = true }) {
                    Icon(Sym.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Scan pairing code", style = MaterialTheme.typography.titleSmall)
                }
                TextButton(onClick = {
                    // A pretend Mac inside the app: look around before setting anything up.
                    val app = RexApp.instance
                    app.settings.setHostLabel("Demo Mac")
                    app.serverUrl = dev.jwise.rhubarb.rex.Demo.URL
                    onSaved()
                }) { Text("Try the demo", style = MaterialTheme.typography.titleSmall) }
            }
        }
    }
    sheet?.let { scanFirst ->
        AddServerSheet("Connect your Mac", "", onDismiss = { sheet = null }, onSaved = { sheet = null; onSaved() }, scanFirst = scanFirst)
    }
}

/** The launcher icon (its colour and foreground layer, cropped to the visible part) as a rounded square. */
@Composable
private fun AppIcon(modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(24.dp)).background(androidx.compose.ui.res.colorResource(dev.jwise.rhubarb.R.color.ic_launcher_background))) {
        Image(painterResource(dev.jwise.rhubarb.R.mipmap.ic_launcher_foreground), null, Modifier.fillMaxSize().scale(1.5f), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun Step(n: Int, title: String, detail: String) {
    Row(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Text("$n", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.padding(top = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            // `backticks` mark a command, set in monospace.
            val text = androidx.compose.ui.text.buildAnnotatedString {
                detail.split('`').forEachIndexed { i, part ->
                    if (i % 2 == 1) pushStyle(androidx.compose.ui.text.SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface))
                    append(part)
                    if (i % 2 == 1) pop()
                }
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/** Add a server (or edit an existing one) from a sheet over Home, HostSheet, or Settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddServerSheet(
    title: String,
    initialUrl: String,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    scanFirst: Boolean = false,
    initialLabel: String = "",
    editingUrl: String? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 16.dp))
            ServerForm(
                initialUrl = initialUrl,
                initialLabel = initialLabel,
                editingUrl = editingUrl,
                onSaved = onSaved,
                scanFirst = scanFirst,
            )
        }
    }
}

/** An address that would connect without encryption (http/ws to anything but a Tailscale name, which WireGuard encrypts). */
private fun unencrypted(url: String): Boolean {
    val u = url.trim().lowercase()
    if (u.startsWith("ssh://")) return false
    val plain = u.startsWith("http://") || u.startsWith("ws://")
    return plain && !u.substringAfter("://").substringBefore('/').substringBefore(':').endsWith(".ts.net")
}

/**
 * Address (with a QR button in the field), optional name, per-server SSH key picker (when `ssh://`),
 * and Connect / Save actions. Tests SSH connections in an isolated tunnel with the exact selected key.
 */
@Composable
private fun ServerForm(
    initialUrl: String,
    initialLabel: String = "",
    editingUrl: String? = null,
    onSaved: () -> Unit,
    scanFirst: Boolean = false,
) {
    val app = RexApp.instance
    val ctx = LocalContext.current
    val isEditing = editingUrl != null
    var url by remember(editingUrl, initialUrl) { mutableStateOf(initialUrl) }
    var name by remember(editingUrl, initialLabel) { mutableStateOf(initialLabel) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hostKeyChallenge by remember { mutableStateOf<SshHostKeyChallenge?>(null) }
    var manageKeys by remember { mutableStateOf(false) }
    var creatingKind by remember { mutableStateOf<SshKeyKind?>(null) }
    var importingKey by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }

    val sshKeys by app.sshKeys.keys.collectAsState()
    val defaultKeyId by app.sshKeys.defaultKeyId.collectAsState()
    val pinnedHosts by app.sshKeys.pinnedHosts.collectAsState()

    // Explicit per-server key ID, or null to follow the global default fallback.
    var selectedKeyId by remember(editingUrl, initialUrl) {
        mutableStateOf(
            if (editingUrl != null) {
                app.sshKeys.assignedKeyId(editingUrl)
            } else {
                app.sshKeys.activeKey()?.id
            },
        )
    }

    // If the currently selected key gets deleted while this sheet is open, fall back cleanly.
    LaunchedEffect(sshKeys) {
        if (selectedKeyId != null && sshKeys.none { it.id == selectedKeyId }) {
            selectedKeyId = null
        }
    }

    val defaultKey = remember(sshKeys, defaultKeyId) { app.sshKeys.activeKey() }
    val selectedKey = remember(sshKeys, selectedKeyId) { selectedKeyId?.let { id -> sshKeys.firstOrNull { it.id == id } } }
    val effectiveKey = selectedKey ?: defaultKey
    val isSsh = SshEndpoint.isSsh(url)
    val parsedSsh = remember(url) { SshEndpoint.parse(url) }
    val pinnedHost = remember(parsedSsh, pinnedHosts) { parsedSsh?.let { pinnedHosts[it.hostKeyId.lowercase()] } }
    val serverHint = name.trim().ifBlank { null } ?: parsedSsh?.host?.substringBefore('.')
    val scope = rememberCoroutineScope()

    fun validateUrl(): Boolean {
        if (url.isBlank()) {
            error = "Enter a server address."
            return false
        }
        if (SshEndpoint.isSsh(url)) {
            val ep = SshEndpoint.parse(url)
            if (ep == null || ep.user.isBlank()) {
                error = "Use ssh://user@host[:port], e.g. ssh://agent@rex.example.com:2297"
                return false
            }
        }
        return true
    }

    fun saveOnly() {
        if (busy || !validateUrl()) return
        val normalized = RexControl.normalizeBase(url)
        val keyToPersist = if (isSsh) selectedKey?.id else null
        if (editingUrl != null) {
            app.saveEditedServer(
                oldUrl = editingUrl,
                newUrl = normalized,
                newLabel = name,
                sshKeyId = keyToPersist,
                switchToServer = false,
            )
        } else {
            app.saveServer(normalized, name, keyToPersist)
        }
        onSaved()
    }

    fun connectAndSave() {
        if (busy || !validateUrl()) return
        val keyToTest = if (isSsh) effectiveKey?.id else null
        if (isSsh && keyToTest == null) {
            error = "Add or generate an SSH key for this server first."
            manageKeys = true
            return
        }
        busy = true; error = null
        scope.launch {
            val normalized = RexControl.normalizeBase(url)
            val testTunnel = if (SshEndpoint.isSsh(normalized)) {
                SshTunnelPool.createIsolated(normalized, app.sshKeys.authProvider(overrideKeyId = keyToTest))
            } else {
                null
            }
            val c = RexControl(normalized, app.scope, "Rhubarb (setup)", isolatedSshTunnel = testTunnel)
            c.start()
            val st = withTimeoutOrNull(15_000) { c.state.first { it is ConnState.Connected || it is ConnState.Failed } }
            // Keep the authenticated isolated SSH tunnel warm when setup succeeds so RexHub reuses the same session!
            c.stop(closeSshTunnel = st !is ConnState.Connected)
            when (st) {
                is ConnState.Connected -> {
                    val keyToPersist = if (SshEndpoint.isSsh(normalized)) selectedKey?.id else null
                    if (editingUrl != null) {
                        app.saveEditedServer(
                            oldUrl = editingUrl,
                            newUrl = normalized,
                            newLabel = name,
                            sshKeyId = keyToPersist,
                            warmSshTunnel = testTunnel,
                            switchToServer = true,
                        )
                    } else {
                        app.activateServer(
                            url = normalized,
                            label = name.trim().ifBlank { null },
                            sshKeyId = keyToPersist,
                            applySshKey = SshEndpoint.isSsh(normalized),
                            warmSshTunnel = testTunnel,
                        )
                    }
                    busy = false
                    onSaved()
                    return@launch
                }
                is ConnState.Failed -> {
                    if (st.hostKeyChallenge != null) {
                        hostKeyChallenge = st.hostKeyChallenge
                    } else {
                        error = "Couldn't connect: ${st.reason}"
                    }
                }
                else -> error = if (SshEndpoint.isSsh(url)) {
                    "Timed out connecting over SSH. Check host, port, and firewall."
                } else {
                    "Timed out. Is Tailscale on and connected on this phone?"
                }
            }
            busy = false
        }
    }

    // Rex's own pairing code (`rex server tailscale pair`) is just the server's address.
    val scan = rememberLauncherForActivityResult(ScanContract()) { r ->
        r.contents?.trim()?.takeIf { it.isNotEmpty() }?.let { url = it; connectAndSave() }
    }

    fun startScan() = scan.launch(ScanOptions()
        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        .setPrompt("Scan the code from \"rex server tailscale pair\" on your Mac")
        .setBeepEnabled(false)
        .setOrientationLocked(false))
    LaunchedEffect(Unit) { if (scanFirst) startScan() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = url, onValueChange = { url = it; error = null },
            label = { Text("Address") },
            placeholder = { Text("ssh://agent@rex.example.com:2297") },
            trailingIcon = {
                IconButton(enabled = !busy, onClick = { startScan() }) { Icon(Sym.QrCodeScanner, "Scan QR code") }
            },
            supportingText = {
                Text(error ?: if (unencrypted(url)) "Not encrypted: others on this network could see what you type and read."
                    else "ssh://user@host[:port], tailnet name, or https:// address.")
            },
            isError = error != null,
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = name, onValueChange = { name = it },
            label = { Text("Name (optional)") },
            placeholder = { Text(parsedSsh?.host?.substringBefore('.') ?: "My Server") },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (isEditing) saveOnly() else connectAndSave() }),
            modifier = Modifier.fillMaxWidth(),
        )

        if (isSsh) {
            Surface(
                color = if (effectiveKey == null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Sym.Key,
                            contentDescription = null,
                            tint = if (effectiveKey == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "SSH key for this server",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(enabled = !busy, onClick = { manageKeys = true }) {
                            Text("Manage")
                        }
                    }

                    if (effectiveKey != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        effectiveKey.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = if (selectedKey != null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                                    ) {
                                        Text(
                                            if (selectedKey != null) "Dedicated" else "Default",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selectedKey != null) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    "${effectiveKey.algorithm} · ${effectiveKey.fingerprint}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                enabled = !busy,
                                onClick = { copySshText(ctx, "public key", effectiveKey.publicKeyOpenSsh) },
                            ) {
                                Icon(Sym.ContentCopy, "Copy public key")
                            }
                        }

                        // One-tap chips to pair this server with any saved key, global default, or a new key.
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            sshKeys.forEach { k ->
                                FilterChip(
                                    selected = selectedKeyId == k.id,
                                    enabled = !busy,
                                    onClick = { selectedKeyId = k.id; error = null },
                                    label = { Text(k.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = if (selectedKeyId == k.id) {
                                        { Icon(Sym.Check, null, Modifier.size(16.dp)) }
                                    } else {
                                        null
                                    },
                                )
                            }
                            FilterChip(
                                selected = selectedKeyId == null,
                                enabled = !busy,
                                onClick = { selectedKeyId = null; error = null },
                                label = { Text("Default") },
                                leadingIcon = if (selectedKeyId == null) {
                                    { Icon(Sym.Check, null, Modifier.size(16.dp)) }
                                } else {
                                    null
                                },
                            )
                            AssistChip(
                                enabled = !busy,
                                onClick = { creatingKind = SshKeyKind.PEM_ENCRYPTED },
                                label = { Text("New key") },
                                leadingIcon = { Icon(Sym.Add, null, Modifier.size(16.dp)) },
                            )
                            AssistChip(
                                enabled = !busy,
                                onClick = { importingKey = true },
                                label = { Text("Import") },
                                leadingIcon = { Icon(Sym.Key, null, Modifier.size(16.dp)) },
                            )
                        }
                    } else {
                        Text(
                            "Generate a key for this server or import an OpenSSH private key.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                enabled = !busy,
                                onClick = { creatingKind = SshKeyKind.PEM_ENCRYPTED },
                                modifier = Modifier.weight(1f),
                            ) { Text("New Ed25519") }
                            FilledTonalButton(
                                enabled = !busy,
                                onClick = { creatingKind = SshKeyKind.ANDROID_KEYSTORE_P256 },
                                modifier = Modifier.weight(1f),
                            ) { Text("New P-256") }
                        }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = { importingKey = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Import OpenSSH Private Key") }
                    }
                }
            }
        }

        if (isEditing && pinnedHost != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Sym.Shield, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Pinned host key (${pinnedHost.algorithm})", style = MaterialTheme.typography.labelMedium)
                        Text(
                            pinnedHost.fingerprint,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(enabled = !busy, onClick = { app.sshKeys.forgetHostKey(pinnedHost.hostKeyId) }) {
                        Text("Forget")
                    }
                }
            }
        }

        if (isEditing) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    enabled = url.isNotBlank() && !busy,
                    onClick = { connectAndSave() },
                    modifier = Modifier.weight(1f),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text("Test & Connect")
                }
                Button(
                    enabled = url.isNotBlank() && !busy,
                    onClick = { saveOnly() },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }
            }
            if (!isCurrentHost(editingUrl)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(
                        enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { confirmForget = true },
                    ) {
                        Icon(Sym.DeleteForever, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Forget server")
                    }
                }
            }
        } else {
            Button(
                enabled = url.isNotBlank() && !busy,
                onClick = { connectAndSave() },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text("Connect")
            }
            if (app.serverUrl != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(
                        enabled = url.isNotBlank() && !busy,
                        onClick = { saveOnly() },
                    ) { Text("Save without connecting") }
                }
            }
        }
    }

    hostKeyChallenge?.let { ch ->
        HostKeyConfirmDialog(
            challenge = ch,
            onTrust = {
                app.sshKeys.pinHostKey(ch.hostKeyId, ch.algorithm, ch.fingerprint)
                hostKeyChallenge = null
                connectAndSave()
            },
            onReject = {
                hostKeyChallenge = null
                error = "Host key rejected."
            },
        )
    }

    if (manageKeys) {
        SshKeySheet(
            onDismiss = { manageKeys = false },
            forServerUrl = url.takeIf { it.isNotBlank() },
            forServerLabel = name.trim().ifBlank { parsedSsh?.host?.substringBefore('.') },
            selectedKeyId = selectedKeyId,
            onSelectKey = { picked ->
                selectedKeyId = picked
                error = null
                manageKeys = false
            },
        )
    }

    creatingKind?.let { kind ->
        val suffix = if (kind == SshKeyKind.ANDROID_KEYSTORE_P256) "p256" else "ed25519"
        val suggested = suggestedSshKeyLabel(serverHint, suffix, sshKeys.map { it.label }.toSet())
        CreateSshKeyDialog(
            kind = kind,
            initialLabel = suggested,
            onDismiss = { creatingKind = null },
            onCreated = { meta ->
                creatingKind = null
                selectedKeyId = meta.id
                error = null
                copySshText(ctx, "public key", meta.publicKeyOpenSsh)
            },
        )
    }

    if (importingKey) {
        val suggested = serverHint?.let { suggestedSshKeyLabel(it, "key", sshKeys.map { k -> k.label }.toSet()) }.orEmpty()
        ImportSshKeyDialog(
            initialLabel = suggested,
            onDismiss = { importingKey = false },
            onImported = { meta ->
                importingKey = false
                selectedKeyId = meta.id
                error = null
                Toast.makeText(ctx, "Imported ${meta.label}", Toast.LENGTH_SHORT).show()
            },
        )
    }

    if (confirmForget && editingUrl != null) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget ${name.ifBlank { displayAddress(editingUrl) }}?") },
            text = { Text("Removes this server and its SSH key pairing. You can add it again later.") },
            confirmButton = {
                TextButton(
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        confirmForget = false
                        app.forgetServer(editingUrl)
                        onSaved()
                    },
                ) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}
