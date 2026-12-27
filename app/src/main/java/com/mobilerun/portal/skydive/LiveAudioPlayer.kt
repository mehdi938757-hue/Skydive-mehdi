package com.mobilerun.portal.skydive

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import java.util.ArrayDeque

/**
 * Plays Gemini Live's streaming 24 kHz mono 16-bit PCM with as little gap as possible. Chunks are
 * written non-blocking into a half-second AudioTrack buffer on a dedicated audio thread, so the
 * playback head never runs dry between network packets and an interruption ([flush]) silences the
 * voice within a few milliseconds. The audio thread owns every AudioTrack call; callbacks run on it.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class LiveAudioPlayer(
    private val onSpeaking: (Boolean) -> Unit,
) {
    private class Chunk(val data: ByteArray, val generation: Int)

    private val lock = Object()
    private val queue = ArrayDeque<Chunk>()
    private var generation = 0
    @Volatile private var closed = false
    @Volatile private var speaking = false
    private var thread: Thread? = null

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        thread = Thread({ loop() }, "SkydiveAudioOut").apply {
            isDaemon = true
            start()
        }
    }

    /** Queues one PCM chunk from the model, or drops it if the turn was already interrupted. */
    fun enqueue(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        synchronized(lock) {
            // Keep a bounded backlog if playback ever falls behind the network.
            if (queue.size >= MAX_QUEUED_CHUNKS) queue.clear()
            queue.addLast(Chunk(pcm, generation))
            lock.notifyAll()
        }
    }

    /** Interrupts the current reply at once and empties everything still queued. */
    fun flush() {
        synchronized(lock) {
            generation++
            queue.clear()
            lock.notifyAll()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            generation++
            queue.clear()
            lock.notifyAll()
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            runCatching { t.join(600) }
        }
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var out: AudioTrack? = null
        var outGen = -1
        var framesWritten = 0L
        try {
            while (!closed) {
                var next: Chunk? = null
                var gen = -1
                synchronized(lock) {
                    while (!closed && queue.isEmpty()) lock.wait()
                    if (!closed) {
                        next = queue.removeFirst()
                        gen = generation
                    }
                }
                val chunk = next ?: break
                if (chunk.generation != gen) continue

                if (out == null || outGen != gen) {
                    releaseTrack(out)
                    val created = createTrack()
                    out = created
                    outGen = gen
                    framesWritten = 0L
                    if (created == null) {
                        setSpeaking(false)
                        continue
                    }
                    setSpeaking(true)
                    val started = runCatching { created.play() }.isSuccess
                    if (!started) {
                        releaseTrack(created)
                        out = null
                        outGen = -1
                        setSpeaking(false)
                        continue
                    }
                }
                val track = out ?: continue

                var offset = 0
                val data = chunk.data
                val usable = data.size and 1.inv()
                while (offset < usable && !closed) {
                    val currentGen = synchronized(lock) { generation }
                    if (currentGen != gen) break
                    val n = runCatching {
                        track.write(data, offset, usable - offset, AudioTrack.WRITE_NON_BLOCKING)
                    }.getOrDefault(0)
                    if (n > 0) {
                        offset += n
                        framesWritten += n / 2
                    } else {
                        Thread.sleep(5)
                    }
                }

                // Wait for what we queued to be heard, unless a new chunk arrives or the turn is cut.
                while (!closed) {
                    val queueEmpty: Boolean
                    val currentGen: Int
                    synchronized(lock) {
                        queueEmpty = queue.isEmpty()
                        currentGen = generation
                    }
                    if (currentGen != gen) {
                        releaseTrack(track)
                        out = null
                        outGen = -1
                        setSpeaking(false)
                        break
                    }
                    if (!queueEmpty) break
                    val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    if (played >= framesWritten) {
                        releaseTrack(track)
                        out = null
                        outGen = -1
                        setSpeaking(false)
                        break
                    }
                    Thread.sleep(8)
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        } finally {
            releaseTrack(out)
            setSpeaking(false)
        }
    }

    private fun createTrack(): AudioTrack? {
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                // Half a second of audio absorbs network jitter; playback still starts at once.
                .setBufferSizeInBytes(maxOf(min * 2, 24000))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Throwable) {
            null
        } ?: return null
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { t.release() }
            return null
        }
        return t
    }

    private fun releaseTrack(t: AudioTrack?) {
        if (t == null) return
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.stop() }
        runCatching { t.release() }
    }

    private fun setSpeaking(value: Boolean) {
        if (speaking == value) return
        speaking = value
        runCatching { onSpeaking(value) }
    }

    companion object {
        const val SAMPLE_RATE = 24000

        /** ~8 seconds of audio at 50 ms chunks, more than the AudioTrack buffer holds. */
        private const val MAX_QUEUED_CHUNKS = 160
    }
}
