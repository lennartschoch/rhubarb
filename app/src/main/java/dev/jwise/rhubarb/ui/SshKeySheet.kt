package dev.jwise.rhubarb.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jwise.rhubarb.RexApp
import dev.jwise.rhubarb.ssh.SshEndpoint
import dev.jwise.rhubarb.ssh.SshHostKeyChallenge
import dev.jwise.rhubarb.ssh.SshKeyKind
import dev.jwise.rhubarb.ssh.SshKeyMeta

internal fun copySshText(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "Copied $label", Toast.LENGTH_SHORT).show()
}

internal fun suggestedSshKeyLabel(
    serverHint: String?,
    algSuffix: String,
    existingLabels: Set<String>,
): String {
    val slug = serverHint?.trim()
        ?.lowercase()
        ?.replace(Regex("[^a-z0-9._-]+"), "-")
        ?.trim('-')
        ?.take(24)
        ?.ifEmpty { null }
        ?: "rhubarb"
    val base = "$slug-$algSuffix"
    val lower = existingLabels.map { it.lowercase() }.toSet()
    if (base.lowercase() !in lower) return base
    var n = 2
    while ("$base-$n".lowercase() in lower) n++
    return "$base-$n"
}

/**
 * Fail-closed SHA-256 host key confirmation dialog. Shown on first SSH connect or if a server's
 * pinned host key changes (with a prominent warning).
 */
