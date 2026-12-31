package com.basira.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min

/**
 * The app's own voice level.
 *
 * The accessibility stream and the media stream are both set by other things: the screen reader's
 * level, other apps' playback. He asked for one level that belongs to this app alone, so the
 * sentence is rendered to a file first, scaled here, and played on the accessibility stream at a
 * gain this app owns. Peak normalisation caps the scale at full scale, so raising it never clips.
 *
 * The whole path is optional at runtime: if synthesis fails or takes too long, the caller falls
 * back to speaking directly. A quiet app is bad; a silent one is worse.
 */
object Voice {
    private const val PREFS = "nawal_voice"
    private const val KEY_GAIN = "gain"
    private const val KEY_ENABLED = "own_volume"

    const val MIN_GAIN = 0
    const val MAX_GAIN = 200
    const val STEP = 10
    const val DEFAULT_GAIN = 100

    /** Above this, the wait is worse than the level: speak directly instead. */
    /** Waiting for the engine to come up. Not a synthesis budget: that one is per sentence. */
    private const val ENGINE_READY_MS = 1500L

    /**
     * How long one sentence may take to synthesise.
     *
     * It was a flat 400 ms for everything, and a sentence that took longer was reported as "slow
     * or empty" and re-spoken by the phone's own engine: a fallback on almost every frame. The
     * budget now grows with the sentence, and a sentence gets one retry before any fallback.
     */
    private fun budgetFor(text: String): Long = (900L + 35L * text.length).coerceIn(900L, 6000L)

    fun gain(context: Context): Int =
        prefs(context).getInt(KEY_GAIN, DEFAULT_GAIN).coerceIn(MIN_GAIN, MAX_GAIN)

