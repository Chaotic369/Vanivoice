package com.vani.app.assistant

import android.content.Context
import android.os.Environment
import com.vani.app.git.GitCore
import com.vani.app.git.GitResult
import com.vani.app.git.GitRouter
import com.vani.app.git.RepoFiles
import com.vani.app.git.RepoNames
import com.vani.app.selfpatch.GitHubRemote
import com.vani.app.selfpatch.GitHubUpdater
import com.vani.app.selfpatch.RepoOps
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Voice side of git_manage: current repo, spoken names, files and folders in a repo, the GitHub API, and long-running jobs. */
object GitVoiceTools {
    private val exec = Executors.newSingleThreadExecutor()      // slow jobs (clone, pull, push, zip): one at a time
    private val quick = Executors.newCachedThreadPool()          // files, reads, search, API calls: never wait behind a slow job
    private var job: Future<GitResult>? = null

    fun run(ctx: Context, arg: (String) -> String): GitResult {
        val action = arg("action").trim().lowercase()
        if (action == "job_status") return job?.let { if (it.isDone) it.get() else GitResult(true, "Still working on it.") }
            ?: GitResult(true, "Nothing is running.")
        val slow = action in GitRouter.long
        if (slow && job?.isDone == false) return GitResult(false, "A git job is still running. Ask me how it is going.")
        val task = (if (slow) exec else quick).submit<GitResult> {
            try { handle(ctx.applicationContext, action, arg) }
            catch (e: Exception) { GitResult(false, "Failed: ${(e.message ?: e.javaClass.simpleName).take(160)}") }
        }
        if (slow || job?.isDone != false) job = task
        return try { task.get(if (slow) 30L else 90L, TimeUnit.SECONDS) }
        catch (e: TimeoutException) { GitResult(true, "Still working in the background. Ask me how it is going.") }
    }

    private fun handle(ctx: Context, action: String, arg: (String) -> String): GitResult {
        val prefs = ctx.getSharedPreferences("git_voice", Context.MODE_PRIVATE)
        val updater = GitHubUpdater(ctx)
        val api = RepoOps(updater)
        val core = GitCore(File(ctx.filesDir, "git"), ctx.getExternalFilesDir("git-export") ?: ctx.cacheDir) { updater.token }
        val route = GitRouter.route(action)
        val yes = arg("confirmed") == "true"
        if (route == GitRouter.Route.UNKNOWN) return GitResult(false, "That action is not supported yet.")

        val listed by lazy { api.listRepos().let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }
        val remote by lazy { listed.map { it.getString("full") } }
        if (action == "repos") return GitResult(true, "You have ${remote.size} repositories.", com.vani.app.git.RepoSummary.of(listed.map {
            com.vani.app.git.RepoSummary.Info(it.getString("full"), it.optBoolean("private"), it.optString("pushed"), it.optLong("kb"))
        }))
        if (action == "create_repo") {
            val made = api.createRepo(arg("name"), arg("visibility") != "public")
            return GitResult(true, "Created ${made.getString("full")}.")
        }

        val spoken = arg("repo").ifBlank { prefs.getString("repo", "").orEmpty() }
        if (spoken.isBlank()) return GitResult(false, "Which repository?")
        // init names a new folder; everything else must match an existing repo.
        var full = spoken
        if (action != "init") {
            val localFirst = (route == GitRouter.Route.JGIT || route == GitRouter.Route.FILES) && action != "clone" && action != "set_remote"
            var hits = if (localFirst) RepoNames.match(spoken, core.locals()) else emptyList()
            if (hits.isEmpty()) hits = RepoNames.match(spoken, remote)
            if (hits.size > 1) return GitResult(false, "Which one do you mean?", hits.take(6).joinToString("\n"))
            full = hits.firstOrNull() ?: return GitResult(false, "I can't find a repository called $spoken.")
        }
        val local = full.substringAfterLast('/')

        val result = if (route == GitRouter.Route.FILES) {
            // Files work on the phone's copy. A repo that is only on GitHub is cloned first, so "read my repo" just works.
            if (local !in core.locals()) {
                val c = core.run("clone", local, url = "https://github.com/$full.git")
                if (!c.ok) return c.copy(say = "I could not clone $local first. ${c.say}")
            }
            RepoFiles(core.dir(local)).run(action, arg("path"), arg("content"), arg("find"), arg("replace"), arg("to"), arg("query"),
                arg("offset").toIntOrNull() ?: 0, arg("cursor"), arg("all") == "true", arg("deep") == "true", arg("depth").toIntOrNull() ?: 0, yes)
        } else if (route == GitRouter.Route.REMOTE) {
            GitHubRemote(api).run(action, full, arg("branch"), arg("path"), arg("content"), arg("find"), arg("replace"), arg("message"), arg("query"),
                arg("title"), arg("body"), arg("number"), arg("head"), arg("tag"), arg("method"), arg("endpoint"), arg("offset").toIntOrNull() ?: 0, arg("all") == "true", yes)
        } else if (route == GitRouter.Route.API) {
            when (action) {
                "rename_repo" -> { api.renameRepo(full, arg("name")); GitResult(true, "Renamed $local to ${arg("name")}.") }
                "delete_repo" -> if (!yes) GitResult(false, "CONFIRM: this permanently deletes $full on GitHub. Say yes to go ahead.")
                    else { api.deleteRepo(full); GitResult(true, "Deleted $full.") }
                "visibility" -> {
                    val v = arg("visibility")
                    if (v != "public" && v != "private") GitResult(false, "Public or private?")
                    else if (!yes) GitResult(false, "CONFIRM: this makes $full $v. Say yes to go ahead.")
                    else { api.setPrivate(full, v == "private"); GitResult(true, "$local is now $v.") }
                }
                "workflows" -> GitResult(true, "Workflows and recent runs for $local.", api.workflows(full).toString().take(2000))
                else -> {
                    val list = api.workflows(full).getJSONArray("workflows")
                    val all = (0 until list.length()).map { list.getJSONObject(it) }
                    val wf = all.filter { RepoNames.norm(it.getString("name")).contains(RepoNames.norm(arg("name"))) }.singleOrNull()
                    if (wf == null) GitResult(false, "Which workflow?", all.joinToString { it.getString("name") })
                    else {
                        api.runWorkflow(full, wf.getLong("id"), arg("branch").ifBlank { api.repoInfo(full).getString("branch") })
                        GitResult(true, "Started ${wf.getString("name")}.")
                    }
                }
            }
        } else {
            var path = arg("path")
            if (action == "zip_import" && !path.startsWith("/"))
                path = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), path).path
            val url = if (action == "clone" || action == "set_remote") "https://github.com/$full.git" else ""
            core.run(action, local, arg("branch"), arg("message"), path, url, yes, arg("ref"), arg("limit").toIntOrNull() ?: 0)
        }
        if (result.ok && action != "delete_repo") prefs.edit().putString("repo", if (action == "rename_repo") arg("name") else local).apply()
        return result.copy(say = "${result.say} [repo: $local]")
    }
}
