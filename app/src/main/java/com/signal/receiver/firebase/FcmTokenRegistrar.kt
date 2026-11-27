package com.signal.receiver.firebase

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages the FCM registration token: get it, persist it locally, push it to
 * Firestore (under devices/{deviceId}) so the push backends (the Worker's
 * devices mirror + /api/send — Round 2 fix, fbcore#12: this line still named
 * the long-gone Cloud Function) can address this device by deviceId.
 *
 * FCM token lifecycle (v1.22.23 audit rewrite):
 *  - The old raw-TCP probe to mtalk.google.com:5228 is GONE — FCM token
 *    generation rides HTTPS/443 through Play Services, so the probe could
 *    only ever produce false negatives (carrier / campus / VPN networks
 *    that filter 5228 while 443 is wide open) and permanently sentenced
 *    real phones to the dead "direct_" placeholder = late or no push.
 *  - On physical devices with Play Services available, the real token is
 *    fetched directly with a 10 s ceiling. A phone that has NO real token
 *    yet (blank / "direct_" placeholder) retries on every presence tick
 *    (~15 min), as before; a HEALTHY cached token's rotation re-check is
 *    throttled to once per REAL_TOKEN_RECHECK_MS (6 h, v1.23.77 A-4).
 *    (Round 2 fix, fbcore#13: this bullet still claimed every failure
 *    retries on the next tick — a failed re-verify of a healthy token
 *    also waits out the 6 h stamp gate.)
 *  - True emulators (goldfish/ranchu/vbox fingerprints only — NOT
 *    "test-keys", which countless budget MediaTek/Unisoc phones and
 *    custom ROMs carry on RELEASE builds) quietly stay on the placeholder.
 */
