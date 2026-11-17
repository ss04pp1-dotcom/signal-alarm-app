package com.signal.receiver.util

/**
 * v1.23.61 (audit round-07, idea 2 + idea 3) — THE CHANNEL TELEMETRY.
 *
 * Every bridge lane shipped since RT-C cures the same disease: the local
 * Firestore gRPC channel stalls SILENTLY (BD carrier / Wi-Fi NAT), the
 * direct write burns its whole budget, and the HTTPS bridge rescues it.
 * But all of that was INVISIBLE: the owner's CHECK could only see
 * lastSeen (kept fresh BY the bridge itself), so a phone that had been
 * living on the rescue lane for hours looked perfectly healthy — and
 * nobody could tell a one-off stall from a permanently degraded channel.
 *
 * This object counts, per process:
 *   [bridgeWrites]  every bridge POST that actually left the phone
 *                   (hooked in the ONE shared transport, BridgeTransport);
 *   [directStalls]  every detected direct-channel stall (a kick arming, a
 *                   bounded write timing out at a ladder gate);
 *   [kicks]         every Firestore channel kick that ran;
 *   [lastStallAt]   when the last stall was detected.
 *
 * The heartbeat reports the snapshot on the device doc as `btel`
 * ("stalls,bridgeWrites,lastStallEpochMs,kicks" — always < 64 chars), the
 * Worker's dev-bridge schema accepts exactly that one string, and the
 * owner's CHECK screen renders it as an honest channel line. A counter
 * reset happens only at process death — the numbers are cumulative for
 * the process lifetime, and [Snapshot.recentStall] (6 h window) is the
 * freshness signal.
 *
 * idea 3 (self-heal) rides the same counter: the heartbeat's direct write
 * path tracks CONSECUTIVE timeouts; two in a row kick the Firestore
 * channel proactively (before any user-facing ladder has to), and the
 * first direct success clears the streak.
 *
 * v1.23.66 (restart-safe fast lane): the last-stall STAMP now survives
 * process death. The 2026-11-16/17 field pattern: the BD-NAT disease is
 * PERMANENT on the kid phone, but aggressive ROM battery savers kill the
 * process several times a day — and every restart zeroed lastStallAt, so
 * the FIRST capture of every new process paid the full DIRECT_LADDER
 * (45 s stall + kick + 20 s stall + bridge ≈ 68 s) on a channel the dead
 * process had already proven dead. The heartbeat re-stamps only after
 * TWO consecutive ~15-min ticks, so the hole stayed open up to ~30 min
 * after every restart. [installPersistence] injects a load/save pair
 * (SignalApp wires it to a tiny SharedPreferences file); the stamp is
 * seeded on install and saved on every noteDirectStall. Counters stay
 * process-lifetime (they are diagnostics); ONLY the stamp is state the
 * fast lane keys on. The persisted stamp ages out through the planner's
 * own 20-min window — no cleanup needed.
 *
 * PURE COUNTERS ONLY (no Android imports) so the parse/format pair is
 * JVM-testable; the epoch calls are the single android-ish surface
 * (System.currentTimeMillis works on both).
 */
object BridgeTelemetry {

    private val bridgeWrites = java.util.concurrent.atomic.AtomicInteger(0)
    private val directStalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val kicks = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastStallAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** Consecutive heartbeat direct-write timeouts (the self-heal armer). */
    private val consecutiveHeartbeatStalls = java.util.concurrent.atomic.AtomicInteger(0)

    fun noteBridgeWrite() {
        bridgeWrites.incrementAndGet()
    }

    /** A direct Firestore path was detected as stalled (kick armed or a
     *  bounded ladder gate fired). */
    fun noteDirectStall() {
        directStalls.incrementAndGet()
        val stamp = System.currentTimeMillis()
        lastStallAt.set(stamp)
        // v1.23.66: keep the restart-safe copy fresh — the NEXT process
        // seeds its fast lane from this stamp (see installPersistence).
        persistStamp(stamp)
    }

    fun noteKick() {
        kicks.incrementAndGet()
    }

    /** The heartbeat's direct write timed out again — returns the NEW
     *  consecutive-stall count (the caller kicks at >= 2). */
    fun noteHeartbeatStall(): Int {
        noteDirectStall()
        return consecutiveHeartbeatStalls.incrementAndGet()
    }

    /** The heartbeat's direct write landed — the channel is alive again. */
    fun noteHeartbeatDirectSuccess() {
        consecutiveHeartbeatStalls.set(0)
    }

    // ------------------------------------------------------------------
    // v1.23.66 — the restart-safe stall stamp (injected persistence).
    // ------------------------------------------------------------------

    /** Best-effort disk saver injected by SignalApp (SharedPreferences).
     *  Null until [installPersistence] — production code paths never
     *  depend on it being present. */
    @Volatile private var saveStampHook: ((Long) -> Unit)? = null

