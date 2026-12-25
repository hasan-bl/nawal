package com.basira.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The on-device neural Arabic voice: Piper's ar_JO-kareem-medium through sherpa-onnx.
 *
 * It is downloaded on demand, it never blocks the app if it fails, and when anything goes wrong the
 * description is spoken by the phone's own voice instead. He never gets silence.
 */
object NeuralTts {
    const val ONNX = "ar_JO-kareem-medium.onnx"
    // The size of the file as it comes out of the archive we ship, not the model page's figure.
    const val ONNX_SIZE = 63_149_190L
    const val ONNX_SHA = "e8cf4ac98d47831f8a8150b90d25938b74bb6168cd03f431a8d43aa8bc8d8309"
    const val ZIP_SIZE = 67_360_255L
    const val ZIP_SHA = "ca1ec89171287988467b3e88c30242042630f51179d66cdad36bdef12e883833"
    const val DEFAULT_SPEED = 0.35f
    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 0.60f
    const val STEP = 0.05f

    private val URLS = listOf(
        "https://github.com/hasan-bl/nawal/releases/download/tts-v1/kareem-ar-tts.zip",
    )

    private var tts: OfflineTts? = null
    private var player: AudioTrack? = null
    /** The last gain applied, so the frame line can show that normalization ran. */
    @Volatile
    var lastGain: Float = 1f
        private set
    private var lastContext: Context? = null
    private var playerThread: Thread? = null
    private var loadedSpeed = 0f
    private var loaded = false

    @Volatile
    var cancelRequested = false
        private set

    /** "neural" or "android": which voice speaks the description. */
    fun choice(context: Context): String =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getString("tts", "neural") ?: "neural"

    fun setChoice(context: Context, value: String) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putString("tts", value).apply()

    /** Speaking speed, kept between sessions and always shown on the screen. */
    fun speed(context: Context): Float =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getFloat("tts_speed", DEFAULT_SPEED)

    fun setSpeed(context: Context, value: Float) {
        val clamped = value.coerceIn(MIN_SPEED, MAX_SPEED)
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putFloat("tts_speed", clamped).apply()
        tts?.let { runCatching { it.free() } }
        tts = null
        loaded = false
    }

    fun dir(context: Context): File = File(context.filesDir, "tts").apply { mkdirs() }

    fun onnx(context: Context): File = File(dir(context), ONNX)

    fun ready(context: Context): Boolean = onnx(context).isFile && onnx(context).length() == ONNX_SIZE

    /** Full check, used once after unpacking: the size can lie, the hash cannot. */
    private fun verified(context: Context): Boolean {
        val file = onnx(context)
        if (!file.isFile || file.length() != ONNX_SIZE) return false
        val sha = runCatching { Downloader.sha256(file) }.getOrDefault("")
        return sha == ONNX_SHA
    }

    fun partial(context: Context): Long = File(dir(context), "kareem-ar-tts.zip.part").let {
        if (it.isFile) it.length() else 0L
    }

    fun cancelDownload() {
        cancelRequested = true
    }

    /** Downloads and unpacks the voice. Safe to call twice; a failed download changes nothing. */
    fun ensure(context: Context, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        if (ready(context)) return true
        cancelRequested = false
        val zip = File(dir(context), "kareem-ar-tts.zip")
        val ok = Downloader.fetch(
            log = { line ->
                Trace.mark(context, line)
                if (line.contains("ready") || line.contains("gave up")) Trace.event(context, line)
            },
            name = "tts",
            urls = URLS,
            target = zip,
            size = ZIP_SIZE,
            sha = ZIP_SHA,
            progress = progress,
            cancelled = { cancelRequested },
        )
        if (!ok) {
            Trace.event(context, "tts: download failed")
            return false
        }
        val unpacked = unzip(context, zip, dir(context))
        zip.delete()
        val good = unpacked && verified(context)
        Trace.event(context, "tts: unpacked ok=" + unpacked + " verified=" + good + " onnx=" + onnx(context).length())
        return good
    }

