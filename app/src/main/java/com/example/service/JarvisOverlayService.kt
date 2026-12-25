package com.example.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Toggleable Floating Neon Cyan Mini-Orb HUD (requires SYSTEM_ALERT_WINDOW).
 * Coordinates seamlessly with JarvisSessionService for background Voice-to-Voice,
 * live automation steps, 1-tap STOP, and sensitive-action Confirm inside other apps.
 */
class JarvisOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var orbDot: View? = null
    private var statusText: TextView? = null
    private var confirmBtn: Button? = null
    private var stopBtn: Button? = null
    private var callControlsRow: LinearLayout? = null
    private var muteAiBtn: Button? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        attachOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                onStopRequested?.invoke()
                removeOverlay()
                stopSelf()
            }
            ACTION_UPDATE -> {
                val message = intent.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "JARVIS Ready" }
                val showConfirm = intent.getBooleanExtra(EXTRA_SHOW_CONFIRM, false)
                val callMode = intent.getBooleanExtra(EXTRA_CALL_MODE, false)
                val aiMuted = intent.getBooleanExtra(EXTRA_AI_MUTED, false)
                statusText?.text = message
                confirmBtn?.visibility = if (!callMode && showConfirm) View.VISIBLE else View.GONE
                stopBtn?.visibility = if (callMode) View.GONE else View.VISIBLE
                callControlsRow?.visibility = if (callMode) View.VISIBLE else View.GONE
                muteAiBtn?.text = if (aiMuted) "Unmute AI" else "Mute AI"
                val dotColor = when {
                    message.contains("error", ignoreCase = true) -> "#FF899B"
                    message.contains("speaking", ignoreCase = true) || callMode -> "#43E5BA"
                    else -> "#32DFF5"
                }
                orbDot?.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(dotColor))
                    setStroke(dp(1), Color.parseColor("#EDF5FF"))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun attachOverlay() {
        val wm = windowManager ?: return
        if (rootView != null) return

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#EE101C2D"))
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), Color.parseColor("#32DFF5"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        val orb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#32DFF5"))
                setStroke(dp(1), Color.parseColor("#EDF5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                onOrbTapped?.invoke()
            }
        }

        val tv = TextView(this).apply {
            text = "JARVIS Active"
            setTextColor(Color.parseColor("#EDF5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val confirm = Button(this).apply {
            text = "Confirm"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#080E1A"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#32DFF5"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(2), dp(10), dp(2))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                visibility = View.GONE
                onConfirmRequested?.invoke()
            }
        }

        val stop = Button(this).apply {
            text = "STOP"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#080E1A"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF899B"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(2), dp(10), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            )
            setOnClickListener {
                onStopRequested?.invoke()
                JarvisSessionService.stopSession(this@JarvisOverlayService)
                removeOverlay()
                stopSelf()
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        topRow.addView(orb)
        topRow.addView(tv)
        topRow.addView(confirm)
        topRow.addView(stop)

        val muteBtn = Button(this).apply {
            text = "Mute AI"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.parseColor("#080E1A"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#32DFF5"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { onMuteAiRequested?.invoke() }
        }
        val takeOverBtn = Button(this).apply {
            text = "Take Over"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.parseColor("#EDF5FF"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#203249"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#32DFF5"))
            }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { onTakeOverCallRequested?.invoke() }
        }
        val endCallBtn = Button(this).apply {
            text = "End Call"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.parseColor("#080E1A"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF899B"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f)
            setOnClickListener { onEndCallRequested?.invoke() }
        }
        val callRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(muteBtn)
            addView(takeOverBtn)
            addView(endCallBtn)
        }

        container.orientation = LinearLayout.VERTICAL
        container.addView(topRow)
        container.addView(callRow)
        stopBtn = stop
        callControlsRow = callRow
        muteAiBtn = muteBtn

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            resources.displayMetrics.widthPixels - dp(32),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }

        runCatching {
            wm.addView(container, params)
            rootView = container
            orbDot = orb
            statusText = tv
            confirmBtn = confirm
            isRunning = true
        }.onFailure {
            stopSelf()
        }
    }

    private fun removeOverlay() {
        rootView?.let { v ->
            runCatching { windowManager?.removeView(v) }
        }
        rootView = null
        orbDot = null
        statusText = null
        confirmBtn = null
        stopBtn = null
        callControlsRow = null
        muteAiBtn = null
        isRunning = false
    }

    override fun onDestroy() {
        removeOverlay()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val ACTION_UPDATE = "com.example.jarvis.OVERLAY_UPDATE"
        private const val ACTION_STOP = "com.example.jarvis.OVERLAY_STOP"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_SHOW_CONFIRM = "show_confirm"
        private const val EXTRA_CALL_MODE = "call_mode"
        private const val EXTRA_AI_MUTED = "ai_muted"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        @Volatile
        var onConfirmRequested: (() -> Unit)? = null

        @Volatile
        var onOrbTapped: (() -> Unit)? = null

        @Volatile
        var onMuteAiRequested: (() -> Unit)? = null

        @Volatile
        var onTakeOverCallRequested: (() -> Unit)? = null

        @Volatile
        var onEndCallRequested: (() -> Unit)? = null

        fun updateStatus(context: Context, status: String, showConfirm: Boolean = false) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                val intent = Intent(context, JarvisOverlayService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_STATUS, status)
                    putExtra(EXTRA_SHOW_CONFIRM, showConfirm)
                    putExtra(EXTRA_CALL_MODE, false)
                }
                context.startService(intent)
            }
        }

        fun updateCallHud(context: Context, status: String, isMuted: Boolean) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                val intent = Intent(context, JarvisOverlayService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_STATUS, status)
                    putExtra(EXTRA_CALL_MODE, true)
                    putExtra(EXTRA_AI_MUTED, isMuted)
                }
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, JarvisOverlayService::class.java))
            }
            isRunning = false
        }
    }
}
