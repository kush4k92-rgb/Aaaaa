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
 * Optional toggleable Floating Mini-Overlay HUD (requires SYSTEM_ALERT_WINDOW).
 * Displays live automation step status, 1-tap STOP, and optional Confirm button for sensitive actions.
 */
class JarvisOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var statusText: TextView? = null
    private var confirmBtn: Button? = null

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
                statusText?.text = message
                confirmBtn?.visibility = if (showConfirm) View.VISIBLE else View.GONE
            }
        }
        return START_NOT_STICKY
    }

    private fun attachOverlay() {
        val wm = windowManager ?: return
        if (rootView != null) return

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E6101C2D"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#32DFF5"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(12), dp(8), dp(10), dp(8))
        }

        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#32DFF5"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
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
            setTextColor(Color.parseColor("#EDF5FF"))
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
                removeOverlay()
                stopSelf()
            }
        }

        container.addView(dot)
        container.addView(tv)
        container.addView(confirm)
        container.addView(stop)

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
        statusText = null
        confirmBtn = null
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

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        @Volatile
        var onConfirmRequested: (() -> Unit)? = null

        fun updateStatus(context: Context, status: String, showConfirm: Boolean = false) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                val intent = Intent(context, JarvisOverlayService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_STATUS, status)
                    putExtra(EXTRA_SHOW_CONFIRM, showConfirm)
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
