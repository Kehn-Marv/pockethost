package dev.pockethost.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.unit.dp
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.data.DeploymentStatus
import dev.pockethost.diagnostics.Diagnostics
import dev.pockethost.ui.AppViewModel
import dev.pockethost.ui.components.EmptyState
import dev.pockethost.ui.components.Fmt
import dev.pockethost.ui.components.KeyValue
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.Pill
import dev.pockethost.ui.components.SecondaryButton
import dev.pockethost.ui.components.SectionHeader
import dev.pockethost.ui.components.StatusDot
import dev.pockethost.ui.components.TextPromptDialog
import dev.pockethost.ui.components.TypeToConfirmDialog
import dev.pockethost.ui.theme.Dimens
import dev.pockethost.ui.theme.MonoStyle
import dev.pockethost.ui.theme.StatusColors
import kotlinx.coroutines.launch

// region Deployments

@Composable
fun DeploymentsScreen(vm: AppViewModel, onOpenProject: (String) -> Unit) {
    val deployments by vm.deployments.collectAsState()
    val home by vm.home.collectAsState()
    val active = home.projects.mapNotNull { it.project.activeDeploymentId }.toSet()
    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Deploys", style = MaterialTheme.typography.headlineMedium) }
        item {
            Text(
                "Every deploy is an immutable, checksummed snapshot. If the project is running, PocketHost restarts it on the new version and rolls back automatically when that version does not become healthy.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (deployments.isEmpty()) {
            item { EmptyState(Icons.Outlined.History, "No deploys yet", "Deploy a project to see its history here.") }
        }
        items(deployments, key = { it.first.id }) { (d, name) ->
            PCard(onClick = { onOpenProject(d.projectId) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$name  v${d.version}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    when {
                        d.id in active -> Pill("Active", StatusColors.running)
                        d.status == DeploymentStatus.READY -> Pill("Ready", StatusColors.idle)
                        d.status == DeploymentStatus.FAILED -> Pill("Failed", StatusColors.failed)
                        d.status == DeploymentStatus.INTERRUPTED -> Pill("Interrupted", StatusColors.degraded)
                        else -> Pill("Building", StatusColors.accent)
                    }
                }
                Text(Fmt.dateTime(d.createdAt), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                d.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (d.status == DeploymentStatus.FAILED) StatusColors.failed else MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

// endregion

// region Storage

@Composable
fun StorageScreen(vm: AppViewModel, onOpenProject: (String) -> Unit) {
    var data by remember { mutableStateOf<Pair<List<AppViewModel.ProjectUsage>, List<dev.pockethost.data.Project>>?>(null) }
    var purging by remember { mutableStateOf<dev.pockethost.data.Project?>(null) }
    val home by vm.home.collectAsState()
    val busy by vm.busy.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(home.projects.size, home.events.size) { data = vm.storageUsage() }

    // Backup flow: passphrase first (kept only in memory), then the system file picker.
    var backupPassphrase by remember { mutableStateOf<Pair<CharArray, Boolean>?>(null) }
    var askBackup by remember { mutableStateOf(false) }
    var restoreUri by remember { mutableStateOf<Uri?>(null) }
    val createDoc = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> val p = backupPassphrase; backupPassphrase = null; if (uri != null && p != null) vm.createBackup(uri, p.first, p.second) else p?.first?.fill(' ') }
    val openDoc = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri -> restoreUri = uri }

    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
        item { Text("Storage", style = MaterialTheme.typography.headlineMedium) }
        item {
            PCard {
                Text("Backups", style = MaterialTheme.typography.titleMedium)
                Text(
                    "An encrypted file with every project's source, data volumes and settings, protected by a passphrase you choose. " +
                        "It can be restored on any phone. Without the passphrase it cannot be opened, and PocketHost cannot recover it.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(if (busy.contains("backup")) "Working…" else "Create backup", { askBackup = true }, enabled = !busy.contains("backup") && home.projects.isNotEmpty())
                    SecondaryButton("Restore", { openDoc.launch(arrayOf("*/*")) }, enabled = !busy.contains("backup"))
                }
            }
        }
        item {
            PCard {
                val st = home.storage
                KeyValue("Device free", st?.let { "${Fmt.bytes(it.freeBytes)} of ${Fmt.bytes(it.totalBytes)}" } ?: "–")
                KeyValue("Used by projects", data?.first?.sumOf { it.total }?.let { Fmt.bytes(it) } ?: "…")
                Text(
                    "Everything lives in PocketHost's private storage, protected by Android's file-based encryption. Uninstalling PocketHost or clearing its data deletes it; export backups to keep a copy.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val usage = data?.first
        if (usage == null) {
            item { CircularProgressIndicator() }
        } else {
            item { SectionHeader("Projects") }
            items(usage, key = { it.project.id }) { u ->
                PCard(onClick = { onOpenProject(u.project.id) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(u.project.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Text(Fmt.bytes(u.total), style = MonoStyle)
                    }
                    Spacer(Modifier.height(6.dp))
                    KeyValue("Volumes (data)", Fmt.bytes(u.volumeBytes))
                    KeyValue("Source", Fmt.bytes(u.sourceBytes))
                    KeyValue("Deployments", Fmt.bytes(u.deploymentBytes))
                    KeyValue("Dependencies", Fmt.bytes(u.depsBytes))
                }
            }
            val trash = data?.second.orEmpty()
            item { SectionHeader("Trash") }
            if (trash.isEmpty()) {
                item { Text("Empty. Deleted projects stay here for 7 days.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(trash, key = { it.id }) { p ->
                PCard {
                    val left = ((p.deletedAt ?: 0) + dev.pockethost.project.ProjectManager.RECOVERY_WINDOW_MS - System.currentTimeMillis()).coerceAtLeast(0)
                    ListRow(
                        title = p.name,
                        subtitle = "Deleted ${Fmt.ago(p.deletedAt ?: 0)} · purged in ${Fmt.duration(left)}",
                        leading = { Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SecondaryButton("Restore", { vm.restore(p.id); scope.launch { data = vm.storageUsage() } })
                        TextButton(onClick = { purging = p }) { Text("Delete forever", color = StatusColors.failed) }
                    }
                }
            }
        }
    }

    purging?.let { p ->
        TypeToConfirmDialog(
            title = "Delete ${p.name} forever?",
            body = "Its source, every deployment, its data volumes and its secrets are destroyed. This cannot be undone.",
            phrase = p.name,
            confirmLabel = "Delete forever",
            onConfirm = { vm.purge(p.id); scope.launch { data = vm.storageUsage() } },
            onDismiss = { purging = null },
        )
    }
    if (askBackup) {
        PassphraseDialog(
            title = "Backup passphrase",
            body = "At least 10 characters. Write it down: a lost passphrase means a lost backup.",
            confirm = true,
            showSecretsOption = true,
            onConfirm = { pass, secrets ->
                backupPassphrase = pass to secrets
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                createDoc.launch("pockethost-$stamp.phbackup")
            },
            onDismiss = { askBackup = false },
        )
    }
    restoreUri?.let { uri ->
        PassphraseDialog(
            title = "Restore backup",
            body = "Projects are restored as new projects; nothing existing is overwritten.",
            confirm = false,
            showSecretsOption = false,
            onConfirm = { pass, _ -> vm.restoreBackup(uri, pass) },
            onDismiss = { restoreUri = null },
        )
    }
}

// endregion

// region Activity

@Composable
fun ActivityScreen(vm: AppViewModel, onOpenProject: (String) -> Unit) {
    val home by vm.home.collectAsState()
    var filter by remember { mutableStateOf("all") }
    val names = home.projects.associate { it.project.id to it.project.name }
    val events = home.events.filter {
        when (filter) {
            "problems" -> it.level == LogLevel.ERROR || it.level == LogLevel.WARN
            else -> true
        }
    }
    var failedJobs by remember { mutableStateOf<List<dev.pockethost.core.reliability.JobRecord>>(emptyList()) }
    LaunchedEffect(home.events.size) { failedJobs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.failedJobs() } }
    LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Text("Activity", style = MaterialTheme.typography.headlineMedium) }
        if (failedJobs.isNotEmpty()) {
            item { SectionHeader("Jobs needing attention") }
            items(failedJobs, key = { "job-" + it.id }) { j ->
                PCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(j.type, style = MonoStyle, modifier = Modifier.weight(1f))
                        Pill(if (j.status == dev.pockethost.core.reliability.JobStatus.DEAD_LETTER) "Gave up" else "Retrying", if (j.status == dev.pockethost.core.reliability.JobStatus.DEAD_LETTER) StatusColors.failed else StatusColors.degraded)
                    }
                    Text("${j.attempt} attempt(s) · ${j.lastErrorCategory?.name?.lowercase() ?: ""} · ${j.lastError ?: ""}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (j.status == dev.pockethost.core.reliability.JobStatus.RETRY_WAIT) {
                        Text("Next attempt ${Fmt.ago(j.availableAt).replace(" ago", "").let { if (j.availableAt > System.currentTimeMillis()) "in " + Fmt.duration(j.availableAt - System.currentTimeMillis()) else "now" }}", style = MaterialTheme.typography.labelMedium)
                    }
                    Row {
                        TextButton(onClick = { vm.retryJob(j.id) }) { Text("Retry now") }
                        TextButton(onClick = { vm.cancelJob(j.id) }) { Text("Cancel") }
                    }
                }
            }
            item { SectionHeader("Events") }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = filter == "all", onClick = { filter = "all" }, label = { Text("All") })
                FilterChip(selected = filter == "problems", onClick = { filter = "problems" }, label = { Text("Problems") })
            }
        }
        if (events.isEmpty()) item { EmptyState(Icons.Outlined.Timeline, "Nothing yet", "Deploys, restarts, crashes and hosting changes are recorded here.") }
        items(events, key = { it.id }) { e ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp).let { m -> if (e.projectId != null && names.containsKey(e.projectId)) m.then(Modifier) else m },
                verticalAlignment = Alignment.Top,
            ) {
                StatusDot(when (e.level) { LogLevel.ERROR -> StatusColors.failed; LogLevel.WARN -> StatusColors.degraded; else -> StatusColors.idle }, size = 8.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.message, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        listOfNotNull(e.projectId?.let { names[it] }, e.kind.replace('_', ' '), Fmt.dateTime(e.at)).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (e.projectId != null && names.containsKey(e.projectId)) {
                    TextButton(onClick = { onOpenProject(e.projectId) }) { Text("Open") }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

// endregion

// region Settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: AppViewModel, onBack: () -> Unit, onOpenDiagnostics: () -> Unit, onRequestHosting: () -> Unit) {
    val context = LocalContext.current
    val home by vm.home.collectAsState()
    var settings by remember { mutableStateOf(vm.settings()) }
    var unrestricted by remember { mutableStateOf(vm.isIgnoringBatteryOptimizations()) }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Settings") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            // The app Scaffold already applies the status-bar inset.
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        )
        LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
            item { SectionHeader("Hosting") }
            item {
                PCard {
                    ToggleRow("Hosting Mode", "Keep workloads running in the background with a persistent notification", home.hostingEnabled) { if (it) onRequestHosting() else vm.disableHosting() }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ToggleRow("Start on boot", "Resume Hosting Mode after the phone restarts (only if it was on)", settings.startOnBoot) {
                        vm.setStartOnBoot(it); settings = settings.copy(startOnBoot = it)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ToggleRow("Keep CPU awake", "Lets timers and workers run with the screen off. Uses more battery.", settings.keepCpuAwake) {
                        vm.setKeepCpuAwake(it); settings = settings.copy(keepCpuAwake = it)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ListRow(
                        title = "Battery optimisation",
                        subtitle = if (unrestricted) "Unrestricted" else "Optimised. Allowing unrestricted use makes background recovery more reliable.",
                        trailing = {
                            if (!unrestricted) TextButton(onClick = {
                                openBatterySettings(context)
                                unrestricted = vm.isIgnoringBatteryOptimizations()
                            }) { Text("Allow") }
                        },
                    )
                }
            }
            item { SectionHeader("Resource profile") }
            item {
                PCard {
                    Text("Limits how many workloads may run and when PocketHost refuses to start more.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ResourceProfile.entries.forEach { p ->
                            FilterChip(selected = home.profile == p, onClick = { vm.setProfile(p) }, label = { Text(p.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }) })
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val limits = dev.pockethost.core.resource.ResourceLimits.forProfile(home.profile)
                    KeyValue("Max workloads", limits.maxConcurrentWorkloads.toString())
                    KeyValue("Min free memory", "${limits.minFreeMemoryMb} MB")
                    KeyValue("Min battery", "${limits.minBatteryPercentOnUnplugged}% when unplugged")
                    KeyValue("Thermal ceiling", limits.maxThermalToStart.name.lowercase())
                }
            }
            item { SectionHeader("Relay (public access)") }
            item { RelaySettingsCard(vm) }
            item { SectionHeader("Runtimes") }
            item {
                PCard {
                    KeyValue("Python", "CPython 3.14 (embedded, official python.org Android build)")
                    KeyValue("Packages", "Pure-Python packages install with pip per project. Packages needing native code work only if an Android wheel exists.")
                }
            }
            item { SectionHeader("Security") }
            item {
                PCard {
                    KeyValue("Database", "SQLCipher (AES-256), key wrapped by the Android Keystore")
                    KeyValue("Secrets", "AES-256-GCM, bound to project and name, masked in logs")
                    KeyValue("Project files", "Android file-based encryption + app sandbox")
                    KeyValue("Isolation", "Per-process and per-directory with a file-access guard. Not a security sandbox: only run code you trust.")
                }
            }
            item {
                PCard(onClick = onOpenDiagnostics) {
                    ListRow(title = "Diagnostics", subtitle = "Runtime, storage, network, background execution, encryption and recent crashes")
                }
            }
            item {
                Text("PocketHost ${appVersion(context)} · Apache-2.0", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@Composable
private fun RelaySettingsCard(vm: AppViewModel) {
    var settings by remember { mutableStateOf<AppViewModel.RelaySettings?>(null) }
    var editUrl by remember { mutableStateOf(false) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var editGit by remember { mutableStateOf(false) }
    val tunnel by vm.tunnelStatus.collectAsState()
    LaunchedEffect(Unit) { settings = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.relaySettings() } }
    val s = settings
    PCard {
        Text(
            "To share a service publicly, PocketHost connects out to a relay you run (see docs/RELAY.md). The relay forwards traffic; it never runs your code, and authentication still happens on this phone.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        KeyValue("Relay", s?.url ?: "Not set", mono = s?.url != null)
        KeyValue("Device token", if (s?.hasToken == true) "Saved (encrypted)" else "Not set")
        KeyValue("Status", when (tunnel.phase) {
            dev.pockethost.core.tunnel.TunnelClient.Phase.CONNECTED -> if (tunnel.verified) "Connected and verified" else "Connected" + (tunnel.detail?.let { " · $it" } ?: "")
            dev.pockethost.core.tunnel.TunnelClient.Phase.DISABLED -> tunnel.detail ?: "Not in use (no public projects, or hosting is off)"
            else -> tunnel.phase.name.lowercase().replace('_', ' ') + (tunnel.detail?.let { " · $it" } ?: "")
        })
        Row {
            TextButton(onClick = { editUrl = true }) { Text(if (s?.url == null) "Set up relay" else "Change") }
            if (s?.url != null) TextButton(onClick = { vm.clearRelay(); settings = s.copy(url = null, hasToken = false) }) { Text("Remove") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ListRow(
            title = "Git access token",
            subtitle = if (s?.hasGitToken == true) "Saved (encrypted). Used for private repository imports." else "Optional, for importing private repositories",
            trailing = { TextButton(onClick = { editGit = true }) { Text(if (s?.hasGitToken == true) "Replace" else "Add") } },
        )
    }
    if (editUrl) {
        TextPromptDialog(
            title = "Relay URL", label = "wss://relay.example.com/v1/tunnel", initial = s?.url.orEmpty(), confirmLabel = "Next", mono = true,
            validate = { vm.validateRelayUrl(it) }, onConfirm = { pendingUrl = it }, onDismiss = { editUrl = false },
        )
    }
    pendingUrl?.let { url ->
        TextPromptDialog(
            title = "Device token", label = "From 'pockethost-relay new-device'", secret = true, mono = true, confirmLabel = "Save",
            onConfirm = { token -> vm.setRelay(url, token); settings = (s ?: AppViewModel.RelaySettings(null, false, false)).copy(url = url, hasToken = true) },
            onDismiss = { pendingUrl = null },
        )
    }
    if (editGit) {
        TextPromptDialog(
            title = "Git access token", label = "Read-only token", secret = true, mono = true, confirmLabel = "Save",
            onConfirm = { vm.setGitToken(it); settings = s?.copy(hasGitToken = true) }, onDismiss = { editGit = false },
        )
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun openBatterySettings(context: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

private fun appVersion(context: Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""

// endregion

// region Diagnostics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var report by remember { mutableStateOf<Diagnostics.Report?>(null) }
    var running by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { report = vm.diagnostics(); running = false }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Diagnostics") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                TextButton(onClick = { scope.launch { running = true; report = vm.diagnostics(); running = false } }, enabled = !running) { Text("Run again") }
                TextButton(onClick = {
                    report?.let {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("PocketHost diagnostics", it.asText()))
                        vm.notify("Copied. The report contains no secret values.")
                    }
                }, enabled = report != null) { Text("Copy") }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            // The app Scaffold already applies the status-bar inset.
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        )
        val r = report
        if (r == null || running) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("Running checks, including a real interpreter start…", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(Dimens.screenPadding), verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing)) {
                r.checks.groupBy { it.section }.forEach { (section, checks) ->
                    item { SectionHeader(section) }
                    item {
                        PCard(contentPadding = PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                            checks.forEachIndexed { i, c ->
                                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.Top) {
                                    StatusDot(
                                        when (c.severity) {
                                            Diagnostics.Severity.OK -> StatusColors.running
                                            Diagnostics.Severity.WARN -> StatusColors.degraded
                                            Diagnostics.Severity.FAIL -> StatusColors.failed
                                            Diagnostics.Severity.INFO -> StatusColors.idle
                                        },
                                        size = 8.dp,
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column {
                                        Text(c.title, style = MaterialTheme.typography.titleMedium)
                                        Text(c.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// endregion
