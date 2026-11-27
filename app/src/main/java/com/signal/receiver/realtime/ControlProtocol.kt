package com.signal.receiver.realtime

import com.signal.receiver.ui.control.RecordedStep
import com.signal.receiver.ui.control.UnlockGestureStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.22.0 SCREEN CONTROL — the owner->kid control vocabulary that rides the
 * realtime session's existing WebRTC DataChannel (the same "rt" channel that
 * already carries screen JPEG frames kid->owner and camswap/ping text).
 *
 * Owner -> kid  (text message "ctl:" + compact JSON):
 *   {"t":"tap","n":1,"x":0.5,"y":0.31}
 *   {"t":"swipe","n":2,"x1":0.1,"y1":0.9,"x2":0.9,"y2":0.1,"d":300}
 *   {"t":"path","n":3,"p":[[0.28,0.82],[0.5,0.86],[0.72,0.82]],"d":700}
 *   {"t":"key","n":4,"k":"home"}
 *
 *   v1.23.86 (the "touch kore phone control aro advance koro" round)
 *   — three ADVANCED TOUCH primitives. A plain injected tap cannot
 *   express them (a real double-tap needs both presses inside the
 *   system's ~300 ms window — two network round-trips over a relay
 *   never fit it; a long-press needs the finger DOWN for 400+ ms; a
 *   pinch needs two synchronous fingers), so they ride as their own
 *   commands and the kid injects the full gesture atomically:
 *   {"t":"long","n":5,"x":0.5,"y":0.31,"d":650}   long-press (d = hold)
 *   {"t":"dtap","n":6,"x":0.5,"y":0.31}           double tap
 *   {"t":"pinch","n":7,"x":0.5,"y":0.5,"s":1,"d":350}  pinch; s=1
 *                          spreads two fingers OUT (zoom in), s=-1
 *                          brings them TOGETHER (zoom out), centered on x/y
 *
 * v1.23.31: "bright" joins KEYS — not a navigation action but the
 * AUTO-UNLOCK brighten (the owner replayed the unlock trail; the kid
 * drops its near-black overlay and swaps the dim wake lock for a
 * bright one, so the feed shows the unlocked phone at NORMAL
 * brightness — “আবার ব্ল্যাক স্ক্রিন থেকে ভালোভাবে স্ক্রিন চলে আসবে”).
 * It acks Ok/Failed(no_control_session) exactly like a key.
 *
 * All coordinates are NORMALIZED (0.0-1.0) against the kid phone's real
 * display, so the owner's feed size / aspect ratio on their screen never
 * matters — the kid maps them onto its own real pixels at dispatch time.
 *
 * Kid -> owner acks (text):
 *   ctl_ok:{n}            the gesture completed / the key action ran
 *   ctl_cancel:{n}        the gesture was interrupted (a newer gesture
 *                         automatically cancels the in-flight one — normal
 *                         during fast sequences, the owner simply re-sends)
 *   ctl_fail:{n}:{reason} honest refusal — display dark, dispatch refused,
 *                         lock needs Android 9, unknown key, bad message
 *
 * Kid -> owner session-level instant error (not tied to a command):
 *   ctrlerr:{reason}      e.g. the display refused to light for the session
 *
 * v1.23.27 UNLOCK RECORDS PULL (kid->owner data, over the same lanes):
 *   ctl:{"t":"ugpull","n":5}   the owner asks for the unlock trails the
 *                              kid phone's lock screen recorded
 *                              (see UnlockRecorder — every keyguard tap
 *                              the accessibility service observed, with
 *                              positions + pacing)
 *   ugrec:{json}              zero or more chunk messages, each carrying a
 *                              slice of one saved recording
 *   ctl_ok:{n}                after the last chunk — the pull is complete
 *                              (the owner counts the ugrec-delivered
 *                              gestures it assembled; 0 = nothing
 *                              recorded on that phone yet, which is an
 *                              honest empty answer, not an error)
 *
 * DELIBERATELY NO TEXT-INJECTION COMMAND: AccessibilityNodeInfo text
 * actions would need canRetrieveWindowContent (reading the screen's text
 * content), which this app's accessibility service has never requested and
 * never will. Typing happens the honest way — the owner watches the feed
 * and taps the keyboard keys, exactly like a hand would.
 *
 * Pure Kotlin + org.json only — unit-testable on the JVM.
 */
