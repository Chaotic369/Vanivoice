package com.vani.app.git

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class GitResult(val ok: Boolean, val say: String, val details: String = "")

/** The one place that decides: local git (JGit) or the GitHub API. */
object GitRouter {
    enum class Route { JGIT, API, FILES, REMOTE, UNKNOWN }
    private val local = setOf("clone", "init", "set_remote", "status", "add", "commit", "log", "diff", "branches", "create_branch",
        "switch_branch", "delete_branch", "merge", "fetch", "pull", "push", "force_push", "reset_hard", "restore", "zip_import", "zip_export",
        "tag", "tags", "push_tags", "stash", "stash_pop", "revert", "show")
    private val api = setOf("repos", "create_repo", "rename_repo", "delete_repo", "visibility", "workflows", "run_workflow")
    /** Files and folders inside a cloned repo. */
    val files = setOf("list_files", "read_file", "write_file", "append_file", "edit_file", "delete_file", "make_folder", "move_file", "search_files", "repo_map", "understand_repo")
    /** GitHub API without a clone. */
    val remote = setOf("remote_list", "remote_read", "remote_write", "remote_edit", "remote_delete", "remote_tree", "remote_search", "commits", "issues",
        "issue_create", "issue_comment", "issue_close", "prs", "pr_create", "pr_merge", "releases", "release_create", "tags_remote", "tag_create", "github_api")
    /** Slow network or disk jobs: one at a time, reported by job_status. Everything else answers at once. */
    val long = setOf("clone", "pull", "push", "force_push", "push_tags", "fetch", "zip_import", "zip_export")
    fun route(action: String) = when (action) { in local -> Route.JGIT; in api -> Route.API; in files -> Route.FILES; in remote -> Route.REMOTE; else -> Route.UNKNOWN }
}

object RepoNames {
    private val digits = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    fun norm(s: String): String {
        var t = s.lowercase()
        digits.forEachIndexed { i, w -> t = t.replace(Regex("\\b$w\\b"), "$i") }
        return t.filter { it.isLetterOrDigit() }
    }

    /** Exact matches win; otherwise every partial match is returned so the user can choose. */
    fun match(spoken: String, all: Collection<String>): List<String> {
        val clean = spoken.trim().trimEnd('/').removeSuffix(".git")
        // "owner/name" or a github.com link: the owner is compared too, because only the last part is a repo name.
        if (clean.contains('/')) {
            val parts = clean.split('/').filter { it.isNotBlank() }
            if (parts.size >= 2) {
                val owner = norm(parts[parts.size - 2]); val name = norm(parts.last())
                val full = all.filter { it.contains('/') && norm(it.substringBeforeLast('/')) == owner && norm(it.substringAfterLast('/')) == name }
                if (full.isNotEmpty()) return full
                val local = all.filter { !it.contains('/') && norm(it) == name }
                if (local.isNotEmpty()) return local
            }
            return emptyList()
        }
        val q = norm(clean)
        if (q.isEmpty()) return emptyList()
        val exact = all.filter { norm(it.substringAfterLast('/')) == q }
        return exact.ifEmpty { all.filter { norm(it.substringAfterLast('/')).contains(q) } }
    }
}

class GitCore(private val root: File, private val exportDir: File, private val token: () -> String) {
    init { root.mkdirs() }

    private val secretName = Regex("(?i).*\\.(jks|p12|keystore)$|(^|.*/)\\.env$")
    private val secretText = Regex("ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}")

    fun dir(repo: String): File {
        require(repo.matches(Regex("[A-Za-z0-9._-]+")) && repo != "." && repo != "..") { "Invalid repository name." }
        return File(root, repo)
    }

    fun locals(): List<String> = root.listFiles()?.filter { File(it, ".git").isDirectory }?.map { it.name }.orEmpty()
    private fun creds() = UsernamePasswordCredentialsProvider("x-access-token", token())
    private fun ok(say: String, details: String = "") = GitResult(true, say, details)
    private fun no(say: String, details: String = "") = GitResult(false, say, details)
    private fun ask(what: String) = no("CONFIRM: $what Say yes to go ahead.")

