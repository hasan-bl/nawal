package com.basira.phone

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
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream

/**
 * Screen capture without the accessibility service.
 *
 * The accessibility route can take a screenshot silently, but it only exists while he has the
 * service switched on, and the batch made that service opt-in. So the default route is the system's
 * own screen capture: one consent dialog per run of the app, then a silent grab whenever he asks.
 *
 * The order here is the one Android insists on: the foreground service starts first, and only then
 * may a virtual display be created. Getting that backwards fails quietly on the device, so the
 * failure is logged with its reason and the caller falls back to the accessibility route.
 */
class ScreenCapService : Service() {

    companion object {
        const val CHANNEL = "screen-cap"
        const val NOTIFICATION_ID = 4311

        private var instance: ScreenCapService? = null

        /** True while a granted projection is held and can be used right now. */
        fun ready(): Boolean = instance?.projection != null

        /** Start with the result of the system consent dialog. False when the grant was refused. */
        fun start(context: Context, resultCode: Int, data: Intent?): Boolean {
            if (resultCode != android.app.Activity.RESULT_OK || data == null) {
                Trace.event(context, "screen: projection refused result=" + resultCode)
                return false
            }
            val intent = Intent(context, ScreenCapService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            return try {
                context.startForegroundService(intent)
                true
            } catch (t: Throwable) {
                Trace.event(context, "screen: projection service did not start " + t.javaClass.simpleName)
                false
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ScreenCapService::class.java)) }
        }

        /**
         * One frame as JPEG bytes, on the caller's callback. False means this route cannot be used
         * at all right now, so the caller takes the accessibility route instead.
         */
        fun grab(context: Context, cb: (ByteArray?) -> Unit): Boolean {
            val service = instance
            if (service == null || service.projection == null) {
                Trace.event(context, "screen: projection not ready")
                return false
            }
            return service.captureOne(cb)
        }
    }

    private var projection: MediaProjection? = null
    private val main = Handler(Looper.getMainLooper())
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val channel = NotificationChannel(
            CHANNEL,
            "وصف الشاشة",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("code", android.app.Activity.RESULT_CANCELED)
            ?: android.app.Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data") as? Intent
        }
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("إبصار")
            .setContentText("وصف الشاشة جاهز")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Trace.event(this, "screen: foreground refused " + t.javaClass.simpleName)
            stopSelf()
            return START_NOT_STICKY
        }
        if (code != android.app.Activity.RESULT_OK || data == null) {
            Trace.event(this, "screen: projection service started without a grant")
            stopSelf()
            return START_NOT_STICKY
        }
        // Only after the service is in the foreground: this is the order Android enforces.
        projection = try {
            getSystemService(MediaProjectionManager::class.java)?.getMediaProjection(code, data)
        } catch (t: Throwable) {
            Trace.event(this, "screen: projection grant threw " + t.javaClass.simpleName)
            null
        }
        Trace.event(this, "screen: projection ready=" + (projection != null))
        if (projection == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun captureOne(cb: (ByteArray?) -> Unit): Boolean {
        val proj = projection ?: return false
        if (busy) {
            Trace.event(this, "screen: projection grab ignored, busy")
            return true
        }
        busy = true
        val metrics = DisplayMetrics()
        val wm = getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
        val height = if (metrics.heightPixels > 0) metrics.heightPixels else 2340
        val density = if (metrics.densityDpi > 0) metrics.densityDpi else 420
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        var display: VirtualDisplay? = null
        val done = { bytes: ByteArray? ->
            busy = false
            runCatching { display?.release() }
            runCatching { reader.close() }
            cb(bytes)
        }
        try {
            display = proj.createVirtualDisplay(
                "basira-screen",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                main,
            )
        } catch (t: Throwable) {
            Trace.event(this, "screen: virtual display failed " + t.javaClass.simpleName)
            done(null)
            return true
        }
        // The first frames of a fresh virtual display can be blank; the second image is the one
        // that carries the screen he is actually on.
        val deadline = System.currentTimeMillis() + 2500
        val poll = object : Runnable {
            override fun run() {
                val image = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (image == null) {
                    if (System.currentTimeMillis() > deadline) {
                        Trace.event(this@ScreenCapService, "screen: projection gave no frame")
                        done(null)
                    } else {
                        main.postDelayed(this, 120)
                    }
                    return
                }
                val bytes = runCatching {
                    val plane = image.planes[0]
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    val rowPadding = rowStride - pixelStride * width
                    val bmp = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888,
                    )
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    bmp.recycle()
                    cropped.recycle()
                    out.toByteArray()
                }.getOrNull()
                runCatching { image.close() }
                if (bytes == null || bytes.isEmpty()) {
                    Trace.event(this@ScreenCapService, "screen: projection frame unreadable")
                    done(null)
                } else {
                    Trace.event(this@ScreenCapService, "screen: projection captured bytes=" + bytes.size + " size=" + width + "x" + height)
                    done(bytes)
                }
            }
        }
        main.postDelayed(poll, 220)
        return true
    }

    override fun onDestroy() {
        instance = null
        runCatching { projection?.stop() }
        projection = null
        super.onDestroy()
    }
}
