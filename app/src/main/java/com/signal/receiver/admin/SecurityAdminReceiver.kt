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
 * We declare NO active policies beyond the admin enablement itself: the app
 * never resets passwords, never locks, never wipes. The admin right is used
 * purely as an uninstall barrier.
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
}
