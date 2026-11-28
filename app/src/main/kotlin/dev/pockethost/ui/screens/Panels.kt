package dev.pockethost.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.pockethost.core.backup.BackupFormat
import dev.pockethost.core.telegram.TelegramConnector
import dev.pockethost.core.tunnel.TunnelClient
import dev.pockethost.data.Exposure
import dev.pockethost.ui.ProjectViewModel
import dev.pockethost.ui.components.ConfirmDialog
import dev.pockethost.ui.components.Fmt
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.SecondaryButton
import dev.pockethost.ui.components.StatusDot
import dev.pockethost.ui.components.TextPromptDialog
import dev.pockethost.ui.theme.MonoStyle
import dev.pockethost.ui.theme.StatusColors
import kotlinx.coroutines.launch

// region Sharing

@Composable
fun SharingCard(pvm: ProjectViewModel, exposure: Exposure, hasPort: Boolean) {
    val context = LocalContext.current
    val services by pvm.serviceState.collectAsState()
    val tunnel by pvm.tunnelStatus.collectAsState()
    val state = services[pvm.projectId]
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf<String?>(null) }
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var confirmRotate by remember { mutableStateOf(false) }
    LaunchedEffect(exposure) { if (exposure == Exposure.LAN) fingerprint = pvm.fingerprint() }

    PCard {
        Text("Sharing", style = MaterialTheme.typography.titleMedium)
        Text(
            if (!hasPort) "This project does not declare a port, so there is nothing to share."
            else "Who can reach this service. Anything beyond this device requires the access token.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasPort) return@PCard
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = exposure == Exposure.LOCAL, onClick = { pvm.setExposure(Exposure.LOCAL) }, label = { Text("This device") })
            FilterChip(selected = exposure == Exposure.LAN, onClick = { pvm.setExposure(Exposure.LAN) }, label = { Text("Local network") })
            FilterChip(selected = exposure == Exposure.PUBLIC, onClick = { pvm.setExposure(Exposure.PUBLIC) }, label = { Text("Public") })
        }
        when (exposure) {
            Exposure.LOCAL -> Text("Listening on loopback only.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            Exposure.LAN -> {
                Spacer(Modifier.height(8.dp))
                val lan = state?.lan.orEmpty()
                when {
                    state?.lanError != null -> Text(state.lanError, style = MaterialTheme.typography.bodyMedium, color = StatusColors.degraded)
                    lan.isEmpty() -> Text("Starts when Hosting Mode is on.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> lan.forEach { ep ->
                        ListRow(title = ep.url, subtitle = if (ep.address.startsWith("100.")) "VPN / Tailscale" else "Wi-Fi", trailing = { IconButton(onClick = { copy(context, ep.url) }) { Icon(Icons.Outlined.ContentCopy, "Copy") } })
                    }
                }
                fingerprint?.let {
                    Text("Certificate SHA-256 (self-signed; check it matches when your browser warns):", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(it, style = MonoStyle.copy(fontSize = MonoStyle.fontSize * 0.8f))
                }
            }
            Exposure.PUBLIC -> {
                Spacer(Modifier.height(8.dp))
                val url = state?.publicUrl
                val (color, label) = when {
                    tunnel.phase == TunnelClient.Phase.AUTH_FAILED -> StatusColors.failed to (tunnel.detail ?: "Relay rejected the device token")
                    url != null && state.publicVerified -> StatusColors.running to "Reachable from the internet (verified end to end)"
                    url != null -> StatusColors.degraded to (tunnel.detail ?: "Connected to the relay; verifying the public URL…")
                    tunnel.phase == TunnelClient.Phase.RECONNECTING -> StatusColors.degraded to "Reconnecting to the relay: ${tunnel.detail ?: ""}"
                    tunnel.phase == TunnelClient.Phase.CONNECTING -> StatusColors.accent to "Connecting to the relay…"
                    else -> StatusColors.idle to (tunnel.detail ?: "Starts when Hosting Mode is on")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color, size = 8.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                }
                // A URL is shown only once the relay has assigned it; never a guess.
                url?.let { ListRow(title = it, trailing = { IconButton(onClick = { copy(context, it) }) { Icon(Icons.Outlined.ContentCopy, "Copy") } }) }
            }
        }
        if (exposure != Exposure.LOCAL) {
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Access token", style = MaterialTheme.typography.titleMedium)
                    Text(
                        token?.let { "Send as 'Authorization: Bearer …', or as the password at the browser prompt." } ?: "Hidden",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    token?.let { Text(it, style = MonoStyle) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { scope.launch { token = if (token == null) pvm.accessToken() else null } }) { Text(if (token == null) "Show" else "Hide") }
                TextButton(onClick = { scope.launch { copy(context, pvm.accessToken()) } }) { Text("Copy") }
                TextButton(onClick = { confirmRotate = true }) { Text("Rotate") }
            }
        }
    }
    if (confirmRotate) {
        ConfirmDialog("Rotate the access token?", "Every client using the current token loses access immediately.", "Rotate", onConfirm = { pvm.rotateToken(); token = null }, onDismiss = { confirmRotate = false }, destructive = true)
    }
}

