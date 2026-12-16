package com.vani.app.data

import android.content.Context
import com.vani.app.VaniApp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * Backs up Vani's memory to Supabase under the signed-in user (table vani_memory, row level security).
 * Sign-in restores the cloud copy first; only after that are local changes uploaded.
 */
object CloudSync {
    private const val URL = "https://fxnrugbvbfyamtrfmjea.supabase.co"
    private const val KEY = "sb_publishable_FnWYWD7C9Tvc1YNtVYQ1dA_aPwVsCmE"   // public key; RLS protects the data
    private val json = "application/json".toMediaType()
    private val http = OkHttpClient()
    private val lock = Mutex()
    private var lastSent = ""
    @Volatile var status = "Not signed in"; private set

    private fun prefs(c: Context) = c.getSharedPreferences("vani_cloud", Context.MODE_PRIVATE)

    private fun call(path: String, body: String?, token: String?, prefer: String? = null): String {
        val b = Request.Builder().url(URL + path).header("apikey", KEY)
        if (token != null) b.header("Authorization", "Bearer $token")
        if (prefer != null) b.header("Prefer", prefer)
        if (body != null) b.post(body.toRequestBody(json))
        http.newCall(b.build()).execute().use {
            val text = it.body?.string().orEmpty()
            check(it.isSuccessful) { "Cloud error ${it.code}: ${text.take(160)}" }
            return text
        }
    }

    /** Signs in with a password or the saved refresh token and returns an access token. */
    private fun token(c: Context, email: String? = null, password: String? = null): String {
        val body = buildJsonObject {
            if (email != null) { put("email", email); put("password", password.orEmpty()) }
            else put("refresh_token", SecretBox.decrypt(prefs(c).getString("refresh", null)!!) ?: error("Sign in again"))
        }
        val grant = if (email != null) "password" else "refresh_token"
        val r = AppJson.parseToJsonElement(call("/auth/v1/token?grant_type=$grant", body.toString(), null)).jsonObject
        prefs(c).edit().putString("refresh", SecretBox.encrypt(r.getValue("refresh_token").jsonPrimitive.content)).apply()
        return r.getValue("access_token").jsonPrimitive.content
    }

    suspend fun signIn(c: Context, email: String, password: String): String = withContext(Dispatchers.IO) {
        lock.withLock {
            status = runCatching {
                prefs(c).edit().putBoolean("restored", false).apply()
                val t = token(c, email.trim(), password)
                restore(c, t)
                prefs(c).edit().putBoolean("restored", true).apply()
                lastSent = ""
                "Signed in and restored"
            }.getOrElse { it.message ?: "Sign-in failed" }
        }
        sync(c)
        status
    }

    fun signOut(c: Context): String { prefs(c).edit().clear().apply(); lastSent = ""; status = "Not signed in"; return status }

    private suspend fun restore(c: Context, t: String) {
        val rows = AppJson.parseToJsonElement(call("/rest/v1/vani_memory?select=data", null, t)).jsonArray
        val data = rows.firstOrNull()?.jsonObject?.get("data") as? JsonObject ?: return
        val app = VaniApp.get(c)
        data["rules"]?.jsonArray?.forEach { app.settings.addUserRule(it.jsonPrimitive.content) }
        val have = app.repo.actions.first()
        data["actions"]?.let { el ->
            AppJson.decodeFromString<List<ActionDef>>(el.toString()).forEach { a ->
                if (have.none { it.packageName == a.packageName && it.name == a.name })
                    app.repo.saveAction(if (have.any { it.id == a.id }) a.copy(id = 0) else a)
            }
        }
        val known = app.repo.aliases.first()
        data["aliases"]?.let { el ->
            AppJson.decodeFromString<List<ContactAlias>>(el.toString()).forEach { a ->
                if (known.none { it.alias == a.alias }) app.repo.saveAlias(a)
            }
        }
        listOf("skills" to "live_skills.json", "repeats" to "live_repeats.json", "tasks" to "vani_todos.json").forEach { (k, name) ->
            val f = File(c.filesDir, name)
            if (!f.exists() || f.length() < 5) data[k]?.let { f.writeText(it.toString()) }
        }
    }

    private suspend fun sync(c: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!prefs(c).getBoolean("restored", false)) return@withLock
            runCatching {
                val app = VaniApp.get(c)
                val data = MemoryFile.build(c, app.settings.userRulesNow(), app.repo.actions.first(), app.repo.aliases.first())
                val now = data.toString()
                if (now != lastSent) {
                    val row = buildJsonArray { add(buildJsonObject { put("data", data) }) }
                    call("/rest/v1/vani_memory?on_conflict=user_id", row.toString(), token(c), "resolution=merge-duplicates")
                    lastSent = now
                }
                status = "Synced"
            }.onFailure { status = it.message ?: "Sync failed" }
        }
    }

    /** Checks for changes every 20 s and uploads only when something differs. Offline changes go up later. */
    fun start(c: Context) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (isActive) { sync(c); delay(20_000L) }
        }
    }
}
