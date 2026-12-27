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
 * Minimal Gemini generateContent client. Used by the Gemini-powered Skydive agent.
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

    /** Single prompt with an optional JPEG screenshot, as used for testing the connection. */
    @Throws(IOException::class)
    fun generate(prompt: String, screenshotJpeg: ByteArray? = null): String {
        require(prompt.isNotBlank()) { "Prompt is empty" }
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (screenshotJpeg != null) {
            require(screenshotJpeg.size <= MAX_IMAGE_BYTES) { "Screenshot is too large" }
            parts.put(imagePart(screenshotJpeg))
        }
        val contents = JSONArray().put(JSONObject()
            .put("role", "user")
            .put("parts", parts))
        return generate(contents)
    }

    /** Full conversation request in Gemini `contents` format. */
    @Throws(IOException::class)
    fun generate(
        contents: JSONArray,
        systemInstruction: String? = null,
        responseMimeType: String? = null,
        temperature: Double = 0.2,
        maxOutputTokens: Int? = null,
        effort: String = EFFORT_LOW,
    ): String {
        require(contents.length() > 0) { "Contents are empty" }
        val body = JSONObject().put("contents", contents)
        if (!systemInstruction.isNullOrBlank()) {
            body.put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
        }
        val generation = JSONObject().put("temperature", temperature)
        if (responseMimeType != null) generation.put("responseMimeType", responseMimeType)
        if (maxOutputTokens != null) generation.put("maxOutputTokens", maxOutputTokens)
        applyThinking(generation, effort)
        body.put("generationConfig", generation)

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        http.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // Do not include the request URL, headers, or key in thrown messages.
                val detail = runCatching {
                    JSONObject(responseText).optJSONObject("error")?.optString("message")
                }.getOrNull()
                val suffix = if (detail.isNullOrBlank()) "" else ": ${detail.take(200)}"
                throw IOException("Gemini API request failed (HTTP ${response.code})$suffix")
            }
            return parseResponse(responseText)
        }
    }

    /**
     * Keeps each UI step quick: newer Gemini models take a thinking level (minimal/low/medium/high)
     * while legacy 2.5 Flash still takes a token budget.
     */
    private fun applyThinking(generation: JSONObject, effort: String) {
        if (model.startsWith("gemini-2.5-flash")) {
            val budget = when (effort) {
                EFFORT_HIGH -> 8192
                EFFORT_MEDIUM -> 2048
                else -> 0
            }
            generation.put("thinkingConfig", JSONObject().put("thinkingBudget", budget))
            return
        }
        if (!supportsThinkingLevel(model)) return
        val level = when (effort) {
            EFFORT_HIGH -> "HIGH"
            EFFORT_MEDIUM -> "MEDIUM"
            else -> if (supportsMinimalThinking(model)) "MINIMAL" else "LOW"
        }
        generation.put("thinkingConfig", JSONObject().put("thinkingLevel", level))
    }

    private fun supportsThinkingLevel(model: String): Boolean =
        model.startsWith("gemini-helium") ||
            model.startsWith("gemini-4-") ||
            model.startsWith("gemini-3.8-flash") ||
            model.startsWith("gemini-3.6-flash") ||
            model.startsWith("gemini-3.5-flash") ||
            model.startsWith("gemini-3.1-flash") ||
            model.startsWith("gemini-3-flash")

    private fun supportsMinimalThinking(model: String): Boolean =
        model.startsWith("gemini-helium") ||
            model.startsWith("gemini-3.6-flash") ||
            model.startsWith("gemini-3.5-flash") ||
            model.startsWith("gemini-3.1-flash-lite") ||
            model.startsWith("gemini-3-flash")

    private fun parseResponse(responseText: String): String {
        val root = JSONObject(responseText)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val blocked = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            if (blocked.isNotBlank()) throw IOException("Gemini blocked the request ($blocked)")
            throw IOException("Gemini returned no candidate")
        }
        val candidate = candidates.optJSONObject(0) ?: throw IOException("Gemini returned an empty candidate")
        val content = candidate.optJSONObject("content") ?: throw IOException("Gemini returned no content")
        val responseParts = content.optJSONArray("parts") ?: throw IOException("Gemini returned no response parts")
        val output = buildString {
            for (i in 0 until responseParts.length()) {
                val part = responseParts.optJSONObject(i) ?: continue
                append(part.optString("text"))
            }
        }.trim()
        if (output.isBlank()) throw IOException("Gemini returned an empty response")
        return output
    }

    companion object {
        /** Latest general-purpose Gemini model (GA December 2026): fast, multimodal and cheap enough for every UI step. */
        const val DEFAULT_MODEL = "gemini-helium"
        const val EFFORT_LOW = "low"
        const val EFFORT_MEDIUM = "medium"
        const val EFFORT_HIGH = "high"
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .build()

        internal fun imagePart(screenshotJpeg: ByteArray): JSONObject {
            val encoded = android.util.Base64.encodeToString(screenshotJpeg, android.util.Base64.NO_WRAP)
            return JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", encoded))
        }
    }
}
