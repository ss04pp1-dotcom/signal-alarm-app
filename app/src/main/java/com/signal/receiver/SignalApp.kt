package com.signal.receiver

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.signal.receiver.alarm.AlarmEngine
import com.signal.receiver.alarm.AlarmService
import com.signal.receiver.firebase.FcmTokenRegistrar
import com.signal.receiver.firebase.FirebaseAuthGate
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.firebase.PairingGate
import com.signal.receiver.firebase.ConnectivitySweeper
import com.signal.receiver.firebase.SignalsListener
import com.signal.receiver.notification.NotificationChannels
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.receiver.HeartbeatScheduler
import com.signal.receiver.storage.MediaKeyStore
import com.signal.receiver.storage.ProcessedSignalsStore
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.storage.SignalHistoryStore
import com.signal.receiver.util.CrashGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import com.signal.receiver.firebase.HeartbeatWorker
import com.signal.receiver.util.Presence
import java.util.concurrent.TimeUnit

/**
 * Application class — manual dependency injection container.
 *
 * Why no Hilt: Hilt adds ~150 KB to the release APK and a noticeable build-time
 * cost for what is, here, a flat object graph. Manual DI through the Application
 * keeps the build light and the wiring obvious, matching the project's
 * "lightweight" requirement.
 *
 * The container exposes singletons that survive for the lifetime of the
 * process. UI components reach them via [get] (or, in tests, can be swapped).
 */
class SignalApp : Application(), Configuration.Provider {

