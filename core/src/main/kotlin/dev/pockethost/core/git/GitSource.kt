package dev.pockethost.core.git

import java.net.URI
import java.net.URLEncoder

/**
 * Resolves a Git repository URL into a snapshot-archive download.
 *
 * PocketHost imports a *snapshot* of one branch, tag, or commit through the hosting service's
 * archive endpoint rather than speaking the Git wire protocol. That covers the common hosts with a
 * single resumable HTTPS download and no Git implementation in the app. It does not import history,
 * and a server with no archive API (plain `git http-backend`) is not supported. Both limits are
 * stated in the docs and in the error messages below.
 */
object GitSource {

    enum class Host { GITHUB, GITLAB, GITEA, BITBUCKET }

    data class Spec(
        val host: Host,
        /** Scheme + authority, e.g. `https://gitlab.example.com`. */
        val origin: String,
        val owner: String,
        val repo: String,
        /** Branch, tag, or commit. Null means the repository's default branch. */
        val ref: String?,
    ) {
        val display: String get() = "$owner/$repo" + (ref?.let { "@$it" } ?: "")
    }

    sealed interface Parsed {
        data class Ok(val spec: Spec) : Parsed
        data class Unsupported(val reason: String) : Parsed
    }

    fun parse(url: String, ref: String? = null): Parsed {
        val trimmed = url.trim()
        val normalized = when {
            trimmed.startsWith("git@") -> {
                // git@github.com:owner/repo.git -> https://github.com/owner/repo
                val hostPart = trimmed.removePrefix("git@").substringBefore(':')
                val path = trimmed.substringAfter(':')
                "https://$hostPart/$path"
            }
            trimmed.startsWith("http://") -> return Parsed.Unsupported("Use an https:// URL; PocketHost does not download code over plain HTTP")
            trimmed.startsWith("https://") -> trimmed
            else -> "https://$trimmed"
        }
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return Parsed.Unsupported("Not a valid URL")
        val host = uri.host?.lowercase() ?: return Parsed.Unsupported("URL has no host")
        val origin = "https://" + uri.rawAuthority
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return Parsed.Unsupported("Expected a URL like https://$host/owner/repo")

        // Branch/tag embedded in a web URL (…/tree/<ref>, …/-/tree/<ref>, …/src/branch/<ref>).
        fun refAfter(marker: String, skip: Int = 1): String? {
            val i = segments.indexOf(marker)
            return if (i >= 0 && segments.size > i + skip) segments.drop(i + skip).joinToString("/") else null
        }

        val kind = when {
            host == "github.com" || host == "www.github.com" -> Host.GITHUB
            host == "bitbucket.org" -> Host.BITBUCKET
            host == "codeberg.org" || host.contains("gitea") || host.contains("forgejo") -> Host.GITEA
            host == "gitlab.com" || host.contains("gitlab") -> Host.GITLAB
            else -> return Parsed.Unsupported(
                "$host is not a recognised Git host. Supported: GitHub, GitLab (including self-managed hosts with 'gitlab' in the name), Gitea/Forgejo/Codeberg, Bitbucket. Otherwise download a ZIP and import it.",
            )
        }

        return when (kind) {
            Host.GITLAB -> {
                // GitLab supports nested groups: everything before "/-/" (or the end) is the project path.
                val dash = segments.indexOf("-")
                val projectSegs = if (dash >= 0) segments.subList(0, dash) else segments
                if (projectSegs.size < 2) return Parsed.Unsupported("Expected https://$host/group/project")
                val repo = projectSegs.last().removeSuffix(".git")
                val owner = projectSegs.dropLast(1).joinToString("/")
                Parsed.Ok(Spec(kind, origin, owner, repo, ref ?: refAfter("tree")))
            }
            Host.GITEA -> Parsed.Ok(Spec(kind, origin, segments[0], segments[1].removeSuffix(".git"), ref ?: refAfter("branch") ?: refAfter("tag") ?: refAfter("commit")))
            Host.GITHUB -> Parsed.Ok(Spec(kind, origin, segments[0], segments[1].removeSuffix(".git"), ref ?: refAfter("tree")))
            Host.BITBUCKET -> Parsed.Ok(Spec(kind, origin, segments[0], segments[1].removeSuffix(".git"), ref ?: refAfter("src")?.substringBefore('/')))
        }
    }

    /** The archive URL. GitHub's and GitLab's APIs resolve a null ref to the default branch. */
    fun archiveUrl(spec: Spec, resolvedRef: String? = spec.ref): String {
        val o = spec.owner
        val r = spec.repo
        return when (spec.host) {
            Host.GITHUB -> "https://api.github.com/repos/$o/$r/zipball" + (resolvedRef?.let { "/" + enc(it) } ?: "")
            Host.GITLAB -> "${spec.origin}/api/v4/projects/${enc("$o/$r")}/repository/archive.zip" + (resolvedRef?.let { "?sha=" + enc(it) } ?: "")
            Host.GITEA -> "${spec.origin}/api/v1/repos/$o/$r/archive/${enc(resolvedRef ?: error("Gitea needs a resolved ref"))}.zip"
            Host.BITBUCKET -> "https://bitbucket.org/$o/$r/get/${enc(resolvedRef ?: "HEAD")}.zip"
        }
    }

    /** Gitea's archive endpoint needs a concrete ref; this API URL reports the default branch. */
    fun defaultBranchUrl(spec: Spec): String? = when (spec.host) {
        Host.GITEA -> "${spec.origin}/api/v1/repos/${spec.owner}/${spec.repo}"
        else -> null
    }

    /** HTTP headers for a private repository, using each host's token convention. */
    fun authHeaders(spec: Spec, token: String?): Map<String, String> {
        if (token.isNullOrBlank()) return emptyMap()
        return when (spec.host) {
            Host.GITHUB -> mapOf("Authorization" to "Bearer $token", "X-GitHub-Api-Version" to "2022-11-28")
            Host.GITLAB -> mapOf("PRIVATE-TOKEN" to token)
            Host.GITEA -> mapOf("Authorization" to "token $token")
            Host.BITBUCKET -> mapOf("Authorization" to "Bearer $token")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
}
