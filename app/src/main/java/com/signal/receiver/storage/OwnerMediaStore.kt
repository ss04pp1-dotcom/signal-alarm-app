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

    // =====================================================================
    // v1.23.85 (the "device change korle photo delete hoya jay" round) —
    // PER-DEVICE PHOTO SLOTS.
    //
    // THE FIELD REPORT: the owner switches the picker to another kid
    // phone (or a kid re-pairs onto a new install), and the previous
    // phone's photos are GONE. Root cause: the photo vault was ONE
    // global pair of files — a capture from device B silently REPLACED
    // device A's saved front/back photos, and the F-10 switch clear
    // emptied the screen. Each kid device now owns its own pair
    // ("front_<did>.jpg" / "back_<did>.jpg"); a capture from B never
    // touches A's slot, and hydrating A after a switch shows A's own
    // photos again. The legacy global files migrate into the FIRST
    // non-own device's slots exactly once (the photo in them came from
    // whichever kid captured last — overwhelmingly the current kid).
    // Audio / screenshot keep the legacy global slots: the owner's
    // report was specifically photos ("sobi").
    // =====================================================================

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, DIR).apply { mkdirs() }

    private fun file(ctx: Context, name: String): File = File(dir(ctx), name)

    /** PURE (JVM-tested) — a deviceId folded into a filename-safe token.
     *  Device ids are UUID/hex in practice, but the store must never
     *  trust a remote-reported id to be path-safe: keep the boring
     *  alphabet, cap the length, and never return a blank token. */
    fun sanitizeDeviceId(deviceId: String): String =
        deviceId.trim()
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(64)

    private fun deviceFrontName(deviceId: String): String = "front_${sanitizeDeviceId(deviceId)}.jpg"
    private fun deviceBackName(deviceId: String): String = "back_${sanitizeDeviceId(deviceId)}.jpg"

    /** v1.23.85: one-time legacy migration — when a device's per-device
     *  slot does not exist yet but the old GLOBAL file does, the global
     *  file becomes this device's slot (rename, atomic on POSIX). Call
     *  it before reading a device's photos; safe to call repeatedly.
     *  NEVER call it for the owner's OWN device entry — the own entry
     *  never captures, and letting it inherit the legacy photo would
     *  strand it where no picker path ever shows it. */
    fun migrateLegacyPhotos(ctx: Context, deviceId: String) {
        val safe = sanitizeDeviceId(deviceId)
        if (safe.isBlank()) return
        runCatching {
            val legacyFront = file(ctx, FRONT)
            val devFront = file(ctx, deviceFrontName(deviceId))
            if (!devFront.exists() && legacyFront.exists()) {
                if (!legacyFront.renameTo(devFront)) {
                    // Cross-fs rename should be impossible (same dir); a
                    // plain copy+delete is the belt-and-braces fallback.
                    devFront.writeBytes(legacyFront.readBytes())
                    legacyFront.delete()
                }
            }
            val legacyBack = file(ctx, BACK)
            val devBack = file(ctx, deviceBackName(deviceId))
            if (!devBack.exists() && legacyBack.exists()) {
                if (!legacyBack.renameTo(devBack)) {
                    devBack.writeBytes(legacyBack.readBytes())
                    legacyBack.delete()
                }
            }
        }
    }

    // --- save (always REPLACES = only the latest is ever kept) ---
    // v1.21.5: every save returns whether it SUCCEEDED — the caller must
    // not wipe the cloud copy of a media item that never landed on disk
    // (disk-full / IO error used to destroy the only remaining version).

    fun saveAudio(ctx: Context, bytes: ByteArray): Boolean = write(ctx, AUDIO, bytes)
    fun saveScreenshot(ctx: Context, bytes: ByteArray): Boolean = write(ctx, SHOT, bytes)

    // --- photos (v1.23.85): PER-DEVICE, always REPLACES that device's own
    // pair — a capture from one kid phone never touches another phone's
    // slot (the "device change" round; see the block comment above). ---

    fun saveFront(ctx: Context, deviceId: String, bytes: ByteArray): Boolean =
        if (sanitizeDeviceId(deviceId).isBlank()) false
        else write(ctx, deviceFrontName(deviceId), bytes)

    fun saveBack(ctx: Context, deviceId: String, bytes: ByteArray): Boolean =
        if (sanitizeDeviceId(deviceId).isBlank()) false
        else write(ctx, deviceBackName(deviceId), bytes)

    /** v1.23.85: clear ONE device's photo pair (the privacy sweep of a
     *  device's OWN slots — never another phone's). */
    fun clearPhotos(ctx: Context, deviceId: String) {
        if (sanitizeDeviceId(deviceId).isBlank()) return
        file(ctx, deviceFrontName(deviceId)).delete()
        file(ctx, deviceBackName(deviceId)).delete()
    }

    // --- explicit clears (a NEW capture request deletes the previous one) ---

    fun clearAudio(ctx: Context) { file(ctx, AUDIO).delete() }
    fun clearScreenshot(ctx: Context) { file(ctx, SHOT).delete() }

    // --- read back (state hydration so the media survives app restarts) ---

    fun readAudioBase64(ctx: Context): String? = read(ctx, AUDIO)
    fun readScreenshotBase64(ctx: Context): String? = read(ctx, SHOT)

    /** v1.23.85: THIS kid device's saved front photo (null when it has
     *  none — the per-device slots start empty for every new device). */
    fun readFrontBase64(ctx: Context, deviceId: String): String? =
        if (sanitizeDeviceId(deviceId).isBlank()) null
        else read(ctx, deviceFrontName(deviceId))

    /** v1.23.85: THIS kid device's saved back photo. */
    fun readBackBase64(ctx: Context, deviceId: String): String? =
        if (sanitizeDeviceId(deviceId).isBlank()) null
        else read(ctx, deviceBackName(deviceId))

    // --- internals ---

    private fun write(ctx: Context, name: String, bytes: ByteArray): Boolean = runCatching {
        val target = file(ctx, name)
        // v1.23.33 (audit M-62): the shared atomic write (one of eight
        // drifting copies before).
        // v1.23.75 (audit STO-03): writeBytesVerified — the old presence+size
        // check called a FAILED write "saved" whenever the previous file
        // happened to be the same size (CBR-shaped payloads), the caller
        // then wiped the cloud copy, and the media was lost. The write
        // chain's own verdict + a content read-back now decide.
        AtomicWrite.writeBytesVerified(target, bytes)
    }.getOrDefault(false)

    private fun read(ctx: Context, name: String): String? = runCatching {
        val f = file(ctx, name)
        if (!f.exists() || f.length() == 0L) null
        else Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }.getOrNull()
}
