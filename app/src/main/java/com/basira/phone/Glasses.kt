package com.basira.phone

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.types.CapturePressType
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import com.meta.wearable.dat.speech.Speech
import com.meta.wearable.dat.speech.SpeechConfiguration
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.types.TranscriptionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * The Ray-Ban Meta glasses as a second camera.
 *
 * Everything here is transport only: registration through the Meta AI app, a device session, one
 * photo. The description itself stays where it was - the caller hands the JPEG to the same
 * on-device engine it uses for the phone camera, so a glasses photo and a phone photo are
 * described by identical code.
 *
 * Nothing in here speaks on its own except a plain sentence when the caller asks for one, and every
 * failure leaves a `glasses:` line in the trace and a short reason in [lastError] so a silent
 * button can never look like a broken app.
 */
object Glasses {

    /** Last failure, in words the app can say out loud. Empty after a success. */
    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    private var app: Context? = null

    private var session: DeviceSession? = null
    private var camera: Camera? = null
    private var stream: Stream? = null
    private val lock = Mutex()

    /** True once the SDK has been initialised; registration lives in the Meta AI app. */
    @Volatile
    private var ready = false

    /** True when the last photo had to open a new session, false when it reused a live one. */
    @Volatile
    var lastSessionOpenedNew: Boolean = false
        private set

    /**
     * The newest frame of the live video, as JPEG.
     *
     * The continuous loop reads this instead of calling capturePhoto: a photo makes the glasses play
     * their shutter sound every time, and a stream does not. By default the SDK decodes on the phone
     * and hands YUV pixels, so no decoder of ours is involved.
     */
    @Volatile
    private var latestFrame: ByteArray? = null
    @Volatile
    private var latestFrameAt: Long = 0L
    private var frameIndex = 0L
    private var videoJob: Job? = null
    private var videoScope: CoroutineScope? = null

    /** The listener on the glasses' own controls; one at a time. */
    private var inputsJob: Job? = null
    private var inputsScope: CoroutineScope? = null

