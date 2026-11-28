package com.signal.receiver.firebase

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import com.signal.receiver.util.PayloadCrypto
import com.signal.receiver.SignalApp
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import com.signal.receiver.util.CallRec
import com.signal.receiver.util.LiveStream

/**
 * Thin async wrapper around FirebaseFirestore. All network operations are
 * suspend so the caller (a ViewModel or SignalHandler) can manage the scope.
 *
 * What's here:
 *  - registerDevice(deviceInfo): writes /devices/{deviceId}
 *  - sendSignal(payload): writes /signals/{signalId} from a sender device
 *  - markSignalDelivered(signalId): updates status to "delivered" — called
 *    by SignalHandler when an incoming signal is processed
 *  - listHistory: optionally paginated fetch — used by the history screen
 *
 * What's NOT here:
 *  - Authentication. FirebaseAuthGate handles sign-in.
 *  - Sending FCM. The Worker's /api/signal/put + /api/send twins handle
 *    FCM dispatch. (Round 2 fix, fbcore#12: this line still credited the
 *    long-gone Cloud Function — the push backends behind triggerPushBackend
 *    are the Cloudflare Worker and its Vercel twin.)
 *  - Realtime listener. FCM is the reliable wake-up path; Firestore listeners
 *    are for foreground history viewing only.
 */