object ControlProtocol {

    /** Owner->kid messages ride the channel with this prefix. */
    const val MSG_PREFIX = "ctl:"

    /** A malformed/garbage command must never balloon the channel. */
    const val MAX_COMMAND_JSON = 2048

    /** Path strokes: enough points for a complex pattern, never a flood. */
    const val MIN_PATH_POINTS = 2
    const val MAX_PATH_POINTS = 64

    // ------------------------------------------------------------ v1.23.27

    /** Owner->kid: ask the kid phone for its recorded unlock trails. */
    const val PULL_TYPE = "ugpull"

    /** Kid->owner: one chunk of one recorded unlock trail. */
    const val REC_PREFIX = "ugrec:"

    /**
     * Hard char ceiling for ONE ugrec message. A full 64-step trail of
     * 64-point path strokes is ~40 KB of JSON worst case — far beyond the
     * old 12 KB cap, so a LEGAL trail's chunks were silently unparseable
     * at the owner and the pull "succeeded" with zero gestures. The cap
     * exists so a malformed/hostile peer can never balloon the channel
     * parse; [encodeUgrec] now also ADAPTIVELY shrinks its steps-per-chunk
     * (see [UGREC_WIRE_TARGET]) so an honest encoder can never emit a
     * line an owner would reject.
     */
    const val MAX_UGREC_JSON = 48_000

    /** Steps per ugrec chunk — small messages survive lossy links. */
    const val UGREC_CHUNK_STEPS = 16

    /**
     * v1.23.52 (realtime audit UG-3): the per-chunk size the ENCODER aims
     * for. Deliberately UNDER the old owner's 12 KB parse cap so a new
     * kid streaming to an OLD owner still gets every chunk through:
     * adaptive chunking halves the step count (16 -> 8 -> 4 -> 2 -> 1)
     * until the encoded line fits. A single step (worst ~2.5 KB) always
     * fits, so no legal gesture can fail to encode.
     */
    const val UGREC_WIRE_TARGET = 11_000

    /** Stroke duration bounds (ms) for swipes and path draws. */
    const val MIN_DURATION_MS = 40L
    const val MAX_DURATION_MS = 10_000L

    /** v1.23.86: long-press hold bounds (ms) — a context-menu press is
     *  ~500-700 ms; the floor clears a plain tap, the ceiling keeps a
     *  replay from wedging the UI for seconds. */
    const val MIN_LONG_MS = 400L
    const val MAX_LONG_MS = 2_000L

    /** v1.23.86: the default long-press hold when a sender omits "d". */
    const val DEFAULT_LONG_MS = 650L

    /** v1.23.86: pinch stroke duration bounds (ms). */
    const val MIN_PINCH_MS = 150L
    const val MAX_PINCH_MS = 1_200L

    /** v1.23.86: the default pinch duration when a sender omits "d". */
    const val DEFAULT_PINCH_MS = 350L

    /** The navigation keys the kid can run as global actions. v1.23.31:
     *  "bright" is the AUTO-UNLOCK un-dim (handled by RealtimeService,
     *  not a global action — see ScreenshotService.runKey). v1.23.64:
     *  "dim" is its pair — the owner's stealth button (the near-black
     *  display treatment, held until "bright" or the session ends;
     *  also RealtimeService's, not a global action — both ack
     *  Failed(no_control_session) when no control session is live).
     *  v1.23.64: the v1.23.63 "arm" (BLACKOUT) key is RETIRED with the
     *  whole feature — pinned out by test. */
    val KEYS = setOf("home", "back", "recents", "lock", "notifs", "bright", "dim")

    sealed class Command {
        abstract val seq: Long

        data class Tap(
            override val seq: Long,
            val nx: Double,
            val ny: Double,
        ) : Command()

        data class Swipe(
            override val seq: Long,
            val nx1: Double,
            val ny1: Double,
            val nx2: Double,
            val ny2: Double,
            val durationMs: Long,
        ) : Command()

