package dev.pockethost.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NoteAdd
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pockethost.PocketHostApp
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.log.LogSource
import dev.pockethost.core.manifest.ManifestParser
import dev.pockethost.data.DeploymentStatus
import dev.pockethost.ui.AppViewModel
import dev.pockethost.ui.ProjectViewModel
import dev.pockethost.ui.components.ConfirmDialog
import dev.pockethost.ui.components.EmptyState
import dev.pockethost.ui.components.Fmt
import dev.pockethost.ui.components.KeyValue
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.Pill
import dev.pockethost.ui.components.PrimaryButton
import dev.pockethost.ui.components.SecondaryButton
import dev.pockethost.ui.components.SectionHeader
import dev.pockethost.ui.components.StatePill
import dev.pockethost.ui.components.StatusDot
import dev.pockethost.ui.components.StatusStyle
import dev.pockethost.ui.components.TextPromptDialog
import dev.pockethost.ui.theme.Dimens
import dev.pockethost.ui.theme.MonoStyle
import dev.pockethost.ui.theme.StatusColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectDetailScreen(vm: AppViewModel, projectId: String, onBack: () -> Unit, onEdit: (String) -> Unit) {
    val context = LocalContext.current
    val pvm: ProjectViewModel = viewModel(key = "project-$projectId") {
        ProjectViewModel(context.applicationContext as PocketHostApp, projectId)
    }
    val s by pvm.state.collectAsState()
    val busy by vm.busy.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var confirmTrash by remember { mutableStateOf(false) }

    // Project-level messages go to the app-wide snackbar so feedback looks the same everywhere.
    LaunchedEffect(projectId) { pvm.messages.collect { vm.notify(it) } }

    val project = s.project
    if (project == null) {
        EmptyState(Icons.Outlined.Description, "Project not found", "It may have been deleted.", action = { SecondaryButton("Back", onBack) })
        return
    }
    val state = s.snapshot?.state
    val isBusy = busy.any { it.endsWith(":$projectId") }
    val telegramBots by pvm.telegramBots.collectAsState()
    var telegramRequested by remember { mutableStateOf(false) }
    val showTelegram = telegramRequested || telegramBots.isNotEmpty() || project.sourceRef == "telegram-bot"

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(project.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(state)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            StatusStyle.label(state) + (s.deployments.firstOrNull { it.id == project.activeDeploymentId }?.let { " · v${it.version}" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (project.sourceKind == dev.pockethost.data.SourceKind.GIT) {
                        DropdownMenuItem(text = { Text("Pull latest from Git") }, onClick = { menu = false; pvm.pullFromGit() })
                    }
                    if (!showTelegram) {
                        DropdownMenuItem(text = { Text("Connect a Telegram bot") }, onClick = { menu = false; telegramRequested = true; tab = 0 })
                    }
                    DropdownMenuItem(text = { Text("Verify integrity") }, onClick = { menu = false; pvm.verifyActive() })
                    DropdownMenuItem(text = { Text("Move to trash") }, onClick = { menu = false; confirmTrash = true })
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            // The app Scaffold already applies the status-bar inset.
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        )

        // Primary controls: one obvious next action, secondary actions beside it.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Dimens.screenPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val serving = state?.isActive == true || state == WorkloadState.RETRY_WAIT
            when {
                project.activeDeploymentId == null ->
                    PrimaryButton(if (busy.contains("deploy:$projectId")) "Deploying…" else "Deploy", { vm.deploy(projectId) }, enabled = !isBusy, icon = Icons.Outlined.RocketLaunch)
                serving ->
                    PrimaryButton("Stop", { vm.stop(projectId) }, enabled = !isBusy, icon = Icons.Outlined.Stop)
                else ->
                    PrimaryButton("Start", { vm.start(projectId) }, enabled = !isBusy, icon = Icons.Outlined.PlayArrow)
            }
            if (project.activeDeploymentId != null) {
                SecondaryButton(if (busy.contains("deploy:$projectId")) "Deploying…" else "Redeploy", { vm.deploy(projectId) }, enabled = !isBusy, icon = Icons.Outlined.RocketLaunch)
            }
            if (state == WorkloadState.RUNNING || state == WorkloadState.DEGRADED) {
                IconButton(onClick = { vm.pause(projectId) }) { Icon(Icons.Outlined.Pause, "Pause") }
                IconButton(onClick = { vm.restart(projectId) }) { Icon(Icons.Outlined.Refresh, "Restart") }
            }
            if (state == WorkloadState.PAUSED) {
                IconButton(onClick = { vm.resume(projectId) }) { Icon(Icons.Outlined.PlayArrow, "Resume") }
            }
        }

        val tabs = listOf("Overview", "Logs", "Deploys", "Config", "Files")
        PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = Dimens.screenPadding, containerColor = MaterialTheme.colorScheme.background, divider = { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }) {
            tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
        }

        when (tab) {
            0 -> OverviewTab(s, pvm, context, showTelegram)
            1 -> LogsTab(pvm, context)
            2 -> DeploysTab(s, onRollback = { vm.rollback(projectId, it) })
            3 -> ConfigTab(s, pvm, onEditManifest = { onEdit("pockethost.yaml") })
            4 -> FilesTab(s, pvm, onEdit)
        }
    }

    // Import progress and review stay visible whichever tab is open.
    DataImportDialogs(pvm)
    EnvReviewDialog(pvm)

    if (confirmTrash) {
        ConfirmDialog(
            title = "Move ${project.name} to trash?",
            body = "It stops now. Files, data volumes and settings are kept for 7 days and can be restored from Storage.",
            confirmLabel = "Move to trash",
            destructive = true,
            onConfirm = { vm.trash(projectId); onBack() },
            onDismiss = { confirmTrash = false },
        )
    }
}

