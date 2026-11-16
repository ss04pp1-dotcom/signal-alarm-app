package com.signal.receiver.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "signal_receiver_settings"
)

/**
 * Persistent app settings backed by Jetpack DataStore.
 *
 * Stored locally on-device. Used by:
 *  - AlarmAudioManager (sound uri, volume)
 *  - VibrationManager (on/off)
 *  - SignalHandler (full-screen message toggle)
 *  - UI screens (default behavior, device id)
 *
 * Why DataStore: type-safe, async-first, avoids StrictMode + ANR issues that
 * SharedPreferences causes on background reads.
 */
class SettingsStore(private val context: Context) {

    private object Keys {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val FCM_TOKEN = stringPreferencesKey("fcm_token")
        val FCM_REGISTERED = booleanPreferencesKey("fcm_registered")
        val FCM_ERROR = stringPreferencesKey("fcm_error")
        val OWNER_UID = stringPreferencesKey("owner_uid")
        // v1.18.0: base64 of the PBKDF2-derived media key (audit S4). Stored
        // ONLY in the app's private DataStore — never in Firestore, never in
        // the APK. Written at account sign-in; empty until then.
        val MEDIA_KEY = stringPreferencesKey("media_key_b64")
        // v1.23.33 (audit L-90): the LEGACY constant-salt twin of the media
        // key — decode-compat only (enc2 blobs written before the
        // account-bound salt). Same private-DataStore at-rest caveat as
        // MEDIA_KEY (see the M-58 warn).
        val MEDIA_KEY_LEGACY = stringPreferencesKey("media_key_legacy_b64")
        // v1.18.0: the account email this phone is signed in with (shared
        // owner account on both phones) — shown on the Account screen.
        val ACCOUNT_EMAIL = stringPreferencesKey("account_email")
        val ALARM_SOUND_URI = stringPreferencesKey("alarm_sound_uri")
        val ALARM_VOLUME = intPreferencesKey("alarm_volume")     // 0-100 (we map to 0-7 stream volume)
        val VIBRATION_ENABLED = booleanPreferencesKey("vibration_enabled")
        // v1.23.46 (audit F-05): FULLSCREEN_MESSAGE_ENABLED and DEFAULT_BEHAVIOR
        // keys removed with their placebo UI — values already persisted on
        // upgraded phones stay as unread orphans (harmless).
        // v1.23.46 (audit F-15): the media keys move to Keystore-wrapped
        // byte envelopes (MEDIA_KEY_ENC…); the old plaintext string keys stay
        // readable for migration (first write after upgrade removes them).
        val MEDIA_KEY_ENC = byteArrayPreferencesKey("media_key_enc")
        val MEDIA_KEY_LEGACY_ENC = byteArrayPreferencesKey("media_key_legacy_enc")
        val MEDIA_KEY_PRE600_ENC = byteArrayPreferencesKey("media_key_pre600_enc")
        val MEDIA_KEY_LEGACY_PRE600_ENC = byteArrayPreferencesKey("media_key_legacy_pre600_enc")
        // v1.23.46 (audit F-15): the PRE-UPGRADE plaintext twins of the
        // pre600 stash — written by FirebaseAuthGate at the first re-sign-in
        // on this build, read back here only until the sealed write lands.
        val MEDIA_KEY_PRE600 = stringPreferencesKey("media_key_pre600")
        val MEDIA_KEY_LEGACY_PRE600 = stringPreferencesKey("media_key_legacy_pre600")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        // v1.21.0 security hardening: kid-session pairing marker.
        val PAIRED = booleanPreferencesKey("kid_paired")
        // v1.23.0 AUTOMATIC CALL RECORDER (kid flavor): the on/off switch,
        // mirrored into this phone's device doc (callRecOn) so the owner's
        // UI and a re-installed phone stay in sync. Default FALSE — the
        // feature only runs after the owner explicitly turns it on (the
        // toggle travels via the callrec_toggle signal + the device doc).
        val CALL_REC_ENABLED = booleanPreferencesKey("call_rec_enabled")
        // v1.23.0: the MediaRecorder.AudioSource name that last produced
        // NON-silent call audio on this phone ("VOICE_COMMUNICATION",
        // "MIC", "VOICE_RECOGNITION", "VOICE_CALL"). The recorder walks
        // the fallback chain per call until one works, then pins it here —
        // ROMs differ wildly in which source carries call audio for
        // third-party apps.
        val CALL_REC_SOURCE = stringPreferencesKey("call_rec_source")
        // v1.23.19 SECURITY POWERS (kid flavor): the camera-block switch,
        // mirrored from the owner's camBlockedOn device-doc field (the
        // callRecOn pattern — the device doc is the source of truth, the
        // signal is the fast path, the heartbeat sync is the slow path
        // + the re-assert). Default FALSE: the camera stays fully working
        // until the owner explicitly blocks it.
        val CAMERA_BLOCKED = booleanPreferencesKey("camera_blocked")
        // v1.23.55 REMOTE MUTE (kid flavor): the owner-commanded mute state
        // (music/ring/notification streams at 0, alarm stream untouched),
        // mirrored from the owner's phoneMuted device-doc field (the
        // callRecOn pattern). Plus the pre-mute stream volumes saved at the
        // FIRST mute, restored on unmute (absent = restore to max/3).
        val PHONE_MUTED = booleanPreferencesKey("phone_muted")
        val PHONE_MUTED_SAVED_MUSIC = intPreferencesKey("phone_muted_saved_music")
        val PHONE_MUTED_SAVED_RING = intPreferencesKey("phone_muted_saved_ring")
        val PHONE_MUTED_SAVED_NOTIF = intPreferencesKey("phone_muted_saved_notif")
        // v1.23.63 BLACKOUT (kid flavor): the armed flag — true while the
        // true-black overlay owns the screen (owner-armed via the
        // blackout_toggle signal, or holder-armed by touching the driven
        // phone). Persisted so a reboot re-arms (BootReceiver) and the
        // presence tick heals it; mirrors the owner's blackoutOn
        // device-doc field (the phoneMuted pattern) with the kid able to
        // publish a touch-ARM back into that field.
        val BLACKOUT_ARMED = booleanPreferencesKey("blackout_armed")
        // v1.22.3 (audit LOW): dead key removed — nothing ever wrote it.
        // v1.19.11 DEVICE LABELS: owner-chosen display names for devices
        // (deviceId -> human label, e.g. "Sold phone"). Stored ONLY on THIS
        // phone — the raw deviceId never appears in the picker once a label
        // exists, and nothing about the label ever touches Firestore (no
        // rules dependency, no sync needed: this is the single owner phone).
        // Keys are dynamic: label_<deviceId> / rebindack_<deviceId>.
        const val LABEL_PREFIX = "label_"
        const val REBIND_ACK_PREFIX = "rebindack_"
    }

