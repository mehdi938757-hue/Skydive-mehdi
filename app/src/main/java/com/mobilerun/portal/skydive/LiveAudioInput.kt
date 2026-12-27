package com.mobilerun.portal.skydive

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi

/**
 * Streams the microphone as 16 kHz mono 16-bit PCM chunks for the Gemini Live API. Uses the
 * voice-communication source with echo cancellation so Gemini can hear the user over its own
 * voice coming from the loudspeaker. Call [start] from a background thread.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class LiveAudioInput(
    private val onChunk: (ByteArray) -> Unit,
    private val onFailed: (String) -> Unit,
) {
    private var thread: Thread? = null
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var suppressor: NoiseSuppressor? = null

    val isRunning get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            onFailed("Microphone unavailable")
            return false
        }
        val rec = open(MediaRecorder.AudioSource.VOICE_COMMUNICATION, min)
            ?: open(MediaRecorder.AudioSource.MIC, min)
        if (rec == null) {
            onFailed("Microphone unavailable")
            return false
        }
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                suppressor = NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true }
            }
        }
        record = rec
        running = true
        runCatching { rec.startRecording() }.onFailure {
            running = false
            release()
            onFailed("Microphone unavailable")
            return false
        }
        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            try {
                while (running) {
                    val n = rec.read(buffer, 0, buffer.size)
                    if (n > 0) {
                        onChunk(if (n == buffer.size) buffer.copyOf() else buffer.copyOf(n))
                    } else if (n < 0) {
                        Thread.sleep(15)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "SkydiveMic").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        running = false
        runCatching { record?.stop() }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(400) }
        release()
    }

    private fun release() {
        runCatching { record?.release() }
        record = null
        runCatching { aec?.release() }
        aec = null
        runCatching { suppressor?.release() }
        suppressor = null
    }

    @SuppressLint("MissingPermission")
    private fun open(source: Int, min: Int): AudioRecord? {
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min * 4, CHUNK_BYTES * 6))
                .build()
        } catch (_: Throwable) {
            null
        } ?: return null
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return null
        }
        return rec
    }

    companion object {
        const val SAMPLE_RATE = 16000

        /** 50 ms of 16 kHz mono 16-bit PCM. */
        private const val CHUNK_BYTES = 1600
    }
}
