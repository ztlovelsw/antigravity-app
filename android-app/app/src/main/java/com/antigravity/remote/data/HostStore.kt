package com.antigravity.remote.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.antigravity.remote.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "antigravity_remote_prefs")

data class StoredPrefs(
    val hosts: List<HostProfile> = emptyList(),
    val activeHostId: String? = null,
    val clientId: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    val collapseToolCallsByDefault: Boolean = true,
    val dynamicIslandEnabled: Boolean = true,
    val keepConnectedInBackground: Boolean = false,
    val tailscaleProviderMode: TailscaleProviderMode = TailscaleProviderMode.EXTERNAL_APP,
    val embeddedTailscaleControlUrl: String = "",
    val embeddedTailscaleHostname: String = "",
) {
    val activeHost: HostProfile? get() = hosts.firstOrNull { it.id == activeHostId } ?: hosts.firstOrNull()
}

class HostStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val HOSTS = stringPreferencesKey("hosts_json")
        val ACTIVE_HOST_ID = stringPreferencesKey("active_host_id")
        val CLIENT_ID = stringPreferencesKey("client_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val COLLAPSE_TOOL_CALLS = booleanPreferencesKey("collapse_tool_calls_by_default")
        val DYNAMIC_ISLAND_ENABLED = booleanPreferencesKey("dynamic_island_enabled")
        val KEEP_CONNECTED_IN_BACKGROUND = booleanPreferencesKey("keep_connected_in_background")
        val TAILSCALE_PROVIDER_MODE = stringPreferencesKey("tailscale_provider_mode")
        val EMBEDDED_TS_CONTROL_URL = stringPreferencesKey("embedded_ts_control_url")
        val EMBEDDED_TS_HOSTNAME = stringPreferencesKey("embedded_ts_hostname")
    }

    private fun decodeHosts(raw: String?): List<HostProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<HostProfile>>(raw).map { host ->
                host.copy(token = TokenVault.decrypt(host.token))
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeHosts(hosts: List<HostProfile>): String {
        val secured = hosts.map { host ->
            host.copy(token = TokenVault.encrypt(host.token))
        }
        return json.encodeToString(secured)
    }

    val prefsFlow: Flow<StoredPrefs> = context.dataStore.data.map { prefs ->
        val hosts = decodeHosts(prefs[Keys.HOSTS])
        val theme = prefs[Keys.THEME_MODE]?.let {
            runCatching { ThemeMode.valueOf(it) }.getOrDefault(ThemeMode.SYSTEM)
        } ?: ThemeMode.SYSTEM
        val tsProvider = prefs[Keys.TAILSCALE_PROVIDER_MODE]?.let {
            runCatching { TailscaleProviderMode.valueOf(it) }.getOrDefault(TailscaleProviderMode.EXTERNAL_APP)
        } ?: TailscaleProviderMode.EXTERNAL_APP
        StoredPrefs(
            hosts = hosts,
            activeHostId = prefs[Keys.ACTIVE_HOST_ID],
            clientId = prefs[Keys.CLIENT_ID].orEmpty(),
            themeMode = theme,
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            collapseToolCallsByDefault = prefs[Keys.COLLAPSE_TOOL_CALLS] ?: true,
            dynamicIslandEnabled = prefs[Keys.DYNAMIC_ISLAND_ENABLED] ?: true,
            keepConnectedInBackground = prefs[Keys.KEEP_CONNECTED_IN_BACKGROUND] ?: false,
            tailscaleProviderMode = tsProvider,
            embeddedTailscaleControlUrl = prefs[Keys.EMBEDDED_TS_CONTROL_URL].orEmpty(),
            embeddedTailscaleHostname = prefs[Keys.EMBEDDED_TS_HOSTNAME].orEmpty(),
        )
    }

    suspend fun ensureClientId(): String {
        val existing = context.dataStore.data.first()[Keys.CLIENT_ID]?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing
        val generated = "and-${UUID.randomUUID().toString().replace("-", "")}"
        var persisted = generated
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CLIENT_ID]?.trim().orEmpty()
            if (current.isNotEmpty()) {
                persisted = current
            } else {
                prefs[Keys.CLIENT_ID] = generated
            }
        }
        return persisted
    }

    /**
     * Migrates any legacy plaintext tokens in DataStore to Keystore-encrypted form in-place.
     */
    suspend fun migratePlaintextTokensIfNeeded() {
        context.dataStore.edit { prefs ->
            val raw = prefs[Keys.HOSTS] ?: return@edit
            val stored = runCatching { json.decodeFromString<List<HostProfile>>(raw) }.getOrNull() ?: return@edit
            val hasPlaintext = stored.any { it.token.isNotBlank() && !TokenVault.isEncrypted(it.token) }
            if (hasPlaintext) {
                val decrypted = stored.map { it.copy(token = TokenVault.decrypt(it.token)) }
                prefs[Keys.HOSTS] = encodeHosts(decrypted)
            }
        }
    }

    suspend fun saveHost(profile: HostProfile, setActive: Boolean = true) {
        context.dataStore.edit { prefs ->
            val current = decodeHosts(prefs[Keys.HOSTS])
            val updated = current.filterNot { existing ->
                existing.id == profile.id ||
                    (!profile.machineId.isNullOrBlank() && existing.machineId == profile.machineId) ||
                    (profile.token.isNotBlank() && existing.token == profile.token) ||
                    (profile.host.isNotBlank() && existing.host == profile.host && existing.port == profile.port && existing.useHttps == profile.useHttps) ||
                    (!profile.normalizedTunnelUrl.isNullOrBlank() && existing.normalizedTunnelUrl.equals(profile.normalizedTunnelUrl, ignoreCase = true))
            } + profile
            prefs[Keys.HOSTS] = encodeHosts(updated)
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
            val current = decodeHosts(prefs[Keys.HOSTS])
            val next = current.filterNot { it.id == hostId }
            prefs[Keys.HOSTS] = encodeHosts(next)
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

    suspend fun setTailscaleProviderMode(mode: TailscaleProviderMode) {
        context.dataStore.edit { prefs -> prefs[Keys.TAILSCALE_PROVIDER_MODE] = mode.name }
    }

    suspend fun setEmbeddedTailscaleConfig(controlUrl: String, hostname: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.EMBEDDED_TS_CONTROL_URL] = controlUrl.trim()
            prefs[Keys.EMBEDDED_TS_HOSTNAME] = hostname.trim()
        }
    }
}