    fun run(action: String, repo: String, branch: String = "", message: String = "", path: String = "", url: String = "", confirmed: Boolean = false,
            ref: String = "", limit: Int = 0): GitResult = try {
        val d = dir(repo)
        when {
            action == "clone" -> if (d.exists()) no("$repo is already on the phone.") else {
                Git.cloneRepository().setURI(url).setDirectory(d).setCredentialsProvider(creds()).call().close()
                ok("Cloned $repo.")
            }
            action == "init" -> { Git.init().setDirectory(d).setInitialBranch("main").call().close(); ok("Created local repository $repo.") }
            !File(d, ".git").isDirectory -> no("$repo is not on the phone yet. Clone it first.")
            else -> Git.open(d).use { open(it, d, action, repo, branch, message, path, url, confirmed, ref, limit) }
        }
    } catch (e: Exception) {
        no("Git failed: ${(e.message ?: e.javaClass.simpleName).take(160)}")
    }

    private fun open(git: Git, d: File, action: String, repo: String, branch: String, message: String, path: String, url: String, confirmed: Boolean,
                     ref: String, limit: Int): GitResult {
        val r = git.repository
        val current = r.branch
        val target = branch.ifBlank { current }
        return when (action) {
            "set_remote" -> { git.remoteAdd().setName("origin").setUri(URIish(url)).call(); ok("Linked $repo to GitHub.") }
            "status" -> git.status().call().let { s ->
                val list = s.added.map { "added $it" } + (s.changed + s.modified).map { "changed $it" } +
                    (s.removed + s.missing).map { "deleted $it" } + s.untracked.map { "new $it" } + s.conflicting.map { "conflict $it" }
                ok("$repo on $current: ${if (list.isEmpty()) "clean" else "${list.size} changes"}.", list.take(30).joinToString("\n"))
            }
            "add", "commit" -> commit(git, d, action, repo, current, message, confirmed)
            "log" -> ok("Latest commits on $current.", git.log().setMaxCount(if (limit > 0) limit.coerceAtMost(50) else 5)
                .apply { if (path.isNotBlank()) addPath(path) }.call().joinToString("\n") { "${it.name.take(7)} ${it.shortMessage}" })
            "diff" -> ByteArrayOutputStream().let { out ->
                git.diff().setOutputStream(out).apply { if (path.isNotBlank()) setPathFilter(org.eclipse.jgit.treewalk.filter.PathFilter.create(path)) }.call()
                ok(if (out.size() == 0) "No unstaged changes." else "Diff is ready.", out.toString("UTF-8").take(8000))
            }
            "show" -> r.resolve(ref.ifBlank { "HEAD" })?.let { id ->
                val out = ByteArrayOutputStream()
                val c = org.eclipse.jgit.revwalk.RevWalk(r).use { rw ->
                    val c = rw.parseCommit(id)
                    val before = if (c.parentCount > 0) rw.parseCommit(c.getParent(0).id).tree else null
                    org.eclipse.jgit.diff.DiffFormatter(out).use { f -> f.setRepository(r); f.format(before, c.tree) }
                    c
                }
                ok("${c.name.take(7)} ${c.shortMessage}", out.toString("UTF-8").take(8000))
            } ?: no("I can't find commit ${ref.ifBlank { "HEAD" }}.")
            "tags" -> ok("Tags in $repo.", git.tagList().call().joinToString("\n") { Repository.shortenRefName(it.name) }.ifEmpty { "none" })
            "tag" -> if (ref.isBlank()) no("What should the tag be called?") else {
                git.tag().setName(ref).setAnnotated(message.isNotBlank()).apply { if (message.isNotBlank()) setMessage(message) }.call()
                ok("Tagged $ref. Say push tags to send it to GitHub.")
            }
            "push_tags" -> if (!confirmed) ask("this pushes all tags of $repo to GitHub.") else {
                git.push().setCredentialsProvider(creds()).setPushTags().call(); ok("Pushed tags of $repo.")
            }
            "stash" -> if (git.stashCreate().setIncludeUntracked(true).setWorkingDirectoryMessage(message.ifBlank { "Vani stash" }).call() == null) ok("Nothing to stash.")
                else ok("Stashed your changes. Say stash pop to bring them back.")
            "stash_pop" -> {
                val list = git.stashList().call().toList()
                if (list.isEmpty()) ok("There is no stash.") else {
                    git.stashApply().setStashRef(list[0].name).call()
                    git.stashDrop().setStashRef(0).call()
                    ok("Brought your stash back.")
                }
            }
            "revert" -> r.resolve(ref.ifBlank { "HEAD" })?.let { id ->
                val c = org.eclipse.jgit.revwalk.RevWalk(r).use { it.parseCommit(id) }
                val done = git.revert().include(c).call()
                if (done == null) no("Revert stopped on a conflict. Nothing was auto-resolved.") else ok("Reverted ${c.name.take(7)} ${c.shortMessage}.")
            } ?: no("I can't find commit ${ref.ifBlank { "HEAD" }}.")
            "branches" -> ok("You are on $current.", git.branchList().call().joinToString { Repository.shortenRefName(it.name) })
            "create_branch" -> { git.checkout().setCreateBranch(true).setName(branch).call(); ok("Created and switched to $branch.") }
            "switch_branch" -> {
                val remoteOnly = r.resolve("refs/heads/$branch") == null && r.resolve("refs/remotes/origin/$branch") != null
                val c = git.checkout().setName(branch).setCreateBranch(remoteOnly)
                if (remoteOnly) c.setStartPoint("origin/$branch")
                c.call()
                ok("Switched to $branch.")
            }
            "delete_branch" -> if (!confirmed) ask("this deletes branch $branch from $repo on the phone.") else {
                git.branchDelete().setBranchNames(branch).setForce(true).call(); ok("Deleted branch $branch.")
            }
            "merge" -> r.resolve(branch)?.let { id ->
                val m = git.merge().include(id).call()
                if (m.mergeStatus.isSuccessful) ok("Merged $branch into $current.")
                else no("Merge stopped. Nothing was auto-resolved.", m.conflicts?.keys?.joinToString("\n") ?: m.mergeStatus.toString())
            } ?: no("I can't find branch $branch.")
            "fetch" -> { git.fetch().setCredentialsProvider(creds()).call(); ok("Fetched $repo.") }
            "pull" -> git.pull().setCredentialsProvider(creds()).call().let { p ->
                if (p.isSuccessful) ok("Pulled $repo.")
                else no("Pull stopped with conflicts.", p.mergeResult?.conflicts?.keys?.joinToString("\n").orEmpty())
            }
            "push", "force_push" -> push(git, repo, target, action == "force_push", confirmed)
            "reset_hard" -> if (!confirmed) ask("this throws away all uncommitted changes in $repo.") else {
                git.reset().setMode(ResetCommand.ResetType.HARD).call(); ok("Reset $repo.")
            }
            "restore" -> if (path.isBlank()) no("Which file?") else if (!confirmed) ask("this discards your changes to $path.") else {
                git.checkout().addPath(path).call(); ok("Restored $path.")
            }
            "zip_import" -> importZip(File(path), d, confirmed)
            "zip_export" -> exportZip(d, File(exportDir, "$repo.zip"))
            else -> no("I don't know the git action $action.")
        }
    }

