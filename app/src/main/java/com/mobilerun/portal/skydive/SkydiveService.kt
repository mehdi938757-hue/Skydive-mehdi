package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity

/** Runs one Gemini-powered Skydive session: screen capture, speech input, the agent and the overlay. */
@RequiresApi(Build.VERSION_CODES.R)
class SkydiveService : Service() {
    companion object {
        private const val TAG = "SkydiveService"
        private const val CHANNEL = "skydive"
        private const val NOTIFICATION_ID = 7301
        private const val ACTION_START = "com.mobilerun.portal.skydive.START"
        private const val ACTION_STOP = "com.mobilerun.portal.skydive.STOP"
        private const val ACTION_SAY = "com.mobilerun.portal.skydive.SAY"
        private const val EXTRA_PROJECTION = "projection"
        private const val EXTRA_TEXT = "text"
        private const val MAX_SESSION_MS = 30 * 60_000L
        private val HEADSETS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
        )

        @Volatile private var current: SkydiveService? = null

        fun start(context: Context, projection: Intent) {
            context.startForegroundService(Intent(context, SkydiveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PROJECTION, projection))
        }

        fun stop(context: Context) {
            if (current == null) return SkydiveState.set(SkydiveState.Phase.Idle)
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_STOP))
        }

        fun say(context: Context, text: String) {
            if (current == null) return
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_SAY).putExtra(EXTRA_TEXT, text))
        }

        /** Portal's accessibility service went away: nothing can be controlled any more. */
        fun accessibilityLost() {
            current?.let { s -> s.worker.post { s.finish(s.getString(R.string.skydive_error_accessibility), false, userStop = false) } }
        }
    }

    private val thread = HandlerThread("Skydive").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var overlay: SkydiveOverlay? = null
    private var a11y: AccessibilityService? = null
    @Volatile private var session: GeminiSkydiveSession? = null
    private var capture: GeminiScreenCapture? = null
    private var speech: GeminiSpeechInput? = null
    private var voice: SkydiveVoice? = null
    @Volatile private var muted = false
    private var speaking = false
    private var busy = false
    private var onSpeaker = false
    @Volatile private var speechAvailable = true
    @Volatile private var finished = false
    @Volatile private var cancelled = false
    @Volatile private var destroyed = false
    private var started = false
    private var foregroundPkg: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!started) stopSelf()
                cancelled = true
                if (started && session == null) abandonSetup()
                worker.post { finish(null, false, userStop = true) }
            }
            ACTION_SAY -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                worker.post {
                    if (session?.say(text) == true) {
                        voice?.hush()
                        syncSpeech()
                    } else {
                        main.post { Toast.makeText(this, R.string.skydive_say_busy, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            ACTION_START -> begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        if (started) {
            // The previous session is still shutting down: keep the foreground promise, then ask again once it has gone.
            if (finished || cancelled) {
                goForeground()
                main.postDelayed({ startForegroundService(intent) }, 400)
            }
            return
        }
        started = true
        current = this
        goForeground()
        SkydiveState.set(SkydiveState.Phase.Connecting)
        val projection = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        val service = MobilerunAccessibilityService.getInstance()
        if (projection == null || service == null) {
            worker.post { finish(getString(R.string.skydive_error_accessibility), false, userStop = false) }
            return
        }
        a11y = service
        val view = SkydiveOverlay(service, onStop = { stop(this) }, onToggleMic = ::toggleMic, onType = ::openSay)
        overlay = view
        view.show()
        view.setStatus(getString(R.string.skydive_connecting))
        view.setMic(true, muted)
        worker.post { connect(service, view, projection) }
    }

    private fun goForeground() = startForeground(NOTIFICATION_ID, notification(getString(R.string.skydive_connecting)),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

    /** Stop while connecting: the worker may be waiting on the network, so let go of the screen right away. */
    private fun abandonSetup() {
        overlay?.close()
        overlay = null
        SkydiveState.set(SkydiveState.Phase.Idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun connect(service: AccessibilityService, view: SkydiveOverlay, projection: Intent) {
        try {
            val key = GeminiConfig.apiKey(this)
            if (key.isNullOrBlank()) {
                finish(getString(R.string.gemini_key_required), false, userStop = false)
                return
            }
            val model = GeminiConfig.model(this)
            if (SkydiveState.speakReplies(this)) PhononModel.fetch(this)
            voice = SkydiveVoice(this) { on ->
                worker.post {
                    speaking = on
                    refreshStatus()
                    syncSpeech()
                }
            }
            val cap = GeminiScreenCapture(this, projection) {
                worker.post { finish(getString(R.string.skydive_error_share_stopped), false, userStop = false) }
            }
            capture = cap
            if (cancelled) {
                cap.close()
                finish(null, false, userStop = true)
                return
            }
            val device = DeviceHands(service, view, worker)
            val api = GeminiApiClient(key, model)
            val sp = GeminiSpeechInput(
                this,
                onResult = { text ->
                    worker.post {
                        if (session?.say(text) == true) {
                            voice?.hush()
                        }
                        syncSpeech()
                    }
                },
                onError = { code ->
                    if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        worker.post {
                            speechAvailable = false
                            refreshStatus()
                            syncSpeech()
                        }
                    }
                },
            )
            speech = sp
            speechAvailable = sp.available
            val s = GeminiSkydiveSession(api, cap, device, worker, object : GeminiSkydiveSession.Events {
                override fun onReady() {
                    ready()
                }

                override fun onBusy(value: Boolean) {
                    busy = value
                    refreshStatus()
                    syncSpeech()
                }

                override fun onReply(text: String) {
                    main.post { overlay?.banner(text) }
                    if (SkydiveState.speakReplies(this@SkydiveService)) voice?.say(text)
                    syncSpeech()
                }

                override fun onError(message: String) {
                    main.post { overlay?.banner(message) }
                    syncSpeech()
                }

                override fun onFinished(message: String) {
                    finish(message, false, userStop = false)
                }
            })
            session = s
            s.start()
            worker.post(watch)
            worker.postDelayed({ finish(getString(R.string.skydive_error_time_limit), false, userStop = false) }, MAX_SESSION_MS)
        } catch (e: Exception) {
            when {
                cancelled -> finish(null, false, userStop = true)
                else -> {
                    Log.w(TAG, "Couldn't start", e)
                    finish(e.message ?: getString(R.string.skydive_error_generic), false, userStop = false)
                }
            }
        }
    }

    private fun ready() {
        if (finished) return
        useSpeaker()
        val service = a11y ?: return
        Log.i(TAG, "Gemini session live")
        if (service.rootInActiveWindow?.packageName == packageName) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
        SkydiveState.set(SkydiveState.Phase.Live(muted))
        main.post { overlay?.setMic(true, muted) }
        refreshStatus()
        syncSpeech()
    }

    /** The status line mirrors what Gemini/Skydive is doing right now. */
    private fun refreshStatus() {
        if (finished) return
        val text = when {
            busy -> getString(R.string.gemini_status_thinking)
            muted -> getString(R.string.skydive_muted)
            speaking && !SkydiveState.keepListening(this) -> getString(R.string.gemini_status_speaking)
            !speechAvailable -> getString(R.string.gemini_voice_unavailable)
            else -> getString(R.string.skydive_listening)
        }
        update(text)
    }

    /** Speech recognition only runs while the mic is on, Gemini is idle and it isn't talking over the user. */
    private fun syncSpeech() {
        val want = !finished && !muted && !busy && speechAvailable &&
            !(speaking && !SkydiveState.keepListening(this))
        speech?.setListening(want)
    }

    /** Keeps the dock above the keyboard and notices app switches. */
    private val watch = object : Runnable {
        override fun run() {
            if (finished) return
            val service = a11y ?: return
            val windows = runCatching { service.windows }.getOrDefault(emptyList())
            val ime = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val keyboardTop = ime?.let { Rect().also(it::getBoundsInScreen).top }
            main.post { overlay?.keyboardTop(keyboardTop) }
            val pkg = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString()
            if (pkg != null && pkg != packageName && pkg != foregroundPkg) {
                foregroundPkg = pkg
                session?.windowChanged()
            }
            worker.postDelayed(this, 150)
        }
    }

    private fun toggleMic() {
        worker.post {
            muted = !muted
            if (SkydiveState.phase is SkydiveState.Phase.Live) {
                SkydiveState.set(SkydiveState.Phase.Live(muted))
            }
            main.post { overlay?.setMic(true, muted) }
            refreshStatus()
            syncSpeech()
        }
    }

    /** Voice replies play through the loudspeaker by default, unless a headset is connected. */
    private fun useSpeaker() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audio = getSystemService(AudioManager::class.java) ?: return
        val devices = audio.availableCommunicationDevices
        if (audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || devices.any { it.type in HEADSETS }) return
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        onSpeaker = audio.setCommunicationDevice(speaker)
    }

    private fun openSay() {
        startActivity(Intent(this, SkydiveSayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
    }

    private fun update(status: String) {
        main.post { overlay?.setStatus(status) }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(status))
    }

    /** Ends the session once; safe from any path. Runs on the worker thread. */
    private fun finish(message: String?, accessDenied: Boolean, userStop: Boolean) {
        if (finished) return
        finished = true
        worker.removeCallbacksAndMessages(null)
        // That may have dropped onDestroy's quit: the thread must still end.
        if (destroyed) thread.quitSafely()
        session?.close()
        session = null
        capture?.close()
        capture = null
        speech?.destroy()
        speech = null
        voice?.close()
        voice = null
        if (onSpeaker && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(AudioManager::class.java)?.clearCommunicationDevice()
        onSpeaker = false
        main.post {
            overlay?.close()
            overlay = null
            SkydiveState.set(if (message == null) SkydiveState.Phase.Idle else SkydiveState.Phase.Ended(message, accessDenied))
            if (message != null && !userStop) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        destroyed = true
        worker.post {
            if (!finished) finish(null, false, userStop = true)
            thread.quitSafely()
        }
        if (current === this) current = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.skydive_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SkydiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_skydive)
            .setContentTitle(getString(R.string.skydive_notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.skydive_stop), stop).build())
            .build()
    }
}