        data class Path(
            override val seq: Long,
            val points: List<Pt>,
            val durationMs: Long,
        ) : Command()

        data class Key(
            override val seq: Long,
            val action: String,
        ) : Command()

        /**
         * v1.23.86: a LONG-PRESS at (nx, ny) held for [durationMs] —
         * context menus, app-icon shortcuts, text-selection starts.
         */
        data class LongPress(
            override val seq: Long,
            val nx: Double,
            val ny: Double,
            val durationMs: Long,
        ) : Command()

        /**
         * v1.23.86: a DOUBLE TAP at (nx, ny) — zoom in maps / photos,
         * text selection. Both presses are injected inside one gesture,
         * so the system's double-tap window always catches them (two
         * separate tap commands over a relay never fit inside it).
         */
        data class DTap(
            override val seq: Long,
            val nx: Double,
            val ny: Double,
        ) : Command()

        /**
         * v1.23.86: a two-finger PINCH centered on (nx, ny) over
         * [durationMs] — [spread] true = fingers move apart (zoom in),
         * false = together (zoom out).
         */
        data class Pinch(
            override val seq: Long,
            val nx: Double,
            val ny: Double,
            val spread: Boolean,
            val durationMs: Long,
        ) : Command()

        /**
         * v1.23.27: the owner wants the kid phone's recorded unlock
         * trails. Not a gesture — handled by the service, not the
         * injector: the kid streams its saved recordings back as ugrec
         * chunks and acks ctl_ok when the last one is on the wire.
         */
        data class PullRecords(override val seq: Long) : Command()

        /**
         * v1.23.52 (realtime audit UG-2): the owner asks "is the phone
         * actually on its keyguard lock screen?" before replaying an
         * unlock trail. The kid acks Ok when keyguard-locked and
         * Failed("not_locked") when it is not — typing a PIN trail on an
         * UNLOCKED phone lands the digits in whatever app is open.
         * Old kids that do not know the command answer
         * Failed("bad_message") (their parse rejects it), so the owner
         * treats ONLY the explicit not_locked as a blocker.
         */
        data class LockQuery(override val seq: Long) : Command()
    }

    /** One normalized point of a path stroke. */
    data class Pt(val nx: Double, val ny: Double)

    sealed class Ack {
        object Ok : Ack()
        object Cancelled : Ack()
        data class Failed(val reason: String) : Ack()
    }

    // ------------------------------------------------------------ owner->kid