    val data: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            deviceId = p[Keys.DEVICE_ID] ?: "",
            // v1.23.33 (audit L-72): Build.MODEL is non-null — the old
            // `?: "Android"` elvis was dead code. ifBlank covers the only
            // real edge (blank MODEL on exotic ROMs).
            deviceName = p[Keys.DEVICE_NAME] ?: android.os.Build.MODEL.ifBlank { "Android" },
            fcmToken = p[Keys.FCM_TOKEN] ?: "",
            fcmRegistered = p[Keys.FCM_REGISTERED] ?: false,
            fcmError = p[Keys.FCM_ERROR] ?: "",
            ownerUid = p[Keys.OWNER_UID],
            // v1.23.46 (audit F-15): the media keys read from the
            // Keystore-sealed byte envelopes first, falling back to the
            // pre-upgrade plaintext string keys (auto-migration: the next
            // write re-seals and removes the plaintext twin).
            mediaKeyB64 = unwrapKey(p[Keys.MEDIA_KEY_ENC], p[Keys.MEDIA_KEY]) ?: "",
            mediaKeyLegacyB64 = unwrapKey(p[Keys.MEDIA_KEY_LEGACY_ENC], p[Keys.MEDIA_KEY_LEGACY]) ?: "",
            // v1.23.46 (audit F-15): the pre-600k-iteration twins — stash of
            // the keys a phone derived BEFORE this build (120k PBKDF2), kept
            // so old enc2 blobs keep decoding after a re-sign-in derives the
            // stronger keys.
            mediaKeyPre600B64 = unwrapKey(p[Keys.MEDIA_KEY_PRE600_ENC], p[Keys.MEDIA_KEY_PRE600]) ?: "",
            mediaKeyLegacyPre600B64 = unwrapKey(p[Keys.MEDIA_KEY_LEGACY_PRE600_ENC], p[Keys.MEDIA_KEY_LEGACY_PRE600]) ?: "",
            accountEmail = p[Keys.ACCOUNT_EMAIL] ?: "",
            paired = p[Keys.PAIRED] ?: false,
            alarmSoundUri = p[Keys.ALARM_SOUND_URI] ?: "", // "" = system default
            alarmVolume = p[Keys.ALARM_VOLUME].takeIf { it in 0..100 } ?: 70,
            vibrationEnabled = p[Keys.VIBRATION_ENABLED] ?: true,
            onboardingDone = p[Keys.ONBOARDING_DONE] ?: false,
            // v1.22.3 (audit LOW): lastSignalAt removed — dead since it was
            // never written; the Home screen's "last signal" readout reads
            // the history store (HomeViewModel), not settings.
            callRecEnabled = p[Keys.CALL_REC_ENABLED] ?: false,
            callRecSource = p[Keys.CALL_REC_SOURCE] ?: "",
            cameraBlocked = p[Keys.CAMERA_BLOCKED] ?: false,
            phoneMuted = p[Keys.PHONE_MUTED] ?: false,
            phoneMutedSavedMusic = p[Keys.PHONE_MUTED_SAVED_MUSIC] ?: -1,
            phoneMutedSavedRing = p[Keys.PHONE_MUTED_SAVED_RING] ?: -1,
            phoneMutedSavedNotif = p[Keys.PHONE_MUTED_SAVED_NOTIF] ?: -1,
            blackoutArmed = p[Keys.BLACKOUT_ARMED] ?: false,
        )
    }

    suspend fun setDeviceId(id: String) = context.dataStore.edit { it[Keys.DEVICE_ID] = id }
    suspend fun setDeviceName(name: String) = context.dataStore.edit { it[Keys.DEVICE_NAME] = name }
    suspend fun setFcmToken(token: String) = context.dataStore.edit { it[Keys.FCM_TOKEN] = token }
    suspend fun setFcmRegistered(registered: Boolean) =
        context.dataStore.edit { it[Keys.FCM_REGISTERED] = registered }

    suspend fun setFcmError(error: String) =
        context.dataStore.edit { it[Keys.FCM_ERROR] = error }
    suspend fun setOwnerUid(uid: String?) = context.dataStore.edit {
        if (uid == null) it.remove(Keys.OWNER_UID) else it[Keys.OWNER_UID] = uid
    }

    // ------------------------------------------------------------------
    // v1.23.46 (audit F-15): Keystore-sealed persistence for the media
    // keys. The M-58 “unwrapped in DataStore” limitation is closed: every
    // value is sealed into a MARKER+IV+GCM envelope under the Android
    // Keystore alias below; the pre-upgrade plaintext string keys stay
    // READABLE for migration and are REMOVED by the next sealed write.
    // A lost/rotated Keystore key (envelope that will not open) reads as
    // “no key” — the account screen re-derives at the next sign-in,
    // the documented recovery path.
    // ------------------------------------------------------------------
    private val mediaKeyWrapAlias = "settings_media_key_wrap"

    /** Seal raw key bytes; null when the Keystore refused (caller falls
     *  back to the plaintext twin so a working key never gets LOST). */
    private fun sealKey(raw: ByteArray): ByteArray? =
        com.signal.receiver.audio.PendingAudioCrypto.sealBytes(raw, mediaKeyWrapAlias)

    /** Open a sealed envelope; falls back to base64-decoding the plaintext
     *  twin (pre-v1.23.46 files). Returns the BASE64 STRING form the
     *  AppSettings fields carry; null when neither path yields 32 bytes. */
    private fun unwrapKey(sealed: ByteArray?, plainB64: String?): String? =
        unwrapKeyBytes(sealed, plainB64)?.let {
            java.util.Base64.getEncoder().encodeToString(it)
        }

    /** The byte-level core of [unwrapKey]. */
    private fun unwrapKeyBytes(sealed: ByteArray?, plainB64: String?): ByteArray? {
        if (sealed != null) {
            when (val r = com.signal.receiver.audio.PendingAudioCrypto.openBytes(
                sealed, mediaKeyWrapAlias
            )) {
                is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted ->
                    return r.bytes.takeIf { it.size == 32 }
                com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted ->
                    Unit // a non-marked ENC slot is not a key we ever wrote —
                         // fall through to the plaintext twin below
                com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt ->
                    return null // rotated Keystore key — re-derive at sign-in
            }
        }
        if (plainB64.isNullOrBlank()) return null
        return runCatching {
            java.util.Base64.getDecoder().decode(plainB64)
        }.getOrNull()?.takeIf { it.size == 32 }
    }

    /** Decode a b64 key value into raw bytes (32) or null. */
    private fun b64ToKey(b64: String): ByteArray? =
        if (b64.isBlank()) null
        else runCatching { java.util.Base64.getDecoder().decode(b64) }
            .getOrNull()?.takeIf { it.size == 32 }

    // v1.18.0 (audit S4): the derived media key, persisted app-privately.
    // v1.23.46 (audit F-15): SEALED under the Keystore now (M-58 closed).
    // When sealing is impossible (Keystore refusal) the plaintext twin is
    // still written — a working key beats a lost one, and the refusal is
    // loud in logcat exactly like H-16's PII buffer policy.
    suspend fun setMediaKeyB64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) {
            it.remove(Keys.MEDIA_KEY)
            it.remove(Keys.MEDIA_KEY_ENC)
        } else {
            val raw = b64ToKey(b64)
            val sealed = raw?.let { sealKey(it) }
            if (sealed != null) {
                it[Keys.MEDIA_KEY_ENC] = sealed
                it.remove(Keys.MEDIA_KEY)
            } else {
                android.util.Log.w(
                    "SettingsStore",
                    "media key could NOT be Keystore-sealed — persisting the " +
                        "plaintext fallback this once (F-15)"
                )
                it[Keys.MEDIA_KEY] = b64
            }
        }
    }

    /**
     * v1.23.33 (audit L-90): persist the LEGACY constant-salt twin (decode
     * compat for enc2 blobs written before the account-bound salt).
     * v1.23.46 (audit F-15): sealed like the primary.
     */
    suspend fun setMediaKeyLegacyB64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) {
            it.remove(Keys.MEDIA_KEY_LEGACY)
            it.remove(Keys.MEDIA_KEY_LEGACY_ENC)
        } else {
            val raw = b64ToKey(b64)
            val sealed = raw?.let { sealKey(it) }
            if (sealed != null) {
                it[Keys.MEDIA_KEY_LEGACY_ENC] = sealed
                it.remove(Keys.MEDIA_KEY_LEGACY)
            } else {
                it[Keys.MEDIA_KEY_LEGACY] = b64
            }
        }
    }

    /** v1.23.46 (audit F-15): the PRE-600K stash — the keys this phone
     *  derived before the PBKDF2 bump, kept as decode twins. Sealed when
     *  possible; the plaintext string twins are the write fallback. */
    suspend fun setMediaKeyPre600B64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) {
            it.remove(Keys.MEDIA_KEY_PRE600)
            it.remove(Keys.MEDIA_KEY_PRE600_ENC)
        } else {
            val raw = b64ToKey(b64)
            val sealed = raw?.let { sealKey(it) }
            if (sealed != null) {
                it[Keys.MEDIA_KEY_PRE600_ENC] = sealed
                it.remove(Keys.MEDIA_KEY_PRE600)
            } else {
                it[Keys.MEDIA_KEY_PRE600] = b64
            }
        }
    }

    suspend fun setMediaKeyLegacyPre600B64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) {
            it.remove(Keys.MEDIA_KEY_LEGACY_PRE600)
            it.remove(Keys.MEDIA_KEY_LEGACY_PRE600_ENC)
        } else {
            val raw = b64ToKey(b64)
            val sealed = raw?.let { sealKey(it) }
            if (sealed != null) {
                it[Keys.MEDIA_KEY_LEGACY_PRE600_ENC] = sealed
                it.remove(Keys.MEDIA_KEY_LEGACY_PRE600)
            } else {
                it[Keys.MEDIA_KEY_LEGACY_PRE600] = b64
            }
        }
    }

    private var warnedPlaintextKey = false

    suspend fun setAccountEmail(email: String) = context.dataStore.edit {
        if (email.isBlank()) it.remove(Keys.ACCOUNT_EMAIL) else it[Keys.ACCOUNT_EMAIL] = email
    }
    suspend fun setAlarmSoundUri(uri: String) =
        context.dataStore.edit { it[Keys.ALARM_SOUND_URI] = uri }
    suspend fun setAlarmVolume(vol: Int) =
        context.dataStore.edit { it[Keys.ALARM_VOLUME] = vol.coerceIn(0, 100) }
    suspend fun setVibrationEnabled(enabled: Boolean) =
        context.dataStore.edit { it[Keys.VIBRATION_ENABLED] = enabled }
    // v1.23.46 (audit F-05): setFullscreenMessageEnabled / setDefaultBehavior
    // removed with their placebo UI.
    suspend fun setOnboardingDone(done: Boolean) =
        context.dataStore.edit { it[Keys.ONBOARDING_DONE] = done }

    // --- v1.23.1 ------------------------------------------------------------
    // The v1.22.33 one-shot permission-chain gate (perm_chain_armed) is
    // REMOVED: the chain now self-fires on every kid-home entry while a
    // critical permission is missing (see NativePermissionChain.kt). A
    // stale perm_chain_armed=false left in an upgraded phone's DataStore
    // is simply an unread orphan key — harmless.

    // --- v1.21.0 security hardening ------------------------------------------
    /** Kid flavor: set once the session was swapped for the paired custom
     *  token. Cleared with app data; a re-install re-pairs automatically. */
    suspend fun setPaired(paired: Boolean) =
        context.dataStore.edit { it[Keys.PAIRED] = paired }

    // --- v1.23.0 AUTOMATIC CALL RECORDER --------------------------------------

    suspend fun setCallRecEnabled(enabled: Boolean) =
        context.dataStore.edit { it[Keys.CALL_REC_ENABLED] = enabled }

    suspend fun setCallRecSource(source: String) =
        context.dataStore.edit {
            if (source.isBlank()) it.remove(Keys.CALL_REC_SOURCE)
            else it[Keys.CALL_REC_SOURCE] = source
        }

    // --- v1.23.19 SECURITY POWERS --------------------------------------------

    suspend fun setCameraBlocked(blocked: Boolean) =
        context.dataStore.edit { it[Keys.CAMERA_BLOCKED] = blocked }

    // --- v1.23.55 REMOTE MUTE --------------------------------------------------

    /** Kid flavor: the owner-commanded mute state (see PHONE_MUTED). */
    suspend fun setPhoneMuted(muted: Boolean) =
        context.dataStore.edit { it[Keys.PHONE_MUTED] = muted }

    /** Kid flavor: the pre-mute stream volumes, saved at the FIRST mute
     *  (a re-assert while already muted must not overwrite them). -1 =
     *  never saved; unmute then restores each stream to ~max/3. */
    suspend fun setPhoneMutedSavedVolumes(music: Int, ring: Int, notif: Int) =
        context.dataStore.edit {
            it[Keys.PHONE_MUTED_SAVED_MUSIC] = music
            it[Keys.PHONE_MUTED_SAVED_RING] = ring
            it[Keys.PHONE_MUTED_SAVED_NOTIF] = notif
        }

    // --- v1.23.63 BLACKOUT ------------------------------------------------------

    /** Kid flavor: the blackout armed flag (see BLACKOUT_ARMED). */
    suspend fun setBlackoutArmed(armed: Boolean) =
        context.dataStore.edit { it[Keys.BLACKOUT_ARMED] = armed }

    // ---------------------------------------------------------------------
    // v1.19.11 DEVICE LABELS + REBIND ACKS (owner phone only, local-only)
    // ---------------------------------------------------------------------

    /** Live map of deviceId -> owner-chosen display name (blank = none). */
    val deviceLabels: Flow<Map<String, String>> = context.dataStore.data.map { p ->
        p.asMap().entries
            .filter { it.key.name.startsWith(Keys.LABEL_PREFIX) }
            .associate { (k, v) ->
                k.name.removePrefix(Keys.LABEL_PREFIX) to (v as? String ?: "")
            }
            .filterValues { it.isNotBlank() }
    }

    /** Live map of deviceId -> epoch-ms of the rebind warning the owner
     *  already acknowledged ("It was me"). A warning shows only while
     *  doc.rebindAt differs from the acked value. */
    val rebindAcks: Flow<Map<String, Long>> = context.dataStore.data.map { p ->
        p.asMap().entries
            .filter { it.key.name.startsWith(Keys.REBIND_ACK_PREFIX) }
            .mapNotNull { (k, v) ->
                val id = k.name.removePrefix(Keys.REBIND_ACK_PREFIX)
                when (v) {
                    is Long -> id to v
                    is Int -> id to v.toLong()
                    is String -> v.toLongOrNull()?.let { id to it }
                    else -> null
                }
            }
            .toMap()
    }

    /** Set (or clear, when [name] is blank) this device's display name. */
    suspend fun setDeviceLabel(deviceId: String, name: String) = context.dataStore.edit { p ->
        val key = stringPreferencesKey(Keys.LABEL_PREFIX + deviceId)
        if (name.isBlank()) p.remove(key) else p[key] = name.trim().take(40)
    }

    /** Acknowledge the rebind warning for this device at [rebindAtMs]. */
    suspend fun ackRebind(deviceId: String, rebindAtMs: Long) = context.dataStore.edit { p ->
        val key = longPreferencesKey(Keys.REBIND_ACK_PREFIX + deviceId)
        p[key] = rebindAtMs
    }

    // v1.10.5: setBackendUrl + the backend_url key REMOVED — push backends
    // are fixed in Constants (PUSH_PRIMARY_URL + DEFAULT_BACKEND_URL) and
    // are not user-editable in any build. A legacy "backend_url" value
    // persisted by v1.10.4 or older is simply ignored (never read).
}

