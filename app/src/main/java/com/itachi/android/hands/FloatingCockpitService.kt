package com.itachi.android.hands

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.itachi.android.ItachiApp
import com.itachi.android.MainActivity
import com.itachi.android.service.VoiceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Visual states rendered by the Floating Oculus Iris.
 */
enum class FloatingIrisVisualState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR_FLASH
}

/**
 * Pure-Kotlin geometry & edge-snap calculations for Floating Oculus Iris (100% JVM unit-testable).
 */
object FloatingIrisGeometry {
    data class SnapTarget(val x: Int, val y: Int, val dockedRight: Boolean)

    fun clampX(rawX: Int, screenWidth: Int, eyeSizePx: Int): Int {
        val maxX = (screenWidth - eyeSizePx).coerceAtLeast(0)
        return rawX.coerceIn(0, maxX)
    }

    fun clampY(rawY: Int, screenHeight: Int, eyeSizePx: Int, topMarginPx: Int, bottomMarginPx: Int): Int {
        val maxY = (screenHeight - eyeSizePx - bottomMarginPx).coerceAtLeast(topMarginPx)
        return rawY.coerceIn(topMarginPx, maxY)
    }

    fun computeSnapTarget(
        currentX: Int,
        currentY: Int,
        screenWidth: Int,
        screenHeight: Int,
        eyeSizePx: Int,
        edgeMarginPx: Int,
        topMarginPx: Int,
        bottomMarginPx: Int
    ): SnapTarget {
        val eyeCenterX = currentX + eyeSizePx / 2
        val dockedRight = eyeCenterX >= screenWidth / 2
        val targetX = if (dockedRight) {
            (screenWidth - eyeSizePx - edgeMarginPx).coerceAtLeast(0)
        } else {
            edgeMarginPx.coerceAtLeast(0)
        }
        val targetY = clampY(currentY, screenHeight, eyeSizePx, topMarginPx, bottomMarginPx)
        return SnapTarget(targetX, targetY, dockedRight)
    }

    fun resolveVisualState(
        voiceMode: VoiceMode,
        assistantMood: String,
        halted: Boolean,
        errorFlashActive: Boolean
    ): FloatingIrisVisualState = when {
        halted || errorFlashActive -> FloatingIrisVisualState.ERROR_FLASH
        voiceMode == VoiceMode.LISTENING -> FloatingIrisVisualState.LISTENING
        voiceMode == VoiceMode.THINKING || assistantMood == "thinking" -> FloatingIrisVisualState.THINKING
        voiceMode == VoiceMode.SPEAKING -> FloatingIrisVisualState.SPEAKING
        else -> FloatingIrisVisualState.IDLE
    }
}

/**
 * Pure-Kotlin 3-state touch gesture classifier (Click / Long-Press >= 500ms / Drag > touchSlop).
 */
class FloatingGestureTracker(private val touchSlopPx: Float) {
    var downRawX: Float = 0f
        private set
    var downRawY: Float = 0f
        private set
    var startWindowX: Int = 0
        private set
    var startWindowY: Int = 0
        private set
    var isDragging: Boolean = false
        private set
    var longPressFired: Boolean = false
        private set

    fun onDown(rawX: Float, rawY: Float, windowX: Int, windowY: Int) {
        downRawX = rawX
        downRawY = rawY
        startWindowX = windowX
        startWindowY = windowY
        isDragging = false
        longPressFired = false
    }

    /**
     * Returns true once movement exceeds [touchSlopPx] and the touch has transitioned to dragging.
     */
    fun onMove(rawX: Float, rawY: Float): Boolean {
        if (longPressFired) return false
        val dist = hypot((rawX - downRawX).toDouble(), (rawY - downRawY).toDouble()).toFloat()
        if (!isDragging && dist > touchSlopPx) {
            isDragging = true
        }
        return isDragging
    }

