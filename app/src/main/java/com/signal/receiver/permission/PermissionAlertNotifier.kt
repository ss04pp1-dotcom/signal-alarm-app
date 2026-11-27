package com.signal.receiver.permission

import android.content.Context
import android.util.Log
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.util.AppMode

/**
 * v1.23.93 PERMISSION ALERT NOTIFIER — the OWNER half of the permission
 * watchdog (owner request: "kono permission off hole jeno Notification day
 * owner ke je ei phone er ei permission off hoye gelo").
 *
 * The kid phone writes `permAlertKeys` + `permAlertAtMs` into its own
 * device doc the moment a grant flips OFF (see [PermissionWatchdog] — it
 * rides the regular ~15-min heartbeat write; the Firestore rules already
 * allow exactly that field set). THIS object is the reading half:
 *
 *   • LIVE PATH  — every time the owner's Sender screen loads/refreshes
 *     its device list, [checkAndNotify] scans the parsed devices.
 *   • BACKGROUND PATH — the owner's own presence tick (the same ~15-min
 *     heartbeat cadence every phone runs) reads the device list once more
 *     and scans it, so the notification arrives even when the owner's app
 *     was dead when the kid's heartbeat landed (WorkManager + the exact
 *     alarm wake the owner's process on both drivers).
 *
 * DELIVERY HONESTY: with the owner's process dead at kid-write time the
 * alert waits for the owner's next wake — worst case ~15 minutes, exactly
 * like every other presence-based feature in this app (there is no
 * kid->owner FCM lane by design: /api/send is owner-only, v1.21.2).
 *
 * DEDUPE: a per-device prefs stamp (last permAlertAtMs that produced a
 * notification) — a device doc is read many times a day, but each alert
 * notifies exactly once; the next alert carries a fresh atMs. A recovery
 * (permAlertKeys == "" with a fresh atMs) gets its own softer
 * "everything is back ON" notification.
 *
 * KID BUILD: hard return — the protected phone NEVER notifies about
 * anything (stealth contract), and the owner-only /devices list rule
 * means a kid session could not even read the fleet.
 */
object PermissionAlertNotifier {

    private const val TAG = "PermAlertNotifier"
    private const val PREFS_FILE = "permission_alert_notify"
    private const val KEY_PREFIX_NOTIFIED_AT = "notifiedAt_"

    // Round 2 fix (monitor#7): the scan (SharedPreferences first-load read
    // + per-device dedupe stamps + the notification post) used to run ON
    // THE CALLER'S THREAD — and both callers reach it from Main (the
    // app-resume presenceTick and SenderViewModel.applyDevices' Main
    // viewModelScope), so every resume risked the prefs disk read on Main.
    // Same class as fbcore#14 / monitor#1. The work is best-effort and
    // fire-and-forget, so it rides ONE background thread now — which also
    // serializes overlapping scans (tick racing a screen refresh) so the
    // dedupe stamps are read+written under a single thread.
    private val scanExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "perm-alert-scan")
    }

    /**
     * Scan freshly parsed device docs and notify for every NEW permission
     * alert. Never throws — a broken scan must not take down a device-list
     * refresh or a presence tick. Async best-effort (see scanExecutor).
     */
    fun checkAndNotify(context: Context, devices: List<DeviceInfo>) {
        if (AppMode.KID) return
        if (devices.isEmpty()) return
        val appCtx = context.applicationContext
        runCatching { scanExecutor.execute { scan(appCtx, devices) } }
            .onFailure { Log.w(TAG, "permission-alert scan dispatch failed: ${it.message}") }
    }

    /** The scan body — runs on [scanExecutor]'s thread. */
    private fun scan(context: Context, devices: List<DeviceInfo>) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            val helper = com.signal.receiver.notification.NotificationHelper(
                context,
                com.signal.receiver.SignalApp.get(context).settingsStore,
            )
            devices.forEach { device ->
                // Only the PROTECTED phones alert — the owner's own (full)
                // device doc carrying an alert would be noise in the
                // holder's pocket; its state stays on the picker row.
                if (device.appType != "kid") return@forEach
                val atMs = device.permAlertAtMs ?: return@forEach
                val keys = device.permAlertKeys ?: return@forEach
                val lastNotified = prefs.getLong(KEY_PREFIX_NOTIFIED_AT + device.deviceId, 0L)
                if (atMs <= lastNotified) return@forEach
                val editor = prefs.edit()
                    .putLong(KEY_PREFIX_NOTIFIED_AT + device.deviceId, atMs)
                if (keys.isBlank()) {
                    helper.showKidPermissionRecovered(device.deviceName)
                } else {
                    val human = keys.split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map { PermissionWatchdog.humanName(it) }
                    if (human.isEmpty()) return@forEach
                    helper.showKidPermissionAlert(device.deviceName, human)
                }
                editor.apply()
                // Round 2 fix (monitor#8): deviceName (a user-chosen name,
                // usually the child's) no longer goes to logcat — same PII
                // discipline as fbcore#9's deviceId removal.
                Log.i(TAG, "permission alert dispatched: '$keys' @$atMs")
            }
        }.onFailure {
            Log.w(TAG, "permission-alert scan failed: ${it.message}")
        }
    }
}