    private fun unzip(context: Context, zip: File, target: File): Boolean = runCatching {
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val out = File(target, entry.name)
                if (!out.canonicalPath.startsWith(target.canonicalPath)) continue
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { stream -> input.copyTo(stream) }
                }
                input.closeEntry()
            }
        }
        true
    }.getOrElse { failure ->
        Trace.event(context, "tts: unzip failed " + failure.javaClass.simpleName)
        false
    }

    /** Loads the engine once for the current speed. Records how long the load took. */
    fun load(context: Context): OfflineTts? {
        val speed = speed(context)
        tts?.let { if (loaded && loadedSpeed == speed) return it }
        tts?.let { runCatching { it.free() } }
        tts = null
        loaded = false
        if (!ready(context)) return null
        val startedAt = System.currentTimeMillis()
        val built = runCatching {
            OfflineTts(
                config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = onnx(context).absolutePath,
                            tokens = File(dir(context), "tokens.txt").absolutePath,
                            dataDir = File(dir(context), "espeak-ng-data").absolutePath,
                            lengthScale = speed,
                        ),
                        numThreads = 2,
                        provider = "cpu",
                    ),
                ),
            )
        }.getOrElse { failure ->
            Trace.event(context, "tts: load failed " + failure.javaClass.simpleName + ": " + (failure.message ?: "").take(60))
            null
        }
        if (built == null) return null
        tts = built
        loadedSpeed = speed
        loaded = true
        Trace.event(context, "tts: loaded ms=" + (System.currentTimeMillis() - startedAt) + " speed=" + speed)
        return built
    }

    /**
     * Says one description with the neural voice. Returns the generation time in ms, or -1 when the
     * caller should fall back to the phone's voice.
     */
    suspend fun speak(context: Context, text: String): Long = withContext(Dispatchers.IO) {
        lastContext = context.applicationContext
        val engine = load(context)
        if (engine == null) return@withContext -1L
        val startedAt = System.currentTimeMillis()
        val audio = runCatching { engine.generate(text, sid = 0, speed = 1.0f) }.getOrElse { failure ->
            Trace.event(context, "tts: generate failed " + failure.javaClass.simpleName)
            return@withContext -1L
        }
        val generated = System.currentTimeMillis() - startedAt
        if (audio.samples.isEmpty()) return@withContext -1L
        val audioMs = audio.samples.size * 1000 / audio.sampleRate
        // One voice at a time: a new description stops the previous one instead of talking over it.
        stopPlaying()
        val samples = audio.samples
        val rate = audio.sampleRate
        val thread = Thread {
            val startedPlaying = System.currentTimeMillis()
            val result = runCatching { play(samples, rate) }.getOrElse { failure ->
                Trace.event(context, "tts: play failed " + failure.javaClass.simpleName)
                PlayResult(0, 0)
            }
            Trace.event(
                context,
                "tts: neural gen=" + generated + "ms chars=" + text.length +
                    " speed=" + speed(context) + " rate=" + rate + " format=pcm16 mono" +
                    " expected=" + audioMs + "ms played=" + result.playedMs + "ms" +
                    " gain=" + "%.2f".format(lastGain) +
                    " written=" + result.writtenMs + "ms" +
                    " startDelay=" + (startedPlaying - startedAt) + "ms",
            )
        }
        thread.name = "nawal-tts"
        playerThread = thread
        thread.start()
        generated
    }

    private data class PlayResult(val writtenMs: Long, val playedMs: Long)

    /**
     * Plays the whole utterance and waits for the playback head to reach the end before releasing.
     * Cutting the tail, or starting the next sentence on top of the previous one, is what turns a
     * good voice into something he cannot understand.
     */
    private fun play(samples: FloatArray, sampleRate: Int): PlayResult {
        // The model comes out quiet. Lift the peak to about 90% of the range, and never clip.
        var peak = 0f
        for (sample in samples) {
            val value = kotlin.math.abs(sample)
            if (value > peak) peak = value
        }
        val gain = if (peak > 0.001f) (0.9f / peak).coerceAtMost(8f) else 1f
        lastGain = gain
        lastContext?.let { ctx ->
            Trace.mark(ctx, "tts: gain=" + "%.2f".format(gain) + " peak=" + "%.3f".format(peak))
        }
        val pcm = ShortArray(samples.size) { index ->
            (samples[index] * gain).coerceIn(-1f, 1f).times(Short.MAX_VALUE).toInt().toShort()
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = if (minBuffer > 0) minBuffer * 4 else 16384
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // The same choice he made for the phone voice: media or accessibility.
                    .setUsage(
                        if (lastContext?.let { Speak.stream(it) } == "accessibility") {
                            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        } else {
                            AudioAttributes.USAGE_MEDIA
                        },
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()
        player = track
        val startedAt = System.currentTimeMillis()
        track.play()
        var offset = 0
        val block = 1024
        while (offset < pcm.size && !Thread.currentThread().isInterrupted) {
            val count = minOf(block, pcm.size - offset)
            val written = track.write(pcm, offset, count)
            if (written <= 0) break
            offset += written
        }
        val writtenMs = (System.currentTimeMillis() - startedAt)
        // Wait for the audio to actually leave the buffer, then release. No tail is cut.
        val expectedMs = pcm.size * 1000L / sampleRate
        val deadline = System.currentTimeMillis() + expectedMs + 2000
        while (System.currentTimeMillis() < deadline) {
            val head = runCatching { track.playbackHeadPosition }.getOrDefault(0)
            if (head >= pcm.size) break
            Thread.sleep(20)
        }
        val playedMs = System.currentTimeMillis() - startedAt
        runCatching { track.stop() }
        runCatching { track.release() }
        if (player === track) player = null
        return PlayResult(writtenMs, playedMs)
    }

    /** Stops whatever is being said right now, if anything. */
    fun stopPlaying() {
        runCatching { player?.pause() }
        runCatching { player?.flush() }
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playerThread?.interrupt()
        playerThread = null
    }

    fun state(context: Context): String = when {
        ready(context) -> "الصوت العصبي: جاهز، " + speed(context) + " سرعة"
        partial(context) > 0 -> "الصوت العصبي: ناقص، " + partial(context) / (1024 * 1024) + " من 64 ميغا"
        else -> "الصوت العصبي: يحتاج تنزيلاً، 64 ميغا"
    }
}
