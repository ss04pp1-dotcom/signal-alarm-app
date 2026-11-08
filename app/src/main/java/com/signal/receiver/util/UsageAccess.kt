package com.signal.receiver.util

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * v1.23.33 (audit L-71): the ONE usage-access check. Two hand-written
 * copies had drifted onto different AppOps APIs (PermissionManager used
 * checkOpNoThrow, UsageReporter used unsafeCheckOpNoThrow — API 29+) —
 * the verdict is the same either way on this app's minSdk, but a future
 * fix now lands in exactly one place.
 */
object UsageAccess {
    fun isGranted(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE)
            as? AppOpsManager ?: return false
        @Suppress("DEPRECATION") // checkOpNoThrow works on every API this app runs on (minSdk 26)
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        )
        mode == AppOpsManager.MODE_ALLOWED
    } catch (t: Throwable) {
        false
    }
}
