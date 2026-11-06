package com.signal.receiver.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.signal.receiver.R

/**
 * Device-admin receiver (kid / sold-device build).
 *
 * WHY: the protected phone's holder must not be able to simply long-press
 * → Uninstall the app. While this receiver is enabled as a device admin,
 * Android's package installer REFUSES to uninstall the app until the admin
 * is deactivated first (Settings → Security → Device admin apps). That adds
 * a deliberate, non-obvious step an unsuspecting holder is very unlikely to
 * perform — the practical uninstall protection the owner asked for.
 *
 * v1.23.19 SECURITY POWERS: the policy XML now declares the full Find Hub
 * set (wipe-data, reset-password, force-lock, disable-keyguard-features)
 * plus disable-camera and watch-login; the runtime toolbox lives in
 * [SecurityAdmin] and the commands arrive as signals (wipe_now /
 * set_password / camera_block / lock_now). This receiver itself only adds
 * the watch-login callbacks below — the wrong-PIN telemetry.
 */
class SecurityAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
    }

    /** Shown when the holder tries to deactivate the admin — neutral wording
     *  that does not reveal the app's purpose. v1.23.9: names the APPLICATION
     *  label ("Google Play service" on the kid build) so the deactivation
     *  dialog never surfaces a second, mismatched identity. */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        context.getString(R.string.app_name) + " needs this to keep working. Deactivate anyway?"

    /**
     * v1.23.19 watch-login: a wrong PIN / pattern / password was entered on
     * the lock screen. Counted + throttled into the device doc — the owner's
     * Security Powers card shows the live streak ("wrong-PIN tries: N — the
     * phone is still locked"). Never throws (broadcast context).
     */
    override fun onPasswordFailed(context: Context, intent: Intent) {
        super.onPasswordFailed(context, intent)
        SecurityAdmin.onUnlockResult(context, success = false)
    }

    /**
     * v1.23.19 watch-login: the phone finally unlocked. If this success
     * ended a failure streak, the streak is reported once (the card then
     * reads "last unlock took N wrong tries first"); a clean unlock is a
     * no-op — zero writes for the everyday case.
     */
    override fun onPasswordSucceeded(context: Context, intent: Intent) {
        super.onPasswordSucceeded(context, intent)
        SecurityAdmin.onUnlockResult(context, success = true)
    }
}
