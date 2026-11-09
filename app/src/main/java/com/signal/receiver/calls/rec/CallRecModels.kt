package com.signal.receiver.calls.rec

import org.json.JSONObject
import com.signal.receiver.util.CallRec

/**
 * v1.23.0 AUTOMATIC CALL RECORDER — shared, pure-JVM models.
 *
 * One [CallRecEntry] is the kid-side metadata for ONE finished phone call
 * recording. It lives (encrypted at rest, PendingAudioCrypto alias
 * "callrec_wrap") next to its audio file in filesDir/callrec/ as
 * {recId}.meta until the upload worker has pushed every chunk to
 * /call_recordings — then both local files are deleted.
 *
 * Everything here is plain JSON over org.json so it is unit-testable on
 * the JVM exactly like ControlProtocol (the codec is exercised by
 * CallRecModelsTest).
 */
data class CallRecEntry(
    /** Firestore doc id AND local file stem: "r<millis>_<hex4>" — the
     * id-safe alphabet the kid-aware-7 rules pin meta + chunk ids to. */
    val recId: String,
    /** Wall clock when the call went off-hook (recording start). */
    val startedAt: Long,
    /** Wall clock when the call ended (recording stop). */
    val endedAt: Long,
    /** Matched from the system CallLog at finalize; "" when unreadable. */
    val number: String,
    /** Cached contact name from the CallLog; "" when none. */
    val name: String,
    /** "in" | "out" | "unknown" — from the CallLog type. */
    val dir: String,
    /** Recorded seconds (recorder elapsed; the CallLog duration wins when
     * it is positive and larger — a ROM can end the call log entry before
     * our recorder stops). */
    val durSec: Long,
    /** Audio bytes on disk at finalize time. */
    val bytes: Long,
    /** Container/codec id: "amr" (AMR-WB in a 3GP-ish file). */
    val format: String,
    /** True when the sampled maxAmplitude never crossed the silence floor
     * for the WHOLE call — the ROM mutes call audio for third-party apps.
     * Travels to the owner so an empty file is an honest badge, never a
     * dead player. */
    val silent: Boolean,
    /** The MediaRecorder.AudioSource name that produced this file. */
    val src: String,
) {
    fun toJson(): String = JSONObject()
        .put("v", 1)
        .put("recId", recId)
        .put("startedAt", startedAt)
        .put("endedAt", endedAt)
        .put("number", number)
        .put("name", name)
        .put("dir", dir)
        .put("durSec", durSec)
        .put("bytes", bytes)
        .put("format", format)
        .put("silent", silent)
        .put("src", src)
        .toString()

    companion object {
        fun fromJson(raw: String): CallRecEntry? = runCatching {
            val o = JSONObject(raw)
            val recId = o.optString("recId")
            if (recId.isBlank()) return@runCatching null
            CallRecEntry(
                recId = recId,
                startedAt = o.optLong("startedAt"),
                endedAt = o.optLong("endedAt"),
                number = o.optString("number"),
                name = o.optString("name"),
                dir = o.optString("dir").ifBlank { "unknown" },
                durSec = o.optLong("durSec"),
                bytes = o.optLong("bytes"),
                format = o.optString("format").ifBlank { "amr" },
                silent = o.optBoolean("silent", false),
                src = o.optString("src"),
            )
        }.getOrNull()
    }
}

/** The audio-source fallback chain the recorder walks, one call at a time.
 *  Order rationale (third-party call recording, no CAPTURE_AUDIO_OUTPUT):
 *   1. VOICE_COMMUNICATION — carries both sides on several ROMs (it is the
 *      echo-cancelled downlink+uplink mix the VoIP path uses);
 *   2. MIC — plain mic; the telephony stack usually keeps it open during
 *      calls on Android 8-10 (records near-end loud + some far-end);
 *   3. VOICE_RECOGNITION — unprocessed mic some ROMs route differently;
 *   4. VOICE_CALL — the raw call stream; needs the privileged
 *      CAPTURE_AUDIO_OUTPUT on most Android 9+ builds (usually silence),
 *      kept LAST as the long shot.
 * The source that produced the last NON-silent recording is pinned in
 * SettingsStore.callRecSource; a silent one rotates to the next entry.
 * v1.23.11: the rotation is now ALSO in-call — a source that stays
 * digitally silent past CallRec.CALLREC_RESCUE_GRACE_MS is swapped for
 * the next chain entry on the SAME call (each entry at most once), so a
 * ROM-muted first source costs the opening seconds, not the whole call.
 * The between-call rotation below remains the slow fallback for calls
 * shorter than the grace window. */
object CallRecSources {
    val CHAIN = listOf(
        "VOICE_COMMUNICATION",
        "MIC",
        "VOICE_RECOGNITION",
        "VOICE_CALL",
    )

    /** The source to try for the NEXT call: the pinned one when set, else
     *  the head of the chain. */
    fun next(pinned: String): String =
        CHAIN.firstOrNull { it == pinned } ?: CHAIN.first()

    /** The entry AFTER [current] (wraps) — the rotation applied when a
     *  recording came out silent. */
    fun rotate(current: String): String {
        val i = CHAIN.indexOf(current)
        return if (i < 0) CHAIN.first() else CHAIN[(i + 1) % CHAIN.size]
    }

    /** Map a chain name to MediaRecorder.AudioSource's int. */
    fun audioSourceConst(name: String): Int = when (name) {
        "VOICE_COMMUNICATION" -> android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
        "VOICE_RECOGNITION" -> android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION
        "VOICE_CALL" -> android.media.MediaRecorder.AudioSource.VOICE_CALL
        else -> android.media.MediaRecorder.AudioSource.MIC
    }
}
