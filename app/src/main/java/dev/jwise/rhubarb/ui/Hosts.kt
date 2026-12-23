package dev.jwise.rhubarb.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.Settings
import dev.jwise.rhubarb.ssh.SshEndpoint
import dev.jwise.rhubarb.ssh.SshKeyMeta

/** The hosts this phone knows, with the connected one first. Reads the server's own list too. */
@Composable
fun rememberKnownHosts(): List<Pair<String, String>> {
    val app = RexApp.instance
    val hub by app.hub.collectAsState()
    val saved by app.settings.savedHosts.collectAsState()
    val label by app.settings.hostLabel.collectAsState()
    val hidden by app.settings.hiddenHosts.collectAsState()
    var fromServer by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    LaunchedEffect(hub) { fromServer = hub?.hosts() ?: emptyList() }
    return remember(saved, label, hidden, fromServer, app.serverUrl) { app.knownHosts(fromServer) }
}

fun isCurrentHost(url: String) = RexApp.instance.serverUrl?.let { Settings.hostKey(it) == Settings.hostKey(url) } == true

fun displayAddress(url: String) = url.substringAfter("://").trimEnd('/')

/**
 * Interactive chip showing which SSH key is paired with an `ssh://` server (dedicated key,
 * default fallback, or missing) so users can inspect or swap the server-key pair in one tap.
 */
@Composable
fun ServerKeyChip(
    url: String,
    keys: List<SshKeyMeta>,
    defaultKeyId: String?,
    serverKeyIds: Map<String, String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectedRow: Boolean = false,
) {
    val sk = SshEndpoint.serverKey(url) ?: return
    val assignedId = serverKeyIds[sk]
    val assigned = assignedId?.let { id -> keys.firstOrNull { it.id == id } }
    val fallback = keys.firstOrNull { it.id == defaultKeyId } ?: keys.firstOrNull()

    val (bg, fg, labelText) = when {
        assigned != null -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            assigned.label,
        )
        fallback != null -> Triple(
            if (onSelectedRow) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "${fallback.label} (default)",
        )
        else -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Attach SSH key",
        )
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bg,
        modifier = modifier.padding(top = 6.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(Sym.Key, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
            Text(
                labelText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Sym.ArrowDropDown, contentDescription = "Change SSH key", tint = fg, modifier = Modifier.size(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostSheet(onDismiss: () -> Unit, onAddServer: () -> Unit) {
    val app = RexApp.instance
    val hosts = rememberKnownHosts()
    val sshKeys by app.sshKeys.keys.collectAsState()
    val defaultKeyId by app.sshKeys.defaultKeyId.collectAsState()
    val serverKeyIds by app.sshKeys.serverKeyIds.collectAsState()

    var editingHost by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pickingKeyForHost by remember { mutableStateOf<Pair<String, String>?>(null) }
    var manageKeys by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Servers", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "Tap a server to switch, tap its key badge to pair an SSH key, or edit.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.size(8.dp))

            hosts.forEachIndexed { i, (label, url) ->
                val current = isCurrentHost(url)
                val isSsh = SshEndpoint.isSsh(url)
                GroupItem(
                    i, hosts.size,
                    selected = current,
                    onClick = { if (!current) app.switchServer(url, label); onDismiss() },
                    leading = {
                        if (current) Icon(Sym.CheckCircleFilled, "Connected", tint = MaterialTheme.colorScheme.primary)
                        else Icon(Sym.Computer, null)
                    },
                    headline = {
                        Text(
                            label,
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    supporting = {
                        Column {
                            Text(
                                displayAddress(url),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isSsh) {
                                ServerKeyChip(
                                    url = url,
                                    keys = sshKeys,
                                    defaultKeyId = defaultKeyId,
                                    serverKeyIds = serverKeyIds,
                                    onSelectedRow = current,
                                    onClick = { pickingKeyForHost = label to url },
                                )
                            }
                        }
                    },
                    trailing = {
                        IconButton(onClick = { editingHost = label to url }) {
                            Icon(Sym.Edit, "Edit $label")
                        }
                    },
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = { manageKeys = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Sym.Key, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (sshKeys.isEmpty()) "SSH keys" else "SSH keys (${sshKeys.size})")
                }
                FilledTonalButton(
                    onClick = { onDismiss(); onAddServer() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Sym.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add server")
                }
            }
        }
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

    if (manageKeys) {
        SshKeySheet(onDismiss = { manageKeys = false })
    }
}
