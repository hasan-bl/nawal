package com.basira.phone

import android.app.Notification
import android.app.Service
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The continuous description with no screen at all.
 *
 * He asked why the camera needs the app open. It does not have to: this is a foreground service of
 * type camera, so the phone can be locked and in his pocket and the loop keeps describing. The only
 * thing the system insists on is the small permanent notification, which is also where the stop
 * button lives.
 *
 * Android 12 and later do not let an app start a foreground service from the background. The
 * shortcut asks anyway and catches the refusal: when the system says no, the app opens the way it
 * always did, and the trace says which of the two happened.
 */
class CameraLoopService : Service(), LifecycleOwner {

    /** CameraX needs an owner to bind to, and a service can be one without any activity. */
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    private var capture: ImageCapture? = null
    private var loop: Job? = null
    private var shots = 0
    private var guard: LoopGuard? = null
    /** Set when the loop was started from the glasses' own button: that run is a glasses run. */
    private var forcedGlasses = false
    /** When the loop last told him the glasses dropped, so it does not repeat it every frame. */
    private var lastGlassesLineAt = 0L
    private var lastDarkAt = 0L
    private var lastShortAt = 0L
    private var lastNoFrameAt = 0L

    /** The previous frame's detail, so a steady picture can be told from a moving one. */
    private var lastDetail: Int? = null

    /** When the text was last read in continuous mode. */
    private var lastTextReadAt = 0L
    private var noFrameTicks = 0
    /** When this session started, so the end of it can say how long it ran. */
    private var sessionStartedAt = 0L
    /** How often the camera answered with nothing, for the session line at the end. */
    private var noFrameTotal = 0
    /** The last sentence spoken by the loop: the same one twice in a row is a fault, not news. */
    private var lastLine = ""
    private var lastLineAt = 0L

    /**
     * What a sentence says, without the words that only carry it.
     *
     * "الصورة تُظهر غرفة معيشة مزدحمة" and "تُظهر الصورة غرفة معيشة مزدحمة" are the same sentence
     * with two words swapped, and the reader heard both. Comparison happens on the words that
     * carry meaning, in no order.
     */
    private fun words(line: String): Set<String> =
        line.replace(Regex("[،.,؛:!؟()\"]"), " ")
            .split(' ')
            .map { it.trim() }
            .filter { it.length > 2 && it !in OPENERS }
            .toSet()

    private fun overlap(a: String, b: String): Float {
        val first = words(a)
        val second = words(b)
        if (first.isEmpty() || second.isEmpty()) return 1f
        return (first intersect second).size.toFloat() / (first union second).size
    }

