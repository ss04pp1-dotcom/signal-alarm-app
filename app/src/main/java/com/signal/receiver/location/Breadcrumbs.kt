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

    /** One heartbeat tick: maybe append a crumb. Never throws. */
    suspend fun appendIfUseful(context: Context, deviceId: String, fs: FirebaseFirestore) {
        runCatching {
            if (deviceId.isBlank()) return
            if (!hasLocationPermission(context)) return

            val now = System.currentTimeMillis()
            val doc: DocumentSnapshot = fs
                .collection(Constants.FS_COLLECTION_DEVICES)
                .document(deviceId)
                .get()
                .await()
            // v1.23.33 (audit L-59): parse ONCE — the old code parsed the
            // same raw field twice and the second parse fed a full-field
            // RMW that could clobber a concurrent writer's crumb.
            val crumbsNow = parseCrumbs(doc.get("crumbs"))
            val last = crumbsNow.lastOrNull()

            val location = locate(context, now) ?: run {
                Log.d(TAG, "no location this cycle — skipping crumb")
                return
            }

            // Parked at the same place with a fresh crumb → no new point.
            if (last != null &&
                now - last.ts < Presence.CRUMB_SKIP_MS &&
                distanceM(last.lat, last.lng, location.latitude, location.longitude) <
                    Presence.CRUMB_MIN_MOVE_M
            ) {
                return
            }

            // Single source of truth for the shape: DeviceInfo.Crumb (the
            // owner side parses the same map into the same type).
            val crumb = com.signal.receiver.model.DeviceInfo.Crumb(
                lat = location.latitude, lng = location.longitude, ts = now,
            )
            val updated = (crumbsNow + crumb).takeLast(Presence.CRUMB_MAX)
            fs.collection(Constants.FS_COLLECTION_DEVICES)
                .document(deviceId)
                .update("crumbs", updated.map { crumbToMap(it) })
                .await()
        }.onFailure {
            // Offline / permission hiccup / transient Firestore issue — the
            // next heartbeat simply tries again.
            Log.d(TAG, "crumb skipped: ${it.message}")
        }
    }

    /** Wire format of one crumb inside the device doc. */
    private fun crumbToMap(c: com.signal.receiver.model.DeviceInfo.Crumb): Map<String, Any> =
        mapOf("lat" to c.lat, "lng" to c.lng, "ts" to c.ts)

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
