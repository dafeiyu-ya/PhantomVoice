package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.data.isLiveStreaming
import com.phantomvoice.app.doubao.AsrEndReason
import com.phantomvoice.app.doubao.ClauseSplitMode
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.doubao.DoubaoTtsConnectionPool
import com.phantomvoice.app.translation.RealtimeSpeechTranslationEngine
import com.phantomvoice.app.translation.TextTranslationEngine
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.TranslationResult
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** 录音发送模式（微信/QQ 语音条）的片段准备与灌入状态机。 */
enum class StagedClipState {
    /** 待命（未录制或已清空） */
    IDLE,
    /** 正在录用户原声并实时识别 */
    RECORDING,
    /** 正在调用豆包 TTS 合成整段变声音频 */
    SYNTHESIZING,
    /** 变声片段已缓存在内存，等待目标 App 按住说话（或点击手动灌入） */
    READY,
    /** 正在向目标 App 零延迟灌入变声音频 */
    INJECTING,
    /** 本条已完整灌入（已提醒松手，仍保留缓存支持一键再备/重发） */
    DONE,
}

data class PipelineMetrics(
    val liveSubtitle: String = "",
    val lastSpokenClause: String = "",
    val firstAudioLatencyMs: Long = 0L,
    val vadSpeaking: Boolean = false,
    val asrActive: Boolean = false,
    val translatingActive: Boolean = false,
    /** TTS 3.0 正在云端合成或积攒起播缓冲（尚未真正开播），用于消除翻译完成到出声间的状态真空。 */
    val synthesizingActive: Boolean = false,
    val ttsActive: Boolean = false,
    val lastTranslatedText: String = "",
    val lastTranslationLatencyMs: Long = 0L,
    val lastError: String = "",
    // 录音发送模式（SceneMode.RECORD_SEND）专属遥测
    val stagedState: StagedClipState = StagedClipState.IDLE,
    val stagedText: String = "",
    /** 录音发送开启「变声翻译」时经方舟译出的目标语种正文；关闭翻译时为空字符串。 */
    val stagedTranslatedText: String = "",
    val stagedDurationMs: Int = 0,
    val stagedRemainingMs: Int = 0,
    val stagedRecordingMs: Int = 0,
    val stagedHasClip: Boolean = false,
    /** 每次新语音条完整原子提交时递增，杜绝旧缓存被误判为新合成成功。 */
    val stagedClipId: Long = 0L,
    /** 当前已就绪语音条绑定音色 ID（供同文换音色校验）。 */
    val stagedSpeakerId: String = "",
    /** 每次发起录制/文字合成请求时递增的请求序号。 */
    val stagedRequestSeq: Long = 0L,
    /** 最近一次已落定（成功、失败或取消）的请求序号，供 MCP 精准关联结果。 */
    val stagedSettledSeq: Long = 0L,
    /** 最近一次发起的请求令牌（供 MCP 精准认领自己发出的合成请求，杜绝借用用户手动录音序号，修复 C01）。 */
    val stagedRequestToken: String = "",
    /** 仅当本条语音在目标应用中自然完整灌完时为 true；新请求失败/取消保留旧稿降级回 DONE 时为 false（修复 A03）。 */
    val stagedCompletedNaturally: Boolean = false,
)

private data class QueuedClause(
    val text: String,
    val enqueuedAtMs: Long,
    val epoch: Long,
    val translationJob: Deferred<Result<TranslationResult>>? = null,
)

private class StreamingSpeechTurn(
    val text: String,
    val enqueuedAtMs: Long,
    val epoch: Long,
    val prebufferBytes: Int,
    val turnSeq: Long = 0L,
    val onPlaybackStarted: () -> Unit = {},
    val chunks: Channel<ByteArray> = Channel(Channel.UNLIMITED),
)

private data class StagedClip(
    val clipId: Long,
    val text: String,
    val translatedText: String = "",
    val speakerId: String,
    val pcm24k: ByteArray,
    val durationMs: Int,
)

/**
 * 幻声双场景 AI 变声核心管线：
 *
 * 1. 实时语音对话模式（[SceneMode.REALTIME_CHAT]）：
 *    - VAD 检测到持续 80ms 人声 → 独立 ASR 协程（含 300ms 前置回溯）→ 有界 `ttsQueue` → 常驻 `ttsWorker` 边合成边注入；
 * 2. 录音发送模式（[SceneMode.RECORD_SEND]，微信/QQ 语音条）：
 *    - 语音预录或纯文字直转 → 整句上下文识别并合成完整 24kHz PCM 缓存在内存（可试听、可修改重合成）；
 *    - 收到子进程 [AudioManager.AudioRecordingCallback] 报告目标 App 开始录音时，0ms 自动节流灌入 `r_submix`；
 *    - 若目标 App 中途取消录音，自动回退 READY 保留片段不浪费；完整灌入后触发震动提醒松手。
 */