    private fun commit(git: Git, d: File, action: String, repo: String, branch: String, message: String, confirmed: Boolean): GitResult {
        val s = git.status().call()
        if (s.conflicting.isNotEmpty()) return no("Resolve the conflicts first.", s.conflicting.joinToString("\n"))
        val files = s.untracked + s.modified + s.added + s.changed
        val secrets = files.filter { p ->
            val f = File(d, p)
            secretName.matches(p) || (f.isFile && f.length() < 2_000_000 && secretText.containsMatchIn(f.readText()))
        }
        if (secrets.isNotEmpty()) return no("Refused: these files look secret.", secrets.joinToString("\n"))
        val big = files.filter { File(d, it).length() > 90L * 1024 * 1024 }
        if (big.isNotEmpty() && !confirmed) return ask("${big.size} file is over 90 MB.")
        if (action == "commit" && message.isBlank()) return no("What should the commit message be?")
        git.add().addFilepattern(".").call()
        git.add().setUpdate(true).addFilepattern(".").call()
        if (action == "add") return ok("Staged the changes in $repo.")
        val after = git.status().call()
        val n = after.added.size + after.changed.size + after.removed.size
        if (n == 0) return ok("Nothing to commit in $repo.")
        val c = git.commit().setMessage(message)
        if (git.repository.config.getString("user", null, "email") == null) c.setAuthor("Vani user", "vani@localhost").setCommitter("Vani user", "vani@localhost")
        c.call()
        return ok("Committed $n files on $branch.")
    }

