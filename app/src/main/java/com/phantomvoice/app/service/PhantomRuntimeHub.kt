package com.phantomvoice.app.service

import com.phantomvoice.app.bridge.BridgeTelemetry
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.PipelineMetrics
import com.phantomvoice.app.translation.TranslationEngineType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class EngineRunState {
    STOPPED,
    STARTING,
    RUNNING,
    YIELDED_FOR_CELLULAR_CALL,
    ERROR,
}

data class RuntimeSnapshot(
    val runState: EngineRunState = EngineRunState.STOPPED,
    val sceneMode: SceneMode = SceneMode.REALTIME_CHAT,
    val mode: VoiceMode = VoiceMode.AI_CHANGE,
    val activeTargetCount: Int = 0,
    val speakerId: String = "",
    val customVoices: List<CustomVoicePreset> = emptyList(),
    val translationEngine: TranslationEngineType = TranslationEngineType.ARK_SEED_TRANSLATION,
    val liveInterpret2PreserveTimbre: Boolean = true,
    val translationSourceLang: String = "zh",
    val translationTargetLang: String = "en",
    val remoteSourceLang: String = "auto",
    val remoteTargetLang: String = "zh",
    val remoteListenEnabled: Boolean = false,
    val remoteSubtitleOverlayEnabled: Boolean = true,
    val remoteSpeakTranslation: Boolean = false,
    val translateSelfTestEnabled: Boolean = false,
    val selfTestUserSpeaking: Boolean = false,
    val subtitleOverlayTouchLocked: Boolean = true,
    val overlayEdgeGravityEnabled: Boolean = true,
    val remoteListeningActive: Boolean = false,
    val remoteSourceSubtitle: String = "",
    val remoteTranslatedSubtitle: String = "",
    val remoteLastError: String = "",
    val remoteSubtitleEventSeq: Long = 0L,
    val statusMessage: String = "未启动",
    val aecActive: Boolean = false,
    val headsetConnected: Boolean = false,
    val bridgeBackendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU,
    val telemetry: BridgeTelemetry = BridgeTelemetry(),
    val metrics: PipelineMetrics = PipelineMetrics(),
)

object PhantomRuntimeHub {
    private val _snapshot = MutableStateFlow(RuntimeSnapshot())
    val snapshot: StateFlow<RuntimeSnapshot> = _snapshot.asStateFlow()

    private val _appInForeground = MutableStateFlow(false)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    fun setAppInForeground(foreground: Boolean) {
        _appInForeground.value = foreground
    }

    internal fun update(transform: (RuntimeSnapshot) -> RuntimeSnapshot) {
        _snapshot.update(transform)
    }
}
