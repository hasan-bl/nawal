package com.basira.phone

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The whole app: one screen, two big buttons, a continuous mode, a log, and the experimental
 * on-device switch. Nothing runs at startup except the trace line and the camera preview.
 */
class MainActivity : ComponentActivity() {

    private var capture: ImageCapture? = null
    private var previewView: PreviewView? = null
    private var status by mutableStateOf("جاهز")
    private var running by mutableStateOf(false)
    private var localOn by mutableStateOf(false)
    private var screen by mutableStateOf("main")
    private var busy by mutableStateOf("")
    private var loop: Job? = null
    private var lastSpoken: String = ""

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Trace.mark(this, "camera-permission: " + granted)
        if (granted) openCamera() else {
            status = "لم يُسمح بالكاميرا"
            Speak.say(this, "لم يُسمح باستخدام الكاميرا. اسمح بها من إعدادات التطبيق.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Trace.mark(this, "onCreate")
        Speak.start(this)
        setContent {
            MaterialTheme {
                Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
                    Screen()
                }
            }
        }
    }

    @Composable
    private fun Screen() {
        val context = LocalContext.current
        LaunchedEffect(Unit) {
            Trace.event(context, "first-frame")
            localOn = Local.enabled(context)
        }
        when (screen) {
            "downloads" -> DownloadsScreen(context)
            "log" -> LogScreen(context)
            else -> MainScreen(context)
        }
    }

