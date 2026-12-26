package com.phonedive.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Simple settings storage (API key, server URL, model). */
object Prefs {
    private const val NAME = "phonedive"

    const val KEY_API = "api_key"
    const val KEY_URL = "base_url"
    const val KEY_MODEL = "model"
    const val KEY_BUBBLE = "show_bubble"   // "1" = show the floating mic button
    const val KEY_BUBBLE_X = "bubble_x"
    const val KEY_BUBBLE_Y = "bubble_y"
    const val KEY_HANDS_FREE = "hands_free" // "1" = always listening for "Dive …"
    const val KEY_SPEAK = "speak_answers"   // "1" = say answers out loud (off unless you turn it on)
    const val KEY_VOICE = "voice_language" // "en-IN" or "te-IN"
    const val KEY_STATS = "last_stats"     // how long the last task took
    const val KEY_CONTACTS_ASKED = "contacts_asked"
    const val KEY_LAST = "last_result"     // last task / result, shown in the app

    // Google Gemini is the default: its keys are free. Any OpenAI-compatible server works too.
    const val DEF_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
    const val DEF_MODEL = "gemini-3.5-flash-lite"
    const val OPENROUTER_URL = "https://openrouter.ai/api/v1"
    const val OPENROUTER_MODEL = "google/gemini-3.8-flash"

    fun get(ctx: Context, key: String, def: String = ""): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(key, def) ?: def

    fun url(ctx: Context): String = get(ctx, KEY_URL).ifBlank { DEF_URL }

    /** Old installs saved a model that OpenRouter removed; move them to its replacement. */
    fun model(ctx: Context): String {
        val m = get(ctx, KEY_MODEL)
        return when {
            url(ctx).contains("openrouter.ai") && (m.isBlank() || m == "google/gemini-2.5-flash") -> OPENROUTER_MODEL
            m.isBlank() -> DEF_MODEL
            else -> m
        }
    }

    /** Saves the AI settings, and picks the matching server when the key clearly belongs to the other one. */
    fun saveAi(ctx: Context, key: String, server: String, model: String) {
        val k = key.trim()
        var u = server.trim().ifEmpty { DEF_URL }
        var m = model.trim()
        if (k.startsWith("sk-or-") && u.contains("googleapis.com")) {
            u = OPENROUTER_URL; m = OPENROUTER_MODEL
        } else if (k.startsWith("AIza") && u.contains("openrouter.ai")) {
            u = DEF_URL; m = DEF_MODEL
        }
        if (m.isEmpty()) m = if (u.contains("openrouter.ai")) OPENROUTER_MODEL else DEF_MODEL
        set(ctx, KEY_API, k)
        set(ctx, KEY_URL, u)
        set(ctx, KEY_MODEL, m)
    }

    /** Someone who never added a key still has the old OpenRouter defaults saved: give them the new ones. */
    fun updateDefaults(ctx: Context) {
        if (get(ctx, KEY_API).isBlank() && get(ctx, KEY_URL).trimEnd('/') == OPENROUTER_URL) {
            set(ctx, KEY_URL, DEF_URL)
            set(ctx, KEY_MODEL, DEF_MODEL)
        }
    }

    /** Tasks you gave before, newest first. */
    fun recent(ctx: Context): List<String> = try {
        val a = JSONArray(get(ctx, "recent", "[]"))
        (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) { emptyList() }

    fun addRecent(ctx: Context, task: String) {
        val t = task.trim().take(200)
        if (t.isEmpty()) return
        val all = (listOf(t) + recent(ctx).filter { !it.equals(t, ignoreCase = true) }).take(8)
        set(ctx, "recent", JSONArray(all).toString())
    }

    /** Your own shortcuts: a short name, and the task it stands for. */
    fun shortcuts(ctx: Context): List<Pair<String, String>> = try {
        val a = JSONArray(get(ctx, "shortcuts", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("name") to o.getString("task") } }
    } catch (_: Exception) { emptyList() }

    fun saveShortcuts(ctx: Context, list: List<Pair<String, String>>) {
        val a = JSONArray()
        for ((n, t) in list) a.put(JSONObject().put("name", n).put("task", t))
        set(ctx, "shortcuts", a.toString())
    }

    private fun plain(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ").trim()

    /** "study mode" or "start study mode" → the full task; anything else stays as it is. */
    fun expand(ctx: Context, said: String): String {
        val s = plain(said)
        return shortcuts(ctx).firstOrNull { (n, _) ->
            val p = plain(n)
            p.isNotEmpty() && (s == p || s == "start $p" || s == "run $p")
        }?.second ?: said
    }

    fun set(ctx: Context, key: String, value: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(key, value).apply()
    }
}
