package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.doubao.ClauseSplitMode
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.translation.RealtimeSpeechTranslationEngine
import com.phantomvoice.app.translation.TextTranslationEngine
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class RemoteTranslationMetrics(
    val listeningActive: Boolean = false,
    val sourceSubtitle: String = "",
    val translatedSubtitle: String = "",
    val lastError: String = "",
    val subtitleEventSeq: Long = 0L,
)

/**
 * 听对方实时双语字幕管线（仅在 `SceneMode.TRANSLATE && remoteListenEnabled` 时激活）：
 * - 消费子进程零 Hook 白名单只读播放内录（16kHz 单声道 PCM），完整保留对方原声与游戏脚步声无损直出；
 * - 独立 VAD 切分对方语音回合，按「对方说 → 译给我」实时输出极速双语字幕（同传 2.0 固定 `s2t` 纯字幕，方舟纯文字转译，零下行 TTS 开销与延迟）。
 */
class RemoteTranslationPipeline(
    private val scope: CoroutineScope,
    private val settingsFlow: StateFlow<PhantomSettings>,
    private val selfTestUserSpeakingFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val textEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
) {
    private val _metrics = MutableStateFlow(RemoteTranslationMetrics())
    val metrics: StateFlow<RemoteTranslationMetrics> = _metrics.asStateFlow()

    private var mainJob: Job? = null
    private var selfTestObserverJob: Job? = null
    private val activeTurnJobs = Collections.synchronizedSet(HashSet<Job>())
    private val configEpoch = AtomicLong(0L)
    private val turnSeqCounter = AtomicLong(0L)
    private val highestCommittedTurnSeq = AtomicLong(0L)
    private val lastSubtitleSourceTurnSeq = AtomicLong(0L)
    private val subtitleEventSeq = AtomicLong(0L)
    private val turnOrderLock = Any()
    private var lastTurnDone: CountDownLatch? = null
    @Volatile
    private var activeTurnCh: Channel<ByteArray>? = null
    @Volatile
    private var lastRemoteSpeechAtMs: Long = 0L

    private fun claimOrCheckRemoteTurnOrder(turnSeq: Long): Boolean {
        while (true) {
            val cur = highestCommittedTurnSeq.get()
            if (turnSeq < cur) return false
            if (turnSeq == cur) return true
            if (highestCommittedTurnSeq.compareAndSet(cur, turnSeq)) return true
        }
    }

    /** 供外放防串麦门控查询：当前下行是否正在（或刚结束 350ms 内）播放对方人声。 */
    fun isRecentlySpeaking(tailGuardMs: Long = REMOTE_ECHO_TAIL_GUARD_MS): Boolean {
        val ts = lastRemoteSpeechAtMs
        return ts > 0L && (System.currentTimeMillis() - ts) < tailGuardMs
    }

    fun start(remoteFrames: ReceiveChannel<ByteArray>) {
        stop()

        // 实时响应双机自测「按住我发言」，按下瞬间取消下行在途回合，避免 180ms 轮询延迟
        selfTestObserverJob = scope.launch(Dispatchers.IO) {
            selfTestUserSpeakingFlow.collect { speakingNow ->
                if (speakingNow && HeadsetAudioGuard.isTranslateSelfTestActive(settingsFlow.value)) {
                    invalidateAllTurns()
                    _metrics.update { it.copy(listeningActive = false) }
                }
            }
        }

        mainJob = scope.launch(Dispatchers.IO) {
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES)
            var consecutiveSpeech = 0
            var consecutiveSilence = 0
            var turnStartedAtMs = 0L
            var lastSpeechAtMs = 0L
            var lastFrameAtMs = 0L
            var wasEnabled = false
            var wasSelfTestMutedDownlink = false
            var selfTestListenResumeAtMs = 0L
            var lastEngine = settingsFlow.value.translationEngine
            var lastRemoteSrc = settingsFlow.value.remoteSourceLang
            var lastRemoteTgt = settingsFlow.value.remoteTargetLang

            try {
                while (true) {
                    val recv = withTimeoutOrNull(FRAME_POLL_TIMEOUT_MS) {
                        remoteFrames.receiveCatching()
                    }
                    if (recv != null && recv.isClosed) {
                        break
                    }
                    val frame = recv?.getOrNull()
                    val now = System.currentTimeMillis()
                    val settings = settingsFlow.value
                    val enabled = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
                    val selfTestMutedDownlink = HeadsetAudioGuard.isTranslateSelfTestActive(settings) &&
                        selfTestUserSpeakingFlow.value

                    if (!enabled) {
                        wasSelfTestMutedDownlink = false
                        selfTestListenResumeAtMs = 0L
                        if (wasEnabled) {
                            wasEnabled = false
                            invalidateAllTurns()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                            _metrics.value = RemoteTranslationMetrics()
                        }
                        continue
                    }

                    // 半双工单人双机自测：用户按住「我发言」期间立刻暂停下行内录，防空气串音与循环互译
                    if (selfTestMutedDownlink) {
                        if (!wasSelfTestMutedDownlink) {
                            wasSelfTestMutedDownlink = true
                            invalidateAllTurns()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                            _metrics.update { it.copy(listeningActive = false) }
                        }
                        continue
                    } else if (wasSelfTestMutedDownlink) {
                        wasSelfTestMutedDownlink = false
                        selfTestListenResumeAtMs = now + SELF_TEST_LISTEN_COOLDOWN_MS
                    }
                    if (selfTestListenResumeAtMs > 0L && now < selfTestListenResumeAtMs) {
                        continue
                    }

                    // 切换翻译引擎或更改对方/接收语种时递增代次并取消全部在途旧回合，杜绝老配置回写字幕
                    val configChanged = settings.translationEngine != lastEngine ||
                        settings.remoteSourceLang != lastRemoteSrc ||
                        settings.remoteTargetLang != lastRemoteTgt
                    if (configChanged) {
                        lastEngine = settings.translationEngine
                        lastRemoteSrc = settings.remoteSourceLang
                        lastRemoteTgt = settings.remoteTargetLang
                        invalidateAllTurns()
                        preRoll.clear()
                        consecutiveSpeech = 0
                        consecutiveSilence = 0
                        _metrics.update {
                            it.copy(
                                listeningActive = false,
                                sourceSubtitle = "",
                                translatedSubtitle = "",
                                lastError = "",
                            )
                        }
                    }

                    if (!wasEnabled) {
                        wasEnabled = true
                    }

                    val isAst2 = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
                    val silenceCloseMs = (settings.endpointSilenceMs + 180).coerceAtLeast(380).toLong()
                    val silenceCloseFrames = if (isAst2) {
                        ((settings.endpointSilenceMs + 350) / FRAME_MS).coerceAtLeast(28)
                    } else {
                        (silenceCloseMs / FRAME_MS).toInt().coerceAtLeast(19)
                    }

                    if (frame == null) {
                        val ch = activeTurnCh
                        if (ch != null) {
                            val silentElapsedMs = if (lastSpeechAtMs > 0L) (now - lastSpeechAtMs).coerceAtLeast(0L) else silenceCloseMs
                            val turnElapsedMs = now - turnStartedAtMs
                            if (silentElapsedMs >= silenceCloseMs || turnElapsedMs >= MAX_TURN_MS) {
                                Log.i(TAG, "REMOTE_STALL_CLOSE silentMs=$silentElapsedMs turnMs=$turnElapsedMs")
                                ch.close()
                                activeTurnCh = null
                                consecutiveSilence = 0
                                preRoll.clear()
                            }
                        } else if (lastFrameAtMs > 0L && (now - lastFrameAtMs) >= IDLE_SPEECH_RESET_MS) {
                            consecutiveSpeech = 0
                        }
                        continue
                    }

                    lastFrameAtMs = now
                    val rms = PcmMath.computeRmsPcm16Le(frame)
                    val isSpeechOnset = rms >= REMOTE_VAD_ONSET_RMS
                    val isSpeechSustain = rms >= REMOTE_VAD_SUSTAIN_RMS
                    val isSpeech = if (activeTurnCh == null) isSpeechOnset else isSpeechSustain
                    if (isSpeech) {
                        lastRemoteSpeechAtMs = now
                    }

                    if (activeTurnCh == null) {
                        if (preRoll.size >= PRE_ROLL_FRAMES) preRoll.removeFirst()
                        preRoll.addLast(frame)

                        if (isSpeech) {
                            consecutiveSpeech++
                            if (consecutiveSpeech >= START_SPEECH_FRAMES) {
                                consecutiveSpeech = 0
                                consecutiveSilence = 0
                                turnStartedAtMs = now
                                lastSpeechAtMs = now
                                val ch = launchRemoteTurn(settings)
                                while (preRoll.isNotEmpty()) {
                                    ch.trySend(preRoll.removeFirst())
                                }
                            }
                        } else {
                            consecutiveSpeech = 0
                        }
                    } else {
                        activeTurnCh?.trySend(frame)
                        if (isSpeech) {
                            consecutiveSilence = 0
                            lastSpeechAtMs = now
                        } else {
                            consecutiveSilence++
                        }

                        val elapsedMs = now - turnStartedAtMs
                        if (consecutiveSilence >= silenceCloseFrames || elapsedMs >= MAX_TURN_MS) {
                            activeTurnCh?.close()
                            activeTurnCh = null
                            consecutiveSilence = 0
                            preRoll.clear()
                        }
                    }
                }
            } finally {
                abortActiveTurn()
            }
        }
    }

    private fun launchRemoteTurn(settings: PhantomSettings): Channel<ByteArray> {
        val audioCh = Channel<ByteArray>(capacity = 256)
        activeTurnCh = audioCh
        val turnEpoch = configEpoch.get()
        val turnSeq = turnSeqCounter.incrementAndGet()
        val myTurnDone = CountDownLatch(1)
        val prevTurnDone = synchronized(turnOrderLock) {
            val prev = lastTurnDone
            lastTurnDone = myTurnDone
            prev
        }

        val (remoteSrc, remoteTgt) = TranslationLanguages.resolveRemotePair(
            remoteSourceCode = settings.remoteSourceLang,
            remoteTargetCode = settings.remoteTargetLang,
            engineType = settings.translationEngine,
        )

        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured() &&
                liveInterpret2Engine is VolcLiveInterpret2Engine
            ) {
                myTurnDone.countDown()
                _metrics.update {
                    it.copy(
                        lastError = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key",
                        subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                    )
                }
                audioCh.close()
                activeTurnCh = null
                return audioCh
            }
            var jobRef: Job? = null
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (turnEpoch != configEpoch.get()) {
                    myTurnDone.countDown()
                    return@launch
                }
                var orderAwaited = false
                var latestSrcForTurn = ""
                var sentenceEndedInTurn = false
                fun ensureRemoteOrderReady(): Boolean {
                    if (!orderAwaited) {
                        orderAwaited = true
                        if (prevTurnDone != null && prevTurnDone.count > 0L) {
                            runCatching { prevTurnDone.await(REMOTE_ORDER_WAIT_MS, TimeUnit.MILLISECONDS) }
                        }
                    }
                    return turnEpoch == configEpoch.get() && claimOrCheckRemoteTurnOrder(turnSeq)
                }
                _metrics.update { it.copy(listeningActive = true, lastError = "") }
                try {
                    liveInterpret2Engine.runSession(
                        sourceLang = remoteSrc,
                        targetLang = remoteTgt,
                        audioFrames16k = audioCh,
                        mode = "s2t",
                        streamAudioChunks = false,
                        onSourceSubtitle = { src ->
                            if (turnEpoch != configEpoch.get() || src.isEmpty()) return@runSession
                            latestSrcForTurn = src
                            if (!ensureRemoteOrderReady()) return@runSession
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            val clearOldTranslation = isNewSubtitleTurn || sentenceEndedInTurn
                            if (sentenceEndedInTurn) {
                                sentenceEndedInTurn = false
                            }
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = src,
                                    translatedSubtitle = if (clearOldTranslation) "" else it.translatedSubtitle,
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (turnEpoch != configEpoch.get() || tr.isEmpty()) return@runSession
                            if (!ensureRemoteOrderReady()) return@runSession
                            sentenceEndedInTurn = false
                            lastSubtitleSourceTurnSeq.set(turnSeq)
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = if (latestSrcForTurn.isNotEmpty()) latestSrcForTurn else it.sourceSubtitle,
                                    translatedSubtitle = tr,
                                    lastError = "",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        },
                        onTranslatedAudio24k = {},
                        onTranslatedAudioSentenceEnd = {
                            sentenceEndedInTurn = true
                        },
                    )
                } catch (te: TimeoutCancellationException) {
                    if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                        Log.w(TAG, "REMOTE_AST2_TIMEOUT: ${te.message}")
                        _metrics.update {
                            it.copy(
                                sourceSubtitle = "",
                                translatedSubtitle = "",
                                lastError = "对方语音同传超时，请稍后重试",
                                subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                        Log.w(TAG, "REMOTE_AST2_ERR: ${t.message}")
                        _metrics.update {
                            it.copy(
                                sourceSubtitle = "",
                                translatedSubtitle = "",
                                lastError = t.message ?: "对方语音同传失败",
                                subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                            )
                        }
                    }
                } finally {
                    myTurnDone.countDown()
                    jobRef?.let { activeTurnJobs.remove(it) }
                    if (activeTurnCh === audioCh) {
                        activeTurnCh = null
                    }
                    if (turnEpoch == configEpoch.get()) {
                        val stillActive = synchronized(activeTurnJobs) { activeTurnJobs.isNotEmpty() }
                        if (!stillActive) {
                            _metrics.update { it.copy(listeningActive = false) }
                        }
                    }
                }
            }
            jobRef = job
            activeTurnJobs.add(job)
            job.start()
            return audioCh
        }

        // 默认引擎：豆包 ASR + 火山方舟翻译（极速纯字幕，零 TTS 开销）
        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured()) {
            myTurnDone.countDown()
            _metrics.update {
                it.copy(
                    lastError = "请先在「设置 → 豆包语音服务」填入 API Key",
                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                )
            }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }
        if (!settings.arkTranslation.isConfigured() && textEngine is VolcArkTranslationEngine) {
            myTurnDone.countDown()
            _metrics.update {
                it.copy(
                    lastError = "请先在「设置 → 翻译引擎」填入火山方舟 API Key",
                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                )
            }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }

        var jobRef: Job? = null
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (turnEpoch != configEpoch.get()) {
                myTurnDone.countDown()
                return@launch
            }
            _metrics.update { it.copy(listeningActive = true, lastError = "") }
            val orderedQueue = Channel<Pair<String, Deferred<Result<String>>>>(capacity = 16)
            val orderedConsumer = launch(Dispatchers.IO) {
                var orderAwaited = false
                for ((srcClause, deferred) in orderedQueue) {
                    val res = try {
                        deferred.await()
                    } catch (ce: CancellationException) {
                        throw ce
                    }
                    if (!orderAwaited) {
                        orderAwaited = true
                        if (prevTurnDone != null && prevTurnDone.count > 0L) {
                            runCatching { prevTurnDone.await(REMOTE_ORDER_WAIT_MS, TimeUnit.MILLISECONDS) }
                        }
                    }
                    if (turnEpoch != configEpoch.get() || !claimOrCheckRemoteTurnOrder(turnSeq)) continue
                    res.onSuccess { trText ->
                        if (trText.isNotEmpty() && turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                            lastSubtitleSourceTurnSeq.set(turnSeq)
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = srcClause,
                                    translatedSubtitle = trText,
                                    lastError = "",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        }
                    }.onFailure { t ->
                        if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                            Log.w(TAG, "REMOTE_ARK_ERR: ${t.message}")
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = srcClause,
                                    lastError = t.message ?: "对方字幕翻译失败",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        }
                    }
                }
            }
            try {
                DoubaoStreamingClients.runAsrStream(
                    config = asrConfig,
                    audioFrames = audioCh,
                    endpointSilenceMs = settings.endpointSilenceMs,
                    splitMode = ClauseSplitMode.STRONG_PUNCT_ONLY,
                    sourceLang = remoteSrc,
                    onPreview = { text ->
                        val cleaned = text.trim()
                        if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get() && cleaned.isNotEmpty()) {
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = cleaned,
                                    translatedSubtitle = if (isNewSubtitleTurn) "" else it.translatedSubtitle,
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        }
                    },
                    onDefiniteClause = { clause ->
                        val cleaned = clause.trim()
                        if (cleaned.isEmpty() || turnEpoch != configEpoch.get()) return@runAsrStream
                        if (turnSeq >= highestCommittedTurnSeq.get()) {
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = cleaned,
                                    translatedSubtitle = if (isNewSubtitleTurn) "" else it.translatedSubtitle,
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        }
                        val trJob = async(Dispatchers.IO) {
                            try {
                                Result.success(
                                    textEngine.translate(
                                        TranslationRequest(
                                            text = cleaned,
                                            sourceLang = remoteSrc,
                                            targetLang = remoteTgt,
                                        ),
                                    ).translatedText.trim(),
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                        }
                        if (!orderedQueue.trySend(cleaned to trJob).isSuccess) {
                            orderedQueue.tryReceive().getOrNull()?.second?.cancel()
                            orderedQueue.trySend(cleaned to trJob)
                        }
                    },
                )
            } catch (te: TimeoutCancellationException) {
                if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                    Log.w(TAG, "REMOTE_ASR_TIMEOUT: ${te.message}")
                    _metrics.update {
                        it.copy(
                            sourceSubtitle = "",
                            translatedSubtitle = "",
                            lastError = "对方语音识别超时",
                            subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                        )
                    }
                }
            } catch (ce: CancellationException) {
                orderedConsumer.cancel()
                throw ce
            } catch (t: Throwable) {
                if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                    Log.w(TAG, "REMOTE_ASR_ERR: ${t.message}")
                    _metrics.update {
                        it.copy(
                            sourceSubtitle = "",
                            translatedSubtitle = "",
                            lastError = t.message ?: "对方语音识别失败",
                            subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                        )
                    }
                }
            } finally {
                orderedQueue.close()
                if (turnEpoch == configEpoch.get()) {
                    runCatching { orderedConsumer.join() }
                } else {
                    orderedConsumer.cancel()
                }
                myTurnDone.countDown()
                jobRef?.let { activeTurnJobs.remove(it) }
                if (activeTurnCh === audioCh) {
                    activeTurnCh = null
                }
                if (turnEpoch == configEpoch.get()) {
                    val stillActive = synchronized(activeTurnJobs) { activeTurnJobs.isNotEmpty() }
                    if (!stillActive) {
                        _metrics.update { it.copy(listeningActive = false) }
                    }
                }
            }
        }
        jobRef = job
        activeTurnJobs.add(job)
        job.start()
        return audioCh
    }

    private fun invalidateAllTurns() {
        configEpoch.incrementAndGet()
        highestCommittedTurnSeq.set(0L)
        lastSubtitleSourceTurnSeq.set(0L)
        synchronized(turnOrderLock) {
            lastTurnDone?.countDown()
            lastTurnDone = null
        }
        activeTurnCh?.close()
        activeTurnCh = null
        val snapshot = synchronized(activeTurnJobs) {
            val copy = activeTurnJobs.toList()
            activeTurnJobs.clear()
            copy
        }
        snapshot.forEach { it.cancel() }
    }

    private fun abortActiveTurn() {
        invalidateAllTurns()
    }

    fun stop() {
        lastRemoteSpeechAtMs = 0L
        selfTestObserverJob?.cancel()
        selfTestObserverJob = null
        mainJob?.cancel()
        mainJob = null
        abortActiveTurn()
        _metrics.value = RemoteTranslationMetrics()
    }

    companion object {
        private const val TAG = "PhantomVoice.RemotePipe"
        private const val FRAME_MS = 20
        private const val FRAME_POLL_TIMEOUT_MS = 180L
        private const val IDLE_SPEECH_RESET_MS = 260L
        private const val PRE_ROLL_FRAMES = 20 // 400ms
        private const val START_SPEECH_FRAMES = 3 // 60ms
        private const val MAX_TURN_MS = 20_000L
        private const val REMOTE_VAD_ONSET_RMS = 220
        private const val REMOTE_VAD_SUSTAIN_RMS = 130
        private const val REMOTE_ECHO_TAIL_GUARD_MS = 350L
        /** 同代次下行相邻回合的有界等待上限：正常抖动严格 1->2 配对，超限跳过绝不出现 src2+tr1 错配。 */
        internal const val REMOTE_ORDER_WAIT_MS = 1_800L
        /** 单人双机自测松手切回「听对方」后的短尾音静默冷却（ms），防止刚发出的句尾残响触发下行。 */
        private const val SELF_TEST_LISTEN_COOLDOWN_MS = 350L
    }
}
