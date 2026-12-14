package com.phantomvoice.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

private val Context.phantomDataStore by preferencesDataStore(name = "phantom_voice_settings")

class SettingsStore(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
    private val settingsKey = stringPreferencesKey("settings_json")

    val settingsFlow: Flow<PhantomSettings> = context.phantomDataStore.data.map { prefs ->
        val raw = prefs[settingsKey]
        if (raw.isNullOrBlank()) {
            PhantomSettings()
        } else {
            runCatching { json.decodeFromString<PhantomSettings>(raw) }
                .onFailure { Log.e(TAG, "Failed to decode persisted settings_json; using fallback in memory without wiping disk", it) }
                .getOrDefault(PhantomSettings())
                .let(::sanitize)
        }
    }

    suspend fun current(): PhantomSettings = settingsFlow.first()

    suspend fun update(transform: (PhantomSettings) -> PhantomSettings) {
        context.phantomDataStore.edit { prefs ->
            val raw = prefs[settingsKey]
            val prev = if (raw.isNullOrBlank()) {
                PhantomSettings()
            } else {
                val decoded = runCatching { json.decodeFromString<PhantomSettings>(raw) }
                    .onFailure { Log.e(TAG, "Refusing to overwrite unreadable settings_json to protect user keys/voices", it) }
                    .getOrNull()
                if (decoded == null) {
                    return@edit
                }
                decoded
            }
            val next = sanitize(transform(prev))
            prefs[settingsKey] = json.encodeToString(PhantomSettings.serializer(), next)
        }
    }

    private companion object {
        const val TAG = "PhantomVoice.Store"
    }

    private fun sanitize(settings: PhantomSettings): PhantomSettings = settings.copy(
        targetPackages = settings.targetPackages.filterNot { it in ProtectedPackages.forbidden }.toSet(),
        endpointSilenceMs = settings.endpointSilenceMs.coerceIn(300, 2000),
        vadRmsThreshold = settings.vadRmsThreshold.coerceIn(80, 2000),
        mcpServerPort = settings.mcpServerPort.coerceIn(1024, 65535),
    )
}
