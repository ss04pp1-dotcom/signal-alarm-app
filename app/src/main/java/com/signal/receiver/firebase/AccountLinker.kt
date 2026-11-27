package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import com.signal.receiver.SignalApp
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import kotlinx.coroutines.delay

/**
 * v1.19.0 — ACCOUNT LINK: delivers the shared owner account to a phone that
 * has NO account UI (the sold/kid flavor) completely invisibly.
 *
 * WHY
 * ===
 * v1.18.0 required BOTH phones to sign in through an Account screen. On a
 * sold phone that screen is a problem twice over: it is visible to the holder
 * (blows the neutral app-label cover — "Google Play service" on the kid
 * build since v1.23.8) and it lets a curious holder see
 * the account email or sign the phone out. v1.19.0 removes every trace of
 * account UI from the kid build — the kid phone is linked REMOTELY by the
 * owner instead:
 *
 *  1. Every phone (both flavors) generates a one-time RSA-2048 keypair and
 *     publishes the PUBLIC key in its devices/{deviceId} doc.
 *  2. The owner opens Sender -> Manage devices -> LINK ACCOUNT on the kid
 *     device, re-enters the account password (verified locally via
 *     reauthenticate BEFORE anything is sent), and confirms.
 *  3. The owner's app encrypts {email, password} with RSA-OAEP(SHA-256) to
 *     that device's public key and writes a single `account_link` signal
 *     doc. Only the phone holding the private key can open it — anyone
 *     watching the database sees ciphertext.
 *  4. The kid phone receives it like any signal (FCM push + Firestore
 *     listener + catch-up), signs in with the account in the background,
 *     derives + stores the media key, marks its device doc
 *     accountLinked=true, and DELETES the credential doc immediately.
 *     Nothing appears on screen — no notification, no UI, no history entry
 *     on the kid build (it has no History tab).
 *
 * SECURITY NOTES
 * ==============
 *  - v1.22.3: the private key is ENCRYPTED at rest (Keystore-wrapped
 *    AES-GCM) in app-private storage (filesDir). It is KEPT after linking
 *    so the owner can re-link (e.g. after a password change revokes the
 *    kid's session). A Keystore wipe means the key is lost and the phone
 *    must be re-paired — accepted (same policy as the encrypted
 *    pending-audio queue).
 *  - The credential doc is RSA-2048/OAEP ciphertext; Firestore observers
 *     (still possible under the old open rules) learn nothing.
 *  - The doc is deleted the moment it is consumed, and its payload field is
 *     cleared even on the failure path.
 *  - An attacker cannot exploit LINK ACCOUNT to steal the account: only the
 *     owner's signed-in phone can send it, and it is encrypted to a public
 *     key the OWNER chose (a device entry visible in the owner's list).
 */
object AccountLinker {
    private const val TAG = "AccountLinker"
    private const val KEY_BITS = 2048
    private const val PRIVATE_KEY_FILE = "account_link_key.pk8"

    /** v1.22.6 (link diagnostics): machine-readable code describing the LAST
     *  apply attempt's failure — read by PairLinkClient right after a failed
     *  apply and forwarded to the Worker (/api/pair/report), which stamps it
     *  onto the signal doc so the owner's 4-minute watcher shows the REAL
     *  reason instead of the eternally-optimistic "Account sent…".
     *  Null = the last attempt succeeded (or none ran yet).
     *  Codes: decrypt_failed | signin_failed | signin_rate_limited |
     *  signin_terminal | apply_crash | anonymous_refused | foreign_origin.
     *  Internal setter: LinkApplyService marks apply_crash (same module). */
    @Volatile
    var lastFailureReason: String? = null
        internal set

    /** v1.22.3 (audit security): Keystore alias wrapping the private key
     *  file at rest (see [publicKeyForRegistration]). */
    private const val LINK_KEY_WRAP_ALIAS = "account_link_key_wrap"

