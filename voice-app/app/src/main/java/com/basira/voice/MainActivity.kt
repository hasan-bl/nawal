package com.basira.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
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
            text = "افتح إعدادات محرك النطق"
            textSize = 18f
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                }.onFailure {
                    Toast.makeText(this@MainActivity, "افتح الإعدادات، ثم الإخراج الصوتي، ثم محرك النطق.", Toast.LENGTH_LONG).show()
                }
            }
        }
        layout.addView(title)
        layout.addView(status)
        layout.addView(progress)
        layout.addView(percent)
        layout.addView(download)
        layout.addView(openSettings)
        setContentView(layout)
        refresh()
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
