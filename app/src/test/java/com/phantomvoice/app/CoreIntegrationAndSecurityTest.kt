package com.phantomvoice.app

import com.phantomvoice.app.bridge.AudioBridgeHost
import com.phantomvoice.app.bridge.AudioBridgeProtocol
import com.phantomvoice.app.bridge.ShizukuBridgeHelper
import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.LiveInterpret2Config
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.doubao.DoubaoApiException
import com.phantomvoice.app.doubao.DoubaoTtsConnectionPool
import com.phantomvoice.app.engine.AdaptiveStreamPrebuffer
import com.phantomvoice.app.engine.RemoteTranslationPipeline
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.engine.VoiceChangerPipeline
import com.phantomvoice.app.mcp.LocalMcpHttpServer
import com.phantomvoice.app.mcp.McpProtocolRouter
import com.phantomvoice.app.mcp.McpToolCallResult
import com.phantomvoice.app.mcp.McpToolExecutor
import com.phantomvoice.app.translation.RealtimeSpeechTranslationEngine
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 核心管线集成、安全边界与负向测试套件（零真机依赖、零外网依赖、100% 确定性）：
 * - 音频桥二进制协议畸形/超长/噪声同步负向校验；
 * - 本地回环 MCP HTTP 服务鉴权、超大包、Chunked 整型溢出与过量 Header 攻击防护；
 * - Shizuku 降权命令 POSIX 单引号防注入转义；
 * - 上/下行语音管线流式起播、65% 双门限迟滞、外放不误锁麦、下行内录与物理麦解耦及非变声态拒录集成验证。
 */
class CoreIntegrationAndSecurityTest {

    private fun pcm16Frame(rmsAmplitude: Int, samples: Int = 320): ByteArray {
        val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        val amp = rmsAmplitude.coerceIn(0, Short.MAX_VALUE.toInt()).toShort()
        val neg = (-rmsAmplitude).coerceIn(Short.MIN_VALUE.toInt(), 0).toShort()
        for (i in 0 until samples) {
            buf.putShort(if (i % 2 == 0) amp else neg)
        }
        return buf.array()
    }

    @Test
    fun bridgeProtocolRejectsOversizedBadMagicAndExcessiveSyncNoise() {
        // 1. 超过 128KB 单包上限必须拒绝写出
        val tooBig = ByteArray(AudioBridgeProtocol.MAX_PAYLOAD_BYTES + 1)
        var threwOversized = false
        try {
            AudioBridgeProtocol.writeFrame(DataOutputStream(ByteArrayOutputStream()), AudioBridgeProtocol.TYPE_INJECT_PCM_24K, tooBig)
        } catch (_: IOException) {
            threwOversized = true
        }
        assertTrue(threwOversized)

        // 2. 非法 Magic 魔数直接抛 IOException
        val badMagic = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putInt(0x12345678).putInt(0).putInt(0).array()
        var threwMagic = false
        try {
            AudioBridgeProtocol.readFrame(DataInputStream(ByteArrayInputStream(badMagic)))
        } catch (_: IOException) {
            threwMagic = true
        }
        assertTrue(threwMagic)

        // 3. 负数/超大帧长度直接拒绝（防 OOM）
        val badLen = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(AudioBridgeProtocol.MAGIC)
            .put(AudioBridgeProtocol.TYPE_AUTH)
            .put(0)
            .putShort(0)
            .putInt(AudioBridgeProtocol.MAX_PAYLOAD_BYTES + 1024)
            .array()
        var threwLen = false
        try {
            AudioBridgeProtocol.readFrame(DataInputStream(ByteArrayInputStream(badLen)))
        } catch (_: IOException) {
            threwLen = true
        }
        assertTrue(threwLen)

        // 4. stdio 前导杂散字节自动同步，但超过 maxSkipBytes 立即拒绝
        val frameBytes = ByteArrayOutputStream().also {
            AudioBridgeProtocol.writeFrame(DataOutputStream(it), AudioBridgeProtocol.TYPE_AUTH_OK)
        }.toByteArray()
        val noisyPrefix = "ART_WARNING: hello\n".toByteArray() + frameBytes
        val synced = AudioBridgeProtocol.readFrameAfterSync(DataInputStream(ByteArrayInputStream(noisyPrefix)), maxSkipBytes = 128)
        assertNotNull(synced)
        assertEquals(AudioBridgeProtocol.TYPE_AUTH_OK, synced?.type)

        val hugeNoise = ByteArray(256) { 'x'.code.toByte() } + frameBytes
        var threwSyncLimit = false
        try {
            AudioBridgeProtocol.readFrameAfterSync(DataInputStream(ByteArrayInputStream(hugeNoise)), maxSkipBytes = 64)
        } catch (_: IOException) {
            threwSyncLimit = true
        }
        assertTrue(threwSyncLimit)
    }

