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
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity

/** Runs one Gemini Live Skydive call: microphone streaming, live voice, screen capture and the overlay. */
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
    @Volatile private var session: GeminiLiveSession? = null
    private var capture: GeminiScreenCapture? = null
    @Volatile private var muted = false
    private var speaking = false
    private var working = false
    private var reconnecting = false
    private var live = false
    private var onSpeaker = false
    private var focusRequest: AudioFocusRequest? = null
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
                    if (session?.say(text) != true) {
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
            val s = GeminiLiveSession(
                context = this,
                apiKey = key,
                model = GeminiConfig.liveModel(this),
                capture = cap,
                device = device,
                worker = worker,
                events = object : GeminiLiveSession.Events {
                    override fun onReady() {
                        ready()
                    }

                    override fun onReconnecting() {
                        reconnecting = true
                        refreshStatus()
                    }

                    override fun onSpeaking(speaking: Boolean) {
                        this@SkydiveService.speaking = speaking
                        refreshStatus()
                    }

                    override fun onWorking(working: Boolean) {
                        this@SkydiveService.working = working
                        refreshStatus()
                    }

                    override fun onReply(text: String) {
                        main.post { overlay?.banner(text) }
                    }

                    override fun onError(message: String) {
                        main.post { overlay?.banner(message) }
                    }

                    override fun onFinished(message: String) {
                        finish(message, false, userStop = false)
                    }
                },
                thinkingLevel = liveThinking(SkydiveState.effort(this)),
            )
            session = s
            s.setMicEnabled(!muted)
            s.start()
            worker.post(watch)
            worker.postDelayed({ finish(getString(R.string.skydive_error_time_limit), false, userStop = false) }, MAX_SESSION_MS)
        } catch (e: Exception) {
            when {
                cancelled -> finish(null, false, userStop = true)
                else -> {
                    Log.w(TAG, "Couldn't start: ${e.javaClass.simpleName}")
                    finish(getString(R.string.skydive_error_generic), false, userStop = false)
                }
            }
        }
    }

    /** "low" keeps Gemini Live on its fastest default; stronger levels enable background thinking. */
    private fun liveThinking(effort: String): String? = when (effort) {
        "high" -> "HIGH"
        "medium" -> "MEDIUM"
        else -> null
    }

    private fun ready() {
        if (finished) return
        reconnecting = false
        if (!live) {
            live = true
            useSpeaker()
            requestFocus()
            val service = a11y
            if (service != null && service.rootInActiveWindow?.packageName == packageName) {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            SkydiveState.set(SkydiveState.Phase.Live(muted))
        }
        Log.i(TAG, "Gemini live call connected")
        main.post { overlay?.setMic(true, muted) }
        refreshStatus()
    }

    /** The status line mirrors what Gemini/Skydive is doing right now. */
    private fun refreshStatus() {
        if (finished) return
        val text = when {
            reconnecting -> getString(R.string.skydive_reconnecting)
            working -> getString(R.string.skydive_working)
            speaking -> getString(R.string.gemini_status_speaking)
            muted -> getString(R.string.skydive_muted)
            else -> getString(R.string.skydive_listening)
        }
        update(text)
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
            if (finished) return@post
            muted = !muted
            session?.setMicEnabled(!muted)
            if (SkydiveState.phase is SkydiveState.Phase.Live) {
                SkydiveState.set(SkydiveState.Phase.Live(muted))
            }
            main.post { overlay?.setMic(true, muted) }
            refreshStatus()
        }
    }

    /** Call audio plays through the loudspeaker by default, unless a headset is connected. */
    private fun useSpeaker() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audio = getSystemService(AudioManager::class.java) ?: return
        val devices = audio.availableCommunicationDevices
        if (audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || devices.any { it.type in HEADSETS }) return
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        onSpeaker = audio.setCommunicationDevice(speaker)
    }

    private fun requestFocus() {
        if (focusRequest != null) return
        val audio = getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        runCatching { audio.requestAudioFocus(req) }
        focusRequest = req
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
        focusRequest?.let { req -> runCatching { getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req) } }
        focusRequest = null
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