@Composable
private fun OverviewTab(s: ProjectViewModel.State, pvm: ProjectViewModel, context: Context, showTelegram: Boolean) {
    val snap = s.snapshot
    val m = s.activeManifest
    // Before the first deploy there is no active manifest; the source manifest describes intent.
    val declared = m ?: (s.sourceManifest as? ManifestParser.Result.Ok)?.manifest
    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
        item {
            PCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Status", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    StatePill(snap?.state)
                }
                Spacer(Modifier.height(8.dp))
                snap?.pid?.let { KeyValue("Process", "pid $it", mono = true) }
                snap?.startedAt?.takeIf { snap.state.isServing || snap.state == WorkloadState.PAUSED }?.let { KeyValue("Uptime", Fmt.duration(System.currentTimeMillis() - it)) }
                snap?.rssKb?.let { KeyValue("Memory", "${it / 1024} MB of ${m?.resources?.memoryMb ?: "?"} MB limit") }
                if ((snap?.restartCount ?: 0) > 0) KeyValue("Restarts", "${snap!!.restartCount} automatic")
                snap?.nextRetryAt?.takeIf { snap.state == WorkloadState.RETRY_WAIT }?.let { KeyValue("Next attempt", "in ${Fmt.duration(it - System.currentTimeMillis())}") }
                snap?.lastExitCode?.let { KeyValue("Last exit", dev.pockethost.core.supervisor.WorkloadController.describeExit(it)) }
                snap?.lastError?.let { KeyValue("Last error", it) }
                if (snap == null || snap.state == WorkloadState.STOPPED || snap.state == WorkloadState.CREATED) {
                    Text("Not running.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item { RestoreOfferCard(pvm) }
        if (m != null && m.ports.isNotEmpty()) {
            item {
                PCard {
                    Text("Endpoints", style = MaterialTheme.typography.titleMedium)
                    Text("Reachable from this device. Other apps on this phone can reach loopback ports too.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    m.ports.forEach { port ->
                        val url = "http://127.0.0.1:${port.port}"
                        ListRow(
                            title = url,
                            subtitle = port.name,
                            trailing = {
                                Row {
                                    IconButton(onClick = { copy(context, url) }) { Icon(Icons.Outlined.ContentCopy, "Copy") }
                                    IconButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }) { Icon(Icons.Outlined.OpenInBrowser, "Open") }
                                }
                            },
                        )
                    }
                }
            }
        }
        val hasPort = declared?.ports?.isNotEmpty() == true
        item { SharingCard(pvm, s.project?.exposure ?: dev.pockethost.data.Exposure.LOCAL, hasPort) }
        if (showTelegram) item { TelegramCard(pvm, hasPort) }
        item { DataCard(pvm, s.project?.name ?: "project") }
        item { SnapshotsCard(pvm, running = snap?.state?.isActive == true) }
        item {
            PCard {
                Text("Configuration", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                if (m == null) {
                    Text("Deploy to see the active configuration.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    KeyValue("Runtime", "${m.runtime} ${m.runtimeVersion ?: "3.14"}")
                    KeyValue("Command", (m.start ?: m.entrypoint ?: "–"), mono = true)
                    KeyValue("Health", if (m.health.type.name == "NONE") "none (alive = healthy)" else "${m.health.type.name.lowercase()} ${m.health.path} every ${m.health.intervalSeconds}s")
                    KeyValue("Restart", "${m.restart.policy.name.lowercase().replace('_', '-')}, up to ${m.restart.maxRetries} times")
                    KeyValue("Volumes", m.volumes.joinToString { "${it.name} → ${it.path}" }.ifEmpty { "data (default)" })
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Start with Hosting Mode", style = MaterialTheme.typography.titleMedium)
                        Text("Also after reboot, if Start on boot is on", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = s.project?.autoStart == true, onCheckedChange = { pvm.setAutoStart(it) })
                }
            }
        }
    }
}

@Composable
private fun LogsTab(pvm: ProjectViewModel, context: Context) {
    val logs by pvm.logs.collectAsState()
    var filter by remember { mutableStateOf("all") }
    val shown = when (filter) {
        "errors" -> logs.filter { it.level == LogLevel.ERROR }
        "warn" -> logs.filter { it.level.ordinal >= LogLevel.WARN.ordinal }
        "system" -> logs.filter { it.source == LogSource.SYSTEM || it.source == LogSource.DEPLOY }
        else -> logs
    }
    val listState = rememberLazyListState()
    LaunchedEffect(shown.size) { if (shown.isNotEmpty()) listState.scrollToItem(shown.size - 1) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.screenPadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("all" to "All", "warn" to "Warnings", "errors" to "Errors", "system" to "System").forEach { (k, label) ->
                FilterChip(selected = filter == k, onClick = { filter = k }, label = { Text(label) })
            }
            TextButton(onClick = { copy(context, pvm.logText()) }) { Text("Copy") }
            TextButton(onClick = { pvm.clearLogs() }) { Text("Clear") }
        }
        if (shown.isEmpty()) {
            EmptyState(Icons.Outlined.Description, "No logs", "Output from the workload and from PocketHost appears here as it happens.")
        } else {
            LazyColumn(state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), modifier = Modifier.fillMaxSize()) {
                items(shown) { e ->
                    val color = StatusStyle.levelColor(e.level).let { if (it == Color.Unspecified) MaterialTheme.colorScheme.onSurface else it }
                    Row(Modifier.padding(vertical = 1.dp)) {
                        Text(Fmt.time(e.epochMillis), style = MonoStyle.copy(fontSize = MonoStyle.fontSize * 0.85f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        val prefix = when (e.source) {
                            LogSource.SYSTEM -> "› "
                            LogSource.DEPLOY -> "⧗ "
                            LogSource.STDERR -> "! "
                            else -> ""
                        }
                        Text(prefix + e.message, style = MonoStyle.copy(fontSize = MonoStyle.fontSize * 0.9f), color = if (e.source == LogSource.SYSTEM) StatusColors.accent else color)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeploysTab(s: ProjectViewModel.State, onRollback: (String) -> Unit) {
    var confirm by remember { mutableStateOf<dev.pockethost.data.Deployment?>(null) }
    if (s.deployments.isEmpty()) {
        EmptyState(Icons.Outlined.RocketLaunch, "No deployments", "Each deploy is an immutable snapshot. Older versions stay available for rollback.")
        return
    }
    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(s.deployments, key = { it.id }) { d ->
            val active = d.id == s.project?.activeDeploymentId
            PCard(onClick = if (!active && d.status == DeploymentStatus.READY) ({ confirm = d }) else null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("v${d.version}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    when {
                        active -> Pill("Active", StatusColors.running)
                        d.status == DeploymentStatus.READY -> Pill("Ready", StatusColors.idle)
                        d.status == DeploymentStatus.FAILED -> Pill("Failed", StatusColors.failed)
                        d.status == DeploymentStatus.INTERRUPTED -> Pill("Interrupted", StatusColors.degraded)
                        else -> Pill("Building", StatusColors.accent)
                    }
                }
                Text(Fmt.dateTime(d.createdAt) + (d.sourceChecksum?.let { " · ${it.take(10)}" } ?: ""), style = MonoStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                d.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (d.status == DeploymentStatus.FAILED) StatusColors.failed else MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!active && d.status == DeploymentStatus.READY) {
                    Text("Tap to roll back to this version", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
    confirm?.let { d ->
        ConfirmDialog(
            title = "Roll back to v${d.version}?",
            body = "v${d.version} becomes active. If the project is running it restarts on that version. Newer versions are kept.",
            confirmLabel = "Roll back",
            onConfirm = { onRollback(d.id) },
            onDismiss = { confirm = null },
        )
    }
}

@Composable
private fun ConfigTab(s: ProjectViewModel.State, pvm: ProjectViewModel, onEditManifest: () -> Unit) {
    var editEnv by remember { mutableStateOf<Pair<String, String>?>(null) }
    var newEnvName by remember { mutableStateOf<Boolean>(false) }
    var pendingEnvName by remember { mutableStateOf<String?>(null) }
    var secretName by remember { mutableStateOf<String?>(null) }
    var newSecret by remember { mutableStateOf(false) }
    val nameRule: (String) -> String? = { if (Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(it)) null else "Letters, digits and _; not starting with a digit" }

    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
        item {
            PCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("pockethost.yaml", style = MonoStyle.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize), modifier = Modifier.weight(1f))
                    TextButton(onClick = onEditManifest) { Text("Edit") }
                }
                when (val r = s.sourceManifest) {
                    is ManifestParser.Result.Ok -> {
                        Text("Valid. Changes apply on the next deploy.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        r.warnings.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodyMedium, color = StatusColors.degraded) }
                    }
                    is ManifestParser.Result.Error -> r.errors.forEach { Text("✕ $it", style = MaterialTheme.typography.bodyMedium, color = StatusColors.failed) }
                    null -> Unit
                }
            }
        }
        item {
            SectionHeader("Environment", trailing = {
                EnvImportButtons(pvm)
                TextButton(onClick = { newEnvName = true }) { Text("Add") }
            })
            PCard(contentPadding = PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                if (s.env.isEmpty()) Text("No variables. Manifest env values still apply.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
                s.env.forEachIndexed { i, e ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ListRow(
                        title = e.name, subtitle = e.value, monoSubtitle = true,
                        onClick = { editEnv = e.name to e.value },
                        trailing = { IconButton(onClick = { pvm.deleteEnv(e.name) }) { Icon(Icons.Outlined.Delete, "Delete") } },
                    )
                }
            }
        }
        item {
            SectionHeader("Secrets", trailing = { TextButton(onClick = { newSecret = true }) { Text("Add") } })
            PCard(contentPadding = PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                Text("Encrypted on this device and masked in logs. Values are never shown again after saving.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 10.dp))
                s.secrets.forEach { (name, updated) ->
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ListRow(
                        title = name, subtitle = "•••••••• · updated ${Fmt.ago(updated)}",
                        onClick = { secretName = name },
                        trailing = { IconButton(onClick = { pvm.deleteSecret(name) }) { Icon(Icons.Outlined.Delete, "Delete") } },
                    )
                }
            }
        }
    }

    if (newEnvName) TextPromptDialog("New variable", "Name", confirmLabel = "Next", validate = nameRule, mono = true, onConfirm = { pendingEnvName = it }, onDismiss = { newEnvName = false })
    pendingEnvName?.let { n -> TextPromptDialog("Value for $n", "Value", confirmLabel = "Save", mono = true, onConfirm = { pvm.setEnv(n, it) }, onDismiss = { pendingEnvName = null }) }
    editEnv?.let { (n, v) -> TextPromptDialog("Edit $n", "Value", initial = v, mono = true, onConfirm = { pvm.setEnv(n, it) }, onDismiss = { editEnv = null }) }
    if (newSecret) TextPromptDialog("New secret", "Name", confirmLabel = "Next", validate = nameRule, mono = true, onConfirm = { secretName = it }, onDismiss = { newSecret = false })
    secretName?.let { n -> TextPromptDialog("Value for $n", "Secret value", confirmLabel = "Save", secret = true, mono = true, onConfirm = { pvm.setSecret(n, it) }, onDismiss = { secretName = null }) }
}

@Composable
private fun FilesTab(s: ProjectViewModel.State, pvm: ProjectViewModel, onEdit: (String) -> Unit) {
    var newFile by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Source files are edited here and take effect on the next deploy.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                IconButton(onClick = { newFile = true }) { Icon(Icons.Outlined.NoteAdd, "New file") }
            }
        }
        item {
            PCard(contentPadding = PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                if (s.files.isEmpty()) Text("No files", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 12.dp))
                s.files.forEachIndexed { i, f ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ListRow(
                        title = f,
                        leading = { Icon(Icons.Outlined.Description, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { onEdit(f) },
                        trailing = { if (f != "pockethost.yaml") IconButton(onClick = { deleting = f }) { Icon(Icons.Outlined.Delete, "Delete") } },
                    )
                }
            }
        }
    }
    if (newFile) {
        TextPromptDialog(
            "New file", "Path, e.g. utils/helpers.py", confirmLabel = "Create", mono = true,
            validate = { if (it.startsWith("/") || it.split('/').any { p -> p == ".." || p.isEmpty() }) "Use a relative path without '..'" else null },
            onConfirm = { pvm.createFile(it); onEdit(it) }, onDismiss = { newFile = false },
        )
    }
    deleting?.let { f -> ConfirmDialog("Delete $f?", "The file is removed from the source. Existing deployments keep their copy.", "Delete", onConfirm = { pvm.deleteFile(f) }, onDismiss = { deleting = null }, destructive = true) }
}


