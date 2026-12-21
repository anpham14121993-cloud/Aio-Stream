package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local Continue Watching preferences (days cap & dismissed Next Up entries).
 * Reuses the existing `"trakt_settings"` DataStore name so upgraded installs
 * keep their previously saved values without migration.
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class ContinueWatchingSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        const val FEATURE = "trakt_settings"
        const val CONTINUE_WATCHING_DAYS_CAP_ALL = 0
        const val DEFAULT_CONTINUE_WATCHING_DAYS_CAP = 60
        const val MIN_CONTINUE_WATCHING_DAYS_CAP = 7
        const val MAX_CONTINUE_WATCHING_DAYS_CAP = 365
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private val continueWatchingDaysCapKey = intPreferencesKey("continue_watching_days_cap")
    private val dismissedNextUpKeysKey = stringSetPreferencesKey("dismissed_next_up_keys")

    val continueWatchingDaysCap: Flow<Int> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            normalizeContinueWatchingDaysCap(
                prefs[continueWatchingDaysCapKey] ?: DEFAULT_CONTINUE_WATCHING_DAYS_CAP
            )
        }
    }

    val dismissedNextUpKeys: Flow<Set<String>> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            val raw = prefs[dismissedNextUpKeysKey] ?: emptySet()
            raw.mapTo(mutableSetOf()) { it.substringBefore("|") }
        }
    }

    suspend fun setContinueWatchingDaysCap(days: Int) {
        store().edit { prefs ->
            prefs[continueWatchingDaysCapKey] = normalizeContinueWatchingDaysCap(days)
        }
    }

    suspend fun addDismissedNextUpKey(key: String) {
        if (key.isBlank()) return
        val contentIdOnly = key.trim().substringBefore("|")
        store().edit { prefs ->
            val current = prefs[dismissedNextUpKeysKey] ?: emptySet()
            prefs[dismissedNextUpKeysKey] = current + contentIdOnly
        }
    }

    suspend fun removeDismissedNextUpKeysForContent(
        contentId: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        if (contentId.isBlank()) return
        val trimmed = contentId.trim()
        val prefix = "$trimmed|"
        store(profileId).edit { prefs ->
            val current = prefs[dismissedNextUpKeysKey] ?: emptySet()
            val filtered = current.filterNot { it == trimmed || it.startsWith(prefix) }
            if (filtered.size != current.size) {
                prefs[dismissedNextUpKeysKey] = filtered.toSet()
            }
        }
    }

    fun normalizeContinueWatchingDaysCap(days: Int): Int =
        if (days == CONTINUE_WATCHING_DAYS_CAP_ALL) {
            CONTINUE_WATCHING_DAYS_CAP_ALL
        } else {
            days.coerceIn(MIN_CONTINUE_WATCHING_DAYS_CAP, MAX_CONTINUE_WATCHING_DAYS_CAP)
        }
}
