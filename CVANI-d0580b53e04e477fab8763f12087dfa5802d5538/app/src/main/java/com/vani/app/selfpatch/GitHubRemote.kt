package com.vani.app.selfpatch

import com.vani.app.git.GitResult
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64

/**
 * The rest of the GitHub API, straight on GitHub with no clone: files and folders (read, create, edit, delete),
 * code search, commits, issues, pull requests, releases, tags, and a guarded raw call for anything else.
 */
class GitHubRemote(private val ops: RepoOps) {
    companion object {
        const val PAGE = 12_000
        /** Paths the raw call may reach. Anything else is refused, so a spoken request can never point it somewhere odd. */
        private val RAW_OK = Regex("^/(repos/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+|user|search|users/[A-Za-z0-9-]+|orgs/[A-Za-z0-9._-]+|gists|notifications|rate_limit)([/?].*)?$")
        private val SECRET_NAME = Regex("(?i).*\\.(jks|p12|keystore)$|(^|.*/)\\.env$")
        private val SECRET_TEXT = Regex("ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}")

        fun checkPath(p: String): String {
            val t = p.trim().trim('/')
            require(!t.contains("..") && !t.contains("//") && t.none { it == '\\' || it.isISOControl() }) { "Invalid path." }
            return t
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        fun encPath(p: String) = checkPath(p).split('/').joinToString("/") { enc(it) }
        fun isRawAllowed(path: String) = !path.contains("..") && RAW_OK.matches(path)
    }

    private fun ok(say: String, details: String = "") = GitResult(true, say, details)
    private fun no(say: String, details: String = "") = GitResult(false, say, details)
    private fun get(path: String) = ops.request("GET", path)
    private fun refQ(ref: String) = if (ref.isBlank()) "" else "?ref=${enc(RepoOps.checkBranch(ref))}"

    private fun missing(e: RuntimeException) = e.message?.startsWith("HTTP 404") == true

    fun run(action: String, full: String, branch: String = "", path: String = "", content: String = "", find: String = "", replace: String = "",
            message: String = "", query: String = "", title: String = "", body: String = "", number: String = "", head: String = "", tag: String = "",
            method: String = "", endpoint: String = "", offset: Int = 0, all: Boolean = false, confirmed: Boolean = false): GitResult = try {
        RepoOps.checkRepo(full)
        when (action) {
            "remote_list" -> list(full, path, branch)
            "remote_read" -> read(full, path, branch, offset)
            "remote_write" -> write(full, path, content, message, branch)
            "remote_edit" -> edit(full, path, find, replace, message, branch, all)
            "remote_delete" -> delete(full, path, message, branch, confirmed)
            "remote_tree" -> tree(full, branch)
            "remote_search" -> search(full, query)
            "commits" -> commits(full, branch)
            "issues" -> issues(full)
            "issue_create" -> if (title.isBlank()) no("What is the issue title?") else
                created("issue", ops.request("POST", "/repos/$full/issues", JSONObject().put("title", title).put("body", body)))
            "issue_comment" -> if (number.isBlank() || body.isBlank()) no("Which issue number, and what should the comment say?") else
                { ops.request("POST", "/repos/$full/issues/${num(number)}/comments", JSONObject().put("body", body)); ok("Commented on #${num(number)}.") }
            "issue_close" -> if (number.isBlank()) no("Which issue number?") else
                { ops.request("PATCH", "/repos/$full/issues/${num(number)}", JSONObject().put("state", "closed")); ok("Closed #${num(number)}.") }
            "prs" -> prs(full)
            "pr_create" -> if (title.isBlank() || head.isBlank()) no("I need a title and the branch to merge from.") else
                created("pull request", ops.request("POST", "/repos/$full/pulls", JSONObject().put("title", title).put("body", body).put("head", RepoOps.checkBranch(head))
                    .put("base", RepoOps.checkBranch(branch.ifBlank { ops.repoInfo(full).getString("branch") }))))
            "pr_merge" -> if (number.isBlank()) no("Which pull request number?") else if (!confirmed) no("CONFIRM: this merges pull request #${num(number)} in $full. Say yes to go ahead.") else
                { ops.request("PUT", "/repos/$full/pulls/${num(number)}/merge", JSONObject().put("merge_method", "merge")); ok("Merged #${num(number)}.") }
            "releases" -> releases(full)
            "release_create" -> if (tag.isBlank()) no("What is the tag name?") else
                created("release", ops.request("POST", "/repos/$full/releases", JSONObject().put("tag_name", tag).put("name", title.ifBlank { tag }).put("body", body)
                    .apply { if (branch.isNotBlank()) put("target_commitish", RepoOps.checkBranch(branch)) }))
            "tags_remote" -> tags(full)
            "tag_create" -> if (tag.isBlank()) no("What is the tag name?") else tagCreate(full, tag, branch)
            "github_api" -> raw(method, endpoint, body, confirmed)
            else -> no("I don't know the GitHub action $action.")
        }
    } catch (e: IllegalArgumentException) {
        no(e.message ?: "Invalid input.")
    } catch (e: RuntimeException) {
        no("GitHub failed: ${(e.message ?: e.javaClass.simpleName).take(200)}")
    }

    private fun num(n: String): Int = n.filter { it.isDigit() }.toIntOrNull() ?: throw IllegalArgumentException("That is not an issue or pull request number.")

    private fun created(what: String, json: String): GitResult {
        val o = JSONObject(json)
        return ok("Created $what #${o.optInt("number")}.".replace(" #0", ""), o.optString("html_url"))
    }

    // ---- files ----

    private fun list(full: String, path: String, branch: String): GitResult {
        val p = checkPath(path)
        val raw = get("/repos/$full/contents${if (p.isEmpty()) "" else "/" + encPath(p)}${refQ(branch)}")
        if (!raw.trimStart().startsWith("[")) return no("${p.ifEmpty { "." }} is a file, not a folder. Use remote_read.")
        val a = JSONArray(raw)
        val lines = (0 until a.length()).map { a.getJSONObject(it) }
            .sortedWith(compareBy({ it.optString("type") != "dir" }, { it.optString("name").lowercase() }))
            .joinToString("\n") { if (it.optString("type") == "dir") it.optString("name") + "/" else "${it.optString("name")} (${it.optLong("size")} B)" }
        return ok("${p.ifEmpty { "." }}: ${a.length()} entries on GitHub.", lines)
    }

    private data class Remote(val bytes: ByteArray, val sha: String)

    private fun fetch(full: String, p: String, branch: String): Remote {
        val o = JSONObject(get("/repos/$full/contents/${encPath(p)}${refQ(branch)}"))
        if (o.optString("type") != "file") throw IllegalArgumentException("$p is a folder. Use remote_list.")
        val sha = o.getString("sha")
        val inline = o.optString("content").replace("\n", "")
        val bytes = if (inline.isNotEmpty()) Base64.getDecoder().decode(inline)
        else if (o.optLong("size") == 0L) ByteArray(0)
        else Base64.getDecoder().decode(JSONObject(get("/repos/$full/git/blobs/$sha")).getString("content").replace("\n", ""))   // files over 1 MB come as blobs
        return Remote(bytes, sha)
    }

    private fun read(full: String, path: String, branch: String, offset: Int): GitResult {
        if (path.isBlank()) return no("Which file?")
        val p = checkPath(path)
        val r = fetch(full, p, branch)
        if (r.bytes.take(4096).any { it == 0.toByte() }) return no("$p is not a text file (${r.bytes.size} bytes).")
        val text = String(r.bytes, Charsets.UTF_8)
        val o = offset.coerceIn(0, text.length)
        val end = minOf(text.length, o + PAGE)
        val head = "$p on GitHub: ${text.count { it == '\n' } + 1} lines, ${text.length} chars, showing $o to $end."
        return if (end < text.length) ok("$head MORE: call remote_read again with offset=$end.", text.substring(o, end)) else ok(head, text.substring(o, end))
    }

    private fun guard(p: String, text: String): GitResult? {
        if (SECRET_NAME.matches(p)) return no("Refused: $p looks like a secret file.")
        if (SECRET_TEXT.containsMatchIn(text)) return no("Refused: that text contains a GitHub token.")
        if (text.length > 900_000) return no("That is too big to write in one call.")
        return null
    }

    private fun put(full: String, p: String, bytes: ByteArray, message: String, branch: String, sha: String?): String {
        val b = JSONObject().put("message", message).put("content", Base64.getEncoder().encodeToString(bytes))
        if (branch.isNotBlank()) b.put("branch", RepoOps.checkBranch(branch))
        if (sha != null) b.put("sha", sha)
        return ops.request("PUT", "/repos/$full/contents/${encPath(p)}", b)
    }

    private fun write(full: String, path: String, content: String, message: String, branch: String): GitResult {
        if (path.isBlank()) return no("Which file?")
        val p = checkPath(path)
        guard(p, content)?.let { return it }
        val old = try { fetch(full, p, branch) } catch (e: RuntimeException) { if (missing(e)) null else throw e }
        put(full, p, content.toByteArray(Charsets.UTF_8), message.ifBlank { "${if (old == null) "Add" else "Update"} $p" }, branch, old?.sha)
        return ok("${if (old == null) "Created" else "Overwrote"} $p on GitHub${if (branch.isNotBlank()) " ($branch)" else ""}. One commit made.")
    }

    private fun edit(full: String, path: String, find: String, replace: String, message: String, branch: String, all: Boolean): GitResult {
        if (path.isBlank()) return no("Which file?")
        if (find.isEmpty()) return no("What text should I replace?")
        val p = checkPath(path)
        val r = fetch(full, p, branch)
        val text = String(r.bytes, Charsets.UTF_8)
        var from = find; var into = replace
        var n = count(text, from)
        if (n == 0 && text.contains("\r\n") && !find.contains("\r\n")) { from = find.replace("\n", "\r\n"); into = replace.replace("\n", "\r\n"); n = count(text, from) }
        if (n == 0) return no("I can't find that text in $p. Read the file again and copy the exact lines.")
        if (n > 1 && !all) return no("That text appears $n times in $p. Add more surrounding lines, or set all=true.")
        val out = if (all) text.replace(from, into) else text.replaceFirst(from, into)
        guard(p, out)?.let { return it }
        put(full, p, out.toByteArray(Charsets.UTF_8), message.ifBlank { "Edit $p" }, branch, r.sha)
        return ok("Edited $p on GitHub: $n replacement${if (n == 1) "" else "s"}. One commit made.")
    }

    private fun count(t: String, s: String): Int { var c = 0; var i = t.indexOf(s); while (i >= 0) { c++; i = t.indexOf(s, i + s.length) }; return c }

    private fun delete(full: String, path: String, message: String, branch: String, confirmed: Boolean): GitResult {
        if (path.isBlank()) return no("Which file?")
        val p = checkPath(path)
        if (!confirmed) return no("CONFIRM: this deletes $p from $full on GitHub with a commit. Say yes to go ahead.")
        val r = fetch(full, p, branch)
        val b = JSONObject().put("message", message.ifBlank { "Delete $p" }).put("sha", r.sha)
        if (branch.isNotBlank()) b.put("branch", RepoOps.checkBranch(branch))
        ops.request("DELETE", "/repos/$full/contents/${encPath(p)}", b)
        return ok("Deleted $p on GitHub. For a whole folder, clone the repo and use delete_file then commit and push.")
    }

    private fun tree(full: String, branch: String): GitResult {
        val b = branch.ifBlank { ops.repoInfo(full).getString("branch") }
        val all = ops.paths(full, b).sorted()
        return ok("${all.size} paths on $b.", all.take(400).joinToString("\n") + if (all.size > 400) "\n... ${all.size - 400} more, use remote_list on a folder." else "")
    }

    private fun search(full: String, query: String): GitResult {
        if (query.isBlank()) return no("What should I search for?")
        val a = JSONObject(get("/search/code?q=${enc("$query repo:$full")}&per_page=20")).getJSONArray("items")
        return if (a.length() == 0) ok("No code matches for \"$query\".")
        else ok("${a.length()} files match \"$query\".", (0 until a.length()).joinToString("\n") { a.getJSONObject(it).optString("path") })
    }

    // ---- history, issues, pull requests, releases ----

    private fun commits(full: String, branch: String): GitResult {
        val a = JSONArray(get("/repos/$full/commits?per_page=15${if (branch.isBlank()) "" else "&sha=" + enc(RepoOps.checkBranch(branch))}"))
        return ok("Latest ${a.length()} commits.", (0 until a.length()).joinToString("\n") {
            val c = a.getJSONObject(it); "${c.optString("sha").take(7)} ${c.getJSONObject("commit").optString("message").lineSequence().first().take(90)}"
        })
    }

    private fun issues(full: String): GitResult {
        val a = JSONArray(get("/repos/$full/issues?state=open&per_page=20"))
        val rows = (0 until a.length()).map { a.getJSONObject(it) }.filter { !it.has("pull_request") }
        return ok("${rows.size} open issues.", rows.joinToString("\n") { "#${it.optInt("number")} ${it.optString("title").take(90)}" })
    }

    private fun prs(full: String): GitResult {
        val a = JSONArray(get("/repos/$full/pulls?state=open&per_page=20"))
        return ok("${a.length()} open pull requests.", (0 until a.length()).joinToString("\n") {
            val x = a.getJSONObject(it); "#${x.optInt("number")} ${x.optString("title").take(80)} (${x.getJSONObject("head").optString("ref")} to ${x.getJSONObject("base").optString("ref")})"
        })
    }

    private fun releases(full: String): GitResult {
        val a = JSONArray(get("/repos/$full/releases?per_page=10"))
        return ok("${a.length()} releases.", (0 until a.length()).joinToString("\n") { val x = a.getJSONObject(it); "${x.optString("tag_name")} ${x.optString("name")}" })
    }

    private fun tags(full: String): GitResult {
        val a = JSONArray(get("/repos/$full/tags?per_page=30"))
        return ok("${a.length()} tags.", (0 until a.length()).joinToString("\n") { a.getJSONObject(it).optString("name") })
    }

    private fun tagCreate(full: String, tag: String, branch: String): GitResult {
        val b = branch.ifBlank { ops.repoInfo(full).getString("branch") }
        val sha = JSONObject(get("/repos/$full/git/ref/heads/${RepoOps.checkBranch(b)}")).getJSONObject("object").getString("sha")
        ops.request("POST", "/repos/$full/git/refs", JSONObject().put("ref", "refs/tags/${RepoOps.checkBranch(tag)}").put("sha", sha))
        return ok("Tagged $b as $tag.")
    }

    // ---- anything else in the GitHub API ----

    private fun raw(method: String, endpoint: String, body: String, confirmed: Boolean): GitResult {
        val m = method.uppercase().ifBlank { "GET" }
        if (m !in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) return no("Method must be GET, POST, PUT, PATCH or DELETE.")
        val path = "/" + endpoint.trim().trimStart('/')
        if (!isRawAllowed(path)) return no("That endpoint is not allowed. Use /repos/owner/name/..., /user, /search, /users/..., /orgs/..., /gists or /notifications.")
        if (m != "GET" && !confirmed) return no("CONFIRM: this sends $m $path to GitHub. Say yes to go ahead.")
        val json = if (body.isBlank()) null else try { JSONObject(body) } catch (e: Exception) { return no("The body is not valid JSON.") }
        val out = ops.request(m, path, json)
        return ok("GitHub answered $m $path.", out.take(PAGE))
    }
}
