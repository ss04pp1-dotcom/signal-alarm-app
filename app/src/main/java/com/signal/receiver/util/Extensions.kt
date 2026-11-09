package com.signal.receiver.util

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.util.UUID

/**
 * v1.23.33 (audit L-69): the package's ONE launch policy. startActivity can
 * throw (ActivityNotFoundException on OEM deep links, BackgroundActivityLaunch
 * on some ROMs when a service fires it) and the 42 call sites used to mix bare
 * calls with scattered runCatching wrappers — the policy drifted per file.
 * Every launch now goes through this: never throws, always logs a failure so
 * a dead Settings link is visible instead of a silent no-op or a crash.
 *
 * @return true when the launch was dispatched.
 */
fun Context.safeStartActivity(intent: Intent, tag: String = "StartActivity"): Boolean =
    runCatching { startActivity(intent) }
        .onFailure { android.util.Log.w(tag, "activity launch failed: ${it.message}") }
        .isSuccess

/** Small extension/utility helpers shared across the codebase. */
object Extensions {

    /** True if the device currently has any usable network. */
    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        // v1.23.33 (audit L-70 + L-72): the pre-M (API 23) fallback is dead
        // code on this app's minSdk 26 and is gone; VPN now counts as a
        // usable transport too.
        val nw = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(nw) ?: return false
        return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
    }

    /** Generate a stable device id (UUID v4) — call once, persist forever. */
    fun newDeviceId(): String = "dev_" + UUID.randomUUID().toString().replace("-", "").take(20)

    /** Truncate to a maximum length (defensive display helper). */
    fun truncate(value: String, max: Int): String =
        if (value.length <= max) value else value.take(max - 1) + "…"

    /** Format epoch ms as a relative time label, e.g. "5 min ago". */
    fun relativeTime(epochMs: Long, now: Long = System.currentTimeMillis()): String {
        val diff = now - epochMs
        return when {
            diff < 60_000 -> "just now"
            diff < 3_600_000 -> "${diff / 60_000} min ago"
            diff < 86_400_000 -> "${diff / 3_600_000} h ago"
            else -> "${diff / 86_400_000} d ago"
        }
    }

    /** Format epoch ms as a wall-clock time (HH:MM:SS). */
    fun timeOfDay(epochMs: Long): String {
        val sdf = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        return sdf.format(java.util.Date(epochMs))
    }

    /** Format epoch ms as a full date-time (yyyy-MM-dd HH:mm:ss). */
    fun fullDateTime(epochMs: Long): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
        return sdf.format(java.util.Date(epochMs))
    }
}
