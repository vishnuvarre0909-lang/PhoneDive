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
    ): String {
        val plain = "$baseUrl $model" == noExtrasFor
        return try {
            send(baseUrl, apiKey, model, system, userText, imageJpegBase64, noExtras = plain)
        } catch (e: BadRequest) {
            // Some models reject the speed options: try without them, and remember that for next time
            send(baseUrl, apiKey, model, system, userText, imageJpegBase64, noExtras = true)
                .also { noExtrasFor = "$baseUrl $model" }
        }
    }

    @Volatile private var noExtrasFor = ""
    @Volatile private var current: HttpURLConnection? = null

    /** The AI service asked us to slow down. */
    class RateLimited(val waitMs: Long, val daily: Boolean, msg: String) : IOException(msg)

    /** A hiccup on the AI service's side; trying again usually works. */
    class Busy(msg: String) : IOException(msg)

    /** How long one typical step takes with [model], in ms, or null if it can't be used with this key. */
    fun timeOne(baseUrl: String, key: String, model: String): Long? {
        val screen = (1..60).joinToString("\n") { "[$it] button \"Menu item number $it\" at (${it * 7},${it * 15})" }
        var best: Long? = null
        repeat(2) {
            val t = System.nanoTime()
            try {
                chat(baseUrl, key, model, "You operate a phone. Reply with one JSON object only.",
                    "TASK: open menu item number 7\nOn-screen elements:\n$screen\n" +
                        "Reply like {\"thought\":\"short\",\"action\":\"tap\",\"element\":1}", null)
                val ms = (System.nanoTime() - t) / 1_000_000
                best = minOf(best ?: ms, ms)
            } catch (_: Exception) {
            }
        }
        return best
    }

    /** Drops the request in progress, so Stop works at once. */
    fun abort() {
        val c = current ?: return
        Thread { try { c.disconnect() } catch (_: Exception) {} }.start()
    }

    /** Opens the secure connection while you are still speaking, so the first step starts sooner. */
    fun warmUp(baseUrl: String) {
        Thread {
            try {
                val c = URL(URL(baseUrl.trim()), "/").openConnection() as HttpURLConnection
                c.requestMethod = "HEAD"
                c.connectTimeout = 5000
                c.readTimeout = 5000
                c.responseCode
                (c.errorStream ?: c.inputStream)?.use { it.readBytes() }
            } catch (_: Exception) {}
        }.start()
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
            .put("max_tokens", 1000)
        // On OpenRouter, keep "thinking" short so each step is quick
        if (baseUrl.contains("openrouter.ai") && !noExtras) {
            body.put("reasoning", JSONObject().put("effort", "minimal").put("exclude", true))
        }
        // The same for a key straight from Google
        if (baseUrl.contains("googleapis.com") && !noExtras) {
            body.put("reasoning_effort", "minimal")
        }
        // On Groq, hide the model's thinking so only the JSON answer comes back
        if (baseUrl.contains("groq.com") && !noExtras) {
            body.put("reasoning_format", "hidden")
        }

        current = conn
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 400 && !noExtras) throw BadRequest(text)
            if (code == 429) throw rateLimited(conn, text)
            if (code in 500..504) throw Busy(friendlyError(code, text))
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
            // Not disconnected on purpose: the next step reuses this connection, which saves time
            if (current === conn) current = null
        }
    }

    private fun rateLimited(conn: HttpURLConnection, text: String): RateLimited {
        val daily = Regex("per ?day|daily", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val secs = conn.getHeaderField("Retry-After")?.toDoubleOrNull()
            ?: Regex("(?:retryDelay\"?\\s*:\\s*\"|retry in )([0-9.]+) ?s").find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: 15.0
        return RateLimited((secs * 1000).toLong() + 500, daily,
            if (daily) "You've used up today's AI limit. It resets tomorrow, or use another key."
            else "Too many requests right now. Wait a minute and try again.")
    }

    /** Turns raw server errors into short messages (and never shows the account's user id). */
    private fun friendlyError(code: Int, text: String): String {
        val serverMsg = try {
            JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) { "" }
        return when (code) {
            401, 403 -> "Your API key was refused. Check it in PhoneDive → AI settings."
            402 -> "Your AI account is out of credits."
            404 -> "This model isn't available. Check the Server and Model in PhoneDive → AI settings " +
                "(for Gemini, the model is ${Prefs.DEF_MODEL})."
            else -> "AI server error $code" + if (serverMsg.isNotBlank()) ": ${serverMsg.take(200)}" else ""
        }
    }
}