    /**
     * Parse one control command JSON (the payload AFTER "ctl:").
     * Null on anything malformed — wrong type, out-of-range coordinates,
     * missing fields, oversized input. Callers treat null as "ack
     * bad_message and move on"; a garbage message must never kill the
     * session.
     */
    fun parseCommand(json: String?): Command? {
        if (json == null) return null
        if (json.length > MAX_COMMAND_JSON) return null
        return runCatching {
            val o = JSONObject(json)
            val seq = o.getLong("n")
            if (seq < 1) return null
            when (o.optString("t")) {
                "tap" -> {
                    val nx = o.getDouble("x"); val ny = o.getDouble("y")
                    if (!inUnit(nx) || !inUnit(ny)) return null
                    Command.Tap(seq, nx, ny)
                }
                "swipe" -> {
                    val x1 = o.getDouble("x1"); val y1 = o.getDouble("y1")
                    val x2 = o.getDouble("x2"); val y2 = o.getDouble("y2")
                    // v1.23.77 (deep-audit B-4): a missing "d" rejects — see
                    // [durationOr].
                    val d = durationOr(o) ?: return null
                    if (!inUnit(x1) || !inUnit(y1) || !inUnit(x2) || !inUnit(y2)) return null
                    Command.Swipe(seq, x1, y1, x2, y2, d)
                }
                "path" -> {
                    val arr = o.getJSONArray("p")
                    if (arr.length() < MIN_PATH_POINTS || arr.length() > MAX_PATH_POINTS) return null
                    val pts = ArrayList<Pt>(arr.length())
                    for (i in 0 until arr.length()) {
                        val pair = arr.getJSONArray(i)
                        val nx = pair.getDouble(0); val ny = pair.getDouble(1)
                        if (!inUnit(nx) || !inUnit(ny)) return null
                        pts.add(Pt(nx, ny))
                    }
                    // v1.23.77 (deep-audit B-4): same missing-"d" reject.
                    Command.Path(seq, pts, durationOr(o) ?: return null)
                }
                "key" -> {
                    val k = o.optString("k")
                    if (k !in KEYS) return null
                    Command.Key(seq, k)
                }
                // v1.23.86 advanced touch — see the protocol header. The
                // long-press "d" defaults (old senders / the store's older
                // recorded trails) instead of rejecting: the hold bounds
                // clamp it either way, and a MISSING d on long/pinch is a
                // legal sender choice, not the malformed-swipe shape the
                // v1.23.77 B-4 rule rejects (that rule is about strokes
                // whose timing the owner DID express).
                "long" -> {
                    val nx = o.getDouble("x"); val ny = o.getDouble("y")
                    if (!inUnit(nx) || !inUnit(ny)) return null
                    Command.LongPress(
                        seq, nx, ny,
                        o.optLong("d", DEFAULT_LONG_MS)
                            .coerceIn(MIN_LONG_MS, MAX_LONG_MS),
                    )
                }
                "dtap" -> {
                    val nx = o.getDouble("x"); val ny = o.getDouble("y")
                    if (!inUnit(nx) || !inUnit(ny)) return null
                    Command.DTap(seq, nx, ny)
                }
                "pinch" -> {
                    val nx = o.getDouble("x"); val ny = o.getDouble("y")
                    if (!inUnit(nx) || !inUnit(ny)) return null
                    val s = o.optInt("s", 1)
                    if (s != 1 && s != -1) return null
                    Command.Pinch(
                        seq, nx, ny, spread = s == 1,
                        durationMs = o.optLong("d", DEFAULT_PINCH_MS)
                            .coerceIn(MIN_PINCH_MS, MAX_PINCH_MS),
                    )
                }
                PULL_TYPE -> Command.PullRecords(seq)
                "lockq" -> Command.LockQuery(seq)
                else -> null
            }
        }.getOrNull()
    }

    private fun inUnit(v: Double): Boolean = v.isFinite() && v >= 0.0 && v <= 1.0

    private fun durationOr(o: JSONObject): Long? {
        // v1.23.77 (deep-audit B-4): a MISSING "d" on swipe/path used to be
        // silently coerced to the 40 ms floor (optLong's 0 default clamped
        // up to MIN_DURATION_MS) — a stroke the sender never specified
        // replayed as a near-instant flick the owner never made. Absent /
        // zero / non-positive "d" is now malformed: parseCommand returns
        // null and the kid acks the same bad_message every other malformed
        // shape already gets. Safe against old senders: every writer this
        // app has ever shipped writes "d" unconditionally (swipeJson /
        // pathJson since the v1.22.0 protocol, and UnlockGestureStore's
        // stepToJson for both kinds), so the reject can only ever name a
        // genuinely broken or hostile peer.
        val d = o.optLong("d", 0L)
        if (d <= 0L) return null
        return d.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
    }

    // ------------------------------------------------------------ kid->owner

    /** "ctl_ok:12" / "ctl_cancel:12" / "ctl_fail:12:display_off" */
    fun encodeAck(ack: Ack, seq: Long): String = when (ack) {
        Ack.Ok -> "ctl_ok:$seq"
        Ack.Cancelled -> "ctl_cancel:$seq"
        is Ack.Failed -> "ctl_fail:$seq:" + ack.reason.take(60)
    }

