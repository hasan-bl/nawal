package com.basira.phone

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The path he asked for first: the phone's own assistant, with no accessibility service.
 *
 * When the system starts this app as the digital assistant it hands the session a screenshot of
 * what is on the screen, through onHandleScreenshot. No accessibility permission, no media
 * projection dialog. The cost is the assistant slot: it takes the place of Google's assistant, and
 * the settings screen that does it is one he chooses in, never something the app does behind him.
 */
class AssistService : VoiceInteractionService() {
    override fun onReady() {
        Trace.event(this, "assist: ready")
        Speak.start(this)
    }

    companion object {
        /** True when this app is the phone's chosen assistant. */
        fun isDefault(context: Context): Boolean = runCatching {
            VoiceInteractionService.isActiveService(context, ComponentName(context, AssistService::class.java))
        }.getOrDefault(false)
    }
}

/** The system asks this for a session every time the assistant is invoked. */
class AssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistSession(this)
}

/**
 * One assistant invocation: wait for the system's screenshot, describe it, say it, close.
 *
 * If the system starts the session without a screenshot, the session says so in one sentence and
 * closes: silence after a long-press of the power button would read as a broken app.
 */
class AssistSession(context: Context) : VoiceInteractionSession(context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var shot = false
    private var waiting: Job? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val withScreenshot = (showFlags and SHOW_WITH_SCREENSHOT) != 0
        Trace.event(this.context, "assist: shown flags=" + showFlags + " screenshot=" + withScreenshot)
        Speak.start(this.context)
        waiting = scope.launch {
            delay(WAIT_MS)
            if (shot) return@launch
            Trace.event(this@AssistSession.context, "assist: no screenshot arrived")
            Speak.sayTimed(
                this@AssistSession.context,
                "النظام ما أعطاني صورة الشاشة. شغّل خدمة وصف الشاشة من إعدادات إمكانية الوصول، أو استعمل ضغطتين على زر الصوت.",
            ) { }
            finish()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (screenshot == null) {
            Trace.event(this.context, "assist: screenshot null")
            Speak.sayTimed(this.context, "ما وصلت صورة الشاشة.") { }
            finish()
            return
        }
        shot = true
        waiting?.cancel()
        val startedAt = System.currentTimeMillis()
        val jpeg = Sight.jpeg(screenshot)
        Trace.event(
            this.context,
            "assist: screenshot " + screenshot.width + "x" + screenshot.height +
                " bytes=" + (jpeg?.size ?: -1) + " ms=" + (System.currentTimeMillis() - startedAt),
        )
        if (jpeg == null) {
            Speak.sayTimed(this.context, "ما قدرت أقرأ صورة الشاشة.") { }
            finish()
            return
        }
        scope.launch {
            val line = runCatching { Sight.describe(this@AssistSession.context, jpeg) }
                .getOrElse { failure ->
                    Trace.event(
                        this@AssistSession.context,
                        "assist: describe failed " + failure.javaClass.simpleName,
                    )
                    ""
                }
            val text = line.ifBlank { "ما قدرت أصف هذه الشاشة." }
            Trace.event(
                this@AssistSession.context,
                "assist: done total_ms=" + (System.currentTimeMillis() - startedAt),
            )
            Speak.sayTimed(this@AssistSession.context, text) { }
            delay(CLOSE_AFTER_MS)
            finish()
        }
    }

    override fun onHide() {
        waiting?.cancel()
        super.onHide()
    }

    private companion object {
        /** How long the system gets to hand over the pixels before we say it did not. */
        const val WAIT_MS = 2500L
        /** Long enough for the sentence to be spoken before the session closes. */
        const val CLOSE_AFTER_MS = 6000L
    }
}
