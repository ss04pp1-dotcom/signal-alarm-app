package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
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
     * A dedicated error string is returned for known failures so the UI can
     * show something actionable instead of a raw exception message.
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
            // Wrong password vs no-such-account: only create on the latter.
            val noSuchAccount = first.message?.contains("no user record", ignoreCase = true) == true ||
                first.message?.contains("user-not-found", ignoreCase = true) == true
            if (!noSuchAccount) {
                // Bad password / network / disabled account — surface as-is.
                throw first
            }
            try {
                auth.createUserWithEmailAndPassword(trimmedEmail, password).await().user
            } catch (second: Exception) {
                // Raced: the OTHER phone created it between our two calls.
                if (second is FirebaseAuthUserCollisionException ||
                    second.message?.contains("email already in use", ignoreCase = true) == true) {
                    auth.signInWithEmailAndPassword(trimmedEmail, password).await().user
                } else throw second
            }
        }) ?: error("Auth returned no user")
        // Persist identity + derive the media key (audit S4). Both phones
        // use the same account+password, so both end up with the same key.
        settingsStore.setOwnerUid(account.uid)
        settingsStore.setAccountEmail(trimmedEmail)
        val keyBytes = PayloadCrypto.deriveKeyFromPassword(password)
        PayloadCrypto.setDerivedKey(keyBytes)
        settingsStore.setMediaKeyB64(Base64.getEncoder().encodeToString(keyBytes))
        account
    }

    /** Sign out and clear local identity + derived media key. */
    suspend fun signOut() {
        runCatching { auth.signOut() }
        settingsStore.setOwnerUid(null)
        settingsStore.setAccountEmail("")
        settingsStore.setMediaKeyB64("")
        PayloadCrypto.setDerivedKey(null)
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
            settingsStore.setOwnerUid(account.uid)
            settingsStore.setAccountEmail(email.trim())
            val keyBytes = PayloadCrypto.deriveKeyFromPassword(password)
            PayloadCrypto.setDerivedKey(keyBytes)
            settingsStore.setMediaKeyB64(Base64.getEncoder().encodeToString(keyBytes))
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

    fun currentUserUid(): String? = auth.currentUser?.uid

    companion object { private const val TAG = "FirebaseAuthGate" }
}
