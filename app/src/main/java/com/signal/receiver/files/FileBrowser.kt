package com.signal.receiver.files

import android.content.Context
import android.os.Environment
import com.signal.receiver.util.FileTransfer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v1.12.0 — FILE MANAGER listing builder (kid side).
 *
 * Reads ONE directory of the primary shared storage in real time and packs
 * the result into a small JSON object that FirestoreRepository encrypts and
 * writes into the signal doc (usage_report flow — no database, nothing
 * stored locally, the folder is re-read fresh on every request).
 *
 * Wire format:
 *
 *   {
 *     "root": "/storage/emulated/0",
 *     "path": "/storage/emulated/0/Download",
 *     "total": 1234,            // real entry count (may exceed what we return)
 *     "truncated": true,        // true when only the first N entries returned
 *     "entries": [
 *       {"n":"WhatsApp","d":true,"s":0,"m":1699999999999},
 *       {"n":"report.pdf","d":false,"s":8123,"m":1699999999999},
 *       ...
 *     ]
 *   }
 *
 *   n = file name, d = is-directory, s = size bytes (files only), m = last
 *   modified epoch ms. Dirs sort first, then files — v1.23.4: within each
 *   group NEWEST FIRST (lastModified descending), the order the owner's
 *   file browser defaults to (owner request 2026-11-01: "notungulo prothome
 *   ashbe"). This ALSO decides the truncation window: a folder with more
 *   than FILE_LIST_MAX_ENTRIES entries ships the NEWEST ones, so the
 *   owner's local re-sort (name / oldest / largest) works on the entries
 *   that actually matter. Old owner apps simply display the received
 *   order — newest first, exactly the new default.
 *
 * SECURITY — path safety: only paths that canonicalize INSIDE the primary
 * external storage root are listed. A tampered signal (or a hand-crafted
 * Firestore doc) asking for /data/data/..., /proc/..., or a ../../ escape
 * gets a rejection, never a listing. System-only areas outside shared
 * storage are not part of this feature's contract.
 */
object FileBrowser {

    /** Sentinel the owner sends to ask for the storage root. */
    const val PATH_ROOT = "root"

    /**
     * v1.16.0 PHOTO PEEK — single source of truth for "is this a photo the
     * kid can decode + compress for an in-app preview". Both sides use it:
     * the kid's FileService refuses anything not on this list (with a clear
     * reason), and the owner's file browser offers VIEW only for these.
     * Deliberately conservative: HEIC/HEIF decode is OEM-inconsistent
     * below Android 10, so those fall back to the normal download path.
     * (An animated GIF previews as its first frame — good enough for a peek.)
     */
    fun isImageFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    /**
     * v1.17.0 VIDEO PEEK — same contract as photos, but the "preview" is a
     * frame thumbnail + duration/resolution metadata (the full file is far
     * too big to stream as a peek; DOWNLOAD already covers that). Chosen by
     * the kid's MediaMetadataRetriever support: MP4/3GP are guaranteed by
     * Android itself, WebM/MKV by the platform's bundled codecs — anything
     * exotic falls back to the plain download path with a clear reason.
     */
    fun isVideoFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    private val VIDEO_EXTENSIONS = setOf("mp4", "3gp", "webm", "mkv", "mov")

    /**
     * v1.17.0 AUDIO PEEK — the preview is duration + (when the file carries
     * one) the embedded album-art image, so the owner can recognize the
     * track without downloading it. AMR covers the app's own recordings;
     * OGG/OPUS cover WhatsApp voice notes on most ROMs.
     */
    fun isAudioFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in AUDIO_EXTENSIONS
    }

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "wav", "amr", "ogg", "opus", "flac", "wma"
    )

    /** v1.17.0: any of the three peekable media kinds. */
    fun isPeekableMediaName(name: String): Boolean =
        isImageFileName(name) || isVideoFileName(name) || isAudioFileName(name)

    /** Result of a listing attempt. */
    data class Listing(
        val path: String,
        val root: String,
        val total: Int,
        val truncated: Boolean,
        val json: String,
    )

    /** Resolve the device's primary external storage root, canonicalized. */
    fun storageRoot(): String = try {
        Environment.getExternalStorageDirectory().canonicalPath
    } catch (_: Exception) {
        Environment.getExternalStorageDirectory().absolutePath
    }

    /**
     * True when [rawPath] canonicalizes inside the shared-storage root and
     * refers to an existing directory we can read.
     */
    fun isSafeDirectory(rawPath: String): Boolean {
        // v1.23.33 (audit M-46): the ONE jail (see [jailedFile]) — this used
        // to be the first of FOUR hand-copied canonicalize-and-prefix checks.
        val dir = jailedFile(rawPath) ?: return false
        return dir.isDirectory && dir.canRead()
    }

    /**
     * v1.23.33 (audit M-46): THE storage-root jail — one implementation for
     * every caller (browse, download, peek). Canonicalizes [rawPath] and
     * returns the File only when it sits INSIDE the shared-storage root;
     * null = rejected (escape attempt, unreadable path, gone). This is the
     * app's #1 security control — a hardening fix lands HERE now, once,
     * instead of in four drifting copies.
     *
     * v1.23.33 (audit L-35): [root] is injectable for the temp-dir JVM
     * suite (FileBrowserTest) — production callers keep the default.
     */
    fun jailedFile(rawPath: String?, root: String = storageRoot()): File? {
        if (rawPath.isNullOrBlank()) return null
        val canonical = try {
            File(rawPath.trim()).canonicalPath
        } catch (_: Exception) {
            return null
        }
        if (canonical != root && !canonical.startsWith("$root/")) return null
        return File(canonical)
    }

    /**
     * Build the listing JSON for [rawPath] (or the storage root when null /
     * blank / "root"). Returns null when the directory cannot be read
     * (revoked permission, deleted mid-run, not a directory) or the path is
     * unsafe — the caller turns that into a failed status with a reason.
     */
    fun listDirectory(context: Context, rawPath: String?): Listing? {
        val root = storageRoot()
        // v1.23.33 (audit M-46): the ONE jail (see [jailedFile]).
        val dir = if (rawPath.isNullOrBlank() || rawPath.trim() == PATH_ROOT) {
            File(root)
        } else {
            jailedFile(rawPath) ?: return null
        }
        if (!dir.isDirectory) return null

        val children = dir.listFiles() ?: return null

        // v1.23.4: dirs first, then NEWEST first within each group — so a
        // truncated listing (> FILE_LIST_MAX_ENTRIES) carries the newest
        // photos / videos / downloads, which is what the owner's default
        // view (and the owner request behind it) wants at the top. The
        // owner's app re-sorts its copy locally for the other modes.
        // v1.23.33 (audit M-47): ONE stat pass, then sort on the cached
        // values — the comparator used to stat() BOTH files on EVERY
        // comparison (~2n·log n syscalls; a 20k-file folder froze for
        // seconds behind one tap).
        val sorted = children
            .map { Triple(it, it.isDirectory, safeLastModified(it)) }
            .sortedWith(
                compareByDescending<Triple<File, Boolean, Long>> { it.second }
                    .thenByDescending { it.third }
            )
            .map { it.first }

        val total = sorted.size
        val shown = sorted.take(FileTransfer.FILE_LIST_MAX_ENTRIES)
        val truncated = total > shown.size

        val entries = JSONArray()
        shown.forEach { f ->
            // Defensive for pathological filesystems: skip nameless nodes.
            val name = f.name ?: return@forEach
            entries.put(
                JSONObject()
                    .put("n", name)
                    .put("d", f.isDirectory)
                    .put("s", if (f.isDirectory) 0L else safeLength(f))
                    .put("m", safeLastModified(f))
            )
        }

        val payload = JSONObject()
            .put("root", root)
            // v1.23.33 (audit M-46, CI compile fix): jailedFile() already
            // canonicalized; the root branch's File(root) is the root itself.
            .put("path", dir.absolutePath)
            .put("total", total)
            .put("truncated", truncated)
            .put("entries", entries)

        return Listing(
            path = dir.absolutePath,
            root = root,
            total = total,
            truncated = truncated,
            json = payload.toString(),
        )
    }

    /** length() can throw on some ROMs for weird nodes — never fatal. */
    private fun safeLength(f: File): Long = try {
        f.length()
    } catch (_: Exception) {
        0L
    }

    private fun safeLastModified(f: File): Long = try {
        f.lastModified()
    } catch (_: Exception) {
        0L
    }
}
