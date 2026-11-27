package com.signal.receiver.audio

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * v1.21.5 (audit N6): at-rest encryption for the pending-audio retry queue.
 *
 * The queue holds base64 audio recorded on THIS phone until the upload
 * succeeds — previously written as PLAINTEXT into
 * filesDir/pending_audio/{signalId}.b64. The wrap key lives in the Android
 * Keystore (hardware-backed where available), so a raw file-system copy of
 * the queue directory yields nothing readable. Same protection class as
 * MediaKeyStore's disk cache.
 *
 * File layout: [4-byte marker][12-byte IV][AES-256-GCM ciphertext+tag].
 * Files written by pre-v1.21.5 builds are plaintext; files written by
 * v1.21.5–v1.22.12 are marker-less envelopes — [readEnvelope]'s legacy
 * path handles both, so an update never strands old queue entries.
 *
 * v1.22.3 (audit privacy): generalized with a [keyAlias] parameter so the
 * SAME protection wraps two more at-rest secrets — the kid notification
 * buffer (WhatsApp/Messenger preview text) and the account-link RSA private
 * key. The DEFAULT alias stays "pending_audio_wrap": existing queued files
 * were encrypted with that exact Keystore key and must stay readable.
 *
 * v1.22.13 (full-project audit): FORMAT MARKER + tri-state read. The old
 * binary contract ("null = try plaintext") could not tell a legacy
 * plaintext file from a marker-less envelope whose decrypt FAILED (lost /
 * rotated Keystore key) — the caller then read the CIPHERTEXT as plaintext
 * and, for the audio queue, uploaded garbage to the cloud as "audio",
 * silently losing a real recording. New writes carry the marker 0x7F'P''A''E'
 * (a leading 0x7F DEL byte is impossible in any legacy plaintext payload —
 * they are base64/JSON ASCII), and [readEnvelope] distinguishes
 * NotEncrypted (legacy ambiguity: caller may fall back to plaintext) from
 * Corrupt (marked envelope that will not decrypt: a REAL failure the caller
 * must report, never paper over).
 */
object PendingAudioCrypto {
    private const val KS_ALIAS = "pending_audio_wrap"
    private const val GCM_TAG_BITS = 128
    private const val IV_LEN = 12

    /** v1.22.13: new-encryption format marker. 0x7F (DEL) can never start a
     *  legacy plaintext file (base64/JSON ASCII), and the odds of a legacy
     *  marker-less envelope's random 12-byte IV opening with these exact
     *  four bytes are 2^-32. */
    private val MARKER = byteArrayOf(0x7F, 0x50, 0x41, 0x45) // DEL + "PAE"

    /** v1.23.69 (stability round): the legacy ambiguity gate. EVERY legacy
     *  plaintext form this object has ever guarded is ASCII — base64 (the
     *  audio queue, the SettingsStore/MediaKeyStore key slots), JSON (the
     *  TURN cache, unlock gestures, call-rec metas), PEM (the account-link
     *  key). A marker-less envelope that failed its GCM decrypt is
     *  high-entropy binary and can never pass this test, so the fallback can
     *  no longer hand CIPHERTEXT to a caller as "plaintext". Generous on
     *  purpose: any printable-ASCII + tab/CR/LF content counts (an EMPTY
     *  payload counts too — preserves the old short-file behavior).
     *  Visible for the v1.23.69 gate test (PendingAudioLegacyGateTest). */
    internal fun looksLikeLegacyPlaintext(raw: ByteArray): Boolean = raw.all { b ->
        val v = b.toInt() and 0xFF
        v == 0x09 || v == 0x0A || v == 0x0D || (v in 0x20..0x7E)
    }

