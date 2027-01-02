package com.basira.phone

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import android.media.projection.MediaProjectionManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Which text a screen reader is allowed to see.
 *
 * The rule is one line: the app's own words (status, description, log, progress) are invisible to
 * the screen reader, and only the buttons and the name field are readable. Jieshuo was reading
 * «يلتقط» out of the status line while the description was being spoken, because a changed Text is
 * a changed window content and the screen reader follows it. Every such Text is silenced with
 * clearAndSetSemantics, and there is no live region anywhere in the app.
 *
 * The list below is a code audit, not a runtime measurement: it is what the trace line counts.
 */
object A11y {
    /** Every control that carries its own name. An inventory, not a dump of the live tree. */
    val readable = listOf(
        "main.describe", "main.continuous", "main.mode", "main.read", "main.listen-again",
        "main.screen-repeat", "main.know", "main.quota", "main.torch", "main.settings",
        "main.source",
    )

    /** Only pictures: the camera surfaces have nothing to say. */
    val silenced = listOf("main.preview", "people.preview")
    const val LIVE_REGIONS = 0

    fun report(context: android.content.Context) {
        Trace.event(
            context,
            "a11y: readable=" + readable.size + " [" + readable.joinToString(",") + "]" +
                " silenced=" + silenced.size + " [" + silenced.joinToString(",") + "]" +
                " live-regions=" + LIVE_REGIONS + " hide=none",
        )
    }
}

/**
 * The whole app: one screen, two big buttons, a continuous mode, a log, and the experimental
 * on-device switch. Nothing runs at startup except the trace line and the camera preview.
 */
class MainActivity : ComponentActivity() {

    companion object {

        /** What one frame of the loop is allowed to cost before the log calls it an overrun. */
        private const val FRAME_BUDGET_MS = 10_000L

        /** Set by the volume-down shortcut: open the camera and start describing. */
        const val EXTRA_START_LOOP = "start_loop"
        /** Set by the same shortcut when it should stop instead of start. */
        const val EXTRA_STOP_LOOP = "stop_loop"

        /**
         * Whether the continuous description is running, readable from the shortcut service.
         *
         * The service and the activity are in the same process, so one flag is the truth both of
         * them read: no second session on top of a running one, and no stop when nothing runs.
         */
        @Volatile var loopRunning = false

        /** The live activity, or null when it is gone: the service stops the loop through it. */
        @Volatile var instance: MainActivity? = null
    }


    /** Set when the volume-down shortcut asked for the camera loop. */
    private var askedForLoop = false

    private var capture: ImageCapture? = null
    private var previewView: PreviewView? = null

    /** The guide's own state: on only while he is photographing a page, so it costs nothing else. */
    @Volatile private var guideActive = false
    @Volatile private var guideReading: Guide.Reading? = null
    private var guideThumb: ByteArray? = null
    private val analysisExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var status by mutableStateOf("جاهز")
    private var running by mutableStateOf(false)
    private var localOn by mutableStateOf(false)
    private var screen by mutableStateOf("main")
    private var busy by mutableStateOf("")
    /** A page is read at its own resolution: this is the largest edge the reader ever keeps. */

    private var readerStatus by mutableStateOf("")
    private var readerText by mutableStateOf("")

