package com.signal.receiver.util

import android.content.Context

/**
 * Audit round (high, spine#4): persistence for the [SignalClock] skew
 * offset — a tiny dedicated SharedPreferences file, deliberately NOT part
 * of SettingsStore (no DataStore machinery for two longs; the
 * bridge_telemetry pattern).
 *
 * WHY: the stale-ring / stale-lock guards in SignalHandler judge a
 * command's age from SignalClock.nowMs(). On a phone whose FCM is dead
 * (exactly the phone class those guards were built for — commands arrive
 * via the Firestore catch-up listener instead) the clock used to have NO
 * anchor at all and silently fell back to the local wall clock. A local
 * clock set >10 min ahead made every FRESH alarm/lock look stale; the
 * guard skipped it and the command never ran — permanently, because the
 * skip path marks the doc delivered.
 *
 * The offset (true wall time − local clock) is written whenever a LIVE
 * server sample anchors the clock (FCM sentTime via the onAnchorUpdated
 * hook, or the Worker's HTTP Date header via BridgeTransport's
 * interceptor) and restored at process start. Clock skew on these phones
 * is a stable wrong offset (auto-time off, dead RTC), so the last known
 * offset stays meaningful across boots; a live sample always supersedes
 * the restored estimate (see SignalClock.onServerTime).
 */
object SignalClockPersistence {

    private const val PREFS = "signal_clock"
    private const val KEY_OFFSET = "offset_ms"

    /** Only rewrite when the offset moved by at least this much — the hook
     *  fires on every FCM message / bridge response, and skew drifts in
     *  minutes-per-year. Also the in-memory guard so no SharedPreferences
     *  work happens on the hot path. */
    private const val MIN_DELTA_MS = 60_000L

    @Volatile private var lastWritten = Long.MIN_VALUE

    /** Restore the persisted offset into [SignalClock] (app startup). */
    fun restore(context: Context) {
        runCatching {
            val off = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_OFFSET, 0L)
            lastWritten = off
            if (off != 0L) SignalClock.onOffsetRestored(off)
        }
    }

    /** Persist the offset when it changed materially (the onAnchorUpdated
     *  hook). Called from arbitrary threads (FCM / OkHttp dispatchers);
     *  SharedPreferences.apply() is thread-safe and async. */
    fun persistIfChanged(context: Context, offsetMs: Long) {
        if (offsetMs == 0L) return
        if (kotlin.math.abs(offsetMs - lastWritten) < MIN_DELTA_MS) return
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_OFFSET, offsetMs).apply()
            lastWritten = offsetMs
        }
    }
}
