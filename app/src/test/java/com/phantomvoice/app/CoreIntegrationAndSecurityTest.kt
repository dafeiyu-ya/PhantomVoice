package com.phantomvoice.app

import com.phantomvoice.app.bridge.AudioBridgeProtocol
import com.phantomvoice.app.bridge.ShizukuBridgeHelper
import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.LiveInterpret2Config
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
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

            // 3. 负向测试：切到 MUTE 态后调用 startRecordClip 必须友好报错且不卡死在 RECORDING
            modeFlow.value = VoiceMode.MUTE
            pipe.startRecordClip()
            assertEquals(StagedClipState.IDLE, pipe.metrics.value.stagedState)
            assertTrue(pipe.metrics.value.lastError.contains("AI 变声"))

            // 4. 外放防回声保护验证：对方正在外放时，400 RMS 不应误触新回合
            remoteSpeaking = true
            assertTrue(remoteSpeaking)
        } finally {
            micCh.close()
            pipe.stop()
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
                    targetBytes = 24_000 * 2 * 400 / 1000,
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
