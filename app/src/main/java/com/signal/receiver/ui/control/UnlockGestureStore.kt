package com.signal.receiver.ui.control

import android.content.Context
import com.signal.receiver.unlock.UnlockRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v1.23.22 UNLOCK REPLAY — local persistence for recorded unlock gestures.
 *
 * The owner's own screen-control session CAN drive the other phone's lock
 * screen (the accessibility gesture channel lands on the keyguard even
 * while the feed shows black — the owner proved it by unlocking the phone
 * blind). This store keeps one recorded sequence of control commands
 * (taps / swipes / path strokes / keys) TOGETHER WITH ITS PACING, so the
 * exact same trail can be replayed later with one press:
 *
 *   RECORD (in Screen Control, while drawing the PIN / pattern unlock)
 *     → SAVE under a name → REPLAY (Unlock Replay screen) any time.
 *
 * Design notes:
 *  - Files live in the app's PRIVATE filesDir/unlock_gestures/ — they
 *    never leave the owner's phone (no upload, no rules change, no wire
 *    change; a replay is just the owner sending the same ctl: commands
 *    again, one by one, waiting for each ack).
 *  - Coordinates stay NORMALIZED (0..1) — the same space the protocol
 *    uses — so a recording survives feed-size differences and maps onto
 *    the kid phone's real pixels at dispatch time, exactly like a live
 *    tap does.
 *  - Every saved step carries dtMs = the recorded pause BEFORE that step,
 *    clamped to sane bounds: a keyguard needs a beat to register each
 *    digit, and an unbounded pause would hang a replay forever.
 *  - Pure Kotlin + org.json, no Android UI dependency — unit-testable.
 */
object UnlockGestureStore {

    /** Private dir (created on demand) under filesDir. */
    private const val DIR_NAME = "unlock_gestures"

    /** A recording is a short unlock trail, not a whole session log. */
    const val MAX_STEPS = 64

    /** Pacing bounds for the recorded pause before each step (ms). */
    const val MIN_DT_MS = 150L
    const val MAX_DT_MS = 2_500L

    /** Gesture names are labels for a list — keep them short and sane. */
    const val MAX_NAME_LEN = 40

    /** Keep the newest N recordings; older ones are pruned on save. */
    const val MAX_SAVED = 20

    /** The whole store stays tiny; a single gesture file is bounded too. */
    const val MAX_POINTS_PER_STEP = 64

    /** v1.23.33 (audit L-29): the file schema this build writes/reads. */
    const val SCHEMA_VERSION = 1

    /** v1.23.33 (audit M-25): WireAssembler flood caps. */
    const val MAX_ASSEMBLING_GIDS = 128
    const val MAX_DELIVERED_GIDS = 512

