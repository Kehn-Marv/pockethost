package dev.pockethost.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pockethost.PocketHostApp
import dev.pockethost.ui.EditorViewModel
import dev.pockethost.ui.theme.MonoStyle

/**
 * A deliberately simple code editor: monospace, no soft wrap, no autocorrect. It is for quick fixes
 * on the phone, not a replacement for a desktop editor.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(projectId: String, path: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val evm: EditorViewModel = viewModel(key = "edit-$projectId-$path") {
        EditorViewModel(context.applicationContext as PocketHostApp, projectId, path)
    }
    val loaded by evm.content.collectAsState()
    val status by evm.status.collectAsState()
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(loaded) { if (text == null && loaded != null) text = loaded }
    val dirty = text != null && loaded != null && text != loaded

    Column(Modifier.fillMaxSize().imePadding()) {
        TopAppBar(
            title = {
                Column {
                    Text(path, style = MonoStyle.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize))
                    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = { TextButton(onClick = { text?.let { evm.save(it) {} } }, enabled = dirty) { Text("Save") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            // The app Scaffold already applies the status-bar inset.
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        )
        val current = text
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState()),
            ) {
                BasicTextField(
                    value = current,
                    onValueChange = { text = it },
                    textStyle = MonoStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                )
            }
        }
    }
}
