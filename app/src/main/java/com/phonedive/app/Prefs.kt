package com.phonedive.app

import android.content.Context

/** Simple settings storage (API key, server URL, model). */
object Prefs {
    private const val NAME = "phonedive"

    const val KEY_API = "api_key"
    const val KEY_URL = "base_url"
    const val KEY_MODEL = "model"

    // Any OpenAI-compatible endpoint works. OpenRouter lets you pick many vision models.
    const val DEF_URL = "https://openrouter.ai/api/v1"
    const val DEF_MODEL = "google/gemini-2.5-flash"

    fun get(ctx: Context, key: String, def: String = ""): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(key, def) ?: def

    fun set(ctx: Context, key: String, value: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(key, value).apply()
    }
}
