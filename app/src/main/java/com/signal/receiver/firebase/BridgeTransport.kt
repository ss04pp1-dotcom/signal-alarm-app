package com.signal.receiver.firebase

import android.util.Log
import com.signal.receiver.util.BridgeTelemetry
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * v1.23.61 (audit round-07, DA-3) — THE SHARED HTTPS BRIDGE TRANSPORT.
 *
 * THE BUG IT KILLS: every bridge lane (sig-bridge, dev-bridge,
 * live-bridge, rt-bridge, rec-bridge, pair-link) posted through
 * HttpURLConnection with connect + read timeouts but NO WRITE timeout —
 * HttpURLConnection simply has no knob for it. A stalled TCP write of a
 * ~900 KB live-chunk / recording envelope blocked its thread until the
 * kernel's ~15-minute TCP ceiling, and coroutine cancellation CANNOT free
 * a thread parked inside a socket write (cancellation only lands at the
 * next suspension point). Under the stall+retry pileups the ladder design
 * itself creates, the Dispatchers.IO 64-thread pool starves: every retry
 * parks another thread, nothing ever times out, the whole app-side
 * networking freezes.
 *
 * THE CURE: one shared OkHttp client (already on the classpath via
 * Firebase's gRPC stack, now declared explicitly). OkHttp has
 *   • writeTimeout — the missing knob (a write GAP with no progress
 *     fails in bound; a slow-but-alive uplink keeps resetting it);
 *   • callTimeout — the whole-request ceiling, overridable per call;
 *   • async enqueue + suspendCancellableCoroutine wiring, so cancelling
 *     the coroutine CANCELS THE CALL — the socket dies with its caller
 *     instead of outliving it on a parked thread.
 *
 * Every migrated lane keeps its exact request/response contract (Bearer
 * ID token + best-effort App Check + the lane's client header; JSON body
 * in, JSON-or-null out). The single choke point also feeds
 * [BridgeTelemetry.noteBridgeWrite] — one counter for every rescue-lane
 * POST that actually left the phone (the audit's idea 2).
 */
object BridgeTransport {

    private const val TAG = "BridgeTransport"

    private val JSON_CT: MediaType =
        "application/json; charset=utf-8".toMediaType()

    /** Default whole-call ceiling: sits ABOVE every ladder-level
     *  withTimeoutOrNull bound (12 s screenshot bridge, 9 s rt-bridge),
     *  so the ladder cancels first and this only catches pathological
     *  hangs the caller forgot to bound. */
    const val DEFAULT_CALL_TIMEOUT_MS = 15_000L

    @Volatile
    private var baseClient: OkHttpClient? = null

    // v1.23.70 (audit #18): SINGLE-FLIGHT init. The old `baseClient ?: build()`
    // was unsynchronized — two threads hitting a bridge lane at the same
    // instant could each build an OkHttpClient (transient duplicate pool,
    // idle-timed-out later; a leak-shaped wart, not a real leak). @Synchronized
    // makes the lazy init exactly-once; every later call is a volatile read.
    @Synchronized
    private fun base(): OkHttpClient = baseClient ?: OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        // THE DA-3 FIX: 30 s of zero write progress fails the call in
        // bound. A ~900 KB envelope on a slow-but-alive BD uplink trickles
        // under it (every socket write resets the clock); a black-holed
        // NAT stalls past it and the ladder gets its honest failure.
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(DEFAULT_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        // Audit round (high, spine#4): every Worker response carries
        // Cloudflare's Date header — a healthy infrastructure clock, for
        // free, on every lane that shares this transport. Feeding it to
        // SignalClock anchors the skew-safe "now" even on phones whose
        // FCM is dead (the exact class the stale-ring/stale-lock guards
        // judge); without an anchor those guards fall back to the local
        // wall clock and a >10 min skewed clock silently skips FRESH
        // commands as "stale". Fire-and-forget; a missing/unparseable
        // header is ignored.
        .addInterceptor { chain ->
            val resp = chain.proceed(chain.request())
            runCatching {
                resp.header("Date")?.let { dateStr ->
                    ZonedDateTime.parse(dateStr, DateTimeFormatter.RFC_1123_DATE_TIME)
                }?.let { z ->
                    com.signal.receiver.util.SignalClock.onServerTime(
                        z.toInstant().toEpochMilli()
                    )
                }
            }
            resp
        }
        .build()
        .also { baseClient = it }

    /** Per-call client with the requested whole-call ceiling — shares the
     *  base client's connection pool + dispatcher (newBuilder is a cheap
     *  wrapper, not a new pool). */
    private fun client(callTimeoutMs: Long): OkHttpClient =
        if (callTimeoutMs == DEFAULT_CALL_TIMEOUT_MS) base()
        else base().newBuilder()
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * The auth headers every bridge route accepts — Bearer Firebase ID
     * token (required; null/blank skips the header so the Worker answers
     * its honest 401 instead of a client-side guess) + the best-effort
     * App Check token (observation mode on the Worker tolerates a stale
     * one; a present-but-bad token is logged there).
     */
    private suspend fun authHeaders(bearer: String?): Map<String, String> {
        val appCheckToken = runCatching {
            com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                .getAppCheckToken(false)?.await()?.token
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val headers = mutableMapOf<String, String>()
        if (!bearer.isNullOrBlank()) headers["Authorization"] = "Bearer $bearer"
        if (appCheckToken != null) headers["X-Firebase-AppCheck"] = appCheckToken
        return headers
    }

    /** enqueue + cancellation wiring: cancelling the coroutine cancels
     *  the OkHttp call (the DA-3 thread-starvation cure). */
    private suspend fun enqueueAwait(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            })
        }

    /**
     * One bridge POST — the [SignalBridgeClient] contract exactly: the
     * response body parsed as JSON ({} on blank / unparseable); HTTP
     * errors are logged and RETURNED as the parsed body so callers can
     * surface the Worker's honest error text.
     */
    suspend fun postJson(
        urlStr: String,
        bearer: String?,
        body: JSONObject,
        callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): JSONObject {
        BridgeTelemetry.noteBridgeWrite()
        val headers = authHeaders(bearer)
        val request = Request.Builder()
            .url(urlStr)
            .post(body.toString().toRequestBody(JSON_CT))
            .header("X-Sig-Bridge-Client", "signal-alarm")
            .apply { for ((k, v) in headers) header(k, v) }
            .build()
        return try {
            enqueueAwait(client(callTimeoutMs).newCall(request)).use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "$urlStr -> ${resp.code} $text")
                }
                if (text.isBlank()) JSONObject()
                else runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "bridge POST failed for $urlStr: ${t.message}")
            JSONObject()
        }
    }

    /**
     * One bridge POST returning the raw BODY on 2xx, null on anything
     * else — the [RealtimeSignaling.bridgePost] / [RecBridge] contract.
     * [clientHeader] keeps each lane's own marker header.
     */
    suspend fun postForBody(
        urlStr: String,
        bearer: String?,
        body: String,
        clientHeader: Pair<String, String>? = null,
        callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): String? {
        BridgeTelemetry.noteBridgeWrite()
        val headers = authHeaders(bearer)
        val request = Request.Builder()
            .url(urlStr)
            .post(body.toRequestBody(JSON_CT))
            .apply {
                if (clientHeader != null) header(clientHeader.first, clientHeader.second)
                else header("X-Sig-Bridge-Client", "signal-alarm")
                for ((k, v) in headers) header(k, v)
            }
            .build()
        return try {
            enqueueAwait(client(callTimeoutMs).newCall(request)).use { resp ->
                if (!resp.isSuccessful) {
                    Log.i(TAG, "bridge responded ${resp.code} for $urlStr")
                    null
                } else {
                    resp.body?.string()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "bridge POST failed for $urlStr: ${t.message}")
            null
        }
    }
}
