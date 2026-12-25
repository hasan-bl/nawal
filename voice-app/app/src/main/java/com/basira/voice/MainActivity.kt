package com.basira.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** One screen: what the voice is, whether it is downloaded, and the one button that gets it. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var percent: TextView
    private lateinit var download: Button
    private lateinit var diagnose: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        val title = TextView(this).apply {
            text = "صوت نوال"
            textSize = 28f
        }
        status = TextView(this).apply {
            textSize = 19f
            setPadding(0, 24, 0, 24)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        percent = TextView(this).apply { textSize = 18f }
        download = Button(this).apply {
            textSize = 20f
            setOnClickListener { startDownload() }
        }
        val openSettings = Button(this).apply {
            text = "افتح إعدادات الصوت في أندرويد"
            textSize = 18f
            setOnClickListener { openVoiceSettings() }
        }
        val hint = TextView(this).apply {
            text = "بعد أن يجهز الصوت: من إعدادات أندرويد اختر «الإخراج الصوتي»، ثم «المحرك المفضل»، ثم «صوت نوال». عندها ينطق كل تطبيق عربي بهذا الصوت، بما فيه إبصار وجيشو."
            textSize = 17f
            setPadding(0, 24, 0, 0)
        }
        layout.addView(title)
        layout.addView(status)
        layout.addView(progress)
        layout.addView(percent)
        diagnose = TextView(this).apply {
            textSize = 16f
            setPadding(0, 24, 0, 0)
        }
        val diagnoseButton = Button(this).apply {
            text = "تشخيص"
            textSize = 18f
            setOnClickListener { runDiagnostics() }
        }
        layout.addView(download)
        layout.addView(openSettings)
        layout.addView(diagnoseButton)
        layout.addView(diagnose)
        layout.addView(hint)
        setContentView(layout)
        refresh()
        runDiagnostics()
    }

    /**
     * Says, on screen and in words a screen reader can read, whether Android can see this engine.
     * It answers the only question that matters when the engine does not appear: is it invisible to
     * the system, or visible and failing to speak?
     */
    private fun runDiagnostics() {
        val report = StringBuilder()
        report.append("١) الخدمة كما يراها هذا التطبيق:\n")
        val services = runCatching {
            packageManager.queryIntentServices(
                Intent("android.intent.action.TTS_SERVICE"),
                0,
            )
        }.getOrElse { emptyList() }
        report.append("عدد خدمات TTS على الجهاز: ").append(services.size).append("\n")
        services.forEach { info ->
            report.append("• ").append(info.serviceInfo?.packageName).append(" / ")
                .append(info.serviceInfo?.name).append("\n")
        }
        val mine = services.any { it.serviceInfo?.packageName == packageName }
        report.append(if (mine) "خدمتنا ظاهرة في هذا الفحص.\n" else "خدمتنا غير ظاهرة في هذا الفحص.\n")

        report.append("\n٢) المحركات التي يراها النظام:\n")
        val engines = runCatching { TextToSpeech(this, null, "com.basira.voice").engines }.getOrNull()
        if (engines == null) {
            report.append("تعذّر قراءة قائمة المحركات.\n")
        } else {
            engines.forEach { engine ->
                report.append("• ").append(engine.name).append(" — ").append(engine.label).append("\n")
            }
        }

        report.append("\n٣) تهيئة محركنا مباشرة:\n")
        val status = TextToSpeech(this) { code ->
            val text = if (code == TextToSpeech.SUCCESS) "نجحت التهيئة" else "فشلت التهيئة، الرمز " + code
            runOnUiThread { diagnose.text = diagnose.text.toString() + "النتيجة: " + text + "\n" + lastEngineError() }
        }
        runCatching { status.setEngineByPackageName("com.basira.voice") }
        report.append("طُلب من النظام تهيئة محركنا الآن. النتيجة تظهر في السطر التالي.\n")

        report.append("\n٤) آخر خطأ داخل المحرك:\n").append(lastEngineError()).append("\n")
        report.append("\n٥) الصوت على التخزين: ").append(if (ModelStore.ready(this)) "جاهز" else "غير جاهز")
            .append("، ").append(ModelStore.partial(this) / (1024 * 1024)).append(" ميغا جزئية\n")
        diagnose.text = report.toString()
    }

    private fun lastEngineError(): String = VoiceEngine.lastError.ifBlank { "لا خطأ مسجّل" }

    /**
     * Opens the screen where the preferred speech engine is chosen. The assistant settings are
     * never opened: this is about text-to-speech, and a wrong screen wastes his time.
     */
    private fun openVoiceSettings() {
        val candidates = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent("android.settings.SETTINGS"),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching { packageManager.resolveActivity(intent, 0) }.getOrNull()
            if (resolved != null) {
                val opened = runCatching { startActivity(intent) }.isSuccess
                if (opened) return
            }
        }
        Toast.makeText(
            this,
            "افتح إعدادات أندرويد، ثم الإخراج الصوتي، ثم المحرك المفضل، واختر «صوت نوال».",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun refresh(keepStatus: Boolean = false) {
        if (keepStatus) {
            // Keep the precise reason on screen instead of replacing it with the generic line.
            val part = ModelStore.partial(this)
            download.text = if (part > 0) "أكمل التنزيل" else "نزّل الصوت"
            download.isEnabled = true
            progress.visibility = View.GONE
            percent.text = ""
            return
        }
        if (ModelStore.ready(this)) {
            status.text = "الصوت جاهز ويعمل بلا إنترنت. اختر «صوت نوال» من إعدادات محرك النطق."
            download.text = "الصوت جاهز"
            download.isEnabled = false
            progress.visibility = View.GONE
            percent.text = ""
        } else {
            val part = ModelStore.partial(this)
            status.text = if (part > 0) {
                "الصوت ناقص: " + part / (1024 * 1024) + " من 64 ميغا. أكمل التنزيل."
            } else {
                "الصوت غير موجود. يحتاج تنزيلاً واحداً، أربعة وستون ميغا، ثم يعمل بلا إنترنت."
            }
            download.text = if (part > 0) "أكمل التنزيل" else "نزّل الصوت"
            download.isEnabled = true
        }
    }

    private fun startDownload() {
        download.isEnabled = false
        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "أنزّل الصوت الآن"
        thread {
            val ok = ModelStore.download(this, progress = { written, total ->
                val value = if (total > 0) (written * 100 / total).toInt() else 0
                runOnUiThread {
                    progress.progress = value
                    percent.text = value.toString() + "%"
                    status.text = "أنزّل الصوت: " + value + " بالمئة"
                }
            }, stage = { message -> runOnUiThread { status.text = message } })
            runOnUiThread {
                progress.visibility = View.GONE
                percent.text = ""
                if (!ok && status.text.isBlank()) {
                    status.text = "تعذّر التنزيل. تحقّق من الاتصال ثم أعد المحاولة، وسيكمل من حيث توقف."
                }
                refresh(keepStatus = !ok)
            }
        }
    }
}
