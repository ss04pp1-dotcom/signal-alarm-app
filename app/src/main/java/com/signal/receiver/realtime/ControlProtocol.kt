package com.signal.receiver.realtime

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

    /** Stroke duration bounds (ms) for swipes and path draws. */
    const val MIN_DURATION_MS = 40L
    const val MAX_DURATION_MS = 10_000L

    /** The navigation keys the kid can run as global actions. */
    val KEYS = setOf("home", "back", "recents", "lock", "notifs")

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
                    val d = durationOr(o)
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
                    Command.Path(seq, pts, durationOr(o))
                }
                "key" -> {
                    val k = o.optString("k")
                    if (k !in KEYS) return null
                    Command.Key(seq, k)
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun inUnit(v: Double): Boolean = v.isFinite() && v >= 0.0 && v <= 1.0

    private fun durationOr(o: JSONObject): Long {
        val d = o.optLong("d", 0L)
        return d.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
    }

    // ------------------------------------------------------------ kid->owner

    /** "ctl_ok:12" / "ctl_cancel:12" / "ctl_fail:12:display_off" */
    fun encodeAck(ack: Ack, seq: Long): String = when (ack) {
        Ack.Ok -> "ctl_ok:$seq"
        Ack.Cancelled -> "ctl_cancel:$seq"
        is Ack.Failed -> "ctl_fail:$seq:" + ack.reason.take(60)
    }

    /** Parse an ack line; null when it is not one. */
    fun parseAck(text: String): Pair<Long, Ack>? {
        if (text.startsWith("ctl_ok:")) {
            return text.removePrefix("ctl_ok:").toLongOrNull()?.let { it to Ack.Ok }
        }
        if (text.startsWith("ctl_cancel:")) {
            return text.removePrefix("ctl_cancel:").toLongOrNull()?.let { it to Ack.Cancelled }
        }
        if (text.startsWith("ctl_fail:")) {
            val rest = text.removePrefix("ctl_fail:")
            val idx = rest.indexOf(':')
            val (seqPart, reason) = if (idx >= 0) {
                rest.substring(0, idx) to rest.substring(idx + 1)
            } else {
                rest to ""
            }
            return seqPart.toLongOrNull()?.let { it to Ack.Failed(reason.take(60)) }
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
}
