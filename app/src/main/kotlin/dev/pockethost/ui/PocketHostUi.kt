package dev.pockethost.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.launch
import dev.pockethost.ui.screens.ActivityScreen
import dev.pockethost.ui.screens.DeploymentsScreen
import dev.pockethost.ui.screens.DiagnosticsScreen
import dev.pockethost.ui.screens.EditorScreen
import dev.pockethost.ui.screens.HomeScreen
import dev.pockethost.ui.screens.ProjectDetailScreen
import dev.pockethost.ui.screens.ProjectsScreen
import dev.pockethost.ui.screens.SettingsScreen
import dev.pockethost.ui.screens.StorageScreen

object Routes {
    const val HOME = "home"
    const val PROJECTS = "projects"
    const val DEPLOYS = "deploys"
    const val STORAGE = "storage"
    const val ACTIVITY = "activity"
    const val SETTINGS = "settings"
    const val DIAGNOSTICS = "diagnostics"
    const val PROJECT = "project/{id}"
    const val EDITOR = "editor/{id}?path={path}"

    fun project(id: String) = "project/$id"
    fun editor(id: String, path: String) = "editor/$id?path=" + android.net.Uri.encode(path)
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab(Routes.HOME, "Home", Icons.Outlined.Dashboard),
    Tab(Routes.PROJECTS, "Projects", Icons.Outlined.Folder),
    Tab(Routes.DEPLOYS, "Deploys", Icons.Outlined.History),
    Tab(Routes.STORAGE, "Storage", Icons.Outlined.Inventory2),
    Tab(Routes.ACTIVITY, "Activity", Icons.Outlined.Timeline),
)

@Composable
fun PocketHostUi(vm: AppViewModel = viewModel()) {
    val ready by vm.ready.collectAsState()
    val startupError by vm.startupError.collectAsState()

    when {
        startupError != null -> StartupError(startupError!!)
        !ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> MainShell(vm)
    }
}

@Composable
private fun MainShell(vm: AppViewModel) {
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val hostingPrompt by vm.hostingPrompt.collectAsState()

    val snackScope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(Unit) {
        vm.reconcileHostingOnForeground()
        // The newest message replaces the current one instead of queueing behind stale ones.
        vm.messages.collect { msg ->
            snackbar.currentSnackbarData?.dismiss()
            snackScope.launch { snackbar.showSnackbar(msg) }
        }
    }

    // Android 13+: ask for notification permission when the user turns hosting on, so the
    // persistent hosting notification is visible. Hosting works either way, so turning it on never
    // waits for the answer.
    val context = androidx.compose.ui.platform.LocalContext.current
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val askNotifications: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val requestHosting: () -> Unit = {
        askNotifications()
        vm.enableHosting()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (tabs.any { it.route == route }) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = route == tab.route,
                            onClick = { nav.navigateTab(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label, style = MaterialTheme.typography.labelMedium) },
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(padding),
            enterTransition = { fadeIn() },
            exitTransition = { fadeOut() },
        ) {
            composable(Routes.HOME) {
                HomeScreen(vm, onOpenProject = { nav.navigate(Routes.project(it)) }, onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                    onOpenProjects = { nav.navigateTab(Routes.PROJECTS) }, onOpenActivity = { nav.navigateTab(Routes.ACTIVITY) }, onRequestHosting = requestHosting)
            }
            composable(Routes.PROJECTS) { ProjectsScreen(vm, onOpenProject = { nav.navigate(Routes.project(it)) }) }
            composable(Routes.DEPLOYS) { DeploymentsScreen(vm, onOpenProject = { nav.navigate(Routes.project(it)) }) }
            composable(Routes.STORAGE) { StorageScreen(vm, onOpenProject = { nav.navigate(Routes.project(it)) }) }
            composable(Routes.ACTIVITY) { ActivityScreen(vm, onOpenProject = { nav.navigate(Routes.project(it)) }) }
            composable(Routes.SETTINGS) { SettingsScreen(vm, onBack = { nav.popBackStack() }, onOpenDiagnostics = { nav.navigate(Routes.DIAGNOSTICS) }, onRequestHosting = requestHosting) }
            composable(Routes.DIAGNOSTICS) { DiagnosticsScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.PROJECT, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
                val id = entry.arguments?.getString("id") ?: return@composable
                ProjectDetailScreen(vm, id, onBack = { nav.popBackStack() }, onEdit = { path -> nav.navigate(Routes.editor(id, path)) })
            }
            composable(
                Routes.EDITOR,
                arguments = listOf(navArgument("id") { type = NavType.StringType }, navArgument("path") { type = NavType.StringType; defaultValue = "" }),
            ) { entry ->
                val id = entry.arguments?.getString("id") ?: return@composable
                val path = entry.arguments?.getString("path").orEmpty()
                EditorScreen(id, path, onBack = { nav.popBackStack() })
            }
        }
    }

    if (hostingPrompt != null) {
        val projectId = hostingPrompt!!
        AlertDialog(
            onDismissRequest = { vm.dismissHostingPrompt() },
            title = { Text("Turn on Hosting Mode?") },
            text = {
                Text(
                    "Workloads run only while Hosting Mode keeps PocketHost alive in the background. " +
                        "Android shows a persistent notification while it is on, and you can stop it from there at any time.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askNotifications()
                    vm.enableHostingAndStart(projectId)
                }) { Text("Turn on and start") }
            },
            dismissButton = { TextButton(onClick = { vm.dismissHostingPrompt() }) { Text("Not now") } },
        )
    }
}

private fun NavHostController.navigateTab(route: String) {
    navigate(route) {
        popUpTo(Routes.HOME) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun StartupError(message: String) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
        Text("PocketHost could not start", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "The encrypted database or its key could not be opened. Your data has not been modified.",
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(12.dp))
        Text(message, style = dev.pockethost.ui.theme.MonoStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