    /**
     * Seed this process's stall memory from persistent storage. Called
     * ONCE from SignalApp.onCreate, BEFORE any ladder can run. Seed-only:
     * a persisted stamp NEVER overwrites a fresher in-memory one (the
     * process may have detected a stall before the install site ran —
     * CrashGuard-adjacent early paths cannot stall-detect today, but the
     * invariant is cheap and future-proof). Both hooks are optional; a
     * null loader (or a load failure) simply leaves memory-only behavior
     * — the v1.23.65 semantics, never worse.
     */
    fun installPersistence(loadStamp: (() -> Long?)?, saveStamp: ((Long) -> Unit)?) {
        saveStampHook = saveStamp
        if (loadStamp != null && lastStallAt.get() == 0L) {
            runCatching { loadStamp() }.getOrNull()?.let { persisted ->
                if (persisted > 0L) lastStallAt.set(persisted)
            }
        }
    }

    /** Best-effort persist of the stamp — never throws into a stall
     *  detector that runs inside sensitive ladders. */
    private fun persistStamp(stampMs: Long) {
        saveStampHook?.let { hook -> runCatching { hook(stampMs) } }
    }

    /**
     * v1.23.64 (the "captures still arrive slower" fix): did a direct-
     * channel stall land within the last [windowMs]? THE KID'S OWN
     * degraded-channel verdict — the same signal the owner's CHECK reads
     * off the device doc (via snapshot/recentStall's fixed 6 h display
     * window), but with the CALLER'S window so latency-critical ladders
     * can hold a much tighter one (ScreenshotService's fast upload lane
     * and SignalsListener's degraded pending poll both pass 20 min). Pure
     * (System.currentTimeMillis works on JVM) so it stays JVM-testable.
     */
    fun stalledRecently(windowMs: Long): Boolean {
        val last = lastStallAt.get()
        return last > 0L && System.currentTimeMillis() - last < windowMs
    }

    /**
     * v1.23.65 (captures-faster round 2): HOW LONG AGO the last detected
     * stall was — the age the capture upload ladders key their FAST lane
     * on. Null when nothing ever stalled this process. A NEGATIVE age
     * (the wall clock jumped backwards past the stamp) is tolerated the
     * same way [stalledRecently] tolerates it: the stall counts as fresh,
     * never as "aged out". Pure (the caller passes the clock) so the
     * JVM suite can pin it; [millisSinceLastStall] is the production
     * one-arg form.
     */
    fun millisSinceLastStall(nowMs: Long): Long? {
        val last = lastStallAt.get()
        return if (last > 0L) nowMs - last else null
    }

    /** Production form — see [millisSinceLastStall]. */
    fun millisSinceLastStall(): Long? =
        millisSinceLastStall(System.currentTimeMillis())

    /** TEST-ONLY: zero every counter (the object is a process-lifetime
     *  singleton in production; tests need a clean slate per case). Also
     *  detaches the injected persistence so one test's hooks can never
     *  leak into the next case. */
    fun resetForTests() {
        bridgeWrites.set(0)
        directStalls.set(0)
        kicks.set(0)
        lastStallAt.set(0L)
        consecutiveHeartbeatStalls.set(0)
        saveStampHook = null
    }

    /** The wire form for the device doc's btel field. */
    fun snapshot(): String =
        directStalls.get().toString() + "," +
            bridgeWrites.get() + "," +
            lastStallAt.get() + "," +
            kicks.get()

    /** One parsed row of [snapshot]. */
    data class Snapshot(
        val stalls: Int,
        val bridgeWrites: Int,
        val lastStallAtMs: Long,
        val kicks: Int,
    ) {
        /** A stall inside the last 6 h marks the channel as currently
         *  degraded; older stalls are history, not state. */
        fun recentStall(nowMs: Long): Boolean =
            lastStallAtMs > 0L && nowMs - lastStallAtMs < 6 * 60 * 60 * 1000L
    }

    /**
     * PURE — the parse half of the wire pair (JVM-tested). Null on any
     * shape deviation; negative counts are clamped away rather than
     * trusted. `1,0,0,0` (stalled once, never needed the bridge) parses
     * fine — a single transient stall is not a degraded channel by
     * itself, [Snapshot.recentStall] carries that judgment.
     */
    fun parse(raw: String?): Snapshot? {
        if (raw == null) return null
        val parts = raw.split(",")
        if (parts.size != 4) return null
        val stalls = parts[0].toIntOrNull() ?: return null
        val writes = parts[1].toIntOrNull() ?: return null
        val last = parts[2].toLongOrNull() ?: return null
        val kicks = parts[3].toIntOrNull() ?: return null
        if (stalls < 0 || writes < 0 || last < 0L || kicks < 0) return null
        return Snapshot(stalls, writes, last, kicks)
    }
}
