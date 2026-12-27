package com.basira.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.flow.first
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
            is PhotoData.Bitmap -> {
                val out = ByteArrayOutputStream()
                data.bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                out.toByteArray()
            }
            else -> {
                lastError = "صيغة صورة النظارة غير مدعومة"
                Trace.event(context, "glasses: unsupported photo " + data.javaClass.simpleName)
                return@withLock null
            }
        }
        Trace.mark(context, "glasses: photo bytes=" + jpeg.size + " ms=" + (System.currentTimeMillis() - started))
        jpeg
    }

    /** Brings session, camera and stream up, and waits for a live stream before returning. */
    private suspend fun streaming(context: Context): Boolean {
        stream?.let { existing ->
            if (existing.state.value == StreamState.STREAMING) return true
        }
        if (session == null) {
            val created = Wearables.createSession(AutoDeviceSelector())
            if (created.isFailure) {
                lastError = "تعذّر الاتصال بالنظارة. تأكد أنها قريبة ومشغولة."
                Trace.event(context, "glasses: session failed " + created.errorOrNull().toString())
                return false
            }
            val opened = created.getOrNull()
            if (opened == null) {
                lastError = "تعذّر الاتصال بالنظارة"
                Trace.event(context, "glasses: session null")
                return false
            }
            session = opened
            opened.start()
            val started = withTimeoutOrNull(15_000L) {
                opened.state.first { it == DeviceSessionState.STARTED }
            }
            if (started == null) {
                lastError = "النظارة لم تتصل. شغّلها وقرّبها من الهاتف."
                Trace.event(context, "glasses: session timeout, state=" + opened.state.value.name)
                session = null
                return false
            }
            Trace.event(context, "glasses: session started")
        }
        val active = session ?: return false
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

    /** Closes the stream and the session; the next photo opens them again. */
    fun shutdown() {
        runCatching { stream?.stop() }
        runCatching { camera?.stop() }
        runCatching { session?.stop() }
        stream = null
        camera = null
        session = null
        app?.let { Trace.event(it, "glasses: shutdown") }
    }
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