// endregion

// region Telegram

@Composable
fun TelegramCard(pvm: ProjectViewModel, hasPort: Boolean) {
    val bots by pvm.telegramBots.collectAsState()
    val statuses by pvm.telegramStatuses.collectAsState()
    var askToken by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<ProjectViewModel.TelegramBotUi?>(null) }

    PCard {
        Text("Telegram bots", style = MaterialTheme.typography.titleMedium)
        Text(
            "PocketHost long-polls Telegram for each bot, stores every update durably, and POSTs it to the bot's path on this project's port. Tokens stay with PocketHost; your app discovers the bots (id, @username and path) from \$POCKETHOST_TELEGRAM_BOTS.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasPort) {
            Spacer(Modifier.height(6.dp))
            Text("Declare a port in pockethost.yaml to receive updates.", style = MaterialTheme.typography.bodyMedium, color = StatusColors.degraded)
        }
        if (bots.isEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text("No bots connected yet. You can add several — a main bot and an admin bot, for example.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        bots.forEach { bot ->
            val status = statuses[pvm.telegramStatusKey(bot.botId)]
            val (color, label) = when {
                !bot.enabled -> StatusColors.idle to "Disabled"
                status == null -> StatusColors.idle to "Starts with Hosting Mode"
                status.phase == TelegramConnector.Phase.ONLINE ->
                    StatusColors.running to ("Connected · ${status.delivered} delivered" + if (status.duplicatesSuppressed > 0) " · ${status.duplicatesSuppressed} dup ignored" else "")
                status.phase == TelegramConnector.Phase.CONNECTING -> StatusColors.accent to "Connecting…"
                status.phase == TelegramConnector.Phase.RECONNECTING -> StatusColors.degraded to "Reconnecting (${status.consecutiveFailures}): ${status.detail ?: ""}"
                status.phase == TelegramConnector.Phase.OFFLINE -> StatusColors.degraded to "Waiting for the network"
                status.phase == TelegramConnector.Phase.CONFLICT -> StatusColors.failed to (status.detail ?: "Conflict")
                status.phase == TelegramConnector.Phase.AUTH_FAILED -> StatusColors.failed to (status.detail ?: "Token rejected")
                else -> StatusColors.idle to "Stopped"
            }
            ListRow(
                title = bot.username?.let { "@$it" } ?: bot.botId,
                subtitle = "$label · ${bot.path}",
                leading = { StatusDot(color, size = 8.dp) },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = bot.enabled, onCheckedChange = { pvm.setTelegramBotEnabled(bot.botId, it) }, enabled = hasPort)
                        TextButton(onClick = { removing = bot }) { Text("Remove") }
                    }
                },
            )
        }
        TextButton(onClick = { askToken = true }, enabled = hasPort) { Text("Add a bot") }
    }
    if (askToken) {
        TextPromptDialog(
            title = "Bot token", label = "From @BotFather", secret = true, mono = true, confirmLabel = "Verify and save",
            onConfirm = { pvm.addTelegramBot(it) }, onDismiss = { askToken = false },
        )
    }
    removing?.let { bot ->
        ConfirmDialog(
            title = "Remove bot?",
            body = "PocketHost will stop polling ${bot.username?.let { "@$it" } ?: bot.botId} and delete its stored token. You can add it again later.",
            confirmLabel = "Remove", destructive = true,
            onConfirm = { pvm.removeTelegramBot(bot.botId) }, onDismiss = { removing = null },
        )
    }
}

