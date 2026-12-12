package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.data.isLiveStreaming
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

private data class BufferedSpeechTurn(
    val text: String,
    val pcm24k: ByteArray,
    val enqueuedAtMs: Long,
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
    private var ttsLastAudioAtMs: Long = 0L
    private var activeAsrJob: Job? = null
    private var activeAsrAudioCh: Channel<ByteArray>? = null
    private var ttsQueue: Channel<QueuedClause>? = null
    private var playbackQueue: Channel<BufferedSpeechTurn>? = null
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
        val speechQueue = Channel<BufferedSpeechTurn>(capacity = 8)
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

        // Stage 2（合成生产者）：将每句完整合成攒齐到连续 PCM 内存缓冲后投递给 playbackQueue，
        // 彻底免疫豆包 3.0 流式分片 300~600ms 间隔抖动；且在上一句播放期间并行预合成下一句实现无缝衔接！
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

                val pcmBuf = ByteArrayOutputStream(96 * 1024)
                val synthStartedAt = System.currentTimeMillis()
                var lastChunkAt = synthStartedAt
                var chunkCount = 0
                var maxChunkGapMs = 0L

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
                            val now = System.currentTimeMillis()
                            if (chunkCount > 0) {
                                val gap = now - lastChunkAt
                                if (gap > maxChunkGapMs) maxChunkGapMs = gap
                            }
                            lastChunkAt = now
                            chunkCount++
                            if (pcmBuf.size() + pcm24k.size <= MAX_LIVE_SENTENCE_PCM_BYTES) {
                                pcmBuf.write(pcm24k)
                            }
                        },
                    )
                }
                activeTtsTurnJob = turnJob
                try {
                    turnJob.join()
                    val fullPcm = pcmBuf.toByteArray()
                    val synthElapsed = (System.currentTimeMillis() - synthStartedAt).coerceAtLeast(1L)
                    Log.i(
                        TAG,
                        "TTS_BUFFERED bytes=${fullPcm.size} chunks=$chunkCount maxGapMs=$maxChunkGapMs synthMs=$synthElapsed",
                    )
                    if (fullPcm.isNotEmpty() &&
                        modeFlow.value == VoiceMode.AI_CHANGE &&
                        settingsFlow.value.sceneMode.isLiveStreaming()
                    ) {
                        val turn = BufferedSpeechTurn(
                            text = speakText,
                            pcm24k = fullPcm,
                            enqueuedAtMs = item.enqueuedAtMs,
                        )
                        enqueueSpeechTurn(speechQueue, turn)
                    }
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
                    if (activeTtsTurnJob === turnJob) activeTtsTurnJob = null
                }
            }
        }

        // Stage 3（节拍灌入消费者）：按严格 40ms 切片 + 200ms 领先缓冲连续泵送完整 PCM 至 r_submix，
        // 与录音发送同源零欠载、永不触发 128KB 单包上限，对方与耳返全程广播级丝滑！
        playbackWorkerJob = scope.launch(Dispatchers.IO) {
            for (turn in speechQueue) {
                pendingPlaybackCount.decrementAndGet().coerceAtLeast(0)
                if (modeFlow.value != VoiceMode.AI_CHANGE || !settingsFlow.value.sceneMode.isLiveStreaming()) {
                    continue
                }
                val playJob = launch {
                    val latency = (System.currentTimeMillis() - turn.enqueuedAtMs).coerceAtLeast(1L)
                    _metrics.value = _metrics.value.copy(
                        ttsActive = true,
                        lastSpokenClause = turn.text,
                        firstAudioLatencyMs = latency,
                        lastError = "",
                    )
                    val pcm = turn.pcm24k
                    val startNs = System.nanoTime()
                    var offset = 0
                    var chunkIndex = 0
                    while (offset < pcm.size) {
                        if (modeFlow.value != VoiceMode.AI_CHANGE ||
                            !settingsFlow.value.sceneMode.isLiveStreaming()
                        ) {
                            return@launch
                        }
                        val end = minOf(offset + STAGED_CHUNK_BYTES_40MS, pcm.size)
                        val slice = pcm.copyOfRange(offset, end)
                        ttsLastAudioAtMs = System.currentTimeMillis()
                        onInject24k(slice)
                        // 实时对话 / 实时翻译的硬件级防回声兜底：未连耳机绝不往扬声器回放实时耳返
                        if (settingsFlow.value.localMonitorEnabled && headsetConnectedFlow.value) {
                            monitorPlayer.write24kMono(slice)
                        }
                        offset = end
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
                    // 若紧接着还有下一句已在队列待播，留 80ms 自然换气无缝续接；否则等待尾部 200ms 播净
                    val drainMs = if (pendingPlaybackCount.get() <= 0) LIVE_TAIL_DRAIN_MS else LIVE_INTER_SENTENCE_GAP_MS
                    delay(drainMs)
                    ttsLastAudioAtMs = System.currentTimeMillis()
                }
                activePlaybackJob = playJob
                try {
                    playJob.join()
                } catch (ce: CancellationException) {
                    playJob.cancel()
                    if (modeFlow.value != VoiceMode.AI_CHANGE ||
                        !settingsFlow.value.sceneMode.isLiveStreaming()
                    ) {
                        // 模式切换导致当前播报取消，继续保持 playbackWorker 存活
                    } else {
                        throw ce
                    }
                } finally {
                    if (activePlaybackJob === playJob) activePlaybackJob = null
                    if (pendingPlaybackCount.get() <= 0) {
                        _metrics.value = _metrics.value.copy(ttsActive = false)
                    }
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
                    val isSpeech = rms >= settings.vadRmsThreshold

                    // ---- 场景 A：录音发送模式（微信/QQ 语音条）----
                    if (scene == SceneMode.RECORD_SEND) {
                        val recCh = stagedRecordCh
                        if (recCh != null) {
                            recCh.trySend(frame)
                            val elapsedMs = (System.currentTimeMillis() - stagedRecordStartedAtMs).toInt().coerceAtLeast(0)
                            if (isSpeech) {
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

                    // ---- 场景 B：实时语音对话模式（游戏开麦 / 语音通话）----
                    // 外放防回声自激门控：仅在【未戴耳机（扬声器外放）】且自己播报或对方正在出声期间适度抬高开麦门限，
                    // 避免扬声器里的对方语音串入物理麦触发二次翻译回弹；佩戴耳机时绝不抬高门限，保证双工首字 100% 灵敏捕捉！
                    val onSpeaker = !headsetConnectedFlow.value
                    val ttsRecentlyOutputting = _metrics.value.ttsActive ||
                        monitorPlayer.isCurrentlyPlaying() ||
                        (System.currentTimeMillis() - ttsLastAudioAtMs) < FEEDBACK_TAIL_GUARD_MS
                    val remoteOutputtingOnSpeaker = onSpeaker && isRemoteSpeaking()
                    val startThreshold = if (onSpeaker && (ttsRecentlyOutputting || remoteOutputtingOnSpeaker)) {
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
                        if (isSpeech) {
                            consecutiveSilenceFrames = 0
                            updateVad(true)
                        } else {
                            consecutiveSilenceFrames++
                            updateVad(false)
                        }

                        val silenceCloseFrames = ((settings.endpointSilenceMs + 250) / FRAME_MS).coerceAtLeast(22)
                        val elapsedMs = System.currentTimeMillis() - turnStartedAtMs
                        if (consecutiveSilenceFrames >= silenceCloseFrames || elapsedMs >= MAX_TURN_MS) {
                            Log.i(TAG, "VAD_END elapsedMs=$elapsedMs silenceFrames=$consecutiveSilenceFrames")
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
        speechQueue: Channel<BufferedSpeechTurn>,
    ): Channel<ByteArray> {
        val asrAudioCh = Channel<ByteArray>(capacity = 256)
        activeAsrAudioCh = asrAudioCh

        // 引擎分支 A：火山引擎豆包同声传译 2.0 端到端语音同传（零样本复刻原声 + 直出 24kHz 整句 PCM）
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
            activeAsrJob = scope.launch(Dispatchers.IO) {
                var latestTranslated = ""
                var sentenceAnchorMs = startedAt
                var firstTranslatedAt = 0L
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
                        streamAudioChunks = false,
                        onSourceSubtitle = { src ->
                            if (src.isNotEmpty()) {
                                _metrics.value = _metrics.value.copy(liveSubtitle = src)
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (tr.isNotEmpty()) {
                                latestTranslated = tr
                                if (firstTranslatedAt == 0L) {
                                    firstTranslatedAt = System.currentTimeMillis()
                                }
                                _metrics.value = _metrics.value.copy(
                                    lastTranslatedText = tr,
                                    lastTranslationLatencyMs = (firstTranslatedAt - sentenceAnchorMs).coerceAtLeast(1L),
                                )
                            }
                        },
                        onTranslatedAudio24k = { fullSentencePcm24k ->
                            if (fullSentencePcm24k.isNotEmpty() &&
                                modeFlow.value == VoiceMode.AI_CHANGE &&
                                settingsFlow.value.sceneMode == SceneMode.TRANSLATE
                            ) {
                                val turn = BufferedSpeechTurn(
                                    text = latestTranslated.ifBlank { _metrics.value.liveSubtitle },
                                    pcm24k = fullSentencePcm24k,
                                    enqueuedAtMs = sentenceAnchorMs,
                                )
                                enqueueSpeechTurn(speechQueue, turn)
                                // 每发射完一句重置基准，避免连续多句时下一句延迟把前句时长算进去
                                sentenceAnchorMs = System.currentTimeMillis()
                                firstTranslatedAt = 0L
                            }
                        },
                    )
                    Log.i(TAG, "AST2_DONE elapsedMs=${System.currentTimeMillis() - startedAt}")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "AST2_ERR: ${t.message}")
                    _metrics.value = _metrics.value.copy(lastError = t.message ?: "同声传译 2.0 失败")
                } finally {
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
        // 实时翻译模式关闭激进 4 字逗号硬切，改用服务端自然语义断句，保证外语语序完整且整句连贯不卡顿
        val useIncrementalSplit = settings.sceneMode != SceneMode.TRANSLATE && settings.realtimeIncrementalEnabled
        activeAsrJob = scope.launch(Dispatchers.IO) {
            _metrics.value = _metrics.value.copy(
                asrActive = true,
                lastTranslatedText = if (settings.sceneMode == SceneMode.TRANSLATE) "" else _metrics.value.lastTranslatedText,
                lastError = "",
            )
            Log.i(TAG, "ASR_START endpointMs=${settings.endpointSilenceMs} incremental=$useIncrementalSplit scene=${settings.sceneMode}")
            try {
                DoubaoStreamingClients.runAsrStream(
                    config = asrConfig,
                    audioFrames = asrAudioCh,
                    endpointSilenceMs = settings.endpointSilenceMs,
                    enableIncrementalSplit = useIncrementalSplit,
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

    private fun enqueueSpeechTurn(queue: Channel<BufferedSpeechTurn>, turn: BufferedSpeechTurn) {
        if (queue.trySend(turn).isSuccess) {
            pendingPlaybackCount.incrementAndGet()
        } else {
            if (queue.tryReceive().isSuccess) {
                pendingPlaybackCount.decrementAndGet().coerceAtLeast(0)
            }
            if (queue.trySend(turn).isSuccess) {
                pendingPlaybackCount.incrementAndGet()
            }
        }
    }

    private fun drainPlaybackQueue(queue: Channel<BufferedSpeechTurn>) {
        while (queue.tryReceive().isSuccess) {
            // drop stale buffered speech turns
        }
        pendingPlaybackCount.set(0)
    }

    private fun abortActiveAsr() {
        activeAsrAudioCh?.close()
        activeAsrAudioCh = null
        activeAsrJob?.cancel()
        activeAsrJob = null
        _metrics.value = _metrics.value.copy(asrActive = false, vadSpeaking = false)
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
        private const val START_SPEECH_FRAMES = 4 // 80ms 持续人声才触发，过滤拿机咔嗒杂音
        private const val MAX_TURN_MS = 65_000L
        private const val FEEDBACK_TAIL_GUARD_MS = 280L
        private const val FEEDBACK_THRESHOLD_MULTIPLIER = 1.75f
        private const val MIN_FEEDBACK_GUARD_RMS = 580

        // 录音发送与实时整句节拍灌入常量（24kHz 单声道 16-bit PCM = 48,000 bytes/s）
        private const val PCM_24K_BYTES_PER_SEC = 24_000 * 2
        private const val LIVE_PREBUFFER_MS = 200L
        private const val LIVE_TAIL_DRAIN_MS = 200L
        private const val LIVE_INTER_SENTENCE_GAP_MS = 80L
        private const val MAX_LIVE_SENTENCE_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 30 // 单句最长 30 秒
        private const val STAGED_CHUNK_MS = 40L
        private const val STAGED_CHUNK_BYTES_40MS = 1_920
        private const val STAGED_PREBUFFER_MS = 160L
        private const val STAGED_TAIL_DRAIN_MS = 240L
        private const val MAX_STAGED_RECORD_MS = 55_000
        private const val MAX_STAGED_PCM_BYTES = PCM_24K_BYTES_PER_SEC * 60 // 最长 60 秒语音条
    }
}