data class AppSettings(
    val deviceId: String,
    val deviceName: String,
    val fcmToken: String,
    val fcmRegistered: Boolean,
    val fcmError: String,
    val ownerUid: String?,
    val alarmSoundUri: String,
    val alarmVolume: Int,             // 0..100
    val vibrationEnabled: Boolean,
    // v1.23.46 (audit F-05): fullscreenMessageEnabled / defaultBehavior
    // removed — nothing ever consumed them (see the SettingsScreen note).
    val onboardingDone: Boolean,
    val mediaKeyB64: String = "",
    val mediaKeyLegacyB64: String = "",
    // v1.23.46 (audit F-15): the pre-600k-iteration decode twins (base64
    // of the raw key bytes) — see SettingsStore's F-15 block for the
    // sealed-at-rest story.
    val mediaKeyPre600B64: String = "",
    val mediaKeyLegacyPre600B64: String = "",
    val accountEmail: String = "",
    /** v1.21.0: true once this kid phone swapped its session for the
     *  paired custom token (role:"kid"). Survives restarts; cleared with
     *  app data — the phone then re-links and re-pairs itself. */
    val paired: Boolean = false,
    /** v1.23.0: automatic call recorder on/off (kid flavor; owner toggles
     *  it remotely). Defaults OFF — nothing records until the owner says
     *  so. */
    val callRecEnabled: Boolean = false,
    /** v1.23.0: the pinned working audio source for call recording (blank
     *  = not determined yet; the recorder walks the fallback chain). */
    val callRecSource: String = "",
    /** v1.23.19: cameras blocked system-wide via the device admin (kid
     *  flavor; owner toggles it remotely). Defaults FALSE. */
    val cameraBlocked: Boolean = false,
    /** v1.23.55: phone muted by owner command (kid flavor; music/ring/
     *  notification streams silenced, alarm untouched). Defaults FALSE. */
    val phoneMuted: Boolean = false,
    /** v1.23.55: the pre-mute stream volumes (-1 = never saved). */
    val phoneMutedSavedMusic: Int = -1,
    val phoneMutedSavedRing: Int = -1,
    val phoneMutedSavedNotif: Int = -1,
    /** v1.23.63: the blackout armed flag (kid flavor; see BLACKOUT_ARMED).
     *  Defaults FALSE — the phone stays fully usable until the owner (or
     *  a holder touch under a live control curtain) arms it. */
    val blackoutArmed: Boolean = false,
)
