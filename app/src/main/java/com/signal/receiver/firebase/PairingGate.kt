package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Constants
import com.google.firebase.appcheck.FirebaseAppCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * v1.21.0 (security fix 1) — kid-session pairing.
 *
 * The kid (sold-device) phone signs into the shared owner account exactly
 * as today (credentials delivered encrypted through the pairing channel).
 * Pairing then swaps that session for a Firebase CUSTOM TOKEN carrying
 * { role: "kid", did: <deviceId> } (minted by the Worker's /api/pair/token
 * from the same uid): same uid, new claims. From then on the Firestore
 * rules bound this phone to its OWN device / signal / chunk docs, and it no
 * longer holds the shared account's credentials at all.
 *
 * FULLY AUTOMATIC + SELF-HEALING, never user-visible:
 *   - 503 (RULES_KID_READY not flipped yet) / 5xx / offline -> defer
 *     quietly; the phone keeps behaving exactly like v1.20.4 and the next
 *     presence tick (<=15 min) retries.
 *   - A kid phone that re-installs or clears data links again through the
 *     existing pairing channel, then re-pairs on its next tick.
 *   - KID FLAVOR ONLY; the owner phone (full) never calls this — /api/pair/
 *     token refuses non-kid devices server-side anyway (appType gate).
 */
class PairingGate(
    private val auth: FirebaseAuth,
    private val settingsStore: SettingsStore,
) {

    /**
     * Pair this kid device if not already paired. True == the session is
     * (now) kid-scoped. Idempotent; safe to call on every tick.
     */
    suspend fun ensurePaired(deviceId: String): Result<Boolean> = runCatching {
        val s = settingsStore.data.first()
        if (s.paired) return@runCatching true
        if (!AppMode.KID) return@runCatching false   // owner/full phones never pair
        if (deviceId.isBlank()) return@runCatching false

        // The swap needs a signed-in session to identify the caller (the
        // Worker mints the custom token from ITS uid). On a fresh install
        // that is the anonymous pre-link session — pairing then defers below
        // because the device doc is not linked yet... actually it IS minted
        // from any valid project uid; the devices doc appType gate decides.
        // Either way: no session yet -> nothing to swap, try next tick.
        if (auth.currentUser == null) return@runCatching false

        val token = requestPairToken(deviceId).getOrNull()
        if (token.isNullOrBlank()) {
            // Soft defer: 503 (rules not flipped) / 5xx / offline / refused.
            // NEVER surfaces as an error — the phone keeps working like
            // v1.20.4 and the next presence tick retries.
            return@runCatching false
        }

        // Swap in place. Same uid, new claims; the refresh token keeps the
        // session alive indefinitely — the shared account's credentials are
        // never needed again on this phone.
        auth.signInWithCustomToken(token).await()
        // Round 2 fix (pairing#9): NonCancellable persistence (the same
        // doctrine as both sign-in tails in FirebaseAuthGate) — the presence
        // tick's ~55 s ceiling can cancel this coroutine right after the
        // swap landed, leaving paired=false while the session already holds
        // the kid claims; the next tick then burns a full re-pair round
        // trip for nothing.
        withContext(NonCancellable) { settingsStore.setPaired(true) }
        Log.i(TAG, "kid session paired (role:kid, did=$deviceId)")
        true
    }

    private suspend fun requestPairToken(deviceId: String): Result<String?> = runCatching {
        withContext(Dispatchers.IO) {
            val conn = URL(Constants.PAIR_TOKEN_URL).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                attachAuthHeaders(conn)
                conn.outputStream.use { os ->
                    os.write(JSONObject().put("deviceId", deviceId).toString().toByteArray())
                }
                when (val code = conn.responseCode) {
                    200 -> {
                        // v1.23.57 (full audit F-9): close the response-body
                        // reader (readText does NOT close it).
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        JSONObject(body).optString("token").ifBlank { null }
                    }
                    503 -> {
                        // ROLLOUT GATE: the kid-aware rules are not confirmed
                        // live yet. This is the DESIGNED defer, not an error.
                        Log.i(TAG, "pairing deferred (rules_kid_not_ready)")
                        null
                    }
                    404 -> { Log.w(TAG, "pairing deferred (device doc not ready: 404)"); null }
                    403 -> { Log.w(TAG, "pairing refused (403) — not a kid device or forbidden"); null }
                    else -> { Log.w(TAG, "pairing deferred (HTTP $code)"); null }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Bearer ID token + X-Firebase-AppCheck (both best-effort). */
    private suspend fun attachAuthHeaders(conn: HttpURLConnection) {
        runCatching {
            auth.currentUser?.getIdToken(false)?.await()?.token
        }.getOrNull()?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        runCatching {
            FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
        }.getOrNull()?.let { conn.setRequestProperty("X-Firebase-AppCheck", it) }
    }

    companion object { private const val TAG = "PairingGate" }
}
