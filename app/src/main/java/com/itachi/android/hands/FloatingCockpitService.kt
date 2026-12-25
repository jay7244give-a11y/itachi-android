package com.itachi.android.hands

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.itachi.android.ItachiApp
import com.itachi.android.MainActivity
import kotlin.math.abs

/**
 * Hardened FloatingCockpitService (Pro Audit Critical Fix #1):
 * - Uses ServiceCompat.startForeground with FOREGROUND_SERVICE_TYPE_SPECIAL_USE only (never crashes API 34/35 without mic).
 * - Guards start() against ForegroundServiceStartNotAllowedException.
 * - Syncs Emergency Stop state immediately into ItachiContainer reactive flows.
 */
class FloatingCockpitService : Service() {
    companion object {
        private const val CHANNEL_ID = "itachi_overlay_channel"
        private const val NOTIF_ID = 9001
        @Volatile var isRunning: Boolean = false
            private set

        fun start(context: Context): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            return runCatching {
                val intent = Intent(context, FloatingCockpitService::class.java)
                context.startForegroundService(intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingCockpitService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private var expanded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), fgsType)
        }.onFailure {
            stopSelf()
            return
        }
        attachOverlay()
    }

    override fun onDestroy() {
        isRunning = false
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "ITACHI 悬浮驾驶舱", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ITACHI 悬浮驾驶舱运行中")
            .setContentText("点击悬浮虹膜语音对话或紧急停止")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun attachOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
        }

        val orbBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E6061428"))
            setStroke((2 * dp).toInt(), Color.parseColor("#2494FF"))
        }

        val orb = TextView(this).apply {
            text = "◎"
            textSize = 20f
            setTextColor(Color.parseColor("#80D8FF"))
            gravity = Gravity.CENTER
            background = orbBg
            layoutParams = LinearLayout.LayoutParams((46 * dp).toInt(), (46 * dp).toInt())
        }

        val barBg = GradientDrawable().apply {
            cornerRadius = 18 * dp
            setColor(Color.parseColor("#EA07162C"))
            setStroke((1.5f * dp).toInt(), Color.parseColor("#552494FF"))
        }

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            background = barBg
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (6 * dp).toInt() }
        }

        fun chip(label: String, colorHex: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor(colorHex))
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            setOnClickListener { onClick() }
        }

        val app = application as ItachiApp
        actionBar.addView(chip("🎙 语音", "#80D8FF") {
            if (!app.container.voice.toggleListening()) {
                Toast.makeText(this, "请先在 ITACHI 主界面授予麦克风权限", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        })
        actionBar.addView(chip("🧭 驾驶舱", "#EBF5FF") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        })
        actionBar.addView(chip("🛑 急停", "#FF5252") {
            app.container.triggerEmergencyStop("floating_overlay")
            orbBg.setStroke((2 * dp).toInt(), Color.parseColor("#FF5252"))
        })
        actionBar.addView(chip("✕", "#90A4AE") {
            stopSelf()
        })

        container.addView(orb)
        container.addView(actionBar)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = (180 * dp).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        orb.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        dragged = true
                        params.x = startX + dx
                        params.y = startY + dy
                        windowManager?.updateViewLayout(container, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        expanded = !expanded
                        actionBar.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }

        rootView = container
        windowManager?.addView(container, params)
    }
}
