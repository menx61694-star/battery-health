package com.voltpulse.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object ChargingAnimationPreferences {
    const val PREFS_NAME = "volt_pulse_settings"
    const val KEY_ENABLED = "charging_animation_enabled"
    const val KEY_OVERLAY_ENABLED = "charging_overlay_enabled"
    const val KEY_STYLE = "charging_animation_style"
    const val KEY_PERMISSION_PENDING = "charging_permission_pending"

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_ENABLED, false)
    fun isOverlayEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_OVERLAY_ENABLED, false)
}

enum class ChargingAnimationStyle(val title: String, val description: String) {
    CLASSIC_GLOW("Classic Glow", "Soft glow around the battery"),
    FUTURISTIC_RING("Futuristic Ring", "Rotating energy ring"),
    BATTERY_FILL("Battery Fill", "Animated battery filling up"),
    BUBBLE_STYLE("Bubble Style", "Floating charging bubbles"),
    LIQUID_FLOW("Liquid Flow", "Flowing liquid charge"),
    ENERGY_RING("Energy Ring", "Orbiting energy particles"),
    MINIMAL_CIRCLE("Minimal Circle", "Clean percentage ring"),
    CUTE_MASCOT("Cute Mascot", "A friendly animated charging face");

    companion object {
        fun fromName(name: String?): ChargingAnimationStyle =
            entries.firstOrNull { it.name == name } ?: FUTURISTIC_RING
    }
}

private fun parseBatteryLevel(intent: Intent?): Int? {
    if (intent == null) return null
    val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
    return if (raw >= 0 && scale > 0) (raw * 100 / scale).coerceIn(0, 100) else null
}

private fun parseChargingStatusLabel(intent: Intent?): String =
    when (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
        BatteryManager.BATTERY_STATUS_FULL -> "Battery full"
        BatteryManager.BATTERY_STATUS_CHARGING -> "Charging in progress"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Power connected • not charging"
        else -> "Power connected"
    }

class ChargingAnimationActivity : Activity() {
    private lateinit var animationView: ChargingAnimationView
    private lateinit var levelLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var detailLabel: TextView
    private var previewMode = false
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> updateBattery(intent)
                Intent.ACTION_POWER_DISCONNECTED -> if (!previewMode) finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF05070A.toInt()
        window.navigationBarColor = 0xFF05070A.toInt()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val prefs = getSharedPreferences(ChargingAnimationPreferences.PREFS_NAME, MODE_PRIVATE)
        val style = intent.getStringExtra("preview_style")?.let { ChargingAnimationStyle.fromName(it) }
            ?: ChargingAnimationStyle.fromName(prefs.getString(ChargingAnimationPreferences.KEY_STYLE, null))
        previewMode = intent.getBooleanExtra("preview_mode", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 32, 24, 28)
            setBackgroundColor(0xFF05070A.toInt())
            isClickable = true
            setOnClickListener { finish() }
        }
        root.addView(TextView(this).apply {
            text = if (previewMode) "VOLTPULSE • ANIMATION PREVIEW" else "VOLTPULSE • CHARGING"
            textSize = 12f
            letterSpacing = 0.18f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
        })
        animationView = ChargingAnimationView(this, style)
        root.addView(animationView, LinearLayout.LayoutParams(-1, 0, 1f))
        levelLabel = TextView(this).apply {
            text = "--%"
            textSize = 34f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        statusLabel = TextView(this).apply {
            text = if (previewMode) "Live preview • real battery level" else "Power connected"
            textSize = 14f
            setTextColor(0xFF34D399.toInt())
            gravity = Gravity.CENTER
        }
        detailLabel = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 0)
        }
        root.addView(levelLabel)
        root.addView(statusLabel)
        root.addView(detailLabel)
        root.addView(Button(this).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(0xFFE2E8F0.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF1E293B.toInt())
                cornerRadius = 24f
                setStroke(1, 0xFF334155.toInt())
            }
            setPadding(48, 16, 48, 16)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = 20 })
        root.addView(TextView(this).apply {
            text = "${style.title}  •  Tap anywhere or press Back to close"
            textSize = 11f
            setTextColor(0xFF64748B.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 14, 0, 0)
        })
        setContentView(root)
        applyImmersiveMode()

        // Immediately populate from sticky battery broadcast so there is no "--%" flash.
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (sticky != null) updateBattery(sticky)

        // Only cancel the charging notification when opened for a real charging event.
        if (!previewMode) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(ChargingAnimationReceiver.NOTIFICATION_ID)
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        registerReceiver(batteryReceiver, filter)
        receiverRegistered = true
    }

    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun updateBattery(intent: Intent) {
        val level = parseBatteryLevel(intent)
        levelLabel.text = level?.let { "$it%" } ?: "--%"
        statusLabel.text = if (previewMode) "Preview • ${parseChargingStatusLabel(intent)}" else parseChargingStatusLabel(intent)
        animationView.level = level ?: 0

        val snapshot = BatterySnapshot.read(this)
        val details = buildList {
            snapshot.voltageMv?.let { add("%.2f V".format(it / 1000.0)) }
            snapshot.currentMa?.let { add("%.0f mA".format(it)) }
            snapshot.powerW?.let { add("%.1f W".format(it)) }
            snapshot.temperatureC?.let { add("%.1f °C".format(it)) }
        }
        detailLabel.text = details.joinToString("  •  ")
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            receiverRegistered = false
        }
        animationView.stop()
        super.onDestroy()
    }
}