    fun initialize(context: Context) {
        if (ready) return
        val application = context.applicationContext
        app = application
        val result = runCatching { Wearables.initialize(application) }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            Trace.event(application, "glasses: initialize threw " + failure.javaClass.simpleName)
            lastError = "تعذّر تشغيل دعم النظارة"
            return
        }
        val value = result.getOrNull()
        ready = true
        // Every error the SDK reports is written down as it comes: a failed registration that says
        // nothing is what left us guessing last time.
        runCatching {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                Wearables.registrationErrorStream.collect { error ->
                    Trace.event(application, "glasses: registration error " + error.toString())
                }
            }
        }
        Trace.event(
            application,
            "glasses: initialize ok=" + (value?.isSuccess ?: false) +
                " devMode=" + runCatching { Wearables.isDevMode }.getOrDefault(false) +
                " state=" + registrationName(),
        )
    }

    private fun registrationName(): String = runCatching {
        Wearables.registrationState.value.name
    }.getOrDefault("UNKNOWN")

    fun registered(): Boolean = runCatching {
        Wearables.registrationState.value == RegistrationState.REGISTERED
    }.getOrDefault(false)

    /** One plain Arabic sentence about where the glasses stand right now. */
    fun stateLine(context: Context): String {
        val state = runCatching { Wearables.registrationState.value }.getOrNull()
        return when (state) {
            RegistrationState.REGISTERED -> {
                val devices = runCatching { Wearables.devices.value.size }.getOrDefault(0)
                if (stream != null) {
                    "النظارة متصلة وجاهزة."
                } else if (devices > 0) {
                    "النظارة مسجّلة. سأوصلها عند أول صورة."
                } else {
                    "مسجّلة، لكن لا نظارة مقترنة الآن. تأكد أنها على رأسك ومشغولة."
                }
            }
            RegistrationState.REGISTERING -> "جاري تسجيل النظارة مع تطبيق Meta AI."
            RegistrationState.AVAILABLE -> "النظارة مقترنة بالهاتف، وتحتاج تسجيلاً واحداً مع إبصار."
            RegistrationState.UNREGISTERING -> "جاري إلغاء تسجيل النظارة."
            RegistrationState.UNAVAILABLE ->
                "لا أرى تطبيق Meta AI أو نظارة مقترنة. افتح تطبيق Meta AI، وأضف النظارة، وشغّل وضع المطوّر."
            null -> "تعذّر قراءة حالة النظارة."
        }
    }

    /** Opens the Meta AI app's registration flow. The callback comes back to this app. */
    fun register(activity: Activity) {
        val context = app ?: activity.applicationContext
        Trace.event(context, "glasses: registration requested, state=" + registrationName())
        runCatching { Wearables.startRegistration(activity) }
            .onFailure {
                Trace.event(context, "glasses: registration threw " + it.javaClass.simpleName)
                lastError = "تعذّر فتح تسجيل النظارة"
            }
    }

    fun forget(activity: Activity) {
        runCatching { Wearables.startUnregistration(activity) }
    }

    /**
     * One JPEG from the glasses, or null with [lastError] set.
     *
     * The stream is kept alive between calls: re-opening it costs several seconds, and the second
     * photo of a session should not pay that again.
     */
    suspend fun photoOrNull(): ByteArray? = lock.withLock {
        val context = app ?: return@withLock null
        lastError = ""
        lastSessionOpenedNew = false
        if (!registered()) {
            lastError = "النظارة غير مسجّلة بعد"
            Trace.event(context, "glasses: photo refused, state=" + registrationName())
            return@withLock null
        }
        if (!streaming(context)) return@withLock null
        val live = stream ?: return@withLock null
        val started = System.currentTimeMillis()
        val result = runCatching { live.capturePhoto() }.getOrElse { failure ->
            lastError = "تعذّر طلب الصورة من النظارة"
            Trace.event(context, "glasses: capture threw " + failure.javaClass.simpleName)
            return@withLock null
        }
        if (result.isFailure) {
            lastError = "النظارة لم تعطِ صورة"
            Trace.event(context, "glasses: capture failed " + result.errorOrNull().toString())
            return@withLock null
        }
        val data = result.getOrNull()
        if (data == null) {
            lastError = "النظارة لم تعطِ صورة"
            Trace.event(context, "glasses: capture returned nothing")
            return@withLock null
        }
        val jpeg = when (data) {
            is PhotoData.Bitmap -> Images.jpeg(data.bitmap) ?: run {
                lastError = "تعذّر تحويل صورة النظارة"
                Trace.event(context, "glasses: bitmap compress failed")
                return@withLock null
            }
            else -> {
                // HEIC today, anything tomorrow: read the bytes and let the decoder decide. The
                // glasses return HEIC, and 2.11.18 threw that photo away as unsupported.
                val raw = photoBytes(data)
                if (raw == null) {
                    lastError = "لم أستطع قراءة صورة النظارة"
                    Trace.event(context, "glasses: no bytes in " + data.javaClass.simpleName)
                    return@withLock null
                }
                val format = Images.sniff(raw)
                Trace.event(
                    context,
                    "glasses: photo format=" + format + " bytes=" + raw.size +
                        " header=" + Images.headerHex(raw),
                )
                val bitmap = Images.bitmap(raw)
                if (bitmap == null) {
                    lastError = "تعذّر فك صورة النظارة. أعد المحاولة."
                    Trace.event(
                        context,
                        "glasses: decode failed format=" + format + " header=" + Images.headerHex(raw),
                    )
                    return@withLock null
                }
                Trace.event(
                    context,
                    "glasses: decoded " + bitmap.width + "x" + bitmap.height + " from " + format,
                )
                Images.jpeg(bitmap) ?: run {
                    lastError = "تعذّر تحويل صورة النظارة"
                    Trace.event(context, "glasses: jpeg encode failed")
                    return@withLock null
                }
            }
        }
        Trace.mark(context, "glasses: photo bytes=" + jpeg.size + " ms=" + (System.currentTimeMillis() - started))
        jpeg
    }

    /**
     * The bytes inside a photo the glasses sent.
     *
     * `PhotoData` is a sealed interface with exactly two shapes today: a ready Bitmap, or HEIC in a
     * ByteBuffer. Because it is sealed, a shape added later is a compile error here rather than a
     * photo thrown away at runtime - which is how the HEIC case was missed.
     */
    internal fun photoBytes(data: PhotoData): ByteArray? = when (data) {
        is PhotoData.Bitmap -> null
        is PhotoData.HEIC -> {
            val buffer = data.data
            val copy = ByteArray(buffer.remaining())
            buffer.duplicate().get(copy)
            copy
        }
    }

    /** One live session, opened once and reused by the camera and by the voice. */
    private suspend fun ensureSession(context: Context): DeviceSession? {
        session?.let { existing ->
            if (existing.state.value == DeviceSessionState.STARTED) return existing
        }
        val created = Wearables.createSession(AutoDeviceSelector())
        if (created.isFailure) {
            lastError = "تعذّر الاتصال بالنظارة. تأكد أنها قريبة ومشغولة."
            Trace.event(context, "glasses: session failed " + created.errorOrNull().toString())
            return null
        }
        val opened = created.getOrNull()
        if (opened == null) {
            lastError = "تعذّر الاتصال بالنظارة"
            Trace.event(context, "glasses: session null")
            return null
        }
        session = opened
        lastSessionOpenedNew = true
        opened.start()
        val started = withTimeoutOrNull(15_000L) {
            opened.state.first { it == DeviceSessionState.STARTED }
        }
        if (started == null) {
            lastError = "النظارة لم تتصل. شغّلها وقرّبها من الهاتف."
            Trace.event(context, "glasses: session timeout, state=" + opened.state.value.name)
            session = null
            return null
        }
        Trace.event(context, "glasses: session started")
        return opened
    }

    /** Asks the SDK whether the glasses microphone is allowed, and writes the answer down. */
    suspend fun checkMicrophone(context: Context): Boolean {
        val result = runCatching { Wearables.checkPermissionStatus(Permission.MICROPHONE) }.getOrElse { failure ->
            Trace.event(context, "glasses: mic permission check threw " + failure.javaClass.simpleName)
            return false
        }
        val status = result.getOrNull()
        val granted = status is PermissionStatus.Granted
        Trace.event(
            context,
            "glasses: permission MICROPHONE status=" + status + " granted=" + granted +
                " error=" + result.errorOrNull().toString(),
        )
        return granted
    }

    /**
     * One spoken command, transcribed by the glasses themselves.
     *
     * The SDK's speech capability gives text, not audio: `addSpeech` then `start()`, and
     * `transcriptions` is a StateFlow of TranscriptionResult(text, isFinal, confidence). Nothing is
     * recorded on the phone, so the phone's microphone permission is not involved at all.
     *
     * Returns the final sentence, or null with [lastError] set.
     */
    suspend fun listen(context: Context, seconds: Long = 20L): String? = lock.withLock {
        lastError = ""
        if (!registered()) {
            lastError = "النظارة غير مسجّلة بعد"
            Trace.event(context, "voice: refused, state=" + registrationName())
            return@withLock null
        }
        val active = ensureSession(context) ?: return@withLock null
        val added = runCatching { active.addSpeech(SpeechConfiguration()) }.getOrElse { failure ->
            lastError = "تعذّر تشغيل مايك النظارة"
            Trace.event(context, "voice: addSpeech threw " + failure.javaClass.simpleName)
            return@withLock null
        }
        if (added.isFailure) {
            lastError = "تعذّر تشغيل مايك النظارة"
            Trace.event(context, "voice: addSpeech failed " + added.errorOrNull().toString())
            return@withLock null
        }
        val speech: Speech = added.getOrNull() ?: run {
            lastError = "تعذّر تشغيل مايك النظارة"
            Trace.event(context, "voice: speech null")
            return@withLock null
        }
        val started = speech.start()
        if (started.isFailure) {
            lastError = "مايك النظارة لم يبدأ"
            Trace.event(context, "voice: start failed " + started.errorOrNull().toString())
            runCatching { speech.stop() }
            return@withLock null
        }
        Trace.event(context, "voice: listening, locale=" + speech.locale.value)
        val heard: TranscriptionResult? = withTimeoutOrNull(seconds * 1000L) {
            speech.transcriptions
                .onEach { line: TranscriptionResult? ->
                    if (line != null && line.text.isNotBlank()) {
                        Trace.event(
                            context,
                            "voice: heard \"" + line.text + "\" final=" + line.isFinal +
                                " conf=" + line.confidence,
                        )
                    }
                }
                .first { line: TranscriptionResult? ->
                    line != null && line.isFinal && line.text.isNotBlank()
                }
        }
        runCatching { speech.stop() }
        val details = runCatching { speech.errorDetails.value ?: "" }.getOrDefault("")
        if (details.isNotBlank()) Trace.event(context, "voice: error details " + details)
        if (heard == null) {
            lastError = "ما سمعت شيئاً. قرّب النظارة وتكلّم بعد النغمة."
            Trace.event(context, "voice: timeout after " + seconds + "s")
            return@withLock null
        }
        Trace.event(context, "voice: final \"" + heard.text + "\" conf=" + heard.confidence)
        heard.text.trim()
    }

    /** Brings session, camera and stream up, and waits for a live stream before returning. */
    private suspend fun streaming(context: Context): Boolean {
        stream?.let { existing ->
            if (existing.state.value == StreamState.STREAMING) return true
        }
        val active = ensureSession(context) ?: return false
        if (camera == null) {
            val added = active.addCamera(
                StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 24),
            )
            if (added.isFailure) {
                lastError = "تعذّر تشغيل كاميرا النظارة"
                Trace.event(context, "glasses: addCamera failed " + added.errorOrNull().toString())
                return false
            }
            camera = added.getOrNull()
        }
        val activeCamera = camera ?: return false
        val opened = activeCamera.stream
        val started = opened.start()
        if (started.isFailure) {
            lastError = "تعذّر تشغيل بث النظارة"
            Trace.event(context, "glasses: stream start failed " + started.errorOrNull().toString())
            return false
        }
        stream = opened
        val live = withTimeoutOrNull(15_000L) {
            opened.state.first { it == StreamState.STREAMING }
        }
        if (live == null) {
            lastError = "بث النظارة لم يبدأ. أعد المحاولة بعد لحظة."
            Trace.event(context, "glasses: stream timeout, state=" + opened.state.value.name)
            return false
        }
        Trace.event(context, "glasses: stream live")
        return true
    }

    /**
     * The SDK's own permission screen, in the Meta AI app.
     *
     * The glasses camera is not an Android permission: the SDK sends the Meta AI app
     * `fb-viewapp://stella/permissions/request?devicePermission=CAMERA&metaAppId=...&appPackageName=...`
     * and the answer comes back as `permission_granted` = ALLOW_ONCE / ALLOW_ALWAYS. That is the
     * step OmniLens shows as "allow the camera", and the step 2.11.16 never asked for.
     */
    fun permissionContract() = Wearables.RequestPermissionContract()

    /** Asks the SDK whether the glasses camera is allowed right now, and writes the answer down. */
    suspend fun checkCamera(context: Context): Boolean {
        val result = runCatching { Wearables.checkPermissionStatus(Permission.CAMERA) }.getOrElse { failure ->
            Trace.event(context, "glasses: permission check threw " + failure.javaClass.simpleName +
                ": " + (failure.message ?: ""))
            return false
        }
        val status = result.getOrNull()
        val granted = status is PermissionStatus.Granted
        Trace.event(
            context,
            "glasses: permission CAMERA status=" + status + " granted=" + granted +
                " error=" + result.errorOrNull().toString(),
        )
        return granted
    }

    /**
     * The SDK's own record of the registration, read from its preferences: devMode true here means
     * a registration completed in Developer Mode, not that a flag was set by us.
     */
    fun devModeLine(context: Context): String {
        val prefs = context.getSharedPreferences("dat_registration", Context.MODE_PRIVATE)
        val flag = runCatching { prefs.getBoolean("is_dev_mode", false) }.getOrDefault(false)
        val devices = runCatching { Wearables.devices.value.size }.getOrDefault(0)
        return "devModePrefs=" + flag + " registration=" + registrationName() + " devices=" + devices
    }

    /**
     * What the phone actually has, in the words the app can say and the trace can keep.
     *
     * The SDK decides everything - availability, registration, a device - from the Meta AI app on
     * this phone. When it says UNAVAILABLE it does not tell us why, so we ask Android directly:
     * is the app installed, which version, and does anything at all accept the link the SDK sends
     * (`fb-viewapp://stella/...`)? A browser in that list is the answer to "why did a website
     * open" - it means no Meta AI app claimed the link.
     */
    fun diagnose(context: Context): String {
        val lines = mutableListOf<String>()
        val pm = context.packageManager
        for (name in listOf("com.facebook.stella", "com.facebook.stella_debug")) {
            val version = runCatching {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(name, 0).versionName
            }.getOrNull()
            lines += "app " + name + " installed=" + (version != null) + " version=" + (version ?: "none")
        }
        for (link in listOf("fb-viewapp://stella/dat?action=register", "fb-viewapp://stella/registration?action=register")) {
            val handlers = runCatching {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse(link)), 0)
                    .map { it.activityInfo.packageName }
                    .distinct()
            }.getOrDefault(emptyList())
            lines += "handlers " + link + " -> " + (if (handlers.isEmpty()) "none" else handlers.joinToString(","))
        }
        lines += "bt connect=" + granted(context, Manifest.permission.BLUETOOTH_CONNECT) +
            " scan=" + granted(context, Manifest.permission.BLUETOOTH_SCAN) +
            " sdk=" + Build.VERSION.SDK_INT
        lines += devModeLine(context)
        lines += "registration=" + registrationName() +
            " devMode=" + runCatching { Wearables.isDevMode }.getOrDefault(false) +
            " devices=" + runCatching { Wearables.devices.value.size }.getOrDefault(0)
        val text = lines.joinToString(" | ")
        Trace.event(context, "glasses: diag " + text)
        return text
    }

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The Bluetooth permissions the session needs at runtime on Android 12 and later. */
    fun missingBluetoothPermissions(context: Context): Array<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyArray()
        return listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            .filter { !granted(context, it) }
            .toTypedArray()
    }

    /**
     * One plain Arabic sentence naming the first thing that is actually wrong, read from the phone
     * rather than from the SDK's state. This is what he hears before the registration link opens.
     */
    fun diagnosisLine(context: Context): String {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val stella = runCatching { pm.getPackageInfo("com.facebook.stella", 0) }.getOrNull()
        if (stella == null) {
            return "تطبيق ميتا غير مثبّت على هذا الهاتف، والتسجيل يحتاجه. ثبّته من المتجر ثم أعد المحاولة."
        }
        val handlers = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("fb-viewapp://stella/registration")), 0)
                .map { it.activityInfo.packageName }
                .distinct()
        }.getOrDefault(emptyList())
        val stellaHandles = handlers.any { it.startsWith("com.facebook.stella") }
        if (!stellaHandles) {
            val who = if (handlers.isEmpty()) "لا شيء" else handlers.joinToString("، ")
            return "تطبيق ميتا مثبّت بإصدار " + (stella.versionName ?: "غير معروف") +
                "، لكنه لا يستقبل رابط التسجيل. الرابط يفتح عند: " + who + ". حدّث تطبيق ميتا من المتجر."
        }
        val major = (stella.versionName ?: "").substringBefore('.').toIntOrNull() ?: 0
        if (major in 1 until 302) {
            return "إصدار تطبيق ميتا " + major + "، والتسجيل يحتاج 302 أو أحدث. حدّثه من المتجر."
        }
        val missing = missingBluetoothPermissions(context)
        if (missing.isNotEmpty()) {
            return "أحتاج إذن البلوتوث أولاً، وإلا لا يرى إبصار النظارة."
        }
        return "تطبيق ميتا جاهز بإصدار " + (stella.versionName ?: "") + ". سأفتح تسجيل النظارة الآن."
    }

    /**
     * Starts the live video and keeps the newest frame.
     *
     * Returns false with [lastError] set when the stream cannot start; the caller then says why and
     * does not fall back to a photo, because a photo would bring the shutter sound back.
     */
    suspend fun startVideo(context: Context): Boolean {
        if (videoJob != null && latestFrame != null) return true
        if (!streaming(context)) return false
        val live = stream ?: return false
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        videoScope = scope
        videoJob = scope.launch {
            Trace.event(context, "video: collecting frames")
            // The stream's own error channel, written down as it comes: an interruption must have a
            // reason in the trace, not just a gap in the frames.
            launch {
                live.errorStream.collect { error ->
                    Trace.event(context, "video: stream error " + error)
                }
            }
            live.videoStream.collect { frame: VideoFrame ->
                frameIndex++
                val started = System.currentTimeMillis()
                val jpeg = frameToJpeg(context, frame)
                if (jpeg != null) {
                    latestFrame = jpeg
                    latestFrameAt = System.currentTimeMillis()
                    Trace.event(
                        context,
                        "video: frame index=" + frameIndex + " source=video " +
                            frame.width + "x" + frame.height +
                            " bytes=" + jpeg.size +
                            " compressed=" + frame.isCompressed +
                            " convert_ms=" + (System.currentTimeMillis() - started),
                    )
                }
            }
        }
        // Wait for the first frame so the caller knows the stream is really delivering.
        val deadline = System.currentTimeMillis() + 15_000L
        while (latestFrame == null && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(100L)
        }
        if (latestFrame == null) {
            lastError = "بث النظارة لم يعطِ صورة"
            Trace.event(context, "video: no frame within 15s, state=" + live.state.value.name)
            return false
        }
        return true
    }

    /** The newest frame as JPEG, or null when the stream has not delivered one yet. */
    fun latestVideoFrame(): ByteArray? = latestFrame

    /** How old the newest frame is, in milliseconds. */
    fun latestFrameAgeMs(): Long = if (latestFrameAt == 0L) Long.MAX_VALUE else System.currentTimeMillis() - latestFrameAt

    fun stopVideo(context: Context) {
        videoJob?.cancel()
        videoJob = null
        videoScope?.cancel()
        videoScope = null
        latestFrame = null
        latestFrameAt = 0L
        Trace.event(context, "video: stopped")
    }

    /**
     * One video frame as JPEG.
     *
     * The SDK decodes on the phone by default and the buffer holds YUV 4:2:0; the layout here is
     * NV21, which is what Android's own camera pipeline produces. A frame that arrives compressed
     * (only if compressVideo was turned on) is not decoded here: it is reported instead of guessed
     * at.
     */
    private fun frameToJpeg(context: Context, frame: VideoFrame): ByteArray? {
        if (frame.isCompressed || frame.isCodecConfig) {
            Trace.event(
                context,
                "video: compressed frame ignored compressed=" + frame.isCompressed +
                    " config=" + frame.isCodecConfig,
            )
            return null
        }
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0) return null
        val bytes = runCatching {
            val copy = ByteArray(frame.buffer.remaining())
            frame.buffer.duplicate().get(copy)
            copy
        }.getOrNull() ?: return null
        val expected = width * height * 3 / 2
        if (bytes.size < expected) {
            Trace.event(context, "video: short frame bytes=" + bytes.size + " expected=" + expected)
            return null
        }
        return runCatching {
            val out = ByteArrayOutputStream()
            val image = android.graphics.YuvImage(
                bytes,
                android.graphics.ImageFormat.NV21,
                width,
                height,
                null,
            )
            if (!image.compressToJpeg(android.graphics.Rect(0, 0, width, height), 90, out)) null
            else out.toByteArray()
        }.getOrNull()
    }

    /** "reused" when the last frame rode a live session, "new" when one had to be opened. */
    fun sessionLabel(): String = if (lastSessionOpenedNew) "new" else "reused"

    /** Closes the stream and the session; the next photo opens them again. */
    fun shutdown() {
        app?.let { stopVideo(it) }
        runCatching { stream?.stop() }
        runCatching { camera?.stop() }
        runCatching { session?.stop() }
        stream = null
        camera = null
        session = null
        app?.let { Trace.event(it, "glasses: shutdown") }
    }

    /**
     * Listens to the glasses' own capture button.
     *
     * A short press is one photo, a hold starts the continuous loop, a second hold stops it. The
     * button reports those three separately, so nothing is inferred from timing.
     */
    fun startInputs(context: Context, onCommand: (GlassCommand) -> Unit) {
        if (inputsJob != null) return
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        inputsScope = scope
        inputsJob = scope.launch {
            val session = lock.withLock { ensureSession(context) }
            if (session == null) {
                Trace.event(context, "inputs: no session, " + lastError)
                inputsJob = null
                return@launch
            }
            val added = runCatching {
                session.addInputs(
                    InputsConfiguration(sources = setOf(InputSource.CAPTURE_BUTTON), consumeBack = false),
                )
            }.getOrElse { failure ->
                Trace.event(context, "inputs: addInputs threw " + failure.javaClass.simpleName)
                inputsJob = null
                return@launch
            }
            if (added.isFailure) {
                val error = added.errorOrNull().toString()
                Trace.event(context, "inputs: addInputs failed " + error)
                if (error.contains("PERMISSION", ignoreCase = true)) {
                    Speak.say(
                        context,
                        "أحتاج إذن أزرار النظارة من تطبيق ميتا. افتح تطبيق ميتا، واسمح لإبصار، ثم أعد المحاولة.",
                    )
                }
                inputsJob = null
                return@launch
            }
            val inputs = added.getOrNull()
            if (inputs == null) {
                Trace.event(context, "inputs: null")
                inputsJob = null
                return@launch
            }
            Trace.event(context, "inputs: listening source=CAPTURE_BUTTON state=" + inputs.state.value)
            launch {
                inputs.errors.collect { error ->
                    Trace.event(context, "inputs: error " + error)
                }
            }
            inputs.events.collect { event ->
                val source = event.source.name
                when (event) {
                    is InputEvent.Capture -> {
                        Trace.event(context, "inputs: event=" + event.pressType.name + " source=" + source)
                        when (event.pressType) {
                            CapturePressType.SHORT_PRESS -> onCommand(GlassCommand.Photo)
                            CapturePressType.HOLD -> onCommand(GlassCommand.ToggleLoop)
                            CapturePressType.DOUBLE_PRESS ->
                                Trace.event(context, "inputs: double press ignored")
                        }
                    }
                    else ->
                        Trace.event(context, "inputs: event=" + event.javaClass.simpleName + " source=" + source)
                }
            }
        }
    }

    fun stopInputs(context: Context) {
        inputsJob?.cancel()
        inputsJob = null
        inputsScope?.cancel()
        inputsScope = null
        Trace.event(context, "inputs: stopped")
    }
}