    // v1.23.18: CrashGuard.handler — an uncaught background failure is
    // RECORDED and the app keeps running instead of dying (see CrashGuard).
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashGuard.handler)

    /**
     * v1.22.5 (audit dedup): the six capture services (audio / live stream /
     * screenshot / camera / location / files) each carried a verbatim copy
     * of this "write the failure onto the signal doc" dance. One shared
     * implementation now; the services keep their thin private wrappers.
     * Same semantics as the copies: 8 s ceiling, best-effort, never throws.
     */
    fun reportSignalFailure(signalId: String?, reason: String) {
        val id = signalId ?: return
        appScope.launch {
            val direct = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                firestoreRepository.markSignalFailed(id, reason)
            }
            // v1.23.59 (RT-D): the bridge fallback — an honest failure must
            // reach the owner even when the Firestore channel is dead, or
            // the owner's status watcher burns its whole wait ceiling on a
            // phone that already gave up (the same reasoning that made the
            // realtime setStatus resilient in v1.23.54).
            if (direct == null || direct.isFailure) {
                runCatching { firestoreRepository.markSignalFailedViaBridge(id, reason) }
            }
        }
    }

    // --- Storage ---
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var historyStore: SignalHistoryStore
        private set
    lateinit var processedStore: ProcessedSignalsStore
        private set

    // --- Firebase ---
    lateinit var fcmRegistrar: FcmTokenRegistrar
        private set
    lateinit var firestoreRepository: FirestoreRepository
        private set
    lateinit var authGate: FirebaseAuthGate
        private set

    // --- v1.21.0 security hardening ---
    lateinit var pairingGate: PairingGate
        private set
    lateinit var mediaKeyStore: MediaKeyStore
        private set

    // --- Infrastructure ---
    lateinit var notificationHelper: NotificationHelper
        private set
    lateinit var permissionManager: PermissionManager
        private set
    lateinit var alarmEngine: AlarmEngine
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        // v1.23.18: crash diagnosis FIRST — every uncaught exception from
        // this point on (any thread) is written to a local report before
        // the previous handler (Crashlytics / system) runs, and any report
        // the previous process died writing is archived for Settings ->
        // App Health. Must precede everything that can throw.
        runCatching { CrashGuard.install(this) }
            .onFailure { Log.w(TAG, "CrashGuard install deferred: ${it.message}") }

        // v1.23.66 (restart-safe fast lane): seed the channel-stall memory
        // from disk BEFORE anything else can run a capture ladder. The
        // BD-NAT disease is permanent on the kid phone, but ROM battery
        // savers kill the process several times a day — without this seed
        // every new process's FIRST capture paid the full direct ladder
        // (45 s + kick + 20 s + bridge) on a channel the dead process had
        // already proven dead. The stamp ages out through the planner's
        // own 20-min window, so a healthy phone never fast-lanes on stale
        // history. Tiny prefs read/write, zero Firebase dependency — the
        // same callrec_state pattern, fire-and-forget saves.
        runCatching {
            val btPrefs = getSharedPreferences("bridge_telemetry", Context.MODE_PRIVATE)
            com.signal.receiver.util.BridgeTelemetry.installPersistence(
                loadStamp = { btPrefs.getLong("lastStallAt", 0L).takeIf { it > 0L } },
                saveStamp = { stamp -> btPrefs.edit().putLong("lastStallAt", stamp).apply() },
            )
        }.onFailure { Log.w(TAG, "stall-stamp persistence deferred: ${it.message}") }

        // Audit round (high, spine#4): restore the persisted clock-skew
        // offset BEFORE anything can run a stale-ring/stale-lock verdict.
        // On a phone with dead FCM (the exact class those guards judge)
        // SignalClock used to start un-anchored and fall back to the local
        // wall clock — a clock >10 min ahead made every fresh alarm/lock
        // look stale and the command was skipped permanently. The restored
        // offset keeps the guard's age math honest from the first millisecond;
        // the hook below keeps the persisted value fresh on every live
        // server sample (FCM sentTime, Worker Date header).
        runCatching {
            com.signal.receiver.util.SignalClockPersistence.restore(this)
            com.signal.receiver.util.SignalClock.onAnchorUpdated = { offsetMs ->
                com.signal.receiver.util.SignalClockPersistence.persistIfChanged(this, offsetMs)
            }
        }.onFailure { Log.w(TAG, "signal-clock persistence deferred: ${it.message}") }

        // v1.21.0: Firebase App Check — silent Play Integrity attestation on
        // release builds (permissive debug factory on debug builds so local
        // dev keeps working). Installed BEFORE anything else touches Firebase.
        // Tokens ride on every Worker call (X-Firebase-AppCheck); the Worker
        // verifies them (observation mode now, required after the
        // ENFORCE_APP_CHECK flip). No user action ever — see docs/SECURITY.md.
        runCatching {
            if (BuildConfig.DEBUG) {
                // The debug factory is debugImplementation-only — loaded
                // REFLECTIVELY so the release compile never needs the class
                // (and the release APK never contains it).
                val cls = Class.forName("com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory")
                val factory = cls.getMethod("getInstance").invoke(null)
                    as com.google.firebase.appcheck.AppCheckProviderFactory
                com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                    .installAppCheckProviderFactory(factory)
            } else {
                com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                    .installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
            }
        }.onFailure { Log.w(TAG, "App Check init deferred: ${it.message}") }

        // Storage first (no Firebase dep).
        settingsStore = SettingsStore(this)
        historyStore = SignalHistoryStore(this)
        processedStore = ProcessedSignalsStore(this)

        // Channels must be created BEFORE any notification can post.
        NotificationChannels(this).ensureChannels()

        // Infrastructure.
        notificationHelper = NotificationHelper(this, settingsStore)
        permissionManager = PermissionManager(this)
        alarmEngine = AlarmEngine(this, settingsStore)

        // Firebase.
        authGate = FirebaseAuthGate(this, settingsStore)
        firestoreRepository = FirestoreRepository(this, settingsStore)
        fcmRegistrar = FcmTokenRegistrar(this, settingsStore, firestoreRepository)
        pairingGate = PairingGate(com.google.firebase.auth.FirebaseAuth.getInstance(), settingsStore)
        mediaKeyStore = MediaKeyStore(this, settingsStore)

        // Disable automatic background topic sync to prevent hard failure exceptions on emulators
        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().isAutoInitEnabled = false
        }

        // Fire-and-forget: register token on launch + on lifecycle resume.
        // The registrar internally dedupes against the cached token.
        appScope.launch {
            try {
                startupChain()
            } catch (t: Throwable) {
                Log.w(TAG, "Startup chain deferred: ${t.message}")
            }
        }

        // v1.18.0 derived-key restore now lives inside startupChain()
        // (step 2) so it is ordered before the v1.21.0 pairing + key steps
        // on EVERY wake path, not just process start.

        // v1.23.82 (the push-wake round) — the receiver's delivery paths
        // are FCM-first: (1) the Worker's HIGH-priority FCM push carries
        // the full command payload the moment a signal is written (Google
        // Play Services holds that connection, not our process — the app
        // sleeps until a signal arrives); (2) SignalsListener's SPARSE
        // reconcile (bridge-first, the Worker's D1 inbox) rides every wake
        // path below (heartbeat ~15 min, connectivity regain, FCM
        // delivery, resume) as the safety net. The always-on Firestore
        // listener and the always-on 15 s/45 s pending poll are GONE — the
        // two loops that kept the process permanently warm and burned the
        // free plan's 50K daily reads on their own (2026-11-20).
        SignalsListener.ensureStarted(this)

        // v1.23.30 (kid build) — CONNECTIVITY-REGAIN SWEEP: the moment a
        // network comes back after a weak-link gap, run one presence tick
        // (catch-up + heartbeat + admin ensure) seconds after the link
        // returns instead of waiting for the ~15-min alarm. The
        // weak-network command-reception fix — see ConnectivitySweeper.
        runCatching { ConnectivitySweeper.ensureStarted(this) }
            .onFailure { Log.w(TAG, "Connectivity sweep deferred: ${it.message}") }

        // v1.19.1 — WORKER PAIRING LOOP: while this phone is NOT yet on the
        // shared account (a freshly installed kid phone), register + poll
        // the Cloudflare Worker pairing channel for the owner-delivered
        // account_link. Covers every wake path (any process entry creates
        // the Application first). Goes inert the moment the phone is
        // linked — and never runs anything on a phone that signs in via the
        // Account screen (owner build).
        com.signal.receiver.firebase.PairLinkPoller.ensureStarted(this)

        // v1.22.7 (stealth upgrade path): a kid phone that was set up on
        // v1.22.5 or earlier GRANTED POST_NOTIFICATIONS through the old
        // permission chain — and the v1.22.6 stealth change (never ask)
        // does nothing about that: on those upgraded phones every
        // foreground-service cover notification (link apply, camera, audio,
        // location, realtime) still lands in the shade. Android offers no
        // direct "ungrant", but API 33+ lets an app relinquish a permission
        // to take effect the next time its process is killed — which, on a
        // phone this app keeps alive through FGS + heartbeat + alarms, is
        // exactly the low-key moment we want (boot / OEM sweep / update).
        // Fresh installs never grant it, so this only ever fires on the
        // upgrade path; the siren is untouched (alarm audio stream) and the
        // FGS stack keeps running with its notifications simply not shown.
        if (com.signal.receiver.util.AppMode.KID &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                revokeSelfPermissionOnKill(android.Manifest.permission.POST_NOTIFICATIONS)
            }.onSuccess {
                Log.i(TAG, "kid stealth: POST_NOTIFICATIONS relinquished (takes effect on next process kill)")
            }.onFailure { Log.w(TAG, "kid stealth relinquish failed: ${it.message}") }
        }

        // Presence heartbeat: refresh lastSeen every ~15 min so the sender's
        // device list shows an honest Active / Seen state (the old build only
        // updated lastSeen at registration, so protected phones always looked
        // "Offline" even while online). KEEP policy → no duplicate scheduling
        // across process restarts. Completely invisible — no UI, no notification.
        runCatching {
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                Presence.WORK_NAME_HEARTBEAT,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<HeartbeatWorker>(
                    Presence.HEARTBEAT_INTERVAL_MINUTES,
                    TimeUnit.MINUTES,
                ).build(),
            )
        }.onFailure { Log.w(TAG, "Heartbeat scheduling failed: ${it.message}") }

        // Primary heartbeat driver: an exact AlarmManager alarm. WorkManager
        // alone gets deferred for hours by OEM battery killers (Xiaomi / Oppo
        // / Vivo) on phones that never open the app — this alarm is what keeps
        // the protected phone showing an honest "Active now" state.
        HeartbeatScheduler.scheduleNext(this)

        // Flush any audio uploads that were queued while the phone had no
        // network (see AudioService / PendingAudioWorker).
        com.signal.receiver.audio.PendingAudioWorker.enqueue(this)
    }

    /**
     * v1.22.23 (audit): the startup chain mutex — app open, MainActivity
     * resume, an FCM wake and the exact heartbeat alarm can all fire
     * startupChain within the same second on a cold start, and two parallel
     * chains used to race the DataStore read-modify-write steps (deviceId
     * creation, paired-flag transitions) with no happens-between. Every
     * caller now serializes here; the chain is idempotent, so a queued
     * second run is just a cheap no-op pass.
     */
    private val startupMutex = Mutex()

    /**
     * v1.21.0 STARTUP ORDER — the sequence itself is the security fix. Every
     * step is idempotent and deferred-safe; an offline first launch behaves
     * exactly like v1.20.4 and the next presence tick retries.
     *
     *  v1.22.23 (audit ordering fix): FCM registration moved to the FRONT
     *  (right after sign-in) — it is the step that CREATES this install's
     *  deviceId, and the old order read settings ONCE at the top, saw a
     *  BLANK deviceId on a fresh install, and skipped BOTH the kid pairing
     *  and the enc3 media-key fetch (their isNotBlank guards) until the
     *  next 15-min presence tick: a fresh kid phone stayed unpaired and
     *  every early capture downgraded to enc2/enc1. Settings are re-read
     *  AFTER registration so the fresh deviceId flows into the steps that
     *  need it. The whole chain holds [startupMutex].
     *
     *   1. silent sign-in (account session if linked; anonymous otherwise)
     *   2. restore the enc2 derived key from DataStore (no-op if absent)
     *   3. FCM registration — CREATES the deviceId (fresh installs), fetches
     *      the push token, writes the device doc
     *   4. re-read settings; KID FLAVOR + not yet paired: try /api/pair/token
     *      — 503 (the RULES_KID_READY rollout gate) and every other failure
     *      defers quietly; on success the session becomes { role:"kid", did }
     *   5. load THIS device's enc3 media key (memory -> Keystore-wrapped
     *      cache -> /api/key); fallback to enc2/enc1 writes meanwhile
     *   6. OWNER (full) FLAVOR: refresh ALL device keys (did=all) so the
     *      owner decodes every kid's enc3 payloads
     */
    private suspend fun startupChain() = startupMutex.withLock {
        authGate.silentSignIn()

        // (2) derived-key restore: quick local read, no network.
        val s0 = settingsStore.data.first()
        if (s0.mediaKeyB64.isNotBlank()) {
            runCatching {
                val bytes = java.util.Base64.getDecoder().decode(s0.mediaKeyB64)
                com.signal.receiver.util.PayloadCrypto.setDerivedKey(bytes)
            }.onFailure { Log.w(TAG, "Media key restore failed: ${it.message}") }
        }
        // v1.23.33 (audit L-90): the legacy constant-salt twin (decode
        // compat for enc2 blobs written before the account-bound salt).
        if (s0.mediaKeyLegacyB64.isNotBlank()) {
            runCatching {
                val bytes = java.util.Base64.getDecoder().decode(s0.mediaKeyLegacyB64)
                com.signal.receiver.util.PayloadCrypto.setLegacyDerivedKey(bytes)
            }.onFailure { Log.w(TAG, "Legacy media key restore failed: ${it.message}") }
        }
        // v1.23.46 (full-project audit F-15): the PRE-600K twins — the keys
        // this phone derived before the PBKDF2 iteration bump, stashed at
        // the last re-sign-in. Decode-only, same restore shape as above.
        com.signal.receiver.util.PayloadCrypto.setPre600Twins(
            s0.mediaKeyPre600B64, s0.mediaKeyLegacyPre600B64,
        )

        // (3) v1.22.23 (audit): registration FIRST — ensureRegistered is
        // what CREATES this install's deviceId (ensureDeviceId inside), so
        // the steps below can rely on it existing even on a brand-new
        // install's very first run. Its own failure (offline first boot)
        // defers quietly like every step here.
        runCatching { fcmRegistrar.ensureRegistered() }
            .onFailure { Log.w(TAG, "FCM registration deferred: ${it.message}") }

        // (4) re-read — a fresh install NOW has its deviceId.
        val s = settingsStore.data.first()

        // (5) kid pairing — deferred-safe by design (see PairingGate).
        if (com.signal.receiver.util.AppMode.KID && !s.paired) {
            val did = s.deviceId
            if (did.isNotBlank()) {
                runCatching { pairingGate.ensurePaired(did) }
                    .onFailure { Log.w(TAG, "Pairing deferred: ${it.message}") }
            }
        }

        // (6) this device's own media key.
        // v1.23.33 (audit M-54): the OUTER runCatching was dead code —
        // ensureOwnKey/ensureAllKeys already catch internally and return
        // Result, so a stretched key-fetch failure NEVER reached this
        // onFailure log. The returned Result is the honest signal now.
        if (s.deviceId.isNotBlank()) {
            mediaKeyStore.ensureOwnKey(s.deviceId)
                .onFailure { Log.w(TAG, "Own media key deferred: ${it.message}") }
        }

        // (7) owner phone: every device's key (decode path for kids' enc3).
        if (!com.signal.receiver.util.AppMode.KID) {
            mediaKeyStore.ensureAllKeys()
                .onFailure { Log.w(TAG, "All-keys refresh deferred: ${it.message}") }
        }
    }

    /**
     * One presence tick shared by EVERY heartbeat driver (exact alarm,
     * WorkManager backup, FCM wake, activity resume).
     *
     * SELF-HEALING REGISTRATION: if the FIRST registration attempt at install
     * time failed (no network during setup, Google Play Services not ready
     * yet, auth race), the old code skipped the heartbeat forever — the
     * device doc was never created and the phone never appeared in the
     * owner's device picker. This tick instead retries the full registration
     * until it succeeds, so a newly added device shows up on the owner's
     * phone within one heartbeat cycle (~15 min) at the latest.
     */
    suspend fun presenceTick() {
        // v1.23.33 (audit M-51): drain delivered-mark retries that failed
        // their bounded backoff (a non-terminal doc re-dispatches after the
        // 30-min dedupe window — the self-firing-alarm bug).
        runCatching { com.signal.receiver.handler.SignalHandler.retryPendingDelivered(this) }

        CrashGuard.crumb("presence tick")
        // v1.21.0: the full ordered chain (sign-in -> derived-key restore ->
        // pairing -> media keys -> registration) on EVERY wake path, so a
        // deferred step heals within one heartbeat cycle (~15 min). A phone
        // with no account session is shown the Account screen by the UI gate;
        // background paths keep trying silently, exactly as before.
        runCatching { startupChain() }
            .onFailure {
                // v1.23.77 (deep-audit A-5): rethrow cancellation — the
                // runCatching used to swallow the CancellationException
                // injected by this tick's enclosing withTimeoutOrNull (the
                // alarm driver's 55 s ceiling) or by an externally
                // cancelled caller, so a timed-out/cancelled tick kept
                // walking its remaining steps as a zombie.
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "presence chain deferred: ${it.message}")
            }
        if (authGate.needsAccountUi()) {
            Log.i(TAG, "presenceTick: account setup still pending on this phone")
        }
        val s = settingsStore.data.first()
        // v1.22.14 (audit B1): re-validate the paired flag on every tick.
        // `paired` means "this session carries the kid custom-token claims".
        // A revoked session (owner changed the account password — Firebase
        // invalidates every refresh token for the uid) silently fell back
        // to the ANONYMOUS sign-in from startupChain while paired stayed
        // true: every Firestore write was PERMISSION_DENIED forever, the
        // self-heal never triggered, and the phone stayed half-deaf with no
        // honest state. The flag is cleared the moment the session no
        // longer carries kid claims; the next tick then re-attempts
        // pairing (and picks up a fresh account_link through the worker
        // poll channel when the owner relinks).
        if (com.signal.receiver.util.AppMode.KID && s.paired) {
            val u = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            if (u == null || u.isAnonymous) {
                runCatching { settingsStore.setPaired(false) }
                    .onFailure { Log.w(TAG, "paired-flag clear failed: ${it.message}") }
                Log.w(TAG, "paired flag cleared — session lost its kid claims (revoked or replaced)")
            }
        }
        // v1.25.02 (the "phone jege nai" round): THE MISSED-COMMAND
        // RECOVERY NOW RUNS FIRST, not last. The tick's whole-chain ceiling
        // is 55 s (the alarm driver since v1.23.77, the WorkManager twin
        // since round 2) and on the stalled-BD-NAT kid the steps that used
        // to precede this — heartbeat direct-write 8 s timeout + worker
        // register 409 + dev-bridge + Breadcrumbs' 25 s location write —
        // could eat all of it: the tick was cancelled BEFORE the catch-up
        // ever ran, so a command whose FCM push got lost (the freeze-class
        // ROM throttles rapid high-priority pushes to a cached app) was
        // never re-read. Field evidence 2026-11-28: the kid's heartbeat
        // wrote its liveness (dev-bridge landed) while rt_/alarm/stop
        // rows sat 'pushed' forever. Command recovery is the most
        // time-critical product of every wake path; liveness can be late.
        runCatching { SignalsListener.catchUp(this) }
            .onFailure {
                // v1.23.77 (deep-audit A-5): rethrow cancellation — same
                // reason as the startup-chain wrapper above: a swallowed
                // CancellationException meant the enclosing timeout (or a
                // cancelled caller) could never actually abort the tick.
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "Signal catch-up skipped: ${it.message}")
            }
        if (s.deviceId.isBlank() || !s.fcmRegistered) {
            runCatching { fcmRegistrar.ensureRegistered() }
                .onFailure { Log.w(TAG, "Registration retry deferred: ${it.message}") }
        } else {
            firestoreRepository.heartbeat()
                .onFailure { e ->
                    Log.w(TAG, "Heartbeat failed: ${e.message}")
                    // v1.22.14 (audit B1, second half): a LIVE session the
                    // rules still refuse means the claims are no longer
                    // honored (revoked kid token, or the doc's pairing
                    // identity was healed/re-targeted by the worker) — clear
                    // the flag so the next tick re-pairs instead of burning
                    // a denied write every 15 minutes.
                    if (com.signal.receiver.util.AppMode.KID && s.paired) {
                        val fsErr = e as? com.google.firebase.firestore.FirebaseFirestoreException
                        if (fsErr?.code ==
                            com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
                        ) {
                            runCatching { settingsStore.setPaired(false) }
                            Log.w(TAG, "paired flag cleared — rules refused the heartbeat (claims not honored)")
                        }
                    }
                }
        }
        // v1.10.1 — missed-signal catch-up: MOVED UP (v1.25.02) to run
        // BEFORE the heartbeat/Breadcrumbs chain — see the comment at its
        // new home above the registration branch.
        // v1.23.93 PERMISSION WATCHDOG (owner flavor): the background half
        // of "kono permission off hole jeno Notification day owner ke" —
        // a protected phone's heartbeat stamps permAlertKeys/permAlertAtMs
        // into its device doc the moment a grant flips OFF, and the owner
        // phone scans the fleet on ITS OWN ~15-min tick so the
        // notification fires even when the owner's app was dead at
        // kid-write time (WorkManager + the exact alarm wake this very
        // tick). The live UI path (SenderViewModel.applyDevices) covers
        // the app-open case; this covers the pocket case. Fully isolated:
        // any failure inside is swallowed, exactly like the kid-side
        // ensures below.
        if (!com.signal.receiver.util.AppMode.KID) {
            kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                runCatching {
                    val fleet = firestoreRepository.getDevices().getOrDefault(emptyList())
                    // Round 2 fix (shell#17, wave-1 alarm handoff): the scan
                    // tail is the one BLOCKING stretch this tick owns —
                    // checkAndNotify does a prefs first-load read + notification
                    // binder round, invisible to the 20 s ceiling when it ran
                    // inline on the caller's thread. runInterruptible moves it
                    // to IO and registers the interrupt; the ms-scale ops are
                    // interrupt-blind and still finish (harmless — dedupe-
                    // stamped, idempotent). The getDevices half above is
                    // await-based and internally 8 s-bounded, so it was always
                    // cancellable here.
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                        com.signal.receiver.permission.PermissionAlertNotifier
                            .checkAndNotify(this@SignalApp, fleet)
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "permission-alert scan deferred: ${it.message}")
                }
            }
        }
        // v1.23.0 AUTOMATIC CALL RECORDER (kid flavor): the every-wake-path
        // ensure — sync the flag from the owner's callRecOn device-doc field
        // (covers a toggle signal missed while offline), (un)register the
        // call-state watcher, nudge the network-constrained upload worker,
        // and report the honest queue depth + ROM-mute diagnostic into the
        // device doc. Fully isolated: any failure inside is swallowed and
        // can never affect the monitoring stack sharing this tick.
        // Round 2 fix (shell#18, wave-1 alarm handoff — documented): the
        // ensure ceilings below (20 s / 15 s / 10 s) are SOFT —
        // withTimeoutOrNull cancels only at SUSPENSION points. The
        // Firestore/network halves inside each ensure are await-based
        // (cancellable, individually 8 s-bounded); the LOCAL blocking
        // stretches (CallRecStore's dir sweep + prefs, AudioManager /
        // DPM / Settings.System binder writes) are interrupt-blind and can
        // outlive their ceiling — moving those onto runInterruptible is the
        // callee areas' call, not the shell's. Hard bounds that always hold:
        // the alarm/worker drivers' 55 s whole-tick ceiling and the tick
        // wake lock's own expiry.
        if (com.signal.receiver.util.AppMode.KID && s.deviceId.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                runCatching {
                    com.signal.receiver.calls.rec.CallRecController.ensure(this@SignalApp, s.deviceId)
                }.onFailure {
                    // v1.23.77 (deep-audit A-5): rethrow the cancellation —
                    // this runCatching sits INSIDE withTimeoutOrNull and used
                    // to swallow the very CancellationException the timeout
                    // injects to abort the block, so the ceiling never
                    // actually cut the ensure short and a cancelled caller
                    // could not stop the tick.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "call-rec ensure deferred: ${it.message}")
                }
            }
        }
        // v1.23.55 REMOTE MUTE (kid flavor): the slow path — sync the local
        // flag from the owner's phoneMuted device-doc field (covers a
        // toggle signal missed while offline; the read is bounded INSIDE so
        // a stalled Firestore channel can never starve the rest of this
        // tick) and RE-ASSERT the mute so a holder-raised volume or a
        // rebooted phone heals within ~15 min. The alarm stream is never
        // touched. Fully isolated: any failure inside is swallowed and can
        // never affect the monitoring stack sharing this tick.
        if (com.signal.receiver.util.AppMode.KID && s.deviceId.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                runCatching {
                    com.signal.receiver.audio.PhoneMuteController.ensure(
                        this@SignalApp, s.deviceId
                    )
                }.onFailure {
                    // v1.23.77 (deep-audit A-5): rethrow the cancellation —
                    // this runCatching sits INSIDE withTimeoutOrNull and used
                    // to swallow the very CancellationException the timeout
                    // injects to abort the block, so the ceiling never
                    // actually cut the ensure short and a cancelled caller
                    // could not stop the tick.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "phone-mute ensure deferred: ${it.message}")
                }
            }
        }
        // v1.23.19 SECURITY POWERS (kid flavor): the camera-block slow path —
        // sync the local flag from the owner's camBlockedOn device-doc field
        // (covers a camera_block signal missed while offline) and RE-ASSERT
        // the DPM block so a re-enabled admin, a ROM hiccup or a rebooted
        // phone heals within ~15 min. Fully isolated: any failure inside is
        // swallowed and can never affect the monitoring stack sharing this
        // tick. Zero cost (one small doc read) while the owner never blocked
        // the camera — readDeviceCamBlockedOn answers null and we return.
        if (com.signal.receiver.util.AppMode.KID && s.deviceId.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                runCatching {
                    com.signal.receiver.admin.SecurityAdmin.ensureCameraBlock(
                        this@SignalApp, s.deviceId
                    )
                }.onFailure {
                    // v1.23.77 (deep-audit A-5): rethrow the cancellation —
                    // this runCatching sits INSIDE withTimeoutOrNull and used
                    // to swallow the very CancellationException the timeout
                    // injects to abort the block, so the ceiling never
                    // actually cut the ensure short and a cancelled caller
                    // could not stop the tick.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "camera-block ensure deferred: ${it.message}")
                }
            }
        }
        // v1.23.21 POWER CONSOLE (kid flavor): the admin-power slow path —
        // read the owner's powerCfg device-doc field (covers an admin_power
        // signal missed while offline) and RE-ASSERT the full state so a
        // re-enabled admin, a ROM hiccup or a rebooted phone heals within
        // ~15 min. Fully isolated; any failure inside is swallowed. Zero
        // cost while the owner never set any power (blank cfg -> return)
        // — the exact ensureCameraBlock discipline.
        if (com.signal.receiver.util.AppMode.KID && s.deviceId.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                runCatching {
                    com.signal.receiver.admin.AdminPowers.ensure(
                        this@SignalApp, s.deviceId
                    )
                }.onFailure {
                    // v1.23.77 (deep-audit A-5): rethrow the cancellation —
                    // this runCatching sits INSIDE withTimeoutOrNull and used
                    // to swallow the very CancellationException the timeout
                    // injects to abort the block, so the ceiling never
                    // actually cut the ensure short and a cancelled caller
                    // could not stop the tick.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "admin-powers ensure deferred: ${it.message}")
                }
            }
        }
        // v1.22.10 (realtime "first try says network blocked"): PREWARM the
        // TURN relay credentials on every presence tick. The first realtime
        // session of the day used to pay the full COLD credential fetch
        // (up to 3 x 4 s + backoffs when the endpoint is slow/blocked) on
        // the critical path before its offer could even carry relay
        // candidates — on restricted networks that first attempt then died
        // with "network is blocking" and only the retry (now with the
        // disk-cached creds, v1.15.2) connected. Keeping the 10 h cache
        // warm from the ~15 min heartbeat means a realtime session that
        // starts HOURS after the last tick still finds live credentials in
        // memory/disk and gathers relay candidates immediately. Cheap: one
        // tiny HTTPS request per ~10 h when warm, fully silent on failure
        // (the session path's own fetch remains the fallback).
        runCatching {
            appScope.launch {
                runCatching {
                    com.signal.receiver.realtime.TurnCredentials.iceServersJson(this@SignalApp)
                }.onFailure { Log.w(TAG, "TURN prewarm skipped: ${it.message}") }
            }
        }
        // v1.19.4 — pairing poll on every wake. Under the LOCKED rules an
        // unlinked kid phone cannot read signals, so catchUp above is DENIED
        // for exactly the phone that needs the account_link. The poller loop
        // covers process-start, but an OEM can kill the loop's host process
        // while the heartbeat keep-alive still runs for a while — one extra
        // worker poll per wake closes that gap. No-ops (one guard check) on
        // a linked phone.
        runCatching {
            if (authGate.needsSetup()) {
                com.signal.receiver.firebase.PairLinkClient.pollOnce(this)
            }
        }.onFailure { Log.w(TAG, "Pair link poll skipped: ${it.message}") }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(if (BuildConfig.DEBUG) Log.DEBUG else Log.INFO)
            .build()

    companion object {
        private const val TAG = "SignalApp"

        @Volatile private var instance: SignalApp? = null

        /** Get the singleton application instance. */
        fun get(): SignalApp = instance ?: error("SignalApp not yet initialized")

        /** Convenience for code that already has a Context. */
        fun get(context: Context): SignalApp =
            context.applicationContext as? SignalApp ?: error("Application class is not SignalApp")
    }
}

