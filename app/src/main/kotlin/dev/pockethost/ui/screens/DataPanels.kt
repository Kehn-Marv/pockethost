package dev.pockethost.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pockethost.BuildConfig
import dev.pockethost.core.dataimport.EnvFile
import dev.pockethost.project.ProjectManager
import dev.pockethost.storage.DataImporter
import dev.pockethost.ui.ProjectViewModel
import dev.pockethost.ui.components.ConfirmDialog
import dev.pockethost.ui.components.Fmt
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.PrimaryButton
import dev.pockethost.ui.components.SecondaryButton
import dev.pockethost.ui.components.TextPromptDialog
import dev.pockethost.ui.theme.MonoStyle
import dev.pockethost.ui.theme.StatusColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// region Data card

/** The project's volumes, with import, export and undo. */
@Composable
fun DataCard(pvm: ProjectViewModel, projectName: String) {
    val data by pvm.data.collectAsState()
    val importing by pvm.importState.collectAsState()
    var chooseFor by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingVolume by rememberSaveable { mutableStateOf<String?>(null) }
    var urlFor by rememberSaveable { mutableStateOf<String?>(null) }
    var exportFor by rememberSaveable { mutableStateOf<String?>(null) }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var confirmUndo by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { pvm.refreshData() }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val v = pendingVolume
        if (uri != null && v != null) pvm.importInto(v, DataImporter.Source.Document(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "file"))
        pendingVolume = null
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val v = pendingVolume
        if (uri != null && v != null) pvm.importInto(v, DataImporter.Source.Folder(uri, uri.lastPathSegment?.substringAfterLast(':') ?: "folder"))
        pendingVolume = null
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        val v = pendingVolume
        if (uri != null && v != null) pvm.exportVolume(v, uri)
        pendingVolume = null
    }

    PCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Data", style = MaterialTheme.typography.titleMedium)
                Text("Volumes keep their data across deploys, restarts and updates.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { showGuide = true }) { Text("Moving an app?") }
        }
        data.volumes.forEachIndexed { i, v ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ListRow(
                title = v.name,
                subtitle = (v.mountPath?.let { "$it/ · " } ?: "\$POCKETHOST_DATA_DIR · ") + "${v.files} files · ${Fmt.bytes(v.bytes)}",
                trailing = {
                    Row {
                        TextButton(onClick = { chooseFor = v.name }, enabled = importing == null) { Text("Import") }
                        TextButton(onClick = { exportFor = v.name }, enabled = importing == null) { Text("Export") }
                    }
                },
            )
        }
        val rec = data.lastImport
        if (rec != null && data.undoAvailable) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                Text(
                    "Last import: ${rec.files} files into '${rec.volume}' · ${Fmt.ago(rec.at)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { confirmUndo = true }, enabled = importing == null) { Text("Undo import") }
            }
        }
    }

    chooseFor?.let { volume ->
        ImportSourceDialog(
            volume = volume,
            onFile = { pendingVolume = volume; chooseFor = null; filePicker.launch(arrayOf("*/*")) },
            onFolder = { pendingVolume = volume; chooseFor = null; folderPicker.launch(null) },
            onUrl = { chooseFor = null; urlFor = volume },
            onDismiss = { chooseFor = null },
        )
    }
    urlFor?.let { volume ->
        UrlImportDialog(
            onConfirm = { url, sha -> pvm.importInto(volume, DataImporter.Source.Url(url, sha)) },
            onDismiss = { urlFor = null },
        )
    }
    exportFor?.let { volume ->
        ConfirmDialog(
            title = "Export '$volume'?",
            body = "PocketHost writes the volume's files to a ZIP file you choose. The ZIP is not encrypted: anyone with the file can read the data. For an encrypted copy, use a backup in Storage.",
            confirmLabel = "Choose where to save",
            onConfirm = {
                pendingVolume = volume
                val date = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                exportPicker.launch("$projectName-$volume-$date.zip")
            },
            onDismiss = { exportFor = null },
        )
    }
    if (confirmUndo) {
        ConfirmDialog(
            title = "Undo the last import?",
            body = "The volume goes back to how it was just before the import. A running app is stopped and started again. A safety snapshot of the current data is kept.",
            confirmLabel = "Undo import",
            onConfirm = { pvm.undoImport() },
            onDismiss = { confirmUndo = false },
        )
    }
    if (showGuide) MigrationGuideDialog(onDismiss = { showGuide = false })
}

