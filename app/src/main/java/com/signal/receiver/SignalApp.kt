package com.signal.receiver

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.WorkManager
import com.signal.receiver.alarm.AlarmEngine
import com.signal.receiver.alarm.AlarmService
import com.signal.receiver.firebase.FcmTokenRegistrar
import com.signal.receiver.firebase.FirebaseAuthGate
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.notification.NotificationChannels
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.storage.ProcessedSignalsStore
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.storage.SignalHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
        firestoreRepository = FirestoreRepository(this)
        fcmRegistrar = FcmTokenRegistrar(this, settingsStore, firestoreRepository)

        // Fire-and-forget: register FCM token on launch + on lifecycle resume.
        // The registrar internally dedupes against the cached token.
        appScope.launch {
            try {
                authGate.silentSignIn()
                fcmRegistrar.ensureRegistered()
            } catch (t: Throwable) {
                Log.w(TAG, "FCM token registration deferred: ${t.message}")
            }
        }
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