    /**
     * Parse an ack line; null when it is not one.
     * Round 2 fix (rtclient#7): a NEGATIVE seq is rejected like every other
     * malformed shape — parseCommand requires n >= 1 on the wire, so a
     * negative ack seq can only be junk/hostile traffic, and it used to
     * fire onControlAck for arbitrary values (unvalidated JSON-field trust).
     * seq 0 stays legal: it is the kid's documented bad_message refusal
     * channel (see RealtimeClient.ackedSeqs).
     */
    fun parseAck(text: String): Pair<Long, Ack>? {
        if (text.startsWith("ctl_ok:")) {
            return text.removePrefix("ctl_ok:").toLongOrNull()
                ?.takeIf { it >= 0L }?.let { it to Ack.Ok }
        }
        if (text.startsWith("ctl_cancel:")) {
            return text.removePrefix("ctl_cancel:").toLongOrNull()
                ?.takeIf { it >= 0L }?.let { it to Ack.Cancelled }
        }
        if (text.startsWith("ctl_fail:")) {
            val rest = text.removePrefix("ctl_fail:")
            val idx = rest.indexOf(':')
            val (seqPart, reason) = if (idx >= 0) {
                rest.substring(0, idx) to rest.substring(idx + 1)
            } else {
                rest to ""
            }
            // Round 2 fix (rtclient#7): same negative-seq reject.
            return seqPart.toLongOrNull()?.takeIf { it >= 0L }
                ?.let { it to Ack.Failed(reason.take(60)) }
        }
        return null
    }

    /** Session-level instant error the owner surfaces as a failed phase. */
    const val ERR_PREFIX = "ctrlerr:"

    fun encodeError(reason: String): String = ERR_PREFIX + reason.take(120)

    // ------------------------------------------------------------ builders

    /** Owner-side builders (the UI calls these; one choke point to audit). */
    fun tapJson(seq: Long, nx: Double, ny: Double): String =
        JSONObject().put("t", "tap").put("n", seq).put("x", nx).put("y", ny).toString()