    // ---------------------------------------------------------------- files

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).also { it.mkdirs() }

    /**
     * v1.23.33 (audit M-22): the gid travels over the KID-controlled control
     * channel and used to be spliced RAW into a file path — "../x" passed
     * every check and could read/write JSON anywhere inside the app sandbox.
     * One whitelist for every consumer (the store + ControlProtocol's wire
     * parser).
     */
    fun isValidGestureId(id: String): Boolean =
        id.length in 1..64 &&
            id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

    /** One gesture = one JSON file named by its id. Null = rejected id
     *  (see [isValidGestureId]) — callers must NOT fall back to a raw path. */
    private fun fileFor(context: Context, id: String): File? =
        if (isValidGestureId(id)) File(dir(context), "$id.json") else null

    /**
     * v1.23.46 (full-project audit F-03): the at-rest wrap alias for the
     * gesture store. The recorded trail IS the phone's unlock PIN/pattern
     * (digit annotations + positions + the digits embedded in the kid's
     * trail names) — it used to sit in filesDir as PLAINTEXT JSON a
     * filesystem copy read straight off. Every file is now a Keystore-
     * sealed envelope (PendingAudioCrypto's MARKER+IV+GCM shape, hardware-
     * backed where available). On the JVM (unit tests) the Keystore is
     * absent and the seal/open degrade gracefully to plaintext — the JSON
     * logic stays testable.
     */
    private const val WRAP_ALIAS = "unlock_gesture_wrap"

    /** Read one gesture file: sealed envelope -> legacy plaintext JSON.
     *  A legacy plaintext file that decodes is RE-SEALED in place
     *  (migration on first read). Null = unreadable/corrupt/undecodable. */
    private fun readGestureFile(f: File): UnlockGesture? {
        val raw = runCatching { f.readBytes() }.getOrNull() ?: return null
        var plain: ByteArray? = null
        var wasLegacy = false
        when (val r = com.signal.receiver.audio.PendingAudioCrypto
            .openBytes(raw, WRAP_ALIAS)) {
            is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted ->
                plain = r.bytes
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted -> {
                plain = raw // pre-v1.23.46 plaintext JSON
                wasLegacy = true
            }
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt ->
                return null // rotated Keystore key / truncated — same skip
                                 // shape as the old malformed-JSON skip
            // Round 2 fix (callrec handoff): transient Keystore — skip this
            // read (NO delete / re-seal side effects); the gesture file
            // stays and the next read attempt opens it.
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable ->
                return null
        }
        val g = plain?.let { runCatching { decode(String(it, Charsets.UTF_8)) }.getOrNull() }
        // Migration: seal the legacy plaintext the moment it proves readable.
        if (g != null && wasLegacy) {
            com.signal.receiver.audio.PendingAudioCrypto
                .sealBytes(plain!!, WRAP_ALIAS)
                ?.let { sealed ->
                    runCatching {
                        com.signal.receiver.storage.AtomicWrite.writeBytes(f, sealed)
                    }
                }
        }
        return g
    }

    /**
     * v1.23.52 (realtime audit UG-14): list() + the honest bookkeeping.
     * [corrupt] counts gesture files that EXIST but produced no decodable
     * gesture (Keystore key lost to a factory reset / credential clear,
     * truncated envelope, future schema) — "0 gestures, 5 corrupt" is a
     * DATA LOSS report, not "nothing recorded on that phone yet".
     */
    class ListResult(val gestures: List<UnlockGesture>, val corrupt: Int)

    /** All saved gestures, newest first; malformed files are skipped (and counted). */
    fun list(context: Context): List<UnlockGesture> = listDetailed(context).gestures

    /** v1.23.52 (UG-14): the list + how many stored files failed to decode. */
    fun listDetailed(context: Context): ListResult {
        // v1.23.52 (UG-11): a mid-write crash leaves *.tmp siblings behind
        // forever (list/prune only ever looked at *.json). With unique tmp
        // names (AtomicWrite, UG-10) a stale tmp can never collide with a
        // live write's rename — sweep anything older than a minute.
        runCatching {
            com.signal.receiver.storage.AtomicWrite.sweepStaleTmps(dir(context))
        }
        val files = runCatching { dir(context).listFiles() }.getOrNull()
            ?: return ListResult(emptyList(), 0)
        val usable = files.filter { it.isFile && it.name.endsWith(".json") }
        val out = usable.mapNotNull { f -> readGestureFile(f) }
            .sortedByDescending { it.createdAtMs }
        return ListResult(out, usable.size - out.size)
    }

    /**
     * Persist one gesture ATOMICALLY (tmp + rename — a half-written file
     * must never shadow an older good one), SEALED under the Keystore
     * (v1.23.46, audit F-03 — see [WRAP_ALIAS]; the plaintext write only
     * survives a Keystore refusal), then prune beyond MAX_SAVED.
     */
    fun save(context: Context, gesture: UnlockGesture) {
        // v1.23.33 (audit M-22): a rejected id is a REJECTED save — never a
        // fallback path outside the store dir.
        val f = fileFor(context, gesture.id) ?: return
        // v1.23.52 (realtime audit UG-4): the same step cap decode() has
        // always enforced — a >64-step gesture can only come from a hostile
        // wire (the assembler now drops those too) or a buggy caller; a
        // hand-recorded trail is capped at record time. Never persist it.
        if (gesture.steps.isEmpty() || gesture.steps.size > MAX_STEPS) return
        val plain = encode(gesture).toByteArray(Charsets.UTF_8)
        val sealed = com.signal.receiver.audio.PendingAudioCrypto.sealBytes(plain, WRAP_ALIAS)
        if (sealed != null) {
            com.signal.receiver.storage.AtomicWrite.writeBytes(f, sealed)
        } else {
            // JVM tests + a refused Keystore: plaintext still beats a lost
            // recording (the H-16 refusal policy shape).
            com.signal.receiver.storage.AtomicWrite.write(f, encode(gesture))
        }
        prune(context)
    }

    fun delete(context: Context, id: String) {
        runCatching { fileFor(context, id)?.delete() }
    }

    private fun prune(context: Context) {
        runCatching {
            // v1.23.33 (audit L-29): pruned by the SAME clock the list is
            // ordered by — createdAtMs from the JSON. The old lastModified
            // sort disagreed with the listing order whenever the two clocks
            // diverged (restored backups, adb pushes), deleting the WRONG
            // "oldest" entry.
            // v1.23.46 (audit F-03): the read is envelope-aware now (the
            // files are sealed); a corrupt entry prunes at 0 — the eldest.
            val files = dir(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?.mapNotNull { f ->
                    val at = readGestureFile(f)?.createdAtMs ?: 0L
                    (f to at)
                }
                ?.sortedByDescending { it.second }
                ?: return
            files.drop(MAX_SAVED).forEach { it.first.delete() }
        }
    }

    // ---------------------------------------------------------------- json

    private fun encode(g: UnlockGesture): String {
        val arr = JSONArray()
        g.steps.forEach { arr.put(stepToJson(it)) }
        return JSONObject()
            .put("v", 1)
            .put("id", g.id)
            .put("name", g.name)
            .put("createdAt", g.createdAtMs)
            .put("target", g.targetDeviceId)
            .put("po", g.provenUnlocked)
            .put("steps", arr)
            .toString()
    }

    private fun decode(text: String): UnlockGesture? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        // v1.23.33 (audit L-29): the schema version is finally READ. A file
        // from a FUTURE schema (an older phone restored a backup made by a
        // newer app) must not decode into silently-wrong shapes — skip it.
        val v = o.optInt("v", 1)
        if (v < 1 || v > SCHEMA_VERSION) return null
        val id = o.optString("id")
        if (id.isBlank()) return null
        val arr = o.optJSONArray("steps") ?: return null
        if (arr.length() < 1 || arr.length() > MAX_STEPS) return null
        val steps = ArrayList<RecordedStep>(arr.length())
        for (i in 0 until arr.length()) {
            val s = stepFromJson(arr.optJSONObject(i) ?: return null) ?: return null
            steps.add(s)
        }
        return UnlockGesture(
            id = id,
            name = o.optString("name").ifBlank { "Unlock" }.take(MAX_NAME_LEN),
            createdAtMs = if (o.optLong("createdAt", 0L) > 0L) o.optLong("createdAt") else 0L,
            targetDeviceId = o.optString("target"),
            provenUnlocked = o.optBoolean("po", false),
            steps = steps,
        )
    }

    internal fun stepToJson(s: RecordedStep): JSONObject {
        val o = JSONObject()
            .put("t", s.kind)
            .put("dt", s.dtMs)
        if (s.digit.length == 1) o.put("dg", s.digit)
        when (s.kind) {
            "tap" -> o.put("x", s.nx).put("y", s.ny)
            "swipe" -> o.put("x1", s.nx).put("y1", s.ny)
                .put("x2", s.nx2).put("y2", s.ny2)
                .put("d", s.durMs)
            "path" -> {
                val pts = JSONArray()
                s.points.take(MAX_POINTS_PER_STEP).forEach { (x, y) ->
                    pts.put(JSONArray().put(x).put(y))
                }
                o.put("p", pts).put("d", s.durMs)
            }
            "key" -> o.put("k", s.action)
            // v1.23.86 (advanced touch): the three new gesture kinds
            // persist with the same shape the wire protocol carries, so a
            // recorded trail replays 1:1 (pinch direction rides "k":
            // "out" = spread/zoom-in, "in" = close/zoom-out).
            "long" -> o.put("x", s.nx).put("y", s.ny).put("d", s.durMs)
            "dtap" -> o.put("x", s.nx).put("y", s.ny)
            "pinch" -> o.put("x", s.nx).put("y", s.ny)
                .put("k", s.action).put("d", s.durMs)
        }
        return o
    }

    internal fun stepFromJson(o: JSONObject): RecordedStep? {
        val kind = o.optString("t")
        val dt = o.optLong("dt", MIN_DT_MS).coerceIn(MIN_DT_MS, MAX_DT_MS)
        // v1.23.27: the digit annotation — exactly one char 0-9 or absent.
        val dg = o.optString("dg")
        val digit = if (dg.length == 1 && dg[0] in '0'..'9') dg else ""
        fun d(name: String): Double {
            val v = o.optDouble(name, -1.0)
            return if (v.isFinite() && v in 0.0..1.0) v else -1.0
        }
        return when (kind) {
            "tap" -> {
                val x = d("x"); val y = d("y")
                if (x < 0 || y < 0) null
                else RecordedStep("tap", nx = x, ny = y, dtMs = dt, digit = digit)
            }
            "swipe" -> {
                val x1 = d("x1"); val y1 = d("y1"); val x2 = d("x2"); val y2 = d("y2")
                if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) null
                else RecordedStep(
                    "swipe", nx = x1, ny = y1, nx2 = x2, ny2 = y2,
                    durMs = o.optLong("d", 300L).coerceIn(40L, 10_000L),
                    dtMs = dt,
                )
            }
            "path" -> {
                val arr = o.optJSONArray("p") ?: return null
                if (arr.length() < 2 || arr.length() > MAX_POINTS_PER_STEP) return null
                val pts = ArrayList<Pair<Double, Double>>(arr.length())
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: return null
                    val x = pair.optDouble(0, -1.0)
                    val y = pair.optDouble(1, -1.0)
                    if (!x.isFinite() || !y.isFinite() || x !in 0.0..1.0 || y !in 0.0..1.0) return null
                    pts.add(x to y)
                }
                RecordedStep(
                    "path", points = pts,
                    durMs = o.optLong("d", 700L).coerceIn(40L, 10_000L),
                    dtMs = dt,
                )
            }
            "key" -> {
                val k = o.optString("k")
                if (k !in com.signal.receiver.realtime.ControlProtocol.KEYS) null
                else RecordedStep("key", action = k, dtMs = dt)
            }
            // v1.23.86 (advanced touch): the mirror of stepToJson — same
            // bounds the wire protocol enforces, so a stored trail can
            // never decode into a shape commandForStep would reject.
            "long" -> {
                val x = d("x"); val y = d("y")
                if (x < 0 || y < 0) null
                else RecordedStep(
                    "long", nx = x, ny = y,
                    durMs = o.optLong("d", com.signal.receiver.realtime.ControlProtocol.DEFAULT_LONG_MS)
                        .coerceIn(
                            com.signal.receiver.realtime.ControlProtocol.MIN_LONG_MS,
                            com.signal.receiver.realtime.ControlProtocol.MAX_LONG_MS,
                        ),
                    dtMs = dt,
                )
            }
            "dtap" -> {
                val x = d("x"); val y = d("y")
                if (x < 0 || y < 0) null
                else RecordedStep("dtap", nx = x, ny = y, dtMs = dt)
            }
            "pinch" -> {
                val x = d("x"); val y = d("y")
                val k = o.optString("k")
                if (x < 0 || y < 0) null
                else if (k != "in" && k != "out") null
                else RecordedStep(
                    "pinch", nx = x, ny = y, action = k,
                    durMs = o.optLong("d", com.signal.receiver.realtime.ControlProtocol.DEFAULT_PINCH_MS)
                        .coerceIn(
                            com.signal.receiver.realtime.ControlProtocol.MIN_PINCH_MS,
                            com.signal.receiver.realtime.ControlProtocol.MAX_PINCH_MS,
                        ),
                    dtMs = dt,
                )
            }
            else -> null
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Clamp a live-recorded step into the persistable shape: pacing within
     * bounds, path points truncated to the protocol ceiling, swipe/path
     * durations within protocol bounds. Mirrors ControlProtocol's own
     * validation so a replayed step can never be rejected as malformed.
     * v1.23.86: the long-press and pinch kinds carry their own (tighter)
     * duration bounds — a 2 s hold must not clamp into the 10 s stroke
     * band and a pinch must not become a 3 s crawl.
     */
    fun clampStep(step: RecordedStep): RecordedStep {
        val (minDur, maxDur) = when (step.kind) {
            "long" -> com.signal.receiver.realtime.ControlProtocol.MIN_LONG_MS to
                com.signal.receiver.realtime.ControlProtocol.MAX_LONG_MS
            "pinch" -> com.signal.receiver.realtime.ControlProtocol.MIN_PINCH_MS to
                com.signal.receiver.realtime.ControlProtocol.MAX_PINCH_MS
            else -> com.signal.receiver.realtime.ControlProtocol.MIN_DURATION_MS to
                com.signal.receiver.realtime.ControlProtocol.MAX_DURATION_MS
        }
        return step.copy(
            dtMs = step.dtMs.coerceIn(MIN_DT_MS, MAX_DT_MS),
            durMs = step.durMs.coerceIn(minDur, maxDur),
            points = step.points.take(MAX_POINTS_PER_STEP),
        )
    }

    /** Sanitize a user-typed name: trimmed, length-capped, never blank. */
    fun cleanName(raw: String): String =
        raw.trim().replace('\n', ' ').take(MAX_NAME_LEN).ifBlank { "Unlock" }

    /**
     * v1.23.27: the digit sequence a trail carries, for display only —
     * e.g. "4·2·7·9". Empty when no step carries a digit annotation
     * (an owner-recorded trail, or a keyguard that hides its labels).
     */
    fun digitsHint(steps: List<RecordedStep>): String =
        steps.filter { it.digit.length == 1 }
            .joinToString("·") { it.digit }
            .take(48)

    /**
     * v1.23.28: the REAL keyguard digit positions for one phone, learned
     * from its kid-recorded trails. Newest trail first — the first trail
     * to show a digit owns that digit's position (a later re-record of a
     * changed PIN layout supersedes, an older one only fills gaps). Only
     * positioned tap steps with a clean single-digit annotation count.
     * Feeds the control screen's GUIDE overlay, which until now could
     * only guess an approximate pad (the owner asked for exactly this:
     * "guide er button thik shei position e update hobe").
     */
    fun digitPositions(gestures: List<UnlockGesture>): Map<String, Pair<Double, Double>> {
        val out = LinkedHashMap<String, Pair<Double, Double>>()
        for (g in gestures.sortedByDescending { it.createdAtMs }) {
            for (s in g.steps) {
                if (s.kind != "tap") continue
                if (s.digit.length != 1 || s.digit[0] !in '0'..'9') continue
                if (s.nx !in 0.0..1.0 || s.ny !in 0.0..1.0) continue
                if (s.digit !in out) out[s.digit] = s.nx to s.ny
            }
        }
        return out
    }

    /**
     * v1.25.01 (the correct-PIN round): the annotation radius — a
     * label-less tap is matched to a learned digit position only when it
     * is the UNIQUE learned digit within this normalized Euclidean
     * distance. A keyguard digit button is ~0.10-0.12 of the screen wide
     * with adjacent centers ~0.22-0.25 apart, so 0.08 sits safely inside
     * exactly one button and can never bridge two.
     */
    const val DIGIT_MATCH_RADIUS = 0.08

    /**
     * v1.25.01: annotate label-less positioned tap steps with the digit
     * their position implies, using the keypad geometry this phone's own
     * trails already learned (see [digitPositions]). A step keeps its
     * (possibly empty) digit when the map is too small, no learned digit
     * sits within [DIGIT_MATCH_RADIUS], or more than one does (ambiguous
     * — never guess: a wrong annotation shows the owner a WRONG PIN).
     * Pure display/replay-metadata fix: positions (what a replay actually
     * sends) are untouched.
     */
    fun annotateDigits(
        steps: List<RecordedStep>,
        learned: Map<String, Pair<Double, Double>>,
    ): List<RecordedStep> {
        if (learned.size < UnlockRecorder.MIN_PIN_DIGITS) return steps
        if (steps.none { it.kind == "tap" && it.digit.isEmpty() }) return steps
        return steps.map { step ->
            if (step.kind != "tap" || step.digit.isNotEmpty() ||
                step.nx !in 0.0..1.0 || step.ny !in 0.0..1.0
            ) {
                step
            } else {
                val near = learned.entries
                    .filter { (d, p) ->
                        d.length == 1 && d[0] in '0'..'9' &&
                            dist(step.nx, step.ny, p.first, p.second) <= DIGIT_MATCH_RADIUS
                    }
                    .toList()
                if (near.size == 1) step.copy(digit = near.first().key) else step
            }
        }
    }

    /** Normalized Euclidean distance helper for [annotateDigits]. */
    private fun dist(x1: Double, y1: Double, x2: Double, y2: Double): Double {
        val dx = x1 - x2
        val dy = y1 - y2
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /**
     * v1.25.01: is this trail SHAPED like something that can type an
     * unlock — at least [UnlockRecorder.MIN_PIN_STEPS] positioned taps
     * (Android PINs are 4-16 digits), or a pattern stroke of at least 4
     * points (AOSP patterns use 4+ dots)? Trails below this bar (a
     * one-digit fingerprint-era fragment, a half-typed attempt) must
     * never be handed to AUTO-UNLOCK: it would type a wrong PIN and burn
     * the phone's failed-attempt counter.
     */
    fun replayShaped(g: UnlockGesture): Boolean =
        g.steps.any { it.kind == "path" && it.points.size >= UnlockRecorder.MIN_PIN_STEPS } ||
            g.steps.count {
                it.kind == "tap" && it.nx in 0.0..1.0 && it.ny in 0.0..1.0
            } >= UnlockRecorder.MIN_PIN_STEPS

    /**
     * v1.23.28: the trail a one-press PULL UNLOCK should replay for one
     * phone. Preference order (the kid names its trails "HH:MM 4279
     * unlocked" / "HH:MM pattern 1-5-8 unlocked" / "… wrong"):
     *   1. v1.23.52 (UG-12): any trail carrying the STRUCTURED proven flag
     *      — set only by the kid's own keyguard-observed unlock (see
     *      [UnlockGesture.provenUnlocked]) — newest first. The wire name
     *      alone is kid-controlled text and no longer outranks this;
     *   2. any trail whose name says it UNLOCKED — newest first (OLD-kid
     *      compatibility: pre-v1.23.52 chunks carry no flag);
     *   3. any digit-annotated trail, newest first;
     *   4. newest trail of any shape (an owner-recorded pattern / PIN).
     * Null when the phone has nothing saved at all.
     *
     * v1.25.01 (the correct-PIN round): every tier is now restricted to
     * [replayShaped] trails. Pre-v1.25.01 kids promoted one-digit
     * fingerprint-era fragments to "proven" (unlocked with a finger, not
     * the PIN); replaying such a fragment types a wrong PIN — the exact
     * "unlock dekhachhe kintu PIN thik na" report. When NOTHING is
     * replay-shaped, return null: AUTO-UNLOCK's honest "no usable trail"
     * beats typing garbage on the kid's keyguard.
     */
    fun bestUnlockTrail(gestures: List<UnlockGesture>): UnlockGesture? {
        if (gestures.isEmpty()) return null
        val candidates = gestures.filter { replayShaped(it) }
        if (candidates.isEmpty()) return null
        val flagProven = candidates.filter { it.provenUnlocked }
        if (flagProven.isNotEmpty()) return flagProven.maxByOrNull { it.createdAtMs }
        val proven = candidates.filter { it.name.contains("unlocked", ignoreCase = true) }
        if (proven.isNotEmpty()) return proven.maxByOrNull { it.createdAtMs }
        val withDigits = candidates.filter { g -> g.steps.any { it.digit.length == 1 } }
        if (withDigits.isEmpty()) {
            return candidates.maxByOrNull { it.createdAtMs }
        }
        return withDigits.maxByOrNull { it.createdAtMs }
    }

    /**
     * v1.25.01: import one PULLED trail on the owner side — stamp it
     * with the phone it came from AND annotate its label-less digit taps
     * from the keypad geometry already learned for THAT phone (trails
     * pulled before this build, or from a kid still on an older build,
     * otherwise display their gaps forever). Returns true when saved.
     */
    fun savePulled(
        context: Context,
        gesture: UnlockGesture,
        targetDeviceId: String,
    ): Boolean {
        val learned = runCatching {
            val target = targetDeviceId.ifBlank { gesture.targetDeviceId }
            if (target.isBlank()) emptyMap()
            else digitPositions(
                list(context).filter { it.targetDeviceId == target },
            )
        }.getOrDefault(emptyMap())
        val annotated = annotateDigits(gesture.steps, learned)
        save(context, gesture.copy(targetDeviceId = targetDeviceId, steps = annotated))
        return true
    }

    /**
     * v1.25.01 (the correct-PIN round): one-shot backfill of trails saved
     * by older builds —
     *  1. label-less digit taps get their digit annotated from the
     *     keypad geometry the phone's own trails learned (per
     *     [targetDeviceId] group; the kid passes
     *     [includeBlankTargetGroup] = true because ALL of its own trails
     *     are blank-target);
     *  2. a PIN trail's NAME is rebuilt with the completed digit run
     *     ("17:28 195 unlocked" -> "17:28 1953 unlocked") when the steps
     *     now carry more digits than the name does;
     *  3. a non-replay-shaped trail that claims "unlocked" in its name or
     *     proven flag (the fingerprint-era fragments) is demoted to
     *     "partial" + proven=false so AUTO-UNLOCK can never pick it.
     * Idempotent: a marker file in the store dir makes the whole pass
     * run once per phone. Returns how many trails changed.
     */
    fun migrateDigitAnnotations(
        context: Context,
        includeBlankTargetGroup: Boolean,
    ): Int {
        val marker = File(dir(context), "digit_backfill_v1_25_01.done")
        if (marker.exists()) return 0
        val all = list(context)
        if (all.isEmpty()) {
            runCatching { marker.createNewFile() }
            return 0
        }
        val groups = all.groupBy { it.targetDeviceId }
            .filterKeys { includeBlankTargetGroup || it.isNotBlank() }
        var changed = 0
        for ((_, group) in groups) {
            val learned = digitPositions(group)
            for (g in group) {
                // Pattern trails carry their cells in the name already —
                // nothing to extend there.
                if (g.name.contains(" pattern ", ignoreCase = true)) continue
                val annotated = annotateDigits(g.steps, learned)
                val parsed = parseKidTrailName(g.name)
                val newRun = annotated.joinToString("") { it.digit }
                // 2. rebuild the name when the steps now carry MORE digits
                //    than the name's digit run ("17:28 195 unlocked" ->
                //    "17:28 1953 unlocked"). Structurally rebuilt from the
                //    parsed name — a blind regex replace would hit the
                //    TIME ("17:28") first.
                val nameFixed = if (parsed != null && newRun.length > parsed.run.length) {
                    val run = if (newRun.length > 16) newRun.take(16) + "…" else newRun
                    "${parsed.time} $run${parsed.verdict}"
                } else {
                    g.name
                }
                // 3. demote a non-replay-shaped trail that claims an
                //    unlock (fingerprint-era fragment) to "partial".
                val degenerateUnlocked =
                    (g.provenUnlocked || g.name.endsWith(" unlocked")) && !replayShaped(g)
                val newName = when {
                    degenerateUnlocked && nameFixed.endsWith(" unlocked") ->
                        nameFixed.removeSuffix(" unlocked") + " partial"
                    degenerateUnlocked && !nameFixed.endsWith(" partial") ->
                        nameFixed + " partial"
                    else -> nameFixed
                }
                val newProven = if (degenerateUnlocked) false else g.provenUnlocked
                if (newName != g.name || annotated != g.steps || newProven != g.provenUnlocked) {
                    save(
                        context,
                        g.copy(name = newName, steps = annotated, provenUnlocked = newProven),
                    )
                    changed++
                }
            }
        }
        runCatching { marker.createNewFile() }
        return changed
    }

    /**
     * v1.25.01: the three parts of a kid-saved trail NAME —
     * "17:28" / "195" / " unlocked". Null when the name is not the kid's
     * own "<time> <digits><verdict>" shape (an owner-typed name, or a
     * truncated "…" run — those names are left exactly as they are).
     */
    private data class KidTrailName(val time: String, val run: String, val verdict: String)

    private fun parseKidTrailName(name: String): KidTrailName? {
        val m = Regex("^(\\d{1,2}:\\d{2}) (\\d{1,16})( unlocked| wrong| partial)?$")
            .find(name) ?: return null
        return KidTrailName(m.groupValues[1], m.groupValues[2], m.groupValues[3])
    }

    // ------------------------------------------------------------ v1.23.27 wire

    /**
     * Split one gesture into its ugrec wire lines (chunked — see
     * ControlProtocol.UGREC_CHUNK_STEPS). The kid sends these in order
     * when the owner pulls; small messages survive lossy links better
     * than one big blob.
     */
    fun wireChunks(gesture: UnlockGesture): List<String> {
        if (gesture.steps.isEmpty()) return emptyList()
        val n = com.signal.receiver.realtime.ControlProtocol.chunkCount(gesture)
        return (0 until n).map { com.signal.receiver.realtime.ControlProtocol.encodeUgrec(gesture, it) }
    }

    /**
     * v1.23.27: re-assemble ugrec chunks (any arrival order, any number of
     * gestures interleaved) back into complete [UnlockGesture]s. feed()
     * returns a gesture exactly once — when its LAST chunk lands — and
     * null otherwise (partial / duplicate / unknown lines are absorbed
     * silently; the pull's ack-count comparison is the honest verdict on
     * anything lost).
     */
    class WireAssembler {
        private class Part(val total: Int) {
            var name: String = "Unlock"
            var atMs: Long = 0L
            /** v1.23.52 (UG-13): the FIRST landed chunk's values are the
             *  gesture's — a later chunk disagreeing means a hostile/
             *  broken peer; the part is dropped (M-25's total-mismatch
             *  semantics, extended to the provenance fields). */
            var named = false
            /** v1.23.52 (UG-12): gesture-level proven flag (OR of chunks —
             *  one encoder sends the same value in every chunk). */
            var proven = false
            /** Slot idx -> that chunk's steps (null until it lands). */
            val chunks = arrayOfNulls<List<RecordedStep>>(total)
            var have = 0
        }

        // v1.23.33 (audit M-25): the gid maps used to grow without bound
        // for the session's lifetime — every junk gid from a hostile kid
        // pinned a 64-slot array, and per-message validation could not stop
        // it. Bounded now: 128 assembling gids (eldest evicted) and a
        // bounded delivered-set; a chunk whose `total` DISAGREES with the
        // held part drops the part instead of leaving it stuck forever.
        private val parts = LinkedHashMap<String, Part>()
        private val done = LinkedHashSet<String>()

        /**
         * Synchronized: the owner's two channel observers (the lossy "rt"
         * lane + the reliable "rtc" lane) run on different WebRTC threads
         * and both route their ugrec lines here — a lane fallback
         * mid-stream must never interleave inside the part maps.
         */
        @Synchronized
        fun feed(line: String): UnlockGesture? {
            val c = com.signal.receiver.realtime.ControlProtocol.parseUgrec(line) ?: return null
            if (c.gid in done) return null // already delivered — never twice
            val held = parts[c.gid]
            if (held != null && held.total != c.total) {
                // v1.23.33 (M-25): total-mismatch — the held part can never
                // complete; drop it so its slots free up.
                parts.remove(c.gid)
                return null
            }
            val p = parts.getOrPut(c.gid) {
                if (parts.size >= MAX_ASSEMBLING_GIDS) {
                    // Evict the eldest assembling gid (insertion order).
                    parts.keys.firstOrNull()?.let { parts.remove(it) }
                }
                if (done.size > MAX_DELIVERED_GIDS) {
                    done.firstOrNull()?.let { done.remove(it) }
                }
                Part(c.total)
            }
            if (c.idx >= p.total) return null
            if (p.chunks[c.idx] == null) {
                // v1.23.52 (UG-13): first-landed chunk owns name/atMs; a
                // mismatching later chunk drops the whole part (it can
                // never honestly complete).
                if (!p.named) {
                    p.named = true
                    p.name = c.name
                    p.atMs = c.atMs
                } else if (p.name != c.name || p.atMs != c.atMs) {
                    parts.remove(c.gid)
                    return null
                }
                // v1.23.52 (UG-12): structured proven flag rides every chunk.
                if (c.proven) p.proven = true
                p.chunks[c.idx] = c.steps
                p.have++
            } else {
                return null // duplicate chunk for a slot we already hold
            }
            if (p.have < p.total) return null
            // Complete: freeze it, stop tracking the gid.
            parts.remove(c.gid)
            done.add(c.gid)
            val steps = p.chunks.filterNotNull().flatten()
            // v1.23.52 (UG-4): the assembled TOTAL step count is bounded to
            // the store's own cap — `total` bounds CHUNKS (≤64), so a hostile
            // peer could legally assemble 64 x 16 = 1024 steps. Overrun =
            // drop the whole gesture, exactly like save()/decode() would.
            if (steps.isEmpty() || steps.size > MAX_STEPS) return null
            return UnlockGesture(
                id = c.gid,
                name = p.name,
                createdAtMs = p.atMs,
                targetDeviceId = "",
                provenUnlocked = p.proven,
                steps = steps,
            )
        }
    }
}

