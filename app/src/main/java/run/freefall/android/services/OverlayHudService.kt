package run.freefall.android.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import run.freefall.android.MainActivity
import run.freefall.android.R
import run.freefall.android.protocol.InkShape
import kotlin.math.abs

/**
 * Floating Freefall HUD pill + non-touchable full-screen drawing overlay for `ink.draw` shapes.
 */
class OverlayHudService : Service() {
    private lateinit var wm: WindowManager
    private var hudView: View? = null
    private var hudText: TextView? = null
    private var inkView: InkOverlayView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                removeOverlays()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DRAW -> {
                // Handled through companion queue
                inkView?.invalidate()
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (inkView == null) attachInkLayer()
        if (hudView == null) attachHudPill()
        _active.value = true
        return START_STICKY
    }

    private fun attachInkLayer() {
        val view = InkOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(view, params)
        inkView = view
        mainHandler.post(redrawTicker)
    }

    private val redrawTicker = object : Runnable {
        override fun run() {
            val view = inkView ?: return
            if (activeShapes.isNotEmpty()) {
                val now = System.currentTimeMillis()
                activeShapes.removeAll { now - it.createdAtMs > it.ttlMs }
                view.invalidate()
            }
            mainHandler.postDelayed(this, 120L)
        }
    }

    private fun attachHudPill() {
        val density = resources.displayMetrics.density
        val padH = (14 * density).toInt()
        val padV = (9 * density).toInt()

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.parseColor("#E610151F"))
                setStroke((1.5f * density).toInt(), Color.parseColor("#664285FF"))
            }
            elevation = 8 * density
        }

        val dot = View(this).apply {
            val size = (10 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = (8 * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4285FF"))
            }
        }

        val label = TextView(this).apply {
            text = "Freefall"
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
        }
        hudText = label

        val stopBtn = TextView(this).apply {
            text = "STOP"
            setTextColor(Color.parseColor("#FF7A7A"))
            textSize = 11f
            setPadding((10 * density).toInt(), (2 * density).toInt(), 0, (2 * density).toInt())
            setOnClickListener {
                onEmergencyStop?.invoke()
            }
        }

        pill.addView(dot)
        pill.addView(label)
        pill.addView(stopBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).toInt()
            y = (160 * density).toInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        pill.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (ev.rawX - touchX).toInt()
                    params.y = startY + (ev.rawY - touchY).toInt()
                    wm.updateViewLayout(pill, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(ev.rawX - touchX) < 12 && abs(ev.rawY - touchY) < 12) {
                        val callback = onTalkToggle
                        if (callback != null) {
                            callback()
                        } else {
                            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(pill, params)
        hudView = pill
        instanceRef = this
    }

    private fun removeOverlays() {
        _active.value = false
        instanceRef = null
        mainHandler.removeCallbacks(redrawTicker)
        hudView?.let { runCatching { wm.removeView(it) } }
        hudView = null
        hudText = null
        inkView?.let { runCatching { wm.removeView(it) } }
        inkView = null
    }

    override fun onDestroy() {
        removeOverlays()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Freefall Floating HUD", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_freefall_foreground)
        .setContentTitle("Freefall floating HUD active")
        .setContentText("Tap the pill to talk or STOP to halt.")
        .setOngoing(true)
        .build()

    private class InkOverlayView(context: Context) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f
            isFakeBoldText = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.currentTimeMillis()
            val snapshot = activeShapes.toList()
            for (s in snapshot) {
                if (now - s.createdAtMs > s.ttlMs) continue
                val baseColor = runCatching { Color.parseColor(s.colorHex) }.getOrDefault(Color.parseColor("#4285FF"))
                strokePaint.color = baseColor
                fillPaint.color = Color.argb(44, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                when (s.shape.lowercase()) {
                    "rect", "box" -> {
                        val r = RectF(s.x, s.y, s.x + s.w, s.y + s.h)
                        canvas.drawRoundRect(r, 18f, 18f, fillPaint)
                        canvas.drawRoundRect(r, 18f, 18f, strokePaint)
                        if (s.text.isNotBlank()) drawLabel(canvas, s.text, s.x, (s.y - 16f).coerceAtLeast(48f), baseColor)
                    }
                    "circle" -> {
                        canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
                        canvas.drawCircle(s.x, s.y, s.radius, strokePaint)
                        if (s.text.isNotBlank()) drawLabel(canvas, s.text, s.x - s.radius, (s.y - s.radius - 16f).coerceAtLeast(48f), baseColor)
                    }
                    "line", "arrow" -> {
                        canvas.drawLine(s.x, s.y, s.x2, s.y2, strokePaint)
                        canvas.drawCircle(s.x2, s.y2, 10f, fillPaint)
                    }
                    "text", "label" -> {
                        drawLabel(canvas, s.text, s.x, s.y, baseColor)
                    }
                }
            }
        }

        private fun drawLabel(canvas: Canvas, text: String, x: Float, y: Float, color: Int) {
            val w = textPaint.measureText(text)
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
            val r = RectF(x - 10f, y - 38f, x + w + 18f, y + 12f)
            canvas.drawRoundRect(r, 12f, 12f, bg)
            canvas.drawText(text, x + 4f, y - 2f, textPaint)
        }
    }

    companion object {
        const val CHANNEL_ID = "freefall_hud"
        const val NOTIF_ID = 4102
        const val ACTION_STOP = "run.freefall.android.STOP_HUD"
        const val ACTION_DRAW = "run.freefall.android.DRAW_HUD"

        private val _active = MutableStateFlow(false)
        val active: StateFlow<Boolean> = _active

        private val activeShapes = java.util.concurrent.CopyOnWriteArrayList<InkShape>()
        @Volatile private var instanceRef: OverlayHudService? = null

        @Volatile var onTalkToggle: (() -> Unit)? = null
        @Volatile var onEmergencyStop: (() -> Unit)? = null

        fun showShape(shape: InkShape) {
            if (shape.shape.equals("clear", ignoreCase = true)) {
                activeShapes.clear()
            } else {
                activeShapes.add(shape)
            }
            instanceRef?.mainHandler?.post { instanceRef?.inkView?.invalidate() }
        }

        fun updateStatusText(text: String) {
            instanceRef?.mainHandler?.post {
                instanceRef?.hudText?.text = text.take(22)
            }
        }

        fun clearShapes() {
            activeShapes.clear()
            instanceRef?.mainHandler?.post { instanceRef?.inkView?.invalidate() }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, OverlayHudService::class.java).setAction(ACTION_STOP))
        }
    }
}