    fun swipeJson(seq: Long, nx1: Double, ny1: Double, nx2: Double, ny2: Double, durMs: Long): String =
        JSONObject()
            .put("t", "swipe").put("n", seq)
            .put("x1", nx1).put("y1", ny1).put("x2", nx2).put("y2", ny2)
            .put("d", durMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS))
            .toString()

    fun pathJson(seq: Long, points: List<Pt>, durMs: Long): String {
        val arr = JSONArray()
        for (p in points) arr.put(JSONArray().put(p.nx).put(p.ny))
        return JSONObject()
            .put("t", "path").put("n", seq).put("p", arr)
            .put("d", durMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS))
            .toString()
    }

    fun keyJson(seq: Long, action: String): String =
        JSONObject().put("t", "key").put("n", seq).put("k", action).toString()

    /** v1.23.86: the long-press command (d = the hold, defaults 650 ms). */
    fun longJson(seq: Long, nx: Double, ny: Double, durMs: Long = DEFAULT_LONG_MS): String =
        JSONObject()
            .put("t", "long").put("n", seq).put("x", nx).put("y", ny)
            .put("d", durMs.coerceIn(MIN_LONG_MS, MAX_LONG_MS))
            .toString()

    /** v1.23.86: the double-tap command. */
    fun dtapJson(seq: Long, nx: Double, ny: Double): String =
        JSONObject().put("t", "dtap").put("n", seq).put("x", nx).put("y", ny).toString()

    /** v1.23.86: the pinch command (s=1 spreads out / zoom in, s=-1 in). */
    fun pinchJson(
        seq: Long,
        nx: Double,
        ny: Double,
        spread: Boolean,
        durMs: Long = DEFAULT_PINCH_MS,
    ): String =
        JSONObject()
            .put("t", "pinch").put("n", seq).put("x", nx).put("y", ny)
            .put("s", if (spread) 1 else -1)
            .put("d", durMs.coerceIn(MIN_PINCH_MS, MAX_PINCH_MS))
            .toString()

    /** v1.23.27: the owner's pull request. */
    fun ugpullJson(seq: Long): String =
        JSONObject().put("t", PULL_TYPE).put("n", seq).toString()

    /** v1.23.52 (UG-2): the owner's keyguard-lock query (see LockQuery). */
    fun lockqJson(seq: Long): String =
        JSONObject().put("t", "lockq").put("n", seq).toString()

    /**
     * v1.23.28: rebuild one recorded step as a LIVE control command —
     * the single shared choke point both replay paths use (the Unlock
     * Replay screen's own session and the control screen's in-session
     * PULL UNLOCK). A trail is replayed by sending exactly these, in
     * order, each gated on its ack.
     */
    fun commandForStep(seq: Long, step: com.signal.receiver.ui.control.RecordedStep): String =
        when (step.kind) {
            "tap" -> tapJson(seq, step.nx, step.ny)
            "swipe" -> swipeJson(seq, step.nx, step.ny, step.nx2, step.ny2, step.durMs)
            "path" -> pathJson(
                seq,
                step.points.take(MAX_PATH_POINTS).map { Pt(it.first, it.second) },
                step.durMs,
            )
            // v1.23.86 advanced touch: the store's new kinds replay 1:1.
            "long" -> longJson(seq, step.nx, step.ny, step.durMs)
            "dtap" -> dtapJson(seq, step.nx, step.ny)
            "pinch" -> pinchJson(
                seq, step.nx, step.ny,
                spread = step.action == "out",
                durMs = step.durMs,
            )
            else -> keyJson(seq, step.action)
        }

    // ------------------------------------------------------- ugrec chunks

    /** One parsed ugrec chunk (kid->owner). */
    data class UgrecChunk(
        /** The gesture's id — identical across all its chunks. */
        val gid: String,
        /** 0-based chunk index; the gesture is complete at total-1. */
        val idx: Int,
        /** Total chunk count for this gesture (1..MAX_STEPS). */
        val total: Int,
        val name: String,
        val atMs: Long,
        /**
         * v1.23.52 (UG-12): the gesture-level "this trail provably
         * unlocked the phone" flag, carried in EVERY chunk (identical
         * from one encoder). The owner's bestUnlockTrail promotes THIS
         * over the trust-the-name heuristic; a missing field (old kid)
         * reads false and the old name-based preference still applies.
         */
        val proven: Boolean,
        val steps: List<RecordedStep>,
    )

    /**
     * v1.23.52 (UG-6): the kid's pre-stream trail count line
     * "ugtotal:{n}" — sent before the first chunk so the owner can give
     * an honest "N trails were on that phone but only M arrived" verdict
     * instead of a green "pull complete" over silently lost data. Old
     * owners ignore the unknown line entirely.
     */
    const val TOTAL_PREFIX = "ugtotal:"

    fun encodeUgTotal(count: Int): String = TOTAL_PREFIX + count.coerceIn(0, 999)

    fun parseUgTotal(line: String): Int? {
        if (!line.startsWith(TOTAL_PREFIX)) return null
        val n = line.removePrefix(TOTAL_PREFIX).toIntOrNull() ?: return null
        return if (n in 0..999) n else null
    }

    /**
     * v1.23.52 (UG-3): ADAPTIVE steps-per-chunk. Full-precision 64-point
     * path steps are ~2.5 KB each, so a fixed 16-step chunk can legally
     * exceed the wire cap. Halve until a trial encode fits
     * [UGREC_WIRE_TARGET] (kept under the old owner's 12 KB parse cap for
     * cross-version safety); a single step always fits.
     *
     * v1.23.77 (deep-audit B-3): PER-CHUNK adaptivity. The old trial ran
     * ONLY on chunk 0 — a trail whose first steps are small (taps/keys)
     * but whose later steps are 64-point paths sized the WHOLE trail from
     * chunk 0's per (16), and those later chunks came out ~3x over the
     * target that old owners silently drop at their 12 KB parse cap (a
     * whole gesture lost with a green pull-complete). The plan now sizes
     * EACH chunk on its own: every chunk starts from the full
     * [UGREC_CHUNK_STEPS] and shrinks (16 -> 8 -> 4 -> 2 -> 1) until THAT
     * chunk fits, so per-chunk sizes vary within one gesture. Wire
     * compatibility (verified against UnlockGestureStore.WireAssembler):
     * the receiver keys strictly on the (gid, idx) slots and concatenates
     * the landed chunks' steps in index order — it never assumed a fixed
     * per-chunk size — and the total count ("n") is computed from the
     * plan itself, identical in every chunk, so the assembler's
     * total-mismatch check still sees one consistent number.
     */
    private fun chunkPlan(
        gesture: com.signal.receiver.ui.control.UnlockGesture,
    ): List<Int> {
        val size = gesture.steps.size
        val plan = ArrayList<Int>()
        var from = 0
        while (from < size) {
            var per = UGREC_CHUNK_STEPS
            while (per > 1) {
                // Trial with this chunk's REAL index and a worst-case
                // total (size >= any legal chunk count, so the digits the
                // trial carries are never fewer than the final line's —
                // the final chunk can only come out at or under the probe).
                if (encodeChunk(gesture, from, per, plan.size, size).length <= UGREC_WIRE_TARGET) {
                    break
                }
                per = (per + 1) / 2
            }
            plan.add(per)
            from += per
        }
        return plan
    }

    /**
     * The raw chunk encoder: [steps] steps starting at [from], wire index
     * [idx] of [total] chunks.
     */
    private fun encodeChunk(
        gesture: com.signal.receiver.ui.control.UnlockGesture,
        from: Int,
        steps: Int,
        idx: Int,
        total: Int,
    ): String {
        val to = minOf(from + steps, gesture.steps.size)
        val arr = JSONArray()
        for (i in from until to) arr.put(UnlockGestureStore.stepToJson(gesture.steps[i]))
        return REC_PREFIX + JSONObject()
            .put("g", gesture.id)
            .put("i", idx)
            .put("n", total)
            .put("name", gesture.name)
            .put("at", gesture.createdAtMs)
            .put("ok", gesture.provenUnlocked)
            .put("steps", arr)
            .toString()
    }

    /**
     * Encode chunk [idx] (0-based) of [gesture] as one wire line
     * "ugrec:{json}". The caller iterates 0 until chunkCount().
     * v1.23.77 (B-3): the chunk boundaries come from [chunkPlan], so
     * [encodeUgrec] and [chunkCount] always agree on the same
     * deterministic plan.
     */
    fun encodeUgrec(gesture: com.signal.receiver.ui.control.UnlockGesture, idx: Int): String {
        val plan = chunkPlan(gesture)
        require(idx >= 0 && idx < plan.size) { "bad chunk idx $idx" }
        var from = 0
        for (p in 0 until idx) from += plan[p]
        return encodeChunk(gesture, from, plan[idx], idx, plan.size)
    }

    /** How many ugrec chunks [gesture] needs. */
    fun chunkCount(gesture: com.signal.receiver.ui.control.UnlockGesture): Int {
        if (gesture.steps.isEmpty()) return 0
        return chunkPlan(gesture).size
    }

    /**
     * Parse one wire line "ugrec:{json}". Null on anything malformed —
     * wrong shapes, out-of-range indexes, oversize input, or ANY bad step
     * inside (the store's own step validator runs per step). A null chunk
     * is skipped; the owner's count check surfaces an honest "some trails
     * did not arrive" verdict if a whole gesture went missing.
     */
    fun parseUgrec(line: String): UgrecChunk? {
        if (!line.startsWith(REC_PREFIX)) return null
        val json = line.removePrefix(REC_PREFIX)
        if (json.length > MAX_UGREC_JSON) return null
        return runCatching {
            val o = JSONObject(json)
            val gid = o.optString("g")
            // v1.23.33 (audit M-22): the SAME whitelist the store's file
            // paths use — a gid that can never be a file name is rejected
            // at the wire boundary already.
            if (!com.signal.receiver.ui.control.UnlockGestureStore.isValidGestureId(gid)) return null
            val idx = o.getInt("i")
            val total = o.getInt("n")
            if (idx < 0 || total < 1 || total > UnlockGestureStore.MAX_STEPS || idx >= total) {
                return null
            }
            val arr = o.optJSONArray("steps") ?: return null
            if (arr.length() < 1 || arr.length() > UGREC_CHUNK_STEPS) return null
            val steps = ArrayList<RecordedStep>(arr.length())
            for (i in 0 until arr.length()) {
                steps.add(UnlockGestureStore.stepFromJson(arr.optJSONObject(i) ?: return null) ?: return null)
            }
            UgrecChunk(
                gid = gid,
                idx = idx,
                total = total,
                name = UnlockGestureStore.cleanName(o.optString("name")),
                atMs = if (o.optLong("at", 0L) > 0L) o.optLong("at") else 0L,
                proven = o.optBoolean("ok", false),
                steps = steps,
            )
        }.getOrNull()
    }
}
