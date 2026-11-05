package com.signal.receiver.util

import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Crash-guard for every foreground-service start path.
 *
 * THE BUG THIS KILLS:
 *  When a service is started with `ContextCompat.startForegroundService()`
 *  (which is how the camera trampoline and the alarm engine start our
 *  services from the background), the system REQUIRES the service to call
 *  `startForeground()` before it is stopped. If the service takes an early
 *  exit — permission missing, Android-14 "while-in-use" SecurityException,
 *  background start restrictions — and just calls stopSelf(), the system
 *  crashes the WHOLE APP with:
 *
 *      android.app.RemoteServiceException:
 *      Context.startForegroundService() did not then call
 *      Service.startForeground()
 *
 *  That is exactly the crash users saw when sending Location / Snapshot /
 *  Screenshot / Stop commands.
 *
 * THE FIX:
 *  Every early-exit path routes through [enter]. If the intended (runtime-
 *  permission-gated) type throws, we retry ONCE with the `dataSync` type,
 *  which requires no runtime permission (its `FOREGROUND_SERVICE_DATA_SYNC`
 *  normal permission is auto-granted at install). The service then becomes
 *  a legal foreground service for a split second before stopping — the
 *  contract is satisfied and the app never crashes.
 *
 *  For this to work every service must declare `dataSync` alongside its
 *  real type in AndroidManifest.xml, e.g. `location|dataSync`.
 */
object ForegroundGate {

    private const val TAG = "ForegroundGate"

    /**
     * @param type the intended foreground-service type (e.g.
     *        [ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION]). Pass 0 on API
     *        levels where the type does not exist.
     * @return v1.23.12 (audit 11) contract: TRUE when the service is
     *         foreground under EITHER the intended type OR the dataSync
     *         fallback — real work may proceed. FALSE only when BOTH attempts
     *         failed (no foreground status at all): the caller must report
     *         the failure and stop WITHOUT doing its real work. (The old
     *         contract returned false even when the fallback had SUCCEEDED,
     *         and the callers read it both ways — LiveStreamService kept
     *         streaming on a service that might never have been foreground,
     *         RealtimeService failed sessions the fallback had saved.)
     */
    fun enter(service: Service, id: Int, notification: Notification, type: Int): Boolean {
        return try {
            ServiceCompat.startForeground(service, id, notification, type)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "typed startForeground($type) failed — trying dataSync fallback", t)
            try {
                // dataSync needs no runtime permission — this satisfies the
                // startForegroundService() contract so the app survives.
                ServiceCompat.startForeground(
                    service, id, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                // v1.23.12 (audit 11): the fallback SUCCEEDED — the service
                // IS foreground (under dataSync). Report success: the caller
                // may do its real work with the usual reduced-type caveat.
                true
            } catch (t2: Throwable) {
                // Should be impossible (dataSync only needs an install-time
                // permission) — but never rethrow: a crash here defeats the
                // whole point. The caller sees false and stops honestly.
                Log.e(TAG, "dataSync fallback failed too", t2)
                false
            }
        }
    }
}
