package com.phonedive.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Calls any OpenAI-compatible /chat/completions endpoint with text + one screenshot. */
object LlmClient {

    fun chat(
        baseUrl: String,
        apiKey: String,
        model: String,
        system: String,
        userText: String,
        imageJpegBase64: String?
    ): String = try {
        send(baseUrl, apiKey, model, system, userText, imageJpegBase64, noExtras = false)
    } catch (e: BadRequest) {
        // Some models reject the speed options: try once more without them
        send(baseUrl, apiKey, model, system, userText, imageJpegBase64, noExtras = true)
    }

    private class BadRequest(msg: String) : IOException(msg)

    private fun send(
        baseUrl: String,
        apiKey: String,
        model: String,
        system: String,
        userText: String,
        imageJpegBase64: String?,
        noExtras: Boolean
    ): String {
        val url = URL(baseUrl.trim().trimEnd('/') + "/chat/completions")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
        conn.setRequestProperty("X-Title", "PhoneDive")

        val content = JSONArray()
        content.put(JSONObject().put("type", "text").put("text", userText))
        if (imageJpegBase64 != null) {
            content.put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$imageJpegBase64")
                )
            )
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", content))

        val body = JSONObject()
            .put("model", model.trim())
            .put("messages", messages)
            .put("temperature", 0.2)
            .put("max_tokens", 700)
        // On OpenRouter, keep "thinking" short so each step is quick
        if (baseUrl.contains("openrouter.ai") && !noExtras) {
            body.put("reasoning", JSONObject().put("effort", "low").put("exclude", true))
        }
        // On Groq, hide the model's thinking so only the JSON answer comes back
        if (baseUrl.contains("groq.com") && !noExtras) {
            body.put("reasoning_format", "hidden")
        }

        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 400 && !noExtras) throw BadRequest(text)
            if (code !in 200..299) throw IOException(friendlyError(code, text))
            val msg = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val c = msg.opt("content")
            // Some providers return content as an array of parts
            if (c is JSONArray) {
                val sb = StringBuilder()
                for (i in 0 until c.length()) sb.append(c.optJSONObject(i)?.optString("text") ?: "")
                return sb.toString()
            }
            return msg.optString("content", "")
        } finally {
            conn.disconnect()
        }
    }

    /** Turns raw server errors into short messages (and never shows the account's user id). */
    private fun friendlyError(code: Int, text: String): String {
        val serverMsg = try {
            JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) { "" }
        return when (code) {
            401, 403 -> "Your API key was refused. Check it in PhoneDive → AI settings."
            402 -> "Your AI account is out of credits."
            404 -> "This model isn't available anymore. Open PhoneDive → AI settings and pick another " +
                "vision model (for example google/gemini-3.8-flash)."
            429 -> "Too many requests right now. Wait a minute and try again."
            else -> "AI server error $code" + if (serverMsg.isNotBlank()) ": ${serverMsg.take(200)}" else ""
        }
    }
}
