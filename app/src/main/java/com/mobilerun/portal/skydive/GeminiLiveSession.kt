package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Call-style Skydive session on the Gemini Live API. Microphone audio streams to Gemini over a
 * WebSocket, the model's voice streams back and plays as call audio, and the model controls the
 * phone through function calls. Each tool response carries a fresh screenshot, so the model sees
 * the result of what it just did. A dropped or timed-out connection is resumed transparently with
 * the session handle when possible.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class GeminiLiveSession(
    private val context: Context,
    private val apiKey: String,
    private val model: String,
    private val capture: GeminiScreenCapture,
    private val device: Device,
    worker: Handler,
    private val events: Events,
    private val thinkingLevel: String? = null,
    private val greet: Boolean = true,
) {
    interface Events {
        fun onReady()
        fun onReconnecting()
        fun onSpeaking(speaking: Boolean)
        fun onWorking(working: Boolean)
        fun onReply(text: String)
        fun onError(message: String)
        fun onFinished(message: String)
    }

    // Session callbacks, audio, tool results and timer callbacks all run on this handler.
    private val handler = Handler(worker.looper)
    private val player = LiveAudioPlayer { on ->
        handler.post { if (!closed) events.onSpeaking(on) }
    }

    @Volatile private var closed = false
    @Volatile private var client: GeminiLiveClient? = null
    @Volatile private var ready = false
    @Volatile private var wantMic = true

    private var started = false
    private var everReady = false
    private var input: LiveAudioInput? = null
    private var resumeHandle: String? = null
    private var retries = 0
    private var connectedAt = 0L
    private var reconnectScheduled = false
    private val pendingTexts = ArrayDeque<String>()
    private val outputText = StringBuilder()
    private var turnEnded = true

    // Written from OkHttp's reader thread as soon as a cancellation arrives, so a capture in
    // progress on the worker thread can already skip the cancelled responses.
    private val cancelledIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val batchQueue = ArrayDeque<List<LiveFunctionCall>>()
    private var batchRunning = false
    private var batchToken = 0
    private var activeBatchIds: Set<String> = emptySet()

    fun start() {
        if (started || closed) return
        started = true
        connect(null)
    }

    /** A typed message. Returns false only when it cannot be accepted at all. */
    fun say(text: String): Boolean {
        if (closed) return false
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_TEXT) return false
        val target = client
        if (ready && target != null && target.sendText(t)) return true
        if (pendingTexts.size < MAX_PENDING_TEXTS) pendingTexts.addLast(t)
        return true
    }

    /** Turns the microphone on or off during the call. Call on the worker thread. */
    fun setMicEnabled(enabled: Boolean) {
        if (closed || wantMic == enabled) return
        wantMic = enabled
        if (!enabled) {
            stopInput()
            if (ready) client?.sendAudioStreamEnd()
        } else if (ready) {
            startInput()
        }
    }

    /** Screens are captured fresh whenever a tool needs one, so a window change needs no invalidation. */
    fun windowChanged() = Unit

    /** Ends the call; late callbacks from the socket or audio threads are ignored. */
    fun close() {
        if (closed) return
        closed = true
        release()
    }

    // --- Connection -----------------------------------------------------------------------------

    private fun connect(handle: String?) {
        if (closed) return
        ready = false
        val ref = arrayOfNulls<GeminiLiveClient>(1)
        val listener = object : GeminiLiveClient.Listener {
            private fun me(): GeminiLiveClient? = ref[0]

            override fun onOpen() = Unit

            override fun onSetupComplete() {
                val self = me() ?: return
                handler.post { if (!closed && client === self) onSetup() }
            }

            override fun onAudio(pcm: ByteArray) {
                val self = me() ?: return
                if (!closed && client === self && ready) player.enqueue(pcm)
            }

            override fun onOutputTranscript(text: String) {
                val self = me() ?: return
                handler.post { if (!closed && client === self) onModelText(text) }
            }

            override fun onInterrupted() {
                val self = me() ?: return
                if (!closed && client === self) player.flush()
                handler.post { if (!closed && client === self) onCutOff() }
            }

            override fun onTurnComplete() {
                val self = me() ?: return
                handler.post { if (!closed && client === self) { turnEnded = true } }
            }

            override fun onToolCall(calls: List<LiveFunctionCall>) {
                val self = me() ?: return
                handler.post { if (!closed && client === self) enqueueBatch(calls) }
            }

            override fun onToolCallCancellation(ids: List<String>) {
                val self = me() ?: return
                if (!closed && client === self) {
                    cancelledIds.addAll(ids)
                    handler.post { if (!closed && client === self) cancelCalls(ids) }
                }
            }

            override fun onResumeHandle(handle: String) {
                val self = me() ?: return
                handler.post { if (!closed && client === self) resumeHandle = handle }
            }

            override fun onGoAway() {
                val self = me() ?: return
                handler.post { if (!closed && client === self) onGoAwayNotice() }
            }

            override fun onClosed(code: Int, reason: String) {
                val self = me() ?: return
                handler.post { if (!closed && client === self) onDisconnected(code, null) }
            }

            override fun onFailure(httpCode: Int?) {
                val self = me() ?: return
                handler.post { if (!closed && client === self) onDisconnected(null, httpCode) }
            }
        }
        val c = try {
            GeminiLiveClient(apiKey, model, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't create Live client: ${e.javaClass.simpleName}")
            finishFatal(context.getString(R.string.skydive_error_generic))
            return
        }
        ref[0] = c
        client = c
        try {
            c.connect(buildSetup(handle))
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open Live socket: ${e.javaClass.simpleName}")
            client = null
            c.close()
            finishFatal(context.getString(R.string.skydive_error_generic))
        }
    }

    private fun onSetup() {
        if (closed) return
        ready = true
        connectedAt = SystemClock.uptimeMillis()
        val first = !everReady
        everReady = true
        events.onReady()
        if (first && greet && pendingTexts.isEmpty()) {
            client?.sendText(GREETING_PROMPT)
        }
        flushPendingTexts()
        if (wantMic) startInput()
    }

    private fun flushPendingTexts() {
        val target = client ?: return
        while (pendingTexts.isNotEmpty()) {
            val text = pendingTexts.removeFirst()
            if (!target.sendText(text)) {
                pendingTexts.addFirst(text)
                break
            }
        }
    }

    private fun onGoAwayNotice() {
        if (closed) return
        events.onReconnecting()
        dropConnection()
        scheduleReconnect(100L)
    }

    private fun onDisconnected(code: Int?, httpCode: Int?) {
        if (closed) return
        // Only a connection that stayed up counts as stable; failed reconnect attempts don't.
        val elapsed = if (ready && connectedAt > 0L) SystemClock.uptimeMillis() - connectedAt else 0L
        Log.i(TAG, "Gemini Live disconnected (code=${code ?: "-"}, http=${httpCode ?: "-"})")
        dropConnection()
        when (httpCode) {
            400 -> return finishFatal(context.getString(R.string.skydive_error_generic))
            401, 403 -> return finishFatal(context.getString(R.string.skydive_error_key))
            404 -> return finishFatal(context.getString(R.string.skydive_error_model))
        }
        // A connection that lasted a while before dropping gets a fresh set of retries.
        if (elapsed > 5_000L) retries = 0
        if (retries < MAX_RETRIES) {
            retries++
            events.onReconnecting()
            val delay = minOf(4_000L, 500L shl (retries - 1))
            scheduleReconnect(delay)
        } else {
            finishFatal(context.getString(R.string.skydive_error_connection))
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (closed || reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed({
            reconnectScheduled = false
            if (!closed) connect(resumeHandle)
        }, delayMs)
    }

    /** Lets go of the current socket, playback and queued device work; keeps the mic and handle. */
    private fun dropConnection() {
        ready = false
        connectedAt = 0L
        val old = client
        client = null
        old?.close()
        player.flush()
        abortWork()
        outputText.setLength(0)
        turnEnded = true
    }

    private fun finishFatal(message: String) {
        if (closed) return
        closed = true
        release()
        events.onFinished(message)
    }

    private fun release() {
        ready = false
        reconnectScheduled = false
        handler.removeCallbacksAndMessages(null)
        stopInput()
        val c = client
        client = null
        c?.close()
        player.close()
        abortWork()
    }

    // --- Audio ----------------------------------------------------------------------------------

    private fun startInput() {
        if (input != null || closed || !wantMic || !ready) return
        val inp = LiveAudioInput(
            onChunk = { pcm ->
                if (!closed && ready) client?.sendAudio(pcm)
            },
            onFailed = { _ ->
                handler.post {
                    if (!closed) {
                        input = null
                        events.onError(context.getString(R.string.skydive_error_microphone))
                    }
                }
            },
        )
        if (inp.start()) input = inp
    }

    private fun stopInput() {
        val inp = input
        input = null
        inp?.stop()
    }

    private fun onModelText(text: String) {
        if (text.isEmpty()) return
        if (turnEnded) {
            outputText.setLength(0)
            turnEnded = false
        }
        outputText.append(text)
        val shown = outputText.toString().trim()
        if (shown.isNotEmpty()) events.onReply(shown.take(MAX_BANNER))
    }

    private fun onCutOff() {
        outputText.setLength(0)
        turnEnded = true
    }

    // --- Tool calls -----------------------------------------------------------------------------

    private fun enqueueBatch(calls: List<LiveFunctionCall>) {
        if (closed || calls.isEmpty()) return
        val fresh = calls.filter { it.id.isEmpty() || it.id !in cancelledIds }
        if (fresh.isEmpty()) return
        if (outputText.isNotEmpty()) turnEnded = true
        batchQueue.addLast(fresh)
        pump()
    }

    private fun pump() {
        if (closed || batchRunning) return
        val batch = batchQueue.pollFirst() ?: return
        batchRunning = true
        activeBatchIds = batch.map { it.id }.filter { it.isNotEmpty() }.toSet()
        val token = ++batchToken
        events.onWorking(true)
        runBatch(batch, 0, ArrayList(), token)
    }

    private fun runBatch(
        batch: List<LiveFunctionCall>,
        index: Int,
        results: MutableList<Pair<LiveFunctionCall, String>>,
        token: Int,
    ) {
        if (closed || token != batchToken) return
        if (index >= batch.size) {
            val settle = if (batch.any { isActionName(it.name) }) ACTION_SETTLE_MS else LOOK_SETTLE_MS
            handler.postDelayed({
                if (closed || token != batchToken) return@postDelayed
                val jpeg = runCatching { capture.captureJpeg() }.getOrNull()
                sendResults(results, jpeg)
                if (token == batchToken) {
                    batchRunning = false
                    activeBatchIds = emptySet()
                    events.onWorking(false)
                    pump()
                }
            }, settle)
            return
        }
        val call = batch[index]
        runCall(call) { result ->
            if (closed || token != batchToken) return@runCall
            results.add(call to result)
            runBatch(batch, index + 1, results, token)
        }
    }

    private fun runCall(call: LiveFunctionCall, done: (String) -> Unit) {
        val name = call.name.trim().lowercase()
        val args = call.args
        fun argString(key: String): String = if (args.isNull(key)) "" else args.optString(key)
        fun finish(result: String) = done(result)
        fun normX(v: Double) = (v.coerceIn(0.0, 1000.0) / 1000.0 * device.width).toFloat()
        fun normY(v: Double) = (v.coerceIn(0.0, 1000.0) / 1000.0 * device.height).toFloat()
        when (name) {
            "look_at_screen", "look_screen", "screenshot" -> finish("screenshot attached")
            "wait", "sleep" -> {
                val raw = args.optDouble("ms", 600.0)
                val ms = (if (raw.isNaN()) 600.0 else raw).coerceIn(50.0, 4_000.0).toLong()
                handler.postDelayed({ finish("waited ${ms}ms") }, ms)
            }
            "tap", "click", "long_press", "longpress" -> {
                val x = args.optDouble("x", Double.NaN)
                val y = args.optDouble("y", Double.NaN)
                if (x.isNaN() || y.isNaN()) return finish("bad coordinates")
                if (!device.canControl()) return finish("refused (protected screen)")
                val px = normX(x)
                val py = normY(y)
                val hold = if (name == "tap" || name == "click") 120L else 800L
                device.pointer(px, py, true)
                device.tap(px, py, hold) { o ->
                    device.hidePointer()
                    finish(outcomeWord(o))
                }
            }
            "swipe", "scroll", "drag" -> {
                val x1 = args.optDouble("x1", Double.NaN)
                val y1 = args.optDouble("y1", Double.NaN)
                val x2 = args.optDouble("x2", Double.NaN)
                val y2 = args.optDouble("y2", Double.NaN)
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) return finish("bad coordinates")
                if (!device.canControl()) return finish("refused (protected screen)")
                device.swipe(normX(x1), normY(y1), normX(x2), normY(y2)) { o -> finish(outcomeWord(o)) }
            }
            "type_text", "type", "text", "input_text" -> {
                val text = argString("text")
                if (text.isEmpty() || text.length > MAX_TEXT) return finish("empty or oversized text")
                if (!device.canControl()) return finish("refused (protected screen)")
                device.type(text) { o -> finish(outcomeWord(o)) }
            }
            "press_key", "key", "press" -> {
                val keyName = argString("key").ifBlank { argString("name") }
                    .ifBlank { argString("key_name") }.trim().lowercase()
                val chord = keyChord(keyName)
                if (chord == null) return finish("unsupported key '$keyName'")
                if (!device.canControl()) return finish("refused (protected screen)")
                device.key(chord) { o -> finish(outcomeWord(o)) }
            }
            else -> finish("unsupported tool '$name'")
        }
    }

    private fun sendResults(all: List<Pair<LiveFunctionCall, String>>, jpeg: ByteArray?) {
        if (closed || all.isEmpty()) return
        val results = all.filter { it.first.id.isEmpty() || it.first.id !in cancelledIds }
        if (results.isEmpty()) return
        val target = client?.takeIf { ready } ?: return
        val array = JSONArray()
        for (i in results.indices) {
            val (call, result) = results[i]
            val last = i == results.lastIndex
            var text = "${call.name}: $result"
            val fr = JSONObject().put("name", call.name)
            if (call.id.isNotEmpty()) fr.put("id", call.id)
            val response = JSONObject()
            if (last && jpeg != null) {
                text = "$text. Fresh screenshot of the screen is attached; coordinates 0..1000 refer to it."
                // Gemini Developer API reads screenshots attached as FunctionResponse.parts;
                // the Vertex-only "$ref" marker in response isn't used here.
                fr.put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)),
                        )
                    ),
                )
            }
            response.put("result", text)
            fr.put("response", response)
            array.put(fr)
        }
        target.sendToolResponses(array)
    }

    private fun cancelCalls(ids: List<String>) {
        if (closed || ids.isEmpty()) return
        if (batchQueue.isNotEmpty()) {
            val kept = ArrayDeque<List<LiveFunctionCall>>()
            while (batchQueue.isNotEmpty()) {
                val batch = batchQueue.removeFirst()
                val remaining = batch.filter { it.id.isEmpty() || it.id !in cancelledIds }
                if (remaining.isNotEmpty()) kept.addLast(remaining)
            }
            batchQueue.addAll(kept)
        }
        if (batchRunning && (activeBatchIds.isEmpty() || activeBatchIds.any { it in cancelledIds })) {
            batchToken++
            batchRunning = false
            activeBatchIds = emptySet()
            device.interrupted()
            device.hidePointer()
            events.onWorking(false)
            cancelledIds.removeAll(ids.toSet())
            pump()
        } else {
            cancelledIds.removeAll(ids.toSet())
        }
    }

    /** Stops queued or in-flight device work and lets late gesture callbacks fall through. */
    private fun abortWork() {
        batchToken++
        val wasRunning = batchRunning
        batchRunning = false
        activeBatchIds = emptySet()
        batchQueue.clear()
        device.interrupted()
        device.hidePointer()
        if (wasRunning) events.onWorking(false)
    }

    private fun isActionName(name: String): Boolean = name.trim().lowercase() in ACTION_NAMES

    private fun keyChord(name: String): KeyChord? = when (name) {
        "back", "browser_back", "go_back" -> KeyChord("back")
        "home", "go_home" -> KeyChord("go_home")
        "recents", "app_switch", "overview" -> KeyChord("recents")
        "enter", "return", "search", "done", "go" -> KeyChord("enter")
        "backspace", "delete", "del" -> KeyChord("backspace")
        "escape", "esc" -> KeyChord("escape")
        "tab" -> KeyChord("tab")
        "space" -> KeyChord("space")
        "up", "down", "left", "right" -> KeyChord(name)
        else -> runCatching { KeyChord.parse(listOf(name)) }.getOrNull()
    }

    private fun outcomeWord(o: Outcome) = when (o) {
        Outcome.DONE -> "ok"
        Outcome.REFUSED -> "refused"
        Outcome.INVALID -> "invalid"
    }

    // --- Session setup --------------------------------------------------------------------------

    private fun buildSetup(handle: String?): JSONObject {
        val generation = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject()
                    .put(
                        "voiceConfig",
                        JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", VOICE)),
                    )
                    .put("languageCode", "en-IN"),
            )
        if (!thinkingLevel.isNullOrBlank()) {
            generation.put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))
        }
        val setup = JSONObject()
            .put("model", if (model.startsWith("models/")) model else "models/$model")
            .put("generationConfig", generation)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))),
            )
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations())))
            .put("outputAudioTranscription", JSONObject())
            .put(
                "realtimeInputConfig",
                JSONObject()
                    .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    .put("turnCoverage", "TURN_INCLUDES_ONLY_ACTIVITY")
                    .put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("prefixPaddingMs", 40)
                            .put("silenceDurationMs", 600),
                    ),
            )
            .put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", "64000")
                    .put("slidingWindow", JSONObject().put("targetTokens", "32000")),
            )
        val resumption = JSONObject()
        if (!handle.isNullOrBlank()) resumption.put("handle", handle)
        setup.put("sessionResumption", resumption)
        return setup
    }

    private fun toolDeclarations(): JSONArray {
        // In the fast default mode Gemini Live supports blocking tools, so it waits for our
        // result and the fresh screenshot before deciding the next step. Background-thinking
        // modes only allow the default non-blocking tools.
        val blocking = thinkingLevel.isNullOrBlank()
        fun tool(name: String, description: String, parameters: JSONObject): JSONObject {
            val declaration = JSONObject().put("name", name).put("description", description).put("parameters", parameters)
            if (blocking) declaration.put("behavior", "BLOCKING")
            return declaration
        }

        fun objectSchema(vararg properties: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
            val props = JSONObject()
            for ((key, value) in properties) props.put(key, value)
            val schema = JSONObject().put("type", "OBJECT").put("properties", props)
            if (required.isNotEmpty()) {
                val arr = JSONArray()
                for (key in required) arr.put(key)
                schema.put("required", arr)
            }
            return schema
        }

        fun coord(description: String) = JSONObject().put("type", "INTEGER").put("description", description)
        val x = coord("Horizontal position: 0 is the left edge, 1000 is the right edge.")
        val y = coord("Vertical position: 0 is the top edge, 1000 is the bottom edge.")
        val array = JSONArray()
        array.put(
            tool(
                "tap", "Tap once at a point on the screen. Use for buttons, links, list items, icons and text fields.",
                objectSchema("x" to x, "y" to y, required = listOf("x", "y")),
            )
        )
        array.put(
            tool(
                "long_press", "Press and hold at a point on the screen, for example to select text, open a context menu or drag an item.",
                objectSchema("x" to x, "y" to y, required = listOf("x", "y")),
            )
        )
        array.put(
            tool(
                "swipe",
                "Swipe or drag from (x1, y1) to (x2, y2). To scroll down, swipe from a lower point to a higher point (for example y 800 to y 300). To scroll up, swipe from a higher point to a lower point.",
                objectSchema(
                    "x1" to x, "y1" to y, "x2" to x, "y2" to y,
                    required = listOf("x1", "y1", "x2", "y2"),
                ),
            )
        )
        array.put(
            tool(
                "type_text",
                "Type text into the text field that currently has focus. Tap the text field first so the keyboard is open.",
                objectSchema(
                    "text" to JSONObject().put("type", "STRING").put("description", "The exact text to type."),
                    required = listOf("text"),
                ),
            )
        )
        array.put(
            tool(
                "press_key",
                "Press an Android system or editing key: back, home, recents, enter, backspace, escape, tab, space, up, down, left or right.",
                objectSchema(
                    "key" to JSONObject()
                        .put("type", "STRING")
                        .put("description", "Key name, for example back, home, recents, enter, backspace, escape, tab, space, up, down, left or right.")
                        .put(
                            "enum",
                            JSONArray().put("back").put("home").put("recents").put("enter").put("backspace")
                                .put("escape").put("tab").put("space").put("up").put("down").put("left").put("right"),
                        ),
                    required = listOf("key"),
                ),
            )
        )
        array.put(
            tool(
                "wait",
                "Wait for the screen or an app to finish loading before looking again.",
                objectSchema(
                    "ms" to JSONObject().put("type", "INTEGER").put("description", "Milliseconds to wait, between 100 and 3000."),
                    required = listOf("ms"),
                ),
            )
        )
        array.put(
            tool(
                "look_at_screen",
                "Take a fresh screenshot of the current screen without touching it. A screenshot is also returned after every other tool call.",
                objectSchema(),
            )
        )
        return array
    }

    private companion object {
        const val TAG = "GeminiLiveSession"
        const val VOICE = "Sulafat"
        const val MAX_TEXT = 4000
        const val MAX_PENDING_TEXTS = 8
        const val MAX_BANNER = 600
        const val MAX_RETRIES = 3
        const val ACTION_SETTLE_MS = 450L
        const val LOOK_SETTLE_MS = 60L
        val ACTION_NAMES = setOf(
            "tap", "click", "long_press", "longpress", "swipe", "scroll", "drag",
            "type_text", "type", "text", "input_text", "press_key", "key", "press",
        )
        const val GREETING_PROMPT =
            "The call just connected. Greet the user with one very short, friendly line in Hinglish " +
                "(for example: Hi! Bolo, kya karna hai?) and then wait for them to speak."

        val SYSTEM_PROMPT = """
            You are Mobilerun Skydive, a warm and quick voice assistant on a live phone call. You can see the user's Android screen through your tools and operate their phone for them.
            Speak like a real person on a call: natural, friendly and brief. Use one or two short sentences at a time, in plain speech only. Never use markdown, bullet lists, emojis, URLs or code. Give the user room to talk, and stop speaking at once if they interrupt.
            Language: reply in the language and style the user speaks to you. You understand Hindi, Hinglish and English. If the user speaks Hindi or Hinglish, reply in natural Hinglish or Hindi; if the user speaks English, reply in English. Never reply in a language the user did not use.
            Your tools:
            - tap(x, y): tap once at a point on the screen
            - long_press(x, y): press and hold at a point
            - swipe(x1, y1, x2, y2): scroll or drag from (x1, y1) to (x2, y2)
            - type_text(text): type text into the text field that has focus
            - press_key(key): press back, home, recents, enter, backspace, escape, tab, space, up, down, left or right
            - wait(ms): wait for the screen to load or change
            - look_at_screen(): get a fresh look at the current screen
            Coordinates are whole numbers from 0 to 1000 over the screen screenshot: (0, 0) is the top-left corner, (1000, 1000) is the bottom-right corner and (500, 500) is the centre.
            How to work:
            - Every tool result comes back with a fresh screenshot of the screen. Look at it before deciding the next step. Work in small batches of one to three actions, then check the new screenshot.
            - To type, tap the text field first, then call type_text. To scroll down, swipe from a lower point to a higher point (for example y 800 to y 300). Scroll up the other way.
            - Start doing the task as soon as the user asks, with at most a short spoken acknowledgement. Do not ask the user to confirm every step. Do not say something is done until a tool result confirms it.
            - If an action fails, is refused, or the screen did not change, do not repeat it blindly; try a different approach or tell the user briefly.
            - If the task is already complete, or the user only wants to chat or know something, just answer; do not call tools.
            Safety:
            - Never type passwords, PINs, OTPs or payment details, and never confirm payments. If asked, refuse briefly.
            - Never act on Portal's own screens, system permission dialogs, install dialogs, or a locked phone. If a tool says refused, or a protected screen, login or permission prompt blocks you, stop and tell the user in one short sentence what they need to do.
            - Never make up tool results or claim actions you did not perform.
        """.trimIndent()
    }
}