class ChargingAnimationView(context: Context, private val style: ChargingAnimationStyle) : View(context) {
    var level: Int = 50
        set(value) {
            field = value.coerceIn(0, 100)
            invalidate()
        }

    var animate: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (value && isAttachedToWindow && windowVisibility == VISIBLE) {
                if (!animator.isStarted) animator.start()
            } else {
                animator.cancel()
                phase = STATIC_PHASE
                invalidate()
            }
        }

    private var phase = STATIC_PHASE
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    // Reusable drawing objects to avoid per-frame allocations in onDraw().
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val rect = RectF()
    private val innerRect = RectF()
    private val path = Path()

    private val green = 0xFF34D399.toInt()
    private val cyan = 0xFF38BDF8.toInt()
    private val white = 0xFFE2E8F0.toInt()
    private val muted = 0xFF263244.toInt()
    private val mascotYellow = 0xFFFFD166.toInt()
    private val mascotInk = 0xFF172033.toInt()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animate && windowVisibility == VISIBLE && !animator.isStarted) {
            animator.start()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && animate && isAttachedToWindow) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun stop() {
        animator.cancel()
    }

    private fun useStroke(color: Int, width: Float): Paint {
        strokePaint.color = color
        strokePaint.alpha = (color ushr 24) and 0xFF
        strokePaint.strokeWidth = width
        return strokePaint
    }

    private fun useFill(color: Int, alpha: Int = (color ushr 24) and 0xFF): Paint {
        fillPaint.color = color
        fillPaint.alpha = alpha.coerceIn(0, 255)
        return fillPaint
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = (width.coerceAtMost(height) * 0.27f).coerceAtLeast(36f)
        when (style) {
            ChargingAnimationStyle.CLASSIC_GLOW -> drawClassic(canvas, cx, cy, radius)
            ChargingAnimationStyle.FUTURISTIC_RING -> drawFuturistic(canvas, cx, cy, radius)
            ChargingAnimationStyle.BATTERY_FILL -> drawBattery(canvas, cx, cy, radius)
            ChargingAnimationStyle.BUBBLE_STYLE -> drawBubbles(canvas, cx, cy, radius)
            ChargingAnimationStyle.LIQUID_FLOW -> drawLiquid(canvas, cx, cy, radius)
            ChargingAnimationStyle.ENERGY_RING -> drawEnergy(canvas, cx, cy, radius)
            ChargingAnimationStyle.MINIMAL_CIRCLE -> drawMinimal(canvas, cx, cy, radius)
            ChargingAnimationStyle.CUTE_MASCOT -> drawMascot(canvas, cx, cy, radius)
        }
    }

    private fun drawClassic(c: Canvas, x: Float, y: Float, r: Float) {
        val pulse = 0.5 + 0.5 * sin(phase * 2 * PI)
        val glowAlpha = (35 + 35 * pulse).toInt().coerceIn(20, 90)
        c.drawCircle(x, y, r * (1.35f + 0.08f * sin(phase * 2 * PI).toFloat()), useFill(green, glowAlpha))
        rect.set(x - r * .62f, y - r * .42f, x + r * .62f, y + r * .42f)
        c.drawRoundRect(rect, r * .12f, r * .12f, useStroke(white, 6f))
        innerRect.set(x - r * .52f, y - r * .32f, x - r * .52f + r * 1.04f * level / 100f, y + r * .32f)
        c.drawRoundRect(innerRect, r * .08f, r * .08f, useFill(green))
        drawBolt(c, x, y, r * .34f)
    }

    private fun drawFuturistic(c: Canvas, x: Float, y: Float, r: Float) {
        c.drawCircle(x, y, r, useStroke(muted, 12f))
        rect.set(x - r, y - r, x + r, y + r)
        c.drawArc(rect, -90f + 360f * phase, 270f, false, useStroke(cyan, 10f))
        innerRect.set(x - r * .78f, y - r * .78f, x + r * .78f, y + r * .78f)
        c.drawArc(innerRect, 90f - 360f * phase, level * 3.6f, false, useStroke(green, 7f))
        drawBolt(c, x, y, r * .32f)
    }

    private fun drawBattery(c: Canvas, x: Float, y: Float, r: Float) {
        rect.set(x - r * .62f, y - r * .42f, x + r * .62f, y + r * .42f)
        c.drawRoundRect(rect, r * .12f, r * .12f, useStroke(white, 7f))
        innerRect.set(x - r * .18f, y - r * .5f, x + r * .18f, y - r * .42f)
        c.drawRoundRect(innerRect, 5f, 5f, useFill(white))
        val fillWidth = (rect.width() - 16f).coerceAtLeast(0f) * level / 100f
        innerRect.set(rect.left + 8f, rect.top + 8f, rect.left + 8f + fillWidth, rect.bottom - 8f)
        c.drawRoundRect(innerRect, 8f, 8f, useFill(green))
        drawBolt(c, x, y, r * .28f)
    }

    private fun drawBubbles(c: Canvas, x: Float, y: Float, r: Float) {
        for (i in 0 until 12) {
            val a = i * 0.71f
            val yy = y + r * 1.25f - ((phase * 1.8f + i * .13f) % 1f) * r * 2.5f
            val xx = x + sin(a + phase * 2 * PI).toFloat() * r * .85f
            val size = r * (.045f + (i % 3) * .018f)
            c.drawCircle(xx, yy, size, useFill(if (i % 2 == 0) green else cyan, 150))
        }
        c.drawCircle(x, y, r * .62f, useStroke(white, 5f))
        c.drawCircle(x, y, r * .48f, useStroke(green, 8f))
        drawBolt(c, x, y, r * .3f)
    }

    private fun drawLiquid(c: Canvas, x: Float, y: Float, r: Float) {
        rect.set(x - r * .62f, y - r * .75f, x + r * .62f, y + r * .75f)
        c.drawRoundRect(rect, r * .18f, r * .18f, useStroke(white, 6f))
        val top = rect.bottom - (rect.height() - 12f).coerceAtLeast(0f) * level / 100f
        path.reset()
        path.moveTo(rect.left + 7f, top)
        val waveAmp = (r * 0.08f).coerceAtMost(8f)
        for (i in 0..24) {
            val px = rect.left + 7f + (rect.width() - 14f) * i / 24f
            val py = (top + sin(i * .45 + phase * 2 * PI).toFloat() * waveAmp)
                .coerceIn(rect.top + 6f, rect.bottom - 7f)
            path.lineTo(px, py)
        }
        path.lineTo(rect.right - 7f, rect.bottom - 7f)
        path.lineTo(rect.left + 7f, rect.bottom - 7f)
        path.close()
        c.drawPath(path, useFill(green))
        drawBolt(c, x, y, r * .28f)
    }

    private fun drawEnergy(c: Canvas, x: Float, y: Float, r: Float) {
        c.drawCircle(x, y, r, useStroke(muted, 5f))
        rect.set(x - r, y - r, x + r, y + r)
        c.drawArc(rect, -90f, level * 3.6f, false, useStroke(green, 8f))
        for (i in 0 until 18) {
            val a = (i / 18f + phase) * 2 * PI
            val px = x + cos(a).toFloat() * r
            val py = y + sin(a).toFloat() * r
            c.drawCircle(px, py, if (i % 3 == 0) 6f else 3.5f, useFill(if (i % 2 == 0) cyan else green))
        }
        drawBolt(c, x, y, r * .28f)
    }

    private fun drawMinimal(c: Canvas, x: Float, y: Float, r: Float) {
        c.drawCircle(x, y, r * .86f, useStroke(muted, 8f))
        rect.set(x - r * .86f, y - r * .86f, x + r * .86f, y + r * .86f)
        c.drawArc(rect, -90f, level * 3.6f, false, useStroke(green, 8f))
        textPaint.color = white
        textPaint.textSize = r * .42f
        c.drawText("$level%", x, y + r * .14f, textPaint)
    }

    private fun drawMascot(c: Canvas, x: Float, y: Float, r: Float) {
        val bob = sin(phase * 2 * PI).toFloat() * r * .06f
        c.drawCircle(x, y + bob, r * .68f, useFill(mascotYellow))
        c.drawCircle(x - r * .22f, y - r * .10f + bob, r * .07f, useFill(mascotInk))
        c.drawCircle(x + r * .22f, y - r * .10f + bob, r * .07f, useFill(mascotInk))
        rect.set(x - r * .22f, y + bob, x + r * .22f, y + r * .32f + bob)
        c.drawArc(rect, 10f, 160f, false, useStroke(mascotInk, 5f))
        rect.set(x - r * .58f, y + r * .72f, x + r * .58f, y + r * .82f)
        c.drawRoundRect(rect, 12f, 12f, useFill(muted))
        innerRect.set(x - r * .58f, y + r * .72f, x - r * .58f + r * 1.16f * level / 100f, y + r * .82f)
        c.drawRoundRect(innerRect, 12f, 12f, useFill(green))
        c.drawCircle(x + r * .78f, y - r * .55f, 8f, useFill(cyan, (100 + 155 * phase).toInt()))
    }

    private fun drawBolt(c: Canvas, x: Float, y: Float, r: Float) {
        path.reset()
        path.moveTo(x + r * .12f, y - r)
        path.lineTo(x - r * .42f, y + r * .05f)
        path.lineTo(x - r * .05f, y + r * .05f)
        path.lineTo(x - r * .16f, y + r)
        path.lineTo(x + r * .42f, y - r * .12f)
        path.lineTo(x + r * .08f, y - r * .12f)
        path.close()
        c.drawPath(path, useFill(0xFFFFFFFF.toInt()))
    }

    companion object {
        private const val STATIC_PHASE = 0.25f
    }
}

