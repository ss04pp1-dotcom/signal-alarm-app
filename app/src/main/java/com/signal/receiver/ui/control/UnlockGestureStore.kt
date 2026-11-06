package com.signal.receiver.ui.control

import android.content.Context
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

    // ---------------------------------------------------------------- files

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).also { it.mkdirs() }

    /** One gesture = one JSON file named by its id. */
    private fun fileFor(context: Context, id: String): File =
        File(dir(context), "$id.json")

    /** All saved gestures, newest first. Malformed files are skipped. */
    fun list(context: Context): List<UnlockGesture> {
        val files = runCatching { dir(context).listFiles() }.getOrNull() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".json") }
            .mapNotNull { f -> runCatching { decode(f.readText()) }.getOrNull() }
            .sortedByDescending { it.createdAtMs }
    }

    /**
     * Persist one gesture ATOMICALLY (tmp + rename — a half-written file
     * must never shadow an older good one), then prune beyond MAX_SAVED.
     */
    fun save(context: Context, gesture: UnlockGesture) {
        val f = fileFor(context, gesture.id)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(encode(gesture))
        if (!tmp.renameTo(f)) {
            // Cross-filesystem rename edge: fall back to copy + delete.
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
        prune(context)
    }

    fun delete(context: Context, id: String) {
        runCatching { fileFor(context, id).delete() }
    }

    private fun prune(context: Context) {
        runCatching {
            val files = dir(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            files.drop(MAX_SAVED).forEach { it.delete() }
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
            .put("steps", arr)
            .toString()
    }

    private fun decode(text: String): UnlockGesture? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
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
            steps = steps,
        )
    }

    internal fun stepToJson(s: RecordedStep): JSONObject {
        val o = JSONObject()
            .put("t", s.kind)
            .put("dt", s.dtMs)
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
        }
        return o
    }

    internal fun stepFromJson(o: JSONObject): RecordedStep? {
        val kind = o.optString("t")
        val dt = o.optLong("dt", MIN_DT_MS).coerceIn(MIN_DT_MS, MAX_DT_MS)
        fun d(name: String): Double {
            val v = o.optDouble(name, -1.0)
            return if (v.isFinite() && v in 0.0..1.0) v else -1.0
        }
        return when (kind) {
            "tap" -> {
                val x = d("x"); val y = d("y")
                if (x < 0 || y < 0) null
                else RecordedStep("tap", nx = x, ny = y, dtMs = dt)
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
            else -> null
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Clamp a live-recorded step into the persistable shape: pacing within
     * bounds, path points truncated to the protocol ceiling, swipe/path
     * durations within protocol bounds. Mirrors ControlProtocol's own
     * validation so a replayed step can never be rejected as malformed.
     */
    fun clampStep(step: RecordedStep): RecordedStep = step.copy(
        dtMs = step.dtMs.coerceIn(MIN_DT_MS, MAX_DT_MS),
        durMs = step.durMs.coerceIn(
            com.signal.receiver.realtime.ControlProtocol.MIN_DURATION_MS,
            com.signal.receiver.realtime.ControlProtocol.MAX_DURATION_MS,
        ),
        points = step.points.take(MAX_POINTS_PER_STEP),
    )

    /** Sanitize a user-typed name: trimmed, length-capped, never blank. */
    fun cleanName(raw: String): String =
        raw.trim().replace('\n', ' ').take(MAX_NAME_LEN).ifBlank { "Unlock" }
}

/** One recorded control command + the pause that preceded it. */
data class RecordedStep(
    /** "tap" | "swipe" | "path" | "key" — mirrors ControlProtocol's shapes. */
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
)

/** One saved unlock recording. */
data class UnlockGesture(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    /** Informational only — which phone it was recorded against. */
    val targetDeviceId: String,
    val steps: List<RecordedStep>,
)
