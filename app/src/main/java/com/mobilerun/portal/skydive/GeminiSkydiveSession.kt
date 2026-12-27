package com.mobilerun.portal.skydive

import android.os.Handler
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Gemini-powered Skydive agent. Each turn sends the user's request, the conversation so far and a
 * fresh screenshot to Gemini, then executes the returned validated actions through [Device].
 */
internal class GeminiSkydiveSession(
    private val api: GeminiApiClient,
    private val capture: GeminiScreenCapture,
    private val device: Device,
    private val worker: Handler,
    private val events: Events,
    private val effort: String = GeminiApiClient.EFFORT_LOW,
) {
    interface Events {
        fun onReady()
        fun onBusy(busy: Boolean)
        fun onReply(text: String)
        fun onError(message: String)
        fun onFinished(message: String)
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GeminiSkydiveApi").apply { isDaemon = true }
    }
    private val history = JSONArray()
    private var started = false
    private var closed = false
    private var busy = false
    private var activeRun = 0
    private var step = 0
    private var lastSay = ""
    private var lastResults: List<String> = emptyList()

    fun start() {
        if (started || closed) return
        started = true
        events.onReady()
    }

    /** Accepts a typed or spoken request. Returns false while Gemini is still working on one. */
    fun say(text: String): Boolean {
        val t = text.trim()
        if (closed || busy || t.isEmpty() || t.length > 4000) return false
        busy = true
        activeRun++
        step = 0
        lastSay = ""
        lastResults = emptyList()
        appendHistory("user", t)
        events.onBusy(true)
        runStep(activeRun)
        return true
    }

    val isBusy get() = busy

    /** Screens are captured freshly for every step, so a window change needs no invalidation. */
    fun windowChanged() = Unit

    private fun runStep(id: Int) {
        if (closed || id != activeRun) return
        if (step >= MAX_STEPS) {
            turnFailed("Step limit reached. Batao ab kya karna hai.")
            return
        }
        step++
        val jpeg = runCatching { capture.captureJpeg() }.getOrNull()
        if (jpeg == null) {
            turnFailed("Screen capture nahi mila")
            return
        }
        val prompt = if (step == 1) {
            "The current screen screenshot is attached. Coordinates are 0..1000 over this screenshot. " +
                "Decide the next actions for the user's latest request, or set done=true if it is already done."
        } else {
            "Results of your previous actions:\n" +
                (if (lastResults.isEmpty()) "(none)" else lastResults.joinToString("\n")) +
                "\n\nAn updated screenshot is attached. Continue the task, or set done=true when it is finished."
        }
        val contents = buildContents(prompt, jpeg)
        val requestApi = api
        executor.execute {
            val result = runCatching {
                requestApi.generate(
                    contents,
                    systemInstruction = SYSTEM_PROMPT,
                    responseMimeType = "application/json",
                    temperature = 0.2,
                    effort = effort,
                )
            }
            worker.post {
                if (!closed && id == activeRun) onStepResult(id, result)
            }
        }
    }

    private fun onStepResult(id: Int, result: Result<String>) {
        val text = result.getOrElse { e ->
            turnFailed("Gemini request failed: ${e.message ?: "unknown error"}")
            return
        }
        val json = parseJson(text)
        if (json == null) {
            turnFailed("Gemini response samajh nahi aaya")
            return
        }
        val say = if (json.isNull("say")) "" else json.optString("say").trim().take(1000)
        if (say.isNotEmpty()) {
            lastSay = say
            events.onReply(say)
        }
        val actions = json.optJSONArray("actions") ?: JSONArray()
        val done = json.optBoolean("done", false)
        if (actions.length() == 0) {
            finishTurn(id)
            return
        }
        executeActions(id, actions, 0, ArrayList<String>(), done)
    }

    private fun executeActions(id: Int, actions: JSONArray, index: Int, results: MutableList<String>, done: Boolean) {
        if (closed || id != activeRun) return
        if (index >= actions.length()) {
            lastResults = results.toList()
            if (done) {
                finishTurn(id)
            } else {
                worker.postDelayed({ if (!closed && id == activeRun) runStep(id) }, ACTION_SETTLE_MS)
            }
            return
        }
        val action = actions.optJSONObject(index)
        if (action == null) {
            results.add("#${index + 1}: invalid action")
            executeActions(id, actions, index + 1, results, done)
            return
        }
        runAction(id, action) { outcome ->
            if (closed || id != activeRun) return@runAction
            results.add("#${index + 1} $outcome")
            executeActions(id, actions, index + 1, results, done)
        }
    }

    private fun runAction(id: Int, action: JSONObject, done: (String) -> Unit) {
        val name = action.optString("action").ifBlank { action.optString("type") }.trim().lowercase()
        fun finish(result: String) {
            if (!closed && id == activeRun) done("$name: $result")
        }
        if (name == "wait" || name == "sleep") {
            val ms = action.optDouble("ms", 600.0).let { if (it.isNaN()) 600.0 else it }.coerceIn(50.0, 5000.0).toLong()
            worker.postDelayed({ finish("ok (${ms}ms)") }, ms)
            return
        }
        if (!device.canControl()) {
            finish("refused (protected screen)")
            return
        }
        fun normX(v: Double) = (v.coerceIn(0.0, 1000.0) / 1000.0 * device.width).toFloat()
        fun normY(v: Double) = (v.coerceIn(0.0, 1000.0) / 1000.0 * device.height).toFloat()
        when (name) {
            "tap", "click", "long_press", "longpress" -> {
                val x = action.optDouble("x", Double.NaN)
                val y = action.optDouble("y", Double.NaN)
                if (x.isNaN() || y.isNaN()) return finish("bad coordinates")
                val px = normX(x)
                val py = normY(y)
                val hold = if (name == "tap" || name == "click") 120L else 800L
                device.pointer(px, py, true)
                device.tap(px, py, hold) { o ->
                    worker.post {
                        device.hidePointer()
                        finish(outcomeWord(o))
                    }
                }
            }
            "swipe" -> {
                val x1 = action.optDouble("x1", Double.NaN)
                val y1 = action.optDouble("y1", Double.NaN)
                val x2 = action.optDouble("x2", Double.NaN)
                val y2 = action.optDouble("y2", Double.NaN)
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) return finish("bad coordinates")
                device.swipe(normX(x1), normY(y1), normX(x2), normY(y2)) { o -> finish(outcomeWord(o)) }
            }
            "type", "text" -> {
                val text = action.optString("text")
                if (text.isEmpty() || text.length > 4000) return finish("empty or oversized text")
                device.type(text) { o -> finish(outcomeWord(o)) }
            }
            "key", "press" -> {
                val keyName = action.optString("key").ifBlank { action.optString("name") }.trim().lowercase()
                val chord = keyChord(keyName)
                if (chord == null) return finish("unsupported key '$keyName'")
                device.key(chord) { o -> finish(outcomeWord(o)) }
            }
            else -> finish("unsupported action")
        }
    }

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
        else -> KeyChord.parse(listOf(name))
    }

    private fun outcomeWord(o: Outcome) = when (o) {
        Outcome.DONE -> "ok"
        Outcome.REFUSED -> "refused"
        Outcome.INVALID -> "invalid"
    }

    private fun finishTurn(id: Int) {
        if (closed || id != activeRun) return
        if (lastSay.isNotEmpty()) appendHistory("model", lastSay)
        busy = false
        events.onBusy(false)
    }

    private fun turnFailed(message: String) {
        if (closed) return
        activeRun++
        busy = false
        device.interrupted()
        device.hidePointer()
        events.onBusy(false)
        events.onError(message)
    }

    private fun appendHistory(role: String, text: String) {
        history.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text))))
        while (history.length() > MAX_HISTORY) history.remove(0)
    }

    private fun buildContents(prompt: String, jpeg: ByteArray): JSONArray {
        val contents = JSONArray()
        for (i in 0 until history.length()) contents.put(history.getJSONObject(i))
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(GeminiApiClient.imagePart(jpeg))
        contents.put(JSONObject().put("role", "user").put("parts", parts))
        return contents
    }

    private fun parseJson(text: String): JSONObject? {
        val trimmed = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        runCatching { JSONObject(trimmed) }.getOrNull()?.let { return it }
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrNull()
        }
        return null
    }

    /** Ends the session; callbacks from any in-flight request are ignored from here on. */
    fun close() {
        if (closed) return
        closed = true
        activeRun++
        device.interrupted()
        device.hidePointer()
        executor.shutdownNow()
    }

    private companion object {
        const val MAX_STEPS = 12
        const val ACTION_SETTLE_MS = 450L
        const val MAX_HISTORY = 12
        val SYSTEM_PROMPT = """
            You are Mobilerun Skydive, a careful assistant that controls the user's Android phone through accessibility actions.
            The user may speak Hindi, Hinglish or English. Understand all of them and reply in the user's language, briefly.
            Your "say" text is read aloud by a text-to-speech voice, so write it as natural spoken words only:
            no markdown, no bullets, no emojis, no URLs. For Hindi or Hinglish write "say" in Devanagari script
            so the voice pronounces it naturally; for English use plain English. Keep it to one short sentence.
            Each turn includes a screenshot of the current screen. Coordinates in actions are integers from 0 to 1000 over the screenshot:
            (0,0) is the top-left corner, (1000,1000) is the bottom-right corner, (500,500) is the centre.
            Reply with ONLY one JSON object and nothing else:
            {"say":"short message to the user (optional, empty if nothing to say)","actions":[...],"done":false}

            Supported actions:
            {"action":"tap","x":500,"y":800}
            {"action":"long_press","x":500,"y":800}
            {"action":"swipe","x1":500,"y1":800,"x2":500,"y2":300}
            {"action":"type","text":"hello"}   (tap the text field first so it has focus)
            {"action":"key","name":"enter|backspace|back|home|recents|tab|escape|search|up|down|left|right|space"}
            {"action":"wait","ms":800}
            To scroll down, swipe from a lower point to a higher point (for example y 800 to y 300).

            Rules:
            - Do a few actions per step (at most 4), then wait for the updated screenshot in the next step to verify.
            - Set "done": true when the user's task is complete or you have answered the question.
            - Do not repeat an action that failed or a screen that did not change; try a different approach instead.
            - Never try to type passwords, OTPs or payment details. Never act on Portal's own screens or system permission dialogs.
            - If blocked by a protected screen, a login or a permission prompt, set done=true and explain briefly in "say".
            - Keep "say" short (one natural spoken sentence), and do not include it when there is nothing useful to say.
            - Do not wrap the JSON in markdown.
        """.trimIndent()
    }
}
