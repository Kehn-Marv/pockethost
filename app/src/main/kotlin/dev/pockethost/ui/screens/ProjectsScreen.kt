package dev.pockethost.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Http
import androidx.compose.material.icons.outlined.Loop
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.TextSnippet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.pockethost.ui.AppViewModel
import dev.pockethost.ui.components.EmptyState
import dev.pockethost.ui.components.ListRow
import dev.pockethost.ui.components.PCard
import dev.pockethost.ui.components.PrimaryButton
import dev.pockethost.ui.components.SectionHeader
import dev.pockethost.ui.components.StatePill
import dev.pockethost.ui.components.StatusDot
import dev.pockethost.ui.components.TextPromptDialog
import dev.pockethost.ui.theme.Dimens

@Composable
fun ProjectsScreen(vm: AppViewModel, onOpenProject: (String) -> Unit) {
    val s by vm.home.collectAsState()
    var showNew by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = Dimens.screenPadding, end = Dimens.screenPadding, top = 12.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(Dimens.itemSpacing),
        ) {
            item { Text("Projects", style = MaterialTheme.typography.headlineMedium) }
            if (s.projects.isEmpty()) {
                item {
                    EmptyState(
                        icon = Icons.Outlined.Code,
                        title = "Bring your code to your phone",
                        body = "Start from a template, or import a ZIP or folder. Each project gets its own files, dependencies, environment, data volume, and logs.",
                        action = { PrimaryButton("New project", { showNew = true }, icon = Icons.Outlined.Add) },
                    )
                }
            } else {
                items(s.projects, key = { it.project.id }) { row ->
                    PCard(onClick = { onOpenProject(row.project.id) }, contentPadding = PaddingValues(horizontal = Dimens.cardPadding, vertical = 4.dp)) {
                        ListRow(
                            title = row.project.name,
                            subtitle = buildString {
                                append(row.project.runtime.replaceFirstChar { it.uppercase() })
                                append(" · ")
                                append(row.activeVersion?.let { "v$it" } ?: "not deployed")
                                row.port?.let { append(" · :$it") }
                                if (row.project.autoStart) append(" · auto-start")
                            },
                            leading = { StatusDot(row.snapshot?.state) },
                            trailing = { StatePill(row.snapshot?.state) },
                        )
                    }
                }
            }
        }
        if (s.projects.isNotEmpty()) {
            ExtendedFloatingActionButton(
                onClick = { showNew = true },
                icon = { Icon(Icons.Outlined.Add, null) },
                text = { Text("New") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            )
        }
    }

    if (showNew) NewProjectSheet(vm, onDismiss = { showNew = false }, onCreated = { showNew = false; onOpenProject(it) })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewProjectSheet(vm: AppViewModel, onDismiss: () -> Unit, onCreated: (String) -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // What the name prompt is for: a template id, or an import source.
    var pending by remember { mutableStateOf<Pending?>(null) }
    var askGit by remember { mutableStateOf(false) }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) pending = Pending.Zip(uri)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) pending = Pending.Folder(uri)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = Dimens.screenPadding).navigationBarsPadding()) {
            Text("New project", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text("Templates use only the Python standard library, so they deploy offline.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            SectionHeader("Start from a template")
            vm.templates().forEachIndexed { i, t ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ListRow(
                    title = t.title,
                    subtitle = t.description,
                    leading = { Icon(templateIcon(t.id), null, tint = MaterialTheme.colorScheme.primary) },
                    onClick = { pending = Pending.Template(t.id, t.id) },
                )
            }
            Spacer(Modifier.height(8.dp))
            SectionHeader("Import")
            ListRow(
                title = "ZIP archive",
                subtitle = "From Files, Downloads, or any storage provider",
                leading = { Icon(Icons.Outlined.FolderZip, null, tint = MaterialTheme.colorScheme.primary) },
                onClick = { zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ListRow(
                title = "Folder",
                subtitle = "Copied once into PocketHost's private storage",
                leading = { Icon(Icons.Outlined.FolderOpen, null, tint = MaterialTheme.colorScheme.primary) },
                onClick = { folderPicker.launch(null) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ListRow(
                title = "Git repository",
                subtitle = "A snapshot of a branch from GitHub, GitLab, Gitea or Bitbucket",
                leading = { Icon(Icons.Outlined.Code, null, tint = MaterialTheme.colorScheme.primary) },
                onClick = { askGit = true },
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    if (askGit) GitImportDialog(onConfirm = { url, ref -> pending = Pending.Git(url, ref) }, onDismiss = { askGit = false })

    pending?.let { p ->
        TextPromptDialog(
            title = "Name your project",
            label = "Project name",
            initial = vm.suggestName(p.suggestion()),
            confirmLabel = "Create",
            validate = { vm.validateName(it) },
            mono = true,
            onConfirm = { name ->
                when (p) {
                    is Pending.Template -> vm.createFromTemplate(p.templateId, name, onCreated)
                    is Pending.Zip -> vm.importZip(p.uri, name, onCreated)
                    is Pending.Folder -> vm.importFolder(p.uri, name, onCreated)
                    is Pending.Git -> vm.importGit(p.url, p.ref, name, onCreated)
                }
            },
            onDismiss = { pending = null },
        )
    }
}

private sealed interface Pending {
    fun suggestion(): String
    data class Template(val templateId: String, val base: String) : Pending { override fun suggestion() = base }
    data class Zip(val uri: Uri) : Pending { override fun suggestion() = nameFrom(uri, "imported") }
    data class Folder(val uri: Uri) : Pending { override fun suggestion() = nameFrom(uri, "folder") }
    data class Git(val url: String, val ref: String?) : Pending {
        override fun suggestion() = url.trimEnd('/').substringAfterLast('/').removeSuffix(".git").lowercase()
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "repo" }
    }
}

private fun nameFrom(uri: Uri, fallback: String): String {
    val raw = (uri.lastPathSegment ?: fallback).substringAfterLast('/').substringAfterLast(':').substringBeforeLast('.')
    val slug = raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-')
    return slug.ifEmpty { fallback }
}

private fun templateIcon(id: String): ImageVector = when (id) {
    "http-api" -> Icons.Outlined.Http
    "telegram-bot" -> Icons.Outlined.Send
    "worker" -> Icons.Outlined.Loop
    else -> Icons.Outlined.TextSnippet
}
