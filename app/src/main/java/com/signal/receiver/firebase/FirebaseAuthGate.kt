package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.Base64

/**
 * Authentication gate — v1.18.0 (audit S2).
 *
 * The app now uses ONE shared EMAIL/PASSWORD account, signed in on BOTH
 * phones (owner + kid). This is what the locked-down Firestore rules and the
 * push backends authorize: a valid ID token whose email matches the owner
 * account. Anonymous auth is NO LONGER trusted as device authorization — a
 * phone still on an anonymous session (pre-v1.18.0 install, or signed out)
 * is "needs account setup" and the UI shows the Account screen.
 *
 * The account password ALSO derives the media-encryption key (see
 * [PayloadCrypto.deriveKeyFromPassword]) — both phones use the same
 * account, so both derive the same key and can read each other's encrypted
 * media while a database dump alone cannot.
 */
class FirebaseAuthGate(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val settingsStore: SettingsStore,
) {
    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }

    /**
     * v1.23.33 (audit L-90): ONE place derives + persists the media keys.
     * The PRIMARY enc2 key now uses the ACCOUNT-BOUND salt (the email rides
     * the KDF input — the old constant salt let one precomputed
     * password→key table serve every APK holder); the LEGACY constant-salt
     * twin is derived alongside and persisted purely so old enc2 blobs keep
     * decoding (it never encrypts anything new).
     */
    private suspend fun deriveAndPersistMediaKeys(password: String, email: String) {
        // v1.23.46 (full-project audit F-15): PBKDF2 is 600k now — BEFORE
        // the fresh derivation overwrites the persisted keys, stash the
        // keys this phone derived at the OLD 120k count (if any) as the
        // pre600 decode twins, so old enc2 blobs keep decoding after a
        // re-sign-in.
        runCatching {
            val prev = settingsStore.data.first()
            // Stash the CURRENT keys as the pre600 twins; when the current
            // slots are somehow blank keep any existing (even older) stash.
            val stashPrimary = prev.mediaKeyB64.ifBlank { prev.mediaKeyPre600B64 }
            val stashLegacy = prev.mediaKeyLegacyB64.ifBlank { prev.mediaKeyLegacyPre600B64 }
            if (stashPrimary.isNotBlank()) settingsStore.setMediaKeyPre600B64(stashPrimary)
            if (stashLegacy.isNotBlank()) settingsStore.setMediaKeyLegacyPre600B64(stashLegacy)
            PayloadCrypto.setPre600Twins(stashPrimary, stashLegacy)
        }
        // v1.23.69 (stability round): the two 600k-iteration PBKDF2 runs
        // MUST leave the caller's dispatcher — the Account screen calls
        // this from its Main rememberCoroutineScope(), and
        // withContext(NonCancellable) alone (the callers' pattern) changes
        // NO dispatcher, so every first-time setup + re-sign-in blocked the
        // main thread for seconds (ANR class). NonCancellable is kept so a
        // mid-derivation navigation still cannot produce the v1.19.2
        // half-signed-in state.
        val (keyBytes, legacyBytes) = withContext(NonCancellable + Dispatchers.Default) {
            PayloadCrypto.deriveKeyFromPassword(password, email) to
                PayloadCrypto.deriveKeyFromPassword(password)
        }
        PayloadCrypto.setDerivedKey(keyBytes)
        settingsStore.setMediaKeyB64(Base64.getEncoder().encodeToString(keyBytes))
        PayloadCrypto.setLegacyDerivedKey(legacyBytes)
        settingsStore.setMediaKeyLegacyB64(Base64.getEncoder().encodeToString(legacyBytes))
    }

    /**
     * v1.18.0: the user this phone must be signed in as for the locked
     * rules / backends to accept its writes: a NON-anonymous (email) user.
     * Null → the app must show the Account screen before anything else.
     */
    fun accountUser(): FirebaseUser? {
        val u = auth.currentUser ?: return null
        // An anonymous session (old install upgraded, or created before the
        // user finished setup) does not count — the rules check the email.
        return if (!u.isAnonymous) u else null
    }

    /** True when this phone still needs the one-time account setup / sign-in. */
    fun needsAccountUi(): Boolean = accountUser() == null

    /**
     * v1.19.2 FIX (the "signed in but Settings says Not signed in" state):
     * the FULL setup check. The old session-only gate missed a phone whose
     * sign-in was INTERRUPTED between the Firebase task completing (its own
     * background thread persists the session no matter what) and the local
     * DataStore writes — a force-close / navigation during the slow first
     * create round-trip (the owner phone, 2026-10-20, on a ~0.5 KB/s link)
     * left: Firebase session ALIVE + accountEmail/mediaKey NEVER WRITTEN.
     * The app then opened straight past the gate forever while Settings
     * showed "Not signed in" and LINK ACCOUNT refused to send.
     *
     * This check treats a phone as set up ONLY when BOTH halves exist: the
     * non-anonymous Firebase session AND the persisted local identity
     * (email + derived media key). A half-state re-shows the Account screen
     * once; re-signing in heals it completely (the media key is re-derived
     * from the re-typed password — the one thing that cannot be repaired
     * from the session alone).
     */
    suspend fun needsSetup(): Boolean {
        if (accountUser() == null) return true
        return runCatching {
            val s = settingsStore.data.first()
            s.accountEmail.isBlank() || s.mediaKeyB64.isBlank()
        }.getOrDefault(true)
    }

    /**
     * Best-effort silent sign-in for background paths (heartbeat, FCM wake).
     * - Already signed in with the account → returns its uid.
     * - Signed in ANONYMOUSLY (legacy session from an older version) → kept
     *   working but flagged: background writes still succeed until the locked
     *   rules go live; the UI banner comes from [needsAccountUi].
     * - Not signed in at all → tries anonymous so a freshly-opened app can
     *   still read/write under the OLD (open) rules; the Account screen is
     *   shown by the UI regardless.
     */
    suspend fun silentSignIn(): Result<String> = runCatching {
        auth.currentUser?.let { return@runCatching it.uid }
        val result = auth.signInAnonymously().await()
        val uid = result.user?.uid ?: error("Anonymous auth returned no user")
        uid
    }

    /**
     * v1.18.0: the account sign-in used by the Account screen.
     * Tries sign-in first; if the account does not exist yet (the FIRST
     * phone set up), creates it. On success: persists uid + email, derives
     * and stores the media key from the password, and returns the user.
     *
     * v1.19.1 FIX: newer Firebase projects ship EMAIL-ENUMERATION
     * PROTECTION — an unknown account, a wrong password AND a disabled
     * Email/Password provider all return the SAME generic
     * "The supplied auth credential is incorrect, malformed or has expired"
     * error. v1.18.0–v1.19.0 only fell through to account creation on
     * "no user record" / "user-not-found", so on those projects the FIRST
     * setup could never create the account (the exact error seen on the
     * owner phone 2026-10-19). Now: unless the failure is clearly terminal
     * (rate limit / network / provider config), we attempt to CREATE the
     * account; if it already exists the create collides and the ORIGINAL
     * sign-in error is re-thrown — a wrong password still reads as one.
     */
    suspend fun signInOrCreate(
        email: String,
        password: String,
    ): Result<FirebaseUser> = runCatching {
        val trimmedEmail = email.trim()
        require(trimmedEmail.contains("@")) { "Enter a valid email address" }
        require(password.length >= 6) { "Password must be at least 6 characters" }

        val account: FirebaseUser = (try {
            auth.signInWithEmailAndPassword(trimmedEmail, password).await().user
        } catch (first: Exception) {
            if (isTerminalSignInError(first)) throw mapAuthConfigError(first)
            try {
                auth.createUserWithEmailAndPassword(trimmedEmail, password).await().user
            } catch (second: Exception) {
                // Raced (the other phone created it) or it simply existed
                // all along with a different password — either way the
                // ORIGINAL sign-in error was the real cause.
                if (isAccountCollision(second)) throw first
                throw mapAuthConfigError(second)
            }
        }) ?: error("Auth returned no user")
        // v1.19.2 FIX: persist identity NON-CANCELLABLY. The old tail ran in
        // the Account screen's UI scope — a force-close / navigation during
        // the slow create round-trip cancelled it AFTER Firebase's own
        // background thread had already persisted the session, producing
        // the "signed in but no local identity" half-state. These writes
        // now complete no matter what the UI does.
        withContext(NonCancellable) {
            settingsStore.setOwnerUid(account.uid)
            settingsStore.setAccountEmail(trimmedEmail)
            deriveAndPersistMediaKeys(password, trimmedEmail)
        }
        account
    }

    /**
     * v1.19.1: sign-in failures that must NOT trigger a create-account
     * attempt — signUp would either fail the same server-side way (config)
     * or burn the rate-limit / waste a round-trip the user retries anyway.
     */
    private fun isTerminalSignInError(e: Exception): Boolean {
        val m = e.message?.lowercase() ?: return false
        return m.contains("operation not allowed") ||          // provider disabled
            m.contains("configuration_not_found") ||            // provider not set up
            m.contains("admin-restricted-operation") ||         // auth disabled entirely
            m.contains("too many requests") ||                   // rate limited
            // v1.22.13 (audit): Firebase's DEVICE-level rate limit reads
            // "We have blocked all requests from this device due to
            // unusual activity…" — it does NOT contain "too many requests",
            // so a rate-limited sign-in fell through to a pointless
            // create-account round-trip (which burns the same limit).
            m.contains("blocked all requests") ||
            m.contains("network error")                          // offline
    }

    /** The account already exists — the FIRST error was the truth. */
    private fun isAccountCollision(e: Exception): Boolean =
        e is FirebaseAuthUserCollisionException ||
            e.message?.lowercase()?.let {
                it.contains("email already in use") || it.contains("credential already in use")
            } == true

    /**
     * Turn server-side CONFIG failures into a message the owner can act
     * on tonight instead of a raw Identity-Toolkit string.
     */
    private fun mapAuthConfigError(e: Exception): Exception {
        val m = e.message?.lowercase() ?: return e
        if (m.contains("operation not allowed") ||
            m.contains("configuration_not_found") ||
            m.contains("admin-restricted-operation")
        ) {
            return IllegalStateException(
                "Email/Password sign-in is not enabled for this Firebase project. " +
                    "Open Firebase Console → Authentication → Sign-in method, enable " +
                    "Email/Password, then tap Sign in again.",
            )
        }
        if (m.contains("incorrect, malformed or has expired")) {
            // Enumeration-protected generic error on the SIGN-UP call too:
            // the account does not exist and the password is fine, but the
            // provider is almost certainly disabled in the console.
            return IllegalStateException(
                "Could not sign in or create the account. Most common cause: " +
                    "Email/Password is not enabled — Firebase Console → Authentication → " +
                    "Sign-in method. If the account already exists, check the password.",
            )
        }
        return e
    }

    /** Sign out and clear local identity + derived media key.
     *
     *  v1.23.46 (audit F-15): the clear is COMPLETE now — the legacy twins
     *  and the pre600 stash go too (every field the Keystore-sealed
     *  DataStore slots + every in-memory copy in PayloadCrypto). A device
     *  left at a lock screen after sign-out no longer holds any key that
     *  opens old enc2 media; a re-sign-in re-derives what it needs. */
    suspend fun signOut() {
        runCatching { auth.signOut() }
        settingsStore.setOwnerUid(null)
        settingsStore.setAccountEmail("")
        settingsStore.setMediaKeyB64("")
        settingsStore.setMediaKeyLegacyB64("")
        settingsStore.setMediaKeyPre600B64("")
        settingsStore.setMediaKeyLegacyPre600B64("")
        PayloadCrypto.setDerivedKey(null)
        PayloadCrypto.setLegacyDerivedKey(null)
        PayloadCrypto.setPre600Twins(null, null)
    }

    /**
     * v1.19.0 ACCOUNT LINK — receiver side. Sign in with the account that
     * the owner just delivered (RSA-encrypted) and run the exact same tail
     * as the Account screen path: persist uid + email, derive + store the
     * media key. Called from [com.signal.receiver.firebase.AccountLinker]
     * with NO UI anywhere around it.
     */
    suspend fun signInAccountFromLink(email: String, password: String): Result<FirebaseUser> =
        runCatching {
            val account = auth.signInWithEmailAndPassword(email.trim(), password).await().user
                ?: error("Auth returned no user")
            // v1.19.2: non-cancellable persistence — see signInOrCreate. The
            // link apply path runs in a background poller scope, but the same
            // guarantee applies: once Firebase has the session, the local
            // identity writes must complete.
            withContext(NonCancellable) {
                settingsStore.setOwnerUid(account.uid)
                settingsStore.setAccountEmail(email.trim())
                deriveAndPersistMediaKeys(password, email.trim())
            }
            account
        }

    /**
     * v1.19.0 ACCOUNT LINK — owner side. Verify the password the owner just
     * re-typed in the LINK ACCOUNT dialog BEFORE anything leaves this phone:
     * reauthenticate against Firebase and surface a clean error when the
     * password is wrong. Never sends anything anywhere on failure.
     */
    suspend fun verifyPassword(password: String): Result<Unit> = runCatching {
        val user = accountUser() ?: error("Not signed in with the account")
        val email = settingsStore.data.first().accountEmail
            .ifBlank { user.email ?: error("No account email on file") }
        user.reauthenticate(EmailAuthProvider.getCredential(email, password)).await()
    }

    /**
     * v1.18.0 (audit S6): a current Firebase ID token for this phone's
     * signed-in account, or null when not properly signed in. Sent as
     * `Authorization: Bearer …` to the push/TURN backends, which verify it
     * server-side.
     */
    suspend fun currentIdToken(forceRefresh: Boolean = false): String? = runCatching {
        val user = accountUser() ?: return@runCatching null
        user.getIdToken(forceRefresh).await()?.token
    }.getOrNull()

    /**
     * v1.19.1: an ID token for ANY signed-in session — anonymous included.
     * Used ONLY by the pairing channel (PairLinkClient): registering +
     * polling for the owner-delivered account is the one thing an
     * unlinked phone is allowed to do with an anonymous identity.
     */
    suspend fun anyIdToken(): String? = runCatching {
        auth.currentUser?.getIdToken(false)?.await()?.token
    }.getOrNull()

    fun currentUserUid(): String? = auth.currentUser?.uid

    companion object { private const val TAG = "FirebaseAuthGate" }
}
