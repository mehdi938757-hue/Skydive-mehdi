package com.mobilerun.portal.skydive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Minimal Gemini generateContent client used as the API layer for a future Gemini-powered
 * Portal agent. This is NOT a drop-in replacement for ChatGPT Skydive's WebRTC protocol.
 * Call from a worker thread; never pass API keys in logs or UI error messages.
 */
internal class GeminiApiClient(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
) {
    init {
        require(apiKey.isNotBlank()) { "Gemini API key is missing" }
        require(model.matches(Regex("[A-Za-z0-9._-]{1,80}"))) { "Invalid Gemini model name" }
    }

    @Throws(IOException::class)
    fun generate(prompt: String, screenshotJpeg: ByteArray? = null): String {
        require(prompt.isNotBlank()) { "Prompt is empty" }
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (screenshotJpeg != null) {
            require(screenshotJpeg.size <= MAX_IMAGE_BYTES) { "Screenshot is too large" }
            val encoded = android.util.Base64.encodeToString(screenshotJpeg, android.util.Base64.NO_WRAP)
            parts.put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", encoded)))
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2))
            .toString()

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON))
            .build()
        http.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // Do not include the request URL, headers, or key in thrown messages.
                throw IOException("Gemini API request failed (HTTP ${response.code})")
            }
            val root = JSONObject(responseText)
            val candidates = root.optJSONArray("candidates")
                ?: throw IOException("Gemini returned no candidate")
            val candidate = candidates.optJSONObject(0)
                ?: throw IOException("Gemini returned an empty candidate")
            val content = candidate.optJSONObject("content")
                ?: throw IOException("Gemini returned no content")
            val responseParts = content.optJSONArray("parts")
                ?: throw IOException("Gemini returned no response parts")
            val output = buildString {
                for (i in 0 until responseParts.length()) {
                    val part = responseParts.optJSONObject(i) ?: continue
                    append(part.optString("text"))
                }
            }.trim()
            if (output.isBlank()) throw IOException("Gemini returned an empty response")
            return output
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .build()
    }
}
