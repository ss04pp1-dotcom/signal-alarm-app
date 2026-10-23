package com.signal.receiver.storage

import android.content.Context
import android.util.Base64
import java.io.File

/**
 * Owner-side local media vault. In practice only the SenderViewModel (full /
 * owner flavor) touches it — the kid flavor never runs that code.
 *
 * PRIVACY RULE (owner's request): the LATEST recording / photo / screenshot
 * lives ONLY on the owner's phone, and only ONE copy of each is kept:
 *  - a NEW recording replaces (deletes) the previous local audio file,
 *  - a NEW snapshot replaces the previous front/back photos,
 *  - a NEW screenshot replaces the previous one,
 *  - the cloud (Firestore) copy is wiped as soon as it has been received.
 *
 * Files live in filesDir (NOT cacheDir) so they survive app restarts and
 * are private to this app — other apps and users cannot read them without
 * root. Written via a .tmp file + rename so a crash mid-write can never
 * leave a half-written "latest" file behind.
 */
object OwnerMediaStore {

    private const val DIR = "owner_media"
    private const val AUDIO = "latest_audio.3gp"
    private const val FRONT = "latest_front.jpg"
    private const val BACK = "latest_back.jpg"
    private const val SHOT = "latest_screenshot.jpg"

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, DIR).apply { mkdirs() }

    private fun file(ctx: Context, name: String): File = File(dir(ctx), name)

    // --- save (always REPLACES = only the latest is ever kept) ---
    // v1.21.5: every save returns whether it SUCCEEDED — the caller must
    // not wipe the cloud copy of a media item that never landed on disk
    // (disk-full / IO error used to destroy the only remaining version).

    fun saveAudio(ctx: Context, bytes: ByteArray): Boolean = write(ctx, AUDIO, bytes)
    fun saveFront(ctx: Context, bytes: ByteArray): Boolean = write(ctx, FRONT, bytes)
    fun saveBack(ctx: Context, bytes: ByteArray): Boolean = write(ctx, BACK, bytes)
    fun saveScreenshot(ctx: Context, bytes: ByteArray): Boolean = write(ctx, SHOT, bytes)

    // --- explicit clears (a NEW capture request deletes the previous one) ---

    fun clearAudio(ctx: Context) { file(ctx, AUDIO).delete() }
    fun clearPhotos(ctx: Context) {
        file(ctx, FRONT).delete()
        file(ctx, BACK).delete()
    }
    fun clearScreenshot(ctx: Context) { file(ctx, SHOT).delete() }

    // --- read back (state hydration so the media survives app restarts) ---

    fun readAudioBase64(ctx: Context): String? = read(ctx, AUDIO)
    fun readFrontBase64(ctx: Context): String? = read(ctx, FRONT)
    fun readBackBase64(ctx: Context): String? = read(ctx, BACK)
    fun readScreenshotBase64(ctx: Context): String? = read(ctx, SHOT)

    // --- internals ---

    private fun write(ctx: Context, name: String, bytes: ByteArray): Boolean = runCatching {
        val target = file(ctx, name)
        val tmp = File(target.parentFile, "$name.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            // rename over an existing file can fail on some filesystems
            target.delete()
            if (!tmp.renameTo(target)) tmp.delete()
        }
        // v1.21.5: success is verified by the file's PRESENCE and SIZE —
        // a failed rename chain (both attempts refused) must report false
        // so the caller keeps the cloud copy.
        target.exists() && target.length() == bytes.size.toLong()
    }.getOrDefault(false)

    private fun read(ctx: Context, name: String): String? = runCatching {
        val f = file(ctx, name)
        if (!f.exists() || f.length() == 0L) null
        else Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }.getOrNull()
}
