package dev.pockethost.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogLevel
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.ui.AppViewModel
import dev.pockethost.ui.components.EmptyState
import dev.pockethost.ui.components.Fmt
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.MetricTile
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.PrimaryButton
import dev.pockethost.ui.components.SectionHeader
import dev.pockethost.ui.components.StatePill
import dev.pockethost.ui.components.StatusDot
import dev.pockethost.ui.components.StatusStyle
import dev.pockethost.ui.theme.Dimens
import dev.pockethost.ui.theme.MonoStyle
import dev.pockethost.ui.theme.StatusColors

@Composable
fun HomeScreen(
    vm: AppViewModel,
    onOpenProject: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenProjects: () -> Unit,
    onOpenActivity: () -> Unit,
    onRequestHosting: () -> Unit,
) {
    val s by vm.home.collectAsState()
    LaunchedEffect(Unit) { vm.loadLastExitReason() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Dimens.screenPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("PocketHost", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onOpenSettings) { Icon(Icons.Outlined.Settings, contentDescription = "Settings") }
            }
        }

        item { HostingCard(s, onRequestHosting, onDisable = vm::disableHosting) }

        // Only worth the space when the previous session interrupted running workloads.
        if (s.recovered > 0) {
            item {
                PCard {
                    Text("Workloads were interrupted", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${s.recovered} workload(s) were running when PocketHost last stopped" +
                            (s.lastExitReason?.let { ": $it" } ?: "") +
                            ". They are stopped now" + if (s.hostingEnabled) " and Hosting Mode will start them again." else ".",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { SectionHeader("Services") }
        val live = s.projects.filter { it.snapshot?.state?.let { st -> st.isActive || st == WorkloadState.RETRY_WAIT || st == WorkloadState.FAILED } == true }
        if (s.projects.isEmpty()) {
            item {
                PCard {
                    EmptyState(
                        icon = Icons.Outlined.Add,
                        title = "No projects yet",
                        body = "Create one from a template or import your own code.",
                        action = { PrimaryButton("New project", onOpenProjects) },
                    )
                }
            }
        } else if (live.isEmpty()) {
            item {
                PCard {
                    Text("Nothing is running", style = MaterialTheme.typography.titleMedium)
                    Text("${s.projects.size} project(s) are stopped.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onOpenProjects, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) { Text("Open projects") }
                }
            }
        } else {
            item {
                PCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                    live.forEachIndexed { i, row ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        val snap = row.snapshot
                        ListRow(
                            title = row.project.name,
                            subtitle = buildString {
                                row.port?.let { append("127.0.0.1:$it") }
                                snap?.startedAt?.takeIf { snap.state.isServing }?.let { if (isNotEmpty()) append(" · "); append("up ${Fmt.duration(System.currentTimeMillis() - it)}") }
                                snap?.rssKb?.let { if (isNotEmpty()) append(" · "); append("${it / 1024} MB") }
                                if ((snap?.restartCount ?: 0) > 0) { if (isNotEmpty()) append(" · "); append("${snap!!.restartCount} restarts") }
                            }.ifEmpty { null },
                            leading = { StatusDot(snap?.state) },
                            trailing = { StatePill(snap?.state) },
                            onClick = { onOpenProject(row.project.id) },
                        )
                    }
                }
            }
        }

        item { SectionHeader("Device") }
        item { DeviceCard(s) }

        item { SectionHeader("Recent activity", trailing = { TextButton(onClick = onOpenActivity) { Text("All") } }) }
        if (s.events.isEmpty()) {
            item { Text("No activity yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else {
            item {
                PCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Dimens.cardPadding, vertical = 6.dp)) {
                    s.events.take(6).forEach { e ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.Top) {
                            StatusDot(
                                when (e.level) {
                                    LogLevel.ERROR -> StatusColors.failed
                                    LogLevel.WARN -> StatusColors.degraded
                                    else -> StatusColors.idle
                                },
                                size = 7.dp,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(e.message, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                                Text(Fmt.ago(e.at), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun HostingCard(s: AppViewModel.HomeState, onEnable: () -> Unit, onDisable: () -> Unit) {
    val running = s.projects.count { it.snapshot?.state?.isServing == true }
    val trouble = s.projects.count { it.snapshot?.state in setOf(WorkloadState.DEGRADED, WorkloadState.FAILED, WorkloadState.RETRY_WAIT) }

    // Truthful state: the user's intent and the actual service state are shown separately.
    val (headline, detail, color) = when {
        s.hostingEnabled && s.serviceRunning -> Triple(
            if (running == 0) "Hosting, nothing running" else "Hosting $running ${if (running == 1) "service" else "services"}",
            if (trouble > 0) "$trouble need attention" else "Keeps running while the app is closed",
            if (trouble > 0) StatusColors.degraded else StatusColors.running,
        )
        s.hostingEnabled -> Triple("Hosting is interrupted", "The background service is not running. Tap the switch to restart it.", StatusColors.failed)
        else -> Triple("Hosting is off", "Nothing runs in the background", StatusColors.idle)
    }

    PCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color, pulsing = s.hostingEnabled && s.serviceRunning && running > 0, size = 12.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(headline, style = MaterialTheme.typography.titleLarge)
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = s.hostingEnabled && s.serviceRunning,
                onCheckedChange = { on -> if (on) onEnable() else onDisable() },
            )
        }
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(12.dp))
        val net = s.network
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (netColor, netLabel) = when (net.reachability) {
                ConnectivityMonitor.Reachability.ONLINE -> StatusColors.running to "Online · ${net.transport.name.lowercase()}"
                ConnectivityMonitor.Reachability.CAPTIVE_PORTAL -> StatusColors.degraded to "Sign-in required (captive portal)"
                ConnectivityMonitor.Reachability.LIMITED -> StatusColors.degraded to "Connected, no internet"
                ConnectivityMonitor.Reachability.OFFLINE -> StatusColors.failed to "Offline · services still reachable on this device"
            }
            if (net.reachability == ConnectivityMonitor.Reachability.OFFLINE) {
                Icon(Icons.Outlined.CloudOff, null, tint = netColor, modifier = Modifier.padding(end = 10.dp))
            } else {
                StatusDot(netColor, size = 8.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text(netLabel, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            net.lanAddress?.let { Text(it, style = MonoStyle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun DeviceCard(s: AppViewModel.HomeState) {
    val r = s.resources
    PCard {
        Row(Modifier.fillMaxWidth()) {
            MetricTile(
                "Memory free",
                r?.let { "${it.availableMemoryMb} MB" } ?: "–",
                Modifier.weight(1f),
                detail = r?.let { "of ${it.totalMemoryMb} MB" + if (it.lowMemory) " · low" else "" },
                valueColor = if (r?.lowMemory == true) StatusColors.failed else androidx.compose.ui.graphics.Color.Unspecified,
            )
            MetricTile(
                "Battery",
                s.battery?.let { "${it.percent}%" } ?: "–",
                Modifier.weight(1f),
                detail = s.battery?.let { b -> (if (b.charging) "charging" else "on battery") + (b.temperatureC?.let { " · %.0f°C".format(it) } ?: "") },
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth()) {
            MetricTile(
                "Thermal",
                r?.thermal?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "–",
                Modifier.weight(1f),
                detail = "profile: ${s.profile.name.lowercase().replace('_', ' ')}",
                valueColor = when (r?.thermal?.ordinal ?: 0) {
                    in 0..1 -> androidx.compose.ui.graphics.Color.Unspecified
                    2 -> StatusColors.degraded
                    else -> StatusColors.failed
                },
            )
            MetricTile(
                "Storage free",
                s.storage?.let { Fmt.bytes(it.freeBytes) } ?: "–",
                Modifier.weight(1f),
                detail = s.storage?.let { "of ${Fmt.bytes(it.totalBytes)}" },
            )
        }
    }
}

@Suppress("unused")
private val unusedBold = FontWeight.Bold