    override fun onCreate() {
        super.onCreate()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        instance = this
        startInForeground()
        MainActivity.loopRunning = true
        Speak.start(this)
        Trace.event(this, "loop service: create")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        if (intent?.action == ACTION_STOP) {
            Trace.event(this, "loop service: stop from the notification")
            stopSelf()
            return START_NOT_STICKY
        }
        forcedGlasses = intent?.getBooleanExtra(EXTRA_GLASSES, false) ?: false
        if (loop == null) start()
        return START_STICKY
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "الوصف المستمر", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CameraLoopService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("الوصف المستمر شغّال")
            .setContentText("أصف ما أمامك كل بضع ثوانٍ. اضغط إيقاف لإنهاء الوصف.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "إيقاف", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        Trace.event(this, "loop service: foreground type=camera")
    }

    private fun start() {
        // The source is chosen once, here: with the glasses on, the phone camera is never opened.
        if (glassesSource()) {
            Trace.event(this, "loop service: source=glasses forced=" + forcedGlasses + ", phone camera not bound")
            lifecycleScope.launch {
                // Video, not photos: a photo makes the glasses play their shutter sound on every
                // frame, and he hears it. If the stream will not start, the loop says why and stops
                // rather than falling back to a photo in silence.
                if (!Glasses.startVideo(this@CameraLoopService)) {
                    Trace.event(this@CameraLoopService, "loop service: video failed " + Glasses.lastError)
                    Speak.sayTimed(this@CameraLoopService, "تعذّر تشغيل بث النظارة. " + Glasses.lastError) { }
                    stopSelf()
                    return@launch
                }
                startLoop()
            }
            return
        }
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = runCatching { providerFuture.get() }.getOrNull()
            if (provider == null) {
                Trace.event(this, "loop service: no camera provider")
                stopSelf()
                return@addListener
            }
            val imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            val bound = runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, imageCapture)
            }
            if (bound.isFailure) {
                Trace.event(this, "loop service: bind failed " + bound.exceptionOrNull()?.javaClass?.simpleName)
                stopSelf()
                return@addListener
            }
            capture = imageCapture
            Trace.event(this, "loop service: camera bound")
            startLoop()
        }, ContextCompat.getMainExecutor(this))
    }

    /** CameraX's own names for the numbers that reach the trace. */
    private fun captureErrorName(code: Int): String = when (code) {
        ImageCapture.ERROR_FILE_IO -> "FILE_IO"
        ImageCapture.ERROR_CAPTURE_FAILED -> "CAPTURE_FAILED"
        ImageCapture.ERROR_CAMERA_CLOSED -> "CAMERA_CLOSED"
        ImageCapture.ERROR_INVALID_CAMERA -> "INVALID_CAMERA"
        else -> "UNKNOWN"
    }

    /** A fresh session: the old use case is unbound, and a new one is bound and kept. */
    private suspend fun rebindCamera(): Boolean = withContext(Dispatchers.Main) {
        val provider = runCatching { ProcessCameraProvider.getInstance(this@CameraLoopService).get() }.getOrNull()
            ?: return@withContext false
        val fresh = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        val bound = runCatching {
            provider.unbindAll()
            provider.bindToLifecycle(this@CameraLoopService, CameraSelector.DEFAULT_BACK_CAMERA, fresh)
        }
        if (bound.isFailure) {
            Trace.event(this@CameraLoopService, "loop service: rebind failed " + bound.exceptionOrNull()?.javaClass?.simpleName)
            false
        } else {
            capture = fresh
            true
        }
    }

    /** True when this run takes its frames from the glasses. */
    private fun glassesSource(): Boolean =
        forcedGlasses || (GlassesPrefs.enabled(this) && Glasses.registered())

    /**
     * The loop itself, one frame after another, whichever source was chosen.
     *
     * Sequential on purpose: the next frame starts the moment the one before it is finished, with
     * no fixed interval in between. A timer only added waiting to a loop whose frames already take
     * seconds, and it made the answer arrive up to an interval later than it could.
     */
    private fun startLoop() {
        sessionStartedAt = System.currentTimeMillis()
        Trace.event(this, "loop: sequential mode")
        loop = lifecycleScope.launch {
            val heat = LoopGuard(this@CameraLoopService) { line ->
                Speak.sayTimed(this@CameraLoopService, line) { }
            }
            guard = heat
            while (true) {
                // Too hot: no frame is taken at all, because the camera is the heat. A second of
                // rest between checks keeps this from becoming a spin that heats it further.
                if (heat.heatSkip()) {
                    delay(1000L)
                    continue
                }
                val frameAt = System.currentTimeMillis()
                shoot(heat)
                val took = System.currentTimeMillis() - frameAt
                // A frame that ran past a reasonable budget is worth seeing in the log even
                // though nothing was skipped by a timer: it is what a slow model costs.
                if (took > FRAME_BUDGET_MS) {
                    Trace.event(
                        this@CameraLoopService,
                        "loop: tick skipped frame=" + took + "ms limit=" + FRAME_BUDGET_MS + "ms",
                    )
                }
                // The gap he chose, and nothing else: zero means the next frame starts at once.
                val gap = LoopPrefs.gap(this@CameraLoopService)
                if (gap > 0) delay(gap * 1000L)
                // A camera that is not answering gets a pause of its own, separate from his
                // setting: asking it again immediately would not make it answer faster.
                if (noFrameTicks > 0) {
                    val factor = minOf(1 shl minOf(noFrameTicks, 3), 8)
                    delay(RETRY_SECONDS * 1000L * factor)
                }
            }
        }
    }

    /** One frame, described and spoken. Every failure is written and none is silent. */
    private suspend fun shoot(heat: LoopGuard) {
        val startedAt = System.currentTimeMillis()
        val onGlasses = glassesSource()
        val source = if (onGlasses) "glasses" else "phone"
        val raw = if (onGlasses) glassesFrame() else cameraFrame()
        if (raw == null || raw.isEmpty()) {
            noFrameTicks++
            noFrameTotal++
            Trace.event(
                this,
                "loop service: no frame source=" + source + " ms=" +
                    (System.currentTimeMillis() - startedAt) + " ticks=" + noFrameTicks,
            )
            // Two frames in a row and there is nothing to describe: say so once a minute instead
            // of leaving him with a loop that is running and silent.
            if (noFrameTicks >= 2 && System.currentTimeMillis() - lastNoFrameAt > NO_FRAME_LINE_MS) {
                lastNoFrameAt = System.currentTimeMillis()
                Speak.sayTimed(this, "ما وصلت صورة من الكاميرا. جاري إعادة المحاولة.") { }
            }
            return
        }
        noFrameTicks = 0
        shots++
        val edge = Photo.edge(this)
        // The full frame goes to the reading; the model gets the small copy.
        Frame.keep(raw)
        val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw, edge, trace = this@CameraLoopService) }
        if (bytes.isEmpty()) return
        describeFrame(bytes, source, startedAt, heat)
    }

    /** One frame from the phone camera as JPEG bytes, or null when it could not be taken. */
    private suspend fun cameraFrame(): ByteArray? {
        val imageCapture = capture ?: return null
        val file = File(cacheDir, "loop-" + System.nanoTime() + ".jpg")
        val taken = withContext(Dispatchers.IO) {
            runCatching {
                val latch = java.util.concurrent.CountDownLatch(1)
                var ok = false
                imageCapture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(file).build(),
                    ContextCompat.getMainExecutor(this@CameraLoopService),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            ok = true
                            latch.countDown()
                        }

                        override fun onError(exception: ImageCaptureException) {
                            val name = captureErrorName(exception.imageCaptureError)
                            // A camera closed while the loop is being stopped is the stop, not a fault.
                            if (exception.imageCaptureError == ImageCapture.ERROR_CAMERA_CLOSED &&
                                !MainActivity.loopRunning
                            ) {
                                Trace.event(this@CameraLoopService, "loop service: camera closed during stop")
                            } else {
                                Trace.event(
                                    this@CameraLoopService,
                                    "loop service: capture error " + exception.imageCaptureError +
                                        " (" + name + ") " + (exception.message ?: "").take(80),
                                )
                            }
                            latch.countDown()
                        }
                    },
                )
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                ok
            }.getOrDefault(false)
        }
        if (!taken || !file.isFile) {
            file.delete()
            Trace.event(this, "loop service: camera gave no frame")
            // ERROR_INVALID_CAMERA means the use case is bound to a camera that no longer exists:
            // asking the same dead session again can never work. Reopen it instead.
            if (noFrameTicks >= 1 && rebindCamera()) {
                Trace.event(this, "loop service: camera reopened")
            }
            return null
        }
        val raw = withContext(Dispatchers.IO) { runCatching { file.readBytes() }.getOrDefault(ByteArray(0)) }
        file.delete()
        return raw
    }

    /**
     * One frame from the glasses, with a single reconnect attempt.
     *
     * If it still fails the loop says so and keeps its source: falling back to the phone camera
     * without a word would describe the wrong place, which is worse than saying nothing.
     */
    private suspend fun glassesFrame(): ByteArray? {
        // The live stream's newest frame: no shutter, and the phone keeps decoding nothing.
        val frame = Glasses.latestVideoFrame()
        if (frame != null) return frame
        Trace.event(this, "loop service: no video frame (" + Glasses.lastError + "), one retry")
        Glasses.stopVideo(this)
        if (Glasses.startVideo(this)) return Glasses.latestVideoFrame()
        if (System.currentTimeMillis() - lastGlassesLineAt > GLASSES_LINE_MS) {
            lastGlassesLineAt = System.currentTimeMillis()
            Speak.sayTimed(this, "انقطع بث النظارة. " + Glasses.lastError) { }
        }
        return null
    }

    /** The shared tail: gates, description, speech. The source only changes where bytes came from. */
    private suspend fun describeFrame(
        bytes: ByteArray,
        source: String,
        startedAt: Long,
        heat: LoopGuard,
    ) {
        val luminance = Photo.meanLuminance(bytes)
        val detail = Photo.detail(bytes)
        // A covered lens is a pause, not a description: three dark frames in a row stop the loop
        // and it says so once, five seconds in, so a passing shadow is not a sentence.
        if (heat.covered(luminance)) {
            Trace.event(
                this,
                "loop service: covered luminance=" + luminance + " shot=" + shots + " sent=none",
            )
            return
        }
        // A frame with almost nothing in it makes a small model invent. Not described at all.
        // The threshold is a fixed floor on the JPEG, not a multiple of the edge: tying it to the
        // edge meant that raising the resolution from 512 to 1280 raised the floor fivefold, and
        // every frame of his at 1280 was dropped as "too small" — 19 KB against a 25 KB floor.
        if (bytes.size < MIN_FRAME_BYTES) {
            Trace.event(
                this,
                "loop service: frame too small bytes=" + bytes.size + " edge=" + Photo.edge(this) +
                    " floor=" + MIN_FRAME_BYTES +
                    " sent=none shot=" + shots,
            )
            if (System.currentTimeMillis() - lastDarkAt > DARK_LINE_MS) {
                lastDarkAt = System.currentTimeMillis()
                Speak.sayTimed(this, "الصورة غير واضحة. قرّب الكاميرا أو ثبّت الهاتف.") { }
            }
            return
        }
        if (luminance < 22 || detail < 3) {
            // A dark frame is not described and not sent: the answer would be invented. He is told
            // once a minute, not on every frame, or the loop turns into a voice in the dark.
            Trace.event(
                this,
                "loop service: frame dark luminance=" + luminance + " detail=" + detail +
                    " sent=none shot=" + shots,
            )
            if (System.currentTimeMillis() - lastDarkAt > DARK_LINE_MS) {
                lastDarkAt = System.currentTimeMillis()
                Speak.sayTimed(this, "الصورة معتمة، قرّب أو أضف ضوءاً") { }
            }
            return
        }
        // Text in a moving picture is read only when the frame is steady and not on every cycle:
        // a blurred read would be spoken as if it were what the sign says.
        val steady = lastDetail != null && kotlin.math.abs(detail - lastDetail!!) <= 2
        val readNow = steady && (System.currentTimeMillis() - lastTextReadAt > TEXT_READ_EVERY_MS)
        if (readNow) lastTextReadAt = System.currentTimeMillis()
        lastDetail = detail
        var line = runCatching {
            Sight.describe(this, bytes, continuous = true, allowText = readNow)
        }.getOrNull().orEmpty()
        Trace.event(
            this,
            "loop service: shot=" + shots + " source=" + source +
                " session=" + Glasses.sessionLabel() +
                " ms=" + (System.currentTimeMillis() - startedAt) +
                " bytes=" + bytes.size + " code=" + Net.lastCode + " chars=" + line.length,
        )
        // Two sentences seconds apart that share almost no words describe one scene two ways, and
        // the second is the model guessing. The first stands; the second is not spoken.
        if (line.isNotBlank() && lastLine.isNotBlank() &&
            System.currentTimeMillis() - lastLineAt < CONTRADICTION_MS &&
            overlap(line, lastLine) < 0.15f
        ) {
            // He would rather hear a wrong sentence he can argue with than silence he cannot
            // tell from a crash: the newer answer is spoken, and the clash is only recorded.
            Trace.event(
                this,
                "loop service: contradiction inside " + CONTRADICTION_MS + "ms, spoken anyway head=" +
                    line.take(80),
            )
        }
        if (line.isNotBlank() && lastLine.isNotBlank() && overlap(line, lastLine) >= 0.75f) {
            // The same scene in almost the same words: the picture did not change, and reading it
            // again sounds like the app is stuck on one image.
            Trace.event(
                this,
                "loop service: same description twice (" + overlap(line, lastLine) + "), not spoken",
            )
            return
        }
        lastLine = line
        lastLineAt = System.currentTimeMillis()
        // A sentence of a few letters is not a description: it is a slip, and speaking it teaches
        // him to distrust the loop. The next frame is taken instead.
        // No second question: it doubled the time of a frame for an answer that was empty the
        // first time. A short honest sentence once a minute is enough.
        if (line.trim().length < SHORT_LINE) {
            // Two questions and still no sentence: say why, once a minute, instead of leaving him
            // with a loop that has gone quiet for no reason he can hear.
            Trace.event(
                this,
                "loop service: answer short, spoken anyway chars=" + line.trim().length +
                    " text=" + line.trim().take(120),
            )
            if (line.trim().isNotEmpty()) {
                // Say what the model said, however short, rather than nothing.
                Speak.sayTimed(this, line.trim()) { }
            } else if (System.currentTimeMillis() - lastShortAt > DARK_LINE_MS) {
                lastShortAt = System.currentTimeMillis()
                Speak.sayTimed(this, "ما قدرت أصف هذه اللقطة. ثبّت الهاتف أو قرّب أكثر.") { }
            }
            return
        }
        SpeechLog.add(this, line)
        // The loop has no visible screen to put a live region on, so it always uses the app voice.
        // Logged so the record says which route he actually heard, and whether the screen was
        // locked when he heard nothing.
        DescReader.logRoute(this, "app-voice-loop", line.length)
        Speak.sayTimed(this, line) { }
    }

    override fun onDestroy() {
        Glasses.stopVideo(this)
        loop?.cancel()
        loop = null
        runCatching { registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
        runCatching { ProcessCameraProvider.getInstance(this).get().unbindAll() }
        MainActivity.loopRunning = false
        Speak.stopSpeaking(this)
        Trace.event(this, "loop service: destroyed shots=" + shots)
        if (sessionStartedAt > 0L) {
            Trace.event(
                this,
                "loop: session frames=" + shots + " ms=" + (System.currentTimeMillis() - sessionStartedAt) +
                    " noframe=" + noFrameTotal + " gap=" + LoopPrefs.gap(this),
            )
        }
        instance = null
        runCatching { registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY) }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.basira.phone.STOP_LOOP"
        private const val CHANNEL = "basira-loop"

        /** What one frame of the loop is allowed to cost before the log calls it an overrun. */
        private const val FRAME_BUDGET_MS = 10_000L

        /** The pause before asking a camera that answered with nothing again. Not his setting. */
        private const val RETRY_SECONDS = 6

        /** The shortest answer worth saying in the loop: below this it is a slip, not a sentence. */
        private const val SHORT_LINE = 15

        /** How often the dark-frame line may be said: once a minute at most. */
        /** The smallest JPEG worth describing. A real frame of his is around 20 KB. */
    private const val MIN_FRAME_BYTES = 6_000

    /** Continuous mode reads the text at most this often, and only on a steady frame. */
    private const val TEXT_READ_EVERY_MS = 8_000L

    private const val DARK_LINE_MS = 60_000L
        private const val NO_FRAME_LINE_MS = 60_000L
        private const val CONTRADICTION_MS = 8_000L

        /** Words that only carry a sentence: they say nothing about the scene. */
        private val OPENERS = setOf("الصورة", "تظهر", "تُظهر", "يظهر", "تبدو", "فيها", "عليها")

        /** How often the loop may say the glasses dropped: once every half minute. */
        private const val GLASSES_LINE_MS = 30_000L

        /** Set on the intent when the loop was started from the glasses' own button. */
        const val EXTRA_GLASSES = "com.basira.phone.EXTRA_GLASSES"
        private const val NOTIFICATION_ID = 41

        @Volatile var instance: CameraLoopService? = null
            private set

        /**
         * Tries to start the loop with no screen at all.
         *
         * Returns false when the system refuses a foreground service from the background, which is
         * the one thing Android 12 and later can do to us here. The caller then opens the app.
         */
        fun start(context: Context, glasses: Boolean = false): Boolean {
            val intent = Intent(context, CameraLoopService::class.java)
            if (glasses) intent.putExtra(EXTRA_GLASSES, true)
            val started = runCatching { ContextCompat.startForegroundService(context, intent) }
            Trace.event(
                context,
                "loop service: start asked ok=" + started.isSuccess +
                    (started.exceptionOrNull()?.let { " why=" + it.javaClass.simpleName } ?: ""),
            )
            return started.isSuccess
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CameraLoopService::class.java)) }
        }
    }
}

/**
 * The pause between one description and the next frame, shared by the activity and the service.
 *
 * Zero is the default and means what it says: the next frame starts the moment the description
 * before it ends. A larger number is the way out for a phone that cannot keep up, because it
 * leaves the phone resting between frames instead of running flat out.
 */
object LoopPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun gap(context: Context): Int = prefs(context).getInt("gap", 0).coerceIn(0, 30)

    fun setGap(context: Context, value: Int) {
        prefs(context).edit().putInt("gap", value.coerceIn(0, 30)).apply()
    }

}