    /**
     * Marks long-press fired if not already dragging. Returns true if long-press should execute.
     */
    fun onLongPressTimeout(): Boolean {
        if (isDragging || longPressFired) return false
        longPressFired = true
        return true
    }

    enum class UpOutcome { CLICK, DRAG_END, LONG_PRESS_CONSUMED }

    fun onUp(): UpOutcome = when {
        longPressFired -> UpOutcome.LONG_PRESS_CONSUMED
        isDragging -> UpOutcome.DRAG_END
        else -> UpOutcome.CLICK
    }
}

/**
 * Lightweight hardware-accelerated Canvas View rendering the circular ITACHI Oculus Iris
 * with zero square clipping and state-driven animations (Idle / Listening / Thinking / Speaking / Error).
 */
private class FloatingIrisView(context: Context) : View(context) {
    private var visualState: FloatingIrisVisualState = FloatingIrisVisualState.IDLE
    private var voiceLevel: Float = 0f
    private var animPhase: Float = 0f

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E6040914")
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fiberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arcRect = RectF()
    private val innerRect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 6000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { va ->
            animPhase = va.animatedValue as Float
            invalidate()
        }
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun startAnimation() {
        if (!animator.isStarted) animator.start()
    }

    fun stopAnimation() {
        if (animator.isRunning || animator.isStarted) animator.cancel()
    }

