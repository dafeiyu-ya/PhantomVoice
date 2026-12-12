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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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

private data class QueuedRemoteSpeak(
    val text: String,
    val epoch: Long,
)

data class RemoteTranslationMetrics(
    val listeningActive: Boolean = false,
    val sourceSubtitle: String = "",
    val translatedSubtitle: String = "",
    val lastError: String = "",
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
    private val isCommunicationMode: () -> Boolean = { false },
    private val textEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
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
        requireHeadsetRoute = { true },
    )
    private var mainJob: Job? = null
    private var speakWorkerJob: Job? = null
    @Volatile
    private var activeSpeakTurnJob: Job? = null
    private val activeTurnJobs = Collections.synchronizedSet(HashSet<Job>())
    private val activeListeningCount = AtomicInteger(0)
    private val configEpoch = AtomicLong(0L)
    private var activeTurnCh: Channel<ByteArray>? = null
    private var speakQueue: Channel<QueuedRemoteSpeak>? = null
    @Volatile
    private var lastRemoteSpeechAtMs: Long = 0L

    /** 供外放防串麦门控查询：当前下行是否正在（或刚结束 350ms 内）播放对方人声。 */
    fun isRecentlySpeaking(tailGuardMs: Long = REMOTE_ECHO_TAIL_GUARD_MS): Boolean {
        val ts = lastRemoteSpeechAtMs
        return ts > 0L && (System.currentTimeMillis() - ts) < tailGuardMs
    }

    fun start(remoteFrames: ReceiveChannel<ByteArray>) {
        stop()
        val sq = Channel<QueuedRemoteSpeak>(capacity = 8)
        speakQueue = sq

        speakWorkerJob = scope.launch(Dispatchers.IO) {
            for (item in sq) {
                if (item.epoch != configEpoch.get()) continue
                val cfg = settingsFlow.value
                if (cfg.sceneMode != SceneMode.TRANSLATE ||
                    !cfg.remoteListenEnabled ||
                    !cfg.remoteSpeakTranslation ||
                    !headsetConnectedFlow.value
                ) {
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
                                    live.sceneMode == SceneMode.TRANSLATE &&
                                    live.remoteListenEnabled &&
                                    live.remoteSpeakTranslation &&
                                    headsetConnectedFlow.value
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
                            live.sceneMode == SceneMode.TRANSLATE &&
                            live.remoteListenEnabled &&
                            live.remoteSpeakTranslation &&
                            headsetConnectedFlow.value
                        ) {
                            val fullPcm = sentenceBuf.toByteArray()
                            if (fullPcm.isNotEmpty()) {
                                remoteVoicePlayer.write24kMono(fullPcm)
                                Log.i(TAG, "REMOTE_SPEAK_FULL_EMIT bytes=${fullPcm.size} chars=${item.text.length}")
                            }
                        }
                    } catch (te: TimeoutCancellationException) {
                        if (item.epoch == configEpoch.get()) {
                            Log.w(TAG, "REMOTE_TTS_TIMEOUT: ${te.message}")
                            _metrics.update { it.copy(lastError = "对方译文播报超时，请稍后重试") }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (item.epoch == configEpoch.get()) {
                            Log.w(TAG, "REMOTE_TTS_ERR: ${t.message}")
                            _metrics.update {
                                it.copy(lastError = "对方译文播报失败：${t.message ?: "合成异常"}")
                            }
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
            var wasSpeakEnabled = settingsFlow.value.remoteSpeakTranslation && headsetConnectedFlow.value
            var lastEngine = settingsFlow.value.translationEngine
            var lastRemoteSrc = settingsFlow.value.remoteSourceLang
            var lastRemoteTgt = settingsFlow.value.remoteTargetLang

            fun drainSpeakQueue() {
                while (sq.tryReceive().isSuccess) {
                    // drop stale queued utterances
                }
            }

            fun prewarmDownlinkTtsIfNeeded(cfg: PhantomSettings) {
                if (cfg.sceneMode == SceneMode.TRANSLATE &&
                    cfg.remoteListenEnabled &&
                    cfg.remoteSpeakTranslation &&
                    headsetConnectedFlow.value &&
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
                    val speakNow = settings.remoteSpeakTranslation && headsetConnectedFlow.value
                    val enabled = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled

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

        val (remoteSrc, remoteTgt) = TranslationLanguages.resolveRemotePair(
            remoteSourceCode = settings.remoteSourceLang,
            remoteTargetCode = settings.remoteTargetLang,
            engineType = settings.translationEngine,
        )

        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured()) {
                _metrics.update { it.copy(lastError = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key") }
                audioCh.close()
                activeTurnCh = null
                return audioCh
            }
            val mode = if (settings.remoteSpeakTranslation && headsetConnectedFlow.value) "s2s" else "s2t"
            lateinit var jobRef: Job
            jobRef = scope.launch(Dispatchers.IO) {
                if (turnEpoch != configEpoch.get()) return@launch
                activeListeningCount.incrementAndGet()
                _metrics.update { it.copy(listeningActive = true, lastError = "") }
                val astPrebuffer = AdaptiveStreamPrebuffer(
                    targetBytes = REMOTE_STREAM_PREBUFFER_BYTES,
                    maxTotalBytes = MAX_REMOTE_SPEAK_BYTES,
                    onEmit = { pcm ->
                        if (turnEpoch == configEpoch.get() &&
                            settingsFlow.value.remoteSpeakTranslation &&
                            headsetConnectedFlow.value &&
                            pcm.isNotEmpty()
                        ) {
                            remoteVoicePlayer.write24kMono(pcm)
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
                            if (turnEpoch == configEpoch.get() && src.isNotEmpty()) {
                                _metrics.update { it.copy(sourceSubtitle = src) }
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (turnEpoch == configEpoch.get() && tr.isNotEmpty()) {
                                _metrics.update { it.copy(translatedSubtitle = tr, lastError = "") }
                            }
                        },
                        onTranslatedAudio24k = { pcm24k ->
                            if (turnEpoch == configEpoch.get() &&
                                settingsFlow.value.remoteSpeakTranslation &&
                                headsetConnectedFlow.value &&
                                pcm24k.isNotEmpty()
                            ) {
                                astPrebuffer.push(pcm24k)
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            if (turnEpoch == configEpoch.get()) {
                                astPrebuffer.finish()
                            } else {
                                astPrebuffer.reset()
                            }
                        },
                    )
                } catch (te: TimeoutCancellationException) {
                    astPrebuffer.reset()
                    if (turnEpoch == configEpoch.get()) {
                        Log.w(TAG, "REMOTE_AST2_TIMEOUT: ${te.message}")
                        _metrics.update { it.copy(lastError = "对方语音同传超时，请稍后重试") }
                    }
                } catch (ce: CancellationException) {
                    astPrebuffer.reset()
                    throw ce
                } catch (t: Throwable) {
                    astPrebuffer.reset()
                    if (turnEpoch == configEpoch.get()) {
                        Log.w(TAG, "REMOTE_AST2_ERR: ${t.message}")
                        _metrics.update { it.copy(lastError = t.message ?: "对方语音同传失败") }
                    }
                } finally {
                    if (turnEpoch == configEpoch.get()) {
                        astPrebuffer.finish()
                    } else {
                        astPrebuffer.reset()
                    }
                    activeTurnJobs.remove(jobRef)
                    if (activeTurnCh === audioCh) {
                        activeTurnCh = null
                    }
                    val remaining = activeListeningCount.decrementAndGet().coerceAtLeast(0)
                    if (remaining == 0) {
                        _metrics.update { it.copy(listeningActive = false) }
                    }
                }
            }
            activeTurnJobs.add(jobRef)
            return audioCh
        }

        // 默认引擎：豆包 ASR + 火山方舟翻译（极速纯字幕，默认零 TTS 开销）
        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured()) {
            _metrics.update { it.copy(lastError = "请先在「设置 → 豆包语音服务」填入 API Key") }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }
        if (!settings.arkTranslation.isConfigured()) {
            _metrics.update { it.copy(lastError = "请先在「设置 → 翻译引擎」填入火山方舟 API Key") }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }

        lateinit var jobRef: Job
        jobRef = scope.launch(Dispatchers.IO) {
            if (turnEpoch != configEpoch.get()) return@launch
            activeListeningCount.incrementAndGet()
            _metrics.update { it.copy(listeningActive = true, lastError = "") }
            // 并行预取 + 顺序消费队列：即使短句比前面长句先译完，也严格按发言先后顺序呈现字幕与播报，绝不倒盖乱序
            val orderedQueue = Channel<Deferred<Result<String>>>(capacity = 16)
            val orderedConsumer = launch(Dispatchers.IO) {
                for (deferred in orderedQueue) {
                    val res = try {
                        deferred.await()
                    } catch (ce: CancellationException) {
                        throw ce
                    }
                    if (turnEpoch != configEpoch.get()) continue
                    res.onSuccess { trText ->
                        if (trText.isNotEmpty() && turnEpoch == configEpoch.get()) {
                            _metrics.update {
                                it.copy(
                                    translatedSubtitle = trText,
                                    lastError = "",
                                )
                            }
                            if (settingsFlow.value.remoteSpeakTranslation && headsetConnectedFlow.value) {
                                val queued = QueuedRemoteSpeak(trText, turnEpoch)
                                if (!speakQueue.trySend(queued).isSuccess) {
                                    speakQueue.tryReceive()
                                    speakQueue.trySend(queued)
                                }
                            }
                        }
                    }.onFailure { t ->
                        if (turnEpoch == configEpoch.get()) {
                            Log.w(TAG, "REMOTE_ARK_ERR: ${t.message}")
                            _metrics.update { it.copy(lastError = t.message ?: "对方字幕翻译失败") }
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
                        if (turnEpoch == configEpoch.get() && cleaned.isNotEmpty()) {
                            _metrics.update { it.copy(sourceSubtitle = cleaned) }
                        }
                    },
                    onDefiniteClause = { clause ->
                        val cleaned = clause.trim()
                        if (cleaned.isEmpty() || turnEpoch != configEpoch.get()) return@runAsrStream
                        _metrics.update { it.copy(sourceSubtitle = cleaned) }
                        val job = async(Dispatchers.IO) {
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
                        if (!orderedQueue.trySend(job).isSuccess) {
                            orderedQueue.tryReceive().getOrNull()?.cancel()
                            orderedQueue.trySend(job)
                        }
                    },
                )
            } catch (te: TimeoutCancellationException) {
                if (turnEpoch == configEpoch.get()) {
                    Log.w(TAG, "REMOTE_ASR_TIMEOUT: ${te.message}")
                    _metrics.update { it.copy(lastError = "对方语音识别超时") }
                }
            } catch (ce: CancellationException) {
                orderedConsumer.cancel()
                throw ce
            } catch (t: Throwable) {
                if (turnEpoch == configEpoch.get()) {
                    Log.w(TAG, "REMOTE_ASR_ERR: ${t.message}")
                    _metrics.update { it.copy(lastError = t.message ?: "对方语音识别失败") }
                }
            } finally {
                orderedQueue.close()
                if (turnEpoch == configEpoch.get()) {
                    runCatching { orderedConsumer.join() }
                } else {
                    orderedConsumer.cancel()
                }
                activeTurnJobs.remove(jobRef)
                if (activeTurnCh === audioCh) {
                    activeTurnCh = null
                }
                val remaining = activeListeningCount.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0) {
                    _metrics.update { it.copy(listeningActive = false) }
                }
            }
        }
        activeTurnJobs.add(jobRef)
        return audioCh
    }

    private fun invalidateAllTurns() {
        configEpoch.incrementAndGet()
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
        activeListeningCount.set(0)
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
    }
}
