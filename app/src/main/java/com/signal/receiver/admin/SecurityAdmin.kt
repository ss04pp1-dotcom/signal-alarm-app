package com.signal.receiver.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.signal.receiver.SignalApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * v1.23.19 SECURITY POWERS — the central device-admin toolbox (kid side).
 *
 * Until v1.23.18 the admin right existed as a pure UNINSTALL BARRIER: the
 * policy XML declared only <force-lock/> and the single runtime use was
 * lock_now's dpm.lockNow(). The owner's Find-Hub-parity request upgrades
 * the SAME admin to the powers Google's own Find Hub shows on its
 * activation screen — erase all data, change the screen-unlock password,
 * lock the screen, disable some keyguard features — plus two extras Find
 * Hub does not offer: a remote CAMERA BLOCK and wrong-PIN (watch-login)
 * telemetry into the device doc.
 *
 * EVERYTHING here is deliberately conservative:
 *  - every DPM call is runCatching-wrapped and returns an honest reason
 *    string on failure (the owner's UI shows it — nothing fails silently);
 *  - [acquireCameraUnblock] — the parent-override gate that lets the
 *    app's OWN camera captures work while the camera is blocked — is a
 *    ZERO-COST no-op (returns null before touching the DPM) unless the
 *    block is actually active, so the default capture paths (photo peek,
 *    live video, every realtime camera session) behave byte-identically
 *    to v1.23.18 whenever the owner never blocked the camera;
 *  - the camera block re-asserts itself from the owner's camBlockedOn
 *    device-doc field on every presence tick (~15 min), so a re-enabled
 *    admin, a ROM hiccup or a missed toggle signal all self-heal.
 */
object SecurityAdmin {
    private const val TAG = "SecurityAdmin"

    /** Minimum device-doc write spacing while wrong-PIN attempts pile up. */
    private const val UNLOCK_WRITE_THROTTLE_MS = 20_000L

    fun adminComponent(context: Context): ComponentName =
        ComponentName(context, SecurityAdminReceiver::class.java)

    private fun dpm(context: Context): DevicePolicyManager? =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager

    fun isAdminActive(context: Context): Boolean {
        val dpm = dpm(context) ?: return false
        return runCatching { dpm.isAdminActive(adminComponent(context)) }.getOrDefault(false)
    }

    // --------------------------------------------------------------- wipe

    /** Pre-check only (no side effect): null = the wipe may be attempted. */
    fun wipeBlocker(context: Context): String? =
        if (isAdminActive(context)) null else "device_admin_missing"

    /**
     * Factory-reset the phone (the dialog's "erase all data" wording).
     * Returns null when the wipe was issued, an honest reason otherwise.
     * NOTE: on success the process dies shortly after; callers must ack
     * the command BEFORE calling this. v1.23.21: [external] adds the
     * WIPE_EXTERNAL_STORAGE flag — Find Hub's "also erase the SD card /
     * shared storage" option (photos on a card, downloads on shared
     * emulated storage) for a phone whose memories live there.
     */
    fun wipeNow(context: Context, external: Boolean = false): String? {
        val dpm = dpm(context) ?: return "wipe_failed"
        if (!isAdminActive(context)) return "device_admin_missing"
        val flags = if (external) {
            android.app.admin.DevicePolicyManager.WIPE_EXTERNAL_STORAGE
        } else 0
        return runCatching { dpm.wipeData(flags) }
            .fold({ null }, {
                Log.w(TAG, "wipeData refused: ${it.message}")
                "wipe_failed"
            })
    }

    // ----------------------------------------------------------- password

    /** Owner + kid shared validation: 4-16 letters/digits, no whitespace. */
    fun isValidUnlockPin(pin: String): Boolean =
        pin.length in 4..16 &&
            pin.none { it.isWhitespace() } &&
            pin.all { it.isLetterOrDigit() }

    /**
     * Replace the phone's screen-unlock PIN/password (the "change
     * screen-unlock password" Find Hub power). Returns null on success,
     * an honest reason otherwise.
     *
     * v1.23.88 — THE HONEST LOCKED REASON. Verified against the REAL AOSP
     * android-10.0.0_r41 DevicePolicyManagerService.resetPassword source
     * this round: since Android 7 (N), a PLAIN device admin's resetPassword
     * throws SecurityException("Cannot change current password") whenever
     * a lock is ALREADY set (isLockScreenSecureUnchecked) — the exception
     * fires BEFORE any password-policy check, so on the field kid phone
     * (pattern-locked, EMUI 10) every PIN the owner sent was refused by
     * the SYSTEM while the owner-side text blamed the PIN ("try a
     * different one"). setUnlockPassword now reads the keyguard's secure
     * state FIRST: a refusal on a secured keyguard is reported as
     * "password_change_locked" — a verdict no PIN retry can ever change
     * (only device-owner privilege, granted via ADB/MDM provisioning,
     * could lift it) — while a refusal with NO lock set stays the honest
     * "password_rejected" (a real policy/quality refusal). A PIN the
     * device's active password policy rejects (or a ROM refusal) reports
     * "password_rejected" — the owner tries a different one.
     *
     * Round 2 fix (control#6): @Suppress("DEPRECATION") is DELIBERATE —
     * verified against the SDK 37 platform jar: resetPassword(String, int)
     * is deprecated there, but the replacement (resetPasswordWithToken)
     * needs a reset-password token that only a device/profile owner can
     * provision; for this app's PLAIN admin the deprecated call is the
     * only path, and it still works (deprecated ≠ removed).
     */
    @Suppress("DEPRECATION")
    fun setUnlockPassword(context: Context, pin: String): String? {
        val dpm = dpm(context) ?: return "password_rejected"
        if (!isAdminActive(context)) return "device_admin_missing"
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val lockAlreadySet = km?.isKeyguardSecure ?: false
        val applied = runCatching { dpm.resetPassword(pin, 0) }
        return when {
            applied.isFailure && lockAlreadySet -> {
                Log.w(
                    TAG,
                    "resetPassword refused with a lock set — the Android 7+ " +
                        "plain-admin restriction (Cannot change current password)"
                )
                "password_change_locked"
            }
            applied.isFailure -> {
                Log.w(TAG, "resetPassword refused: ${applied.exceptionOrNull()?.message}")
                "password_rejected"
            }
            applied.getOrDefault(false) -> null
            else -> {
                Log.w(TAG, "resetPassword returned false (policy refused the PIN)")
                "password_rejected"
            }
        }
    }

    // ------------------------------------------------------- camera block

    /**
     * Apply / clear the system-wide camera block ("disable-camera", the
     * power Find Hub does NOT offer). Blocking needs the admin; UNblocking
     * is Android's default state, so a missing admin is not an error
     * there — the block simply cannot be active.
     */
    fun applyCameraBlock(context: Context, on: Boolean): String? {
        val dpm = dpm(context)
        if (!on) {
            if (dpm == null || !isAdminActive(context)) return null
            return runCatching { dpm.setCameraDisabled(adminComponent(context), false) }
                .fold({ null }, {
                    Log.w(TAG, "camera unblock refused: ${it.message}")
                    "camera_unblock_failed"
                })
        }
        if (dpm == null) return "camera_block_failed"
        if (!isAdminActive(context)) return "device_admin_missing"
        return runCatching { dpm.setCameraDisabled(adminComponent(context), true) }
            .fold({ null }, {
                Log.w(TAG, "camera block refused: ${it.message}")
                "camera_block_failed"
            })
    }

    /**
     * PARENT OVERRIDE — called at the start of every camera capture the
     * OWNER ordered (photo peek, live video, realtime camera sessions).
     * If the kid's camera is blocked, the block is temporarily lifted for
     * the capture and restored by [AutoCloseable.close] at its end, so
     * blocking the holder's camera never costs the owner their own view.
     *
     * Returns null (and never touches the DPM) when the camera is not
     * blocked / the admin is not active / anything is unusual — the
     * capture then proceeds exactly as it did before v1.23.19. A block
     * that arrives MID-capture still wins instantly (the OS kills the
     * camera stream) — correct parental semantics.
     */
    fun acquireCameraUnblock(context: Context): AutoCloseable? {
        val dpm = dpm(context) ?: return null
        val admin = adminComponent(context)
        if (!runCatching { dpm.isAdminActive(admin) }.getOrDefault(false)) return null
        val blockedNow = runCatching { dpm.getCameraDisabled(admin) }.getOrNull() ?: false
        if (!blockedNow) return null
        if (!runCatching { dpm.setCameraDisabled(admin, false) }.isSuccess) return null
        Log.i(TAG, "camera block temporarily lifted for an owner-ordered capture")
        return AutoCloseable {
            // Re-assert, never assume: the heartbeat ensure() also re-asserts
            // from the device doc, so even a leaked guard heals within ~15 min.
            runCatching { dpm.setCameraDisabled(admin, true) }
                .onFailure { Log.w(TAG, "camera re-block failed: ${it.message}") }
            Log.i(TAG, "camera block restored after the owner-ordered capture")
        }
    }

    /**
     * The every-wake slow path (kid flavor, SignalApp presence tick):
     * mirror the owner's camBlockedOn device-doc field into the local
     * flag + the DPM — a toggle signal missed while offline applies the
     * moment the phone reconnects, and an active block is RE-ASSERTED on
     * every tick so a re-enabled admin or a ROM hiccup self-heals.
     */
    suspend fun ensureCameraBlock(app: SignalApp, deviceId: String) {
        val desired = app.firestoreRepository.readDeviceCamBlockedOn(deviceId) ?: return
        val s = app.settingsStore.data.first()
        if (s.cameraBlocked != desired) {
            runCatching { app.settingsStore.setCameraBlocked(desired) }
            Log.i(TAG, "camera-block flag synced from device doc: $desired")
        }
        val reason = applyCameraBlock(app, desired)
        if (reason != null) Log.w(TAG, "camera-block re-assert deferred: $reason")
    }

    // ------------------------------------------------------ unlock watch

    /** In-memory wrong-PIN streak (the device doc carries the report). */
    private val failStreak = java.util.concurrent.atomic.AtomicInteger(0)
    private var lastFailWriteAt = 0L

    /**
     * watch-login telemetry (the second Find Hub extra): the admin
     * receiver reports every wrong / eventually-correct unlock here.
     * Kid flavor only; fully isolated — any failure is swallowed (this
     * runs inside a broadcast receiver and must never throw).
     * Device doc fields (owner's UI reads them via the 60 s refresh):
     *   unlockFails     — current wrong-try streak (phone still locked)
     *   lastUnlockFailAt— epoch ms of the most recent wrong try
     *   lastUnlockStreak— the streak that just ended when it unlocked
     */
    fun onUnlockResult(context: Context, success: Boolean) {
        if (!com.signal.receiver.util.AppMode.KID) return
        runCatching {
            if (success) {
                val streak = failStreak.getAndSet(0)
                if (streak <= 0) return
                SignalApp.get(context).appScope.launch {
                    runCatching {
                        val deviceId = SignalApp.get(context).settingsStore.data.first().deviceId
                        if (deviceId.isNotBlank()) {
                            SignalApp.get(context).firestoreRepository
                                .mergeUnlockState(deviceId, 0, null, streak)
                        }
                    }.onFailure { Log.w(TAG, "unlock streak report skipped: ${it.message}") }
                }
            } else {
                val n = failStreak.incrementAndGet()
                val now = System.currentTimeMillis()
                // Human-paced events; throttle the tiny doc writes anyway so
                // a determined brute-force attempt cannot spam Firestore.
                if (now - lastFailWriteAt >= UNLOCK_WRITE_THROTTLE_MS) {
                    lastFailWriteAt = now
                    SignalApp.get(context).appScope.launch {
                        runCatching {
                            val deviceId = SignalApp.get(context).settingsStore.data.first().deviceId
                            if (deviceId.isNotBlank()) {
                                SignalApp.get(context).firestoreRepository
                                    .mergeUnlockState(deviceId, n, now, null)
                            }
                        }.onFailure { Log.w(TAG, "unlock fail report skipped: ${it.message}") }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "onUnlockResult swallowed: ${it.message}") }
    }
}