/** One recorded control command + the pause that preceded it. */
data class RecordedStep(
    /** "tap" | "swipe" | "path" | "key" | "long" | "dtap" | "pinch" —
     *  mirrors ControlProtocol's shapes (v1.23.86: the three advanced
     *  touch kinds). */
    val kind: String,
    /** Tap position / swipe start (normalized 0..1). */
    val nx: Double = 0.0,
    val ny: Double = 0.0,
    /** Swipe end (normalized 0..1). */
    val nx2: Double = 0.0,
    val ny2: Double = 0.0,
    /** Path stroke points (normalized 0..1). */
    val points: List<Pair<Double, Double>> = emptyList(),
    /** Swipe / path stroke duration (ms). */
    val durMs: Long = 0L,
    /** Key action: home | back | recents | notifs | lock. */
    val action: String = "",
    /** Recorded pause BEFORE this step (ms) — the replay's pacing. */
    val dtMs: Long = 0L,
    /**
     * v1.23.27: when this tap was observed on the kid's keyguard PIN pad,
     * the DIGIT its label carried ("0".."9") — display-only annotation
     * (digitsHint); the replay itself is still the recorded position.
     */
    val digit: String = "",
)

/** One saved unlock recording. */
data class UnlockGesture(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    /** Informational only — which phone it was recorded against. */
    val targetDeviceId: String,
    /**
     * v1.23.52 (realtime audit UG-12): STRUCTURALLY proven — this trail's
     * keyguard was observed UNLOCKED right after its steps (the kid's
     * honest local poll, never a wire-supplied name). Set only on the kid
     * at persist time; rides the ugrec wire ("ok") and the at-rest JSON
     * ("po"). bestUnlockTrust promotes this over the name heuristic.
     */
    val provenUnlocked: Boolean = false,
    val steps: List<RecordedStep>,
)