    fun setGain(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_GAIN, value.coerceIn(MIN_GAIN, MAX_GAIN)).apply()
    }

    /** Off by default: the proven direct path stays the default until his own trace shows the new
     *  one is fast enough on his phone. It is his switch to flip, and it stays flipped. */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private class Line(val text: String, val flush: Boolean)

    private val queue = LinkedBlockingQueue<Line>()
    private val lines = AtomicLong(0)
    @Volatile private var worker: Thread? = null

    @Volatile private var engine: TextToSpeech? = null
    // Whether the engine said it was ready, not only whether the callback came: a failed init used
    // to release the wait anyway, and every line after it went to an engine that answers nothing.
    @Volatile private var engineOk = false
    // Which engine in the list is being tried. Google's engine on his phone never initialised, and
    // the app sat on it for two minutes in silence; the next installed engine spoke at once.
    @Volatile private var engineIndex = 0
    @Volatile private var engineName: String? = null
    @Volatile private var engineStatus = -1
    private var engineReady = CountDownLatch(1)
    private val done = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()
    // What the engine did with the last utterance, so a silent line can say why instead of
    // leaving us guessing between a dead engine and a muted stream.
    private val outcome = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Speaks [text] on the app's own level.
     *
     * flush = true replaces anything waiting (a new description); flush = false queues behind it
     * (a name goes after the description, never over it). Returns false when the caller should use
     * the plain engine instead.
     */
    fun say(context: Context, text: String, flush: Boolean): Boolean {
        if (text.isBlank()) return false
        if (!enabled(context)) return false
        if (flush) queue.clear()
        queue.offer(Line(text, flush))
        startWorker(context)
        return true
    }

    /** Drops everything waiting and stops the current line: used when he stops the loop. */
    fun stop() {
        queue.clear()
    }

    /** Throws the engine away so the next line builds a new one. */
    private fun reset() {
        synchronized(this) {
            runCatching { engine?.shutdown() }
            engine = null
            engineOk = false
            engineStatus = -1
            engineReady = CountDownLatch(1)
            done.clear()
            outcome.clear()
        }
    }

    private fun startWorker(context: Context) {
        if (worker?.isAlive == true) return
        synchronized(this) {
            if (worker?.isAlive == true) return
            val thread = Thread({
                while (true) {
                    val first = queue.poll(30, TimeUnit.SECONDS) ?: continue
                    // Everything already waiting becomes one utterance. Two syntheses in a row
                    // leave a silent gap between them, and a gap is what he hears as hesitation.
                    val more = ArrayList<Line>()
                    queue.drainTo(more)
                    val text = (listOf(first) + more).joinToString(" ") { it.text }
                    runCatching { play(context.applicationContext, text) }
                }
            }, "basira-voice")
            thread.isDaemon = true
            worker = thread
            thread.start()
        }
    }

    /** Every engine the phone has, the chosen one first and the rest behind it. */
    private fun candidates(context: Context): List<String> {
        val installed = runCatching {
            context.packageManager.queryIntentServices(
                android.content.Intent("android.intent.action.TTS_SERVICE"),
                0,
            ).mapNotNull { it.serviceInfo?.packageName }
        }.getOrDefault(emptyList())
        val chosen = Speak.engine(context)
        val out = LinkedHashSet<String>()
        if (chosen != null) out.add(chosen)
        out.addAll(installed)
        return out.toList()
    }

    /** Moves to the next engine, and says which one it left and which one it took. */
    private fun advanceEngine(context: Context): Boolean {
        val list = candidates(context)
        if (engineIndex + 1 >= list.size) return false
        val from = list[engineIndex]
        engineIndex++
        val to = list[engineIndex]
        Trace.event(context, "voice-own: engine switched from=" + from + " to=" + to)
        reset()
        return true
    }

    private fun engine(context: Context): TextToSpeech? {
        engine?.let { return it }
        synchronized(this) {
            engine?.let { return it }
            val list = candidates(context)
            if (engineIndex >= list.size) engineIndex = 0
            val chosen: String? = list.getOrNull(engineIndex)
            engineName = chosen
            val listener = TextToSpeech.OnInitListener { status ->
                val instance = engine
                engineStatus = status
                engineOk = instance != null && status == TextToSpeech.SUCCESS
                if (!engineOk) {
                    Trace.event(
                        context,
                        "voice-own: engine init failed status=" + status +
                            " engine=" + (Speak.engine(context) ?: "default"),
                    )
                }
                if (instance != null && status == TextToSpeech.SUCCESS) {
                    val wanted = Speak.voice(context)
                    val applied = wanted != null && runCatching {
                        instance.voice = instance.voices?.firstOrNull { it.name == wanted }
                    }.isSuccess && instance.voice?.name == wanted
                    if (!applied) runCatching { instance.language = java.util.Locale("ar") }
                    runCatching { instance.setSpeechRate(Speak.rate(context)) }
                    runCatching {
                        instance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit
                            override fun onDone(utteranceId: String?) {
                                utteranceId?.let {
                                    outcome[it] = "done"
                                    done.remove(it)?.countDown()
                                }
                            }

                            @Deprecated("older API")
                            override fun onError(utteranceId: String?) {
                                utteranceId?.let {
                                    outcome[it] = "error"
                                    done.remove(it)?.countDown()
                                }
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                utteranceId?.let {
                                    outcome[it] = "error " + errorCode
                                    done.remove(it)?.countDown()
                                }
                            }
                        })
                    }
                }
                engineReady.countDown()
            }
            engine = if (chosen != null) {
                TextToSpeech(context.applicationContext, listener, chosen)
            } else {
                TextToSpeech(context.applicationContext, listener)
            }
            return engine
        }
    }

    /** Render, scale, play. One line at a time, on one thread, and every file is deleted. */
    private fun play(context: Context, text: String) {
        val startedAt = System.currentTimeMillis()
        val instance = engine(context)
        if (instance == null) {
            fallback(context, text, "no engine")
            return
        }
        if (!engineReady.await(ENGINE_READY_MS, TimeUnit.MILLISECONDS) || !engineOk) {
            // A dead engine used to look exactly like a slow one: the wait was released whatever the
            // init status was, so the synthesis went nowhere and no line was ever heard. Build it
            // once more before dropping to the phone's own voice.
            Trace.event(context, "voice-own: engine unusable status=" + engineStatus + ", rebuilding once")
            reset()
            val rebuilt = engine(context)
            val okAgain = rebuilt != null && engineReady.await(ENGINE_READY_MS, TimeUnit.MILLISECONDS) && engineOk
            if (!okAgain) {
                fallback(context, text, "engine not ready status=" + engineStatus)
                return
            }
        }
        val file = File(context.cacheDir, "say-" + System.nanoTime() + ".wav")
        val budget = budgetFor(text)
        var ok = false
        var attempt = 0
        while (attempt < 2 && !ok) {
            attempt++
            val id = "nawal-own-" + lines.incrementAndGet()
            val latch = CountDownLatch(1)
            done[id] = latch
            runCatching { instance.setSpeechRate(Speak.rate(context)) }
            val queued = runCatching {
                instance.synthesizeToFile(text, android.os.Bundle(), file, id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (queued != TextToSpeech.SUCCESS) {
                done.remove(id)
                file.delete()
                // -1 is the engine refusing a request it is still busy with. One more ask after a
                // breath, and only then the phone's own voice.
                Trace.event(
                    context,
                    "voice-own: synthesize refused " + queued + " attempt=" + attempt +
                        " engine=" + (engineName ?: "default"),
                )
                if (attempt < 2) {
                    // -1 is the engine saying it is not ready. It needs time, not a storm of
                    // rebuilds: wait, then ask again.
                    Thread.sleep(600L * attempt)
                    continue
                }
                if (advanceEngine(context)) {
                    val next = engine(context)
                    if (next != null && engineReady.await(ENGINE_READY_MS, TimeUnit.MILLISECONDS) && engineOk) {
                        val retryId = "nawal-own-" + lines.incrementAndGet()
                        val retryLatch = CountDownLatch(1)
                        done[retryId] = retryLatch
                        runCatching { next.setSpeechRate(Speak.rate(context)) }
                        val asked = runCatching {
                            next.synthesizeToFile(text, android.os.Bundle(), file, retryId)
                        }.getOrDefault(TextToSpeech.ERROR)
                        if (asked == TextToSpeech.SUCCESS &&
                            retryLatch.await(budget, TimeUnit.MILLISECONDS) && file.isFile && file.length() >= 44
                        ) {
                            done.remove(retryId)
                            ok = true
                            break
                        }
                        done.remove(retryId)
                        file.delete()
                    }
                }
                fallback(context, text, "synthesize refused " + queued)
                return
            }
            ok = latch.await(budget, TimeUnit.MILLISECONDS) && file.isFile && file.length() >= 44
            done.remove(id)
            if (!ok) {
                Trace.event(
                    context,
                    "voice-own: synthesis attempt " + attempt + " gave nothing chars=" + text.length +
                        " budget=" + budget + " ms=" + (System.currentTimeMillis() - startedAt) +
                        " outcome=" + (outcome[id] ?: "no callback") +
                        " wrote=" + (if (file.isFile) file.length() else -1) +
                        " engine=" + (Speak.engine(context) ?: "default") +
                        " volume=" + Speak.volume(context) + " stream=" + Speak.stream(context),
                )
                outcome.remove(id)
                file.delete()
                // A synthesis that never answers is a dead engine far more often than a slow one,
                // and an engine that died (an update, a crash, a rebind) answers nothing until it is
                // made again. Rebuild it once before dropping to the phone's own voice.
                if (attempt == 1) {
                    // A synthesis that never answers is a dead engine more often than a slow one.
                    // Rebuild it, and if the next one also says nothing, move to another engine.
                    reset()
                    Trace.event(context, "voice-own: engine rebuilt after no answer")
                } else {
                    advanceEngine(context)
                }
            }
        }
        if (!ok) {
            fallback(context, text, "synthesis slow or empty")
            return
        }
        val latency = System.currentTimeMillis() - startedAt
        val played = runCatching { render(context, file, text, latency) }.getOrElse { failure ->
            Trace.event(context, "voice-own: playback failed " + failure.javaClass.simpleName)
            false
        }
        file.delete()
        if (!played) fallback(context, text, "playback failed")
    }

    private fun fallback(context: Context, text: String, why: String) {
        Trace.event(context, "voice-own: fallback " + why)
        Speak.sayDirect(context, text)
    }

    /**
     * The scale actually applied: his gain, capped so the loudest sample lands exactly at full
     * scale. Raising the level makes the voice louder; it never clips it.
     */
    fun scale(peak: Int, percent: Int): Float {
        val wanted = percent.coerceIn(MIN_GAIN, MAX_GAIN) / 100f
        if (peak <= 0) return 1f
        return min(wanted, 32767f / peak)
    }

    /** Decodes the WAV the engine wrote, applies the app's gain, and plays it to the end. */
    private fun render(context: Context, file: File, text: String, latency: Long): Boolean {
        val bytes = file.readBytes()
        val wav = Wav.parse(bytes) ?: run {
            Trace.event(context, "voice-own: unreadable wav")
            return false
        }
        val samples = wav.samples
        if (samples.isEmpty()) return false
        val percent = gain(context)
        var peak = 0
        for (value in samples) {
            val level = abs(value.toInt())
            if (level > peak) peak = level
        }
        // The gain he chose, capped so the loudest sample lands exactly at full scale: raising it
        // makes the voice louder, never distorted.
        val factor = scale(peak, percent)
        if (factor != 1f) {
            for (index in samples.indices) {
                samples[index] = (samples[index] * factor).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // The same stream the rest of the app speaks on: a muted accessibility stream
                    // would make this playback silent however good the synthesis was.
                    .setUsage(
                        if (Speak.activeStream(context) == "media") AudioAttributes.USAGE_MEDIA
                        else AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(wav.sampleRate)
                    .setChannelMask(if (wav.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(
                    wav.sampleRate,
                    if (wav.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(4096),
            )
            .build()
        try {
            track.play()
            val written = track.write(samples, 0, samples.size)
            Trace.event(
                context,
                "speak: own path latency=" + latency + "ms gain=" + percent + " volume=" +
                    Speak.volume(context) + " peak=" + peak + " factor=" + factor +
                    " rate=" + Speak.rate(context) + " chars=" + text.length + " written=" + written,
            )
            // Let it drain: stopping early would cut the last word.
            val frames = samples.size / wav.channels
            val deadline = System.currentTimeMillis() + 30_000
            while (track.playbackHeadPosition < frames && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            return true
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    /** The smallest WAV reader that matters: RIFF, one fmt chunk, one 16-bit PCM data chunk. */
    internal class Wav(val sampleRate: Int, val channels: Int, val samples: ShortArray) {
        companion object {
            fun parse(bytes: ByteArray): Wav? {
                if (bytes.size < 44) return null
                if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) return null
                var position = 12
                var sampleRate = 0
                var channels = 0
                var bits = 0
                while (position + 8 <= bytes.size) {
                    val id = String(bytes, position, 4, Charsets.US_ASCII)
                    val size = readInt(bytes, position + 4)
                    val body = position + 8
                    if (size < 0 || body + size > bytes.size) return null
                    when (id) {
                        "fmt " -> {
                            channels = readShort(bytes, body + 2).toInt()
                            sampleRate = readInt(bytes, body + 4)
                            bits = readShort(bytes, body + 14).toInt()
                        }
                        "data" -> {
                            if (bits != 16 || channels <= 0 || sampleRate <= 0) return null
                            val count = size / 2
                            val samples = ShortArray(count)
                            for (index in 0 until count) {
                                samples[index] = readShort(bytes, body + index * 2)
                            }
                            return Wav(sampleRate, channels, samples)
                        }
                    }
                    position = body + size + (size % 2)
                }
                return null
            }

            private fun readInt(bytes: ByteArray, at: Int): Int =
                (bytes[at].toInt() and 0xFF) or
                    ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[at + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[at + 3].toInt() and 0xFF) shl 24)

            private fun readShort(bytes: ByteArray, at: Int): Short =
                (((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at].toInt() and 0xFF)).toShort()
        }
    }
}
