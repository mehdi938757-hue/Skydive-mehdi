package com.mobilerun.portal.skydive

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Converts the user's speech into text using the phone's speech recognition service. Listening is
 * driven by [setListening]; transient errors and normal endings restart while listening is wanted.
 */
internal class GeminiSpeechInput(
    context: Context,
    private val onResult: (String) -> Unit,
    private val onError: (Int) -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    val available: Boolean = runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)
    private var recognizer: SpeechRecognizer? = null
    private var want = false
    private var listening = false
    private var destroyed = false
    private val retry = Runnable { if (want && !listening && !destroyed) begin() }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            listening = false
            onError(error)
            if (!want || destroyed) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT) return
            main.removeCallbacks(retry)
            main.postDelayed(retry, if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1000 else 450)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) onResult(text)
            if (want && !destroyed) {
                main.removeCallbacks(retry)
                main.postDelayed(retry, 300)
            }
        }
    }

    fun setListening(on: Boolean) {
        main.post {
            if (destroyed) return@post
            if (want == on) {
                if (on && !listening) begin()
                return@post
            }
            want = on
            main.removeCallbacks(retry)
            if (on) begin() else stop()
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (!available) return null
        if (recognizer == null) {
            recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(app) }.getOrNull()
            recognizer?.setRecognitionListener(listener)
        }
        return recognizer
    }

    private fun begin() {
        if (!want || listening || destroyed) return
        val r = ensureRecognizer() ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        listening = true
        val ok = runCatching { r.startListening(intent) }.isSuccess
        if (!ok) {
            listening = false
            main.removeCallbacks(retry)
            main.postDelayed(retry, 900)
        }
    }

    private fun stop() {
        listening = false
        main.removeCallbacks(retry)
        runCatching { recognizer?.cancel() }
    }

    fun destroy() {
        main.post {
            destroyed = true
            want = false
            listening = false
            main.removeCallbacks(retry)
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }
}