@Composable
fun HostKeyConfirmDialog(
    challenge: SshHostKeyChallenge,
    onTrust: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onReject,
        icon = {
            Icon(
                if (challenge.changed) Sym.ErrorOutline else Sym.Info,
                contentDescription = null,
                tint = if (challenge.changed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                if (challenge.changed) "SSH Host Key Changed!" else "Verify SSH Host Key",
                color = if (challenge.changed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (challenge.changed) {
                        "The host key for ${challenge.hostKeyId} no longer matches the pinned fingerprint. " +
                            "Only trust this key if you intentionally rotated keys or reinstalled the server."
                    } else {
                        "Confirm that this SHA-256 fingerprint matches ${challenge.hostKeyId} (compare with ssh-keygen -lf):"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Surface(
                    color = if (challenge.changed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(challenge.algorithm, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        Text(challenge.fingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        if (challenge.changed && challenge.expectedFingerprint != null) {
                            Spacer(Modifier.height(4.dp))
                            Text("Previously pinned:", style = MaterialTheme.typography.labelSmall)
                            Text(challenge.expectedFingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onTrust,
                colors = if (challenge.changed) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (challenge.changed) "Accept New Key" else "Trust & Pin")
            }
        },
        dismissButton = {
            TextButton(onClick = onReject) { Text("Cancel") }
        },
    )
}

/**
 * Bottom sheet to manage SSH keys (generate, import, rename/edit, delete, attach to servers,
 * view pinned host keys) OR pick/attach a key for a specific server when [onSelectKey] is set.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SshKeySheet(
    onDismiss: () -> Unit,
    forServerUrl: String? = null,
    forServerLabel: String? = null,
    selectedKeyId: String? = null,
    onSelectKey: ((String?) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val app = RexApp.instance
    val store = app.sshKeys
    val keys by store.keys.collectAsState()
    val defaultId by store.defaultKeyId.collectAsState()
    val serverKeyIds by store.serverKeyIds.collectAsState()
    val pinned by store.pinnedHosts.collectAsState()
    val knownHosts = rememberKnownHosts()

    val pickerMode = onSelectKey != null
    val sshHosts = remember(knownHosts) { knownHosts.filter { (_, url) -> SshEndpoint.isSsh(url) } }
    val labelByServerKey = remember(sshHosts) {
        sshHosts.mapNotNull { (label, url) -> SshEndpoint.serverKey(url)?.let { it to label } }.toMap()
    }
    val effectiveDefaultId = remember(keys, defaultId) {
        keys.firstOrNull { it.id == defaultId }?.id ?: keys.firstOrNull()?.id
    }
    val defaultKey = remember(keys, effectiveDefaultId) { keys.firstOrNull { it.id == effectiveDefaultId } }

    var creatingKind by remember { mutableStateOf<SshKeyKind?>(null) }
    var importing by remember { mutableStateOf(false) }
    var editingKey by remember { mutableStateOf<SshKeyMeta?>(null) }
    var attachingKey by remember { mutableStateOf<SshKeyMeta?>(null) }
    var deletingKey by remember { mutableStateOf<SshKeyMeta?>(null) }

    val serverTitle = forServerLabel?.trim()?.ifBlank { null }
        ?: forServerUrl?.let(::displayAddress)
    val serverNameHint = forServerLabel?.trim()?.ifBlank { null }
        ?: forServerUrl?.let { SshEndpoint.parse(it)?.host?.substringBefore('.') }

    fun attachedLabelsFor(keyId: String): List<String> =
        serverKeyIds.entries
            .filter { it.value == keyId }
            .map { (sk, _) -> labelByServerKey[sk] ?: displayAddress(sk) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (pickerMode && serverTitle != null) "SSH key for $serverTitle" else "SSH Keys",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                if (pickerMode) {
                    val addr = forServerUrl?.let(::displayAddress)?.let { "$it · " }.orEmpty()
                    "${addr}Choose an existing key or create one dedicated to this server. Other servers keep their own keys."
                } else {
                    "Each SSH server can have its own key or fall back to the default key. Copy any key's public line into your server's authorized_keys."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { creatingKind = SshKeyKind.PEM_ENCRYPTED },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Sym.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New Ed25519")
                }

                FilledTonalButton(
                    onClick = { creatingKind = SshKeyKind.ANDROID_KEYSTORE_P256 },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Sym.Shield, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New P-256")
                }
            }

            OutlinedButton(onClick = { importing = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Sym.Key, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Import OpenSSH Private Key")
            }

            if (keys.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "No SSH keys yet. Generate an Ed25519 / hardware P-256 key or import an OpenSSH private key above.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else {
                if (pickerMode) {
                    val useDefaultSelected = selectedKeyId == null
                    Surface(
                        onClick = { onSelectKey(null) },
                        color = if (useDefaultSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (useDefaultSelected) Sym.CheckCircleFilled else Sym.CheckCircle,
                                contentDescription = if (useDefaultSelected) "Selected" else "Use default key",
                                tint = if (useDefaultSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Use default key", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    defaultKey?.let { "Currently ${it.label} (${it.algorithm})" } ?: "Follows global default key",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                keys.forEach { k ->
                    val isDefault = k.id == effectiveDefaultId
                    val isSelectedForServer = pickerMode && selectedKeyId == k.id
                    val attached = attachedLabelsFor(k.id)
                    SshKeyCard(
                        key = k,
                        pickerMode = pickerMode,
                        selected = isSelectedForServer,
                        isDefault = isDefault,
                        attachedServers = attached,
                        canAttachServers = !pickerMode && sshHosts.isNotEmpty(),
                        onSelect = { onSelectKey?.invoke(k.id) },
                        onCopyPublic = { copySshText(ctx, "public key", k.publicKeyOpenSsh) },
                        onAttachServers = { attachingKey = k },
                        onEdit = { editingKey = k },
                        onDelete = { deletingKey = k },
                    )
                }
            }

            if (pinned.isNotEmpty() && !pickerMode) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Text("Pinned Host Keys", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                pinned.values.forEach { p ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(p.hostKeyId, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${p.algorithm} · ${p.fingerprint}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { store.forgetHostKey(p.hostKeyId) }) {
                                Icon(Sym.DeleteForever, "Forget host key")
                            }
                        }
                    }
                }
            }
        }
    }

    creatingKind?.let { kind ->
        val algSuffix = if (kind == SshKeyKind.ANDROID_KEYSTORE_P256) "p256" else "ed25519"
        val suggested = suggestedSshKeyLabel(serverNameHint, algSuffix, keys.map { it.label }.toSet())
        CreateSshKeyDialog(
            kind = kind,
            initialLabel = suggested,
            onDismiss = { creatingKind = null },
            onCreated = { meta ->
                creatingKind = null
                copySshText(ctx, "public key", meta.publicKeyOpenSsh)
                if (pickerMode) {
                    onSelectKey(meta.id)
                }
            },
        )
    }

    if (importing) {
        val suggested = serverNameHint?.let { suggestedSshKeyLabel(it, "key", keys.map { k -> k.label }.toSet()) }.orEmpty()
        ImportSshKeyDialog(
            initialLabel = suggested,
            onDismiss = { importing = false },
            onImported = { meta ->
                importing = false
                Toast.makeText(ctx, "Imported ${meta.label}", Toast.LENGTH_SHORT).show()
                if (pickerMode) {
                    onSelectKey(meta.id)
                }
            },
        )
    }

    editingKey?.let { key ->
        EditSshKeyDialog(
            key = key,
            isDefault = key.id == effectiveDefaultId,
            onDismiss = { editingKey = null },
            onSave = { newLabel, makeDefault ->
                if (newLabel != key.label) store.renameKey(key.id, newLabel)
                if (makeDefault && key.id != effectiveDefaultId) app.setDefaultSshKey(key.id)
                editingKey = null
            },
            onCopyPublic = { copySshText(ctx, "public key", key.publicKeyOpenSsh) },
        )
    }

    attachingKey?.let { key ->
        AttachServersToKeyDialog(
            key = key,
            sshHosts = sshHosts,
            serverKeyIds = serverKeyIds,
            onDismiss = { attachingKey = null },
            onToggleServer = { url, attach ->
                app.attachSshKeyToServer(url, if (attach) key.id else null)
            },
        )
    }

    deletingKey?.let { key ->
        val attached = attachedLabelsFor(key.id)
        AlertDialog(
            onDismissRequest = { deletingKey = null },
            icon = { Icon(Sym.DeleteForever, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Delete ${key.label}?") },
            text = {
                val impact = if (attached.isNotEmpty()) {
                    "Currently attached to: ${attached.joinToString(", ")}. Those servers will fall back to the default key.\n\n"
                } else {
                    ""
                }
                Text("${impact}The private key will be permanently removed from this phone.")
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        app.deleteSshKey(key.id)
                        if (pickerMode && selectedKeyId == key.id) {
                            onSelectKey(null)
                        }
                        deletingKey = null
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deletingKey = null }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SshKeyCard(
    key: SshKeyMeta,
    pickerMode: Boolean,
    selected: Boolean,
    isDefault: Boolean,
    attachedServers: List<String>,
    canAttachServers: Boolean,
    onSelect: () -> Unit,
    onCopyPublic: () -> Unit,
    onAttachServers: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
    Surface(
        onClick = if (pickerMode) onSelect else onEdit,
        color = bg,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when {
                        pickerMode && selected -> Sym.CheckCircleFilled
                        pickerMode -> Sym.CheckCircle
                        else -> Sym.Key
                    },
                    contentDescription = if (selected) "Selected key" else null,
                    tint = if (selected || (!pickerMode && isDefault)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            key.label,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isDefault) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    "Default",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    val badge = if (key.kind == SshKeyKind.ANDROID_KEYSTORE_P256) "Hardware P-256" else "Encrypted"
                    Text(
                        "$badge · ${key.algorithm}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        key.fingerprint,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (attachedServers.isNotEmpty()) {
                        Text(
                            "Servers: ${attachedServers.joinToString(", ")}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else if (!pickerMode) {
                        Text(
                            if (isDefault) "Fallback for servers without a dedicated key" else "Not attached to any server",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (pickerMode) {
                    IconButton(onClick = onCopyPublic) { Icon(Sym.ContentCopy, "Copy public key") }
                    IconButton(onClick = onEdit) { Icon(Sym.Edit, "Edit key") }
                    IconButton(onClick = onDelete) { Icon(Sym.DeleteForever, "Delete key") }
                }
            }

            if (!pickerMode) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(onClick = onCopyPublic) {
                        Icon(Sym.ContentCopy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Copy pubkey")
                    }
                    if (canAttachServers) {
                        TextButton(onClick = onAttachServers) {
                            Icon(Sym.Dns, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Attach servers")
                        }
                    }
                    TextButton(onClick = onEdit) {
                        Icon(Sym.Edit, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Edit")
                    }
                    TextButton(
                        onClick = onDelete,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Sym.DeleteForever, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Delete")
                    }
                }
            }
        }
    }
}

@Composable
internal fun CreateSshKeyDialog(
    kind: SshKeyKind,
    initialLabel: String,
    onDismiss: () -> Unit,
    onCreated: (SshKeyMeta) -> Unit,
) {
    val store = RexApp.instance.sshKeys
    var label by remember(initialLabel) { mutableStateOf(initialLabel) }
    var error by remember { mutableStateOf<String?>(null) }
    val isP256 = kind == SshKeyKind.ANDROID_KEYSTORE_P256

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(if (isP256) Sym.Shield else Sym.Key, null) },
        title = { Text(if (isP256) "New Hardware P-256 Key" else "New Ed25519 Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (isP256) {
                        "Generated directly inside Android Keystore. The public key will be copied to your clipboard."
                    } else {
                        "Encrypted at rest with Android Keystore AES-256-GCM. The public key will be copied to your clipboard."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(48); error = null },
                    label = { Text("Key name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank(),
                onClick = {
                    runCatching {
                        if (isP256) store.generateKeystoreP256Key(label.trim())
                        else store.generateEd25519Key(label.trim())
                    }.onSuccess(onCreated).onFailure { error = it.message ?: "Key generation failed" }
                },
            ) { Text("Generate") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun EditSshKeyDialog(
    key: SshKeyMeta,
    isDefault: Boolean,
    onDismiss: () -> Unit,
    onSave: (newLabel: String, makeDefault: Boolean) -> Unit,
    onCopyPublic: () -> Unit,
) {
    var label by remember(key.id) { mutableStateOf(key.label) }
    var makeDefault by remember(key.id, isDefault) { mutableStateOf(isDefault) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Sym.Key, null) },
        title = { Text("Edit SSH Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(48) },
                    label = { Text("Key name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Public key (${key.algorithm})", style = MaterialTheme.typography.labelMedium)
                        Text(
                            key.publicKeyOpenSsh,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = onCopyPublic) {
                                Icon(Sym.ContentCopy, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy public key")
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isDefault) { makeDefault = !makeDefault },
                ) {
                    Checkbox(
                        checked = makeDefault,
                        onCheckedChange = if (isDefault) null else { { makeDefault = it } },
                    )
                    Spacer(Modifier.width(6.dp))
                    Column {
                        Text("Default fallback key", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (isDefault) "Already the default fallback for unassigned servers"
                            else "Used by SSH servers that don't have a dedicated key",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank(),
                onClick = { onSave(label.trim(), makeDefault) },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AttachServersToKeyDialog(
    key: SshKeyMeta,
    sshHosts: List<Pair<String, String>>,
    serverKeyIds: Map<String, String>,
    onDismiss: () -> Unit,
    onToggleServer: (url: String, attach: Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Sym.Dns, null) },
        title = { Text("Attach ${key.label}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "Choose which SSH servers should authenticate with this key.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                sshHosts.forEach { (label, url) ->
                    val sk = SshEndpoint.serverKey(url)
                    val assignedId = sk?.let { serverKeyIds[it] }
                    val checked = assignedId == key.id
                    val otherKey = assignedId?.takeIf { it != key.id }?.let { RexApp.instance.sshKeys.keyById(it) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleServer(url, !checked) }
                            .padding(vertical = 6.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { onToggleServer(url, it) })
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                displayAddress(url),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (otherKey != null) {
                                Text(
                                    "Currently using ${otherKey.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
internal fun ImportSshKeyDialog(
    initialLabel: String = "",
    onDismiss: () -> Unit,
    onImported: (SshKeyMeta) -> Unit,
) {
    val ctx = LocalContext.current
    val store = RexApp.instance.sshKeys
    var label by remember(initialLabel) { mutableStateOf(initialLabel) }
    var pem by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    val pickKeyFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.onSuccess { text ->
                if (!text.isNullOrBlank()) {
                    pem = text
                    error = null
                }
            }.onFailure { error = "Couldn't read file: ${it.message}" }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import SSH Private Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { pickKeyFile.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Pick Private Key File") }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(48) },
                    label = { Text("Key name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pem,
                    onValueChange = { pem = it; error = null },
                    label = { Text("OpenSSH Private Key (Ed25519 or P-256)") },
                    maxLines = 5,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it; error = null },
                    label = { Text("Passphrase (if encrypted)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = pem.isNotBlank(),
                onClick = {
                    runCatching {
                        store.importPrivateKey(label.trim(), pem, passphrase.ifEmpty { null })
                    }.onSuccess(onImported).onFailure { error = it.message ?: "Invalid key" }
                },
            ) { Text("Import") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