    fun updateState(state: FloatingIrisVisualState, level: Float) {
        val changed = visualState != state || kotlin.math.abs(voiceLevel - level) > 0.03f
        visualState = state
        voiceLevel = level.coerceIn(0f, 1f)
        if (changed) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val maxR = min(cx, cy)
        val baseR = maxR * 0.78f
        val dp = resources.displayMetrics.density

        val breath = 0.5f + 0.5f * sin(animPhase * 2f * PI.toFloat() * 2f)
        val fastPulse = 0.5f + 0.5f * sin(animPhase * 2f * PI.toFloat() * 6f)

        val (primaryColor, brightColor, glowAlpha) = when (visualState) {
            FloatingIrisVisualState.IDLE -> Triple(
                Color.parseColor("#2494FF"),
                Color.parseColor("#7AD3FF"),
                (0.24f + 0.14f * breath)
            )
            FloatingIrisVisualState.LISTENING -> Triple(
                Color.parseColor("#00D4FF"),
                Color.parseColor("#B8F2FF"),
                (0.36f + 0.28f * fastPulse + 0.18f * voiceLevel).coerceAtMost(0.75f)
            )
            FloatingIrisVisualState.THINKING -> Triple(
                Color.parseColor("#FFA326"),
                Color.parseColor("#FFD180"),
                (0.32f + 0.20f * breath)
            )
            FloatingIrisVisualState.SPEAKING -> Triple(
                Color.parseColor("#39D98A"),
                Color.parseColor("#9EF5C8"),
                (0.28f + 0.22f * fastPulse + 0.15f * voiceLevel).coerceAtMost(0.68f)
            )
            FloatingIrisVisualState.ERROR_FLASH -> Triple(
                Color.parseColor("#FF4D5A"),
                Color.parseColor("#FF8A65"),
                (0.45f + 0.30f * fastPulse).coerceAtMost(0.80f)
            )
        }

        // 1. Soft radial glow strictly inside circular bounds (zero square clipping)
        val glowRadius = (baseR * (1.12f + 0.12f * breath)).coerceAtMost(maxR)
        glowPaint.shader = RadialGradient(
            cx, cy, glowRadius.coerceAtLeast(1f),
            intArrayOf(withAlpha(primaryColor, glowAlpha), Color.TRANSPARENT),
            floatArrayOf(0.35f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, glowRadius, glowPaint)

        // 2. Listening expanding pulse ring
        if (visualState == FloatingIrisVisualState.LISTENING) {
            val waveProgress = (animPhase * 4f) % 1f
            val waveR = baseR * 0.72f + (maxR - baseR * 0.72f) * waveProgress
            arcPaint.color = withAlpha(brightColor, (1f - waveProgress) * (0.65f + 0.25f * voiceLevel))
            arcPaint.strokeWidth = 1.8f * dp
            canvas.drawCircle(cx, cy, waveR.coerceAtMost(maxR - dp), arcPaint)
        }

        // 3. Obsidian circular eye body
        val discR = baseR * 0.80f
        canvas.drawCircle(cx, cy, discR, discPaint)

        // 4. Outer 3 rotating cage arcs (faster golden spin when thinking)
        val spinSpeed = when (visualState) {
            FloatingIrisVisualState.THINKING -> 4f
            FloatingIrisVisualState.LISTENING -> 2f
            else -> 1f
        }
        val spinDeg = (animPhase * 360f * spinSpeed) % 360f
        val cageR = baseR * 0.84f
        arcRect.set(cx - cageR, cy - cageR, cx + cageR, cy + cageR)
        arcPaint.strokeWidth = (if (visualState == FloatingIrisVisualState.THINKING) 2.2f else 1.7f) * dp
        arcPaint.color = withAlpha(primaryColor, 0.90f)
        val segments = arrayOf(-20f to 96f, 102f to 66f, 186f to 132f)
        for (i in segments.indices) {
            val (start, sweep) = segments[i]
            val dir = if (i == 1) -0.9f else 1.0f
            canvas.drawArc(arcRect, start + spinDeg * dir, sweep, false, arcPaint)
        }

        // 5. Inner iris lattice (12-point golden Deep Focus rays when thinking, soft cyan fibers otherwise)
        val rayCount = 12
        val innerR = discR * (0.34f + voiceLevel * 0.08f)
        val outerFiberR = discR * 0.84f
        fiberPaint.strokeWidth = 1.1f * dp
        fiberPaint.color = withAlpha(
            brightColor,
            if (visualState == FloatingIrisVisualState.THINKING) 0.72f else 0.42f + 0.25f * breath
        )
        val raySpinRad = Math.toRadians((spinDeg * 0.5).toDouble())
        for (i in 0 until rayCount) {
            val angle = raySpinRad + (2.0 * PI * i / rayCount)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            canvas.drawLine(
                cx + innerR * cosA,
                cy + innerR * sinA,
                cx + outerFiberR * cosA,
                cy + outerFiberR * sinA,
                fiberPaint
            )
        }

        // 6. Pupil ring + glowing core
        innerRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
        arcPaint.strokeWidth = 1.6f * dp
        arcPaint.color = withAlpha(brightColor, 0.92f)
        canvas.drawOval(innerRect, arcPaint)

        val coreR = innerR * (0.52f + 0.16f * (if (visualState == FloatingIrisVisualState.LISTENING) fastPulse else breath))
        corePaint.color = withAlpha(brightColor, 0.95f)
        canvas.drawCircle(cx, cy, coreR, corePaint)
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}

/**
 * Upgraded FloatingCockpitService ("Floating Oculus Iris"):
 * - Single circular transparent 60dp Oculus Iris eye with zero square frame.
 * - Uses FOREGROUND_SERVICE_TYPE_SPECIAL_USE only (API 34/35 safe without RECORD_AUDIO).
 * - 3-state gesture engine (Click = voice toggle, Long-Press 500ms = haptic + full Cockpit,
 *   Drag > scaledTouchSlop = follow finger + animated edge-snap persisted in SharedPreferences).
 * - Inner-side translucent mini status bubble with 3-second auto fade-out.
 * - Notification quick actions ("展開全介面" / "關閉懸浮窗") and foreground-activity auto-hide.
 */
class FloatingCockpitService : Service() {
    companion object {
        private const val CHANNEL_ID = "itachi_overlay_channel"
        private const val NOTIF_ID = 9001
        private const val PREFS_NAME = "itachi_floating_iris_prefs"
        private const val KEY_DOCK_RIGHT = "dock_right"
        private const val KEY_POS_Y = "pos_y"

        const val ACTION_STOP = "com.itachi.android.action.FLOATING_STOP"
        const val ACTION_SET_VISIBILITY = "com.itachi.android.action.FLOATING_SET_VISIBILITY"
        const val EXTRA_VISIBLE = "extra_visible"

        private const val EYE_SIZE_DP = 60
        private const val EDGE_MARGIN_DP = 8
        private const val BUBBLE_GAP_DP = 8
        private const val LONG_PRESS_TIMEOUT_MS = 500L
        private const val BUBBLE_AUTO_HIDE_MS = 3000L
        private const val ERROR_FLASH_DURATION_MS = 900L

        private val _runningFlow = MutableStateFlow(false)
        val runningFlow: StateFlow<Boolean> = _runningFlow.asStateFlow()

        val isRunning: Boolean
            get() = _runningFlow.value

        fun start(context: Context, initiallyVisible: Boolean = true): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            return runCatching {
                val intent = Intent(context, FloatingCockpitService::class.java).apply {
                    putExtra(EXTRA_VISIBLE, initiallyVisible)
                }
                context.startForegroundService(intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, FloatingCockpitService::class.java))
            }
        }

        fun setOverlayVisible(context: Context, visible: Boolean) {
            if (!isRunning) return
            runCatching {
                val intent = Intent(context, FloatingCockpitService::class.java).apply {
                    action = ACTION_SET_VISIBILITY
                    putExtra(EXTRA_VISIBLE, visible)
                }
                context.startService(intent)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var irisView: FloatingIrisView? = null
    private var eyeParams: WindowManager.LayoutParams? = null
    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var snapAnimator: ValueAnimator? = null

    private var dockedRight: Boolean = true
    private var overlayVisible: Boolean = true
    private var errorFlashActive: Boolean = false
    private var hadActiveTurnOrVoice: Boolean = false
    private var lastObservedTurnId: Long = -1L

    private val hideBubbleRunnable = Runnable {
        val bv = bubbleView ?: return@Runnable
        bv.animate().cancel()
        bv.animate()
            .alpha(0f)
            .setDuration(280L)
            .withEndAction {
                bv.visibility = View.GONE
                bv.alpha = 1f
            }
            .start()
    }

    private val clearErrorFlashRunnable = Runnable {
        errorFlashActive = false
        syncVisualFromContainer()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _runningFlow.value = true
        ensureChannel()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), fgsType)
        }.onFailure {
            _runningFlow.value = false
            stopSelf()
            return
        }
        attachOverlay()
        observeContainerState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_VISIBILITY -> {
                val visible = intent.getBooleanExtra(EXTRA_VISIBLE, true)
                applyOverlayVisibility(visible)
            }
            else -> {
                if (intent != null && intent.hasExtra(EXTRA_VISIBLE)) {
                    applyOverlayVisibility(intent.getBooleanExtra(EXTRA_VISIBLE, true))
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _runningFlow.value = false
        runCatching { mainHandler.removeCallbacksAndMessages(null) }
        runCatching { snapAnimator?.cancel() }
        snapAnimator = null
        runCatching { serviceScope.cancel() }

        irisView?.let { v ->
            runCatching { v.stopAnimation() }
            safeRemoveView(v)
        }
        irisView = null

        bubbleView?.let { v ->
            runCatching { v.animate().cancel() }
            safeRemoveView(v)
        }
        bubbleView = null
        eyeParams = null
        bubbleParams = null
        windowManager = null
        super.onDestroy()
    }

    private fun safeRemoveView(view: View) {
        val wm = windowManager ?: return
        try {
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "ITACHI 懸浮之眼", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, FloatingCockpitService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ITACHI 懸浮之眼運行中")
            .setContentText("短按語音對話 · 長按展開全介面 · 拖曳自動貼邊")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_view, "展開全介面", openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "關閉懸浮窗", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun screenMetrics(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun attachOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val dp = resources.displayMetrics.density
        val eyeSizePx = (EYE_SIZE_DP * dp).toInt()
        val edgeMarginPx = (EDGE_MARGIN_DP * dp).toInt()
        val topMarginPx = (36 * dp).toInt()
        val bottomMarginPx = (72 * dp).toInt()
        val (screenW, screenH) = screenMetrics()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        dockedRight = prefs.getBoolean(KEY_DOCK_RIGHT, true)
        val savedY = prefs.getInt(KEY_POS_Y, (screenH * 0.35f).toInt())
        val initialY = FloatingIrisGeometry.clampY(savedY, screenH, eyeSizePx, topMarginPx, bottomMarginPx)
        val initialX = if (dockedRight) {
            (screenW - eyeSizePx - edgeMarginPx).coerceAtLeast(0)
        } else {
            edgeMarginPx
        }

        // 1. Mini status bubble window (positioned on screen-center side of the eye)
        val bubbleBg = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.parseColor("#D907162C"))
            setStroke((1f * dp).toInt().coerceAtLeast(1), Color.parseColor("#882494FF"))
        }
        val bubble = TextView(this).apply {
            background = bubbleBg
            setTextColor(Color.parseColor("#EBF5FF"))
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (screenW * 0.56f).toInt().coerceAtLeast((160 * dp).toInt())
            setPadding((12 * dp).toInt(), (7 * dp).toInt(), (12 * dp).toInt(), (7 * dp).toInt())
            visibility = View.GONE
        }
        val bParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        bubbleView = bubble
        bubbleParams = bParams
        positionBubbleForEye(initialX, initialY, eyeSizePx)
        runCatching { wm.addView(bubble, bParams) }

        // 2. Single circular transparent Oculus Iris eye window
        val eye = FloatingIrisView(this)
        val eParams = WindowManager.LayoutParams(
            eyeSizePx,
            eyeSizePx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val gesture = FloatingGestureTracker(touchSlop)
        val longPressRunnable = Runnable {
            if (gesture.onLongPressTimeout()) {
                runCatching { eye.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                openFullCockpit(requestMicPermission = false)
            }
        }

        eye.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    gesture.onDown(event.rawX, event.rawY, eParams.x, eParams.y)
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_TIMEOUT_MS)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gesture.onMove(event.rawX, event.rawY)) {
                        mainHandler.removeCallbacks(longPressRunnable)
                        hideBubbleImmediately()
                        val (curW, curH) = screenMetrics()
                        val nx = FloatingIrisGeometry.clampX(
                            gesture.startWindowX + (event.rawX - gesture.downRawX).toInt(),
                            curW,
                            eyeSizePx
                        )
                        val ny = FloatingIrisGeometry.clampY(
                            gesture.startWindowY + (event.rawY - gesture.downRawY).toInt(),
                            curH,
                            eyeSizePx,
                            topMarginPx,
                            bottomMarginPx
                        )
                        eParams.x = nx
                        eParams.y = ny
                        runCatching { wm.updateViewLayout(eye, eParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    when (gesture.onUp()) {
                        FloatingGestureTracker.UpOutcome.CLICK -> {
                            eye.performClick()
                            handleShortClick()
                        }
                        FloatingGestureTracker.UpOutcome.DRAG_END -> {
                            snapToNearestEdge(eye, eParams, eyeSizePx, edgeMarginPx, topMarginPx, bottomMarginPx)
                        }
                        FloatingGestureTracker.UpOutcome.LONG_PRESS_CONSUMED -> Unit
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (gesture.isDragging) {
                        snapToNearestEdge(eye, eParams, eyeSizePx, edgeMarginPx, topMarginPx, bottomMarginPx)
                    }
                    true
                }
                else -> false
            }
        }

        irisView = eye
        eyeParams = eParams
        runCatching {
            wm.addView(eye, eParams)
            eye.startAnimation()
        }.onFailure {
            stopSelf()
        }
    }

    private fun handleShortClick() {
        val app = application as? ItachiApp ?: return
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            triggerErrorFlash("需要麥克風權限，請於主介面授權")
            openFullCockpit(requestMicPermission = true)
            return
        }
        hadActiveTurnOrVoice = true
        val ok = app.container.voice.toggleListening()
        if (!ok) {
            triggerErrorFlash("無法啟動語音，請確認麥克風權限")
            openFullCockpit(requestMicPermission = true)
        }
    }

    private fun openFullCockpit(requestMicPermission: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (requestMicPermission) {
                putExtra(MainActivity.EXTRA_REQUEST_MIC_PERMISSION, true)
            }
        }
        runCatching { startActivity(intent) }
    }

    private fun snapToNearestEdge(
        eye: FloatingIrisView,
        eParams: WindowManager.LayoutParams,
        eyeSizePx: Int,
        edgeMarginPx: Int,
        topMarginPx: Int,
        bottomMarginPx: Int
    ) {
        val wm = windowManager ?: return
        val (screenW, screenH) = screenMetrics()
        val snap = FloatingIrisGeometry.computeSnapTarget(
            currentX = eParams.x,
            currentY = eParams.y,
            screenWidth = screenW,
            screenHeight = screenH,
            eyeSizePx = eyeSizePx,
            edgeMarginPx = edgeMarginPx,
            topMarginPx = topMarginPx,
            bottomMarginPx = bottomMarginPx
        )
        dockedRight = snap.dockedRight
        eParams.y = snap.y

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DOCK_RIGHT, snap.dockedRight)
            .putInt(KEY_POS_Y, snap.y)
            .apply()

        val startX = eParams.x
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(startX, snap.x).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                eParams.x = anim.animatedValue as Int
                runCatching { wm.updateViewLayout(eye, eParams) }
                positionBubbleForEye(eParams.x, eParams.y, eyeSizePx)
            }
            start()
        }
    }

    private fun positionBubbleForEye(eyeX: Int, eyeY: Int, eyeSizePx: Int) {
        val wm = windowManager ?: return
        val bv = bubbleView ?: return
        val bp = bubbleParams ?: return
        val dp = resources.displayMetrics.density
        val gapPx = (BUBBLE_GAP_DP * dp).toInt()
        val (screenW, _) = screenMetrics()

        // Always place bubble on the screen-center (inner) side of the eye.
        if (dockedRight) {
            bp.gravity = Gravity.TOP or Gravity.END
            bp.x = (screenW - eyeX + gapPx).coerceAtLeast(eyeSizePx + gapPx)
        } else {
            bp.gravity = Gravity.TOP or Gravity.START
            bp.x = eyeX + eyeSizePx + gapPx
        }
        bp.y = (eyeY + (eyeSizePx * 0.12f).toInt()).coerceAtLeast(0)
        if (bv.isAttachedToWindow) {
            runCatching { wm.updateViewLayout(bv, bp) }
        }
    }

    private fun showBubble(text: String, autoHide: Boolean) {
        if (!overlayVisible || text.isBlank()) return
        val bv = bubbleView ?: return
        val ep = eyeParams ?: return
        mainHandler.removeCallbacks(hideBubbleRunnable)
        bv.animate().cancel()
        bv.text = text.trim().take(72)
        bv.alpha = 1f
        bv.visibility = View.VISIBLE
        positionBubbleForEye(ep.x, ep.y, ep.width)
        if (autoHide) {
            mainHandler.postDelayed(hideBubbleRunnable, BUBBLE_AUTO_HIDE_MS)
        }
    }

    private fun hideBubbleImmediately() {
        mainHandler.removeCallbacks(hideBubbleRunnable)
        bubbleView?.let { bv ->
            bv.animate().cancel()
            bv.visibility = View.GONE
            bv.alpha = 1f
        }
    }

    private fun triggerErrorFlash(message: String) {
        errorFlashActive = true
        mainHandler.removeCallbacks(clearErrorFlashRunnable)
        mainHandler.postDelayed(clearErrorFlashRunnable, ERROR_FLASH_DURATION_MS)
        syncVisualFromContainer()
        showBubble(message, autoHide = true)
    }

    private fun applyOverlayVisibility(visible: Boolean) {
        overlayVisible = visible
        irisView?.let { v ->
            v.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) v.startAnimation() else v.stopAnimation()
        }
        if (!visible) {
            hideBubbleImmediately()
        }
    }

    private fun observeContainerState() {
        val app = application as? ItachiApp ?: return
        val container = app.container
        lastObservedTurnId = container.turns.value.lastOrNull()?.id ?: -1L

        serviceScope.launch {
            combine(
                container.voice.state,
                container.mood,
                container.stepLabel,
                container.halted,
                container.turns
            ) { voiceState, mood, step, halted, turns ->
                OverlaySyncSnapshot(voiceState, mood, step, halted, turns.lastOrNull())
            }.collect { snap ->
                val visual = FloatingIrisGeometry.resolveVisualState(
                    voiceMode = snap.voice.mode,
                    assistantMood = snap.mood,
                    halted = snap.halted,
                    errorFlashActive = errorFlashActive
                )
                irisView?.updateState(visual, snap.voice.level)

                if (!overlayVisible) return@collect

                when {
                    snap.halted -> showBubble("已觸發緊急停止", autoHide = true)
                    snap.voice.mode == VoiceMode.LISTENING -> {
                        hadActiveTurnOrVoice = true
                        showBubble(snap.voice.caption.ifBlank { "離線語音傾聽中…" }, autoHide = false)
                    }
                    snap.voice.mode == VoiceMode.THINKING || snap.mood == "thinking" -> {
                        hadActiveTurnOrVoice = true
                        showBubble(snap.step.ifBlank { snap.voice.caption.ifBlank { "正在思考…" } }, autoHide = false)
                    }
                    snap.voice.mode == VoiceMode.SPEAKING -> {
                        hadActiveTurnOrVoice = true
                        showBubble(snap.voice.caption.ifBlank { "正在語音回覆…" }, autoHide = false)
                    }
                    else -> {
                        val newest = snap.latestTurn
                        val isNewAssistantTurn = newest != null && !newest.fromOwner && newest.id != lastObservedTurnId
                        if (newest != null) lastObservedTurnId = newest.id
                        if (isNewAssistantTurn && hadActiveTurnOrVoice) {
                            showBubble(newest!!.text, autoHide = true)
                            hadActiveTurnOrVoice = false
                        } else if (hadActiveTurnOrVoice && snap.voice.caption.isNotBlank()) {
                            showBubble(snap.voice.caption, autoHide = true)
                            hadActiveTurnOrVoice = false
                        } else if (hadActiveTurnOrVoice) {
                            mainHandler.removeCallbacks(hideBubbleRunnable)
                            mainHandler.postDelayed(hideBubbleRunnable, BUBBLE_AUTO_HIDE_MS)
                            hadActiveTurnOrVoice = false
                        }
                    }
                }
            }
        }
    }

    private fun syncVisualFromContainer() {
        val app = application as? ItachiApp ?: return
        val c = app.container
        val visual = FloatingIrisGeometry.resolveVisualState(
            voiceMode = c.voice.state.value.mode,
            assistantMood = c.mood.value,
            halted = c.halted.value,
            errorFlashActive = errorFlashActive
        )
        irisView?.updateState(visual, c.voice.state.value.level)
    }

    private data class OverlaySyncSnapshot(
        val voice: com.itachi.android.service.VoiceUiState,
        val mood: String,
        val step: String,
        val halted: Boolean,
        val latestTurn: com.itachi.android.ChatTurnUi?
    )
}
