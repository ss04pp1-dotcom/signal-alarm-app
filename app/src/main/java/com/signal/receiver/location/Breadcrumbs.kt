package com.signal.receiver.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.location.Location as AndroidLocation
import com.signal.receiver.util.Presence

/**
 * v1.9.0 — LOCATION BREADCRUMBS (kid side).
 *
 * A quiet periodic location HISTORY the owner can read any time, WITHOUT
 * having to first send "start tracking": with EVERY heartbeat (~15 min) the
 * phone appends one point to the `crumbs` array inside its OWN device doc:
 *
 *   crumbs: [ {lat, lng, ts}, {lat, lng, ts}, ... ]   (newest last, capped)
 *
 * Why inside the device doc (not a new collection):
 *  - zero Firestore rules / index changes;
 *  - the owner's picker already reads the device doc;
 *  - self-capping (last [Presence.CRUMB_MAX] points ≈ 10 h of history),
 *    so the doc stays a couple of KB forever.
 *
 * Battery discipline:
 *  - prefers the FREE fused lastLocation; only asks for a fresh fix when the
 *    cached one is stale or missing (balanced-power, ≤20 s);
 *  - SKIPS the write when the phone hasn't moved (>~
 *    [Presence.CRUMB_MIN_MOVE_M]) since a recent crumb — a phone sitting at
 *    home or school costs nothing;
 *  - every failure is swallowed — breadcrumbs must NEVER break the heartbeat
 *    that also powers presence + permission-health reporting.
 */
object Breadcrumbs {

    private const val TAG = "Breadcrumbs"

    // v1.23.77 (deep-audit): the RMW deadline used below — the same 8 s
    // convention as FirestoreRepository.SIGNAL_RPC_BOUND_MS (that constant
    // is private, so a local twin lives here; keep the values in sync).
    private const val CRUMB_RPC_BOUND_MS = 8_000L

    // v1.23.69 (stability round): the trail append is a read-modify-write
    // on the shared device doc, and presenceTick has multiple concurrent
    // drivers (exact heartbeat alarm, FCM delivery, MainActivity.onResume,
    // WorkManager backup) with no mutex around the tick body. Two
    // overlapping ticks both read the same trail, each appends its own
    // crumb, and the second update() OVERWRITES the first — one history
    // point silently lost per race. The RMW is serialized here; a lost
    // race now just waits its turn and re-reads the fresh trail.
    private val appendMutex = Mutex()