object ChargingAnimationDispatcher {
    private const val DEDUP_WINDOW_MS = 2_000L
    @Volatile
    private var lastConnectElapsedMs = 0L

    fun shouldDispatchConnect(nowElapsedMs: Long, previousElapsedMs: Long): Boolean =
        previousElapsedMs == 0L || nowElapsedMs - previousElapsedMs >= DEDUP_WINDOW_MS

    fun handlePowerEvent(context: Context, action: String?) {
        val prefs = context.getSharedPreferences(ChargingAnimationPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        when (action) {
            Intent.ACTION_POWER_DISCONNECTED -> {
                lastConnectElapsedMs = 0L
                context.stopService(Intent(context, ChargingOverlayService::class.java))
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(ChargingAnimationReceiver.NOTIFICATION_ID)
            }
            Intent.ACTION_POWER_CONNECTED -> {
                if (!ChargingAnimationPreferences.isEnabled(prefs)) return
                val nowElapsed = SystemClock.elapsedRealtime()
                if (!shouldDispatchConnect(nowElapsed, lastConnectElapsedMs)) return
                lastConnectElapsedMs = nowElapsed

                val overlayAllowed = Settings.canDrawOverlays(context)
                if (overlayAllowed && ChargingAnimationPreferences.isOverlayEnabled(prefs)) {
                    val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    if (keyguard.isKeyguardLocked || !power.isInteractive) {
                        // Keep a user-visible fallback ready: some OEM builds silently block
                        // background Activity launches without throwing an exception.
                        postFallbackNotification(context)
                        try {
                            val screen = Intent(context, ChargingAnimationActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                            context.startActivity(screen)
                            return
                        } catch (_: Exception) {
                            // Fall through to overlay service / notification below.
                        }
                    }
                    try {
                        val service = Intent(context, ChargingOverlayService::class.java)
                            .setAction(ChargingOverlayService.ACTION_SHOW)
                        context.startForegroundService(service)
                        return
                    } catch (_: Exception) {
                        // Fall through to user-tappable notification if both routes are blocked.
                    }
                }
                postFallbackNotification(context)
            }
        }
    }

    fun postFallbackNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                ChargingAnimationReceiver.CHANNEL_ID,
                "Charging animation",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        val open = Intent(context, ChargingAnimationActivity::class.java)
        val pending = PendingIntent.getActivity(
            context,
            820,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, ChargingAnimationReceiver.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("VoltPulse charging animation")
            .setContentText("Tap to open your selected charging animation")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(ChargingAnimationReceiver.NOTIFICATION_ID, notification)
    }
}

class ChargingAnimationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ChargingAnimationDispatcher.handlePowerEvent(context, intent.action)
    }

