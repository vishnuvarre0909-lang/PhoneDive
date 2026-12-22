package com.phonedive.app

import android.content.Context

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

    fun set(ctx: Context, key: String, value: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(key, value).apply()
    }
}