class FcmTokenRegistrar(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val firestoreRepository: FirestoreRepository,
) {
    private val tag = "FcmTokenRegistrar"
    private val fcm: FirebaseMessaging by lazy { FirebaseMessaging.getInstance() }

    /**
     * v1.23.77 (deep-audit A-4 / STO-05 throttle): the registrar's stamp
     * for "when did we last ATTEMPT the real-FCM-token fetch". A dedicated
     * tiny SharedPreferences file (the same pattern as bridge_telemetry);
     * commit() on purpose — synchronous, the stamp must be on disk before
     * the next presence tick's pass can read it.
     */
    private val gatePrefs by lazy {
        context.getSharedPreferences("fcm_token_gate", Context.MODE_PRIVATE)
    }

    /**
     * v1.23.33 (audit L-07 + L-08): the registrar is now a serialized
     * section. Two parallel passes on a phone with a BLANK deviceId used to
     * both mint a random id and register the LOSER's doc (duplicate device
     * docs, split identity); and a presence tick racing a token rotation
     * could read the OLD token and publish it back over the fresh one
     * (<=15 min of dead-token pushes, self-healing but wrong). One caller
     * at a time now — the second entrant re-reads the store under the lock.
     */
    private val regMutex = Mutex()

    /**
     * Make sure we have a locally-cached token, persisted, and published to
     * Firestore. Safe to call repeatedly.
     *
     * v1.18.0 (audit N1) — the "direct_" placeholder rules:
     *   - It is kept ONLY inside the local settings (marks "real token
     *     still missing — retry every pass").
     *   - It is NEVER published to the device doc anymore: the doc gets an
     *     EMPTY fcmToken instead, which both push backends already treat as
     *     "deferred" (202, left for catch-up). The old behavior published the
     *     dead placeholder FOREVER, and every heartbeat re-published it right
     *     after the backends cleared it.
     *   - A failed real fetch no longer sets a PERMANENT latch: the next
     *     presenceTick (~15 min) retries, so a phone that missed Google at
     *     install time recovers by itself.
     *
     * @param force if true, bypass the local cache and re-fetch (used after boot).
     */
    suspend fun ensureRegistered(force: Boolean = false): Result<String> =
        regMutex.withLock { ensureRegisteredLocked(force) }

    private suspend fun ensureRegisteredLocked(force: Boolean): Result<String> = runCatching {
        val settings = settingsStore.data.first()

        // 1. Ensure device ID is determined and persisted first
        val deviceId = ensureDeviceId(settings.deviceId)
        if (settings.deviceId.isBlank()) {
            settingsStore.setDeviceId(deviceId)
        }

        // 2. Fetch or reuse FCM token safely.
        //    A "direct_" placeholder means the REAL FCM token was never
        //    obtained (emulator, or a slow-network moment at install time).
        //    Retry the real fetch on EVERY pass — a real phone recovers the
        //    instant-push channel as soon as the network allows it, while an
        //    emulator quietly stays on the placeholder forever.
        val cached = settings.fcmToken
        var token = cached
        val needsRealToken = force || token.isBlank() || token.startsWith("direct_")
        // v1.23.73 (audit STO-05): a REAL cached token is re-verified on
        // every pass too. A rotation that happened while the process was
        // dead (vivo/Honor swipe-kill — onNewToken cannot fire without a
        // process) left a dead-but-valid-LOOKING cached token that this
        // needsRealToken gate never re-fetched: every push 404'd against it
        // and the phone stayed unreachable until a reboot or reinstall.
        // fcm.token is Play-Services-cached (no network in the common
        // case), the 10 s ceiling bounds the rare slow path, and a changed
        // token flows into the tokenChanged re-publish below. Failure keeps
        // the cached value — the next pass retries.
        val isEmulator = isProbablyEmulator()
        val playServicesAvailable = runCatching {
            com.google.android.gms.common.GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) == com.google.android.gms.common.ConnectionResult.SUCCESS
        }.getOrDefault(false)
        val canFetchReal = !isEmulator && playServicesAvailable

        // v1.23.77 (deep-audit A-4 / STO-05 throttle): the v1.23.73
        // re-verify above ran on EVERY pass — several presence ticks an
        // hour, each a Play-Services round trip with a 10 s ceiling, which
        // on GMS-poor phones (Huawei / Honor: GMS present but slow)
        // stretched every single tick. A healthy REAL cached token is now
        // re-verified at most once per REAL_TOKEN_RECHECK_MS (6 h);
        // needsRealToken (force / blank / direct_ placeholder) still
        // re-fetches on every pass — a phone that never obtained a real
        // token must keep retrying, exactly the v1.18.0 semantics. Every
        // attempted fetch stamps the clock (see below), so a FAILED
        // re-verify also waits out the 6 h — failure keeps the cached
        // value per STO-05, and the placeholder path is unaffected because
        // needsRealToken bypasses the stamp gate entirely.
        // Round 2 fix (fbcore#14): the gate stamp is read on Dispatchers.IO —
        // ensureRegistered also runs on Main (the app-resume presenceTick
        // path rides MainActivity's lifecycleScope), and a SharedPreferences
        // first-load read is disk I/O (StrictMode violation / ANR class).
        val lastRealCheckAt = withContext(Dispatchers.IO) {
            gatePrefs.getLong(KEY_LAST_REAL_TOKEN_CHECK_AT, 0L)
        }
        val realRecheckDue = canFetchReal &&
            System.currentTimeMillis() - lastRealCheckAt >=
            REAL_TOKEN_RECHECK_MS

        if (needsRealToken || realRecheckDue) {
            if (canFetchReal) {
                // v1.22.23 (audit): no 5228 pre-probe anymore — just TRY the
                // real fetch with a timeout. v1.18.0 (N1) semantics keep:
                // no permanent latch, one failure means "try again on the
                // next pass" (presenceTick every ~15 min).
                //
                // v1.23.77 (deep-audit A-4): stamp the ATTEMPT time before
                // the fetch — success AND failure both count, so a failed
                // or timed-out re-verify of a healthy cached token also
                // waits out REAL_TOKEN_RECHECK_MS instead of stretching
                // every tick.
                // Round 2 fix (fbcore#14): the stamp write rides Dispatchers.IO
                // too (same Main-thread caller class as the read above);
                // commit() stays synchronous ON that IO thread, so the A-4
                // ordering guarantee (stamp on disk BEFORE the fetch starts)
                // is preserved unchanged.
                withContext(Dispatchers.IO) {
                    gatePrefs.edit()
                        .putLong(KEY_LAST_REAL_TOKEN_CHECK_AT, System.currentTimeMillis())
                        .commit()
                }
                try {
                    val t = withTimeoutOrNull(10_000L) { fcm.token.await() }
                    if (!t.isNullOrBlank()) {
                        settingsStore.setFcmToken(t)
                        token = t
                    }
                } catch (e: Exception) {
                    Log.w(tag, "FCM token fetch failed this pass (${e.message}) — retrying next heartbeat.")
                }
            }
            // Emulator, Play Services missing, fetch failure or timeout: keep
            // the internal placeholder marker and retry next pass.
            if (token.isBlank()) {
                token = "direct_${deviceId}"
                settingsStore.setFcmToken(token)
            }
        }

        // 3. Register device with Firestore.
        //    Also re-publish whenever the token CHANGED in this pass — the
        //    placeholder→real transition (or a rotation) must reach the
        //    device doc, or the push backends would keep addressing a dead
        //    token while the phone believes itself fully registered.
        val tokenChanged = token != settings.fcmToken
        if (!settings.fcmRegistered || force || tokenChanged) {
            // v1.18.0 (N1): publish the SAFE value — a "direct_…" placeholder
            // is dead by definition (it was never issued by Google); writing
            // it to the doc made every push fail against it and the
            // dead-token-clearing backends fight the heartbeat in a loop.
            // An empty fcmToken is the designed "no token yet" state.
            val publishToken = if (token.startsWith("direct_")) "" else token
            val device = DeviceInfo(
                deviceId = deviceId,
                deviceName = settings.deviceName,
                fcmToken = publishToken,
                ownerUid = settings.ownerUid,
            )
            firestoreRepository.registerDevice(device).fold(
                onSuccess = {
                    settingsStore.setFcmRegistered(true)
                    settingsStore.setFcmError("")
                },
                onFailure = {
                    Log.w(tag, "Firestore device registration failed: ${it.message}")
                    settingsStore.setFcmError("Firestore: ${it.message}")
                }
            )
        }
        token
    }

    private fun isProbablyEmulator(): Boolean {
        // v1.22.23 (audit): the "test-keys" checks (Build.TAGS and
        // FINGERPRINT) are REMOVED — countless budget MediaTek/Unisoc
        // phones, custom ROMs and some Chinese OEM release builds carry
        // test-keys, and the old check permanently banned them from the
        // real FCM token (silent "direct_" placeholder forever = the
        // "notification arrives late on some phones" field report). The
        // generic model/product "sdk" substring checks are gone too
        // ("google_sdk"/"android sdk" remain — those are emulator-only).
        // What survives are fingerprints NO real phone hardware has.
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val brand = Build.BRAND.lowercase()
        val device = Build.DEVICE.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val board = Build.BOARD.lowercase()

        return fp.startsWith("generic")
                || fp.startsWith("unknown")
                || model.contains("google_sdk")
                || model.contains("emulator")
                || model.contains("android sdk")
                || brand.startsWith("generic")
                || device.startsWith("generic")
                || device.contains("vsoc")
                || device.contains("emulator")
                || product.contains("emulator")
                || product.contains("cf_")
                || product.contains("cutf")
                || product.contains("vbox")
                || hardware.contains("goldfish")
                || hardware.contains("ranchu")
                || hardware.contains("cutf")
                || hardware.contains("vsoc")
                || board.contains("cutf")
                || board.contains("goldfish")
                || board.contains("vsoc")
    }

    /** Called by FcmService.onNewToken — re-publish.
     *  v1.23.33 (audit L-08): the writes AND the re-publish run under the
     *  same mutex as every tick pass, so no pass can wedge a stale token
     *  between them (Mutex is non-reentrant — this calls the Locked body
     *  directly, never ensureRegistered()). */
    suspend fun onNewToken(token: String) = regMutex.withLock {
        settingsStore.setFcmToken(token)
        settingsStore.setFcmRegistered(false) // force a re-publish
        ensureRegisteredLocked(force = true)
    }

    private suspend fun ensureDeviceId(existing: String): String {
        if (existing.isNotBlank()) return existing
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID,
            )
        }.getOrNull()?.trim().orEmpty()
        val new = if (androidId.isNotEmpty()) "dev_$androidId" else Extensions.newDeviceId()
        settingsStore.setDeviceId(new)
        return new
    }

    companion object {
        /** v1.23.77 (deep-audit A-4 / STO-05): how often a healthy REAL
         *  cached token is re-verified against Play Services (the rotation
         *  check) instead of on every presence-tick pass. */
        private const val REAL_TOKEN_RECHECK_MS = 6 * 60 * 60 * 1000L

        /** v1.23.77 (deep-audit A-4): prefs key of the last attempted
         *  real-token fetch time (fcm_token_gate file). */
        private const val KEY_LAST_REAL_TOKEN_CHECK_AT = "lastRealTokenCheckAt"
    }
}