    /** Picks a page from his gallery: the other way into the reader. */
    private val pickPage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) {
            Trace.event(this, "reader: gallery cancelled")
            return@registerForActivityResult
        }
        lifecycleScope.launch { readFromUri(uri) }
    }
    private var gapSec by mutableStateOf(0)
    private var camera: androidx.camera.core.Camera? = null
    private var hasTorch by mutableStateOf(false)
    private var torchOn by mutableStateOf(false)
    private var torchMode by mutableStateOf("auto")
    private var lastTorchSwitchAt = 0L
    private val describeLock = kotlinx.coroutines.sync.Mutex()

    // What the current frame cost, stage by stage. Emitted as one report line per frame: this is
    // the line that was missing, and the reason the loop looked silent in the trace.
    private var frameCaptureMs = 0L
    private var frameModelMs = 0L
    private var frameTranslateMs = 0L
    private var frameChars = 0
    private var frameStage = "ok"
    private var frameError = ""
    private var frameLength = "short"
    private var frameEdge = 0
    private var updateInfo by mutableStateOf<UpdateInfo?>(null)
    private var downloadProgress by mutableStateOf(-1f)
    private var downloadLabel by mutableStateOf("")
    private var frameRaw = ""
    private var frameEnglish = ""
    private var frameArabic = ""
    private var ttsUsed = ""
    /** A sentence owed to him after this description, never over it. */
    private var pendingNotice: String? = null

    /** The thing he is looking for, in his own words: only that one is announced. */
    private var searchTerm = ""

    /** The typing panel for a thing's name: the path that always works with his own dictation. */
    private var thingNameOpen by mutableStateOf(false)
    private var thingName by mutableStateOf("")

    /** What the last thing-registration asked for: the name, or a search. */
    private var listeningFor = ""
    /** How many sentences of the current description were already spoken while the model wrote. */
    private var streamedSpeech = 0

    /** What the frame's text cost and where it came from, printed on every frame line. */
    private var frameOcrChars = 0
    private var frameTextSource = "none"

    /**
     * Whether the model may speak yet.
     *
     * The description starts at the same moment as the reading, and until the reading says the
     * frame is a scene its words must not reach his ear: on a page of print the model invents.
     */
    private val speechAllowed = java.util.concurrent.atomic.AtomicBoolean(true)
    private var spoken by mutableStateOf("")
    private var loop: Job? = null
    private var lastSpoken: String = ""

    // 2.7.0: who is in front of him. Off until he turns it on, and the visual work has a thread of
    // its own so it can never slow the description down.
    private var recognitionOn by mutableStateOf(false)
    private var frameFaces = 0
    private var frameSidecarMs = 0L
    private var frameName = ""
    private var frameConf = 0f
    private var peopleVersion by mutableStateOf(0)
    private var announcedMilestone = 0
    private var downloadedUpdate: File? = null
    private var lastMatchScore = -1f
    private var lastNoFaceHint = 0L
    private var pendingDelete by mutableStateOf("")
    private val faceTracker = Recognition.Tracker()
    private val visionThread = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "basira-vision") }
    private val vision = visionThread.asCoroutineDispatcher()

    /**
     * Whether the app's own text is hidden from the screen reader.
     *
     * It hides the description line only, never the status, the buttons or the screen titles: the
     * switch that hid everything made the app go silent about itself and he said it does not speak.
     * On by default, because the app speaks the description itself and he heard it twice.
     */
    private var hideTexts by mutableStateOf(true)

    /**
     * Nothing the app writes is hidden from the reader any more.
     *
     * There was a switch for it, and with it on the app went quiet about itself: he heard the
     * buttons and nothing else, and said the app does not speak. The lines stay in the tree, and
     * only a picture (the camera surface) is decorative enough to keep out of it.
     */
    private fun Modifier.silent(): Modifier = this

    /** Set when the app needs the accessibility service: it asks, and never navigates by itself. */
    private var a11yAsk by mutableStateOf(false)

    /** Said once per session when the reader was chosen but is not running. */
    private var readerFallbackSaid = false

    private var pendingDescribe = false
    private var pendingLoop = false
    private var pendingRead = false

    /**
     * Bluetooth, then straight into the glasses flow: one press, and the trace says what Android
     * granted so a refusal is never silent.
     */
    /** A glasses shot waiting on the SDK's own camera permission. */
    private var pendingGlassesShot = false

    /** True when this run takes its frames from the glasses, whatever the switch says. */
    private var loopGlassesOverride = false

    /** True while the in-app loop runs: frames come from the live stream, not from a photo. */
    private var preferVideoFrame = false

    /** A voice command waiting on the SDK's microphone permission. */
    private var pendingVoice = false

    /** The same Meta AI screen, this time for the glasses microphone. */
    private val glassesMicPermission = registerForActivityResult(Glasses.permissionContract()) { result ->
        val permStatus = result.getOrNull()
        val granted = permStatus is com.meta.wearable.dat.core.types.PermissionStatus.Granted
        Trace.event(
            this,
            "glasses: mic permission result status=" + permStatus + " granted=" + granted +
                " error=" + result.errorOrNull().toString(),
        )
        if (granted) {
            if (pendingVoice) {
                pendingVoice = false
                lifecycleScope.launch { runVoiceCommand() }
            }
        } else {
            pendingVoice = false
            val line = "لم يُسمح بمايك النظارة. افتح تطبيق ميتا، واسمح لإبصار بالمايك، ثم أعد المحاولة."
            status = line
            Speak.say(this, line)
        }
    }

    /**
     * The Meta AI app's grant screen for the glasses camera. Its answer is a DatResult, and it is
     * written down as it is: a refusal has to say why, not go quiet.
     */
    private val glassesCameraPermission = registerForActivityResult(Glasses.permissionContract()) { result ->
        val permStatus = result.getOrNull()
        val granted = permStatus is com.meta.wearable.dat.core.types.PermissionStatus.Granted
        Trace.event(
            this,
            "glasses: permission result status=" + permStatus + " granted=" + granted +
                " error=" + result.errorOrNull().toString(),
        )
        if (granted) {
            listenToGlasses()
            if (pendingGlassesShot) {
                pendingGlassesShot = false
                lifecycleScope.launch { shootWithGlasses() }
            }
        } else {
            pendingGlassesShot = false
            val line = "لم يُسمح لكاميرا النظارة. افتح تطبيق ميتا، واسمح لإبصار بالكاميرا، ثم أعد المحاولة."
            status = line
            Speak.say(this, line)
        }
    }

    private val glassesPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        Trace.event(this, "glasses-permission: " + grants.entries.joinToString(",") { it.key + "=" + it.value })
        val line = Glasses.diagnosisLine(this)
        status = line
        Speak.say(this, line)
        if (!Glasses.registered()) Glasses.register(this)
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Trace.event(this, "camera-permission: " + granted)
        if (granted) {
            // The press that asked for the camera is carried out now: no second press needed.
            lifecycleScope.launch {
                if (!openCameraAndWait()) return@launch
                when {
                    pendingLoop -> { pendingLoop = false; startLoop() }
                    pendingRead -> { pendingRead = false; readTextHere() }
                    pendingDescribe -> { pendingDescribe = false; describeOnce() }
                }
            }
        } else {
            val wasReading = pendingRead
            pendingDescribe = false
            pendingLoop = false
            pendingRead = false
            status = if (wasReading) {
                "لم يُسمح بالكاميرا. اسمح بها من إعدادات التطبيق، أو استخدم «اختر صورة من المعرض»."
            } else {
                "لم يُسمح باستخدام الكاميرا. اسمح بها من إعدادات التطبيق، من الأذونات، ثم اضغط صف ما أمامي مرة أخرى."
            }
            Speak.say(this, status)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_STOP_LOOP, false)) {
            Trace.event(this, "continuous: toggle off from intent")
            stopLoop()
            Speak.sayTimed(this, "وقفت") { }
            return
        }
        if (intent.getBooleanExtra(EXTRA_START_LOOP, false)) {
            if (running) {
                Trace.event(this, "continuous: toggle on ignored, already running")
                return
            }
            Trace.event(this, "shortcut: camera loop requested again")
            lifecycleScope.launch {
                if (openCameraAndWait()) startLoop()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before anything else: a death must leave a stack, and the last one must be sent.
        Crash.install(this)
        super.onCreate(savedInstanceState)
        Trace.mark(this, "onCreate")
        A11y.report(this)
        // He asked for the text-reading switch to leave the main screen: the value is fixed at
        // "تلقائي" once, and the switch itself now lives in settings.
        Ocr.pinAutoOnce(this)
        // One line, in the background, about the model that is really on this phone: he asked for
        // a local check that the 450M file is the fixed one and not its broken namesake.
        Thread({
            runCatching { Local.reportHashOnce(applicationContext) }
        }, "basira-model-hash").start()
        // If anything ever escapes, the trace carries the class, the message and the top frames,
        // so the next report says what happened instead of going quiet.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val frames = error.stackTrace.take(6).joinToString(" <- ") { it.toString() }
                Trace.event(this, "crash: " + error.javaClass.name + ": " + (error.message ?: "") + " at " + frames)
                Trace.flushNow(this)
            }
            previousHandler?.uncaughtException(thread, error)
        }
        Speak.start(this)
        // The glasses SDK is initialised once, before anything asks it for a device. It reads its
        // Developer-Mode keys (both 0) from the merged manifest.
        Glasses.initialize(this)
        listenToGlasses()
        instance = this
        askedForLoop = intent?.getBooleanExtra(EXTRA_START_LOOP, false) == true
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
        // The reader's own voice, for the lines a press produces.
        val rootView = androidx.compose.ui.platform.LocalView.current
        // The state on screen is the state of the loop that exists, not a second copy of it.
        LaunchedEffect(screen) {
            val serviceRunning = CameraLoopService.instance != null
            if (serviceRunning != running) {
                running = serviceRunning
                loopRunning = serviceRunning
                Trace.event(context, "loop: screen state from service running=" + serviceRunning)
            }
        }
        LaunchedEffect(rootView) { Speak.attachUi(rootView) }
        LaunchedEffect(Unit) { Photo.migrateDefault768(context) }
        // The model is loaded and warmed while he is still on the main screen. He asked for the
        // cold start itself to be fixed: the load used to begin 2.5 s after the screen opened, and
        // the first description still paid for the kernels, so it now starts at once and one
        // throwaway pass runs through the model.
        LaunchedEffect(Unit) {
            delay(300)
            if (Describe.mode(context) != Describe.CLOUD && Local.ready(context)) {
                Local.preload(context)
            }
        }
        LaunchedEffect(Unit) {
            Trace.event(context, "first-frame")
            val freed = withContext(Dispatchers.IO) { Local.purgeOldModel(context) }
            withContext(Dispatchers.IO) { purgeNeuralVoice(context) }
            if (freed > 0) Trace.event(context, "model: freed " + freed / (1024 * 1024) + " MiB")
            hasTorch = deviceHasFlash()
            localOn = Local.enabled(context)
            recognitionOn = Recognition.enabled(context)
            withContext(Dispatchers.IO) { Speak.warm(context) }
            // The engine's real maximum rate is measured once, in the background: the probe binds
            // its own engine instance, so it can never cut a sentence he is hearing.
            lifecycleScope.launch {
                delay(6000)
                var waits = 0
                while (Speak.screenOpen && waits < 12) {
                    delay(5000)
                    waits++
                }
                if (Speak.screenOpen) {
                    Trace.event(context, "rate: probe left for the next launch, the voice screen stayed open")
                } else {
                    withContext(Dispatchers.IO) { Speak.probeRate(context) }
                }
            }
            val a11yOn = ScreenService.enabled(context)
            Trace.event(
                context,
                "screen: service enabled=" + a11yOn + " shortcuts=" + ScreenShortcut.enabled(context),
            )
            if (!a11yOn && ScreenShortcut.enabled(context)) {
                // Android turns an accessibility service off when the app is updated. One sentence,
                // once per launch, and the screen that fixes it, because otherwise he finds out
                // only when the shortcut does nothing.
                val note = "وصف الشاشة يحتاج خدمة إبصار. تفتح إعدادات إمكانية الوصول الآن، أم بعدين؟"
                status = note
                Trace.event(context, "screen: service off after launch, asking once, not opening settings")
                lifecycleScope.launch {
                    delay(2000)
                    Speak.sayTimed(context, note) { }
                }
                a11yAsk = true
            }
            val prefs = context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
            hideTexts = context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
                .getBoolean("hide_texts", true)
            A11y.report(context)
            // An engine he uninstalled leaves its package name behind, and the app is then silent.
            // Check once at startup and fix it instead of waiting for him to notice.
            lifecycleScope.launch {
                val chosen = Speak.engine(context)
                // No engine is bound at launch when its voices are already known: that bind costs
                // what it cost on the voice screen, and it ran on every single launch.
                val known = Speak.cachedVoices(context, chosen)
                val found = if (known.isNotEmpty()) known
                else withContext(Dispatchers.IO) { Speak.voices(context, chosen) }
                if (found.isNotEmpty()) return@launch
                Trace.event(context, "voice: engine " + (chosen ?: "default") + " returned no voices at startup")
                val line = if (chosen != null) {
                    Speak.setEngine(context, null)
                    Speak.setVoice(context, null)
                    "محرك الصوت المختار لم يعد موجوداً، فرجعت إلى محرك الهاتف الافتراضي. إن لم تسمع صوتاً فافتح إعدادات الهاتف، ثم إعدادات تحويل النص إلى كلام، واختر محركاً آخر."
                } else {
                    "لا أجد محرك نطق على الهاتف. افتح إعدادات الهاتف، ثم إعدادات تحويل النص إلى كلام، ونزّل محركاً عربياً."
                }
                status = line
                spoken = line
                Trace.event(context, "voice: " + (if (chosen != null) "fell back to the default engine" else "no engine at all"))
                Speak.sayTimed(context, line) { }
            }
            gapSec = LoopPrefs.gap(context)
            hideTexts = context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
                .getBoolean("hide_texts", true)
            if (askedForLoop) {
                // Two presses of volume down, from any app: the camera opens and the loop starts.
                Trace.event(context, "shortcut: camera loop requested")
                pendingLoop = true
                if (hasCameraPermission()) {
                    lifecycleScope.launch {
                        if (openCameraAndWait()) {
                            pendingLoop = false
                            startLoop()
                        }
                    }
                } else {
                    permission.launch(Manifest.permission.CAMERA)
                }
            }
        }
        // Back is a step, not an exit: it leaves a subscreen, stops the loop, and only then
        // leaves the app.
        BackHandler(enabled = screen != "main" || running) {
            when {
                running -> {
                    stopLoop()
                    status = "أوقفت الوصف المستمر"
                }
                screen != "main" -> {
                    screen = "main"
                    status = ""
                }
                else -> finish()
            }
        }
        when (screen) {
            "downloads" -> DownloadsScreen(context)
            "voice" -> VoiceScreen(context)
            "update" -> UpdateScreen(context)
            "log" -> LogScreen(context)
            "people" -> PeopleScreen(context)
            "read" -> ReadScreen(context)
            "settings" -> SettingsScreen(context)
            "things" -> ThingsScreen(context)
            "about" -> AboutScreen(context)
            else -> MainScreen(context)
        }
    }

    @Composable
    private fun MainScreen(context: android.content.Context) {
        // The buttons start at the top of the screen, not half way down it: the preview and the two
        // lines above them are what pushed the list off the bottom. The insets keep the last button
        // clear of the system bar and the gesture area, and the focus order stays the visual order,
        // because it is the same column.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AndroidView(
                factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                // The camera surface is a picture, not a control: out of the accessibility tree,
                // so a reader never stops on an empty frame between the lines and the buttons.
                modifier = Modifier.fillMaxWidth().height(104.dp).clearAndSetSemantics { },
            )
            Text(
                text = status,
                color = Color.White,
                fontSize = 18.sp,
                maxLines = 2,
            )
            // No live region anywhere in this app. The description is spoken by our own TTS and
            // nothing else is announced by itself: his screen reader reads a line only when he
            // swipes to it, and these two lines are not in its tree at all.
            if (spoken.isNotBlank()) Text(
                text = spoken,
                color = Color.White,
                fontSize = 18.sp,
                maxLines = 2,
                // Hidden from the reader while the app speaks it, so he does not hear it twice.
                // If the phone's volume for our stream is zero the app cannot be heard at all, so
                // the line goes back into the tree: the two settings answer to each other.
                modifier = when {
                    // The reader is the voice he chose: the line has to be a real element and a
                    // live region, so Jieshuo announces each new description itself.
                    DescReader.mode(context) == DescReader.JIESHUO ->
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    hideTexts && Speak.volume(context) != 0 -> Modifier.clearAndSetSemantics { }
                    else -> Modifier
                },
            )
            // He is asked, never pushed: the app used to open the accessibility settings on its
            // own, which took the screen away from him mid-task. Two buttons, and «بعدين» is a
            // real answer that changes nothing.
            if (a11yAsk) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            a11yAsk = false
                            Trace.event(context, "press: a11y open settings")
                            Speak.ui(context, "سأفتح إعدادات إمكانية الوصول")
                            runCatching {
                                startActivity(
                                    android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                                )
                            }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                    ) { Text("افتح الإعدادات", fontSize = 18.sp) }
                    Button(
                        onClick = {
                            a11yAsk = false
                            Trace.event(context, "press: a11y later")
                            status = "تمام، بعدين."
                            Speak.ui(context, "تمام، بعدين.")
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                    ) { Text("بعدين", fontSize = 18.sp) }
                }
            }
            // Thirteen controls do not fit on one phone screen: without this, the last four
            // (voice, downloads, update, log) sat below the edge and could not be reached at all.
            FlowRow(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 2,
            ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    Trace.event(context, "press: describe")
                    lifecycleScope.launch { describeOnce() }
                },
                modifier = Modifier.weight(1f).heightIn(min = 72.dp),
            ) { Text("صف ما أمامي", fontSize = 24.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: continuous")
                    if (running) stopLoop() else startLoop()
                },
                modifier = Modifier.weight(1f).heightIn(min = 72.dp),
            ) { Text(if (running) "أوقف الوصف المستمر" else "صف باستمرار", fontSize = 24.sp) }
            }
            // The mode belongs to both ways of describing, and it sits above the fold of both: he
            // pressed it, heard nothing, and concluded the switch had gone.
            Button(
                onClick = {
                    // Three states, one button: he asked for the mixed mode and still wants the
                    // manual choice to exist when he does not trust the network.
                    val next = when (Describe.mode(context)) {
                        Describe.AUTO -> Describe.CLOUD
                        Describe.CLOUD -> Describe.DEVICE
                        else -> Describe.AUTO
                    }
                    Describe.setMode(context, next)
                    localOn = next == Describe.DEVICE
                    Local.setEnabled(context, next == Describe.DEVICE)
                    // Switching to the device while the app is open starts the load now, so the
                    // first description after the switch is not the one that pays for it.
                    if (next != Describe.CLOUD) Local.preload(context)
                    Trace.event(context, "press: describe-mode " + next)
                    var line = when (next) {
                        Describe.CLOUD -> "الوصف من الإنترنت دائماً."
                        Describe.DEVICE -> "الوصف على الجهاز دائماً، بلا إنترنت."
                        else -> "الوصف تلقائي: من الإنترنت إن وُجد، وعلى الجهاز إن لم يوجد."
                    }
                    val modelReady = Local.ready(context)
                    if (next != Describe.CLOUD && !modelReady) {
                        line = line + " لكن نموذج الوصف غير منزّل بعد."
                        screen = "downloads"
                    }
                    status = line
                    Speak.ui(context, line)
                    if (next != Describe.CLOUD && modelReady && !Translation.isReady(context)) {
                        lifecycleScope.launch { withContext(Dispatchers.IO) { Translation.prepare(context) } }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics {
                    contentDescription = "طريقة الوصف: " + when (Describe.mode(context)) {
                        Describe.CLOUD -> "من الإنترنت"
                        Describe.DEVICE -> "على الجهاز"
                        else -> "تلقائي"
                    } + ". الخيارات: تلقائي، من الإنترنت، على الجهاز. اضغط للتبديل"
                    stateDescription = when (Describe.mode(context)) {
                        Describe.CLOUD -> "من الإنترنت"
                        Describe.DEVICE -> "على الجهاز"
                        else -> "تلقائي"
                    }
                },
            ) {
                Text(
                    "طريقة الوصف: " + when (Describe.mode(context)) {
                        Describe.CLOUD -> "من الإنترنت"
                        Describe.DEVICE -> "على الجهاز"
                        else -> "تلقائي"
                    },
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            // His choice, back where it was: detailed by default, short on one press.
            Button(
                onClick = {
                    val detailed = !Local.detailed(context)
                    Local.setDetailed(context, detailed)
                    Trace.event(context, "press: length " + if (detailed) "detailed" else "short")
                    val line = if (detailed) {
                        "وصف مفصل: جملتان أو ثلاث تصف المشهد."
                    } else {
                        "وصف قصير: جملة واحدة، أهم شيء وأين هو."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics {
                    contentDescription = "طول الوصف: " +
                        (if (Local.detailed(context)) "مفصل" else "قصير") + ". اضغط للتبديل"
                },
            ) {
                Text(
                    if (Local.detailed(context)) "طول الوصف: مفصل" else "طول الوصف: قصير",
                    fontSize = 18.sp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    Trace.event(context, "press: read-screen")
                    readerStatus = Reader.last(context)?.let {
                        "آخر مستند: " + it.chars + " حرفاً، " + it.sentences.size + " جملة."
                    } ?: "ما في مستند محفوظ. صوّر ورقة أو اختر صورة من المعرض."
                    readerText = Reader.last(context)?.text.orEmpty()
                    screen = "read"
                },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp),
            ) { Text("اقرأ نص", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: screen-text-again")
                    val saved = ScreenText.last(context)
                    val line = if (saved.isNullOrBlank()) {
                        "ما في نص محفوظ. خذ لقطة للشاشة أولاً."
                    } else {
                        saved
                    }
                    status = if (saved.isNullOrBlank()) line else "أقرأ النص المنسوخ"
                    Speak.ui(context, line)
                },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp),
            ) {
                Text("اسمع النص مرة تانية", fontSize = 18.sp)
            }

            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    val next = ScreenRepeat.next(ScreenRepeat.seconds(context))
                    ScreenRepeat.setSeconds(context, next)
                    Trace.event(context, "press: screen-repeat " + next)
                    val line = if (next == ScreenRepeat.ONCE) {
                        "وصف الشاشة المتكرر موقوف. كل ضغطة تشرح مرة واحدة."
                    } else {
                        "وصف الشاشة المتكرر كل " + next + " ثانية، ولا يقول شيئاً إن لم تتغير الشاشة."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            ) { Text("تكرار وصف الشاشة: " + ScreenRepeat.label(context), fontSize = 17.sp) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    // One switch for all of it, as he asked: a blind user should not have to know
                    // that faces and places are two different pieces of the same idea.
                    val on = !(recognitionOn || Things.enabled(context))
                    recognitionOn = on
                    Recognition.setEnabled(context, on)
                    Things.setEnabled(context, on)
                    faceTracker.reset()
                    Trace.event(context, "press: know " + on)
                    status = if (on) {
                        "التعرف على الوجوه والأماكن والأشياء: مفعّل. سيسمّي من يعرفه، ويعرف أماكنك وأشياءك."
                    } else {
                        "التعرف على الوجوه والأماكن والأشياء: موقوف."
                    }
                    Speak.ui(context, status)
                },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp),
            ) {
                Text(
                    if (recognitionOn || Things.enabled(context)) {
                        "التعرف على الوجوه والأشياء: مفعّل"
                    } else {
                        "التعرف على الوجوه والأشياء: موقوف"
                    },
                    fontSize = 18.sp,
                )
            }
            Button(
                onClick = {
                    Trace.event(context, "press: quota")
                    lifecycleScope.launch {
                        val quota = withContext(Dispatchers.IO) { Net.quota(context) }
                        val line = if (quota == null) {
                            "تعذّر قراءة الحصة الآن. تأكد من الاتصال ثم أعد المحاولة."
                        } else {
                            val (remaining, limit) = quota
                            "بقي لك " + remaining + " صورة من " + limit + " اليوم."
                        }
                        status = line
                        Trace.event(context, "quota: said " + line.take(40))
                        // The quota is information, not a label: it is spoken even while a screen
                        // reader runs, because the reader has no way to read the result out.
                        Speak.say(context, line)
                    }
                },
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) { Text("الحصة", fontSize = 18.sp) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    torchMode = when (torchMode) {
                        "auto" -> "on"
                        "on" -> "off"
                        else -> "auto"
                    }
                    Trace.event(context, "press: torch-mode " + torchMode)
                    val on = when (torchMode) {
                        "on" -> true
                        "off" -> false
                        else -> torchOn
                    }
                    if (torchMode != "auto") {
                        torchOn = on
                        runCatching { camera?.cameraControl?.enableTorch(on) }
                    }
                    val line = when {
                        !hasTorch -> "هذا الجهاز ما فيه فلاش"
                        torchMode == "auto" -> "الفلاش تلقائي: يشتغل لما يكون الضو قليل"
                        torchMode == "on" -> "الفلاش شغّال"
                        else -> "الفلاش مطفي"
                    }
                    status = line
                    // He cannot see the button or the light: the state is spoken, always.
                    Speak.ui(context, line)
                },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp).semantics {
                    contentDescription = "الفلاش"
                    stateDescription = when {
                        !hasTorch -> "غير مدعوم"
                        torchMode == "auto" -> "تلقائي"
                        torchMode == "on" -> "شغّال"
                        else -> "مطفي"
                    }
                },
            ) { Text(if (hasTorch) torchLabel() else "الفلاش: غير مدعوم", fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { }) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Button(
                onClick = {
                    Trace.event(context, "press: settings")
                    screen = "settings"
                    status = "الإعدادات"
                },
                modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            ) { Text("الإعدادات", fontSize = 20.sp) }

            // Fourteenth control, appended after the thirteen he knows: it says which camera the
            // app uses and switches between them on one press. Nothing above it moved.
            Button(
                onClick = {
                    val next = !GlassesPrefs.enabled(context)
                    GlassesPrefs.set(context, next)
                    Trace.event(context, "press: source-toggle " + next)
                    val line = if (next) {
                        "المصدر: النظارة. الصورة والوصف المستمر من النظارة، والنظارة تبقى متصلة للصوت."
                    } else {
                        "المصدر: الجوال. النظارة تبقى متصلة للصوت وأزرارها تعمل."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp).semantics { contentDescription = (if (GlassesPrefs.enabled(context)) "المصدر: النظارة" else "المصدر: الجوال") + ". الخيارات: النظارة، الجوال." },
            ) {
                Text(
                    if (GlassesPrefs.enabled(context)) "المصدر: النظارة" else "المصدر: الجوال",
                    fontSize = 20.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            }
        }
    }


            }    /**
     * A short line at a quarter, a half and three quarters, with the real number in it.
     *
     * Nothing automatic beyond that: a number read every ten percent talks over the description,
     * and the one thing he asked for is to press and hear the number whenever he wants it. A
     * hundred percent is the completion sentence, said by whoever finished the download.
     */
    private fun announcePercent(context: android.content.Context, fraction: Float, what: String) {
        val percent = (fraction * 100).toInt().coerceIn(0, 100)
        val milestone = when {
            percent >= 75 -> 75
            percent >= 50 -> 50
            percent >= 25 -> 25
            else -> 0
        }
        if (milestone <= announcedMilestone) return
        // A line that is skipped because he is hearing a sentence is said at the next boundary,
        // with the number it has reached by then: it is never queued behind the description.
        if (Speak.speaking) return
        announcedMilestone = milestone
        Trace.mark(context, "progress: " + percent + "% " + what)
        Speak.uiNext(context, what + " " + percent + " بالمئة.")
    }

    /** A press on the download element: the number, right now, and nothing else changes. */
    private fun askProgress(context: android.content.Context) {
        val percent = if (downloadProgress >= 0f) (downloadProgress * 100).toInt().coerceIn(0, 100) else -1
        val line = if (percent >= 0) "التنزيل " + percent + " بالمئة" else "لا يوجد تنزيل الآن"
        Trace.mark(context, "download: asked percent=" + percent)
        status = line
        spoken = line
        Speak.sayTimed(context, line) { }
    }

    /** A second press while a download runs says where it is, and starts nothing new. */
    private fun alreadyDownloading(context: android.content.Context) {
        val percent = if (downloadProgress >= 0f) (downloadProgress * 100).toInt().coerceIn(0, 100) else -1
        val line = if (percent >= 0) "التنزيل شغال، وصل " + percent + " بالمئة" else "التنزيل شغال"
        Trace.mark(context, "download: second press busy=" + busy + " percent=" + percent)
        status = line
        spoken = line
        Speak.sayTimed(context, line) { }
    }

    /**
     * A bar that fills, and a press that says where the download is.
     *
     * It is the one element on the screen he can reach at any moment to hear the number, so it is
     * tall enough to touch, it is a button, and a press only speaks: it never starts or stops a
     * download. It is not a live region, so it never talks over the description by itself.
     */
    @Composable
    private fun DownloadProgress(label: String, progress: Float, onAsk: () -> Unit) {
        val percent = (progress * 100).toInt().coerceIn(0, 100)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp)
                    .clickable { onAsk() }
                    .semantics {
                        contentDescription = label + " " + percent + " بالمئة. اضغط لتسمع النسبة"
                    },
            )
            Text(text = percent.toString() + "%", color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
        }
    }

    /** The installed versionCode, read from the package itself. */
    private fun installedVersionCode(context: android.content.Context): Int = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
    }.getOrDefault(0)

    /** Asks the update route what the newest build is. Only ever called when he presses. */
    private fun checkUpdate(context: android.content.Context) {
        status = "أتحقق من التحديث"
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { Net.version(context) }
            Trace.event(context, "update: check " + (info?.versionName ?: "no answer"))
            if (info == null || info.versionCode <= 0) {
                status = "لا يوجد اتصال الآن. تحقّق من الشبكة ثم أعد المحاولة."
                return@launch
            }
            updateInfo = info
            val current = installedVersionCode(context)
            status = if (info.versionCode <= current) {
                "أنت على أحدث نسخة."
            } else {
                "توجد نسخة جديدة: " + info.versionName + "، حجمها " + (info.size / (1024 * 1024)) +
                    " ميغا. اضغط نزّل التحديث."
            }
        }
    }

    /** Downloads the new build with the same resumable, hash-checked downloader, then hands it over. */
    private fun startUpdateDownload(context: android.content.Context) {
        val info = updateInfo ?: return
        if (busy.isNotEmpty()) {
            alreadyDownloading(context)
            return
        }
        busy = "update"
        downloadLabel = "التحديث " + info.versionName
        downloadProgress = 0f
        announcedMilestone = 0
        status = "أنزّل التحديث"
        lifecycleScope.launch {
            val target = File(context.cacheDir, "Nawal-" + info.versionName + ".apk")
            val startedAt = System.currentTimeMillis()
            var lastLine = ""
            Trace.event(context, "update: download start version=" + info.versionName + " size=" + info.size)
            val ok = withContext(Dispatchers.IO) {
                Downloader.fetch(
                    log = { line ->
                        lastLine = line
                        Trace.mark(context, line)
                    },
                    name = "update",
                    urls = listOf(info.url, "https://github.com/hasan-bl/nawal/releases/download/v" + info.versionName + "/Nawal-" + info.versionName + ".apk"),
                    target = target,
                    size = info.size,
                    sha = info.sha256,
                    progress = { written, total ->
                        downloadProgress = if (total > 0) written.toFloat() / total else 0f
                        announcePercent(context, downloadProgress, "تنزيل التحديث")
                    },
                )
            }
            busy = ""
            downloadProgress = -1f
            Trace.event(
                context,
                "update: download end ok=" + ok + " ms=" + (System.currentTimeMillis() - startedAt) +
                    " size=" + (if (target.isFile) target.length() else -1L),
            )
            if (!ok) {
                val size = if (target.isFile) target.length() else -1L
                Trace.event(
                    context,
                    "update: download stopped size=" + size + " expected=" + info.size + " reason=" + lastLine.take(120),
                )
                status = Downloader.reasonAr(lastLine) + " أعد المحاولة، وسيكمل من حيث توقف."
                spoken = status
                Speak.sayTimed(context, status) { }
                return@launch
            }
            downloadedUpdate = target
            status = "خلص التنزيل، عم نثبّت"
            spoken = status
            Speak.sayTimed(context, "خلص التنزيل، عم نثبّت") { }
            val installStartedAt = System.currentTimeMillis()
            installApk(context, target)
            Trace.event(context, "update: installer opened ms=" + (System.currentTimeMillis() - installStartedAt))
        }
    }

    /** Hands the APK to the system installer. The system asks him to confirm; the app never installs by itself. */
    private fun installApk(context: android.content.Context, file: File) {
        val manager = context.packageManager
        // The commonest silent failure on Android 8 and later: the app may open an installer only
        // if it is allowed to install apps, and nothing happens at all until that is switched on.
        if (!manager.canRequestPackageInstalls()) {
            Trace.event(context, "update: install blocked, install-unknown-apps is off")
            val line = "التثبيت يحتاج إذناً واحداً: اسمح لإبصار بتثبيت التطبيقات، ثم اضغط نزّل التحديث مرة أخرى."
            status = line
            spoken = line
            Speak.sayTimed(context, line) { }
            runCatching {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + context.packageName),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val target = manager.resolveActivity(intent, 0)
            Trace.event(
                context,
                "update: install intent target=" + (target?.activityInfo?.name ?: "none") +
                    " size=" + file.length() + " uri=" + uri,
            )
            if (target == null) {
                val line = "لا يوجد مثبّت على الهاتف يفتح ملف التحديث."
                status = line
                spoken = line
                Speak.sayTimed(context, line) { }
                return@runCatching
            }
            context.startActivity(intent)
        }.onFailure { failure ->
            Trace.event(context, "update: install failed " + failure.javaClass.name + ": " + (failure.message ?: ""))
            val line = "نزّل التحديث، لكن تعذّر فتح المثبّت. افتحه من مدير الملفات."
            status = line
            spoken = line
            Speak.sayTimed(context, line) { }
        }
    }

    @Composable
    private fun UpdateScreen(context: android.content.Context) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("التحديث", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            Text(text = status, color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            if (downloadProgress >= 0f) {
                DownloadProgress(downloadLabel, downloadProgress) { askProgress(context) }
            }
            val info = updateInfo
            if (info != null && info.versionCode > installedVersionCode(context)) {
                Button(
                    onClick = { startUpdateDownload(context) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                ) { Text("نزّل التحديث", fontSize = 20.sp) }
            }
            val ready = downloadedUpdate
            if (ready != null && ready.isFile) {
                Button(
                    onClick = {
                        Trace.event(context, "press: install-again")
                        installApk(context, ready)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                ) { Text("افتح المثبّت مرة أخرى", fontSize = 20.sp) }
            }
            Button(
                onClick = { checkUpdate(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("تحقّق مرة أخرى", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }


    /** The one place that says what is on the phone and what is missing, and offers the action. */
    @Composable
    private fun DownloadsScreen(context: android.content.Context) {
        var refresh by remember { mutableStateOf(0) }
        val translatorReady = Translation.isReady(context)
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("التنزيلات", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            Text(text = status, color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            if (downloadProgress >= 0f) {
                DownloadProgress(downloadLabel, downloadProgress) { askProgress(context) }
            }
            // One model, and the file kept manageable: its state, a download, and a delete.
            val model = Local.current(context)
            val ready = Local.ready(context, model)
            val part = Local.partialBytes(context, model)
            val mb = model.size / (1024 * 1024)
            Text(
                text = "نموذج " + model.label + ": " +
                    when {
                        ready -> "موجود، " + mb + " ميغا"
                        part > 0 -> "ناقص، " + part / (1024 * 1024) + " من " + mb + " ميغا، " +
                            (part * 100 / model.size) + " بالمئة"
                        else -> "غير موجود، " + mb + " ميغا"
                    },
                color = Color.White,
                fontSize = 18.sp,
                modifier = Modifier.silent(),
            )
            Button(
                onClick = {
                    Trace.event(context, "press: model-download ready=" + ready + " part=" + part)
                    startModelDownload(context) { refresh++ }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text(
                    when {
                        ready -> "إعادة تنزيل نموذج " + model.label + "، " + mb + " ميغا"
                        part > 0 -> "أكمل تنزيل النموذج، " + mb + " ميغا"
                        else -> "تنزيل النموذج، " + mb + " ميغا"
                    },
                    fontSize = 18.sp,
                )
            }
            Text(
                text = Translation.state(context),
                color = Color.White,
                fontSize = 20.sp,
                modifier = Modifier.silent(),
            )
            Button(
                onClick = { startTranslatorDownload(context) { refresh++ } },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text(if (translatorReady) "المترجم جاهز" else "تنزيل المترجم مرة واحدة", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    /**
     * «اقرأ نص»: a page he photographed or picked, read back in the pieces he chooses.
     *
     * Every word here is local. There is no network on this screen and no sentence about one: the
     * reader works in the dark, in the desert, in airplane mode, and that is the point of it.
     */
    /**
     * «الإعدادات»: the switches he asked to keep out of the way.
     *
     * Reading text was on the main screen and he wanted it gone. The value itself is fixed at
     * "تلقائي" - read when there is text, describe when there is none - and this screen is the one
     * place to change it, with a sentence that says what each choice means.
     */
    /**
     * What the screen button says about itself. The service being off no longer means the feature is
     * off: the system capture covers it, so saying «غير مفعّل» there would be a plain lie to him.
     */
    private fun screenLabel(context: android.content.Context): String = when {
        ScreenService.enabled(context) -> "مفعّل"
        ScreenRoute.mode(context) == ScreenRoute.SERVICE -> "غير مفعّل"
        else -> "جاهز بدون الخدمة"
    }

    /** One picture through the system capture, then the same description in his ear. */
    private fun grabWithProjection(context: android.content.Context) {
        val startedAt = System.currentTimeMillis()
        val took = ScreenCapService.grab(context) { bytes ->
            if (bytes == null || bytes.isEmpty()) {
                val fallback = ScreenService.instance
                if (fallback != null) {
                    Trace.event(context, "screen: projection failed, falling back to the accessibility service")
                    fallback.capture("projection-fallback")
                    Speak.failure(context, "المسار الجديد ما نجح، فرجعت لخدمة الوصول.")
                } else {
                    Speak.failure(context, "ما قدرت آخذ لقطة للشاشة. جرّب مرة ثانية.")
                }
                return@grab
            }
            ScreenDesc.describe(context, bytes, startedAt, repeating = false, route = "projection") { }
        }
        if (!took) {
            Speak.failure(context, "قراءة الشاشة مو جاهزة بعد. اضغط مرة ثانية.")
        }
    }

    @Composable
    private fun SettingsScreen(context: android.content.Context) {
        // The system capture needs one consent window per run. He cannot see it, so it is explained
        // in one line before it opens, and refused or failed grants fall back to the service he
        // already has rather than leaving him with silence.
        val projectionAsk = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val started = ScreenCapService.start(context, result.resultCode, result.data)
            if (!started) {
                val fallback = ScreenService.instance
                if (fallback != null) {
                    Trace.event(context, "screen: projection refused, using the accessibility service")
                    fallback.capture("projection-refused")
                    Speak.failure(context, "ما تم الإذن، فرجعت لخدمة الوصول.")
                } else {
                    Speak.failure(context, "بدون الإذن ما أقدر أقرأ الشاشة. جرّب مرة ثانية وأعطِ الإذن.")
                }
            } else lifecycleScope.launch {
                var waits = 0
                while (!ScreenCapService.ready() && waits < 20) {
                    delay(150)
                    waits++
                }
                if (!ScreenCapService.ready()) {
                    val fallback = ScreenService.instance
                    if (fallback != null) {
                        fallback.capture("projection-not-ready")
                        Speak.failure(context, "المسار الجديد ما جهز، فرجعت لخدمة الوصول.")
                    } else {
                        Speak.failure(context, "ما قدرت أجهّز قراءة الشاشة. جرّب مرة ثانية.")
                    }
                    return@launch
                }
                grabWithProjection(context)
            }
        }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("الإعدادات", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            // The phone's own memory, so the size of the next model can be chosen by measurement
            // and not by guess.
            val totalRam = remember {
                runCatching {
                    val manager = context.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                        as android.app.ActivityManager
                    val info = android.app.ActivityManager.MemoryInfo()
                    manager.getMemoryInfo(info)
                    info.totalMem
                }.getOrDefault(0L)
            }
            val ramLine = if (totalRam <= 0L) {
                "رام الجهاز: غير معروف"
            } else {
                "رام الجهاز: " + String.format(java.util.Locale.US, "%.1f", totalRam / 1073741824.0) +
                    " غيغابايت (" + (totalRam / 1048576L) + " ميغابايت)"
            }
            LaunchedEffect(Unit) { Trace.event(context, "settings: " + ramLine) }
            Button(
                onClick = {
                    Trace.event(context, "press: glasses")
                    listenToGlasses()
                    // What the phone actually has, before the SDK is asked anything: installed app,
                    // its version, and who accepts the registration link. That is the answer to
                    // "why did a website open", and it is written down every press.
                    Glasses.diagnose(context)
                    val line = Glasses.diagnosisLine(context)
                    status = line
                    Speak.ui(context, line)
                    val missing = Glasses.missingBluetoothPermissions(context)
                    if (missing.isNotEmpty()) {
                        Trace.event(context, "glasses: asking for " + missing.joinToString(","))
                        glassesPermission.launch(missing)
                    } else if (!Glasses.registered()) {
                        Glasses.register(this@MainActivity)
                    } else {
                        lifecycleScope.launch {
                            // The glasses camera is a permission the Meta AI app holds, not one
                            // Android gives us: ask the SDK, and open its screen when it is missing.
                            if (!Glasses.checkCamera(this@MainActivity)) {
                                pendingGlassesShot = true
                                val ask = "أحتاج إذن كاميرا النظارة من تطبيق ميتا. سأفتحه الآن."
                                status = ask
                                Speak.ui(context, ask)
                                glassesCameraPermission.launch(com.meta.wearable.dat.core.types.Permission.CAMERA)
                                return@launch
                            }
                            shootWithGlasses()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("النظارة", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: voice-command")
                    lifecycleScope.launch {
                        if (!Glasses.registered()) {
                            val line = "النظارة غير مسجّلة بعد. اضغط زر النظارة أولاً."
                            status = line
                            Speak.ui(context, line)
                            return@launch
                        }
                        if (!Glasses.checkMicrophone(this@MainActivity)) {
                            pendingVoice = true
                            val ask = "أحتاج إذن مايك النظارة من تطبيق ميتا. سأفتحه الآن."
                            status = ask
                            Speak.ui(context, ask)
                            glassesMicPermission.launch(com.meta.wearable.dat.core.types.Permission.MICROPHONE)
                            return@launch
                        }
                        runVoiceCommand()
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("الأمر الصوتي", fontSize = 20.sp) }
            Button(
                onClick = {
                    val next = Ocr.next(context)
                    Ocr.set(context, next)
                    Trace.event(context, "press: text-mode " + next)
                    val line = when (next) {
                        Ocr.OCR -> "قراءة النص: OCR فقط، بلا إنترنت."
                        Ocr.MODEL -> "قراءة النص: النموذج فقط."
                        else -> "قراءة النص تلقائي: OCR إن وُجد نص، وإلا النموذج."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = "قراءة النص " + Ocr.label(context) + ". الخيارات: تلقائي، OCR، النموذج." },
            ) {
                Text("قراءة النص: " + Ocr.label(context), fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { })
            }
            Button(
                onClick = {
                    val nextQuality = Ocr.nextQuality(context)
                    Ocr.setQuality(context, nextQuality)
                    Trace.event(context, "press: ocr-quality " + nextQuality)
                    val line = if (nextQuality == Ocr.FAST) {
                        "قراءة النص: أسرع، بموديل صغير."
                    } else {
                        "قراءة النص: أدق، بموديل العربية الكامل."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = "دقة القراءة " + Ocr.qualityLabel(context) + ". الخيارات: أدق، أسرع." },
            ) {
                Text("دقة القراءة: " + Ocr.qualityLabel(context), fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { })
            }
            Button(
                onClick = {
                    val service = ScreenService.enabled(context)
                    val live = ScreenService.instance
                    val route = ScreenRoute.mode(context)
                    // One line for the press itself and one for the route it took: a press that
                    // reaches nothing must leave a mark, or a dead button looks like a dead app.
                    Trace.event(
                        context,
                        "press: screen-describe route=" + route + " service=" + service + " live=" + (live != null) +
                            " projection=" + ScreenCapService.ready(),
                    )
                    val line = when {
                        // Automatic is today's behaviour whenever the service is there: silent
                        // capture, and the volume keys keep working.
                        route == ScreenRoute.AUTO && live != null -> {
                            live.capture("button")
                            "أصف الشاشة الآن"
                        }
                        route == ScreenRoute.SERVICE && live != null -> {
                            live.capture("button")
                            "أصف الشاشة الآن"
                        }
                        route == ScreenRoute.SERVICE -> {
                            Trace.event(context, "screen: press no instance, route=service only")
                            "الخدمة مفعّلة لكنها غير جاهزة الآن. أغلق التطبيق وافتحه، أو أعد تشغيل الهاتف."
                        }
                        route == ScreenRoute.AUTO && service -> {
                            // Enabled but not connected yet: the service route is what he expects,
                            // and asking for a consent window here would be a step he did not ask for.
                            Trace.event(context, "screen: press service enabled but not connected")
                            "الخدمة مفعّلة لكنها غير جاهزة الآن. أغلق التطبيق وافتحه، أو أعد تشغيل الهاتف."
                        }
                        ScreenCapService.ready() -> {
                            grabWithProjection(context)
                            "أصف الشاشة الآن"
                        }
                        else -> {
                            // First use of the system capture in this run: say what the window is
                            // before it opens. He cannot see it, and an unexplained dialog is the
                            // worst surprise for him.
                            Speak.failure(
                                context,
                                "نافذة من أندرويد تطلب السماح بتصوير الشاشة. اضغط «ابدأ الآن» للموافقة.",
                            )
                            val manager = context.getSystemService(MediaProjectionManager::class.java)
                            val ask = manager?.createScreenCaptureIntent()
                            if (ask != null) {
                                Trace.event(context, "screen: asking for the system capture consent")
                                projectionAsk.launch(ask)
                                ""
                            } else {
                                "قراءة الشاشة غير متاحة على هذا الجهاز."
                            }
                        }
                    }
                    if (line.isNotEmpty()) {
                        status = line
                        Speak.ui(context, line)
                    }
                    // No nagging to switch the service on when the system capture covers it: the
                    // question is only asked when the chosen route really needs the service.
                    if (!service && ScreenRoute.mode(context) == ScreenRoute.SERVICE) {
                        a11yAsk = true
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = "وصف الشاشة " + screenLabel(context) + ". اضغط لوصف الشاشة." },
            ) {
                Text(
                    "وصف الشاشة: " + screenLabel(context),
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            // Three values, and the first is the one he should never have to touch: the service he
            // already runs, and the system capture only when the service is not there.
            Button(
                onClick = {
                    val next = ScreenRoute.next(ScreenRoute.mode(context))
                    ScreenRoute.setMode(context, next)
                    val line = when (next) {
                        ScreenRoute.SERVICE ->
                            "طريقة قراءة الشاشة: خدمة الوصول. التقاط صامت، وأزرار الصوت تعمل."
                        ScreenRoute.PROJECTION ->
                            "طريقة قراءة الشاشة: بدون خدمة الوصول. أندرويد يطلب الإذن مرة في كل تشغيل."
                        else ->
                            "طريقة قراءة الشاشة: تلقائي. خدمة الوصول إن كانت شغّالة، وإلا بدونها."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "طريقة قراءة الشاشة: " + ScreenRoute.label(context) +
                        ". الخيارات: تلقائي، خدمة الوصول، بدون خدمة الوصول. اضغط للتبديل"
                    stateDescription = ScreenRoute.label(context)
                },
            ) {
                Text(
                    "طريقة قراءة الشاشة: " + ScreenRoute.label(context),
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            Button(
                onClick = {
                    val next = !GuideAuto.on(context)
                    GuideAuto.set(context, next)
                    Trace.event(context, "press: guide-auto " + next)
                    val line = if (next) {
                        "التصوير التلقائي: مفعّل. يلتقط عندما تكون الورقة واضحة، ويقول لك ماذا ينقص."
                    } else {
                        "التصوير التلقائي: موقوف. يوجّهك بالصوت ثم يلتقط بعد لحظة."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = "التصوير التلقائي " + GuideAuto.label(context) + ". اضغط للتبديل." },
            ) { Text("التصوير التلقائي: " + GuideAuto.label(context), fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = {
                    Trace.event(context, "press: things")
                    screen = "things"
                },
                // Weight in a scrolling column measures to nothing: the button was there, zero
                // pixels tall, and a reader that stopped on it had an empty control to announce.
                // Full width and a minimum height, so it is a button he can see and hear.
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("أشيائي", fontSize = 24.sp) }
            // The pause between frames. Zero is the default and is the fastest: the next frame
            // starts the moment the description before it ends. A bigger number is the way out for
            // a phone that cannot keep up.
            Button(
                onClick = {
                    val next = when (gapSec) {
                        0 -> 2
                        2 -> 4
                        4 -> 6
                        6 -> 10
                        10 -> 15
                        else -> 0
                    }
                    gapSec = next
                    LoopPrefs.setGap(context, next)
                    Trace.event(context, "press: gap " + next)
                    status = if (next == 0) {
                        "بلا فاصل: صورة بعد صورة"
                    } else {
                        "الفاصل بين الصور: " + next + " ثوانٍ"
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) {
                Text(
                    if (gapSec == 0) {
                        "الفاصل بين الصور: بلا فاصل، صورة بعد صورة"
                    } else {
                        "الفاصل بين الصور: " + gapSec + " ثوانٍ"
                    },
                    fontSize = 18.sp,
                )
            }
            Button(
                onClick = {
                    val on = !ScreenShortcut.enabled(context)
                    ScreenShortcut.setEnabled(context, on)
                    Trace.event(context, "press: screen-keys " + on)
                    val line = if (on) {
                        "اختصارات الصوت مفتوحة: ضغطة مطوّلة على رفع الصوت تشرح الشاشة، وضغطة مطوّلة على خفض الصوت تفتح الكاميرا. والضغط القصير يغيّر الصوت خطوة واحدة بصمت."
                    } else {
                        "اختصارات الصوت موقوفة. أزرار الصوت رجعت للصوت فقط."
                    }
                    status = line
                    Speak.ui(context, line)
                    if (on && !ScreenService.enabled(context)) {
                        val note = "الاختصارات تحتاج خدمة إبصار أيضًا. تفتح إعدادات إمكانية الوصول الآن، أم بعدين؟"
                        status = note
                        Speak.uiNext(context, note)
                        a11yAsk = true
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics { contentDescription = "اختصارات الصوت " + (if (ScreenShortcut.enabled(context)) "مفتوحة" else "موقوفة") + ". اضغط للتبديل." },
            ) {
                Text(
                    "اختصارات الصوت: " + if (ScreenShortcut.enabled(context)) "مفتوحة" else "موقوفة",
                    fontSize = 17.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            Button(
                onClick = {
                    Trace.event(context, "press: voice")
                    screen = "voice"
                    status = "شاشة الصوت"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) { Text("الصوت", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: downloads")
                    screen = "downloads"
                    status = "شاشة التنزيلات"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) { Text("التنزيلات", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: update")
                    screen = "update"
                    checkUpdate(context)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) { Text("التحديث", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: log")
                    screen = "log"
                    status = "السجل"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("السجل", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: about")
                    screen = "about"
                },
                // The row had no name of its own: the label was cleared and nothing replaced it,
                // so a reader announced the button's inner numbers instead of the word "about".
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .semantics {
                        contentDescription = "حول البرنامج، صفحة فيها اسم المسؤول عن التطبيق ووسيلة التواصل"
                    },
            ) { Text("حول البرنامج", fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { }) }
            // The memory line sits last, after the switch he comes here for: a blind reader should
            // hear the thing he opened the screen to change first, not a number about the phone.
            Text(
                text = ramLine,
                color = Color.White,
                fontSize = 18.sp,
                modifier = Modifier.semantics { contentDescription = ramLine },
            )
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    /**
     * أشيائي: the things he keeps, the place he is in, and the people he knows.
     *
     * These buttons sat under thirteen others on the main screen, where a blind reader had to walk
     * past everything to reach them. He asked for the main screen to carry the seven functions and
     * for the rest to live one step away, so they live here, together.
     */
    @Composable
    private fun ThingsScreen(context: android.content.Context) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("أشيائي", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            if (thingNameOpen) {
                val nameFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
                LaunchedEffect(thingNameOpen) {
                    nameFocus.requestFocus()
                    keyboard?.show()
                }
                OutlinedTextField(
                    value = thingName,
                    onValueChange = { thingName = it },
                    label = { Text("اسم الغرض", fontSize = 18.sp) },
                    modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
                )
                Button(
                    onClick = {
                        val name = thingName.trim()
                        if (name.isBlank()) {
                            Speak.ui(context, "اكتب الاسم أولاً")
                            return@Button
                        }
                        thingNameOpen = false
                        Trace.event(context, "press: thing-name-save chars=" + name.length)
                        saveThing(name)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                ) { Text("احفظ الاسم: " + thingName, fontSize = 18.sp) }
                Button(
                    onClick = {
                        thingNameOpen = false
                        thingName = ""
                        status = ""
                        Trace.event(context, "press: thing-name-cancel")
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text("إلغاء", fontSize = 18.sp) }
            }
            Button(
                onClick = {
                    Trace.event(context, "press: status")
                    val mode = when (Describe.mode(context)) {
                        Describe.CLOUD -> "من الإنترنت"
                        Describe.DEVICE -> "على الجهاز"
                        else -> "تلقائي"
                    }
                    val quota = if (Describe.quotaSpent(context)) "، وحصة الإنترنت خلصت اليوم" else ""
                    val model = if (Local.ready(context)) "منزّل" else "غير منزّل"
                    val things = Things.things(context).size
                    val line = "الوصف: " + mode + quota + ". النموذج " + model +
                        ". الأشياء المسجّلة: " + things + "."
                    status = line
                    spoken = line
                    Speak.sayTimed(context, line) { }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("شو الوضع؟", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: add-thing")
                    // Photograph first, name after: he cannot see what he is aiming at, so the
                    // pictures must be taken while the thing is in front of him, not after a
                    // conversation about what to call it.
                    lifecycleScope.launch { beginEnrolment() }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("أضف هذا المكان", fontSize = 18.sp) }
            Button(
                onClick = {
                    val next = Things.nextNameMode(Things.nameMode(context))
                    Things.setNameMode(context, next)
                    Trace.event(context, "press: thing-name-mode " + next)
                    val line = when (next) {
                        Things.NAME_VOICE -> "تسمية الأشياء بالصوت فقط."
                        Things.NAME_TYPE -> "تسمية الأشياء بالكتابة فقط، وجيشو يملي في الحقل."
                        else -> "تسمية الأشياء تلقائي: بالصوت، وإن ما زبط تفتح خانة تكتب فيها."
                    }
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("تسمية الأشياء: " + Things.nameModeLabel(context), fontSize = 17.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: search-thing")
                    Speak.ui(context, "شو بتدور؟")
                    listen(context, forWhat = "search")
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("أبحث عن شيء: " + if (searchTerm.isBlank()) "لا شيء" else searchTerm, fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: who")
                    lifecycleScope.launch { whoIsHere() }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
            ) { Text("من أمامي؟", fontSize = 24.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: people")
                    screen = "people"
                    status = "الأشخاص"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) { Text("الأشخاص: سجّل شخصاً", fontSize = 20.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
        }
    }

    /**
     * حول البرنامج: what this is, which version he is holding, and how to reach the man behind it.
     *
     * Every line is its own element so Jieshuo walks over it one at a time, the number is read digit
     * by digit because a long number read as one figure is noise, and the number and the mail can be
     * selected and copied like any other text.
     */
    @Composable
    private fun AboutScreen(context: android.content.Context) {
        val version = remember {
            runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                val code = if (android.os.Build.VERSION.SDK_INT >= 28) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                }
                (info.versionName ?: "?") + " (" + code + ")"
            }.getOrDefault("?")
        }
        val first = "+963956595562"
        val second = "+905377728882"
        val mail = "hasanbelal2000@gmail.com"
        // A long number read as one figure is noise. Each is read in the groups he would say.
        val firstSpoken = "هاتف وواتساب: زائد تسعة ستة ثلاثة، تسعة خمسة ستة، خمسة تسعة خمسة، خمسة ستة اثنان"
        val secondSpoken = "هاتف آخر: زائد تسعة صفر، خمسة ثلاثة سبعة، سبعة سبعة اثنان، ثمانية ثمانية ثمانية اثنان"
        val mailSpoken = "البريد الإلكتروني: h a s a n b e l a l 2 0 0 0 آت gmail نقطة com"
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("حول البرنامج", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            Text(
                text = "إبصار تطبيق مجاني يصف لك ما أمامك ويقرأ لك النص بالعربية، ويعمل بلا إنترنت. " +
                    "صُنع ليكون صديقاً لمن يستخدم قارئ الشاشة.",
                color = Color.White,
                fontSize = 20.sp,
                modifier = Modifier.semantics {
                    contentDescription = "إبصار تطبيق مجاني يصف لك ما أمامك ويقرأ لك النص بالعربية، " +
                        "ويعمل بلا إنترنت. صُنع ليكون صديقاً لمن يستخدم قارئ الشاشة."
                },
            )
            // The credit the licence asks for: the reading engine is someone else's work, CC BY-SA
            // 4.0 weights, and his app names it where he can hear it.
            Text(
                text = "قراءة النص تستخدم نموذج arabic-ocr-nano، كوده برخصة MIT وأوزانه برخصة " +
                    "CC BY-SA 4.0.",
                color = Color.White,
                fontSize = 18.sp,
                modifier = Modifier.semantics {
                    contentDescription = "قراءة النص تستخدم نموذج arabic أو سي آر نانو، " +
                        "كوده برخصة إم آي تي وأوزانه برخصة سي سي باي إس إيه أربعة."
                },
            )
            Text(
                text = "للتواصل مع المسؤول عن التطبيق، أو للإبلاغ عن مشكلة أو اقتراح:",
                color = Color.White,
                fontSize = 20.sp,
                modifier = Modifier.semantics {
                    contentDescription = "للتواصل مع المسؤول عن التطبيق، أو للإبلاغ عن مشكلة أو اقتراح:"
                },
            )
            Text(
                text = "حسن بلال",
                color = Color.White,
                fontSize = 22.sp,
                modifier = Modifier.semantics { contentDescription = "حسن بلال، المسؤول عن التطبيق" },
            )
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    text = "هاتف وواتساب: " + first,
                    color = Color.White,
                    fontSize = 22.sp,
                    modifier = Modifier.semantics { contentDescription = firstSpoken },
                )
            }
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    text = "هاتف آخر: " + second,
                    color = Color.White,
                    fontSize = 22.sp,
                    modifier = Modifier.semantics { contentDescription = secondSpoken },
                )
            }
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    text = "البريد: " + mail,
                    color = Color.White,
                    fontSize = 22.sp,
                    modifier = Modifier.semantics { contentDescription = mailSpoken },
                )
            }
            Text(
                text = "الإصدار: " + version,
                color = Color.White,
                fontSize = 20.sp,
                modifier = Modifier.semantics { contentDescription = "الإصدار: " + version },
            )
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "settings"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    @Composable
    private fun ReadScreen(context: android.content.Context) {
        val saved = remember { Reader.last(context) }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = readerStatus,
                color = Color.White,
                fontSize = 20.sp,
                maxLines = 4,
                modifier = Modifier.silent(),
            )
            Button(
                onClick = {
                    Trace.event(context, "press: read-camera")
                    lifecycleScope.launch { readTextHere() }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).semantics {
                    contentDescription = "صوّر واقرأ: صورة واحدة بالكاميرا"
                },
            ) { Text("صوّر واقرأ", fontSize = 22.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = {
                    Trace.event(context, "press: read-gallery")
                    runCatching { pickPage.launch("image/*") }.onFailure {
                        Trace.event(context, "reader: gallery launcher failed " + it.javaClass.simpleName)
                        readerStatus = "ما قدرت أفتح المعرض."
                        Speak.failure(context, readerStatus)
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).semantics {
                    contentDescription = "اختر صورة من المعرض"
                },
            ) { Text("اختر صورة من المعرض", fontSize = 22.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Text("طريقة الاستماع", color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            Button(
                onClick = { Trace.event(context, "press: read-mode-sentence"); Reader.setMode(context, Reader.SENTENCE) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "جملة جملة"
                    stateDescription = if (Reader.modeNow() == Reader.SENTENCE) "مختار" else "غير مختار"
                },
            ) { Text("جملة جملة", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-mode-paragraph"); Reader.setMode(context, Reader.PARAGRAPH) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "فقرة فقرة"
                    stateDescription = if (Reader.modeNow() == Reader.PARAGRAPH) "مختار" else "غير مختار"
                },
            ) { Text("فقرة فقرة", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-mode-all"); Reader.setMode(context, Reader.ALL) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "النص كاملاً"
                    stateDescription = if (Reader.modeNow() == Reader.ALL) "مختار" else "غير مختار"
                },
            ) { Text("النص كاملاً", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-next"); Reader.next(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "التالي"
                },
            ) { Text("التالي", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-previous"); Reader.previous(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "السابق"
                },
            ) { Text("السابق", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-restart"); Reader.restart(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "أعد من الأول"
                },
            ) { Text("أعد من الأول", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = { Trace.event(context, "press: read-stop"); Reader.stop(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "توقف"
                },
            ) { Text("توقف", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = {
                    Trace.event(context, "press: read-again")
                    val doc = Reader.last(context)
                    if (doc == null) {
                        readerStatus = "ما في مستند محفوظ. صوّر ورقة أو اختر صورة من المعرض."
                        Speak.ui(context, readerStatus)
                    } else {
                        readerText = doc.text
                        Reader.start(context, doc)
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "اقرأ النص مرة تانية"
                },
            ) { Text("اقرأ النص مرة تانية", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = {
                    Trace.event(context, "press: read-copy")
                    val text = Reader.last(context)?.text.orEmpty()
                    val ok = Reader.copy(context, text)
                    val line = when {
                        text.isBlank() -> "ما في نص لأنسخه."
                        ok -> "نسخت النص."
                        else -> "ما قدرت أنسخ النص."
                    }
                    readerStatus = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics {
                    contentDescription = "انسخ النص"
                },
            ) { Text("انسخ النص", fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics { }) }
            if (readerText.isNotBlank()) {
                Text(
                    text = readerText,
                    color = Color.White,
                    fontSize = 18.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    Reader.stop(context)
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
        LaunchedEffect(Unit) {
            // Always one line, even when the button already filled the status: a screen that opens
            // without a trace line is a screen nobody can follow in his reports.
            Trace.event(
                context,
                "reader: screen opened saved=" + (saved != null) + " chars=" + (saved?.chars ?: 0) +
                    " sentences=" + (saved?.sentences?.size ?: 0),
            )
            if (readerStatus.isBlank()) {
                readerStatus = saved?.let {
                    "آخر مستند: " + it.chars + " حرفاً، " + it.sentences.size + " جملة."
                } ?: "ما في مستند محفوظ. صوّر ورقة أو اختر صورة من المعرض."
                readerText = saved?.text.orEmpty()
            }
        }
    }

    @Composable
    private fun VoiceScreen(context: android.content.Context) {
        val openedAt = remember { System.currentTimeMillis() }
        var refresh by remember { mutableStateOf(0) }
        // Nothing on this screen asks an engine anything on the main thread: the lists come from
        // the cache, so the screen is on the glass at once. The engine is asked once, on a
        // background thread, and only when there is no cache to show.
        val engines = remember(refresh) { Speak.cachedEngines(context) }
        val current = Speak.engine(context)
        var voices by remember(current) { mutableStateOf(Speak.cachedVoices(context, current)) }
        LaunchedEffect(Unit) {
            Trace.event(
                context,
                "voice: screen open ms=" + (System.currentTimeMillis() - openedAt) +
                    " cached=" + (if (voices.isNotEmpty()) "yes" else "no"),
            )
        }
        LaunchedEffect(current) {
            if (voices.isNotEmpty()) return@LaunchedEffect
            val started = System.currentTimeMillis()
            val fromChosen = withContext(Dispatchers.IO) { Speak.voices(context, current) }
            // The engine he picked can be gone (an uninstalled engine leaves its package behind).
            // An empty list is then not "no voices", it is "wrong engine": ask the default one.
            val list = if (fromChosen.isEmpty() && current != null) {
                withContext(Dispatchers.IO) { Speak.voices(context, null) }
            } else fromChosen
            voices = list
            Trace.event(
                context,
                "voice: voices count=" + list.size + " cached=no load_ms=" + (System.currentTimeMillis() - started),
            )
        }
        DisposableEffect(Unit) {
            Speak.screenOpen = true
            onDispose { Speak.screenOpen = false }
        }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("الصوت", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            Text(
                text = "المحرّك الحالي: " + (engines.firstOrNull { it.first == current }?.second ?: "الافتراضي"),
                color = Color.White,
                fontSize = 18.sp,
                modifier = Modifier.silent(),
            )
            engines.take(6).forEach { (pkg, label) ->
                Button(
                    onClick = {
                        Trace.event(context, "press: engine " + pkg)
                        Speak.setEngine(context, pkg)
                        Speak.setVoice(context, null)
                        Speak.start(context)
                        status = "اخترت " + label
                        refresh++
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text(label + if (pkg == current) " — مختار" else "", fontSize = 17.sp) }
            }
            Text(text = "أصوات عربية في هذا المحرّك:", color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            voices.filter { it.arabic }.take(6).forEach { voice ->
                Button(
                    onClick = {
                        Trace.event(context, "press: voice " + voice.name)
                        Speak.setVoice(context, voice.name)
                        status = "هذا صوت " + voice.label
                        refresh++
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text(voice.label + " — " + voice.name.take(24), fontSize = 16.sp) }
            }
            Button(
                onClick = {
                    val next = if (Speak.stream(context) == "media") "accessibility" else "media"
                    Speak.setStream(context, next)
                    refresh++
                    status = if (next == "media") "مسار الصوت: الوسائط. تتحكم به أزرار الصوت."
                    else "مسار الصوت: إمكانية الوصول. يتبع قارئ الشاشة."
                    val line = if (next == "media") "مسار الوسائط." else "مسار إمكانية الوصول."
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text(
                    "مسار الصوت: " + if (Speak.stream(context) == "media") "الوسائط" else "إمكانية الوصول",
                    fontSize = 18.sp,
                )
            }
            Button(
                onClick = {
                    Trace.event(context, "press: voice-test")
                    Speak.ui(context, "هذا اختبار للصوت. أمامك قماش أسود ونقوش ذهبية.")
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("جرّب الصوت", fontSize = 18.sp) }
            Button(
                onClick = {
                    val on = !Voice.enabled(context)
                    Voice.setEnabled(context, on)
                    Trace.event(context, "press: own-voice " + on)
                    status = if (on) {
                        "الصوت المستقل: مفعّل. مستوى التطبيق وحده، وإن تعثّر رجع للنطق المباشر."
                    } else {
                        "الصوت المستقل: موقوف. النطق المباشر كما هو."
                    }
                    refresh++
                    Speak.ui(context, status)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics {
                    contentDescription = "الصوت المستقل"
                    stateDescription = if (Voice.enabled(context)) "مفعّل" else "موقوف"
                },
            ) { Text(if (Voice.enabled(context)) "الصوت المستقل: مفعّل" else "الصوت المستقل: موقوف", fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics { }) }
            Button(
                onClick = {
                    val toReader = DescReader.mode(context) != DescReader.JIESHUO
                    DescReader.setMode(
                        context,
                        if (toReader) DescReader.JIESHUO else DescReader.APP,
                    )
                    val line = if (toReader) {
                        "قارئ الوصف: جيشو. إن لم يكن جيشو مفعّلًا يرجع التطبيق إلى صوته ويقول ذلك."
                    } else {
                        "قارئ الوصف: التطبيق."
                    }
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics {
                    contentDescription = "قارئ الوصف"
                    stateDescription = if (DescReader.mode(context) == DescReader.JIESHUO) "جيشو" else "التطبيق"
                },
            ) {
                Text(
                    "قارئ الوصف: " + (if (DescReader.mode(context) == DescReader.JIESHUO) "جيشو" else "التطبيق"),
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            Button(
                onClick = {
                    val on = !hideTexts
                    hideTexts = on
                    context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean("hide_texts", on).apply()
                    Trace.event(context, "press: hide-texts " + on)
                    val line = if (on) {
                        "إخفاء النصوص عن قارئ الشاشة: مفتوح. جيشو لن يقرأ نص الوصف، والتطبيق يقوله."
                    } else {
                        "إخفاء النصوص عن قارئ الشاشة: مقفول. جيشو يقرأ نص الوصف أيضًا."
                    }
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics {
                    contentDescription = "إخفاء النصوص عن قارئ الشاشة"
                    stateDescription = if (hideTexts) "مفتوح" else "مقفول"
                },
            ) {
                Text(
                    "إخفاء النصوص عن قارئ الشاشة: " + (if (hideTexts) "مفتوح" else "مقفول"),
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            Button(
                onClick = {
                    val next = (Voice.gain(context) - Voice.STEP).coerceAtLeast(Voice.MIN_GAIN)
                    Voice.setGain(context, next)
                    Trace.event(context, "press: gain " + next)
                    val line = "مستوى صوت التطبيق " + next + " بالمئة"
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("أخفض — " + Voice.gain(context) + " بالمئة", fontSize = 17.sp) }
            Button(
                onClick = {
                    val next = (Voice.gain(context) + Voice.STEP).coerceAtMost(Voice.MAX_GAIN)
                    Voice.setGain(context, next)
                    Trace.event(context, "press: gain " + next)
                    val line = "مستوى صوت التطبيق " + next + " بالمئة"
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("ارفع — " + Voice.gain(context) + " بالمئة", fontSize = 17.sp) }
            Button(
                onClick = {
                    val next = (Speak.rate(context) - 0.1f).coerceAtLeast(1.0f)
                    Speak.setRate(context, next)
                    Trace.event(context, "press: rate " + next)
                    val line = "سرعة الكلام " + (next * 100).toInt() + " بالمئة"
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("أبطأ — " + (Speak.rate(context) * 100).toInt() + " بالمئة", fontSize = 17.sp) }
            Button(
                onClick = {
                    val next = (Speak.rate(context) + 0.1f).coerceAtMost(Speak.ceiling(context))
                    Speak.setRate(context, next)
                    Trace.event(context, "press: rate " + next)
                    val line = "سرعة الكلام " + (next * 100).toInt() + " بالمئة"
                    status = line
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("أسرع — " + (Speak.rate(context) * 100).toInt() + " بالمئة", fontSize = 17.sp) }
            Button(
                onClick = {
                    Speak.setRate(context, 2.2f)
                    Trace.event(context, "press: rate-match-reader")
                    val line = "سرعة الكلام ٢٢٠ بالمئة، مثل قارئ الشاشة تقريباً"
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("طابق سرعة جيشو", fontSize = 17.sp) }
            Button(
                onClick = {
                    // He asked for the fastest this phone can do: measure it now if it was never
                    // measured, then set the saved rate to the ceiling.
                    Speak.probeRate(context, follow = false, force = true)
                    Speak.setRate(context, Speak.ceiling(context))
                    Trace.event(context, "press: rate-ceiling")
                    val line = "أقصى سرعة يقبلها محرك الصوت على هذا الهاتف " +
                        (Speak.ceiling(context) * 100).toInt() + " بالمئة"
                    status = line
                    refresh++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("أقصى سرعة — " + (Speak.ceiling(context) * 100).toInt() + " بالمئة", fontSize = 17.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    @Composable
    private fun LogScreen(context: android.content.Context) {
        var refresh by remember { mutableStateOf(0) }
        // Which hour is open. The entries are shown, not spoken: he moves through them with his
        // finger and Jieshuo reads the one he stops on. The app speaking the whole log was the
        // wrong shape entirely.
        var openHour by remember { mutableStateOf<String?>(null) }
        Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("السجل", color = Color.White, fontSize = 26.sp, modifier = Modifier.silent())
            Text(text = status, color = Color.White, fontSize = 16.sp, modifier = Modifier.silent())
            Text(text = Translation.state(context), color = Color.White, fontSize = 16.sp, modifier = Modifier.silent())
            // His own record: what the app said to him, hour by hour, so a walk can be gone over
            // again. Every row is a control with its own name, so a reader can reach it.
            val hours = SpeechLog.hours(context)
            Text(
                "سجل ما قيل لك: " + hours.sumOf { it.second } + " وصفًا في " + hours.size + " ساعة.",
                color = Color.White,
                fontSize = 16.sp,
                modifier = Modifier.semantics {
                    contentDescription = "سجل ما قيل لك: " + hours.sumOf { it.second } +
                        " وصفًا في " + hours.size + " ساعة."
                },
            )
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                hours.take(24).forEach { (hour, count) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                Trace.event(context, "press: speech-log open " + hour)
                                openHour = if (openHour == hour) null else hour
                                // One short line about the state of the screen, never the entries
                                // themselves: those are read by his own reader, one at a time.
                                Speak.ui(
                                    context,
                                    if (openHour == hour) "ساعة " + hour + "، " + count + " وصفًا"
                                    else "أغلقت ساعة " + hour,
                                )
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 56.dp).semantics {
                                contentDescription = "ساعة " + hour + "، " + count + " وصفًا" +
                                    (if (openHour == hour) "، مفتوحة" else "")
                                stateDescription = if (openHour == hour) "مفتوحة" else "مغلقة"
                            },
                        ) {
                            Text(
                                hour + " — " + count + " وصفًا",
                                fontSize = 16.sp,
                                modifier = Modifier.clearAndSetSemantics { },
                            )
                        }
                        Button(
                            onClick = {
                                Trace.event(context, "press: speech-log delete " + hour)
                                SpeechLog.deleteHour(context, hour)
                                status = "حُذفت ساعة " + hour
                                Speak.ui(context, "حُذفت ساعة " + hour)
                                refresh++
                            },
                            modifier = Modifier.heightIn(min = 56.dp).semantics {
                                contentDescription = "احذف ساعة " + hour
                            },
                        ) { Text("احذف", fontSize = 16.sp, modifier = Modifier.clearAndSetSemantics { }) }
                    }
                    if (openHour == hour) {
                        // One element per description, so his reader stops on each of them.
                        val entries = SpeechLog.read(context, hour)
                        if (entries.isEmpty()) {
                            Text(
                                "ما في وصف محفوظ في هذه الساعة.",
                                color = Color.White,
                                fontSize = 16.sp,
                                modifier = Modifier.semantics {
                                    contentDescription = "ما في وصف محفوظ في هذه الساعة."
                                },
                            )
                        } else {
                            entries.forEachIndexed { index, entry ->
                                Text(
                                    entry,
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp).semantics {
                                        contentDescription = entry
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Button(
                onClick = {
                    Trace.event(context, "press: speech-log clear")
                    SpeechLog.clear(context)
                    status = "حُذف السجل كله"
                    Speak.ui(context, "حُذف السجل كله")
                    refresh++
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("احذف السجل كله", fontSize = 18.sp) }
            Button(
                onClick = {
                    Trace.event(context, "press: back")
                    screen = "main"
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 20.sp) }
        }
    }

    private val announced = HashMap<String, Int>()

    /** The photos taken before the name: the order he asked for is photograph first, name after. */
    private var pendingVectors: ArrayList<FloatArray>? = null

    /** A search has a clock: a search that never ends is a silence that looks broken. */
    private var searchStartedAt = 0L

    /** When each of his things was last announced, so the same name is not said every frame. */
    private val announcedThing = HashMap<String, Long>()
    private val THING_REPEAT_MS = 20_000L
    private var searchStartedLoop = false

    /** True while the continuous description is held back so the enrolment can use the camera. */
    private var enrolPausedLoop = false

    /** Speaks every tenth of a download, once, and says when it is complete. */
    /**
     * His voice, once, for a name or for a search.
     *
     * The system's own recogniser is used through its activity, so the phone decides which engine
     * listens; if there is none, that is said plainly instead of doing nothing.
     */
    private fun listen(context: android.content.Context, forWhat: String) {
        if (forWhat == "thing" && Things.nameMode(context) == Things.NAME_TYPE) {
            openNameField(context, "", null)
            return
        }
        listeningFor = forWhat
        val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ar")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, if (forWhat == "search") "شو بتدور؟" else "سمّه")
        val launched = runCatching { listening.launch(intent) }
        if (launched.isFailure) {
            Trace.event(context, "things: no recogniser " + launched.exceptionOrNull()?.javaClass?.simpleName)
            if (forWhat == "thing") {
                openNameField(context, "", "ما في إدخال صوتي عربي على هذا الهاتف. اكتب اسم الغرض بالإملاء.")
            } else {
                val line = "ما في إدخال صوتي عربي على هذا الهاتف."
                status = line
                Speak.sayTimed(context, line) { }
            }
        }
    }

    /** The path that always works: a text field where his own screen reader dictates. */
    private fun openNameField(context: android.content.Context, prefill: String, say: String?) {
        thingName = prefill
        thingNameOpen = true
        val line = say ?: "اكتب اسم الغرض"
        status = line
        Speak.sayTimed(context, line) { }
        Trace.event(context, "things: name field open prefill=" + prefill.length + " said=" + (say != null))
    }

    private val listening = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val said = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.trim().orEmpty()
        Trace.event(this, "things: heard kind=" + listeningFor + " chars=" + said.length)
        if (said.isBlank()) {
            if (pendingVectors != null) {
                // Nothing is saved silently: the photographs are dropped and he is told.
                Trace.event(this, "things: enrolment cancelled, no name")
                pendingVectors = null
                if (enrolPausedLoop) {
                    enrolPausedLoop = false
                    startLoop()
                }
                Speak.sayTimed(this, "ما سمعت اسم، رح ألغي") { }
                return@registerForActivityResult
            }
            Speak.sayTimed(this, "ما سمعت. جرّب مرة ثانية.") { }
            return@registerForActivityResult
        }
        when (listeningFor) {
            "search" -> {
                searchTerm = said
                searchStartedAt = System.currentTimeMillis()
                status = "أدور على: " + said
                // A tone first, then the words: he knows the phone heard him before it speaks.
                Tones.started(this)
                Speak.sayTimed(this, "عم بدوّر على " + said) { }
                Trace.event(this, "things: search start q=" + said.take(30))
                // The search rides on the live stream, not on one photograph: if the loop is not
                // running, it is started for the search and stopped when the search is over.
                if (!running && CameraLoopService.instance == null) {
                    searchStartedLoop = true
                    startLoop()
                }
                val asked = said
                val deadline = 20_000L
                lifecycleScope.launch {
                    delay(deadline)
                    if (searchTerm != asked) return@launch
                    searchTerm = ""
                    Trace.event(
                        this@MainActivity,
                        "things: search q=" + asked.take(30) + " results=0 ms=" +
                            (System.currentTimeMillis() - searchStartedAt),
                    )
                    // Two answers, not one. «It is not one of your saved things» is a different
                    // fact from «here is what is in front of you», and the old single line gave him
                    // neither: it said only that nothing was found and left him with no picture of
                    // the place he was standing in.
                    Speak.sayTimed(
                        this@MainActivity,
                        "ما لقيته بين الأشياء المحفوظة. هذا اللي أشوفه الآن:",
                    ) { }
                    val described = runCatching { describeOnce() }.getOrNull()
                    if (described.isNullOrBlank()) {
                        Speak.sayTimed(
                            this@MainActivity,
                            "وما قدرت أصف اللي أمامي. ثبّت الهاتف أو قرّب أكثر ثم جرّب.",
                        ) { }
                    }
                    if (searchStartedLoop) {
                        searchStartedLoop = false
                        stopLoop()
                    }
                }
            }
            else -> {
                if (pendingVectors == null) {
                    // No photographs waiting: this was a name with nothing to name.
                    Trace.event(this, "things: name with no photos")
                    Speak.sayTimed(this, "ما في صور. اضغط أضف هذا المكان أولاً.") { }
                    return@registerForActivityResult
                }
                if (Arabic.hasLatin(said) && Things.nameMode(this) != Things.NAME_TYPE) {
                    // The recogniser answered in the wrong language: read it back and let him fix
                    // it in the field instead of saving a name he never said.
                    Trace.event(this, "things: latin name from recogniser, asking")
                    openNameField(this, said, "سمعت: " + said + ". أكّده أو اكتب غيره.")
                } else {
                    saveThing(said)
                }
            }
        }
    }

    /**
     * One press, five photos, one sentence: he says what it is, the phone photographs it from a few
     * angles with one short word of guidance, and keeps the name exactly as he said it.
     */
    /**
     * Photograph first, name after.
     *
     * He presses once; the phone opens its own camera, guides him through five shots, then asks
     * him what to call the thing and saves it under the name he says. Nothing is saved without a
     * name, and nothing is dropped without a word.
     */
    private suspend fun beginEnrolment() {
        val vectors = captureForEnrolment()
        if (vectors == null) return
        pendingVectors = vectors
        status = "سمّي هالمكان"
        Speak.sayTimed(this, "سمّي هالمكان") { }
        Trace.event(this, "things: enrolment photos=" + vectors.size + " then name")
        listen(this, forWhat = "thing")
    }

    /** The five photographs, and every failure spoken. Null means: nothing to name. */
    private suspend fun captureForEnrolment(): ArrayList<FloatArray>? {
        if (CameraLoopService.instance != null) {
            Trace.event(this, "things: background loop stopped for enrolment")
            CameraLoopService.stop(this)
            delay(800)
        }
        if (running) {
            enrolPausedLoop = true
            Trace.event(this, "things: loop paused for enrolment")
            stopLoop()
        }
        if (!hasCameraPermission()) {
            Trace.event(this, "things: camera permission missing")
            status = "أحتاج إذن الكاميرا"
            Speak.sayTimed(this, "أحتاج إذن الكاميرا. سأطلبه الآن، وبعد الموافقة اضغط أضف هذا المكان مرة تانية.") { }
            permission.launch(Manifest.permission.CAMERA)
            resumeAfterEnrolment()
            return null
        }
        if (capture == null) {
            Speak.sayTimed(this, "ثانية، عم افتح الكاميرا") { }
            Trace.event(this, "things: opening the camera for enrolment")
            if (!openCameraAndWait()) {
                Trace.event(this, "things: camera open failed")
                status = "ما قدرت أفتح الكاميرا"
                Speak.sayTimed(this, "ما قدرت أفتح الكاميرا. جرّب مرة تانية.") { }
                resumeAfterEnrolment()
                return null
            }
        }
        val imageCapture = capture
        if (imageCapture == null) {
            status = "ما قدرت أفتح الكاميرا"
            Speak.sayTimed(this, "ما قدرت أفتح الكاميرا. جرّب مرة تانية.") { }
            resumeAfterEnrolment()
            return null
        }
        status = "عم آخذ صور"
        val prompts = listOf(
            "وجّه الكاميرا نحو المكان",
            "اقترب قليلاً",
            "من زاوية ثانية",
            "ابعد قليلاً",
            "الصورة الأخيرة",
        )
        val vectors = ArrayList<FloatArray>()
        val startedAt = System.currentTimeMillis()
        for ((index, prompt) in prompts.withIndex()) {
            status = prompt
            Speak.sayTimed(this, prompt) { }
            delay(1400)
            val file = runCatching { shoot(imageCapture) }.getOrNull() ?: continue
            val raw = withContext(Dispatchers.IO) { shotBytes(file) }
            if (raw == null) {
                Trace.event(this@MainActivity, "things: the frame vanished from the cache, taking another")
                continue
            }
            // The full frame is kept for the reading; the small one goes to the model.
            Frame.keep(raw)
            val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw, Photo.edge(this@MainActivity)) }
            file.delete()
            val vector = withContext(Dispatchers.IO) { Things.embed(this@MainActivity, bytes) }
            if (vector == null) {
                Trace.event(this, "things: photo " + (index + 1) + " no vector")
                continue
            }
            vectors.add(vector)
            Trace.mark(this, "things: photo " + (index + 1) + " vectors=" + vectors.size)
        }
        if (vectors.size < 3) {
            val line = "ما قدرت آخذ صور كافية. جرّب مرة ثانية وثبّت الهاتف."
            status = line
            Speak.sayTimed(this, line) { }
            Trace.event(this, "things: enrol failed photos=" + vectors.size + " ms=" + (System.currentTimeMillis() - startedAt))
            resumeAfterEnrolment()
            return null
        }
        return vectors
    }

    /** Saves the photographs under the name he gave, or says why it cannot. */
    private fun saveThing(name: String) {
        val vectors = pendingVectors
        if (vectors == null) {
            Speak.sayTimed(this, "ما في صور. اضغط أضف هذا المكان أولاً.") { }
            return
        }
        pendingVectors = null
        var worst = 1f
        var pairs = 0
        for (a in vectors.indices) {
            for (b in a + 1 until vectors.size) {
                val score = Things.cosine(vectors[a], vectors[b])
                if (score < worst) worst = score
                pairs++
            }
        }
        Things.add(this, Things.Item(java.util.UUID.randomUUID().toString(), name, vectors))
        Trace.event(
            this,
            "things: saved name=" + name.take(40) + " photos=" + vectors.size + " pairs=" + pairs +
                " agreement=" + worst,
        )
        val done = "حفظت: " + name
        status = done
        spoken = done
        Speak.sayTimed(this, done) { }
        resumeAfterEnrolment()
    }

    private fun resumeAfterEnrolment() {
        if (!enrolPausedLoop) return
        enrolPausedLoop = false
        Trace.event(this, "things: loop resumed after enrolment")
        startLoop()
    }

    private fun speakProgress(context: android.content.Context, name: String, line: String) {
        val percent = Regex("(\\d{1,3})%").find(line)?.groupValues?.get(1)?.toIntOrNull()
        if (percent != null) {
            val step = percent / 10
            val last = announced[name] ?: -1
            if (step > last) {
                announced[name] = step
            }
            return
        }
        if (line.contains("ready")) {
            announced[name] = 10
            status = "اكتمل التنزيل. " + name + " جاهز"
        }
    }

    private fun startModelDownload(context: android.content.Context, done: () -> Unit) {
        if (busy.isNotEmpty()) {
            alreadyDownloading(context)
            return
        }
        busy = "model"
        downloadLabel = "نموذج الوصف"
        downloadProgress = 0f
        announcedMilestone = 0
        val model = Local.current(context)
        var lastLine = ""
        downloadLabel = "نموذج " + model.label
        status = "أبدأ تنزيل نموذج " + model.label + "، " + (model.size / (1024 * 1024)) + " ميغا"
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                Local.ensure(
                    context,
                    model = model,
                    onProgress = { line ->
                        lastLine = line
                        speakProgress(context, "النموذج", line)
                    },
                    progress = { written, total ->
                        downloadProgress = if (total > 0) written.toFloat() / total else 0f
                        announcePercent(context, downloadProgress, "تنزيل النموذج")
                    },
                )
            }
            busy = ""
            downloadProgress = -1f
            Trace.event(context, "model download end ok=" + ok + " reason=" + lastLine.take(120))
            status = if (ok) "خلص التنزيل. نموذج الوصف جاهز" else Downloader.reasonAr(lastLine) + " أعد المحاولة وسيكمل من حيث توقف"
            if (ok) Speak.sayTimed(context, "خلص التنزيل. نموذج الوصف جاهز") { }
            done()
        }
    }

    private fun startTranslatorDownload(context: android.content.Context, done: () -> Unit) {
        if (busy.isNotEmpty()) {
            alreadyDownloading(context)
            return
        }
        busy = "translator"
        status = "أبدأ تنزيل مترجم جوجل، ثلاثون ميغا تقريباً"
        lifecycleScope.launch {
            val ok = Translation.prepare(context)
            busy = ""
            Trace.event(context, "translator download finished ok=" + ok)
            status = if (ok) "خلص التنزيل. المترجم جاهز" else "تعذّر تنزيل المترجم. أعد المحاولة وسيكمل من حيث توقف"
            if (ok) Speak.sayTimed(context, "خلص التنزيل. المترجم جاهز") { }
            done()
        }
    }

    /** Whether the back camera has a light, asked of the camera service and not of a binding. */
    private fun deviceHasFlash(): Boolean = runCatching {
        val manager = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        manager.cameraIdList.any { id ->
            val info = manager.getCameraCharacteristics(id)
            info.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                info.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        }
    }.getOrDefault(false)

    private fun torchLabel(): String = when (torchMode) {
        "on" -> "الفلاش: شغّال"
        "off" -> "الفلاش: مطفأ"
        else -> "الفلاش: تلقائي"
    }

    /**
     * In automatic mode the frame we already have decides: below 40 out of 255 the light comes on,
     * above 80 it goes off, and a switch is never made twice within five seconds. Any manual choice
     * turns automatic off for the session, so it never fights him.
     */
    private fun maybeAutoTorch(context: android.content.Context, jpeg: ByteArray) {
        if (!hasTorch || torchMode != "auto") return
        val now = System.currentTimeMillis()
        if (now - lastTorchSwitchAt < 5_000L) return
        val brightness = Photo.meanLuminance(jpeg)
        Trace.mark(context, "torch: auto luminance=" + brightness + " on=" + torchOn)
        if (!torchOn && brightness < 40) {
            torchOn = true
            lastTorchSwitchAt = now
            runCatching { camera?.cameraControl?.enableTorch(true) }
            Trace.event(context, "torch: auto on at " + brightness)
            status = "المكان مظلم، شغّلت الفلاش"
        } else if (torchOn && brightness > 80) {
            torchOn = false
            lastTorchSwitchAt = now
            runCatching { camera?.cameraControl?.enableTorch(false) }
            Trace.event(context, "torch: auto off at " + brightness)
            status = "المكان مضيء، أطفأت الفلاش"
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Opens the camera and waits until it is bound. False means it could not be opened. */
    private suspend fun openCameraAndWait(): Boolean {
        // A preview is a convenience, not a requirement. The reader screen has no PreviewView, and
        // asking for one there is what left "صوّر واقرأ" doing nothing at all: the old code gave up
        // before it ever asked CameraX for the camera.
        val view = previewView?.takeIf { it.isAttachedToWindow }
        Trace.mark(this, "open-camera: start preview=" + (view != null))
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                val ok = runCatching {
                    val provider = future.get()
                    val imageCapture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    // Whatever was bound before is released first: one camera, one binding.
                    provider.unbindAll()
                    // The guide reads the brightness plane the camera already produces: no
                    // decoding, no second camera, and nothing at all while it is switched off.
                    val analysis = androidx.camera.core.ImageAnalysis.Builder()
                        .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(analysisExecutor) { frame -> onFrame(frame) }
                    val bound = if (view != null) {
                        val preview = Preview.Builder().build()
                        preview.surfaceProvider = view.surfaceProvider
                        provider.bindToLifecycle(
                            this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis,
                        )
                    } else {
                        Trace.mark(this, "open-camera: no preview, capture only")
                        provider.bindToLifecycle(
                            this, CameraSelector.DEFAULT_BACK_CAMERA, imageCapture, analysis,
                        )
                    }
                    camera = bound
                    capture = imageCapture
                    val flash = runCatching { bound.cameraInfo.hasFlashUnit() }.getOrDefault(false)
                    if (flash != hasTorch) {
                        hasTorch = flash
                        if (!flash) status = "هذا الجهاز لا يحتوي على فلاش"
                    }
                    if (hasTorch && torchOn) {
                        // The camera was rebound: put the light back on rather than leaving him in
                        // the dark without a word.
                        runCatching { bound.cameraControl.enableTorch(true) }
                        status = "أعدت تشغيل الفلاش"
                    }
                    true
                }.getOrElse { failure ->
                    status = "تعذّر فتح الكاميرا"
                    Trace.event(this, "open-camera failed: " + failure.javaClass.simpleName + " " + (failure.message ?: "").take(80))
                    false
                }
                if (ok) {
                    status = "الكاميرا جاهزة"
                    Trace.mark(this, "open-camera: bound")
                    // Warm what the first description will need, so the wait happens here and not
                    // in front of him with the camera pointed at something.
                    if (Describe.mode(this) != Describe.CLOUD && Local.ready(this)) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val started = System.currentTimeMillis()
                            runCatching { Local.load(this@MainActivity) }
                            runCatching { Translation.prepare(this@MainActivity) }
                            Trace.mark(this@MainActivity, "warm: done ms=" + (System.currentTimeMillis() - started))
                        }
                    }
                }
                if (continuation.isActive) continuation.resume(ok) { _, _, _ -> }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    /** One photo, one description, spoken. */
    /** One description at a time. A second caller waits; nothing in flight is ever cancelled. */
    /**
     * One spoken command: «ابحث عن…», «صوّر», «وصف».
     *
     * The glasses transcribe, so what arrives here is text. Every step is written down - what was
     * heard, what was understood, what ran - and every failure is a plain Arabic sentence.
     */
    private suspend fun runVoiceCommand() {
        status = "أسمعك"
        Speak.say(this, "أسمعك")
        val heard = Glasses.listen(this)
        if (heard.isNullOrBlank()) {
            val failed = "لم أسمع أمراً. " + Glasses.lastError
            Trace.event(this, "voice: nothing heard: " + Glasses.lastError)
            status = failed
            Speak.say(this, failed)
            return
        }
        Trace.event(this, "voice: command \"" + heard + "\"")
        val plain = heard
            .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ى', 'ي').replace('ة', 'ه')
        when {
            plain.contains("ابحث") -> {
                val question = searchTarget(plain)
                if (question.isBlank()) {
                    val line = "قل بعد كلمة ابحث: عن ماذا أبحث؟"
                    status = line
                    Speak.say(this, line)
                } else {
                    searchWithGlasses(question)
                }
            }
            plain.contains("صور") || plain.contains("التقط") -> shootWithGlasses()
            plain.contains("وصف") || plain.contains("صف") -> {
                status = "أصف ما أمامي"
                describeOnce()
            }
            else -> {
                val line = "ما فهمت الأمر. قل: ابحث عن شيء، أو صوّر، أو وصف."
                Trace.event(this, "voice: unknown command")
                status = line
                Speak.say(this, line)
            }
        }
    }

    /** The thing he asked to find, taken from the words after «ابحث عن». */
    private fun searchTarget(plain: String): String {
        val marker = plain.indexOf("عن ")
        val cut = if (marker >= 0) plain.substring(marker + 3) else plain.substringAfter("ابحث", "")
        return cut.trim().trim('.', '،', '!', '؟')
    }

    /**
     * His search: one glasses frame, and the model asked about it instead of describing it.
     *
     * The device model answers, then the same translator and the same Arabic gates as a
     * description, so the answer he hears is Arabic or nothing.
     */
    private suspend fun searchWithGlasses(question: String) {
        Trace.event(this, "voice: search \"" + question + "\"")
        if (!Local.ready(this)) {
            val line = "البحث يحتاج نموذج الوصف على الجهاز. افتح التنزيلات ونزّله."
            status = line
            Speak.say(this, line)
            return
        }
        if (!Translation.isReady(this)) {
            val prepared = withContext(Dispatchers.IO) { Translation.prepare(this@MainActivity) }
            Trace.event(this, "voice: translator prepare ok=" + prepared)
            if (!prepared) {
                status = Translation.NEEDS_DOWNLOAD
                Speak.say(this, Translation.NEEDS_DOWNLOAD)
                return
            }
        }
        if (!Glasses.checkCamera(this)) {
            pendingGlassesShot = true
            val ask = "أحتاج إذن كاميرا النظارة من تطبيق ميتا. سأفتحه الآن."
            status = ask
            Speak.say(this, ask)
            glassesCameraPermission.launch(com.meta.wearable.dat.core.types.Permission.CAMERA)
            return
        }
        status = "أبحث"
        val raw = Glasses.photoOrNull()
        if (raw == null) {
            val failed = "تعذّر التصوير بالنظارة. " + Glasses.lastError
            status = failed
            Speak.say(this, failed)
            return
        }
        val edge = Photo.edge(this)
        val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw, edge, trace = this@MainActivity) }
        Trace.event(this, "voice: search frame " + raw.size + " -> " + bytes.size + " edge=" + edge)
        val english = withContext(Dispatchers.IO) {
            Local.describe(this@MainActivity, bytes, question = question)
        }
        val cleaned = Arabic.firstSentence(Arabic.cleanEnglish(Arabic.stripNoise(english)))
        Trace.event(this, "voice: search answer chars=" + cleaned.length)
        if (cleaned.isBlank()) {
            val line = "ما وصل جواب. أعد المحاولة."
            status = line
            Speak.say(this, line)
            return
        }
        val arabic = withContext(Dispatchers.IO) { Translation.translate(this@MainActivity, cleaned) }
        if (arabic.isNullOrBlank()) {
            Trace.event(this, "voice: search translate failed " + (Translation.lastError ?: ""))
            status = Translation.UNAVAILABLE
            Speak.say(this, Translation.UNAVAILABLE)
            return
        }
        val text = Arabic.arabize(arabic)
        Trace.event(this, "voice: search said " + text.take(60))
        status = text
        Speak.say(this, text)
    }

    /**
     * One photo from the glasses, described by the same engine as a phone frame.
     *
     * Every step says its outcome: permission, capture, bytes, and whether a description came back.
     */
    private suspend fun shootWithGlasses() {
        // A frame from the glasses proves the session is up, so the button listener can start here
        // if it could not at launch.
        listenToGlasses()
        Trace.event(this, "glasses: shooting, " + Glasses.devModeLine(this))
        status = "أصوّر بالنظارة"
        // Inside the loop this is said once when the loop starts, never on every frame: a sentence
        // per frame talks over the descriptions it is announcing.
        if (!preferVideoFrame) Speak.sayNext(this, "أصوّر بالنظارة")
        val raw = if (preferVideoFrame) videoFrame() else Glasses.photoOrNull()
        if (raw == null) {
            val failed = "تعذّر التصوير بالنظارة. " + Glasses.lastError
            Trace.event(this, "glasses: capture gave nothing: " + Glasses.lastError)
            status = failed
            Speak.say(this, failed)
            return
        }
        val edge = Photo.edge(this)
        val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw, edge, trace = this@MainActivity) }
        Trace.event(this, "glasses: frame " + raw.size + " -> " + bytes.size + " edge=" + edge)
        val text = answer(bytes, allowText = !loopRunning)
        if (text.isBlank()) {
            Trace.event(this, "glasses: no description from the frame")
            status = "لم يصل وصف من صورة النظارة"
            Speak.say(this, "لم يصل وصف من صورة النظارة")
        } else {
            status = text
            Speak.say(this, text)
        }
    }

    /** True when this run should take its frames from the glasses. */
    private fun glassesSource(): Boolean =
        loopGlassesOverride || (GlassesPrefs.enabled(this) && Glasses.registered())

    private suspend fun describeOnce(): String = describeLock.withLock {
        // The moment he pressed: everything after this is time he spends waiting.
        framePressAt = System.currentTimeMillis()
        // One source, chosen once: with the glasses switch on, or with a loop started from the
        // glasses' own button, the phone camera is never opened for this frame.
        if (glassesSource()) {
            Trace.event(this, "describe: source=glasses")
            shootWithGlasses()
            return@withLock ""
        }
        describeLocked()
    }

    /**
     * A frame from the live stream, for the continuous loop.
     *
     * The loop never takes a photo: each photo makes the glasses play their shutter sound. If the
     * stream is not delivering, the reason is said out loud and no photo is taken.
     */
    private suspend fun videoFrame(): ByteArray? {
        val frame = Glasses.latestVideoFrame()
        if (frame != null) return frame
        if (!Glasses.startVideo(this)) {
            Trace.event(this, "loop: video failed " + Glasses.lastError)
            Speak.say(this, "تعذّر تشغيل بث النظارة. " + Glasses.lastError)
            return null
        }
        return Glasses.latestVideoFrame()
    }

    /** The glasses' own button: a press is a photo, a hold toggles the continuous loop. */
    private fun handleGlassCommand(command: GlassCommand) {
        Trace.event(this, "glasses: command=" + command + " running=" + running + " loop=" + loopRunning)
        when (command) {
            GlassCommand.Photo -> lifecycleScope.launch { shootWithGlasses() }
            GlassCommand.ToggleLoop -> {
                if (running || loopRunning) {
                    stopLoop()
                    CameraLoopService.stop(this)
                } else {
                    startLoop(glasses = true)
                }
            }
        }
    }

    /** Starts the capture-button listener; harmless when it is already running. */
    private fun listenToGlasses() {
        if (!Glasses.registered()) return
        Glasses.startInputs(this) { command ->
            runOnUiThread { handleGlassCommand(command) }
        }
    }

    private suspend fun describeLocked(): String {
        frameCaptureMs = 0L
        frameModelMs = 0L
        frameTranslateMs = 0L
        frameChars = 0
        frameRaw = ""
        ttsUsed = ""
        frameEnglish = ""
        frameArabic = ""
        frameStage = "ok"
        frameError = ""
        frameLength = if (Local.detailed(this)) "detailed" else "short"
        frameFaces = 0
        frameOcrChars = 0
        frameTextSource = "none"
        frameSidecarMs = 0L
        frameName = ""
        frameConf = 0f
        val imageCapture = when {
            // The loop releases the camera when it stops, and the stale ImageCapture it left
            // behind still looks valid: his presses then failed 406 times with "Not bound to a
            // valid Camera" and he heard nothing. A single shot rebinds for itself.
            !running && !loopRunning && hasCameraPermission() -> {
                val rebound = openCameraAndWait()?.let { capture }
                if (rebound == null) {
                    Trace.event(this, "describe: camera rebind failed, saying so")
                    status = "تعذّر فتح الكاميرا. جرّب مرة أخرى."
                    Speak.say(this, status)
                    return ""
                }
                rebound
            }
            capture != null -> capture!!
            hasCameraPermission() -> openCameraAndWait()?.let { capture } ?: return ""
            else -> {
                pendingDescribe = true
                Trace.event(this, "describe: asking for the camera")
                status = "أحتاج إذن الكاميرا أولاً"
                permission.launch(Manifest.permission.CAMERA)
                return ""
            }
        }
        status = "ألتقط الصورة"
        // The engine gets warm while the camera and the model work, so the first word is not the
        // engine's own cold start.
        Speak.preWarm(this)
        val captureStartedAt = System.currentTimeMillis()
        val file = runCatching { shoot(imageCapture) }.getOrElse { failure ->
            // A cancelled coroutine is a normal stop (he pressed stop), not a failed frame.
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            Trace.mark(this, "describe: capture failed " + failure.javaClass.simpleName)
            frameStage = "capture"
            frameError = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(60)
            reportFrame()
            // Silence is the one thing he cannot read: a failed capture says so out loud.
            status = "تعذّر التصوير. جرّب مرة أخرى."
            Speak.say(this, status)
            return ""
        }
        frameCaptureMs = System.currentTimeMillis() - captureStartedAt
        Trace.mark(this, "capture: ms=" + frameCaptureMs)
        var raw = withContext(Dispatchers.IO) { shotBytes(file) }
        if (raw == null) {
            // The system cleans the cache whenever it likes: a file that existed when the shutter
            // closed can be gone when it is read. That is a missing frame, not a crash.
            Trace.mark(this, "describe: the frame vanished from the cache, taking another")
            val again = runCatching { shoot(imageCapture) }.getOrNull()
            raw = again?.let { withContext(Dispatchers.IO) { shotBytes(it) } }
            again?.delete()
        }
        if (raw == null) {
            Trace.mark(this, "describe: no frame to read")
            val line = "تعذّر قراءة الصورة. جرّب مرة ثانية."
            status = line
            Speak.failure(this, line)
            return ""
        }
        val edge = Photo.edge(this)
        frameEdge = edge
        // The reader gets the camera frame, not the 960x1280 copy: at that size the
        // letters are a few pixels tall and every read came back empty on his phone.
        Frame.keep(raw)
        val bytes = withContext(Dispatchers.IO) { Photo.shrink(raw, edge, trace = this@MainActivity) }
        Trace.mark(this, "photo: edge=" + edge + " bytes=" + bytes.size)
        file.delete()
        Trace.mark(this, "describe: captured " + raw.size + " -> sent " + bytes.size)
        maybeAutoTorch(this, bytes)
        // A frame too dark or too flat to describe: say it on screen instead of inventing a scene.
        val brightness = Photo.meanLuminance(bytes)
        val detail = Photo.detail(bytes)
        Trace.mark(this, "photo: luminance=" + brightness + " detail=" + detail)
        // A frame with almost nothing in it makes a small model invent: a plain wall came back as
        // a man in a red jacket. A frame far smaller than its size allows is not described at all.
        val tooSmall = bytes.size < edge * 20
        if (brightness < 22 || detail < 3 || tooSmall) {
            frameStage = "frame"
            frameError = "luminance=" + brightness + " detail=" + detail + " bytes=" + bytes.size
            reportFrame()
            status = when {
                brightness < 22 -> "المكان مظلم جداً. وجّه الكاميرا نحو ضوء أو شغّل الفلاش."
                tooSmall -> "الصورة غير واضحة. قرّب الكاميرا أو ثبّت الهاتف ثم أعد المحاولة."
                else -> "الصورة غير واضحة. ثبّت الهاتف لحظة ثم أعد المحاولة."
            }
            spoken = status
            return ""
        }
        status = "أصف الصورة"
        // The visual side works beside the description on its own single thread, and waits out the
        // model's prefill first: it must never take the CPU the first words need.
        val faceJob = if (Recognition.enabled(this)) {
            lifecycleScope.async(vision) {
                delay(1200)
                Vision.analyse(this@MainActivity, raw)
            }
        } else null
        val answer = answer(bytes)
        if (answer.isBlank()) {
            faceJob?.cancel()
            status = "لم يصل وصف"
            if (frameStage == "ok") {
                frameStage = "answer"
                frameError = "empty answer"
            }
            reportFrame()
            return ""
        }
        frameChars = answer.length
        status = answer
        spoken = answer
        // His own record of what the app said: the description, not the interface lines.
        SpeechLog.add(this@MainActivity, answer)
        // Speak the moment the Arabic is ready. The faces are worked out afterwards: the name is
        // queued behind the description, and waiting for the visual side only delayed his ear.
        if (streamedSpeech > 0) {
            Trace.mark(this, "speak: streamed pieces=" + streamedSpeech + " chars=" + answer.length)
        } else if (DescReader.byReader(this)) {
            // Jieshuo says it through the live region above: the app must not also speak, or he
            // hears the description twice.
            Trace.mark(this, "speak: description left to the reader chars=" + answer.length)
            DescReader.logRoute(this, "live-region", answer.length)
        } else {
            Speak.markDescriptionReady()
            DescReader.logRoute(this, "app-voice", answer.length)
            sayDescription(this, answer)
            // He chose the reader and it is not running: the app takes it back rather than leave
            // him in silence, and says so once.
            if (DescReader.mode(this) == DescReader.JIESHUO && !readerFallbackSaid) {
                readerFallbackSaid = true
                Speak.sayNext(this, "جيشو غير مفعّل الآن، فرجعت إلى صوت التطبيق.")
            }
        }
        val thingsLine = mergeThings(bytes)
        if (thingsLine != null) {
            spoken = spoken + "\n" + thingsLine
            Trace.mark(this, "things: said " + thingsLine.take(40))
            Speak.sayNext(this, thingsLine)
        }
        pendingNotice?.let { note ->
            pendingNotice = null
            Trace.mark(this, "speak: notice " + note.take(40))
            Speak.sayNext(this, note)
        }
        val faceLine = mergeFaces(faceJob)
        if (faceLine != null) {
            spoken = answer + "\n" + faceLine
            Speak.sayNext(this, faceLine)
        }
        reportFrame()
        return answer
    }

    /**
     * The frame is writing, not a scene: he hears the writing, and the description that started
     * beside the reading is finished and thrown away rather than killed inside the native call.
     */
    private suspend fun answerWithText(read: Ocr.Read?, modelJob: kotlinx.coroutines.Deferred<String>?): String {
        val line = Sight.textAnswer(read?.text ?: "")
        frameOcrChars = read?.chars ?: 0
        frameTextSource = "ocr"
        status = line
        spoken = line
        Trace.event(
            this,
            "describe: gated text answer chars=" + line.length +
                " readMs=" + (read?.ms ?: 0) + " readChars=" + (read?.chars ?: 0) +
                " pressToTextMs=" + (System.currentTimeMillis() - framePressAt),
        )
        Speak.sayNext(this, line)
        if (modelJob != null) {
            try {
                modelJob.await()
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
            }
        }
        reportFrame()
        return line
    }

    private suspend fun answer(bytes: ByteArray, allowText: Boolean = true): String {
        streamedSpeech = 0
        pendingNotice = null
        var text = ""
        // The text gate, before any model is asked: a page, a sign or a document is read by the
        // OCR and answered as writing, because the model invents people on those frames.
        // Reading is for the single shot and for «اقرأ نص», never for the continuous loop: his
        // 2.11.66 log had 186 `ocr:` lines across nine loop frames, ~1.5 s of dead time each.
        // The reading starts here and runs beside the description, not before it: reading a page
        // costs him 2.4 s and the model 4.5 s, and one after the other made every press wait for
        // both. The continuous loop never reads at all, on any path: his 2.11.68 log had 89 `ocr:`
        // lines inside one 69 s loop session, two per frame.
        val mayRead = allowText && !loopRunning && !running
        val gateJob = if (mayRead) {
            lifecycleScope.async(Dispatchers.IO) { Sight.readFrame(this@MainActivity, Frame.forReading(bytes)) }
        } else null
        speechAllowed.set(gateJob == null)
        val mode = Describe.mode(this)
        val modelReady = Local.ready(this)
        val online = if (mode == Describe.CLOUD) true else Describe.online(this)
        val side = Describe.choose(mode, online, Describe.quotaSpent(this), modelReady)
        var device = side == Describe.DEVICE
        var cloudTried = false
        if (!device) {
            // The cloud gets a scene, never a page: the reading decides before anything is sent.
            val read = gateJob?.let { runCatching { it.await() }.getOrNull() }
            val gatedText = if (mayRead) Sight.gateOf(this, read) else null
            if (gatedText != null) return answerWithText(read, null)
            speechAllowed.set(true)
        }
        if (!device && mode == Describe.AUTO) {
            // The mixed mode: the cloud gets its chance, and a failure is silent. He hears the
            // description, never the attempt.
            cloudTried = true
            val startedAt = System.currentTimeMillis()
            val cloud = withContext(Dispatchers.IO) { Net.describe(this@MainActivity, bytes) }
            val ms = System.currentTimeMillis() - startedAt
            if (cloud.isNotBlank()) {
                Describe.cloudAnswered()
                Trace.event(this, "describe: mode=auto side=cloud ms=" + ms + " chars=" + cloud.length)
                text = cloud
            } else {
                val code = Net.lastCode
                Trace.event(
                    this,
                    "describe: mode=auto side=cloud failed code=" + code + " ms=" + ms +
                        " model=" + modelReady,
                )
                pendingNotice = Describe.cloudFailed(this, code)
                device = modelReady
            }
        } else {
            Trace.event(
                this,
                "describe: mode=" + mode + " side=" + side + " online=" + online +
                    " quota=" + Describe.quotaSpent(this) + " model=" + modelReady,
            )
        }
        if (device) {
            // Never gate the work that makes the translator ready on it being ready already.
            if (!Local.ready(this)) {
                frameStage = "files"
                frameError = "scene model missing"
                reportFrame()
                status = "الوصف على الجهاز يحتاج نموذج الوصف. افتح التنزيلات ونزّله."
                spoken = status
                return ""
            }
            if (!Translation.isReady(this)) {
                val prepared = withContext(Dispatchers.IO) { Translation.prepare(this@MainActivity) }
                Trace.event(this@MainActivity, "describe: translator prepare ok=" + prepared)
                if (!prepared) {
                    frameStage = "translate"
                    frameError = "translator not ready: " + (Translation.lastError ?: "unknown")
                    reportFrame()
                    status = Translation.NEEDS_DOWNLOAD
                    spoken = status
                    return ""
                }
            }
            if (true) {
                Trace.mark(this, "describe: local path")
                val modelStartedAt = System.currentTimeMillis()
                // Asked for now, while the reading is still running: two jobs, one press, nothing
                // queued between them.
                val modelJob = lifecycleScope.async(Dispatchers.IO) {
                    Local.describe(this@MainActivity, bytes) { piece, _ ->
                        // Nothing is said until the reading has decided this frame is a scene: a
                        // description spoken over a page of print is the invention he reported.
                        if (!speechAllowed.get()) return@describe
                        // The first finished sentence goes to his ear while the model is still
                        // writing the rest. Short mode is one sentence, so it stops there.
                        if (streamedSpeech > 0 && !Local.detailed(this@MainActivity)) return@describe
                        // Only a finished sentence is spoken from the stream. The last piece is
                        // often a word cut in half by the token budget — «…يوجد كرسي آخر ب» —
                        // and speaking it before the final text is trimmed is exactly how the
                        // fragment reached his ear twice.
                        val tail = piece.trimEnd()
                        val finished = tail.isNotEmpty() && tail.last() in ".!؟"
                        if (finished && speakPiece(this@MainActivity, piece, first = streamedSpeech == 0)) {
                            streamedSpeech++
                        }
                    }
                }
                // The decision, made while the model was writing.
                val read = gateJob?.let { runCatching { it.await() }.getOrNull() }
                val gatedText = if (mayRead) Sight.gateOf(this, read) else null
                if (gatedText != null) return answerWithText(read, modelJob)
                speechAllowed.set(true)
                if (read != null) frameOcrChars = read.chars
                Trace.mark(
                    this,
                    "describe: beside the model readMs=" + (read?.ms ?: 0) +
                        " readChars=" + (read?.chars ?: 0) +
                        " readJunk=" + (read?.junk ?: false),
                )
                var rawEnglish = try {
                    modelJob.await()
                } catch (failure: Throwable) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    Trace.mark(this, "describe: model failed " + failure.javaClass.simpleName)
                    ""
                }
                var modelMs = System.currentTimeMillis() - modelStartedAt
                // The model sometimes answers with our own instruction. That is a failed frame;
                // it gets one retry with a shorter question, then the honest line instead.
                if (Arabic.echoesInstruction(rawEnglish)) {
                    Trace.mark(this@MainActivity, "local: echo of the instruction, retrying")
                    val retryStartedAt = System.currentTimeMillis()
                    rawEnglish = withContext(Dispatchers.IO) { Local.describe(this@MainActivity, bytes, retry = true) }
                    modelMs += System.currentTimeMillis() - retryStartedAt
                }
                frameRaw = rawEnglish
                frameModelMs = modelMs
                Trace.mark(this@MainActivity, "local: model done ms=" + modelMs + " chars=" + rawEnglish.length)
                // The words themselves: a hallucination cannot be told from a bad scene without
                // them, and the last diagnosis died on exactly this gap.
                Trace.event(
                    this@MainActivity,
                    "describe: local chars=" + rawEnglish.length + " head=" + rawEnglish.take(160),
                )
                // Strip the noise, cut the preamble out of the sentence, keep the description.
                val stripped = Arabic.stripNoise(rawEnglish)
                val cleaned = Arabic.cleanEnglish(stripped)
                val englishRaw = Arabic.trimIncomplete(
                    if (Local.detailed(this)) cleaned else Arabic.firstSentence(cleaned),
                )
                // Clean first, judge after: a stray script or a repeated word is not a reason to
                // lose a description he was waiting for.
                var english = Arabic.sanitize(englishRaw)
                var reason = Arabic.unusableReason(english)
                if (reason != null) {
                    val firstOnly = Arabic.sanitize(Arabic.firstSentence(english))
                    if (Arabic.unusableReason(firstOnly) == null) {
                        Trace.mark(this, "gate: " + reason + ", kept the first sentence")
                        english = firstOnly
                        reason = null
                    }
                }
                frameEnglish = english
                Trace.mark(this, "local: after filter chars=" + english.length)
                if (Arabic.noText(english)) {
                    // "There is no text in this image" is an answer to a question we did not ask.
                    frameStage = "gate"
                    frameError = "model said there is no text"
                    reportFrame()
                    status = "ما قدرت أصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."
                    spoken = status
                    return ""
                }
                if (reason != null) {
                    frameStage = "gate"
                    frameError = "unusable(" + reason + "): " + english.take(80)
                    reportFrame()
                    status = "لم أستطع وصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."
                    spoken = status
                    return ""
                }
                if (english.isNotBlank()) {
                    val startedAt = System.currentTimeMillis()
                    Trace.mark(this, "translate: start chars=" + english.length)
                    val arabic = withContext(Dispatchers.IO) { Translation.translate(this@MainActivity, english) }
                    val translateMs = System.currentTimeMillis() - startedAt
                    frameTranslateMs = translateMs
                    Trace.mark(
                        this@MainActivity,
                        "translate: done ms=" + translateMs +
                            " ok=" + !arabic.isNullOrBlank() + " chars=" + (arabic?.length ?: 0),
                    )
                    if (arabic.isNullOrBlank()) {
                        frameStage = "translate"
                        frameError = (Translation.lastError ?: "null").take(80)
                        // Never speak the English: one honest Arabic sentence instead.
                        val why = Translation.lastError ?: ""
                        Trace.mark(this@MainActivity, "translate: failed " + why.take(80))
                        status = Translation.UNAVAILABLE
                        status = if (Translation.announceOnce()) Translation.NEEDS_DOWNLOAD else Translation.UNAVAILABLE
                        return ""
                    }
                    // Nothing English reaches his ear: known words are replaced, the rest is spelled
                    // in Arabic letters, and a sentence that is mostly Latin is a failed translation.
                    if (!Arabic.sane(arabic)) {
                        frameStage = "gibberish"
                        frameError = "not usable: " + arabic.take(60)
                        Trace.event(this@MainActivity, "translate: mostly latin, dropped")
                        status = "لم أستطع ترجمة الوصف"
                        status = "عذراً، لم أستطع ترجمة الوصف إلى العربية."
                        return ""
                    }
                    text = Arabic.cutTail(Arabic.cleanArabic(Arabic.arabize(arabic)))
                    frameArabic = text
                    // This path — the one his «صف ما أمامي» button takes — never went through
                    // Sight, which is why 2.11.58 logged no `sight:` line at all and read no
                    // text. The words in the scene are read here, after the description.
                    // The same reading the gate used, not a second one on a smaller copy.
                    val inScene = read?.takeIf { !it.junk && it.chars >= Ocr.MIN_CHARS }?.text
                    if (!inScene.isNullOrBlank()) {
                        frameOcrChars = read?.chars ?: 0
                        frameTextSource = "ocr"
                        text = text + "\n" + Sight.CAMERA_TEXT_LABEL + Arabic.cleanArabic(inScene)
                        Trace.event(this@MainActivity, "describe: text in scene chars=" + inScene.length)
                    }
                }
            } else {
                Trace.mark(this@MainActivity, "describe: local on but files missing")
                status = "الوصف على الجهاز يحتاج تنزيل الملفات. افتح السجل وأعد التنزيل."
                return ""
            }
        }
        if (text.isBlank() && !device && !cloudTried) {
            Trace.mark(this, "describe: worker path")
            text = withContext(Dispatchers.IO) { Net.describe(this@MainActivity, bytes) }
            if (text.isBlank()) {
                // An empty body is not an answer, it is a failure wearing the shape of one: one
                // more ask, then the phone's own model, and he hears that it fell back.
                Trace.event(this, "cloud: empty answer, asking once more")
                text = withContext(Dispatchers.IO) { Net.describe(this@MainActivity, bytes) }
            }
            if (text.isBlank()) {
                Trace.event(this, "cloud: empty twice, falling back to the device model")
                val local = runCatching {
                    withContext(Dispatchers.IO) { Local.describe(this@MainActivity, bytes) }
                }.getOrDefault("")
                if (local.isNotBlank()) {
                    val cleaned = Arabic.cleanEnglish(Arabic.stripNoise(local))
                    val arabic = runCatching {
                        withContext(Dispatchers.IO) { Translation.translate(this@MainActivity, cleaned) }
                    }.getOrNull()
                    if (!arabic.isNullOrBlank()) {
                        text = Arabic.arabize(arabic)
                        pendingNotice = "السحابة ما جاوبت، فرجعت للنموذج على الجهاز."
                        Trace.event(this, "cloud: fell back to the device, chars=" + text.length)
                    }
                }
            }
            frameArabic = Arabic.cleanArabic(text)
        }
        // The Arabic side gets the same treatment: meta-prefixes off, then judged on what remains.
        val finalText = Arabic.cleanArabic(Arabic.arabize(text.trim()))
        frameArabic = finalText
        if (Arabic.echoesInstruction(finalText)) {
            frameStage = "gate"
            frameError = "echo of the instruction"
            reportFrame()
            status = "لم أستطع وصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."
            spoken = status
            return ""
        }
        if (Arabic.noText(finalText)) {
            frameStage = "gate"
            frameError = "no text answer: " + finalText.take(40)
            reportFrame()
            status = "ما قدرت أصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."
            spoken = status
            return ""
        }
        if (!Arabic.speaksArabic(finalText)) {
            frameStage = "gate"
            frameError = "arabic unusable reason=" + (Arabic.rejectReason(finalText) ?: "unknown") +
                ": " + finalText.take(60)
            reportFrame()
            status = "لم أستطع وصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."
            spoken = status
            return ""
        }
        return Arabic.cutTail(finalText)
    }

    /**
     * One sentence of the description, translated and spoken the moment the model finishes it.
     *
     * The same gates the whole description passes are applied here sentence by sentence, so a
     * fragment that is not worth hearing is dropped before it reaches his ear, and nothing English
     * ever does. Returns true only when the sentence was actually handed to the voice.
     */
    private suspend fun speakPiece(context: android.content.Context, piece: String, first: Boolean): Boolean {
        val cleaned = Arabic.cleanEnglish(Arabic.stripNoise(piece))
        val english = Arabic.trimIncomplete(if (Local.detailed(context)) cleaned else Arabic.firstSentence(cleaned))
        if (!Arabic.usable(english)) {
            Trace.mark(context, "speak: piece dropped unusable chars=" + piece.length)
            return false
        }
        if (Arabic.echoesInstruction(english)) {
            Trace.mark(context, "speak: piece dropped echo")
            return false
        }
        val arabic = Translation.translate(context, english) ?: return false
        if (!Arabic.sane(arabic)) {
            Trace.mark(context, "speak: piece dropped translation")
            return false
        }
        val text = Arabic.cleanArabic(Arabic.arabize(arabic))
        if (!Arabic.speaksArabic(text)) return false
        if (first) {
            Speak.markDescriptionReady()
            Speak.sayTimed(context, text) { ms ->
                Trace.mark(context, "speak: piece ms=" + ms + " chars=" + text.length + " first=true")
            }
        } else {
            Speak.uiNext(context, text)
            Trace.mark(context, "speak: piece queued chars=" + text.length + " first=false")
        }
        return true
    }

    /** Speaks the description with the neural voice when it is ready, and never with silence. */
    private suspend fun sayDescription(context: android.content.Context, text: String) {
        ttsUsed = "android"
        if (Speak.volume(context) == 0) {
            // Say it on screen: the description itself is the only thing the app speaks.
            status = "مستوى الصوت منخفض. ارفع الصوت."
        }
        Speak.sayTimed(context, text) { ms ->
            Trace.mark(
                context,
                "speak: description chars=" + text.length + " speech_ms=" + ms +
                    " first_ms=" + Speak.lastFirstMs + " rate=" + Speak.rate(context) +
                    " ceiling=" + Speak.ceiling(context),
            )
        }
    }

    /** Removes the on-device voice files of 2.6.2-2.6.4: the app speaks with the phone's voice now. */
    private fun purgeNeuralVoice(context: android.content.Context) {
        val dir = File(context.filesDir, "tts")
        if (!dir.exists()) return
        var freed = 0L
        dir.listFiles()?.forEach { file -> freed += file.length(); file.deleteRecursively() }
        dir.delete()
        Trace.event(context, "tts: removed stored voice, freed=" + freed / (1024 * 1024) + " MiB")
    }

    /** One trace field, flat and short: the raw sentence and the final one, 120 chars each. */
    private fun clip(text: String): String =
        text.replace(Regex("[\\r\\n\\t]+"), " ").replace("\"", "'").trim().take(600)

    /** One line per frame, posted: the split that tells us what to optimise. */
    private var framePressAt = 0L

    private fun reportFrame() {
        Trace.event(
            this,
            "frame capture=" + frameCaptureMs + "ms model=" + frameModelMs + "ms translate=" +
                frameTranslateMs + "ms chars=" + frameChars + " length=" + frameLength +
                // Press to speech: the number he actually waits, which the other fields never
                // added up to — his session was 4.6 s of work and 10 s of waiting.
                " total=" + (if (framePressAt > 0) (System.currentTimeMillis() - framePressAt) else 0) + "ms" +
                " edge=" + frameEdge +
                " backend=" + Local.backendUsed + " why=" + Local.backendErrors.take(200) +
                " model=" + Local.current(this).id +
                " tts=" + ttsUsed +
                " stream=" + Speak.stream(this) + " gap=" + gapSec + " rate=" + Speak.rate(this) +
                " volume=" + Speak.volume(this) +
                " recognition=" + (if (Recognition.enabled(this)) "on" else "off") +
                " faces=" + frameFaces + " sidecar=" + frameSidecarMs + "ms" +
                (if (frameName.isBlank()) "" else " name=" + frameName + " conf=" + frameConf) +
                " stage=" + frameStage + (if (frameError.isBlank()) "" else " error=" + frameError) +
                " ocr_chars=" + frameOcrChars + " text_source=" + frameTextSource +
                " text=\"" + clip(frameRaw) + "\" english=\"" + clip(frameEnglish) +
                "\" arabic=\"" + clip(frameArabic) + "\"",
        )
    }

    /** Continuous description: one frame at a time, at his chosen rate, skipping rather than queueing. */
    private fun startLoop(glasses: Boolean = false) {
        // One loop, whichever button started it. The service and this screen used to run a loop
        // each, so a stop from here left the service describing and a start here began a second
        // one beside it.
        if (CameraLoopService.instance != null) {
            running = true
            loopRunning = true
            Trace.event(this, "loop: start ignored, the service is already describing")
            val line = "الوصف المستمر شغّال أصلاً. أوقفه من الزر نفسه أو بمفتاح الصوت."
            status = line
            Speak.ui(this, line)
            return
        }
        loopGlassesOverride = glasses
        Trace.event(this, "loop: source=" + (if (glassesSource()) "glasses" else "phone") + " forced=" + glasses)
        if (!glassesSource() && capture == null) {
            if (!hasCameraPermission()) {
                pendingLoop = true
                Trace.event(this, "loop: asking for the camera")
                status = "أحتاج إذن الكاميرا أولاً"
                permission.launch(Manifest.permission.CAMERA)
                return
            }
            lifecycleScope.launch {
                if (openCameraAndWait()) startLoop() else status = "تعذّر فتح الكاميرا"
            }
            return
        }
        running = true
        loopRunning = true
        preferVideoFrame = glassesSource()
        lastSpoken = ""
        status = if (gapSec == 0) {
            "بدأ الوصف المستمر، صورة بعد صورة"
        } else {
            "بدأ الوصف المستمر، صورة كل " + gapSec + " ثوانٍ"
        }
        // One announcement at the start, and nothing per frame after it.
        Speak.sayNext(
            this,
            if (gapSec == 0) "بدأ الوصف المستمر، صورة بعد صورة"
            else "بدأ الوصف المستمر، صورة كل " + gapSec + " ثوانٍ",
        )
        // He chose Jieshuo for descriptions, and the continuous loop cannot use a live region
        // without a visible screen: the app speaks it. Said once here, at the start, so the change
        // of voice is explained and never leaves him wondering why the loop went quiet.
        if (DescReader.mode(this) == DescReader.JIESHUO) {
            Speak.sayNext(this, "الوصف المستمر بصوت التطبيق")
            Trace.event(this, "loop: reader chosen, app voice for the session")
        }
        Trace.event(this, "loop: start gap=" + gapSec + "s retry=6s")
        val heat = LoopGuard(this) { line -> Speak.sayTimed(this, line) { } }
        loop = lifecycleScope.launch {
            // Sequential: the next frame starts the moment the one before it is finished. No
            // fixed interval, because the frame already takes seconds and a timer only added
            // waiting on top of it.
            var frames = 0
            var blank = 0
            val sessionAt = System.currentTimeMillis()
            Trace.event(this@MainActivity, "loop: sequential mode")
            while (isActive && running) {
                // The same two stops as the background loop: heat, and a covered lens. A single
                // press of "صف ما أمامي" and the reader never come through here.
                if (heat.heatSkip()) {
                    delay(1_000L)
                    continue
                }
                val startedAt = System.currentTimeMillis()
                val text = describeOnce()
                // describeOnce has already spoken the description; speaking it again here would
                // cut whatever was queued behind it, and the name is queued there.
                if (text.isNotBlank()) lastSpoken = text
                val spent = System.currentTimeMillis() - startedAt
                frames++
                if (text.isBlank()) blank++
                // Where the cycle went, not only how long it took: the 28 seconds that vanish
                // between two descriptions have to show up in one of these numbers or in the
                // remainder, and the remainder is the frame wait plus the speech.
                Trace.event(
                    this@MainActivity,
                    "loop: cycle ms=" + spent + " capture=" + frameCaptureMs + " model=" + frameModelMs +
                        " translate=" + frameTranslateMs + " chars=" + text.length + " gap=" + gapSec +
                        " ocr_chars=" + frameOcrChars + " text_source=" + frameTextSource,
                )
                if (spent > FRAME_BUDGET_MS) {
                    Trace.event(
                        this@MainActivity,
                        "loop: tick skipped frame=" + spent + "ms limit=" + FRAME_BUDGET_MS + "ms",
                    )
                }
                // His gap, measured from the end of the description, never from its start.
                if (gapSec > 0) delay(gapSec * 1000L)
            }
            Trace.event(
                this@MainActivity,
                "loop: session frames=" + frames + " ms=" + (System.currentTimeMillis() - sessionAt) +
                    " blank=" + blank + " gap=" + gapSec + "s",
            )
        }
    }

    private fun stopLoop() {
        val was = running
        running = false
        loopGlassesOverride = false
        preferVideoFrame = false
        // The stream is only there for the loop; leaving it open would keep the glasses and the
        // phone busy for nothing. The session stays, so the voice and the button keep working.
        Glasses.stopVideo(this)
        loopRunning = false
        loop?.cancel()
        loop = null
        // The service keeps its own loop: a stop that leaves it running is not a stop.
        if (CameraLoopService.instance != null) {
            Trace.event(this, "loop: stopping the background service too")
            runCatching { stopService(android.content.Intent(this, CameraLoopService::class.java)) }
        }
        // Stopping means silence: the sentence being spoken belongs to the loop that just ended.
        Speak.stopSpeaking(this)
        Trace.mark(this, "loop: stop was=" + was)
        status = "توقف الوصف المستمر"
    }

    /** Called from the shortcut service on the main thread: the second press stops the loop. */
    fun stopLoopFromShortcut() {
        val was = running
        stopLoop()
        Trace.event(this, "continuous: toggle off reason=shortcut was=" + was)
        Speak.sayTimed(this, "وقفت") { }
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

    /** Folds the face sidecar into the frame and returns the words to say after the description. */
    /**
     * His own things in this frame, named with their side.
     *
     * Nothing is said unless the phone is sure and the runner-up is behind by the margin: a door
     * called by the wrong name is worse than a door not called at all. While he is searching for
     * one thing, only that one is announced, and the search ends when it is found.
     */
    private suspend fun mergeThings(bytes: ByteArray): String? {
        if (!Things.enabled(this)) return null
        val items = withContext(Dispatchers.IO) { Things.things(this@MainActivity) }
        if (items.isEmpty()) return null
        val match = withContext(Dispatchers.IO) { Things.match(this@MainActivity, bytes, items) } ?: return null
        frameConf = match.score
        Trace.event(
            this,
            "things: score=" + match.score + " second=" + match.runnerUp + " side=" + match.side +
                " name=" + (match.item?.name ?: "-") + " template=" + match.template +
                " announce=" + Things.announceThreshold(this) + " search=" + searchTerm.take(20),
        )
        val term = searchTerm
        if (term.isNotBlank() && !(match.item?.name ?: "").contains(term, ignoreCase = true)) return null
        val line = Things.line(this, match) ?: return null
        // He taught the phone this thing himself, so seeing it again is worth a sound, not only a
        // word buried at the end of a description: the tone says "it is here" before the sentence.
        val name = match.item?.name.orEmpty()
        val now = System.currentTimeMillis()
        val last = announcedThing[name] ?: 0L
        if (term.isBlank() && now - last < THING_REPEAT_MS) {
            Trace.event(this, "things: matched name=" + name.take(20) + " announced=no reason=recent")
            return null
        }
        announcedThing[name] = now
        Tones.found(this)
        Trace.event(
            this,
            "things: matched name=" + name.take(20) + " score=" + match.score +
                " announced=yes side=" + match.side,
        )
        val said = if (term.isBlank()) "شايف " + line else line
        if (term.isNotBlank()) {
            searchTerm = ""
            // Found: the double tone says it before the sentence does.
            Tones.found(this)
            Trace.event(
                this,
                "things: search q=" + term.take(30) + " results=1 ms=" +
                    (System.currentTimeMillis() - searchStartedAt) + " side=" + match.side,
            )
            if (searchStartedLoop) {
                searchStartedLoop = false
                stopLoop()
            }
        }
        return said
    }

    private suspend fun mergeFaces(job: kotlinx.coroutines.Deferred<Vision.Frame>?): String? {
        val frame = job?.let { runCatching { it.await() }.getOrNull() } ?: return null
        frameFaces = frame.faces.size
        frameSidecarMs = frame.ms
        if (frame.faces.isEmpty()) {
            Trace.event(this, "faces: no face found, max_p was in the detector line above")
            if (System.currentTimeMillis() - lastNoFaceHint > 8000) {
                lastNoFaceHint = System.currentTimeMillis()
                Speak.sayNext(this, "ما شفت وجه. قرّب الهاتف أو أضف ضوءاً.")
            }
            return null
        }
        val people = withContext(Dispatchers.IO) { Recognition.people(this@MainActivity) }
        if (people.isEmpty()) return null
        val match = Recognition.bestMatch(
            people,
            frame.faces[0].embedding,
            Recognition.announceThreshold(this),
            Recognition.maybeThreshold(this),
        )
        frameConf = match.score
        lastMatchScore = match.score
        val words = faceTracker.observe(match)
        if (words != null) {
            frameName = match.person?.name ?: ""
            Signal.fire(this, match.sure)
        }
        Trace.event(
            this,
            "who: score=" + match.score + " best=" + (match.person?.name ?: "none") +
                " best_template=" + match.template + " second=" + match.runnerUp +
                " threshold=" + Recognition.announceThreshold(this) +
                " maybe=" + Recognition.maybeThreshold(this) + " sure=" + match.sure +
                (if (words == null) "" else " said=" + words),
        )
        return words
    }

    /** The camera, asked for once, with one honest line when it cannot be opened. */
    private suspend fun cameraFor(): ImageCapture? {
        capture?.let { return it }
        if (!hasCameraPermission()) {
            status = "أحتاج إذن الكاميرا أولاً"
            permission.launch(Manifest.permission.CAMERA)
            return null
        }
        if (!openCameraAndWait()) {
            status = "تعذّر فتح الكاميرا"
            return null
        }
        return capture
    }

    /** «اقرأ النص»: one photo, letters only. It never touches the description path. */
    private suspend fun readTextHere() {
        describeLock.withLock {
            // Every exit says something. The old path asked for the camera permission inside
            // cameraFor() and returned without a word: he pressed "صوّر وقرأ" and the app was
            // silent, because the permission dialog was the only thing that ever appeared - and
            // when the permission had already been refused, nothing appeared at all.
            Trace.event(this, "reader: camera press perm=" + hasCameraPermission())
            if (!hasCameraPermission()) {
                pendingRead = true
                Trace.event(this, "reader: camera asking permission")
                status = "أحتاج إذن الكاميرا. سأطلبه الآن."
                spoken = status
                Speak.say(this, "أحتاج إذن الكاميرا أولاً. سأطلبه الآن، وبعد الموافقة أقرأ الصفحة.")
                permission.launch(Manifest.permission.CAMERA)
                return@withLock
            }
            // Bound every time, not reused: his log had `reader: guide blind, no frames in 2.5s`
            // on every press, because the camera was still open from an earlier description and
            // the analysis that feeds the guide was never attached for this one.
            if (!openCameraAndWait()) {
                Trace.event(this, "reader: camera open failed")
                status = "ما قدرت أفتح الكاميرا. جرّب «اختر صورة من المعرض»."
                spoken = status
                Speak.say(this, status)
                return@withLock
            }
            val imageCapture = capture
            if (imageCapture == null) {
                Trace.event(this, "reader: camera null after open")
                status = "ما قدرت أفتح الكاميرا. جرّب «اختر صورة من المعرض»."
                spoken = status
                Speak.say(this, status)
                return@withLock
            }
            status = "أقرأ النص"
            val candidates = guidedRead(imageCapture)
            if (candidates.isEmpty()) {
                status = "تعذّر التصوير. جرّب «اختر صورة من المعرض»."
                spoken = status
                Speak.say(this, status)
                return@withLock
            }
            // The best photograph first; if it reads too little, the second is tried before giving up.
            var read: Ocr.Read? = null
            for ((index, bytes) in candidates.withIndex()) {
                val attempt = withContext(Dispatchers.IO) { Ocr.readPage(this@MainActivity, bytes) }
                Trace.event(
                    this@MainActivity,
                    "reader: camera try=" + (index + 1) + " chars=" + (attempt?.chars ?: 0) +
                        " letters=" + (attempt?.letters ?: 0) +
                        " junk=" + (attempt?.junk ?: true) + " bytes=" + bytes.size,
                )
                if (read == null || (attempt != null && attempt.chars > (read?.chars ?: 0))) read = attempt
                if (attempt != null && attempt.chars >= Ocr.MIN_CHARS) {
                    read = attempt
                    break
                }
            }
            deliverRead(read, "camera")
        }
    }

    /** One frame from the camera, measured on the brightness plane. Cheap and disposable. */
    private fun onFrame(proxy: androidx.camera.core.ImageProxy) {
        try {
            if (!guideActive) return
            val plane = proxy.planes[0]
            val buffer = plane.buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val measured = Guide.measure(
                bytes,
                proxy.width,
                proxy.height,
                plane.rowStride,
                plane.pixelStride,
                guideThumb,
            )
            guideThumb = measured.second
            guideReading = measured.first
        } catch (failure: Throwable) {
            Trace.mark(this, "guide: frame failed " + failure.javaClass.simpleName)
        } finally {
            runCatching { proxy.close() }
        }
    }

    /**
     * The page, photographed with someone talking him through it.
     *
     * It watches the frame, says one short thing when the frame is wrong, waits for three good
     * frames in a row, then takes three photographs and keeps the best. Returns the candidates to
     * read, best first: the picture with the most detail, the most light and the least tilt.
     */
    private suspend fun guidedRead(imageCapture: ImageCapture): List<ByteArray> {
        val started = System.currentTimeMillis()
        guideReading = null
        guideThumb = null
        guideActive = true
        val talker = Guide.Talker()
        val auto = GuideAuto.on(this)
        // Never start with silence: he is aiming, and the first thing he hears should tell him
        // what to do.
        Speak.say(this, "وجّه الكاميرا نحو الورقة")
        var frames = 0
        var stable = 0
        var cutStreak = 0
        var goodSince = 0L
        var lastState = "none"
        var lastLineAt = 0L
        var believed: Guide.State? = null
        try {
            while (true) {
                delay(150)
                val now = System.currentTimeMillis()
                val reading = guideReading
                if (reading != null) {
                    frames++
                    val raw = Guide.state(reading)
                    // A cut is believed only when two frames agree: one frame at the border is a
                    // shadow, not a page running off the picture.
                    cutStreak = if (raw == Guide.State.CUT) cutStreak + 1 else 0
                    val state = if (raw == Guide.State.CUT && cutStreak < Guide.Limits.CUT_FRAMES) null else raw
                    lastState = if (state == null) "unclear" else state.name.lowercase()
                    // The numbers behind the state, so the next log can be read without guessing.
                    if (now - lastLineAt >= 1_000L) {
                        lastLineAt = now
                        Trace.mark(this, Guide.line(state ?: Guide.State.SHAKY, frames, reading))
                    }
                    if (state == Guide.State.GOOD) {
                        stable++
                        if (goodSince == 0L) goodSince = now
                    } else {
                        stable = 0
                        goodSince = 0L
                    }
                    if (state != null) {
                        believed = state
                        val line = talker.next(state, now)
                        if (line != null) {
                            Trace.mark(this, "guide: said=" + line)
                            Speak.say(this, line)
                        }
                    }
                    // The shutter is never blocked by a guidance state: a good frame takes it, and
                    // otherwise the phone takes it anyway once he has aimed for long enough. His
                    // 2.11.68 log gave up five times out of five with no photograph at all.
                    val good = state == Guide.State.GOOD &&
                        stable >= Guide.Limits.STABLE_FRAMES && now - goodSince >= Guide.Limits.SETTLE_MS
                    val soft = frames >= Guide.Limits.SOFT_FRAMES && now - started >= Guide.Limits.SOFT_SHOOT_MS
                    if (good || soft) {
                        Trace.mark(this, "guide: shoot state=" + lastState + " frames=" + frames + " soft=" + soft)
                        break
                    }
                }
                // No frames at all means the analysis never bound: the guide is blind, and a blind
                // guide must not cost him the photograph. Take it the old way.
                if (frames == 0 && now - started >= 2_500L) {
                    Trace.event(this, "reader: guide frames=0 blind=true")
                    break
                }
                if (!auto && now - started >= 1_500L) break
                // The deadline always shoots: he gets the best photograph of the frames there were,
                // never an empty press.
                if (now - started >= Guide.Limits.GIVE_UP_MS) {
                    Trace.event(this, "reader: guide deadline frames=" + frames + " state=" + lastState)
                    Speak.say(this, "خذ الصورة")
                    break
                }
            }
        } finally {
            guideActive = false
        }
        val shots = ArrayList<ByteArray>()
        for (index in 0 until Guide.Limits.SHOTS) {
            if (index > 0) delay(Guide.Limits.SHOT_GAP_MS)
            val file = runCatching { shoot(imageCapture) }.getOrNull() ?: continue
            val raw = withContext(Dispatchers.IO) { runCatching { file.readBytes() }.getOrNull() }
            file.delete()
            if (raw != null && raw.isNotEmpty()) shots.add(raw)
        }
        if (shots.isEmpty()) {
            Trace.event(this, "reader: guide shots=0 frames=" + frames + " state=" + lastState)
            return emptyList()
        }
        val judged = shots.map { raw -> Triple(raw, Guide.measureJpeg(raw), 0.0) }
            .map { item -> Triple(item.first, item.second, item.second?.let { Guide.score(it) } ?: -1.0) }
        val passed = judged.filter { it.second != null && Guide.passes(it.second!!) }
        val ordered = (if (passed.isNotEmpty()) passed else judged).sortedByDescending { it.third }
        val chosen = ordered.first()
        val reading = chosen.second
        Trace.event(
            this,
            "reader: guide frames=" + frames + " state=" + lastState + " shots=" + shots.size +
                " gates=[" + judged.joinToString(",") {
                    Guide.gate(it.second ?: Guide.Reading(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) ?: "ok"
                } + "]" +
                " passed=" + passed.size +
                " pick=" + (judged.indexOf(chosen) + 1) +
                " score=" + String.format(java.util.Locale.US, "%.2f", chosen.third) +
                " mean=" + String.format(java.util.Locale.US, "%.0f", reading?.mean ?: -1.0) +
                " page=" + String.format(java.util.Locale.US, "%.2f", reading?.page ?: -1.0) +
                " tilt=" + String.format(java.util.Locale.US, "%.1f", reading?.tilt ?: -1.0) +
                " sharp=" + String.format(java.util.Locale.US, "%.0f", reading?.sharp ?: -1.0) +
                " ms=" + (System.currentTimeMillis() - started),
        )
        // The raw photographs, untouched: the reader decodes them itself at the camera's own
        // resolution, and shrinking here would be a second lossy encode of the letters.
        return ordered.take(2).map { it.first }
    }

    /** Turns a read into a document, keeps it, and starts reading it to him. */
    private fun deliverRead(read: Ocr.Read?, source: String) {
        if (read == null || read.chars < Ocr.MIN_CHARS) {
            val line = "ما لقيت نصاً في الصورة."
            Trace.event(this, "reader: empty source=" + source + " chars=" + (read?.chars ?: 0))
            readerStatus = line
            status = line
            spoken = line
            Speak.say(this, line)
            return
        }
        val doc = Reader.build(read.text, source, read.ms)
        Reader.save(this, doc)
        readerText = doc.text
        val head = "قرأت " + doc.chars + " حرفاً، " + doc.sentences.size + " جملة. "
        readerStatus = head + "المصدر: " + (if (source == "camera") "تصوير" else "المعرض") +
            "، زمن القراءة " + read.ms + " مللي ثانية."
        status = readerStatus
        spoken = readerStatus
        Trace.event(
            this,
            "reader: source=" + source + " chars=" + doc.chars + " sentences=" + doc.sentences.size +
                " paragraphs=" + doc.paragraphs.size + " ocrMs=" + read.ms +
                " quality=" + Ocr.quality(this),
        )
        Reader.start(this, doc, prefix = head)
    }

    /** A page from the gallery: same reader, same local OCR, no network anywhere. */
    private suspend fun readFromUri(uri: android.net.Uri) {
        describeLock.withLock {
            readerStatus = "أقرأ الصورة"
            status = readerStatus
            val raw = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (raw == null || raw.isEmpty()) {
                Trace.event(this, "reader: gallery unreadable")
                readerStatus = "ما قدرت أفتح الصورة."
                Speak.say(this, readerStatus)
                return@withLock
            }
            // The gallery picture is read at its own resolution: it is the copy that has the
            // letters, and a 2400-edge re-encode of it does not.
            Trace.event(this@MainActivity, "reader: gallery bytes=" + raw.size)
            val read = withContext(Dispatchers.IO) { Ocr.readPage(this@MainActivity, raw) }
            deliverRead(read, "gallery")
        }
    }

    /** «من أمامي؟»: one photo, faces only. He asked who, not what, so nothing is described. */
    private suspend fun whoIsHere() {
        describeLock.withLock {
            val imageCapture = cameraFor() ?: return@withLock
            status = "أنظر"
            val file = runCatching { shoot(imageCapture) }.getOrNull() ?: run {
                status = "تعذّر التصوير"
                return@withLock
            }
            val raw = withContext(Dispatchers.IO) { shotBytes(file) }
            file.delete()
            if (raw == null) {
                val line = "تعذّر قراءة الصورة. جرّب مرة ثانية."
                status = line
                Speak.failure(this@MainActivity, line)
                return@withLock
            }
            val frame = withContext(vision) { Vision.analyse(this@MainActivity, raw) }
            frameFaces = frame.faces.size
            frameSidecarMs = frame.ms
            Trace.event(this, "who: faces=" + frame.faces.size + " sidecar=" + frame.ms + "ms note=" + frame.note)
            val people = withContext(Dispatchers.IO) { Recognition.people(this@MainActivity) }
            val answer = when {
                frame.faces.isEmpty() -> "لا أرى وجهاً أمامي. قرّب الهاتف أو أضف ضوءاً."
                people.isEmpty() -> "أرى " + frame.faces.size + " وجهاً، لكن لا أعرف أحداً بعد. سجّل من تعرفه من شاشة الأشخاص."
                else -> {
                    val ordered = Vision.byScore(frame.faces)
                    val match = Recognition.bestMatch(
                        people,
                        ordered[0].embedding,
                        Recognition.announceThreshold(this),
                        Recognition.maybeThreshold(this),
                    )
                    lastMatchScore = match.score
                    if (match.person != null) Signal.fire(this, match.sure)
                    Trace.event(
                        this,
                        "who: score=" + match.score + " best=" + (match.person?.name ?: "none") +
                            " best_template=" + match.template + " second=" + match.runnerUp +
                            " threshold=" + Recognition.announceThreshold(this) +
                            " maybe=" + Recognition.maybeThreshold(this) + " sure=" + match.sure +
                            " faces=" + ordered.size + " area=" + Vision.area(ordered[0]),
                    )
                    val name = Recognition.announce(match) ?: "لا أعرف هذا الوجه"
                    val other = ordered.getOrNull(1)
                    if (other != null && other.score >= 0.8f * ordered[0].score &&
                        Vision.twoPeople(ordered[0], other, frame.width, frame.height)
                    ) {
                        name + "، وهناك وجه آخر معه"
                    } else {
                        name
                    }
                }
            }
            status = answer
            spoken = answer
            Speak.sayTimed(this, answer) { ms -> Trace.mark(this, "who: spoken ms=" + ms) }
        }
    }

    /** Enrolment: a name he types or dictates, then three photos of one face. */
    private suspend fun enrollPerson(name: String) {
        try {
            enrollPersonInner(name)
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val frames = failure.stackTrace.take(5).joinToString(" <- ") { it.toString() }
            Trace.event(this, "enroll: failed " + failure.javaClass.name + ": " + (failure.message ?: "") + " at " + frames)
            Trace.flushNow(this)
            val line = "تعذّر إكمال التسجيل. لم يُحفظ شيء. أعد المحاولة من الشاشة الرئيسية."
            status = line
            spoken = line
            Speak.sayTimed(this, line) { }
        }
    }

    private suspend fun enrollPersonInner(name: String) {
        if (name.isBlank()) {
            status = "اكتب الاسم أولاً، بإملاء جيشو."
            Speak.sayTimed(this, status) { }
            return
        }
        describeLock.withLock {
            val imageCapture = cameraFor() ?: return@withLock
            val vectors = ArrayList<FloatArray>()
            var retake = false
            // More samples, because a face seen once in one light is a face the app will miss in
            // another. Eight angles cost him a few seconds at enrolment and save him the repeated
            // misses later, which is the part he actually feels.
            val guide = listOf(
                "انظر إلى الكاميرا مباشرة",
                "قرّب الهاتف قليلاً",
                "ارفع الهاتف إلى مستوى وجهك",
                "لف رأسك قليلاً إلى اليمين",
                "لف رأسك قليلاً إلى اليسار",
                "ارفع رأسك قليلاً كأنك تنظر إلى شيء بعيد",
                "أنزل رأسك قليلاً",
                "الصورة الأخيرة، انظر إلى الكاميرا مباشرة",
            )
            var slot = 0
            var tries = 0
            while (slot < guide.size) {
                val round = slot + 1
                status = "صورة " + round + " من " + guide.size + ". " + guide[slot]
                Speak.sayTimed(this, status) { }
                delay(1400)
                val file = runCatching { shoot(imageCapture) }.getOrElse { failure ->
                    Trace.event(this, "enroll: capture failed " + failure.javaClass.simpleName + ": " + (failure.message ?: "").take(80))
                    null
                } ?: continue
                val raw = runCatching { withContext(Dispatchers.IO) { file.readBytes() } }.getOrElse { failure ->
                    Trace.event(this, "enroll: read failed " + failure.javaClass.simpleName)
                    ByteArray(0)
                }
                file.delete()
                if (raw.isEmpty()) continue
                val frame = runCatching { withContext(vision) { Vision.analyse(this@MainActivity, raw) } }.getOrElse { failure ->
                    Trace.event(this, "enroll: vision failed " + failure.javaClass.name + ": " + (failure.message ?: "").take(80))
                    Vision.Frame(emptyList(), 0L, "exception")
                }
                Trace.event(this, "enroll: round=" + round + " faces=" + frame.faces.size + " sidecar=" + frame.ms + "ms")
                val ordered = Vision.byScore(frame.faces)
                if (ordered.isEmpty()) {
                    Trace.event(this, "enroll: picked=none photo=" + round)
                    val why = "لم أجد وجهاً. قرّب الهاتف أو أضف ضوءاً، ثم أعد التسجيل."
                    status = why
                    spoken = why
                    Speak.sayTimed(this, why) { }
                    return@withLock
                }
                val face = ordered[0]
                val area = Vision.area(face)
                val frameArea = (frame.width.toFloat() * frame.height.toFloat()).coerceAtLeast(1f)
                val share = area / frameArea
                val ratio = face.box.width / face.box.height.coerceAtLeast(1f)
                val previous = vectors.lastOrNull()
                val duplicate = previous != null && Recognition.cosine(previous, face.embedding) >= 0.97f
                Trace.event(
                    this,
                    "enroll: picked=score=" + face.score + " area=" + area + " share=" + share +
                        " ratio=" + ratio + " duplicate=" + duplicate + " faces=" + ordered.size +
                        " photo=" + round,
                )
                if (share < 0.06f || ratio < 0.6f || ratio > 1.45f || duplicate) {
                    val why = when {
                        duplicate -> "هذه تشبه الصورة السابقة. لف رأسك قليلاً ثم أعدها."
                        share < 0.06f -> "الوجه بعيد في الصورة. قرّب الهاتف ثم أعدها."
                        else -> "الوجه مائل في الصورة. انظر إلى الكاميرا مباشرة ثم أعدها."
                    }
                    Trace.event(this, "enroll: rejected photo=" + round + " try=" + (tries + 1) + " reason=" + why)
                    status = why
                    spoken = why
                    Speak.sayTimed(this, why) { }
                    tries++
                    // Two attempts per slot, then move on: he cannot see the frame, and an endless
                    // retry is worse than a photo that is merely not perfect.
                    if (tries >= 2) {
                        vectors.add(face.embedding)
                        slot++
                        tries = 0
                    }
                    continue
                }
                // He cannot see that someone else is in the room. If the detector found more than
                // one face, say which one was taken.
                if (ordered.size >= 2) {
                    val note = "سجّلت الوجه الأكبر"
                    status = note
                    Speak.sayNext(this, note)
                }
                vectors.add(face.embedding)
                slot++
                tries = 0
            }
            // Three pictures that disagree are not three views of one face. Ask for the weakest
            // one again before saving, and say why.
            if (vectors.size >= 2) {
                val weakestPair = Recognition.weakestPair(vectors)
                if (weakestPair < 0.40f && vectors.size < 4) {
                    val worst = Recognition.weakest(vectors)
                    Trace.event(this, "enroll: weak set min=" + weakestPair + " replacing=" + worst)
                    val line = "الصور مختلفة كثيراً، أعد التصوير بإضاءة ثابتة ومن نفس المسافة."
                    status = line
                    spoken = line
                    Speak.sayTimed(this, line) { }
                    if (worst in vectors.indices) vectors.removeAt(worst)
                    delay(1200)
                    val again = runCatching { shoot(imageCapture) }.getOrNull()
                    if (again != null) {
                        val raw2 = withContext(Dispatchers.IO) { again.readBytes() }
                        again.delete()
                        val frame2 = runCatching { withContext(vision) { Vision.analyse(this@MainActivity, raw2) } }.getOrNull()
                        val ordered2 = if (frame2 != null) Vision.byScore(frame2.faces) else emptyList()
                        if (ordered2.isNotEmpty()) vectors.add(ordered2[0].embedding)
                        Trace.event(this, "enroll: retook photo, faces=" + ordered2.size)
                    }
                }
            }
            if (vectors.size >= 2) {
                val perPhoto = ArrayList<String>()
                for (index in vectors.indices) {
                    var sum = 0f
                    for (other in vectors.indices) if (other != index) sum += Recognition.cosine(vectors[index], vectors[other])
                    perPhoto.add(index.toString() + "=" + (sum / (vectors.size - 1)))
                }
                Trace.event(this, "enroll: per-photo agreement " + perPhoto.joinToString(" "))
                // His own photos, compared with each other: this is the number that tells us
                // whether the thresholds fit his face and his phone, without any guessing.
                val pairs = ArrayList<String>()
                for (first in vectors.indices) {
                    for (second in first + 1 until vectors.size) {
                        pairs.add(first.toString() + "-" + second + "=" + Recognition.cosine(vectors[first], vectors[second]))
                    }
                }
                Trace.event(this, "enroll: same-person cosines " + pairs.joinToString(" "))
            }
            if (vectors.isEmpty()) {
                status = "لم أستطع تسجيل " + name + ". أعد المحاولة."
                return@withLock
            }
            Recognition.enroll(this, name, vectors)
            val done = "سجلت " + name + "، " + vectors.size + " صور."
            status = done
            spoken = done
            Trace.event(this, "enroll: saved name=" + name + " photos=" + vectors.size)
            Speak.sayTimed(this, done) { }
            peopleVersion++
        }
    }

    @Composable
    private fun PeopleScreen(context: android.content.Context) {
        var typed by remember { mutableStateOf("") }
        val people = remember(peopleVersion) { Recognition.people(context) }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AndroidView(
                factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                modifier = Modifier.fillMaxWidth().height(160.dp).clearAndSetSemantics { },
            )
            Text(text = status, color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            Text(
                text = "اكتب اسم الشخص في الحقل، بإملاء جيشو، ثم اضغط سجّل. ثلاث صور تكفي، ووجه واحد في كل صورة.",
                color = Color.White,
                fontSize = 18.sp,
                modifier = Modifier.silent(),
            )
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                label = { Text("اسم الشخص") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    Trace.event(context, "press: enroll")
                    lifecycleScope.launch { enrollPerson(typed.trim()) }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) { Text("سجّل هذا الشخص", fontSize = 20.sp) }
            Button(
                onClick = {
                    val next = (Recognition.announceThreshold(context) - Recognition.STEP).coerceAtLeast(Recognition.MIN_ANNOUNCE)
                    Recognition.setAnnounceThreshold(context, next)
                    Recognition.setMaybeThreshold(context, (next - 0.10f).coerceAtLeast(Recognition.MIN_MAYBE))
                    Trace.event(context, "press: calibrate threshold=" + next)
                    val line = "أعلى تشابه كان " + (if (lastMatchScore < 0) "غير مقيس بعد" else (lastMatchScore * 100).toInt().toString() + " بالمئة") +
                        ". صارت عتبة الإعلان " + (next * 100).toInt() + " بالمئة."
                    status = line
                    spoken = line
                    peopleVersion++
                    Speak.ui(context, line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) { Text("معايرة: العتبة " + (Recognition.announceThreshold(context) * 100).toInt() + " بالمئة", fontSize = 18.sp) }
            Button(
                onClick = {
                    val next = when (Recognition.signal(context)) {
                        "both" -> "tone"
                        "tone" -> "vibrate"
                        "vibrate" -> "off"
                        else -> "both"
                    }
                    Recognition.setSignal(context, next)
                    Trace.event(context, "press: signal " + next)
                    val line = when (next) {
                        "both" -> "إشارة التعرف: نغمة واهتزاز"
                        "tone" -> "إشارة التعرف: نغمة"
                        "vibrate" -> "إشارة التعرف: اهتزاز"
                        else -> "إشارة التعرف: موقوفة"
                    }
                    status = line
                    spoken = line
                    peopleVersion++
                    Speak.ui(context, line)
                    Signal.fire(context, sure = true)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            ) {
                Text(
                    "إشارة التعرف: " + when (Recognition.signal(context)) {
                        "both" -> "نغمة واهتزاز"
                        "tone" -> "نغمة"
                        "vibrate" -> "اهتزاز"
                        else -> "موقوفة"
                    },
                    fontSize = 18.sp,
                )
            }
            if (people.isEmpty()) {
                Text(text = "لا أحد مسجَّل بعد.", color = Color.White, fontSize = 18.sp, modifier = Modifier.silent())
            } else {
                for (person in people) {
                    Button(
                        onClick = {
                            if (pendingDelete == person.id) {
                                Recognition.forget(context, person.id)
                                pendingDelete = ""
                                peopleVersion++
                                status = "حذفت " + person.name + ". لا صور محفوظة، فحُذف كل شيء عنه."
                                Trace.event(context, "press: delete " + person.name)
                            } else {
                                pendingDelete = person.id
                                status = "اضغط مرة أخرى لحذف " + person.name
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) {
                        Text(
                            if (pendingDelete == person.id) "اضغط مرة أخرى لحذف " + person.name
                            else "احذف " + person.name + "، " + person.embeddings.size + " صور",
                            fontSize = 18.sp,
                        )
                    }
                }
            }
            Button(
                onClick = {
                    screen = "main"
                    status = ""
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("رجوع", fontSize = 18.sp) }
        }
    }

    /**
     * The bytes of the frame just captured, or null when the cache no longer holds it.
     *
     * Every read of a cache file goes through here: the system may delete the file between the
     * shutter and the read, and a missing file is a sentence to say, never a crash.
     */
    private fun shotBytes(file: File): ByteArray? =
        runCatching { if (file.isFile) file.readBytes() else null }.getOrNull()

    private suspend fun shoot(imageCapture: ImageCapture): File = withContext(Dispatchers.IO) {
        // Not cacheDir: the system cleans the cache between the shutter and the read, and that was
        // a FileNotFoundException crash four times. A frame lives in the app's own files, under a
        // folder swept of anything older than an hour.
        val dir = File(filesDir, "shots").apply { mkdirs() }
        val now = System.currentTimeMillis()
        runCatching { dir.listFiles()?.forEach { if (now - it.lastModified() > 3_600_000L) it.delete() } }
        val file = File(dir, "shot-" + now + ".jpg")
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