// endregion

// region Snapshots

@Composable
fun SnapshotsCard(pvm: ProjectViewModel, running: Boolean) {
    val snaps by pvm.snapshots.collectAsState()
    var restoring by remember { mutableStateOf<String?>(null) }
    PCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Data snapshots", style = MaterialTheme.typography.titleMedium)
                Text("Copies of this project's volumes, kept on the phone. A running workload is paused during the copy for consistency.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        snaps.take(5).forEach { s ->
            ListRow(
                title = Fmt.dateTime(s.createdAt),
                subtitle = Fmt.bytes(s.bytes) + (s.volume?.let { " · '$it' only" } ?: "") + (s.note?.let { " · $it" } ?: ""),
                trailing = {
                    Row {
                        TextButton(onClick = { restoring = s.id }) { Text("Restore") }
                        TextButton(onClick = { pvm.deleteSnapshot(s.id) }) { Text("Delete") }
                    }
                },
            )
        }
        SecondaryButton("Take snapshot", { pvm.createSnapshot() })
    }
    restoring?.let { id ->
        ConfirmDialog(
            "Restore this snapshot?",
            "The data it covers is replaced. A safety snapshot of the current data is taken first, so this can be undone." +
                if (running) " The running app is stopped and started again." else "",
            "Restore", onConfirm = { pvm.restoreSnapshot(id) }, onDismiss = { restoring = null },
        )
    }
}

// endregion

// region Git and backup dialogs

@Composable
fun GitImportDialog(onConfirm: (url: String, ref: String?) -> Unit, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import from Git") },
        text = {
            Column {
                Text("Imports a snapshot of one branch, tag or commit (no history) from GitHub, GitLab, Gitea/Forgejo/Codeberg or Bitbucket. Private repositories use the Git token from Settings.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(url, { url = it }, label = { Text("Repository URL") }, singleLine = true, textStyle = MonoStyle,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(ref, { ref = it }, label = { Text("Branch, tag or commit (optional)") }, singleLine = true, textStyle = MonoStyle,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(url.trim(), ref.trim().ifEmpty { null }); onDismiss() }, enabled = url.isNotBlank()) { Text("Next") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Passphrase entry. When [confirm] is true the passphrase must be typed twice (creating a backup). */
@Composable
fun PassphraseDialog(
    title: String,
    body: String,
    confirm: Boolean,
    showSecretsOption: Boolean,
    onConfirm: (CharArray, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var includeSecrets by remember { mutableStateOf(false) }
    val problem = when {
        p1.isEmpty() -> null
        confirm -> BackupFormat.validatePassphrase(p1.toCharArray()) ?: if (p2.isNotEmpty() && p1 != p2) "Passphrases do not match" else null
        else -> null
    }
    val ready = p1.isNotEmpty() && problem == null && (!confirm || p1 == p2)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(p1, { p1 = it }, label = { Text("Passphrase") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), isError = problem != null,
                    supportingText = { problem?.let { Text(it) } }, modifier = Modifier.fillMaxWidth())
                if (confirm) {
                    OutlinedTextField(p2, { p2 = it }, label = { Text("Repeat passphrase") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth())
                }
                if (showSecretsOption) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeSecrets, onCheckedChange = { includeSecrets = it })
                        Text("Include secrets (encrypted inside the backup)", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(p1.toCharArray(), includeSecrets); onDismiss() }, enabled = ready) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// endregion

internal fun copy(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("PocketHost", text))
}

