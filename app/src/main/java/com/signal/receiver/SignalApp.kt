package com.signal.receiver

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkManager
import com.signal.receiver.alarm.AlarmEngine
import com.signal.receiver.alarm.AlarmService
import com.signal.receiver.firebase.FcmTokenRegistrar
import com.signal.receiver.firebase.FirebaseAuthGate
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.firebase.SignalsListener
import com.signal.receiver.notification.NotificationChannels
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.receiver.HeartbeatScheduler
import com.signal.receiver.storage.ProcessedSignalsStore
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.storage.SignalHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import com.signal.receiver.firebase.HeartbeatWorker
import com.signal.receiver.util.Constants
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

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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

        // Disable automatic background topic sync to prevent hard failure exceptions on emulators
        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().isAutoInitEnabled = false
        }

        // Fire-and-forget: register token on launch + on lifecycle resume.
        // The registrar internally dedupes against the cached token.
        appScope.launch {
            try {
                authGate.silentSignIn()
                fcmRegistrar.ensureRegistered()
            } catch (t: Throwable) {
                Log.w(TAG, "Token registration deferred: ${t.message}")
            }
        }

        // v1.18.0 (audit S4): restore the PBKDF2-derived media key from the
        // app-private DataStore so PayloadCrypto can encrypt/decrypt with the
        // "enc2:" generation from the first process second. Written at account
        // sign-in (FirebaseAuthGate.signInOrCreate); absent until then, in
        // which case the legacy "enc1:" generation keeps working.
        appScope.launch {
            try {
                val s = settingsStore.data.first()
                if (s.mediaKeyB64.isNotBlank()) {
                    val bytes = java.util.Base64.getDecoder().decode(s.mediaKeyB64)
                    com.signal.receiver.util.PayloadCrypto.setDerivedKey(bytes)
                    Log.i(TAG, "media key restored (${bytes.size * 8} bits)")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Media key restore failed: ${t.message}")
            }
        }

        // v1.7.3 — SECOND delivery path: while this process is alive, a direct
        // Firestore listener receives signals addressed to this device even
        // when the OEM ROM blocks or heavily throttles FCM (vivo / Honor treat
        // a swipe-close like force-stop, so FCM never arrives at all). Dedupe
        // in SignalHandler makes FCM + listener double delivery safe.
        SignalsListener.ensureStarted(this)

        // v1.19.1 — WORKER PAIRING LOOP: while this phone is NOT yet on the
        // shared account (a freshly installed kid phone), register + poll
        // the Cloudflare Worker pairing channel for the owner-delivered
        // account_link. Covers every wake path (any process entry creates
        // the Application first). Goes inert the moment the phone is
        // linked — and never runs anything on a phone that signs in via the
        // Account screen (owner build).
        com.signal.receiver.firebase.PairLinkPoller.ensureStarted(this)

        // Presence heartbeat: refresh lastSeen every ~15 min so the sender's
        // device list shows an honest Active / Seen state (the old build only
        // updated lastSeen at registration, so protected phones always looked
        // "Offline" even while online). KEEP policy → no duplicate scheduling
        // across process restarts. Completely invisible — no UI, no notification.
        runCatching {
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                Constants.WORK_NAME_HEARTBEAT,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<HeartbeatWorker>(
                    Constants.HEARTBEAT_INTERVAL_MINUTES,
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
        // v1.18.0: a phone with no account session (or an anonymous legacy
        // session) is shown the Account screen by the UI gate. Background
        // paths keep trying silently — everything below is already
        // failure-tolerant, and while the OLD (open) rules are still live an
        // anonymous session keeps working exactly as before.
        runCatching { authGate.silentSignIn() }
            .onFailure { Log.w(TAG, "silentSignIn deferred: ${it.message}") }
        if (authGate.needsAccountUi()) {
            Log.i(TAG, "presenceTick: account setup still pending on this phone")
        }
        val s = settingsStore.data.first()
        if (s.deviceId.isBlank() || !s.fcmRegistered) {
            runCatching { fcmRegistrar.ensureRegistered() }
                .onFailure { Log.w(TAG, "Registration retry deferred: ${it.message}") }
        } else {
            firestoreRepository.heartbeat()
                .onFailure { Log.w(TAG, "Heartbeat failed: ${it.message}") }
        }
        // v1.10.1 — missed-signal catch-up: re-check the newest signals for
        // this device on every wake. If the push shortcut (Vercel) was
        // unreachable from the OWNER's network at send time AND this process
        // was dead when the signal was written, this is the safety net that
        // still delivers it (~15 min worst case). Throttled + dedupe-safe —
        // see SignalsListener.catchUp.
        runCatching { SignalsListener.catchUp(this) }
            .onFailure { Log.w(TAG, "Signal catch-up skipped: ${it.message}") }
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
