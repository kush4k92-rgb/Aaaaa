package com.example.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.JarvisApp
import com.example.MainActivity
import com.example.R
import com.example.core.SpeechSessionController
import com.example.core.voice.VoiceSessionState
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android ForegroundService for continuous background Voice-to-Voice, multi-step App Automation,
 * and explicitly consented MediaProjection sessions (Android 12-15+ compliant).
 * - Holds a bounded PARTIAL_WAKE_LOCK during active sessions (cleanly released on Stop/Destroy).
 * - Runs/syncs active Voice-to-Voice state inside this ForegroundService scope.
 * - Displays live notification status ("Listening...", "Thinking...", "Speaking...", "Stopped") with 1-tap STOP.
 */
class JarvisSessionService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var currentTitle: String = "JARVIS 2.0 Active"
    private var currentFgsType: Int = 0
    private var serviceScope: CoroutineScope? = null
    private var statusSyncJob: Job? = null
    @Volatile
    private var isVoiceSessionRunning: Boolean = false
    private val serviceFocusListener = AudioManager.OnAudioFocusChangeListener { _ ->
        // Focus transitions are coordinated actively by SpeechSessionController
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopActiveSessionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                val app = application as? JarvisApp
                app?.speechController?.toggleMute()
                val muted = app?.speechController?.isMuted?.value == true
                val label = if (muted) "Muted" else app?.speechController?.voiceState?.value?.notificationLabel() ?: "Listening..."
                runCatching {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(currentTitle, label, isMuted = muted))
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_STATUS -> {
                val status = intent.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "Active..." }
                val muted = (application as? JarvisApp)?.speechController?.isMuted?.value == true
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(currentTitle, status, isMuted = muted))
            }
            ACTION_RESTORE_VOICE_STATUS -> {
                val app = application as? JarvisApp
                val voiceActive = isVoiceSessionRunning || (app?.speechController?.isUserVoiceSessionActive?.value == true)
                if (voiceActive) {
                    currentTitle = "JARVIS Voice Session"
                    startVoiceServiceSync()
                    val muted = app?.speechController?.isMuted?.value == true
                    val label = if (muted) "Muted" else app?.speechController?.voiceState?.value?.notificationLabel() ?: "Listening..."
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIFICATION_ID, buildNotification(currentTitle, label, isMuted = muted))
                    }
                }
            }
            ACTION_START_VOICE, ACTION_START_AUTOMATION, ACTION_START_PROJECTION -> {
                val action = intent.action
                val statusText = intent.getStringExtra(EXTRA_STATUS).orEmpty()
                val app = application as? JarvisApp
                val keepMicFgs = action == ACTION_START_AUTOMATION &&
                    (isVoiceSessionRunning || app?.speechController?.isUserVoiceSessionActive?.value == true)
                currentTitle = when {
                    action == ACTION_START_PROJECTION -> "JARVIS Screen Session"
                    action == ACTION_START_AUTOMATION && keepMicFgs -> "JARVIS Voice • Automating"
                    action == ACTION_START_AUTOMATION -> "JARVIS Automating Apps"
                    else -> "JARVIS Voice Session"
                }
                val body = statusText.ifBlank {
                    when (action) {
                        ACTION_START_PROJECTION -> "Screen analysis active. Tap Stop to end immediately."
                        ACTION_START_AUTOMATION -> "Automating... Tap Stop anytime."
                        else -> "Listening... Tap Stop to release microphone."
                    }
                }
                val hasMicPermission = hasMicrophonePermission(this)
                if (action == ACTION_START_VOICE && !hasMicPermission) {
                    val notification = buildNotification(
                        "JARVIS Voice Paused",
                        "Microphone permission is required to start live voice."
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        runCatching {
                            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { startForeground(NOTIFICATION_ID, notification) }
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    stopActiveSessionAndSelf()
                    return START_NOT_STICKY
                }
                acquireWakeLock()
                if (action == ACTION_START_VOICE && hasMicPermission) {
                    isVoiceSessionRunning = true
                    requestServiceAudioFocus()
                    startVoiceServiceSync()
                }
                val notification = buildNotification(currentTitle, body)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val effectiveAction = if (keepMicFgs) ACTION_START_VOICE else action
                    val fgsType = resolveSafeForegroundServiceType(effectiveAction)
                    currentFgsType = fgsType
                    runCatching {
                        startForeground(NOTIFICATION_ID, notification, fgsType)
                    }.onFailure {
                        // Fallback to dataSync if mic/projection FGS cannot start due to OS restriction
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                startForeground(
                                    NOTIFICATION_ID,
                                    notification,
                                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                                )
                            } else {
                                startForeground(NOTIFICATION_ID, notification)
                            }
                        }
                    }
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startVoiceServiceSync() {
        val activeScope = serviceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
            serviceScope = it
        }
        val app = application as? JarvisApp ?: return
        app.speechController.attachServiceScope(activeScope)
        statusSyncJob?.cancel()
        statusSyncJob = activeScope.launch {
            combine(
                app.speechController.voiceState,
                app.speechController.lastVoiceError,
                app.speechController.isMuted
            ) { vState, vErr, muted ->
                Triple(vState, vErr, muted)
            }.collect { (vState, vErr, muted) ->
                val text = when {
                    muted && (vState == VoiceSessionState.LISTENING || vState == VoiceSessionState.SPEAKING || vState == VoiceSessionState.READY) -> "Muted"
                    vState == VoiceSessionState.ERROR -> {
                        val short = vErr?.shortLabel ?: "Voice error"
                        "Error: $short"
                    }
                    else -> vState.notificationLabel()
                }
                runCatching {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(currentTitle, text, isMuted = muted))
                }
            }
        }
    }

    private fun stopVoiceServiceSync() {
        statusSyncJob?.cancel()
        statusSyncJob = null
        runCatching {
            val app = application as? JarvisApp
            app?.speechController?.attachServiceScope(null)
        }
        serviceScope?.cancel()
        serviceScope = null
    }

    private fun resolveSafeForegroundServiceType(action: String?): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return when (action) {
            ACTION_START_PROJECTION -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            ACTION_START_AUTOMATION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            }
            else -> {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            }
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:ActiveSessionLock").apply {
                setReferenceCounted(false)
                // Released explicitly when user taps STOP or service is destroyed.
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun requestServiceAudioFocus() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (audioFocusRequest != null) return
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(serviceFocusListener)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    serviceFocusListener,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
        }
    }

    private fun abandonServiceAudioFocus() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(serviceFocusListener)
            }
        }
    }

    private fun stopActiveSessionAndSelf() {
        isVoiceSessionRunning = false
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(currentTitle, "Stopped"))
        }
        stopVoiceServiceSync()
        releaseWakeLock()
        abandonServiceAudioFocus()
        runCatching {
            val app = application as JarvisApp
            app.speechController.endSession(stopService = false)
            app.automationOrchestrator.cancelActiveFlow(stopService = false)
        }
        runCatching { JarvisOverlayService.stop(this) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        stopVoiceServiceSync()
        releaseWakeLock()
        abandonServiceAudioFocus()
        super.onDestroy()
    }

    private fun buildNotification(title: String, body: String, isMuted: Boolean = false) = run {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, JarvisSessionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, JarvisSessionService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteLabel = if (isMuted) "UNMUTE" else "MUTE"
        val muteIcon = if (isMuted) android.R.drawable.ic_lock_silent_mode_off else android.R.drawable.ic_lock_silent_mode
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(muteIcon, muteLabel, muteIntent)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopIntent)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "JARVIS Active Session",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "jarvis_active_session_channel"
        const val NOTIFICATION_ID = 2001
        const val ACTION_START_VOICE = "com.example.service.ACTION_START_VOICE"
        const val ACTION_START_AUTOMATION = "com.example.service.ACTION_START_AUTOMATION"
        const val ACTION_START_PROJECTION = "com.example.service.ACTION_START_PROJECTION"
        const val ACTION_UPDATE_STATUS = "com.example.service.ACTION_UPDATE_STATUS"
        const val ACTION_RESTORE_VOICE_STATUS = "com.example.service.ACTION_RESTORE_VOICE_STATUS"
        const val ACTION_TOGGLE_MUTE = "com.example.service.ACTION_TOGGLE_MUTE"
        const val ACTION_STOP = "com.example.service.ACTION_STOP"
        const val EXTRA_STATUS = "extra_status"

        fun hasMicrophonePermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        fun startVoiceSession(context: Context, status: String = "Listening...") {
            if (!hasMicrophonePermission(context)) return
            dispatchStart(context, ACTION_START_VOICE, status)
        }

        fun startAutomationSession(context: Context, status: String = "Automating...") {
            dispatchStart(context, ACTION_START_AUTOMATION, status)
        }

        fun startProjectionSession(context: Context, status: String = "Screen analysis active...") {
            dispatchStart(context, ACTION_START_PROJECTION, status)
        }

        fun updateStatus(context: Context, status: String) {
            val intent = Intent(context, JarvisSessionService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_STATUS, status)
            }
            runCatching { context.startService(intent) }
        }

        fun restoreVoiceSessionStatus(context: Context) {
            val intent = Intent(context, JarvisSessionService::class.java).apply {
                action = ACTION_RESTORE_VOICE_STATUS
            }
            runCatching { context.startService(intent) }
        }

        fun stopSession(context: Context) {
            val intent = Intent(context, JarvisSessionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        private fun dispatchStart(context: Context, action: String, status: String) {
            val intent = Intent(context, JarvisSessionService::class.java).apply {
                this.action = action
                putExtra(EXTRA_STATUS, status)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
