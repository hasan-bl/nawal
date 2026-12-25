package com.basira.phone

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Where a description comes from.
 *
 * Auto is the mode he asked for and the mode he never has to think about: the cloud when a network
 * actually answers, the phone when it does not, and nothing said about the attempt either way. The
 * choice is a pure function so it can be tested off a phone.
 */
object Describe {

    const val AUTO = "auto"
    const val CLOUD = "cloud"
    const val DEVICE = "device"

    /** One and a half seconds: a network that has not answered by then is not worth waiting for. */
    const val PROBE_MS = 1500L

    private const val ONLINE_FOR_MS = 60_000L
    private const val OFFLINE_FOR_MS = 20_000L

    private const val KEY_MODE = "describe_mode"
    private const val KEY_QUOTA_DAY = "cloud_quota_day"

    fun mode(context: Context): String = normalize(prefs(context).getString(KEY_MODE, null))

    fun setMode(context: Context, value: String) {
        val clean = normalize(value)
        prefs(context).edit().putString(KEY_MODE, clean).apply()
        Trace.event(context, "describe: mode=" + clean)
    }

    /** Anything unexpected is auto: the mode that needs no decision from him. */
    fun normalize(value: String?): String = if (value == CLOUD || value == DEVICE) value else AUTO

    /**
     * Which side describes this frame.
     *
     * A phone without the model is never the answer: if the cloud is the only thing that can
     * describe, it is tried even when the probe said there is no network, because the probe can be
     * wrong and a wrong "offline" must not cost him a description.
     */
    fun choose(mode: String, online: Boolean, quotaSpent: Boolean, modelReady: Boolean): String = when {
        mode == DEVICE -> DEVICE
        mode == CLOUD -> CLOUD
        quotaSpent -> if (modelReady) DEVICE else CLOUD
        online -> CLOUD
        else -> if (modelReady) DEVICE else CLOUD
    }

    @Volatile private var onlineAt = 0L
    @Volatile private var offlineAt = 0L

    /** Is there a network that answers? Measured with a short call, not read off the radio. */
    fun online(context: Context): Boolean {
        val now = System.currentTimeMillis()
        if (offlineAt > 0 && now - offlineAt < OFFLINE_FOR_MS) return false
        if (onlineAt > 0 && now - onlineAt < ONLINE_FOR_MS) return true
        val reachable = probe()
        if (reachable) onlineAt = now else offlineAt = now
        Trace.mark(context, "describe: probe online=" + reachable)
        return reachable
    }

    private fun probe(): Boolean = runCatching {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(PROBE_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PROBE_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
        val request = okhttp3.Request.Builder().url(Net.BASE + "/nawal/version.json").get().build()
        client.newCall(request).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    fun cloudAnswered() {
        onlineAt = System.currentTimeMillis()
        offlineAt = 0L
    }

    /**
     * The cloud refused. A quota answer turns the cloud off for the rest of the day, and that is
     * the one change worth one sentence: the descriptions will come from the phone now.
     */
    fun cloudFailed(context: Context, code: Int): String? {
        if (code == 429 || code == 403) {
            val day = day()
            val said = prefs(context).getString(KEY_QUOTA_DAY, "") == day
            prefs(context).edit().putString(KEY_QUOTA_DAY, day).apply()
            Trace.event(context, "describe: cloud quota spent code=" + code + " said=" + said)
            return if (said) null else "خلصت حصة الوصف على الإنترنت اليوم، وسأصف على الجهاز حتى تتجدد."
        }
        offlineAt = System.currentTimeMillis()
        return null
    }

    /** True when the cloud is off until tomorrow because its quota was spent. */
    fun quotaSpent(context: Context): Boolean = prefs(context).getString(KEY_QUOTA_DAY, "") == day()

    private fun day(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
}
