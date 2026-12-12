package com.phantomvoice.app.data

import android.content.Context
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
    }
    private val settingsKey = stringPreferencesKey("settings_json")

    val settingsFlow: Flow<PhantomSettings> = context.phantomDataStore.data.map { prefs ->
        val raw = prefs[settingsKey]
        if (raw.isNullOrBlank()) {
            PhantomSettings()
        } else {
            runCatching { json.decodeFromString<PhantomSettings>(raw) }
                .getOrDefault(PhantomSettings())
                .let(::sanitize)
        }
    }

    suspend fun current(): PhantomSettings = settingsFlow.first()

    suspend fun update(transform: (PhantomSettings) -> PhantomSettings) {
        context.phantomDataStore.edit { prefs ->
            val prev = prefs[settingsKey]?.let {
                runCatching { json.decodeFromString<PhantomSettings>(it) }.getOrNull()
            } ?: PhantomSettings()
            val next = sanitize(transform(prev))
            prefs[settingsKey] = json.encodeToString(PhantomSettings.serializer(), next)
        }
    }

    private fun sanitize(settings: PhantomSettings): PhantomSettings = settings.copy(
        targetPackages = settings.targetPackages.filterNot { it in ProtectedPackages.forbidden }.toSet(),
        endpointSilenceMs = settings.endpointSilenceMs.coerceIn(300, 2000),
        vadRmsThreshold = settings.vadRmsThreshold.coerceIn(80, 2000),
        mcpServerPort = settings.mcpServerPort.coerceIn(1024, 65535),
    )
}
