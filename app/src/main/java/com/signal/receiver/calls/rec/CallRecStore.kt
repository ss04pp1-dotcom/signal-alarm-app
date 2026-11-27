package com.signal.receiver.calls.rec

import android.content.Context
import android.util.Log
import com.signal.receiver.audio.PendingAudioCrypto
import com.signal.receiver.util.CallRec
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
    /** v1.23.47 (full-project audit F-27): the Keystore alias that seals
     *  the finalized .amr at rest. */
    private const val AUDIO_SEAL_ALIAS = "callrec_audio_wrap"
    private const val AUDIO_EXT = ".amr"
    private const val META_EXT = ".meta"

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, CallRec.DIR_CALLREC).apply { mkdirs() }

    fun audioFile(ctx: Context, recId: String): File =
        File(dir(ctx), recId + AUDIO_EXT)

    private fun metaFile(ctx: Context, recId: String): File =
        File(dir(ctx), recId + META_EXT)

    /** v1.23.47 (audit F-27): the SEALED twin of [audioFile] — what sits on
     *  disk once a recording has finalized (the plaintext .amr is deleted
     *  by [sealAudioAtRest] the moment the seal lands). */
    fun sealedAudioFile(ctx: Context, recId: String): File =
        File(dir(ctx), recId + AUDIO_EXT + ".enc")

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
     * Persist the finalized metadata next to the audio. v1.23.47 (audit
     * F-26): DROP + LOUD LOG, not the plaintext fallback — the meta carries
     * the other side's number/name/direction/duration, and the H-16 policy
     * every other at-rest secret follows now applies here too. A dropped
     * meta orphans the audio, which the 30-minute orphan sweep reaps — a
     * consistent, honest loss on a broken Keystore, never metadata in the
     * clear. Returns false when the sealed write failed.
     *
     * v1.23.47 (audit F-27): the AUDIO is sealed at rest here too (chunked
     * GCM, [PendingAudioCrypto.sealFileLarge]) — it used to sit in
     * plaintext until the upload succeeded, which offline can be DAYS. A
     * seal failure keeps the plaintext original + logs LOUDLY: the meta is
     * rebuildable state, but this file IS the recording — losing hours of
     * it to a Keystore flake is the worse side of that trade (documented
     * deliberately; the next finalize of the SAME recId retries).
     */
    fun finalize(ctx: Context, entry: CallRecEntry): Boolean = runCatching {
        val plain = entry.toJson().toByteArray(Charsets.UTF_8)
        val f = metaFile(ctx, entry.recId)
        val ok = PendingAudioCrypto.writeEncrypted(f, plain, META_ALIAS)
        if (!ok) {
            Log.e(
                TAG,
                "callrec meta seal FAILED for ${entry.recId} — meta NOT written in plaintext " +
                    "(audit F-26); the audio will be swept as an orphan"
            )
            return@runCatching false
        }
        if (!sealAudioAtRest(ctx, entry.recId)) {
            Log.e(
                TAG,
                "callrec audio seal FAILED for ${entry.recId} — plaintext on disk until " +
                    "upload (audit F-27 trade: the recording is kept)"
            )
        }
        f.exists() && f.length() > 0
    }.getOrDefault(false)

    /**
     * v1.23.47 (audit F-27): seal the finalized .amr into its .amr.enc twin
     * and delete the plaintext original. True when the sealed twin exists
     * (including already-sealed). False when the seal refused — the caller
     * decides (see [finalize]).
     */
    fun sealAudioAtRest(ctx: Context, recId: String): Boolean {
        val plain = audioFile(ctx, recId)
        val sealed = sealedAudioFile(ctx, recId)
        if (!plain.exists()) return sealed.exists() && sealed.length() > 0L
        if (!PendingAudioCrypto.sealFileLarge(plain, sealed, AUDIO_SEAL_ALIAS)) return false
        plain.delete()
        return true
    }

    /**
     * v1.23.47 (audit F-27): the PLAINTEXT file an uploader should read.
     * A sealed original unseals into a DETERMINISTIC cache temp
     * ("callrec_plain_<recId>.amr" — a retry that dies mid-run just
     * overwrites it next time, and Android sweeps cacheDir under pressure;
     * the minutes-long temp during an ACTIVE upload is the accepted,
     * documented window — the sealed original is what persists). A legacy
     * plaintext .amr (pre-v1.23.47 recording) is used as-is. Null = the
     * sealed original will not open (Keystore key lost / truncated) —
     * dead weight the caller drops like an empty file.
     */
    fun readableAudio(ctx: Context, recId: String, reported: File): File? {
        if (!reported.name.endsWith(".enc")) return reported
        val tmp = File(ctx.cacheDir, "callrec_plain_$recId.amr")
        return if (PendingAudioCrypto.openSealedFileLarge(reported, tmp, AUDIO_SEAL_ALIAS)) tmp
        else null
    }

    /** All pending entries with their audio files, oldest first. Corrupt
     *  metas (marked envelope that will not decrypt) are DROPPED together
     *  with their audio — never uploaded, never retried forever.
     *  v1.23.47 (audit F-27): the pair's audio is the SEALED twin when it
     *  exists (post-v1.23.47 recordings), the legacy plaintext .amr
     *  otherwise — the upload worker unseals via [readableAudio]. */
    fun pendingEntries(ctx: Context): List<Pair<CallRecEntry, File>> {
        val out = ArrayList<Pair<CallRecEntry, File>>()
        val metas = dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(META_EXT) }
            ?: return out
        for (m in metas) {
            val recId = m.name.removeSuffix(META_EXT)
            val audioSealed = sealedAudioFile(ctx, recId)
            val audioPlain = audioFile(ctx, recId)
            val audio = when {
                audioSealed.exists() && audioSealed.length() > 0L -> audioSealed
                audioPlain.exists() && audioPlain.length() > 0L -> audioPlain
                else -> null
            }
            val read = PendingAudioCrypto.readEnvelope(m, META_ALIAS)
            // Round 2 fix (callrec handoff): a TRANSIENT Keystore refusal
            // (daemon busy / direct-boot) must not reach the
            // Corrupt-=-delete path below — the sealed pair stays on
            // disk and the next worker pass reads it fine. Only a REAL
            // decrypt failure (Corrupt) drops the pair.
            if (read is PendingAudioCrypto.ReadResult.KeyUnavailable) {
                Log.w(TAG, "Keystore busy — keeping sealed pair for $recId, retrying next pass")
                continue
            }
            val bytes = when (read) {
                is PendingAudioCrypto.ReadResult.Decrypted -> read.bytes
                PendingAudioCrypto.ReadResult.NotEncrypted -> runCatching {
                    m.readBytes()
                }.getOrNull()
                PendingAudioCrypto.ReadResult.Corrupt -> {
                    Log.w(TAG, "meta for $recId corrupt (Keystore key lost?) — dropping, never uploading ciphertext")
                    null
                }
                PendingAudioCrypto.ReadResult.KeyUnavailable -> null // unreachable — handled above
            }
            val entry = bytes?.toString(Charsets.UTF_8)?.let { CallRecEntry.fromJson(it) }
            when {
                entry == null || audio == null -> {
                    // Corrupt / half-written pair — dead weight, drop it.
                    runCatching { m.delete() }
                    runCatching { audioSealed.delete() }
                    runCatching { audioPlain.delete() }
                }
                else -> out.add(entry to audio)
            }
        }
        return out.sortedBy { it.first.startedAt }
    }

    /** How many recordings are still waiting for an upload window. */
    fun pendingCount(ctx: Context): Int =
        dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(META_EXT) }?.size ?: 0

    /** Delete BOTH local files of a fully-uploaded recording (sealed twin
     *  included — v1.23.47, audit F-27). */
    fun remove(ctx: Context, recId: String) {
        runCatching { metaFile(ctx, recId).delete() }
        runCatching { audioFile(ctx, recId).delete() }
        runCatching { sealedAudioFile(ctx, recId).delete() }
    }

    /**
     * Sweep orphaned audio: a process death mid-call can leave an .amr
     * whose .meta was never written (the finalize never ran). Anything
     * older than 30 minutes without a meta is garbage — the call is long
     * over, no metadata can ever be recovered for it. v1.23.47 (audit
     * F-27): sealed .amr.enc twins get the same reap.
     */
    fun sweepOrphans(ctx: Context) {
        runCatching {
            val cutoff = System.currentTimeMillis() - 30 * 60_000L
            dir(ctx).listFiles { f ->
                f.isFile &&
                    // v1.23.57 (full audit K-6): the seal temp too — a process
                    // death mid-seal (PendingAudioCrypto.sealFileLarge writes
                    // {recId}.amr.enc.tmp before the rename) used to leave up
                    // to ~32 MB of ciphertext that NOTHING ever swept.
                    (f.name.endsWith(AUDIO_EXT) ||
                        f.name.endsWith(AUDIO_EXT + ".enc") ||
                        f.name.endsWith(AUDIO_EXT + ".enc.tmp")) &&
                    f.lastModified() < cutoff
            }?.forEach { f ->
                val recId = f.name.removeSuffix(".enc").removeSuffix(AUDIO_EXT)
                if (!metaFile(ctx, recId).exists()) {
                    f.delete()
                    Log.i(TAG, "swept orphaned call audio ${f.name}")
                }
            }
        }
    }
}
