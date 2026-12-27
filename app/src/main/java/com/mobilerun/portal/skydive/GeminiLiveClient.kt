package com.mobilerun.portal.skydive

import android.net.Uri
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One function call requested by the Gemini Live model. */
internal class LiveFunctionCall(val id: String, val name: String, val args: JSONObject)

/**
 * Minimal Gemini Live WebSocket transport (BidiGenerateContent). The API key travels in the
 * WebSocket URL as required by the Live API, so it is never logged or put into error messages.
 * Listener methods are called on OkHttp's reader thread.
 */
internal class GeminiLiveClient(
    private val apiKey: String,
    private val model: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen()
        fun onSetupComplete()
        fun onAudio(pcm: ByteArray)
        fun onOutputTranscript(text: String)
        fun onInterrupted()
        fun onTurnComplete()
        fun onToolCall(calls: List<LiveFunctionCall>)
        fun onToolCallCancellation(ids: List<String>)
        fun onResumeHandle(handle: String)
        fun onGoAway()
        fun onClosed(code: Int, reason: String)
        fun onFailure(httpCode: Int?)
    }

    @Volatile private var closed = false
    private var socket: WebSocket? = null

    init {
        require(apiKey.isNotBlank()) { "Gemini API key is missing" }
        require(model.matches(Regex("[A-Za-z0-9._-]{1,80}"))) { "Invalid Gemini Live model name" }
    }

    /** Opens the socket and sends [setup] as the first message once connected. */
    fun connect(setup: JSONObject) {
        if (closed || socket != null) return
        val url = ENDPOINT + "?key=" + Uri.encode(apiKey)
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed) {
                    runCatching { webSocket.close(1000, "done") }
                    return
                }
                val first = JSONObject().put("setup", setup)
                if (!webSocket.send(first.toString())) {
                    listener.onFailure(null)
                    return
                }
                listener.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed) return
                runCatching { parse(text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed) listener.onClosed(code, reason.take(200))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!closed) listener.onFailure(response?.code)
            }
        })
    }

    fun sendAudio(pcm: ByteArray, sampleRate: Int = INPUT_SAMPLE_RATE): Boolean {
        if (pcm.isEmpty()) return false
        val blob = JSONObject()
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=$sampleRate")
        return send(JSONObject().put("realtimeInput", JSONObject().put("audio", blob)))
    }

    /** Tells the server the microphone stream paused (muted), flushing any cached audio. */
    fun sendAudioStreamEnd(): Boolean =
        send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)))

    fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val blob = JSONObject()
            .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
            .put("mimeType", "image/jpeg")
        return send(JSONObject().put("realtimeInput", JSONObject().put("video", blob)))
    }

    /** A typed message or a fully-formed tool response; [message] is the bridge key. */
    fun send(message: JSONObject): Boolean {
        if (closed) return false
        val ws = socket ?: return false
        return runCatching { ws.send(message.toString()) }.getOrDefault(false)
    }

    fun sendText(text: String): Boolean {
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        val content = JSONObject()
            .put("turns", JSONArray().put(turn))
            .put("turnComplete", true)
        return send(JSONObject().put("clientContent", content))
    }

    fun sendToolResponses(functionResponses: JSONArray): Boolean {
        if (functionResponses.length() == 0) return false
        return send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", functionResponses)))
    }

    fun close() {
        if (closed) return
        closed = true
        val ws = socket
        socket = null
        if (ws != null) {
            runCatching { ws.close(1000, "bye") }
            runCatching { ws.cancel() }
        }
    }

    private fun parse(text: String) {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (root.has("setupComplete")) listener.onSetupComplete()

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { array ->
            val calls = ArrayList<LiveFunctionCall>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = if (o.isNull("id")) "" else o.optString("id")
                val name = if (o.isNull("name")) "" else o.optString("name")
                if (name.isBlank()) continue
                calls.add(LiveFunctionCall(id, name, o.optJSONObject("args") ?: JSONObject()))
            }
            if (calls.isNotEmpty()) listener.onToolCall(calls)
        }

        root.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { array ->
            val ids = ArrayList<String>()
            for (i in 0 until array.length()) {
                val id = array.optString(i)
                if (id.isNotEmpty()) ids.add(id)
            }
            if (ids.isNotEmpty()) listener.onToolCallCancellation(ids)
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            if (update.optBoolean("resumable", false) && !update.isNull("newHandle")) {
                val handle = update.optString("newHandle")
                if (handle.isNotEmpty()) listener.onResumeHandle(handle)
            }
        }

        if (root.has("goAway")) listener.onGoAway()

        root.optJSONObject("serverContent")?.let { sc ->
            val interrupted = sc.optBoolean("interrupted", false)
            if (interrupted) listener.onInterrupted()

            sc.optJSONObject("outputTranscription")?.takeIf { !it.isNull("text") }?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let(listener::onOutputTranscript)

            if (!interrupted) {
                val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                        val mime = when {
                            !inline.isNull("mimeType") -> inline.optString("mimeType")
                            !inline.isNull("mime_type") -> inline.optString("mime_type")
                            else -> ""
                        }
                        if (mime.isNotEmpty() && !mime.contains("audio", ignoreCase = true)) continue
                        if (inline.isNull("data")) continue
                        val data = inline.optString("data")
                        if (data.isEmpty()) continue
                        val pcm = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) listener.onAudio(pcm)
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) listener.onTurnComplete()
        }
    }

    private companion object {
        const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val INPUT_SAMPLE_RATE = 16000
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