    /** v1.22.13: unambiguous outcome of reading an at-rest file.
     *  • [Decrypted] — envelope opened, here are the plaintext bytes.
     *  • [NotEncrypted] — legacy file (pre-v1.21.5 plaintext, or a
     *    marker-less envelope that does not decrypt): the caller's legacy
     *    plaintext fallback applies.
     *  • [Corrupt] — a MARKED envelope whose decrypt failed (lost/rotated
     *    Keystore key, truncated file): a genuine failure. Never fall back
     *    to a plaintext read — that reads ciphertext.
     *  • [KeyUnavailable] — Round 2 fix (callrec handoff): the Keystore
     *    itself could not be reached/key fetched (transient: daemon busy,
     *    direct-boot, ROM hiccup). The FILE is fine; retrying later will
     *    open it. Callers must LEAVE the file alone — the old collapse of
     *    this case into Corrupt made permanent-delete policies (the call-rec
     *    pending queue drops Corrupt pairs) destroy GOOD sealed pairs on a
     *    transient Keystore blip. */
    sealed class ReadResult {
        class Decrypted(val bytes: ByteArray) : ReadResult()
        object NotEncrypted : ReadResult()
        object Corrupt : ReadResult()
        object KeyUnavailable : ReadResult()
    }

    private fun key(alias: String): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        kg.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        kg.generateKey()
    }.getOrNull()

    /** Atomic encrypted write (tmp + rename). False when the Keystore or the
     *  disk refused — the caller then decides its own fallback.
     *  Round 2 fix (liveaudio#6, kdoc drift): this doc used to promise "the
     *  caller then falls back to the old plaintext write (a queued copy
     *  beats a lost recording)" — no caller does that anymore:
     *  AudioService.queueForRetry DROPS the queued copy with a loud log
     *  (v1.23.47 audit F-26 — no recorded room audio at rest in plaintext),
     *  so the doc must not suggest one. v1.22.13: the blob now starts with
     *  [MARKER] so a future decrypt failure can be told apart from a legacy
     *  plaintext file. */
    fun writeEncrypted(file: File, plain: ByteArray, keyAlias: String = KS_ALIAS): Boolean = runCatching {
        val k = key(keyAlias) ?: return false
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k)
        val blob = MARKER + c.iv + c.doFinal(plain)
        // v1.23.33 (audit M-62): the shared atomic write (one of eight
        // drifting copies).
        com.signal.receiver.storage.AtomicWrite.writeBytes(file, blob)
    }.getOrDefault(false)

    /** v1.22.13: the unambiguous read. See [ReadResult] for the contract. */
    fun readEnvelope(file: File, keyAlias: String = KS_ALIAS): ReadResult = runCatching {
        val raw = file.readBytes()
        val marked = raw.size > MARKER.size + IV_LEN &&
            raw.copyOfRange(0, MARKER.size).contentEquals(MARKER)
        if (marked) {
            // Round 2 fix (callrec handoff): key() == null is TRANSIENT
            // (Keystore daemon busy / direct-boot) far more often than it
            // is a genuinely lost key — KeyUnavailable, not Corrupt, so
            // permanent-delete callers keep the file for the next pass.
            val k = key(keyAlias)
                ?: return@runCatching ReadResult.KeyUnavailable
            val ivStart = MARKER.size
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                Cipher.DECRYPT_MODE, k,
                GCMParameterSpec(GCM_TAG_BITS, raw.copyOfRange(ivStart, ivStart + IV_LEN)),
            )
            // A GCM failure here (lost/rotated key, truncated file) is a
            // REAL failure — surfaced as Corrupt, never as "plaintext".
            ReadResult.Decrypted(c.doFinal(raw.copyOfRange(ivStart + IV_LEN, raw.size)))
        } else {
            // Legacy path: pre-v1.21.5 plaintext OR a marker-less envelope
            // written by v1.21.5–v1.22.12. Try the envelope decrypt; when it
            // does not open, only PLAUSIBLE plaintext still qualifies — a
            // binary blob is an envelope we will never open (v1.23.69).
            val k = key(keyAlias)
            if (k != null && raw.size > IV_LEN) {
                val opened: ReadResult? = runCatching {
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(
                        Cipher.DECRYPT_MODE, k,
                        GCMParameterSpec(GCM_TAG_BITS, raw.copyOfRange(0, IV_LEN)),
                    )
                    ReadResult.Decrypted(c.doFinal(raw.copyOfRange(IV_LEN, raw.size)))
                }.getOrNull()
                when {
                    opened != null -> return@runCatching opened
                    looksLikeLegacyPlaintext(raw) ->
                        return@runCatching ReadResult.NotEncrypted
                    else -> return@runCatching ReadResult.Corrupt
                }
            }
            // Key unavailable or payload too short: the ambiguity gate
            // alone decides plaintext vs never-openable envelope. A
            // key-less non-plaintext blob is TRANSIENT (Round 2,
            // callrec handoff) — KeyUnavailable, not Corrupt.
            if (looksLikeLegacyPlaintext(raw)) ReadResult.NotEncrypted
            else if (k == null && raw.size > IV_LEN) ReadResult.KeyUnavailable
            else ReadResult.Corrupt
        }
    }.getOrDefault(ReadResult.Corrupt) // unreadable file (I/O) = corrupt

    /** Legacy binary read — kept for compatibility with call sites that
     *  have not migrated to [readEnvelope]. Null when the file did not
     *  decrypt: those callers treat null as "try plaintext". New code MUST
     *  use [readEnvelope] so a Corrupt result is never mistaken for
     *  NotEncrypted. */
    @Deprecated(
        "Cannot distinguish corrupt from plaintext — use readEnvelope",
        level = DeprecationLevel.WARNING,
    )
    fun readDecrypted(file: File, keyAlias: String = KS_ALIAS): ByteArray? =
        (readEnvelope(file, keyAlias) as? ReadResult.Decrypted)?.bytes

    // ------------------------------------------------------------------
    // v1.23.46 (full-project audit F-15): byte-level seal/open — the same
    // MARKER+IV+GCM envelope as the file API, for callers that persist the
    // sealed value somewhere other than a file (SettingsStore's
    // Keystore-wrapped DataStore slots).
    // ------------------------------------------------------------------

    /** Seal raw bytes; null when the Keystore refused (caller decides its
     *  own fallback). Same marker as file writes. */
    fun sealBytes(plain: ByteArray, keyAlias: String = KS_ALIAS): ByteArray? = runCatching {
        val k = key(keyAlias) ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k)
        MARKER + c.iv + c.doFinal(plain)
    }.getOrNull()

    /** Open a sealed blob. NotEncrypted means the blob was NOT written by
     *  [sealBytes] (a marked envelope it is not — the caller applies its
     *  own legacy interpretation of the raw blob it still holds); Corrupt
     *  means a marked envelope that will not open — a real failure, never
     *  paper over. */
    fun openBytes(blob: ByteArray, keyAlias: String = KS_ALIAS): ReadResult = runCatching {
        val marked = blob.size > MARKER.size + IV_LEN &&
            blob.copyOfRange(0, MARKER.size).contentEquals(MARKER)
        val k = key(keyAlias)
        if (marked) {
            // Round 2 fix (callrec handoff): transient Keystore refusal is
            // KeyUnavailable, not Corrupt — see readEnvelope's twin fix.
            if (k == null) return@runCatching ReadResult.KeyUnavailable
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                Cipher.DECRYPT_MODE, k,
                GCMParameterSpec(GCM_TAG_BITS, blob.copyOfRange(MARKER.size, MARKER.size + IV_LEN)),
            )
            ReadResult.Decrypted(c.doFinal(blob.copyOfRange(MARKER.size + IV_LEN, blob.size)))
        } else if (k != null && blob.size > IV_LEN) {
            // Marker-less envelope (the pre-v1.22.13 shape) — try it, then
            // apply the v1.23.69 ambiguity gate: plausible plaintext falls
            // through to NotEncrypted, binary that will not open is Corrupt.
            val opened: ReadResult? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(
                    Cipher.DECRYPT_MODE, k,
                    GCMParameterSpec(GCM_TAG_BITS, blob.copyOfRange(0, IV_LEN)),
                )
                ReadResult.Decrypted(c.doFinal(blob.copyOfRange(IV_LEN, blob.size)))
            }.getOrNull()
            when {
                opened != null -> return@runCatching opened
                looksLikeLegacyPlaintext(blob) -> ReadResult.NotEncrypted
                else -> return@runCatching ReadResult.Corrupt
            }
        } else {
            if (looksLikeLegacyPlaintext(blob)) ReadResult.NotEncrypted
            // Round 2 fix (callrec handoff): a key-less binary blob is a
            // transient refusal — KeyUnavailable, not Corrupt.
            else if (k == null && blob.size > IV_LEN) ReadResult.KeyUnavailable
            else ReadResult.Corrupt
        }
    }.getOrDefault(ReadResult.Corrupt)

    // ------------------------------------------------------------------
    // v1.23.47 (full-project audit F-27): CHUNKED file seal/open for LARGE
    // payloads (the call-recording .amr, up to the 2 h cap's ~14 MB) that
    // must not be held in RAM as one array and cannot use
    // [writeEncrypted]'s single-shot envelope. Layout: 8-byte magic
    // "CRSEAL01" + repeat([4-byte BE length][sealBytes chunk]) until EOF.
    // 512 KB chunks bound the peak heap to one chunk + its sealed twin.
    // ------------------------------------------------------------------

    private val LARGE_MAGIC = "CRSEAL01".toByteArray(Charsets.US_ASCII)
    private const val LARGE_CHUNK = 512 * 1024

    /** Seal [src] into [dst] chunk-by-chunk (atomic tmp+rename). False when
     *  the Keystore refused or the disk failed — [dst] is then NOT left
     *  behind and [src] is untouched. */
    fun sealFileLarge(src: File, dst: File, keyAlias: String = KS_ALIAS): Boolean = runCatching {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        var ok = true
        java.io.DataOutputStream(
            java.io.BufferedOutputStream(java.io.FileOutputStream(tmp))
        ).use { out ->
            out.write(LARGE_MAGIC)
            java.io.FileInputStream(src).use { fin ->
                val buf = ByteArray(LARGE_CHUNK)
                while (ok) {
                    var n = 0
                    while (n < buf.size) {
                        val r = fin.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n == 0) break // clean EOF between chunks
                    val chunk = if (n == buf.size) buf else buf.copyOf(n)
                    val sealed = sealBytes(chunk, keyAlias)
                    if (sealed == null) {
                        ok = false
                        break
                    }
                    out.writeInt(sealed.size)
                    out.write(sealed)
                    if (n < buf.size) break // short read = EOF reached
                }
            }
        }
        if (ok) {
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
        } else {
            tmp.delete()
        }
        ok
    }.getOrDefault(false)

    /** Open a file written by [sealFileLarge] into [dst] (the caller picks
     *  the destination — typically a cache temp). False when the file is
     *  not a sealed large envelope or any chunk fails to open. */
    fun openSealedFileLarge(src: File, dst: File, keyAlias: String = KS_ALIAS): Boolean =
        runCatching {
            val tmp = File(dst.parentFile, dst.name + ".tmp")
            var ok = true
            java.io.DataInputStream(
                java.io.BufferedInputStream(java.io.FileInputStream(src))
            ).use { inn ->
                val magic = ByteArray(LARGE_MAGIC.size)
                inn.readFully(magic)
                if (!magic.contentEquals(LARGE_MAGIC)) return@runCatching false
                java.io.DataOutputStream(
                    java.io.BufferedOutputStream(java.io.FileOutputStream(tmp))
                ).use { out ->
                    while (ok) {
                        val len = try { inn.readInt() } catch (_: java.io.EOFException) { break }
                        if (len <= 0 || len > LARGE_CHUNK + 4096) {
                            ok = false
                            break
                        }
                        val blob = ByteArray(len)
                        inn.readFully(blob)
                        when (val r = openBytes(blob, keyAlias)) {
                            is ReadResult.Decrypted -> out.write(r.bytes)
                            else -> {
                                ok = false
                                break
                            }
                        }
                    }
                }
            }
            if (ok) {
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            } else {
                tmp.delete()
            }
            ok
        }.getOrDefault(false)
}