@Composable
private fun ImportSourceDialog(volume: String, onFile: () -> Unit, onFolder: () -> Unit, onUrl: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import into '$volume'") },
        text = {
            Column {
                Text("Nothing changes until you have reviewed what will be imported.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ListRow(title = "File or archive", subtitle = "ZIP, tar.gz, or one file such as app.db", onClick = onFile)
                ListRow(title = "Folder", subtitle = "Everything inside a folder on this phone", onClick = onFolder)
                ListRow(title = "Download from a URL", subtitle = "https only; an interrupted download resumes", onClick = onUrl)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun UrlImportDialog(onConfirm: (String, String?) -> Unit, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf("") }
    var sha by remember { mutableStateOf("") }
    val shaError = sha.isNotBlank() && !Regex("^[0-9a-fA-F]{64}$").matches(sha.trim())
    val urlOk = url.trim().startsWith("https://") || url.trim().startsWith("http://127.0.0.1") || url.trim().startsWith("http://localhost")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download from a URL") },
        text = {
            Column {
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, label = { Text("URL") }, singleLine = true,
                    textStyle = MonoStyle, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    isError = url.isNotBlank() && !urlOk,
                    supportingText = { if (url.isNotBlank() && !urlOk) Text("Use an https:// URL") },
                )
                OutlinedTextField(
                    value = sha, onValueChange = { sha = it }, label = { Text("SHA-256 (optional)") }, singleLine = true,
                    textStyle = MonoStyle, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    isError = shaError,
                    supportingText = { Text(if (shaError) "64 hexadecimal characters" else "If given, the download must match it") },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(url.trim(), sha.trim().ifBlank { null }); onDismiss() }, enabled = urlOk && !shaError) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// endregion

// region import progress and review

/** Shows the progress, review and apply dialogs for this project's import, wherever the user is. */
@Composable
fun DataImportDialogs(pvm: ProjectViewModel) {
    when (val s = pvm.importState.collectAsState().value) {
        is DataImporter.State.Preparing -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Preparing the import") },
            text = {
                Column {
                    Text("${s.step}: ${Fmt.bytes(s.bytes)}" + (s.total?.let { " of ${Fmt.bytes(it)}" } ?: ""), style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(10.dp))
                    val total = s.total
                    if (total != null && total > 0) {
                        LinearProgressIndicator(progress = { (s.bytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Your current data is not touched until you confirm.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pvm.cancelImport() }) { Text("Cancel") } },
        )
        is DataImporter.State.Review -> ImportReviewDialog(s.staged, onImport = { pvm.commitImport(it) }, onCancel = { pvm.cancelImport() })
        is DataImporter.State.Applying -> AlertDialog(
            onDismissRequest = {},
            title = { Text(if (s.volume.isEmpty()) "Restoring data" else "Importing into '${s.volume}'") },
            text = {
                Column {
                    Text(s.step, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
        )
        null -> Unit
    }
}

@Composable
private fun ImportReviewDialog(s: DataImporter.Staged, onImport: (DataImporter.Mode) -> Unit, onCancel: () -> Unit) {
    var mode by rememberSaveable { mutableStateOf(DataImporter.Mode.REPLACE) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Import into '${s.volume}'?") },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Text("${s.files} files · ${Fmt.bytes(s.bytes)} from ${s.sourceLabel} (${s.kind})", style = MaterialTheme.typography.bodyLarge)
                if (s.topLevel.isNotEmpty()) {
                    Text(s.topLevel.joinToString("  "), style = MonoStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(8.dp))
                s.databases.forEach { db ->
                    val color = when (db.ok) {
                        true -> StatusColors.running
                        false -> StatusColors.failed
                        null -> StatusColors.degraded
                    }
                    Text((if (db.ok == true) "✓ " else if (db.ok == false) "✕ " else "⚠ ") + "${db.relative}: ${db.detail}", style = MaterialTheme.typography.bodyMedium, color = color)
                }
                s.notes.forEach { Text("· $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                s.warnings.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodyMedium, color = StatusColors.degraded) }
                s.errors.forEach { Text("✕ $it", style = MaterialTheme.typography.bodyMedium, color = StatusColors.failed) }
                if (s.errors.isEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    ModeRow(selected = mode == DataImporter.Mode.REPLACE, title = "Replace", body = "The volume holds exactly the imported files (it now has ${s.currentFiles} files, ${Fmt.bytes(s.currentBytes)})") { mode = DataImporter.Mode.REPLACE }
                    ModeRow(selected = mode == DataImporter.Mode.MERGE, title = "Merge", body = "Add the imported files; files with the same path are overwritten, others are kept") { mode = DataImporter.Mode.MERGE }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "PocketHost snapshots the current data first, so you can undo this. A running app is stopped, then started again and checked.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onImport(mode) }, enabled = s.errors.isEmpty()) { Text("Import") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

@Composable
private fun ModeRow(selected: Boolean, title: String, body: String, onSelect: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// endregion

// region restore offer after a rolled-back deploy

@Composable
fun RestoreOfferCard(pvm: ProjectViewModel) {
    val data by pvm.data.collectAsState()
    val offer = data.restoreOffer ?: return
    var confirm by remember { mutableStateOf(false) }
    PCard {
        Text("v${offer.failedVersion} was rolled back", style = MaterialTheme.typography.titleMedium, color = StatusColors.degraded)
        Text(
            "It may have changed your data before it failed" + (offer.activeVersion?.let { ", and v$it might not read the changed data" } ?: "") +
                ". You can put the data back as it was before the deploy.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("Restore data", { confirm = true })
            SecondaryButton("Keep current data", { pvm.dismissRestoreOffer() })
        }
    }
    if (confirm) {
        ConfirmDialog(
            title = "Restore the data from before v${offer.failedVersion}?",
            body = "Changes made since the deploy (${Fmt.ago(offer.at)}) are replaced. A safety snapshot of the current data is kept, and a running app is restarted.",
            confirmLabel = "Restore data",
            onConfirm = { pvm.restoreFromOffer() },
            onDismiss = { confirm = false },
        )
    }
}

// endregion

// region .env import

/** "Import .env" and "Paste" buttons for the Environment section. */
@Composable
fun EnvImportButtons(pvm: ProjectViewModel) {
    var paste by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) pvm.reviewEnvFile(uri) }
    TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import .env") }
    TextButton(onClick = { paste = true }) { Text("Paste") }
    if (paste) {
        TextPromptDialog(
            title = "Paste .env lines",
            label = "NAME=value, one per line",
            confirmLabel = "Review",
            mono = true,
            onConfirm = { pvm.reviewEnvText(it) },
            onDismiss = { paste = false },
        )
    }
}

@Composable
fun EnvReviewDialog(pvm: ProjectViewModel) {
    val review = pvm.envReview.collectAsState().value ?: return
    val include = remember(review) { mutableStateMapOf<String, Boolean>().apply { review.parsed.entries.forEach { put(it.name, !it.blocked && it.skipReason == null) } } }
    val asSecret = remember(review) { mutableStateMapOf<String, Boolean>().apply { review.parsed.entries.forEach { put(it.name, it.suggested == EnvFile.Kind.SECRET) } } }
    val chosen = review.parsed.entries.filter { include[it.name] == true && !it.blocked }
    AlertDialog(
        onDismissRequest = { pvm.dismissEnvReview() },
        title = { Text("Import .env") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "${review.parsed.entries.size} entries. Secrets are encrypted on this phone and masked in logs; variables are shown in the app. \${NAME} references are not expanded.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                review.parsed.problems.take(5).forEach { Text("⚠ $it", style = MaterialTheme.typography.bodyMedium, color = StatusColors.degraded) }
                review.parsed.entries.forEach { e ->
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = include[e.name] == true, onCheckedChange = { include[e.name] = it }, enabled = !e.blocked)
                        Column(Modifier.weight(1f)) {
                            Text(e.name, style = MonoStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val preview = if (asSecret[e.name] == true) "•••••• (${e.value.length} characters)" else e.value.replace('\n', ' ').take(60).ifEmpty { "(empty)" }
                            Text(preview, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.width(6.dp))
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Switch(checked = asSecret[e.name] == true, onCheckedChange = { asSecret[e.name] = it }, enabled = !e.blocked)
                            Text("Secret", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    val notes = buildList {
                        e.skipReason?.let { add(it) }
                        if (asSecret[e.name] == true && e.secretReason != null) add("Suggested as a secret: ${e.secretReason}")
                        if (asSecret[e.name] == true && e.name in review.existingEnv) add("Replaces the variable $${e.name}")
                        if (asSecret[e.name] != true && e.name in review.existingSecrets) add("Replaces the secret ${e.name}")
                        addAll(e.notes)
                    }
                    notes.forEach { Text(it, style = MaterialTheme.typography.labelMedium, color = if (e.blocked) StatusColors.failed else MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { pvm.applyEnv(chosen.map { ProjectManager.EnvChoice(it.name, it.value, asSecret[it.name] == true) }) },
                enabled = chosen.isNotEmpty(),
            ) { Text("Import ${chosen.size}") }
        },
        dismissButton = { TextButton(onClick = { pvm.dismissEnvReview() }) { Text("Cancel") } },
    )
}

// endregion

// region migration guide

/** The short version of docs/MIGRATING.md, with a link to the full guide when one is configured. */
@Composable
fun MigrationGuideDialog(onDismiss: () -> Unit) {
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Bringing existing data") },
        text = {
            SelectionContainer {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuidePoint("Copy databases while they are consistent. For SQLite, run this on the old machine, or stop the old app first:", "sqlite3 app.db \".backup export.db\"")
                    GuidePoint("Docker volume to a tar.gz:", "docker run --rm -v myvol:/data -v \"\$PWD\":/out alpine tar czf /out/data.tgz -C /data .")
                    GuidePoint("Import the ZIP, tar.gz, single file or folder into a volume here. PocketHost checks SQLite files and takes a snapshot first, so you can undo.")
                    GuidePoint("Store file paths relative to \$POCKETHOST_DATA_DIR. Absolute paths saved by the old server will not exist on the phone.")
                    GuidePoint("PostgreSQL, MySQL or Redis cannot run on PocketHost. Keep the server where it is and add its URL as a secret (for example DATABASE_URL), or convert the data to SQLite first.")
                    GuidePoint("Credentials belong in Secrets: use Import .env on the Config tab. Files in volumes are not encrypted by PocketHost and go into every backup.")
                    GuidePoint("Stop the old app before the final copy, then point clients at the phone. If both keep running, their data drifts apart.")
                    GuidePoint("Schema changes on deploy: add migrate: to pockethost.yaml. It runs on the data before the new version starts, after a snapshot that is restored if it fails.")
                }
            }
        },
        confirmButton = {
            if (BuildConfig.DOCS_URL.isNotBlank()) {
                TextButton(onClick = { runCatching { uri.openUri("${BuildConfig.DOCS_URL}/MIGRATING.md") } }) { Text("Full guide") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun GuidePoint(text: String, command: String? = null) {
    Column {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        command?.let { Text(it, style = MonoStyle.copy(fontSize = MonoStyle.fontSize * 0.85f), color = MaterialTheme.colorScheme.primary) }
    }
}

// endregion
