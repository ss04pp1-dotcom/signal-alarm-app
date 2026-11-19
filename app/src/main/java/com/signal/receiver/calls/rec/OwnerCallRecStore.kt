package com.signal.receiver.calls.rec

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.util.CallRec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v1.23.0 OWNER SIDE — the local vault of RECEIVED call recordings.
 *
 * PRIVACY MODEL (the owner's spec, exactly):
 *   • the cloud copy of a recording is deleted ONLY after the audio has
 *     landed HERE (filesDir/callrec_owned/{recId}.amr + index.json) —
 *     verified by size, never assumed;
 *   • from then on THIS phone holds the only copy;
 *   • the owner can delete an entry any time, or export it to the phone's
 *     public Music library ("save to phone") — after which it behaves like
 *     any ordinary audio file (file managers, players, backups).
 *
 * The index is plaintext JSON (the owner's own phone, app-private dir —
 * same protection class as OwnerMediaStore's vault).
 */
object OwnerCallRecStore {

    private const val TAG = "OwnerCallRecStore"
    private const val INDEX = "index.json"
    private const val AUDIO_EXT = ".amr"

    /** One received recording, as shown in the owner's Call Recordings card. */
    data class Owned(
        val recId: String,
        val did: String,
        val callAt: Long,
        val number: String,
        val name: String,
        val dir: String,
        val durSec: Long,
        val bytes: Long,
        val silent: Boolean,
        val src: String,
        val receivedAt: Long,
    )

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, CallRec.DIR_CALLREC_OWNED).apply { mkdirs() }

    fun audioFile(ctx: Context, recId: String): File? {
        val f = File(dir(ctx), recId + AUDIO_EXT)
        return if (f.exists() && f.length() > 0L) f else null
    }

    // ---------------------------------------------------------------- index

    private fun indexFile(ctx: Context): File = File(dir(ctx), INDEX)

    fun list(ctx: Context): List<Owned> = runCatching {
        val f = indexFile(ctx)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        val out = ArrayList<Owned>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val recId = o.optString("recId")
            if (recId.isBlank()) continue
            out.add(
                Owned(
                    recId = recId,
                    did = o.optString("did"),
                    callAt = o.optLong("callAt"),
                    number = o.optString("number"),
                    name = o.optString("name"),
                    dir = o.optString("dir").ifBlank { "unknown" },
                    durSec = o.optLong("durSec"),
                    bytes = o.optLong("bytes"),
                    silent = o.optBoolean("silent", false),
                    src = o.optString("src"),
                    receivedAt = o.optLong("receivedAt"),
                )
            )
        }
        // Drop entries whose audio file vanished (manual dir wipe etc.).
        out.filter { audioFile(ctx, it.recId) != null }
    }.getOrDefault(emptyList())

    /** Atomically add one entry + its audio. Returns false when the audio
     *  write failed — the caller must then KEEP the cloud copy. */
    fun save(ctx: Context, meta: FirestoreRepository.CallRecMeta, audio: ByteArray): Boolean {
        val target = File(dir(ctx), meta.recId + AUDIO_EXT)
        return runCatching {
            // v1.23.33 (audit M-62): the shared atomic write — this was one
            // of eight drifting tmp+rename copies.
            // v1.23.75 (audit STO-03): verified write — a failed chain left
            // the previous same-size recording in place (CBR AMR lengths
            // repeat), the old size-only check declared victory, and the
            // caller wiped the cloud copy of the ONLY remaining version.
            if (!com.signal.receiver.storage.AtomicWrite.writeBytesVerified(target, audio)) return false

            val current = list(ctx).toMutableList()
            current.removeAll { it.recId == meta.recId }
            current.add(
                Owned(
                    recId = meta.recId,
                    did = meta.did,
                    callAt = meta.callAt,
                    number = meta.number,
                    name = meta.name,
                    dir = meta.dir,
                    durSec = meta.durSec,
                    bytes = audio.size.toLong(),
                    silent = meta.silent,
                    src = meta.src,
                    receivedAt = System.currentTimeMillis(),
                )
            )
            writeIndex(ctx, current)
            true
        }.getOrDefault(false)
    }

    /** Delete one recording's local copy (owner's explicit delete). */
    fun delete(ctx: Context, recId: String): Boolean = runCatching {
        val current = list(ctx).toMutableList()
        val before = current.size
        current.removeAll { it.recId == recId }
        audioFile(ctx, recId)?.delete()
        writeIndex(ctx, current)
        current.size < before || audioFile(ctx, recId) == null
    }.getOrDefault(false)

    private fun writeIndex(ctx: Context, entries: List<Owned>) {
        val arr = JSONArray()
        entries.sortedByDescending { it.callAt }.forEach { e ->
            arr.put(
                JSONObject()
                    .put("recId", e.recId)
                    .put("did", e.did)
                    .put("callAt", e.callAt)
                    .put("number", e.number)
                    .put("name", e.name)
                    .put("dir", e.dir)
                    .put("durSec", e.durSec)
                    .put("bytes", e.bytes)
                    .put("silent", e.silent)
                    .put("src", e.src)
                    .put("receivedAt", e.receivedAt)
            )
        }
        val f = indexFile(ctx)
        val tmp = File(dir(ctx), INDEX + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    // ---------------------------------------------------------- "save to phone"

    /**
     * Export one recording into the phone's PUBLIC Music library
     * (Music/Call Recordings/). On Android 10+ this goes through
     * MediaStore (no permission needed, visible to every player / file
     * manager); below 10 it falls back to the app-specific external music
     * dir and returns that path as a plain "file://" Uri with an honest
     * note (the owner's phone is far newer than that in practice).
     * Returns null on failure.
     */
    fun exportToMusic(ctx: Context, owned: Owned): Uri? {
        val src = audioFile(ctx, owned.recId) ?: return null
        val bytes = runCatching { src.readBytes() }.getOrNull() ?: return null
        val display = buildString {
            append("Call")
            append(' ')
            if (owned.name.isNotBlank()) append(owned.name.replace(Regex("[^A-Za-z0-9 ._+-]"), ""))
            else if (owned.number.isNotBlank()) append(owned.number.replace(Regex("[^A-Za-z0-9 ._+-]"), ""))
            else append("unknown")
            append(' ')
            append(java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date(owned.callAt)))
            append(".amr")
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, display)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/amr")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Call Recordings")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                try {
                    val os = resolver.openOutputStream(uri)
                        ?: error("openOutputStream returned null")
                    os.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    uri
                } catch (t: Exception) {
                    // v1.23.33 (audit L-58): a null stream used to commit an
                    // EMPTY file as success, and a write throw left the
                    // IS_PENDING row orphaned. Delete + rethrow-to-null now.
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
            } else {
                @Suppress("DEPRECATION")
                val musicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    "Call Recordings",
                ).apply { mkdirs() }
                val out = File(musicDir, display)
                out.writeBytes(bytes)
                Uri.fromFile(out)
            }
        }.onFailure { Log.e(TAG, "exportToMusic failed: ${it.message}") }
            .getOrNull()
    }
}