/**
 * v1.23.77 (deep-audit A-2 — kid slowness): the SHARED full-tick de-dup
 * gate for [SignalApp.presenceTick].
 *
 * WHY: one full tick is 8-10 network round trips under a held wake lock
 * (startup chain, heartbeat write, catch-up query, the call-rec / mute /
 * camera / powers ensures), and it is driven from FIVE places — the 15-min
 * exact alarm (HeartbeatAlarmReceiver), the 15-min WorkManager periodic
 * (HeartbeatWorker), EVERY FCM message (FcmService), network regain
 * (ConnectivitySweeper) and app resume. The alarm, the worker and an FCM
 * wake regularly land inside the SAME 15-min window, so the phone ran 2+
 * FULL ticks back to back — a large slice of the v1.23.68+ kid slowness.
 *
 * HOW: the alarm / worker / FCM drivers ask [shouldRunFullTick] before
 * running the full tick and [markFullTick] the moment they START one
 * (marking at the START — not the end — means a concurrent driver already
 * sees the fresh stamp and skips). A dedicated SharedPreferences file with
 * a synchronous commit(): the stamp must be on disk before a second driver
 * can read it — apply() could reorder against that read. Anything younger
 * than [MIN_FULL_TICK_GAP_MS] skips with one log line and trusts the
 * driver that just ran. 10 min < 15 min, so a healthy heartbeat cadence is
 * never stretched.
 *
 * DELIBERATELY NOT GATED: ConnectivitySweeper's network-regain sweep (own
 * 90 s CAS throttle; a returning link is exactly when a real catch-up is
 * wanted) and the app-resume path (the holder just opened the app — an
 * honest lastSeen refresh is cheap and expected).
 */
object PresenceTickGate {
    private const val PREFS_FILE = "presence_tick_gate"
    private const val KEY_LAST_FULL_TICK_AT = "lastFullTickAt"

    /** v1.23.77: the skip window — collapses the alarm / worker / FCM
     *  overlap without ever stretching the 15-min cadence itself. */
    private const val MIN_FULL_TICK_GAP_MS = 10 * 60_000L

    /** True when no driver ran a full tick in the last 10 minutes. */
    fun shouldRunFullTick(context: Context): Boolean =
        System.currentTimeMillis() - context
            .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_FULL_TICK_AT, 0L) >= MIN_FULL_TICK_GAP_MS

    /** Stamp "a full tick starts NOW" — call at tick START, before the
     *  work, so concurrent drivers see it immediately. commit() is
     *  synchronous on purpose (see the class doc). */
    fun markFullTick(context: Context) {
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_FULL_TICK_AT, System.currentTimeMillis())
            .commit()
    }
}
