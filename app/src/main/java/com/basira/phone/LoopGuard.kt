package com.basira.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * The two reasons the continuous description stops itself: a phone getting hot, and a camera
 * looking at a pocket.
 *
 * A loop that talks every few seconds is the heaviest thing this app does, and the two ways it can
 * go wrong are silent: the phone cooks, or it describes the inside of a pocket for an hour. Both
 * are measured, both stop the work rather than only the speech, and both say one short line so a
 * stop is never a mystery.
 */
object Heat {

    /**
     * Where the loop stops. A battery held at 45 and up ages fast, and the maker's own thermal
     * limits start to throttle the camera and the model there; 44 keeps a margin below them.
     */
    const val STOP_C = 44.0

    /** Where it comes back: three degrees below the stop, because one degree is noise, not cooling. */
    const val RESUME_C = 41.0

    /** And not before a minute has passed, so a short pause cannot become a stutter. */
    const val RESUME_AFTER_MS = 60_000L

    /** The battery is read this often, not with every frame: a temperature does not move that fast. */
    const val CHECK_MS = 30_000L

    /** A warning is not repeated before this. */
    const val WARN_GAP_MS = 300_000L

    /** Battery temperature in Celsius, or null when the phone will not say. */
    fun celsius(context: Context): Double? {
        val fromBattery = runCatching {
            val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            if (tenths == Int.MIN_VALUE) null else tenths / 10.0
        }.getOrNull()
        // The sticky battery broadcast is the only public source of battery temperature:
        // BatteryManager has no public temperature property.
        return fromBattery?.takeIf { it > 0.0 }
    }
}

/** The dark frame that means the phone is covered, not that the room is dim. */
object Dark {
    /** Mean brightness below this is a pocket, a bag, or a hand over the lens. */
    const val COVERED_LEVEL = 12

    /** This many frames in a row before the loop accepts that it is covered. */
    const val FRAMES = 3

    /** And it says so only after this long, so a passing shadow is not a sentence. */
    const val SAY_AFTER_MS = 5_000L
}

/**
 * The state of one loop. One instance per loop; it keeps its own clock and its own reasons.
 */
class LoopGuard(private val context: Context, private val say: (String) -> Unit) {

    private var lastHeatCheck = 0L
    private var heatPausedAt = 0L
    private var lastHeatLine = 0L
    private var darkStreak = 0
    private var darkSince = 0L
    private var covered = false

    /** True when the loop must not take a frame at all: the camera itself is the heat. */
    fun heatSkip(now: Long = System.currentTimeMillis()): Boolean {
        if (lastHeatCheck == 0L || now - lastHeatCheck >= Heat.CHECK_MS) {
            lastHeatCheck = now
            val celsius = Heat.celsius(context)
            if (celsius != null) {
                val hot = celsius >= Heat.STOP_C
                if (hot && heatPausedAt == 0L) {
                    heatPausedAt = now
                    Trace.event(context, "loop: paused reason=thermal temp=" + celsius)
                    if (now - lastHeatLine >= Heat.WARN_GAP_MS) {
                        lastHeatLine = now
                        say("سخن الجهاز، وقفت شوي")
                    }
                } else if (!hot && celsius <= Heat.RESUME_C && heatPausedAt != 0L &&
                    now - heatPausedAt >= Heat.RESUME_AFTER_MS
                ) {
                    heatPausedAt = 0L
                    Trace.event(context, "loop: resumed reason=thermal-cooled temp=" + celsius)
                    say("رجعت")
                }
            }
        }
        return heatPausedAt != 0L
    }

    /**
     * Called with the brightness of every frame that was taken. True means: do not describe this
     * one, the camera is looking at nothing. Coming back costs no words.
     */
    fun covered(mean: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (mean < Dark.COVERED_LEVEL) {
            darkStreak++
            if (darkStreak == 1) darkSince = now
            if (darkStreak >= Dark.FRAMES && !covered) {
                covered = true
                Trace.event(context, "loop: paused reason=dark mean=" + mean)
            }
            if (covered && now - darkSince >= Dark.SAY_AFTER_MS) {
                say("الشاشة مغطاة، وقفت")
                darkSince = now + 3_600_000L
            }
            return covered || darkStreak >= Dark.FRAMES
        }
        if (covered || darkStreak > 0) {
            Trace.event(context, "loop: resumed reason=light mean=" + mean)
        }
        covered = false
        darkStreak = 0
        darkSince = 0L
        return false
    }
}
