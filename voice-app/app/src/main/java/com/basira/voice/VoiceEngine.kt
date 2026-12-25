package com.basira.voice

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/**
 * Nawal Voice: an Arabic on-device speech engine for the whole phone.
 *
 * Any app that asks the system for Arabic speech can pick it, including Jieshuo and Basira. It
 * speaks with Piper's ar_JO-kareem-medium through sherpa-onnx, needs no connection once the voice is
 * downloaded, and never reports success without audio.
 */
class VoiceEngine : TextToSpeechService() {
    private var tts: OfflineTts? = null
    private var loadedScale = 0f

    override fun onCreate() {
        super.onCreate()
        Thread {
            runCatching { load(DEFAULT_SCALE) }.onFailure { failure ->
                lastError = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(120)
            }
        }.start()
    }

    override fun onDestroy() {
        runCatching { tts?.free() }
        tts = null
        super.onDestroy()
    }

    override fun onGetLanguage(): Array<String> = arrayOf("ara", "SAU", "")

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val language = lang?.lowercase() ?: return TextToSpeech.LANG_NOT_SUPPORTED
        if (language != "ar" && language != "ara") return TextToSpeech.LANG_NOT_SUPPORTED
        if (!ModelStore.ready(this)) return TextToSpeech.LANG_MISSING_DATA
        return when (country?.uppercase()) {
            "SA" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            "JO" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_AVAILABLE
        }
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        onIsLanguageAvailable(lang, country, variant)

    override fun onStop() {
        // Nothing is queued here: each request is synthesized and handed back in one go.
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (!ModelStore.ready(this)) {
            callback.error()
            return
        }
        // The system's rate maps onto Piper's length scale: a faster rate is a shorter scale.
        // speechRate is a percentage: 100 is the system default.
        val rate: Float = if (request.speechRate > 0) request.speechRate / 100f else 1.0f
        val raw = DEFAULT_SCALE / rate
        val scale = if (raw < 0.2f) 0.2f else if (raw > 1.0f) 1.0f else raw
        val engine = load(scale)
        if (engine == null) {
            callback.error()
            return
        }
        val text = request.charSequenceText?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            callback.error()
            return
        }
        val audio = runCatching { engine.generate(text, sid = 0, speed = 1.0f) }.getOrNull()
        if (audio == null || audio.samples.isEmpty()) {
            callback.error()
            return
        }
        val sampleRate = audio.sampleRate
        val pcm = ShortArray(audio.samples.size) { index ->
            (audio.samples[index].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        val bytes = ByteArray(pcm.size * 2)
        for (index in pcm.indices) {
            val value = pcm[index].toInt()
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        val started = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
        if (started != TextToSpeech.SUCCESS) {
            callback.error()
            return
        }
        val max = callback.maxBufferSize
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(max, bytes.size - offset)
            val result = callback.audioAvailable(bytes, offset, count)
            if (result != TextToSpeech.SUCCESS) {
                callback.error()
                return
            }
            offset += count
        }
        callback.done()
    }

    /** Loads the engine for one speed, and reloads it when the speed changes. */
    private fun load(scale: Float): OfflineTts? {
        tts?.let { if (loadedScale == scale) return it }
        tts?.let { runCatching { it.free() } }
        tts = null
        if (!ModelStore.ready(this)) {
            lastError = "النموذج غير موجود على التخزين"
            return null
        }
        val built = runCatching {
            OfflineTts(
                config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = ModelStore.onnx(this).absolutePath,
                            tokens = File(ModelStore.dir(this), "tokens.txt").absolutePath,
                            dataDir = File(ModelStore.dir(this), "espeak-ng-data").absolutePath,
                            lengthScale = scale,
                        ),
                        numThreads = 2,
                        provider = "cpu",
                    ),
                ),
            )
        }.getOrElse { failure ->
            lastError = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(120)
            null
        }
        if (built != null) {
            tts = built
            loadedScale = scale
        }
        return built
    }

    companion object {
        const val DEFAULT_SCALE = 0.35f

        /** The last thing that went wrong, in words, for the diagnostics screen. */
        @Volatile
        var lastError: String = ""
    }
}
