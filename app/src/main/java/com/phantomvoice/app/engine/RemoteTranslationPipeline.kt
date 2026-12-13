package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.doubao.ClauseSplitMode
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.doubao.DoubaoTtsConnectionPool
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private data class QueuedRemoteSpeak(
    val text: String,
    val epoch: Long,
)

data class RemoteTranslationMetrics(
    val listeningActive: Boolean = false,
    val sourceSubtitle: String = "",
    val translatedSubtitle: String = "",
    val lastError: String = "",
    val subtitleEventSeq: Long = 0L,
)

/**
 * 听对方实时双语字幕管线（仅在 `SceneMode.TRANSLATE && remoteListenEnabled` 时激活）：
 * - 消费子进程零 Hook 白名单播放内录（16kHz 单声道 PCM），完全隔离系统音与自身耳返；
 * - 独立 VAD 切分对方语音回合，自动按当前语种对的反向（如用户说 中→英，则听对方 英→中）翻译；
 * - 默认**不经语音合成**，仅输出极速双语字幕，不遮挡游戏脚步声与原声情感；
 * - 若用户手动开启「播报对方中文」（`remoteSpeakTranslation = true`），可选经本地播放器轻声朗读译文。
 */
class RemoteTranslationPipeline(
    private val scope: CoroutineScope,
    private val settingsFlow: StateFlow<PhantomSettings>,
    private val headsetConnectedFlow: StateFlow<Boolean> = MutableStateFlow(true),
    private val selfTestUserSpeakingFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val isCommunicationMode: () -> Boolean = { false },
    private val onUnsafeRouteDetected: () -> Unit = {},
    private val onDownlinkUnusable: (String) -> Unit = {},
    private val textEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
    private val remoteVoiceWriterOverride: ((ByteArray) -> Boolean)? = null,
) {
    private val _metrics = MutableStateFlow(RemoteTranslationMetrics())
    val metrics: StateFlow<RemoteTranslationMetrics> = _metrics.asStateFlow()

    private val ttsPool = DoubaoTtsConnectionPool()
    // 搭配上游 400ms 自适应流式防抖缓冲，使用 80ms 蓝牙唤醒静音 + 650ms 流式空闲收尾窗口，
    // 兼顾流式低延迟与蓝牙 SCO/A2DP 零误停不断音
    private val remoteVoicePlayer = LocalMonitorPlayer(
        leadSilenceMs = 80,
        prebufferMs = 40,
        prebufferMaxWaitMs = 60L,
        idlePauseTimeoutMs = 850L,
        isCommunicationMode = isCommunicationMode,
        requireHeadsetRoute = { !HeadsetAudioGuard.isTranslateSelfTestActive(settingsFlow.value) },
        onUnsafeRouteDetected = onUnsafeRouteDetected,
        onPlaybackSuccess = { recordDownlinkSuccess() },
        onPlaybackError = { reason -> recordDownlinkFailure(reason) },
    )
    private var mainJob: Job? = null
    private var speakWorkerJob: Job? = null
    private var selfTestFlushObserverJob: Job? = null
    @Volatile
    private var activeSpeakTurnJob: Job? = null
    private val activeTurnJobs = Collections.synchronizedSet(HashSet<Job>())
    private val configEpoch = AtomicLong(0L)
    private val turnSeqCounter = AtomicLong(0L)
    private val highestCommittedTurnSeq = AtomicLong(0L)
    private val lastSubtitleSourceTurnSeq = AtomicLong(0L)
    private val subtitleEventSeq = AtomicLong(0L)
    private val consecutiveFailureCount = AtomicInteger(0)
    private val turnOrderLock = Any()
    private var lastTurnDone: CountDownLatch? = null
    private var activeTurnCh: Channel<ByteArray>? = null
    private var speakQueue: Channel<QueuedRemoteSpeak>? = null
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

    /** 连续下行翻译/合成异常计数：开启「屏蔽对方原声」时连续失败 2 次自动触发恢复原声（修复 C01）。 */
    private fun recordDownlinkFailure(reason: String) {
        if (!settingsFlow.value.remoteMuteOriginalVoice) {
            consecutiveFailureCount.set(0)
            return
        }
        if (consecutiveFailureCount.incrementAndGet() >= AUTO_RESTORE_FAILURE_THRESHOLD) {
            consecutiveFailureCount.set(0)
            runCatching { onDownlinkUnusable(reason) }
        }
    }

    private fun recordDownlinkSuccess() {
        consecutiveFailureCount.set(0)
    }

    /** B03：由实际输出层回执驱动成功/失败计数，绝不在入队前提前记成功，确保本地播放器故障时也能触发自动恢复对方原声。 */
    private fun emitRemoteVoicePcm(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val override = remoteVoiceWriterOverride
        if (override != null) {
            if (override(pcm)) {
                recordDownlinkSuccess()
            } else {
                recordDownlinkFailure("本地音频轨输出失败")
            }
            return
        }
        remoteVoicePlayer.write24kMono(pcm)
    }

    private fun canSpeakRemoteNow(cfg: PhantomSettings): Boolean {
        val selfTest = HeadsetAudioGuard.isTranslateSelfTestActive(cfg)
        if (selfTest && selfTestUserSpeakingFlow.value) return false
        return cfg.sceneMode == SceneMode.TRANSLATE &&
            cfg.remoteListenEnabled &&
            cfg.remoteSpeakTranslation &&
            HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnectedFlow.value, selfTest)
    }

    /** 供外放防串麦门控查询：当前下行是否正在（或刚结束 350ms 内）播放对方人声。 */
    fun isRecentlySpeaking(tailGuardMs: Long = REMOTE_ECHO_TAIL_GUARD_MS): Boolean {
        val ts = lastRemoteSpeechAtMs
        return ts > 0L && (System.currentTimeMillis() - ts) < tailGuardMs
    }

    fun start(remoteFrames: ReceiveChannel<ByteArray>) {
        stop()
        val sq = Channel<QueuedRemoteSpeak>(capacity = 8)
        speakQueue = sq

        // A05：双机自测用户按下「我发言」瞬间立刻清空下行播报与活跃合成，不等 180ms 帧轮询
        selfTestFlushObserverJob = scope.launch(Dispatchers.IO) {
            selfTestUserSpeakingFlow.drop(1).collect { speakingNow ->
                if (speakingNow && HeadsetAudioGuard.isTranslateSelfTestActive(settingsFlow.value)) {
                    activeSpeakTurnJob?.cancel()
                    flushVoicePlayer()
                }
            }
        }

        speakWorkerJob = scope.launch(Dispatchers.IO) {
            for (item in sq) {
                if (item.epoch != configEpoch.get()) continue
                val cfg = settingsFlow.value
                if (!canSpeakRemoteNow(cfg)) {
                    continue
                }
                val ttsConfig = cfg.effectiveTtsConfig()
                if (!ttsConfig.isConfigured()) continue
                // 下行方舟 + TTS 3.0 整句收齐再直接送入硬件播报队列：彻底避免云端弱网块间抖动造成句中卡顿
                val sentenceBuf = java.io.ByteArrayOutputStream(64 * 1024)
                // 单句异常隔离在协程边界内：绝不因单句超时/网络报错终止常驻 speakWorkerJob
                val turnJob = scope.launch(Dispatchers.IO) {
                    try {
                        ttsPool.synthesizeStream(
                            config = ttsConfig,
                            speakerId = cfg.speakerId,
                            text = item.text,
                            onAudio24k = { chunk ->
                                val live = settingsFlow.value
                                if (item.epoch == configEpoch.get() &&
                                    chunk.isNotEmpty() &&
                                    canSpeakRemoteNow(live)
                                ) {
                                    val remain = (MAX_REMOTE_SPEAK_BYTES - sentenceBuf.size()).coerceAtLeast(0)
                                    if (remain > 0) {
                                        val len = minOf(chunk.size, remain)
                                        sentenceBuf.write(chunk, 0, len)
                                    }
                                }
                            },
                        )
                        val live = settingsFlow.value
                        if (item.epoch == configEpoch.get() &&
                            canSpeakRemoteNow(live)
                        ) {
                            val fullPcm = sentenceBuf.toByteArray()
                            if (fullPcm.isNotEmpty()) {
                                emitRemoteVoicePcm(fullPcm)
                                Log.i(TAG, "REMOTE_SPEAK_FULL_EMIT bytes=${fullPcm.size} chars=${item.text.length}")
                            } else {
                                // R02：方舟译文合成返回 0 字节可播音频，记为一次播报失败
                                recordDownlinkFailure("译文语音合成返回为空")
                            }
                        }
                    } catch (te: TimeoutCancellationException) {
                        if (item.epoch == configEpoch.get()) {
                            Log.w(TAG, "REMOTE_TTS_TIMEOUT: ${te.message}")
                            _metrics.update {
                                it.copy(
                                    lastError = "对方译文播报超时，请稍后重试",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                            recordDownlinkFailure("译文播报超时")
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (item.epoch == configEpoch.get()) {
                            Log.w(TAG, "REMOTE_TTS_ERR: ${t.message}")
                            _metrics.update {
                                it.copy(
                                    lastError = "对方译文播报失败：${t.message ?: "合成异常"}",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                            recordDownlinkFailure(t.message ?: "译文播报异常")
                        }
                    }
                }
                activeSpeakTurnJob = turnJob
                try {
                    turnJob.join()
                } finally {
                    if (activeSpeakTurnJob === turnJob) activeSpeakTurnJob = null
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
            var wasSpeakEnabled = canSpeakRemoteNow(settingsFlow.value)
            var wasSelfTestMutedDownlink = false
            var selfTestListenResumeAtMs = 0L
            var lastEngine = settingsFlow.value.translationEngine
            var lastRemoteSrc = settingsFlow.value.remoteSourceLang
            var lastRemoteTgt = settingsFlow.value.remoteTargetLang

            fun drainSpeakQueue() {
                while (sq.tryReceive().isSuccess) {
                    // drop stale queued utterances
                }
            }

            fun prewarmDownlinkTtsIfNeeded(cfg: PhantomSettings) {
                if (canSpeakRemoteNow(cfg) &&
                    cfg.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION
                ) {
                    scope.launch(Dispatchers.IO) {
                        ttsPool.prewarm(cfg.effectiveTtsConfig(), cfg.speakerId)
                    }
                }
            }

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
                    val speakNow = canSpeakRemoteNow(settings)
                    val enabled = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
                    val selfTestMutedDownlink = HeadsetAudioGuard.isTranslateSelfTestActive(settings) &&
                        selfTestUserSpeakingFlow.value

                    if (wasSpeakEnabled && !speakNow) {
                        // 关闭对方译文语音播报时立刻失效旧代次播报并清音，同传 2.0 活跃会话也及时切回纯字幕 s2t
                        drainSpeakQueue()
                        activeSpeakTurnJob?.cancel()
                        remoteVoicePlayer.flush()
                        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2 && activeTurnCh != null) {
                            invalidateAllTurns()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                        }
                    } else if (!wasSpeakEnabled && speakNow && enabled) {
                        prewarmDownlinkTtsIfNeeded(settings)
                        // 同传 2.0 开启播报时若已有仅字幕 s2t 会话在跑，立刻切换以让 s2s 即时生效
                        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2 && activeTurnCh != null) {
                            invalidateAllTurns()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                        }
                    }
                    wasSpeakEnabled = speakNow

                    if (!enabled) {
                        wasSelfTestMutedDownlink = false
                        selfTestListenResumeAtMs = 0L
                        if (wasEnabled) {
                            wasEnabled = false
                            invalidateAllTurns()
                            drainSpeakQueue()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                            remoteVoicePlayer.flush()
                            _metrics.value = RemoteTranslationMetrics()
                        }
                        continue
                    }

                    // 半双工单人双机自测：用户按住「我发言」期间立刻暂停下行内录与外放播报，防空气串音与循环互译
                    if (selfTestMutedDownlink) {
                        if (!wasSelfTestMutedDownlink) {
                            wasSelfTestMutedDownlink = true
                            invalidateAllTurns()
                            drainSpeakQueue()
                            activeSpeakTurnJob?.cancel()
                            remoteVoicePlayer.flush()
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

                    // 切换翻译引擎或更改对方/接收语种时递增代次并取消全部在途旧回合，杜绝老配置回写字幕或出声
                    val configChanged = settings.translationEngine != lastEngine ||
                        settings.remoteSourceLang != lastRemoteSrc ||
                        settings.remoteTargetLang != lastRemoteTgt
                    if (configChanged) {
                        lastEngine = settings.translationEngine
                        lastRemoteSrc = settings.remoteSourceLang
                        lastRemoteTgt = settings.remoteTargetLang
                        invalidateAllTurns()
                        drainSpeakQueue()
                        preRoll.clear()
                        consecutiveSpeech = 0
                        consecutiveSilence = 0
                        remoteVoicePlayer.flush()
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
                        prewarmDownlinkTtsIfNeeded(settings)
                    }

                    val isAst2 = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
                    val silenceCloseMs = (settings.endpointSilenceMs + 180).coerceAtLeast(380).toLong()
                    // 同传 2.0 停顿约 750ms 即收尾发送 FinishSession 催净尾句，避免长尾窗拖慢尾句出声
                    val silenceCloseFrames = if (isAst2) {
                        ((settings.endpointSilenceMs + 350) / FRAME_MS).coerceAtLeast(28)
                    } else {
                        (silenceCloseMs / FRAME_MS).toInt().coerceAtLeast(19)
                    }

                    if (frame == null) {
                        // 仅在连续 >= 180ms 真正无新帧（远大于 AudioFlinger 实测 41ms 正常批次抖动）时才视为目标 App 停流：
                        // - 绝不往语音流中间硬塞假静音帧，也绝不在待机短抖动时误清 consecutiveSpeech；
                        // - 若处于发言回合中且距离最后一次人声已超过静默收句阈值，直接关闭 audioCh 触发云端立即收尾！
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
                    // 下行纯数字内录与用户环境物理麦彻底解耦：独立起音 220 + 维持迟滞 130，不吞轻声尾音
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
                                prewarmDownlinkTtsIfNeeded(settings)
                                val ch = launchRemoteTurn(settings, sq)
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
                sq.close()
                remoteVoicePlayer.release()
            }
        }
    }

    private fun launchRemoteTurn(
        settings: PhantomSettings,
        speakQueue: Channel<QueuedRemoteSpeak>,
    ): Channel<ByteArray> {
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
            val mode = if (canSpeakRemoteNow(settings)) "s2s" else "s2t"
            var jobRef: Job? = null
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (turnEpoch != configEpoch.get()) {
                    myTurnDone.countDown()
                    return@launch
                }
                var orderAwaited = false
                var latestSrcForTurn = ""
                var sentenceEndedInTurn = false
                var translatedSubtitleSeen = false
                var audioDeliveredInTurn = false
                var turnThrewError = false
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
                val astPrebuffer = AdaptiveStreamPrebuffer(
                    targetBytes = REMOTE_STREAM_PREBUFFER_BYTES,
                    maxTotalBytes = MAX_REMOTE_SPEAK_BYTES,
                    onEmit = { pcm ->
                        if (turnEpoch == configEpoch.get() &&
                            turnSeq >= highestCommittedTurnSeq.get() &&
                            canSpeakRemoteNow(settingsFlow.value) &&
                            pcm.isNotEmpty()
                        ) {
                            audioDeliveredInTurn = true
                            emitRemoteVoicePcm(pcm)
                        }
                    },
                )
                try {
                    liveInterpret2Engine.runSession(
                        sourceLang = remoteSrc,
                        targetLang = remoteTgt,
                        audioFrames16k = audioCh,
                        mode = mode,
                        streamAudioChunks = true,
                        onSourceSubtitle = { src ->
                            if (turnEpoch != configEpoch.get() || src.isEmpty()) return@runSession
                            latestSrcForTurn = src
                            if (!ensureRemoteOrderReady()) return@runSession
                            // R05/B02：按回合号及单会话内句末边界清理上一句旧译文，杜绝同会话连说两句短暂拼成「新原文 + 旧译文」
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
                            translatedSubtitleSeen = true
                            lastSubtitleSourceTurnSeq.set(turnSeq)
                            // R02：仅听译文（屏蔽原声）模式下，纯字幕成功不得清零语音播报连续失败计数
                            if (!settingsFlow.value.remoteMuteOriginalVoice) {
                                recordDownlinkSuccess()
                            }
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = if (latestSrcForTurn.isNotEmpty()) latestSrcForTurn else it.sourceSubtitle,
                                    translatedSubtitle = tr,
                                    lastError = "",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        },
                        onTranslatedAudio24k = { pcm24k ->
                            if (turnEpoch != configEpoch.get() || pcm24k.isEmpty()) return@runSession
                            if (!ensureRemoteOrderReady()) return@runSession
                            if (canSpeakRemoteNow(settingsFlow.value)) {
                                astPrebuffer.push(pcm24k)
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            sentenceEndedInTurn = true
                            if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                                astPrebuffer.finish()
                            } else {
                                astPrebuffer.reset()
                            }
                        },
                    )
                } catch (te: TimeoutCancellationException) {
                    turnThrewError = true
                    astPrebuffer.reset()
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
                        recordDownlinkFailure("同传连接超时")
                    }
                } catch (ce: CancellationException) {
                    turnThrewError = true
                    astPrebuffer.reset()
                    throw ce
                } catch (t: Throwable) {
                    turnThrewError = true
                    astPrebuffer.reset()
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
                        recordDownlinkFailure(t.message ?: "同传服务异常")
                    }
                } finally {
                    myTurnDone.countDown()
                    if (turnEpoch == configEpoch.get() && turnSeq >= highestCommittedTurnSeq.get()) {
                        astPrebuffer.finish()
                        // R02：同传 s2s 模式下本回合收到了译文字幕却全程未产出可播音频，记为一次语音播报失败
                        if (!turnThrewError && mode == "s2s" && translatedSubtitleSeen && !audioDeliveredInTurn) {
                            recordDownlinkFailure("同传仅返回字幕未返回可播语音")
                        }
                    } else {
                        astPrebuffer.reset()
                    }
                    jobRef?.let { activeTurnJobs.remove(it) }
                    if (activeTurnCh === audioCh) {
                        activeTurnCh = null
                    }
                    // 仅当前代次且该代次已无任何活跃任务时才置 listeningActive = false，避免旧会话晚退误清新品忙碌态（修复 B04）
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

        // 默认引擎：豆包 ASR + 火山方舟翻译（极速纯字幕，默认零 TTS 开销）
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
            // 并行预取 + 顺序消费队列：严格按回合与句内顺序配对原/译文并呈现，绝不出现 src2 + tr1 错配（修复 B02）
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
                            // R02：方舟路径下仅字幕成功不得清零语音播报失败计数（等 speakWorker 实际播报成功再清零）
                            if (!settingsFlow.value.remoteMuteOriginalVoice) {
                                recordDownlinkSuccess()
                            }
                            lastSubtitleSourceTurnSeq.set(turnSeq)
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = srcClause,
                                    translatedSubtitle = trText,
                                    lastError = "",
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                            if (canSpeakRemoteNow(settingsFlow.value)) {
                                val queued = QueuedRemoteSpeak(trText, turnEpoch)
                                if (!speakQueue.trySend(queued).isSuccess) {
                                    speakQueue.tryReceive()
                                    speakQueue.trySend(queued)
                                }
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
                            recordDownlinkFailure(t.message ?: "翻译服务异常")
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
                            runCatching {
                                textEngine.translate(
                                    TranslationRequest(
                                        text = cleaned,
                                        sourceLang = remoteSrc,
                                        targetLang = remoteTgt,
                                    ),
                                ).translatedText.trim()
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
                    recordDownlinkFailure("识别超时")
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
                    recordDownlinkFailure(t.message ?: "识别服务异常")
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
        consecutiveFailureCount.set(0)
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
        activeSpeakTurnJob?.cancel()
        activeSpeakTurnJob = null
    }

    private fun abortActiveTurn() {
        invalidateAllTurns()
    }

    /** 立即清空对方译文播报缓冲（如拔出耳机防回声或关闭播报时调用）。 */
    fun flushVoicePlayer() {
        while (speakQueue?.tryReceive()?.isSuccess == true) {
            // drop queued utterances
        }
        remoteVoicePlayer.flush()
    }

    fun clearSubtitles() {
        _metrics.value = _metrics.value.copy(
            sourceSubtitle = "",
            translatedSubtitle = "",
            lastError = "",
        )
    }

    fun stop() {
        lastRemoteSpeechAtMs = 0L
        mainJob?.cancel()
        mainJob = null
        selfTestFlushObserverJob?.cancel()
        selfTestFlushObserverJob = null
        abortActiveTurn()
        speakQueue?.close()
        speakQueue = null
        speakWorkerJob?.cancel()
        speakWorkerJob = null
        ttsPool.close()
        remoteVoicePlayer.release()
        _metrics.value = RemoteTranslationMetrics()
    }

    companion object {
        private const val TAG = "PhantomVoice.RemotePipe"
        private const val FRAME_MS = 20
        // 必须远大于 AudioFlinger Mix 2 实测 41ms 正常批次周期，仅在目标 App 真正停播时触发
        private const val FRAME_POLL_TIMEOUT_MS = 180L
        private const val IDLE_SPEECH_RESET_MS = 260L
        private const val PRE_ROLL_FRAMES = 20 // 400ms
        private const val START_SPEECH_FRAMES = 3 // 60ms
        private const val MAX_TURN_MS = 20_000L // 收紧单回合上限，避免游戏持续背景音/枪声长拖流计费
        private const val REMOTE_VAD_ONSET_RMS = 220 // 下行纯数字内录独立起音门限
        private const val REMOTE_VAD_SUSTAIN_RMS = 130 // 下行发言态维持迟滞门限
        private const val REMOTE_ECHO_TAIL_GUARD_MS = 350L
        // 420ms 起播水位（20,160B）：跨过豆包 3.0（375ms）与同传 2.0（255ms）首包后的云端块间空洞，确保开声流畅不卡顿
        private const val REMOTE_STREAM_PREBUFFER_BYTES = 24_000 * 2 * 420 / 1000
        private const val MAX_REMOTE_SPEAK_BYTES = 24_000 * 2 * 25
        /** 同代次下行相邻回合的有界等待上限：正常抖动严格 1->2 配对，超限跳过绝不出现 src2+tr1 错配。 */
        internal const val REMOTE_ORDER_WAIT_MS = 1_800L
        /** 开启「屏蔽对方原声」时，连续下行异常达到此次数即自动恢复对方原声防持续失声。 */
        private const val AUTO_RESTORE_FAILURE_THRESHOLD = 2
        /** 单人双机自测松手切回「听对方」后的短尾音静默冷却（ms），防止刚发出的句尾残响触发下行。 */
        private const val SELF_TEST_LISTEN_COOLDOWN_MS = 350L
    }
}
