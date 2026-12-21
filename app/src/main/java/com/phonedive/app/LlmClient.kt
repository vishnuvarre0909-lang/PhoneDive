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
        val url = URL(baseUrl.trim().trimEnd('/') + "/chat/completions")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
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

        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("AI server error $code: ${text.take(300)}")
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
}
