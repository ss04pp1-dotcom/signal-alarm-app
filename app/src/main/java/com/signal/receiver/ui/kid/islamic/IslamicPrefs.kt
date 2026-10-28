package com.signal.receiver.ui.kid.islamic

import android.content.Context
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

    suspend fun togglePrayerCheck(context: Context, dateKey: String, prayerName: String) {
        runCatching {
            context.kidIslamicDataStore.edit { prefs ->
                val cur = prefs[checksKey(dateKey)] ?: emptySet()
                prefs[checksKey(dateKey)] =
                    if (prayerName in cur) cur - prayerName else cur + prayerName
            }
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
