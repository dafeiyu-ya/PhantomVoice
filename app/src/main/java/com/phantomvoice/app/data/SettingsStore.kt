package com.phantomvoice.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val _decodeCorrupted = MutableStateFlow(false)

    /** C03：本地持久化配置 JSON 不可读时为 true（保留原字节不覆写，由用户在设置页显式确认后再恢复）。 */
    val decodeCorrupted: StateFlow<Boolean> = _decodeCorrupted.asStateFlow()

    val settingsFlow: Flow<PhantomSettings> = context.phantomDataStore.data.map { prefs ->
        val raw = prefs[settingsKey]
        if (raw.isNullOrBlank()) {
            _decodeCorrupted.value = false
            PhantomSettings()
        } else {
            val decoded = runCatching { json.decodeFromString<PhantomSettings>(raw) }
                .onFailure { Log.e(TAG, "Failed to decode persisted settings_json; using fallback in memory without wiping disk", it) }
                .getOrNull()
            if (decoded == null) {
                _decodeCorrupted.value = true
                PhantomSettings()
            } else {
                _decodeCorrupted.value = false
                sanitize(decoded)
            }
        }
    }

    suspend fun current(): PhantomSettings = settingsFlow.first()

    /**
     * 更新并持久化配置。
     * @return 是否成功写入（若磁盘原始 JSON 损坏不可读则保护原数据不覆写并返回 false）。
     */
    suspend fun update(transform: (PhantomSettings) -> PhantomSettings): Boolean {
        var committed = false
        context.phantomDataStore.edit { prefs ->
            val raw = prefs[settingsKey]
            val prev = if (raw.isNullOrBlank()) {
                PhantomSettings()
            } else {
                val decoded = runCatching { json.decodeFromString<PhantomSettings>(raw) }
                    .onFailure { Log.e(TAG, "Refusing to overwrite unreadable settings_json to protect user keys/voices", it) }
                    .getOrNull()
                if (decoded == null) {
                    _decodeCorrupted.value = true
                    return@edit
                }
                decoded
            }
            val next = sanitize(transform(prev))
            prefs[settingsKey] = json.encodeToString(PhantomSettings.serializer(), next)
            committed = true
            _decodeCorrupted.value = false
        }
        return committed
    }

    /** C03：仅在用户显式确认后调用，将损坏不可读的配置重置为默认干净配置。 */
    suspend fun resetCorruptedSettings() {
        context.phantomDataStore.edit { prefs ->
            val clean = sanitize(PhantomSettings())
            prefs[settingsKey] = json.encodeToString(PhantomSettings.serializer(), clean)
        }
        _decodeCorrupted.value = false
    }

    internal companion object {
        const val TAG = "PhantomVoice.Store"

        internal fun sanitize(settings: PhantomSettings): PhantomSettings = settings.copy(
            targetPackages = settings.targetPackages.filterNot { it in ProtectedPackages.forbidden }.toSet(),
            voiceMode = if (settings.sceneMode == SceneMode.RECORD_SEND && settings.voiceMode == VoiceMode.PASSTHROUGH) {
                VoiceMode.AI_CHANGE
            } else {
                settings.voiceMode
            },
            endpointSilenceMs = settings.endpointSilenceMs.coerceIn(300, 2000),
            vadRmsThreshold = settings.vadRmsThreshold.coerceIn(80, 2000),
            mcpServerPort = settings.mcpServerPort.coerceIn(1024, 65535),
            recordTargetLang = settings.recordTargetLang.trim().takeIf { code ->
                com.phantomvoice.app.translation.TranslationLanguages.targetOptions.any { it.code == code }
            } ?: "en",
        )
    }
}