    @Test
    fun localMcpHttpServerBlocksUnauthorizedOverflowChunkedAndExcessiveHeaders() {
        val dummyExecutor = object : McpToolExecutor {
            override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult =
                McpToolCallResult(text = "ok")
        }
        val router = McpProtocolRouter(
            serverVersion = "2.2.1",
            bearerTokenProvider = { "secret-test-token" },
            executor = dummyExecutor,
        )
        val server = LocalMcpHttpServer(port = 0, router = router)
        server.start()
        try {
            val port = server.boundPort

            fun sendRaw(rawHttp: String): String {
                Socket("127.0.0.1", port).use { s ->
                    s.soTimeout = 3000
                    s.getOutputStream().write(rawHttp.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().flush()
                    return s.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }

            // 1. 缺失或错误 Bearer Token -> 401
            val unauthResp = sendRaw(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer wrong\r\nContent-Length: 2\r\n\r\n{}",
            )
            assertTrue(unauthResp.startsWith("HTTP/1.1 401"))

            // 2. Content-Length 超 512KB -> 413 且返回合法 JSON
            val oversizedResp = sendRaw(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer secret-test-token\r\nContent-Length: 9999999\r\n\r\n",
            )
            assertTrue(oversizedResp.startsWith("HTTP/1.1 413"))
            assertTrue(oversizedResp.contains("\"code\":-32000"))

            // 3. Chunked 整型溢出攻击（0x7fffffff）与负数块（-1）-> 413，绝不 OOM
            val overflowChunkResp = sendRaw(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer secret-test-token\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n",
            )
            assertTrue(overflowChunkResp.startsWith("HTTP/1.1 413"))

            val negativeChunkResp = sendRaw(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer secret-test-token\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n",
            )
            assertTrue(negativeChunkResp.startsWith("HTTP/1.1 413"))

            // 4. 超过 64 个 Header -> 413
            val manyHeaders = buildString {
                append("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n")
                repeat(70) { i -> append("X-Spam-$i: v\r\n") }
                append("\r\n")
            }
            val headersResp = sendRaw(manyHeaders)
            assertTrue(headersResp.startsWith("HTTP/1.1 413"))
        } finally {
            server.close()
        }
    }

    @Test
    fun shizukuPosixShellQuotingNeutralizesInjectionCharacters() {
        val safeNormal = ShizukuBridgeHelper.quotePosixShellArg("/data/app/base.apk")
        assertEquals("'/data/app/base.apk'", safeNormal)

        val malicious = "/tmp/a';id;\$(whoami)`touch /pwn`"
        val quoted = ShizukuBridgeHelper.quotePosixShellArg(malicious)
        assertTrue(quoted.startsWith("'"))
        assertTrue(quoted.endsWith("'"))
        assertTrue(quoted.contains("'\"'\"'"))
    }

    @Test
    fun shizukuRemoteProcessAliveCheckHandlesBinderIllegalArgumentExceptionWithoutCrashing() {
        fun stubProcess(onExitValue: () -> Int): java.lang.Process = object : java.lang.Process() {
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
            override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int = 0
            override fun exitValue(): Int = onExitValue()
            override fun destroy() = Unit
        }

        // 1. 复现 ShizukuRemoteProcess 跨 Binder 把 IllegalThreadStateException 降级为 IllegalArgumentException("process hasn't exited")
        val shizukuRunning = stubProcess { throw IllegalArgumentException("process hasn't exited") }
        assertTrue(AudioBridgeHost.isProcessAliveSafe(shizukuRunning))

        // 2. 标准本地 Process 仍在运行抛出 IllegalThreadStateException
        val localRunning = stubProcess { throw IllegalThreadStateException("process hasn't exited") }
        assertTrue(AudioBridgeHost.isProcessAliveSafe(localRunning))

        // 3. 已正常退出的进程
        val exited = stubProcess { 0 }
        assertFalse(AudioBridgeHost.isProcessAliveSafe(exited))

        // 4. Binder 死亡 / 远端断连异常
        val deadBinder = stubProcess { throw RuntimeException("DeadObjectException") }
        assertFalse(AudioBridgeHost.isProcessAliveSafe(deadBinder))
    }

    @Test
    fun realtimeTts3WaitsPastFirstChunkGapBeforePlaybackAndStillPlaysShortSentences() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.REALTIME_CHAT,
                vadRmsThreshold = 300,
                localMonitorEnabled = false,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)
        val chunk1Sent = CompletableDeferred<Unit>()
        val releaseChunk2 = CompletableDeferred<Unit>()
        val longTurnInjected = CompletableDeferred<Unit>()
        val shortTurnInjected = CompletableDeferred<Unit>()
        val asrTurn = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk ->
                val total = injectedBytes.addAndGet(chunk.size)
                if (total >= 36_000) longTurnInjected.complete(Unit)
                if (total >= 36_000 + 9_600) shortTurnInjected.complete(Unit)
            },
            onInject16k = {},
            onClearQueue = {},
            asrStreamOverride = { _, audioFrames, _, _, _, onDefiniteClause ->
                audioFrames.receive()
                if (asrTurn.incrementAndGet() == 1) {
                    onDefiniteClause("长句模拟首包空洞")
                } else {
                    onDefiniteClause("短句")
                }
            },
            ttsStreamOverride = { _, _, text, onAudio24k ->
                if (text == "长句模拟首包空洞") {
                    // 豆包 3.0 真实首包 375ms (18,000B) < 450ms 水位：绝不抢跑开播撞上第 2 包空洞
                    onAudio24k(ByteArray(18_000) { 1 })
                    chunk1Sent.complete(Unit)
                    releaseChunk2.await()
                    onAudio24k(ByteArray(18_000) { 2 })
                } else {
                    // 200ms 短句 (< 450ms 水位) 流结束时必须立刻完整播放
                    onAudio24k(ByteArray(9_600) { 3 })
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 64)
        pipe.start(micCh)
        try {
            // 1. 长句首包 375ms 到达后，在第 2 包抵达前必须按兵不动（0 字节注入），第 2 包到达后顺滑直驱硬件缓冲
            repeat(4) { micCh.send(pcm16Frame(500)) }
            withTimeout(2000L) { chunk1Sent.await() }
            delay(150L)
            assertEquals("首包 375ms 不应抢跑开播导致播完即卡顿", 0, injectedBytes.get())
            releaseChunk2.complete(Unit)
            withTimeout(2000L) { longTurnInjected.await() }
            assertEquals(36_000, injectedBytes.get())

            // 2. 200ms 短句流结束后立即播完，不被 450ms 水位卡死
            repeat(40) { micCh.send(pcm16Frame(0)) }
            delay(80L)
            repeat(4) { micCh.send(pcm16Frame(500)) }
            withTimeout(2000L) { shortTurnInjected.await() }
            assertEquals(36_000 + 9_600, injectedBytes.get())
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun pipelineStreamsAst2AudioPreservesSoftTailAndNeverLocksMicOnSpeakerSelfOutput() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2-key"),
                vadRmsThreshold = 320,
                endpointSilenceMs = 400,
                localMonitorEnabled = false,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val headsetFlow = MutableStateFlow(false) // 外放场景
        var remoteSpeaking = false

        val injectedChunks = CopyOnWriteArrayList<ByteArray>()
        val firstInjected = CompletableDeferred<Unit>()
        val allInjected = CompletableDeferred<Unit>()
        val injectedTotal = AtomicInteger(0)
        val sessionCount = AtomicInteger(0)
        val sentenceDoneSignal = CompletableDeferred<Unit>()

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
            override val engineType: TranslationEngineType = TranslationEngineType.LIVE_INTERPRET_2
            override suspend fun runSession(
                sourceLang: String,
                targetLang: String,
                audioFrames16k: ReceiveChannel<ByteArray>,
                mode: String,
                streamAudioChunks: Boolean,
                onSourceSubtitle: (String) -> Unit,
                onTranslatedSubtitle: (String) -> Unit,
                onTranslatedAudio24k: (ByteArray) -> Unit,
                onTranslatedAudioSentenceEnd: () -> Unit,
            ) {
                assertTrue("上行同传 2.0 必须开启流式音频直出", streamAudioChunks)
                sessionCount.incrementAndGet()
                // 收到首包即模拟流式边译边出音频，无需等通道关闭
                audioFrames16k.receive()
                onSourceSubtitle("你好世界")
                onTranslatedSubtitle("Hello world")
                onTranslatedAudio24k(ByteArray(10_000) { 1 })
                onTranslatedAudio24k(ByteArray(12_000) { 2 }) // 总计 22KB > 400ms (19.2KB) 水位，立即开播
                onTranslatedAudioSentenceEnd()
                sentenceDoneSignal.complete(Unit)
                // 消费完剩余帧直到热尾窗关闭或测试结束
                for (ignored in audioFrames16k) {
                    // keep session open
                }
            }
        }

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            headsetConnectedFlow = headsetFlow,
            isRemoteSpeaking = { remoteSpeaking },
            onInject24k = { chunk ->
                injectedChunks.add(chunk)
                firstInjected.complete(Unit)
                if (injectedTotal.addAndGet(chunk.size) >= 20_000) {
                    allInjected.complete(Unit)
                }
            },
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeAst2,
        )

