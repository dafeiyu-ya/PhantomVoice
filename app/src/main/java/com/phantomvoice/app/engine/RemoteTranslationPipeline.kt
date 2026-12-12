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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
        idlePauseTimeoutMs = 650L,
        isCommunicationMode = isCommunicationMode,
    )
    private var mainJob: Job? = null
    private var speakWorkerJob: Job? = null
    private var activeTurnJob: Job? = null
    private var activeTurnCh: Channel<ByteArray>? = null
    private var speakQueue: Channel<String>? = null
    @Volatile
    private var lastRemoteSpeechAtMs: Long = 0L

    /** 供外放防串麦门控查询：当前下行是否正在（或刚结束 350ms 内）播放对方人声。 */
    fun isRecentlySpeaking(tailGuardMs: Long = REMOTE_ECHO_TAIL_GUARD_MS): Boolean {
        val ts = lastRemoteSpeechAtMs
        return ts > 0L && (System.currentTimeMillis() - ts) < tailGuardMs
    }

    fun start(remoteFrames: ReceiveChannel<ByteArray>) {
        stop()
        val sq = Channel<String>(capacity = 8)
        speakQueue = sq

        speakWorkerJob = scope.launch(Dispatchers.IO) {
            for (text in sq) {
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
                var streamedBytes = 0
                val prebuffer = AdaptiveStreamPrebuffer(
                    targetBytes = REMOTE_STREAM_PREBUFFER_BYTES,
                    maxTotalBytes = MAX_REMOTE_SPEAK_BYTES,
                    onEmit = { pcm ->
                        val live = settingsFlow.value
                        if (pcm.isNotEmpty() &&
                            live.sceneMode == SceneMode.TRANSLATE &&
                            live.remoteListenEnabled &&
                            live.remoteSpeakTranslation &&
                            headsetConnectedFlow.value
                        ) {
                            streamedBytes += pcm.size
                            remoteVoicePlayer.write24kMono(pcm)
                        }
                    },
                )
                try {
                    // 流式起播 + 400ms 防抖水位：攒够 400ms 即刻直推本地耳机，后续分片 0 等待续播，
                    // 搭配 650ms 空闲收尾阈值与预热 ttsPool 长连接，兼顾极速首字与蓝牙 SCO 不断音。
                    ttsPool.synthesizeStream(
                        config = ttsConfig,
                        speakerId = cfg.speakerId,
                        text = text,
                        onAudio24k = { chunk ->
                            val live = settingsFlow.value
                            if (live.sceneMode == SceneMode.TRANSLATE &&
                                live.remoteListenEnabled &&
                                live.remoteSpeakTranslation &&
                                headsetConnectedFlow.value
                            ) {
                                prebuffer.push(chunk)
                            }
                        },
                    )
                    prebuffer.finish()
                    if (streamedBytes > 0) {
                        Log.i(TAG, "REMOTE_SPEAK_STREAM_DONE bytes=$streamedBytes chars=${text.length}")
                    }
                } catch (ce: CancellationException) {
                    prebuffer.reset()
                    throw ce
                } catch (t: Throwable) {
                    prebuffer.reset()
                    Log.w(TAG, "REMOTE_TTS_ERR: ${t.message}")
                    _metrics.value = _metrics.value.copy(
                        lastError = "对方译文播报失败：${t.message ?: "合成异常"}",
                    )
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
                        // 关闭对方译文语音播报时立刻清掉缓冲与待播队列，避免继续播完半句话
                        drainSpeakQueue()
                        remoteVoicePlayer.flush()
                    } else if (!wasSpeakEnabled && speakNow && enabled) {
                        prewarmDownlinkTtsIfNeeded(settings)
                    }
                    wasSpeakEnabled = speakNow

                    if (!enabled) {
                        if (wasEnabled) {
                            wasEnabled = false
                            abortActiveTurn()
                            drainSpeakQueue()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                            remoteVoicePlayer.flush()
                            _metrics.value = RemoteTranslationMetrics()
                        }
                        continue
                    }

                    // 切换翻译引擎或更改对方/接收语种时立即中断旧回合，杜绝老配置继续跑完覆写字幕
                    val configChanged = settings.translationEngine != lastEngine ||
                        settings.remoteSourceLang != lastRemoteSrc ||
                        settings.remoteTargetLang != lastRemoteTgt
                    if (configChanged) {
                        lastEngine = settings.translationEngine
                        lastRemoteSrc = settings.remoteSourceLang
                        lastRemoteTgt = settings.remoteTargetLang
                        abortActiveTurn()
                        drainSpeakQueue()
                        preRoll.clear()
                        consecutiveSpeech = 0
                        consecutiveSilence = 0
                        remoteVoicePlayer.flush()
                        _metrics.value = _metrics.value.copy(
                            listeningActive = false,
                            lastError = "",
                        )
                    }

                    if (!wasEnabled) {
                        wasEnabled = true
                        prewarmDownlinkTtsIfNeeded(settings)
                    }

                    val isAst2 = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
                    val silenceCloseMs = (settings.endpointSilenceMs + 180).coerceAtLeast(380).toLong()
                    // 同传 2.0 在目标应用持续有音轨流时保持 4 秒热尾窗（连续对话 0 握手）；
                    // 若目标应用完全停播（frame == null）仍按 silenceCloseMs 及时收句，不挂死尾句。
                    val silenceCloseFrames = if (isAst2) {
                        (AST2_REMOTE_WARM_TAIL_MS / FRAME_MS).toInt()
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
        speakQueue: Channel<String>,
    ): Channel<ByteArray> {
        val audioCh = Channel<ByteArray>(capacity = 256)
        activeTurnCh = audioCh

        val (remoteSrc, remoteTgt) = TranslationLanguages.resolveRemotePair(
            remoteSourceCode = settings.remoteSourceLang,
            remoteTargetCode = settings.remoteTargetLang,
            engineType = settings.translationEngine,
        )

        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured()) {
                _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key")
                audioCh.close()
                activeTurnCh = null
                return audioCh
            }
            val mode = if (settings.remoteSpeakTranslation && headsetConnectedFlow.value) "s2s" else "s2t"
            activeTurnJob = scope.launch(Dispatchers.IO) {
                _metrics.value = _metrics.value.copy(listeningActive = true, lastError = "")
                val astPrebuffer = AdaptiveStreamPrebuffer(
                    targetBytes = REMOTE_STREAM_PREBUFFER_BYTES,
                    maxTotalBytes = MAX_REMOTE_SPEAK_BYTES,
                    onEmit = { pcm ->
                        if (settingsFlow.value.remoteSpeakTranslation &&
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
                            if (src.isNotEmpty()) {
                                _metrics.value = _metrics.value.copy(sourceSubtitle = src)
                            }
                        },
                        onTranslatedSubtitle = { tr ->
                            if (tr.isNotEmpty()) {
                                _metrics.value = _metrics.value.copy(translatedSubtitle = tr, lastError = "")
                            }
                        },
                        onTranslatedAudio24k = { pcm24k ->
                            if (settingsFlow.value.remoteSpeakTranslation &&
                                headsetConnectedFlow.value &&
                                pcm24k.isNotEmpty()
                            ) {
                                astPrebuffer.push(pcm24k)
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            astPrebuffer.finish()
                        },
                    )
                } catch (ce: CancellationException) {
                    astPrebuffer.reset()
                    throw ce
                } catch (t: Throwable) {
                    astPrebuffer.reset()
                    Log.w(TAG, "REMOTE_AST2_ERR: ${t.message}")
                    _metrics.value = _metrics.value.copy(lastError = t.message ?: "对方语音同传失败")
                } finally {
                    astPrebuffer.finish()
                    if (activeTurnCh === audioCh) {
                        activeTurnCh = null
                        _metrics.value = _metrics.value.copy(listeningActive = false)
                    }
                }
            }
            return audioCh
        }

        // 默认引擎：豆包 ASR + 火山方舟翻译（极速纯字幕，默认零 TTS 开销）
        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured()) {
            _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 豆包语音服务」填入 API Key")
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }
        if (!settings.arkTranslation.isConfigured()) {
            _metrics.value = _metrics.value.copy(lastError = "请先在「设置 → 翻译引擎」填入火山方舟 API Key")
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }

        activeTurnJob = scope.launch(Dispatchers.IO) {
            _metrics.value = _metrics.value.copy(listeningActive = true, lastError = "")
            // 并行预取 + 顺序消费队列：即使短句比前面长句先译完，也严格按发言先后顺序呈现字幕与播报，绝不倒盖乱序
            val orderedQueue = Channel<Deferred<Result<String>>>(capacity = 16)
            val orderedConsumer = launch(Dispatchers.IO) {
                for (deferred in orderedQueue) {
                    val res = try {
                        deferred.await()
                    } catch (ce: CancellationException) {
                        throw ce
                    }
                    res.onSuccess { trText ->
                        if (trText.isNotEmpty()) {
                            _metrics.value = _metrics.value.copy(
                                translatedSubtitle = trText,
                                lastError = "",
                            )
                            if (settingsFlow.value.remoteSpeakTranslation && headsetConnectedFlow.value) {
                                if (!speakQueue.trySend(trText).isSuccess) {
                                    speakQueue.tryReceive()
                                    speakQueue.trySend(trText)
                                }
                            }
                        }
                    }.onFailure { t ->
                        Log.w(TAG, "REMOTE_ARK_ERR: ${t.message}")
                        _metrics.value = _metrics.value.copy(lastError = t.message ?: "对方字幕翻译失败")
                    }
                }
            }
            try {
                DoubaoStreamingClients.runAsrStream(
                    config = asrConfig,
                    audioFrames = audioCh,
                    endpointSilenceMs = settings.endpointSilenceMs,
                    splitMode = ClauseSplitMode.STRONG_PUNCT_ONLY,
                    onPreview = { text ->
                        val cleaned = text.trim()
                        if (cleaned.isNotEmpty()) {
                            _metrics.value = _metrics.value.copy(sourceSubtitle = cleaned)
                        }
                    },
                    onDefiniteClause = { clause ->
                        val cleaned = clause.trim()
                        if (cleaned.isEmpty()) return@runAsrStream
                        _metrics.value = _metrics.value.copy(sourceSubtitle = cleaned)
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
            } catch (ce: CancellationException) {
                orderedConsumer.cancel()
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "REMOTE_ASR_ERR: ${t.message}")
                _metrics.value = _metrics.value.copy(lastError = t.message ?: "对方语音识别失败")
            } finally {
                orderedQueue.close()
                runCatching { orderedConsumer.join() }
                if (activeTurnCh === audioCh) {
                    activeTurnCh = null
                    _metrics.value = _metrics.value.copy(listeningActive = false)
                }
            }
        }
        return audioCh
    }

    private fun abortActiveTurn() {
        activeTurnCh?.close()
        activeTurnCh = null
        activeTurnJob?.cancel()
        activeTurnJob = null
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
        private const val AST2_REMOTE_WARM_TAIL_MS = 3_000L // 同传 2.0 连续听译 3 秒热尾窗
        private const val REMOTE_VAD_ONSET_RMS = 220 // 下行纯数字内录独立起音门限
        private const val REMOTE_VAD_SUSTAIN_RMS = 130 // 下行发言态维持迟滞门限
        private const val REMOTE_ECHO_TAIL_GUARD_MS = 350L
        private const val REMOTE_STREAM_PREBUFFER_BYTES = 24_000 * 2 * 400 / 1000 // 400ms 起播防抖水位（19,200B）
        private const val MAX_REMOTE_SPEAK_BYTES = 24_000 * 2 * 25
    }
}