    /** v1.19.4: sign-in attempts inside ONE apply (serve) — transient-heal. */
    private const val SIGN_IN_ATTEMPTS = 3
    private const val SIGN_IN_BACKOFF_MS = 4_000L

    /** In-memory cache of the public key (base64) so heartbeats never re-read the file twice. */
    @Volatile private var cachedPublicKeyB64: String? = null

    // -------------------------------------------------------------------------
    // Kid side (runs on EVERY phone, both flavors — harmless on the owner's)
    // -------------------------------------------------------------------------

    /** App-private file that holds this phone's RSA private key (PKCS#8, base64). */
    private fun privateKeyFile(context: Context): File =
        File(context.filesDir, PRIVATE_KEY_FILE)

    /**
     * The public key (base64 X.509) this phone should publish in its device
     * doc. Generates the keypair on first use. Returns null only if key
     * generation failed (never in practice — logged).
     *
     * v1.22.3 (audit security): the private key file is now ENCRYPTED at
     * rest (Keystore-wrapped AES-GCM via PendingAudioCrypto) — it used to
     * sit as plaintext base64 PKCS#8 in filesDir FOREVER, and whoever holds
     * the phone (or a raw filesystem copy) could read it. A legacy plaintext
     * file is transparently migrated on first read. If the Keystore ever
     * refuses, the old plaintext behavior is kept (a working link beats a
     * lost key).
     */
    // v1.23.70 (audit #22): SINGLE-FLIGHT. Two threads (a registration
    // racing the failed-apply heal) could both see no key file, both
    // generate a FRESH keypair, and both write — the loser's public key
    // was already published while the disk holds the winner's private
    // half, so the next link ciphertext failed to decrypt (the failed-
    // apply heal eventually self-corrects, but the owner's link attempt
    // in between dies). Synchronizing the whole read-or-generate path is
    // cheap (called only at registration) and makes keypair state
    // single-threaded by construction.
    @Synchronized
    fun publicKeyForRegistration(context: Context): String? {
        cachedPublicKeyB64?.let { return it }
        return runCatching {
            val file = privateKeyFile(context)
            if (file.isFile) {
                var pk8: ByteArray? = null
                when (val r = com.signal.receiver.audio.PendingAudioCrypto
                    .readEnvelope(file, LINK_KEY_WRAP_ALIAS)
                ) {
                    is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted -> {
                        pk8 = r.bytes
                        // v1.22.13: opportunistic re-mark — a marker-less
                        // envelope (v1.21.5–v1.22.12 write) re-encrypts with
                        // the v1.22.13 MARKER so a future lost-Keystore
                        // failure reads as Corrupt, not "legacy plaintext".
                        runCatching {
                            com.signal.receiver.audio.PendingAudioCrypto
                                .writeEncrypted(file, r.bytes, LINK_KEY_WRAP_ALIAS)
                        }
                    }
                    com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted -> {
                        // Legacy plaintext (pre-v1.22.3) — read it, then
                        // migrate it to encrypted-at-rest in place (best-effort).
                        val legacy = file.readBytes()
                        runCatching {
                            com.signal.receiver.audio.PendingAudioCrypto
                                .writeEncrypted(file, legacy, LINK_KEY_WRAP_ALIAS)
                        }
                        pk8 = legacy
                    }
                    com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt -> {
                        // v1.22.13 (audit): a MARKED envelope that will not
                        // decrypt (lost/rotated Keystore key, truncation). The
                        // old code fell through to a plaintext read of the
                        // CIPHERTEXT, base64-decoded garbage, failed, and this
                        // phone then published NO public key — it could never
                        // be linked again. RECOVER instead: discard the dead
                        // key and generate a FRESH keypair. The next
                        // registration publishes the new public key, the
                        // owner's next LINK ACCOUNT encrypts to it, and the
                        // link self-heals (the poller's failed-apply heal
                        // already re-registers after every failure).
                        Log.w(
                            TAG,
                            "link key file unreadable (Keystore key lost?) — " +
                                "generating a FRESH keypair; re-link will self-heal"
                        )
                        runCatching { file.delete() }
                        cachedPublicKeyB64 = null
                        // fall through to the fresh-generation path below
                    }
                    // Round 2 fix (callrec handoff): TRANSIENT Keystore
                    // refusal — the sealed private key is FINE. Non-local
                    // null return (no delete, NO fresh-keypair regeneration —
                    // regenerating on a blip would orphan a good key); the
                    // next registration reads the file normally again.
                    com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable -> {
                        Log.w(TAG, "Keystore busy — link key read deferred to next pass")
                        return null
                    }
                }
                if (pk8 != null) {
                    // v1.23.57 (full audit F-8): an unreadable key falls
                    // through to the FRESH-generation path below (the same
                    // self-healing the corrupt-envelope delete above uses)
                    // instead of throwing out of registration.
                    val pair = loadPrivateKey(String(pk8))
                    if (pair != null) {
                        val pubB64 = Base64.getEncoder().encodeToString(pair.publicKey.encoded)
                        cachedPublicKeyB64 = pubB64
                        return pubB64
                    }
                }
            }
            val fresh: KeyPair = KeyPairGenerator.getInstance("RSA").apply {
                initialize(KEY_BITS, SecureRandom())
            }.generateKeyPair()
            // Store ONLY the private half (PKCS#8, base64) — the public half
            // is re-derived from it (CRT parameters) whenever it is needed.
            // v1.22.3: encrypted at rest (see the function doc).
            val pk8 = Base64.getEncoder().encodeToString(fresh.private.encoded)
                .toByteArray(Charsets.UTF_8)
            if (!com.signal.receiver.audio.PendingAudioCrypto.writeEncrypted(
                    file, pk8, LINK_KEY_WRAP_ALIAS
                )
            ) {
                // v1.23.33 (audit L-12): one retry — Keystore flakes are often
                // transient (a cold KeyMint daemon on budget ROMs).
                val wrappedOnRetry = runCatching {
                    com.signal.receiver.audio.PendingAudioCrypto
                        .writeEncrypted(file, pk8, LINK_KEY_WRAP_ALIAS)
                }.getOrDefault(false)
                if (!wrappedOnRetry) {
                    // v1.23.47 (full-project audit F-16): MEMORY-ONLY. The
                    // old fallback wrote the RSA PRIVATE key (PKCS#8,
                    // base64) to disk in PLAINTEXT whenever the Keystore
                    // wrap failed twice — a raw filesystem copy of the app
                    // directory then yielded the exact key that decrypts
                    // every account-link credential ever sent to this
                    // phone. The trade the audit orders instead: the keypair
                    // is NOT persisted at all; the public key still gets
                    // published and THIS process can link normally, but a
                    // process restart generates a fresh keypair (the read
                    // path above already treats an unreadable key file as
                    // "generate fresh + re-link self-heals"). The owner's
                    // next link attempt fetches the NEW public key from the
                    // devices doc — a stale ciphertext sent to the dead key
                    // is rejected by the hard-failure rule v1.23.46 (F-04)
                    // added to the kid handler, never applied as garbage.
                    Log.e(
                        TAG,
                        "Keystore wrap failed twice — account-link private key " +
                            "NOT persisted (memory-only for this process, audit F-16); " +
                            "a restart will generate a fresh keypair and the next " +
                            "link attempt self-heals"
                    )
                }
            }
            val pubB64 = Base64.getEncoder().encodeToString(fresh.public.encoded)
            cachedPublicKeyB64 = pubB64
            pubB64
        }.getOrElse {
            Log.e(TAG, "keypair generation failed: ${it.message}")
            null
        }
    }

