package com.phantomvoice.app.engine

import android.util.Log
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.data.DoubaoEndpointConfig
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
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
 * 听对方实时双语字幕与语音播报管线（仅在 `SceneMode.TRANSLATE && remoteListenEnabled` 时激活）：
 * - 消费子进程零 Hook 白名单播放内录（16kHz 单声道 PCM）：
 *   - 默认仅字幕模式：对方原声无损直出，同传 2.0 走 `s2t`、方舟走纯文字转译（零下行 TTS 费用）；
 *   - 开启「翻译对方声音」：音频桥硬件级静音已选下行轨原声，同传 2.0 切 `s2s` 流式复刻、方舟复用当前 3.0 音色经独立连接池流式合成直出耳机。
 */
class RemoteTranslationPipeline(
    private val scope: CoroutineScope,
    private val settingsFlow: StateFlow<PhantomSettings>,
    private val isHeadsetConnected: () -> Boolean = { true },
    private val isCommunicationMode: () -> Boolean = { false },
    private val onUnsafePlaybackRoute: () -> Unit = {},
    private val onRemoteTtsPlaybackError: (String) -> Unit = {},
    private val onDubbingUnavailable: (String) -> Unit = {},
    private val textEngine: TextTranslationEngine = VolcArkTranslationEngine { settingsFlow.value.arkTranslation },
    private val liveInterpret2Engine: RealtimeSpeechTranslationEngine = VolcLiveInterpret2Engine { settingsFlow.value.effectiveLiveInterpret2Config() },
    private val ttsStreamOverride: (suspend (DoubaoEndpointConfig, String, String, suspend (ByteArray) -> Unit) -> Unit)? = null,
    private val remotePlayerTrackFactory: ((usage: Int, sampleRate: Int, bufferBytes: Int) -> android.media.AudioTrack?)? = null,
) {
    private val _metrics = MutableStateFlow(RemoteTranslationMetrics())
    val metrics: StateFlow<RemoteTranslationMetrics> = _metrics.asStateFlow()

    private val consecutiveDubbingFailures = AtomicInteger(0)
    private val dubbingFallbackEpoch = AtomicLong(-1L)
    private val remoteTtsPool = DoubaoTtsConnectionPool()
    private val remotePlayer = LocalMonitorPlayer(
        maxQueueBytes = REMOTE_PLAYER_MAX_QUEUE_BYTES,
        isCommunicationMode = isCommunicationMode,
        requireHeadsetRoute = { true },
        onUnsafeRouteDetected = onUnsafePlaybackRoute,
        onPlaybackSuccess = { consecutiveDubbingFailures.set(0) },
        onPlaybackError = { errMsg ->
            onRemoteTtsPlaybackError(errMsg)
            recordDubbingFailure(configEpoch.get(), errMsg, fatal = true)
        },
        trackFactory = remotePlayerTrackFactory,
    )
    private data class RemoteTtsTask(
        val epoch: Long,
        val text: String,
    )

    private var prewarmJob: Job? = null
    private var mainJob: Job? = null
    private var remoteTtsWorkerJob: Job? = null
    @Volatile
    private var activeRemoteTtsTurnJob: Job? = null
    private var remoteTtsQueue: Channel<RemoteTtsTask>? = null
    private val activeTurnJobs = Collections.synchronizedSet(HashSet<Job>())
    private val configEpoch = AtomicLong(0L)
    private val turnSeqCounter = AtomicLong(0L)
    private val highestCommittedTurnSeq = AtomicLong(0L)
    private val highestSubtitleTurnSeq = AtomicLong(0L)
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

    /** 字幕单调水位校验：与音频保序解耦，防止第 2 句刚开口出字幕就超时推进音频水位杀死第 1 句整句语音。 */
    private fun claimOrCheckRemoteSubtitleOrder(turnSeq: Long): Boolean {
        while (true) {
            val cur = highestSubtitleTurnSeq.get()
            if (turnSeq < cur) return false
            if (turnSeq == cur) return true
            if (highestSubtitleTurnSeq.compareAndSet(cur, turnSeq)) return true
        }
    }

    /**
     * A03：配音开启期间若输出通道持续不可用（致命错误立即降级，瞬时云端异常连续 3 次降级），
     * 立刻清空播报缓冲并回调服务关闭配音恢复对方原声，杜绝「原声被静音、译声又出不来」的双哑黑洞。
     */
    private fun recordDubbingFailure(epoch: Long, reason: String, fatal: Boolean) {
        if (epoch != configEpoch.get()) return
        val cur = settingsFlow.value
        val dubbingOn = cur.sceneMode == SceneMode.TRANSLATE &&
            cur.remoteListenEnabled &&
            cur.remoteVoiceDubbingEnabled &&
            isHeadsetConnected()
        _metrics.update {
            it.copy(
                lastError = reason,
                subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
            )
        }
        if (!dubbingOn) return
        val hits = if (fatal) DUBBING_CONSECUTIVE_FAILURE_THRESHOLD else consecutiveDubbingFailures.incrementAndGet()
        if (hits >= DUBBING_CONSECUTIVE_FAILURE_THRESHOLD && dubbingFallbackEpoch.getAndSet(epoch) != epoch) {
            consecutiveDubbingFailures.set(0)
            remotePlayer.flush()
            runCatching { onDubbingUnavailable(reason) }
        }
    }

    /** 供外放防串麦门控查询：当前下行是否正在（或刚结束 350ms 内）播放对方人声或译文语音。 */
    fun isRecentlySpeaking(tailGuardMs: Long = REMOTE_ECHO_TAIL_GUARD_MS): Boolean {
        if (remotePlayer.isCurrentlyPlaying()) return true
        val ts = lastRemoteSpeechAtMs
        return ts > 0L && (System.currentTimeMillis() - ts) < tailGuardMs
    }

    private fun isRemoteListenActiveNow(): Boolean {
        val cur = settingsFlow.value
        return cur.sceneMode == SceneMode.TRANSLATE && cur.remoteListenEnabled
    }

    private fun isRemoteDubbingAllowedNow(epoch: Long): Boolean {
        if (epoch != configEpoch.get()) return false
        val cur = settingsFlow.value
        return cur.sceneMode == SceneMode.TRANSLATE &&
            cur.remoteListenEnabled &&
            cur.remoteVoiceDubbingEnabled &&
            isHeadsetConnected()
    }

    /** M01：关闭听对方或切离实时翻译时同步失效在途回合与播报队列，不等 180ms 收帧轮询。 */
    fun onListenConfigChanged(active: Boolean) {
        if (!active) {
            invalidateAllTurns()
            remotePlayer.flush()
            _metrics.update {
                it.copy(
                    listeningActive = false,
                    sourceSubtitle = "",
                    translatedSubtitle = "",
                    lastError = "",
                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                )
            }
        }
    }

    /** 立即清空下行译文播报缓冲（如拔出耳机防啸叫或关闭播报时调用）。 */
    fun flushPlayback() {
        remotePlayer.flush()
    }

    private fun scheduleRemoteTtsPrewarm(settings: PhantomSettings) {
        val wantArkDubbing = settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled &&
            settings.remoteVoiceDubbingEnabled &&
            settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION &&
            HeadsetAudioGuard.canEnableRemoteVoiceDubbing(isHeadsetConnected()) &&
            ttsStreamOverride == null
        if (wantArkDubbing) {
            prewarmJob?.cancel()
            prewarmJob = scope.launch(Dispatchers.IO) {
                remoteTtsPool.prewarm(settings.effectiveTtsConfig(), settings.speakerId)
            }
        } else {
            prewarmJob?.cancel()
            prewarmJob = null
            remoteTtsPool.dropIdle()
        }
    }

    private val startGeneration = AtomicLong(0L)

    fun start(remoteFrames: ReceiveChannel<ByteArray>) {
        stop()
        val myStartGen = startGeneration.incrementAndGet()
        remoteTtsPool.reopen()
        remotePlayer.reopen()
        val ttsCh = Channel<RemoteTtsTask>(capacity = 4)
        remoteTtsQueue = ttsCh
        // 独立有序下行 TTS 合成消费者：绝不阻塞字幕更新与回合保序，单句失败隔离不影响后续播报
        remoteTtsWorkerJob = scope.launch(Dispatchers.IO) {
            for (task in ttsCh) {
                if (task.epoch != configEpoch.get()) continue
                val curSettings = settingsFlow.value
                if (curSettings.sceneMode != SceneMode.TRANSLATE ||
                    !curSettings.remoteListenEnabled ||
                    !curSettings.remoteVoiceDubbingEnabled ||
                    !isHeadsetConnected()
                ) {
                    continue
                }
                val ttsCfg = curSettings.effectiveTtsConfig()
                val speakerId = curSettings.speakerId
                if (!ttsCfg.isConfigured() && ttsStreamOverride == null) {
                    if (task.epoch == configEpoch.get()) {
                        recordDubbingFailure(
                            epoch = task.epoch,
                            reason = "请先在「设置 → 豆包语音服务」填入火山引擎 API Key",
                            fatal = true,
                        )
                    }
                    continue
                }
                // 使用 scope.launch + LAZY 先登记后校验，与上行一致做 450ms TTS 3.0 起播防抖且失效即刻中断流
                val synthJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    val prebuf = ByteArrayOutputStream(REMOTE_TTS3_PREBUFFER_BYTES * 2)
                    var prebufFlushed = false
                    var receivedAudioBytes = 0
                    fun flushPrebufIfAllowed() {
                        if (prebuf.size() <= 0) return
                        if (isRemoteDubbingAllowedNow(task.epoch)) {
                            lastRemoteSpeechAtMs = System.currentTimeMillis()
                            remotePlayer.write24kMono(prebuf.toByteArray())
                        }
                        prebuf.reset()
                    }
                    try {
                        val emitChunk: suspend (ByteArray) -> Unit = { pcm24k ->
                            if (!isRemoteDubbingAllowedNow(task.epoch)) {
                                throw CancellationException("stale remote tts")
                            }
                            if (pcm24k.isNotEmpty()) {
                                receivedAudioBytes += pcm24k.size
                                if (!prebufFlushed) {
                                    prebuf.write(pcm24k)
                                    if (prebuf.size() >= REMOTE_TTS3_PREBUFFER_BYTES) {
                                        prebufFlushed = true
                                        flushPrebufIfAllowed()
                                    }
                                } else {
                                    lastRemoteSpeechAtMs = System.currentTimeMillis()
                                    remotePlayer.write24kMono(pcm24k)
                                }
                            }
                        }
                        val override = ttsStreamOverride
                        if (override != null) {
                            override(ttsCfg, speakerId, task.text, emitChunk)
                        } else {
                            remoteTtsPool.synthesizeStream(
                                config = ttsCfg,
                                speakerId = speakerId,
                                text = task.text,
                                onAudio24k = emitChunk,
                            )
                        }
                        if (!prebufFlushed) {
                            prebufFlushed = true
                            flushPrebufIfAllowed()
                        }
                        // H04：合成正常返回但 0 字节音频时计入无声失败，连续达阈值自动恢复对方原声
                        if (receivedAudioBytes == 0 && isRemoteDubbingAllowedNow(task.epoch)) {
                            recordDubbingFailure(
                                epoch = task.epoch,
                                reason = "对方译文语音未返回音频数据",
                                fatal = false,
                            )
                        }
                    } catch (te: TimeoutCancellationException) {
                        // H04：TimeoutCancellationException 是 CancellationException 子类，必须在 ce 之前单独捕获，
                        // 仅当当前配音仍有效且非外部取消时计入无声失败
                        if (isRemoteDubbingAllowedNow(task.epoch)) {
                            Log.w(TAG, "REMOTE_TTS_TIMEOUT: ${te.message}")
                            recordDubbingFailure(
                                epoch = task.epoch,
                                reason = "对方译文语音合成超时",
                                fatal = false,
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "REMOTE_TTS_ERR: ${t.message}")
                        if (task.epoch == configEpoch.get()) {
                            recordDubbingFailure(
                                epoch = task.epoch,
                                reason = t.message ?: "对方译文语音合成失败",
                                fatal = false,
                            )
                        }
                    }
                }
                activeRemoteTtsTurnJob = synthJob
                if (!isRemoteDubbingAllowedNow(task.epoch)) {
                    synthJob.cancel()
                    if (activeRemoteTtsTurnJob === synthJob) activeRemoteTtsTurnJob = null
                    continue
                }
                synthJob.start()
                try {
                    synthJob.join()
                } catch (ce: CancellationException) {
                    synthJob.cancel()
                    throw ce
                } finally {
                    if (activeRemoteTtsTurnJob === synthJob) {
                        activeRemoteTtsTurnJob = null
                    }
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
            var lastEngine = settingsFlow.value.translationEngine
            var lastRemoteSrc = settingsFlow.value.remoteSourceLang
            var lastRemoteTgt = settingsFlow.value.remoteTargetLang
            var lastVoiceDubbing = settingsFlow.value.remoteVoiceDubbingEnabled
            var lastSpeakerId = settingsFlow.value.speakerId
            var lastAst2Denoise = settingsFlow.value.liveInterpret2.denoise
            var lastHeadsetState = isHeadsetConnected()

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

                    if (!enabled) {
                        if (wasEnabled) {
                            wasEnabled = false
                            invalidateAllTurns()
                            remotePlayer.flush()
                            remoteTtsPool.dropIdle()
                            preRoll.clear()
                            consecutiveSpeech = 0
                            consecutiveSilence = 0
                            _metrics.value = RemoteTranslationMetrics()
                        }
                        continue
                    }

                    // 切换翻译引擎、更改对方/接收语种、降噪开关、或开关语音播报时递增代次并取消全部在途旧回合
                    val headsetNow = isHeadsetConnected()
                    val ast2HeadsetRecovered = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2 &&
                        settings.remoteVoiceDubbingEnabled && !lastHeadsetState && headsetNow
                    lastHeadsetState = headsetNow
                    val configChanged = settings.translationEngine != lastEngine ||
                        settings.remoteSourceLang != lastRemoteSrc ||
                        settings.remoteTargetLang != lastRemoteTgt ||
                        settings.remoteVoiceDubbingEnabled != lastVoiceDubbing ||
                        settings.liveInterpret2.denoise != lastAst2Denoise ||
                        ast2HeadsetRecovered
                    if (configChanged) {
                        lastEngine = settings.translationEngine
                        lastRemoteSrc = settings.remoteSourceLang
                        lastRemoteTgt = settings.remoteTargetLang
                        lastVoiceDubbing = settings.remoteVoiceDubbingEnabled
                        lastSpeakerId = settings.speakerId
                        lastAst2Denoise = settings.liveInterpret2.denoise
                        invalidateAllTurns()
                        remotePlayer.flush()
                        scheduleRemoteTtsPrewarm(settings)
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
                    } else if (settings.speakerId != lastSpeakerId) {
                        lastSpeakerId = settings.speakerId
                        scheduleRemoteTtsPrewarm(settings)
                    }

                    if (!wasEnabled) {
                        wasEnabled = true
                        scheduleRemoteTtsPrewarm(settings)
                    }

                    val isAst2 = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
                    // 上下行同传 2.0 统一收紧为 endpointSilenceMs + 200ms（默认 600ms，下限 480ms），且断流停帧与连续静音共用同一窗口
                    val silenceCloseFrames = if (isAst2) {
                        ((settings.endpointSilenceMs + 200) / FRAME_MS).coerceAtLeast(24)
                    } else {
                        ((settings.endpointSilenceMs + 180) / FRAME_MS).coerceAtLeast(19)
                    }
                    val silenceCloseMs = (silenceCloseFrames * FRAME_MS).toLong()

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
                if (startGeneration.get() == myStartGen) {
                    abortActiveTurn()
                }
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
        val dubbingActive = settings.remoteVoiceDubbingEnabled &&
            HeadsetAudioGuard.canEnableRemoteVoiceDubbing(isHeadsetConnected())

        if (settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            if (!settings.effectiveLiveInterpret2Config().isConfigured() &&
                liveInterpret2Engine is VolcLiveInterpret2Engine
            ) {
                myTurnDone.countDown()
                val err = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填入火山引擎 API Key"
                if (dubbingActive) {
                    recordDubbingFailure(turnEpoch, err, fatal = true)
                } else {
                    _metrics.update {
                        it.copy(
                            lastError = err,
                            subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                        )
                    }
                }
                audioCh.close()
                activeTurnCh = null
                return audioCh
            }
            var jobRef: Job? = null
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (turnEpoch != configEpoch.get()) {
                    jobRef?.let { activeTurnJobs.remove(it) }
                    myTurnDone.countDown()
                    return@launch
                }
                var orderAwaited = false
                var latestSrcForTurn = ""
                var sentenceEndedInTurn = false
                var receivedTranslatedText = false
                var serverDeliveredAudioBytes = 0
                fun ensureRemoteAudioOrderReady(): Boolean {
                    if (!orderAwaited) {
                        orderAwaited = true
                        if (prevTurnDone != null && prevTurnDone.count > 0L) {
                            runCatching { prevTurnDone.await(REMOTE_ORDER_WAIT_MS, TimeUnit.MILLISECONDS) }
                        }
                    }
                    return turnEpoch == configEpoch.get() &&
                        isRemoteListenActiveNow() &&
                        claimOrCheckRemoteTurnOrder(turnSeq)
                }
                _metrics.update { it.copy(listeningActive = true, lastError = "") }
                try {
                    liveInterpret2Engine.runSession(
                        sourceLang = remoteSrc,
                        targetLang = remoteTgt,
                        audioFrames16k = audioCh,
                        mode = if (dubbingActive) "s2s" else "s2t",
                        // 译文语音采用有界整句 + 2.4s 高水位平滑播报，既消除句内卡顿又不憋长句；字幕仍实时逐字推送
                        streamAudioChunks = false,
                        onSourceSubtitle = { src ->
                            if (turnEpoch != configEpoch.get() || !isRemoteListenActiveNow() || src.isEmpty()) return@runSession
                            latestSrcForTurn = src
                            if (!claimOrCheckRemoteSubtitleOrder(turnSeq)) return@runSession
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
                            if (turnEpoch != configEpoch.get() || !isRemoteListenActiveNow() || tr.isEmpty()) return@runSession
                            if (!claimOrCheckRemoteSubtitleOrder(turnSeq)) return@runSession
                            receivedTranslatedText = true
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
                        onTranslatedAudio24k = { pcm24k ->
                            if (pcm24k.isNotEmpty()) {
                                serverDeliveredAudioBytes += pcm24k.size
                            }
                            // A05/M01：统一核验场景、总监听、配音开关、耳机及音频轮次保序，关听译或切场景立即拒绝写入
                            if (!dubbingActive || pcm24k.isEmpty() || !isRemoteDubbingAllowedNow(turnEpoch)) return@runSession
                            if (!ensureRemoteAudioOrderReady()) return@runSession
                            synchronized(turnOrderLock) {
                                if (!isRemoteDubbingAllowedNow(turnEpoch) || !claimOrCheckRemoteTurnOrder(turnSeq)) {
                                    return@runSession
                                }
                                lastRemoteSpeechAtMs = System.currentTimeMillis()
                                writeContinuousPcmToRemotePlayer(pcm24k)
                            }
                        },
                        onTranslatedAudioSentenceEnd = {
                            sentenceEndedInTurn = true
                        },
                    )
                    // H04：仅当服务端真实 0 字节下发且本回合未被后句抢占时计入无声失败，杜绝因本端保序跳过误关配音
                    if (dubbingActive &&
                        receivedTranslatedText &&
                        serverDeliveredAudioBytes == 0 &&
                        turnSeq >= highestCommittedTurnSeq.get() &&
                        isRemoteDubbingAllowedNow(turnEpoch)
                    ) {
                        recordDubbingFailure(turnEpoch, "对方同传未返回译文语音", fatal = false)
                    }
                } catch (te: TimeoutCancellationException) {
                    if (turnEpoch == configEpoch.get() &&
                        turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                    ) {
                        Log.w(TAG, "REMOTE_AST2_TIMEOUT: ${te.message}")
                        _metrics.update {
                            it.copy(
                                sourceSubtitle = "",
                                translatedSubtitle = "",
                                lastError = "对方语音同传超时，请稍后重试",
                                subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                            )
                        }
                        if (dubbingActive) {
                            recordDubbingFailure(turnEpoch, "对方语音同传超时，请稍后重试", fatal = false)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (turnEpoch == configEpoch.get() &&
                        turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                    ) {
                        Log.w(TAG, "REMOTE_AST2_ERR: ${t.message}")
                        val err = t.message ?: "对方语音同传失败"
                        _metrics.update {
                            it.copy(
                                sourceSubtitle = "",
                                translatedSubtitle = "",
                                lastError = err,
                                subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                            )
                        }
                        if (dubbingActive) {
                            recordDubbingFailure(turnEpoch, err, fatal = false)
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

        // 默认引擎：豆包 ASR + 火山方舟翻译（按需异步送入独立下行 TTS 队列播报）
        val asrConfig = settings.effectiveAsrConfig()
        if (!asrConfig.isConfigured()) {
            myTurnDone.countDown()
            val err = "请先在「设置 → 豆包语音服务」填入 API Key"
            if (dubbingActive) {
                recordDubbingFailure(turnEpoch, err, fatal = true)
            } else {
                _metrics.update {
                    it.copy(
                        lastError = err,
                        subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                    )
                }
            }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }
        if (!settings.arkTranslation.isConfigured() && textEngine is VolcArkTranslationEngine) {
            myTurnDone.countDown()
            val err = "请先在「设置 → 翻译引擎」填入火山方舟 API Key"
            if (dubbingActive) {
                recordDubbingFailure(turnEpoch, err, fatal = true)
            } else {
                _metrics.update {
                    it.copy(
                        lastError = err,
                        subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                    )
                }
            }
            audioCh.close()
            activeTurnCh = null
            return audioCh
        }

        // 对方开口即预热下行 TTS 3.0 长连接，消除沉默 >55s 后首句冷建连延迟
        scheduleRemoteTtsPrewarm(settings)

        var jobRef: Job? = null
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (turnEpoch != configEpoch.get()) {
                jobRef?.let { activeTurnJobs.remove(it) }
                myTurnDone.countDown()
                return@launch
            }
            _metrics.update { it.copy(listeningActive = true, lastError = "") }
            val lastCommittedSource = AtomicReference("")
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
                    if (turnEpoch != configEpoch.get() || !isRemoteListenActiveNow() || !claimOrCheckRemoteTurnOrder(turnSeq)) continue
                    res.onSuccess { trText ->
                        if (trText.isNotEmpty() && turnEpoch == configEpoch.get() && isRemoteListenActiveNow() && turnSeq >= highestCommittedTurnSeq.get()) {
                            if (claimOrCheckRemoteSubtitleOrder(turnSeq)) {
                                lastSubtitleSourceTurnSeq.set(turnSeq)
                                lastCommittedSource.set(srcClause)
                                _metrics.update {
                                    it.copy(
                                        sourceSubtitle = srcClause,
                                        translatedSubtitle = trText,
                                        lastError = "",
                                        subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                    )
                                }
                            }
                            // 开启「翻译对方声音」时实时核验场景、总监听、播报开关与耳机连接并异步入队
                            if (isRemoteDubbingAllowedNow(turnEpoch)) {
                                val ttsQueue = remoteTtsQueue
                                if (ttsQueue != null) {
                                    val task = RemoteTtsTask(epoch = turnEpoch, text = trText)
                                    if (!ttsQueue.trySend(task).isSuccess) {
                                        ttsQueue.tryReceive()
                                        ttsQueue.trySend(task)
                                    }
                                }
                            }
                        }
                    }.onFailure { t ->
                        if (turnEpoch == configEpoch.get() &&
                            turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                        ) {
                            Log.w(TAG, "REMOTE_ARK_ERR: ${t.message}")
                            val err = t.message ?: "对方字幕翻译失败"
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = srcClause,
                                    lastError = err,
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                            recordDubbingFailure(turnEpoch, err, fatal = false)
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
                        if (turnEpoch == configEpoch.get() &&
                            isRemoteListenActiveNow() &&
                            cleaned.isNotEmpty() &&
                            claimOrCheckRemoteSubtitleOrder(turnSeq)
                        ) {
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            val committed = lastCommittedSource.get()
                            // B01：同回合内已提交过前一句译文，若新预览实质变化（非仅标点微调）立刻清空旧译文避免跨句错配
                            val clearOldTranslation = isNewSubtitleTurn ||
                                (committed.isNotEmpty() && !isTrivialPunctuationVariant(cleaned, committed))
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = cleaned,
                                    translatedSubtitle = if (clearOldTranslation) "" else it.translatedSubtitle,
                                    subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                                )
                            }
                        }
                    },
                    onDefiniteClause = { clause ->
                        val cleaned = clause.trim()
                        if (cleaned.isEmpty() || turnEpoch != configEpoch.get() || !isRemoteListenActiveNow()) return@runAsrStream
                        if (claimOrCheckRemoteSubtitleOrder(turnSeq)) {
                            val isNewSubtitleTurn = lastSubtitleSourceTurnSeq.getAndSet(turnSeq) != turnSeq
                            val committed = lastCommittedSource.get()
                            val clearOldTranslation = isNewSubtitleTurn ||
                                (committed.isNotEmpty() && cleaned != committed)
                            _metrics.update {
                                it.copy(
                                    sourceSubtitle = cleaned,
                                    translatedSubtitle = if (clearOldTranslation) "" else it.translatedSubtitle,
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
                if (turnEpoch == configEpoch.get() &&
                    turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                ) {
                    Log.w(TAG, "REMOTE_ASR_TIMEOUT: ${te.message}")
                    _metrics.update {
                        it.copy(
                            sourceSubtitle = "",
                            translatedSubtitle = "",
                            lastError = "对方语音识别超时",
                            subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                        )
                    }
                    recordDubbingFailure(turnEpoch, "对方语音识别超时", fatal = false)
                }
            } catch (ce: CancellationException) {
                orderedConsumer.cancel()
                throw ce
            } catch (t: Throwable) {
                if (turnEpoch == configEpoch.get() &&
                    turnSeq >= maxOf(highestCommittedTurnSeq.get(), highestSubtitleTurnSeq.get())
                ) {
                    Log.w(TAG, "REMOTE_ASR_ERR: ${t.message}")
                    val err = t.message ?: "对方语音识别失败"
                    _metrics.update {
                        it.copy(
                            sourceSubtitle = "",
                            translatedSubtitle = "",
                            lastError = err,
                            subtitleEventSeq = subtitleEventSeq.incrementAndGet(),
                        )
                    }
                    recordDubbingFailure(turnEpoch, err, fatal = false)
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

    private fun writeContinuousPcmToRemotePlayer(pcm24k: ByteArray) {
        slicePcm16IntoFeedChunks(pcm24k) { slice ->
            remotePlayer.write24kMono(slice)
        }
    }

    private fun invalidateAllTurns() {
        configEpoch.incrementAndGet()
        consecutiveDubbingFailures.set(0)
        highestCommittedTurnSeq.set(0L)
        highestSubtitleTurnSeq.set(0L)
        lastSubtitleSourceTurnSeq.set(0L)
        synchronized(turnOrderLock) {
            lastTurnDone?.countDown()
            lastTurnDone = null
        }
        activeTurnCh?.close()
        activeTurnCh = null
        activeRemoteTtsTurnJob?.cancel()
        activeRemoteTtsTurnJob = null
        remoteTtsQueue?.let { q ->
            while (q.tryReceive().isSuccess) {
                // drain stale tasks
            }
        }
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
        startGeneration.incrementAndGet()
        lastRemoteSpeechAtMs = 0L
        prewarmJob?.cancel()
        prewarmJob = null
        mainJob?.cancel()
        mainJob = null
        abortActiveTurn()
        remoteTtsQueue?.close()
        remoteTtsQueue = null
        remoteTtsWorkerJob?.cancel()
        remoteTtsWorkerJob = null
        remotePlayer.release()
        remoteTtsPool.close()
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
        /** 同代次下行相邻音频回合的有界等待上限：字幕已与音频解耦，仅在后句收齐音频后额外等 2.8s，兼顾不丢句与异常快速自愈。 */
        internal const val REMOTE_ORDER_WAIT_MS = 2_800L
        // 与上行一致的豆包 TTS 3.0 450ms 起播防抖水位（24kHz MONO PCM16 = 48,000 B/s）
        private const val REMOTE_TTS3_PREBUFFER_BYTES = 24_000 * 2 * 450 / 1000
        // 下行播放器队列上限放大至 25s，配合 AST2 高水位转流式杜绝对方连说溢出吞队头
        private const val REMOTE_PLAYER_MAX_QUEUE_BYTES = 24_000 * 2 * 25
        // 整句译文音频向本地播放器的连续投喂切片粒度（160ms = 7,680B）：保持零间隙播报、降低大块升采样 GC 并提升路由守卫响应
        internal const val REMOTE_PLAYER_FEED_CHUNK_BYTES = 24_000 * 2 * 160 / 1000
        private const val DUBBING_CONSECUTIVE_FAILURE_THRESHOLD = 3

        internal fun slicePcm16IntoFeedChunks(
            pcm24k: ByteArray,
            maxChunkBytes: Int = REMOTE_PLAYER_FEED_CHUNK_BYTES,
            emit: (ByteArray) -> Unit,
        ) {
            val usableLen = pcm24k.size and 1.inv()
            if (usableLen <= 0) return
            val step = (maxChunkBytes and 1.inv()).coerceAtLeast(2)
            if (usableLen <= step) {
                emit(if (usableLen == pcm24k.size) pcm24k else pcm24k.copyOf(usableLen))
                return
            }
            var offset = 0
            while (offset < usableLen) {
                val end = minOf(offset + step, usableLen)
                emit(pcm24k.copyOfRange(offset, end))
                offset = end
            }
        }

        internal fun isTrivialPunctuationVariant(a: String, b: String): Boolean {
            fun normalize(s: String): String = s.trim().trimEnd(
                '.', ',', '!', '?', ';', ':', ' ',
                '。', '，', '！', '？', '；', '：', '、', '…',
            )
            return normalize(a) == normalize(b)
        }
    }
}
