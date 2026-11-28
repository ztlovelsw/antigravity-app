package com.antigravity.remote.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.antigravity.remote.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "antigravity_remote_prefs")

data class StoredPrefs(
    val hosts: List<HostProfile> = emptyList(),
    val activeHostId: String? = null,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    val collapseToolCallsByDefault: Boolean = true,
    val dynamicIslandEnabled: Boolean = true,
    val keepConnectedInBackground: Boolean = false,
) {
    val activeHost: HostProfile? get() = hosts.firstOrNull { it.id == activeHostId } ?: hosts.firstOrNull()
}

class HostStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val HOSTS = stringPreferencesKey("hosts_json")
        val ACTIVE_HOST_ID = stringPreferencesKey("active_host_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val COLLAPSE_TOOL_CALLS = booleanPreferencesKey("collapse_tool_calls_by_default")
        val DYNAMIC_ISLAND_ENABLED = booleanPreferencesKey("dynamic_island_enabled")
        val KEEP_CONNECTED_IN_BACKGROUND = booleanPreferencesKey("keep_connected_in_background")
    }

    val prefsFlow: Flow<StoredPrefs> = context.dataStore.data.map { prefs ->
        val hosts = prefs[Keys.HOSTS]?.let { raw ->
            runCatching { json.decodeFromString<List<HostProfile>>(raw) }.getOrDefault(emptyList())
        } ?: emptyList()
        val theme = prefs[Keys.THEME_MODE]?.let {
            runCatching { ThemeMode.valueOf(it) }.getOrDefault(ThemeMode.SYSTEM)
        } ?: ThemeMode.SYSTEM
        StoredPrefs(
            hosts = hosts,
            activeHostId = prefs[Keys.ACTIVE_HOST_ID],
            themeMode = theme,
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            collapseToolCallsByDefault = prefs[Keys.COLLAPSE_TOOL_CALLS] ?: true,
            dynamicIslandEnabled = prefs[Keys.DYNAMIC_ISLAND_ENABLED] ?: true,
            keepConnectedInBackground = prefs[Keys.KEEP_CONNECTED_IN_BACKGROUND] ?: false,
        )
    }

    suspend fun saveHost(profile: HostProfile, setActive: Boolean = true) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.HOSTS]?.let {
                runCatching { json.decodeFromString<List<HostProfile>>(it) }.getOrDefault(emptyList())
            } ?: emptyList()
            val updated = current.filterNot { existing ->
                existing.id == profile.id ||
                    (profile.token.isNotBlank() && existing.token == profile.token) ||
                    (profile.host.isNotBlank() && existing.host == profile.host && existing.port == profile.port && existing.useHttps == profile.useHttps) ||
                    (!profile.normalizedTunnelUrl.isNullOrBlank() && existing.normalizedTunnelUrl.equals(profile.normalizedTunnelUrl, ignoreCase = true))
            } + profile
            prefs[Keys.HOSTS] = json.encodeToString(updated)
            if (setActive) {
                prefs[Keys.ACTIVE_HOST_ID] = profile.id
            }
        }
    }

    suspend fun setActiveHost(hostId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ACTIVE_HOST_ID] = hostId
        }
    }

    suspend fun removeHost(hostId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.HOSTS]?.let {
                runCatching { json.decodeFromString<List<HostProfile>>(it) }.getOrDefault(emptyList())
            } ?: emptyList()
            val next = current.filterNot { it.id == hostId }
            prefs[Keys.HOSTS] = json.encodeToString(next)
            if (prefs[Keys.ACTIVE_HOST_ID] == hostId) {
                val first = next.firstOrNull()?.id
                if (first != null) prefs[Keys.ACTIVE_HOST_ID] = first else prefs.remove(Keys.ACTIVE_HOST_ID)
            }
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { prefs -> prefs[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[Keys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun setCollapseToolCallsByDefault(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[Keys.COLLAPSE_TOOL_CALLS] = enabled }
    }

    suspend fun setDynamicIslandEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[Keys.DYNAMIC_ISLAND_ENABLED] = enabled }
    }

    suspend fun setKeepConnectedInBackground(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[Keys.KEEP_CONNECTED_IN_BACKGROUND] = enabled }
    }
}
