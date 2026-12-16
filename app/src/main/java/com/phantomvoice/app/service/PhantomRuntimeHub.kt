package com.phantomvoice.app.service

import com.phantomvoice.app.bridge.BridgeTelemetry
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.PipelineMetrics
import com.phantomvoice.app.translation.TranslationEngineType
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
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
    val recordTranslateEnabled: Boolean = false,
    val recordTargetLang: String = "en",
    val remoteSourceLang: String = "auto",
    val remoteTargetLang: String = "zh",
    val remoteListenEnabled: Boolean = false,
    val remoteVoiceDubbingEnabled: Boolean = false,
    val remoteSubtitleOverlayEnabled: Boolean = true,
    val subtitleOverlayTouchLocked: Boolean = true,
    val overlayEdgeGravityEnabled: Boolean = true,
    val overlayTapSoundEnabled: Boolean = false,
    val remoteListeningActive: Boolean = false,
    val remoteSourceSubtitle: String = "",
    val remoteTranslatedSubtitle: String = "",
    val remoteLastError: String = "",
    val remoteSubtitleEventSeq: Long = 0L,
    val statusMessage: String = "未启动",
    val teardownPending: Boolean = false,
    val headsetConnected: Boolean = false,
    val bridgeBackendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU,
    val telemetry: BridgeTelemetry = BridgeTelemetry(),
    val metrics: PipelineMetrics = PipelineMetrics(),
) {
    /**
     * 将 [PhantomSettings] 中驱动运行态 UI/悬浮球/通知栏的全部字段原子投影至快照，
     * 避免在服务层多处重复维护 19 字段手工拷贝样板。
     */
    fun withSettings(
        settings: PhantomSettings,
        includeBridgeBackend: Boolean = false,
    ): RuntimeSnapshot = copy(
        sceneMode = settings.sceneMode,
        mode = settings.voiceMode,
        speakerId = settings.speakerId,
        customVoices = settings.customVoices,
        translationEngine = settings.translationEngine,
        liveInterpret2PreserveTimbre = !settings.liveInterpret2.denoise,
        translationSourceLang = settings.translationSourceLang,
        translationTargetLang = settings.translationTargetLang,
        recordTranslateEnabled = settings.recordTranslateEnabled,
        recordTargetLang = settings.recordTargetLang,
        remoteSourceLang = settings.remoteSourceLang,
        remoteTargetLang = settings.remoteTargetLang,
        remoteListenEnabled = settings.remoteListenEnabled,
        remoteVoiceDubbingEnabled = settings.remoteVoiceDubbingEnabled,
        remoteSubtitleOverlayEnabled = settings.remoteSubtitleOverlayEnabled,
        subtitleOverlayTouchLocked = settings.subtitleOverlayTouchLocked,
        overlayEdgeGravityEnabled = settings.overlayEdgeGravityEnabled,
        overlayTapSoundEnabled = settings.overlayTapSoundEnabled,
        bridgeBackendMode = if (includeBridgeBackend) settings.bridgeBackendMode else bridgeBackendMode,
    )
}

object PhantomRuntimeHub {
    private val _snapshot = MutableStateFlow(RuntimeSnapshot())
    val snapshot: StateFlow<RuntimeSnapshot> = _snapshot.asStateFlow()

    private val _appInForeground = MutableStateFlow(false)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    internal data class SynthesizeAck(
        val accepted: Boolean,
        val reqSeq: Long = 0L,
    )

    /** M06：按 requestToken 独立分槽的同进程受理回执表，携带精确分配的 reqSeq 杜绝异步投影竞态。 */
    private val synthesizeWaiters = ConcurrentHashMap<String, CompletableDeferred<SynthesizeAck>>()

    fun setAppInForeground(foreground: Boolean) {
        _appInForeground.value = foreground
    }

    internal fun registerSynthesizeWaiter(token: String): CompletableDeferred<SynthesizeAck> {
        val d = CompletableDeferred<SynthesizeAck>()
        if (token.isNotBlank()) {
            // 若服务端回执已抢先到达，直接复用并移出该一次性已完成条目，避免被新建未完成 Deferred 覆盖
            val early = synthesizeWaiters.remove(token)
            if (early != null && early.isCompleted) {
                return early
            }
            if (synthesizeWaiters.size >= 32) {
                synthesizeWaiters.entries.removeIf { it.value.isCompleted }
            }
            val raced = synthesizeWaiters.putIfAbsent(token, d)
            if (raced != null && raced.isCompleted) {
                synthesizeWaiters.remove(token, raced)
                return raced
            }
            synthesizeWaiters[token] = d
        }
        return d
    }

    internal fun clearSynthesizeWaiter(token: String) {
        if (token.isNotBlank()) {
            synthesizeWaiters.remove(token)
        }
    }

    internal fun reportSynthesizeTokenResult(token: String, accepted: Boolean, reqSeq: Long = 0L) {
        if (token.isBlank()) return
        val ack = SynthesizeAck(accepted = accepted, reqSeq = if (accepted) reqSeq else 0L)
        val existing = synthesizeWaiters.remove(token)
        if (existing != null) {
            existing.complete(ack)
        } else {
            // 若派单方未预先登记或回执先到，仍保留一次性已完成条目供短时提取（上限防堆积）
            if (synthesizeWaiters.size >= 32) {
                synthesizeWaiters.entries.removeIf { it.value.isCompleted }
            }
            synthesizeWaiters[token] = CompletableDeferred(ack)
        }
    }

    internal fun update(transform: (RuntimeSnapshot) -> RuntimeSnapshot) {
        _snapshot.update(transform)
    }
}
