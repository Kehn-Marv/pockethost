package dev.pockethost

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pockethost.core.lifecycle.WorkloadState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real UI against the real service graph: create a project from a template, deploy,
 * accept the Hosting Mode prompt, start, see it running, read its live logs, and stop. Saves a
 * screenshot at each step to the app's external files dir (screenshots/).
 *
 * Clicks use the semantics OnClick action rather than injected touches, so system dialogs on a
 * slow emulator cannot steal the input.
 */
@RunWith(AndroidJUnit4::class)
class UiFlowTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val name = "ui-${System.nanoTime().toString(36).takeLast(5)}"

    @Before
    fun prepare() {
        // Pre-grant so the system permission dialog does not cover the UI under test.
        instrumentation.uiAutomation.executeShellCommand("pm grant dev.pockethost android.permission.POST_NOTIFICATIONS").close()
    }

    @After
    fun cleanup() = runBlocking<Unit> {
        val g = PocketHostApp.instance.graph
        g.store.projectByName(name)?.let { p ->
            g.supervisor.stop(p.id)
            g.projects.trash(p.id)
            g.projects.purge(p.id)
        }
        runCatching { g.hosting.disable("UI test finished") }
    }

    private fun shot(label: String) {
        rule.waitForIdle()
        Thread.sleep(400) // let animations settle for a clean capture
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: return
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        File(dir, "$label.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun waitText(text: String, timeoutMs: Long = 30_000, substring: Boolean = true) {
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun SemanticsNodeInteraction.click() = performSemanticsAction(SemanticsActions.OnClick)

    /** Clicks the first clickable node whose text matches exactly. */
    private fun tap(text: String) {
        waitText(text, substring = false)
        rule.onAllNodes(hasText(text, substring = false) and hasClickAction(), useUnmergedTree = false)[0].click()
    }

    @Test
    fun create_deploy_host_and_inspect_a_service_through_the_ui() {
        try {
            flow()
        } catch (t: Throwable) {
            runCatching { shot("zz-failure") }
            throw t
        }
    }

    private fun flow() {
        waitText("PocketHost")
        shot("01-home")

        tap("Projects")
        waitText("Projects")
        if (rule.onAllNodesWithText("New project").fetchSemanticsNodes().isNotEmpty()) tap("New project") else tap("New")
        waitText("HTTP API")
        shot("02-new-project-sheet")

        tap("HTTP API")
        waitText("Name your project")
        rule.onNodeWithText("Project name").performTextReplacement(name)
        tap("Create")

        // Project detail: deploy.
        waitText("Overview")
        waitText("Deploy", substring = false)
        shot("03-project-new")
        tap("Deploy")
        waitText("Start", timeoutMs = 120_000, substring = false)

        // Start: Hosting Mode is off, so PocketHost asks first.
        tap("Start")
        waitText("Turn on Hosting Mode?")
        shot("04-hosting-prompt")
        tap("Turn on and start")

        rule.waitUntil(90_000) {
            val g = PocketHostApp.instance.graph
            val id = g.store.projectByName(name)?.id ?: return@waitUntil false
            g.supervisor.snapshot(id)?.state == WorkloadState.RUNNING
        }
        waitText("Running")
        waitText("http://127.0.0.1:")
        shot("05-project-running")

        tap("Logs")
        waitText("Listening on http://127.0.0.1:", timeoutMs = 45_000)
        shot("06-logs")

        tap("Config")
        waitText("pockethost.yaml")
        shot("07-config")

        rule.onNodeWithContentDescription("Back").click()
        tap("Home")
        waitText("Hosting 1 service")
        shot("08-home-hosting")

        tap("Storage")
        waitText("Backups")
        shot("09-storage")

        tap("Activity")
        waitText("Activity")
        shot("10-activity")

        tap("Home")
        rule.onNodeWithContentDescription("Settings").click()
        waitText("Keep CPU awake")
        shot("11-settings")
        // Diagnostics is further down the lazy list; scroll it into composition first.
        rule.onNode(androidx.compose.ui.test.hasScrollAction()).performScrollToNode(hasText("Diagnostics", substring = false))
        tap("Diagnostics")
        waitText("Interpreter self-test", timeoutMs = 60_000)
        shot("12-diagnostics")
    }
}