/**
 * What his hand on the glasses asked for.
 */
sealed interface GlassCommand {
    /** A short press: one photo, described. */
    data object Photo : GlassCommand

    /** A hold: start the continuous loop if it is off, stop it if it is on. */
    data object ToggleLoop : GlassCommand
}

/**
 * The Meta AI app finishes registration by opening a URL scheme that belongs to this app; this
 * activity hands that intent back to the SDK and closes itself.
 */
class GlassesCallbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Glasses.initialize(this)
        val handled = runCatching { Wearables.handleIntent(intent) { } }
        val ok = handled.getOrNull()?.getOrNull() ?: false
        Trace.event(this, "glasses: callback handled=" + ok)
        Speak.say(this, if (ok) "تم تسجيل النظارة مع إبصار." else "وصل ردّ التسجيل، لكنه لم يكتمل.")
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val handled = runCatching { Wearables.handleIntent(intent) { } }
        val ok = handled.getOrNull()?.getOrNull() ?: false
        Trace.event(this, "glasses: callback again handled=" + ok)
        finish()
    }
}

/**
 * Which camera the app uses when he is not pressing a button about it.
 *
 * Off means the phone, and nothing asks about the glasses. On means the glasses are the source for
 * the description and for the continuous loop. Either way the glasses stay connected, so the voice
 * keeps working while the phone takes the pictures.
 */
object GlassesPrefs {
    private fun prefs(context: Context) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("glasses_source", false)

    fun set(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("glasses_source", value).apply()
    }
}