    private fun loadPrivateKey(pk8B64: String): KeyPairHolder? = runCatching {
        val kf = KeyFactory.getInstance("RSA")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pk8B64)))
        // The public key is NOT stored — recover it from the private modulus.
        // v1.23.57 (full audit F-8): a non-CRT provider key (exotic ROM
        // security provider) is an honest null — the caller fails that one
        // decrypt — instead of a ClassCastException out of the handler.
        val rsap = priv as? java.security.interfaces.RSAPrivateCrtKey ?: return null
        val pub = kf.generatePublic(
            java.security.spec.RSAPublicKeySpec(rsap.modulus, rsap.publicExponent)
        )
        KeyPairHolder(priv, pub)
    }.getOrNull()

    private class KeyPairHolder(val privateKey: PrivateKey, val publicKey: PublicKey)

    // -------------------------------------------------------------------------
    // Owner side (Sender -> Manage devices -> LINK ACCOUNT)
    // -------------------------------------------------------------------------

    /**
     * Encrypt the account credentials to the target device's published public
     * key. Output: base64(RSA-OAEP(SHA-256/SHA-256) ciphertext of the JSON
     * {"email":…,"password":…}). Explicit OAEPParameterSpec on BOTH sides so
     * provider-default MGF1 digests can never mismatch between phones.
     */
    fun encryptForDevice(publicKeyB64: String, email: String, password: String): String {
        val json = JSONObject().put("email", email).put("password", password).toString()
        return encryptStringForDevice(publicKeyB64, json)
    }

    /**
     * v1.23.46 (full-project audit F-04): the generic RSA-OAEP seal for any
     * short secret bound for ONE device — the account_link credentials and
     * (new) the set_password PIN share this exact cipher spec so both sides
     * can never disagree on provider-default MGF1 digests. Bounded by
     * RSA-2048/OAEP's ~190-byte plaintext ceiling (the PIN is 4-16 chars,
     * the credential JSON ~100).
     */
    fun encryptStringForDevice(publicKeyB64: String, plaintext: String): String {
        val pub = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyB64)))
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
            init(
                Cipher.ENCRYPT_MODE, pub,
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
        }
        return Base64.getEncoder().encodeToString(
            cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        )
    }

    // -------------------------------------------------------------------------
    // Receiver side (invoked by SignalHandler for the account_link signal)
    // -------------------------------------------------------------------------

    /**
     * Consume an incoming account_link signal doc (the FIRESTORE delivery
     * path — live listener / FCM wake / catch-up, which all read the doc
     * directly). Returns true on success.
     */
    suspend fun handleLinkSignal(app: SignalApp, signalId: String): Boolean {
        // 1. Fetch the encrypted payload + the doc's senderUid in ONE read.
        val (payload, senderUid) = app.firestoreRepository.getSignalPayloadAndSender(signalId)
        if (payload.isNullOrBlank()) {
            Log.w(TAG, "account_link $signalId has no payload — ignoring")
            return false
        }
        // 2. v1.22.3 (audit H3): ORIGIN AUTHENTICATION. The payload's RSA
        //    encryption only proves "someone encrypted to THIS phone's
        //    public key" — and that key is (or was) world-readable in the
        //    devices doc under the old open rules. Anyone who could CREATE
        //    a signal doc could deliver THEIR OWN credentials and this
        //    phone would silently sign into the ATTACKER's account (media
        //    key + session replaced). Two guards close that:
        //    • a phone already on the shared account (the owner phone, or
        //      a paired kid — its custom token carries the SAME uid) only
        //      accepts a link whose senderUid equals the account uid —
        //      exactly what the owner's sendAccountLinkSignal writes;
        //    • an ANONYMOUS (unlinked) phone refuses the direct path
        //      outright: the Worker pairing channel (/api/pair/poll,
        //      pairAnonUid-bound to the session that registered this
        //      device) is the only trusted delivery for a phone with no
        //      session to verify against. SignalHandler's existing
        //      fallback routes there.
        val accountUid = app.authGate.accountUser()?.uid
        if (accountUid == null) {
            Log.w(
                TAG,
                "account_link $signalId: direct path refused for anonymous/unlinked " +
                    "session — worker pairing channel only"
            )
            lastFailureReason = "anonymous_refused"
            return false
        }
        if (senderUid != accountUid) {
            Log.e(
                TAG,
                "account_link $signalId REJECTED: senderUid " +
                    "${senderUid ?: "<missing>"} != account uid — foreign-origin " +
                    "credential delivery"
            )
            lastFailureReason = "foreign_origin"
            app.firestoreRepository.clearSignalPayload(signalId)
            return false
        }
        return applyLinkPayload(app, signalId, payload)
    }

    /**
     * v1.19.1: the decrypt → sign-in → cleanup tail, shared by BOTH
     * delivery paths:
     *  • handleLinkSignal — Firestore direct read (open rules / already
     *    linked phones);
     *  • PairLinkClient.pollOnce — the WORKER pairing channel, for a
     *    freshly installed kid phone under the LOCKED rules, which cannot
     *    read the signal doc but still holds the RSA private key.
     * The payload is the same base64 RSA-OAEP ciphertext either way. Every
     * failure path clears the doc's payload so credentials never linger in
     * the database — even as ciphertext. (Round 2 fix pairing#7, kdoc
     * honesty: the FAILED status itself is stamped by the callers —
     * SignalHandler's account_link branch on the direct path, the Worker's
     * /api/pair/report on the poll path; clearSignalPayload only wipes the
     * payload field.)
     */
    suspend fun applyLinkPayload(app: SignalApp, signalId: String, payloadB64: String): Boolean {
        val context = app.applicationContext
        val repo = app.firestoreRepository
        // 1. Decrypt with THIS phone's private key.
        val creds = runCatching { decryptWithLocalKey(context, payloadB64) }.getOrNull()
        if (creds == null) {
            Log.e(TAG, "account_link $signalId could not be decrypted (no/wrong key)")
            lastFailureReason = "decrypt_failed"
            repo.clearSignalPayload(signalId)
            return false
        }
        // 2. Sign in with the shared account — v1.19.4: RETRY the sign-in on
        //    transient failures. On a slow link (kid phone riding the owner's
        //    hotspot at ~0.5 KB/s) a single await() can die on a network
        //    blip, and every failed apply burned one of the worker's
        //    PAIR_SERVE_MAX serves — 3 blips and the link was silently dead
        //    ("save hosse, linked hosse na"). Terminal errors (wrong
        //    password / provider config / rate limit) skip the retries.
        var signedInOk = false
        var lastError: Throwable? = null
        for (attempt in 1..SIGN_IN_ATTEMPTS) {
            val r = app.authGate.signInAccountFromLink(creds.first, creds.second)
            if (r.isSuccess) {
                signedInOk = true
                break
            }
            lastError = r.exceptionOrNull()
            Log.w(TAG, "account_link sign-in attempt $attempt failed: ${lastError?.message}")
            val m = lastError?.message?.lowercase() ?: ""
            val terminal = m.contains("too many requests") ||
                m.contains("operation not allowed") ||
                m.contains("configuration_not_found") ||
                m.contains("admin-restricted-operation") ||
                // Enumeration-protected generic error covers wrong password
                // AND unknown account — retrying cannot change the outcome.
                m.contains("incorrect, malformed or has expired")
            if (terminal) break
            if (attempt < SIGN_IN_ATTEMPTS) delay(SIGN_IN_BACKOFF_MS * attempt)
        }
        if (!signedInOk) {
            Log.e(TAG, "account_link sign-in failed after retries: ${lastError?.message}")
            lastFailureReason = when {
                (lastError?.message ?: "").lowercase().contains("too many requests") ->
                    "signin_rate_limited"
                (lastError?.message ?: "").lowercase().contains("operation not allowed") ||
                    (lastError?.message ?: "").lowercase().contains("configuration_not_found") ||
                    (lastError?.message ?: "").lowercase().contains("admin-restricted-operation") ||
                    (lastError?.message ?: "").lowercase().contains("incorrect, malformed or has expired") ->
                    "signin_terminal"
                else -> "signin_failed"
            }
            repo.clearSignalPayload(signalId)
            return false
        }
        // Round 2 fix (pairing#6): the DELETE now also runs BEFORE
        //    markDeviceLinked. The old order armed the worker's pairing gate
        //    (/api/pair/token refuses a device with accountLinked !== true,
        //    so no session swap was possible yet) and THEN wrote
        //    accountLinked=true while the credential doc still existed — a
        //    racing presence tick could pair + swap the session to the kid
        //    custom token inside the markLinked→delete window, and the
        //    kid-claims delete (and its payload-wipe fallback) is
        //    PERMISSION_DENIED by the rules (audit #1's exact verdict) —
        //    the ciphertext doc then sat for its 24 h TTL. Deleting first
        //    keeps every write inside the account-session-only window;
        //    markDeviceLinked (self-healed by every heartbeat registration)
        //    follows.
        // v1.23.70 (audit #1 — CRITICAL): DELETE the credential doc FIRST,
        //    while this phone still holds the shared ACCOUNT session.
        //    The old order called presenceTick() before the delete — and on
        //    a KID phone presenceTick's ensurePaired() swaps the session to
        //    the KID custom token (signInWithCustomToken) BEFORE the delete
        //    runs, so the delete went out under the kid token. The rules
        //    allow a kid to delete only resource.data.did == myDid() — a
        //    signal doc carries NO did (only targetDeviceId) — so the delete
        //    was PERMISSION_DENIED every time the network was up, the
        //    fallback clearSignalPayload wiped only the payload field, and
        //    the emptied credential doc sat in Firestore for up to 26 h
        //    (TTL). Deleting here (owner session, isOwner() short-circuit)
        //    removes the whole doc the moment the link is consumed.
        val deleted = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            // v1.23.73 (audit FB-02): NonCancellable — a ROM kill cancelling
            // this coroutine between the sign-in and the delete used to
            // abandon the credential doc unconsumed (up to 26 h TTL in
            // Firestore). The delete (and its fallback wipe) must survive
            // the cancellation and finish.
            val d = repo.deleteSignal(signalId).isSuccess
            if (!d) {
                // At minimum wipe the payload field; TTL cleanup takes the doc later.
                repo.clearSignalPayload(signalId)
            }
            d
        }
        // 3. Success: mark this device linked (fast feedback for the owner's
        //    Manage-devices list; the next heartbeat re-confirms it anyway)
        //    under the ACCOUNT session this phone now holds.
        //    v1.23.73 (audit FB-02): CancellationException is RETHROWN — the
        //    per-step runCatching used to swallow it (a ROM kill cancelling
        //    this coroutine mid-apply left a zombie that kept "succeeding"
        //    through the remaining steps with cancellation ignored).
        runCatching { repo.markDeviceLinked(creds.first) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        // v1.21.1 (rollout sequencing): this phone now holds the shared
        // ACCOUNT session again. If it had already paired as a kid — e.g. it
        // swapped its anonymous pre-link session before this link arrived,
        // or this is a RE-LINK after a password change — the local paired
        // flag is now STALE: PairingGate would see paired=true and never
        // re-pair, leaving the kid phone on the owner-power account session
        // forever. Resetting here lets the next presence tick re-pair from
        // the account uid (the same uid the Worker mints from, so every
        // pairing binding stays intact).
        if (com.signal.receiver.util.AppMode.KID) {
            runCatching { app.settingsStore.setPaired(false) }
                .onFailure { Log.w(TAG, "paired-flag reset failed: ${it.message}") }
        }
        runCatching { app.presenceTick() }
        // v1.19.14 (audit L2): the signals fallback listener may be deep in
        // a PERMISSION_DENIED backoff from the unlinked days — poke it
        // awake now that this phone is on the account (its signals query
        // is allowed again, so the reattach succeeds and the backoff
        // resets to the normal 30 s cadence).
        SignalsListener.poke()
        Log.i(TAG, "account_link $signalId applied — device now on the shared account")
        lastFailureReason = null
        return true
    }

    /** RSA-decrypt the payload back into (email, password). Null on any failure. */
    private fun decryptWithLocalKey(context: Context, payloadB64: String): Pair<String, String>? {
        val file = privateKeyFile(context)
        if (!file.isFile) return null
        // v1.22.11 CRITICAL FIX (the "link hosse na" bug): since v1.22.3 the
        // private key is stored ENCRYPTED at rest, but THIS read path still
        // treated the file as plaintext base64 PKCS#8 — so every link decrypt
        // failed with "no/wrong key" even though the phone held the CORRECT
        // key. v1.22.13: migrated to the tri-state read — NotEncrypted keeps
        // the legacy-plaintext fallback for a pre-v1.22.3 file, while a
        // MARKED file that fails to decrypt (Corrupt — lost Keystore key)
        // returns null WITHOUT ever parsing ciphertext as base64 (the
        // publicKeyForRegistration recovery regenerates a fresh keypair on
        // the next registration, and the failed-apply heal re-publishes it,
        // so the owner's next send links cleanly).
        val pk8: ByteArray = when (val r = com.signal.receiver.audio.PendingAudioCrypto
            .readEnvelope(file, LINK_KEY_WRAP_ALIAS)
        ) {
            is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted -> r.bytes
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted ->
                file.readBytes() // legacy plaintext (pre-v1.22.3)
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt ->
                return null // real failure — never fall through to ciphertext
            // Round 2 fix (callrec handoff): transient Keystore — defer to
            // the next apply attempt (the failed-apply heal retries; the
            // sealed key file stays).
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable ->
                return null
        }
        // v1.23.57 (full audit F-8): null = unreadable key (corrupt /
        // non-CRT provider) — an honest failed decrypt, not a crash.
        val holder = loadPrivateKey(String(pk8)) ?: return null
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
            init(
                Cipher.DECRYPT_MODE, holder.privateKey,
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
        }
        val plain = cipher.doFinal(Base64.getDecoder().decode(payloadB64))
        val json = JSONObject(String(plain, Charsets.UTF_8))
        val email = json.optString("email").takeIf { it.isNotBlank() } ?: return null
        val password = json.optString("password").takeIf { it.isNotEmpty() } ?: return null
        return email to password
    }

    /**
     * v1.23.46 (audit F-04): RSA-open a [encryptStringForDevice] payload
     * with THIS phone's private key and return the plaintext — the
     * set_password handler's PIN arrives this way ("rsa1:<b64>"). Null on
     * any failure (no key, corrupt, wrong key). Shares the private-key
     * load + cipher spec with the account_link decryptor.
     */
    fun decryptStringWithLocalKey(context: Context, payloadB64: String): String? {
        val file = privateKeyFile(context)
        if (!file.isFile) return null
        val pk8: ByteArray = when (val r = com.signal.receiver.audio.PendingAudioCrypto
            .readEnvelope(file, LINK_KEY_WRAP_ALIAS)
        ) {
            is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted -> r.bytes
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted ->
                // Round 2 fix (pairing#8): the legacy plaintext read is the
                // one unguarded I/O in this function — an IOException here
                // escaped despite the "null on any failure" contract, and
                // the set_password handler then reported a crash instead of
                // password_decrypt_failed.
                runCatching { file.readBytes() }.getOrNull() ?: return null
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt ->
                return null
            // Round 2 fix (callrec handoff): transient Keystore — defer to
            // the next set_password attempt; the sealed key file stays.
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable ->
                return null
        }
        // v1.23.57 (full audit F-8): null = unreadable key (corrupt /
        // non-CRT provider) — an honest failed decrypt, not a crash.
        val holder = loadPrivateKey(String(pk8)) ?: return null
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
            init(
                Cipher.DECRYPT_MODE, holder.privateKey,
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
        }
        return runCatching {
            String(cipher.doFinal(Base64.getDecoder().decode(payloadB64)), Charsets.UTF_8)
        }.getOrNull()
    }
}
