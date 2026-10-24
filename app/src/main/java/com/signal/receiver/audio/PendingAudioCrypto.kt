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
 * File layout: [12-byte IV][AES-256-GCM ciphertext+tag]. Files written by
 * pre-v1.21.5 builds are plaintext — [readDecrypted] returns null for those
 * and the caller falls back to a legacy plaintext read, so an update never
 * strands old queue entries.
 *
 * v1.22.3 (audit privacy): generalized with a [keyAlias] parameter so the
 * SAME protection wraps two more at-rest secrets — the kid notification
 * buffer (WhatsApp/Messenger preview text) and the account-link RSA private
 * key. The DEFAULT alias stays "pending_audio_wrap": existing queued files
 * were encrypted with that exact Keystore key and must stay readable.
 */
object PendingAudioCrypto {
    private const val KS_ALIAS = "pending_audio_wrap"
    private const val GCM_TAG_BITS = 128
    private const val IV_LEN = 12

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
     *  disk refused — the caller then falls back to the old plaintext write
     *  (a queued copy beats a lost recording). */
    fun writeEncrypted(file: File, plain: ByteArray, keyAlias: String = KS_ALIAS): Boolean = runCatching {
        val k = key(keyAlias) ?: return false
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k)
        val blob = c.iv + c.doFinal(plain)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return false
            }
        }
        true
    }.getOrDefault(false)

    /** Decrypt a queue file; null when unreadable OR written by an older
     *  plaintext-format build (the caller falls back to a plain read). */
    fun readDecrypted(file: File, keyAlias: String = KS_ALIAS): ByteArray? = runCatching {
        val raw = file.readBytes()
        if (raw.size <= IV_LEN) return null
        val k = key(keyAlias) ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            Cipher.DECRYPT_MODE, k,
            GCMParameterSpec(GCM_TAG_BITS, raw.copyOfRange(0, IV_LEN)),
        )
        c.doFinal(raw.copyOfRange(IV_LEN, raw.size))
    }.getOrNull()
}
