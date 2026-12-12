package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.data.isLiveStreaming
import com.phantomvoice.app.doubao.ClauseSplitMode
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.doubao.DoubaoTtsConnectionPool
import com.phantomvoice.app.translation.RealtimeSpeechTranslationEngine
import com.phantomvoice.app.translation.TextTranslationEngine
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.TranslationResult
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    val ttsActive: Boolean = false,
    val lastTranslatedText: String = "",
    val lastTranslationLatencyMs: Long = 0L,
    val lastError: String = "",
    // 录音发送模式（SceneMode.RECORD_SEND）专属遥测
    val stagedState: StagedClipState = StagedClipState.IDLE,
    val stagedText: String = "",
    val stagedDurationMs: Int = 0,
    val stagedRemainingMs: Int = 0,
    val stagedRecordingMs: Int = 0,
    val stagedHasClip: Boolean = false,
)

private data class QueuedClause(
    val text: String,
    val enqueuedAtMs: Long,
    val translationJob: Deferred<TranslationResult>? = null,
)

private class StreamingSpeechTurn(
    val text: String,
    val enqueuedAtMs: Long,
    val chunks: Channel<ByteArray> = Channel(Channel.UNLIMITED),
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
    private val onStagedInjectComplete: () -> Unit = {},
    private val translationEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
) {
    private val _metrics = MutableStateFlow(PipelineMetrics())
    val metrics: StateFlow<PipelineMetrics> = _metrics.asStateFlow()

    private val monitorPlayer = LocalMonitorPlayer(
        isCommunicationMode = isCommunicationMode,
    )
    private val ttsPool = DoubaoTtsConnectionPool()
    private var mainJob: Job? = null
    private var ttsWorkerJob: Job? = null
    private var playbackWorkerJob: Job? = null
    @Volatile
    private var activeTtsTurnJob: Job? = null
    @Volatile
    private var activePlaybackJob: Job? = null
    @Volatile
    private var ast2SentenceActive: Boolean = false
    @Volatile
    private var ast2SentenceAnchorMs: Long = 0L
    private var activeAsrJob: Job? = null
    private var activeAsrAudioCh: Channel<ByteArray>? = null
    private var ttsQueue: Channel<QueuedClause>? = null
    private var playbackQueue: Channel<StreamingSpeechTurn>? = null
    private val pendingPlaybackCount = AtomicInteger(0)

    // ---- 录音发送模式（RECORD_SEND）状态 ----
    private val stagedLock = Any()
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
    private var stagedClipPcm24k: ByteArray? = null
    @Volatile
    private var stagedClipText: String = ""
    @Volatile
    private var stagedClipDurationMs: Int = 0
    @Volatile
    private var stagedRecordStartedAtMs: Long = 0L
    @Volatile
    private var stagedRecordHasSpeech: Boolean = false
    @Volatile
    private var stagedRecordSilenceFrames: Int = 0

    fun start(micFrames: ReceiveChannel<ByteArray>) {
        stop()
        val clauseQueue = Channel<QueuedClause>(capacity = 16)
        val speechQueue = Channel<StreamingSpeechTurn>(capacity = 8)
        pendingPlaybackCount.set(0)
        ttsQueue = clauseQueue
        playbackQueue = speechQueue

        // 若启动时处于实时对话或方舟翻译模式，提前异步预热豆包 3.0 双向流式 TTS 长连接
        val initSettings = settingsFlow.value
        val needsDoubaoTts = initSettings.sceneMode == SceneMode.REALTIME_CHAT ||
            (initSettings.sceneMode == SceneMode.TRANSLATE && initSettings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION)
        if (needsDoubaoTts && modeFlow.value == VoiceMode.AI_CHANGE) {
            scope.launch(Dispatchers.IO) {
                ttsPool.prewarm(initSettings.effectiveTtsConfig(), initSettings.speakerId)
            }
        }

        // Stage 2（流式合成生产者）：收到豆包 3.0 首批分片即实时推进 StreamingSpeechTurn，
        // 不再阻塞等整句 final 才开播；由 Stage 3 400ms 自适应起播水位吸收块间抖动，立省 400~1500ms 延迟！
        ttsWorkerJob = scope.launch(Dispatchers.IO) {
            for (item in clauseQueue) {
                if (modeFlow.value != VoiceMode.AI_CHANGE || !settingsFlow.value.sceneMode.isLiveStreaming()) {
                    item.translationJob?.cancel()
                    continue
                }
                val settings = settingsFlow.value
                val ttsConfig = settings.effectiveTtsConfig()
                if (!ttsConfig.isConfigured()) {
                    item.translationJob?.cancel()
                    _metrics.value = _metrics.value.copy(lastError = "请先在「设置」填入火山引擎 API Key")
                    continue
                }

                // 实时翻译模式下：等待已并行预取的译文（保序消费，上一句播报期间下一句已提前译完）
                val speakText = if (item.translationJob != null) {
                    _metrics.value = _metrics.value.copy(translatingActive = true, lastError = "")
                    val tr = try {
                        item.translationJob.await()
                    } catch (ce: CancellationException) {
                        _metrics.value = _metrics.value.copy(translatingActive = false)
                        if (modeFlow.value != VoiceMode.AI_CHANGE || settingsFlow.value.sceneMode != SceneMode.TRANSLATE) {
                            continue
                        } else {
                            throw ce
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "TRANSLATE_ERR: ${t.message}")
                        _metrics.value = _metrics.value.copy(
                            translatingActive = false,
                            lastError = t.message ?: "火山方舟翻译失败",
                        )
                        continue
                    }
                    _metrics.value = _metrics.value.copy(
                        translatingActive = false,
                        lastTranslatedText = tr.translatedText,
                        lastTranslationLatencyMs = tr.latencyMs,
                    )
                    Log.i(TAG, "TRANSLATE_DONE latencyMs=${tr.latencyMs} outChars=${tr.translatedText.length}")
                    tr.translatedText.trim()
                } else {
                    item.text
                }
                if (speakText.isEmpty()) continue
                if (modeFlow.value != VoiceMode.AI_CHANGE || !settingsFlow.value.sceneMode.isLiveStreaming()) {
                    continue
                }

                val streamTurn = StreamingSpeechTurn(
                    text = speakText,
                    enqueuedAtMs = item.enqueuedAtMs,
                )
                val synthStartedAt = System.currentTimeMillis()
                var lastChunkAt = synthStartedAt
                var chunkCount = 0
                var maxChunkGapMs = 0L
                var totalBytes = 0
                var turnEnqueued = false

                Log.i(TAG, "TTS_START chars=${speakText.length} speaker=${settings.speakerId} scene=${settings.sceneMode}")
                val turnJob = launch {
                    ttsPool.synthesizeStream(
                        config = ttsConfig,
                        speakerId = settings.speakerId,
                        text = speakText,
                        onAudio24k = { pcm24k ->
                            if (modeFlow.value != VoiceMode.AI_CHANGE ||
                                !settingsFlow.value.sceneMode.isLiveStreaming()
                            ) {
                                return@synthesizeStream
                            }
                            val remainingCap = (MAX_LIVE_SENTENCE_PCM_BYTES - totalBytes).coerceAtLeast(0)
                            if (remainingCap <= 0 || pcm24k.isEmpty()) return@synthesizeStream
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
                        },
                    )
                }
                activeTtsTurnJob = turnJob
                try {
                    turnJob.join()
                    val synthElapsed = (System.currentTimeMillis() - synthStartedAt).coerceAtLeast(1L)
                    Log.i(
                        TAG,
                        "TTS_STREAM_DONE bytes=$totalBytes chunks=$chunkCount maxGapMs=$maxChunkGapMs synthMs=$synthElapsed",
                    )
                } catch (ce: CancellationException) {
                    turnJob.cancel()
                    if (modeFlow.value != VoiceMode.AI_CHANGE ||
                        !settingsFlow.value.sceneMode.isLiveStreaming()
                    ) {
                        // 模式切换导致单句取消，继续保持 ttsWorker 存活
                    } else {
                        throw ce
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "TTS_ERR: ${t.message}")
                    _metrics.value = _metrics.value.copy(lastError = t.message ?: "豆包合成失败")
                } finally {
                    streamTurn.chunks.close()
                    if (activeTtsTurnJob === turnJob) activeTtsTurnJob = null
                }
            }
        }

        // Stage 3（流式自适应起播 + 40ms 节拍灌入消费者）：
        // - 攒满 400ms 防抖水位（或短句提前收尾）立即开播，后续分片边收边灌，兼顾低延迟与抗云端 300~500ms 抖动；
        // - 句尾不再死等 200ms 排空，下一句就绪即 0ms 续播，空窗满 200ms 自动复归待命态。
        playbackWorkerJob = scope.launch(Dispatchers.IO) {
            var ttsActiveNow = false
            while (true) {
                val nextRecv = if (ttsActiveNow) {
                    withTimeoutOrNull(LIVE_TAIL_DRAIN_MS) { speechQueue.receiveCatching() }
                        ?: run {
                            ttsActiveNow = false
                            _metrics.value = _metrics.value.copy(ttsActive = false)
                            speechQueue.receiveCatching()
                        }
                } else {
                    speechQueue.receiveCatching()
                }
                if (nextRecv.isClosed) break
                val turn = nextRecv.getOrNull() ?: continue
                pendingPlaybackCount.decrementAndGet().coerceAtLeast(0)
                if (modeFlow.value != VoiceMode.AI_CHANGE || !settingsFlow.value.sceneMode.isLiveStreaming()) {
                    turn.chunks.close()
                    if (ttsActiveNow) {
                        ttsActiveNow = false
                        _metrics.value = _metrics.value.copy(ttsActive = false)
                    }
                    continue
                }
                val playJob = launch {
                    val prebuf = ByteArrayOutputStream(LIVE_STREAM_PREBUFFER_BYTES * 2)
                    var streamEnded = false
                    while (prebuf.size() < LIVE_STREAM_PREBUFFER_BYTES) {
                        if (modeFlow.value != VoiceMode.AI_CHANGE ||
                            !settingsFlow.value.sceneMode.isLiveStreaming()
                        ) {
                            return@launch
                        }
                        val recv = turn.chunks.receiveCatching()
                        val chunk = recv.getOrNull()
                        if (chunk == null) {
                            streamEnded = true
                            break
                        }
                        if (chunk.isNotEmpty()) {
                            prebuf.write(chunk)
                        }
                    }
                    if (prebuf.size() == 0) return@launch

                    val latency = (System.currentTimeMillis() - turn.enqueuedAtMs).coerceAtLeast(1L)
                    ttsActiveNow = true
                    _metrics.value = _metrics.value.copy(
                        ttsActive = true,
                        lastSpokenClause = turn.text,
                        firstAudioLatencyMs = latency,
                        lastError = "",
                    )

                    var data = prebuf.toByteArray()
                    prebuf.reset()
                    var offset = 0
                    var startNs = System.nanoTime()
                    var chunkIndex = 0

                    fun compactAndAppend(incoming: ByteArray) {
                        val rem = data.size - offset
                        val merged = ByteArray(rem + incoming.size)
                        if (rem > 0) {
                            System.arraycopy(data, offset, merged, 0, rem)
                        }
                        System.arraycopy(incoming, 0, merged, rem, incoming.size)
                        data = merged
                        offset = 0
                    }

                    while (true) {
                        if (modeFlow.value != VoiceMode.AI_CHANGE ||
                            !settingsFlow.value.sceneMode.isLiveStreaming()
                        ) {
                            return@launch
                        }
                        // 非阻塞吸干所有已抵达分片，保持流式缓冲充盈
                        while (!streamEnded) {
                            val ready = turn.chunks.tryReceive()
                            val chunk = ready.getOrNull()
                            if (chunk != null) {
                                if (chunk.isNotEmpty()) compactAndAppend(chunk)
                            } else {
                                if (ready.isClosed) streamEnded = true
                                break
                            }
                        }

                        while (!streamEnded && (data.size - offset) < STAGED_CHUNK_BYTES_40MS) {
                            val waitStartNs = System.nanoTime()
                            val res = turn.chunks.receiveCatching()
                            val waitedMs = (System.nanoTime() - waitStartNs) / 1_000_000L
                            val chunk = res.getOrNull()
                            if (chunk == null) {
                                streamEnded = true
                                break
                            }
                            if (chunk.isNotEmpty()) {
                                compactAndAppend(chunk)
                            }
                            if (waitedMs > 250L) {
                                // 极端网络停顿后重新锚定节拍，防止瞬时灌洪
                                startNs = System.nanoTime()
                                chunkIndex = 0
                            }
                        }

                        val remaining = data.size - offset
                        if (remaining <= 0) break

                        val sendLen = if (remaining >= STAGED_CHUNK_BYTES_40MS) {
                            STAGED_CHUNK_BYTES_40MS
                        } else {
                            remaining and 1.inv()
                        }
                        if (sendLen <= 0) break

                        val slice = data.copyOfRange(offset, offset + sendLen)
                        offset += sendLen
                        onInject24k(slice)
                        // 实时对话 / 实时翻译的硬件级防回声兜底：未连耳机绝不往扬声器回放实时耳返
                        if (settingsFlow.value.localMonitorEnabled && headsetConnectedFlow.value) {
                            monitorPlayer.write24kMono(slice)
                        }
                        chunkIndex++

                        val targetElapsedMs = (chunkIndex * STAGED_CHUNK_MS) - LIVE_PREBUFFER_MS
                        if (targetElapsedMs > 0) {
                            val actualElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            val sleepMs = targetElapsedMs - actualElapsedMs
                            if (sleepMs > 0) {
                                delay(sleepMs)
                            }
                        }
                    }
                }
                activePlaybackJob = playJob
                try {
                    playJob.join()
                } catch (ce: CancellationException) {
                    playJob.cancel()
                    turn.chunks.close()
                    if (modeFlow.value != VoiceMode.AI_CHANGE ||
                        !settingsFlow.value.sceneMode.isLiveStreaming()
                    ) {
                        ttsActiveNow = false
                        _metrics.value = _metrics.value.copy(ttsActive = false)
                    } else {
                        throw ce
                    }
                } finally {
                    if (activePlaybackJob === playJob) activePlaybackJob = null
                }
            }
        }

        mainJob = scope.launch(Dispatchers.IO) {
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES)
            var lastMode = modeFlow.value
            var lastScene = settingsFlow.value.sceneMode
            var lastTranslationEngine = settingsFlow.value.translationEngine
            var lastAst2Sig = "${settingsFlow.value.translationSourceLang}|${settingsFlow.value.translationTargetLang}|${settingsFlow.value.liveInterpret2.denoise}"
            var consecutiveSpeechFrames = 0
            var consecutiveSilenceFrames = 0
            var turnStartedAtMs = 0L
            var stagedTimerTick = 0

            try {
                for (frame in micFrames) {
                    val mode = modeFlow.value
                    val settings = settingsFlow.value
                    val scene = settings.sceneMode
                    val trEngine = settings.translationEngine
                    val ast2Sig = "${settings.translationSourceLang}|${settings.translationTargetLang}|${settings.liveInterpret2.denoise}"
                    val ast2ParamsChanged = scene == SceneMode.TRANSLATE &&
                        trEngine == TranslationEngineType.LIVE_INTERPRET_2 &&
                        ast2Sig != lastAst2Sig

                    if (mode != lastMode ||
                        scene != lastScene ||
                        (scene == SceneMode.TRANSLATE && trEngine != lastTranslationEngine) ||
                        ast2ParamsChanged
                    ) {
                        lastMode = mode
                        lastScene = scene
                        lastTranslationEngine = trEngine
                        lastAst2Sig = ast2Sig
                        abortActiveAsr()
                        activeTtsTurnJob?.cancel()
                        activePlaybackJob?.cancel()
                        cancelStagedTransientWork()
                        drainClauseQueue(clauseQueue)
                        drainPlaybackQueue(speechQueue)
                        onClearQueue()
                        monitorPlayer.flush()
                        preRoll.clear()
                        consecutiveSpeechFrames = 0
                        consecutiveSilenceFrames = 0
                        stagedTimerTick = 0
                        _metrics.value = _metrics.value.copy(
                            ttsActive = false,
                            translatingActive = false,
                            lastTranslatedText = "",
                            lastError = "",
                        )
                        val shouldPrewarmTts = scene == SceneMode.REALTIME_CHAT ||
                            (scene == SceneMode.TRANSLATE && trEngine == TranslationEngineType.ARK_SEED_TRANSLATION)
                        if (shouldPrewarmTts && mode == VoiceMode.AI_CHANGE) {
                            scope.launch(Dispatchers.IO) {
                                ttsPool.prewarm(settings.effectiveTtsConfig(), settings.speakerId)
                            }
                        }
                    }

                    when (mode) {
                        VoiceMode.MUTE -> {
                            updateVad(false)
                            continue
                        }
                        VoiceMode.PASSTHROUGH -> {
                            updateVad(false)
                            onInject16k(frame)
                            continue
                        }
                        VoiceMode.AI_CHANGE -> Unit
                    }

                    val rms = PcmMath.computeRmsPcm16Le(frame)
                    val sustainThreshold = maxOf(
                        (settings.vadRmsThreshold * VAD_SUSTAIN_HYSTERESIS).toInt(),
                        MIN_SUSTAIN_VAD_RMS,
                    )
                    val isSpeechSustain = rms >= sustainThreshold

                    // ---- 场景 A：录音发送模式（微信/QQ 语音条）----
                    if (scene == SceneMode.RECORD_SEND) {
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
                                _metrics.value = _metrics.value.copy(stagedRecordingMs = elapsedMs)
                            }
                            // 说完后停顿 >= 1.6s 自动收尾合成，或达到 55s 上限自动收尾
                            val autoFinishSilenceFrames = (maxOf(settings.endpointSilenceMs + 1000, 1600) / FRAME_MS)
                            val reachedSilenceEnd = stagedRecordHasSpeech && stagedRecordSilenceFrames >= autoFinishSilenceFrames
                            val reachedMaxLen = elapsedMs >= MAX_STAGED_RECORD_MS
                            if (reachedSilenceEnd || reachedMaxLen) {
                                Log.i(TAG, "STAGED_RECORD_AUTO_END elapsedMs=$elapsedMs silenceFrames=$stagedRecordSilenceFrames")
                                finishRecordClip()
                            }
                        } else {
                            updateVad(false)
                        }
                        continue
                    }

                    // ---- 场景 B：实时语音对话 / 实时翻译模式 ----
                    // 外放防回声自激门控：未戴耳机时仅在【对方语音正从扬声器外放】或【本地播放器真的在出声】期间适度抬高开麦门限；
                    // 自己向虚拟麦 r_submix 注入 AI 变声（ttsActive）不会从本机扬声器播音，绝不借此锁死自己的物理麦！
                    val onSpeaker = !headsetConnectedFlow.value
                    val localSpeakerPlaying = monitorPlayer.isCurrentlyPlaying()
                    val remoteOutputtingOnSpeaker = onSpeaker && isRemoteSpeaking()
                    val startThreshold = if (onSpeaker && (localSpeakerPlaying || remoteOutputtingOnSpeaker)) {
                        maxOf((settings.vadRmsThreshold * FEEDBACK_THRESHOLD_MULTIPLIER).toInt(), MIN_FEEDBACK_GUARD_RMS)
                    } else {
                        settings.vadRmsThreshold
                    }
                    val isSpeechForStart = rms >= startThreshold

                    if (activeAsrAudioCh == null) {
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
                        activeAsrAudioCh?.trySend(frame)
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
                            if (isAst2Session && !ast2SentenceActive) {
                                ast2SentenceActive = true
                                ast2SentenceAnchorMs = System.currentTimeMillis()
                                _metrics.value = _metrics.value.copy(
                                    asrActive = true,
                                    translatingActive = true,
                                )
                            }
                            consecutiveSilenceFrames = 0
                            updateVad(true)
                        } else {
                            consecutiveSilenceFrames++
                            updateVad(false)
                            if (isAst2Session && !ast2SentenceActive &&
                                (_metrics.value.asrActive || _metrics.value.translatingActive)
                            ) {
                                _metrics.value = _metrics.value.copy(
                                    asrActive = false,
                                    translatingActive = false,
                                )
                            }
                        }

                        // 同声传译 2.0 保留 3 秒热对话尾窗（连续交流 0 握手且原声复刻稳定，超时立即关流止费）
                        val silenceCloseFrames = if (isAst2Session) {
                            (AST2_WARM_TAIL_MS / FRAME_MS).toInt()
                        } else {
                            ((settings.endpointSilenceMs + 250) / FRAME_MS).coerceAtLeast(22)
                        }
                        val elapsedMs = System.currentTimeMillis() - turnStartedAtMs
                        if (consecutiveSilenceFrames >= silenceCloseFrames || elapsedMs >= MAX_TURN_MS) {
                            Log.i(TAG, "VAD_END elapsedMs=$elapsedMs silenceFrames=$consecutiveSilenceFrames ast2=$isAst2Session")
                            activeAsrAudioCh?.close()
                            activeAsrAudioCh = null
                            consecutiveSilenceFrames = 0
                            preRoll.clear()
                        }
                    }
                }
            } finally {
                abortActiveAsr()
                cancelStagedTransientWork()
                clauseQueue.close()
                speechQueue.close()
                monitorPlayer.release()
            }
        }
    }

    // =========================================================================
    // 录音发送模式（SceneMode.RECORD_SEND）对外控制接口
    // =========================================================================

    /** 开始录制一段待发送的变声语音条（先完整识别与合成缓存，再 0ms 灌入微信/QQ）。 */
    fun startRecordClip() {
        if (modeFlow.value != VoiceMode.AI_CHANGE) {
            _metrics.value = _metrics.value.copy(lastError = "当前处于原声/闭麦模式，请切回 AI 变声后再录制")
            return
        }
        val settings = settingsFlow.value
        val asrConfig = settings.effectiveAsrConfig()
        val ttsConfig = settings.effectiveTtsConfig()
        if (!asrConfig.isConfigured() || !ttsConfig.isConfigured()) {
            _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」填入火山引擎 API Key")
            return
        }
        cancelStagedTransientWork()
        onClearQueue()
        monitorPlayer.flush()

        val ch = Channel<ByteArray>(capacity = 512)
        synchronized(stagedLock) {
            stagedRecordCh = ch
            stagedRecordStartedAtMs = System.currentTimeMillis()
            stagedRecordHasSpeech = false
            stagedRecordSilenceFrames = 0
        }
        _metrics.value = _metrics.value.copy(
            stagedState = StagedClipState.RECORDING,
            stagedRecordingMs = 0,
            asrActive = true,
            liveSubtitle = "",
            lastError = "",
        )
        Log.i(TAG, "STAGED_RECORD_START")

        stagedJob = scope.launch(Dispatchers.IO) {
            val clauses = ArrayList<String>()
            var latestPreview = ""
            try {
                DoubaoStreamingClients.runAsrStream(
                    config = asrConfig,
                    audioFrames = ch,
                    endpointSilenceMs = maxOf(settings.endpointSilenceMs, 1200),
                    splitMode = ClauseSplitMode.NONE,
                    onPreview = { text ->
                        val cleaned = text.trim()
                        if (cleaned.isNotEmpty()) {
                            latestPreview = cleaned
                            _metrics.value = _metrics.value.copy(
                                liveSubtitle = cleaned,
                                stagedText = cleaned,
                            )
                        }
                    },
                    onDefiniteClause = { clause ->
                        val cleaned = clause.trim()
                        if (cleaned.isNotEmpty()) {
                            clauses.add(cleaned)
                            val joined = clauses.joinToString("")
                            _metrics.value = _metrics.value.copy(
                                liveSubtitle = joined,
                                stagedText = joined,
                            )
                        }
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "STAGED_ASR_ERR: ${t.message}")
                _metrics.value = _metrics.value.copy(
                    asrActive = false,
                    lastError = t.message ?: "录音识别失败",
                    stagedState = if (stagedClipPcm24k != null) StagedClipState.READY else StagedClipState.IDLE,
                )
                return@launch
            } finally {
                synchronized(stagedLock) {
                    if (stagedRecordCh === ch) {
                        stagedRecordCh = null
                    }
                }
                _metrics.value = _metrics.value.copy(asrActive = false, vadSpeaking = false)
            }

            val finalText = clauses.joinToString("").trim().ifEmpty { latestPreview.trim() }
            if (finalText.isEmpty()) {
                Log.i(TAG, "STAGED_RECORD_EMPTY")
                _metrics.value = _metrics.value.copy(
                    lastError = "未识别到人声，请重试",
                    stagedState = if (stagedClipPcm24k != null) StagedClipState.READY else StagedClipState.IDLE,
                )
                return@launch
            }
            synthesizeAndStageLocked(finalText)
        }
    }

    /** 立即结束当前预录，马上送豆包合成变声语音条。 */
    fun finishRecordClip() {
        synchronized(stagedLock) {
            stagedRecordCh?.close()
            stagedRecordCh = null
        }
    }

    /** 取消当前预录/合成/灌入动作，若此前已有缓存片段则恢复为 READY。 */
    fun cancelRecordOrInject() {
        cancelStagedTransientWork()
        onClearQueue()
        monitorPlayer.flush()
        restoreIdleOrReadyState()
    }

    /** 文字直转语音条（或对识别文本改字后重新合成），可直接用于微信语音条灌入，也供后续 MCP `speak_text` 复用。 */
    fun synthesizeTextClip(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            _metrics.value = _metrics.value.copy(lastError = "请输入要合成的文字")
            return
        }
        val ttsConfig = settingsFlow.value.effectiveTtsConfig()
        if (!ttsConfig.isConfigured()) {
            _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」填入火山引擎 API Key")
            return
        }
        cancelStagedTransientWork()
        onClearQueue()
        monitorPlayer.flush()
        stagedJob = scope.launch(Dispatchers.IO) {
            synthesizeAndStageLocked(cleaned)
        }
    }

    /** 仅在本地耳机/扬声器平滑试听当前缓存好的变声片段，不向目标 App 灌入。 */
    fun previewStagedClip() {
        val pcm = stagedClipPcm24k ?: return
        stagedPreviewPlayer?.stopImmediately()
        stagedPreviewPlayer = null
        stagedPreviewJob?.cancel()
        monitorPlayer.flush()
        val player = SmoothPreviewPlayer()
        stagedPreviewPlayer = player
        stagedPreviewJob = scope.launch(Dispatchers.IO) {
            try {
                player.playPcm24kMono(pcm)
            } finally {
                player.stopImmediately()
                if (stagedPreviewPlayer === player) {
                    stagedPreviewPlayer = null
                }
            }
        }
    }

    /** 将已灌完（DONE）的缓存片段重新置为 READY，支持一键再发一条同样的话。 */
    fun rearmStagedClip() {
        val pcm = stagedClipPcm24k ?: return
        val dur = stagedClipDurationMs.coerceAtLeast(1)
        _metrics.value = _metrics.value.copy(
            stagedState = StagedClipState.READY,
            stagedText = stagedClipText,
            stagedDurationMs = dur,
            stagedRemainingMs = dur,
            stagedHasClip = pcm.isNotEmpty(),
            lastError = "",
        )
    }

    /** 清空当前缓存的变声语音条。 */
    fun clearStagedClip() {
        cancelStagedTransientWork()
        onClearQueue()
        monitorPlayer.flush()
        stagedClipPcm24k = null
        stagedClipText = ""
        stagedClipDurationMs = 0
        _metrics.value = _metrics.value.copy(
            stagedState = StagedClipState.IDLE,
            stagedText = "",
            stagedDurationMs = 0,
            stagedRemainingMs = 0,
            stagedRecordingMs = 0,
            stagedHasClip = false,
            lastError = "",
        )
    }

    /** 开始将缓存好的变声语音条按实时节拍 0ms 灌入 `r_submix`。 */
    fun startInjectStagedClip(triggeredByTargetApp: Boolean = false) {
        if (modeFlow.value != VoiceMode.AI_CHANGE) return
        val pcm = stagedClipPcm24k ?: return
        if (pcm.isEmpty()) return
        if (_metrics.value.stagedState == StagedClipState.INJECTING) return

        stagedPreviewPlayer?.stopImmediately()
        stagedPreviewPlayer = null
        stagedPreviewJob?.cancel()
        stagedInjectJob?.cancel()
        monitorPlayer.flush()
        onClearQueue()

        val totalMs = stagedClipDurationMs.coerceAtLeast(100)
        Log.i(TAG, "STAGED_INJECT_START bytes=${pcm.size} totalMs=$totalMs auto=$triggeredByTargetApp")

        _metrics.value = _metrics.value.copy(
            stagedState = StagedClipState.INJECTING,
            stagedRemainingMs = totalMs,
            ttsActive = true,
            lastError = "",
        )

        stagedInjectJob = scope.launch(Dispatchers.IO) {
            try {
                val startNs = System.nanoTime()
                var offset = 0
                var chunkIndex = 0
                while (offset < pcm.size) {
                    if (modeFlow.value != VoiceMode.AI_CHANGE ||
                        settingsFlow.value.sceneMode != SceneMode.RECORD_SEND
                    ) {
                        onClearQueue()
                        monitorPlayer.flush()
                        restoreIdleOrReadyState()
                        return@launch
                    }
                    val end = minOf(offset + STAGED_CHUNK_BYTES_40MS, pcm.size)
                    val chunk = pcm.copyOfRange(offset, end)
                    onInject24k(chunk)
                    if (settingsFlow.value.localMonitorEnabled) {
                        monitorPlayer.write24kMono(chunk)
                    }
                    offset = end
                    chunkIndex++

                    val sentMs = (offset.toLong() * 1000L / PCM_24K_BYTES_PER_SEC).toInt()
                    val remaining = (totalMs - sentMs).coerceAtLeast(0)
                    if (chunkIndex % 3 == 0 || offset >= pcm.size) {
                        _metrics.value = _metrics.value.copy(stagedRemainingMs = remaining)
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

                // 等待子进程环形缓冲内残余 ~160ms 音频完全播完进目标 App
                delay(STAGED_TAIL_DRAIN_MS)
                Log.i(TAG, "STAGED_INJECT_DONE totalMs=$totalMs")
                _metrics.value = _metrics.value.copy(
                    stagedState = StagedClipState.DONE,
                    stagedRemainingMs = 0,
                    ttsActive = false,
                )
                onStagedInjectComplete()
            } catch (ce: CancellationException) {
                onClearQueue()
                monitorPlayer.flush()
                throw ce
            } finally {
                _metrics.value = _metrics.value.copy(ttsActive = false)
            }
        }
    }

    /** 停止正在进行的灌入；若 `rearmForRetry=true`（如微信上滑取消录音），自动回退 READY 保留本条。 */
    fun stopInjectStagedClip(rearmForRetry: Boolean) {
        stagedInjectJob?.cancel()
        stagedInjectJob = null
        onClearQueue()
        monitorPlayer.flush()
        val hasClip = stagedClipPcm24k != null
        _metrics.value = _metrics.value.copy(
            ttsActive = false,
            stagedState = when {
                rearmForRetry && hasClip -> StagedClipState.READY
                hasClip -> StagedClipState.DONE
                else -> StagedClipState.IDLE
            },
            stagedRemainingMs = if (rearmForRetry && hasClip) stagedClipDurationMs else 0,
        )
    }

    /** 响应子进程感知到的白名单目标 App 录音状态变化（零 Hook `AudioRecordingCallback`）。 */
    fun onTargetRecordingChanged(recording: Boolean) {
        val settings = settingsFlow.value
        if (settings.sceneMode != SceneMode.RECORD_SEND) return
        if (modeFlow.value != VoiceMode.AI_CHANGE) return

        val curState = _metrics.value.stagedState
        if (recording) {
            if (curState == StagedClipState.READY) {
                startInjectStagedClip(triggeredByTargetApp = true)
            }
        } else {
            // 若用户中途提前松手/上滑取消且剩余超过 400ms，立即停止灌入并保留片段以便重发
            if (curState == StagedClipState.INJECTING && _metrics.value.stagedRemainingMs > 400) {
                Log.i(TAG, "STAGED_INJECT_ABORTED_EARLY remainingMs=${_metrics.value.stagedRemainingMs}")
                stopInjectStagedClip(rearmForRetry = true)
            }
        }
    }

    private suspend fun synthesizeAndStageLocked(text: String) {
        val settings = settingsFlow.value
        val ttsConfig = settings.effectiveTtsConfig()
        val startAt = System.currentTimeMillis()
        var firstChunkMs = 0L
        val buffer = ByteArrayOutputStream(96 * 1024)

        _metrics.value = _metrics.value.copy(
            stagedState = StagedClipState.SYNTHESIZING,
            stagedText = text,
            liveSubtitle = text,
            ttsActive = true,
            lastError = "",
        )
        Log.i(TAG, "STAGED_TTS_START chars=${text.length} speaker=${settings.speakerId}")

        try {
            ttsPool.synthesizeStream(
                config = ttsConfig,
                speakerId = settings.speakerId,
                text = text,
                onAudio24k = { chunk ->
                    if (firstChunkMs == 0L) {
                        firstChunkMs = (System.currentTimeMillis() - startAt).coerceAtLeast(1L)
                        _metrics.value = _metrics.value.copy(firstAudioLatencyMs = firstChunkMs)
                    }
                    if (buffer.size() + chunk.size <= MAX_STAGED_PCM_BYTES) {
                        buffer.write(chunk)
                    }
                },
            )
            val pcm = buffer.toByteArray()
            if (pcm.isEmpty()) {
                _metrics.value = _metrics.value.copy(
                    ttsActive = false,
                    lastError = "豆包未返回音频，请核对音色 ID",
                    stagedState = if (stagedClipPcm24k != null) StagedClipState.READY else StagedClipState.IDLE,
                )
                return
            }
            val durationMs = (pcm.size.toLong() * 1000L / PCM_24K_BYTES_PER_SEC).toInt().coerceAtLeast(100)
            stagedClipPcm24k = pcm
            stagedClipText = text
            stagedClipDurationMs = durationMs
            Log.i(TAG, "STAGED_TTS_READY bytes=${pcm.size} durationMs=$durationMs firstMs=$firstChunkMs")
            _metrics.value = _metrics.value.copy(
                ttsActive = false,
                lastSpokenClause = text,
                stagedState = StagedClipState.READY,
                stagedText = text,
                stagedDurationMs = durationMs,
                stagedRemainingMs = durationMs,
                stagedHasClip = true,
                lastError = "",
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "STAGED_TTS_ERR: ${t.message}")
            _metrics.value = _metrics.value.copy(
                ttsActive = false,
                lastError = t.message ?: "豆包合成失败",
                stagedState = if (stagedClipPcm24k != null) StagedClipState.READY else StagedClipState.IDLE,
            )
        } finally {
            _metrics.value = _metrics.value.copy(ttsActive = false)
        }
    }

    private fun cancelStagedTransientWork() {
        synchronized(stagedLock) {
            stagedRecordCh?.close()
            stagedRecordCh = null
        }
        stagedJob?.cancel()
        stagedJob = null
        stagedInjectJob?.cancel()
        stagedInjectJob = null
        stagedPreviewPlayer?.stopImmediately()
        stagedPreviewPlayer = null
        stagedPreviewJob?.cancel()
        stagedPreviewJob = null
    }

    private fun restoreIdleOrReadyState() {
        val hasClip = stagedClipPcm24k != null
        _metrics.value = _metrics.value.copy(
            asrActive = false,
            ttsActive = false,
            vadSpeaking = false,
            stagedState = if (hasClip) StagedClipState.READY else StagedClipState.IDLE,
            stagedRemainingMs = if (hasClip) stagedClipDurationMs else 0,
            stagedRecordingMs = 0,
            stagedHasClip = hasClip,
        )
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
        activeAsrAudioCh = asrAudioCh

        // 引擎分支 A：火山引擎豆包同声传译 2.0 端到端语音同传（流式分片直出 + 400ms 自适应起播 + 4s 热会话）
        if (settings.sceneMode == SceneMode.TRANSLATE &&
            settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        ) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured()) {
                _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key")
                asrAudioCh.close()
                activeAsrAudioCh = null
                return asrAudioCh
            }
            val startedAt = System.currentTimeMillis()
            ast2SentenceActive = true
            ast2SentenceAnchorMs = startedAt
            activeAsrJob = scope.launch(Dispatchers.IO) {
                var latestTranslated = ""
                var firstTranslatedAt = 0L
                var currentAstTurn: StreamingSpeechTurn? = null
                var currentAstBytes = 0
                _metrics.value = _metrics.value.copy(
                    asrActive = true,
                    translatingActive = true,
                    lastTranslatedText = "",
                    lastError = "",
                )
                Log.i(TAG, "AST2_START ${settings.translationSourceLang}->${settings.translationTargetLang}")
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
                        streamAudioChunks = true,
                        onSourceSubtitle = { src ->
                            if (src.isNotEmpty()) {
                                if (!ast2SentenceActive) {
                                    ast2SentenceActive = true
                                    ast2SentenceAnchorMs = System.currentTimeMillis()
                                    firstTranslatedAt = 0L
                                }
                                _metrics.value = _metrics.value.copy(
                                    liveSubtitle = src,
                                    asrActive = true,
                                    translatingActive = true,
                                )
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (tr.isNotEmpty()) {
                                if (!ast2SentenceActive) {
                                    ast2SentenceActive = true
                                    ast2SentenceAnchorMs = System.currentTimeMillis()
                                    firstTranslatedAt = 0L
                                }
                                latestTranslated = tr
                                if (firstTranslatedAt == 0L) {
                                    firstTranslatedAt = System.currentTimeMillis()
                                }
                                _metrics.value = _metrics.value.copy(
                                    lastTranslatedText = tr,
                                    translatingActive = true,
                                    lastTranslationLatencyMs = (firstTranslatedAt - ast2SentenceAnchorMs).coerceAtLeast(1L),
                                )
                            }
                        },
                        onTranslatedAudio24k = { chunk24k ->
                            if (chunk24k.isNotEmpty() &&
                                modeFlow.value == VoiceMode.AI_CHANGE &&
                                settingsFlow.value.sceneMode == SceneMode.TRANSLATE
                            ) {
                                val remainingCap = (MAX_LIVE_SENTENCE_PCM_BYTES - currentAstBytes).coerceAtLeast(0)
                                if (remainingCap > 0) {
                                    val slice = if (chunk24k.size <= remainingCap) chunk24k else chunk24k.copyOf(remainingCap)
                                    val turn = currentAstTurn ?: StreamingSpeechTurn(
                                        text = latestTranslated.ifBlank { _metrics.value.liveSubtitle },
                                        enqueuedAtMs = ast2SentenceAnchorMs,
                                    ).also {
                                        currentAstTurn = it
                                        enqueueSpeechTurn(speechQueue, it)
                                    }
                                    currentAstBytes += slice.size
                                    turn.chunks.trySend(slice)
                                }
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            currentAstTurn?.chunks?.close()
                            currentAstTurn = null
                            currentAstBytes = 0
                            firstTranslatedAt = 0L
                            // 句末立即切回热保活静默态：避免 3 秒热尾窗期间悬浮球死挂「翻译中」
                            ast2SentenceActive = false
                            _metrics.value = _metrics.value.copy(
                                asrActive = _metrics.value.vadSpeaking,
                                translatingActive = false,
                            )
                        },
                    )
                    Log.i(TAG, "AST2_DONE elapsedMs=${System.currentTimeMillis() - startedAt}")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "AST2_ERR: ${t.message}")
                    _metrics.value = _metrics.value.copy(lastError = t.message ?: "同声传译 2.0 失败")
                } finally {
                    ast2SentenceActive = false
                    currentAstTurn?.chunks?.close()
                    currentAstTurn = null
                    _metrics.value = _metrics.value.copy(asrActive = false, translatingActive = false)
                    if (activeAsrAudioCh === asrAudioCh) {
                        activeAsrAudioCh = null
                    }
                }
            }
            return asrAudioCh
        }

        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured()) {
            _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」填入 API Key")
            asrAudioCh.close()
            activeAsrAudioCh = null
            return asrAudioCh
        }

        // 同步在后台预热 TTS 长连接，等首句识别出炉时直接零握手开合
        scope.launch(Dispatchers.IO) {
            ttsPool.prewarm(settings.effectiveTtsConfig(), settings.speakerId)
        }

        // 不阻塞等待上一轮 TTS；若上一轮旧 ASR 仍在收尾，让其自行在 3.5s 看门狗内结束，本轮立刻并行启动
        val startedAt = System.currentTimeMillis()
        // 实时对话启用全量增量分句；实时翻译启用「仅句末强标点」安全切分，连说多句提前译且绝不切碎外语从句
        val splitMode = when {
            settings.sceneMode == SceneMode.TRANSLATE -> ClauseSplitMode.STRONG_PUNCT_ONLY
            settings.realtimeIncrementalEnabled -> ClauseSplitMode.FULL_INCREMENTAL
            else -> ClauseSplitMode.NONE
        }
        activeAsrJob = scope.launch(Dispatchers.IO) {
            _metrics.value = _metrics.value.copy(
                asrActive = true,
                lastTranslatedText = if (settings.sceneMode == SceneMode.TRANSLATE) "" else _metrics.value.lastTranslatedText,
                lastError = "",
            )
            Log.i(TAG, "ASR_START endpointMs=${settings.endpointSilenceMs} splitMode=$splitMode scene=${settings.sceneMode}")
            try {
                DoubaoStreamingClients.runAsrStream(
                    config = asrConfig,
                    audioFrames = asrAudioCh,
                    endpointSilenceMs = settings.endpointSilenceMs,
                    splitMode = splitMode,
                    onPreview = { text ->
                        _metrics.value = _metrics.value.copy(liveSubtitle = text)
                    },
                    onDefiniteClause = { clause ->
                        val trimmed = clause.trim()
                        if (trimmed.isNotEmpty()) {
                            Log.i(TAG, "ASR_CLAUSE len=${trimmed.length} elapsedMs=${System.currentTimeMillis() - startedAt}")
                            val curSettings = settingsFlow.value
                            val translationJob = if (curSettings.sceneMode == SceneMode.TRANSLATE) {
                                if (!curSettings.arkTranslation.isConfigured()) {
                                    _metrics.value = _metrics.value.copy(
                                        lastError = "请先在「设置 → 翻译引擎」填入火山方舟 API Key",
                                    )
                                    null
                                } else {
                                    // 异步并行发起翻译：上一句正在合成播报时，下一句同步完成翻译，压低连说延迟
                                    val req = TranslationRequest(
                                        text = trimmed,
                                        sourceLang = curSettings.translationSourceLang,
                                        targetLang = curSettings.translationTargetLang,
                                    )
                                    scope.async(Dispatchers.IO) {
                                        translationEngine.translate(req)
                                    }
                                }
                            } else {
                                null
                            }
                            if (curSettings.sceneMode != SceneMode.TRANSLATE || translationJob != null) {
                                val queued = QueuedClause(trimmed, System.currentTimeMillis(), translationJob)
                                if (!clauseQueue.trySend(queued).isSuccess) {
                                    clauseQueue.tryReceive().getOrNull()?.translationJob?.cancel()
                                    clauseQueue.trySend(queued)
                                }
                            }
                        }
                    },
                )
                Log.i(TAG, "ASR_DONE elapsedMs=${System.currentTimeMillis() - startedAt}")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "ASR_ERR: ${t.message}")
                _metrics.value = _metrics.value.copy(lastError = t.message ?: "豆包识别失败")
            } finally {
                _metrics.value = _metrics.value.copy(asrActive = false)
                if (activeAsrAudioCh === asrAudioCh) {
                    activeAsrAudioCh = null
                }
            }
        }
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
                pendingPlaybackCount.decrementAndGet().coerceAtLeast(0)
            }
            if (queue.trySend(turn).isSuccess) {
                pendingPlaybackCount.incrementAndGet()
            } else {
                turn.chunks.close()
            }
        }
    }

    private fun drainPlaybackQueue(queue: Channel<StreamingSpeechTurn>) {
        while (true) {
            val dropped = queue.tryReceive().getOrNull() ?: break
            dropped.chunks.close()
        }
        pendingPlaybackCount.set(0)
    }

    private fun abortActiveAsr() {
        ast2SentenceActive = false
        activeAsrAudioCh?.close()
        activeAsrAudioCh = null
        activeAsrJob?.cancel()
        activeAsrJob = null
        _metrics.value = _metrics.value.copy(asrActive = false, translatingActive = false, vadSpeaking = false)
    }

    private fun updateVad(speaking: Boolean) {
        if (_metrics.value.vadSpeaking != speaking) {
            _metrics.value = _metrics.value.copy(vadSpeaking = speaking)
        }
    }

    /** 立即清空本地耳返输出缓冲（如拔出耳机防啸叫时调用）。 */
    fun flushMonitor() {
        monitorPlayer.flush()
    }

    fun stop() {
        mainJob?.cancel()
        mainJob = null
        abortActiveAsr()
        cancelStagedTransientWork()
        ttsQueue?.let(::drainClauseQueue)
        ttsQueue?.close()
        ttsQueue = null
        playbackQueue?.let(::drainPlaybackQueue)
        playbackQueue?.close()
        playbackQueue = null
        activeTtsTurnJob?.cancel()
        activeTtsTurnJob = null
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        ttsWorkerJob?.cancel()
        ttsWorkerJob = null
        playbackWorkerJob?.cancel()
        playbackWorkerJob = null
        ttsPool.close()
        monitorPlayer.release()
        _metrics.value = _metrics.value.copy(
            ttsActive = false,
            asrActive = false,
            translatingActive = false,
            stagedState = if (stagedClipPcm24k != null) StagedClipState.READY else StagedClipState.IDLE,
        )
    }

    companion object {
        private const val TAG = "PhantomVoice.Pipe"
        private const val FRAME_MS = 20
        private const val PRE_ROLL_FRAMES = 20 // 400ms 前置回溯，确保绝不吞首字
        private const val START_SPEECH_FRAMES = 3 // 60ms 持续人声触发，兼顾首字响应与过滤咔嗒杂音
        private const val MAX_TURN_MS = 65_000L
        private const val AST2_WARM_TAIL_MS = 3_000L // 同传 2.0 对话热尾窗：3 秒内连说零握手且稳住原声复刻
        private const val VAD_SUSTAIN_HYSTERESIS = 0.65f // 开口后维持门限降至 65%，杜绝吞掉句尾轻声与英文清辅音
        private const val MIN_SUSTAIN_VAD_RMS = 100
        private const val FEEDBACK_THRESHOLD_MULTIPLIER = 1.75f
        private const val MIN_FEEDBACK_GUARD_RMS = 580

        // 录音发送与实时流式节拍灌入常量（24kHz 单声道 16-bit PCM = 48,000 bytes/s）
        private const val PCM_24K_BYTES_PER_SEC = 24_000 * 2
        private const val LIVE_STREAM_PREBUFFER_BYTES = PCM_24K_BYTES_PER_SEC * 400 / 1000 // 400ms 起播防抖水位（19,200B）
        private const val LIVE_PREBUFFER_MS = 200L
        private const val LIVE_TAIL_DRAIN_MS = 200L
        private const val MAX_LIVE_SENTENCE_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 30 // 单句最长 30 秒
        private const val STAGED_CHUNK_MS = 40L
        private const val STAGED_CHUNK_BYTES_40MS = 1_920
        private const val STAGED_PREBUFFER_MS = 160L
        private const val STAGED_TAIL_DRAIN_MS = 240L
        private const val MAX_STAGED_RECORD_MS = 55_000
        private const val MAX_STAGED_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 60 // 最长 60 秒语音条
    }
}