    private fun push(git: Git, repo: String, branch: String, force: Boolean, confirmed: Boolean): GitResult {
        val known = File(root, ".pushed")
        val first = !known.exists() || repo !in known.readLines()
        if (force && !confirmed) return ask("force push overwrites $branch of $repo on GitHub.")
        if (first && !confirmed) return ask("this is my first push to $repo.")
        val results = git.push().setCredentialsProvider(creds()).setForce(force)
            .setRefSpecs(RefSpec("refs/heads/$branch:refs/heads/$branch")).call()
        val bad = results.flatMap { it.remoteUpdates }
            .filter { it.status != RemoteRefUpdate.Status.OK && it.status != RemoteRefUpdate.Status.UP_TO_DATE }
        if (bad.isNotEmpty()) return no("Push rejected: ${bad[0].status}.", bad[0].message.orEmpty())
        if (first) known.appendText("$repo\n")
        return ok("Pushed $repo to $branch.")
    }

    private fun importZip(zip: File, d: File, confirmed: Boolean): GitResult {
        if (!zip.isFile) return no("I can't find that zip file.")
        ZipFile(zip).use { z ->
            val entries = z.entries().toList().filter { !it.isDirectory }
            if (entries.size > 5000 || entries.sumOf { it.size.coerceAtLeast(0) } > 500L * 1024 * 1024) return no("That zip is too large.")
            val base = d.canonicalPath + File.separator
            val outs = entries.map { it to File(d, it.name).canonicalFile }
            if (outs.any { (_, f) -> !f.path.startsWith(base) || f.path.removePrefix(base).split(File.separator).any { p -> p.equals(".git", true) } })
                return no("Refused: the zip tries to write outside the project.")
            val over = outs.count { it.second.exists() }
            if (over > 0 && !confirmed) return ask("the zip overwrites $over existing files.")
            var total = 0L
            val buf = ByteArray(65536)
            outs.forEach { (e, f) ->
                f.parentFile?.mkdirs()
                z.getInputStream(e).use { i -> f.outputStream().use { o ->
                    while (true) {
                        val n = i.read(buf); if (n < 0) break
                        total += n; if (total > 500L * 1024 * 1024) error("Zip is too large.")
                        o.write(buf, 0, n)
                    }
                } }
            }
            return GitResult(true, "Imported ${outs.size} files, $over overwritten. Say commit when ready.")
        }
    }

    private fun exportZip(d: File, out: File): GitResult {
        out.parentFile?.mkdirs()
        ZipOutputStream(out.outputStream()).use { z ->
            d.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(f.relativeTo(d).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return ok("Exported the zip.", out.absolutePath)
    }
}