    companion object {
        const val CHANNEL_ID = "volt_pulse_charging_animation"
        const val NOTIFICATION_ID = 82
    }
}

/**
 * User-authorized TYPE_APPLICATION_OVERLAY charging screen.
 * Always calls startForeground() before any early exit to satisfy Android 8.0+
 * foreground-service contracts, updates live battery readings, and self-closes
 * on power disconnect.
 */
class ChargingOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var animation: ChargingAnimationView? = null
    private var levelText: TextView? = null
    private var statusText: TextView? = null
    private var styleTitle: String = ChargingAnimationStyle.FUTURISTIC_RING.title
    private var wakeLock: PowerManager.WakeLock? = null
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> updateOverlayBattery(intent)
                Intent.ACTION_POWER_DISCONNECTED -> stopOverlayAndSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Satisfy startForegroundService() contract unconditionally before any early return.
        startForeground(FOREGROUND_ID, buildForegroundNotification())

        val forcePreview = intent?.action == ACTION_PREVIEW
        if (intent?.action == ACTION_STOP || (!forcePreview && !isPowerConnected())) {
            stopOverlayAndSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopOverlayAndSelf()
            return START_NOT_STICKY
        }
        showOverlay(isPreview = forcePreview)
        return START_NOT_STICKY
    }

    private fun isPowerConnected(): Boolean {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
    }

    private fun buildForegroundNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(FOREGROUND_CHANNEL, "Charging display", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this,
            821,
            Intent(this, ChargingAnimationActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, FOREGROUND_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("VoltPulse charging display is active")
            .setContentText("Tap to open the full animation")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun showOverlay(isPreview: Boolean) {
        if (overlay != null) return
        val prefs = getSharedPreferences(ChargingAnimationPreferences.PREFS_NAME, MODE_PRIVATE)
        val style = ChargingAnimationStyle.fromName(prefs.getString(ChargingAnimationPreferences.KEY_STYLE, null))
        styleTitle = style.title
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = parseBatteryLevel(sticky) ?: 0

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 48, 28, 36)
            setBackgroundColor(0xF205070A.toInt())
            isClickable = true
            setOnClickListener { stopOverlayAndSelf() }
        }
        root.addView(TextView(this).apply {
            text = if (isPreview) "VOLTPULSE  •  OVERLAY PREVIEW" else "VOLTPULSE  •  CHARGING"
            textSize = 12f
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
            setTextColor(0xFF94A3B8.toInt())
        }, LinearLayout.LayoutParams(-1, -2))
        animation = ChargingAnimationView(this, style).apply { this.level = level }
        root.addView(animation, LinearLayout.LayoutParams(-1, 0, 1f))
        levelText = TextView(this).apply {
            text = "${level}%  •  $styleTitle"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        statusText = TextView(this).apply {
            text = if (isPreview) "Overlay test active" else parseChargingStatusLabel(sticky)
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 8, 0, 0)
        }
        root.addView(levelText, LinearLayout.LayoutParams(-1, -2))
        root.addView(statusText, LinearLayout.LayoutParams(-1, -2))
        root.addView(TextView(this).apply {
            text = "Tap anywhere to close"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xFF34D399.toInt())
            setPadding(0, 22, 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            windowManager?.addView(root, params)
            overlay = root
            if (!receiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    if (!isPreview) addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                registerReceiver(batteryReceiver, filter)
                receiverRegistered = true
            }
            @Suppress("DEPRECATION")
            val power = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "VoltPulse:ChargingOverlay"
            ).apply {
                setReferenceCounted(false)
                acquire(3500L)
            }
        } catch (_: Exception) {
            stopOverlayAndSelf()
        }
    }

    private fun updateOverlayBattery(intent: Intent) {
        val level = parseBatteryLevel(intent) ?: return
        animation?.level = level
        levelText?.text = "$level%  •  $styleTitle"
        statusText?.text = parseChargingStatusLabel(intent)
    }

    private fun stopOverlayAndSelf() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            receiverRegistered = false
        }
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }
        wakeLock = null
        runCatching { overlay?.let { windowManager?.removeView(it) } }
        overlay = null
        animation?.stop()
        animation = null
        levelText = null
        statusText = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHOW = "com.voltpulse.app.action.SHOW_CHARGING_OVERLAY"
        const val ACTION_PREVIEW = "com.voltpulse.app.action.PREVIEW_CHARGING_OVERLAY"
        const val ACTION_STOP = "com.voltpulse.app.action.STOP_CHARGING_OVERLAY"
        const val FOREGROUND_ID = 83
        const val FOREGROUND_CHANNEL = "volt_pulse_charging_overlay_service"
    }
}