        val micCh = Channel<ByteArray>(capacity = 128)
        pipe.start(micCh)
        try {
            // 1. 外放且对方没说话时，RMS=400（高于 320 但低于旧错误锁麦阈值 580）连续 3 帧必须正常开麦触发！
            repeat(4) { micCh.send(pcm16Frame(400)) }
            withTimeout(3000L) { firstInjected.await() }
            withTimeout(3000L) { sentenceDoneSignal.await() }
            withTimeout(3000L) { allInjected.await() }
            assertEquals(1, sessionCount.get())
            assertTrue(injectedTotal.get() >= 20_000)

            // 2. 句尾收尾且不再说话时，translatingActive 必须及时归零，不能在 3 秒热尾窗里死挂「翻译中」
            micCh.send(pcm16Frame(20))
            delay(150L)
            assertFalse("句末进入热尾窗后不应死挂 translatingActive", pipe.metrics.value.translatingActive)

            // 3. 外放防回声保护验证：先送静音收尾第一回合，再在对方外放期间送 400 RMS 必须不触发新回合，700 RMS 才可打破
            repeat(45) { micCh.send(pcm16Frame(0)) }
            delay(120L)
            val sessionsBeforeRemote = sessionCount.get()
            remoteSpeaking = true
            repeat(6) { micCh.send(pcm16Frame(400)) }
            delay(150L)
            assertEquals("对方外放期间 400 RMS 不应误触新回合", sessionsBeforeRemote, sessionCount.get())
            repeat(4) { micCh.send(pcm16Frame(700)) }
            delay(150L)
            assertTrue("高于防回声门限 580 的 700 RMS 应允许近讲打断", sessionCount.get() > sessionsBeforeRemote)

            // 4. 负向测试：切到 MUTE 态后调用 startRecordClip 必须友好报错且不卡死在 RECORDING
            modeFlow.value = VoiceMode.MUTE
            pipe.startRecordClip()
            assertEquals(StagedClipState.IDLE, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.lastError.contains("AI 变声"))
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun stagedClipCacheNeverSendsStaleAudioOnFailureEmptyTimeoutOrCancelAfterDone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                speakerId = "speaker_A",
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)
        val injectDoneCount = AtomicInteger(0)
        var ttsBehavior: String = "ok_A"

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk -> injectedBytes.addAndGet(chunk.size) },
            onInject16k = {},
            onClearQueue = {},
            onStagedInjectComplete = { injectDoneCount.incrementAndGet() },
            ttsStreamOverride = { _, _, _, onAudio24k ->
                when (ttsBehavior) {
                    "ok_A" -> onAudio24k(ByteArray(9_600) { 2 }) // 200ms 有效音频
                    "throw_err" -> throw DoubaoApiException("500", "模拟豆包合成失败")
                    "empty" -> Unit // 0 字节
                    "timeout" -> withTimeout(15L) { delay(500L) }
                }
            },
            asrStreamOverride = { _, audioFrames, _, _, _, _ ->
                for (ignored in audioFrames) {
                    // 等待 cancelRecordOrInject 取消
                }
            },
        )

        val micCh = Channel<ByteArray>(capacity = 32)
        pipe.start(micCh)
        try {
            // 1. 成功合成缓存片段 A
            pipe.synthesizeTextClip("片段A")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            val clipAId = pipe.metrics.value.stagedClipId
            assertTrue(clipAId > 0L)
            assertEquals("speaker_A", pipe.metrics.value.stagedSpeakerId)

            // 2. 合成新文案 B 失败：绝不能恢复为 READY 或展示 B 文案指向 A 音频，目标 App 录音时灌入必须为 0
            val seqBeforeB = pipe.metrics.value.stagedRequestSeq
            ttsBehavior = "throw_err"
            pipe.synthesizeTextClip("片段B失败")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedSettledSeq <= seqBeforeB) delay(15L)
            }
            assertTrue("失败后绝不能保持 READY", pipe.metrics.value.stagedState != StagedClipState.READY)
            assertEquals("失败后展示文案必须与实际缓存音频一致", "片段A", pipe.metrics.value.stagedText)
            assertTrue(pipe.metrics.value.lastError.contains("模拟豆包合成失败"))
            injectedBytes.set(0)
            pipe.onTargetRecordingChanged(true)
            delay(120L)
            assertEquals("失败后目标 App 录音绝不能误发旧音频 A", 0, injectedBytes.get())

            // 3. 重新武装 A 后，合成 C 返回空音频：同样绝不能保持 READY 误发旧音频
            pipe.rearmStagedClip()
            assertEquals(StagedClipState.READY, pipe.metrics.value.stagedState)
            val seqBeforeC = pipe.metrics.value.stagedRequestSeq
            ttsBehavior = "empty"
            pipe.synthesizeTextClip("片段C空音频")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedSettledSeq <= seqBeforeC) delay(15L)
            }
            assertTrue(pipe.metrics.value.stagedState != StagedClipState.READY)
            injectedBytes.set(0)
            pipe.onTargetRecordingChanged(true)
            delay(120L)
            assertEquals(0, injectedBytes.get())

            // 4. 合成超时（B1）：必须跳出 SYNTHESIZING 并落定错误，不卡死
            val seqBeforeT = pipe.metrics.value.stagedRequestSeq
            ttsBehavior = "timeout"
            pipe.synthesizeTextClip("片段D超时")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedSettledSeq <= seqBeforeT) delay(15L)
            }
            assertTrue(pipe.metrics.value.stagedState != StagedClipState.SYNTHESIZING)
            assertTrue(pipe.metrics.value.stagedState != StagedClipState.READY)
            assertTrue(pipe.metrics.value.lastError.contains("超时"))

            // 5. A 已发送完成（DONE）后点录制再取消，必须保持 DONE，绝不能复活回 READY
            pipe.rearmStagedClip()
            pipe.onTargetRecordingChanged(true)
            withTimeout(3000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.DONE) delay(20L)
            }
            assertEquals(1, injectDoneCount.get())
            pipe.startRecordClip()
            withTimeout(1000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.RECORDING) delay(10L)
            }
            pipe.cancelRecordOrInject()
            assertEquals("DONE 状态录制后取消绝不能复活为 READY", StagedClipState.DONE, pipe.metrics.value.stagedState)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun recordSendSceneStrictlyIsolatesRealMicAndSceneSwitchRecoversRecording() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.REALTIME_CHAT))
        val modeFlow = MutableStateFlow(VoiceMode.PASSTHROUGH)
        val passthroughCount = AtomicInteger(0)
        val asrCancelled = CompletableDeferred<Unit>()

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = { passthroughCount.incrementAndGet() },
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, onAudio24k -> onAudio24k(ByteArray(4800) { 1 }) },
            asrStreamOverride = { _, audioFrames, _, _, _, _ ->
                try {
                    for (ignored in audioFrames) {
                        // block until cancelled
                    }
                } finally {
                    asrCancelled.complete(Unit)
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 64)
        pipe.start(micCh)
        try {
            // 1. 实时对话 + 原声模式允许透传
            repeat(3) { micCh.send(pcm16Frame(500)) }
            delay(100L)
            assertTrue(passthroughCount.get() >= 1)

            // 2. 切到 RECORD_SEND（即使 modeFlow 仍是 PASSTHROUGH），严格禁止原声透传（修复 A2）
            settingsFlow.value = settingsFlow.value.copy(sceneMode = SceneMode.RECORD_SEND)
            delay(100L)
            passthroughCount.set(0)
            repeat(10) { micCh.send(pcm16Frame(600)) }
            delay(150L)
            assertEquals("录音发送模式必须严格隔离真实麦克风，0 帧透传", 0, passthroughCount.get())

            // 3. 录制中途切离 RECORD_SEND 场景，必须立即取消录制并退出 RECORDING（修复 B1）
            modeFlow.value = VoiceMode.AI_CHANGE
            delay(80L)
            pipe.startRecordClip()
            withTimeout(1000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.RECORDING) delay(10L)
            }
            settingsFlow.value = settingsFlow.value.copy(sceneMode = SceneMode.REALTIME_CHAT)
            withTimeout(2000L) { asrCancelled.await() }
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState == StagedClipState.RECORDING) delay(10L)
            }
            assertEquals(StagedClipState.IDLE, pipe.metrics.value.stagedState)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun earlyTargetReleaseDuringShortClipInjectStopsImmediatelyAndRejectsOver60sClip() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.RECORD_SEND))
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val clearCount = AtomicInteger(0)
        val doneCount = AtomicInteger(0)
        var emitOver60s = false

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = { clearCount.incrementAndGet() },
            onStagedInjectComplete = { doneCount.incrementAndGet() },
            ttsStreamOverride = { _, _, _, onAudio24k ->
                if (emitOver60s) {
                    // 61 秒（超过 60 秒上限）
                    val chunk = ByteArray(48_000) { 1 }
                    repeat(61) { onAudio24k(chunk) }
                } else {
                    // 500ms 短语音条（剩余时间 < 400ms 也会在提前松手时立即中止，修复 B2）
                    onAudio24k(ByteArray(24_000) { 3 })
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            // 1. B2：500ms 短语音条开始灌入 80ms 后提前松手，绝不误报 DONE 或震动，立即回退 READY
            pipe.synthesizeTextClip("短语音条")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(10L)
            }
            pipe.onTargetRecordingChanged(true)
            withTimeout(1000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.INJECTING) delay(10L)
            }
            delay(80L)
            val clearsBeforeAbort = clearCount.get()
            pipe.onTargetRecordingChanged(false)
            delay(100L)
            assertEquals("提前松手必须立即回退 READY", StagedClipState.READY, pipe.metrics.value.stagedState)
            assertTrue("提前松手必须立即清队列", clearCount.get() > clearsBeforeAbort)
            assertEquals("提前松手绝不能触发完成回调/震动", 0, doneCount.get())

            // 2. B3：超过 60 秒上限绝不静默截断为 READY
            pipe.clearStagedClip()
            emitOver60s = true
            val seqBeforeLong = pipe.metrics.value.stagedRequestSeq
            pipe.synthesizeTextClip("超长语音测试")
            withTimeout(3000L) {
                while (pipe.metrics.value.stagedSettledSeq <= seqBeforeLong) delay(15L)
            }
            assertEquals(StagedClipState.IDLE, pipe.metrics.value.stagedState)
            assertFalse(pipe.metrics.value.stagedHasClip)
            assertTrue(pipe.metrics.value.lastError.contains("60 秒"))
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun singleSentenceTtsExceptionDoesNotKillWorkerAndMuteCleansUpImmediatelyWithoutMicFrames() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.REALTIME_CHAT,
                vadRmsThreshold = 300,
                localMonitorEnabled = false,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)
        val secondSentencePlayed = CompletableDeferred<Unit>()
        val clearCount = AtomicInteger(0)
        val holdSecondTurnCancelled = CompletableDeferred<Unit>()
        val secondTurnEntered = CompletableDeferred<Unit>()
        val asrTurnNumber = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk ->
                if (injectedBytes.addAndGet(chunk.size) >= 12_000) {
                    secondSentencePlayed.complete(Unit)
                }
            },
            onInject16k = {},
            onClearQueue = { clearCount.incrementAndGet() },
            asrStreamOverride = { _, audioFrames, _, _, _, onDefiniteClause ->
                val turn = asrTurnNumber.incrementAndGet()
                if (turn == 1) {
                    audioFrames.receive()
                    onDefiniteClause("第一句必败")
                    onDefiniteClause("第二句恢复")
                } else {
                    secondTurnEntered.complete(Unit)
                    try {
                        for (ignored in audioFrames) {
                            // 等待闭麦立即取消
                        }
                    } finally {
                        holdSecondTurnCancelled.complete(Unit)
                    }
                }
            },
            ttsStreamOverride = { _, _, text, onAudio24k ->
                if (text == "第一句必败") {
                    throw DoubaoApiException("500", "单句测试异常")
                }
                onAudio24k(ByteArray(14_400) { 5 }) // 300ms > 240ms 起播水位
            },
        )
        val micCh = Channel<ByteArray>(capacity = 64)
        pipe.start(micCh)
        try {
            // 1. A4：第一句抛 DoubaoApiException 后，ttsWorkerJob 仍存活并正常合成播报第二句
            repeat(4) { micCh.send(pcm16Frame(500)) }
            withTimeout(3000L) { secondSentencePlayed.await() }
            assertTrue(injectedBytes.get() >= 12_000)

            // 收尾第一回合
            repeat(40) { micCh.send(pcm16Frame(0)) }
            delay(100L)

            // 2. B5：进入第二回合 ASR 后停止送任何麦克风帧，直接切 MUTE 必须无需等下一帧立刻清队列并取消 ASR！
            repeat(4) { micCh.send(pcm16Frame(500)) }
            withTimeout(2000L) { secondTurnEntered.await() }
            val clearsBeforeMute = clearCount.get()
            modeFlow.value = VoiceMode.MUTE
            withTimeout(1500L) { holdSecondTurnCancelled.await() }
            delay(80L)
            assertTrue("闭麦必须无需下一帧麦克风即刻清队列", clearCount.get() > clearsBeforeMute)
            assertFalse(pipe.metrics.value.asrActive)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun crossLanguageSwitchDropsAllStaleUplinkAndDownlinkOutputAndResetsListeningState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        // ---- 1. 上行跨语种切换（A3）：旧回合晚到的音频与字幕输出严格为 0 ----
        val upSettings = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                translationSourceLang = "zh",
                translationTargetLang = "en",
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-key"),
                vadRmsThreshold = 300,
                localMonitorEnabled = false,
            ),
        )
        val upMode = MutableStateFlow(VoiceMode.AI_CHANGE)
        val upInjected = AtomicInteger(0)
        val upTurnStarted = CompletableDeferred<Unit>()
        val upReleaseStale = CompletableDeferred<Unit>()
        val upStaleEmitted = CompletableDeferred<Unit>()

        val fakeUpAst2 = object : RealtimeSpeechTranslationEngine {
            override val engineType = TranslationEngineType.LIVE_INTERPRET_2
            override suspend fun runSession(
                sourceLang: String,
                targetLang: String,
                audioFrames16k: ReceiveChannel<ByteArray>,
                mode: String,
                streamAudioChunks: Boolean,
                onSourceSubtitle: (String) -> Unit,
                onTranslatedSubtitle: (String) -> Unit,
                onTranslatedAudio24k: (ByteArray) -> Unit,
                onTranslatedAudioSentenceEnd: () -> Unit,
            ) {
                audioFrames16k.receive()
                upTurnStarted.complete(Unit)
                try {
                    upReleaseStale.await()
                } finally {
                    // 即使旧协程在取消/收尾瞬间强行回吐旧语言字幕与音频，代次隔离必须拦截 100%
                    onTranslatedSubtitle("STALE_OLD_LANG")
                    onTranslatedAudio24k(ByteArray(16_000) { 9 })
                    onTranslatedAudioSentenceEnd()
                    upStaleEmitted.complete(Unit)
                }
            }
        }
        val upPipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = upSettings,
            modeFlow = upMode,
            onInject24k = { upInjected.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeUpAst2,
        )
        val upMicCh = Channel<ByteArray>(capacity = 32)
        upPipe.start(upMicCh)

        // ---- 2. 下行翻译代次隔离 + 静默收尾 listeningActive 归零 + 播报开关切 s2s（A3 & B6） ----
        val downSettings = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteSourceLang = "en",
                remoteTargetLang = "zh",
                remoteListenEnabled = true,
                remoteSpeakTranslation = false,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-key"),
                endpointSilenceMs = 300,
            ),
        )
        val observedDownModes = CopyOnWriteArrayList<String>()
        val downFirstTurnEntered = CompletableDeferred<Unit>()
        val downS2sTurnEntered = CompletableDeferred<Unit>()
        val downStaleGate = CompletableDeferred<Unit>()
        val downTurnCounter = AtomicInteger(0)
        val emitStaleOnFirstTurn = AtomicBoolean(false)

        val fakeDownAst2 = object : RealtimeSpeechTranslationEngine {
            override val engineType = TranslationEngineType.LIVE_INTERPRET_2
            override suspend fun runSession(
                sourceLang: String,
                targetLang: String,
                audioFrames16k: ReceiveChannel<ByteArray>,
                mode: String,
                streamAudioChunks: Boolean,
                onSourceSubtitle: (String) -> Unit,
                onTranslatedSubtitle: (String) -> Unit,
                onTranslatedAudio24k: (ByteArray) -> Unit,
                onTranslatedAudioSentenceEnd: () -> Unit,
            ) {
                val n = downTurnCounter.incrementAndGet()
                observedDownModes.add(mode)
                audioFrames16k.receive()
                if (n == 1) {
                    downFirstTurnEntered.complete(Unit)
                    for (ignored in audioFrames16k) {
                        // 等待静默关闭通道
                    }
                    if (emitStaleOnFirstTurn.get()) {
                        onTranslatedSubtitle("STALE_REMOTE_SUB")
                    }
                } else {
                    if (mode == "s2s") {
                        downS2sTurnEntered.complete(Unit)
                    }
                    try {
                        downStaleGate.await()
                    } finally {
                        onTranslatedSubtitle("STALE_AFTER_LANG_SWITCH")
                    }
                }
            }
        }
        val downPipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = downSettings,
            headsetConnectedFlow = MutableStateFlow(true),
            liveInterpret2Engine = fakeDownAst2,
        )
        val downCh = Channel<ByteArray>(capacity = 128)
        downPipe.start(downCh)

        try {
            // 验证上行跨语种切换零串音
            repeat(4) { upMicCh.send(pcm16Frame(500)) }
            withTimeout(2000L) { upTurnStarted.await() }
            upSettings.value = upSettings.value.copy(translationTargetLang = "ja")
            delay(80L)
            upReleaseStale.complete(Unit)
            withTimeout(2000L) { upStaleEmitted.await() }
            delay(150L)
            assertEquals("切语种后旧回合音频注入必须严格为 0", 0, upInjected.get())
            assertFalse("切语种后旧字幕不得覆盖新态", upPipe.metrics.value.lastTranslatedText == "STALE_OLD_LANG")

            // 验证下行静默收尾后 listeningActive 必须归零（B6）
            repeat(5) { downCh.send(pcm16Frame(350)) }
            withTimeout(2000L) { downFirstTurnEntered.await() }
            assertTrue(downPipe.metrics.value.listeningActive)
            repeat(45) { downCh.send(pcm16Frame(0)) }
            withTimeout(2000L) {
                while (downPipe.metrics.value.listeningActive) delay(20L)
            }
            assertFalse("静音收尾后 listeningActive 必须回到 false", downPipe.metrics.value.listeningActive)

            // 验证下行开启播报后新回合立即切换为 s2s，且再切语种后旧回吐字幕被拦截（B6 & A3）
            downSettings.value = downSettings.value.copy(remoteSpeakTranslation = true)
            delay(80L)
            repeat(5) { downCh.send(pcm16Frame(350)) }
            withTimeout(2000L) { downS2sTurnEntered.await() }
            assertTrue("开启播报后 AST2 必须切换至 s2s 模式", observedDownModes.contains("s2s"))

            downSettings.value = downSettings.value.copy(remoteTargetLang = "ja")
            delay(80L)
            downStaleGate.complete(Unit)
            delay(150L)
            assertFalse("切语种后下行旧回吐字幕不得覆盖状态", downPipe.metrics.value.translatedSubtitle == "STALE_AFTER_LANG_SWITCH")
            assertFalse(downPipe.metrics.value.listeningActive)
        } finally {
            upMicCh.close()
            downCh.close()
            upPipe.stop()
            downPipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun remotePipelineDecouplesDownlinkThresholdFromNoisyMicSetting() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2-key"),
                remoteListenEnabled = true,
                remoteSpeakTranslation = false,
                vadRmsThreshold = 900, // 用户在极吵环境把物理麦调到 900
            ),
        )
        val remoteSubtitleReady = CompletableDeferred<String>()
        var observedStreamChunks = false

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
            override val engineType: TranslationEngineType = TranslationEngineType.LIVE_INTERPRET_2
            override suspend fun runSession(
                sourceLang: String,
                targetLang: String,
                audioFrames16k: ReceiveChannel<ByteArray>,
                mode: String,
                streamAudioChunks: Boolean,
                onSourceSubtitle: (String) -> Unit,
                onTranslatedSubtitle: (String) -> Unit,
                onTranslatedAudio24k: (ByteArray) -> Unit,
                onTranslatedAudioSentenceEnd: () -> Unit,
            ) {
                observedStreamChunks = streamAudioChunks
                audioFrames16k.receive()
                onSourceSubtitle("Watch out!")
                onTranslatedSubtitle("小心！")
                remoteSubtitleReady.complete("小心！")
                for (ignored in audioFrames16k) {
                    // drain
                }
            }
        }

        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            headsetConnectedFlow = MutableStateFlow(true),
            liveInterpret2Engine = fakeAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 64)
        remotePipe.start(remoteCh)
        try {
            // 仅送 RMS=260（远低于用户物理麦门限 900，但高于独立下行数字内录门限 220），必须照常触发翻译！
            repeat(5) { remoteCh.send(pcm16Frame(260)) }
            val tr = withTimeout(3000L) { remoteSubtitleReady.await() }
            assertEquals("小心！", tr)
            assertTrue(observedStreamChunks)
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    /**
     * 可选实网云端冒烟测试（仅在显式注入环境变量 PHANTOM_LIVE_DOUBAO_KEY / PHANTOM_LIVE_ARK_KEY 时运行；
     * 常规离线/CI 构建自动跳过，代码仓库绝不保存任何真实密钥）。
     */
    @Test
    fun optionalLiveCloudSmokeTestMeasuresRealStreamingLatency() = runBlocking {
        val doubaoKey = System.getenv("PHANTOM_LIVE_DOUBAO_KEY").orEmpty().trim()
        val arkKey = System.getenv("PHANTOM_LIVE_ARK_KEY").orEmpty().trim()
        assumeTrue("未设置实网测试环境变量，跳过云端冒烟测试", doubaoKey.isNotEmpty() || arkKey.isNotEmpty())

        if (doubaoKey.isNotEmpty()) {
            // 1. 豆包 TTS 3.0 双向流式实测（预热连接 + 测量首包 TTFB / 400ms 起播水位触发耗时 / 整句总耗时）
            val ttsCfg = DoubaoEndpointConfig(
                baseUrl = DoubaoEndpointConfig.DEFAULT_TTS_3_0_BASE_URL,
                apiKey = doubaoKey,
                resourceId = DoubaoEndpointConfig.DEFAULT_TTS_RESOURCE_ID,
            )
            DoubaoTtsConnectionPool().use { pool ->
                val warmStart = System.currentTimeMillis()
                pool.prewarm(ttsCfg, DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID)
                val warmMs = System.currentTimeMillis() - warmStart

                val synthStart = System.currentTimeMillis()
                var firstChunkMs = -1L
                var prebufferReadyMs = -1L
                var chunkCount = 0
                var totalBytes = 0
                val prebuf = AdaptiveStreamPrebuffer(
                    targetBytes = 24_000 * 2 * 450 / 1000,
                    onEmit = {
                        if (prebufferReadyMs < 0L) {
                            prebufferReadyMs = System.currentTimeMillis() - synthStart
                        }
                    },
                )
                pool.synthesizeStream(
                    config = ttsCfg,
                    speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
                    text = "兄弟们注意一下，中路草丛里有人蹲着，先别急着上，等我过来一起打。",
                    onAudio24k = { chunk ->
                        if (firstChunkMs < 0L) {
                            firstChunkMs = System.currentTimeMillis() - synthStart
                        }
                        chunkCount++
                        totalBytes += chunk.size
                        prebuf.push(chunk)
                    },
                )
                prebuf.finish()
                val totalSynthMs = System.currentTimeMillis() - synthStart
                println(
                    "LIVE_SMOKE_TTS3 warmMs=$warmMs firstChunkMs=$firstChunkMs prebuf400Ms=$prebufferReadyMs totalSynthMs=$totalSynthMs savedMs=${totalSynthMs - prebufferReadyMs} chunks=$chunkCount bytes=$totalBytes",
                )
                assertTrue("TTS 3.0 应返回有效 24kHz PCM 音频", totalBytes > 16_000)
                assertTrue("流式 400ms 起播应早于整句收尾", prebufferReadyMs in 1..totalSynthMs)
            }

            // 2. 豆包同声传译 2.0 建连握手实测（零音频计费）
            val astCfg = LiveInterpret2Config(apiKey = doubaoKey)
            val astEngine = VolcLiveInterpret2Engine { astCfg }
            val astHandshakeMs = astEngine.testConnection(astCfg)
            println("LIVE_SMOKE_AST2 handshakeMs=$astHandshakeMs")
            assertTrue("同传 2.0 握手应成功返回正耗时", astHandshakeMs > 0L)
        }

        if (arkKey.isNotEmpty()) {
            // 3. 火山方舟 doubao-seed-translation 实时翻译实测
            val arkCfg = ArkTranslationConfig(apiKey = arkKey)
            val arkEngine = VolcArkTranslationEngine { arkCfg }
            val res = arkEngine.translate(
                TranslationRequest(
                    text = "兄弟们中路有人蹲着，快撤退！",
                    sourceLang = "zh",
                    targetLang = "en",
                ),
            )
            println("LIVE_SMOKE_ARK latencyMs=${res.latencyMs} out=${res.translatedText}")
            assertTrue("方舟翻译应返回非空英文译文", res.translatedText.isNotBlank())
        }
    }
}
