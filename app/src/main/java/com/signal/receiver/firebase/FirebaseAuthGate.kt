package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.signal.receiver.storage.SettingsStore
import kotlinx.coroutines.tasks.await

/**
 * Sender-side authentication gate.
 *
 * Strategy: anonymous auth (simplest, but the user can identify their devices
 * via the deviceId field). If you want stronger sender identity, replace
 * `signInAnonymously()` with `signInWithEmailAndPassword(email, password)`.
 *
 * The receiver needs an auth uid so the Cloud Function / Firestore security
 * rules can verify that the sender actually owns the target device. Without
 * an auth uid, Firestore writes from the sender screen would be rejected by
 * the rules (which require request.auth.uid != null).
 *
 * Why this is here and not in the SignalApp scope: the cloud function on the
 * server ALSO enforces auth, so this is "honest client" — but it must exist
 * for the sender screen to write at all.
 */
class FirebaseAuthGate(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val settingsStore: SettingsStore,
) {
    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }

    /** Try to silently sign in (anonymous). No-op if already signed in. */
    suspend fun silentSignIn(): Result<String> = runCatching {
        if (auth.currentUser != null) return@runCatching auth.currentUser!!.uid
        val result = auth.signInAnonymously().await()
        val uid = result.user?.uid ?: error("Anonymous auth returned no user")
        settingsStore.setOwnerUid(uid)
        uid
    }

    /** Sign in with email + password (for users who configured that flow). */
    suspend fun signInWithEmail(email: String, password: String): Result<String> = runCatching {
        val result = auth.signInWithEmailAndPassword(email, password).await()
        val uid = result.user?.uid ?: error("Email auth returned no user")
        settingsStore.setOwnerUid(uid)
        uid
    }

    /** Sign out and clear local ownerUid. */
    suspend fun signOut() {
        auth.signOut()
        settingsStore.setOwnerUid(null)
    }

    fun currentUserUid(): String? = auth.currentUser?.uid

    companion object { private const val TAG = "FirebaseAuthGate" }
}
