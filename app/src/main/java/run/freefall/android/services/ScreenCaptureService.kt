package run.freefall.android.services

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import run.freefall.android.R
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

data class CapturedFrame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long
)

/**
 * Foreground MediaProjection service capturing downscaled JPEG frames of the screen.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastCaptureMs = 0L
    private var maxWidth = 1080

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        maxWidth = intent?.getIntExtra(EXTRA_MAX_WIDTH, 1080)?.coerceIn(320, 1920) ?: 1080

        if (resultCode == Activity.RESULT_OK && data != null) {
            startCapture(resultCode, data)
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture()
        val metrics = resources.displayMetrics
        val srcW = metrics.widthPixels.coerceAtLeast(320)
        val srcH = metrics.heightPixels.coerceAtLeast(320)
        val scale = if (srcW > maxWidth) maxWidth.toFloat() / srcW.toFloat() else 1f
        val capW = (srcW * scale).roundToInt().coerceAtLeast(320)
        val capH = (srcH * scale).roundToInt().coerceAtLeast(320)

        handlerThread = HandlerThread("freefall-capture").apply { start() }
        handler = Handler(handlerThread!!.looper)

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(resultCode, data) ?: return
        projection = proj

        // Android 14+ requires registering callback before creating virtual display
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
                stopSelf()
            }
        }, handler)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val now = System.currentTimeMillis()
            if (now - lastCaptureMs < 750L) {
                r.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                lastCaptureMs = now
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * capW
                val paddedW = capW + rowPadding / pixelStride
                val bmp = Bitmap.createBitmap(paddedW, capH, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(buffer)
                val cropped = if (paddedW != capW) Bitmap.createBitmap(bmp, 0, 0, capW, capH) else bmp
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 76, out)
                if (cropped !== bmp) bmp.recycle()
                cropped.recycle()
                val frame = CapturedFrame(out.toByteArray(), capW, capH, now)
                _latestFrame.value = frame
                frameListener?.invoke(frame)
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = proj.createVirtualDisplay(
            "FreefallScreen",
            capW,
            capH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        _active.value = true
    }

    private fun stopCapture() {
        _active.value = false
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        projection?.stop()
        projection = null
        handlerThread?.quitSafely()
        handlerThread = null
        handler = null
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Freefall Screen Capture", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_freefall_foreground)
        .setContentTitle("Freefall screen view active")
        .setContentText("Reading screen frames locally until stopped.")
        .setOngoing(true)
        .build()

    companion object {
        const val CHANNEL_ID = "freefall_capture"
        const val NOTIF_ID = 4101
        const val ACTION_STOP = "run.freefall.android.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_MAX_WIDTH = "max_width"

        private val _active = MutableStateFlow(false)
        val active: StateFlow<Boolean> = _active

        private val _latestFrame = MutableStateFlow<CapturedFrame?>(null)
        val latestFrame: StateFlow<CapturedFrame?> = _latestFrame

        @Volatile
        var frameListener: ((CapturedFrame) -> Unit)? = null

        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
