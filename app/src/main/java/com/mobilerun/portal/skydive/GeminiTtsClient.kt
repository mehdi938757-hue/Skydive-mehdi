package com.mobilerun.portal.skydive

import android.util.Base64
import android.util.Log
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Audio returned by Gemini TTS, decoded to 16-bit PCM ready for [android.media.AudioTrack]. */
internal class SpeechAudio(
    val pcm: ByteArray,
    val sampleRate: Int,
    val channels: Int,
)

/**
 * Natural speech through Gemini 3.8 TTS ([MODEL], falling back to [LITE_MODEL] if the flagship
 * model is unavailable). A unary request returns one complete audio clip, which is decoded once
 * and then played back from memory so the voice never stutters midway through a sentence.
 * Call from a background thread; never log the API key.
 */
internal class GeminiTtsClient(private val apiKey: String) {
    init {
        require(apiKey.isNotBlank()) { "Gemini API key is missing" }
    }

    /**
     * Synthesises [text] and returns its PCM. [onCall] receives every HTTP call so the caller can
     * cancel it; [isCancelled] lets the fallback model be skipped once the reply went stale.
     */
    @Throws(IOException::class)
    fun synthesize(
        text: String,
        isCancelled: () -> Boolean = { false },
        onCall: (Call) -> Unit = {},
    ): SpeechAudio {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Text is empty" }
        var lastError: IOException? = null
        for (model in MODELS) {
            if (isCancelled()) throw IOException(CANCELLED)
            try {
                val (bytes, mime) = request(trimmed, model, onCall)
                return decodeAudio(bytes, mime)
            } catch (e: Exception) {
                if (isCancelled() || e.message == CANCELLED) throw IOException(CANCELLED)
                val error = e as? IOException ?: IOException(e.message ?: "Gemini TTS failed")
                lastError = error
                Log.w(TAG, "$model failed: ${error.message}")
            }
        }
        throw lastError ?: IOException("Gemini TTS failed")
    }

    private fun request(text: String, model: String, onCall: (Call) -> Unit): Pair<ByteArray, String> {
        // Plain transcript only: Gemini 3.8 TTS speaks `text` verbatim in its natural voice.
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", VOICE)))))
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        val call = http.newCall(request)
        onCall(call)
        call.execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // Never put the request URL, headers or key into the error.
                val detail = runCatching {
                    JSONObject(responseText).optJSONObject("error")?.optString("message")
                }.getOrNull()
                val suffix = if (detail.isNullOrBlank()) "" else ": ${detail.take(160)}"
                throw IOException("Gemini TTS failed (HTTP ${response.code})$suffix")
            }
            val root = JSONObject(responseText)
            val candidates = root.optJSONArray("candidates")
                ?: throw IOException("Gemini TTS returned no audio")
            for (i in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("parts")
                    ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                        ?: continue
                    val data = inline.optString("data")
                    if (data.isBlank()) continue
                    val mime = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }
                    return Base64.decode(data, Base64.DEFAULT) to mime
                }
            }
            val blocked = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw IOException(if (blocked.isNotBlank()) "Gemini TTS blocked the reply ($blocked)" else "Gemini TTS returned no audio")
        }
    }

    /** Unary 3.8 TTS returns WAV; headerless `audio/l16` (24 kHz mono) is accepted as well. */
    private fun decodeAudio(bytes: ByteArray, mime: String): SpeechAudio {
        val isWav = bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
        if (!isWav) {
            if (bytes.isEmpty()) throw IOException("Gemini TTS returned empty audio")
            // Raw linear 16-bit PCM: 24 kHz mono unless the mime type names another rate.
            val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (mime.contains("l16", ignoreCase = true) || mime.contains("pcm", ignoreCase = true) || mime.isBlank() || mime.contains("wav", ignoreCase = true)) {
                return SpeechAudio(bytes, (rate ?: 24000).coerceIn(8000, 48000), 1)
            }
            throw IOException("Gemini TTS returned unsupported audio ($mime)")
        }
        var offset = 12
        var sampleRate = 24000
        var channels = 1
        var bits = 16
        var dataStart = -1
        var dataLength = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = leInt(bytes, offset + 4).toLong() and 0xFFFFFFFFL
            val body = offset + 8
            if (id == "fmt " && size >= 16 && body + 16 <= bytes.size) {
                channels = leShort(bytes, body + 2).coerceIn(1, 2)
                sampleRate = leInt(bytes, body + 4).coerceIn(8000, 48000)
                bits = leShort(bytes, body + 14)
            } else if (id == "data") {
                val available = bytes.size - body
                dataStart = body
                dataLength = if (size == 0L || size > available) available else size.toInt()
                break
            }
            val advance = size + (size and 1L)
            if (advance <= 0 || body + advance > bytes.size) break
            offset = (body + advance).toInt()
        }
        if (dataStart < 0 || dataLength <= 0) throw IOException("Gemini TTS WAV had no audio data")
        if (bits != 16) throw IOException("Gemini TTS returned $bits-bit audio; 16-bit expected")
        return SpeechAudio(bytes.copyOfRange(dataStart, dataStart + dataLength), sampleRate, channels)
    }

    private fun leShort(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun leInt(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    companion object {
        private const val TAG = "GeminiTts"
        private const val CANCELLED = "Cancelled"

        /** Latest flagship TTS model (September 2026): studio-grade natural, expressive voice, 130+ languages. */
        const val MODEL = "gemini-3.8-flash-tts"

        /** Same schema, lower latency; used only when [MODEL] is unavailable. */
        const val LITE_MODEL = "gemini-3.8-flash-lite-tts"

        /** Warm studio voice from the Gemini 3.8 prebuilt set. */
        const val VOICE = "Sulafat"
        private val MODELS = listOf(MODEL, LITE_MODEL)

        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