class FirestoreRepository(
    private val context: Context,
    private val settingsStore: com.signal.receiver.storage.SettingsStore
) {
    private val fs: FirebaseFirestore by lazy { FirebaseFirestore.getInstance() }
    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }

    // ---------------------------------------------------------------------
    // v1.22.5 (audit dedup): ONE shared skeleton for every "watch a single
    // Firestore document and emit a transformed value" flow. Twelve
    // observers used to carry a verbatim copy of this listener body (with
    // the v1.21.4 audit M6 note) — close NORMALLY on permanent errors so
    // collector-side catch handlers never see them (collectors historically
    // collected without a catch, so a rules/quota error must not crash the
    // app); emit only when the doc exists AND the transform yields
    // non-null. Only the transform differs per observer.
    // ---------------------------------------------------------------------
    private fun signalDocRef(signalId: String): com.google.firebase.firestore.DocumentReference =
        fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)

    private fun deviceDocRef(deviceId: String): com.google.firebase.firestore.DocumentReference =
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)

    // ---------------------------------------------------------------------
    // v1.23.37 — SIGNALS-PATH STALL GUARD (the mirror of v1.23.36's
    // rt_sessions train). WHY: the 2026-11-07/09 silent-stall field class
    // was treated ONLY on the realtime signaling path; the /signals path —
    // the capture / photo / audio / report commands AND their replies —
    // still ran UNBOUNDED Tasks on the very same silently-stallable Firestore
    // gRPC channel. Field shape (2026-11-09, owner on v1.23.35): "the first
    // screenshot after a long idle captures FAST and arrives; every one
    // right after never comes" — the idle channel died, the send's .set()
    // sat uncommitted forever (so the FCM trigger never fired and the kid
    // never woke), and nothing on THIS path ever forced a re-dial, so every
    // re-tap rode the same dead channel. Same medicine as
    // RealtimeSignaling: bound the write, and on a deadline TIMEOUT kick
    // the channel (disableNetwork/enableNetwork) so the NEXT attempt — the
    // user's re-tap, the wake-retry loop's next push — rides a fresh
    // connection. A fast Firestore error does NOT kick: the server answered,
    // the channel is alive. The zombie Task behind a timed-out write may
    // still commit after the kick — harmless (same payload, same doc).
    // (SIGNAL_RPC_BOUND_MS lives in the class's companion object below.)
    // ---------------------------------------------------------------------

    /** v1.23.37: run one /signals write with a hard deadline. */
    private suspend fun boundedSignalWrite(
        ms: Long = SIGNAL_RPC_BOUND_MS,
        block: suspend () -> Unit,
    ): Result<Unit> = try {
        withTimeoutOrNull(ms) { block() }
            ?.let { Result.success(Unit) }
            ?: Result.failure(
                java.util.concurrent.TimeoutException(
                    "signals write timed out (Firestore channel stalled?)"
                )
            )
    } catch (ce: kotlinx.coroutines.CancellationException) {
        // v1.23.77 (deep-audit R-4 regression): withTimeoutOrNull folds its
        // OWN deadline into the null -> TimeoutException path above, so the
        // only CancellationException that can land here is an EXTERNAL one
        // (the dispatch scope being torn down mid-write). The generic catch
        // below used to fold it into Result.failure and the cancelled
        // coroutine kept running its tail — exactly the swallow the R-4
        // rule (see updateSignalPhotoBounded's rethrow ~40 lines down)
        // forbids. Rethrow so cancellation propagates honestly.
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    /** v1.23.37: was a /signals write failure the deadline (vs. a fast
     *  Firestore error)? Callers use it to decide whether a channel kick
     *  before the NEXT attempt can help. */
    private fun isSignalRpcTimeout(res: Result<*>): Boolean =
        res.exceptionOrNull() is java.util.concurrent.TimeoutException

    /** v1.23.37: the owner-side LAST-CHANCE read — one bounded one-shot get()
     *  of a signal doc's reply fields, used when a wait ceiling fires while
     *  the watch stream may be silently starved (see
     *  SenderCaptureController.observeScreenshotResult). Null = unreadable
     *  in time (offline / stalled) or the doc is gone.
     *  v1.23.44 (trio audit SN-1): now also carries the photo (front/back
     *  + photoSetComplete marker) and audio fields — the photo & audio
     *  ladders read exactly what the screenshot ladder always could. */
    suspend fun readSignalResultOnce(
        signalId: String,
        timeoutMs: Long = 5_000L,
    ): SignalResultOnce? = try {
        withTimeoutOrNull(timeoutMs) {
            val snap = signalDocRef(signalId).get().await()
            if (!snap.exists()) return@withTimeoutOrNull null
            SignalResultOnce(
                screenshotBase64 = snap.getString("screenshotBase64"),
                frontImageBase64 = snap.getString("frontImageBase64"),
                backImageBase64 = snap.getString("backImageBase64"),
                audioBase64 = snap.getString("audioBase64"),
                photoSetComplete = snap.getBoolean("photoSetComplete") == true,
                frontPhotoError = snap.getString("frontPhotoError"),
                backPhotoError = snap.getString("backPhotoError"),
                // v1.23.70 (audit #3): the four REPORT result fields (+
                // usageReport was already here) — readSignalResultOnce now
                // carries everything a starved listener could have missed,
                // so the reports' rescue polls and the capture ladders see
                // the same doc.
                usageReport = snap.getString("usageReport"),
                callsReport = snap.getString("callsReport"),
                notifReport = snap.getString("notifReport"),
                fileList = snap.getString("fileList"),
                fileDone = snap.getString("fileDone"),
                status = snap.getString(Constants.FS_FIELD_STATUS),
                failReason = snap.getString("failReason"),
            )
        }
    } catch (_: Throwable) {
        null
    }

    /** v1.23.37: payload of [readSignalResultOnce] — the reply fields a
     *  starved owner listener may have missed: the media replies, the
     *  terminal status and its honest reason. v1.23.44 (SN-1): the photo
     *  & audio twins of the screenshot field. v1.23.70 (audit #3): the
     *  report twins (usage / calls / notifications / file manager) — the
     *  four owner-side features that were listener-only before. */
    data class SignalResultOnce(
        val screenshotBase64: String?,
        val frontImageBase64: String?,
        val backImageBase64: String?,
        val audioBase64: String?,
        val photoSetComplete: Boolean,
        val frontPhotoError: String?,
        val backPhotoError: String?,
        val usageReport: String? = null,
        val callsReport: String? = null,
        val notifReport: String? = null,
        val fileList: String? = null,
        val fileDone: String? = null,
        val status: String?,
        val failReason: String?,
    )

    /**
     * v1.23.61 (RT-F) — the OWNER's out-of-band result read. The
     * v1.23.37/40 last-chance ladders already re-read the doc when the
     * watch stream starves, but those reads ride the SAME gRPC channel
     * — when the OWNER's channel is the black-holed one (the mirror of
     * the kid-side disease every RT-C/D/E lane cured), the ladder's
     * one-shot get stalls too and an ALREADY-UPLOADED screenshot died as
     * "capture lost". This is the final rescue step: one plain-HTTPS
     * read through the Worker's /api/read-bridge/get (fresh request, no
     * channel state). Null = the bridge could not answer; the caller
     * keeps its honest verdict.
     */
    suspend fun readSignalResultOnceViaBridge(
        signalId: String,
        timeoutMs: Long = 7_000L,
    ): SignalResultOnce? = try {
        withTimeoutOrNull(timeoutMs) {
            ReadBridgeClient.getSignalResult(SignalApp.get(), signalId)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * v1.22.16: ONE-SHOT device status read (no listener). Feeds the owner's
     * "command still stuck at Sent" diagnostic — after ~25 s of a signal not
     * being picked up, the sender reads the target's LAST heartbeat state
     * (lastSeen / net / wifi) and tells the user whether the other phone is
     * online-but-slow or offline, instead of an endless "waiting…". Returns
     * null when the doc is unreadable (offline moment) — the caller then
     * keeps the plain waiting text.
     */
    suspend fun peekDeviceStatus(deviceId: String): Map<String, Any?>? = runCatching {
        // v1.23.47 (full-project audit F-13): bounded — this was one of the
        // six unbounded RPCs the stall doctrine never reached; a hung Firestore
        // channel parked this get() forever and with it the owner's
        // "command stuck at Sent" diagnostic.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            deviceDocRef(deviceId).get().await().data
        }
    }.getOrNull()

    private fun <T> observeDoc(
        docRef: com.google.firebase.firestore.DocumentReference,
        transform: (com.google.firebase.firestore.DocumentSnapshot) -> T?,
    ): kotlinx.coroutines.flow.Flow<T> = kotlinx.coroutines.flow.callbackFlow {
        // v1.23.47 (full-project audit F-17): supervised RE-ATTACH. The old
        // body closed the flow PERMANENTLY on the first listener error (the
        // v1.21.4 M6 choice — no collector ever crashed, but a TRANSIENT
        // Firestore error: a network blip, a credential refresh, a stream
        // re-route) killed the observer forever; the owner's wait ceiling
        // then timed out a session that was still alive. The listener now
        // re-attaches with bounded exponential backoff (a healthy event
        // resets the ladder, so intermittent errors never exhaust it);
        // after 6 CONSECUTIVE dead attaches the flow closes — the UI wait
        // ceilings still own the "never answered" messaging. A value that
        // cannot be buffered is LOGGED (a doc observer emits single-digit
        // events; an overflow means the collector is stuck, and silence
        // there hides exactly that).
        // Round 2 fix (fbcore#1): an AtomicReference, not a captured plain
        // var — awaitClose's detach can run on a different thread than the
        // supervised re-attach loop, and the old captured var had neither a
        // visibility guarantee nor coverage for a cancellation landing
        // between addSnapshotListener and the reg assignment (the listener
        // then leaked: awaitClose removed only the STALE attach while the
        // fresh one kept firing into a closed channel, logging "value
        // dropped — buffer full" forever).
        val reg = java.util.concurrent.atomic.AtomicReference<
            com.google.firebase.firestore.ListenerRegistration?
            >(null)
        launch {
            // v1.23.51 (SNR-5): an AtomicInteger — the old plain Int was
            // reset (attempts = 0) on the Firestore listener thread and
            // read/incremented on this coroutine. Benign in practice (the
            // worst case was one extra backoff step), but the ladder is
            // now actually exact across both threads.
            val attempts = java.util.concurrent.atomic.AtomicInteger(0)
            while (!isClosedForSend && attempts.get() < 6) {
                val died = CompletableDeferred<Unit>()
                val r = docRef.addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(
                            "FirestoreRepository",
                            "observer error (attach " + (attempts.get() + 1) + "/6): " +
                                error.message + " — re-attaching"
                        )
                        died.complete(Unit)
                        return@addSnapshotListener
                    }
                    attempts.lazySet(0) // healthy traffic resets the backoff ladder
                    if (snapshot != null && snapshot.exists()) {
                        transform(snapshot)?.let {
                            if (!trySend(it).isSuccess) {
                                Log.w(
                                    "FirestoreRepository",
                                    "observer value dropped — buffer full (collector stalled?)"
                                )
                            }
                        }
                    }
                }
                reg.set(r)
                try {
                    died.await() // parks until an error kills THIS attach
                } finally {
                    // Round 2 fix (fbcore#1): r.remove() on EVERY exit path.
                    // The old shape only removed AFTER a normal died-await
                    // resume — an external cancellation (collector gone)
                    // unwound the coroutine straight out of await() and the
                    // attach survived until the awaitClose race above missed
                    // it. remove() is idempotent, so the double-remove with
                    // awaitClose below is harmless.
                    runCatching { r.remove() }
                }
                if (reg.get() === r) reg.set(null)
                val n = attempts.incrementAndGet()
                if (n < 6 && !isClosedForSend) {
                    delay(500L shl n) // 1 s, 2 s, 4 s, 8 s, 16 s
                }
            }
            if (!isClosedForSend) {
                Log.w("FirestoreRepository", "observer gave up after 6 dead attaches — closing")
                close()
            }
        }
        awaitClose { runCatching { reg.get()?.remove() } }
    }

        
    // v1.23.46 (full-project audit F-06): the coordinates are CIPHERTEXT
    // at rest now — one sealed "locEnc" field (PayloadCrypto envelope of
    // "lat,lng") instead of the raw locationLat/locationLng doubles the
    // rules and every doc reader could see. The plaintext fields are no
    // longer WRITTEN; the owner's readers keep decoding them for old-kid
    // docs (see [getDeviceLocation]). locationUpdatedAt stays plaintext
    // metadata. A keyless phone skips the update rather than uploading
    // plaintext coordinates (the awaitRealKey window normally covers it).
    suspend fun updateLocation(deviceId: String, lat: Double, lng: Double): Result<Unit> {
        if (!Extensions.isOnline(context)) return Result.success(Unit)
        PayloadCrypto.awaitRealKey()
        if (!PayloadCrypto.hasV3Key() && !PayloadCrypto.hasV2Key()) {
            Log.w("FirestoreRepository", "location update skipped — no media key (audit F-06)")
            return Result.success(Unit)
        }
        val enc = PayloadCrypto.encryptToPayload("$lat,$lng".toByteArray(Charsets.UTF_8))
        // v1.23.60 (RT-E): the direct write gets its OWN inner bound. The
        // caller's outer ceiling used to govern alone, and a black-holed
        // gRPC channel burned ALL of it — the owner's map froze mid-track
        // while the phone kept moving (the same silent stall RT-C/RT-D
        // cured for signaling, results and recordings). 8 s: a healthy
        // devices-doc field write is ~1 s; the bridge fallback still fits
        // inside the caller's raised ceiling.
        val direct = withTimeoutOrNull(8_000L) {
            runCatching {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                    .update(
                        "locEnc", enc,
                        "locationUpdatedAt", Timestamp.now(),
                    )
                    .await()
            }
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        // v1.23.60 (RT-E): the out-of-band lane — the SAME sealed envelope
        // through the Worker's /api/dev-bridge/write (the locEnc calls get
        // their own rate bucket there: a moving tracker writes up to
        // ~30/5 min). The Worker stamps locationUpdatedAt from its own
        // clock (freshness cannot be forged) and its schema has no
        // identity / pairing fields at all, so this can never race the
        // pairing state. A missing device doc answers 404 — the same
        // honest failure the direct path gives.
        Log.w("FirestoreRepository", "location direct write stalled — trying the dev-bridge (RT-E)")
        return SignalBridgeClient.refreshPresence(
            SignalApp.get(), deviceId, mapOf("locEnc" to enc)
        )
    }

    suspend fun getDeviceLocation(deviceId: String): kotlinx.coroutines.flow.Flow<Map<String, Any>> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton. v1.23.46
        // (audit F-06): prefers the SEALED locEnc field (new kids); falls
        // back to the plaintext locationLat/Lng pair for pre-v1.23.46 docs
        // — old data keeps rendering, new data is ciphertext at rest.
        observeDoc(deviceDocRef(deviceId)) { snapshot ->
            val updated = snapshot.getTimestamp("locationUpdatedAt")
            val latLng: Pair<Double, Double>? =
                snapshot.getString("locEnc")?.let { enc ->
                    PayloadCrypto.decodePayload(enc)
                        ?.let { String(it, Charsets.UTF_8) }
                        ?.split(',')
                        ?.takeIf { it.size == 2 }
                        ?.mapNotNull { it.trim().toDoubleOrNull() }
                        ?.takeIf { it.size == 2 }
                        ?.let { it[0] to it[1] }
                }
                ?: run {
                    val lat = snapshot.getDouble("locationLat")
                    val lng = snapshot.getDouble("locationLng")
                    if (lat != null && lng != null) lat to lng else null
                }
            if (latLng != null) {
                mapOf(
                    "lat" to latLng.first,
                    "lng" to latLng.second,
                    "updatedAt" to (updated?.toDate()?.time ?: 0L),
                )
            } else null
        }

    suspend fun getDevices(): Result<List<DeviceInfo>> = runCatching {
        // v1.23.47 (audit F-13): bounded (the collection get used to hang a
        // device-list refresh forever on a stalled channel).
        // v1.23.77 (deep-audit): .limit(200) — a growth guard, not a
        // correctness change: family fleets are tiny (a handful of kid
        // phones), but this unbounded whole-collection get silently grew
        // with the collection. 200 devices is far past any real fleet;
        // if one ever crosses it, pagination belongs HERE.
        val snapshot = withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES)
                .limit(200)
                .get()
                .await()
        }
        snapshot.documents.mapNotNull { doc ->
            DeviceInfo(
                deviceId = doc.getString("deviceId") ?: return@mapNotNull null,
                deviceName = doc.getString("deviceName") ?: "Unknown",
                fcmToken = doc.getString(Constants.FS_FIELD_FCM_TOKEN) ?: "",
                ownerUid = doc.getString(Constants.FS_FIELD_OWNER_UID),
                appType = doc.getString("appType"),
                // v1.16.1: the OTHER phone's real app version, null when the
                // doc has none (very old build / heartbeat not run yet). Must
                // NOT fall back to the data-class default — that default is
                // THIS phone's version and would mask a stale phone.
                appVersion = doc.getString("appVersion")?.takeIf { it.isNotBlank() },
                lastSeen = (doc.get("lastSeen") as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L,
                // v1.19.12: when this entry first appeared ("Added X ago" in
                // the owner UI). 0L = the doc carries no createdAt (pre-v1.18.0
                // doc, or a very old build) — the UI then says "unknown (old
                // entry)" instead of lying with the data-class default (now).
                createdAt = (doc.get("createdAt") as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L,
                // v1.8.0 permission health snapshot (absent on old versions).
                perm = (doc.get("perm") as? Map<*, *>)?.entries
                    ?.mapNotNull { (k, v) ->
                        if (k is String && v is Boolean) k to v else null
                    }
                    ?.toMap()
                    ?.takeIf { it.isNotEmpty() },
                // v1.23.93 PERMISSION WATCHDOG: the last flip alert this
                // phone stamped ("" keys = recovered). Nulls = old build.
                permAlertKeys = doc.getString("permAlertKeys"),
                permAlertAtMs = (doc.get("permAlertAtMs") as? Long),
                // v1.9.0 phone status (absent on old versions).
                batteryPct = (doc.get("batt") as? Long)?.toInt()
                    ?: (doc.get("batt") as? Int),
                charging = doc.getBoolean("chg"),
                net = doc.getString("net"),
                wifiSsid = doc.getString("wifi")?.takeIf { it.isNotBlank() },
                // v1.9.0 phone status (absent on old versions).
                // v1.23.46 (audit F-06): the trail prefers the SEALED
                // crumbsEnc envelope (new kids); the legacy plaintext array
                // stays readable for pre-v1.23.46 docs.
                crumbs = (
                    com.signal.receiver.location.Breadcrumbs.parseCrumbsEnc(doc.getString("crumbsEnc"))
                        .ifEmpty {
                            com.signal.receiver.location.Breadcrumbs.parseCrumbs(doc.get("crumbs"))
                        }
                    ).takeIf { it.isNotEmpty() },
                // v1.19.0 ACCOUNT LINK state (absent on older versions).
                accountLinked = doc.getBoolean("accountLinked"),
                linkPublicKey = doc.getString("linkPublicKey")?.takeIf { it.isNotBlank() },
                // v1.19.5: worker-stamped pairing liveness (null = never asked).
                lastPollAt = (doc.get("lastPollAt") as? com.google.firebase.Timestamp)?.toDate()?.time,
                // v1.19.11: worker-stamped rebind marker — the doc was taken
                // over by a fresh registration while linked+stale (owner-side
                // warning card; kid app never reads it).
                rebindAt = (doc.get("rebindAt") as? com.google.firebase.Timestamp)?.toDate()?.time,
                // v1.19.13: the owner-chosen name (cloud copy, set via the
                // owner's Rename). Display-only; never written by this phone.
                // Hard-capped at 40 chars on READ as well — a tampered doc
                // cannot flood the UI. Null/blank = no name set.
                ownerLabel = doc.getString("ownerLabel")
                    ?.takeIf { it.isNotBlank() }?.take(40),
                // v1.23.0 AUTOMATIC CALL RECORDER (absent on old versions):
                // owner-written desired state + kid-reported queue depth and
                // ROM-mute diagnostic.
                callRecOn = doc.getBoolean("callRecOn"),
                callRecPending = (doc.get("callRecPending") as? Long)?.toInt()
                    ?: (doc.get("callRecPending") as? Int),
                callRecMuted = doc.getBoolean("callRecMuted"),
                // v1.23.55 REMOTE MUTE (absent on old versions): owner-written
                // desired mute state (music/ring/notification silenced,
                // alarm untouched).
                phoneMuted = doc.getBoolean("phoneMuted"),
                // v1.23.19 SECURITY POWERS (absent on old versions):
                // owner-written camera-block desired state + kid-reported
                // watch-login telemetry.
                camBlockedOn = doc.getBoolean("camBlockedOn"),
                unlockFails = (doc.get("unlockFails") as? Long)?.toInt(),
                lastUnlockFailAt = (doc.get("lastUnlockFailAt") as? Long),
                lastUnlockStreak = (doc.get("lastUnlockStreak") as? Long)?.toInt(),
                // v1.23.21 POWER CONSOLE: the owner-written desired admin-power
                // state (one compact cfg string — see AdminPowers).
                powerCfg = doc.getString("powerCfg")?.take(400),
                // v1.23.23 HONEST POWER FEEDBACK: kid-reported last power
                // re-assert refusal (see AdminPowers.ensure / mergePowerErr).
                powerErr = doc.getString("powerErr")?.take(120)?.takeIf { it.isNotBlank() },
                powerErrAt = (doc.get("powerErrAt") as? Long),
            )
        }
    }

    suspend fun pingDevice(deviceId: String): Result<Unit> = runCatching {
        // v1.23.57 (full audit F-3): bounded — the stall-doctrine (F-13)
        // applies to every interactive one-shot write.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                // v1.23.75 (audit BE-04): SERVER-stamped. Timestamp.now()
                // rode the WRITER's wall clock — a phone with auto-time off
                // (clock skew is seen in the wild on these ROMs) pushed
                // lastSeen into the future, and every server consumer of
                // the field (worker zombie sweep, SILENCE watchdog, pairing
                // rebind guard) then read a permanently "fresh" phone: the
                // watchdog never fired, a dead doc never swept, and the
                // self-healing rebind answered device_linked 409 forever.
                // serverTimestamp() resolves at the Firestore server — the
                // same cure sendSignal's createdAt got in v1.23.51 (SNR-4).
                .update("lastSeen", FieldValue.serverTimestamp())
                .await()
        }
    }

    /**
     * v1.19.13: push the owner-chosen name for a device to its CLOUD doc
     * (field "ownerLabel"). Called ONLY from the owner's Rename — the
     * registration/heartbeat maps never contain this key, so merge()
     * preserves it across every refresh from either phone. A blank name
     * DELETES the field, so a cleared name vanishes from the kid phone
     * as well. Write path is the owner's authenticated session (the
     * shared account since v1.19.0).
     */
    suspend fun setDeviceOwnerLabel(deviceId: String, label: String): Result<Unit> = runCatching {
        val trimmed = label.trim()
        // v1.23.76 (audit FR-12 sweep): bounded — the Rename dialog's write
        // must fail honestly on a stalled channel, not hang the dialog's
        // coroutine forever (the F-3 doctrine).
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            if (trimmed.isEmpty()) {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                    .update("ownerLabel", FieldValue.delete())
                    .await()
            } else {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                    .update("ownerLabel", trimmed.take(40))
                    .await()
            }
        }
    }

    /**
     * v1.19.13: one-shot read of a device's owner-set name — used by the
     * KID/sold phone to show "Name: <owner's choice>" on its status
     * screen. Reads the device's own doc only; the device id used to
     * address it is NEVER displayed anywhere on that phone (v1.19.11).
     * Returns null on missing field / offline / any failure — the row
     * simply stays hidden then. Read-side cap of 40 chars mirrors the
     * write side.
     */
    suspend fun getOwnerLabel(deviceId: String): String? = runCatching {
        // v1.23.57 (full audit F-3): bounded read — null on stall, the row
        // stays hidden exactly as it does offline.
        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                .get()
                .await()
                .getString("ownerLabel")
                ?.takeIf { it.isNotBlank() }?.take(40)
        }
    }.getOrNull()

    /**
     * Best-effort presence heartbeat. Re-writes the FULL device doc (merge)
     * instead of just lastSeen, which gives two properties:
     *  1. `lastSeen` refreshes → the sender's device list shows an honest
     *     Active / Seen X ago state instead of a stale "Offline".
     *  2. SELF-HEALING: a doc deleted from the sender's "Manage devices"
     *     screen is re-created within one heartbeat cycle IF the app is
     *     still installed here — so an installed-but-temporarily-offline
     *     phone can never be permanently removed by mistake. A truly
     *     uninstalled device stays deleted.
     */
    suspend fun heartbeat(): Result<Unit> = runCatching {
        if (!Extensions.isOnline(context)) return@runCatching
        val s = settingsStore.data.first()
        // Not fully registered yet (no id / no token) — skip; registration
        // will create the doc with the complete shape.
        if (s.deviceId.isBlank() || !s.fcmRegistered) return@runCatching
        registerDevice(
            DeviceInfo(
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                // v1.22.14 (audit B3): apply the SAME placeholder rule
                // FcmTokenRegistrar.ensureRegistered has had since v1.18.0 —
                // a "direct_<id>" marker is a local "real token still
                // missing" flag, NEVER publishable. The heartbeat used to
                // re-publish the dead placeholder straight from settings
                // every ~15 min, so a phone stuck on the placeholder fought
                // the push backends' token-clearing in a loop (writer/reader
                // asymmetry, the v1.22.11 bug class). Empty = the designed
                // "no token yet" state both backends treat as deferred.
                fcmToken = if (s.fcmToken.startsWith("direct_")) "" else s.fcmToken,
                ownerUid = s.ownerUid,
            )
        ).getOrThrow()
        // v1.9.0 LOCATION BREADCRUMBS: one quiet periodic point per
        // heartbeat (~15 min), appended into this phone's OWN device doc.
        // Never breaks the heartbeat — every failure inside is swallowed.
        com.signal.receiver.location.Breadcrumbs
            .appendIfUseful(context, s.deviceId, fs)
    }

    /**
     * Delete a device doc (sender-side "Manage devices"). If that phone still
     * has the app installed, its heartbeat re-creates the doc automatically
     * within ~15 min; if it was uninstalled, the doc stays gone for good.
     */
    suspend fun deleteDevice(deviceId: String): Result<Unit> = runCatching {
        // v1.23.76 (audit FR-12 sweep): bounded — Manage-devices' delete
        // must fail honestly instead of parking the dialog's coroutine.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                .delete()
                .await()
        }
    }

    /** Cheap connectivity probe: a 1-doc read. True = Firestore reachable AND signed in.
     *
     *  v1.22.23 (audit): two fixes. (1) Source.SERVER — the default source
     *  happily serves the LOCAL offline cache, so the old probe reported
     *  "Firestore reachable" with airplane mode on; a server-sourced read
     *  only succeeds through a real round trip. (2) it now reads THIS
     *  device's OWN doc instead of a /devices list query — under the
     *  kid-aware rules a kid session may get exactly its own doc while the
     *  list is owner-only, so the old probe would permanently answer
     *  "broken" on every swapped kid phone. No deviceId yet (brand-new
     *  install before registration): fall back to the owner-only list
     *  probe, same as before. */
    suspend fun pingFirestore(): Boolean = runCatching {
        val did = runCatching { settingsStore.data.first().deviceId }.getOrNull().orEmpty()
        // v1.23.76 (audit FR-12 sweep): bounded — the connection card's
        // probe used to hang forever on a black-holed channel (a SERVER
        // read never times out on its own), leaving the CHECK CONNECTION
        // card spinning instead of its honest red verdict.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            if (did.isBlank()) {
                fs.collection(Constants.FS_COLLECTION_DEVICES).limit(1)
                    .get(com.google.firebase.firestore.Source.SERVER).await()
            } else {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(did)
                    .get(com.google.firebase.firestore.Source.SERVER).await()
            }
        }
        true
    }.getOrDefault(false)

    suspend fun registerDevice(device: DeviceInfo): Result<Unit> = runCatching {
        val doc = fs.collection(Constants.FS_COLLECTION_DEVICES).document(device.deviceId)
        val data = buildRegistrationFields(device)
        try {
            // merge() so keys not present here (createdAt on refreshes, crumbs,
            // location…) are preserved on the existing doc.
            // v1.23.57 (full audit F-1): THE presence-path bound. This write
            // runs under startupMutex on every wake (FCM, sweep, resume,
            // heartbeat) — a silently-stalled gRPC channel used to park it
            // FOREVER, freezing startup/heartbeat/catch-up behind the mutex
            // until process death (the phone showed permanently Offline).
            // A timeout flows into the catch below: anonymous/kid sessions
            // fall back to the Worker pairing channel (which works — it is
            // plain HTTPS), owner sessions fail honestly for a retry.
            withTimeout(SIGNAL_RPC_BOUND_MS) {
                doc.set(data.toMap(), com.google.firebase.firestore.SetOptions.merge()).await()
            }
            // v1.23.61 (audit idea 3 — the self-heal heal half): the direct
            // write LANDED, so the channel is alive again — clear the
            // consecutive-stall streak the kick below arms on.
            com.signal.receiver.util.BridgeTelemetry.noteHeartbeatDirectSuccess()
            // v1.23.93 PERMISSION WATCHDOG: the device doc (including any
            // permAlert fields from THIS pass) is now durable on the
            // server — consume the pass (persist the reported map) so a
            // later failed write can never re-fire or swallow this alert.
            com.signal.receiver.permission.PermissionWatchdog
                .commitLast(context, device.deviceId)
        } catch (direct: Exception) {
            // v1.23.61 (audit idea 3 — the self-heal ARM half): a TIMEOUT
            // here (vs. a fast permission error — the rules' honest 403)
            // means this phone's Firestore gRPC channel is silently
            // stalled, the exact disease every bridge lane exists for.
            // The ladders kick on demand at their gates; this is the
            // PROACTIVE version: two consecutive heartbeat timeouts kick
            // the channel between heartbeats, BEFORE the next
            // user-facing command has to discover the stall the hard
            // way. The first direct success clears the streak (the
            // noteHeartbeatDirectSuccess above). Caller cancellation is
            // a plain CancellationException — it does NOT match
            // TimeoutCancellationException and never kicks.
            if (direct is kotlinx.coroutines.TimeoutCancellationException) {
                val streak = com.signal.receiver.util.BridgeTelemetry.noteHeartbeatStall()
                if (streak >= 2) {
                    Log.w(
                        "FirestoreRepository",
                        "heartbeat direct write timed out " + streak +
                            "x in a row — proactively kicking the Firestore channel",
                    )
                    runCatching {
                        com.signal.receiver.realtime.RealtimeSignaling.kickChannel()
                    }.onFailure {
                        Log.w("FirestoreRepository", "proactive kick failed: ${it.message}")
                    }
                    com.signal.receiver.util.BridgeTelemetry.noteKick()
                }
            }
            // v1.19.1 WORKER PAIRING FALLBACK: under the LOCKED rules an
            // unlinked (anonymous) phone is denied every Firestore write —
            // including this registration. That must not brick a freshly
            // installed kid phone: route the SAME field map through the
            // Cloudflare Worker pairing channel (service-account write,
            // anonymous ID token verified server-side) so the owner still
            // sees the device in Manage devices and can LINK it.
            //
            // v1.21.4 (audit M11): a PAIRED kid session (role:'kid' custom
            // token) is ALSO denied the direct devices CREATE by the rules
            // (create is owner-only) — after the owner deletes its doc from
            // "Manage devices" the heartbeat could never re-create it, and
            // the phone went permanently invisible (every send ended
            // "device_not_found"). Kid sessions now route through the same
            // Worker channel, which re-creates the doc in its PAIRED state.
            // Account sessions (the owner phone) are intentionally NOT
            // routed here: their direct write failing means something
            // transient, and the worker path would wrongly re-stamp the
            // pairing identity fields.
            val anonymous = auth.currentUser?.isAnonymous != false // null or anonymous
            val kidRole = if (anonymous) false else runCatching {
                auth.currentUser?.getIdToken(false)?.await()
                    ?.claims?.get("role") == "kid"
            }.getOrDefault(false)
            if (anonymous || kidRole) {
                val viaWorker = com.signal.receiver.firebase.PairLinkClient.register(
                    com.signal.receiver.SignalApp.get(), data
                )
                if (viaWorker) return@runCatching
                // v1.23.59 (RT-D): the presence lane. The pairing channel
                // REFUSES to refresh an existing paired doc (409
                // device_exists — by design, it must never race the direct
                // update), so a kid whose gRPC channel died had NO lane at
                // all: lastSeen froze and the owner's CHECK banner said
                // "phone is deeply asleep" while the phone was awake
                // (2026-11-13 field report). The dev-bridge refreshes ONLY
                // the liveness fields (lastSeen SERVER-stamped; its schema
                // has no identity/pairing fields at all), so it can never
                // race the pairing channel — it just keeps the doc honest.
                if (kidRole) {
                    val liveness = buildMap<String, Any?> {
                        device.appVersion?.let { put("appVersion", it) }
                        (data["net"] as? String)?.let { put("net", it) }
                        (data["wifi"] as? String)?.let { put("wifi", it) }
                        (data["batt"] as? Int)?.let { put("batt", it) }
                        (data["chg"] as? Boolean)?.let { put("chg", it) }
                        (data["perm"] as? Map<*, *>)?.let { perm ->
                            @Suppress("UNCHECKED_CAST")
                            put("perm", perm as Map<String, Boolean>)
                        }
                        // v1.23.61 (idea 2): the telemetry travels on the
                        // rescue lane too — otherwise the moment the direct
                        // channel dies is exactly the moment btel freezes.
                        put("btel", com.signal.receiver.util.BridgeTelemetry.snapshot())
                    }
                    val viaDevBridge = com.signal.receiver.firebase.SignalBridgeClient
                        .refreshPresence(com.signal.receiver.SignalApp.get(), device.deviceId, liveness)
                    if (viaDevBridge.isSuccess) return@runCatching
                }
            }
            throw direct
        }
    }

    /**
     * v1.19.1: the device-doc field map, extracted so the DIRECT Firestore
     * write ([registerDevice]) and the WORKER pairing channel
     * (PairLinkClient.registerViaRepo) publish byte-identical data.
     */
    suspend fun buildRegistrationFields(device: DeviceInfo): Map<String, Any?> {
        // v1.9.0 phone status (battery + network) — refreshed on every
        // registration AND heartbeat (heartbeat re-runs registerDevice).
        val status = com.signal.receiver.util.PhoneStatus.read(context)
        val doc = fs.collection(Constants.FS_COLLECTION_DEVICES).document(device.deviceId)

        // v1.18.0 (audit D1): PRESERVE the original createdAt. Every
        // heartbeat re-runs registration, and the map used to carry
        // "createdAt: now" — merge() only keeps keys NOT present in the
        // map, so the original creation timestamp was OVERWRITTEN every
        // ~15 minutes since v1.4.0. Now: read the existing doc once (cheap,
        // offline-tolerant — and rule-denied under the locked rules, which
        // the runCatching swallows); set createdAt ONLY when the doc has
        // none (true first registration, or the self-healing recreate of a
        // deleted doc). lastSeen/updatedAt keep refreshing as before.
        // v1.23.57 (full audit F-1): bounded — a stalled read returns null,
        // which the M-07 guard below already treats as "read failed": no
        // createdAt restamp, merge() keeps the server value.
        val existing = runCatching {
            withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) { doc.get().await() }
        }.getOrNull()
        val existingCreatedAt = existing?.takeIf { it.exists() }?.getTimestamp("createdAt")
        // v1.23.93 PERMISSION WATCHDOG: the full grant snapshot + the
        // flip alert fields. beginPass reads every grant, diffs against
        // the last COMMITTED report (local prefs) and produces the doc's
        // `perm` map + permAlertKeys/permAlertAtMs (the alert fields ride
        // ONLY on a flip or a recovery, so the owner dedupes on a fresh
        // atMs). The pass is committed (locally persisted) by
        // registerDevice / registerViaRepo AFTER the write lands — a
        // failed write leaves the old report in prefs and the next
        // heartbeat re-detects the flip (an alert can never be swallowed
        // by a dead network).
        val permPass = com.signal.receiver.permission.PermissionWatchdog
            .beginPass(context, device.deviceId)
        val data = mutableMapOf<String, Any?>(
            "deviceId" to device.deviceId,
            "deviceName" to device.deviceName,
            Constants.FS_FIELD_FCM_TOKEN to device.fcmToken,
            Constants.FS_FIELD_OWNER_UID to (device.ownerUid ?: auth.currentUser?.uid),
            "platform" to device.platform,
            "appVersion" to device.appVersion,
            // Which flavor registered this device ("full" = owner phone,
            // "kid" = sold device) — lets the sender UI tell them apart.
            "appType" to AppMode.APP_TYPE,
            // v1.8.0 PERMISSION HEALTH -> v1.23.93 the FULL watchdog map
            // (camera / mic / location / storage / phone state / dnd /
            // write-settings / local-network / fullscreen joined the old
            // overlay/battery/usage/accessibility/exact-alarms set).
            // Refreshed with every registration AND heartbeat.
            "perm" to permPass.map,
            // v1.9.0 PHONE STATUS (merged with every heartbeat):
            //   batt = battery %, chg = charging,
            //   net = wifi|mobile|none, wifi = SSID ("" when not readable).
            // merge() preserves keys not listed here (crumbs, location…).
            "batt" to status.batteryPct,
            "chg" to status.charging,
            "net" to status.net,
            "wifi" to status.wifiSsid,
            // v1.23.75 (audit BE-04): both liveness stamps SERVER-resolved —
            // the heartbeat's lastSeen used to ride this phone's wall clock,
            // and a future-dated stamp made the worker's watchdog + rebind
            // logic see a permanently-fresh phone (see pingDevice above).
            "updatedAt" to FieldValue.serverTimestamp(),
            "lastSeen" to FieldValue.serverTimestamp(),
            // v1.23.61 (audit idea 2): the channel telemetry snapshot —
            // "stalls,bridgeWrites,lastStallEpochMs,kicks" (BridgeTelemetry).
            // A liveness-adjacent string the kid rules' device-update branch
            // accepts (no identity field); the owner's CHECK screen renders
            // it as an honest "direct channel degraded / bridge in use"
            // line instead of a healthy-looking phone living on the rescue
            // lane. merge() keeps the last value when absent.
            "btel" to com.signal.receiver.util.BridgeTelemetry.snapshot(),
        )
        // v1.23.93 PERMISSION WATCHDOG: the flip alert fields — present
        // ONLY on the pass that detected a flip or a recovery (empty map
        // on a steady state, so merge() keeps the doc's last event).
        data.putAll(permPass.alertFields)
        // v1.23.33 (audit M-07): a FAILED read (rule-denied under the
        // locked rules) used to fall into "field absent" and stamp
        // createdAt=now — every heartbeat from a read-denied-but-writable
        // phone then overwrote the real creation date, exactly the audit-D1
        // bug back through the worker path. Only a SUCCESSFUL read that
        // shows the field missing may mint one; a failed read leaves the
        // key out entirely so merge() keeps the server value.
        if (existingCreatedAt == null && existing != null)
            // v1.23.75 (audit BE-04): server-stamped for the same clock-skew
            // reason as lastSeen/updatedAt above.
            data["createdAt"] = FieldValue.serverTimestamp()
        // v1.19.0 ACCOUNT LINK: publish this phone's RSA public key (the
        // owner encrypts the account credentials to it when remotely linking
        // this phone) + the linked state, which self-heals on every
        // heartbeat. Only added when a keypair exists — merge() preserves the
        // last value otherwise.
        com.signal.receiver.firebase.AccountLinker
            .publicKeyForRegistration(context)
            ?.let { data["linkPublicKey"] = it }
        data["accountLinked"] = (auth.currentUser?.isAnonymous == false)
        return data
    }

    /**
     * v1.8.0 permissionHealth() — RETIRED in v1.23.93. Its map moved to
     * [com.signal.receiver.permission.PermissionWatchdog.fullMap] (the
     * same keys, same flavor rule, extended with every capture-lane
     * grant), because the watchdog needs the SAME snapshot to diff flips
     * against the last committed report. One reader, one writer, one
     * vocabulary — the owner's label and the alert notification can never
     * drift apart again.
     */

    /**
     * v1.23.46 (full-project audit F-04): the SET NEW UNLOCK PIN command,
     * RSA-sealed to the target device's published linkPublicKey. The PIN
     * used to ride the signal doc's message field as PLAINTEXT (readable
     * by anyone with database read access for the doc's 24 h TTL, and
     * never wiped on the failure paths — F-25). The message now carries
     * "rsa1:<base64 RSA-OAEP ciphertext>"; only the target phone's private
     * key opens it (the account_link machinery's exact cipher spec).
     * Old-kid compatibility: a target with NO published linkPublicKey gets
     * the old plaintext send (loud) so the command still works mid-fleet —
     * every updated phone publishes the key at pairing/heartbeat.
     */
    suspend fun sendSetPinSignal(targetDeviceId: String, pin: String): Result<String> = runCatching {
        val pub = runCatching {
            // v1.23.57 (full audit F-3): bounded pre-read — a stalled channel
            // must not park the owner's PIN dialog before the (already
            // bounded) send even runs; null = legacy plaintext, unchanged.
            withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(targetDeviceId).get().await()
                    .getString("linkPublicKey")?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
        val message = if (pub != null) {
            "rsa1:" + com.signal.receiver.firebase.AccountLinker.encryptStringForDevice(pub, pin)
        } else {
            Log.w(
                "FirestoreRepository",
                "set_password: target has no linkPublicKey — sending the legacy " +
                    "plaintext PIN (audit F-04 compat); update that phone"
            )
            pin
        }
        // v1.23.77 (deep-audit plaintext-PIN exposure): ONLY the legacy
        // branch above still puts the raw PIN into `message`, and that doc
        // used to sit readable for the full SIGNAL_TTL_MS window (24 h, the
        // Worker TTL cron sweeps at ~26 h). The rsa1 branch is ciphertext —
        // it keeps the normal TTL. A 15-minute expiresAt bounds the
        // plaintext to a realistic command-delivery window instead: the
        // kid is woken by FCM within seconds, and the Worker's sweep
        // (expiresAt < now) wipes the doc 15 min after send. Tradeoff: a
        // target offline > 15 min misses the PIN and the owner re-sends —
        // the plaintext secret no longer sits for 26 h. The rules pin NO
        // minimum expiresAt on /signals owner creates (verified: the owner
        // branch checks id/target/type/status shapes only), so 15 min is
        // rules-legal as-is.
        sendSignal(
            title = "Set new unlock PIN",
            message = message,
            type = SignalType.set_password,
            targetDeviceId = targetDeviceId,
            ttlMs = if (pub != null) Constants.SIGNAL_TTL_MS else 15 * 60_000L,
        ).getOrThrow() // failure propagates as this command's failure
    }

    /** Send a new signal from a sender device. Returns the signalId. */
    suspend fun sendSignal(
        title: String,
        message: String,
        type: SignalType,
        targetDeviceId: String,
        senderName: String? = null,
        // v1.23.77 (deep-audit plaintext-PIN exposure): per-send doc TTL.
        // Every existing caller keeps the 24 h default; only
        // sendSetPinSignal's legacy plaintext branch overrides it (15 min)
        // to bound how long a readable secret sits in the doc.
        ttlMs: Long = Constants.SIGNAL_TTL_MS,
        // Audit round (high, senderui#14): optional CLIENT-SUPPLIED id for
        // cold-wake re-sends — every push of one logical command then
        // carries the SAME id, the kid's per-signalId dedupe collapses the
        // deliveries (the old shape minted a FRESH id per push: a frozen
        // kid woke to THREE different-id commands and executed the
        // one-shot up to three times). Null (every other caller) keeps
        // the generated id.
        clientSignalId: String? = null,
    ): Result<String> = runCatching {
        val uid = auth.currentUser?.uid
            ?: error("Cannot send signal: not signed in")
        // v1.23.46 (full-project audit F-02): a kid-role session must NEVER
        // originate owner commands — the registerDevice gate (v1.21.4's
        // audit F2) now guards the send path too. The Firestore rules
        // already reject kid-role signal CREATES; this is the app-side twin
        // (defense in depth for a tampered/rebuilt app holding a kid
        // session). v1.23.82: the guard now also protects the Worker's
        // /api/signal/put lane below (the Worker rejects kid sessions on
        // its own too — three layers).
        val kidRole = runCatching {
            auth.currentUser?.getIdToken(false)?.await()
                ?.claims?.get("role") == "kid"
        }.getOrDefault(false)
        if (kidRole) error("kid-role sessions cannot send owner commands")

        // v1.23.82 (the D1 round) — THE ONE-CALL LANE FIRST. The owner app
        // used to write the doc directly and then trigger /api/send (which
        // re-READ the doc + the devices doc from Firestore before pushing) —
        // on the 2026-11-20 quota-death day that whole chain 429'd while
        // both phones sat on perfect networks. /api/signal/put does the
        // whole send in ONE request with Firestore as the optional half:
        // D1 inbox insert + Firestore mirror + FCM HIGH-priority push with
        // the full payload, the push token read from the Worker's own D1
        // devices mirror. A 6 s call bound: the happy path lands in 1-2 s,
        // and a dead/slow Worker fails fast into the unchanged legacy path
        // below (a black-holed *.workers.dev fails in well under a second —
        // DNS/TLS — exactly like the old primary trigger's 3 s bound).
        val sender = senderName ?: auth.currentUser?.displayName ?: "owner"
        // Audit round (high, fbcore#5): ONE id for BOTH lanes. The id is
        // generated up front and sent with /api/signal/put (the Worker has
        // accepted a client signalId since v1.23.82). On the 6 s timeout
        // the Worker may STILL have committed the D1 row + the FCM push —
        // the legacy fallback below then writes the direct Firestore doc
        // with the SAME id, so the kid's per-signalId dedupe collapses the
        // two deliveries. The old code generated a FRESH id for the
        // fallback, the kid received two different-id commands, and every
        // one-shot command (alarm, screenshot, PIN) ran TWICE.
        // Audit round (high, senderui#14): a CALLER-supplied id (the
        // cold-wake loops) wins over the generated one — see the parameter.
        val signalId = clientSignalId
            ?: fs.collection(Constants.FS_COLLECTION_SIGNALS).document().id
        val putOutcome = runCatching {
            SignalBridgeClient.putSignal(
                app = SignalApp.get(),
                signalId = signalId,
                type = type.name.lowercase(),
                title = title.take(Constants.MAX_TITLE_LENGTH),
                message = message.take(Constants.MAX_MESSAGE_LENGTH),
                targetDeviceId = targetDeviceId,
                senderName = sender,
                ttlMs = ttlMs,
                callTimeoutMs = 6_000L,
            )
        }.getOrNull()
        if (putOutcome is SignalBridgeClient.PutSignalResult.Ok) {
            // The Worker echoes the id it actually used — normally OUR
            // client-supplied one; an older deployed Worker that ignored
            // it gets to keep its own (the direct doc then matches the
            // push, whichever id that is).
            val okId = putOutcome.signalId
            if (!putOutcome.mirrored) {
                // The Worker landed the D1 row but could NOT mirror the doc
                // to Firestore (a quota-dead day, an FS hiccup): write it
                // directly so the owner's result reads and every legacy net
                // (old kid listeners, the pair poll, the Vercel backup)
                // still see it. A failure here throws — the honest verdict
                // for a send that reached only the new phone generation.
                writeSignalDoc(
                    okId, uid,
                    title.take(Constants.MAX_TITLE_LENGTH),
                    message.take(Constants.MAX_MESSAGE_LENGTH),
                    type, targetDeviceId, sender, ttlMs,
                ).getOrThrow()
            }
            if (!putOutcome.pushed) {
                // FCM was not accepted (dead token, FCM hiccup) — the doc
                // is in, so fire the legacy push backends as the backup,
                // exactly the old chain.
                runCatching {
                    SignalApp.get().appScope.launch {
                        triggerPushBackend(Constants.DEFAULT_BACKEND_URL, okId)
                    }
                }.onFailure {
                    Log.w("FirestoreRepository", "Backup backend trigger not launched", it)
                }
                triggerPushBackend(Constants.PUSH_PRIMARY_URL, okId)
            }
            return@runCatching okId
        }
        // Refused / LinkFailed -> the unchanged legacy path (the exact
        // v1.23.81 flow: direct Firestore write + both push backends) —
        // but with the SAME signalId as the one-call attempt (see the
        // audit fbcore#5 note above): a timeout that raced a committed
        // Worker send now lands a duplicate-id doc the kid dedupes,
        // not a second live command.

        val writeRes = writeSignalDoc(
            signalId, uid,
            title.take(Constants.MAX_TITLE_LENGTH),
            message.take(Constants.MAX_MESSAGE_LENGTH),
            type, targetDeviceId, sender, ttlMs,
        )
        if (writeRes.isFailure) {
            throw writeRes.exceptionOrNull()
                ?: IllegalStateException("signal write failed")
        }

        // Trigger the push backends — FIXED since v1.10.5 (no user-editable
        // URL anywhere). v1.21.11 (connection audit): BOTH backends now fire
        // in PARALLEL. The old order — await the Worker trigger (5 s connect
        // + 5 s read), THEN launch the Vercel backup — meant a network that
        // blackholes the Worker endpoint (the mirror of the known BD-ISP
        // vercel.app blocking) burned up to ~10 s before the backup even
        // started, and a caller's 10 s budget (rtSetupOk's withTimeoutOrNull)
        // could cancel the whole send BEFORE the backup fired: the signal
        // doc was written, the kid woke and started — while the owner's UI
        // said "network problem, try again". Now the backup launches
        // immediately on the app scope and the primary is still awaited
        // (sent ⇒ push attempted) but with tightened 3 s timeouts, so the
        // send always returns comfortably inside every caller budget.
        runCatching {
            SignalApp.get().appScope.launch {
                triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)
            }
        }.onFailure {
            Log.w("FirestoreRepository", "Backup backend trigger not launched", it)
        }
        triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)
        signalId
    }

    /**
     * v1.23.82 (the D1 round): the shared direct-write step — the exact
     * v1.23.37+ bounded write (8 s deadline, channel kick on timeout),
     * extracted so the one-call lane's mirrored=false complement and the
     * legacy path write the IDENTICAL doc shape.
     */
    private suspend fun writeSignalDoc(
        signalId: String,
        uid: String,
        title: String,
        message: String,
        type: SignalType,
        targetDeviceId: String,
        senderName: String,
        ttlMs: Long,
    ): Result<Unit> {
        // v1.23.51 (SNR-4): createdAt is SERVER-STAMPED. The old
        // Timestamp.now() rode the OWNER's wall clock — an owner phone
        // >24 h behind made every signal look older than the 24 h TTL to
        // the kid (sentTime - createdAt > TTL) and the ENTIRE command
        // stream silently dropped as "expired". serverTimestamp() is
        // resolved by Firestore at commit, so both ends of every expiry
        // comparison (the FCM path's sentTime, the fallback listener's
        // SignalClock anchor, the Worker's 26 h TTL cron) are
        // infrastructure clocks. RealtimeSignaling has stamped its docs
        // this way since v1.19.3; reads never see the pending sentinel
        // because docs only exist once committed.
        val payload = mapOf(
            "signalId" to signalId,
            "title" to title,
            "message" to message,
            "type" to type.name.lowercase(),
            Constants.FS_FIELD_TARGET_DEVICE_ID to targetDeviceId,
            "senderUid" to uid,
            "senderName" to senderName,
            Constants.FS_FIELD_CREATED_AT to FieldValue.serverTimestamp(),
            Constants.FS_FIELD_STATUS to SignalStatus.sent.name.lowercase(),
            // v1.23.73 (audit FR-03): server-anchored clock, not the owner's
            // wall clock — createdAt is server-stamped, so a phone 24 h
            // behind wrote expiresAt ≈ createdAt - 24 h and the TTL cron
            // deleted LIVING commands (the SNR-4/R-6 skew class, on the
            // write side now). Falls back to the local clock before the
            // first FCM anchor, unchanged for healthy clocks. The ttlMs
            // override (v1.23.77) keeps the same Timestamp-of-Date shape.
            "expiresAt" to Timestamp(java.util.Date(com.signal.receiver.util.SignalClock.nowMs() + ttlMs)),
        )
        // v1.23.37 (signals-path stall train): the command write is now
        // deadline-bounded (8 s — see SIGNAL_RPC_BOUND_MS) and a TIMEOUT
        // kicks the Firestore channel before this send returns its honest
        // failure. WHY: on a silently-stalled gRPC channel the old unbounded
        // .set() never committed and never errored — the signal doc never
        // landed, the Cloud Function never fired, the kid slept on, and the
        // owner re-tapped into the SAME dead channel forever (the
        // "first screenshot works, the second never comes" field shape).
        // One bounded attempt fits every caller's 10 s budget; after the
        // kick the re-tap rides a fresh connection and commits in ~1 s.
        val writeRes = boundedSignalWrite {
            fs.collection(Constants.FS_COLLECTION_SIGNALS)
                .document(signalId)
                .set(payload)
                .await()
        }
        if (writeRes.isFailure) {
            if (isSignalRpcTimeout(writeRes)) {
                Log.w(
                    "FirestoreRepository",
                    "signal write timed out — kicking the Firestore channel " +
                        "(the next attempt rides a fresh connection)"
                )
                runCatching {
                    com.signal.receiver.realtime.RealtimeSignaling.kickChannel()
                }.onFailure {
                    Log.w("FirestoreRepository", "channel kick failed: ${it.message}")
                }
            }
        }
        return writeRes
    }

    // =========================================================================
    // v1.19.0 — ACCOUNT LINK (invisible remote account delivery)
    // =========================================================================

    /**
     * Owner side of the account link: write an `account_link` signal doc
     * carrying the credentials RSA-encrypted to the target device's public
     * key, then wake the target through the normal push backends. The target
     * phone consumes + DELETES the doc within seconds (or on its next
     * catch-up wake at worst).
     */
    suspend fun sendAccountLinkSignal(
        targetDeviceId: String,
        publicKeyB64: String,
        email: String,
        password: String,
    ): Result<String> = runCatching {
        val uid = auth.currentUser?.uid
            ?: error("Cannot link device: not signed in")
        // v1.23.46 (audit F-02): same kid-role rejection as [sendSignal].
        val kidRoleLink = runCatching {
            auth.currentUser?.getIdToken(false)?.await()
                ?.claims?.get("role") == "kid"
        }.getOrDefault(false)
        if (kidRoleLink) error("kid-role sessions cannot send owner commands")
        val signalId = fs.collection(Constants.FS_COLLECTION_SIGNALS).document().id
        val payload = mapOf(
            "signalId" to signalId,
            "title" to "Account link",
            "message" to "",
            "type" to "account_link",
            Constants.FS_FIELD_TARGET_DEVICE_ID to targetDeviceId,
            "senderUid" to uid,
            "senderName" to "owner",
            Constants.FS_FIELD_CREATED_AT to FieldValue.serverTimestamp(), // v1.23.51 (SNR-4): owner-clock-free, see sendSignal
            Constants.FS_FIELD_STATUS to SignalStatus.sent.name.lowercase(),
            // v1.23.73 (audit FR-03): see sendSignal — server-anchored clock.
            "expiresAt" to Timestamp(java.util.Date(com.signal.receiver.util.SignalClock.nowMs() + Constants.SIGNAL_TTL_MS)),
            // RSA-2048/OAEP ciphertext, base64 — ONLY the target phone's
            // private key can open this. Anyone watching the database (still
            // possible under the old open rules) sees ciphertext.
            "payload" to AccountLinker.encryptForDevice(publicKeyB64, email, password),
        )
        fs.collection(Constants.FS_COLLECTION_SIGNALS)
            .document(signalId)
            .set(payload)
            // v1.23.47 (audit F-13): bounded — the account-link write used to
            // be one of the unbounded six; the link flow's own 10 s send
            // window masked it, but a direct caller parked forever.
            .let { task ->
                withTimeout(SIGNAL_RPC_BOUND_MS) { task.await() }
            }
        // v1.21.11 (connection audit): same parallel-backend fix as
        // sendSignal — backup fires immediately, primary awaited with the
        // tightened 3 s timeouts (see sendSignal's comment).
        runCatching {
            SignalApp.get().appScope.launch {
                triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)
            }
        }.onFailure {
            Log.w("FirestoreRepository", "Backup backend trigger not launched", it)
        }
        triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)
        signalId
    }

    // v1.23.48 (audit F-13 leftover): getSignalPayload DELETED — it was
    // dead code (zero callers; every reader went through the bounded
    // getSignalPayloadAndSender long ago) and it carried the exact defect
    // F-13 named: an UNBOUNDED .get().await() that could park a caller
    // forever on a stalled Firestore channel. Dead + unbounded = delete,
    // not bound.

    /**
     * v1.22.3 (audit H3): the account_link DIRECT path fetches the payload
     * AND the doc's senderUid in one read — the sender's uid is the origin
     * proof AccountLinker verifies before applying any credentials.
     */
    suspend fun getSignalPayloadAndSender(signalId: String): Pair<String?, String?> =
        runCatching {
            // v1.23.47 (audit F-13): bounded read.
            val doc = withTimeout(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                    .get().await()
            }
            doc.getString("payload")?.takeIf { it.isNotBlank() } to doc.getString("senderUid")
        }.getOrNull() ?: (null to null)

    /**
     * v1.19.4 — owner-side LINK watcher probe. Reads a signal doc's
     * status + reason without touching it. Success(null) = the doc no
     * longer exists (the kid consumed + DELETED it = the link applied);
     * Failure = read error (caller retries next tick).
     */
    suspend fun peekSignal(signalId: String): Result<Pair<String, String?>?> = runCatching {
        // v1.23.47 (audit F-13): bounded. withTimeout (not OrNull) on
        // purpose: Success(null) MEANS "doc gone = the link applied" — a
        // timeout mapped onto null would tell the linker the credentials
        // were consumed when they were not. A timeout throws here and
        // lands as Failure, which the caller already treats as
        // "unreadable, retry next tick".
        val doc = withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .get().await()
        }
        if (!doc.exists()) null
        else (doc.getString("status") ?: "sent") to doc.getString("reason")
    }

    /** Delete a signal doc outright (consumed credential — never let it linger). */
    suspend fun deleteSignal(signalId: String): Result<Unit> = runCatching {
        // v1.23.48 (audit F-13 leftover): bounded — this delete is AWAITED
        // by AccountLinker's consume path; a stalled channel used to park
        // the linker's poll tick forever (the same stall-doctrine gap the
        // six bounded RPCs of v1.23.47 closed). A timeout lands as
        // Failure; the caller already re-tries a failed delete next tick.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .delete()
                .await()
        }
    }

    /** Wipe ONLY the payload field of a signal doc (failure-path cleanup). */
    suspend fun clearSignalPayload(signalId: String): Result<Unit> = runCatching {
        // v1.23.48 (audit F-13 leftover): bounded — every AccountLinker
        // failure-path caller awaits this wipe; a stalled channel must not
        // park the linker's poll tick (same doctrine as the six v1.23.47
        // bounds). A timeout lands as Failure; the credential doc keeps
        // its TTL + the next poll tick retries the wipe.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("payload", "")
                .await()
        }
    }

    /**
     * Fast feedback after a successful remote link: mark this device doc
     * linked (the next heartbeat re-writes the same flag anyway — this just
     * makes it visible to the owner's Manage-devices list immediately).
     */
    suspend fun markDeviceLinked(accountEmail: String): Result<Unit> =
        // v1.23.73 (audit FB-03): bounded — pairing's link write ran on the
        // account-link path with no deadline; a stalled channel parked it
        // forever. Offline persistence still queues the write locally, so a
        // timeout here only abandons the WAIT (the link can still land when
        // the channel heals) — the caller sees an honest failure instead of
        // a hang.
        boundedSignalWrite(20_000L) {
            val s = settingsStore.data.first()
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(s.deviceId)
                .set(
                    mapOf(
                        "accountLinked" to true,
                        // v1.23.32 (audit H-04): the FULL account email used to sit
                        // in the devices doc in plaintext — a Firestore console /
                        // leaked-dump reader saw the owner's identity on every
                        // linked phone. Nothing in the app ever reads this field
                        // back (it is a diagnostic hint only), so a MASKED form
                        // carries the same information with none of the PII.
                        "linkedEmail" to maskEmail(accountEmail),
                        "linkedAt" to Timestamp.now(),
                    ),
                    com.google.firebase.firestore.SetOptions.merge(),
                )
                .await()
        }

    /** v1.23.32 (audit H-04): "owner@gmail.com" -> "o•••@•••.com" — enough
     *  to tell WHICH account, not enough to BE the account. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "•"
        val local = email.substring(0, at)
        val domain = email.substring(at + 1)
        val localMasked = if (local.length <= 1) "•" else local.take(1) + "•••"
        val dot = domain.indexOf('.')
        val domainMasked = if (dot <= 0) "•••" else "•••" + domain.substring(dot)
        return "$localMasked@$domainMasked"
    }

    /**
     * POST {"signalId": …} to a push backend (the /api/send contract — the
     * Vercel function and the Cloudflare Worker are interchangeable).
     *
     * The result is ignored on purpose: the trigger is a SPEED shortcut, not
     * a hard dependency — the Firestore write plus the target's wake-time
     * catch-up deliver the signal even when every trigger fails. Failures
     * are logged for diagnosis only.
     */
    private suspend fun triggerPushBackend(backendUrl: String, signalId: String) {
        withContext(Dispatchers.IO) {
            // v1.23.48 (audit F-18): conn is hoisted so disconnect() runs on
            // EVERY path — the old body called it only after a successful
            // responseCode, so an exception (connect timeout, DNS failure,
            // a broken pipe mid-write) leaked the connection to the
            // platform pool.
            var conn: HttpURLConnection? = null
            runCatching {
                val url = URL(backendUrl)
                val c = url.openConnection() as HttpURLConnection
                conn = c
                // v1.21.11 (connection audit): 3 s / 3 s (was 5 s / 5 s).
                // This call is AWAITED by sendSignal, and every caller wraps
                // the send in a 10 s budget (rtSetupOk et al.) — on a network
                // that blackholes the endpoint, the old 5+5 s worst case ate
                // the WHOLE budget and the send reported failure although the
                // Firestore doc (the thing that actually wakes the phone via
                // the fallback listener / catch-up) was already written.
                c.connectTimeout = 3_000
                c.readTimeout = 3_000
                c.requestMethod = "POST"
                c.setRequestProperty("Content-Type", "application/json")
                c.doOutput = true
                // v1.18.0 (audit S6): authenticate the call with this phone's
                // Firebase ID token — the backends verify it server-side and
                // (once the grace window ends) reject anything without it.
                val idToken = runCatching {
                    auth.currentUser?.getIdToken(false)?.await()?.token
                }.getOrNull()
                if (!idToken.isNullOrBlank()) {
                    c.setRequestProperty("Authorization", "Bearer $idToken")
                }
                // v1.23.50 (snapshot audit SN-N1): the push trigger was the
                // ONLY Worker/Vercel call without the X-Firebase-AppCheck
                // header — PairingGate, MediaKeyStore and TurnCredentials all
                // attach it, and both /api/send twins verify it. Harmless
                // while ENFORCE_APP_CHECK stays off (observation mode allows
                // an absent header), but the documented rollout flip to '1'
                // would 403 EVERY push trigger from every phone: the
                // high-priority FCM wake dies silently for every command
                // (snapshot / alarm / live), and only the ~15-min catch-up
                // path would remain. Best-effort, exactly like the other
                // three call sites — a missing/failed token never blocks the
                // trigger itself.
                runCatching {
                    com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                        .getAppCheckToken(false).await().token
                }.getOrNull()?.let { c.setRequestProperty("X-Firebase-AppCheck", it) }
                val json = JSONObject().apply { put("signalId", signalId) }
                c.outputStream.use { os ->
                    os.write(json.toString().toByteArray())
                }
                val code = c.responseCode
                Log.d("FirestoreRepository", "Push backend trigger ($backendUrl) response: $code")
            }.onFailure {
                Log.e("FirestoreRepository", "Push backend trigger failed ($backendUrl)", it)
            }
            // v1.23.48 (audit F-18): disconnect on every exit path — see the
            // hoisted [conn] above. Best-effort (disconnect itself can throw
            // on an already-broken socket; that must not mask anything).
            runCatching { conn?.disconnect() }
        }
    }

    /** Mark a received signal as delivered (called by SignalHandler). */
    suspend fun markSignalStopped(signalId: String) = runCatching {
        // No isOnline guard on purpose: Firestore offline persistence queues
        // the write locally and syncs it as soon as the network returns —
        // dropping the write when offline silently lost status updates.
        // v1.23.73 (audit FR-01): bounded like its markSignalFailed sibling
        // (v1.23.57 F-3) — a stall parked the dispatch coroutine and piled
        // re-dispatches onto the catch-up gate. The timeout abandons the
        // WAIT only; the locally-queued write still syncs when the channel
        // heals.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    Constants.FS_FIELD_STATUS, SignalStatus.stopped.name.lowercase(),
                    "stoppedAt", Timestamp.now(),
                )
                .await()
        }
    }.onFailure { t ->
        // v1.23.77 (deep-audit R-4 regression, same class as
        // boundedSignalWrite's): runCatching swallows EVERY Throwable —
        // including the CancellationException an externally-cancelled
        // dispatch delivers mid-write, which left the cancelled coroutine
        // running its tail (the R-4 rule updateSignalPhotoBounded enforces
        // a few hundred lines down). Rethrow it — but NOT withTimeout's
        // own TimeoutCancellationException: that one IS the v1.23.73
        // FR-01 deadline, and its intended shape stays Result.failure.
        if (t is kotlinx.coroutines.CancellationException &&
            t !is kotlinx.coroutines.TimeoutCancellationException
        ) throw t
    }

    /**
     * Mark a received signal as FAILED with a machine-readable reason.
     * Called when the device cannot execute the command (e.g. a runtime
     * permission was revoked) so the sender sees a failure instead of
     * waiting forever for a result that will never come.
     */
    suspend fun markSignalFailed(signalId: String, reason: String) = runCatching {
        // See markSignalStopped: let Firestore queue + sync when offline.
        // v1.23.57 (full audit F-3): bounded — this write runs inside
        // SignalHandler's crash guard; a stall used to park the dispatch
        // coroutine forever, so confirmProcessed never ran and queued
        // re-dispatches piled onto the catch-up gate.
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    Constants.FS_FIELD_STATUS, SignalStatus.failed.name.lowercase(),
                    "failReason", reason,
                )
                .await()
        }
    }

    /**
     * v1.23.59 (RT-D) — the honest failure over the bridge: a capture
     * that genuinely failed must still tell the owner even when the
     * channel is dead, or the owner's status watcher burns its whole
     * wait ceiling on a phone that already gave up (the same reasoning
     * as the realtime setStatusResilient, applied to signals).
     */
    suspend fun markSignalFailedViaBridge(signalId: String, reason: String): Result<Unit> =
        SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf(
                "status" to SignalStatus.failed.name.lowercase(),
                "failReason" to reason.take(63),
            ),
        )

    /**
     * v1.10.8: owner-side live-stream failure feedback. When a live signal
     * turns "failed" on the target phone, the owner's LIVE card needs the
     * human-readable cause (e.g. camera_permission_missing) so the screen
     * can say WHAT to fix instead of waiting for frames that never come.
     */
    suspend fun readFailReason(signalId: String): String? = runCatching {
        // v1.23.57 (full audit F-3): bounded — null on stall, the LIVE card
        // keeps its existing text exactly as it does offline.
        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .get().await().getString("failReason")
        }
    }.getOrNull()

    /**
     * v1.11.0: kid-side cancel check. The owner can STOP a LIVE command
     * while it is still stuck undelivered on a frozen phone (they tap live,
     * nothing comes up, they tap stop) — the owner then marks the signal
     * doc status=stopped BEFORE the push finally lands, and the kid must
     * NOT start a stream the owner already gave up on. One tiny doc read
     * before dispatching a live stream (see SignalHandler).
     */
    suspend fun readSignalStatus(
        signalId: String,
        // v1.25.02 (the "phone jege nai" round): the DISPATCH-PATH
        // cancel-guards (SignalHandler's live_/file_/alarm branches) now
        // pass a SHORTER budget — a high-priority FCM push unfreezes this
        // ROM's cached process for only ~10 s, and a guard read that eats
        // its full 8 s stall bound on the BD-NAT channel leaves no window
        // for the command itself: the dispatch died mid-guard, the
        // terminal never landed, and the row sat 'pushed' forever (the
        // 2026-11-28 D1 evidence: 35/35 screenshots — no guard —
        // delivered in 7-26 s, while guard-carrying types stuck). The
        // default stays 8 s for non-dispatch callers.
        budgetMs: Long = 8_000L,
    ): SignalStatus? = runCatching {
        // v1.23.43 (all-situations realtime audit, R-STALL): bounded. The
        // seven SignalHandler cancel-guards call this before every
        // live_/file_/alarm command, and on a silently-stalled gRPC channel
        // (the CLK-LX2 cloud-stall class the v1.23.36/37 trains bounded on
        // the realtime path) an unbounded get() parked the dispatch
        // coroutine FOREVER: the command never ran, the doc never turned
        // terminal, and the dedupe ring had already durably consumed the
        // signalId — catch-up re-read it for 30 minutes only to be
        // dedupe-ignored. Timeout = null = "not cancelled" — the command
        // proceeds (the owner can still stop it; the guard re-checks on the
        // next attempt). Reads are side-effect-free, so abandoning a stale
        // one costs nothing.
        withTimeoutOrNull(budgetMs) {
            val raw = fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .get().await().getString(Constants.FS_FIELD_STATUS)
            raw?.let { runCatching { SignalStatus.valueOf(it.lowercase()) }.getOrNull() }
        }
    }.getOrNull()

    fun observeSignalStatus(signalId: String): kotlinx.coroutines.flow.Flow<SignalStatus> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton.
        observeDoc(signalDocRef(signalId)) { snapshot ->
            val statusStr = snapshot.getString(Constants.FS_FIELD_STATUS) ?: SignalStatus.sent.name
            try {
                SignalStatus.valueOf(statusStr.lowercase())
            } catch (e: Exception) {
                SignalStatus.sent
            }
        }

    /**
     * v1.6.1: like [observeSignalStatus], but also carries the machine-
     * readable failReason written by markSignalFailed (non-null only once the
     * status is "failed"). ONE snapshot listener feeds both values, so the
     * status and its reason can never arrive out of sync — the owner's UI can
     * now show the REAL cause of a failure (screen off / rate limit / upload
     * timeout / accessibility off) instead of one generic guess.
     */
    fun observeSignalStatusWithReason(signalId: String): kotlinx.coroutines.flow.Flow<Pair<SignalStatus, String?>> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton; ONE snapshot
        // still feeds both values, so status and reason stay in sync.
        observeDoc(signalDocRef(signalId)) { snapshot ->
            val statusStr = snapshot.getString(Constants.FS_FIELD_STATUS) ?: SignalStatus.sent.name
            val status = try {
                SignalStatus.valueOf(statusStr.lowercase())
            } catch (e: Exception) {
                SignalStatus.sent
            }
            val reason = if (status == SignalStatus.failed) {
                snapshot.getString("failReason")
            } else null
            status to reason
        }

    suspend fun updateSignalAudio(signalId: String, audioBase64: String): Result<Unit> {
        // No isOnline guard: with Firestore offline persistence the write is
        // queued on disk and auto-synced the moment the network returns — this
        // is exactly the "record now, send when online" behavior we want.
        //
        // PRIVACY: the audio is ENCRYPTED before it ever touches the cloud
        // (see PayloadCrypto) — a hacked database reveals only ciphertext,
        // and the owner's app deletes the field right after receiving it.
        // v1.23.46 (audit F-01): bounded wait for a real key first — closes
        // the enc1 weak-write window without losing the capture.
        // Round 2 fix (fbcore#2): the write itself is bounded at the SOURCE
        // now (the updateSignalPhotoBounded doctrine) — every caller wraps
        // it in 60 s today, but this was the LAST unbounded kid-side media
        // .await() on a path whose ViaBridge twin exists; a future caller
        // that forgets the wrap would reintroduce the F-13 stall disease.
        // 60 s matches every existing caller's outer ceiling; caller
        // cancellation is rethrown (the R-4 rule).
        val payload = try {
            PayloadCrypto.awaitRealKey()
            PayloadCrypto.encryptToPayload(Base64.decode(audioBase64, Base64.DEFAULT))
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return boundedSignalWrite(60_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("audioBase64", payload, "status", "delivered")
                .await()
        }
    }

    /**
     * v1.23.59 (RT-D) — the audio result over the bridge (same encrypted
     * payload + delivered status). Used by the in-service upload and the
     * pending-audio retry queue as the fallback lane before
     * queueForRetry — a dead channel used to park an honest recording in
     * the retry queue while the owner waited.
     */
    suspend fun updateSignalAudioViaBridge(signalId: String, rawBase64: String): Result<Unit> {
        PayloadCrypto.awaitRealKey()
        val payload = PayloadCrypto.encryptToPayload(Base64.decode(rawBase64, Base64.DEFAULT))
        // v1.23.61 (DA-3): the raised whole-call ceiling — a ~900 KB audio
        // envelope on a slow-but-alive uplink legitimately takes tens of
        // seconds; the transport's write-gap bound still catches the
        // black-holed NAT class.
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("audioBase64" to payload, "status" to "delivered"),
            callTimeoutMs = SignalBridgeClient.AUDIO_CALL_TIMEOUT_MS,
        )
    }

    fun observeSignalAudio(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton.
        // v1.23.77 (deep-audit, SNR-1's sibling fix): value-dedup — the kid's
        // markSignalDelivered/status writes re-run this transform and
        // re-emitted the SAME audioBase64 the collector already decoded,
        // and every supervised re-attach re-delivered (and re-decoded) the
        // same ~900 KB payload. Mirrors observeSignalImages'
        // distinctUntilChanged (v1.23.51 SNR-1) exactly.
        observeDoc(signalDocRef(signalId)) { it.getString("audioBase64") }
            .distinctUntilChanged()

    // v1.23.76 (audit FR-12 sweep): updateSignalImages / updateSignalPhoto /
    // updateSignalScreenshot DELETED — zero callers since the
    // Bounded/ViaBridge twins shipped (Camera/Screenshot services ride
    // those), and all three were bare unbounded .await()s: dead +
    // unbounded = delete (the v1.23.48 getSignalPayload doctrine — a
    // future caller would silently reintroduce the exact FR-01/FR-12
    // disease these rounds have been eradicating).

    /**
     * v1.23.65 (captures-faster round 2) — THE BOUNDED PHOTO WRITE, the
     * DA-1 discipline [updateSignalScreenshotBounded] has had since
     * v1.23.61, brought to the photo lane. WHY: CameraService's old
     * `withTimeoutOrNull(45 s) { updateSignalPhoto(...) }` could not
     * TELL a timeout from a fast Firestore error — so a black-holed
     * gRPC channel (the 2026-11-16 field state: 90 stalls, 622 bridge
     * rescues) stalled BOTH 45 s attempts per lens to the full budget,
     * stamped NO stall, kicked NOTHING, and only the final bridge
     * rescued the photo ~91 s late per lens. The bounded variant wraps
     * ONLY the network write (encryption happens first, off the
     * deadline), converts the deadline to a
     * java.util.concurrent.TimeoutException failure (the class
     * RealtimeSignaling.isRpcTimeout discriminates on so the caller can
     * stamp + kick + fast-lane), keeps fast Firestore errors their own
     * class, and rethrows caller cancellation (the v1.23.57 R-4 rule).
     */
    suspend fun updateSignalPhotoBounded(
        signalId: String,
        field: String,
        photoBase64: String,
        budgetMs: Long,
    ): Result<Unit> {
        val payload = try {
            // Same guard as the unbounded variant — but INSIDE the
            // failure trap, so a bad field stays a Result.failure
            // (the old shape) instead of an escaping exception.
            require(field == "frontImageBase64" || field == "backImageBase64") {
                "updateSignalPhotoBounded: unexpected field '$field'"
            }
            PayloadCrypto.awaitRealKey()
            PayloadCrypto.encryptToPayload(Base64.decode(photoBase64, Base64.DEFAULT))
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return try {
            withTimeoutOrNull(budgetMs) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                    .update(
                        field,
                        payload,
                        "status", "delivered",
                    )
                    .await()
            }?.let { Result.success(Unit) }
                ?: Result.failure(
                    java.util.concurrent.TimeoutException(
                        "photo write timed out (Firestore channel stalled?)"
                    )
                )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * v1.23.59 (RT-D) — ONE photo over the bridge (same encrypted payload
     * + delivered status as the direct write). CameraService's
     * per-lens retry ladder gains this as the final attempt when both
     * direct writes rode a dead channel.
     */
    suspend fun updateSignalPhotoViaBridge(
        signalId: String,
        field: String,
        rawBase64: String,
        // v1.23.74: the caller now owns the per-attempt transport budget
        // (PhotoUploadPlanner's raised 60 s attempt-1 / 45 s attempt-2
        // ceilings — the 2026-11-19 field fix for slow-but-alive uplinks).
        callTimeoutMs: Long = SignalBridgeClient.PHOTO_CALL_TIMEOUT_MS,
    ): Result<Unit> {
        require(field == "frontImageBase64" || field == "backImageBase64") {
            "updateSignalPhotoViaBridge: unexpected field '$field'"
        }
        PayloadCrypto.awaitRealKey()
        val payload = PayloadCrypto.encryptToPayload(Base64.decode(rawBase64, Base64.DEFAULT))
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf(field to payload, "status" to "delivered"),
            callTimeoutMs,
        )
    }

    /**
     * v1.23.83 (the full-resolution photo round) — THE HD REF WRITE. The
     * full-resolution copy rides the Worker's R2 media lane under the key
     * the kid built ([PhotoUploadPlanner.hdPhotoKey]); this writes the
     * ~60-char KEY STRING onto the command doc so the owner's HD watcher
     * can find it. Plain string (the key is did-namespaced metadata, not
     * secret media — the payload itself sits in R2 as an enc3 envelope).
     * Bounded like [updateSignalPhotoBounded] (the DA-1 discipline: the
     * deadline converts to a TimeoutException the caller can classify).
     */
    suspend fun updateSignalImageRefBounded(
        signalId: String,
        field: String,
        key: String,
        budgetMs: Long = 20_000L,
    ): Result<Unit> {
        return try {
            require(field == "frontImageRef" || field == "backImageRef") {
                "updateSignalImageRefBounded: unexpected field '$field'"
            }
            withTimeoutOrNull(budgetMs) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                    .update(field, key)
                    .await()
            }?.let { Result.success(Unit) }
                ?: Result.failure(
                    java.util.concurrent.TimeoutException(
                        "image-ref write timed out (Firestore channel stalled?)"
                    )
                )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * v1.23.83 — one HD ref over the bridge (the ref-write twin of
     * [updateSignalPhotoViaBridge]): a bridge-resident kid must not lose
     * its HD copy's pointer just because the direct channel is dead. The
     * worker's SIG_BRIDGE_STR accepts the ref fields at < 220 chars.
     */
    suspend fun updateSignalImageRefViaBridge(
        signalId: String,
        field: String,
        key: String,
    ): Result<Unit> {
        require(field == "frontImageRef" || field == "backImageRef") {
            "updateSignalImageRefViaBridge: unexpected field '$field'"
        }
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId, mapOf(field to key),
            SignalBridgeClient.PHOTO_CALL_TIMEOUT_MS,
        )
    }

    /**
     * v1.23.83 — the OWNER's HD watcher feed: emits the kid's HD ref keys
     * as they land on the doc. Same [observeDoc] skeleton + value-dedup
     * discipline as [observeSignalImages]; only emits once a ref actually
     * exists (the previews' observer stays untouched — old apps and the
     * preview path never see this flow).
     */
    fun observeSignalImageRefs(signalId: String): kotlinx.coroutines.flow.Flow<Map<String, String?>> =
        observeDoc(signalDocRef(signalId)) { snapshot ->
            val frontRef = snapshot.getString("frontImageRef")
            val backRef = snapshot.getString("backImageRef")
            if (frontRef != null || backRef != null) {
                mapOf("frontRef" to frontRef, "backRef" to backRef)
            } else null
        }.distinctUntilChanged()

    fun observeSignalImages(signalId: String): kotlinx.coroutines.flow.Flow<Map<String, String?>> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton; keeps the
        // old conditional emit (only when a photo actually landed).
        // v1.23.51 (SNR-1): value-dedup — every doc change re-runs this
        // transform, so the kid's photoSetComplete marker write re-emitted
        // the SAME map(front, back) the photos listener had already
        // delivered (plus one re-emission per supervised re-attach on a
        // flaky network). The map comparison is cheap and the duplicate
        // emissions were pure churn: a 440 KB-payload decode dispatch on
        // the collector for a photo it already owns.
        observeDoc(signalDocRef(signalId)) { snapshot ->
            val front = snapshot.getString("frontImageBase64")
            val back = snapshot.getString("backImageBase64")
            if (front != null || back != null) {
                mapOf("front" to front, "back" to back)
            } else null
        }.distinctUntilChanged()

    /**
     * v1.19.7: per-lens photo-set outcome written by the kid once BOTH
     * photo uploads have been attempted (see CameraService).
     * [complete] = the set is final; the error fields carry the kid's
     * honest reason for a missing photo ("front_capture_failed" /
     * "front_upload_failed" / the back variants).
     */
    data class PhotoCompletion(
        val complete: Boolean,
        val frontError: String?,
        val backError: String?,
    )

    /** v1.19.7: kid-side final marker for a snapshot's photo set. The
     *  owner's app stops waiting for further photos and wipes the cloud
     *  copy as soon as it sees this. */
    suspend fun markPhotoSetComplete(
        signalId: String,
        frontError: String?,
        backError: String?,
    ): Result<Unit> {
        val updates = mutableMapOf<String, Any>("photoSetComplete" to true)
        frontError?.let { updates["frontPhotoError"] = it }
        backError?.let { updates["backPhotoError"] = it }
        // Round 2 fix (fbcore#3): bounded at the SOURCE (the F-3/FR-12
        // doctrine) — this is the photo marker the ViaBridge twin below
        // exists for, yet the direct write stayed a bare .await(); the
        // CameraService caller wraps it in 8 s today, but the bound lives
        // with the write now, exactly like every sibling report write.
        return boundedSignalWrite(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(updates)
                .await()
        }
    }

    /**
     * v1.23.59 (RT-D) — the photo-set completion marker over the bridge:
     * without it a bridge-rescued photo set would leave the owner's app
     * waiting for the marker that never comes over the dead channel.
     */
    suspend fun markPhotoSetCompleteViaBridge(
        signalId: String,
        frontError: String?,
        backError: String?,
    ): Result<Unit> {
        val fields = mutableMapOf<String, Any?>("photoSetComplete" to true)
        frontError?.let { fields["frontPhotoError"] = it }
        backError?.let { fields["backPhotoError"] = it }
        return SignalBridgeClient.writeSignal(SignalApp.get(), signalId, fields)
    }

    /** v1.19.7: owner-side watcher for the kid's photo-set completion
     *  marker. Emits only when the doc carries photo-set state (marker or
     *  a per-lens error), so a quiet doc costs nothing. */
    fun observePhotoCompletion(signalId: String): kotlinx.coroutines.flow.Flow<PhotoCompletion?> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton; keeps the
        // old conditional emit (marker or a per-lens error) — a quiet doc
        // costs nothing.
        observeDoc(signalDocRef(signalId)) { snapshot ->
            val complete = snapshot.getBoolean("photoSetComplete") == true
            val frontError = snapshot.getString("frontPhotoError")
            val backError = snapshot.getString("backPhotoError")
            if (complete || frontError != null || backError != null) {
                PhotoCompletion(complete, frontError, backError)
            } else null
        }

    // v1.23.76: updateSignalScreenshot (the unbounded screen-frame write
    // this comment block used to head) deleted with its two siblings above
    // — zero callers; the Bounded twin is the only write path since v1.23.61.

    /**
     * v1.23.61 (audit round-07, DA-1) — THE BOUNDED SCREENSHOT WRITE with
     * a DETERMINISTIC timeout discriminator.
     *
     * THE BUG: ScreenshotService wrapped THIS repo's runCatching-fun in
     * withTimeoutOrNull and keyed its channel-kick gate on `res == null`
     * — but runCatching catches the TimeoutCancellationException INSIDE
     * the block, so the deadline surfaced as Result.failure (never null)
     * and the kick gate was DEAD CODE: every timed-out first attempt
     * rode the same black-holed channel again, the honest "timed out —
     * kicking" log never fired, and only the 12 s bridge lane (RT-D)
     * rescued the picture.
     *
     * THE CURE — the RealtimeSignaling.runBounded discipline applied at
     * the repository: the timeout wraps ONLY the network write (the
     * encryption happens first, off the deadline), a timeout becomes a
     * java.util.concurrent.TimeoutException failure (the exact class
     * RealtimeSignaling.isRpcTimeout discriminates on), a fast Firestore
     * error keeps its own class, and caller cancellation is RETHROWN
     * (the v1.23.57 R-4 rule — a cancelled caller must not keep running
     * its ladder on a dead coroutine).
     */
    suspend fun updateSignalScreenshotBounded(
        signalId: String,
        screenshotBase64: String,
        budgetMs: Long,
    ): Result<Unit> {
        val payload = try {
            PayloadCrypto.awaitRealKey()
            PayloadCrypto.encryptToPayload(Base64.decode(screenshotBase64, Base64.DEFAULT))
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return try {
            withTimeoutOrNull(budgetMs) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                    .update(
                        "screenshotBase64",
                        payload,
                        "status", "delivered",
                    )
                    .await()
            }?.let { Result.success(Unit) }
                ?: Result.failure(
                    java.util.concurrent.TimeoutException(
                        "screenshot write timed out (Firestore channel stalled?)"
                    )
                )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * v1.23.59 (RT-D) — THE SCREENSHOT BRIDGE WRITE: the same encrypted
     * payload + delivered status, carried over the Worker's
     * /api/sig-bridge/write when the direct write rides a dead gRPC
     * channel. The 2026-11-13 field report: capture completes in 1-3 s,
     * then 25 s stall -> kick -> 10 s stall -> screenshot_upload_timeout
     * — the JPEG died in the kid's memory while the owner's card showed
     * failure. v1.23.67: the bridge bound rose to 30 s (see
     * SCREENSHOT_CALL_TIMEOUT_MS) — the owner's nudge ladder keeps
     * reading the doc well past its 45 s ceiling, so the slower
     * last-resort lane still delivers.
     */
    suspend fun updateSignalScreenshotViaBridge(
        signalId: String,
        rawBase64: String,
        // v1.23.79 (the screenshot field round): the caller now owns the
        // per-attempt transport budget, exactly like the photo variant
        // (updateSignalPhotoViaBridge has taken one since v1.23.74). The
        // ScreenshotService ladder's new attempt-1/attempt-2 ceilings
        // (PhotoUploadPlanner's 60 s / 45 s class — the same ~440 KB
        // envelope size) pass their own values; the default keeps the
        // legacy single-shot call sites (and the pinned
        // ScreenshotBridgeBudgetTest) unchanged.
        callTimeoutMs: Long = SignalBridgeClient.SCREENSHOT_CALL_TIMEOUT_MS,
    ): Result<Unit> {
        PayloadCrypto.awaitRealKey()
        val payload = PayloadCrypto.encryptToPayload(Base64.decode(rawBase64, Base64.DEFAULT))
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("screenshotBase64" to payload, "status" to "delivered"),
            callTimeoutMs,
        )
    }

    /** Sender-side live listener for a screenshot result. */
    fun observeSignalScreenshot(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.22.5 (audit dedup): shared [observeDoc] skeleton.
        // v1.23.77 (deep-audit, SNR-1's sibling fix): value-dedup — status/
        // delivered marker writes re-emitted the SAME screenshotBase64 the
        // collector already decoded, and every supervised re-attach
        // re-delivered (and re-decoded) the same 440 KB+ payload. Mirrors
        // observeSignalImages' distinctUntilChanged (v1.23.51 SNR-1).
        observeDoc(signalDocRef(signalId)) { it.getString("screenshotBase64") }
            .distinctUntilChanged()

    suspend fun markSignalDelivered(signalId: String) = runCatching {
        // No isOnline guard — Firestore queues offline and syncs later.
        //
        // v1.23.44 (trio audit SS-1): READ-FIRST. This used to be a blind
        // update() — a failed capture's markSignalFailed could land while an
        // in-flight markSignalDelivered (backoff ladder tail, up to ~20 s)
        // was still winding down; the delivered write then landed LAST and
        // flipped the doc back to "delivered", leaving the owner waiting
        // forever for photos/screenshot/audio that had already failed
        // honestly (the requestCapture-class commands share this writer).
        //
        // v1.23.76 (audit FR-12 follow-through): the gate is a TRANSACTION
        // now. SS-1 turned the blind write into read-then-write, but the
        // pair is not atomic — on a slow-but-alive channel the two bounded
        // legs stretch the window to many seconds, and a markSignalFailed
        // committing between them still resurrected the command. The
        // transaction applies the SAME terminal gate server-side against
        // the write itself, so the window is gone by construction. The
        // 8 s ceiling and the RT-E bridge tail are unchanged: a
        // transaction that times out, exhausts its retries or meets a dead
        // channel falls to the Worker, which re-runs the terminal gate on
        // ITS OWN read (the exact rule this function enforces directly).
        val docRef = fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
        val terminal = setOf(
            SignalStatus.failed.name.lowercase(),
            SignalStatus.stopped.name.lowercase(),
            SignalStatus.expired.name.lowercase(),
            SignalStatus.delivered.name.lowercase(),
        )
        var skippedAs: String? = null
        var wrote = false
        runCatching {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                // The lambda returns a NON-NULL String both ways — the
                // terminal status on a skip, "" on a write — so the only
                // null that can leave withTimeoutOrNull is ITS OWN timeout
                // (which must fall through to the bridge below, never read
                // as success).
                fs.runTransaction { txn ->
                    val st = txn.get(docRef).getString(Constants.FS_FIELD_STATUS)?.lowercase()
                    if (st != null && st in terminal) {
                        // Skip — the command already ended (or is acked).
                        // Losing an ack marker is cheap; resurrecting a
                        // failed command is not (the SS-1 rule).
                        st
                    } else {
                        txn.update(
                            docRef,
                            Constants.FS_FIELD_STATUS, SignalStatus.delivered.name.lowercase(),
                            "deliveredAt", Timestamp.now(),
                        )
                        ""
                    }
                }.await()
            }
        }.onSuccess { res ->
            when {
                res == null -> Unit // timeout — the bridge below owns it
                res.isEmpty() -> wrote = true
                else -> skippedAs = res
            }
        }
        skippedAs?.let {
            Log.w(
                "FirestoreRepository",
                "markSignalDelivered skipped — doc already terminal ('$it')",
            )
            return@runCatching
        }
        if (wrote) return@runCatching
        Log.w(
            "FirestoreRepository",
            "markSignalDelivered direct txn stalled — trying the sig-bridge (RT-E)",
        )
        runCatching {
            SignalBridgeClient.writeSignal(
                SignalApp.get(), signalId,
                mapOf(
                    Constants.FS_FIELD_STATUS to SignalStatus.delivered.name.lowercase(),
                    "deliveredAt" to true,
                ),
            )
        }.onFailure {
            Log.w("FirestoreRepository", "delivered ack over the bridge failed: ${it.message}")
        }
    }

    // --- LIVE broadcast chunk plumbing -------------------------------
    // Chunks are stored as their OWN documents in the existing /signals
    // collection with ids "{streamSignalId}__c{seq}" — no new index needed
    // (single-field equality query).
    //
    // v1.19.9 HYBRID SHAPE (v1.22.9 rules audit: deploy-state corrected).
    // Production history: the v1.18.0 lock denied every chunk create, then
    // a chunk-aware generation was console-pasted around v1.21.5 (kid-aware-3)
    // which is what runs today; CI deploys still cannot ship rules (the
    // SERVICE_ACCOUNT lacks firebaserules permission — every dispatch with
    // deploy_rules=true dies on a 403). The hybrid shape below therefore
    // remains MANDATORY under every generation past and future: it carries
    // BOTH field sets, and each rules branch checks only its own set —
    // extra fields are always allowed by Firestore rules.
    //   (a) the signal-shape fields pass the owner-session create branch
    //       of ANY deployed generation (signalId == the chunk doc's own
    //       id, targetDeviceId is the "live:"-prefixed stream id — never
    //       a real device id, so chunk docs stay out of every device-
    //       targeted query: catch-up scan, History list, clear-previous
    //       sweeps);
    //   (b) the chunk-shape fields (liveStreamId / kind / data / did) pass
    //       the kid-session chunkForKid() branch of v1.21.0+ rules and the
    //       owner chunk branch of any future deploy.
    // SignalsListener.parse also ignores type "live_chunk" (unknown wire
    // type -> null), so even a direct doc scan can never dispatch a chunk
    // as a command.

    /** Receiver side: publish one live chunk (WAV audio or JPEG frame). */
    suspend fun writeLiveChunk(
        streamSignalId: String,
        seq: Int,
        kind: String,            // "audio" | "video" | "screen" | "file"
        dataBase64: String,
    ): Result<Unit> = runCatching {
        // Audit round (high, spine#3): bounded key wait BEFORE encrypting —
        // a fresh install whose /api/key has not answered yet used to
        // write this chunk as legacy enc1 (static APK key = obfuscation
        // only). Never emit a weak chunk while a real key may still land.
        PayloadCrypto.awaitRealKey()
        val chunkDocId = "${streamSignalId}__c$seq"
        // Encrypted like every other media payload; the owner's app deletes
        // each chunk doc as it consumes it.
        // v1.21.0: "did" stamps the WRITER's deviceId. Under the kid-aware
        // rules a paired kid session may create a chunk doc only when did
        // == its did claim AND the PARENT signal (fetched via get() by
        // liveStreamId) targets it — one kid can never inject chunks into
        // another owner's stream. The rules' delete branch also uses the
        // stamp so the kid can sweep its OWN leftovers at stream end.
        val myDid = settingsStore.data.first().deviceId
        fs.collection(Constants.FS_COLLECTION_SIGNALS)
            .document(chunkDocId)
            .set(
                mapOf(
                    // Signal-shape fields (pass the deployed v1.18.0 lock).
                    "signalId" to chunkDocId,
                    "targetDeviceId" to "live:${streamSignalId.take(120)}",
                    "type" to "live_chunk",
                    "status" to "chunk",
                    // Chunk-shape fields (pass the fixed v1.19.3+ rules and
                    // drive the owner's liveStreamId equality query).
                    LiveStream.LIVE_FIELD_STREAM_ID to streamSignalId,
                    "seq" to seq,
                    "kind" to kind,
                    "did" to myDid,
                    // v1.23.52 (realtime audit LV-14): every chunk doc now
                    // carries its own early-expiry timestamp. The kid's +5 min
                    // app-side sweep runs in app.appScope — after the 4 min
                    // warm-hold the process is usually already frozen, so a
                    // dead-owner stream's ~300 encrypted chunks sat in
                    // /signals for the full 26 h TTL. The worker's 30-min cron
                    // already honors `expiresAt < now` (its second cutoff
                    // clause), so leftovers are now bounded to ~35 min + the
                    // cron cadence even when the app-side sweep never runs.
                    // 35 min is far beyond any owner's slow-network
                    // consumption window (the honesty timer is 120 s).
                    "expiresAt" to java.util.Date(
                        System.currentTimeMillis() + 35 * 60_000L
                    ),
                    "data" to PayloadCrypto.encryptToPayload(
                        Base64.decode(dataBase64, Base64.DEFAULT)),
                    "createdAt" to Timestamp.now(),
                )
            )
            .await()
    }

    // v1.23.60 (RT-E): the sticky bridge lane. A stream whose direct
    // chunk write stalled once keeps riding the HTTPS bridge for the REST
    // of the stream — one dead-channel stall per stream (the first
    // chunk's direct attempt), not one per chunk. Without the stick, a
    // 2 s-cadence audio stream would burn ~20 s of EVERY chunk's budget
    // rediscovering the channel is dead. Entries are stream ids; the set
    // is capped (a long-lived process with >64 streams simply resets —
    // every stream then re-proves the direct path once, which is also
    // the recovery path after a channel comes back).
    private val liveBridgeLaneStreams = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * v1.23.60 (RT-E) — ONE live chunk, direct-then-bridge with a
     * per-stream sticky lane. The LIVE fallback streams (audio / video /
     * screen) and the file manager's chunked downloads all publish through
     * this: a black-holed gRPC channel used to burn the caller's whole
     * 45 s ceiling PER CHUNK (the LIVE card froze mid-stream; a file
     * download died halfway with file_upload_failed while the bytes sat
     * in the kid's memory). Direct first (bounded 20 s — the healthy path
     * pays nothing but the bound), then the Worker's
     * /api/live-bridge/write; once a stream proved the channel dead, its
     * later chunks skip straight to the bridge. The bridge's create-only
     * + did-match semantics make a retried chunk idempotent, and a direct
     * write that lands late (after its 20 s bound fired) merely rewrites
     * an equivalent envelope of the same plaintext with the same did.
     */
    suspend fun writeLiveChunkResilient(
        streamSignalId: String,
        seq: Int,
        kind: String,            // "audio" | "video" | "screen" | "file"
        dataBase64: String,
    ): Result<Unit> {
        if (liveBridgeLaneStreams.contains(streamSignalId)) {
            return writeLiveChunkViaBridge(streamSignalId, seq, kind, dataBase64)
        }
        val direct = withTimeoutOrNull(20_000L) {
            writeLiveChunk(streamSignalId, seq, kind, dataBase64)
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        Log.w(
            "FirestoreRepository",
            "live chunk $seq direct write stalled for $streamSignalId — " +
                "switching the stream to the HTTPS bridge (RT-E)",
        )
        if (liveBridgeLaneStreams.size >= 64) liveBridgeLaneStreams.clear()
        liveBridgeLaneStreams.add(streamSignalId)
        return writeLiveChunkViaBridge(streamSignalId, seq, kind, dataBase64)
    }

    /** The bridge half of the chunk ladder — one fresh HTTPS request
     *  carrying the ALREADY-ENCRYPTED envelope (the Worker relays
     *  ciphertext exactly like every other lane). */
    private suspend fun writeLiveChunkViaBridge(
        streamSignalId: String,
        seq: Int,
        kind: String,
        dataBase64: String,
    ): Result<Unit> {
        // Audit round (high, spine#3): same bounded key wait as the direct
        // lane — the bridge relays ciphertext exactly as received, so a
        // weak-key envelope here is just as weak.
        PayloadCrypto.awaitRealKey()
        val enc = PayloadCrypto.encryptToPayload(Base64.decode(dataBase64, Base64.DEFAULT))
        return SignalBridgeClient.writeLiveChunk(
            SignalApp.get(), streamSignalId, seq, kind, enc
        )
    }

    /** v1.23.61 (RT-F): one live-chunk doc read over the Worker's
     *  /api/read-bridge/get — the OWNER's out-of-band rescue for a
     *  starved chunk listener. Returns (kind, dataBase64-of-envelope) or
     *  null (missing / unreadable). The envelope stays encrypted end to
     *  end; the bridge relays ciphertext exactly like every lane. */
    suspend fun readLiveChunkOnceViaBridge(
        streamSignalId: String,
        seq: Int,
    ): Pair<String, String>? =
        ReadBridgeClient.getLiveChunk(SignalApp.get(), streamSignalId, seq)

    /** v1.23.61 (RT-F): dedup + ordering guard shared by the listener and
     *  the starved-poller below — a chunk the listener already delivered
     *  must never be re-fed by the poller (and vice versa), regardless of
     *  the lexicographic doc-id ordering quirk ("c10" < "c2"). The
     *  watermark lives behind the same lock as the set (a custom accessor
     *  cannot reach `field` from inside the synchronized lambda — the CI
     *  lesson of this train: the plain private var + a nextSeq accessor
     *  keeps the invariant honest without the language quirk). */
    private class LiveChunkGate {
        private val delivered = java.util.Collections.synchronizedSet(HashSet<Int>())
        private var maxSeq = -1

        /** The next seq the poller should ask the bridge for. */
        val nextSeq: Int
            get() = synchronized(delivered) { maxSeq + 1 }

        /** v1.23.77 (deep-audit middle-gap): the watermark alone can never
         *  re-request a PERMANENTLY lost MIDDLE chunk — a stream where seq
         *  N never landed (kid died mid-write) but N+1..M did admitted
         *  those later seqs, pushed maxSeq past the hole, and nextSeq
         *  (maxSeq + 1) skipped the hole forever: the starved-poller kept
         *  fetching only the tail, so the LIVE card froze with a hole no
         *  rescue path would fill. This returns the admitted-set's gaps
         *  below [max] (lowest first, at most 3 — the poller's per-cycle
         *  bridge budget) so the poller can re-fetch exactly the holes.
         *  Int (not Long) to match the gate's seq structures. */
        fun missingSeqs(max: Int): List<Int> = synchronized(delivered) {
            if (maxSeq < 0) return emptyList()
            val ceiling = minOf(max, maxSeq + 1)
            val out = ArrayList<Int>(3)
            var seq = 0
            while (seq < ceiling && out.size < 3) {
                if (seq !in delivered) out.add(seq)
                seq++
            }
            out
        }

        /** Feed-through ONLY unseen seqs; updates the watermark. */
        fun admit(seq: Int): Boolean = synchronized(delivered) {
            if (!delivered.add(seq)) return false
            if (seq > maxSeq) maxSeq = seq
            true
        }
    }

    /** Sender side: live chunk stream (audio or video) for one live signal. */
    fun observeLiveChunks(
        streamSignalId: String,
        onChunk: (seq: Int, kind: String, dataBase64: String) -> Unit,
        onError: (Throwable) -> Unit = {},
    ): kotlinx.coroutines.flow.Flow<Nothing?> = kotlinx.coroutines.flow.callbackFlow {
        // v1.23.61 (RT-F): the shared dedup gate + quiet watermark — declared
        // BEFORE the listener because both the listener and the
        // starved-poller below run on other threads the moment they are
        // registered/launched.
        val chunkGate = LiveChunkGate()
        val lastChunkAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val reg = fs.collection(Constants.FS_COLLECTION_SIGNALS)
            .whereEqualTo(LiveStream.LIVE_FIELD_STREAM_ID, streamSignalId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error)
                    return@addSnapshotListener
                }
                // v1.22.3 (audit perf): deliver only the docs that CHANGED —
                // the old `snapshot.documents` re-emitted EVERY chunk doc on
                // EVERY snapshot (O(n^2) delivery over a stream's lifetime;
                // the ViewModels had to dedup their way around it). Listener
                // (re)attachment still delivers all existing docs as ADDED,
                // which keeps reconnect behavior identical.
                snapshot?.documentChanges
                    ?.filter { it.type == com.google.firebase.firestore.DocumentChange.Type.ADDED }
                    ?.forEach { docChange ->
                        val doc = docChange.document
                        val seq = (doc.get("seq") as? Long)?.toInt() ?: return@forEach
                        val kind = doc.getString("kind") ?: return@forEach
                        val data = doc.getString("data") ?: return@forEach
                        // v1.23.61 (RT-F): through the shared gate — the
                        // starved-poller below must never double-deliver.
                        if (chunkGate.admit(seq)) {
                            lastChunkAt.set(System.currentTimeMillis())
                            onChunk(seq, kind, data)
                        }
                    }
            }

        // v1.23.61 (RT-F) — THE STARVED-CHUNK POLLER (the owner-side mirror
        // of the kid's writeLiveChunkResilient sticky lane). The listener
        // above is the fast path, but its watch stream rides the SAME
        // silently-stallable gRPC channel every bridge lane was built
        // around: when the OWNER's channel black-holes, the kid's chunks
        // (uploaded perfectly, possibly over the kid's OWN bridge) never
        // arrive and the LIVE card freezes mid-stream. This poller wakes
        // whenever the stream goes quiet for 3 s: it fetches the NEXT
        // expected seq through the Worker's read-bridge (plain HTTPS, no
        // channel state), feeds it through the SAME dedup gate, and goes
        // back to sleep. Ten consecutive misses (~30 s of nothing on
        // EITHER path) park it at a 15 s cadence until the listener
        // speaks again — the stream's own honesty timer owns the final
        // verdict. A healthy stream never polls (every listener delivery
        // resets the quiet window); a starved one keeps flowing at ~3 s
        // cadence.
        launch {
            var misses = 0
            while (!isClosedForSend) {
                delay(3_000L)
                if (isClosedForSend) break
                val now = System.currentTimeMillis()
                if (now - lastChunkAt.get() < 3_000L) {
                    misses = 0
                    continue
                }
                // v1.23.77 (deep-audit middle-gap): before chasing the
                // watermark's next seq, fill the HOLES — a permanently lost
                // MIDDLE chunk (N missing, N+1..M admitted) is invisible to
                // nextSeq (maxSeq + 1) and used to stay a hole in the LIVE
                // card forever, even on this rescue path. One bridge call
                // per missing seq (the same fetch shape as the nextSeq pull
                // below), bounded to the gate's first 3 gaps per cycle; a
                // permanently dead hole costs one 7 s miss per poll and the
                // stream's honesty timer keeps the final verdict. Delivery
                // stays seq-tagged, so a consumer holding N+1..M reorders
                // the late N exactly like the listener's lexicographic
                // ("c10" < "c2") arrival quirk already forces it to.
                for (hole in chunkGate.missingSeqs(chunkGate.nextSeq)) {
                    val refetch = runCatching {
                        withTimeoutOrNull(7_000L) {
                            readLiveChunkOnceViaBridge(streamSignalId, hole)
                        }
                    }.getOrNull()
                    if (refetch != null) {
                        misses = 0
                        lastChunkAt.set(System.currentTimeMillis())
                        if (chunkGate.admit(hole)) {
                            onChunk(hole, refetch.first, refetch.second)
                        }
                    }
                }
                val next = chunkGate.nextSeq
                val fetched = runCatching {
                    withTimeoutOrNull(7_000L) {
                        readLiveChunkOnceViaBridge(streamSignalId, next)
                    }
                }.getOrNull()
                if (fetched != null) {
                    misses = 0
                    lastChunkAt.set(System.currentTimeMillis())
                    if (chunkGate.admit(next)) {
                        onChunk(next, fetched.first, fetched.second)
                    }
                } else {
                    misses++
                    if (misses >= 10) {
                        // Park: nothing on either path for ~30 s. Drop to a
                        // 15 s poll cadence; a listener delivery
                        // (lastChunkAt moves) restores the 3 s cadence.
                        misses = 10
                        delay(15_000L)
                    }
                }
            }
        }
        awaitClose { reg.remove() }
    }

    /** Sender side: delete a chunk doc after it has been played / shown
     *  (keeps Firestore storage clean; best-effort, never fatal). */
    fun deleteLiveChunk(streamSignalId: String, seq: Int) {
        fs.collection(Constants.FS_COLLECTION_SIGNALS)
            .document("${streamSignalId}__c$seq")
            .delete()
            // v1.23.48 (audit F-18): the delete Task used to have NO
            // failure listener — a failed cleanup was a silently dropped,
            // unobserved Task (the SDK logs nothing). Log-only: the
            // end-of-stream sweep (deleteAllLiveChunks) still catches any
            // leftovers, so a single failed delete is cosmetic, not silent.
            .addOnFailureListener { e ->
                Log.w(
                    "FirestoreRepository",
                    "deleteLiveChunk $streamSignalId seq=$seq failed (sweep will catch it): ${e.message}"
                )
            }
    }

    /** End-of-stream cleanup: remove EVERY leftover chunk doc of this live
     *  stream (the ones the owner consumed are already deleted one-by-one;
     *  this sweeps the rest if the owner's app died mid-stream). Best-effort.
     *
     *  v1.22.23 (audit perf): TWO paths. With [chunkCount] (the WRITER knows
     *  how many chunks it published — doc ids "{signalId}__c{seq}", seq from
     *  0), plain deterministic document deletes need NO query and NO data
     *  download at all — the old plain `.get()` on the liveStreamId query
     *  downloaded every matched doc's FULL body, so deleting the chunks of a
     *  20 MB file upload meant DOWNLOADING those 20 MB again first (double
     *  the user's mobile data). A count that over-states (a chunk write that
     *  failed after the counter ticked) only deletes ids that never landed —
     *  a harmless no-op. Note: the Android Firestore SDK has no select()
     *  field mask (Web/Admin only — the first attempt at this fix died on CI
     *  with Unresolved 'select'), so the writer-count path is the only
     *  zero-download option. Without a count (owner-side leftover sweeps, or
     *  a stream that was replaced mid-flight and can no longer trust its
     *  counter), the query finds whatever actually exists — full bodies
     *  download, but this path only runs when the count is gone. Batches of
     *  400 keep WriteBatch under the 500-op ceiling. */
    suspend fun deleteAllLiveChunks(streamSignalId: String, chunkCount: Int? = null) {
        // Round 2 fix (fbcore#16): the stream ENDED — drop its sticky
        // bridge-lane entry so the next stream re-proves the direct path
        // once. Before, the id sat in liveBridgeLaneStreams until 64
        // entries piled up and the set cleared wholesale: a long-lived
        // process whose channel had died once kept EVERY later stream on
        // the HTTPS bridge forever, even after Firestore came back.
        // Healthy case pays nothing (direct write succeeds instantly);
        // dead-channel case pays one 20 s probe per stream — negligible
        // next to a multi-minute stream, and it is the recovery path.
        liveBridgeLaneStreams.remove(streamSignalId)
        runCatching {
            // Round 2 fix (fbcore#15): every RPC in this sweep is bounded now
            // (the F-13/FR-12 doctrine) — callers run it in teardown/finally
            // coroutines (FileService / LiveStreamService) with no outer
            // ceiling, so a stalled channel parked stream teardown forever;
            // a timeout aborts the best-effort sweep (logged below), the
            // next stream's sweep + the TTL cron collect the rest.
            if (chunkCount != null && chunkCount > 0) {
                var batch = fs.batch()
                var ops = 0
                for (i in 0 until chunkCount) {
                    batch.delete(
                        fs.collection(Constants.FS_COLLECTION_SIGNALS)
                            .document("${streamSignalId}__c$i")
                    )
                    if (++ops == 400) {
                        withTimeout(20_000L) { batch.commit().await() }
                        batch = fs.batch()
                        ops = 0
                    }
                }
                if (ops > 0) withTimeout(20_000L) { batch.commit().await() }
            } else {
                // v1.22.24 (audit Phase 2): under the kid-aware-6 rules a
                // KID session may LIST signals only when the query filters
                // targetDeviceId == its did OR did == its did. This sweep
                // filters liveStreamId, so on the kid flavor it must ALSO
                // carry the did filter for Firestore to prove it stays
                // inside the caller's OWN chunk docs (the deterministic
                // count path above never queries at all). Owner-side sweeps
                // keep the unfiltered query — the owner's isOwner() list
                // branch is unconditional. Both filters are equalities, so
                // the merged auto single-field indexes serve it (no
                // composite index needed).
                var q = fs.collection(Constants.FS_COLLECTION_SIGNALS)
                    .whereEqualTo(LiveStream.LIVE_FIELD_STREAM_ID, streamSignalId)
                if (AppMode.KID) {
                    val myDid = settingsStore.data.first().deviceId
                    if (myDid.isNotBlank()) {
                        q = q.whereEqualTo("did", myDid)
                    }
                }
                withTimeout(SIGNAL_RPC_BOUND_MS) { q.get().await() }
                    .documents
                    .forEach { doc ->
                        // Round 2 fix (fbcore#15): a stalled per-doc delete
                        // aborts the sweep instead of grinding one hang per
                        // leftover doc; a FAST delete error keeps the old
                        // swallow-and-continue shape.
                        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
                            runCatching { doc.reference.delete().await() }
                        } ?: return@runCatching
                    }
            }
        }.onFailure { Log.w("FirestoreRepository", "deleteAllLiveChunks failed: ${it.message}") }
    }

    /**
     * Audit round (high, liveaudio#11): kid-side ORPHAN-chunk sweep for
     * streams that died with the process. The only kid-side cleanup used to
     * be runStream's finally (scheduleEndOfStream -> deleteAllLiveChunks) —
     * a mid-stream process death (FGS kill, battery saver, OOM) runs NO
     * finally, and 225 orphan __c{seq} docs were measured in the field.
     * The Worker's TTL cron eventually collects them (createdAt tier,
     * ~26 h), but until then the docs — several carrying full base64
     * payloads — sit in /signals burning the free-plan storage quota.
     *
     * Runs at the START of every new stream (see LiveStreamService.runStream):
     * at that moment any live_chunk doc stamped with THIS device's did is a
     * leftover by definition (a new stream REPLACES the previous one, and
     * the new stream has written nothing yet). Equality-only query
     * (did + type) — the same auto-merged single-field indexes the
     * deleteAllLiveChunks query path relies on, no composite index needed;
     * the kid-aware rules pass because the did equality proves the caller
     * stays inside its own chunk docs. Bounded to [limit] docs so a
     * pathological pile cannot stall anything; the next stream's sweep (and
     * the 26 h cron) get the rest.
     */
    suspend fun sweepOrphanLiveChunks(
        myDid: String,
        excludeStreamId: String? = null,
        limit: Long = 200L,
    ) {
        if (myDid.isBlank()) return
        runCatching {
            // Round 2 fix (fbcore#15): bounded (the F-13 doctrine) — this
            // sweep runs at the START of every new stream
            // (LiveStreamService.runStream), so a stalled channel parked the
            // stream setup coroutine forever. Same shape as
            // deleteAllLiveChunks: a stalled RPC aborts the best-effort
            // sweep (logged below); the next stream's sweep + the 26 h cron
            // collect the rest.
            withTimeout(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS)
                    .whereEqualTo("did", myDid)
                    .whereEqualTo("type", "live_chunk")
                    .limit(limit)
                    .get()
                    .await()
            }
                .documents
                .forEach { doc ->
                    // Belt-and-suspenders: never touch the CURRENT stream's
                    // own chunks (nothing has been written yet, but a racing
                    // first chunk is theoretically in flight).
                    if (excludeStreamId != null &&
                        doc.id.startsWith("${excludeStreamId}__c")
                    ) return@forEach
                    withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
                        runCatching { doc.reference.delete().await() }
                    } ?: return@runCatching
                }
        }.onFailure { Log.w("FirestoreRepository", "sweepOrphanLiveChunks failed: ${it.message}") }
    }

    /** Owner-side privacy: delete every stored audio recording for this
     *  target BEFORE a new recording is requested, so only the LATEST audio
     *  ever exists in Firestore ("record → send → keep nothing" flow).
     *  Best-effort: a failure here never blocks the new recording. */
    suspend fun clearPreviousAudio(targetDeviceId: String, excludeSignalId: String? = null) {
        runCatching {
            // Equality-only query: Firestore merges the two single-field
            // indexes automatically — no composite index needed.
            // v1.23.50 (snapshot audit SN-N3): BOUNDED like
            // clearPreviousImages above — same stall class, same recovery.
            // v1.23.77 (deep-audit, PARTIAL by design): .limit(30) — the
            // sweep still downloads full payload docs (~900 KB audio
            // envelopes) just to delete them, but the download is now
            // bounded to the 30 most recent docs instead of every doc the
            // target ever accumulated. The REAL fix needs deterministic
            // doc-ids (owner-side tracking of sent signalIds → direct
            // doc deletes, no query, no payload download) — a larger
            // refactor deliberately NOT done in this round. The 26 h TTL
            // cron still cleans whatever the limit skips.
            val snapshot = withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_SIGNALS)
                    .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, targetDeviceId)
                    .whereEqualTo(Constants.FS_FIELD_TYPE, SignalType.record_audio.wire)
                    .limit(30)
                    .get()
                    .await()
            } ?: return@runCatching
            snapshot.documents
                .filter { it.contains("audioBase64") }
                .forEach { doc ->
                    // v1.23.32 (audit H-08): never delete the LIVE attempt's
                    // own doc — the sweep now runs AFTER the send, while the
                    // new doc is mid-flight.
                    if (doc.id == excludeSignalId) return@forEach
                    // v1.23.33 (audit M-06): never delete a doc the kid is
                    // STILL uploading either — the kid's follow-up update()
                    // would hit a missing doc and the rest of the recording
                    // was silently LOST. See [sweepableNow].
                    if (!sweepableNow(doc)) return@forEach
                    runCatching {
                        // Delete the whole doc — a finished audio signal has
                        // no further purpose and must not linger anywhere.
                        doc.reference.delete().await()
                    }
                }
        }.onFailure { Log.w("FirestoreRepository", "clearPreviousAudio failed: ${it.message}") }
    }

    /**
     * v1.23.33 (audit M-06): may this signal doc be swept by a
     * clearPrevious* privacy sweep RIGHT NOW? Payload and "status=delivered"
     * are written atomically, so an undelivered doc carries no payload at
     * all — but the two-step photo upload (front, then back) already says
     * delivered while photo #2 is still in flight. The grace window below
     * is what protects that window; a doc older than it is fair game.
     */
    private fun sweepableNow(doc: com.google.firebase.firestore.DocumentSnapshot): Boolean {
        // v1.23.33 (audit M-06, CI compile fix): QuerySnapshot.documents is
        // List<DocumentSnapshot> (not QueryDocumentSnapshot), and the
        // project-wide timestamp type is firebase-common's Timestamp (the
        // file's own import) — firestore.Timestamp does not exist.
        val createdAt = (doc.get(Constants.FS_FIELD_CREATED_AT) as? com.google.firebase.Timestamp)
            ?.toDate()?.time ?: 0L
        if (createdAt > 0L &&
            System.currentTimeMillis() - createdAt < CAPTURE_SWEEP_GRACE_MS
        ) return false
        return true
    }

    /** Owner-side privacy, photo edition: delete every stored snapshot /
     *  screenshot payload for this target BEFORE a new capture is requested,
     *  so only the LATEST photos ever exist in Firestore. This also sweeps
     *  payloads whose post-receive field-wipe never ran (e.g. the owner's
     *  app was closed when the photos arrived). Best-effort, never blocks. */
    suspend fun clearPreviousImages(targetDeviceId: String, excludeSignalId: String? = null) {
        runCatching {
            listOf(SignalType.snapshot, SignalType.screenshot).forEach { t ->
                // v1.23.50 (snapshot audit SN-N3): the sweep query is BOUNDED
                // now — the F-13 stall doctrine covered the six command-path
                // RPCs but these privacy sweeps kept an unbounded .get():
                // on a silently-stalled Firestore channel the query parked
                // forever, and since the capture controllers run the sweep
                // BEFORE attaching their result observers (same coroutine),
                // the observers never started and the capture was lost even
                // though the kid worked. Timeout = the sweep quietly skips
                // this round (best-effort privacy cleanup — the 26 h TTL
                // sweep and the NEXT capture's sweep still clean up).
                // v1.23.77 (deep-audit, PARTIAL by design): .limit(30) —
                // same rationale as clearPreviousAudio's limit (bounded
                // payload-doc downloads; the real fix is deterministic
                // doc-ids via owner-side sent-signalId tracking, a larger
                // refactor deliberately not done in this round). The TTL
                // cron still cleans whatever the limit skips.
                val snapshot = withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
                    fs.collection(Constants.FS_COLLECTION_SIGNALS)
                        .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, targetDeviceId)
                        .whereEqualTo(Constants.FS_FIELD_TYPE, t.wire)
                        .limit(30)
                        .get()
                        .await()
                } ?: return@forEach
                snapshot.documents
                    .filter {
                        it.contains("frontImageBase64") || it.contains("backImageBase64") ||
                            it.contains("screenshotBase64")
                    }
                    .forEach { doc ->
                        // v1.23.32 (audit H-08): same live-doc exclusion as
                        // clearPreviousAudio — the new capture's OWN doc must
                        // survive the sweep that follows its send.
                        if (doc.id == excludeSignalId) return@forEach
                        // v1.23.33 (audit M-06): mid-upload docs survive the
                        // sweep (photo #2 of a two-step upload can still be
                        // seconds behind photo #1).
                        if (!sweepableNow(doc)) return@forEach
                        runCatching { doc.reference.delete().await() }
                    }
            }
        }.onFailure { Log.w("FirestoreRepository", "clearPreviousImages failed: ${it.message}") }
    }

    /** Owner-side privacy: after the owner's app has received + locally
     *  saved a media payload, wipe it from the cloud doc. The doc itself
     *  (status, history metadata) stays intact — only the heavy payload
     *  field is removed, so nothing readable about the media ever lingers
     *  in the database. */
    // v1.23.76 (audit FR-12 sweep): the eight clear*Field privacy wipes +
    // the device label/delete/ping trio are BOUNDED (the F-3/markSignalFailed
    // pattern). These are OWNER-side post-receive wipes of sensitive cloud
    // copies — a black-holed gRPC channel used to park the collector's
    // coroutine forever, and the encrypted report stayed in the cloud until
    // the 24 h TTL cron instead of the intended seconds.
    suspend fun clearSignalAudioField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("audioBase64", FieldValue.delete())
                .await()
        }
    }

    suspend fun clearSignalImageFields(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "frontImageBase64", FieldValue.delete(),
                    "backImageBase64", FieldValue.delete(),
                    // v1.19.7: the photo-set marker + per-lens diagnostics go
                    // away with the payloads — the doc is fully reset.
                    "photoSetComplete", FieldValue.delete(),
                    "frontPhotoError", FieldValue.delete(),
                    "backPhotoError", FieldValue.delete(),
                )
                .await()
        }
    }

    suspend fun clearSignalScreenshotField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("screenshotBase64", FieldValue.delete())
                .await()
        }
    }

    // --- v1.7.4 APP USAGE report (encrypted like every media payload) ---

    /**
     * v1.10.7 REPORT RECOVERY — newest signal of a given report type for a
     * device, looked up by the owner BEFORE sending a fresh request.
     *
     * Why: a report signal that lands while the owner's screen is closed (or
     * after the owner gave up watching) used to sit in Firestore unconsumed
     * forever — the payload field stays filled, the cloud copy is never
     * wiped, and the user sees "no report ever arrives" even though the kid
     * did its job. With this lookup the owner can (a) display + wipe a
     * report that already landed and (b) re-attach to a still-pending
     * request instead of stacking duplicate signals.
     *
     * Uses the SAME indexed query shape as the History screen
     * (targetDeviceId + createdAt DESC) — no new index needed.
     */
    data class RecentReportSignal(
        val signalId: String,
        val createdAtMs: Long,
        val deliveredAtMs: Long,
        val terminal: Boolean,
        /** Encrypted payload when the report already landed, else null. */
        val payload: String?,
    )

    suspend fun findRecentReportSignal(
        targetDeviceId: String,
        type: SignalType,
        payloadField: String,
    ): RecentReportSignal? = runCatching {
        // v1.23.33 (audit L-11): the type filter moved INTO the query. The
        // old shape fetched the 12 newest signals of ALL types and filtered
        // client-side — twelve newer non-matching signals (heartbeats,
        // photos, …) pushed the match out of the window and the lookup
        // wrongly returned null. Needs the (targetDeviceId, type, createdAt
        // DESC) composite index — firestore.indexes.json carries it; until
        // it is deployed the query fails -> runCatching -> null (the
        // graceful "no recent signal" path), never a crash.
        val snapshot = withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, targetDeviceId)
                .whereEqualTo(Constants.FS_FIELD_TYPE, type.name.lowercase())
                .orderBy(Constants.FS_FIELD_CREATED_AT, com.google.firebase.firestore.Query.Direction.DESCENDING)
                .limit(12)
                .get()
                .await()
        }
        // v1.23.57 (full audit F-7): walk the 12-doc window like
        // findPendingMediaPayload — the newest doc may be a payload-less
        // PENDING REQUEST while an older doc still holds the unconsumed
        // report payload; returning the first doc unconditionally was the
        // "no report ever arrives" shape whenever two requests stacked.
        var newestNoPayload: RecentReportSignal? = null
        for (doc in snapshot.documents) {
            val status = (doc.getString(Constants.FS_FIELD_STATUS) ?: "").lowercase()
            val rec = RecentReportSignal(
                signalId = doc.id,
                createdAtMs = doc.getTimestamp(Constants.FS_FIELD_CREATED_AT)?.toDate()?.time ?: 0L,
                deliveredAtMs = doc.getTimestamp("deliveredAt")?.toDate()?.time ?: 0L,
                terminal = status == "failed" || status == "expired",
                payload = doc.getString(payloadField),
            )
            if (rec.payload != null) return rec
            if (newestNoPayload == null) newestNoPayload = rec
        }
        newestNoPayload
    }.getOrNull()

    /**
     * v1.23.51 (SNR-3): the newest not-yet-consumed MEDIA payload doc of a
     * capture type — the recovery twin of [findRecentReportSignal] (same
     * indexed query shape: targetDeviceId + type + createdAt DESC, same
     * 12-doc window, same bounded-RPC + graceful-null contract).
     *
     * WHY: a snapshot / screenshot / ambient-audio that lands while the
     * owner's Sender screen is closed (or after the owner stopped waiting)
     * sits in Firestore unconsumed — the payload fields stay filled, the
     * cloud copy is never wiped, and the next capture's clearPrevious*
     * privacy sweep (or the 26 h TTL cron) deletes it: "functionally lost"
     * while the kid did its job. findRecentReportSignal fixed this shape
     * for reports in v1.10.7 and CallRecSync.syncOnce for call recordings;
     * captures were the last payload family without a reopen-recovery
     * path. The caller decodes + CHECKED-saves locally and only then wipes
     * the doc's payload fields — the N4/N5 privacy contract.
     *
     * "Pending" = ANY of [fields] still present on the doc (a consumed
     * doc has its payload fields wiped by the owner; older pending docs
     * were swept by the next capture's privacy sweep, so the newest
     * doc-with-payload is THE pending one).
     */
    data class PendingMediaPayload(
        val signalId: String,
        val fields: Map<String, String?>,
    )

    suspend fun findPendingMediaPayload(
        targetDeviceId: String,
        type: SignalType,
        vararg fields: String,
    ): PendingMediaPayload? = runCatching {
        val snapshot = withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, targetDeviceId)
                .whereEqualTo(Constants.FS_FIELD_TYPE, type.name.lowercase())
                .orderBy(Constants.FS_FIELD_CREATED_AT, com.google.firebase.firestore.Query.Direction.DESCENDING)
                .limit(12)
                .get()
                .await()
        }
        for (doc in snapshot.documents) {
            val present = fields.associateWith { doc.getString(it) }
            if (present.values.any { it != null }) {
                return PendingMediaPayload(doc.id, present)
            }
        }
        null
    }.getOrNull()

    suspend fun updateSignalUsage(signalId: String, reportJson: String): Result<Unit> {
        // v1.23.73 (audit FR-01/SL-01): bounded — this write runs inside
        // SignalHandler's dispatch; an unbounded .await() on a stalled BD-NAT
        // channel parked the coroutine forever, the 90-s dedupe re-arm fired,
        // and every heartbeat queued one more hang until the catch-up gates
        // leaked (the exact markSignalFailed v1.23.57 F-3 bug class).
        //
        // Audit round (high, spine#3): bounded key wait BEFORE encrypting —
        // a fresh install whose /api/key has not answered yet used to
        // write this report as legacy enc1 (static APK key = obfuscation
        // only). The wait is OUTSIDE the 20 s write bound on purpose.
        PayloadCrypto.awaitRealKey()
        // Same privacy envelope as audio/photos: AES-GCM before the cloud —
        // a hacked database reveals only ciphertext, and the owner's app
        // deletes the field right after receiving it.
        val payload = PayloadCrypto.encryptToPayload(reportJson.toByteArray(Charsets.UTF_8))
        val direct = boundedSignalWrite(20_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "usageReport",
                    payload,
                    "status", "delivered",
                )
                .await()
        }
        if (direct.isSuccess) return direct
        // Round 2 fix (fbcore#5): the BRIDGE LANE the sibling reports already
        // had — fileList/fileDone/photos/audio/screenshot all fall to the
        // Worker's /api/sig-bridge/write on a dead direct channel (the
        // Worker's SIG_BRIDGE_STR schema has always accepted usageReport),
        // but usage/calls/notif were the last report family with NO fallback:
        // on the BD-NAT-stalled kid (the permanent field state) an honest
        // report died as usage_upload_failed while the bridge sat idle.
        // Same direct-then-bridge shape as updateSignalFileListResilient.
        Log.w(
            "FirestoreRepository",
            "usageReport direct write stalled for $signalId — trying the HTTPS bridge (fbcore#5)",
        )
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("usageReport" to payload, "status" to "delivered"),
        )
    }

    /**
     * v1.23.70 (audit #3 — CRITICAL): the REPORT-FIELD observer with a
     * stalled-channel RESCUE POLL. Usage / Calls / Notifications / File
     * Manager were listener-ONLY on the owner side: when THIS phone's
     * Firestore channel black-holes (the same BD-carrier-NAT class every
     * RT-C/D/E/F lane cured for captures), the kid's report sat in the
     * doc while the owner's screen waited forever — the capture features
     * had fast lanes, the reports had none. This wraps the unchanged
     * [observeDoc] listener with a background poll: while NOTHING has
     * arrived yet, every ~20 s one bounded one-shot read (direct get,
     * then the Worker's /api/read-bridge/get — a fresh HTTPS request
     * with no channel state) checks the field directly and feeds the
     * SAME non-null emission the listener would have. The listener still
     * wins on a healthy channel (the poll waits 20 s before its first
     * read and sends at most ONE value); collectors are unchanged (same
     * Flow<String?> shape, nulls never emitted — exactly observeDoc's
     * contract). The poll retires early on a terminal status (failed /
     * expired / stopped — the report is never coming) and is hard-bounded
     * at 15 minutes; the UI's own wait ceilings still own the "gave up"
     * messaging.
     */
    private fun observeReportFieldResilient(
        signalId: String,
        field: String,
    ): kotlinx.coroutines.flow.Flow<String?> = kotlinx.coroutines.flow.channelFlow {
        // The live listener — byte-identical to the old observer.
        launch {
            observeDoc(signalDocRef(signalId)) { it.getString(field) }
                .collect { runCatching { send(it) } }
        }
        // The rescue poll.
        launch {
            kotlinx.coroutines.delay(20_000L) // the listener's head start
            val deadline = System.currentTimeMillis() + 15 * 60_000L
            var rescued = false
            while (!rescued && System.currentTimeMillis() < deadline) {
                val once = readSignalResultOnce(signalId, 5_000L)
                    ?: readSignalResultOnceViaBridge(signalId)
                val value = when (field) {
                    "usageReport" -> once?.usageReport
                    "callsReport" -> once?.callsReport
                    "notifReport" -> once?.notifReport
                    "fileList" -> once?.fileList
                    "fileDone" -> once?.fileDone
                    else -> null
                }
                if (value != null) {
                    runCatching { send(value) }
                    rescued = true
                } else {
                    val st = once?.status?.lowercase()
                    if (st == "failed" || st == "expired" || st == "stopped") {
                        // The command ended without a report — the status
                        // collector owns that messaging. Stop polling.
                        return@launch
                    }
                    kotlinx.coroutines.delay(20_000L)
                }
            }
        }
    }

    fun observeSignalUsage(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.23.70 (audit #3): the resilient variant — the listener PLUS a
        // stalled-channel rescue poll (see [observeReportFieldResilient]).
        observeReportFieldResilient(signalId, "usageReport")

    suspend fun clearSignalUsageField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("usageReport", FieldValue.delete())
                .await()
        }
    }

    // --- v1.9.0 CALLS + SMS report (encrypted like every media payload) ---

    suspend fun updateSignalCalls(signalId: String, reportJson: String): Result<Unit> {
        // Audit round (high, spine#3): bounded key wait — see
        // updateSignalUsage. Never a legacy enc1 report write.
        PayloadCrypto.awaitRealKey()
        // Same privacy envelope as audio/photos/usage: AES-GCM before the
        // cloud — a hacked database reveals only ciphertext, and the owner's
        // app deletes the field right after receiving it.
        val payload = PayloadCrypto.encryptToPayload(reportJson.toByteArray(Charsets.UTF_8))
        val direct = boundedSignalWrite(20_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "callsReport",
                    payload,
                    "status", "delivered",
                )
                .await()
        }
        if (direct.isSuccess) return direct
        // Round 2 fix (fbcore#5): the bridge lane — see updateSignalUsage.
        Log.w(
            "FirestoreRepository",
            "callsReport direct write stalled for $signalId — trying the HTTPS bridge (fbcore#5)",
        )
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("callsReport" to payload, "status" to "delivered"),
        )
    }

    fun observeSignalCalls(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.23.70 (audit #3): resilient — see [observeReportFieldResilient].
        observeReportFieldResilient(signalId, "callsReport")

    suspend fun clearSignalCallsField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("callsReport", FieldValue.delete())
                .await()
        }
    }

    // --- v1.9.0 NOTIFICATIONS report (encrypted like every media payload) ---

    suspend fun updateSignalNotif(signalId: String, reportJson: String): Result<Unit> {
        // Audit round (high, spine#3): bounded key wait — see
        // updateSignalUsage. Never a legacy enc1 report write.
        PayloadCrypto.awaitRealKey()
        // Same privacy envelope: encrypted before the cloud, wiped by the
        // owner's app right after it receives + displays the report.
        val payload = PayloadCrypto.encryptToPayload(reportJson.toByteArray(Charsets.UTF_8))
        val direct = boundedSignalWrite(20_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "notifReport",
                    payload,
                    "status", "delivered",
                )
                .await()
        }
        if (direct.isSuccess) return direct
        // Round 2 fix (fbcore#5): the bridge lane — see updateSignalUsage.
        Log.w(
            "FirestoreRepository",
            "notifReport direct write stalled for $signalId — trying the HTTPS bridge (fbcore#5)",
        )
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("notifReport" to payload, "status" to "delivered"),
        )
    }

    fun observeSignalNotif(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.23.70 (audit #3): resilient — see [observeReportFieldResilient].
        observeReportFieldResilient(signalId, "notifReport")

    suspend fun clearSignalNotifField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("notifReport", FieldValue.delete())
                .await()
        }
    }

    // --- v1.12.0 FILE MANAGER (real-time browse + chunked download) ---
    // Same pattern as the usage/calls/notif reports: AES-GCM encrypted into
    // the signal doc, observed by the owner's app, cloud copy wiped after
    // display. NO database anywhere — every listing is read fresh from the
    // kid phone's filesystem at request time.

    /** Kid side: publish ONE directory listing (encrypted JSON). */
    suspend fun updateSignalFileList(signalId: String, listJson: String): Result<Unit> {
        // v1.23.76 (audit FR-12): bounded — the LAST unbounded report write
        // on the kid dispatch lane. FR-01 (v1.23.73) bounded
        // usage/calls/notif but the file listing rode a bare .await(): on
        // the BD-NAT silent stall the browse coroutine parked forever —
        // no listing, no honest failure (the doc sat 'sent' for its 24 h
        // TTL), and FileService's finally (warm-hold + FGS teardown)
        // never ran because runBrowse hung INSIDE workJob. Same 20 s
        // discipline as every sibling report write.
        //
        // Audit round (high, spine#3): bounded key wait BEFORE encrypting
        // (outside the write bound) — never a legacy enc1 listing.
        PayloadCrypto.awaitRealKey()
        return boundedSignalWrite(20_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "fileList",
                    PayloadCrypto.encryptToPayload(listJson.toByteArray(Charsets.UTF_8)),
                    "status", "delivered",
                )
                .await()
        }
    }

    /**
     * v1.23.76 (audit FR-12): the listing over the bridge — same
     * encrypted payload + delivered status, the RT-E shape every other
     * report write got. A listing that survives a dead direct channel
     * (the exact case the fileDone marker already handles) instead of
     * answering file_browse_failed to an owner whose kid actually
     * listed the folder fine.
     */
    suspend fun updateSignalFileListViaBridge(signalId: String, listJson: String): Result<Unit> {
        // Audit round (high, spine#3): bounded key wait — see the direct
        // lane. Never a legacy enc1 listing over the bridge either.
        PayloadCrypto.awaitRealKey()
        val payload = PayloadCrypto.encryptToPayload(listJson.toByteArray(Charsets.UTF_8))
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("fileList" to payload, "status" to "delivered"),
        )
    }

    /**
     * v1.23.76 (audit FR-12): direct-then-bridge, the
     * updateSignalFileDoneResilient shape. Direct first (bounded 20 s;
     * the healthy path pays nothing), then one bridge call.
     */
    suspend fun updateSignalFileListResilient(signalId: String, listJson: String): Result<Unit> {
        val direct = withTimeoutOrNull(20_000L) {
            updateSignalFileList(signalId, listJson)
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        Log.w(
            "FirestoreRepository",
            "fileList direct write stalled for $signalId — trying the HTTPS bridge (FR-12)",
        )
        return updateSignalFileListViaBridge(signalId, listJson)
    }

    /** Owner side: watch for the listing of a file_browse signal. */
    fun observeSignalFileList(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.23.70 (audit #3): resilient — see [observeReportFieldResilient].
        observeReportFieldResilient(signalId, "fileList")

    suspend fun clearSignalFileListField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("fileList", FieldValue.delete())
                .await()
        }
    }

    /**
     * Kid side: download completion marker (name + size + chunk count),
     * written ONLY after every chunk doc is already in Firestore.
     */
    suspend fun updateSignalFileDone(signalId: String, doneJson: String): Result<Unit> {
        // Audit round (high, spine#3): bounded key wait BEFORE encrypting
        // — never a legacy enc1 done-marker.
        PayloadCrypto.awaitRealKey()
        // Round 2 fix (fbcore#4): the 20 s SOURCE bound its fileList twin
        // (v1.23.76 FR-12) already had — the twins were asymmetric (fileList
        // double-bounded, fileDone a bare .await() behind only the Resilient
        // wrapper's outer ceiling). Same discipline, same 20 s, so the pair
        // can never drift apart again.
        return boundedSignalWrite(20_000L) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update(
                    "fileDone",
                    PayloadCrypto.encryptToPayload(doneJson.toByteArray(Charsets.UTF_8)),
                    "status", "delivered",
                )
                .await()
        }
    }

    /**
     * v1.23.60 (RT-E) — the download completion marker over the bridge
     * (same encrypted payload + delivered status as the direct write):
     * without it a bridge-rescued chunk set would leave the owner's app
     * waiting forever for the done marker that never comes over the dead
     * channel — the exact gap RT-D closed for photo sets.
     */
    suspend fun updateSignalFileDoneViaBridge(signalId: String, doneJson: String): Result<Unit> {
        // Audit round (high, spine#3): bounded key wait — see the direct
        // lane. Never a legacy enc1 done-marker over the bridge either.
        PayloadCrypto.awaitRealKey()
        val payload = PayloadCrypto.encryptToPayload(doneJson.toByteArray(Charsets.UTF_8))
        return SignalBridgeClient.writeSignal(
            SignalApp.get(), signalId,
            mapOf("fileDone" to payload, "status" to "delivered"),
        )
    }

    /**
     * v1.23.60 (RT-E) — the done marker direct-then-bridge. FileService
     * writes every chunk through writeLiveChunkResilient, so the final
     * marker must survive the same dead channel the chunks escaped —
     * otherwise the transfer completes and the owner still sees
     * file_upload_failed. Direct first (bounded 20 s; the healthy path
     * pays nothing), then one bridge call. The 20 s + bridge fit inside
     * the caller's 45 s ceiling.
     */
    suspend fun updateSignalFileDoneResilient(signalId: String, doneJson: String): Result<Unit> {
        val direct = withTimeoutOrNull(20_000L) {
            updateSignalFileDone(signalId, doneJson)
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        Log.w(
            "FirestoreRepository",
            "fileDone direct write stalled for $signalId — trying the HTTPS bridge (RT-E)",
        )
        return updateSignalFileDoneViaBridge(signalId, doneJson)
    }

    /** Owner side: watch for the done marker of a file_download signal. */
    fun observeSignalFileDone(signalId: String): kotlinx.coroutines.flow.Flow<String?> =
        // v1.23.70 (audit #3): resilient — see [observeReportFieldResilient].
        observeReportFieldResilient(signalId, "fileDone")

    suspend fun clearSignalFileDoneField(signalId: String): Result<Unit> = runCatching {
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .update("fileDone", FieldValue.delete())
                .await()
        }
    }

    /** Read the most recent N signals targeted at this device. */
    suspend fun listHistory(targetDeviceId: String, limit: Long = 50): Result<List<Signal>> = runCatching {
        // v1.23.57 (full audit F-3): bounded — the History screen's load
        // must fail honestly on a stalled channel, not hang.
        val snapshot = withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, targetDeviceId)
                .orderBy(Constants.FS_FIELD_CREATED_AT, com.google.firebase.firestore.Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()
        }

        snapshot.documents.mapNotNull { doc ->
            try {
                Signal(
                    signalId = doc.getString("signalId") ?: doc.id,
                    type = SignalType.fromWire(doc.getString(Constants.FS_FIELD_TYPE))
                        ?: SignalType.message,
                    title = doc.getString("title") ?: "",
                    message = doc.getString("message") ?: "",
                    sender = doc.getString("senderName"),
                    createdAt = (doc.get(Constants.FS_FIELD_CREATED_AT) as? Timestamp)?.toDate()?.time
                        ?: System.currentTimeMillis(),
                    targetDeviceId = doc.getString(Constants.FS_FIELD_TARGET_DEVICE_ID) ?: "",
                    status = runCatching {
                        SignalStatus.valueOf(
                            (doc.getString(Constants.FS_FIELD_STATUS) ?: SignalStatus.sent.name).lowercase()
                        )
                    }.getOrDefault(SignalStatus.sent),
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Skipping malformed history entry ${doc.id}: ${t.message}")
                null
            }
        }
    }

    // =========================================================================
    // v1.23.0 AUTOMATIC CALL RECORDER — /call_recordings store-and-forward.
    //
    // Doc layout (rules: kid-aware-7):
    //   meta  /call_recordings/{recId}      — kid-written once per recording;
    //   chunk /call_recordings/{recId}__c{seq} — kid-written, encrypted
    //     (enc3 per-device key, same envelope as every other media payload).
    //
    // Lifecycle: kid uploads when online, deletes its LOCAL copy after every
    // chunk write is acked; the cloud docs live until the OWNER's app has
    // reassembled + saved the audio locally, at which point the owner deletes
    // the meta + all chunk docs. The Worker's TTL cron does NOT sweep this
    // collection (signals + rt_sessions only) — by design.
    // =========================================================================

    /** One call-recording meta row (as stored / parsed from Firestore). */
    data class CallRecMeta(
        val recId: String,
        val did: String,
        val callAt: Long,
        val number: String,
        val name: String,
        val dir: String,          // "in" | "out" | "unknown"
        val durSec: Long,
        val bytes: Long,
        val chunkCount: Int,
        val format: String,       // "amr"
        val silent: Boolean,
        val src: String,          // the MediaRecorder.AudioSource that produced it
        val createdAt: Long,
    )

    private fun callRecDocRef(recId: String): com.google.firebase.firestore.DocumentReference =
        fs.collection(CallRec.FS_COLLECTION_CALL_RECS).document(recId)

    /**
     * Kid side: create (or idempotently overwrite) one recording's META doc.
     * Field shapes must satisfy the kid-aware-7 rules exactly — did is the
     * WRITER's deviceId stamp, docId == recId, dir is one of the three
     * allowed literals, numbers are bounded.
     */
    suspend fun createCallRecMeta(meta: CallRecMeta): Result<Unit> = runCatching {
        val myDid = settingsStore.data.first().deviceId
        fs.collection(CallRec.FS_COLLECTION_CALL_RECS)
            .document(meta.recId)
            .set(
                mapOf(
                    "did" to myDid,
                    "recId" to meta.recId,
                    "status" to "ready",
                    "createdAt" to Timestamp.now(),
                    "callAt" to meta.callAt,
                    "number" to meta.number.take(63),
                    "name" to meta.name.take(119),
                    "dir" to if (meta.dir in listOf("in", "out", "unknown")) meta.dir else "unknown",
                    "durSec" to meta.durSec.coerceIn(0L, 14400L),
                    "bytes" to meta.bytes.coerceIn(0L, 67_108_864L),
                    "chunkCount" to meta.chunkCount.coerceIn(0, CallRec.CALLREC_MAX_CHUNKS),
                    "format" to meta.format.take(7),
                    "silent" to meta.silent,
                    "src" to meta.src.take(31),
                    "appVersion" to Constants.APP_VERSION.take(31),
                )
            )
            .await()
    }

    /**
     * Kid side: write ONE encrypted chunk doc ({recId}__c{seq}). dataPayload
     * is already the enc3 envelope string (PayloadCrypto.encryptToPayload of
     * the raw chunk bytes); the rules bound it to < 900 KB.
     */
    suspend fun writeCallRecChunk(recId: String, seq: Int, dataPayload: String): Result<Unit> = runCatching {
        val myDid = settingsStore.data.first().deviceId
        fs.collection(CallRec.FS_COLLECTION_CALL_RECS)
            .document("${recId}__c$seq")
            .set(
                mapOf(
                    "did" to myDid,
                    "recId" to recId,
                    "seq" to seq,
                    "data" to dataPayload,
                    "createdAt" to Timestamp.now(),
                )
            )
            .await()
    }

    /**
     * Owner side: every stored recording meta (optionally only one device's).
     * Grouped/sorted by the caller; per-device separation happens in the UI
     * by the did each meta carries.
     */
    suspend fun listCallRecMetas(did: String? = null): Result<List<CallRecMeta>> = runCatching {
        // v1.23.77 (deep-audit data-bill): the old whole-collection get()
        // downloaded EVERY doc in /call_recordings — including the ~900 KB
        // chunk bodies — and dropped chunks client-side AFTER paying for
        // them. Metas have carried `callAt` since the collection was born
        // (v1.23.65 — the same commit introduced createCallRecMeta, the
        // Worker's rec-bridge meta op AND this lister; no chunk writer —
        // app writeCallRecChunk or the Worker's chunk op — ever sets it),
        // so a range on callAt >= 0 keeps every chunk doc OUT of the
        // server-side result set (docs missing the field are excluded
        // from the index). The Android Firestore SDK has no field-mask
        // get(), so this is the only zero-chunk-download path. The did
        // filter deliberately moved CLIENT-side: `did == X AND callAt >= 0`
        // would need a (did, callAt) composite index that is NOT deployed
        // (firestore.indexes.json has no call_recordings entries) and
        // would fail the query outright, while metas are < 1 KB each —
        // listing every device's metas and filtering locally is the cheap
        // part of this collection. The owner-side rules pin no query shape
        // (allow get, list: if isOwner()), so this query is rules-legal.
        val q = fs.collection(CallRec.FS_COLLECTION_CALL_RECS)
            .whereGreaterThanOrEqualTo("callAt", 0L)
        // v1.23.57 (full audit F-3): bounded — the MONITOR call-recording
        // card's meta load must fail honestly on a stalled channel.
        val metas = withTimeout(SIGNAL_RPC_BOUND_MS) {
            q.get().await().documents.mapNotNull { doc ->
            val recId = doc.getString("recId") ?: doc.id
            // Belt-and-suspenders chunk skip (the server-side callAt range
            // above should already exclude them) + the per-device did filter.
            if (doc.getString("status") == null && doc.get("callAt") == null) return@mapNotNull null
            if (!did.isNullOrBlank() && doc.getString("did") != did) return@mapNotNull null
            CallRecMeta(
                recId = recId,
                did = doc.getString("did") ?: "",
                callAt = (doc.get("callAt") as? Long) ?: 0L,
                number = doc.getString("number") ?: "",
                name = doc.getString("name") ?: "",
                dir = doc.getString("dir") ?: "unknown",
                durSec = (doc.get("durSec") as? Long) ?: 0L,
                bytes = (doc.get("bytes") as? Long) ?: 0L,
                chunkCount = (doc.get("chunkCount") as? Long)?.toInt() ?: 0,
                format = doc.getString("format") ?: "amr",
                silent = doc.getBoolean("silent") ?: false,
                src = doc.getString("src") ?: "",
                createdAt = (doc.get("createdAt") as? Timestamp)?.toDate()?.time ?: 0L,
            )
            }
        }
        metas
    }

    /**
     * Owner side: read ONE chunk's encrypted payload back. Null when the doc
     * is missing (a partial upload interrupted mid-way — the kid's worker
     * will have rewritten it by its next run) or unreadable.
     */
    suspend fun readCallRecChunk(recId: String, seq: Int): String? = runCatching {
        // v1.23.57 (full audit F-3): bounded — null on stall, the sync pass
        // retries from the still-present meta anchor exactly as it does on
        // a missing chunk.
        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
            callRecDocRef("${recId}__c$seq").get().await().getString("data")
        }
    }.getOrNull()

    /**
     * Owner side: wipe one recording's cloud copy (meta + every chunk doc)
     * after the audio has been received and saved locally.
     *
     * v1.23.33 (audit M-05): the meta doc is the sync pass's ANCHOR — the
     * old code swallowed a failed chunk delete and removed the anchor
     * anyway, orphaning the chunk docs forever (the TTL cron never touches
     * this collection). Chunks now go first, and the meta doc is deleted
     * ONLY when every chunk delete succeeded; any failure aborts, and the
     * next sync pass retries from the still-present meta anchor (the local
     * file already exists at that point, so it is a pure wipe retry).
     */
    suspend fun deleteCallRecDocs(recId: String, chunkCount: Int): Result<Unit> = runCatching {
        var allChunksDeleted = true
        for (seq in 0 until chunkCount.coerceIn(0, CallRec.CALLREC_MAX_CHUNKS)) {
            val res = runCatching { callRecDocRef("${recId}__c$seq").delete().await() }
            if (res.isFailure) {
                allChunksDeleted = false
                Log.w(
                    TAG,
                    "callrec chunk $seq delete failed for $recId — meta doc KEPT for the next sync pass"
                )
            }
        }
        if (!allChunksDeleted) return@runCatching
        callRecDocRef(recId).delete().await()
    }

    /**
     * Owner side: flip the call-recording desired state for ONE kid phone
     * (field "callRecOn" on its device doc). Merge-write, so nothing else in
     * the doc moves. The kid applies it at its next heartbeat even when it
     * never saw the callrec_toggle signal (offline >24 h, TTL-swept doc).
     */
    suspend fun setDeviceCallRecOn(deviceId: String, on: Boolean): Result<Unit> = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .set(mapOf("callRecOn" to on), com.google.firebase.firestore.SetOptions.merge())
            .await()
    }

    /**
     * Kid side: read the owner's desired state from THIS phone's device doc
     * (callRecOn). Null when the owner never toggled it / the doc is
     * unreadable — the caller then keeps its local flag.
     */
    suspend fun readDeviceCallRecOn(deviceId: String): Boolean? = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .get().await().getBoolean("callRecOn")
    }.getOrNull()

    /**
     * Kid side: report the recorder's live state into THIS phone's device
     * doc (merge): queue depth + ROM-mute diagnostic, so the owner's Call
     * Recordings card can show "3 waiting on phone" honestly. Never
     * throws. v1.23.55: returns whether the direct write ACKED — the
     * caller escalates to the /api/rec-bridge HTTPS path when it did not
     * (the BD-NAT gRPC stall that froze this badge at "2 waiting" forever
     * while the recordings were actually stuck).
     */
    suspend fun mergeCallRecState(deviceId: String, pending: Int, muted: Boolean): Boolean {
        return runCatching {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                .set(
                    mapOf(
                        "callRecPending" to pending.coerceIn(0, 999),
                        "callRecMuted" to muted,
                    ),
                    com.google.firebase.firestore.SetOptions.merge(),
                )
                .await()
            true
        }.getOrElse {
            Log.w(TAG, "callRec state merge failed: ${it.message}")
            false
        }
    }

    // =========================================================================
    // v1.23.19 — SECURITY POWERS (Find Hub parity + camera block + unlock watch)
    // =========================================================================

    /**
     * v1.23.55 REMOTE MUTE — owner side: flip the desired mute state for
     * ONE kid phone (field "phoneMuted" on its device doc). The exact
     * setDeviceCallRecOn shape: merge-write, so nothing else in the doc
     * moves; the kid applies it at its next heartbeat even when it never
     * saw the mute_toggle signal.
     */
    suspend fun setDevicePhoneMuted(deviceId: String, on: Boolean): Result<Unit> = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .set(mapOf("phoneMuted" to on), com.google.firebase.firestore.SetOptions.merge())
            .await()
    }

    /**
     * v1.23.55 REMOTE MUTE — kid side: read the owner's desired mute state
     * from THIS phone's device doc. Null when the owner never toggled it /
     * the doc is unreadable — the caller then keeps its local flag.
     */
    suspend fun readDevicePhoneMuted(deviceId: String): Boolean? = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .get().await().getBoolean("phoneMuted")
    }.getOrNull()

    /**
     * Owner side: flip the camera-block desired state for ONE kid phone
     * (field "camBlockedOn" on its device doc) — the exact setDeviceCallRecOn
     * shape. Merge-write; the kid applies it at its next heartbeat even when
     * it never saw the camera_block signal.
     */
    suspend fun setDeviceCamBlockedOn(deviceId: String, on: Boolean): Result<Unit> = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .set(mapOf("camBlockedOn" to on), com.google.firebase.firestore.SetOptions.merge())
            .await()
    }

    /**
     * Kid side: read the owner's desired camera-block state from THIS
     * phone's device doc. Null when the owner never toggled it — the
     * caller then keeps its local flag.
     */
    suspend fun readDeviceCamBlockedOn(deviceId: String): Boolean? = runCatching {
        // Round 2 fix (fbcore#7): bounded like its readDevicePowerCfg sibling
        // (v1.23.73 FB-03) — SecurityAdmin.ensureCameraBlock reads this on
        // EVERY presence tick with NO caller-side ceiling, so a stalled
        // channel parked the whole tick chain (the F-1 disease). Null on
        // timeout = the caller's documented "keep the local flag" path.
        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                .get().await().getBoolean("camBlockedOn")
        }
    }.getOrNull()

    // =========================================================================
    // v1.23.21 — POWER CONSOLE (every device-admin power, one cfg string)
    // =========================================================================

    /**
     * Owner side: write the FULL desired admin-power cfg for ONE kid phone
     * (field "powerCfg" on its device doc) — the setDeviceCamBlockedOn
     * shape for the whole fourteen-key state at once. Merge-write; the kid
     * applies + re-asserts it at its next heartbeat even when it never saw
     * the matching admin_power signal.
     */
    suspend fun setDevicePowerCfg(deviceId: String, cfg: String): Result<Unit> = runCatching {
        fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
            .set(mapOf("powerCfg" to cfg.take(400)), com.google.firebase.firestore.SetOptions.merge())
            .await()
    }

    /**
     * Kid side: read the owner's desired admin-power cfg from THIS phone's
     * device doc. Null when the owner never set any power — the ensure
     * then returns without touching a single DPM call.
     */
    suspend fun readDevicePowerCfg(deviceId: String): String? = runCatching {
        // v1.23.73 (audit FB-03): bounded read — an unbounded .get().await()
        // parked the caller on a stalled channel; null on timeout keeps the
        // caller's existing "no cfg" degradation instead of a hang.
        withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                .get().await().getString("powerCfg")
        }
    }.getOrNull()

    /**
     * Kid side: wrong-PIN (watch-login) telemetry into THIS phone's device
     * doc (merge) — the owner's Security Powers card reads it on the 60 s
     * device refresh. A failure write carries the live streak; a success
     * write carries the streak that just ended. Never throws.
     */
    suspend fun mergeUnlockState(
        deviceId: String,
        fails: Int?,
        lastFailAt: Long?,
        streak: Int?,
    ) {
        val fields = buildMap<String, Any?> {
            if (fails != null) put("unlockFails", fails.coerceIn(0, 999))
            if (lastFailAt != null) put("lastUnlockFailAt", lastFailAt)
            if (streak != null) put("lastUnlockStreak", streak.coerceIn(0, 999))
        }
        if (fields.isEmpty()) return
        // Round 2 fix (fbcore#8): bounded (the F-3 discipline) — the watch-login
        // telemetry write rode a bare .await() inside SecurityAdmin's appScope
        // launch, so a stalled channel parked one coroutine per unlock event
        // forever. The markSignalStopped rethrow rule keeps EXTERNAL
        // cancellation honest while the deadline itself lands as a logged skip.
        runCatching {
            withTimeout(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                    .set(fields, com.google.firebase.firestore.SetOptions.merge())
                    .await()
            }
        }.onFailure { t ->
            if (t is kotlinx.coroutines.CancellationException &&
                t !is kotlinx.coroutines.TimeoutCancellationException
            ) throw t
            Log.w(TAG, "unlock state merge failed: ${t.message}")
        }
    }

    /**
     * v1.23.23 HONEST POWER FEEDBACK (kid side): publish the LAST refusal
     * this phone's ~15-min power re-assert hit into THIS phone's device doc
     * (merge) — the owner's AdminHealthCard reads it on the 60 s device
     * refresh, so a ROM-level refusal (or a dead device admin) is visible
     * from a distance without sending anything. The mergeUnlockState shape:
     * never throws, best-effort. [err] = null / blank CLEARS the fields (a
     * re-assert that finally applied cleanly wipes the old refusal away).
     */
    suspend fun mergePowerErr(deviceId: String, err: String?) {
        val clean = err?.trim().orEmpty()
        val fields: Map<String, Any?> = if (clean.isEmpty()) {
            mapOf(
                "powerErr" to "",
                "powerErrAt" to com.google.firebase.firestore.FieldValue.delete(),
            )
        } else {
            mapOf(
                "powerErr" to clean.take(120),
                "powerErrAt" to System.currentTimeMillis(),
            )
        }
        // Round 2 fix (fbcore#8): bounded (the F-3 discipline) — this refusal
        // report runs inside AdminPowers' every-tick ensure chain with no
        // caller ceiling; a stalled channel parked the tick (the F-1 disease).
        // Best-effort shape kept: the deadline lands as a logged skip, the
        // next tick re-reports; external cancellation still propagates.
        runCatching {
            withTimeout(SIGNAL_RPC_BOUND_MS) {
                fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)
                    .set(fields, com.google.firebase.firestore.SetOptions.merge())
                    .await()
            }
        }.onFailure { t ->
            if (t is kotlinx.coroutines.CancellationException &&
                t !is kotlinx.coroutines.TimeoutCancellationException
            ) throw t
            Log.w(TAG, "power err merge failed: ${t.message}")
        }
    }

    /**
     * Kid side: wipe the consumed PIN out of a set_password signal doc the
     * moment it was applied (the message field carried the new unlock PIN —
     * it must not linger in the cloud any longer than the command needs).
     */
    suspend fun clearSignalMessageField(signalId: String): Result<Unit> = runCatching {
        // v1.23.48 (audit F-13 leftover): bounded at the source — both
        // set_password scrub callers already wrap this in
        // withTimeoutOrNull(4 s) (audit F-25), but a FUTURE caller that
        // forgets the wrap would reintroduce the exact stall-doctrine gap
        // F-13 closed on the six RPCs (an unbounded .await() parking a
        // signal-handler coroutine forever on a stalled channel).
        withTimeout(SIGNAL_RPC_BOUND_MS) {
            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)
                .set(mapOf("message" to ""), com.google.firebase.firestore.SetOptions.merge())
                .await()
        }
    }

    companion object {
        private const val TAG = "FirestoreRepository"

        /** v1.23.33 (audit M-06): a signal doc younger than this is never
         *  taken by a clearPrevious* sweep — the kid's two-step photo upload
         *  (front, then back) needs the window. */
        private const val CAPTURE_SWEEP_GRACE_MS = 3 * 60_000L

        /** v1.23.37 (signals-path stall train): deadline for one /signals
         *  command-path write — chosen to fit inside EVERY existing caller
         *  budget (the capture/reports/realtime wake paths all wrap
         *  sendSignal in 10 s). See the stall-guard block near the top of
         *  this class for the why. */
        private const val SIGNAL_RPC_BOUND_MS = 8_000L
    }
}
