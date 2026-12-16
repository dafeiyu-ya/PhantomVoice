package com.phantomvoice.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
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
    /** Protobuf 文件损坏后经 resetCorruptedSettings 重建时递增，驱动已终止的长驻 collector 自动无缝重订阅。 */
    private val flowEpoch = MutableStateFlow(0L)

    /** C03：本地持久化配置 JSON 不可读时为 true（保留原字节不覆写，由用户在设置页显式确认后再恢复）。 */
    val decodeCorrupted: StateFlow<Boolean> = _decodeCorrupted.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val settingsFlow: Flow<PhantomSettings> = flowEpoch.flatMapLatest {
        context.phantomDataStore.data
            .catch { err ->
                if (err is IOException) {
                    // DataStore 底层 Protobuf 文件损坏（CorruptionException 继承自 IOException）或读盘异常时，
                    // 标记损坏态并在内存中回退默认配置，避免整进程崩溃导致用户无法进入设置页执行重置
                    Log.e(TAG, "Failed to read DataStore file; marking corrupted without crashing", err)
                    _decodeCorrupted.value = true
                    emit(emptyPreferences())
                } else {
                    throw err
                }
            }
            .map { prefs ->
                val raw = prefs[settingsKey]
                if (raw.isNullOrBlank()) {
                    if (!prefs.asMap().isEmpty() || !_decodeCorrupted.value) {
                        _decodeCorrupted.value = false
                    }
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
    }

    suspend fun current(): PhantomSettings = settingsFlow.first()

    /**
     * 更新并持久化配置。
     * @return 是否成功写入（若磁盘原始 JSON 或 Protobuf 文件损坏不可读则保护原数据不覆写并返回 false）。
     */
    suspend fun update(transform: (PhantomSettings) -> PhantomSettings): Boolean {
        var committed = false
        try {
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
        } catch (err: CorruptionException) {
            Log.e(TAG, "DataStore protobuf corrupted on update; refusing overwrite until user resets", err)
            _decodeCorrupted.value = true
            return false
        } catch (err: IOException) {
            Log.e(TAG, "DataStore IO error on update", err)
            return false
        }
        return committed
    }

    /** C03：仅在用户显式确认后调用，将损坏不可读的配置（含 Protobuf 文件级损坏）重置为默认干净配置。 */
    suspend fun resetCorruptedSettings() {
        val cleanJson = json.encodeToString(PhantomSettings.serializer(), sanitize(PhantomSettings()))
        try {
            context.phantomDataStore.edit { prefs ->
                prefs[settingsKey] = cleanJson
            }
        } catch (err: CorruptionException) {
            Log.w(TAG, "Deleting corrupted DataStore pb file before recreating clean settings", err)
            val pbFile = File(context.applicationContext.filesDir, "datastore/phantom_voice_settings.preferences_pb")
            runCatching { pbFile.delete() }
            context.phantomDataStore.edit { prefs ->
                prefs[settingsKey] = cleanJson
            }
        }
        _decodeCorrupted.value = false
        flowEpoch.value += 1L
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
