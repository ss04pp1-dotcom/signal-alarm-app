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

    /**
     * Scan freshly parsed device docs and notify for every NEW permission
     * alert. Never throws — a broken scan must not take down a device-list
     * refresh or a presence tick.
     */
    fun checkAndNotify(context: Context, devices: List<DeviceInfo>) {
        if (AppMode.KID) return
        if (devices.isEmpty()) return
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
                Log.i(TAG, "permission alert dispatched for ${device.deviceName}: '$keys' @$atMs")
            }
        }.onFailure {
            Log.w(TAG, "permission-alert scan failed: ${it.message}")
        }
    }
}
