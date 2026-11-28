package com.signal.receiver.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.signal.receiver.SignalApp
import kotlinx.coroutines.flow.first

/**
 * v1.23.21 POWER CONSOLE — every remaining device-admin power the platform
 * offers a plain (non-device-owner) admin, plus the two WRITE_SETTINGS
 * screen powers, in one toolbox (owner request: "ei device admin ba jei
 * permission name i hok shei permission er fole joto gulo power feature
 * ase ami shob chai — akdom alada screen e alada feature hishebe").
 *
 * v1.23.19 shipped the Find Hub four (wipe / new PIN / lock / camera
 * block) + wrong-PIN telemetry; v1.23.20 shipped the keep-alive grants
 * (battery / exact alarms / data saver / OEM background). This file
 * completes the DevicePolicyManager surface and adds the two screen
 * powers:
 *
 *   mf — setMaximumFailedPasswordsForWipe  (auto-wipe after N wrong PINs)
 *   ph — setPasswordHistoryLength           (last N PINs cannot be reused)
 *   lt — setMaximumTimeToLock               (max time before screen locks)
 *   cb — setScreenCaptureDisabled           (FLAG_SECURE system-wide)
 *   fp — KEYGUARD_DISABLE_FINGERPRINT       (fingerprint unlock off)
 *   fc — KEYGUARD_DISABLE_FACE / _IRIS      (face/iris unlock off)
 *   sm — KEYGUARD_DISABLE_TRUST_AGENTS      (Smart Lock off)
 *   nf — KEYGUARD_DISABLE_SECURE/UNREDACTED_NOTIFICATIONS + REMOTE_INPUT
 *   cm — KEYGUARD_DISABLE_SECURE_CAMERA     (no camera from lock screen)
 *   sc — KEYGUARD_DISABLE_SHORTCUTS_ALL + _WIDGETS_ALL
 *   at — setAutoTimeRequired                (force network time)
 *   mp — setPasswordQuality + setPasswordMinimumLength (minimum PIN length)
 *   st — Settings.System.SCREEN_OFF_TIMEOUT (screen timeout; WRITE_SETTINGS)
 *   so — Settings.System.STAY_ON_WHILE_PLUGGED_IN (stay awake charging)
 *
 * The state is one compact "powerCfg" string on the kid phone's device
 * doc ("mf=3;ph=3;cb=1;…") — the exact camBlockedOn self-heal shape,
 * one field instead of fourteen: the owner merge-writes the whole string
 * on any toggle, the admin_power signal is the fast path for one key,
 * and every presence tick (~15 min) re-asserts the FULL state so a
 * re-enabled admin, a ROM hiccup or a rebooted phone heals itself.
 *
 * EVERYTHING is deliberately conservative, exactly like SecurityAdmin:
 * every DPM call is runCatching-wrapped and returns an honest reason
 * string on failure (the owner's screen shows it — nothing fails
 * silently), and a phone where the owner never set any power pays one
 * tiny doc read per tick and nothing else.
 */
object AdminPowers {

    private const val TAG = "AdminPowers"

    /** Screen-timeout presets that are NOT "never" (ms). */
    const val SCR_TIMEOUT_UNSET = -1L
    const val SCR_TIMEOUT_DEFAULT = 0L

    // ------------------------------------------------------------- codec

    /** Ordered key list — the canonical encode order (stable wire format). */
    private val KEYS = listOf(
        "mf", "ph", "lt", "cb", "fp", "fc", "sm", "nf", "cm", "sc",
        "at", "mp", "st", "so",
    )

    /** The keyguard family — the keys whose setter REPLACES the whole
     *  keyguard policy, so they must always be written as a whole map. */
    private val KEYGUARD_KEYS = setOf("fp", "fc", "sm", "nf", "cm", "sc")

    /**
     * Encode a cfg map into the wire string ("mf=3;cb=1"). Unknown keys
     * are dropped; every value is normalized to a Long.
     */
    fun encode(map: Map<String, Long>): String =
        KEYS.filter { map.containsKey(it) }
            .joinToString(";") { "$it=${map[it]}" }

