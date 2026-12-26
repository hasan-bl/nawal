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
    private const val KEY_BLOCKED_UNTIL = "quota_blocked_until"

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

    /**
     * Which side describes a screen.
     *
     * One shot is the moment he wants the best answer on a still image, so it goes to the cloud
     * whenever a network answers, whatever the general switch says. The repeat is not that moment:
     * it follows the switch exactly, and when the switch says the phone it never touches the
     * network and never says a word about a quota.
     */
    fun screenSide(
        mode: String,
        online: Boolean,
        quotaSpent: Boolean,
        modelReady: Boolean,
        single: Boolean,
    ): String {
        if (!single) return choose(mode, online, quotaSpent, modelReady)
        if (online && !quotaSpent) return CLOUD
        return if (modelReady) DEVICE else CLOUD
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
            blockQuota(context)
            Trace.event(context, "describe: cloud quota spent code=" + code)
            val line = once(context, "quota", "خلصت حصة الوصف على الإنترنت اليوم، وسأصف على الجهاز حتى تتجدد.")
            return line.ifBlank { null }
        }
        offlineAt = System.currentTimeMillis()
        return null
    }

    /**
     * The reason the phone is describing, said once per day per reason and never again.
     *
     * He heard the quota sentence on every shot. A reason is worth saying the first time it changes
     * how the app behaves, and after that it is noise in front of the description he asked for.
     */
    fun once(context: Context, key: String, line: String): String {
        val day = day()
        val saidKey = "said_" + key
        if (prefs(context).getString(saidKey, "") == day) {
            val count = prefs(context).getInt("suppressed_" + key, 0) + 1
            prefs(context).edit().putInt("suppressed_" + key, count).apply()
            Trace.mark(context, "describe: why held back key=" + key + " n=" + count)
            return ""
        }
        prefs(context).edit().putString(saidKey, day).apply()
        Trace.event(context, "describe: why said key=" + key + " day=" + day)
        return line
    }

    /**
     * True only while the recorded block still covers now.
     *
     * A flag with no end time is a flag that lies the next morning: the block is stored as the
     * instant it ends, and a block whose instant has passed is not a block at all.
     */
    fun blockedNow(now: Long, blockedUntil: Long): Boolean = blockedUntil > now

    /** The next local midnight after [now], as epoch milliseconds. */
    fun midnightAfter(now: Long): Long {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeInMillis = now
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
        calendar.set(java.util.Calendar.MINUTE, 0)
        calendar.set(java.util.Calendar.SECOND, 0)
        calendar.set(java.util.Calendar.MILLISECOND, 0)
        calendar.add(java.util.Calendar.DAY_OF_YEAR, 1)
        return calendar.timeInMillis
    }

    /** True when the cloud is off because its quota was spent and the block has not expired. */
    fun quotaSpent(context: Context): Boolean {
        val until = prefs(context).getLong(KEY_BLOCKED_UNTIL, 0L)
        val blocked = blockedNow(System.currentTimeMillis(), until)
        Trace.mark(
            context,
            "describe: quota flag until=" + until + " now=" + System.currentTimeMillis() + " blocked=" + blocked,
        )
        return blocked
    }

    /** Records that the cloud is off until the next local midnight. */
    fun blockQuota(context: Context) {
        val until = midnightAfter(System.currentTimeMillis())
        prefs(context).edit().putLong(KEY_BLOCKED_UNTIL, until).apply()
        Trace.event(context, "describe: quota blocked until=" + until + " day=" + day())
    }

    private fun day(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
}
