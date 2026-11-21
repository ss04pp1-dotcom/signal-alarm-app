package com.signal.receiver.model

import kotlinx.serialization.Serializable

/**
 * Receiver device registration entry, mirrored into Firestore /devices/{deviceId}.
 *
 * The deviceId is generated locally on first launch and persisted in DataStore.
 * The fcmToken is refreshed by Firebase SDK and pushed to Firestore on every
 * change (FcmTokenRegistrar). ownerUid is the auth uid of the user who owns
 * this device (set during onboarding / sender authentication).
 */
@Serializable
data class DeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val fcmToken: String,
    val ownerUid: String?,
    val platform: String = "android",
    // v1.16.1: nullable type. Local/registration DeviceInfo still defaults to
    // THIS phone's real version (unchanged write behavior); the PARSED device
    // (getDevices) can now carry null = the doc had no version — the old
    // non-null default painted stale phones as "current", which is exactly
    // how the 2026-10-19 kid-relay=0 cause (an old app with a dead TURN list)
    // stayed invisible in the picker.
    val appVersion: String? = com.signal.receiver.util.Constants.APP_VERSION,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastSeen: Long = System.currentTimeMillis(),
    /**
     * Which build flavor this device runs: "full" (owner's phone) or
     * "kid" (sold / handed-over device with the restricted app). Written
     * during device registration so the sender can tell them apart.
     */
    val appType: String? = null,
    /**
     * v1.8.0 permission health snapshot — refreshed with every heartbeat
     * (merge-set into the same device doc). Lets the owner's phone see, from
     * a distance, exactly which of the phone's grants went missing (OEM ROMs
     * love silently resetting them after an update), e.g.:
     *   overlay / battery / notifications / usage / accessibility /
     *   exactAlarms / deviceAdmin -> Boolean.
     * Null = the phone runs an older app version that does not report yet.
     */
    val perm: Map<String, Boolean>? = null,
    /**
     * v1.23.93 PERMISSION WATCHDOG: the keys that flipped true -> false on
     * that phone at [permAlertAtMs] ("camera,microphone"; "" = recovered —
     * every key of the previous alert is back ON). Written by the kid's
     * heartbeat ONLY on a flip or a recovery (merge keeps the last value
     * between), so a fresh atMs is always a NEW event. Nulls = that phone
     * runs an older app version that does not report alerts.
     */
    val permAlertKeys: String? = null,
    val permAlertAtMs: Long? = null,
    /**
     * v1.9.0 phone status (refreshed with every heartbeat): battery percent,
     * charging flag, network kind ("wifi" | "mobile" | "none") and the WiFi
     * name when readable. Nulls = older app version on that phone.
     */
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val net: String? = null,
    val wifiSsid: String? = null,
    /**
     * v1.9.0 location breadcrumbs — the last ~10 h of periodic points
     * (newest LAST) appended by that phone's heartbeat. Null/empty = no
     * location permission on that phone or an older app version.
     */
    val crumbs: List<Crumb>? = null,
    /**
     * v1.19.0 ACCOUNT LINK: true once this phone is signed in with the shared
     * owner account — either via the Account screen (owner/full phone) or via
     * the invisible remote link (kid phone). Written by every registration/
     * heartbeat (`auth.currentUser non-anonymous`), so it self-heals. Null =
     * an older app version that does not report it yet.
     */
    val accountLinked: Boolean? = null,
    /**
     * v1.19.0 ACCOUNT LINK: this device's RSA public key (base64 X.509) that
     * the OWNER uses to encrypt the account credentials when remotely linking
     * this phone. Published by every registration/heartbeat while a local
     * keypair exists. The private key NEVER leaves this phone's app-private
     * storage. Null = old app version (cannot be remotely linked — update it).
     */
    val linkPublicKey: String? = null,
    /**
     * v1.19.5: the last time this device's UNLINKED app asked the worker
     * pairing channel for the account (throttled server-side stamp written
     * by /api/pair/poll; null = it has not asked since the feature shipped,
     * or the phone is linked / runs an older worker). Lets the owner SEE a
     * phone that is alive and waiting vs a silent or stale-duplicate entry.
     */
    val lastPollAt: Long? = null,
    /**
     * v1.19.11 REBIND MARKER: set by the Worker's /api/pair/register when a
     * STALE LINKED doc is taken over by a fresh registration (the v1.19.5
     * self-healing rebind). The OWNER app turns this into a warning card
     * ("this device was re-registered from a different install — was that
     * you?") — the kid app NEVER reads or shows it. Survives heartbeats
     * (merge writes). Null = this doc was never rebound.
     */
    val rebindAt: Long? = null,
    /**
     * v1.19.13: the owner-chosen name pushed to the CLOUD device doc
     * (field "ownerLabel") — unlike the v1.19.11 local-only label, this
     * copy travels with the device. Written ONLY by the owner's phone
     * (Sender -> gear -> pencil); registration/heartbeat maps never
     * contain the key, so merge() preserves it forever. The kid/sold
     * phone shows it on its status screen as its device name — how the
     * holder tells which entry they are, and how the owner confirms
     * which phone an entry is, with no device id anywhere.
     *
     * SECURITY: it is a display-only string (max 40 chars, trimmed,
     * blank = none). It cannot register, bind or authenticate anything —
     * the rebind attack needs the device ID, which is never present here.
     * The owner's own phone always prefers its LOCAL label for display,
     * so a tampered cloud field cannot change what the owner sees.
     */
    val ownerLabel: String? = null,
    /**
     * v1.23.0 AUTOMATIC CALL RECORDER: the OWNER-written desired state for
     * this kid phone ("callRecOn" in the device doc). The kid syncs its
     * local flag from this at every heartbeat, so a toggle its phone
     * missed while offline still applies the moment it returns. Null = the
     * owner never toggled it (or that phone runs an older app).
     */
    val callRecOn: Boolean? = null,
    /**
     * v1.23.0: KID-reported count of finished recordings still waiting in
     * this phone's local queue (not yet uploaded — no internet since the
     * call ended). Written into the device doc by the kid's heartbeat;
     * read by the owner's Call Recordings card as "X waiting on phone".
     * Null = older app / feature never enabled.
     */
    val callRecPending: Int? = null,
    /**
     * v1.23.0: KID-reported diagnostic — true when the phone's ROM mutes
     * the microphone during calls for third-party apps (every audio source
     * in the fallback chain produced digital silence). Honest flag so the
     * owner sees "this phone's system blocks call audio" instead of
     * wondering why the files are empty. Null = not (yet) observed.
     */
    val callRecMuted: Boolean? = null,
    /**
     * v1.23.55 REMOTE MUTE: the OWNER-written desired mute state for this
     * kid phone ("phoneMuted" in the device doc — music/ring/notification
     * streams silenced, the alarm stream untouched). The kid syncs +
     * re-asserts it at every heartbeat. Null = the owner never muted it
     * (or that phone runs an older app).
     */
    val phoneMuted: Boolean? = null,
    /**
     * v1.23.19 SECURITY POWERS: the OWNER-written desired camera-block
     * state for this kid phone ("camBlockedOn" in the device doc). The
     * kid syncs + re-asserts it at every heartbeat. Null = the owner
     * never toggled it (or that phone runs an older app).
     */
    val camBlockedOn: Boolean? = null,
    /**
     * v1.23.19 watch-login: KID-reported wrong-unlock streak currently
     * in progress (the phone is still locked — someone is guessing the
     * PIN). Written into the device doc by SecurityAdminReceiver via
     * SecurityAdmin; read by the owner's Security Powers card.
     */
    val unlockFails: Int? = null,
    /**
     * v1.23.19 watch-login: epoch ms of the most recent wrong unlock try
     * on this kid phone. Null = none ever reported.
     */
    val lastUnlockFailAt: Long? = null,
    /**
     * v1.23.21 watch-login: the wrong-try streak that just ENDED when
     * the phone finally unlocked (written once, at the success). Null =
     * no streak ever ended (clean unlocks only).
     */
    val lastUnlockStreak: Int? = null,
    /**
     * v1.23.21 POWER CONSOLE: the OWNER-written desired admin-power state
     * for this kid phone ("powerCfg" in the device doc — one compact
     * "mf=3;ph=3;cb=1;…" string, the camBlockedOn shape). The kid
     * parses + re-asserts the full state at every heartbeat. Null = the
     * owner never set any power (or that phone runs an older app).
     */
    val powerCfg: String? = null,
    /**
     * v1.23.23 HONEST POWER FEEDBACK: KID-reported machine reason of the
     * LAST refusal its ~15-min power re-assert hit ("device_admin_missing",
     * "auto_time_refused", "<power>_refused"…; empty/absent = the last
     * re-assert applied cleanly, or that phone runs an older app). Written
     * by AdminPowers.ensure through mergePowerErr — the mergeUnlockState
     * shape; read by the owner's AdminHealthCard so a ROM-level refusal is
     * visible from a distance.
     */
    val powerErr: String? = null,
    /** Epoch ms of that last reported power refusal (null = none). */
    val powerErrAt: Long? = null,
) {
    /**
     * One periodic location history point. Kept as a nested type so the
     * Firestore parsing (map -> data class) lives next to the definition.
     */
    @kotlinx.serialization.Serializable
    data class Crumb(val lat: Double, val lng: Double, val ts: Long)
}