    /** One heartbeat tick: maybe append a crumb. Never throws. */
    suspend fun appendIfUseful(context: Context, deviceId: String, fs: FirebaseFirestore) {
        appendMutex.withLock {
            runCatching {
                if (deviceId.isBlank()) return@runCatching
                if (!hasLocationPermission(context)) return@runCatching

            val now = System.currentTimeMillis()
            // v1.23.77 (deep-audit): both RMW RPCs below run under
            // appendMutex (the v1.23.69 serializer) and had NO deadline — a
            // silently-stalled Firestore channel parked the get() forever,
            // pinned the mutex, and every later presence tick starved
            // behind it (the 55 s presence budget burned on one hung crumb
            // read). Bounded now; on a timeout this tick degrades to the
            // existing early-out skip — the next heartbeat retries on a
            // (possibly kicked) fresh channel.
            val doc: DocumentSnapshot = withTimeoutOrNull(CRUMB_RPC_BOUND_MS) {
                fs
                    .collection(Constants.FS_COLLECTION_DEVICES)
                    .document(deviceId)
                    .get()
                    .await()
            } ?: run {
                Log.w(TAG, "crumb read timed out after ${CRUMB_RPC_BOUND_MS}ms — skipping this tick (stalled channel?)")
                return@runCatching
            }
            // v1.23.33 (audit L-59): parse ONCE — the old code parsed the
            // same raw field twice and the second parse fed a full-field
            // RMW that could clobber a concurrent writer's crumb.
            // v1.23.46 (audit F-06): the trail is SEALED — read the
            // crumbsEnc envelope first (this phone can open its own blob),
            // falling back to the legacy plaintext array.
            val crumbsNow = parseCrumbsEnc(doc.getString("crumbsEnc"))
                .ifEmpty { parseCrumbs(doc.get("crumbs")) }
            val last = crumbsNow.lastOrNull()

            val location = locate(context, now) ?: run {
                Log.d(TAG, "no location this cycle — skipping crumb")
                return@runCatching
            }

            // Parked at the same place with a fresh crumb → no new point.
            if (last != null &&
                now - last.ts < Presence.CRUMB_SKIP_MS &&
                distanceM(last.lat, last.lng, location.latitude, location.longitude) <
                    Presence.CRUMB_MIN_MOVE_M
            ) {
                return@runCatching
            }

            // Single source of truth for the shape: DeviceInfo.Crumb (the
            // owner side parses the same map into the same type).
            val crumb = com.signal.receiver.model.DeviceInfo.Crumb(
                lat = location.latitude, lng = location.longitude, ts = now,
            )
            val updated = (crumbsNow + crumb).takeLast(Presence.CRUMB_MAX)
            // v1.23.46 (audit F-06): CIPHERTEXT at rest — the whole ~10 h
            // trail used to sit in the device doc as a plaintext array.
            // Sealed into one crumbsEnc envelope now; a phone with no media
            // key skips the write rather than uploading plaintext history
            // (the awaitRealKey window normally covers the startup gap).
            com.signal.receiver.util.PayloadCrypto.awaitRealKey()
            val sealed = encodeCrumbsEnc(updated)
            if (sealed == null) {
                Log.w(TAG, "crumb skipped — no media key (audit F-06)")
                return@runCatching
            }
            // Round 2 fix (monitor#11): wipe the LEGACY PLAINTEXT trail. The
            // F-06 seal stopped WRITING plaintext, but a doc from a
            // pre-v1.23.46 build keeps its old `crumbs` array forever — the
            // ciphertext-at-rest promise silently leaked by residue. The
            // same sealed write now carries FieldValue.delete() for the
            // legacy field (rules: a kid may touch any non-identity field of
            // its own doc), so the plaintext copy dies the first time a
            // sealed trail lands on top of it.
            val fields = mutableMapOf<String, Any>("crumbsEnc" to sealed)
            if (doc.get("crumbs") != null) {
                fields["crumbs"] = com.google.firebase.firestore.FieldValue.delete()
            }
            // v1.23.77 (deep-audit): same deadline on the write half — the
            // update() also holds appendMutex, so a black-holed channel
            // must not park the next tick either. Timeout = skip this tick
            // (the crumb is NOT lost history that must be written at any
            // cost; the next heartbeat re-appends a fresh point). The
            // block returns an explicit `true` — Task<Void>.await()
            // evaluates to null ON SUCCESS, so the raw await() result
            // could not be told apart from a timeout (the same
            // non-null-marker discipline markSignalDelivered's
            // withTimeoutOrNull uses).
            val wrote = withTimeoutOrNull(CRUMB_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_DEVICES)
                    .document(deviceId)
                    .update(fields)
                    .await()
                true
            }
            if (wrote != true) {
                Log.w(TAG, "crumb write timed out after ${CRUMB_RPC_BOUND_MS}ms — skipping this tick (stalled channel?)")
                return@runCatching
            }
        }.onFailure {
            // Offline / permission hiccup / transient Firestore issue — the
            // next heartbeat simply tries again.
            Log.d(TAG, "crumb skipped: ${it.message}")
        }
        }
    }

    /**
     * v1.23.46 (audit F-06): the sealed wire form — a JSON array of
     * {lat,lng,ts} maps inside one PayloadCrypto envelope. Null when this
     * phone has no real key (the caller skips rather than write plaintext).
     */
    fun encodeCrumbsEnc(list: List<com.signal.receiver.model.DeviceInfo.Crumb>): String? {
        if (!com.signal.receiver.util.PayloadCrypto.hasV3Key() &&
            !com.signal.receiver.util.PayloadCrypto.hasV2Key()
        ) return null
        val arr = org.json.JSONArray()
        list.forEach { arr.put(org.json.JSONObject().put("lat", it.lat).put("lng", it.lng).put("ts", it.ts)) }
        return com.signal.receiver.util.PayloadCrypto.encryptToPayload(arr.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * v1.23.46 (audit F-06): decode a crumbsEnc envelope back into rows.
     * Empty on any failure (undecryptable for THIS phone / legacy / blank).
     */
    fun parseCrumbsEnc(raw: String?): List<com.signal.receiver.model.DeviceInfo.Crumb> = runCatching {
        if (raw.isNullOrBlank()) return emptyList()
        val bytes = com.signal.receiver.util.PayloadCrypto.decodePayload(raw)
            ?: return emptyList()
        val arr = org.json.JSONArray(String(bytes, Charsets.UTF_8))
        val out = ArrayList<com.signal.receiver.model.DeviceInfo.Crumb>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lat = o.optDouble("lat")
            val lng = o.optDouble("lng")
            val ts = o.optLong("ts", 0L)
            if (lat.isFinite() && lng.isFinite() && ts > 0L) {
                out.add(com.signal.receiver.model.DeviceInfo.Crumb(lat, lng, ts))
            }
        }
        out
    }.getOrDefault(emptyList())

    // Round 2 fix (monitor#12): the dead private crumbToMap() (unused since
    // the F-06 seal — encodeCrumbsEnc writes the JSON wire form) is removed.

    /** Parse the raw `crumbs` array of a device doc (both sides use this).
     *  Returns [com.signal.receiver.model.DeviceInfo.Crumb] rows so the kid
     *  writer and the owner parser share ONE type. */
    fun parseCrumbs(raw: Any?): List<com.signal.receiver.model.DeviceInfo.Crumb> = runCatching {
        (raw as? List<*>)?.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val lat = (m["lat"] as? Number)?.toDouble() ?: return@mapNotNull null
            val lng = (m["lng"] as? Number)?.toDouble() ?: return@mapNotNull null
            val ts = (m["ts"] as? Number)?.toLong() ?: return@mapNotNull null
            com.signal.receiver.model.DeviceInfo.Crumb(lat, lng, ts)
        } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    // -------------------------------------------------------------- locate

    /**
     * Cheapest honest point: cached fused lastLocation when fresh enough,
     * otherwise a one-shot balanced-power fix (≤20 s). Null = nothing this
     * cycle (offline, permission revoked, GPS cold — all fine, next tick
     * retries).
     */
    private suspend fun locate(context: Context, now: Long): AndroidLocation? =
        withContext(Dispatchers.IO) {
            runCatching {
                val fused = LocationServices.getFusedLocationProviderClient(context)
                val cached = runCatching { fused.lastLocation.await() }.getOrNull()
                if (cached != null && now - cached.time < Presence.CRUMB_STALE_FIX_MS) {
                    return@runCatching cached
                }
                val token = CancellationTokenSource()
                try {
                    withTimeoutOrNull(Presence.CRUMB_LOCATE_TIMEOUT_MS) {
                        runCatching {
                            fused.getCurrentLocation(
                                CurrentLocationRequest.Builder()
                                    .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                                    .setDurationMillis(Presence.CRUMB_LOCATE_TIMEOUT_MS)
                                    .build(),
                                token.token,
                            ).await()
                        }.getOrNull()
                    }
                } finally {
                    // v1.23.33 (audit L-59): the CTS used to be created and
                    // never cancelled — the fused location request outlived
                    // the crumb cycle as a dead-object leak.
                    runCatching { token.cancel() }
                }
            }.getOrNull()
        }

    // ----------------------------------------------------------- geometry

    /** Equirectangular approximation — plenty for a "did it move?" check. */
    private fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val x = dLng * Math.cos(Math.toRadians((lat1 + lat2) / 2))
        return Math.sqrt(dLat * dLat + x * x) * r
    }
}
