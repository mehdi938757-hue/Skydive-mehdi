package com.mobilerun.portal.skydive

import android.content.Context
import android.icu.text.Transliterator
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.annotation.RequiresApi
import okhttp3.Call
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import android.speech.tts.TextToSpeech as SystemTts

/**
 * Reads Gemini's replies aloud on its own thread. Replies are synthesised as one complete clip by
 * Gemini's latest natural voice (gemini-3.8-flash-tts) before playback starts, so the speech never
 * stutters midway; the phone's own TTS is only a fallback when Gemini's voice can't be reached.
 * [speaking] turns true before a run of replies and false after it, so the microphone can rest
 * meanwhile and Gemini doesn't hear itself.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class SkydiveVoice(
    context: Context,
    apiKey: String?,
    private val speaking: (Boolean) -> Unit,
) {
    private val app = context.applicationContext
    private val replies = SpokenReplies()
    private val lock = Object()
    private val audio = app.getSystemService(AudioManager::class.java)
    private val gemini = apiKey?.takeIf { it.isNotBlank() }?.let { GeminiTtsClient(it) }
    // Played as call audio: same route and volume, set by the volume keys.
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()
    @Volatile private var closed = false
    @Volatile private var activeCall: Call? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var system: SystemTts? = null
    private var systemFailed = false

    init {
        thread(name = "SkydiveVoice", isDaemon = true) { run() }
    }

    fun say(text: String) {
        if (closed || !replies.offer(text, System.nanoTime())) return
        synchronized(lock) { lock.notifyAll() }
    }

    /** Gemini moved on to a new request: stop the reply being read and drop the ones waiting. */
    fun hush() {
        if (closed) return
        replies.clear()
        stopSpeaking()
    }

    /** Stops talking at once; the voices are let go on the voice thread. */
    fun close() {
        if (closed) return
        closed = true
        replies.clear()
        stopSpeaking()
        synchronized(lock) { lock.notifyAll() }
    }

    /** Cancels an in-flight synthesis and silences whatever is playing right now. */
    private fun stopSpeaking() {
        activeCall?.let { call -> runCatching { call.cancel() } }
        activeCall = null
        track?.let { t ->
            // Release happens on the voice thread once its loop notices the reply is stale.
            runCatching { t.pause(); t.flush(); t.stop() }
        }
        system?.let { runCatching { it.stop() } }
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        try {
            while (!closed) {
                var reply = awaitNext() ?: break
                speaking(true)
                audio?.requestAudioFocus(focus)
                while (!closed) {
                    speak(reply)
                    // A short pause lets the room go quiet before the microphone listens again.
                    reply = replies.next() ?: run { Thread.sleep(TAIL_MS); replies.next() } ?: break
                }
                audio?.abandonAudioFocusRequest(focus)
                speaking(false)
            }
        } catch (_: InterruptedException) {
        } finally {
            activeCall?.let { runCatching { it.cancel() } }
            activeCall = null
            track?.let { t ->
                runCatching { t.pause(); t.flush(); t.stop() }
                runCatching { t.release() }
            }
            track = null
            system?.let { runCatching { it.stop(); it.shutdown() } }
            system = null
            runCatching { audio?.abandonAudioFocusRequest(focus) }
        }
    }

    private fun awaitNext(): SpokenReplies.Reply? {
        synchronized(lock) {
            while (!closed) {
                replies.next()?.let { return it }
                lock.wait()
            }
        }
        return null
    }

    /** Says [reply] unless a hush made it stale, even one that came after it was taken from the queue. */
    private fun speak(reply: SpokenReplies.Reply) {
        val text = reply.text
        val turn = reply.generation
        val tts = gemini
        if (tts != null) {
            val ok = runCatching { speakGemini(tts, text, turn) }
                .onFailure { if (live(turn)) Log.w(TAG, "Gemini voice failed: ${it.message}") }
                .isSuccess
            if (ok || !live(turn)) return
            Log.i(TAG, "Using system voice instead")
        }
        val language = ReplyLanguage.reading(text, ::toLatin, ::guesses).language
        speakSystem(text, language, turn)
        if (!closed && replies.generation != turn) Log.d(TAG, "Stopped: Gemini moved on")
    }

    private fun live(turn: Int) = !closed && replies.generation == turn

    /** Fetches the whole sentence from Gemini TTS, then plays the buffered clip without gaps. */
    private fun speakGemini(tts: GeminiTtsClient, text: String, turn: Int) {
        val started = SystemClock.elapsedRealtime()
        val speech = tts.synthesize(
            text,
            isCancelled = { !live(turn) },
            onCall = { call ->
                activeCall = call
                if (!live(turn)) runCatching { call.cancel() }
            },
        )
        activeCall = null
        if (!live(turn)) return
        Log.d(
            TAG,
            "Gemini voice ready in ${SystemClock.elapsedRealtime() - started} ms " +
                "(${speech.pcm.size / (2 * speech.channels)} frames at ${speech.sampleRate} Hz)",
        )
        playSpeech(speech, turn)
    }

    private fun playSpeech(speech: SpeechAudio, turn: Int) {
        val pcm = speech.pcm
        val frameBytes = 2 * speech.channels
        val frames = pcm.size / frameBytes
        if (frames <= 0) throw java.io.IOException("Gemini voice returned empty audio")
        val channelMask = if (speech.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(speech.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw java.io.IOException("Audio playback unavailable")
        val bytes = frames * frameBytes
        val out = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(speech.sampleRate)
                .setChannelMask(channelMask)
                .build())
            // The whole clip fits in the buffer, so the playback head never runs dry mid-sentence.
            .setBufferSizeInBytes(maxOf(min * 2, bytes))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = out
        try {
            out.play()
            var written = 0
            while (written < bytes && live(turn)) {
                val n = out.write(pcm, written, bytes - written, AudioTrack.WRITE_BLOCKING)
                if (n <= 0) break
                written += n
            }
            if (!live(turn)) return
            // Wait until everything buffered has actually been heard (or the reply is cut).
            val deadline = SystemClock.elapsedRealtime() + frames * 1000L / speech.sampleRate + 1_500L
            while (live(turn) &&
                (out.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < frames &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                Thread.sleep(15)
            }
        } finally {
            if (track === out) track = null
            runCatching { out.pause(); out.flush() }
            runCatching { out.stop() }
            runCatching { out.release() }
        }
    }

    private fun speakSystem(text: String, language: Locale?, turn: Int) {
        if (systemFailed) return
        val tts = system ?: openSystem() ?: return
        useLanguage(tts, language)
        val done = CountDownLatch(1)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = done.countDown()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = done.countDown()
            override fun onError(utteranceId: String?, errorCode: Int) = done.countDown()

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = done.countDown()
        })
        if (!live(turn) || tts.speak(text, SystemTts.QUEUE_FLUSH, null, UUID.randomUUID().toString()) != SystemTts.SUCCESS) return
        if (!live(turn)) tts.stop()
        // Speech runs near 15 characters a second; this only guards against a lost callback.
        done.await(5_000L + text.length * 150L, TimeUnit.MILLISECONDS)
    }

    /** Android's on-device guesses at the language of [text]. */
    private fun guesses(text: String): List<Pair<Locale, Float>> = runCatching {
        val classifier = app.getSystemService(TextClassificationManager::class.java)?.textClassifier
        val result = classifier?.detectLanguage(TextLanguage.Request.Builder(text).build())
        (0 until (result?.localeHypothesisCount ?: 0)).map { i ->
            result!!.getLocale(i).let { it.toLocale() to result.getConfidenceScore(it) }
        }
    }.getOrDefault(emptyList())

    /** Other scripts in Latin letters, where Android can write them. */
    private fun toLatin(text: String): String? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null
        else runCatching { Transliterator.getInstance("Any-Latin; Latin-ASCII").transliterate(text) }.getOrNull()

    /** Reads in the reply's language when the engine has it, else in the engine's default voice. */
    private fun useLanguage(tts: SystemTts, language: Locale?) {
        if (language != null && tts.isLanguageAvailable(language) >= SystemTts.LANG_AVAILABLE) {
            tts.setLanguage(language)
            Log.d(TAG, "System voice in ${language.toLanguageTag()}")
        } else {
            tts.defaultVoice?.let { tts.voice = it }
        }
    }

    private fun openSystem(): SystemTts? {
        val ready = CountDownLatch(1)
        var ok = false
        val tts = try {
            SystemTts(app) { status ->
                ok = status == SystemTts.SUCCESS
                ready.countDown()
            }
        } catch (e: RuntimeException) {
            systemFailed = true
            Log.w(TAG, "System voice unavailable: ${e.message}")
            return null
        }
        if (!ready.await(5, TimeUnit.SECONDS) || !ok) {
            systemFailed = true
            tts.shutdown()
            Log.w(TAG, "System voice didn't start")
            return null
        }
        tts.setAudioAttributes(attributes)
        system = tts
        return tts
    }

    private companion object {
        const val TAG = "SkydiveVoice"
        const val TAIL_MS = 300L
    }
}
