package com.basira.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * The shortcuts: two presses of volume up describe the screen, two of volume down start the
 * continuous camera description. Both work in any app.
 *
 * It is an accessibility service for two reasons only: it can see key presses in other apps, and it
 * can take a screenshot without a media-projection dialog every time.
 *
 * The volume keys belong to the shortcuts while the switch is on, and a short press is given back
 * as one silent step of volume. A long press is a shortcut. See onKeyEvent.
 */
class ScreenService : AccessibilityService() {

    private var lastPressAt = 0L
    private var lastKey = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())

    private var repeating = false
    private var repeatSeconds = 0
    private var shots = 0
    private var described = 0
    private var failures = 0
    private var lastHash = ""
    private var pressedKey = 0
    private var pressedAt = 0L
    private var pressUsed = false
    @Volatile private var busy = false
    @Volatile private var busySince = 0L

    override fun onServiceConnected() {
        instance = this
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        Crash.install(applicationContext)
        Speak.start(applicationContext)
        Trace.event(
            applicationContext,
            "screen: service connected keys=" + (if (ScreenShortcut.enabled(this)) "on" else "off") +
                " repeat=" + ScreenRepeat.label(this) + " sdk=" + Build.VERSION.SDK_INT,
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        stopRepeat("service destroyed", sayIt = false)
        instance = null
        Trace.event(applicationContext, "screen: service destroyed")
        super.onDestroy()
    }

    /**
     * The volume keys: a long press is a shortcut, a short press is one silent step of volume.
     *
     * His design, and it is better than the double press it replaces. A double press needed a window
     * to know a press was not half a pair, so every press was held back 600 ms. A long press needs
     * no window: the press is consumed on the way down, and the answer is decided by whether the
     * finger is still on the key at the threshold.
     *
     * - still down at LONG_PRESS_MS: the shortcut for that key, at once, without waiting for the
     *   finger to lift. The volume never moves, so there is no panel, no tone and nothing for
     *   Jieshuo to read;
     * - lifted before it: an ordinary press, so one step of volume is applied here, silently, on the
     *   stream the phone would have used.
     *
     * Nothing here waits for a key repeat. The repeat timing is a system setting the maker of the
     * phone can change, and it is not needed: one timer and the up event are enough.
     *
     * The price, and it is a real one: while the switch is on, no other app sees the volume keys.
     * The steps below are the phone's own volume behaviour as far as this app can copy it.
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (!ScreenShortcut.enabled(this)) {
            // The switch went off mid-press: drop what was held and leave the keys to the phone.
            if (pressedKey != 0) {
                clearPress()
                Trace.event(applicationContext, "keys: switch off, press dropped key=" + code)
            }
            return false
        }
        if (event.action == KeyEvent.ACTION_UP) {
            // An up for a key this service never took belongs to the phone, not to us.
            if (pressedKey != code) return false
            val used = pressUsed
            val held = SystemClock.uptimeMillis() - pressedAt
            clearPress()
            if (!used) step(code)
            Trace.event(
                applicationContext,
                "keys: up key=" + code + " held=" + held + "ms shortcut=" + used,
            )
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) {
            // The timer owns the long press. A repeat is swallowed and does nothing at all.
            return true
        }
        // A press whose up never arrived would otherwise hold the key for ever: settle it first.
        if (pressedKey != 0) {
            val stale = pressedKey
            val used = pressUsed
            clearPress()
            if (!used) step(stale)
            Trace.event(applicationContext, "keys: up lost, settled key=" + stale + " shortcut=" + used)
        }
        pressedKey = code
        pressedAt = SystemClock.uptimeMillis()
        pressUsed = false
        main.postDelayed(longPress, LONG_PRESS_MS)
        return true
    }

    /** The finger is still on the key at the threshold: this press is a shortcut. */
    private val longPress = Runnable {
        val code = pressedKey
        if (code == 0 || pressUsed) return@Runnable
        pressUsed = true
        if (code == KeyEvent.KEYCODE_VOLUME_UP) {
            Trace.event(applicationContext, "keys: long up → share")
            onScreenShortcut()
        } else {
            Trace.event(applicationContext, "keys: long down → video")
            onCameraShortcut()
        }
    }

    private fun clearPress() {
        pressedKey = 0
        pressedAt = 0L
        pressUsed = false
        main.removeCallbacks(longPress)
    }

    /**
     * One step of volume, the way the phone would have taken it, with nothing shown and nothing
     * played: flags 0 means no panel and no sound.
     *
     * The stream is the one the key would have moved: the call in a call, the media when something
     * is playing, the ringer otherwise.
     */
    private fun step(code: Int) {
        val done = runCatching {
            val audio = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val stream = when {
                audio.mode == android.media.AudioManager.MODE_IN_CALL ||
                    audio.mode == android.media.AudioManager.MODE_IN_COMMUNICATION ->
                    android.media.AudioManager.STREAM_VOICE_CALL
                audio.isMusicActive -> android.media.AudioManager.STREAM_MUSIC
                else -> android.media.AudioManager.STREAM_RING
            }
            val now = audio.getStreamVolume(stream)
            val top = audio.getStreamMaxVolume(stream)
            val delta = if (code == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
            val next = (now + delta).coerceIn(0, top)
            if (next != now) audio.setStreamVolume(stream, next, 0)
            Triple(stream, delta, next)
        }.getOrNull()
        Trace.event(
            applicationContext,
            if (done == null) {
                "keys: short step failed key=" + code
            } else {
                "keys: short " + (if (done.second > 0) "up" else "down") +
                    " step=" + (if (done.second > 0) "+1" else "-1") +
                    " vol=" + done.third + " stream=" + done.first
            },
        )
    }

    /** A long press of volume up: describe this screen once, or start and stop the repeat. */
    private fun onScreenShortcut() {
        if (repeating) {
            stopRepeat("stopped by the shortcut", sayIt = true)
            return
        }
        val seconds = ScreenRepeat.seconds(this)
        if (seconds <= 0) {
            capture(why = "shortcut")
        } else {
            startRepeat(seconds)
        }
    }

    /**
     * A long press of volume down is one switch: it starts the continuous description, and the next
     * long press stops it. Stopping never opens the app: the service reaches the live activity, cuts the
     * sentence in the air, releases the camera and says "وقفت".
     */
    private fun onCameraShortcut() {
        val service = CameraLoopService.instance
        if (service != null) {
            // The loop that runs with no screen: the service is the thing to stop.
            val startedAt = System.currentTimeMillis()
            Trace.event(applicationContext, "continuous: toggle off route=service")
            CameraLoopService.stop(applicationContext)
            Speak.stopSpeaking(applicationContext)
            Speak.sayTimed(applicationContext, "وقفت") { }
            Trace.event(
                applicationContext,
                "continuous: toggle off ms=" + (System.currentTimeMillis() - startedAt) + " reason=shortcut",
            )
            return
        }
        if (MainActivity.loopRunning) {
            val startedAt = System.currentTimeMillis()
            val activity = MainActivity.instance
            Trace.event(applicationContext, "continuous: toggle off requested live=" + (activity != null))
            if (activity != null) {
                activity.runOnUiThread { activity.stopLoopFromShortcut() }
            } else {
                MainActivity.loopRunning = false
                Speak.stopSpeaking(applicationContext)
                Speak.sayTimed(applicationContext, "وقفت") { }
            }
            Trace.event(
                applicationContext,
                "continuous: toggle off ms=" + (System.currentTimeMillis() - startedAt) + " reason=shortcut",
            )
            return
        }
        Trace.event(applicationContext, "continuous: toggle on requested")
        // First choice: no screen at all. Android 12 and later may refuse a foreground service
        // started from the background, and then the app opens the way it always did.
        if (CameraLoopService.start(applicationContext)) return
        Trace.event(applicationContext, "continuous: toggle on route=activity, service refused")
        val intent = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_START_LOOP, true)
        runCatching { startActivity(intent) }.onFailure {
            Trace.event(applicationContext, "continuous: toggle on failed " + it.javaClass.simpleName)
            Speak.say(applicationContext, "ما قدرت أفتح الكاميرا من هنا.")
        }
    }

    private fun startRepeat(seconds: Int) {
        repeating = true
        repeatSeconds = seconds
        shots = 0
        described = 0
        failures = 0
        lastHash = ""
        Trace.event(applicationContext, "screen: repeat start every=" + seconds + "s")
        Speak.say(applicationContext, "أبدأ وصف الشاشة كل " + seconds + " ثانية. اضغط رفع الصوت ضغطة مطوّلة ليوقف.")
        step()
    }

    private fun step() {
        if (!repeating) return
        capture(why = "repeat")
        main.postDelayed({ step() }, repeatSeconds * 1000L)
    }

    private fun stopRepeat(why: String, sayIt: Boolean) {
        if (!repeating) return
        repeating = false
        main.removeCallbacksAndMessages(null)
        Trace.event(
            applicationContext,
            "screen: repeat stop why=" + why + " shots=" + shots + " described=" + described,
        )
        if (sayIt) Speak.say(applicationContext, "أوقفت وصف الشاشة. صورت " + shots + " ولقطت " + described + " وصفاً.")
    }

    /** Takes the screen and describes it. Every failure says something; nothing is silent. */
    fun capture(why: String) {
        val now = System.currentTimeMillis()
        if (busy) {
            // A press during a capture used to vanish without a single line: no trace, no speech,
            // nothing. That is the worst kind of bug, because it looks like a dead button. It now
            // says it is busy, and a capture that has been busy far too long is a stuck one, so the
            // press goes through instead of waiting for a callback that may never come.
            val spent = now - busySince
            if (spent < BUSY_LIMIT_MS) {
                Trace.event(applicationContext, "screen: press ignored why=" + why + " busy=" + spent + "ms")
                Speak.say(applicationContext, "لحظة، عم أقرأ الشاشة.")
                return
            }
            Trace.event(applicationContext, "screen: busy stuck " + spent + "ms, taking the press anyway")
        }
        busy = true
        busySince = now
        Trace.event(applicationContext, "screen: press why=" + why + " sdk=" + Build.VERSION.SDK_INT)
        val startedAt = now
        if (Build.VERSION.SDK_INT < 30) {
            busy = false
            Trace.event(applicationContext, "screen: capture refused reason=android-" + Build.VERSION.SDK_INT)
            fail(why, "وصف الشاشة يحتاج أندرويد ١١ أو أحدث.")
            return
        }
        runCatching {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val ms = System.currentTimeMillis() - startedAt
                        val bytes = runCatching { shrink(result) }.getOrNull()
                        runCatching { result.hardwareBuffer.close() }
                        if (bytes == null || bytes.isEmpty()) {
                            busy = false
                            fail(why, "ما قدرت أقرأ الشاشة.")
                            return
                        }
                        shots++
                        Trace.event(
                            applicationContext,
                            "screen: captured reason=" + why + " ms=" + ms + " bytes=" + bytes.size +
                                " dark=" + Photo.meanLuminance(bytes) + " shot=" + shots,
                        )
                        if (Photo.meanLuminance(bytes) < 12) {
                            busy = false
                            fail(why, "الشاشة سوداء. افتح التطبيق الذي تريده ثم جرّب.")
                            return
                        }
                        val hash = hashOf(bytes)
                        if (repeating && hash == lastHash) {
                            busy = false
                            failures = 0
                            Trace.event(applicationContext, "screen: unchanged, not described")
                            return
                        }
                        lastHash = hash
                        describe(bytes, startedAt)
                    }

                    override fun onFailure(errorCode: Int) {
                        busy = false
                        fail(why, reasonAr(errorCode), errorCode)
                    }
                },
            )
        }.onFailure { failure ->
            busy = false
            Trace.event(applicationContext, "screen: capture threw " + failure.javaClass.simpleName)
            fail(why, "ما قدرت آخذ لقطة للشاشة.")
        }
    }

    private fun describe(bytes: ByteArray, startedAt: Long) {
        Trace.event(applicationContext, "screen: describe start bytes=" + bytes.size)
        scope.launch {
            // One shot is the moment he wants the best answer: the cloud when there is a
            // network, and a detailed description either way.
            var answer = ""
            var fromOcr = false
            val line = runCatching {
                Sight.describe(
                    applicationContext,
                    bytes,
                    cloudFirst = !repeating,
                    detailed = true,
                    screen = true,
                ) { text, ocr ->
                    answer = text
                    fromOcr = ocr
                }
            }
                .getOrElse { failure ->
                    Trace.event(applicationContext, "screen: describe failed " + failure.javaClass.simpleName)
                    ""
                }
            busy = false
            if (line.isBlank()) {
                fail("describe", "ما وصل وصف للشاشة. جرّب مرة ثانية.")
                return@launch
            }
            described++
            failures = 0
            Trace.event(
                applicationContext,
                "screen: described ms=" + (System.currentTimeMillis() - startedAt) + " described=" + described,
            )
            Speak.sayTimed(applicationContext, line) { }
            // The single shot is the one he copies from. The repeat never touches the clipboard:
            // it would wipe whatever he had put there every few seconds.
            if (!repeating) copyText(answer, fromOcr)
        }
    }

    /**
     * The text on the glass goes to the clipboard, and he hears one short line about it.
     *
     * The line is queued behind the description, never over it: the description owns the voice.
     */
    private fun copyText(answer: String, fromOcr: Boolean) {
        // A read is already the screen's text: it is copied as it came, not filtered again.
        val copied = if (fromOcr) ScreenText.Copied(answer.trim(), whole = false) else ScreenText.extract(answer)
        if (copied == null) {
            Trace.event(applicationContext, "screen: copy skipped reason=noText chars=" + answer.length)
            Speak.sayNext(applicationContext, "ما في نص بالشاشة")
            return
        }
        val ok = ScreenText.copy(applicationContext, copied.text)
        Trace.event(
            applicationContext,
            "screen: copy ok=" + ok + " chars=" + copied.text.length + " whole=" + copied.whole +
                " source=" + answer.length,
        )
        val notice = when {
            !ok -> "ما قدرت أنسخ النص."
            copied.whole -> "ما قدرت أفصل النص، فنسخت الوصف كامل."
            else -> "نسخت النص."
        }
        Speak.sayNext(applicationContext, notice)
    }

    /** A failure in the repeat stops it after two tries: the same error every five seconds is noise. */
    private fun fail(why: String, line: String, code: Int = -1) {
        failures++
        Trace.event(applicationContext, "screen: fail reason=" + why + " code=" + code + " n=" + failures + " say=" + line.take(30))
        Speak.sayTimed(applicationContext, line) { }
        if (repeating && failures >= 2) stopRepeat("two failures", sayIt = false)
    }

    /** The screenshot as a JPEG small enough to send and sharp enough to read. */
    private fun shrink(result: AccessibilityService.ScreenshotResult): ByteArray? {
        val buffer = result.hardwareBuffer
        val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
        // A software copy, because the hardware buffer is closed as soon as this returns.
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        val out = ByteArrayOutputStream()
        val scaled = scale(copy)
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (scaled !== copy) scaled.recycle()
        copy.recycle()
        return out.toByteArray()
    }

    private fun scale(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= MAX_EDGE) return source
        val factor = MAX_EDGE.toFloat() / longest
        return Bitmap.createScaledBitmap(
            source,
            (source.width * factor).toInt().coerceAtLeast(1),
            (source.height * factor).toInt().coerceAtLeast(1),
            true,
        )
    }

    /** Two identical screens encode to the same JPEG, so the bytes are the fingerprint. */
    private fun hashOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }

    private fun reasonAr(code: Int): String = when (code) {
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "استنى لحظة صغيرة بين اللقطتين."
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "خدمة وصف الشاشة موقوفة. شغّلها من إعدادات إمكانية الوصول."
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "هذا التطبيق يمنع أخذ صورة لشاشته."
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "ما لقيت الشاشة."
        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "النافذة تغيّرت. جرّب مرة ثانية."
        else -> "ما قدرت آخذ لقطة للشاشة."
    }

    companion object {
        private const val MAX_EDGE = 1280

        /** A press still down at this point is a shortcut, not a step of volume. */
        private const val LONG_PRESS_MS = 600L

        /** How long a capture may be "busy" before the next press is allowed through anyway. */
        private const val BUSY_LIMIT_MS = 30_000L

        @Volatile var instance: ScreenService? = null
            private set

        /** True when the service is on and the system will let it take a screenshot. */
        fun enabled(context: Context): Boolean {
            val setting = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return setting.contains(context.packageName + "/" + ScreenService::class.java.name) ||
                setting.contains(context.packageName + "/.ScreenService")
        }
    }
}