    @Composable
    private fun MainScreen(context: android.content.Context) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AndroidView(
                factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            Text(text = status, color = Color.White, fontSize = 20.sp)
            Button(
                onClick = {
                    Trace.event(context, "press: open-camera")
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        openCamera()
                    } else {
                        permission.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.fillMaxWidth().height(72.dp),
            ) { Text("افتح الكاميرا", fontSize = 24.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: describe")
                    lifecycleScope.launch { describeOnce() }
                },
                modifier = Modifier.fillMaxWidth().height(72.dp),
            ) { Text("صف ما أمامي", fontSize = 24.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: continuous")
                    if (running) stopLoop() else startLoop()
                },
                modifier = Modifier.fillMaxWidth().height(72.dp),
            ) { Text(if (running) "أوقف الوصف المستمر" else "صف باستمرار", fontSize = 24.sp) }
            Button(
                onClick = {
                    val on = !localOn
                    localOn = on
                    Trace.event(context, "press: local-toggle " + on)
                    Local.setEnabled(context, on)
                    if (on) {
                        val ready = Local.ready(context) && Translator.isReady(context)
                        if (ready) {
                            Speak.say(context, "الوصف على الجهاز صار مفتوحاً. بلا إنترنت، وبالعربية.")
                        } else {
                            Speak.say(context, "الوصف على الجهاز يحتاج تنزيل ملفات. افتح شاشة التنزيلات.")
                            screen = "downloads"
                        }
                    } else {
                        Speak.say(context, "الوصف على الجهاز مغلق. الوصف الآن من الخادم.")
                    }
                },
                modifier = Modifier.fillMaxWidth().height(60.dp),
            ) {
                Text(
                    if (localOn) "الوصف على الجهاز بلا إنترنت: مفتوح"
                    else "الوصف على الجهاز بلا إنترنت: مغلق",
                    fontSize = 18.sp,
                )
            }
            Button(
                onClick = {
                    Trace.event(context, "press: downloads")
                    screen = "downloads"
                    Speak.say(context, "شاشة التنزيلات")
                },
                modifier = Modifier.fillMaxWidth().height(60.dp),
            ) { Text("التنزيلات", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: log")
                    screen = "log"
                    Speak.say(context, "السجل")
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("السجل", fontSize = 18.sp) }
        }
    }

    /** The one place that says what is on the phone and what is missing, and offers the action. */
    @Composable
    private fun DownloadsScreen(context: android.content.Context) {
        var refresh by remember { mutableStateOf(0) }
        val modelReady = Local.ready(context)
        val translatorReady = Translator.isReady(context)
        val modelPart = Local.partialBytes(context)
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("التنزيلات", color = Color.White, fontSize = 26.sp)
            Text(text = status, color = Color.White, fontSize = 18.sp)
            Text(
                text = when {
                    modelReady -> "نموذج الوصف: موجود"
                    modelPart > 0 -> "نموذج الوصف: ناقص، " + modelPart / (1024 * 1024) + " من 346 ميغا"
                    else -> "نموذج الوصف: غير موجود، 346 ميغا"
                },
                color = Color.White,
                fontSize = 20.sp,
            )
            Button(
                onClick = { startModelDownload(context) { refresh++ } },
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) { Text(if (modelReady) "النموذج جاهز" else if (modelPart > 0) "أكمل تنزيل النموذج" else "نزّل النموذج", fontSize = 20.sp) }
            Text(
                text = when {
                    translatorReady -> "المترجم: موجود"
                    Translator.presentBytes(context) > 0 -> "المترجم: ناقص، " + Translator.presentBytes(context) / (1024 * 1024) + " من 112 ميغا"
                    else -> "المترجم: غير موجود، 112 ميغا"
                },
                color = Color.White,
                fontSize = 20.sp,
            )
            Button(
                onClick = { startTranslatorDownload(context) { refresh++ } },
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) { Text(if (translatorReady) "المترجم جاهز" else if (Translator.presentBytes(context) > 0) "أكمل تنزيل المترجم" else "نزّل المترجم", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    @Composable
    private fun LogScreen(context: android.content.Context) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("السجل", color = Color.White, fontSize = 26.sp)
            Text(text = status, color = Color.White, fontSize = 16.sp)
            Text(text = Translator.state(context), color = Color.White, fontSize = 16.sp)
            Button(
                onClick = {
                    Trace.event(context, "press: log-refresh")
                    status = Trace.tail(context)
                    Speak.say(context, "آخر الخطوات")
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("اقرأ آخر الخطوات", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    /** Speaks a milestone for every quarter of a download, so he knows it is moving. */
    private fun speakProgress(context: android.content.Context, name: String, line: String) {
        val spoken = when {
            line.contains(" 25%") -> "الربع"
            line.contains(" 50%") -> "النصف"
            line.contains(" 75%") -> "ثلاثة أرباع"
            line.contains("ready") -> "تم"
            else -> return
        }
        Speak.say(context, name + ": " + spoken)
    }

    private fun startModelDownload(context: android.content.Context, done: () -> Unit) {
        if (busy.isNotEmpty()) {
            Speak.say(context, "هناك تنزيل جارٍ الآن")
            return
        }
        busy = "model"
        Speak.say(context, "أبدأ تنزيل نموذج الوصف، ثلاث مئة وستة وأربعون ميغا")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                Local.ensure(context) { line -> speakProgress(context, "النموذج", line) }
            }
            busy = ""
            Trace.event(context, "model download finished ok=" + ok)
            status = if (ok) "نموذج الوصف جاهز" else "تعذّر تنزيل النموذج. أعد المحاولة، وسيكمل من حيث توقف."
            Speak.say(context, if (ok) "نموذج الوصف جاهز" else "تعذّر تنزيل النموذج. أعد المحاولة وسيكمل من حيث توقف")
            done()
        }
    }

    private fun startTranslatorDownload(context: android.content.Context, done: () -> Unit) {
        if (busy.isNotEmpty()) {
            Speak.say(context, "هناك تنزيل جارٍ الآن")
            return
        }
        busy = "translator"
        Speak.say(context, "أبدأ تنزيل المترجم، مئة واثنا عشر ميغا")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                Translator.ensure(context, force = false) { line -> speakProgress(context, "المترجم", line) }
            }
            busy = ""
            Trace.event(context, "translator download finished ok=" + ok)
            status = if (ok) "المترجم جاهز" else "تعذّر تنزيل المترجم. أعد المحاولة، وسيكمل من حيث توقف."
            Speak.say(context, if (ok) "المترجم جاهز" else "تعذّر تنزيل المترجم. أعد المحاولة وسيكمل من حيث توقف")
            done()
        }
    }

    private fun openCamera() {
        val view = previewView ?: run {
            status = "الكاميرا لم تجهز بعد"
            Trace.mark(this, "open-camera: no preview view")
            return
        }
        Trace.mark(this, "open-camera: start")
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            runCatching {
                val provider = future.get()
                val preview = Preview.Builder().build()
                preview.surfaceProvider = view.surfaceProvider
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                capture = imageCapture
                status = "الكاميرا جاهزة"
                Trace.mark(this, "open-camera: bound")
                Speak.say(this, "الكاميرا جاهزة")
            }.onFailure { failure ->
                status = "تعذّر فتح الكاميرا"
                Trace.mark(this, "open-camera failed: " + failure.javaClass.simpleName + " " + (failure.message ?: "").take(80))
                Speak.say(this, "تعذّر فتح الكاميرا")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** One photo, one description, spoken. */
    private suspend fun describeOnce(): String {
        val imageCapture = capture ?: run {
            status = "افتح الكاميرا أولاً"
            Trace.mark(this, "describe: camera not open")
            Speak.say(this, "افتح الكاميرا أولاً")
            return ""
        }
        status = "ألتقط الصورة"
        val file = runCatching { shoot(imageCapture) }.getOrElse { failure ->
            Trace.mark(this, "describe: capture failed " + failure.javaClass.simpleName)
            status = "تعذّر التصوير"
            Speak.say(this, "تعذّر التصوير")
            return ""
        }
        val raw = withContext(Dispatchers.IO) { file.readBytes() }
        val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw) }
        file.delete()
        Trace.mark(this, "describe: captured " + raw.size + " -> sent " + bytes.size)
        status = "أصف الصورة"
        val answer = answer(bytes)
        if (answer.isBlank()) {
            status = "لم يصل وصف"
            return ""
        }
        status = answer
        return answer
    }

    private suspend fun answer(bytes: ByteArray): String {
        var text = ""
        if (Local.enabled(this)) {
            if (Local.ready(this) && Translator.isReady(this)) {
                Trace.mark(this, "describe: local path")
                val english = withContext(Dispatchers.IO) { Local.describe(this@MainActivity, bytes) }
                Trace.mark(this, "local: model answered chars=" + english.length)
                if (english.isNotBlank()) {
                    val startedAt = System.currentTimeMillis()
                    Trace.mark(this, "translate: start chars=" + english.length)
                    val arabic = withContext(Dispatchers.IO) { Translator.translate(this@MainActivity, english) }
                    Trace.mark(
                        this@MainActivity,
                        "translate: done ms=" + (System.currentTimeMillis() - startedAt) +
                            " ok=" + !arabic.isNullOrBlank() + " chars=" + (arabic?.length ?: 0),
                    )
                    if (arabic.isNullOrBlank()) {
                        // Never speak the English: one honest Arabic sentence instead.
                        val why = Translator.lastError ?: ""
                        Trace.mark(this@MainActivity, "translate: failed " + why.take(80))
                        status = "لم أستطع ترجمة الوصف"
                        Speak.say(this@MainActivity, "عذراً، لم أستطع ترجمة الوصف إلى العربية. المترجم غير جاهز الآن.")
                        return ""
                    }
                    text = arabic
                }
            } else {
                Trace.mark(this@MainActivity, "describe: local on but files missing")
                Speak.say(this@MainActivity, "الوصف على الجهاز يحتاج تنزيل الملفات. افتح السجل وأعد التنزيل.")
                return ""
            }
        }
        if (text.isBlank()) {
            Trace.mark(this, "describe: worker path")
            text = withContext(Dispatchers.IO) { Net.describe(this@MainActivity, bytes) }
        }
        return text.trim()
    }

    /** Continuous description: a frame every few seconds, spoken only when it says something new. */
    private fun startLoop() {
        if (capture == null) {
            status = "افتح الكاميرا أولاً"
            Speak.say(this, "افتح الكاميرا أولاً")
            return
        }
        running = true
        lastSpoken = ""
        Speak.say(this, "بدأ الوصف المستمر")
        Trace.mark(this, "loop: start")
        loop = lifecycleScope.launch {
            while (isActive && running) {
                val startedAt = System.currentTimeMillis()
                val text = describeOnce()
                if (text.isNotBlank() && !same(text, lastSpoken)) {
                    lastSpoken = text
                    Speak.say(this@MainActivity, text)
                }
                val spent = System.currentTimeMillis() - startedAt
                Trace.mark(this@MainActivity, "loop: frame done in " + spent + "ms chars=" + text.length)
                delay(500L)
            }
        }
    }

    private fun stopLoop() {
        running = false
        loop?.cancel()
        loop = null
        Trace.mark(this, "loop: stop")
        Speak.say(this, "توقف الوصف المستمر")
        status = "توقف الوصف المستمر"
    }

    /** Cheap sameness check so a still scene is not described over and over. */
    private fun same(a: String, b: String): Boolean {
        if (b.isBlank()) return false
        val x = a.trim()
        val y = b.trim()
        if (x == y) return true
        val shorter = minOf(x.length, y.length)
        if (shorter < 12) return false
        var common = 0
        for (index in 0 until shorter) if (x[index] == y[index]) common++
        return common.toDouble() / shorter > 0.85
    }

    private suspend fun shoot(imageCapture: ImageCapture): File = withContext(Dispatchers.IO) {
        val file = File(cacheDir, "shot-" + System.currentTimeMillis() + ".jpg")
        val output = ImageCapture.OutputFileOptions.Builder(file).build()
        var failure: Throwable? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        imageCapture.takePicture(output, ContextCompat.getMainExecutor(this@MainActivity),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(results: ImageCapture.OutputFileResults) { latch.countDown() }
                override fun onError(exception: ImageCaptureException) { failure = exception; latch.countDown() }
            })
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        failure?.let { throw it }
        file
    }
}
