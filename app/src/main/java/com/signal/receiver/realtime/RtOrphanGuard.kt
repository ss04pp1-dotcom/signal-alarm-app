package com.signal.receiver.realtime

/**
 * v1.23.53 (RT-B): the kid-side session bound that REPLACED the hard
 * 10-minute cap ("10 minute por automatic off hoye jay" — the owner's own
 * words, and the single biggest complaint about realtime).
 *
 * The old cap ended EVERY session at 10 minutes, including one the owner
 * was actively watching. The guard ends a session only when the LINK has
 * been dead for [graceMs] continuously — which no healthy, rebuilding or
 * self-healing link ever is:
 *
 *  - a relay-only retry rebuild takes ~15 s give-up + offer + ≤35 s connect;
 *  - ICE consent expiry surfaces as DISCONNECTED ~30 s before FAILED, and
 *    continual gathering can still rescue the same pair;
 *  - a WiFi hand-off self-heals inside seconds.
 *
 * [graceMs] (3 min) clears all of those with margin, so the only sessions
 * it ends are genuinely orphaned ones: the owner's phone died without
 * writing a terminal status (battery pull, crash, plane mode) and the pc
 * went down with nobody left on the other end. Without ANY bound such a
 * session would hold the mic/camera hot and the CPU awake forever.
 *
 * The [neverConnectedBeltMs] belt is the backstop for a session that never
 * reached CONNECTED and whose own honest watchdogs (kid answer watchdog
 * ~45 s, owner connect deadline 35 s, relay retry ~95 s total) all somehow
 * leaked — "no cap" must never mean "a stuck connecting session holds the
 * mic forever".
 *
 * Pure and clock-injected so the exact verdicts are JVM-testable — the
 * service feeds it engine state transitions and ticks it every 30 s:
 *
 *      val guard = RtOrphanGuard(graceMs, beltMs) { SystemClock.elapsedRealtime() }
 *      guard.onSessionStart()
 *      engine "connected"  -> guard.onLinkUp()
 *      engine "disconnected"/"failed"/"closed" -> guard.onLinkDown()
 *      every 30 s          -> guard.tick()   // null = keep streaming
 *
 * Thread-safe: the engine delivers state on WebRTC native threads while
 * the tick loop runs on Dispatchers.IO.
 */
class RtOrphanGuard(
    private val graceMs: Long,
    private val neverConnectedBeltMs: Long,
    private val clock: () -> Long,
) {
    /** Epoch (clock units) when the link last went down; -1 = link up. */
    private var linkDownSince = -1L

    /** Epoch when the session started; -1 = not started. */
    private var startedAt = -1L

    /** Has this session EVER reached CONNECTED? */
    @Volatile
    var everConnected: Boolean = false
        private set

    /** Called once at session start (arms the never-connected belt). */
    @Synchronized
    fun onSessionStart() {
        startedAt = clock()
    }

    /** Engine reached CONNECTED — clears any running dead-clock. */
    @Synchronized
    fun onLinkUp() {
        everConnected = true
        linkDownSince = -1L
    }

    /** Engine left CONNECTED (disconnected / failed / closed). Idempotent:
     *  only the FIRST fall starts the clock; flapping does not reset it. */
    @Synchronized
    fun onLinkDown() {
        if (linkDownSince < 0L) linkDownSince = clock()
    }

    /**
     * The periodic verdict. Null = keep streaming. Non-null = end the
     * session; the returned key maps to the owner-facing sentence in
     * RealtimeService.friendlyEndReason.
     *   "link_dead"       — the link was down for the whole grace window.
     *   "never_connected" — setup never completed inside the belt window.
     */
    @Synchronized
    fun tick(): String? {
        val now = clock()
        if (linkDownSince >= 0L && now - linkDownSince >= graceMs) {
            return "link_dead"
        }
        if (!everConnected && startedAt >= 0L &&
            now - startedAt >= neverConnectedBeltMs
        ) {
            return "never_connected"
        }
        return null
    }
}
