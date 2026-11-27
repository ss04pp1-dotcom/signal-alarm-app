package com.signal.receiver.location

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

class LocationService : LifecycleService() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var isTracking = false

    /** v1.23.57 (full audit K-4): the signal this session serves — for the
     *  late-SecurityException failure path inside startTracking. */
    private var activeSignalId: String? = null
    private val TAG = "LocationService"
    private var wakeLock: PowerManager.WakeLock? = null

    /** v1.22.3 (audit H7): throttle/cap bookkeeping — see [shouldUpload]. */
    private var lastUploaded: Location? = null
    private var lastUploadAtMs = 0L
    private var sessionStartElapsedMs = 0L

    // v1.23.12 (audit 5): FIX-INDEPENDENT session-cap timer. The cap used to
    // be checked ONLY inside the location callback — no fix, no check:
    // indoors / airplane mode / GPS cold start left the FGS + GNSS
    // registration + wake lock running indefinitely. This handler Runnable
    // fires the same stopFromRemote() at the cap regardless of fixes, and is
    // re-armed whenever a session (re)starts — including an owner RE-TAP,
    // which now resets the clock instead of inheriting the old budget.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val capRunnable = Runnable {
        Log.i(TAG, "Tracking session cap (${SESSION_CAP_MS / 60_000} min) reached — stopping")
        stopFromRemote()
    }

    private fun armCapTimer() {
        mainHandler.removeCallbacks(capRunnable)
        mainHandler.postDelayed(capRunnable, SESSION_CAP_MS)
    }

    // Round 2 fix (monitor#2): NO-FIX WATCHDOG + LAST-KNOWN FALLBACK. The
    // upload throttle's stationary heartbeat (UPLOAD_MAX_GAP_MS) and the
    // session cap above both only ever fired from code that a FIX reaches
    // (or the 60-min cap timer). Toggle the system location provider OFF
    // mid-run (kid pulls the quick-settings tile) and fixes stop silently:
    // the wake lock lapses after its 10 min (v1.22.14 refresh-on-fix design
    // — by design), but for up to an HOUR the owner's map went silent with
    // the FGS alive and no honest "last known" point. This cheap periodic
    // check detects GPS silence and re-publishes the fused provider's
    // cached lastLocation at the same 2-min heartbeat cadence, so the
    // owner keeps seeing the phone's last real position until fixes
    // resume (or the cap stops the session). [lastFixAtElapsedMs] is
    // Main-only state, like every other throttle field here.
    private var lastFixAtElapsedMs = 0L
    private var lastFallbackAtMs = 0L

    // Round 2 fix (compile): the Runnable posts ITSELF from inside its own
    // initializer — without an explicit type the K2 checker hits a
    // recursive-inference dead end on this self-reference.
    private val noFixRunnable: Runnable = Runnable {
        if (!isTracking) return@Runnable
        val now = SystemClock.elapsedRealtime()
        val silence = now - lastFixAtElapsedMs
        if (silence >= UPLOAD_MAX_GAP_MS && now - lastFallbackAtMs >= UPLOAD_MAX_GAP_MS) {
            lastFallbackAtMs = now
            publishLastKnownFallback()
        }
        mainHandler.postDelayed(noFixRunnable, NO_FIX_CHECK_MS)
    }

    private fun armNoFixWatchdog() {
        mainHandler.removeCallbacks(noFixRunnable)
        mainHandler.postDelayed(noFixRunnable, NO_FIX_CHECK_MS)
    }

    companion object {
        private const val NOTIF_ID = 2001

        /** v1.22.3 (audit H7): tracking session ceiling — 60 minutes. */
        private const val SESSION_CAP_MS = 60 * 60_000L

        /** v1.22.3 (audit H7): minimum time between two Firestore writes. */
        private const val UPLOAD_MIN_INTERVAL_MS = 10_000L

        /** v1.22.3 (audit H7): minimum movement (meters) to re-publish. */
        private const val UPLOAD_MIN_MOVE_M = 25f

        /** v1.22.3 (audit H7): stationary heartbeat — a still-alive write
         *  even when the phone has not moved. */
        private const val UPLOAD_MAX_GAP_MS = 120_000L

        /** v1.23.30: a cached fix older than this is NOT published as the
         *  session's opening point (2 h — a school-day-old cache is still
         *  a useful "last known", a yesterday cache is a lie; the live GPS
         *  stream refines either way). */
        private const val SEED_MAX_AGE_MS = 2 * 60 * 60_000L

        /** Round 2 fix (monitor#2): how often the no-fix watchdog looks at
         *  the GPS silence clock while a session runs (cheap Main-handler
         *  tick; the fallback itself publishes at most once per
         *  UPLOAD_MAX_GAP_MS). */
        private const val NO_FIX_CHECK_MS = 60_000L

        /**
         * Live reference to the running service instance (same process).
         * Lets SignalHandler stop tracking WITHOUT having to start the service
         * again — starting a service from the FCM background path throws
         * IllegalStateException on Android 8+, which the old code silently
         * swallowed (meaning remote tracking could never be stopped).
         */
        @Volatile
        var instance: LocationService? = null
            private set
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(locationResult: LocationResult) {
            super.onLocationResult(locationResult)
            val location: Location? = locationResult.lastLocation
            if (location == null) return
            // v1.22.14 (audit): refresh the wake lock on every fix. It was
            // acquired ONCE with a 10-min cap while the session cap is 60
            // minutes — after minute 10 the CPU could doze mid-session on
            // aggressive ROMs and the Firestore upload writes stalled
            // until the next wake. acquireWakeLock() early-returns while
            // still held, so this is a no-op until the lock is about to
            // expire; when GPS stops flowing the lock then lapses naturally
            // instead of being held for the whole hour.
            acquireWakeLock()
            // Round 2 fix (monitor#2): every fix pushes the no-fix
            // watchdog's silence clock forward.
            lastFixAtElapsedMs = SystemClock.elapsedRealtime()
            // v1.22.3 (audit M/privacy): GPS coordinates used to go to
            // logcat on every fix — a parental-monitoring app leaking the
            // child's live position to any attached log reader. Never again.
            // v1.22.3 (audit H7): session cap — a forgotten start_location
            // used to run HIGH_ACCURACY GPS + a Firestore write per fix for
            // an UNLIMITED time (battery + quota drain). One hour is far
            // beyond any real tracking need; after that the service stops
            // itself exactly like a remote STOP.
            if (SystemClock.elapsedRealtime() - sessionStartElapsedMs > SESSION_CAP_MS) {
                Log.i(TAG, "Tracking session cap (${SESSION_CAP_MS / 60_000} min) reached — stopping")
                stopFromRemote()
                return
            }
            if (!shouldUpload(location)) return
            lastUploaded = location
            lastUploadAtMs = SystemClock.elapsedRealtime()
            // v1.23.33 (kid ANR batch): this per-fix coroutine used to
            // resume on the service's DEFAULT (Main) dispatcher — every
            // 2-3 s fix for up to an hour re-ran the DataStore read, the
            // Firestore write resume and the catch-up sweep on Main. IO
            // now; the fused callback above stays on Main (cheap gate
            // checks only).
            lifecycleScope.launch(Dispatchers.IO) {
                val app = (application as SignalApp)
                val settings = app.settingsStore.data.first()
                // v1.22.3 (audit H5 family): bounded write — offline this
                // coroutine used to pile up one per 3 s fix, forever.
                // v1.23.60 (RT-E): 15 s -> 25 s — updateLocation now runs
                // direct (8 s inner bound) then the dev-bridge fallback
                // (~14 s worst case) INSIDE this ceiling, so a black-holed
                // gRPC channel no longer freezes the owner's map mid-track.
                val wrote = withTimeoutOrNull(25_000L) {
                    app.firestoreRepository.updateLocation(
                        settings.deviceId, location.latitude, location.longitude
                    )
                }
                // v1.22.16 SIGNAL SWEEP. Field report: a location_start sat
                // "Sent — waiting…" on the owner's screen while THIS service
                // was provably alive (the GPS writes above kept landing) —
                // the kid's FCM push was not delivered AND the fallback
                // snapshot listener was wedged/detached at that moment, so
                // the pending command was only recovered by the ~15-min
                // heartbeat. But a SUCCESSFUL Firestore write here proves
                // both the process AND the request-path network are healthy
                // — so sweep the missed-signal queue right now. catchUp is
                // a plain get() (not the watch stream), throttled to one
                // run per 4 min, dedupe- and terminal-status-protected: the
                // exact same safety the heartbeat sweep already has.
                if (wrote?.isSuccess == true) {
                    runCatching {
                        com.signal.receiver.firebase.SignalsListener.catchUp(app)
                    }.onFailure {
                        Log.w(TAG, "post-fix signal sweep failed: ${it.message}")
                    }
                }
            }
        }
    }

    /**
     * v1.22.3 (audit H7): upload throttle — write a fix to Firestore only
     * when it is BOTH at least [UPLOAD_MIN_INTERVAL_MS] after the previous
     * write AND the phone moved at least [UPLOAD_MIN_MOVE_M] since it…
     * EXCEPT the [UPLOAD_MAX_GAP_MS] heartbeat, which confirms the tracker
     * is still alive even for a stationary phone. A forgotten tracking
     * session on a desk used to cost ~20-30 writes/min for nothing; now a
     * stationary phone costs one write per 2 minutes and a driving phone at
     * most 6/min (the 10 s floor).
     */
    private fun shouldUpload(loc: Location): Boolean {
        val last = lastUploaded ?: return true
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastUploadAtMs
        if (elapsed >= UPLOAD_MAX_GAP_MS) return true
        return elapsed >= UPLOAD_MIN_INTERVAL_MS && last.distanceTo(loc) >= UPLOAD_MIN_MOVE_M
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == "ACTION_STOP_LOCATION") {
            stopFromRemote()
            return START_NOT_STICKY
        }

        // v1.23.33 (audit L-56): a START_STICKY restart delivers a NULL
        // intent — the old path then began a FRESH tracking session with a
        // full 60-minute budget that nobody asked for (every process kill
        // by a battery manager doubled the session). Go through the
        // foreground gate once (clears any pending startForeground
        // contract) and stop.
        if (intent == null) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), 0)
            stopSelf()
            return START_NOT_STICKY
        }

        val signalId = intent.getStringExtra("signalId")

        // CRITICAL (Android 14+): starting a LOCATION-type foreground service
        // while location permission is revoked throws SecurityException and
        // crashes the app. Check first and fail gracefully instead.
        if (!hasLocationWhileInUse()) {
            onPermissionMissing(signalId)
            return START_NOT_STICKY
        }

        // The gate ALWAYS calls startForeground() (typed, or the dataSync
        // fallback) — this satisfies the startForegroundService() contract on
        // every Android version, so no path out of onStartCommand can crash
        // the app with "did not then call Service.startForeground()".
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
        )
        if (!entered) {
            // Rejected — typically Android 14's while-in-use enforcement when
            // the trampoline activity could not come to the foreground and
            // "Allow all the time" (background location) was not granted.
            val reason = if (hasBackgroundLocation())
                "location_fgs_blocked"
            else
                "location_allow_all_the_time_missing"
            reportFailure(signalId, reason)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        // v1.23.57 (full audit K-4): remember the signal this session serves
        // so startTracking's late SecurityException can fail it honestly.
        activeSignalId = signalId
        startTracking()

        return START_STICKY
    }

    /** Called via the STOP action, from the UI, or remotely via SignalHandler. */
    fun stopFromRemote() {
        stopTracking()
        releaseWakeLock()
        stopSelf()
    }

    private fun onPermissionMissing(signalId: String?) {
        val app = SignalApp.get(this)
        app.notificationHelper.showPermissionProblemNotification("location")
        if (signalId != null) {
            app.appScope.launch {
                withTimeoutOrNull(8_000L) {
                    app.firestoreRepository.markSignalFailed(
                        signalId, "location_permission_missing"
                    )
                }
            }
        }
        // We were started with startForegroundService, so startForeground()
        // MUST run before we stop — otherwise Android crashes the whole app.
        ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
        )
        stopSelf()
    }

    private fun hasBackgroundLocation(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    /** Tell the sender the command failed so they stop waiting. */
    private fun reportFailure(signalId: String?, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper
        // (which also owns the null-id no-op).
        SignalApp.get(this).reportSignalFailure(signalId, reason)
    }

    private fun hasLocationWhileInUse(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun startTracking() {
        if (isTracking) {
            // v1.23.12 (audit 5): a RE-TAP of track while a session is live
            // is a NEW session — the old early-return kept the ORIGINAL
            // 60-min cap budget, so an owner who re-tapped at minute 59 lost
            // tracking a minute later while believing it was live. Reset the
            // clock + throttle state and re-arm the cap timer; the location
            // registration itself is already running and needs no rebind.
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            lastUploaded = null
            lastUploadAtMs = 0L
            armCapTimer()
            // Round 2 fix (monitor#2): a re-tap is a NEW session for the
            // no-fix watchdog too — fresh silence clock, fresh fallback
            // budget.
            lastFixAtElapsedMs = SystemClock.elapsedRealtime()
            lastFallbackAtMs = 0L
            armNoFixWatchdog()
            return
        }
        // v1.23.47 (full-project audit F-29): request interval 3 s -> 10 s
        // (min 2 s -> 5 s). The upload floor has been 10 s + 25 m movement
        // since forever — a 3 s HIGH_ACCURACY GPS request burned 3-5x the
        // battery for fixes that were throttled away before anyone saw
        // them. The 60-minute session cap and the owner's Live Tracking
        // card are unaffected (they read the uploaded fixes, not the
        // sensor rate).
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 10_000)
            .setMinUpdateIntervalMillis(5_000)
            .build()

        try {
            fusedLocationClient.requestLocationUpdates(
                locationRequest,
                locationCallback,
                Looper.getMainLooper()
            )
            isTracking = true
            // v1.22.3 (audit H7): fresh session clock + clean throttle state
            // — a RESTART (owner re-tapped track) must not inherit the
            // previous session's cap budget or stale "last uploaded" fix.
            // v1.23.12: [armCapTimer] makes the cap fix-independent too.
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            lastUploaded = null
            lastUploadAtMs = 0L
            armCapTimer()
            // Round 2 fix (monitor#2): arm the no-fix watchdog on a fresh
            // registration — the silence clock starts now; the seed below
            // covers the opening point until the first real fix lands.
            lastFixAtElapsedMs = SystemClock.elapsedRealtime()
            lastFallbackAtMs = 0L
            armNoFixWatchdog()
            // v1.23.30 INSTANT SEED (the Find Hub lesson): publish the
            // fused provider's CACHED lastLocation the moment the session
            // starts, instead of waiting for the first HIGH_ACCURACY fix —
            // indoors / cold GPS that first fix can take 30 s to never,
            // while the owner's map sat empty. Google's Find Hub shows a
            // stored recent location for exactly this reason; now the
            // owner's map gets an approximate point within seconds and
            // the live GPS stream refines it when fixes start landing.
            // The seed deliberately does NOT touch the upload-throttle
            // state (lastUploaded stays null — the first REAL fix still
            // publishes immediately), and a stale cache (> 2 h) is
            // skipped: better an honest empty map than yesterday's point.
            seedFromLastLocation()
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing location permissions", e)
            // v1.23.57 (full audit K-4): the permission vanished between
            // onStartCommand's check and this call (revoked mid-flight, or an
            // Android-14 while-in-use refusal on an OEM ROM) — the old path
            // only logged, leaving a foreground "Live Location Active"
            // service running forever, tracking nothing. Fail the signal and
            // stop, exactly like every other early-exit here.
            reportFailure(activeSignalId, "location_permission_missing")
            isTracking = false
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun stopTracking() {
        if (!isTracking) return
        mainHandler.removeCallbacks(capRunnable)
        // Round 2 fix (monitor#2): the no-fix watchdog dies with the session.
        mainHandler.removeCallbacks(noFixRunnable)
        // Round 2 fix (monitor#5): with the Google Play services process
        // dead mid-session this binder call throws (DeadObjectException)
        // and used to CRASH stopFromRemote()/onDestroy — leaving the FGS +
        // its notification alive. Best-effort removal, like every other
        // GMS call in this file.
        runCatching { fusedLocationClient.removeLocationUpdates(locationCallback) }
        isTracking = false
    }

    /**
     * Round 2 fix (monitor#2): the no-fix watchdog's publish half — one
     * bounded best-effort write of the fused provider's cached lastLocation
     * (same age cap, IO hop and 25 s write bound as the seed). Never
     * throws, never touches the fix-path throttle state (dedupe happens on
     * the Main-side [lastFallbackAtMs] stamp), never refreshes the wake
     * lock (GPS silence must let it lapse — the v1.22.14 design).
     */
    private fun publishLastKnownFallback() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val cached = fusedLocationClient.lastLocation.await()
                if (cached == null) return@runCatching
                val ageMs = System.currentTimeMillis() - cached.time
                if (ageMs > SEED_MAX_AGE_MS) {
                    Log.d(TAG, "no-fix fallback: cached fix ${ageMs / 60_000} min old — skipped")
                    return@runCatching
                }
                val app = (application as SignalApp)
                val settings = app.settingsStore.data.first()
                val wrote = withTimeoutOrNull(25_000L) {
                    app.firestoreRepository.updateLocation(
                        settings.deviceId, cached.latitude, cached.longitude
                    )
                }
                Log.i(
                    TAG,
                    "no-fix fallback published (GPS silent, cache age ${ageMs / 60_000} min, wrote=${wrote?.isSuccess})"
                )
            }.onFailure {
                Log.d(TAG, "no-fix fallback skipped: ${it.message}")
            }
        }
    }

    /**
     * v1.23.30: one bounded best-effort publish of the fused provider's
     * cached lastLocation at session start (see startTracking). Never
     * throws, never blocks the service, never touches the throttle state.
     */
    private fun seedFromLastLocation() {
        // v1.23.33 (kid ANR batch): same IO hop as the per-fix coroutine
        // (was the default Main dispatcher).
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val cached = fusedLocationClient.lastLocation.await()
                if (cached == null) {
                    Log.d(TAG, "seed: no cached fix — waiting for GPS")
                    return@runCatching
                }
                val ageMs = System.currentTimeMillis() - cached.time
                if (ageMs > SEED_MAX_AGE_MS) {
                    Log.d(TAG, "seed: cached fix ${ageMs / 60_000} min old — skipped")
                    return@runCatching
                }
                val app = (application as SignalApp)
                val settings = app.settingsStore.data.first()
                val wrote = withTimeoutOrNull(25_000L) {
                    app.firestoreRepository.updateLocation(
                        settings.deviceId, cached.latitude, cached.longitude
                    )
                }
                Log.i(
                    TAG,
                    "seed published (age ${ageMs / 1000}s, wrote=${wrote?.isSuccess})"
                )
            }.onFailure {
                Log.d(TAG, "seed skipped: ${it.message}")
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::LocationService",
        ).apply { acquire(10 * 60_000L) /* 10 min cap, refreshed on restart */ }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    override fun onDestroy() {
        stopTracking()
        releaseWakeLock()
        instance = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // v1.23.70 (audit #10 — STEALTH): was "Location Tracking" /
            // "Tracking device location" + a "Live Location Active —
            // Transmitting location..." notification — the KID read the
            // service's purpose right off the shade. Now the same neutral
            // system-service voice the CallRec/Camera/Audio services use
            // (re-creating the channel id updates the label in place).
            val channel = NotificationChannel(
                "location_tracking",
                "Background Updates",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the app's data up to date"
                setSound(null, null)
                enableVibration(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Round 2 fix (monitor#6): a ROM NotificationManager hiccup on
            // createNotificationChannel() used to crash onCreate — the
            // service then never reached startForeground either, tripping
            // the startForegroundService contract on top. The channel is a
            // cache; a refused create keeps the previous one.
            runCatching { nm.createNotificationChannel(channel) }
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, "location_tracking")
        .setContentTitle(getString(R.string.app_name))
        .setContentText("Keeping things up to date…")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
