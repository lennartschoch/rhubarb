package dev.jwise.rhubarb.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import dev.jwise.rhubarb.ssh.SshHostKeyChallenge
import dev.jwise.rhubarb.ssh.SshKeyKind
import dev.jwise.rhubarb.ssh.SshKeyMeta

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

/** Bottom sheet to generate/import/select SSH keys (Ed25519 + Android Keystore P-256) and view pinned hosts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SshKeySheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val store = RexApp.instance.sshKeys
    val keys by store.keys.collectAsState()
    val defaultId by store.defaultKeyId.collectAsState()
    val pinned by store.pinnedHosts.collectAsState()
    var importing by remember { mutableStateOf(false) }

    fun copyText(label: String, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(ctx, "Copied $label", Toast.LENGTH_SHORT).show()
    }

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
            Text("SSH Keys", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Generate an Ed25519 key (encrypted with Android Keystore) or a hardware-backed ECDSA P-256 key, " +
                    "then add its public key to your server's authorized_keys.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        runCatching {
                            val k = store.generateEd25519Key("rhubarb-ed25519")
                            store.setDefaultKey(k.id)
                            copyText("public key", k.publicKeyOpenSsh)
                        }.onFailure { Toast.makeText(ctx, "Keygen failed: ${it.message}", Toast.LENGTH_LONG).show() }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("New Ed25519") }

                FilledTonalButton(
                    onClick = {
                        runCatching {
                            val k = store.generateKeystoreP256Key("rhubarb-p256")
                            store.setDefaultKey(k.id)
                            copyText("public key", k.publicKeyOpenSsh)
                        }.onFailure { Toast.makeText(ctx, "Keystore P-256 failed: ${it.message}", Toast.LENGTH_LONG).show() }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("New P-256") }
            }

            OutlinedButton(onClick = { importing = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Sym.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Import OpenSSH Private Key")
            }

            if (keys.isEmpty()) {
                Text(
                    "No SSH keys yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                keys.forEach { k ->
                    SshKeyCard(
                        key = k,
                        active = k.id == defaultId || (defaultId == null && k == keys.first()),
                        onSelect = { store.setDefaultKey(k.id) },
                        onCopyPublic = { copyText("public key", k.publicKeyOpenSsh) },
                        onDelete = { store.deleteKey(k.id) },
                    )
                }
            }

            if (pinned.isNotEmpty()) {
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

    if (importing) {
        ImportSshKeyDialog(
            onDismiss = { importing = false },
            onImported = { meta ->
                store.setDefaultKey(meta.id)
                importing = false
                Toast.makeText(ctx, "Imported ${meta.label}", Toast.LENGTH_SHORT).show()
            },
        )
    }
}

@Composable
private fun SshKeyCard(
    key: SshKeyMeta,
    active: Boolean,
    onSelect: () -> Unit,
    onCopyPublic: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        onClick = onSelect,
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (active) Sym.CheckCircleFilled else Sym.CheckCircle,
                contentDescription = if (active) "Active key" else "Select key",
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val badge = if (key.kind == SshKeyKind.ANDROID_KEYSTORE_P256) "Hardware Keystore" else "Encrypted"
                Text("${key.label} · $badge", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${key.algorithm} · ${key.fingerprint}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onCopyPublic) { Icon(Sym.ContentCopy, "Copy public key") }
            IconButton(onClick = onDelete) { Icon(Sym.DeleteForever, "Delete key") }
        }
    }
}

@Composable
private fun ImportSshKeyDialog(
    onDismiss: () -> Unit,
    onImported: (SshKeyMeta) -> Unit,
) {
    val ctx = LocalContext.current
    val store = RexApp.instance.sshKeys
    var label by remember { mutableStateOf("") }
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
                    onValueChange = { label = it },
                    label = { Text("Label (optional)") },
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
