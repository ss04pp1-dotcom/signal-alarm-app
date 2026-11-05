package com.signal.receiver.calls.rec

import android.content.Context
import android.util.Log
import com.signal.receiver.audio.PendingAudioCrypto
import com.signal.receiver.util.Constants
import java.io.File
import java.security.SecureRandom

/**
 * v1.23.0 KID SIDE — local pending store for finished-but-not-yet-uploaded
 * call recordings.
 *
 * Layout under filesDir/callrec/:
 *   {recId}.amr  — the recorded audio (AMR-WB);
 *   {recId}.meta — the [CallRecEntry] JSON, ENCRYPTED at rest with the
 *                  Keystore-wrapped AES-GCM envelope (PendingAudioCrypto,
 *                  alias "callrec_wrap" — the same protection class the
 *                  pending-audio queue and the notification buffer use).
 *
 * PRIVACY CONTRACT (the owner's spec): a recording leaves this phone ONLY
 * after the upload worker's every chunk write was ACKED by Firestore —
 * [remove] is called solely from that success path. A decrypt failure of a
 * MARKED meta file (lost/rotated Keystore key) is CORRUPT by the envelope
 * contract: both files are dropped, never uploaded (mirrors the
 * v1.22.13 pending-audio decision — never push ciphertext as "audio").
 *
 * Everything is best-effort and never throws: the recorder, the worker and
 * the heartbeat all probe this store inside their own try/catch.
 */
object CallRecStore {

    private const val TAG = "CallRecStore"
    private const val META_ALIAS = "callrec_wrap"
    private const val AUDIO_EXT = ".amr"
    private const val META_EXT = ".meta"

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, Constants.DIR_CALLREC).apply { mkdirs() }

    fun audioFile(ctx: Context, recId: String): File =
        File(dir(ctx), recId + AUDIO_EXT)

    private fun metaFile(ctx: Context, recId: String): File =
        File(dir(ctx), recId + META_EXT)

    /** A fresh, rules-safe recording id: "r<millis>_<hex4>" — the
     * [A-Za-z0-9_-] alphabet the kid-aware-7 rules pin doc ids to. */
    fun newRecId(): String {
        val suffix = StringBuilder()
        val rnd = SecureRandom()
        repeat(4) { suffix.append("0123456789abcdef"[rnd.nextInt(16)]) }
        return "r${System.currentTimeMillis()}_${suffix}"
    }

    /** The audio file the recorder should write into for [recId]. */
    fun createAudioFile(ctx: Context, recId: String): File = audioFile(ctx, recId)

    /**
     * v1.23.11 IN-CALL RESCUE — the scratch output for rescue attempt
     * [attempt] (1-based) while the SAME call keeps recording:
     * {recId}.pN.amr. NEVER the final {recId}.amr path — the recorder
     * holds its output open, so the swap must not touch the name the
     * previous attempt (or a later promote) uses. The orphan sweep still
     * matches the .amr suffix, so a process death mid-attempt cleans it.
     */
    fun rescueAudioFile(ctx: Context, recId: String, attempt: Int): File =
        File(dir(ctx), "$recId.p$attempt$AUDIO_EXT")

    /**
     * v1.23.11 — make a finished rescue attempt's scratch file the
     * recording's FINAL {recId}.amr (the name [pendingEntries] pairs with
     * the meta). Called ONLY after that attempt's recorder was closed;
     * same-directory rename, with a copy fallback for exotic filesystems.
     * Anything but a same-named/no file returns the usable path.
     */
    fun promoteRescueAudio(ctx: Context, recId: String, current: File?): File? {
        if (current == null) return null
        val final = audioFile(ctx, recId)
        if (current.absolutePath == final.absolutePath) return current
        return runCatching {
            if (!current.exists()) return@runCatching current
            final.delete()
            if (!current.renameTo(final)) {
                current.copyTo(final, overwrite = true)
                current.delete()
            }
            Log.i(TAG, "promoted rescue audio ${current.name} -> ${final.name}")
            final
        }.getOrDefault(current)
    }

    /**
     * Persist the finalized metadata next to the audio. Encrypted write
     * first; a Keystore/disk refusal falls back to plaintext — a queued
     * copy beats a lost recording (same trade the pending-audio queue
     * makes). Returns false when even the plaintext write failed.
     */
    fun finalize(ctx: Context, entry: CallRecEntry): Boolean = runCatching {
        val plain = entry.toJson().toByteArray(Charsets.UTF_8)
        val f = metaFile(ctx, entry.recId)
        val ok = PendingAudioCrypto.writeEncrypted(f, plain, META_ALIAS)
        if (!ok) f.writeBytes(plain)
        f.exists() && f.length() > 0
    }.getOrDefault(false)

    /** All pending entries with their audio files, oldest first. Corrupt
     *  metas (marked envelope that will not decrypt) are DROPPED together
     *  with their audio — never uploaded, never retried forever. */
    fun pendingEntries(ctx: Context): List<Pair<CallRecEntry, File>> {
        val out = ArrayList<Pair<CallRecEntry, File>>()
        val metas = dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(META_EXT) }
            ?: return out
        for (m in metas) {
            val recId = m.name.removeSuffix(META_EXT)
            val audio = audioFile(ctx, recId)
            val bytes = when (val r = PendingAudioCrypto.readEnvelope(m, META_ALIAS)) {
                is PendingAudioCrypto.ReadResult.Decrypted -> r.bytes
                PendingAudioCrypto.ReadResult.NotEncrypted -> runCatching {
                    m.readBytes()
                }.getOrNull()
                PendingAudioCrypto.ReadResult.Corrupt -> {
                    Log.w(TAG, "meta for $recId corrupt (Keystore key lost?) — dropping, never uploading ciphertext")
                    null
                }
            }
            val entry = bytes?.toString(Charsets.UTF_8)?.let { CallRecEntry.fromJson(it) }
            when {
                entry == null || !audio.exists() || audio.length() == 0L -> {
                    // Corrupt / half-written pair — dead weight, drop it.
                    runCatching { m.delete() }
                    runCatching { audio.delete() }
                }
                else -> out.add(entry to audio)
            }
        }
        return out.sortedBy { it.first.startedAt }
    }

    /** How many recordings are still waiting for an upload window. */
    fun pendingCount(ctx: Context): Int =
        dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(META_EXT) }?.size ?: 0

    /** Delete BOTH local files of a fully-uploaded recording. */
    fun remove(ctx: Context, recId: String) {
        runCatching { metaFile(ctx, recId).delete() }
        runCatching { audioFile(ctx, recId).delete() }
    }

    /**
     * Sweep orphaned audio: a process death mid-call can leave an .amr
     * whose .meta was never written (the finalize never ran). Anything
     * older than 30 minutes without a meta is garbage — the call is long
     * over, no metadata can ever be recovered for it.
     */
    fun sweepOrphans(ctx: Context) {
        runCatching {
            val cutoff = System.currentTimeMillis() - 30 * 60_000L
            dir(ctx).listFiles { f ->
                f.isFile && f.name.endsWith(AUDIO_EXT) && f.lastModified() < cutoff
            }?.forEach { f ->
                val recId = f.name.removeSuffix(AUDIO_EXT)
                if (!metaFile(ctx, recId).exists()) {
                    f.delete()
                    Log.i(TAG, "swept orphaned call audio ${f.name}")
                }
            }
        }
    }
}
