package com.signal.receiver.firebase

import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/**
 * v1.23.61 (audit round-07, idea 5) — THE R2 MEDIA LANE (app half).
 *
 * WHY: every media payload today lives in Firestore DOCS, hard-capped at
 * 1 MB — the reason the file manager chunks downloads into 512 KB pieces
 * with a 64-chunk (32 MB) ceiling and the reason recordings splice into
 * ~28 docs per 2 h call. R2 gives the same encrypted blobs a plain
 * object store with no such ceiling, at free-tier cost.
 *
 * STAGED ACTIVATION (the RATE_LIMIT_KV pattern from v1.23.6): the Worker
 * routes ship NOW and answer 503 r2_not_configured until the MEDIA_R2
 * bucket binding is created (see wrangler.toml's commented block for the
 * two-command enable). This client is the complete app half — same
 * transport, same auth shape, ciphertext in and out — so wiring the file
 * manager's upload/download paths onto it is a follow-up train that
 * touches no new infrastructure.
 *
 * SECURITY (mirrored server-side): every object key is namespaced under
 * the WRITER's did ("&lt;did&gt;/…"), enforced by the Worker from the
 * token — a kid can only ever create/read/delete inside its own
 * namespace; the owner-role session may read and delete anywhere but
 * never create (uploads are device-sourced by design). Payloads are the
 * app's ENCRYPTED envelopes end to end; the bucket only ever sees
 * ciphertext. Puts are create-only (a retried upload of the same key is
 * an honest 409, never an overwrite of another phone's object).
 */
object MediaLaneClient {
    private const val TAG = "MediaLaneClient"

    /** The key alphabet the Worker enforces (did-prefixed, path-safe). */
    val KEY_RE: Regex = Regex("^[A-Za-z0-9_/.-]{1,200}$")

    /**
     * Upload one ENCRYPTED envelope (the PayloadCrypto string itself —
     * "enc3:<id>:<iv||ct>"; ASCII, JSON-safe, NO double base64).
     *
     * v1.23.75 (audit MED-01): the create-only 409 already_exists folds
     * into the CLIENT's success. It used to ride back as a failure whose
     * message only FileService's string-sniff recognized — every other
     * retried-upload caller would have burned its whole retry ladder
     * against a 409 that can never clear, then reported an honest-looking
     * upload failure for bytes that were already safely stored. Puts are
     * namespaced to the WRITER's did with deterministic keys, so "my own
     * object is already there" IS the win condition of a retry.
     */
    suspend fun put(
        app: SignalApp,
        key: String,
        dataEnvelope: String,
        // v1.23.83 (the full-resolution photo round): the HD photo lane
        // needs 240 s (a 3-5 MB envelope on a slow BD uplink is honest
        // minutes-long work); the file lane's 110 s default stays.
        callTimeoutMs: Long = 110_000L,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!KEY_RE.matches(key)) throw IOException("bad media key")
            val token = currentIdToken() ?: throw IOException("no id token")
            val body = JSONObject().put("key", key).put("data", dataEnvelope)
            // v1.23.62 (RT-H): 110 s — the file lane's 8 MB chunks (~10.7 MB
            // envelope body) need honest slow-uplink room; bounded just
            // under FileService's 120 s per-chunk coroutine budget.
            val resp = BridgeTransport.postJson(
                Constants.MEDIA_PUT_URL, token, body, callTimeoutMs = callTimeoutMs
            )
            if (!parsePutAccepted(resp.toString())) {
                throw IOException("media put rejected: " + resp.optString("error", "?"))
            }
        }.onFailure {
            Log.w(TAG, "media put failed for $key: ${it.message}")
        }
    }

    /** Fetch one blob (the ENCRYPTED envelope string). Null = missing
     *  or unreadable. */
    suspend fun get(app: SignalApp, key: String): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!KEY_RE.matches(key)) return@runCatching null
                val token = currentIdToken() ?: return@runCatching null
                val body = JSONObject().put("key", key)
                // v1.23.62 (RT-H): 110 s — symmetric with put: the owner's
                // 8 MB pulls need slow-downlink room too.
                val resp = BridgeTransport.postJson(
                    Constants.MEDIA_GET_URL, token, body, callTimeoutMs = 110_000L
                )
                if (!resp.optBoolean("ok", false)) return@runCatching null
                resp.optString("data").ifEmpty { null }
            }.getOrNull()
        }

    /** Best-effort delete (idempotent; the namespace rules apply). */
    suspend fun delete(app: SignalApp, key: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!KEY_RE.matches(key)) throw IOException("bad media key")
                val token = currentIdToken() ?: throw IOException("no id token")
                val body = JSONObject().put("key", key)
                val resp = BridgeTransport.postJson(
                    Constants.MEDIA_DELETE_URL, token, body
                )
                if (!resp.optBoolean("ok", false)) {
                    throw IOException("media delete rejected: " + resp.optString("error", "?"))
                }
            }
        }

    /**
     * PURE — the shared response parse (JVM-tested): ok:true + a non-
     * blank data string, or null. An absent data on ok:true is a shape
     * violation (an honest empty object cannot exist — puts refuse empty
     * bodies server-side).
     */
    fun parseGetData(body: String): String? = runCatching {
        val root = JSONObject(body)
        if (!root.optBoolean("ok", false)) return@runCatching null
        root.optString("data").ifEmpty { null }
    }.getOrNull()

    /** PURE — ok-flag extraction for put/delete verdicts. */
    fun parseOk(body: String): Boolean = runCatching {
        JSONObject(body).optBoolean("ok", false)
    }.getOrDefault(false)

    /**
     * PURE — the put verdict (JVM-tested). TRUE for ok:true AND for the
     * create-only 409 shape {error:"already_exists"}: a retried upload
     * that finds its own object already landed is DONE, not failed
     * (v1.23.75, audit MED-01 — see [put]). Everything else — including
     * unparseable / empty bodies — is a failure.
     */
    fun parsePutAccepted(body: String): Boolean = runCatching {
        val root = JSONObject(body)
        root.optBoolean("ok", false) ||
            root.optString("error") == "already_exists"
    }.getOrDefault(false)

    private suspend fun currentIdToken(): String? = runCatching {
        com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            ?.getIdToken(false)?.await()?.token
    }.getOrNull()
}