    /**
     * Parse a powerCfg string. Tolerant by design (it crosses phones,
     * versions and a tamperable doc): null/blank/garbage -> empty map;
     * duplicate keys keep the LAST value; unparsable values are skipped.
     */
    fun parse(raw: String?): Map<String, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Long>()
        raw.split(';', ',', '&', '\n').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0 && idx < part.length - 1) {
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim().toLongOrNull()
                if (k in KEYS && v != null) out[k] = v
            }
        }
        return out
    }

    /** Merge one key=value into a base cfg string, returning the new wire
     *  string (canonical order; all other keys preserved). */
    fun merge(base: String?, key: String, value: Long): String {
        val map = parse(base).toMutableMap()
        map[key] = value
        return encode(map)
    }

    // ------------------------------------------------------ keyguard split

    /**
     * v1.23.30 KEYGUARD SPLIT (pure, JVM-testable): partition a cfg into
     * (biometrics, everything-else) for the TWO setKeyguardDisabledFeatures
     * calls. WHY: a single combined call meant one ROM refusal poisoned
     * EVERY keyguard power — the field case (kid CLK-LX2 / EMUI 10):
     * fp=1 throws SecurityException (EMUI's hardened framework refuses
     * biometric-disable for a non-device-owner admin — verified against
     * AOSP android-10.0.0_r41, which itself puts NO flag restriction on a
     * plain admin, so the refusal is Huawei's own hardening), and with it
     * nf/cm/sc (secure notifications / camera / widgets blocks) died too
     * even though EMUI grants those. Two calls = the rest of the toolbox
     * survives a biometric refusal, and the owner's screen gets the
     * PRECISE reason ("keyguard_biometrics_refused") instead of a
     * generic one.
     *
     * Biometric group: fp (fingerprint) + fc (face/iris).
     * Everything else: sm (trust agents), nf (secure/unredacted
     * notifications + remote input), cm (secure camera), sc (shortcuts +
     * widgets).
     *
     * v1.23.33 CALL ORDER (owner report: "app thik-i bolche… kintu kaj
     * korsilo block" — the box said refused, the fingerprint block was
     * actually ON): setKeyguardDisabledFeatures REPLACES the admin's whole
     * keyguard policy — it is a setter, not an OR. v1.23.30 ran the
     * BIOMETRIC call first, so on the field phone the sequence was:
     * EMUI applies the fingerprint bit AND throws (an apply-then-refuse
     * OEM — the block worked, hence the owner's "kaj korsilo"), then the
     * rest call SUCCEEDED and REPLACED the policy without the fingerprint
     * bit — wiping the block the ROM had just applied, every single tick.
     * The order is now REST FIRST, FULL SET LAST (see [applyAll]): the
     * last call is the only one whose bits survive, so it is the one that
     * carries the biometric bits, and its verdict comes from the phone's
     * stored state ([biometricsAppliedDespiteRefusal]), not the exception.
     */
    fun splitKeyguardCfg(cfg: Map<String, Long>): Pair<Map<String, Long>, Map<String, Long>> {
        val biometrics = cfg.filterKeys { it == "fp" || it == "fc" }
        val rest = cfg.filterKeys { it == "sm" || it == "nf" || it == "cm" || it == "sc" }
        return biometrics to rest
    }

    /**
     * v1.23.33 READ-BACK VERDICT (pure, JVM-testable): when a biometric
     * setKeyguardDisabledFeatures call THREW, did the phone apply the bits
     * anyway? The field phone (kid CLK-LX2 / EMUI 10) answers BOTH ways at
     * once — it stores the biometric bits in the keyguard policy AND
     * throws SecurityException for a non-device-owner admin, which is
     * exactly how the block "worked" while the app's box was red. So the
     * exception is a complaint, not a verdict; the phone's stored state is
     * the truth.
     *
     * [readBack] is getKeyguardDisabledFeatures' answer for our admin
     * (API 17+, always legal at minSdk 26); -1 = the read itself failed
     * (no verdict possible — the honest refusal stands). [bioFlags] are
     * the bits we demanded. ALL demanded bits present = the OEM
     * applied-then-refused = applied.
     */
    fun biometricsAppliedDespiteRefusal(readBack: Int, bioFlags: Int): Boolean =
        readBack >= 0 && bioFlags != 0 && (readBack and bioFlags) == bioFlags

    // ---------------------------------------------------------- appliers

    private fun dpm(context: Context): DevicePolicyManager? =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager

    private fun admin(context: Context): ComponentName =
        ComponentName(context, SecurityAdminReceiver::class.java)

    /**
     * Apply ONE power (fast path — the admin_power signal handler).
     * Returns null on success, an honest reason string otherwise.
     */
    fun applyOne(context: Context, key: String, value: Long): String? {
        if (key !in KEYS) return "power_unknown_key"
        val cfg = HashMap<String, Long>()
        cfg[key] = value
        return applyAll(context, cfg)
    }

    /**
     * v1.23.70 (audit #12 — keyguard wipe): the MERGED fast path. The old
     * [applyOne] sent a ONE-key map — fine for every DPM/Settings setter
     * (they are independent), but setKeyguardDisabledFeatures REPLACES the
     * admin's whole keyguard policy, so toggling ONE keyguard key (say
     * nf=1) with a one-key map WIPED every other keyguard block (fp / fc /
     * sm / cm / sc) until the next presence-tick ensure re-asserted the
     * full map ~15 min later — a silent weekly-ish un-protect window on
     * every keyguard toggle. This variant reads the phone's STORED full
     * cfg (the device-doc field the owner merge-writes before sending the
     * signal — the exact source [ensure] re-asserts from) and applies the
     * whole thing with this key overridden, so the keyguard policy is
     * always written WHOLE. Non-keyguard keys keep the exact one-key apply
     * (nothing to merge — their setters are independent). A failed/blank
     * doc read SKIPS keyguard-family keys entirely (v1.23.77 deep-audit
     * D-16: the old one-key "degraded" fallback was itself a keyguard
     * wipe); the ensure heals the full map within one tick.
     */
    suspend fun applyOneMerged(
        app: com.signal.receiver.SignalApp,
        deviceId: String,
        key: String,
        value: Long,
    ): String? {
        if (key !in KEYS) return "power_unknown_key"
        val keyguardFamily = key in KEYGUARD_KEYS
        if (!keyguardFamily) return applyOne(app, key, value)
        val raw = runCatching {
            app.firestoreRepository.readDevicePowerCfg(deviceId)
        }.getOrNull()
        // v1.23.77 (deep-audit D-16): a failed/blank/garbled read used to
        // "degrade" to the ONE-KEY apply — but setKeyguardDisabledFeatures
        // REPLACES the admin's whole keyguard policy, so that fallback WIPED
        // every sibling keyguard block (fp/fc/sm/nf/cm/sc) until the next
        // presence-tick ensure re-asserted the full map ~15 min later — the
        // exact silent un-protect window applyOneMerged was written to
        // close. In the degraded state there is no full cfg to merge into,
        // so a keyguard-family key is SKIPPED entirely (honest reason back
        // to the owner; the ensure heals the whole map on its next tick).
        // Non-keyguard keys keep the one-key fallback — their setters are
        // independent, nothing to wipe.
        if (raw.isNullOrBlank() || parse(raw).isEmpty()) {
            Log.w(TAG, "degraded read: skipping keyguard key $key until next ensure")
            return "power_cfg_unreadable"
        }
        val cfg = HashMap(parse(raw))
        cfg[key] = value
        return applyAll(app, cfg)
    }

    /**
     * v1.24.02 (the "admin power stronger" round — LOCKDOWN preset): apply
     *  SEVERAL keys at once, merged into the phone's STORED full cfg — the
     *  multi-key generalization of [applyOneMerged]. The owner's LOCKDOWN /
     *  LIFT presets carry ten keys in ONE admin_power message; applying them
     *  one by one would re-write the keyguard policy six times, and a
     *  one-key map on a keyguard key is the exact sibling-wipe
     *  [applyOneMerged] exists to prevent. One merged whole-map apply is both
     *  correct and one DPM call per key. Non-keyguard-only maps apply as-is.
     */
    suspend fun applyManyMerged(
        app: com.signal.receiver.SignalApp,
        deviceId: String,
        overrides: Map<String, Long>,
    ): String? {
        val keys = overrides.filterKeys { it in KEYS }
        if (keys.isEmpty()) return "power_unknown_key"
        if (keys.keys.none { it in KEYGUARD_KEYS }) return applyAll(app, keys)
        val raw = runCatching {
            app.firestoreRepository.readDevicePowerCfg(deviceId)
        }.getOrNull()
        // Same degraded-read discipline as applyOneMerged (D-16): no full
        // cfg to merge into -> skip the keyguard writes rather than wipe.
        if (raw.isNullOrBlank() || parse(raw).isEmpty()) {
            Log.w(TAG, "degraded read: skipping keyguard preset until next ensure")
            return "power_cfg_unreadable"
        }
        val cfg = HashMap(parse(raw))
        cfg.putAll(keys)
        return applyAll(app, cfg)
    }

    /**
     * Apply a whole cfg map (slow path — the presence-tick ensure).
     * Returns the FIRST failure reason (null = everything applied), so
     * the caller surfaces one honest string instead of a wall of text;
     * every entry is still attempted (a failing key never blocks the
     * rest — the same one-failure-doesn't-stop-the-chain discipline as
     * the camera-block ensure).
     *
     * Round 2 fix (control#6): @Suppress("DEPRECATION") is DELIBERATE —
     * verified against the SDK 37 platform jar: setPasswordQuality /
     * setPasswordMinimumLength / setAutoTimeRequired (and the
     * KEYGUARD_DISABLE_REMOTE_INPUT flag) are deprecated there, but they
     * remain the ONLY plain-(non-owner) device-admin APIs for these
     * powers: the replacements (setRequiredPasswordComplexity,
     * resetPasswordWithToken) are device/profile-owner only and would
     * throw SecurityException for this app's plain admin. The deprecated
     * setters still function (deprecated ≠ removed) and every call stays
     * runCatching-wrapped with an honest refusal reason.
     */
    @Suppress("DEPRECATION")
    fun applyAll(context: Context, cfg: Map<String, Long>): String? {
        if (cfg.isEmpty()) return null
        var firstFailure: String? = null

        fun fail(reason: String) {
            if (firstFailure == null) firstFailure = reason
            Log.w(TAG, "power apply refused: $reason")
        }

        val dm = dpm(context)
        if (dm == null) {
            return "device_policy_missing"
        }
        val component = admin(context)
        val active = runCatching { dm.isAdminActive(component) }.getOrDefault(false)
        val writeSettingsOk = runCatching {
            Settings.System.canWrite(context)
        }.getOrDefault(false)

        // --- password-family powers (device admin) ---
        if (cfg.containsKey("mf") || cfg.containsKey("ph") ||
            cfg.containsKey("mp")
        ) {
            if (!active) fail("device_admin_missing") else {
                cfg["mf"]?.let { n ->
                    runCatching {
                        dm.setMaximumFailedPasswordsForWipe(component, n.coerceIn(0, 100).toInt())
                    }.onFailure { fail("max_fail_wipe_refused") }
                }
                // PIN history: the last N PINs/passwords cannot be reused
                // when the phone's unlock changes next (setPasswordHistory-
                // Length — the platform's own anti-cycling power).
                cfg["ph"]?.let { n ->
                    runCatching {
                        dm.setPasswordHistoryLength(component, n.coerceIn(0, 50).toInt())
                    }.onFailure { fail("pin_history_refused") }
                }
                cfg["mp"]?.let { n ->
                    runCatching {
                        if (n > 0) {
                            dm.setPasswordQuality(
                                component,
                                DevicePolicyManager.PASSWORD_QUALITY_NUMERIC
                            )
                            dm.setPasswordMinimumLength(component, n.coerceIn(1, 16).toInt())
                        } else {
                            dm.setPasswordQuality(
                                component,
                                DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED
                            )
                            dm.setPasswordMinimumLength(component, 0)
                        }
                    }.onFailure { fail("pin_policy_refused") }
                }
            }
        }

        // --- screen-lock timeout cap (device admin) ---
        if (cfg.containsKey("lt")) {
            if (!active) fail("device_admin_missing") else {
                cfg["lt"]?.let { ms ->
                    runCatching {
                        // 0 = remove the cap (the platform's own default is
                        // effectively "no limit"); any other value caps the
                        // user's screen-lock timeout at that many ms.
                        dm.setMaximumTimeToLock(
                            component,
                            if (ms <= 0L) Long.MAX_VALUE else ms.coerceIn(1_000L, 3_600_000L)
                        )
                    }.onFailure { fail("lock_timeout_refused") }
                }
            }
        }

        // --- screen-capture block (device admin) ---
        if (cfg.containsKey("cb")) {
            if (!active) fail("device_admin_missing") else {
                cfg["cb"]?.let { on ->
                    runCatching { dm.setScreenCaptureDisabled(component, on != 0L) }
                        .onFailure { fail("capture_block_refused") }
                }
            }
        }

        // --- keyguard powers (device admin, v1.23.33: REST-FIRST ORDER +
        //     READ-BACK VERDICT — see [splitKeyguardCfg] and
        //     [biometricsAppliedDespiteRefusal]; a biometric refusal still
        //     cannot kill the notification/camera/widget blocks, and an OEM
        //     that APPLIES the biometric bits before throwing no longer has
        //     them wiped by the follow-up call) ---
        if (cfg.containsKey("fp") || cfg.containsKey("fc") ||
            cfg.containsKey("sm") || cfg.containsKey("nf") ||
            cfg.containsKey("cm") || cfg.containsKey("sc")
        ) {
            if (!active) fail("device_admin_missing") else {
                val (biometrics, rest) = splitKeyguardCfg(cfg)

                // The two flag sets. setKeyguardDisabledFeatures REPLACES
                // the admin's whole keyguard policy (a setter, not an OR),
                // so the LAST call's flags are the ones that stick.
                var restFlags = 0
                if ((rest["sm"] ?: 0L) != 0L) {
                    restFlags = restFlags or DevicePolicyManager.KEYGUARD_DISABLE_TRUST_AGENTS
                }
                if ((rest["nf"] ?: 0L) != 0L) {
                    restFlags = restFlags or
                        DevicePolicyManager.KEYGUARD_DISABLE_SECURE_NOTIFICATIONS or
                        DevicePolicyManager.KEYGUARD_DISABLE_UNREDACTED_NOTIFICATIONS or
                        DevicePolicyManager.KEYGUARD_DISABLE_REMOTE_INPUT
                }
                if ((rest["cm"] ?: 0L) != 0L) {
                    restFlags = restFlags or DevicePolicyManager.KEYGUARD_DISABLE_SECURE_CAMERA
                }
                if ((rest["sc"] ?: 0L) != 0L) {
                    restFlags = restFlags or DevicePolicyManager.KEYGUARD_DISABLE_WIDGETS_ALL
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        restFlags = restFlags or DevicePolicyManager.KEYGUARD_DISABLE_SHORTCUTS_ALL
                    }
                }
                var bioFlags = 0
                if ((biometrics["fp"] ?: 0L) != 0L) {
                    bioFlags = bioFlags or DevicePolicyManager.KEYGUARD_DISABLE_FINGERPRINT
                }
                if ((biometrics["fc"] ?: 0L) != 0L) {
                    // Face + iris arrive with API 28; below that the bits
                    // simply did not exist and stay unset (an Android 8-9
                    // phone has neither sensor wired to them anyway).
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        bioFlags = bioFlags or DevicePolicyManager.KEYGUARD_DISABLE_FACE or
                            DevicePolicyManager.KEYGUARD_DISABLE_IRIS
                    }
                }
                val wantRest = rest.isNotEmpty()
                val wantBio = biometrics.isNotEmpty()
                val bioOn = bioFlags != 0

                // Call 1 — everything a plain admin may set (trust agents,
                // secure/unredacted notifications, remote input, secure
                // camera, widgets, shortcuts), and ALSO the "biometrics
                // back on" transition: a call carrying NO biometric bits
                // sets the rest AND clears any biometric block in the one
                // call EMUI-type ROMs accept. It runs FIRST so a biometric
                // refusal can never take the rest of the toolbox down
                // with it (the v1.23.30 goal, kept).
                if (wantRest || (wantBio && !bioOn)) {
                    runCatching { dm.setKeyguardDisabledFeatures(component, restFlags) }
                        .onFailure { fail("keyguard_refused") }
                }

                // Call 2 — the biometric block (fingerprint / face /
                // iris), LAST so no later call can wipe what it set. It
                // carries the FULL desired set: on an AOSP-type ROM the
                // call succeeds and lands the whole policy in one state;
                // on an EMUI-type ROM it throws — and that exception is a
                // complaint, NOT a verdict, because the field phone
                // (CLK-LX2 / EMUI 10) APPLIES the bits and throws anyway
                // (owner report: the block worked while the box was red).
                // So before reporting the refusal we ask the phone what
                // its keyguard ACTUALLY holds (v1.23.33 READ-BACK
                // VERDICT); only a state that is genuinely missing the
                // biometric bits is a refusal.
                if (bioOn) {
                    val refused = runCatching {
                        dm.setKeyguardDisabledFeatures(component, restFlags or bioFlags)
                    }.isFailure
                    if (refused) {
                        val now = runCatching {
                            dm.getKeyguardDisabledFeatures(component)
                        }.getOrDefault(-1)
                        if (biometricsAppliedDespiteRefusal(now, bioFlags)) {
                            Log.w(
                                TAG,
                                "keyguard biometrics: ROM refused the call but the " +
                                    "flags ARE set (applied-then-refused) — counted as applied"
                            )
                        } else {
                            fail("keyguard_biometrics_refused")
                        }
                    }
                }
            }
        }

        // --- force network time (device admin; some ROMs reserve this for
        //     device owners — the honest refusal travels to the owner) ---
        if (cfg.containsKey("at")) {
            if (!active) fail("device_admin_missing") else {
                cfg["at"]?.let { on ->
                    runCatching { dm.setAutoTimeRequired(component, on != 0L) }
                        .onFailure { fail("auto_time_refused") }
                }
            }
        }

        // --- screen powers (WRITE_SETTINGS special access, NOT the admin) ---
        if (cfg.containsKey("st") || cfg.containsKey("so")) {
            val st = cfg["st"]
            val so = cfg["so"]
            if (!writeSettingsOk && (st != null && st != SCR_TIMEOUT_UNSET || so != null)) {
                fail("write_settings_missing")
            } else {
                st?.let { ms ->
                    if (ms == SCR_TIMEOUT_UNSET) return@let // untouched
                    runCatching {
                        if (ms == SCR_TIMEOUT_DEFAULT) {
                            // Restore: the backup taken before the first
                            // forced change (a sane 30 s when none exists).
                            val backup = readBackupTimeout(context)
                            Settings.System.putLong(
                                context.contentResolver,
                                Settings.System.SCREEN_OFF_TIMEOUT,
                                backup,
                            )
                        } else {
                            // Back up the phone's own timeout ONCE, so the
                            // "System default" option can honestly restore
                            // what the user had before we touched it.
                            ensureBackupTimeout(context)
                            Settings.System.putLong(
                                context.contentResolver,
                                Settings.System.SCREEN_OFF_TIMEOUT,
                                ms.coerceIn(1_000L, 24 * 3_600_000L),
                            )
                        }
                    }.onFailure { fail("scr_timeout_refused") }
                }
                so?.let { on ->
                    runCatching {
                        // v1.23.70 (audit #12): STAY_ON_WHILE_PLUGGED_IN moved
                        // to Settings.Global in API 17 — the old
                        // Settings.System write could never succeed for an
                        // app (the toggle reported "refused" on every phone,
                        // forever). The Global write is the real home; it
                        // succeeds when this install holds
                        // WRITE_SECURE_SETTINGS (an adb-granted privileged
                        // install), and throws an honest SecurityException
                        // otherwise — which surfaces as stay_on_refused, the
                        // same honest reason as before, except now the power
                        // actually works where it CAN work.
                        Settings.Global.putInt(
                            context.contentResolver,
                            Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                            if (on != 0L) 7 else 0, // AC | USB | WIRELESS
                        )
                    }.onFailure { fail("stay_on_refused") }
                }
            }
        }

        return firstFailure
    }

    // -------------------------------------------------- timeout backup

    private const val BACKUP_FILE = "power_scr_timeout_backup"

    /** The phone's original screen timeout, captured before the first
     *  forced change (0 = none captured yet). Private file, tiny, one long. */
    private fun ensureBackupTimeout(context: Context) {
        runCatching {
            val f = context.getFileStreamPath(BACKUP_FILE)
            if (!f.exists()) {
                val current = runCatching {
                    Settings.System.getLong(
                        context.contentResolver,
                        Settings.System.SCREEN_OFF_TIMEOUT,
                    )
                }.getOrDefault(30_000L)
                context.openFileOutput(BACKUP_FILE, Context.MODE_PRIVATE).use {
                    it.write(current.toString().toByteArray())
                }
            }
        }.onFailure { Log.w(TAG, "timeout backup skipped: ${it.message}") }
    }

    private fun readBackupTimeout(context: Context): Long = runCatching {
        val f = context.getFileStreamPath(BACKUP_FILE)
        if (!f.exists()) return@runCatching 30_000L
        f.readText().trim().toLongOrNull()?.coerceIn(1_000L, 24 * 3_600_000L)
            ?: 30_000L
    }.getOrDefault(30_000L)

    // ------------------------------------------------------------ ensure

    /**
     * The every-wake slow path (kid flavor, presence tick): read the
     * owner's desired powerCfg from THIS phone's device doc and RE-ASSERT
     * the full state — the exact ensureCameraBlock discipline. That means
     * EVERY tick, not just on change: DPM calls and the two Settings
     * writes are cheap idempotent setters, and re-asserting is what heals
     * a re-enabled admin, a ROM hiccup, a rebooted phone AND a holder who
     * manually reverted a power in the phone's own Settings — the owner's
     * choice wins again within ~15 min. A toggle the phone missed while
     * offline applies the moment it reconnects; a phone where the owner
     * never set anything pays one doc read and nothing else (blank cfg ->
     * return before a single DPM call).
     *
     * v1.23.23 HONEST POWER FEEDBACK: the FIRST refusal (if any) is now
     * PUBLISHED into this phone's device doc (powerErr / powerErrAt, the
     * mergeUnlockState shape) so the owner's AdminHealthCard shows it —
     * until this release the slow path only logged, and "the ROM refuses
     * this power / the admin is off" was invisible from the owner's side
     * (the fast-path signal carries its own refusal, but the ~15-min
     * re-assert never did). Change-throttled: the tiny doc write fires
     * only when the reported reason actually CHANGES (a dead admin that
     * stays dead re-logs, it does not re-write every 15 minutes).
     */
    suspend fun ensure(app: SignalApp, deviceId: String) {
        val raw = app.firestoreRepository.readDevicePowerCfg(deviceId) ?: return
        if (raw.isBlank()) return
        val cfg = parse(raw)
        if (cfg.isEmpty()) return
        val reason = runCatching { applyAll(app, cfg) }.getOrNull()
        if (reason != null) {
            // applyAll already tried every key individually and surfaced
            // the first honest refusal (a partial apply DID happen); log
            // it AND publish it to the owner (v1.23.23, see class doc).
            Log.w(TAG, "power ensure partial refusal: $reason")
            reportErr(app, deviceId, reason)
        } else {
            Log.i(TAG, "power cfg asserted (${cfg.size} keys)")
            reportErr(app, deviceId, null)
        }
    }

    /** The last refusal this process published ("" = last was success) —
     *  the throttle that keeps a persistently-refusing phone at ONE doc
     *  write per reason change instead of one per ~15-min tick. */
    private var lastReportedErr: String? = null

    private suspend fun reportErr(app: SignalApp, deviceId: String, err: String?) {
        val clean = err?.trim().orEmpty()
        if (clean == lastReportedErr) return
        lastReportedErr = clean
        runCatching {
            app.firestoreRepository.mergePowerErr(deviceId, clean.ifEmpty { null })
        }.onFailure { Log.w(TAG, "power err report skipped: ${it.message}") }
    }
}
