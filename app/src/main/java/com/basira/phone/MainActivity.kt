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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The whole app: one screen, two buttons. Nothing runs at startup except the trace line and the
 * camera preview. No model, no list, no check before a press.
 */
class MainActivity : ComponentActivity() {

    private var capture: ImageCapture? = null
    private var status by mutableStateOf("جاهز")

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
        // Read once, off the composition path: the first frame must not touch the model switch,
        // the model file, or anything else that could ever block.
        var localOn by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            Trace.mark(context, "first-frame")
            localOn = Local.enabled(context)
        }
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AndroidView(
                factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            Text(text = status, color = Color.White, fontSize = 22.sp)
            Button(
                onClick = {
                    Trace.mark(context, "press: open-camera")
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        openCamera()
                    } else {
                        permission.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.fillMaxWidth().height(88.dp),
            ) { Text("افتح الكاميرا", fontSize = 26.sp) }
            Button(
                onClick = {
                    Trace.mark(context, "press: describe")
                    describeNow()
                },
                modifier = Modifier.fillMaxWidth().height(88.dp),
            ) { Text("صف ما أمامي", fontSize = 26.sp) }
            Button(
                onClick = {
                    val on = !localOn
                    localOn = on
                    Trace.mark(context, "press: local-toggle " + on)
                    Local.setEnabled(context, on)
                    if (on) {
                        Speak.say(context, "الوصف على الجهاز صار مفتوحاً")
                        if (!Local.ready(context)) {
                            Speak.say(context, "أنزّل النموذج الآن")
                            lifecycleScope.launch {
                                val ok = withContext(Dispatchers.IO) { Local.ensure(context) }
                                Speak.say(context, if (ok) "النموذج جاهز" else "تعذّر تنزيل النموذج")
                            }
                        }
                    } else {
                        Speak.say(context, "الوصف على الجهاز صار مغلقاً")
                    }
                },
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) { Text(if (localOn) "الوصف على الجهاز: مفتوح" else "الوصف على الجهاز: مغلق", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.mark(context, "press: trace")
                    val tail = Trace.tail(context)
                    status = tail
                    Speak.say(context, "آخر الخطوات في السجل")
                },
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) { Text("السجل", fontSize = 20.sp) }
        }
    }

    private var previewView: PreviewView? = null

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
                val imageCapture = ImageCapture.Builder().build()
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

    private fun describeNow() {
        val imageCapture = capture ?: run {
            status = "افتح الكاميرا أولاً"
            Trace.mark(this, "describe: camera not open")
            Speak.say(this, "افتح الكاميرا أولاً")
            return
        }
        status = "ألتقط الصورة"
        lifecycleScope.launch {
            val file = runCatching { shoot(imageCapture) }.getOrElse { failure ->
                Trace.mark(this@MainActivity, "describe: capture failed " + failure.javaClass.simpleName)
                status = "تعذّر التصوير"
                Speak.say(this@MainActivity, "تعذّر التصوير")
                return@launch
            }
            Trace.mark(this@MainActivity, "describe: captured " + file.length() + " bytes")
            status = "أصف الصورة"
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            // Phase 2, behind the switch: the on-device model first when it is on and the file is
            // whole; the worker is the fallback, and a local failure says why in the trace.
            var answer = ""
            if (Local.enabled(this@MainActivity)) {
                if (Local.ready(this@MainActivity)) {
                    Trace.mark(this@MainActivity, "describe: local path")
                    answer = withContext(Dispatchers.IO) { Local.describe(this@MainActivity, bytes) }
                } else {
                    Trace.mark(this@MainActivity, "describe: local on but model missing")
                }
            }
            if (answer.isBlank()) {
                Trace.mark(this@MainActivity, "describe: worker path")
                answer = withContext(Dispatchers.IO) { Net.describe(this@MainActivity, bytes) }
            }
            file.delete()
            if (answer.isBlank()) {
                status = "لم يصل وصف"
                Speak.say(this@MainActivity, "لم يصل وصف. تحقّق من الاتصال.")
            } else {
                status = answer
                Speak.say(this@MainActivity, answer)
            }
        }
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
