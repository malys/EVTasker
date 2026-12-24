package com.evsuite.tasker.util

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * When the current drive started, so a rule can ask how long it has lasted.
 *
 * Fed by the ignition transition the vehicle service already listens for, which is why the
 * duration costs no poll and no extra bind.
 *
 * Timed on [SystemClock.elapsedRealtime], never the wall clock. The head unit boots on its RTC
 * default (2019-01-01, see [WallClock]) and the ignition can come on before GPS or the network
 * correct it: a start stamped in 2019 and read in 2026 is a drive of seven years, and a
 * "driving for more than two hours" rule fired at switch-on. The monotonic clock does not jump.
 *
 * The start is also written to disk with the boot it belongs to, so a service restarted
 * mid-drive (an update, a crash) carries on counting instead of starting again from 0. That
 * is only sound because the clock is the boot clock: within one boot, the stored start and
 * the current reading are on the same scale, and the difference *is* the length of the drive.
 * A record from another boot, or of a drive already switched off, is never resumed.
 *
 * Not cleared at ignition-off. The rules that run *at* switch-off are exactly the ones that
 * want the drive's length, and clearing it there would leave them with nothing to read.
 */
object DriveClock {

    private const val PREFS = "ev_tasker_drive_clock"
    private const val KEY_BOOT = "boot_count"
    private const val KEY_STARTED = "started_elapsed_ms"
    private const val KEY_ENDED = "ended"

    @Volatile private var startedAtMs: Long? = null

    /** What was written at the last ignition transition. */
    internal data class Saved(val bootCount: Int, val startedAtMs: Long, val ended: Boolean)

    /** Called on the ignition-on transition. */
    fun start(nowMs: Long = SystemClock.elapsedRealtime()) {
        startedAtMs = nowMs
    }

    /** [start], recorded so a restart within this boot can [resume] it. */
    fun start(context: Context) {
        val now = SystemClock.elapsedRealtime()
        start(now)
        val boot = bootCount(context) ?: return
        prefs(context).edit()
            .putInt(KEY_BOOT, boot).putLong(KEY_STARTED, now).putBoolean(KEY_ENDED, false)
            .apply()
    }

    /**
     * Picks up the drive a previous process of this boot started, on the first RUN the service
     * sees. False when there is none to pick up: the caller then [start]s a new one.
     */
    // ponytail: a process killed mid-drive whose OFF it never saw resumes that drive at the
    // next RUN of the same boot (a head-unit suspend in between). Track the heartbeat gap
    // (PowerCycleStore) if that shows up in a bundle.
    fun resume(context: Context): Boolean {
        val started = resumable(saved(context), bootCount(context), SystemClock.elapsedRealtime())
            ?: return false
        startedAtMs = started
        return true
    }

    /** Called on the ignition-off transition: that drive is over and must not be resumed. */
    fun end(context: Context) {
        prefs(context).edit().putBoolean(KEY_ENDED, true).apply()
    }

    /** The start of the drive to resume, or null when [saved] is not this boot's open drive. */
    internal fun resumable(saved: Saved?, bootCount: Int?, nowMs: Long): Long? =
        saved?.takeIf { !it.ended && bootCount != null && it.bootCount == bootCount && it.startedAtMs <= nowMs }
            ?.startedAtMs

    /**
     * Minutes since the drive began, or null when no transition has been seen yet.
     *
     * Null rather than 0: a service that started on a car already running does not know when
     * the drive began, and answering 0 would make "driving for more than 20 minutes" false
     * for the whole trip.
     */
    fun minutes(nowMs: Long = SystemClock.elapsedRealtime()): Int? {
        val started = startedAtMs ?: return null
        return ((nowMs - started).coerceAtLeast(0L) / 60_000L).toInt()
    }

    /** Test seam. */
    fun reset() {
        startedAtMs = null
    }

    private fun saved(context: Context): Saved? {
        val p = prefs(context)
        if (!p.contains(KEY_BOOT) || !p.contains(KEY_STARTED)) return null
        return Saved(p.getInt(KEY_BOOT, -1), p.getLong(KEY_STARTED, 0L), p.getBoolean(KEY_ENDED, true))
    }

    /** Settings.Global.BOOT_COUNT (API 24+), null when the platform does not keep it. */
    private fun bootCount(context: Context): Int? =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
