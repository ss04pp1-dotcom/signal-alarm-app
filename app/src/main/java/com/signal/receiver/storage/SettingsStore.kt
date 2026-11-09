package com.signal.receiver.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.signal.receiver.model.SignalType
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
        val FULLSCREEN_MESSAGE_ENABLED = booleanPreferencesKey("fullscreen_message_enabled")
        val DEFAULT_BEHAVIOR = stringPreferencesKey("default_behavior")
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
            mediaKeyB64 = p[Keys.MEDIA_KEY] ?: "",
            mediaKeyLegacyB64 = p[Keys.MEDIA_KEY_LEGACY] ?: "",
            accountEmail = p[Keys.ACCOUNT_EMAIL] ?: "",
            paired = p[Keys.PAIRED] ?: false,
            alarmSoundUri = p[Keys.ALARM_SOUND_URI] ?: "", // "" = system default
            alarmVolume = p[Keys.ALARM_VOLUME].takeIf { it in 0..100 } ?: 70,
            vibrationEnabled = p[Keys.VIBRATION_ENABLED] ?: true,
            fullscreenMessageEnabled = p[Keys.FULLSCREEN_MESSAGE_ENABLED] ?: true,
            defaultBehavior = SignalType.fromWire(p[Keys.DEFAULT_BEHAVIOR]) ?: SignalType.both,
            onboardingDone = p[Keys.ONBOARDING_DONE] ?: false,
            // v1.22.3 (audit LOW): lastSignalAt removed — dead since it was
            // never written; the Home screen's "last signal" readout reads
            // the history store (HomeViewModel), not settings.
            callRecEnabled = p[Keys.CALL_REC_ENABLED] ?: false,
            callRecSource = p[Keys.CALL_REC_SOURCE] ?: "",
            cameraBlocked = p[Keys.CAMERA_BLOCKED] ?: false,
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

    // v1.18.0 (audit S4): the derived media key, persisted app-privately.
    suspend fun setMediaKeyB64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) it.remove(Keys.MEDIA_KEY) else {
            it[Keys.MEDIA_KEY] = b64
            // v1.23.33 (audit M-58): one loud WARN per process — this key
            // is stored UNWRAPPED in the private DataStore (the Keystore
            // wrap covers only the v1.21.0 per-device key cache, not this
            // legacy enc2 key). Known at-rest limitation; wrapping it too
            // is the planned follow-up migration. Nobody used to know the
            // encryption was in a downgraded state.
            if (!warnedPlaintextKey) {
                warnedPlaintextKey = true
                android.util.Log.w(
                    "SettingsStore",
                    "media_key_b64 stored UNWRAPPED in the private DataStore " +
                        "(enc2 at-rest limitation — audit M-58)"
                )
            }
        }
    }

    /**
     * v1.23.33 (audit L-90): persist the LEGACY constant-salt twin (decode
     * compat for enc2 blobs written before the account-bound salt). Same
     * unwrapped-at-rest caveat as [setMediaKeyB64] — see the M-58 warn.
     */
    suspend fun setMediaKeyLegacyB64(b64: String) = context.dataStore.edit {
        if (b64.isBlank()) it.remove(Keys.MEDIA_KEY_LEGACY) else {
            it[Keys.MEDIA_KEY_LEGACY] = b64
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
    suspend fun setFullscreenMessageEnabled(enabled: Boolean) =
        context.dataStore.edit { it[Keys.FULLSCREEN_MESSAGE_ENABLED] = enabled }
    suspend fun setDefaultBehavior(type: SignalType) =
        context.dataStore.edit { it[Keys.DEFAULT_BEHAVIOR] = type.wire }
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
    val fullscreenMessageEnabled: Boolean,
    val defaultBehavior: SignalType,
    val onboardingDone: Boolean,
    val mediaKeyB64: String = "",
    val mediaKeyLegacyB64: String = "",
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
)