/**
 * The shortcut switch.
 *
 * Both keys have a fixed job now, as he described them: up describes the screen, down starts the
 * camera. They can be turned off together, so the volume keys are the phone's own again.
 */
object ScreenShortcut {
    /** Two presses inside this window are one shortcut. */
    const val WINDOW_MS = 600L

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getString("screen_keys", "on") != "off"

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putString("screen_keys", if (on) "on" else "off").apply()
        Trace.event(context, "screen: shortcuts=" + (if (on) "on" else "off"))
    }
}

/**
 * How often a screen description repeats.
 *
 * Once by default: he presses when he wants to know. Five or ten seconds are for walking through a
 * menu or a page that changes, and the repeat says nothing while the screen stands still.
 */
object ScreenRepeat {
    const val ONCE = 0
    const val FIVE = 5
    const val SIX = 6
    const val TEN = 10
    const val TWENTY = 20

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    /** Seconds between descriptions, or 0 for once. */
    fun seconds(context: Context): Int {
        val saved = prefs(context).getInt("screen_repeat", ONCE)
        return if (saved == FIVE || saved == SIX || saved == TEN || saved == TWENTY) saved else ONCE
    }

    fun setSeconds(context: Context, value: Int) {
        val clean = if (value == FIVE || value == SIX || value == TEN || value == TWENTY) value else ONCE
        prefs(context).edit().putInt("screen_repeat", clean).apply()
        Trace.event(context, "screen: repeat=" + clean)
    }

    fun next(current: Int): Int = when (current) {
        ONCE -> FIVE
        FIVE -> SIX
        SIX -> TEN
        TEN -> TWENTY
        else -> ONCE
    }

    fun label(context: Context): String = when (seconds(context)) {
        FIVE -> "كل ٥ ثوانٍ"
        SIX -> "كل ٦ ثوانٍ"
        TEN -> "كل ١٠ ثوانٍ"
        TWENTY -> "كل ٢٠ ثانية"
        else -> "مرة واحدة"
    }
}
