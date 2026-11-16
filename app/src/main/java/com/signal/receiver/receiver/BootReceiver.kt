package com.signal.receiver.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.signal.receiver.SignalApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Boot + package-replaced receiver.
 *
 * What we do on boot:
 *  - Re-register the FCM token. Firebase SDK persists the token across reboots,
 *    but the registration step also re-publishes it to Firestore in case the
 *    device id changed or the previous token was invalidated.
 *  - Restore any necessary configuration (channels are recreated by the
 *    Application class, so nothing else is needed).
 *
 * What we DO NOT do on boot:
 *  - We do NOT start any alarm automatically. The system restart kills any
 *    in-flight AlarmService instance. If a signal arrived before the reboot but
 *    was not yet processed (e.g. FCM was buffered), the buffered high-priority
 *    FCM will fire onMessageReceived once the device is back online and the
 *    Android system dispatches pending push messages. If a buffered FCM was
 *    dropped due to system FCM TTL expiry, that signal is lost — this is a
 *    documented Android limitation.
 *
 * The receiver must complete quickly (under ~5s for a manifest-registered
 * receiver). We offload real work to a coroutine scope and return.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        // v1.23.33 (audit L-62): LOCKED_BOOT_COMPLETED is GONE — the
        // receiver is not directBootAware, so the locked-boot delivery
        // never fired; after an unlock BOOT_COMPLETED arrives anyway and
        // this dead filter only confused readers (and OEM manifest
        // auditors).
        if (action !in setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
            )
        ) return

        Log.i(TAG, "Boot/replaced event: $action — re-registering FCM token")

        // v1.23.57 (full audit K-7): re-arm the exact-alarm heartbeat FIRST,
        // before ANY network work — the M12 lesson applied on the boot path.
        // silentSignIn + ensureRegistered are network ops that can consume
        // the whole 8 s budget on a slow boot-time radio; if the timeout
        // then cancelled the block before scheduleNext ran, the exact-alarm
        // chain stayed broken after reboot until the next FCM delivery or
        // app start (the WorkManager periodic being exactly the driver OEM
        // killers defer for hours). Pure AlarmManager work, no network.
        runCatching {
            com.signal.receiver.receiver.HeartbeatScheduler.scheduleNext(context)
        }

        // v1.23.63 BLACKOUT: a phone that was ARMED at shutdown re-arms
        // itself on boot — "owner tule na dewa porjonto phone
        // obbohoborjog" survives the power menu's reboot escape. The
        // specialUse foreground service is startable from BOOT_COMPLETED
        // (Android 15+ blocks only the runtime-prerequisite types there);
        // if an OEM refuses anyway, the BlackoutService start itself is
        // the heal — its ensure re-asserts on the next presence tick.
        runCatching {
            val app = SignalApp.get(context)
            if (com.signal.receiver.util.AppMode.KID &&
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        app.settingsStore.data.first().blackoutArmed
                    } == true
                }
            ) {
                com.signal.receiver.blackout.BlackoutService.ensureStarted(context)
            }
        }.onFailure { Log.w(TAG, "blackout boot re-arm deferred: ${it.message}") }

        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                // v1.17.4: goAsync() gives the receiver ~10 s before the
                // system declares the broadcast overdue — a slow boot-time
                // network (auth + token registration + heartbeat) could
                // blow past that window. The timeout bounds the whole
                // block; whatever did not finish keeps its runCatching
                // semantics and simply retries on the next heartbeats
                // (WorkManager + the exact-alarm scheduler both self-heal).
                withTimeoutOrNull(8_000L) {
                    val app = SignalApp.get(context)
                    runCatching { app.authGate.silentSignIn() }
                    runCatching { app.fcmRegistrar.ensureRegistered(force = true) }
                    // (v1.23.57, full audit K-7: the heartbeat re-arm moved
                    // ABOVE the network block — see the comment there.)
                    runCatching { app.firestoreRepository.heartbeat() }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Boot re-registration failed: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object { private const val TAG = "BootReceiver" }
}
