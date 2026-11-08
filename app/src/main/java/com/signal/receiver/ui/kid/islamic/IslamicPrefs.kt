package com.signal.receiver.ui.kid.islamic

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Tiny persistence layer for the Islamic Life UI, kept in a SEPARATE
 * DataStore file ("kid_islamic") so it can never collide with the
 * monitoring app's real [com.signal.receiver.storage.SettingsStore].
 *
 * Stores:
 *  - per-day prayer checkmarks (ফজর/যোহর/আসর/মাগরিব/এশা) — key rotates
 *    by date, so yesterday's checks never leak into today's UI;
 *  - per-mode tasbih counters + a lifetime total.
 */
private val Context.kidIslamicDataStore by preferencesDataStore(name = "kid_islamic")

object IslamicPrefs {

    private fun checksKey(dateKey: String) = stringSetPreferencesKey("prayer_checks_$dateKey")
    private fun dhikrKey(modeId: String) = intPreferencesKey("dhikr_$modeId")
    private val dhikrTotalKey = intPreferencesKey("dhikr_total")

    fun todayKey(): String = java.time.LocalDate.now().toString()

    // ---- prayer checks ---------------------------------------------------

    fun prayerChecksFlow(context: Context, dateKey: String): Flow<Set<String>> =
        context.kidIslamicDataStore.data.map { it[checksKey(dateKey)] ?: emptySet() }

    /** v1.23.33 (audit L-40): one prayer_checks_* key per day used to pile
     *  up in the DataStore forever. Keep the newest [PRAYER_CHECK_KEEP_DAYS]
     *  days; older keys are pruned on every write (cheap: the whole prefs
     *  map is already in memory inside edit{}). */
    private const val PRAYER_CHECK_KEEP_DAYS = 30L

    private fun pruneOldCheckKeys(prefs: MutablePreferences) {
        // v1.23.33 (audit L-40, CI compile fix): the edit{} receiver is
        // MutablePreferences — asMap()/remove(key) are its own API.
        val cutoff = java.time.LocalDate.now().minusDays(PRAYER_CHECK_KEEP_DAYS).toString()
        prefs.asMap().keys.filterIsInstance<Preferences.Key<String>>()
            .filter { it.name.startsWith("prayer_checks_") && it.name.removePrefix("prayer_checks_") < cutoff }
            .forEach { prefs.remove(it) }
    }

    suspend fun togglePrayerCheck(context: Context, dateKey: String, prayerName: String) {
        // v1.23.33 (audit L-40): edit failures are no longer silent — a
        // lost checkmark was indistinguishable from an untouched one.
        runCatching {
            context.kidIslamicDataStore.edit { prefs ->
                val cur = prefs[checksKey(dateKey)] ?: emptySet()
                prefs[checksKey(dateKey)] =
                    if (prayerName in cur) cur - prayerName else cur + prayerName
                pruneOldCheckKeys(prefs)
            }
        }.onFailure {
            android.util.Log.w("IslamicPrefs", "prayer check write failed: ${it.message}")
        }
    }

    // ---- tasbih ----------------------------------------------------------

    fun dhikrCountFlow(context: Context, modeId: String): Flow<Int> =
        context.kidIslamicDataStore.data.map { it[dhikrKey(modeId)] ?: 0 }

    fun dhikrTotalFlow(context: Context): Flow<Int> =
        context.kidIslamicDataStore.data.map { it[dhikrTotalKey] ?: 0 }

    suspend fun incrementDhikr(context: Context, modeId: String) {
        runCatching {
            context.kidIslamicDataStore.edit { prefs ->
                prefs[dhikrKey(modeId)] = (prefs[dhikrKey(modeId)] ?: 0) + 1
                prefs[dhikrTotalKey] = (prefs[dhikrTotalKey] ?: 0) + 1
            }
        }
    }

    suspend fun resetDhikr(context: Context, modeId: String) {
        runCatching {
            context.kidIslamicDataStore.edit { prefs ->
                prefs[dhikrKey(modeId)] = 0
            }
        }
    }
}
