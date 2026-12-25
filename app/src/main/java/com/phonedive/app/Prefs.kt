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
    const val KEY_SPEAK = "speak"           // "1" = say the answer out loud
    const val KEY_STATS = "last_stats"     // how long the last task took
    const val KEY_LAST = "last_result"     // last task / result, shown in the app

    // Any OpenAI-compatible endpoint works. OpenRouter lets you pick many vision models.
    const val DEF_URL = "https://openrouter.ai/api/v1"
    const val DEF_MODEL = "google/gemini-3.8-flash"

    fun get(ctx: Context, key: String, def: String = ""): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(key, def) ?: def

    /** Old installs saved a model that OpenRouter removed; move them to the new default. */
    fun model(ctx: Context): String {
        val m = get(ctx, KEY_MODEL, DEF_MODEL)
        return if (m.isBlank() || m == "google/gemini-2.5-flash") DEF_MODEL else m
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