class VoiceChangerPipeline(
    private val scope: CoroutineScope,
    private val settingsFlow: StateFlow<PhantomSettings>,
    private val modeFlow: StateFlow<VoiceMode>,
    private val headsetConnectedFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val isCommunicationMode: () -> Boolean = { false },
    private val isRemoteSpeaking: () -> Boolean = { false },
    private val onInject24k: (ByteArray) -> Unit,
    private val onInject16k: (ByteArray) -> Unit,
    private val onClearQueue: () -> Unit,
    private val onInject24kWithLease: ((ByteArray, Long) -> Boolean)? = null,
    private val onClearQueueForLease: (() -> Long)? = null,
    private val onAwaitInjectDrain: (suspend (Long, Long) -> Boolean)? = null,
    private val onStagedInjectComplete: () -> Unit = {},
    private val onMonitorUnsafeRoute: () -> Unit = {},
    private val onMonitorPlaybackError: (String) -> Unit = {},
    private val translationEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
    private val ttsStreamOverride: (suspend (com.phantomvoice.app.data.DoubaoEndpointConfig, String, String, suspend (ByteArray) -> Unit) -> Unit)? = null,
    private val asrStreamOverride: (suspend (
        com.phantomvoice.app.data.DoubaoEndpointConfig,
        ReceiveChannel<ByteArray>,
        Int,
        ClauseSplitMode,
        (String) -> Unit,
        (String) -> Unit,
    ) -> Unit)? = null,
) {
    private val _metrics = MutableStateFlow(PipelineMetrics())
    val metrics: StateFlow<PipelineMetrics> = _metrics.asStateFlow()

    private val monitorPlayer = LocalMonitorPlayer(
        isCommunicationMode = isCommunicationMode,
        requireHeadsetRoute = { settingsFlow.value.sceneMode != SceneMode.RECORD_SEND },
        onUnsafeRouteDetected = onMonitorUnsafeRoute,
        onPlaybackError = onMonitorPlaybackError,
    )
    private val ttsPool = DoubaoTtsConnectionPool()
    private var mainJob: Job? = null
    private var controlObserverJob: Job? = null
    private var settingsObserverJob: Job? = null
    private var ttsWorkerJob: Job? = null
    private var playbackWorkerJob: Job? = null
    @Volatile
    private var prewarmJob: Job? = null
    @Volatile
    private var activeTranslationJob: Deferred<*>? = null
    @Volatile
    private var activeTtsTurnJob: Job? = null
    @Volatile
    private var activePlaybackJob: Job? = null
    @Volatile
    private var ast2SentenceActive: Boolean = false
    @Volatile
    private var ast2SentenceAnchorMs: Long = 0L
    @Volatile
    private var activeAst2LastSpeechMsRef: AtomicLong? = null
    private val latestAst2TurnSeq = AtomicLong(0L)
    private val startGeneration = AtomicLong(0L)
    private val configEpoch = AtomicLong(0L)
    private val turnSeqCounter = AtomicLong(0L)
    private val highestCommittedTurnSeq = AtomicLong(0L)
    private val highestSubtitleTurnSeq = AtomicLong(0L)
    private val lastSubtitleSourceTurnSeq = AtomicLong(0L)
    private val synthCountLock = Any()
    private val activeTtsSynthCount = AtomicInteger(0)
    private val turnOrderLock = Any()
    private var lastTurnDone: CountDownLatch? = null
    private val activeAsrJobs = Collections.synchronizedSet(HashSet<Job>())
    private val activeAsrAudioChLock = Any()
    @Volatile
    private var activeAsrAudioCh: Channel<ByteArray>? = null
    private var ttsQueue: Channel<QueuedClause>? = null
    private var playbackQueue: Channel<StreamingSpeechTurn>? = null
    private val pendingPlaybackCount = AtomicInteger(0)

    // ---- 录音发送模式（RECORD_SEND）状态 ----
    private val stagedLock = Any()
    private val stagedClipIdSeq = AtomicLong(0L)
    private val stagedRequestSeqCounter = AtomicLong(0L)
    @Volatile
    private var activeStagedOwnerSeq: Long = 0L
    @Volatile
    private var activeStagedRequestToken: String = ""
    @Volatile
    private var stagedCompletedNaturally: Boolean = false
    @Volatile
    private var activeInjectTargetUid: Int = 0
    @Volatile
    private var boundAutoInjectTargetUid: Int = 0
    @Volatile
    private var stagedRecordCh: Channel<ByteArray>? = null
    @Volatile
    private var stagedJob: Job? = null
    @Volatile
    private var stagedInjectJob: Job? = null
    @Volatile
    private var stagedPreviewJob: Job? = null
    @Volatile
    private var stagedPreviewPlayer: SmoothPreviewPlayer? = null
    @Volatile
    private var stagedClip: StagedClip? = null
    @Volatile
    private var stagedLastStableState: StagedClipState = StagedClipState.IDLE
    @Volatile
    private var stagedRecordStartedAtMs: Long = 0L
    @Volatile
    private var stagedRecordHasSpeech: Boolean = false
    @Volatile
    private var stagedRecordSilenceFrames: Int = 0

    private suspend fun invokeTtsStream(
        config: com.phantomvoice.app.data.DoubaoEndpointConfig,
        speakerId: String,
        text: String,
        onAudio24k: suspend (ByteArray) -> Unit,
    ) {
        val override = ttsStreamOverride
        if (override != null) {
            override(config, speakerId, text, onAudio24k)
        } else {
            ttsPool.synthesizeStream(config, speakerId, text, onAudio24k)
        }
    }

    private suspend fun invokeAsrStream(
        config: com.phantomvoice.app.data.DoubaoEndpointConfig,
        audioFrames: ReceiveChannel<ByteArray>,
        endpointSilenceMs: Int,
        splitMode: ClauseSplitMode,
        sourceLang: String = "zh",
        onPreview: (String) -> Unit,
        onDefiniteClause: suspend (String) -> Unit,
        onSessionEnd: (AsrEndReason) -> Unit = {},
    ) {
        val override = asrStreamOverride
        if (override != null) {
            override(config, audioFrames, endpointSilenceMs, splitMode, onPreview) { clause ->
                kotlinx.coroutines.runBlocking { onDefiniteClause(clause) }
            }
            onSessionEnd(AsrEndReason.FINAL_PACKET)
        } else {
            DoubaoStreamingClients.runAsrStream(
                config = config,
                audioFrames = audioFrames,
                endpointSilenceMs = endpointSilenceMs,
                splitMode = splitMode,
                sourceLang = sourceLang,
                onPreview = onPreview,
                onDefiniteClause = onDefiniteClause,
                onSessionEnd = onSessionEnd,
            )
        }
    }

    private fun scheduleTtsPrewarm(settings: PhantomSettings) {
        val shouldPrewarmTts = settings.sceneMode == SceneMode.REALTIME_CHAT ||
            (settings.sceneMode == SceneMode.TRANSLATE && settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION)
        if (shouldPrewarmTts && modeFlow.value == VoiceMode.AI_CHANGE && ttsStreamOverride == null) {
            prewarmJob?.cancel()
            prewarmJob = scope.launch(Dispatchers.IO) {
                ttsPool.prewarm(settings.effectiveTtsConfig(), settings.speakerId)
            }
        }
    }

    private fun decrementPendingPlaybackClamped() {
        while (true) {
            val cur = pendingPlaybackCount.get()
            if (cur <= 0) return
            if (pendingPlaybackCount.compareAndSet(cur, cur - 1)) return
        }
    }

    // M02：仅在实时翻译场景纳入翻译引擎/语种/降噪，避免录音发送灌入途中改无关翻译设置误清注入队列
    private fun liveConfigSignature(settings: PhantomSettings): String =
        if (settings.sceneMode == SceneMode.TRANSLATE) {
            "${settings.sceneMode}|${settings.translationEngine}|${settings.translationSourceLang}|${settings.translationTargetLang}|${settings.liveInterpret2.denoise}"
        } else {
            "${settings.sceneMode}"
        }

    /** 同代次回合单调水位校验：阻止慢到达的早回合倒序补播（修复 B02）。 */
    private fun claimOrCheckTurnOrder(turnSeq: Long): Boolean {
        while (true) {
            val cur = highestCommittedTurnSeq.get()
            if (turnSeq < cur) return false
            if (turnSeq == cur) return true
            if (highestCommittedTurnSeq.compareAndSet(cur, turnSeq)) return true
        }
    }

    /** 字幕单调水位校验：与音频回合提交解耦，避免第 2 句刚出字幕就提前抢占音频水位杀死第 1 句整句语音。 */
    private fun claimOrCheckSubtitleOrder(turnSeq: Long): Boolean {
        while (true) {
            val cur = highestSubtitleTurnSeq.get()
            if (turnSeq < cur) return false
            if (turnSeq == cur) return true
            if (highestSubtitleTurnSeq.compareAndSet(cur, turnSeq)) return true
        }
    }

    /** 原子校验当前代次并认领一次合成态计数，彻底消除跨 configEpoch 的 TOCTOU 泄漏。 */
    private fun claimSynthesizingForEpoch(epoch: Long): Boolean = synchronized(synthCountLock) {
        if (epoch != configEpoch.get()) return false
        activeTtsSynthCount.incrementAndGet()
        _metrics.update { it.copy(synthesizingActive = true) }
        true
    }

    /** 原子校验当前代次并释放一次合成态计数；归零时同步清零 synthesizingActive。 */
    private fun releaseSynthesizingForEpoch(epoch: Long) {
        synchronized(synthCountLock) {
            if (epoch != configEpoch.get()) return
            val rem = activeTtsSynthCount.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (rem == 0) {
                _metrics.update { it.copy(synthesizingActive = false) }
            }
        }
    }

    private fun invalidateLiveEpoch(
        clearStagedTransient: Boolean,
        prewarmIfNeeded: Boolean,
        disarmStagedAutoSend: Boolean = false,
    ) {
        synchronized(synthCountLock) {
            configEpoch.incrementAndGet()
            activeTtsSynthCount.set(0)
            _metrics.update { it.copy(synthesizingActive = false) }
        }
        highestCommittedTurnSeq.set(0L)
        highestSubtitleTurnSeq.set(0L)
        lastSubtitleSourceTurnSeq.set(0L)
        synchronized(turnOrderLock) {
            lastTurnDone?.countDown()
            lastTurnDone = null
        }
        abortAllAsrTurns()
        activeTranslationJob?.cancel()
        activeTranslationJob = null
        activeTtsTurnJob?.cancel()
        activeTtsTurnJob = null
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        ttsQueue?.let(::drainClauseQueue)
        playbackQueue?.let(::drainPlaybackQueue)
        val keepOngoingStagedInject = !clearStagedTransient &&
            _metrics.value.stagedState == StagedClipState.INJECTING
        if (!keepOngoingStagedInject) {
            onClearQueue()
            monitorPlayer.flush()
        }
        if (clearStagedTransient) {
            synchronized(stagedLock) {
                activeStagedOwnerSeq = stagedRequestSeqCounter.incrementAndGet()
                // R03：主动闭麦或中断灌入时撤销自动待发资格（保留草稿，解除闭麦后需显式再备）
                if (disarmStagedAutoSend || _metrics.value.stagedState == StagedClipState.INJECTING) {
                    stagedLastStableState = if (stagedClip != null) StagedClipState.DONE else StagedClipState.IDLE
                    stagedCompletedNaturally = false
                }
                activeInjectTargetUid = 0
                boundAutoInjectTargetUid = 0
            }
            cancelStagedTransientWork()
            restoreStableStagedState()
        }
        _metrics.update {
            it.copy(
                ttsActive = false,
                synthesizingActive = false,
                asrActive = false,
                translatingActive = false,
                vadSpeaking = false,
                lastTranslatedText = "",
                lastError = "",
            )
        }
        if (prewarmIfNeeded) {
            val settings = settingsFlow.value
            val needsDoubaoTts = settings.sceneMode == SceneMode.REALTIME_CHAT ||
                (settings.sceneMode == SceneMode.TRANSLATE && settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION)
            if (needsDoubaoTts && modeFlow.value == VoiceMode.AI_CHANGE) {
                scheduleTtsPrewarm(settings)
            } else {
                // 切到闭麦 / 原声 / 录音发送 / 同传 2.0 时主动释放闲置 TTS 长连接
                prewarmJob?.cancel()
                prewarmJob = null
                ttsPool.dropIdle()
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun start(micFrames: ReceiveChannel<ByteArray>) {
        stop()
        val myStartGen = startGeneration.incrementAndGet()
        ttsPool.reopen()
        monitorPlayer.reopen()
        val clauseQueue = Channel<QueuedClause>(capacity = 16)
        val speechQueue = Channel<StreamingSpeechTurn>(
            capacity = 8,
            onUndeliveredElement = { dropped ->
                dropped.chunks.close()
                dropped.onPlaybackStarted()
                decrementPendingPlaybackClamped()
            },
        )
        pendingPlaybackCount.set(0)
        ttsQueue = clauseQueue
        playbackQueue = speechQueue

        // 若启动时处于实时对话或方舟翻译模式，提前异步预热豆包 3.0 双向流式 TTS 长连接
        scheduleTtsPrewarm(settingsFlow.value)

        // 独立模式与配置监听：闭麦/切原声/切场景/换语种即时失效旧代次并清队列，不依赖下一帧麦克风到达（修复 B5 & A3）
        controlObserverJob = scope.launch(Dispatchers.IO) {
            var prevMode = modeFlow.value
            modeFlow.drop(1).collect { nextMode ->
                if (nextMode != prevMode) {
                    prevMode = nextMode
                    val clearStaged = nextMode != VoiceMode.AI_CHANGE
                    invalidateLiveEpoch(
                        clearStagedTransient = clearStaged,
                        prewarmIfNeeded = true,
                        disarmStagedAutoSend = nextMode != VoiceMode.AI_CHANGE,
                    )
                }
            }
        }
        settingsObserverJob = scope.launch(Dispatchers.IO) {
            var prevSig = liveConfigSignature(settingsFlow.value)
            var prevScene = settingsFlow.value.sceneMode
            var prevSpeaker = settingsFlow.value.speakerId
            settingsFlow.drop(1).collect { nextSettings ->
                val nextSig = liveConfigSignature(nextSettings)
                if (nextSig != prevSig) {
                    val leftRecordSend = prevScene == SceneMode.RECORD_SEND && nextSettings.sceneMode != SceneMode.RECORD_SEND
                    prevSig = nextSig
                    prevScene = nextSettings.sceneMode
                    prevSpeaker = nextSettings.speakerId
                    invalidateLiveEpoch(
                        clearStagedTransient = leftRecordSend,
                        prewarmIfNeeded = true,
                        disarmStagedAutoSend = leftRecordSend,
                    )
                } else if (nextSettings.speakerId != prevSpeaker) {
                    prevSpeaker = nextSettings.speakerId
                    scheduleTtsPrewarm(nextSettings)
                }
            }
        }

        // Stage 2（流式合成生产者）：单句合成与异常捕获完全隔离在独立子任务内（A4 修复），
        // 任何单句网络报错、鉴权拒绝或超时绝不会杀死常驻 ttsWorkerJob，下一句无需重启引擎立即可用！
        ttsWorkerJob = scope.launch(Dispatchers.IO) {
            for (item in clauseQueue) {
                if (item.epoch != configEpoch.get() ||
                    modeFlow.value != VoiceMode.AI_CHANGE ||
                    !settingsFlow.value.sceneMode.isLiveStreaming()
                ) {
                    item.translationJob?.cancel()
                    continue
                }
                val settings = settingsFlow.value
                val ttsConfig = settings.effectiveTtsConfig()
                if (!ttsConfig.isConfigured() && ttsStreamOverride == null) {
                    item.translationJob?.cancel()
                    _metrics.update { it.copy(lastError = "请先在「设置」填入火山引擎 API Key") }
                    continue
                }

                // 实时翻译模式下：等待已并行预取的译文（保序消费 + 切语种时立即可取消防旧请求阻塞新句，修复 B03）
                val speakText = if (item.translationJob != null) {
                    _metrics.update { it.copy(translatingActive = true, lastError = "") }
                    activeTranslationJob = item.translationJob
                    if (item.epoch != configEpoch.get()) {
                        item.translationJob.cancel()
                        if (activeTranslationJob === item.translationJob) activeTranslationJob = null
                        _metrics.update { it.copy(translatingActive = false) }
                        continue
                    }
                    val trResult = try {
                        item.translationJob.await()
                    } catch (te: TimeoutCancellationException) {
                        if (item.epoch == configEpoch.get()) {
                            _metrics.update { it.copy(translatingActive = false, lastError = "火山方舟翻译超时") }
                        }
                        continue
                    } catch (ce: CancellationException) {
                        item.translationJob.cancel()
                        if (!coroutineContext.isActive) throw ce
                        if (item.epoch == configEpoch.get()) {
                            _metrics.update { it.copy(translatingActive = false) }
                        }
                        continue
                    } finally {
                        if (activeTranslationJob === item.translationJob) {
                            activeTranslationJob = null
                        }
                    }
                    val tr = trResult.getOrElse { t ->
                        Log.w(TAG, "TRANSLATE_ERR: ${t.message}")
                        if (item.epoch == configEpoch.get()) {
                            val msg = if (t is TimeoutCancellationException) "火山方舟翻译超时" else (t.message ?: "火山方舟翻译失败")
                            _metrics.update {
                                it.copy(
                                    translatingActive = false,
                                    lastError = msg,
                                )
                            }
                        }
                        continue
                    }
                    if (item.epoch != configEpoch.get()) {
                        continue
                    }
                    _metrics.update {
                        it.copy(
                            translatingActive = false,
                            lastTranslatedText = tr.translatedText,
                            lastTranslationLatencyMs = tr.latencyMs,
                        )
                    }
                    Log.i(TAG, "TRANSLATE_DONE latencyMs=${tr.latencyMs} outChars=${tr.translatedText.length}")
                    tr.translatedText.trim()
                } else {
                    item.text
                }
                if (speakText.isEmpty() || item.epoch != configEpoch.get()) continue
                if (modeFlow.value != VoiceMode.AI_CHANGE || !settingsFlow.value.sceneMode.isLiveStreaming()) {
                    continue
                }

                val synthClaimed = claimSynthesizingForEpoch(item.epoch)
                if (!synthClaimed) continue
                val synthFlagReleased = java.util.concurrent.atomic.AtomicBoolean(false)
                fun releaseSynthActive() {
                    if (synthFlagReleased.compareAndSet(false, true)) {
                        releaseSynthesizingForEpoch(item.epoch)
                    }
                }

                val streamTurn = StreamingSpeechTurn(
                    text = speakText,
                    enqueuedAtMs = item.enqueuedAtMs,
                    epoch = item.epoch,
                    prebufferBytes = LIVE_TTS3_PREBUFFER_BYTES,
                    onPlaybackStarted = ::releaseSynthActive,
                )
                val synthStartedAt = System.currentTimeMillis()
                var lastChunkAt = synthStartedAt
                var chunkCount = 0
                var maxChunkGapMs = 0L
                var totalBytes = 0
                var turnEnqueued = false

                Log.i(TAG, "TTS_START chars=${speakText.length} speaker=${settings.speakerId} scene=${settings.sceneMode}")
                // 使用 LAZY 先登记再二次校验启动，彻底关闭切场景/闭麦时的 Job 逃逸窗口；
                // onAudio24k 发现代次失效立刻 throw CancellationException 中断旧流释放 ttsPool.mutex！
                val turnJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        invokeTtsStream(
                            ttsConfig,
                            settings.speakerId,
                            speakText,
                        ) { pcm24k ->
                            if (item.epoch != configEpoch.get() ||
                                modeFlow.value != VoiceMode.AI_CHANGE ||
                                !settingsFlow.value.sceneMode.isLiveStreaming()
                            ) {
                                throw CancellationException("stale tts turn")
                            }
                            val remainingCap = (MAX_LIVE_SENTENCE_PCM_BYTES - totalBytes).coerceAtLeast(0)
                            if (remainingCap <= 0 || pcm24k.isEmpty()) return@invokeTtsStream
                            val slice = if (pcm24k.size <= remainingCap) pcm24k else pcm24k.copyOf(remainingCap)
                            val now = System.currentTimeMillis()
                            if (chunkCount > 0) {
                                val gap = now - lastChunkAt
                                if (gap > maxChunkGapMs) maxChunkGapMs = gap
                            }
                            lastChunkAt = now
                            chunkCount++
                            totalBytes += slice.size
                            if (!turnEnqueued) {
                                turnEnqueued = true
                                enqueueSpeechTurn(speechQueue, streamTurn)
                            }
                            streamTurn.chunks.trySend(slice)
                        }
                        val synthElapsed = (System.currentTimeMillis() - synthStartedAt).coerceAtLeast(1L)
                        Log.i(
                            TAG,
                            "TTS_STREAM_DONE bytes=$totalBytes chunks=$chunkCount maxGapMs=$maxChunkGapMs synthMs=$synthElapsed",
                        )
                    } catch (te: TimeoutCancellationException) {
                        Log.w(TAG, "TTS_TIMEOUT: ${te.message}")
                        if (item.epoch == configEpoch.get()) {
                            _metrics.update { it.copy(lastError = "豆包合成超时，已跳过本句") }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "TTS_ERR: ${t.message}")
                        if (item.epoch == configEpoch.get()) {
                            _metrics.update { it.copy(lastError = t.message ?: "豆包合成失败") }
                        }
                    } finally {
                        streamTurn.chunks.close()
                        if (!turnEnqueued || item.epoch != configEpoch.get()) {
                            releaseSynthActive()
                        }
                    }
                }
                activeTtsTurnJob = turnJob
                if (item.epoch != configEpoch.get() ||
                    modeFlow.value != VoiceMode.AI_CHANGE ||
                    !settingsFlow.value.sceneMode.isLiveStreaming()
                ) {
                    turnJob.cancel()
                    streamTurn.chunks.close()
                    releaseSynthActive()
                    if (activeTtsTurnJob === turnJob) activeTtsTurnJob = null
                    continue
                }
                turnJob.start()
                try {
                    turnJob.join()
                } catch (ce: CancellationException) {
                    turnJob.cancel()
                    releaseSynthActive()
                    throw ce
                } finally {
                    if (activeTtsTurnJob === turnJob) activeTtsTurnJob = null
                }
            }
        }

        // Stage 3（流式防断粮起播 + 下游硬件时钟直驱消费者）：
        // - 豆包 TTS 3.0 攒满 450ms（跨过 375ms 首包，待第 2 包进入高速连吐期再开播）；同传 2.0 整句收齐或高水位 2.4s 解锁后按 160ms 零额外等待直驱；
        // - 开播后取消 120ms 软滴灌，直接将已到达音频按 <=160ms 平滑块送入子进程 8s ShortRingBuffer 与耳返 15s 队列，
        //   由下游 THREAD_PRIORITY_AUDIO 硬件时钟匀速播放；仅领先超 2.5s 时轻量让步防撑爆环形缓冲；
        // - 每次写入前强校验 configEpoch，闭麦/切模式/切语种后旧音频输出严格为 0！
        playbackWorkerJob = scope.launch(Dispatchers.IO) {
            var ttsActiveNow = false
            var playbackClockEndMs = 0L
            var lastPlayedEpoch = -1L
            while (true) {
                val nextRecv = if (ttsActiveNow) {
                    val remainingDrainMs = (playbackClockEndMs - System.currentTimeMillis())
                        .coerceIn(LIVE_TAIL_DRAIN_MS, 2_800L)
                    select<kotlinx.coroutines.channels.ChannelResult<StreamingSpeechTurn>?> {
                        speechQueue.onReceiveCatching { it }
                        onTimeout(remainingDrainMs) { null }
                    } ?: run {
                        ttsActiveNow = false
                        playbackClockEndMs = 0L
                        _metrics.update { it.copy(ttsActive = false) }
                        speechQueue.receiveCatching()
                    }
                } else {
                    speechQueue.receiveCatching()
                }
                if (nextRecv.isClosed) break
                val turn = nextRecv.getOrNull() ?: continue
                decrementPendingPlaybackClamped()
                if (turn.epoch != configEpoch.get() ||
                    modeFlow.value != VoiceMode.AI_CHANGE ||
                    !settingsFlow.value.sceneMode.isLiveStreaming()
                ) {
                    turn.chunks.close()
                    turn.onPlaybackStarted()
                    playbackClockEndMs = 0L
                    if (ttsActiveNow) {
                        ttsActiveNow = false
                        _metrics.update { it.copy(ttsActive = false) }
                    }
                    continue
                }
                if (turn.epoch != lastPlayedEpoch) {
                    lastPlayedEpoch = turn.epoch
                    playbackClockEndMs = 0L
                }
                val playJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        // B01/R06：用 select 严格互斥接收与 250ms 轮询超时（杜绝 withTimeoutOrNull 边界丢音频块）；
                        // 只要后续已有新句排队且当前句持续无进展满 2.5s，立即放弃卡死残片改播新句
                        suspend fun receiveChunkWithStallGuard(): kotlinx.coroutines.channels.ChannelResult<ByteArray>? {
                            var stalledMs = 0L
                            while (true) {
                                if (turn.epoch != configEpoch.get() ||
                                    modeFlow.value != VoiceMode.AI_CHANGE ||
                                    !settingsFlow.value.sceneMode.isLiveStreaming()
                                ) {
                                    return null
                                }
                                val polled = select<kotlinx.coroutines.channels.ChannelResult<ByteArray>?> {
                                    turn.chunks.onReceiveCatching { it }
                                    onTimeout(LIVE_STALL_POLL_STEP_MS) { null }
                                }
                                if (polled != null) {
                                    return polled
                                }
                                if (pendingPlaybackCount.get() > 0) {
                                    stalledMs += LIVE_STALL_POLL_STEP_MS
                                    if (stalledMs >= LIVE_STALLED_TURN_TIMEOUT_MS) {
                                        Log.w(TAG, "PLAYBACK_SKIP_STALLED_TURN seq=${turn.turnSeq} stalledMs=$stalledMs")
                                        turn.chunks.close()
                                        return null
                                    }
                                } else {
                                    stalledMs = 0L
                                }
                            }
                        }

                        val targetPrebuf = turn.prebufferBytes.coerceAtLeast(LIVE_FEED_CHUNK_BYTES)
                        val prebuf = ByteArrayOutputStream(targetPrebuf * 2)
                        var streamEnded = false
                        while (prebuf.size() < targetPrebuf) {
                            val recv = receiveChunkWithStallGuard() ?: return@launch
                            val chunk = recv.getOrNull()
                            if (chunk == null) {
                                streamEnded = true
                                break
                            }
                            if (chunk.isNotEmpty()) {
                                prebuf.write(chunk)
                            }
                        }
                        if (prebuf.size() == 0 || turn.epoch != configEpoch.get()) {
                            turn.onPlaybackStarted()
                            return@launch
                        }

                        val latency = (System.currentTimeMillis() - turn.enqueuedAtMs).coerceAtLeast(1L)
                        ttsActiveNow = true
                        turn.onPlaybackStarted()
                        _metrics.update {
                            it.copy(
                                ttsActive = true,
                                lastSpokenClause = turn.text,
                                firstAudioLatencyMs = latency,
                                lastError = "",
                            )
                        }

                        var carryByte = -1
                        suspend fun dispatchPcmBlock(rawBlock: ByteArray) {
                            if (rawBlock.isEmpty()) return
                            val aligned = if (carryByte >= 0) {
                                ByteArray(rawBlock.size + 1).also {
                                    it[0] = carryByte.toByte()
                                    System.arraycopy(rawBlock, 0, it, 1, rawBlock.size)
                                    carryByte = -1
                                }
                            } else {
                                rawBlock
                            }
                            val usableLen = aligned.size and 1.inv()
                            if (aligned.size > usableLen) {
                                carryByte = aligned[usableLen].toInt() and 0xFF
                            }
                            var pos = 0
                            while (pos < usableLen) {
                                if (turn.epoch != configEpoch.get() ||
                                    modeFlow.value != VoiceMode.AI_CHANGE ||
                                    !settingsFlow.value.sceneMode.isLiveStreaming()
                                ) {
                                    return
                                }
                                val nowMs = System.currentTimeMillis()
                                if (playbackClockEndMs < nowMs) {
                                    playbackClockEndMs = nowMs
                                }
                                val leadMs = playbackClockEndMs - nowMs
                                if (leadMs > LIVE_MAX_LEAD_BUFFER_MS) {
                                    delay((leadMs - LIVE_TARGET_LEAD_BUFFER_MS).coerceAtLeast(20L))
                                    if (turn.epoch != configEpoch.get() ||
                                        modeFlow.value != VoiceMode.AI_CHANGE ||
                                        !settingsFlow.value.sceneMode.isLiveStreaming()
                                    ) {
                                        return
                                    }
                                }
                                val end = minOf(pos + LIVE_FEED_CHUNK_BYTES, usableLen)
                                val slice = if (pos == 0 && end == aligned.size) {
                                    aligned
                                } else {
                                    aligned.copyOfRange(pos, end)
                                }
                                pos = end
                                onInject24k(slice)
                                // 实时对话 / 实时翻译的硬件级防回声兜底：未连耳机绝不往扬声器回放实时耳返
                                if (settingsFlow.value.localMonitorEnabled && headsetConnectedFlow.value) {
                                    monitorPlayer.write24kMono(slice)
                                }
                                val sliceMs = (slice.size.toLong() * 1000L / PCM_24K_BYTES_PER_SEC).coerceAtLeast(1L)
                                val postNow = System.currentTimeMillis()
                                if (playbackClockEndMs < postNow) {
                                    playbackClockEndMs = postNow
                                }
                                playbackClockEndMs += sliceMs
                            }
                        }

                        // 先将已攒满防断粮水位的起播块直接灌入下游硬件缓冲
                        dispatchPcmBlock(prebuf.toByteArray())
                        prebuf.reset()

                        // 后续流式到达的音频块零整块搬运直接顺序喂入下游硬件缓冲
                        while (!streamEnded) {
                            val res = receiveChunkWithStallGuard() ?: return@launch
                            val chunk = res.getOrNull()
                            if (chunk == null) {
                                streamEnded = true
                                break
                            }
                            if (chunk.isNotEmpty()) {
                                dispatchPcmBlock(chunk)
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "PLAYBACK_ERR: ${t.message}")
                    } finally {
                        // 幂等兜底：无论 2.5s 卡死跳过、取消还是异常退出，绝不泄漏 synthesizingActive 计数
                        turn.onPlaybackStarted()
                    }
                }
                activePlaybackJob = playJob
                if (turn.epoch != configEpoch.get() ||
                    modeFlow.value != VoiceMode.AI_CHANGE ||
                    !settingsFlow.value.sceneMode.isLiveStreaming()
                ) {
                    playJob.cancel()
                    turn.chunks.close()
                    turn.onPlaybackStarted()
                    if (activePlaybackJob === playJob) activePlaybackJob = null
                    continue
                }
                playJob.start()
                try {
                    playJob.join()
                } catch (ce: CancellationException) {
                    playJob.cancel()
                    turn.chunks.close()
                    turn.onPlaybackStarted()
                    throw ce
                } finally {
                    if (activePlaybackJob === playJob) activePlaybackJob = null
                    if (turn.epoch != configEpoch.get()) {
                        ttsActiveNow = false
                        playbackClockEndMs = 0L
                        _metrics.update { it.copy(ttsActive = false) }
                    }
                }
            }
        }

        mainJob = scope.launch(Dispatchers.IO) {
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES)
            var lastEpochSeen = configEpoch.get()
            var consecutiveSpeechFrames = 0
            var consecutiveSilenceFrames = 0
            var turnStartedAtMs = 0L
            var stagedTimerTick = 0

            try {
                for (frame in micFrames) {
                    val curEpoch = configEpoch.get()
                    if (curEpoch != lastEpochSeen) {
                        lastEpochSeen = curEpoch
                        preRoll.clear()
                        consecutiveSpeechFrames = 0
                        consecutiveSilenceFrames = 0
                        stagedTimerTick = 0
                    }

                    val mode = modeFlow.value
                    val settings = settingsFlow.value
                    val scene = settings.sceneMode
                    val trEngine = settings.translationEngine

                    val rms = PcmMath.computeRmsPcm16Le(frame)
                    val sustainThreshold = maxOf(
                        (settings.vadRmsThreshold * VAD_SUSTAIN_HYSTERESIS).toInt(),
                        MIN_SUSTAIN_VAD_RMS,
                    )
                    val isSpeechSustain = rms >= sustainThreshold

                    // ---- 场景 A：录音发送模式（微信/QQ 语音条）----
                    // 安全铁律（修复 A2）：录音发送场景严格禁止原声透传（onInject16k），空闲态绝不转发真实麦克风！
                    if (scene == SceneMode.RECORD_SEND) {
                        if (mode == VoiceMode.MUTE) {
                            updateVad(false)
                            continue
                        }
                        val recCh = stagedRecordCh
                        if (recCh != null) {
                            recCh.trySend(frame)
                            val elapsedMs = (System.currentTimeMillis() - stagedRecordStartedAtMs).toInt().coerceAtLeast(0)
                            val recSpeech = if (stagedRecordHasSpeech) isSpeechSustain else rms >= settings.vadRmsThreshold
                            if (recSpeech) {
                                stagedRecordHasSpeech = true
                                stagedRecordSilenceFrames = 0
                                updateVad(true)
                            } else {
                                updateVad(false)
                                if (stagedRecordHasSpeech) {
                                    stagedRecordSilenceFrames++
                                }
                            }
                            stagedTimerTick++
                            if (stagedTimerTick % 10 == 0) {
                                _metrics.update { it.copy(stagedRecordingMs = elapsedMs) }
                            }
                            // 说完后停顿 >= 1.6s 自动收尾合成，或达到 55s 上限自动收尾
                            val autoFinishSilenceFrames = (maxOf(settings.endpointSilenceMs + 1000, 1600) / FRAME_MS)
                            val reachedSilenceEnd = stagedRecordHasSpeech && stagedRecordSilenceFrames >= autoFinishSilenceFrames
                            val reachedMaxLen = elapsedMs >= MAX_STAGED_RECORD_MS
                            if (reachedSilenceEnd || reachedMaxLen) {
                                Log.i(TAG, "STAGED_RECORD_AUTO_END elapsedMs=$elapsedMs silenceFrames=$stagedRecordSilenceFrames")
                                finishRecordClipInternal(expectedCh = recCh)
                            }
                        } else {
                            updateVad(false)
                        }
                        continue
                    }

                    if (mode == VoiceMode.MUTE) {
                        updateVad(false)
                        continue
                    }

                    if (mode == VoiceMode.PASSTHROUGH) {
                        updateVad(false)
                        onInject16k(frame)
                        continue
                    }

                    // ---- 场景 B：实时语音对话 / 实时翻译模式 ----
                    // 外放防回声自激门控：未戴耳机时仅在【对方语音正从扬声器外放】或【本地播放器真的在出声】期间适度抬高开麦门限
                    val onSpeaker = !headsetConnectedFlow.value
                    val localSpeakerPlaying = monitorPlayer.isCurrentlyPlaying()
                    val remoteOutputtingOnSpeaker = onSpeaker && isRemoteSpeaking()
                    val startThreshold = if (onSpeaker && (localSpeakerPlaying || remoteOutputtingOnSpeaker)) {
                        maxOf((settings.vadRmsThreshold * FEEDBACK_THRESHOLD_MULTIPLIER).toInt(), MIN_FEEDBACK_GUARD_RMS)
                    } else {
                        settings.vadRmsThreshold
                    }
                    val isSpeechForStart = rms >= startThreshold

                    val curAsrCh = synchronized(activeAsrAudioChLock) { activeAsrAudioCh }
                    if (curAsrCh == null) {
                        if (preRoll.size >= PRE_ROLL_FRAMES) {
                            preRoll.removeFirst()
                        }
                        preRoll.addLast(frame)

                        if (isSpeechForStart) {
                            consecutiveSpeechFrames++
                            if (consecutiveSpeechFrames >= START_SPEECH_FRAMES) {
                                consecutiveSpeechFrames = 0
                                consecutiveSilenceFrames = 0
                                turnStartedAtMs = System.currentTimeMillis()
                                updateVad(true)
                                val asrCh = launchAsrTurn(settings, clauseQueue, speechQueue)
                                while (preRoll.isNotEmpty()) {
                                    asrCh.trySend(preRoll.removeFirst())
                                }
                            }
                        } else {
                            consecutiveSpeechFrames = 0
                            updateVad(false)
                        }
                    } else {
                        curAsrCh.trySend(frame)
                        val isAst2Session = scene == SceneMode.TRANSLATE &&
                            trEngine == TranslationEngineType.LIVE_INTERPRET_2
                        // 同传 2.0 处于句间热保活空窗时按起音门限判新句，避免背景轻噪反复续命；
                        // 正常发言态使用 65% 维持迟滞门限，绝不截断句尾轻声与英文清辅音。
                        val activeSpeech = if (isAst2Session && !ast2SentenceActive) {
                            isSpeechForStart
                        } else {
                            isSpeechSustain
                        }
                        if (activeSpeech) {
                            if (isAst2Session) {
                                activeAst2LastSpeechMsRef?.set(System.currentTimeMillis())
                            }
                            if (isAst2Session && !ast2SentenceActive) {
                                ast2SentenceActive = true
                                ast2SentenceAnchorMs = System.currentTimeMillis()
                                _metrics.update {
                                    it.copy(
                                        asrActive = true,
                                        translatingActive = true,
                                    )
                                }
                            }
                            consecutiveSilenceFrames = 0
                            updateVad(true)
                        } else {
                            consecutiveSilenceFrames++
                            updateVad(false)
                            if (isAst2Session && !ast2SentenceActive &&
                                (_metrics.value.asrActive || _metrics.value.translatingActive)
                            ) {
                                _metrics.update {
                                    it.copy(
                                        asrActive = false,
                                        translatingActive = false,
                                    )
                                }
                            }
                        }

                        // 同声传译 2.0 停顿约 600ms（endpointSilenceMs + 200ms，下限 480ms）干脆收尾发 FinishSession，兼顾不断句与低延迟
                        val silenceCloseFrames = if (isAst2Session) {
                            ((settings.endpointSilenceMs + 200) / FRAME_MS).coerceAtLeast(24)
                        } else {
                            ((settings.endpointSilenceMs + 250) / FRAME_MS).coerceAtLeast(22)
                        }
                        val elapsedMs = System.currentTimeMillis() - turnStartedAtMs
                        if (consecutiveSilenceFrames >= silenceCloseFrames || elapsedMs >= MAX_TURN_MS) {
                            Log.i(TAG, "VAD_END elapsedMs=$elapsedMs silenceFrames=$consecutiveSilenceFrames ast2=$isAst2Session")
                            synchronized(activeAsrAudioChLock) {
                                if (activeAsrAudioCh === curAsrCh) {
                                    activeAsrAudioCh = null
                                }
                            }
                            curAsrCh.close()
                            consecutiveSilenceFrames = 0
                            preRoll.clear()
                        }
                    }
                }
            } finally {
                clauseQueue.close()
                speechQueue.close()
                if (startGeneration.get() == myStartGen) {
                    abortAllAsrTurns()
                    cancelStagedTransientWork()
                    monitorPlayer.release()
                }
            }
        }
    }

    // =========================================================================
    // 录音发送模式（SceneMode.RECORD_SEND）对外控制接口
    // =========================================================================

    private fun disarmAndClaimStagedSeq(requestToken: String = ""): Long {
        val reqSeq: Long
        val detached: DetachedStagedHandles
        synchronized(stagedLock) {
            reqSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedOwnerSeq = reqSeq
            activeStagedRequestToken = requestToken
            activeInjectTargetUid = 0
            boundAutoInjectTargetUid = 0
            stagedCompletedNaturally = false
            val disarmedState = if (stagedClip != null) StagedClipState.DONE else StagedClipState.IDLE
            stagedLastStableState = disarmedState
            detached = detachStagedHandlesLocked()
            // 锁内同步降级 READY/INJECTING 状态并触发清队，彻底杜绝无锁间隙被目标 App 抢跑灌入旧稿或作废新租约
            if (_metrics.value.stagedState == StagedClipState.READY ||
                _metrics.value.stagedState == StagedClipState.INJECTING
            ) {
                _metrics.update {
                    it.copy(
                        ttsActive = false,
                        stagedState = disarmedState,
                        stagedRemainingMs = 0,
                        stagedCompletedNaturally = false,
                    )
                }
            }
            onClearQueue()
        }
        releaseDetachedStagedHandles(detached)
        monitorPlayer.flush()
        return reqSeq
    }

    private fun settleStagedFailure(reqSeq: Long, errorMessage: String) {
        synchronized(stagedLock) {
            // 事务所有权校验：若已被清空/取消或更新请求接管，迟到失败绝不覆盖当前状态（修复 A03）
            if (reqSeq != activeStagedOwnerSeq) return
            val prev = stagedClip
            val disarmedState = if (prev != null) StagedClipState.DONE else StagedClipState.IDLE
            stagedLastStableState = disarmedState
            stagedCompletedNaturally = false
            boundAutoInjectTargetUid = 0
            val token = activeStagedRequestToken
            _metrics.update {
                it.copy(
                    asrActive = false,
                    translatingActive = false,
                    ttsActive = false,
                    vadSpeaking = false,
                    stagedState = disarmedState,
                    stagedText = prev?.text.orEmpty(),
                    stagedTranslatedText = prev?.translatedText.orEmpty(),
                    stagedDurationMs = prev?.durationMs ?: 0,
                    stagedRemainingMs = 0,
                    stagedRecordingMs = 0,
                    stagedHasClip = prev != null,
                    stagedClipId = prev?.clipId ?: 0L,
                    stagedSpeakerId = prev?.speakerId.orEmpty(),
                    stagedRequestSeq = maxOf(it.stagedRequestSeq, reqSeq),
                    stagedSettledSeq = maxOf(it.stagedSettledSeq, reqSeq),
                    stagedRequestToken = token,
                    stagedCompletedNaturally = false,
                    lastError = errorMessage,
                )
            }
        }
    }

    /** 开始录制一段待发送的变声语音条（先完整识别与合成缓存，再自动灌入目标应用）。 */
    fun startRecordClip() {
        // 接受替换意图即先同步撤销旧稿 READY 自动待发资格并原子生成严格递增代次，绝不因并发或早退误发旧稿（修复 A01）
        val reqSeq = disarmAndClaimStagedSeq()
        if (modeFlow.value != VoiceMode.AI_CHANGE) {
            settleStagedFailure(reqSeq, "当前处于原声/闭麦模式，请先切回 AI 变声后再录制")
            return
        }
        val settings = settingsFlow.value
        val asrConfig = settings.effectiveAsrConfig()
        val ttsConfig = settings.effectiveTtsConfig()
        if ((!asrConfig.isConfigured() && asrStreamOverride == null) ||
            (!ttsConfig.isConfigured() && ttsStreamOverride == null)
        ) {
            settleStagedFailure(reqSeq, "请先在「设置 → 豆包语音服务」填入火山引擎 API Key")
            return
        }
        if (settings.recordTranslateEnabled &&
            !settings.arkTranslation.isConfigured() &&
            translationEngine is VolcArkTranslationEngine
        ) {
            settleStagedFailure(reqSeq, "请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key")
            return
        }

        val ch = Channel<ByteArray>(capacity = 512)
        val recordJob: Job
        synchronized(stagedLock) {
            if (activeStagedOwnerSeq != reqSeq) {
                ch.close()
                return
            }
            // 先初始化计时与 VAD 状态，最后通过 @Volatile 发布 stagedRecordCh，避免 mainJob 在首帧读到旧计时/静音计数误收尾
            stagedRecordStartedAtMs = System.currentTimeMillis()
            stagedRecordHasSpeech = false
            stagedRecordSilenceFrames = 0
            stagedRecordCh = ch
            _metrics.update {
                it.copy(
                    stagedState = StagedClipState.RECORDING,
                    stagedText = "",
                    stagedTranslatedText = "",
                    stagedRecordingMs = 0,
                    stagedRequestSeq = reqSeq,
                    stagedRequestToken = "",
                    stagedCompletedNaturally = false,
                    asrActive = true,
                    translatingActive = false,
                    liveSubtitle = "",
                    lastError = "",
                )
            }
            recordJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val clauses = ArrayList<String>()
                var asrEndReason = AsrEndReason.STREAM_CLOSED_WITHOUT_FINAL
                try {
                    invokeAsrStream(
                        config = asrConfig,
                        audioFrames = ch,
                        endpointSilenceMs = maxOf(settings.endpointSilenceMs, 1200),
                        splitMode = ClauseSplitMode.NONE,
                        onPreview = { text ->
                            val cleaned = text.trim()
                            if (cleaned.isNotEmpty()) {
                                synchronized(stagedLock) {
                                    if (activeStagedOwnerSeq == reqSeq) {
                                        _metrics.update {
                                            it.copy(
                                                liveSubtitle = cleaned,
                                                stagedText = cleaned,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        onDefiniteClause = { clause ->
                            val cleaned = clause.trim()
                            if (cleaned.isNotEmpty()) {
                                synchronized(stagedLock) {
                                    if (activeStagedOwnerSeq == reqSeq) {
                                        clauses.add(cleaned)
                                        val joined = clauses.joinToString("")
                                        _metrics.update {
                                            it.copy(
                                                liveSubtitle = joined,
                                                stagedText = joined,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        onSessionEnd = { reason ->
                            asrEndReason = reason
                        },
                    )
                } catch (te: TimeoutCancellationException) {
                    Log.w(TAG, "STAGED_ASR_TIMEOUT: ${te.message}")
                    settleStagedFailure(reqSeq, "录音识别超时，请重试")
                    return@launch
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "STAGED_ASR_ERR: ${t.message}")
                    settleStagedFailure(reqSeq, t.message ?: "录音识别失败")
                    return@launch
                } finally {
                    synchronized(stagedLock) {
                        if (stagedRecordCh === ch) {
                            stagedRecordCh = null
                        }
                        if (activeStagedOwnerSeq == reqSeq) {
                            _metrics.update { it.copy(asrActive = false, vadSpeaking = false) }
                        }
                    }
                }

                // A02 硬护栏：录音发送必须收到服务端完整终包（FINAL_PACKET）才允许自动合成待发，
                // 超时或异常断连时绝不将未定稿的临时草稿静默转正灌入目标应用！
                if (asrEndReason != AsrEndReason.FINAL_PACKET) {
                    val msg = if (asrEndReason == AsrEndReason.POST_FINAL_TIMEOUT) {
                        "识别收尾超时未收到最终确认，已中止自动待发，请重试或改用文字合成"
                    } else {
                        "识别连接提前中断未收到最终确认，已中止自动待发，请重试"
                    }
                    Log.w(TAG, "STAGED_ASR_INCOMPLETE reqSeq=$reqSeq reason=$asrEndReason")
                    settleStagedFailure(reqSeq, msg)
                    return@launch
                }

                val finalText = clauses.joinToString("").trim()
                if (finalText.isEmpty()) {
                    Log.i(TAG, "STAGED_RECORD_EMPTY")
                    settleStagedFailure(reqSeq, "未识别到人声，请重试")
                    return@launch
                }
                synthesizeAndStageLocked(finalText, reqSeq)
            }
            stagedJob = recordJob
        }
        Log.i(TAG, "STAGED_RECORD_START reqSeq=$reqSeq")
        recordJob.start()
    }

    /** 立即结束当前预录，马上送豆包合成变声语音条。 */
    fun finishRecordClip() {
        finishRecordClipInternal(expectedCh = null)
    }

    /** 仅当未指定通道或仍匹配当前活跃录制通道时关闭，杜绝旧录音自动收尾误关用户刚重开的新录音通道。 */
    internal fun finishRecordClipInternal(expectedCh: Channel<ByteArray>? = null) {
        synchronized(stagedLock) {
            val cur = stagedRecordCh ?: return
            if (expectedCh != null && cur !== expectedCh) return
            cur.close()
            stagedRecordCh = null
        }
    }

    /** 取消当前预录/合成/灌入动作，恢复到最近一次安全稳定态；若指定 [expectedReqSeq] / [expectedRequestToken] 则仅匹配当前活跃事务时才执行（修复 R07/C01）。 */
    fun cancelRecordOrInject(expectedReqSeq: Long = 0L, expectedRequestToken: String = "") {
        val detached: DetachedStagedHandles
        synchronized(stagedLock) {
            if (expectedReqSeq > 0L && activeStagedOwnerSeq != expectedReqSeq) {
                return
            }
            if (expectedRequestToken.isNotBlank() && activeStagedRequestToken != expectedRequestToken) {
                return
            }
            activeStagedOwnerSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedRequestToken = ""
            activeInjectTargetUid = 0
            boundAutoInjectTargetUid = 0
            // A02：手动取消/停止灌入一律解除自动待发资格（回退 DONE 保留草稿，需显式「再备」才会再自动灌入）
            if (_metrics.value.stagedState == StagedClipState.INJECTING) {
                stagedLastStableState = if (stagedClip != null) StagedClipState.DONE else StagedClipState.IDLE
                stagedCompletedNaturally = false
            }
            detached = detachStagedHandlesLocked()
            onClearQueue()
            restoreStableStagedState()
        }
        releaseDetachedStagedHandles(detached)
        monitorPlayer.flush()
    }

    /**
     * 文字直转语音条（或对识别文本改字后重新合成），可直接用于微信语音条灌入，也供 MCP `speak_text` 复用。
     * A01：支持携带不可变 [speakerIdOverride] 直接绑定目标音色，彻底消除异步设置同步延迟导致错音色提交 READY 的竞态。
     * @return 是否已被管线正式受理进入 SYNTHESIZING（供文字浮卡 B04 判断能否安全清空草稿）。
     */
    fun synthesizeTextClip(
        text: String,
        requestToken: String = "",
        speakerIdOverride: String? = null,
    ): Boolean = synthesizeTextClipForSeq(text, requestToken, speakerIdOverride) > 0L

    /**
     * 文字直转语音条并返回实际分配的严格递增请求序号（拒绝时返回 `0L`），
     * 供服务回执精确传递给 MCP，彻底消除同步回执与异步 Hub 投影间的序号竞态。
     */
    fun synthesizeTextClipForSeq(
        text: String,
        requestToken: String = "",
        speakerIdOverride: String? = null,
    ): Long {
        val normToken = requestToken.trim()
        // 接受替换意图即先同步解除旧语音条 READY 自动发送态并原子认领严格递增代次，杜绝校验早退或启动窗口内误发旧稿（修复 A01）
        val reqSeq = disarmAndClaimStagedSeq(normToken)
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            settleStagedFailure(reqSeq, "请输入要合成的文字")
            return 0L
        }
        val baseSettings = settingsFlow.value
        val normSpeaker = speakerIdOverride?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveSettings = if (normSpeaker != null) baseSettings.copy(speakerId = normSpeaker) else baseSettings
        val ttsConfig = effectiveSettings.effectiveTtsConfig()
        if (!ttsConfig.isConfigured() && ttsStreamOverride == null) {
            settleStagedFailure(reqSeq, "请先在「设置 → 豆包语音服务」填入火山引擎 API Key")
            return 0L
        }
        if (effectiveSettings.recordTranslateEnabled &&
            !effectiveSettings.arkTranslation.isConfigured() &&
            translationEngine is VolcArkTranslationEngine
        ) {
            settleStagedFailure(reqSeq, "请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key")
            return 0L
        }
        val synthJob: Job
        synchronized(stagedLock) {
            if (activeStagedOwnerSeq != reqSeq) return 0L
            _metrics.update {
                it.copy(
                    stagedState = StagedClipState.SYNTHESIZING,
                    stagedText = cleaned,
                    stagedTranslatedText = "",
                    stagedRemainingMs = 0,
                    stagedRequestSeq = reqSeq,
                    stagedRequestToken = normToken,
                    stagedCompletedNaturally = false,
                    translatingActive = effectiveSettings.recordTranslateEnabled,
                    ttsActive = !effectiveSettings.recordTranslateEnabled,
                    lastError = "",
                )
            }
            synthJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                synthesizeAndStageLocked(cleaned, reqSeq, normSpeaker)
            }
            stagedJob = synthJob
        }
        synthJob.start()
        return reqSeq
    }

    /** 仅在本地耳机/扬声器平滑试听当前缓存好的变声片段，不向目标 App 灌入（仅 READY/DONE 允许试听，防录制/灌入串音或合成中错播旧稿）。 */
    fun previewStagedClip(): Boolean {
        val clip: StagedClip
        val player: SmoothPreviewPlayer
        val previewJob: Job
        synchronized(stagedLock) {
            val curState = _metrics.value.stagedState
            val existing = stagedClip
            if (!canPreviewStagedClip(curState, existing != null)) return false
            clip = existing ?: return false
            stagedPreviewPlayer?.stopImmediately()
            stagedPreviewPlayer = null
            stagedPreviewJob?.cancel()
            monitorPlayer.flush()
            player = SmoothPreviewPlayer()
            stagedPreviewPlayer = player
            previewJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    player.playPcm24kMono(clip.pcm24k)
                } finally {
                    player.stopImmediately()
                    synchronized(stagedLock) {
                        if (stagedPreviewPlayer === player) {
                            stagedPreviewPlayer = null
                        }
                    }
                }
            }
            stagedPreviewJob = previewJob
        }
        previewJob.start()
        return true
    }

    /** 将已保留/灌完（DONE）的缓存片段重新置为 READY；仅在 RECORD_SEND + AI_CHANGE 且空闲（非录制/合成/灌入）时允许（修复 B03）。 */
    fun rearmStagedClip(): Boolean {
        synchronized(stagedLock) {
            if (settingsFlow.value.sceneMode != SceneMode.RECORD_SEND || modeFlow.value != VoiceMode.AI_CHANGE) {
                return false
            }
            val clip = stagedClip ?: return false
            val curState = _metrics.value.stagedState
            if (curState == StagedClipState.RECORDING ||
                curState == StagedClipState.SYNTHESIZING ||
                curState == StagedClipState.INJECTING
            ) {
                return false
            }
            val dur = clip.durationMs.coerceAtLeast(1)
            val rearmSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedOwnerSeq = rearmSeq
            activeStagedRequestToken = ""
            activeInjectTargetUid = 0
            boundAutoInjectTargetUid = 0
            stagedLastStableState = StagedClipState.READY
            stagedCompletedNaturally = false
            _metrics.update {
                it.copy(
                    stagedState = StagedClipState.READY,
                    stagedText = clip.text,
                    stagedTranslatedText = clip.translatedText,
                    stagedDurationMs = dur,
                    stagedRemainingMs = dur,
                    stagedHasClip = clip.pcm24k.isNotEmpty(),
                    stagedClipId = clip.clipId,
                    stagedSpeakerId = clip.speakerId,
                    stagedRequestSeq = maxOf(it.stagedRequestSeq, rearmSeq),
                    stagedSettledSeq = maxOf(it.stagedSettledSeq, rearmSeq),
                    stagedRequestToken = "",
                    stagedCompletedNaturally = false,
                    lastError = "",
                )
            }
            return true
        }
    }

    /** 清空当前缓存的变声语音条，并立即递增事务所有权代次阻止任何迟到旧任务回写（修复 A03）。 */
    fun clearStagedClip() {
        val detached: DetachedStagedHandles
        synchronized(stagedLock) {
            val clearSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedOwnerSeq = clearSeq
            detached = detachStagedHandlesLocked()
            stagedClip = null
            stagedLastStableState = StagedClipState.IDLE
            stagedCompletedNaturally = false
            activeStagedRequestToken = ""
            activeInjectTargetUid = 0
            boundAutoInjectTargetUid = 0
            _metrics.update {
                it.copy(
                    asrActive = false,
                    translatingActive = false,
                    ttsActive = false,
                    vadSpeaking = false,
                    // R04：清空语音条时同步清理实时字幕/最近播报引用，防止切回实时对话页残留已清空正文
                    liveSubtitle = "",
                    lastSpokenClause = "",
                    stagedState = StagedClipState.IDLE,
                    stagedText = "",
                    stagedTranslatedText = "",
                    stagedDurationMs = 0,
                    stagedRemainingMs = 0,
                    stagedRecordingMs = 0,
                    stagedHasClip = false,
                    stagedClipId = 0L,
                    stagedSpeakerId = "",
                    stagedRequestSeq = maxOf(it.stagedRequestSeq, clearSeq),
                    stagedSettledSeq = maxOf(it.stagedSettledSeq, clearSeq),
                    stagedRequestToken = "",
                    stagedCompletedNaturally = false,
                    lastError = "",
                )
            }
            onClearQueue()
        }
        releaseDetachedStagedHandles(detached)
        monitorPlayer.flush()
    }

    /** 开始将缓存好的变声语音条按实时节拍灌入 `r_submix`。 */
    fun startInjectStagedClip(
        triggeredByTargetApp: Boolean = false,
        targetUid: Int = 0,
    ) {
        if (modeFlow.value != VoiceMode.AI_CHANGE || settingsFlow.value.sceneMode != SceneMode.RECORD_SEND) return
        val clip: StagedClip
        val injectOwnerSeq: Long
        val totalMs: Int
        val injectJob: Job
        synchronized(stagedLock) {
            val curState = _metrics.value.stagedState
            if (triggeredByTargetApp && curState != StagedClipState.READY) {
                return
            }
            if (curState == StagedClipState.INJECTING ||
                curState == StagedClipState.RECORDING ||
                curState == StagedClipState.SYNTHESIZING
            ) {
                return
            }
            val currentClip = stagedClip ?: return
            if (currentClip.pcm24k.isEmpty()) return
            clip = currentClip
            totalMs = clip.durationMs.coerceAtLeast(100)
            injectOwnerSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedOwnerSeq = injectOwnerSeq
            if (triggeredByTargetApp) {
                activeInjectTargetUid = targetUid
                if (targetUid > 0) {
                    boundAutoInjectTargetUid = targetUid
                }
            }
            stagedPreviewPlayer?.stopImmediately()
            stagedPreviewPlayer = null
            stagedPreviewJob?.cancel()
            stagedInjectJob?.cancel()
            _metrics.update {
                it.copy(
                    stagedState = StagedClipState.INJECTING,
                    stagedRemainingMs = totalMs,
                    ttsActive = true,
                    lastError = "",
                )
            }
            val pcm = clip.pcm24k
            val injectLeaseRef = java.util.concurrent.atomic.AtomicLong(0L)
            injectJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val injectLease = injectLeaseRef.get()
                try {
                    val startNs = System.nanoTime()
                    var offset = 0
                    fun abortInjectIfOwned(errorMessage: String? = null) {
                        val owned = synchronized(stagedLock) {
                            if (activeStagedOwnerSeq != injectOwnerSeq) {
                                false
                            } else {
                                activeInjectTargetUid = 0
                                onClearQueue()
                                restoreStableStagedState()
                                if (errorMessage != null) {
                                    _metrics.update { it.copy(lastError = errorMessage) }
                                }
                                true
                            }
                        }
                        if (owned) {
                            monitorPlayer.flush()
                        }
                    }

                    var chunkIndex = 0
                    while (offset < pcm.size) {
                        // H02：已被新 ownerSeq 取代时立刻静默退出，绝不调全局 onClearQueue/flush 误清新稿首帧！
                        if (activeStagedOwnerSeq != injectOwnerSeq) {
                            return@launch
                        }
                        if (modeFlow.value != VoiceMode.AI_CHANGE ||
                            settingsFlow.value.sceneMode != SceneMode.RECORD_SEND
                        ) {
                            abortInjectIfOwned()
                            return@launch
                        }
                        val end = minOf(offset + STAGED_CHUNK_BYTES_40MS, pcm.size)
                        val chunk = pcm.copyOfRange(offset, end)
                        val accepted = if (onInject24kWithLease != null) {
                            onInject24kWithLease.invoke(chunk, injectLease)
                        } else {
                            onInject24k(chunk)
                            true
                        }
                        if (!accepted) {
                            // 租约失效（已被清队/切换）或写队列溢出：原子核验 ownerSeq 后再清队恢复
                            abortInjectIfOwned()
                            return@launch
                        }
                        if (settingsFlow.value.localMonitorEnabled) {
                            monitorPlayer.write24kMono(chunk)
                        }
                        offset = end
                        chunkIndex++

                        val sentMs = (offset.toLong() * 1000L / PCM_24K_BYTES_PER_SEC).toInt()
                        val remaining = (totalMs - sentMs).coerceAtLeast(0)
                        if (chunkIndex % 3 == 0 || offset >= pcm.size) {
                            synchronized(stagedLock) {
                                if (activeStagedOwnerSeq == injectOwnerSeq) {
                                    _metrics.update { it.copy(stagedRemainingMs = remaining) }
                                }
                            }
                        }

                        // 保持约 160ms 领先缓冲：既 0ms 秒出声又绝不撑爆 8s 环形缓冲（支持任意长语音条）
                        val targetElapsedMs = (chunkIndex * STAGED_CHUNK_MS) - STAGED_PREBUFFER_MS
                        if (targetElapsedMs > 0) {
                            val actualElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            val sleepMs = targetElapsedMs - actualElapsedMs
                            if (sleepMs > 0) {
                                delay(sleepMs)
                            }
                        }
                    }

                    // H01：等待单写者确认本批次末帧实际落盘到 IPC 后，再进入尾段排空与自然完成震动
                    val drained = onAwaitInjectDrain?.invoke(injectLease, STAGED_DRAIN_WAIT_TIMEOUT_MS) ?: true
                    if (!drained ||
                        activeStagedOwnerSeq != injectOwnerSeq ||
                        modeFlow.value != VoiceMode.AI_CHANGE ||
                        settingsFlow.value.sceneMode != SceneMode.RECORD_SEND
                    ) {
                        val errMsg = if (!drained) "音频通道写入阻塞或中断，未完成本次灌入（草稿已保留）" else null
                        abortInjectIfOwned(errMsg)
                        return@launch
                    }

                    // 等待子进程环形缓冲内残余 ~160ms 音频完全播完进目标 App
                    delay(STAGED_TAIL_DRAIN_MS)
                    Log.i(TAG, "STAGED_INJECT_DONE clipId=${clip.clipId} totalMs=$totalMs")
                    synchronized(stagedLock) {
                        if (activeStagedOwnerSeq != injectOwnerSeq || stagedClip?.clipId != clip.clipId) return@launch
                        stagedLastStableState = StagedClipState.DONE
                        stagedCompletedNaturally = true
                        activeInjectTargetUid = 0
                        boundAutoInjectTargetUid = 0
                        _metrics.update {
                            it.copy(
                                stagedState = StagedClipState.DONE,
                                stagedRemainingMs = 0,
                                stagedCompletedNaturally = true,
                                ttsActive = false,
                            )
                        }
                    }
                    onStagedInjectComplete()
                } catch (ce: CancellationException) {
                    // A06/H02：取消发起方已同步发出 CLEAR 屏障，此处仅在仍为原 owner 时冲刷耳返
                    if (activeStagedOwnerSeq == injectOwnerSeq) {
                        monitorPlayer.flush()
                    }
                    throw ce
                } finally {
                    synchronized(stagedLock) {
                        if (activeStagedOwnerSeq == injectOwnerSeq) {
                            _metrics.update { it.copy(ttsActive = false) }
                        }
                    }
                }
            }
            stagedInjectJob = injectJob
            monitorPlayer.flush()
            val lease = onClearQueueForLease?.invoke() ?: run {
                onClearQueue()
                0L
            }
            injectLeaseRef.set(lease)
        }
        Log.i(TAG, "STAGED_INJECT_START clipId=${clip.clipId} bytes=${clip.pcm24k.size} totalMs=$totalMs auto=$triggeredByTargetApp")
        injectJob.start()
    }

    /** 停止正在进行的灌入；若 `rearmForRetry=true`（如微信上滑取消/提前松手），保留原目标应用绑定并回退 READY，仅允许同一应用重试。 */
    fun stopInjectStagedClip(
        rearmForRetry: Boolean,
        onlyIfInjecting: Boolean = false,
        expectedState: StagedClipState? = null,
        errorMessage: String? = null,
    ): Boolean {
        var jobToCancel: Job? = null
        val shouldFlush = synchronized(stagedLock) {
            val curState = _metrics.value.stagedState
            if (onlyIfInjecting && curState != StagedClipState.INJECTING) {
                return@synchronized false
            }
            if (expectedState != null && curState != expectedState) {
                return@synchronized false
            }
            activeStagedOwnerSeq = stagedRequestSeqCounter.incrementAndGet()
            jobToCancel = stagedInjectJob
            stagedInjectJob = null
            val prevActiveUid = activeInjectTargetUid
            activeInjectTargetUid = 0
            val clip = stagedClip
            val nextState = when {
                rearmForRetry && clip != null -> StagedClipState.READY
                clip != null -> StagedClipState.DONE
                else -> StagedClipState.IDLE
            }
            // A02：目标应用提前松手回退 READY 时保留首次触发的应用 UID 绑定，防止切去另一款应用误发旧语音条
            boundAutoInjectTargetUid = if (rearmForRetry && clip != null) {
                if (prevActiveUid > 0) prevActiveUid else boundAutoInjectTargetUid
            } else {
                0
            }
            stagedLastStableState = nextState
            stagedCompletedNaturally = false
            _metrics.update {
                it.copy(
                    ttsActive = false,
                    stagedState = nextState,
                    stagedText = clip?.text.orEmpty(),
                    stagedTranslatedText = clip?.translatedText.orEmpty(),
                    stagedDurationMs = clip?.durationMs ?: 0,
                    stagedRemainingMs = if (rearmForRetry && clip != null) clip.durationMs else 0,
                    stagedHasClip = clip != null,
                    stagedClipId = clip?.clipId ?: 0L,
                    stagedSpeakerId = clip?.speakerId.orEmpty(),
                    stagedCompletedNaturally = false,
                    lastError = errorMessage ?: it.lastError,
                )
            }
            // 在 stagedLock 内同步清队递增租约，避免锁外清队误伤刚刚起步的新一次 startInjectStagedClip 租约
            onClearQueue()
            true
        }
        jobToCancel?.cancel()
        if (shouldFlush) {
            monitorPlayer.flush()
        }
        return shouldFlush
    }

    /** 响应子进程感知到的白名单目标 App 录音状态变化（零 Hook `AudioRecordingCallback`）。 */
    fun onTargetRecordingChanged(
        recording: Boolean,
        ambiguousMultipleTargets: Boolean = false,
        targetUid: Int = 0,
    ) {
        val settings = settingsFlow.value
        if (settings.sceneMode != SceneMode.RECORD_SEND) return
        if (modeFlow.value != VoiceMode.AI_CHANGE) return

        val action = synchronized(stagedLock) {
            val curState = _metrics.value.stagedState
            if (recording) {
                when (curState) {
                    StagedClipState.INJECTING -> {
                        val uidSwitched = activeInjectTargetUid > 0 && targetUid > 0 && targetUid != activeInjectTargetUid
                        when {
                            ambiguousMultipleTargets -> "ABORT_MULTI"
                            uidSwitched -> "ABORT_UID:$activeInjectTargetUid"
                            else -> "NONE"
                        }
                    }
                    StagedClipState.READY -> when {
                        ambiguousMultipleTargets -> "DISARM_MULTI"
                        boundAutoInjectTargetUid > 0 && targetUid > 0 && targetUid != boundAutoInjectTargetUid ->
                            "DISARM_SWITCH:$boundAutoInjectTargetUid"
                        else -> "START_INJECT"
                    }
                    else -> "NONE"
                }
            } else {
                // 只要尚未自然灌完（仍处于 INJECTING），无论语音条多短，目标 App 提前停止录音都必须立刻中止并回退 READY，
                // 严禁继续补完残余尾段或误报 DONE/震动（修复 B2），且锁内强校验防自然 DONE 后被并发复活！
                if (curState == StagedClipState.INJECTING) "EARLY_REARM" else "NONE"
            }
        }

        when {
            action == "ABORT_MULTI" -> {
                if (stopInjectStagedClip(
                        rearmForRetry = false,
                        expectedState = StagedClipState.INJECTING,
                        errorMessage = "灌入途中检测到多个白名单应用同时开麦，已中止灌入防串台（草稿已保留）",
                    )
                ) {
                    Log.w(TAG, "STAGED_INJECT_ABORTED_TARGET_CONFLICT multi=true newUid=$targetUid")
                }
            }
            action.startsWith("ABORT_UID:") -> {
                if (stopInjectStagedClip(
                        rearmForRetry = false,
                        expectedState = StagedClipState.INJECTING,
                        errorMessage = "灌入途中检测到录音目标应用变更，已中止本次灌入（草稿已保留）",
                    )
                ) {
                    Log.w(TAG, "STAGED_INJECT_ABORTED_TARGET_CONFLICT multi=false prevUid=${action.substringAfter(':')} newUid=$targetUid")
                }
            }
            action == "DISARM_MULTI" -> {
                if (stopInjectStagedClip(
                        rearmForRetry = false,
                        expectedState = StagedClipState.READY,
                        errorMessage = "检测到多个白名单应用同时在录音，已暂停自动灌入防串台（草稿已保留，关闭多余应用后点「再备」即可）",
                    )
                ) {
                    Log.w(TAG, "STAGED_INJECT_DISARMED_AMBIGUOUS_MULTI_TARGET")
                }
            }
            action.startsWith("DISARM_SWITCH:") -> {
                if (stopInjectStagedClip(
                        rearmForRetry = false,
                        expectedState = StagedClipState.READY,
                        errorMessage = "检测到切换到了其他应用，已取消自动灌入防误发（草稿已保留，需要发送请点「再备」）",
                    )
                ) {
                    Log.w(TAG, "STAGED_INJECT_DISARMED_TARGET_SWITCH boundUid=${action.substringAfter(':')} newUid=$targetUid")
                }
            }
            action == "START_INJECT" -> {
                startInjectStagedClip(triggeredByTargetApp = true, targetUid = targetUid)
            }
            action == "EARLY_REARM" -> {
                val remMs = _metrics.value.stagedRemainingMs
                if (stopInjectStagedClip(rearmForRetry = true, expectedState = StagedClipState.INJECTING)) {
                    Log.i(TAG, "STAGED_INJECT_ABORTED_EARLY remainingMs=$remMs")
                }
            }
        }
    }

    private suspend fun synthesizeAndStageLocked(
        text: String,
        reqSeq: Long,
        speakerIdOverride: String? = null,
    ) {
        val baseSettings = settingsFlow.value
        val effectiveSettings = if (!speakerIdOverride.isNullOrBlank()) {
            baseSettings.copy(speakerId = speakerIdOverride.trim())
        } else {
            baseSettings
        }
        val ttsConfig = effectiveSettings.effectiveTtsConfig()
        val speakerId = effectiveSettings.speakerId
        val wantTranslate = effectiveSettings.recordTranslateEnabled
        val targetLang = effectiveSettings.recordTargetLang.trim().ifEmpty { "en" }
        var ttsInputText = text
        var committedTranslatedText = ""

        if (wantTranslate) {
            if (!effectiveSettings.arkTranslation.isConfigured() &&
                translationEngine is VolcArkTranslationEngine
            ) {
                settleStagedFailure(reqSeq, "请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key")
                return
            }
            synchronized(stagedLock) {
                if (activeStagedOwnerSeq != reqSeq) return
                _metrics.update {
                    it.copy(
                        stagedState = StagedClipState.SYNTHESIZING,
                        stagedText = text,
                        stagedTranslatedText = "",
                        liveSubtitle = text,
                        translatingActive = true,
                        ttsActive = false,
                        lastError = "",
                    )
                }
            }
            val translated = try {
                translationEngine.translate(
                    TranslationRequest(
                        text = text,
                        sourceLang = TranslationLanguages.AUTO,
                        targetLang = targetLang,
                    ),
                ).translatedText.trim()
            } catch (te: TimeoutCancellationException) {
                Log.w(TAG, "STAGED_TR_TIMEOUT: ${te.message}")
                settleStagedFailure(reqSeq, "语音条翻译超时，请重试")
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "STAGED_TR_ERR: ${t.message}")
                settleStagedFailure(reqSeq, t.message ?: "语音条翻译失败")
                return
            }
            if (activeStagedOwnerSeq != reqSeq) return
            if (translated.isEmpty()) {
                settleStagedFailure(reqSeq, "翻译结果为空，请重试")
                return
            }
            ttsInputText = translated
            committedTranslatedText = translated
        }

        val startAt = System.currentTimeMillis()
        var firstChunkMs = 0L
        var overflowed = false
        val buffer = ByteArrayOutputStream(96 * 1024)

        synchronized(stagedLock) {
            if (activeStagedOwnerSeq != reqSeq) return
            _metrics.update {
                it.copy(
                    stagedState = StagedClipState.SYNTHESIZING,
                    stagedText = text,
                    stagedTranslatedText = committedTranslatedText,
                    liveSubtitle = text,
                    translatingActive = false,
                    ttsActive = true,
                    lastError = "",
                )
            }
        }
        Log.i(TAG, "STAGED_TTS_START reqSeq=$reqSeq chars=${ttsInputText.length} translated=$wantTranslate target=$targetLang speaker=$speakerId")

        try {
            invokeTtsStream(
                config = ttsConfig,
                speakerId = speakerId,
                text = ttsInputText,
                onAudio24k = { chunk ->
                    if (activeStagedOwnerSeq != reqSeq) return@invokeTtsStream
                    if (firstChunkMs == 0L) {
                        firstChunkMs = (System.currentTimeMillis() - startAt).coerceAtLeast(1L)
                        _metrics.update { it.copy(firstAudioLatencyMs = firstChunkMs) }
                    }
                    if (buffer.size() + chunk.size <= MAX_STAGED_PCM_BYTES) {
                        buffer.write(chunk)
                    } else {
                        overflowed = true
                    }
                },
            )
            if (activeStagedOwnerSeq != reqSeq) return
            if (overflowed) {
                Log.w(TAG, "STAGED_TTS_OVERFLOW reqSeq=$reqSeq maxBytes=$MAX_STAGED_PCM_BYTES")
                settleStagedFailure(reqSeq, "语音超过 60 秒上限，请缩短内容后重新合成")
                return
            }
            val pcm = buffer.toByteArray()
            if (pcm.isEmpty()) {
                settleStagedFailure(reqSeq, "豆包未返回音频，请核对音色 ID")
                return
            }
            if (pcm.size < 2 || (pcm.size and 1) != 0) {
                settleStagedFailure(reqSeq, "豆包返回音频分片不完整（字节未对齐），请重试")
                return
            }
            val durationMs = (pcm.size.toLong() * 1000L / PCM_24K_BYTES_PER_SEC).toInt().coerceAtLeast(100)
            // 事务提交临界区：严格校验 reqSeq == activeStagedOwnerSeq，防止清空/新请求后旧任务晚提交复活旧稿（修复 A03）
            synchronized(stagedLock) {
                if (activeStagedOwnerSeq != reqSeq) return
                val newClipId = stagedClipIdSeq.incrementAndGet()
                val committed = StagedClip(
                    clipId = newClipId,
                    text = text,
                    translatedText = committedTranslatedText,
                    speakerId = speakerId,
                    pcm24k = pcm,
                    durationMs = durationMs,
                )
                stagedClip = committed
                stagedLastStableState = StagedClipState.READY
                stagedCompletedNaturally = false
                boundAutoInjectTargetUid = 0
                val token = activeStagedRequestToken
                Log.i(TAG, "STAGED_TTS_READY reqSeq=$reqSeq clipId=$newClipId bytes=${pcm.size} durationMs=$durationMs firstMs=$firstChunkMs")
                _metrics.update {
                    it.copy(
                        translatingActive = false,
                        ttsActive = false,
                        lastSpokenClause = ttsInputText,
                        stagedState = StagedClipState.READY,
                        stagedText = text,
                        stagedTranslatedText = committedTranslatedText,
                        stagedDurationMs = durationMs,
                        stagedRemainingMs = durationMs,
                        stagedHasClip = true,
                        stagedClipId = newClipId,
                        stagedSpeakerId = speakerId,
                        stagedSettledSeq = maxOf(it.stagedSettledSeq, reqSeq),
                        stagedRequestToken = token,
                        stagedCompletedNaturally = false,
                        lastError = "",
                    )
                }
            }
        } catch (te: TimeoutCancellationException) {
            Log.w(TAG, "STAGED_TTS_TIMEOUT: ${te.message}")
            settleStagedFailure(reqSeq, "豆包合成超时，请重试")
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "STAGED_TTS_ERR: ${t.message}")
            settleStagedFailure(reqSeq, t.message ?: "豆包合成失败")
        } finally {
            synchronized(stagedLock) {
                if (activeStagedOwnerSeq == reqSeq) {
                    _metrics.update { it.copy(translatingActive = false, ttsActive = false) }
                }
            }
        }
    }

    private data class DetachedStagedHandles(
        val recordCh: Channel<ByteArray>?,
        val stagedJob: Job?,
        val injectJob: Job?,
        val previewPlayer: SmoothPreviewPlayer?,
        val previewJob: Job?,
    )

    private fun detachStagedHandlesLocked(): DetachedStagedHandles {
        val handles = DetachedStagedHandles(
            recordCh = stagedRecordCh,
            stagedJob = stagedJob,
            injectJob = stagedInjectJob,
            previewPlayer = stagedPreviewPlayer,
            previewJob = stagedPreviewJob,
        )
        stagedRecordCh = null
        stagedJob = null
        stagedInjectJob = null
        stagedPreviewPlayer = null
        stagedPreviewJob = null
        return handles
    }

    private fun releaseDetachedStagedHandles(handles: DetachedStagedHandles) {
        handles.recordCh?.close()
        handles.stagedJob?.cancel()
        handles.injectJob?.cancel()
        handles.previewPlayer?.stopImmediately()
        handles.previewJob?.cancel()
    }

    private fun cancelStagedTransientWork() {
        val detached = synchronized(stagedLock) {
            detachStagedHandlesLocked()
        }
        releaseDetachedStagedHandles(detached)
    }

    private fun restoreStableStagedState() {
        synchronized(stagedLock) {
            val clip = stagedClip
            val stableState = when {
                clip == null -> StagedClipState.IDLE
                stagedLastStableState == StagedClipState.READY -> StagedClipState.READY
                else -> StagedClipState.DONE
            }
            stagedLastStableState = stableState
            val completedFlag = stableState == StagedClipState.DONE && stagedCompletedNaturally
            val settled = stagedRequestSeqCounter.get()
            _metrics.update {
                it.copy(
                    asrActive = false,
                    translatingActive = false,
                    ttsActive = false,
                    vadSpeaking = false,
                    stagedState = stableState,
                    stagedText = clip?.text.orEmpty(),
                    stagedTranslatedText = clip?.translatedText.orEmpty(),
                    stagedDurationMs = clip?.durationMs ?: 0,
                    stagedRemainingMs = if (stableState == StagedClipState.READY && clip != null) clip.durationMs else 0,
                    stagedRecordingMs = 0,
                    stagedHasClip = clip != null,
                    stagedClipId = clip?.clipId ?: 0L,
                    stagedSpeakerId = clip?.speakerId.orEmpty(),
                    stagedRequestSeq = maxOf(it.stagedRequestSeq, settled),
                    stagedSettledSeq = maxOf(it.stagedSettledSeq, settled),
                    stagedCompletedNaturally = completedFlag,
                )
            }
        }
    }

    // =========================================================================
    // 实时语音对话模式（SceneMode.REALTIME_CHAT）内部逻辑
    // =========================================================================

    private fun launchAsrTurn(
        settings: PhantomSettings,
        clauseQueue: Channel<QueuedClause>,
        speechQueue: Channel<StreamingSpeechTurn>,
    ): Channel<ByteArray> {
        val asrAudioCh = Channel<ByteArray>(capacity = 256)
        synchronized(activeAsrAudioChLock) {
            activeAsrAudioCh = asrAudioCh
        }
        val turnEpoch = configEpoch.get()
        val turnSeq = turnSeqCounter.incrementAndGet()
        val myTurnDone = CountDownLatch(1)
        val prevTurnDone = synchronized(turnOrderLock) {
            val prev = lastTurnDone
            lastTurnDone = myTurnDone
            prev
        }

        // 引擎分支 A：火山引擎豆包同声传译 2.0 端到端语音同传（流式分片直出 + 同代保序防倒播）
        if (settings.sceneMode == SceneMode.TRANSLATE &&
            settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        ) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured() &&
                liveInterpret2Engine is VolcLiveInterpret2Engine
            ) {
                myTurnDone.countDown()
                _metrics.update { it.copy(lastError = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key") }
                asrAudioCh.close()
                synchronized(activeAsrAudioChLock) {
                    if (activeAsrAudioCh === asrAudioCh) {
                        activeAsrAudioCh = null
                    }
                }
                return asrAudioCh
            }
            val startedAt = System.currentTimeMillis()
            val turnLastSpeechMs = AtomicLong(startedAt)
            latestAst2TurnSeq.set(turnSeq)
            ast2SentenceActive = true
            ast2SentenceAnchorMs = startedAt
            activeAst2LastSpeechMsRef = turnLastSpeechMs
            var jobRef: Job? = null
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                var latestTranslated = ""
                var firstTranslatedAt = 0L
                var sentenceEndedInTurn = false
                var currentAstTurn: StreamingSpeechTurn? = null
                var currentAstBytes = 0
                var orderAwaited = false
                // Per-sentence 独立释放令牌：同会话连续说多句时，前句入队即移交所有权给 StreamingSpeechTurn，
                // 绝不会因为共享单布尔位导致第 1 句开播提前清掉第 2 句的「正在生成语音…」态。
                var pendingAstSentenceRelease: (() -> Unit)? = null
                fun claimAstSentenceSynth() {
                    if (pendingAstSentenceRelease != null) return
                    if (!claimSynthesizingForEpoch(turnEpoch)) return
                    val released = java.util.concurrent.atomic.AtomicBoolean(false)
                    pendingAstSentenceRelease = {
                        if (released.compareAndSet(false, true)) {
                            releaseSynthesizingForEpoch(turnEpoch)
                        }
                    }
                }
                fun releasePendingAstSentenceSynth() {
                    val pending = pendingAstSentenceRelease
                    pendingAstSentenceRelease = null
                    pending?.invoke()
                }
                fun ensureAudioOrderReady(): Boolean {
                    if (!orderAwaited) {
                        orderAwaited = true
                        if (prevTurnDone != null && prevTurnDone.count > 0L) {
                            runCatching { prevTurnDone.await(SAME_EPOCH_ORDER_WAIT_MS, TimeUnit.MILLISECONDS) }
                        }
                    }
                    return turnEpoch == configEpoch.get() && claimOrCheckTurnOrder(turnSeq)
                }
                if (turnEpoch == configEpoch.get()) {
                    _metrics.update {
                        it.copy(
                            asrActive = true,
                            translatingActive = true,
                            lastError = "",
                        )
                    }
                }
                Log.i(TAG, "AST2_START epoch=$turnEpoch seq=$turnSeq ${settings.translationSourceLang}->${settings.translationTargetLang}")
                try {
                    val (ast2Src, ast2Tgt) = com.phantomvoice.app.translation.TranslationLanguages.resolveOutgoingPair(
                        settings.translationSourceLang,
                        settings.translationTargetLang,
                        TranslationEngineType.LIVE_INTERPRET_2,
                    )
                    liveInterpret2Engine.runSession(
                        sourceLang = ast2Src,
                        targetLang = ast2Tgt,
                        audioFrames16k = asrAudioCh,
                        mode = "s2s",
                        streamAudioChunks = false,
                        onSourceSubtitle = { src ->
                            if (turnEpoch != configEpoch.get() || src.isEmpty()) return@runSession
                            if (!claimOrCheckSubtitleOrder(turnSeq)) return@runSession
                            if (turnSeq == latestAst2TurnSeq.get() && !ast2SentenceActive) {
                                ast2SentenceActive = true
                                ast2SentenceAnchorMs = System.currentTimeMillis()
                                firstTranslatedAt = 0L
                            }
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            val clearOldTranslation = isNewSubtitleTurn || sentenceEndedInTurn
                            if (sentenceEndedInTurn) {
                                sentenceEndedInTurn = false
                            }
                            _metrics.update {
                                it.copy(
                                    liveSubtitle = src,
                                    lastTranslatedText = if (clearOldTranslation) "" else it.lastTranslatedText,
                                    asrActive = true,
                                    translatingActive = true,
                                )
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (turnEpoch != configEpoch.get() || tr.isEmpty()) return@runSession
                            if (!claimOrCheckSubtitleOrder(turnSeq)) return@runSession
                            if (turnSeq == latestAst2TurnSeq.get() && !ast2SentenceActive) {
                                ast2SentenceActive = true
                                ast2SentenceAnchorMs = System.currentTimeMillis()
                                firstTranslatedAt = 0L
                            }
                            sentenceEndedInTurn = false
                            lastSubtitleSourceTurnSeq.set(turnSeq)
                            latestTranslated = tr
                            if (firstTranslatedAt == 0L) {
                                firstTranslatedAt = System.currentTimeMillis()
                            }
                            if (currentAstTurn == null && modeFlow.value == VoiceMode.AI_CHANGE) {
                                claimAstSentenceSynth()
                            }
                            val anchor = if (turnSeq == latestAst2TurnSeq.get()) ast2SentenceAnchorMs else startedAt
                            _metrics.update {
                                it.copy(
                                    lastTranslatedText = tr,
                                    translatingActive = true,
                                    lastTranslationLatencyMs = (firstTranslatedAt - anchor).coerceAtLeast(1L),
                                )
                            }
                        },
                        onTranslatedAudio24k = { chunk24k ->
                            if (turnEpoch != configEpoch.get() || chunk24k.isEmpty()) return@runSession
                            if (!ensureAudioOrderReady()) {
                                releasePendingAstSentenceSynth()
                                return@runSession
                            }
                            if (modeFlow.value == VoiceMode.AI_CHANGE &&
                                settingsFlow.value.sceneMode == SceneMode.TRANSLATE
                            ) {
                                val remainingCap = (MAX_LIVE_SENTENCE_PCM_BYTES - currentAstBytes).coerceAtLeast(0)
                                if (remainingCap > 0) {
                                    val slice = if (chunk24k.size <= remainingCap) chunk24k else chunk24k.copyOf(remainingCap)
                                    val turn = currentAstTurn ?: run {
                                        val transferredRelease = pendingAstSentenceRelease.also {
                                            pendingAstSentenceRelease = null
                                        } ?: {}
                                        StreamingSpeechTurn(
                                            text = latestTranslated.ifBlank { _metrics.value.liveSubtitle },
                                            // 每回合独立记录说话停顿时刻，防止多回合并发时被后句时间戳覆写失真
                                            enqueuedAtMs = turnLastSpeechMs.get().coerceAtLeast(startedAt),
                                            epoch = turnEpoch,
                                            prebufferBytes = LIVE_FEED_CHUNK_BYTES,
                                            turnSeq = turnSeq,
                                            onPlaybackStarted = transferredRelease,
                                        ).also {
                                            currentAstTurn = it
                                            enqueueSpeechTurn(speechQueue, it)
                                        }
                                    }
                                    currentAstBytes += slice.size
                                    turn.chunks.trySend(slice)
                                }
                            } else {
                                releasePendingAstSentenceSynth()
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            releasePendingAstSentenceSynth()
                            currentAstTurn?.chunks?.close()
                            currentAstTurn = null
                            currentAstBytes = 0
                            firstTranslatedAt = 0L
                            sentenceEndedInTurn = true
                            if (turnEpoch != configEpoch.get()) return@runSession
                            // 仅最新 AST2 回合且当前不在说话时复位句活跃标记，避免前一句滞后尾包抬高正在说下句的 VAD 门限
                            if (turnSeq == latestAst2TurnSeq.get()) {
                                val speakingNow = _metrics.value.vadSpeaking
                                if (!speakingNow) {
                                    ast2SentenceActive = false
                                }
                                _metrics.update {
                                    it.copy(
                                        asrActive = it.vadSpeaking,
                                        translatingActive = false,
                                    )
                                }
                            }
                        },
                    )
                    Log.i(TAG, "AST2_DONE epoch=$turnEpoch seq=$turnSeq elapsedMs=${System.currentTimeMillis() - startedAt}")
                } catch (te: TimeoutCancellationException) {
                    Log.w(TAG, "AST2_TIMEOUT: ${te.message}")
                    if (turnEpoch == configEpoch.get() &&
                        turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                    ) {
                        _metrics.update { it.copy(lastError = "同声传译 2.0 超时") }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "AST2_ERR: ${t.message}")
                    if (turnEpoch == configEpoch.get() &&
                        turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                    ) {
                        _metrics.update { it.copy(lastError = t.message ?: "同声传译 2.0 失败") }
                    }
                } finally {
                    if (activeAst2LastSpeechMsRef === turnLastSpeechMs) {
                        activeAst2LastSpeechMsRef = null
                    }
                    releasePendingAstSentenceSynth()
                    myTurnDone.countDown()
                    jobRef?.let { activeAsrJobs.remove(it) }
                    currentAstTurn?.chunks?.close()
                    currentAstTurn = null
                    val stillActive = synchronized(activeAsrJobs) { activeAsrJobs.isNotEmpty() }
                    if (turnEpoch == configEpoch.get() && !stillActive) {
                        ast2SentenceActive = false
                        _metrics.update { it.copy(asrActive = false, translatingActive = false) }
                    }
                    synchronized(activeAsrAudioChLock) {
                        if (activeAsrAudioCh === asrAudioCh) {
                            activeAsrAudioCh = null
                        }
                    }
                }
            }
            jobRef = job
            activeAsrJobs.add(job)
            job.start()
            return asrAudioCh
        }

        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured() && asrStreamOverride == null) {
            myTurnDone.countDown()
            _metrics.update { it.copy(lastError = "请先在「设置 → 豆包语音服务」填入 API Key") }
            asrAudioCh.close()
            synchronized(activeAsrAudioChLock) {
                if (activeAsrAudioCh === asrAudioCh) {
                    activeAsrAudioCh = null
                }
            }
            return asrAudioCh
        }

        // 统一经 scheduleTtsPrewarm 预热 TTS 长连接，受 prewarmJob 生命周期管控避免与切场景竞争锁
        scheduleTtsPrewarm(settings)

        // 不阻塞等待上一轮 TTS；追踪全部并行 ASR 任务集合，先登记后启动，切模式/切语种时一次性精准失效并取消（修复 A3/B04）
        val startedAt = System.currentTimeMillis()
        val splitMode = when {
            settings.sceneMode == SceneMode.TRANSLATE -> ClauseSplitMode.STRONG_PUNCT_ONLY
            settings.realtimeIncrementalEnabled -> ClauseSplitMode.FULL_INCREMENTAL
            else -> ClauseSplitMode.NONE
        }
        var jobRef: Job? = null
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var orderAwaited = false
            if (turnEpoch == configEpoch.get()) {
                _metrics.update {
                    it.copy(
                        asrActive = true,
                        lastError = "",
                    )
                }
            }
            Log.i(TAG, "ASR_START epoch=$turnEpoch seq=$turnSeq endpointMs=${settings.endpointSilenceMs} splitMode=$splitMode scene=${settings.sceneMode}")
            try {
                val asrSourceLang = if (settings.sceneMode == SceneMode.TRANSLATE) {
                    settings.translationSourceLang
                } else {
                    "zh"
                }
                invokeAsrStream(
                    config = asrConfig,
                    audioFrames = asrAudioCh,
                    endpointSilenceMs = settings.endpointSilenceMs,
                    splitMode = splitMode,
                    sourceLang = asrSourceLang,
                    onPreview = { text ->
                        if (turnEpoch != configEpoch.get() || !claimOrCheckSubtitleOrder(turnSeq)) return@invokeAsrStream
                        val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                        val clearOldTranslation = isNewSubtitleTurn &&
                            settingsFlow.value.sceneMode == SceneMode.TRANSLATE &&
                            text.isNotBlank()
                        _metrics.update {
                            it.copy(
                                liveSubtitle = text,
                                lastTranslatedText = if (clearOldTranslation) "" else it.lastTranslatedText,
                            )
                        }
                    },
                    onDefiniteClause = { clause ->
                        if (turnEpoch != configEpoch.get()) return@invokeAsrStream
                        val trimmed = clause.trim()
                        if (trimmed.isNotEmpty()) {
                            if (!orderAwaited) {
                                orderAwaited = true
                                if (prevTurnDone != null && prevTurnDone.count > 0L) {
                                    runCatching { prevTurnDone.await(SAME_EPOCH_ORDER_WAIT_MS, TimeUnit.MILLISECONDS) }
                                }
                            }
                            if (turnEpoch != configEpoch.get() || !claimOrCheckTurnOrder(turnSeq)) return@invokeAsrStream
                            Log.i(TAG, "ASR_CLAUSE epoch=$turnEpoch seq=$turnSeq len=${trimmed.length} elapsedMs=${System.currentTimeMillis() - startedAt}")
                            val curSettings = settingsFlow.value
                            val translationJob = if (curSettings.sceneMode == SceneMode.TRANSLATE) {
                                if (!curSettings.arkTranslation.isConfigured() &&
                                    translationEngine is VolcArkTranslationEngine
                                ) {
                                    _metrics.update {
                                        it.copy(lastError = "请先在「设置 → 翻译引擎」填入火山方舟 API Key")
                                    }
                                    null
                                } else {
                                    // 异步并行发起翻译：捕获非取消异常于 Result 内，避免连带杀死协程作用域
                                    val req = TranslationRequest(
                                        text = trimmed,
                                        sourceLang = curSettings.translationSourceLang,
                                        targetLang = curSettings.translationTargetLang,
                                    )
                                    scope.async(Dispatchers.IO) {
                                        try {
                                            Result.success(translationEngine.translate(req))
                                        } catch (te: TimeoutCancellationException) {
                                            Result.failure(te)
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            Result.failure(t)
                                        }
                                    }
                                }
                            } else {
                                null
                            }
                            if (turnEpoch == configEpoch.get() &&
                                (curSettings.sceneMode != SceneMode.TRANSLATE || translationJob != null)
                            ) {
                                val queued = QueuedClause(trimmed, System.currentTimeMillis(), turnEpoch, translationJob)
                                if (!clauseQueue.trySend(queued).isSuccess) {
                                    clauseQueue.tryReceive().getOrNull()?.translationJob?.cancel()
                                    clauseQueue.trySend(queued)
                                }
                            } else {
                                translationJob?.cancel()
                            }
                        }
                    },
                )
                Log.i(TAG, "ASR_DONE epoch=$turnEpoch seq=$turnSeq elapsedMs=${System.currentTimeMillis() - startedAt}")
            } catch (te: TimeoutCancellationException) {
                Log.w(TAG, "ASR_TIMEOUT: ${te.message}")
                if (turnEpoch == configEpoch.get() &&
                    turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                ) {
                    _metrics.update { it.copy(lastError = "豆包识别超时") }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "ASR_ERR: ${t.message}")
                if (turnEpoch == configEpoch.get() &&
                    turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                ) {
                    _metrics.update { it.copy(lastError = t.message ?: "豆包识别失败") }
                }
            } finally {
                myTurnDone.countDown()
                jobRef?.let { activeAsrJobs.remove(it) }
                val stillActive = synchronized(activeAsrJobs) { activeAsrJobs.isNotEmpty() }
                if (turnEpoch == configEpoch.get() && !stillActive) {
                    _metrics.update { it.copy(asrActive = false) }
                }
                synchronized(activeAsrAudioChLock) {
                    if (activeAsrAudioCh === asrAudioCh) {
                        activeAsrAudioCh = null
                    }
                }
            }
        }
        jobRef = job
        activeAsrJobs.add(job)
        job.start()
        return asrAudioCh
    }

    private fun drainClauseQueue(queue: Channel<QueuedClause>) {
        while (true) {
            val popped = queue.tryReceive().getOrNull() ?: break
            popped.translationJob?.cancel()
        }
    }

    private fun enqueueSpeechTurn(queue: Channel<StreamingSpeechTurn>, turn: StreamingSpeechTurn) {
        if (queue.trySend(turn).isSuccess) {
            pendingPlaybackCount.incrementAndGet()
        } else {
            val evicted = queue.tryReceive().getOrNull()
            if (evicted != null) {
                evicted.chunks.close()
                evicted.onPlaybackStarted()
                decrementPendingPlaybackClamped()
            }
            if (queue.trySend(turn).isSuccess) {
                pendingPlaybackCount.incrementAndGet()
            } else {
                turn.chunks.close()
                turn.onPlaybackStarted()
            }
        }
    }

    private fun drainPlaybackQueue(queue: Channel<StreamingSpeechTurn>) {
        while (true) {
            val dropped = queue.tryReceive().getOrNull() ?: break
            dropped.chunks.close()
            dropped.onPlaybackStarted()
        }
        pendingPlaybackCount.set(0)
    }

    private fun abortAllAsrTurns() {
        ast2SentenceActive = false
        synchronized(activeAsrAudioChLock) {
            activeAsrAudioCh?.close()
            activeAsrAudioCh = null
        }
        val jobs = synchronized(activeAsrJobs) {
            val snapshot = activeAsrJobs.toList()
            activeAsrJobs.clear()
            snapshot
        }
        jobs.forEach { it.cancel() }
        _metrics.update { it.copy(asrActive = false, translatingActive = false, vadSpeaking = false) }
    }

    private fun updateVad(speaking: Boolean) {
        if (_metrics.value.vadSpeaking != speaking) {
            _metrics.update { it.copy(vadSpeaking = speaking) }
        }
    }

    /** 立即清空本地耳返输出缓冲（如拔出耳机防啸叫时调用）。 */
    fun flushMonitor() {
        monitorPlayer.flush()
    }

    fun stop() {
        startGeneration.incrementAndGet()
        synchronized(synthCountLock) {
            configEpoch.incrementAndGet()
            activeTtsSynthCount.set(0)
            _metrics.update { it.copy(synthesizingActive = false) }
        }
        activeAst2LastSpeechMsRef = null
        controlObserverJob?.cancel()
        controlObserverJob = null
        settingsObserverJob?.cancel()
        settingsObserverJob = null
        mainJob?.cancel()
        mainJob = null
        abortAllAsrTurns()
        cancelStagedTransientWork()
        ttsQueue?.let(::drainClauseQueue)
        ttsQueue?.close()
        ttsQueue = null
        playbackQueue?.let(::drainPlaybackQueue)
        playbackQueue?.close()
        playbackQueue = null
        activeTranslationJob?.cancel()
        activeTranslationJob = null
        activeTtsTurnJob?.cancel()
        activeTtsTurnJob = null
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        ttsWorkerJob?.cancel()
        ttsWorkerJob = null
        playbackWorkerJob?.cancel()
        playbackWorkerJob = null
        prewarmJob?.cancel()
        prewarmJob = null
        synchronized(stagedLock) {
            activeStagedOwnerSeq = stagedRequestSeqCounter.incrementAndGet()
            activeStagedRequestToken = ""
            activeInjectTargetUid = 0
            boundAutoInjectTargetUid = 0
        }
        ttsPool.close()
        monitorPlayer.release()
        val clip = stagedClip
        val stableState = when {
            clip == null -> StagedClipState.IDLE
            stagedLastStableState == StagedClipState.READY -> StagedClipState.READY
            else -> StagedClipState.DONE
        }
        stagedLastStableState = stableState
        _metrics.update {
            it.copy(
                ttsActive = false,
                synthesizingActive = false,
                asrActive = false,
                translatingActive = false,
                vadSpeaking = false,
                stagedState = stableState,
                stagedText = clip?.text.orEmpty(),
                stagedTranslatedText = clip?.translatedText.orEmpty(),
                stagedDurationMs = clip?.durationMs ?: 0,
                stagedRemainingMs = if (stableState == StagedClipState.READY && clip != null) clip.durationMs else 0,
                stagedRecordingMs = 0,
                stagedHasClip = clip != null,
                stagedClipId = clip?.clipId ?: 0L,
                stagedSpeakerId = clip?.speakerId.orEmpty(),
                stagedCompletedNaturally = if (stableState == StagedClipState.DONE && clip != null) stagedCompletedNaturally else false,
            )
        }
    }

    companion object {
        private const val TAG = "PhantomVoice.Pipe"
        private const val FRAME_MS = 20
        private const val PRE_ROLL_FRAMES = 20 // 400ms 前置回溯，确保绝不吞首字
        private const val START_SPEECH_FRAMES = 3 // 60ms 持续人声触发，兼顾首字响应与过滤咔嗒杂音
        private const val MAX_TURN_MS = 65_000L
        private const val VAD_SUSTAIN_HYSTERESIS = 0.65f // 开口后维持门限降至 65%，杜绝吞掉句尾轻声与英文清辅音
        private const val MIN_SUSTAIN_VAD_RMS = 100
        private const val FEEDBACK_THRESHOLD_MULTIPLIER = 1.75f
        private const val MIN_FEEDBACK_GUARD_RMS = 580

        // 录音发送与实时流式硬件时钟直驱常量（24kHz 单声道 16-bit PCM = 48,000 bytes/s）
        private const val PCM_24K_BYTES_PER_SEC = 24_000 * 2
        // 豆包 TTS 3.0 首包约 375ms (18,000B)，首包与第 2 包间常有 0.8~1.7s 生成空洞；450ms (21,600B) 刚好等第 2 包进入高速连吐再开播
        private const val LIVE_TTS3_PREBUFFER_BYTES = PCM_24K_BYTES_PER_SEC * 450 / 1000
        // 实时模式单次向音频桥/耳返喂送块上限（160ms = 7,680B，减少 Shizuku 管道与加锁频次；同传 2.0 整句收齐后以此粒度零额外等待连续直驱）
        private const val LIVE_FEED_CHUNK_BYTES = PCM_24K_BYTES_PER_SEC * 160 / 1000
        // 仅当领先下游实际播放超 2.5s 时轻微让步至 1.8s，防长连说撑爆 8s 环形缓冲；常规短句 0 软节拍延迟直驱硬件时钟
        private const val LIVE_MAX_LEAD_BUFFER_MS = 2_500L
        private const val LIVE_TARGET_LEAD_BUFFER_MS = 1_800L
        private const val LIVE_TAIL_DRAIN_MS = 180L
        private const val MAX_LIVE_SENTENCE_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 30 // 单句最长 30 秒
        private const val STAGED_CHUNK_MS = 40L
        private const val STAGED_CHUNK_BYTES_40MS = 1_920
        private const val STAGED_PREBUFFER_MS = 160L
        private const val STAGED_TAIL_DRAIN_MS = 240L
        private const val STAGED_DRAIN_WAIT_TIMEOUT_MS = 3_000L
        private const val MAX_STAGED_RECORD_MS = 55_000
        private const val MAX_STAGED_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 60 // 最长 60 秒语音条
        /** 同配置代次内相邻音频回合的有界等待上限：字幕已与音频解耦，仅在后句收齐音频后才额外等 2.0s，兼顾零丢句与卡死快速止损。 */
        internal const val SAME_EPOCH_ORDER_WAIT_MS = 2_000L
        /** R06/B01：后句已在排队时，对卡死不完整旧流每 250ms 轮询并最多等待 2.5s，避免旧流卡死阻塞新句播放。 */
        private const val LIVE_STALL_POLL_STEP_MS = 250L
        private const val LIVE_STALLED_TURN_TIMEOUT_MS = 2_500L

        /** C01：统一试听许可——仅当有缓存且处于 READY / DONE 稳定态时允许试听（防录制/灌入串音或合成中误播旧稿）。 */
        fun canPreviewStagedClip(state: StagedClipState, hasClip: Boolean): Boolean =
            hasClip && (state == StagedClipState.READY || state == StagedClipState.DONE)
    }
}
