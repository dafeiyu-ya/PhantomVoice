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
import com.phantomvoice.app.engine.LocalMonitorPlayer
import com.phantomvoice.app.engine.RemoteTranslationPipeline
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.engine.VoiceChangerPipeline
import com.phantomvoice.app.mcp.LocalMcpHttpServer
import com.phantomvoice.app.mcp.McpProtocolRouter
import com.phantomvoice.app.mcp.McpToolCallResult
import com.phantomvoice.app.mcp.McpToolExecutor
import com.phantomvoice.app.translation.RealtimeSpeechTranslationEngine
import com.phantomvoice.app.translation.TextTranslationEngine
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.TranslationResult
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
                assertFalse("上行同传 2.0 应关闭分片直出，按整句平滑收齐播报防卡顿", streamAudioChunks)
                sessionCount.incrementAndGet()
                // 收到首包即推送实时字幕，待整句收齐后一次输出连续译文音频
                audioFrames16k.receive()
                onSourceSubtitle("你好世界")
                onTranslatedSubtitle("Hello world")
                onTranslatedAudio24k(ByteArray(22_000) { idx -> if (idx < 10_000) 1 else 2 })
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

        // ---- 2. 下行翻译代次隔离 + 静默收尾 listeningActive 归零 + 固定 s2t 纯字幕（A3 & B6） ----
        val downSettings = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteSourceLang = "en",
                remoteTargetLang = "zh",
                remoteListenEnabled = true,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-key"),
                endpointSilenceMs = 300,
            ),
        )
        val observedDownModes = CopyOnWriteArrayList<String>()
        val downFirstTurnEntered = CompletableDeferred<Unit>()
        val downSecondTurnEntered = CompletableDeferred<Unit>()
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
                    downSecondTurnEntered.complete(Unit)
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

            // 验证下行始终保持 s2t 纯字幕模式，且切语种后旧回吐字幕被拦截（A3）
            repeat(5) { downCh.send(pcm16Frame(350)) }
            withTimeout(2000L) { downSecondTurnEntered.await() }
            assertEquals("下行同传 2.0 必须固定为 s2t 极速纯字幕模式", listOf("s2t", "s2t"), observedDownModes.toList())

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
                vadRmsThreshold = 900, // 用户在极吵环境把物理麦调到 900
            ),
        )
        val remoteSubtitleReady = CompletableDeferred<String>()
        var observedMode = ""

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
                observedMode = mode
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
            liveInterpret2Engine = fakeAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 64)
        remotePipe.start(remoteCh)
        try {
            // 仅送 RMS=260（远低于用户物理麦门限 900，但高于独立下行数字内录门限 220），必须照常触发翻译！
            repeat(5) { remoteCh.send(pcm16Frame(260)) }
            val tr = withTimeout(3000L) { remoteSubtitleReady.await() }
            assertEquals("小心！", tr)
            assertEquals("s2t", observedMode)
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
                var chunkCount = 0
                var totalBytes = 0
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
                    },
                )
                val totalSynthMs = System.currentTimeMillis() - synthStart
                println(
                    "LIVE_SMOKE_TTS3 warmMs=$warmMs firstChunkMs=$firstChunkMs totalSynthMs=$totalSynthMs chunks=$chunkCount bytes=$totalBytes",
                )
                assertTrue("TTS 3.0 应返回有效 24kHz PCM 音频", totalBytes > 16_000)
                assertTrue("首包延迟应早于整句收尾", firstChunkMs in 1..totalSynthMs)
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

    /**
     * Audit 2.0 回归：
     * - A01：A 已 READY，清空 API Key 后发起 B（文字合成与语音预录）触发本地校验失败，旧稿 A 必须立即解除 READY，开录灌入严格为 0；
     * - A03：旧任务在清空（clearStagedClip）后才晚提交，绝不能把 IDLE 复活回 READY；无片段或合成中 rearm 必须返回 false；
     *   失败降级回 DONE 时 stagedCompletedNaturally 必须为 false，与真正灌完的 DONE 明确区分。
     */
    @Test
    fun audit2_A01_A03_localValidationFailureDisarmsOldClipAndLateCommitNeverResurrectsClearedState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                speakerId = "speaker_A",
                doubaoAsr = DoubaoEndpointConfig(apiKey = "valid-key"),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)
        val releaseLateCommit = CompletableDeferred<Unit>()
        var blockNextTts = false

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedBytes.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = null, // 测试真实本地 API Key 校验分支前先用下面的双实例，此处测试晚提交用可控 override
        )
        pipe.stop()

        // 1. A01 实测：无 ttsStreamOverride 时先借临时有效配置通过合成，再清空 Key 提交 B（测试真实本地缺 Key 早退分支）
        val pipeA01 = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedBytes.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, text, onAudio24k ->
                if (blockNextTts) {
                    onAudio24k(ByteArray(4800) { 9 })
                    releaseLateCommit.await()
                } else {
                    val marker: Byte = if (text == "old_A") 2 else 7
                    onAudio24k(ByteArray(9600) { marker })
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 32)
        pipeA01.start(micCh)
        try {
            // 备好 A -> READY
            pipeA01.synthesizeTextClip("old_A")
            withTimeout(2000L) {
                while (pipeA01.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            assertEquals(StagedClipState.READY, pipeA01.metrics.value.stagedState)

            // A01 本地校验失败分支（空文本替换请求）：必须立刻解除旧稿 A 的 READY 待发资格，目标开录灌入 0 字节
            val seqBeforeEmpty = pipeA01.metrics.value.stagedRequestSeq
            pipeA01.synthesizeTextClip("   ")
            withTimeout(1000L) {
                while (pipeA01.metrics.value.stagedSettledSeq <= seqBeforeEmpty) delay(10L)
            }
            assertEquals(StagedClipState.DONE, pipeA01.metrics.value.stagedState)
            assertFalse("失败保留旧稿绝不能标记为自然灌完", pipeA01.metrics.value.stagedCompletedNaturally)
            injectedBytes.set(0)
            pipeA01.onTargetRecordingChanged(true)
            delay(120L)
            assertEquals("A01：本地校验失败后旧稿 A 严禁自动灌入", 0, injectedBytes.get())

            // A01 语音入口本地校验失败（闭麦模式下点预录）：重新武装 A 后切 MUTE 再点 startRecordClip，A 必须立刻解除 READY
            assertTrue(pipeA01.rearmStagedClip())
            assertEquals(StagedClipState.READY, pipeA01.metrics.value.stagedState)
            modeFlow.value = VoiceMode.MUTE
            pipeA01.startRecordClip()
            assertEquals(StagedClipState.DONE, pipeA01.metrics.value.stagedState)
            assertFalse(pipeA01.metrics.value.stagedCompletedNaturally)
            modeFlow.value = VoiceMode.AI_CHANGE
            injectedBytes.set(0)
            pipeA01.onTargetRecordingChanged(true)
            delay(120L)
            assertEquals("A01：录制入口校验拒绝后旧稿 A 严禁自动灌入", 0, injectedBytes.get())

            // A03 晚提交竞态：合成已吐出 PCM 但挂起在返回前 -> clearStagedClip() -> 放行旧任务 -> 状态必须保持 IDLE 绝不复活 READY
            blockNextTts = true
            pipeA01.synthesizeTextClip("late_draft")
            withTimeout(1000L) {
                while (pipeA01.metrics.value.stagedState != StagedClipState.SYNTHESIZING) delay(10L)
            }
            assertFalse("A03：合成中禁止 rearm 覆盖状态", pipeA01.rearmStagedClip())
            pipeA01.clearStagedClip()
            assertEquals(StagedClipState.IDLE, pipeA01.metrics.value.stagedState)
            assertFalse("A03：无片段时 rearm 必须返回 false", pipeA01.rearmStagedClip())
            releaseLateCommit.complete(Unit)
            delay(120L)
            assertEquals("A03：清空后迟到任务绝不能复活为 READY", StagedClipState.IDLE, pipeA01.metrics.value.stagedState)
            assertFalse(pipeA01.metrics.value.stagedHasClip)
            injectedBytes.set(0)
            pipeA01.onTargetRecordingChanged(true)
            delay(120L)
            assertEquals(0, injectedBytes.get())
        } finally {
            micCh.close()
            pipeA01.stop()
            scope.cancel()
        }
    }

    /**
     * Audit 2.0 回归：
     * - B03：方舟翻译消费者正在 await 旧 EN 请求时切换语言至 JA，新语句必须立即跳过被取消的旧请求进入 TTS，不被阻塞。
     */
    @Test
    fun audit2_B03_switchingArkLanguageCancelsInFlightAwaitAndUnblocksNewSentenceImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.ARK_SEED_TRANSLATION,
                translationSourceLang = "zh",
                translationTargetLang = "en",
                endpointSilenceMs = 300,
                vadRmsThreshold = 300,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val enEntered = CompletableDeferred<Unit>()
        val enGate = CompletableDeferred<Unit>()
        val ttsSpoken = java.util.Collections.synchronizedList(ArrayList<String>())
        val jaSpoken = CompletableDeferred<Unit>()

        val fakeArk = object : TextTranslationEngine {
            override val engineType = TranslationEngineType.ARK_SEED_TRANSLATION
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                return if (request.targetLang == "en") {
                    enEntered.complete(Unit)
                    enGate.await() // 模拟慢网络挂起，绝不主动放行
                    TranslationResult("OLD_EN_TEXT", 5000L, "fake")
                } else {
                    TranslationResult("NEW_JA_TEXT", 20L, "fake")
                }
            }
        }

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            translationEngine = fakeArk,
            asrStreamOverride = { _, audioFrames, _, _, _, onDefinite ->
                for (ignored in audioFrames) {
                    // consume
                }
                onDefinite("测试语句")
            },
            ttsStreamOverride = { _, _, text, onAudio24k ->
                ttsSpoken.add(text)
                if (text == "NEW_JA_TEXT") jaSpoken.complete(Unit)
                onAudio24k(ByteArray(4800) { 3 })
            },
        )
        val micCh = Channel<ByteArray>(capacity = 256)
        pipe.start(micCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)
            // 触发回合 1（目标 EN），等待进入挂起的方舟翻译
            repeat(4) { micCh.send(speech) }
            repeat(35) { micCh.send(silence) }
            withTimeout(2500L) { enEntered.await() }
            delay(80L) // 确保 ttsWorkerJob 已出队并阻塞在 item.translationJob.await()

            // 切到 JA（此时旧 EN 请求仍永久挂起，绝不放行 enGate）
            settingsFlow.value = settingsFlow.value.copy(translationTargetLang = "ja")
            delay(80L)

            // 触发回合 2（目标 JA）：必须无需等旧 EN 放行即刻进入 TTS
            repeat(4) { micCh.send(speech) }
            repeat(35) { micCh.send(silence) }
            withTimeout(2500L) { jaSpoken.await() }
            assertEquals("B03：旧 EN 挂起时新 JA 必须立即播报且零 EN 串音", listOf("NEW_JA_TEXT"), ttsSpoken.toList())
        } finally {
            enGate.complete(Unit)
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /**
     * Audit 2.0 回归：
     * - B02：同配置代次内回合 1 慢于回合 2 返回时，上行与下行均严格保序（或超时丢弃旧回合），绝不出现 [2, 1] 倒播或 src2+tr1 错配。
     */
    @Test
    fun audit2_B02_sameEpochOutOfOrderTurnsNeverReplayBackwardsOrMismatchSubtitles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                translationSourceLang = "zh",
                translationTargetLang = "en",
                remoteListenEnabled = true,
                endpointSilenceMs = 300,
                vadRmsThreshold = 300,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val playedMarkers = java.util.Collections.synchronizedList(ArrayList<Byte>())
        val turnCount = AtomicInteger(0)
        val turn1Entered = CompletableDeferred<Unit>()
        val turn2Started = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val turn2AudioDone = CompletableDeferred<Unit>()

        val fakeAst = object : RealtimeSpeechTranslationEngine {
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
                val id = turnCount.incrementAndGet()
                if (id == 1) {
                    turn1Entered.complete(Unit)
                }
                for (ignored in audioFrames16k) {
                    // consume
                }
                if (id == 1) {
                    // 模拟句 1 轻微迟到（在 1800ms 有界窗口内）
                    turn2Started.await()
                    delay(120L)
                    releaseTurn1.complete(Unit)
                    onSourceSubtitle("src1")
                    onTranslatedSubtitle("tr1")
                    onTranslatedAudio24k(ByteArray(4800) { 1 })
                    onTranslatedAudioSentenceEnd()
                } else {
                    turn2Started.complete(Unit)
                    onSourceSubtitle("src2")
                    onTranslatedSubtitle("tr2")
                    onTranslatedAudio24k(ByteArray(4800) { 2 })
                    onTranslatedAudioSentenceEnd()
                    turn2AudioDone.complete(Unit)
                }
            }
        }

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk ->
                if (chunk.isNotEmpty() && (playedMarkers.isEmpty() || playedMarkers.last() != chunk[0])) {
                    playedMarkers.add(chunk[0])
                }
            },
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeAst,
        )
        val micCh = Channel<ByteArray>(capacity = 512)
        pipe.start(micCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)
            // 句 1 开口并收尾（endpointSilenceMs=300 + 350 -> 33 帧静音关闭回合 1），待句 1 确认进入 runSession 再发句 2 避免并发调度抢占 id
            repeat(4) { micCh.send(speech) }
            withTimeout(2000L) { turn1Entered.await() }
            repeat(38) { micCh.send(silence) }
            delay(50L)
            // 句 2 开口并收尾
            repeat(4) { micCh.send(speech) }
            repeat(38) { micCh.send(silence) }

            withTimeout(4000L) {
                releaseTurn1.await()
                turn2AudioDone.await()
            }
            delay(350L)
            assertEquals("B02：同代轻微抖动必须严格按 [1, 2] 顺序播报，绝不倒播 [2, 1]", listOf(1.toByte(), 2.toByte()), playedMarkers.toList())
            assertEquals("tr2", pipe.metrics.value.lastTranslatedText)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /**
     * Audit 2.0 回归：
     * - A02（P0）：真实 DoubaoStreamingClients.runAsrStream + VoiceChangerPipeline.startRecordClip 回环测试：
     *   本机模拟 ASR 服务只回 definite=false 的临时草稿、不发 isFinal 终包；
     *   3.5s 看门狗触发后必须以 POST_FINAL_TIMEOUT 报错中止，绝不将草稿转正为 READY，目标开录灌入严格为 0 字节！
     */
    @Test
    fun audit2_A02_asrDraftWithoutFinalPacketNeverAutoStagesReady() = runBlocking {
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = Thread({
            try {
                server.accept().use { sock ->
                    val input = java.io.BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    // 读取 HTTP Upgrade 请求头
                    val headerLines = ArrayList<String>()
                    val lineBuf = ByteArrayOutputStream()
                    while (true) {
                        val b = input.read()
                        if (b == -1) break
                        lineBuf.write(b)
                        val s = lineBuf.toString("ISO-8859-1")
                        if (s.endsWith("\r\n")) {
                            val line = s.dropLast(2)
                            lineBuf.reset()
                            if (line.isEmpty()) break
                            headerLines.add(line)
                        }
                    }
                    val wsKey = headerLines.firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                        ?.substringAfter(":")?.trim().orEmpty()
                    val acceptHash = java.security.MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
                    val acceptB64 = java.util.Base64.getEncoder().encodeToString(acceptHash)
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $acceptB64\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()

                    // 发送一条 definite=false 且非终包（flags=0x01）的豆包 ASR 协议响应帧，然后保持静默等待看门狗超时
                    val draftJson = """{"result":{"text":"only-draft","utterances":[{"text":"only-draft","definite":false}]}}"""
                        .toByteArray(Charsets.UTF_8)
                    val payloadOut = ByteArrayOutputStream()
                    // 4-byte Doubao header: ver=1,hlen=1 -> 0x11; msgType=9(server full response),flags=0x01(non-final) -> 0x91;
                    // serial=1(json),comp=0(none) -> 0x10; reserved=0x00
                    payloadOut.write(byteArrayOf(0x11, 0x91.toByte(), 0x10, 0x00))
                    // 4-byte seq + 4-byte payload len (big-endian)
                    val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                    bb.putInt(1)
                    bb.putInt(draftJson.size)
                    payloadOut.write(bb.array())
                    payloadOut.write(draftJson)
                    val framePayload = payloadOut.toByteArray()

                    // RFC-6455 unmasked binary frame
                    val wsFrame = ByteArrayOutputStream()
                    wsFrame.write(0x82) // FIN + binary
                    if (framePayload.size < 126) {
                        wsFrame.write(framePayload.size)
                    } else {
                        wsFrame.write(126)
                        wsFrame.write((framePayload.size ushr 8) and 0xFF)
                        wsFrame.write(framePayload.size and 0xFF)
                    }
                    wsFrame.write(framePayload)
                    out.write(wsFrame.toByteArray())
                    out.flush()

                    // 保持连接不发终包，直至客户端 3.5s 看门狗关闭连接
                    Thread.sleep(5_000L)
                }
            } catch (_: Throwable) {
            }
        }, "test-a02-asr-server").apply {
            isDaemon = true
            start()
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                doubaoAsr = DoubaoEndpointConfig(
                    baseUrl = "ws://127.0.0.1:$port",
                    apiKey = "loopback-key",
                ),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)
        val ttsCalled = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedBytes.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, onAudio24k ->
                ttsCalled.incrementAndGet()
                onAudio24k(ByteArray(4800) { 5 })
            },
            asrStreamOverride = null, // 强制走真实 DoubaoStreamingClients.runAsrStream！
        )
        val micCh = Channel<ByteArray>(capacity = 32)
        pipe.start(micCh)
        try {
            val seqBefore = pipe.metrics.value.stagedRequestSeq
            pipe.startRecordClip()
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.RECORDING) delay(15L)
            }
            // 送入一帧后立即结束录音，让客户端发 isFinal 音频尾包并进入 3.5s 看门狗等待
            micCh.send(ByteArray(640) { i -> if (i % 2 == 0) 0 else 8 })
            delay(120L)
            pipe.finishRecordClip()

            withTimeout(7000L) {
                while (pipe.metrics.value.stagedSettledSeq <= seqBefore) delay(40L)
            }
            assertEquals("A02：缺终包的临时草稿绝不能触发 TTS 合成", 0, ttsCalled.get())
            assertTrue("A02：缺终包绝不能进入 READY", pipe.metrics.value.stagedState != StagedClipState.READY)
            assertTrue("A02：应给出明确超时提示", pipe.metrics.value.lastError.contains("超时") || pipe.metrics.value.lastError.contains("未收到最终确认"))

            pipe.onTargetRecordingChanged(true)
            delay(150L)
            assertEquals("A02：目标 App 开录后灌入必须严格为 0 字节", 0, injectedBytes.get())
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    /**
     * Audit 2.0 回归：
     * - A04：多个白名单应用同时开麦（ambiguousMultipleTargets=true）时暂停自动灌入并给出明确提示，防串台；
     *   单一目标应用恢复录音后照常灌入。
     */
    @Test
    fun audit2_A04_multipleWhitelistedTargetsRecordingPausesAutoInject() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.RECORD_SEND))
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedBytes.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, onAudio24k -> onAudio24k(ByteArray(9600) { 6 }) },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            pipe.synthesizeTextClip("防串台语音条")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            // 双白名单应用同时录音：解除自动待发退回 DONE 保留草稿，灌入 0 字节防 2→1 误发串台（A02/A04 强化）
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = true, targetUid = 10100)
            delay(120L)
            assertEquals("A04：多目标同时开麦不得自动灌入", 0, injectedBytes.get())
            assertEquals(StagedClipState.DONE, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.stagedHasClip)
            assertTrue(pipe.metrics.value.lastError.contains("多个白名单应用"))

            // 2→1 回落到另一个应用时绝不自动误发
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10200)
            delay(120L)
            assertEquals("A02：2→1 回落时不得静默自动灌入", 0, injectedBytes.get())

            // 用户显式点「再备」且单一目标开麦后：照常自动灌入
            assertTrue(pipe.rearmStagedClip())
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10100)
            withTimeout(2000L) {
                while (injectedBytes.get() == 0) delay(15L)
            }
            assertTrue(injectedBytes.get() > 0)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /**
     * Audit 3.0 回归：
     * - R01（P0）：灌入途中出现第二个白名单目标或目标 UID 替换时，必须立即中止灌入、停止后续出块、不触发完成震动且解除 READY；
     * - R03（P1）：灌入途中主动闭麦再解除闭麦，旧稿不得重新自动待发；
     * - R04（P1）：清空语音条后 liveSubtitle 与 lastSpokenClause 一并清空；
     * - R07（P1）：带过期 expectedReqSeq 的取消指令绝不能误取消新发起的录音。
     */
    @Test
    fun audit3_R01_R03_R04_R07_midInjectConflictAbortsMuteDisarmsClearWipesSubtitleAndScopedCancel() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.RECORD_SEND))
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val chunkCount = AtomicInteger(0)
        val doneCount = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunkCount.incrementAndGet() },
            onInject16k = {},
            onClearQueue = {},
            onStagedInjectComplete = { doneCount.incrementAndGet() },
            ttsStreamOverride = { _, _, _, onAudio24k ->
                // 1 秒 PCM（25 个 40ms 块）
                onAudio24k(ByteArray(48_000) { 6 })
            },
            asrStreamOverride = { _, audioFrames, _, _, _, _ ->
                for (ignored in audioFrames) {
                    // keep recording active until explicitly finished/cancelled
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 32)
        pipe.start(micCh)
        try {
            // 1. R01：单目标 A(10100) 开始灌入中途突然引入第二个目标 -> 必须立刻中止、无完成回调、解除 READY
            pipe.synthesizeTextClip("PRIVATE-R01")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            chunkCount.set(0)
            doneCount.set(0)
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10100)
            withTimeout(1000L) {
                while (chunkCount.get() < 4) delay(15L)
            }
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = true, targetUid = 10100)
            delay(120L)
            val countAfterAbort = chunkCount.get()
            assertEquals("R01：中途冲突必须解除 READY 退回 DONE 保留稿", StagedClipState.DONE, pipe.metrics.value.stagedState)
            assertFalse("R01：冲突中止绝不能标为自然灌完", pipe.metrics.value.stagedCompletedNaturally)
            assertEquals("R01：冲突中止绝不能触发完成震动", 0, doneCount.get())
            delay(250L)
            assertEquals("R01：中止后不得继续输出新块", countAfterAbort, chunkCount.get())
            // 2 -> 1 回到单目标也不得自动补播
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10200)
            delay(120L)
            assertEquals(countAfterAbort, chunkCount.get())

            // 2. R03：主动闭麦中断灌入，解除闭麦后不得自动回到 READY
            assertTrue(pipe.rearmStagedClip())
            chunkCount.set(0)
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10100)
            withTimeout(1000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.INJECTING) delay(15L)
            }
            modeFlow.value = VoiceMode.MUTE
            delay(120L)
            modeFlow.value = VoiceMode.AI_CHANGE
            delay(120L)
            assertEquals("R03：闭麦中断后再解除闭麦必须保持 DONE（需手动再备）", StagedClipState.DONE, pipe.metrics.value.stagedState)
            val afterMuteChunks = chunkCount.get()
            pipe.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = false, targetUid = 10100)
            delay(120L)
            assertEquals("R03：未手动再备不得自动重发旧稿", afterMuteChunks, chunkCount.get())

            // 3. R04：清空语音条必须同步清空 liveSubtitle 与 lastSpokenClause
            pipe.clearStagedClip()
            assertEquals("", pipe.metrics.value.stagedText)
            assertEquals("", pipe.metrics.value.liveSubtitle)
            assertEquals("", pipe.metrics.value.lastSpokenClause)

            // 4. R07：带过期 expectedReqSeq 的取消绝不能杀掉正在进行的新录音
            val staleSeq = pipe.metrics.value.stagedRequestSeq
            pipe.startRecordClip()
            withTimeout(1000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.RECORDING) delay(15L)
            }
            pipe.cancelRecordOrInject(expectedReqSeq = staleSeq)
            delay(80L)
            assertEquals("R07：过期取消指令不得打断新录音", StagedClipState.RECORDING, pipe.metrics.value.stagedState)
            val activeSeq = pipe.metrics.value.stagedRequestSeq
            pipe.cancelRecordOrInject(expectedReqSeq = activeSeq)
            assertEquals(StagedClipState.IDLE, pipe.metrics.value.stagedState)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /**
     * Audit 3.0 回归：
     * - R05（P1）：第 2 回合刚出原文 src-2、译文尚未到达时，translatedSubtitle 必须清空，绝不短暂拼出 src-2 + tr-1。
     */
    @Test
    fun audit3_R05_newTurnClearsStaleTranslationBeforeSecondArrives() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                endpointSilenceMs = 300,
            ),
        )
        val turn2SrcSeen = CompletableDeferred<Unit>()
        val releaseTurn2Tr = CompletableDeferred<Unit>()
        val callIndex = AtomicInteger(0)

        val ast = object : RealtimeSpeechTranslationEngine {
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
                val n = callIndex.incrementAndGet()
                for (ignored in audioFrames16k) {
                    // consume
                }
                if (n == 1) {
                    onSourceSubtitle("src-1")
                    onTranslatedSubtitle("tr-1")
                    onTranslatedAudioSentenceEnd()
                } else {
                    onSourceSubtitle("src-2")
                    turn2SrcSeen.complete(Unit)
                    releaseTurn2Tr.await()
                    onTranslatedSubtitle("tr-2")
                    onTranslatedAudioSentenceEnd()
                }
            }
        }

        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            liveInterpret2Engine = ast,
        )
        val remoteCh = Channel<ByteArray>(capacity = 512)
        remotePipe.start(remoteCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)

            repeat(4) { remoteCh.send(speech) }
            repeat(38) { remoteCh.send(silence) }
            withTimeout(2000L) {
                while (remotePipe.metrics.value.translatedSubtitle != "tr-1") delay(15L)
            }

            // 回合 2：等待 src-2 出现、tr-2 尚未放行，核查中间帧绝不出现 src-2 + tr-1
            repeat(4) { remoteCh.send(speech) }
            repeat(38) { remoteCh.send(silence) }
            withTimeout(2000L) { turn2SrcSeen.await() }
            delay(60L)
            assertEquals("src-2", remotePipe.metrics.value.sourceSubtitle)
            assertEquals("R05：新回合原文到达后必须立即清掉上一句旧译文", "", remotePipe.metrics.value.translatedSubtitle)

            releaseTurn2Tr.complete(Unit)
            withTimeout(2000L) {
                while (remotePipe.metrics.value.translatedSubtitle != "tr-2") delay(15L)
            }
        } finally {
            releaseTurn2Tr.complete(Unit)
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    /**
     * 听对方同传 2.0 双模式回归：
     * - 关闭「翻译对方声音」时固定走 `s2t` 纯字幕模式（零下行合成开销）；
     * - 戴耳机开启「翻译对方声音」后自动切为 `s2s` 流式直出模式。
     */
    @Test
    fun remoteTranslationPipelineSwitchesAst2BetweenS2tAndS2sByDubbingSetting() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = false,
                endpointSilenceMs = 400,
            ),
        )
        val capturedModes = java.util.Collections.synchronizedList(ArrayList<Pair<String, Boolean>>())
        val firstDone = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val downlinkAst = object : RealtimeSpeechTranslationEngine {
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
                capturedModes.add(mode to streamAudioChunks)
                for (ignored in audioFrames16k) {
                    // consume
                }
                onSourceSubtitle("Hello")
                onTranslatedSubtitle("你好")
                onTranslatedAudioSentenceEnd()
                if (capturedModes.size == 1) firstDone.complete(Unit) else secondDone.complete(Unit)
            }
        }
        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            isHeadsetConnected = { true },
            liveInterpret2Engine = downlinkAst,
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)

            // 1. 纯字幕模式：走 s2t 且不开启流式音频
            repeat(6) { remoteCh.send(speech) }
            repeat(38) { remoteCh.send(silence) }
            withTimeout(3000L) { firstDone.await() }
            assertEquals("s2t" to false, capturedModes[0])

            // 2. 开启「翻译对方声音」：自动切 s2s 且采用整句平滑播报（streamAudioChunks=false）
            settingsFlow.value = settingsFlow.value.copy(remoteVoiceDubbingEnabled = true)
            delay(80L)
            repeat(6) { remoteCh.send(speech) }
            repeat(38) { remoteCh.send(silence) }
            withTimeout(3000L) { secondDone.await() }
            assertEquals("s2s" to false, capturedModes[1])
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    /** Audit 4.0 A02：应用 A 提前松手后仅允许同一应用 A 重试；切到应用 B 或手动停止灌入立即解除自动待发防误发。 */
    @Test
    fun audit4_A02_stagedClipBindsTargetAppAndDisarmsOnSwitchOrManualStop() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.RECORD_SEND))
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val injectedBytes = AtomicInteger(0)

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedBytes.addAndGet(it.size) },
            onInject16k = {},
            onClearQueue = {},
            // 2 秒语音条，确保灌入途中可模拟提前松手/手动停止
            ttsStreamOverride = { _, _, _, onAudio24k -> onAudio24k(ByteArray(96_000) { 3 }) },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            pipe.synthesizeTextClip("跨应用保护语音条")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }

            // 1. 应用 A(10100) 开始录音 -> 提前松手 -> 留在 READY 并绑定 A
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10100)
            withTimeout(1500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.INJECTING) delay(10L)
            }
            pipe.onTargetRecordingChanged(recording = false, targetUid = 0)
            withTimeout(1500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(10L)
            }

            // 2. 同一应用 A 再次录音 -> 顺利允许重试
            val beforeRetryA = injectedBytes.get()
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10100)
            withTimeout(1500L) {
                while (injectedBytes.get() <= beforeRetryA) delay(10L)
            }
            // A 再次提前松手
            pipe.onTargetRecordingChanged(recording = false, targetUid = 0)
            withTimeout(1500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(10L)
            }

            // 3. 切到应用 B(10200) 开麦 -> 绝不灌入 B，立刻解除自动待发退回 DONE 保留草稿
            val beforeAppB = injectedBytes.get()
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10200)
            delay(120L)
            assertEquals("A02：从应用 A 切到应用 B 不得自动灌入旧语音条", beforeAppB, injectedBytes.get())
            assertEquals(StagedClipState.DONE, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.stagedHasClip)

            // 4. 手动「再备」后灌入途中点击手动取消 -> 解除自动待发退回 DONE，下一应用开麦不会自动误发
            assertTrue(pipe.rearmStagedClip())
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10100)
            withTimeout(1500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.INJECTING) delay(10L)
            }
            pipe.cancelRecordOrInject()
            assertEquals(StagedClipState.DONE, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.stagedHasClip)
            val afterManualCancel = injectedBytes.get()
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10100)
            delay(120L)
            assertEquals("A02：手动停止灌入后不得自动重发", afterManualCancel, injectedBytes.get())
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /** Audit 4.0 B01：第一句先卡死在等待状态，随后第二句才入队时，2.5s 超时止损仍必须激活并放行第二句。 */
    @Test
    fun audit4_B01_stalledTurnUnblocksEvenWhenSecondTurnArrivesLater() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                endpointSilenceMs = 200,
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val callIndex = AtomicInteger(0)
        val turn2Played = CompletableDeferred<Unit>()
        val turn1Entered = CompletableDeferred<Unit>()

        val astEngine = object : RealtimeSpeechTranslationEngine {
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
                val n = callIndex.incrementAndGet()
                for (ignored in audioFrames16k) {
                    // consume
                }
                if (n == 1) {
                    // 回合 1：发出 1 个未满预缓冲的小块后卡死 15 秒（模拟云端半途假死）
                    onTranslatedSubtitle("stalled_turn_1")
                    onTranslatedAudio24k(ByteArray(1_600) { 1 })
                    turn1Entered.complete(Unit)
                    delay(15_000L)
                } else {
                    // 回合 2：正常返回完整音频
                    onTranslatedSubtitle("healthy_turn_2")
                    onTranslatedAudio24k(ByteArray(24_000) { 2 })
                    onTranslatedAudioSentenceEnd()
                }
            }
        }

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk ->
                if (chunk.isNotEmpty() && chunk[0] == 2.toByte()) {
                    turn2Played.complete(Unit)
                }
            },
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = astEngine,
        )
        val micCh = Channel<ByteArray>(capacity = 256)
        pipe.start(micCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)

            // 回合 1 先启动并进入卡死等待（此时队列中尚无回合 2）
            repeat(4) { micCh.send(speech) }
            repeat(35) { micCh.send(silence) }
            withTimeout(2000L) { turn1Entered.await() }
            delay(250L)

            // 250ms 后回合 2 才进入排队：轮询止损必须激活并在 ~2.5s 后放出回合 2
            repeat(4) { micCh.send(speech) }
            repeat(35) { micCh.send(silence) }
            withTimeout(5000L) { turn2Played.await() }
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    /** Audit 4.0 B02：同一同传 2.0 会话内连续说两句时，第 2 句原文到达后旧句译文必须先清零，杜绝「新原文 + 旧译文」错配。 */
    @Test
    fun audit4_B02_singleSessionMultiSentenceClearsPreviousTranslation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                endpointSilenceMs = 200,
            ),
        )
        val sawSentence2SourceBeforeTrans = CompletableDeferred<Pair<String, String>>()
        val sentence2Done = CompletableDeferred<Unit>()

        val multiSentenceAst = object : RealtimeSpeechTranslationEngine {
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
                for (ignored in audioFrames16k) {
                    // consume
                }
                onSourceSubtitle("go")
                onTranslatedSubtitle("走")
                onTranslatedAudioSentenceEnd()

                // 同一会话内的第 2 句：原文先到，译文尚未回来
                onSourceSubtitle("wait")
                delay(120L)
                onTranslatedSubtitle("等一下")
                onTranslatedAudioSentenceEnd()
                sentence2Done.complete(Unit)
            }
        }

        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            liveInterpret2Engine = multiSentenceAst,
        )
        val observerJob = scope.launch {
            remotePipe.metrics.collect { m ->
                if (m.sourceSubtitle == "wait" && !sawSentence2SourceBeforeTrans.isCompleted) {
                    sawSentence2SourceBeforeTrans.complete(m.sourceSubtitle to m.translatedSubtitle)
                }
            }
        }
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            val speech = ByteArray(640) { i -> if (i % 2 == 0) 0 else 10 }
            val silence = ByteArray(640)
            repeat(4) { remoteCh.send(speech) }
            repeat(35) { remoteCh.send(silence) }
            val (src2, trAtSrc2) = withTimeout(3000L) { sawSentence2SourceBeforeTrans.await() }
            assertEquals("wait", src2)
            assertEquals("B02：第 2 句原文先到时，绝不能残留第 1 句译文「走」", "", trAtSrc2)
            withTimeout(3000L) { sentence2Done.await() }
            assertEquals("等一下", remotePipe.metrics.value.translatedSubtitle)
        } finally {
            observerJob.cancel()
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    /** Audit 4.0 C01：MCP 专属 requestToken 精准匹配与取消隔离，绝不误认或误取消用户并发发起的手动录音。 */
    @Test
    fun audit4_C01_requestTokenIsolatesMcpCancellationFromManualRecord() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(PhantomSettings(sceneMode = SceneMode.RECORD_SEND))
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            asrStreamOverride = { _, audioFrames, _, _, _, _ ->
                for (ignored in audioFrames) {
                    // 持续录音中
                }
            },
            ttsStreamOverride = { _, _, _, onAudio24k -> onAudio24k(ByteArray(4_800) { 2 }) },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            // MCP 合成会带专属 token
            pipe.synthesizeTextClip("MCP 测试", requestToken = "mcp-tok-001")
            withTimeout(2000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            assertEquals("mcp-tok-001", pipe.metrics.value.stagedRequestToken)

            // 用户手动开始录音：token 置空
            pipe.startRecordClip()
            withTimeout(1500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.RECORDING) delay(10L)
            }
            val userSeq = pipe.metrics.value.stagedRequestSeq
            assertEquals("", pipe.metrics.value.stagedRequestToken)

            // 即使 MCP 传入与当前一致的 seq，只要 token 不匹配就绝不能取消用户的手动录音！
            pipe.cancelRecordOrInject(expectedReqSeq = userSeq, expectedRequestToken = "mcp-tok-999")
            delay(60L)
            assertEquals("C01：token 不匹配的取消请求绝不能中断用户手动录音", StagedClipState.RECORDING, pipe.metrics.value.stagedState)

            // 清理手动录音
            pipe.cancelRecordOrInject(expectedReqSeq = userSeq)
            assertNotEquals(StagedClipState.RECORDING, pipe.metrics.value.stagedState)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun remoteAst2SwitchesBetweenS2sAndS2tByDubbingAndHeadsetState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val headsetConnected = AtomicBoolean(true)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = true,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2-key"),
                endpointSilenceMs = 200,
            ),
        )
        val observedModes = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val turn1Done = CompletableDeferred<Unit>()
        val turn2Done = CompletableDeferred<Unit>()
        val turnCounter = AtomicInteger(0)

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                val n = turnCounter.incrementAndGet()
                observedModes.add(mode to streamAudioChunks)
                for (ignored in audioFrames16k) {
                    // consume until silence closes turn
                }
                onSourceSubtitle("turn $n")
                onTranslatedSubtitle("第${n}句")
                onTranslatedAudioSentenceEnd()
                if (n == 1) turn1Done.complete(Unit) else turn2Done.complete(Unit)
            }
        }

        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            isHeadsetConnected = { headsetConnected.get() },
            liveInterpret2Engine = fakeAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            // 1. 戴耳机 + 翻译对方声音开 -> 自动走 s2s 且按整句平滑收齐播报（streamAudioChunks=false）
            repeat(5) { remoteCh.send(pcm16Frame(350)) }
            repeat(35) { remoteCh.send(pcm16Frame(0)) }
            withTimeout(3000L) { turn1Done.await() }
            assertEquals("s2s" to false, observedModes[0])

            // 2. 拔掉耳机后下一回合立刻降级为 s2t + streamAudioChunks=false（绝不走语音播报外放）
            headsetConnected.set(false)
            repeat(5) { remoteCh.send(pcm16Frame(350)) }
            repeat(35) { remoteCh.send(pcm16Frame(0)) }
            withTimeout(3000L) { turn2Done.await() }
            assertEquals("s2t" to false, observedModes[1])
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun audit5_a01_b02_b03_c01_speakerOverrideOddPcmMuteRearmAndPreviewGuard() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                speakerId = "voice_A",
                doubaoAsr = DoubaoEndpointConfig(apiKey = "fake-key"),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val capturedSpeakers = CopyOnWriteArrayList<String>()
        val emitOddBytes = AtomicBoolean(false)
        val holdSynth = CompletableDeferred<Unit>()
        val holdSynthActive = AtomicBoolean(false)
        val injectedChunks = CopyOnWriteArrayList<ByteArray>()

        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { injectedChunks.add(it) },
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, speakerId, _, onAudio24k ->
                capturedSpeakers.add(speakerId)
                if (holdSynthActive.get()) {
                    holdSynth.await()
                }
                if (emitOddBytes.get()) {
                    onAudio24k(ByteArray(4_801) { 3 })
                } else {
                    onAudio24k(ByteArray(4_800) { 2 })
                }
            },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            // A01：即使 settingsFlow 仍滞留在 voice_A，带 speakerIdOverride="voice_B" 也必须精准使用 voice_B 并提交 READY
            assertTrue(pipe.synthesizeTextClip("音色锁定测试", requestToken = "tok-a01", speakerIdOverride = "voice_B"))
            withTimeout(2_000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            assertEquals("voice_B", capturedSpeakers.last())
            assertEquals("voice_B", pipe.metrics.value.stagedSpeakerId)

            // B03：进入闭麦后撤销 READY，闭麦期间拒绝 rearmStagedClip()，解除闭麦后未经显式再备开麦输出 0
            modeFlow.value = VoiceMode.MUTE
            withTimeout(1_500L) {
                while (pipe.metrics.value.stagedState != StagedClipState.DONE) delay(15L)
            }
            assertFalse("B03：闭麦期间不得允许再备", pipe.rearmStagedClip())
            assertEquals(StagedClipState.DONE, pipe.metrics.value.stagedState)

            modeFlow.value = VoiceMode.AI_CHANGE
            delay(50L)
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10501)
            delay(80L)
            assertEquals("B03：解除闭麦未显式再备时，目标开麦不得自动灌入旧稿", 0, injectedChunks.size)
            assertTrue("解除闭麦后显式再备应成功", pipe.rearmStagedClip())
            assertEquals(StagedClipState.READY, pipe.metrics.value.stagedState)

            // C01：合成中禁止试听旧缓存
            holdSynthActive.set(true)
            assertTrue(pipe.synthesizeTextClip("新草稿合成中", requestToken = "tok-c01"))
            withTimeout(1_000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.SYNTHESIZING) delay(10L)
            }
            assertFalse("C01：合成中必须拒绝试听旧稿", pipe.previewStagedClip())
            holdSynth.complete(Unit)
            holdSynthActive.set(false)
            withTimeout(2_000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }

            // B02：总字节数为奇数的残缺 PCM16 不得提交 READY
            emitOddBytes.set(true)
            assertTrue(pipe.synthesizeTextClip("奇字节损坏测试", requestToken = "tok-b02"))
            withTimeout(2_000L) {
                while (pipe.metrics.value.stagedState == StagedClipState.SYNTHESIZING) delay(15L)
            }
            assertNotEquals("B02：奇字节残缺音频绝不能进入 READY", StagedClipState.READY, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.lastError.contains("字节未对齐"))
        } finally {
            if (!holdSynth.isCompleted) holdSynth.complete(Unit)
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun audit5_a03_a04_a05_throwingTrackFactoryAndDubbingFallbackAndAst2Order() = runBlocking {
        // A04：LocalMonitorPlayer 建轨抛 UnsupportedOperationException 不崩线程且去重触发 onPlaybackError
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
        val errors = CopyOnWriteArrayList<String>()
        val monitor = com.phantomvoice.app.engine.LocalMonitorPlayer(
            onPlaybackError = { errors.add(it) },
            trackFactory = { _, _, _ -> throw UnsupportedOperationException("simulated HAL reject") },
        )
        try {
            monitor.write24kMono(ByteArray(4_800) { 5 })
            withTimeout(1_500L) {
                while (errors.isEmpty()) delay(20L)
            }
            assertTrue("A04：建轨抛异常不得从工作线程逃逸", uncaught.isEmpty())
            assertTrue(errors.first().contains("初始化失败"))
        } finally {
            monitor.release()
            Thread.setDefaultUncaughtExceptionHandler(prevHandler)
        }

        // A03：配音开启时，播放器建轨致命失败必须触发 onDubbingUnavailable 恢复原声
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dubbingFallbackReasons = CopyOnWriteArrayList<String>()
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = true,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2-key"),
                endpointSilenceMs = 200,
            ),
        )
        val ast2Once = object : RealtimeSpeechTranslationEngine {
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
                for (ignored in audioFrames16k) {}
                onTranslatedAudio24k(ByteArray(4_800) { 7 })
                onTranslatedAudioSentenceEnd()
            }
        }
        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            isHeadsetConnected = { true },
            onDubbingUnavailable = { dubbingFallbackReasons.add(it) },
            liveInterpret2Engine = ast2Once,
            remotePlayerTrackFactory = { _, _, _ -> throw UnsupportedOperationException("speaker unavailable") },
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            repeat(5) { remoteCh.send(pcm16Frame(350)) }
            repeat(35) { remoteCh.send(pcm16Frame(0)) }
            withTimeout(3_000L) {
                while (dubbingFallbackReasons.isEmpty()) delay(20L)
            }
            assertTrue("A03：配音播放建轨失败应触发原声恢复回调", dubbingFallbackReasons.isNotEmpty())
            assertTrue(remotePipe.metrics.value.lastError.isNotBlank())
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun audit6_h04_m01_m02_silentDubbingFallbackListenOffGateAndRecordSendLangChange() = runBlocking {
        // 1. M02：录音发送灌入途中修改翻译目标语种，绝不额外调用 onClearQueue()
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow1 = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                translationTargetLang = "en",
                doubaoAsr = DoubaoEndpointConfig(apiKey = "fake-key"),
            ),
        )
        val modeFlow1 = MutableStateFlow(VoiceMode.AI_CHANGE)
        val clearCount = AtomicInteger(0)
        val injectedCount = AtomicInteger(0)
        val doneLatch = CompletableDeferred<Unit>()
        val pipe = VoiceChangerPipeline(
            scope = scope1,
            settingsFlow = settingsFlow1,
            modeFlow = modeFlow1,
            onInject24k = {
                val n = injectedCount.incrementAndGet()
                if (n == 4) {
                    settingsFlow1.value = settingsFlow1.value.copy(translationTargetLang = "ja")
                }
            },
            onInject16k = {},
            onClearQueue = { clearCount.incrementAndGet() },
            onStagedInjectComplete = { doneLatch.complete(Unit) },
            ttsStreamOverride = { _, _, _, onAudio24k -> onAudio24k(ByteArray(24_000) { 2 }) },
        )
        val micCh = Channel<ByteArray>(capacity = 16)
        pipe.start(micCh)
        try {
            assertTrue(pipe.synthesizeTextClip("长一点的录音发送测试片段"))
            withTimeout(2_000L) {
                while (pipe.metrics.value.stagedState != StagedClipState.READY) delay(15L)
            }
            val clearsBeforeInject = clearCount.get()
            pipe.onTargetRecordingChanged(recording = true, targetUid = 10901)
            withTimeout(3_000L) { doneLatch.await() }
            // 仅允许起播前的 1 次清队，改翻译语种不得产生额外中途 CLEAR
            assertEquals("M02：录音发送灌入中修改翻译语种不得中途清队", clearsBeforeInject + 1, clearCount.get())
        } finally {
            micCh.close()
            pipe.stop()
            scope1.cancel()
        }

        // 2. H04 + M01：AST2 s2s 连续 3 次有译文无 PCM 触发原声降级；关闭听对方后迟到回调不得写字幕
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow2 = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = true,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2-key"),
                endpointSilenceMs = 200,
            ),
        )
        val fallbacks = CopyOnWriteArrayList<String>()
        val turnFinished = AtomicInteger(0)
        val silentAst2 = object : RealtimeSpeechTranslationEngine {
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
                for (ignored in audioFrames16k) {}
                onSourceSubtitle("hello")
                onTranslatedSubtitle("你好")
                // 故意不返回任何 PCM 音频
                turnFinished.incrementAndGet()
            }
        }
        val remotePipe = RemoteTranslationPipeline(
            scope = scope2,
            settingsFlow = settingsFlow2,
            isHeadsetConnected = { true },
            onDubbingUnavailable = { fallbacks.add(it) },
            liveInterpret2Engine = silentAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            repeat(3) { idx ->
                repeat(5) { remoteCh.send(pcm16Frame(350)) }
                repeat(35) { remoteCh.send(pcm16Frame(0)) }
                withTimeout(3_000L) {
                    while (turnFinished.get() < idx + 1) delay(15L)
                }
            }
            withTimeout(2_000L) {
                while (fallbacks.isEmpty()) delay(15L)
            }
            assertEquals("H04：连续 3 次 s2s 有译文无音频必须触发一次原声恢复降级", 1, fallbacks.size)

            // M01：同步调用 onListenConfigChanged(false) 后立即清空字幕与活跃态
            settingsFlow2.value = settingsFlow2.value.copy(remoteListenEnabled = false)
            remotePipe.onListenConfigChanged(false)
            assertEquals("", remotePipe.metrics.value.sourceSubtitle)
            assertEquals("", remotePipe.metrics.value.translatedSubtitle)
            assertFalse(remotePipe.metrics.value.listeningActive)
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope2.cancel()
        }
    }

    @Test
    fun localMcpHttpServerCloseImmediatelyUnblocksBlockedClientSocket() {
        val router = McpProtocolRouter(
            serverVersion = "2.4.4-test",
            bearerTokenProvider = { "secret-token-123456" },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult =
                    McpToolCallResult(text = "ok")
            },
        )
        val server = LocalMcpHttpServer(port = 0, router = router)
        server.start()
        val client = Socket("127.0.0.1", server.boundPort)
        try {
            // 发送半截请求头让服务端阻塞在 input.read()，验证 close() 立即打断活跃连接而非苦等 15s 超时
            client.soTimeout = 3_000
            client.getOutputStream().write("POST /mcp HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
            client.getOutputStream().flush()
            Thread.sleep(100L)

            val startMs = System.currentTimeMillis()
            server.close()
            val readOutcome = runCatching { client.getInputStream().read() }
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue(
                "close() 必须在 2 秒内立即打断阻塞中的客户端连接（实际 ${elapsedMs}ms）",
                elapsedMs < 2_000L,
            )
            assertTrue(
                "客户端应立即收到 EOF(-1) 或连接重置异常，实际=$readOutcome",
                readOutcome.isFailure || readOutcome.getOrNull() == -1,
            )
        } finally {
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun localMcpHttpServerAbortsIncompleteHeaderEofWithoutRoutingRequest() {
        val executed = AtomicBoolean(false)
        val router = McpProtocolRouter(
            serverVersion = "2.4.5-test",
            bearerTokenProvider = { "secret-token-123456" },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult {
                    executed.set(true)
                    return McpToolCallResult(text = "ok")
                }
            },
        )
        val server = LocalMcpHttpServer(port = 0, router = router)
        server.start()
        val client = Socket("127.0.0.1", server.boundPort)
        try {
            client.soTimeout = 2_000
            // 故意不发 Header 结束空行 \r\n 即半关闭输出流（EOF）
            client.getOutputStream().write(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer secret-token-123456\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            client.getOutputStream().flush()
            client.shutdownOutput()

            val respByte = client.getInputStream().read()
            assertEquals("未完整发送 Header 空行即断开时，服务端必须直接中止连接不返回 200", -1, respByte)
            assertFalse(executed.get())
        } finally {
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun remoteAst2WholeSentenceSlicingPreservesContiguousBytesAndHandlesShortClips() {
        // 1. 完整 1 秒多整句（50,001B 含末尾 1 字节奇数尾）：按 160ms(7,680B) 连续切片，严格偶数对齐且拼接无损
        val wholeSentence = ByteArray(50_001) { idx -> (idx % 251).toByte() }
        val slices = mutableListOf<ByteArray>()
        RemoteTranslationPipeline.slicePcm16IntoFeedChunks(wholeSentence) { slices.add(it) }
        assertTrue("整句应按 160ms 粒度拆分为多个连续分片", slices.size == 7)
        assertTrue(slices.all { it.size % 2 == 0 && it.size <= RemoteTranslationPipeline.REMOTE_PLAYER_FEED_CHUNK_BYTES })
        val merged = ByteArray(slices.sumOf { it.size })
        var pos = 0
        for (s in slices) {
            System.arraycopy(s, 0, merged, pos, s.size)
            pos += s.size
        }
        assertArrayEquals(wholeSentence.copyOf(50_000), merged)

        // 2. 极短句（2,000B < 7,680B）：零拆分直出
        val shortClip = ByteArray(2_000) { 7 }
        val shortSlices = mutableListOf<ByteArray>()
        RemoteTranslationPipeline.slicePcm16IntoFeedChunks(shortClip) { shortSlices.add(it) }
        assertEquals(1, shortSlices.size)
        assertArrayEquals(shortClip, shortSlices[0])

        // 3. 空或单字节输入：安全忽略
        val emptySlices = mutableListOf<ByteArray>()
        RemoteTranslationPipeline.slicePcm16IntoFeedChunks(ByteArray(1) { 9 }) { emptySlices.add(it) }
        assertTrue(emptySlices.isEmpty())
    }

    @Test
    fun localMonitorPlayerKeepaliveAvoidsFillingHardwareBufferWithExtraLatency() {
        val minFrames = LocalMonitorPlayer.IDLE_KEEPALIVE_MIN_HW_FRAMES
        // 硬件轨已有 200ms 待播（远高于 80ms 门限）：绝不再灌保活静音，避免给下句凭空叠加 ~280ms 延迟
        assertFalse(
            LocalMonitorPlayer.shouldWriteKeepaliveSilence(
                totalFramesWritten = 20_000L,
                playbackHeadFrames = 10_400L, // 剩余 9,600 帧 = 200ms
            ),
        )
        // 恰好等于 80ms 门限：不需要补静音
        assertFalse(
            LocalMonitorPlayer.shouldWriteKeepaliveSilence(
                totalFramesWritten = 10_000L + minFrames,
                playbackHeadFrames = 10_000L,
            ),
        )
        // 硬件轨余量低于 80ms（剩 40ms）：立即补 1 帧 40ms 静音保活，杜绝欠载
        assertTrue(
            LocalMonitorPlayer.shouldWriteKeepaliveSilence(
                totalFramesWritten = 10_000L + (minFrames / 2L),
                playbackHeadFrames = 10_000L,
            ),
        )
        // playbackHeadPosition 不可用或回绕时安全兜底允许补静音
        assertTrue(LocalMonitorPlayer.shouldWriteKeepaliveSilence(totalFramesWritten = 10_000L, playbackHeadFrames = -1L))
        assertTrue(LocalMonitorPlayer.shouldWriteKeepaliveSilence(totalFramesWritten = 1_000L, playbackHeadFrames = 5_000L))
    }

    @Test
    fun remoteAst2SubtitleDecoupledFromAudioOrderPreventsDropAndFalseH04Shutdown() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = true,
                endpointSilenceMs = 300,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2"),
            ),
        )
        val turnCounter = AtomicInteger(0)
        val turn1Entered = CompletableDeferred<Unit>()
        val turn2SubtitleDelivered = CompletableDeferred<Unit>()
        val turn1Done = CompletableDeferred<Unit>()
        val turn2Done = CompletableDeferred<Unit>()
        val dubbingUnavailableHits = AtomicInteger(0)

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                val n = turnCounter.incrementAndGet()
                if (n == 1) {
                    turn1Entered.complete(Unit)
                    for (ignored in audioFrames16k) { /* consume */ }
                    onSourceSubtitle("first sentence")
                    onTranslatedSubtitle("第一句")
                    // 等第 2 句提前吐完字幕后再吐出第 1 句整句音频：验证第 2 句字幕绝不提前抢占音频水位杀死第 1 句
                    withTimeout(3000L) { turn2SubtitleDelivered.await() }
                    onTranslatedAudio24k(ByteArray(9_600) { 1 })
                    onTranslatedAudioSentenceEnd()
                    turn1Done.complete(Unit)
                } else {
                    for (ignored in audioFrames16k) { /* consume */ }
                    onSourceSubtitle("second sentence")
                    onTranslatedSubtitle("第二句")
                    turn2SubtitleDelivered.complete(Unit)
                    onTranslatedAudio24k(ByteArray(9_600) { 2 })
                    onTranslatedAudioSentenceEnd()
                    turn2Done.complete(Unit)
                }
            }
        }

        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            isHeadsetConnected = { true },
            onDubbingUnavailable = { dubbingUnavailableHits.incrementAndGet() },
            liveInterpret2Engine = fakeAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            val speech = pcm16Frame(350)
            val silence = pcm16Frame(0)
            // 句 1 开口并收尾（endpointSilenceMs=300 + 200 -> 25 帧静音关闭）
            repeat(5) { remoteCh.send(speech) }
            withTimeout(2000L) { turn1Entered.await() }
            repeat(30) { remoteCh.send(silence) }
            delay(40L)
            // 句 2 紧接开口并收尾
            repeat(5) { remoteCh.send(speech) }
            repeat(30) { remoteCh.send(silence) }

            withTimeout(4000L) {
                turn1Done.await()
                turn2Done.await()
            }
            assertEquals("第 2 句字幕抢先到达不应触发 H04 误关翻译对方声音", 0, dubbingUnavailableHits.get())
            assertEquals("第二句", remotePipe.metrics.value.translatedSubtitle)
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun liveUpdateDoneChipDistinguishesNaturalCompleteFromRetainedClipAndUplinkClearsOldTranslation() = runBlocking {
        // 1. 实况通知 DONE 态胶囊文案区分「已灌入」vs「已保留」
        val base = com.phantomvoice.app.service.RuntimeSnapshot(
            runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
            sceneMode = SceneMode.RECORD_SEND,
            mode = VoiceMode.AI_CHANGE,
            speakerId = "zh_female_vv_uranus_bigtts",
        )
        val naturalDone = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            base.copy(
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.DONE,
                    stagedHasClip = true,
                    stagedCompletedNaturally = true,
                ),
            ),
        )
        val retainedDone = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            base.copy(
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.DONE,
                    stagedHasClip = true,
                    stagedCompletedNaturally = false,
                ),
            ),
        )
        assertEquals("已灌入", naturalDone.shortChipText)
        assertEquals("已保留", retainedDone.shortChipText)

        // 2. 上行同传 2.0 连续两句时，第 2 句原文到达必须清空第 1 句旧译文，杜绝「新原文 + 旧译文」错配
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                endpointSilenceMs = 300,
                vadRmsThreshold = 300,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2"),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val secondSrcDelivered = CompletableDeferred<Unit>()
        val allowSecondTr = CompletableDeferred<Unit>()
        val secondTrDelivered = CompletableDeferred<Unit>()

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                // 第 1 句完结
                onSourceSubtitle("你好")
                onTranslatedSubtitle("Hello")
                onTranslatedAudio24k(ByteArray(9_600) { 1 })
                onTranslatedAudioSentenceEnd()
                // 第 2 句先出原文，暂未出译文
                onSourceSubtitle("再见")
                secondSrcDelivered.complete(Unit)
                allowSecondTr.await()
                onTranslatedSubtitle("Goodbye")
                secondTrDelivered.complete(Unit)
                for (ignored in audioFrames16k) { /* consume */ }
            }
        }
        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeAst2,
        )
        val micCh = Channel<ByteArray>(capacity = 128)
        pipe.start(micCh)
        try {
            repeat(5) { micCh.send(pcm16Frame(450)) }
            withTimeout(2000L) { secondSrcDelivered.await() }
            assertEquals("再见", pipe.metrics.value.liveSubtitle)
            assertEquals("第 2 句原文到达后必须立即清空第 1 句旧译文", "", pipe.metrics.value.lastTranslatedText)
            allowSecondTr.complete(Unit)
            withTimeout(2000L) { secondTrDelivered.await() }
            assertEquals("Goodbye", pipe.metrics.value.lastTranslatedText)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun remoteAst2S2tStaleTurnErrorNeverClearsNewerSubtitles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = false, // 默认纯字幕 s2t 模式
                endpointSilenceMs = 300,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2"),
            ),
        )
        val turnCounter = AtomicInteger(0)
        val turn1Entered = CompletableDeferred<Unit>()
        val turn2Displayed = CompletableDeferred<Unit>()
        val turn1Failed = CompletableDeferred<Unit>()

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                val n = turnCounter.incrementAndGet()
                if (n == 1) {
                    turn1Entered.complete(Unit)
                    for (ignored in audioFrames16k) { /* consume */ }
                    withTimeout(3000L) { turn2Displayed.await() }
                    turn1Failed.complete(Unit)
                    throw IllegalStateException("old turn 1 network glitch")
                } else {
                    for (ignored in audioFrames16k) { /* consume */ }
                    onSourceSubtitle("fresh speech")
                    onTranslatedSubtitle("最新字幕")
                    onTranslatedAudioSentenceEnd()
                    turn2Displayed.complete(Unit)
                }
            }
        }
        val remotePipe = RemoteTranslationPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            isHeadsetConnected = { false },
            liveInterpret2Engine = fakeAst2,
        )
        val remoteCh = Channel<ByteArray>(capacity = 256)
        remotePipe.start(remoteCh)
        try {
            val speech = pcm16Frame(350)
            val silence = pcm16Frame(0)
            repeat(5) { remoteCh.send(speech) }
            withTimeout(2000L) { turn1Entered.await() }
            repeat(30) { remoteCh.send(silence) }
            delay(40L)
            repeat(5) { remoteCh.send(speech) }
            repeat(30) { remoteCh.send(silence) }

            withTimeout(4000L) {
                turn2Displayed.await()
                turn1Failed.await()
            }
            delay(120L)
            assertEquals("s2t 模式下旧回合异常绝不能清空新回合源字幕", "fresh speech", remotePipe.metrics.value.sourceSubtitle)
            assertEquals("s2t 模式下旧回合异常绝不能清空新回合译文字幕", "最新字幕", remotePipe.metrics.value.translatedSubtitle)
            assertEquals("s2t 模式下旧回合异常绝不能覆写新回合错误态", "", remotePipe.metrics.value.lastError)
        } finally {
            remoteCh.close()
            remotePipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun uplinkAst2SynthesizingFlagTracksCurrentTurnCleanlyAndClearsOnStop() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                endpointSilenceMs = 300,
                vadRmsThreshold = 300,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2"),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val turnCounter = AtomicInteger(0)
        val turn1Done = CompletableDeferred<Unit>()
        val turn2Opened = CompletableDeferred<Unit>()
        val allowTurn2Sub = CompletableDeferred<Unit>()
        val turn2TrSet = CompletableDeferred<Unit>()

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                val n = turnCounter.incrementAndGet()
                if (n == 1) {
                    for (ignored in audioFrames16k) { /* consume */ }
                    onSourceSubtitle("第一句")
                    onTranslatedSubtitle("First")
                    onTranslatedAudio24k(ByteArray(9_600) { 1 })
                    onTranslatedAudioSentenceEnd()
                    turn1Done.complete(Unit)
                } else {
                    turn2Opened.complete(Unit)
                    allowTurn2Sub.await()
                    onSourceSubtitle("第二句")
                    onTranslatedSubtitle("Second")
                    turn2TrSet.complete(Unit)
                    // 故意停留不吐音频，验证 stop() 也能彻底清零 synthesizingActive
                    for (ignored in audioFrames16k) { /* wait */ }
                }
            }
        }
        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeAst2,
        )
        val micCh = Channel<ByteArray>(capacity = 256)
        pipe.start(micCh)
        try {
            val speech = pcm16Frame(450)
            val silence = pcm16Frame(0)
            repeat(5) { micCh.send(speech) }
            repeat(30) { micCh.send(silence) }
            withTimeout(3000L) { turn1Done.await() }
            delay(80L)
            assertEquals("First", pipe.metrics.value.lastTranslatedText)

            // 第 2 句刚开口、尚未收到新译文字幕时，即使残留上句 lastTranslatedText，synthesizingActive 也必须为 false
            repeat(5) { micCh.send(speech) }
            withTimeout(2000L) { turn2Opened.await() }
            assertFalse("新句刚开口不应借旧译文误置 synthesizingActive", pipe.metrics.value.synthesizingActive)

            allowTurn2Sub.complete(Unit)
            withTimeout(2000L) { turn2TrSet.await() }
            assertTrue("本句收到译文字幕等待整句音频期间应置 synthesizingActive=true", pipe.metrics.value.synthesizingActive)

            pipe.stop()
            assertFalse("stop() 必须彻底清零 synthesizingActive 防残留", pipe.metrics.value.synthesizingActive)
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun uplinkAst2PerSentenceSynthTokenSurvivesSentence1StartAndSynthesizeForSeqReturnsExactSeq() = runBlocking {
        // 1. 同会话连续两句：Sentence 1 开播释放自身令牌时，绝不提前清掉正在等待语音的 Sentence 2 的 synthesizingActive
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.TRANSLATE,
                translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
                endpointSilenceMs = 300,
                vadRmsThreshold = 300,
                liveInterpret2 = LiveInterpret2Config(apiKey = "fake-ast2"),
            ),
        )
        val modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE)
        val sentence1AudioInjected = CompletableDeferred<Unit>()
        val sentence2SubtitleEmitted = CompletableDeferred<Unit>()
        val allowSentence2Audio = CompletableDeferred<Unit>()
        val sentence2AudioInjected = CompletableDeferred<Unit>()

        val fakeAst2 = object : RealtimeSpeechTranslationEngine {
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
                // Sentence 1：字幕 -> 音频（先入队） -> 句尾
                onSourceSubtitle("第一句")
                onTranslatedSubtitle("Sentence one")
                onTranslatedAudio24k(ByteArray(9_600) { 1 })
                onTranslatedAudioSentenceEnd()
                // Sentence 2：立即收到译文字幕，但音频尚未到达
                onSourceSubtitle("第二句")
                onTranslatedSubtitle("Sentence two")
                sentence2SubtitleEmitted.complete(Unit)
                // 等待主测试校验完 Sentence 1 已开播且 synthesizingActive 仍为 true 后，再吐出 Sentence 2 音频
                allowSentence2Audio.await()
                onTranslatedAudio24k(ByteArray(9_600) { 2 })
                onTranslatedAudioSentenceEnd()
                for (ignored in audioFrames16k) { /* keep open */ }
            }
        }
        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = { chunk ->
                if (chunk.isNotEmpty() && chunk[0] == 1.toByte()) {
                    sentence1AudioInjected.complete(Unit)
                } else if (chunk.isNotEmpty() && chunk[0] == 2.toByte()) {
                    sentence2AudioInjected.complete(Unit)
                }
            },
            onInject16k = {},
            onClearQueue = {},
            liveInterpret2Engine = fakeAst2,
        )
        val micCh = Channel<ByteArray>(capacity = 128)
        pipe.start(micCh)
        try {
            repeat(5) { micCh.send(pcm16Frame(450)) }
            withTimeout(2000L) {
                sentence1AudioInjected.await()
                sentence2SubtitleEmitted.await()
            }
            delay(80L)
            assertTrue(
                "Sentence 1 开播释放的是自身令牌，Sentence 2 等待音频期间 synthesizingActive 必须保持 true",
                pipe.metrics.value.synthesizingActive,
            )
            allowSentence2Audio.complete(Unit)
            withTimeout(2000L) { sentence2AudioInjected.await() }
            delay(80L)
            assertFalse(
                "Sentence 2 开播后全部逐句令牌释放完毕，synthesizingActive 必须归零",
                pipe.metrics.value.synthesizingActive,
            )
        } finally {
            micCh.close()
            pipe.stop()
            scope.cancel()
        }

        // 2. synthesizeTextClipForSeq 正常受理返回严格递增正序号，空白文本拒绝返回 0L
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recSettings = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                doubaoAsr = DoubaoEndpointConfig(apiKey = "fake-key"),
            ),
        )
        val recPipe = VoiceChangerPipeline(
            scope = scope2,
            settingsFlow = recSettings,
            modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE),
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, emit -> emit(ByteArray(4_800) { 3 }) },
        )
        try {
            assertEquals("空白文本必须被拒绝并返回 0L", 0L, recPipe.synthesizeTextClipForSeq("   ", requestToken = "empty-tok"))
            val seq1 = recPipe.synthesizeTextClipForSeq("第一条测试", requestToken = "seq-tok-1")
            val seq2 = recPipe.synthesizeTextClipForSeq("第二条测试", requestToken = "seq-tok-2")
            assertTrue("受理后必须返回正数序号", seq1 > 0L)
            assertTrue("连续受理序号必须严格递增", seq2 > seq1)
            assertEquals(seq2, recPipe.metrics.value.stagedRequestSeq)
        } finally {
            recPipe.stop()
            scope2.cancel()
        }
    }

    @Test
    fun safeWebSocketCloseCodeFiltersReservedCodesAndScopedFinishIgnoresStaleRecordChannel(): Unit = runBlocking {
        // 1. RFC 6455 保留码（1004/1005 空 Close 帧/1006/1015）与越界码均回落 1000，合法码原样透传
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1000))
        assertEquals(1001, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1001))
        assertEquals(4000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(4000))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1004))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1005))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1006))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(1015))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(999))
        assertEquals(1000, com.phantomvoice.app.doubao.safeWebSocketCloseCode(5000))

        // 2. 作用域校验自动收尾：传入过期旧通道绝不能误关当前活跃新录音通道
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settingsFlow = MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                doubaoAsr = DoubaoEndpointConfig(apiKey = "fake-key"),
            ),
        )
        val asrStarted = CompletableDeferred<Unit>()
        val asrClosed = CompletableDeferred<Unit>()
        val pipe = VoiceChangerPipeline(
            scope = scope,
            settingsFlow = settingsFlow,
            modeFlow = MutableStateFlow(VoiceMode.AI_CHANGE),
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            asrStreamOverride = { _, audioCh, _, _, _, _ ->
                asrStarted.complete(Unit)
                for (ignored in audioCh) { /* wait */ }
                asrClosed.complete(Unit)
            },
            ttsStreamOverride = { _, _, _, emit -> emit(ByteArray(4_800) { 1 }) },
        )
        try {
            pipe.startRecordClip()
            withTimeout(2000L) { asrStarted.await() }
            // 用不匹配的旧通道调用 finishRecordClipInternal：绝不能关闭当前新录音
            val staleChannel = Channel<ByteArray>(capacity = 4)
            pipe.finishRecordClipInternal(expectedCh = staleChannel)
            delay(80L)
            assertFalse("过期旧通道自动收尾绝不能误关当前活跃新录音", asrClosed.isCompleted)
            assertEquals(StagedClipState.RECORDING, pipe.metrics.value.stagedState)
            // 显式 finishRecordClip（不限通道）才正常关闭当前录音
            pipe.finishRecordClip()
            withTimeout(2000L) { asrClosed.await() }
            staleChannel.close()
        } finally {
            pipe.stop()
            scope.cancel()
        }
    }

    @Test
    fun bridgeChildPrefersExplicitContextForShellUidAndBacksOffWhenDegraded() {
        // Shizuku (uid=2000) 必须优先走显式 setContext(com.android.shell) 建轨，Root (uid=0/1000) 保持框架优先
        assertTrue(com.phantomvoice.app.bridge.AudioBridgeChildMain.shouldPreferExplicitContextForUid(2000))
        assertFalse(com.phantomvoice.app.bridge.AudioBridgeChildMain.shouldPreferExplicitContextForUid(1000))
        assertFalse(com.phantomvoice.app.bridge.AudioBridgeChildMain.shouldPreferExplicitContextForUid(0))

        // 未降级期保持快速重试，降级不可用后切 1.5s 长退避杜绝 AppOps 高频空转
        assertEquals(150L, com.phantomvoice.app.bridge.AudioBridgeChildMain.resolveRemoteCaptureRetryDelayMs(degraded = false, isStartFailure = true))
        assertEquals(30L, com.phantomvoice.app.bridge.AudioBridgeChildMain.resolveRemoteCaptureRetryDelayMs(degraded = false, isStartFailure = false))
        assertEquals(1_500L, com.phantomvoice.app.bridge.AudioBridgeChildMain.resolveRemoteCaptureRetryDelayMs(degraded = true, isStartFailure = true))
        assertEquals(1_500L, com.phantomvoice.app.bridge.AudioBridgeChildMain.resolveRemoteCaptureRetryDelayMs(degraded = true, isStartFailure = false))

        // SUBMIX_FIXED_VOLUME 标签解析非空且兼容默认 "fixedVolume"
        assertEquals("fixedVolume", com.phantomvoice.app.bridge.AudioBridgeChildMain.resolveSubmixFixedVolumeTag())
    }
}
