package dev.pockethost.project

import android.content.Context
import java.io.File

/**
 * The on-disk layout for every project. All of it lives in app-private internal storage, which the
 * OS encrypts with file-based encryption and which no other app can read.
 *
 * ```
 * files/projects/<id>/
 *   source/                      editable working copy (imported or created files)
 *   deployments/<deploymentId>/  immutable snapshot used to run one version
 *     app/                       working directory of the running process
 *     CHECKSUMS.sha256           integrity manifest written at deploy time
 *   deps/<depsKey>/              pip --target installs, shared by deployments with equal deps
 *   volumes/<name>/              persistent data that survives redeploys and restarts
 *   home/                        $HOME for the workload
 * cache/projects/<id>/tmp/       $TMPDIR (may be cleared by the OS)
 * ```
 */
class ProjectPaths(context: Context) {
    private val filesRoot = File(context.filesDir, "projects")
    private val cacheRoot = File(context.cacheDir, "projects")

    fun root(projectId: String) = File(filesRoot, safe(projectId))
    fun source(projectId: String) = File(root(projectId), "source")
    fun deployments(projectId: String) = File(root(projectId), "deployments")
    fun deployment(projectId: String, deploymentId: String) = File(deployments(projectId), safe(deploymentId))
    fun deploymentApp(projectId: String, deploymentId: String) = File(deployment(projectId, deploymentId), "app")
    fun depsRoot(projectId: String) = File(root(projectId), "deps")
    fun deps(projectId: String, depsKey: String) = File(depsRoot(projectId), safe(depsKey))
    fun volumes(projectId: String) = File(root(projectId), "volumes")
    fun volume(projectId: String, name: String) = File(volumes(projectId), safe(name))
    fun home(projectId: String) = File(root(projectId), "home")
    fun tmp(projectId: String) = File(cacheRoot, "${safe(projectId)}/tmp")

    fun allProjectRoots(): List<File> = filesRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()

    private fun safe(segment: String): String {
        require(segment.isNotEmpty() && SAFE.matches(segment)) { "unsafe path segment: $segment" }
        return segment
    }

    companion object {
        private val SAFE = Regex("^[A-Za-z0-9_.-]{1,80}$")
    }
}
