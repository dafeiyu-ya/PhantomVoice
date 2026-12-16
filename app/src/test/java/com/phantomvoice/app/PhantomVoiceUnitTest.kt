package com.phantomvoice.app

import android.media.AudioDeviceInfo
import com.phantomvoice.app.bridge.AudioBridgeProtocol
import com.phantomvoice.app.bridge.PcmMath
import com.phantomvoice.app.bridge.PcmUpsamplerTo48kStereo
import com.phantomvoice.app.bridge.ShizukuAvailability
import com.phantomvoice.app.bridge.ShizukuStatus
import com.phantomvoice.app.bridge.ShortRingBuffer
import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.ProtectedPackages
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceCategory
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.doubao.DoubaoApiException
import com.phantomvoice.app.doubao.DoubaoAsrCodec
import com.phantomvoice.app.doubao.DoubaoHttp
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.doubao.DoubaoTtsConnectionPool
import com.phantomvoice.app.doubao.IncrementalClauseEmitter
import com.phantomvoice.app.engine.ByteBoundedAudioQueue
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.PipelineMetrics
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.mcp.LocalMcpHttpServer
import com.phantomvoice.app.mcp.McpHttpRequest
import com.phantomvoice.app.mcp.McpProtocolRouter
import com.phantomvoice.app.mcp.McpToolCallResult
import com.phantomvoice.app.mcp.McpToolExecutor
import com.phantomvoice.app.mcp.PhantomMcpToolExecutor
import com.phantomvoice.app.service.StartBlockerAction
import com.phantomvoice.app.service.StartPreflightGuard
import com.phantomvoice.app.translation.Ast2ProtobufCodec
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhantomVoiceUnitTest {

    @Test
    fun protectedPackagesStrictlyIsolateSystemAndDafeiyu() {
        assertFalse(ProtectedPackages.isAllowedTarget("io.github.mangi.eta", 10432))
        assertFalse(ProtectedPackages.isAllowedTarget("com.phantomvoice.app", 10500))
        assertFalse(ProtectedPackages.isAllowedTarget("com.oplus.aicall", 10091))
        assertFalse(ProtectedPackages.isAllowedTarget("android", 1000))
        assertFalse(ProtectedPackages.isAllowedTarget("com.android.phone", 1001))
        assertFalse(ProtectedPackages.isAllowedTarget("com.any.system", 9999))
        assertTrue(ProtectedPackages.isAllowedTarget("com.tencent.mm", 10402))
    }

    @Test
    fun unifiedSingleApiKeyPropagatesAsrKeyToTts() {
        val settings = PhantomSettings(
            doubaoAsr = DoubaoEndpointConfig(
                baseUrl = "https://openspeech.bytedance.com",
                apiKey = "test-key-123",
                resourceId = "volc.seedasr.sauc.duration",
            ),
            doubaoTts = DoubaoEndpointConfig(
                resourceId = "seed-tts-3.0",
            ),
        )
        val effTts = settings.effectiveTtsConfig()
        assertEquals("test-key-123", effTts.apiKey)
        assertEquals("seed-tts-3.0", effTts.resourceId)
        assertTrue(effTts.isConfigured())
    }

    @Test
    fun doubaoTts3EndpointNormalizationPreservesCustomProxyAndRoutesDefault() {
        assertEquals("wss://voice.cn-beijing.volces.com", DoubaoHttp.normalizeTts3WsBaseUrl(""))
        assertEquals("wss://voice.cn-beijing.volces.com", DoubaoHttp.normalizeTts3WsBaseUrl("https://openspeech.bytedance.com"))
        assertEquals("wss://proxy.example.com", DoubaoHttp.normalizeTts3WsBaseUrl("https://proxy.example.com/"))
    }

    @Test
    fun doubaoTts3FinalEventDispositionDistinguishesFlushedClosedAndEmpty() {
        assertTrue(DoubaoTtsConnectionPool.isFinalEventReusable(JSONObject("""{"event":"final","reason":"FLUSHED"}"""), receivedAudio = true))
        assertTrue(DoubaoTtsConnectionPool.isFinalEventReusable(JSONObject("""{"event":"final"}"""), receivedAudio = true))
        assertFalse(DoubaoTtsConnectionPool.isFinalEventReusable(JSONObject("""{"event":"final","reason":"CLOSED"}"""), receivedAudio = true))
        assertFalse(DoubaoTtsConnectionPool.isFinalEventReusable(JSONObject("""{"event":"final","reason":"IDLE_TIMEOUT"}"""), receivedAudio = true))
        assertFalse(DoubaoTtsConnectionPool.isFinalEventReusable(JSONObject("""{"event":"final","reason":"FLUSHED"}"""), receivedAudio = false))
    }

    @Test
    fun doubaoAsrEndpointRoutesMultilingualToNostreamAndZhEnToAsync() {
        assertEquals("/api/v3/sauc/bigmodel_async" to false, DoubaoStreamingClients.resolveAsrEndpoint("zh"))
        assertEquals("/api/v3/sauc/bigmodel_async" to false, DoubaoStreamingClients.resolveAsrEndpoint("en"))
        assertEquals("/api/v3/sauc/bigmodel_async" to false, DoubaoStreamingClients.resolveAsrEndpoint("auto"))
        assertEquals("/api/v3/sauc/bigmodel_nostream" to true, DoubaoStreamingClients.resolveAsrEndpoint("ja"))
        assertEquals("/api/v3/sauc/bigmodel_nostream" to true, DoubaoStreamingClients.resolveAsrEndpoint("ko"))
        assertEquals("/api/v3/sauc/bigmodel_nostream" to true, DoubaoStreamingClients.resolveAsrEndpoint("ru"))
    }

    @Test
    fun headsetAudioGuardDistinguishesActualHeadsetAndSpeakerRouteTypes() {
        assertTrue(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertFalse(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertFalse(HeadsetAudioGuard.isHeadsetDeviceType(AudioDeviceInfo.TYPE_REMOTE_SUBMIX))
        assertTrue(HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(null))
    }

    @Test
    fun mcpRouterRejectsNonLoopbackOriginWith403AndAllowsLoopback() = runBlocking {
        assertTrue(McpProtocolRouter.isAllowedOrigin(null))
        assertTrue(McpProtocolRouter.isAllowedOrigin("http://127.0.0.1:18765"))
        assertTrue(McpProtocolRouter.isAllowedOrigin("http://localhost:3000"))
        assertTrue(McpProtocolRouter.isAllowedOrigin("http://[::1]:8080"))
        assertFalse(McpProtocolRouter.isAllowedOrigin("https://evil.example.com"))
        assertFalse(McpProtocolRouter.isAllowedOrigin("http://127.0.0.1.evil.com"))

        val router = McpProtocolRouter(
            serverVersion = "2.2.4",
            bearerTokenProvider = { "tok" },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject) = McpToolCallResult(text = "ok")
            },
        )
        val blocked = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = mapOf(
                    "Authorization" to "Bearer tok",
                    "Origin" to "https://evil.example.com",
                ),
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
            ),
        )
        assertEquals(403, blocked.statusCode)
    }

    @Test(expected = DoubaoApiException::class)
    fun doubaoAsrCodecThrowsOnServerErrorFrame() {
        val errBytes = ByteBuffer.allocate(16)
            .order(ByteOrder.BIG_ENDIAN)
            .put(0x11.toByte())
            .put((15 shl 4).toByte())
            .put((1 shl 4).toByte())
            .put(0)
            .putInt(45000010)
            .putInt(0)
            .array()
        DoubaoAsrCodec.decode(errBytes)
    }

    @Test
    fun doubaoWsUrlNormalization() {
        assertEquals(
            "wss://openspeech.bytedance.com",
            DoubaoHttp.normalizeWsBaseUrl("https://openspeech.bytedance.com/"),
        )
        assertEquals(
            "wss://example.com",
            DoubaoHttp.normalizeWsBaseUrl("example.com"),
        )
    }

    @Test
    fun remainingTailExtractionHandlesPunctuationAndPrefix() {
        assertEquals(
            "晚上一起开黑",
            DoubaoStreamingClients.computeRemainingTail("你好啊，晚上一起开黑", "你好啊，"),
        )
        assertEquals(
            "",
            DoubaoStreamingClients.computeRemainingTail("你好。", "你好。"),
        )
        assertEquals(
            "测试一句",
            DoubaoStreamingClients.computeRemainingTail("测试一句", ""),
        )
    }

    @Test
    fun resamplerAndRingBufferMaintainSmoothFramesAndSilenceFill() {
        val upsampler = PcmUpsamplerTo48kStereo()
        val pcm24k = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1000)
            .putShort(2000)
            .array()
        val stereo48k = upsampler.mono24kLeToStereo48k(pcm24k)
        assertEquals(8, stereo48k.size)
        // 第一个样点与 0 插值 = 500，第二个 = 1000，第三个与 1000 插值 = 1500，第四个 = 2000
        assertEquals(500.toShort(), stereo48k[0])
        assertEquals(1000.toShort(), stereo48k[2])
        assertEquals(1500.toShort(), stereo48k[4])
        assertEquals(2000.toShort(), stereo48k[6])

        val ring = ShortRingBuffer(capacityShorts = 6)
        ring.write(shortArrayOf(10, 20, 30, 40))
        val out = ShortArray(6)
        val read = ring.readOrSilence(out, useComfortNoise = false)
        assertEquals(4, read)
        assertArrayEquals(shortArrayOf(10, 20, 30, 40, 0, 0), out)

        // 默认舒适底噪模式：无数据时填充幅度 <= 4 的非全零底噪，防止微信 2 秒全零中断
        val comfortOut = ShortArray(64)
        assertEquals(0, ring.readOrSilence(comfortOut, useComfortNoise = true))
        assertTrue(comfortOut.any { it.toInt() != 0 })
        assertTrue(comfortOut.all { kotlin.math.abs(it.toInt()) <= 4 })

        // 溢出时保留最新样本
        ring.write(shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val out2 = ShortArray(6)
        ring.readOrSilence(out2, useComfortNoise = false)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7, 8), out2)
    }

    @Test
    fun bridgeProtocolFrameRoundTrip() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        val payload = JSONObject().put("uid", 1000).toString().toByteArray()
        AudioBridgeProtocol.writeFrame(dos, AudioBridgeProtocol.TYPE_AUTH, payload)

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val frame = AudioBridgeProtocol.readFrame(dis)!!
        assertEquals(AudioBridgeProtocol.TYPE_AUTH, frame.type)
        assertArrayEquals(payload, frame.payload)
        assertTrue(AudioBridgeProtocol.constantTimeEquals("abc123", "abc123"))
        assertFalse(AudioBridgeProtocol.constantTimeEquals("abc123", "abc124"))
    }

    @Test
    fun resamplerPreservesOddByteSplitAcrossFrames() {
        val upsampler = PcmUpsamplerTo48kStereo()
        val full = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1000)
            .putShort(2000)
            .array()
        // 拆成 3 字节 + 1 字节的奇数分片
        val part1 = upsampler.mono24kLeToStereo48k(full.copyOfRange(0, 3))
        val part2 = upsampler.mono24kLeToStereo48k(full.copyOfRange(3, 4))
        assertEquals(4, part1.size)
        assertEquals(4, part2.size)
        assertEquals(1000.toShort(), part1[2])
        assertEquals(2000.toShort(), part2[2])
    }

    @Test
    fun pcmMathComputesRmsAccurately() {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1000)
            .putShort(-1000)
            .putShort(1000)
            .putShort(-1000)
            .array()
        assertEquals(1000, PcmMath.computeRmsPcm16Le(bytes))
    }

    @Test
    fun settingsBackwardCompatibleWithLegacyV1JsonAndSceneModeDefaults() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        // 模拟旧版含历史废弃字段（含 v2.2.11 之前的 remoteSpeakTranslation / remoteMuteOriginalVoice）的 JSON，确保无缝向前兼容
        val legacyJson = """{"shareCredentials":true,"recordAutoInjectOnTargetRecord":true,"antiFeedbackGateEnabled":true,"remoteSpeakTranslation":true,"remoteMuteOriginalVoice":true,"speakerId":"zh_female_vv_uranus_bigtts","endpointSilenceMs":400}"""
        val decoded = json.decodeFromString<PhantomSettings>(legacyJson)
        assertEquals(SceneMode.REALTIME_CHAT, decoded.sceneMode)
        assertTrue(decoded.vibrateOnInjectDone)
        assertTrue(decoded.realtimeIncrementalEnabled)
        assertFalse(decoded.remoteListenEnabled)
        assertTrue(decoded.remoteSubtitleOverlayEnabled)
        assertTrue(decoded.subtitleOverlayTouchLocked)
        assertFalse(decoded.mcpServerEnabled)
        assertFalse(decoded.mcpOverlayKeepAlive)

        val roundTrip = json.decodeFromString<PhantomSettings>(
            json.encodeToString(PhantomSettings.serializer(), decoded.copy(sceneMode = SceneMode.RECORD_SEND)),
        )
        assertEquals(SceneMode.RECORD_SEND, roundTrip.sceneMode)
        assertEquals(StagedClipState.IDLE, PipelineMetrics().stagedState)
    }

    @Test
    fun incrementalClauseEmitterSplitsPunctuationAndFlushesTailWithoutDuplicates() {
        val emitter = IncrementalClauseEmitter()
        // 尚无确认尾字，不提前发射防止回改
        assertEquals(null, emitter.onPreview("兄弟们注意，"))
        // 标点后出现 >= 2 个确认后续字符，立刻发射第一句
        assertEquals("兄弟们注意，", emitter.onPreview("兄弟们注意，中路"))
        // 继续说话未到下一个标点，不重复发射
        assertEquals(null, emitter.onPreview("兄弟们注意，中路有人蹲着"))
        // 出现第二个标点且有后续字，仅发射第二分句
        assertEquals("中路有人蹲着，", emitter.onPreview("兄弟们注意，中路有人蹲着，快撤"))
        // 句末冲刷只返回未发出的尾句，零重复
        assertEquals("快撤退！", emitter.flushTail("兄弟们注意，中路有人蹲着，快撤退！"))
        // 再次冲刷返回 null
        assertEquals(null, emitter.flushTail("兄弟们注意，中路有人蹲着，快撤退！"))
    }

    @Test
    fun incrementalClauseEmitterHandlesLongUnpunctuatedSpeechAfterTwoStableFrames() {
        val emitter = IncrementalClauseEmitter()
        val longText = "一二三四五六七八九十甲乙丙丁戊己庚辛壬癸"
        // 第 1 帧长句：等待下一帧确认前缀稳定
        assertEquals(null, emitter.onPreview(longText))
        // 第 2 帧前缀一致：立刻切分前 12 字送合成
        assertEquals("一二三四五六七八九十甲乙", emitter.onPreview(longText + "子"))
        // 句末冲刷剩余尾部
        assertEquals("丙丁戊己庚辛壬癸子", emitter.flushTail(longText + "子"))
    }

    @Test
    fun incrementalClauseEmitterProtectsNumbersEnglishWordsAndAsrRevisions() {
        // 1. 千分位逗号（1,000）与小数点（3.5）绝不被误判为断句标点
        val numEmitter = IncrementalClauseEmitter()
        assertEquals(null, numEmitter.onPreview("一共是1,000块钱"))
        assertEquals(null, numEmitter.onPreview("一共是1,000块钱还有3.5元"))
        assertEquals("一共是1,000块钱还有3.5元", numEmitter.flushTail("一共是1,000块钱还有3.5元"))

        // 2. 英文长句无标点切分必须在词边界截断，绝不把单词 "the" 拦腰切成 "th" + "e"
        val enEmitter = IncrementalClauseEmitter()
        val en1 = "Please tell the team about this update"
        assertEquals(null, enEmitter.onPreview(en1))
        val firstChunk = enEmitter.onPreview("$en1 right now")
        assertTrue("英文稳定前缀应在词边界切出有效片段: $firstChunk", firstChunk != null && firstChunk.isNotEmpty())
        val tail = enEmitter.flushTail("$en1 right now")
        assertTrue("切分片段与尾部绝不能把 the 拦腰斩断: first=$firstChunk tail=$tail", !firstChunk!!.endsWith("th"))
        assertEquals("Please tell the team about this update right now", "$firstChunk $tail".replace(Regex("\\s+"), " ").trim())

        // 3. ASR 预览回改已发出前缀（插入否定词「不」）：预览期暂停激进切分，收尾按最长公共前缀保留「不」
        val revEmitter = IncrementalClauseEmitter()
        assertEquals("我今天订票，", revEmitter.onPreview("我今天订票，明天"))
        assertEquals(null, revEmitter.onPreview("我今天不订票，明天再说"))
        val revisedTail = revEmitter.flushTail("我今天不订票，明天再说")
        assertTrue("前缀回改后必须保留修正后的否定词「不」: $revisedTail", revisedTail != null && revisedTail.contains("不订票"))
    }

    @Test
    fun doubaoVoicePresetsContainAll69SeedTts3VoicesAndMigrateLegacySpeakers() {
        assertEquals(69, DoubaoVoicePresets.all.size)
        assertEquals(69, DoubaoVoicePresets.all.map { it.id }.toSet().size)
        assertTrue(DoubaoVoicePresets.all.all { it.id.contains("_v3_") })
        assertEquals(20, DoubaoVoicePresets.countFor(VoiceCategory.ZH_FEMALE))
        assertEquals(13, DoubaoVoicePresets.countFor(VoiceCategory.ZH_MALE))
        assertEquals(5, DoubaoVoicePresets.countFor(VoiceCategory.DIALECT))
        assertEquals(31, DoubaoVoicePresets.countFor(VoiceCategory.ENGLISH))

        // 默认配置使用纯净豆包 3.0（团子）
        val defaultSettings = PhantomSettings()
        assertEquals(DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID, defaultSettings.speakerId)
        assertEquals("seed-tts-3.0", defaultSettings.effectiveTtsConfig().resourceId)
        assertEquals("团子", DoubaoVoicePresets.displayName("multi_female_tuanzi_v3_uranus_bigtts"))
        assertTrue(DoubaoVoicePresets.filter(VoiceCategory.ALL, "川妹").any { it.id.contains("sichuan") })

        // 旧版 2.0 音色 ID 会被识别为需平滑迁移，自定义 3.0 音色正常放行
        assertFalse(DoubaoVoicePresets.isSupportedSpeaker("zh_female_vv_uranus_bigtts"))
        assertTrue(DoubaoVoicePresets.isSupportedSpeaker("multi_female_tuanzi_v3_uranus_bigtts"))
    }

    @Test
    fun customVoicePresetSupportsV3StandardAndCloneAndSurvivesSwitching() {
        val clonedV3 = CustomVoicePreset(id = "S_clone_v3", name = "我的3.0复刻", resourceId = "seed-icl-3.0")
        val stdV3 = CustomVoicePreset(id = "multi_custom_01", name = "定制声线", resourceId = "")
        val settings = PhantomSettings(
            speakerId = "S_clone_v3",
            customVoices = listOf(clonedV3, stdV3),
        )
        assertEquals("seed-icl-3.0", settings.effectiveTtsConfig().resourceId)
        assertTrue(DoubaoVoicePresets.isV3Clone(settings.effectiveTtsConfig().resourceId))
        assertTrue(DoubaoVoicePresets.isSupportedSpeaker("S_clone_v3", settings.customVoices))
        assertEquals("我的3.0复刻", DoubaoVoicePresets.displayName("S_clone_v3", settings.customVoices))
        assertEquals("自定义 · 3.0 复刻", DoubaoVoicePresets.displayTag("S_clone_v3", settings.customVoices))

        val sStd = settings.copy(speakerId = "multi_custom_01")
        assertEquals("seed-tts-3.0", sStd.effectiveTtsConfig().resourceId)
        assertFalse(DoubaoVoicePresets.isV3Clone(sStd.effectiveTtsConfig().resourceId))
        assertEquals("自定义 · 3.0 标准", DoubaoVoicePresets.displayTag("multi_custom_01", sStd.customVoices))
        assertEquals(2, DoubaoVoicePresets.countFor(VoiceCategory.CUSTOM, sStd.customVoices))
        assertEquals(71, DoubaoVoicePresets.countFor(VoiceCategory.ALL, sStd.customVoices))
    }

    @Test
    fun byteBoundedAudioQueueRetainsManySmallFramesWithoutPrematureDropAndRespectsByteCap() {
        val queue = ByteBoundedAudioQueue(maxBytes = 300_000)
        // 连续高速塞入 300 个 960 字节小帧（远超旧版 192 槽上限，总计 288KB < 300KB），一帧都不应丢失
        for (i in 0 until 300) {
            queue.offer(ByteArray(960) { (i and 0xFF).toByte() })
        }
        assertEquals(300 * 960, queue.bufferedBytes())
        var count = 0
        while (true) {
            val head = queue.poll(5) ?: break
            assertEquals((count and 0xFF).toByte(), head.data[0])
            count++
        }
        assertEquals(300, count)

        // 超过字节上限时按字节精准淘汰最老帧
        val smallQ = ByteBoundedAudioQueue(maxBytes = 10)
        smallQ.offer(byteArrayOf(1, 2, 3, 4))
        smallQ.offer(byteArrayOf(5, 6, 7, 8))
        smallQ.offer(byteArrayOf(9, 10, 11, 12))
        assertEquals(8, smallQ.bufferedBytes())
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), smallQ.poll(5)?.data)
        assertArrayEquals(byteArrayOf(9, 10, 11, 12), smallQ.poll(5)?.data)

        // Seed TTS 3.0 统一复用单 X-Api-Key
        val unifiedSettings = PhantomSettings(
            doubaoAsr = DoubaoEndpointConfig(apiKey = "k-3"),
        )
        val effTts = unifiedSettings.effectiveTtsConfig()
        assertEquals("k-3", effTts.apiKey)
    }

    @Test
    fun mcpRouterEnforcesBearerAuthAndSupportsBothLatestAndStandardHandshake() = runBlocking {
        val secret = "pv_test_secret_token_123456"
        val router = McpProtocolRouter(
            serverVersion = "1.5.0",
            bearerTokenProvider = { secret },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult =
                    McpToolCallResult(
                        text = "ok:$name:${arguments.optString("voice")}",
                        structuredContent = JSONObject().put("tool", name),
                    )
            },
        )

        // 1. 缺少或错误 Bearer Token 必须被 401 拒绝
        val unauth = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = emptyMap(),
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
            ),
        )
        assertEquals(401, unauth.statusCode)

        // 2. /health 探活无需 Token 且不暴露密钥
        val health = router.handle(McpHttpRequest("GET", "/health", emptyMap(), ""))
        assertEquals(200, health.statusCode)
        assertFalse(health.body.contains(secret))

        // 3. 标准 MCP initialize 握手 + 会话 ID 派发
        val authHeaders = mapOf("Authorization" to "Bearer $secret")
        val initResp = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = authHeaders,
                body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
            ),
        )
        assertEquals(200, initResp.statusCode)
        val sessionId = initResp.headers[McpProtocolRouter.HEADER_SESSION_ID].orEmpty()
        assertTrue(sessionId.isNotBlank())
        val initJson = JSONObject(initResp.body)
        assertEquals("2025-06-18", initJson.getJSONObject("result").getString("protocolVersion"))

        // 4. notifications/initialized 返回 202 Accepted
        val notifResp = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = authHeaders + (McpProtocolRouter.HEADER_SESSION_ID to sessionId),
                body = """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
            ),
        )
        assertEquals(202, notifResp.statusCode)

        // 5. tools/list 返回 7 个完整工具且附带 resultType=complete（兼容大肥鱼直连发现）
        val listResp = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = authHeaders + (McpProtocolRouter.HEADER_PROTOCOL_VERSION to "2025-11-25"),
                body = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
            ),
        )
        assertEquals(200, listResp.statusCode)
        val listResult = JSONObject(listResp.body).getJSONObject("result")
        assertEquals("complete", listResult.getString("resultType"))
        assertEquals(7, listResult.getJSONArray("tools").length())

        // 6. tools/call 正确派发并返回 MCP content + structuredContent
        val callResp = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = authHeaders,
                body = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"update_voice_settings","arguments":{"voice":"团子"}}}""",
            ),
        )
        assertEquals(200, callResp.statusCode)
        val callResult = JSONObject(callResp.body).getJSONObject("result")
        assertEquals("complete", callResult.getString("resultType"))
        assertFalse(callResult.getBoolean("isError"))
        assertEquals(
            "ok:update_voice_settings:团子",
            callResult.getJSONArray("content").getJSONObject(0).getString("text"),
        )

        // 7. DELETE /mcp 清理会话返回 204
        val delResp = router.handle(
            McpHttpRequest(
                method = "DELETE",
                path = "/mcp",
                headers = authHeaders + (McpProtocolRouter.HEADER_SESSION_ID to sessionId),
                body = "",
            ),
        )
        assertEquals(204, delResp.statusCode)
    }

    @Test
    fun localMcpHttpServerEndToEndLoopbackRoundTripAndVoiceResolver() {
        val token = "pv_e2e_token_abcdef"
        val router = McpProtocolRouter(
            serverVersion = "1.5.0",
            bearerTokenProvider = { token },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult =
                    McpToolCallResult(text = "called:$name")
            },
        )
        LocalMcpHttpServer(port = 0, router = router).use { server ->
            server.start()
            val url = "http://127.0.0.1:${server.boundPort}/mcp"
            val client = OkHttpClient()
            val mediaType = "application/json; charset=utf-8".toMediaType()

            // 未携带 Token 应返回 401
            val badReq = Request.Builder()
                .url(url)
                .post("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""".toRequestBody(mediaType))
                .build()
            client.newCall(badReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // 模拟大肥鱼客户端完整请求头
            val okReq = Request.Builder()
                .url(url)
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer $token")
                .header("MCP-Protocol-Version", "2025-11-25")
                .post("""{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"get_status","arguments":{}}}""".toRequestBody(mediaType))
                .build()
            client.newCall(okReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = JSONObject(resp.body.string())
                assertEquals(42, body.getInt("id"))
                assertEquals(
                    "called:get_status",
                    body.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"),
                )
            }
        }

        // 验证自然语言音色模糊匹配（含自定义 3.0 音色）
        val custom = listOf(CustomVoicePreset(id = "S_my_clone_3", name = "我的御姐音", resourceId = "seed-icl-3.0"))
        assertEquals("multi_female_tuanzi_v3_uranus_bigtts", PhantomMcpToolExecutor.resolveVoice("团子", custom)?.id)
        assertEquals("multi_female_sichuandialectfemalevoicedb_3_v3_uranus_bigtts", PhantomMcpToolExecutor.resolveVoice("川妹", custom)?.id)
        assertEquals("S_my_clone_3", PhantomMcpToolExecutor.resolveVoice("御姐", custom)?.id)
    }

    @Test
    fun byteBoundedAudioQueuePrebufferWaitsAfterFirstPollAndTagsGenerationsOnClear() {
        val q = ByteBoundedAudioQueue(maxBytes = 100_000)
        // 模拟首包被 poll 取走后队列为空的场景，awaitPrebuffer 必须等待后续包而非立即跳过
        q.offer(ByteArray(1000))
        val first = q.poll(10)
        assertEquals(1000, first?.data?.size)
        val gen0 = first!!.generation
        assertEquals(0, q.bufferedBytes())

        val feeder = Thread {
            Thread.sleep(35)
            q.offer(ByteArray(4000))
        }.apply { start() }
        val t0 = System.currentTimeMillis()
        val ok = q.awaitPrebuffer(expectedGeneration = gen0, targetBytes = 3800, maxWaitMs = 500)
        val elapsed = System.currentTimeMillis() - t0
        feeder.join(500)
        assertTrue("未发生 flush 时预缓冲应返回 true", ok)
        assertTrue("应等待后续分片到达而非 0ms 跳过 (elapsed=$elapsed)", elapsed >= 20)
        assertTrue("达到目标字节后应立刻唤醒而非死等超时 (elapsed=$elapsed)", elapsed < 350)
        assertEquals(4000, q.bufferedBytes())

        // C03/E4：awaitPrebuffer 期间发生 clear()，必须立即唤醒并返回 false，阻止旧块继续写出
        val gen1 = q.clear()
        val clearer = Thread {
            Thread.sleep(25)
            q.clear()
        }.apply { start() }
        val t1 = System.currentTimeMillis()
        val stillValidAfterClear = q.awaitPrebuffer(expectedGeneration = gen1, targetBytes = 5000, maxWaitMs = 1000)
        val clearElapsed = System.currentTimeMillis() - t1
        clearer.join(500)
        assertFalse("等待预缓冲期间发生 clear() 必须返回 false 丢弃旧块", stillValidAfterClear)
        assertTrue("clear() 应立即唤醒预缓冲等待 (clearElapsed=$clearElapsed)", clearElapsed < 350)

        // C03/E5：clear() 之后立即入队的新首块携带最新代次，poll 后 generation == currentGeneration()，绝不被误吞
        val newGen = q.clear()
        q.offer(byteArrayOf(7, 8, 9, 10))
        val newItem = q.poll(100)
        assertNotNull(newItem)
        assertEquals(newGen, newItem!!.generation)
        assertEquals(q.currentGeneration(), newItem.generation)
        assertArrayEquals(byteArrayOf(7, 8, 9, 10), newItem.data)
    }

    @Test
    fun headsetAudioGuardEnforcesHardSpeakerProtectionAcrossAllScenes() {
        // 未连接耳机：实时对话与实时翻译硬禁止开启耳返；录音发送允许外放耳返
        assertFalse(HeadsetAudioGuard.canEnableMonitor(SceneMode.REALTIME_CHAT, headsetConnected = false))
        assertFalse(HeadsetAudioGuard.canEnableMonitor(SceneMode.TRANSLATE, headsetConnected = false))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.RECORD_SEND, headsetConnected = false))

        // 已连接耳机：三模式耳返全部放行
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.REALTIME_CHAT, headsetConnected = true))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.TRANSLATE, headsetConnected = true))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.RECORD_SEND, headsetConnected = true))

        // 代码层清洗：外放从录音发送切回实时翻译时，自动关闭耳返
        val rawTranslate = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            localMonitorEnabled = true,
        )
        val cleanedTranslate = HeadsetAudioGuard.sanitizeSettings(rawTranslate, headsetConnected = false)
        assertFalse(cleanedTranslate.localMonitorEnabled)

        // 代码层清洗：录音发送未连耳机时保留耳返
        val rawRecord = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            localMonitorEnabled = true,
        )
        val cleanedRecord = HeadsetAudioGuard.sanitizeSettings(rawRecord, headsetConnected = false)
        assertTrue(cleanedRecord.localMonitorEnabled)

        // 已连接耳机时原样保留
        assertEquals(rawTranslate, HeadsetAudioGuard.sanitizeSettings(rawTranslate, headsetConnected = true))
    }

    @Test
    fun ast2ProtobufCodecAndAudioDecodersHandleFloat32AndInt16Cleanly() {
        val startBytes = Ast2ProtobufCodec.encodeStartSession(
            sessionId = "sid-1",
            uid = "u1",
            mode = "s2s",
            sourceLang = "zh",
            targetLang = "en",
            denoise = false,
        )
        assertTrue(startBytes.isNotEmpty())
        val taskBytes = Ast2ProtobufCodec.encodeTaskRequest("sid-1", ByteArray(64) { 1 })
        assertTrue(taskBytes.size > 64)
        val finishBytes = Ast2ProtobufCodec.encodeFinishSession("sid-1")
        assertTrue(finishBytes.isNotEmpty())

        // 构造 Float32LE 24kHz 正弦样本，校验自动检测并无损转码为 PCM16LE
        val floatBuf = ByteBuffer.allocate(16 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16) {
            floatBuf.putFloat(if (i % 2 == 0) 0.5f else -0.5f)
        }
        val (pcmFromFloat, encFloat) = VolcLiveInterpret2Engine.decodeAst2AudioToPcm16Le(floatBuf.array())
        assertEquals("float32le", encFloat)
        assertEquals(16 * 2, pcmFromFloat.size)
        val firstSample = ByteBuffer.wrap(pcmFromFloat, 0, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertTrue("0.5f 应映射到 ~16384 (actual=$firstSample)", firstSample in 16380..16386)

        // 构造典型 Int16LE 样本，校验格式自检能平滑直通不误转成噪声
        val int16Buf = ByteBuffer.allocate(32 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 32) {
            int16Buf.putShort(((i * 900) % 12000).toShort())
        }
        val (pcmFromInt16, encInt16) = VolcLiveInterpret2Engine.decodeAst2AudioToPcm16Le(int16Buf.array())
        assertEquals("int16le", encInt16)
        assertArrayEquals(int16Buf.array(), pcmFromInt16)
    }

    @Test
    fun translationLanguagesAndArkPayloadParsersHandleBidirectionalRules() {
        // 方舟支持多语 auto 自动识别；同传 2.0 有限支持 auto->zh/en 中英混排自动识别，其余目标语自动落回具体源语种且至少含中/英
        assertEquals("auto" to "zh", TranslationLanguages.resolveRemotePair("auto", "zh", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("auto" to "zh", TranslationLanguages.resolveRemotePair("auto", "zh", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("zh" to "ja", TranslationLanguages.resolveRemotePair("auto", "ja", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("zh" to "ja", TranslationLanguages.enforceAst2Pair("ko", "ja", preferKeepSource = false))
        assertEquals("ko" to "zh", TranslationLanguages.enforceAst2Pair("ko", "ja", preferKeepSource = true))

        // 方舟 /responses 与 /chat/completions 双协议解析
        val responsesJson = """{"output":[{"content":[{"type":"output_text","text":"Two enemies on B!"}]}]}"""
        assertEquals("Two enemies on B!", VolcArkTranslationEngine.parseResponsesPayload(responsesJson))
        val chatJson = """{"choices":[{"message":{"content":"\"Go B now\""}}]}"""
        assertEquals("Go B now", VolcArkTranslationEngine.cleanTranslatedOutput(VolcArkTranslationEngine.parseChatCompletionsPayload(chatJson)!!))
    }

    @Test
    fun mcpRouterFailsClosedWhenBearerTokenIsBlank() = runBlocking {
        val router = McpProtocolRouter(
            serverVersion = "2.0.0",
            bearerTokenProvider = { "" },
            executor = object : McpToolExecutor {
                override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult =
                    McpToolCallResult(text = "should-not-run")
            },
        )
        val resp = router.handle(
            McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = mapOf("Authorization" to "Bearer anything"),
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
            ),
        )
        assertEquals(401, resp.statusCode)
    }

    @Test
    fun bridgeBackendModeDefaultsAndStdioMagicSyncRecoversFromStrayPrefix() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacy = json.decodeFromString<PhantomSettings>("""{"endpointSilenceMs":400}""")
        assertEquals(BridgeBackendMode.ROOT_KSU, legacy.bridgeBackendMode)

        val shizukuEncoded = json.encodeToString(
            PhantomSettings.serializer(),
            legacy.copy(bridgeBackendMode = BridgeBackendMode.SHIZUKU),
        )
        assertEquals(
            BridgeBackendMode.SHIZUKU,
            json.decodeFromString<PhantomSettings>(shizukuEncoded).bridgeBackendMode,
        )

        // 模拟 Shizuku stdio 管道启动前存在杂散日志前缀，首帧必须准确同步到 MAGIC 并完整解析后续语音帧
        val baos = ByteArrayOutputStream()
        baos.write("ART startup banner line\n".toByteArray(Charsets.UTF_8))
        val dos = DataOutputStream(baos)
        val authPayload = JSONObject().put("token", "tok-abc").put("uid", 2000).toString().toByteArray(Charsets.UTF_8)
        AudioBridgeProtocol.writeFrame(dos, AudioBridgeProtocol.TYPE_AUTH, authPayload)
        val micPayload = ByteArray(640) { (it and 0x7F).toByte() }
        AudioBridgeProtocol.writeFrame(dos, AudioBridgeProtocol.TYPE_MIC_PCM_16K, micPayload)

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val first = AudioBridgeProtocol.readFrameAfterSync(dis)!!
        assertEquals(AudioBridgeProtocol.TYPE_AUTH, first.type)
        assertArrayEquals(authPayload, first.payload)

        val second = AudioBridgeProtocol.readFrame(dis)!!
        assertEquals(AudioBridgeProtocol.TYPE_MIC_PCM_16K, second.type)
        assertArrayEquals(micPayload, second.payload)
    }

    @Test
    fun startPreflightGuardBlocksMissingPrivilegesAndPassesWhenReady() {
        val base = PhantomSettings(
            targetPackages = setOf("com.tencent.mm"),
            voiceMode = VoiceMode.PASSTHROUGH,
            bridgeBackendMode = BridgeBackendMode.SHIZUKU,
        )

        // 1. 白名单为空 -> 拦截并引导去选应用
        val noApps = StartPreflightGuard.evaluate(
            settings = base.copy(targetPackages = emptySet()),
            shizukuStatus = ShizukuStatus(ShizukuAvailability.READY, 2000, "ok"),
            rootAvailable = true,
        )
        assertEquals(StartBlockerAction.GO_APPS, noApps?.primaryAction)

        // 2. AI 变声缺密钥 -> 拦截并引导去设置
        val noKey = StartPreflightGuard.evaluate(
            settings = base.copy(voiceMode = VoiceMode.AI_CHANGE),
            shizukuStatus = ShizukuStatus(ShizukuAvailability.READY, 2000, "ok"),
            rootAvailable = true,
        )
        assertEquals(StartBlockerAction.GO_SETTINGS, noKey?.primaryAction)

        // 3. Shizuku 未安装 / 未运行 / 未授权 -> 精准拦截与动作
        assertEquals(
            StartBlockerAction.SWITCH_TO_ROOT,
            StartPreflightGuard.evaluate(base, ShizukuStatus(ShizukuAvailability.NOT_INSTALLED, -1, "未安装"), null)?.primaryAction,
        )
        assertEquals(
            StartBlockerAction.OPEN_SHIZUKU,
            StartPreflightGuard.evaluate(base, ShizukuStatus(ShizukuAvailability.NOT_RUNNING, -1, "未运行"), null)?.primaryAction,
        )
        assertEquals(
            StartBlockerAction.REQUEST_SHIZUKU,
            StartPreflightGuard.evaluate(base, ShizukuStatus(ShizukuAvailability.NEEDS_PERMISSION, 2000, "未授权"), null)?.primaryAction,
        )
        assertNull(
            StartPreflightGuard.evaluate(base, ShizukuStatus(ShizukuAvailability.READY, 2000, "已就绪"), null),
        )

        // 4. Root 模式未授权 -> 拦截并引导切 Shizuku；已授权 -> 放行
        val rootSettings = base.copy(bridgeBackendMode = BridgeBackendMode.ROOT_KSU)
        assertEquals(
            StartBlockerAction.SWITCH_TO_SHIZUKU,
            StartPreflightGuard.evaluate(rootSettings, null, rootAvailable = false)?.primaryAction,
        )
        assertNull(
            StartPreflightGuard.evaluate(rootSettings, null, rootAvailable = true),
        )

        // 5. 实时翻译（方舟引擎）已填豆包 03 密钥但缺方舟 Key -> 拦截并引导去设置；补齐方舟 Key 后放行
        val arkMissing = base.copy(
            sceneMode = SceneMode.TRANSLATE,
            voiceMode = VoiceMode.AI_CHANGE,
            translationEngine = TranslationEngineType.ARK_SEED_TRANSLATION,
            doubaoAsr = DoubaoEndpointConfig(apiKey = "doubao-key"),
            arkTranslation = ArkTranslationConfig(apiKey = ""),
        )
        val arkBlocker = StartPreflightGuard.evaluate(
            settings = arkMissing,
            shizukuStatus = ShizukuStatus(ShizukuAvailability.READY, 2000, "ok"),
            rootAvailable = true,
        )
        assertEquals(StartBlockerAction.GO_SETTINGS, arkBlocker?.primaryAction)
        assertTrue(arkBlocker?.title?.contains("方舟") == true)
        assertNull(
            StartPreflightGuard.evaluate(
                settings = arkMissing.copy(arkTranslation = ArkTranslationConfig(apiKey = "ark-key")),
                shizukuStatus = ShizukuStatus(ShizukuAvailability.READY, 2000, "ok"),
                rootAvailable = true,
            ),
        )
    }

    @Test
    fun computeRemainingTailSlicesExactSuffixWithoutRepeatingPrecedingChars() {
        // 标点变化时精确切片，不重复前句尾字（修复原 deltaLen+2 复读 Bug）
        assertEquals(
            "走吧",
            DoubaoStreamingClients.computeRemainingTail("你好世界，走吧", "你好世界。"),
        )
        // 英文空格变化时精确切片
        assertEquals(
            "doing",
            DoubaoStreamingClients.computeRemainingTail("Hello. How are you doing", "Hello.How are you?"),
        )
        // 仅标点或空格不同但有效字已发完，不重发
        assertEquals(
            "",
            DoubaoStreamingClients.computeRemainingTail("Hello, world!", "Hello world."),
        )
    }

    @Test
    fun strongPunctOnlyEmitterPreservesCommasAndDecimalsWhileSplittingSentences() {
        val emitter = IncrementalClauseEmitter(strongPunctOnly = true)
        // 逗号与无标点长句均不硬切，保护翻译外语完整语序
        assertNull(emitter.onPreview("兄弟们等我一下，我先去补个血再过来打团"))
        assertNull(emitter.onPreview("兄弟们等我一下，我先去补个血再过来打团战别着急"))
        // 小数点（如 3.5）绝不误判为英语句号
        assertNull(emitter.onPreview("兄弟们等我一下，版本是3.50更新了"))
        // 遇到句末强标点且已有 >= 2 确认后续字符时立即安全切出前句
        assertEquals(
            "兄弟们等我一下，版本是3.50更新了。",
            emitter.onPreview("兄弟们等我一下，版本是3.50更新了。我们"),
        )
        // 收尾只吐剩余第二句，零重复
        assertEquals(
            "我们快去中路集合！",
            emitter.flushTail("兄弟们等我一下，版本是3.50更新了。我们快去中路集合！"),
        )
        assertNull(emitter.flushTail("兄弟们等我一下，版本是3.50更新了。我们快去中路集合！"))
    }

    @Test
    fun localMonitorIdleKeepaliveGuardsAgainstPausedOrFlushedTrack() {
        val playingState = android.media.AudioTrack.PLAYSTATE_PLAYING
        val pausedState = android.media.AudioTrack.PLAYSTATE_PAUSED
        val stoppedState = android.media.AudioTrack.PLAYSTATE_STOPPED

        // 仅当正在播放、未被外部 flush 且 AudioTrack 处于 PLAYSTATE_PLAYING 时才允许喂静音保活
        assertTrue(
            com.phantomvoice.app.engine.LocalMonitorPlayer.shouldEmitIdleKeepalive(
                playing = true,
                isPlayingFlag = true,
                flushGen = 3,
                seenFlushGen = 3,
                playState = playingState,
            ),
        )
        // 外部调用 flush() 递增代次后必须立刻停止喂静音，避免向已暂停轨写入
        assertFalse(
            com.phantomvoice.app.engine.LocalMonitorPlayer.shouldEmitIdleKeepalive(
                playing = true,
                isPlayingFlag = true,
                flushGen = 4,
                seenFlushGen = 3,
                playState = playingState,
            ),
        )
        // isPlaying 标志已被 flush 清零时必须拒绝
        assertFalse(
            com.phantomvoice.app.engine.LocalMonitorPlayer.shouldEmitIdleKeepalive(
                playing = true,
                isPlayingFlag = false,
                flushGen = 3,
                seenFlushGen = 3,
                playState = playingState,
            ),
        )
        // 音轨处于 PAUSED / STOPPED 状态时绝不允许保活写入
        assertFalse(
            com.phantomvoice.app.engine.LocalMonitorPlayer.shouldEmitIdleKeepalive(
                playing = true,
                isPlayingFlag = true,
                flushGen = 3,
                seenFlushGen = 3,
                playState = pausedState,
            ),
        )
        assertFalse(
            com.phantomvoice.app.engine.LocalMonitorPlayer.shouldEmitIdleKeepalive(
                playing = true,
                isPlayingFlag = true,
                flushGen = 3,
                seenFlushGen = 3,
                playState = stoppedState,
            ),
        )
    }

    @Test
    fun doubaoAsrConfigPayloadIncludesOfficialLanguageTagForAll12NonZhEnLanguages() {
        val expectedMap = mapOf(
            "ja" to "ja-JP",
            "ko" to "ko-KR",
            "ru" to "ru-RU",
            "es" to "es-MX",
            "pt" to "pt-BR",
            "fr" to "fr-FR",
            "de" to "de-DE",
            "th" to "th-TH",
            "vi" to "vi-VN",
            "id" to "id-ID",
            "ar" to "ar-SA",
            "it" to "it-IT",
        )
        for ((code, expectedTag) in expectedMap) {
            val payload = DoubaoStreamingClients.buildAsrConfigPayload(sourceLang = code, endpointSilenceMs = 500)
            assertEquals("语种 $code 必须写入官方 audio.language=$expectedTag", expectedTag, payload.getJSONObject("audio").optString("language"))
            assertTrue("多语种 $code 必须启用 enable_nonstream", payload.getJSONObject("request").getBoolean("enable_nonstream"))
        }
        // zh / en / auto 保持低延迟流式默认策略，不传多余 audio.language
        for (defaultLang in listOf("zh", "en", "auto")) {
            val payload = DoubaoStreamingClients.buildAsrConfigPayload(sourceLang = defaultLang, endpointSilenceMs = 500)
            assertFalse("$defaultLang 不应传入 audio.language", payload.getJSONObject("audio").has("language"))
            assertFalse("$defaultLang 保持 async 流式", payload.getJSONObject("request").getBoolean("enable_nonstream"))
        }
    }

    @Test
    fun subtitleDisplayPrioritizesFreshErrorOverStalePreviousTranslation() {
        val errWithStaleTr = com.phantomvoice.app.overlay.SubtitleOverlayController.resolveSubtitleDisplay(
            src = "New speech",
            tr = "旧回合的残留译文",
            err = "对方字幕翻译失败：网络断开",
            locked = true,
        )
        assertTrue("存在新错误时必须优先显示错误而非旧译文", errWithStaleTr.isError)
        assertEquals("对方字幕翻译失败：网络断开", errWithStaleTr.primaryText)

        val normalTr = com.phantomvoice.app.overlay.SubtitleOverlayController.resolveSubtitleDisplay(
            src = "Hello",
            tr = "你好",
            err = "",
            locked = true,
        )
        assertFalse(normalTr.isError)
        assertEquals("你好", normalTr.primaryText)
    }

    @Test
    fun floatingOrbMorphReversalPreservesVisualContinuityWithoutJump() {
        for (t in listOf(0.25f, 0.5f, 0.75f)) {
            // 展开中途反向为收起：视觉进度必须无缝衔接（误差 < 1e-4），不再从 0.875 骤降到 0.205
            val openVisual = com.phantomvoice.app.overlay.FloatingOverlayController.easeMorph(t, opening = true)
            val remappedCloseT = com.phantomvoice.app.overlay.FloatingOverlayController.remapMorphForDirectionChange(
                t = t,
                wasOpening = true,
                nowOpening = false,
            )
            val closeVisual = com.phantomvoice.app.overlay.FloatingOverlayController.easeMorph(remappedCloseT, opening = false)
            assertEquals("展开->收起在 t=$t 必须视觉连续", openVisual, closeVisual, 0.001f)

            // 收起中途反向为展开：视觉进度同样无缝衔接
            val curCloseVisual = com.phantomvoice.app.overlay.FloatingOverlayController.easeMorph(t, opening = false)
            val remappedOpenT = com.phantomvoice.app.overlay.FloatingOverlayController.remapMorphForDirectionChange(
                t = t,
                wasOpening = false,
                nowOpening = true,
            )
            val reopenedVisual = com.phantomvoice.app.overlay.FloatingOverlayController.easeMorph(remappedOpenT, opening = true)
            assertEquals("收起->展开在 t=$t 必须视觉连续", curCloseVisual, reopenedVisual, 0.001f)
        }
    }

    @Test
    fun settingsDiagnosticsLabelsShowHumanReadableStatusInsteadOfCrypticDash() {
        // 引擎待命时不显示生硬横杠
        assertEquals(
            "引擎未启动 · 待命",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.STOPPED,
                silenced = false,
                targetRecording = false,
                targetRecDevice = "-",
            ),
        )
        assertEquals("待命", com.phantomvoice.app.ui.formatVirtualTrackDiagLabel(false, "-"))
        assertEquals("待命", com.phantomvoice.app.ui.formatTargetTakeoverDiagLabel(false, false, "-", 3))

        // 运行中且无白名单应用开麦时，明确提示等待开麦与已选数量
        assertEquals(
            "链路正常 · 等待目标应用开麦",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
                silenced = false,
                targetRecording = false,
                targetRecDevice = "-",
            ),
        )
        assertEquals(
            "等待白名单应用开麦（已选 4 个）",
            com.phantomvoice.app.ui.formatTargetTakeoverDiagLabel(true, false, "-", 4),
        )
        assertEquals(
            "未勾选白名单应用",
            com.phantomvoice.app.ui.formatTargetTakeoverDiagLabel(true, false, "-", 0),
        )

        // 目标应用开麦且路由命中 r_submix 时，直接明确显示已接管
        assertEquals(
            "已接管目标录音（虚拟麦克风）",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
                silenced = false,
                targetRecording = true,
                targetRecDevice = "r_submix 环回",
            ),
        )
        assertEquals(
            "已接管（虚拟麦克风）",
            com.phantomvoice.app.ui.formatTargetTakeoverDiagLabel(true, true, "r_submix 环回", 4),
        )
        assertEquals(
            "虚拟麦克风已就绪（r_submix）",
            com.phantomvoice.app.ui.formatVirtualTrackDiagLabel(true, "r_submix 环回"),
        )

        // 静音告警优先展示
        assertEquals(
            "静音告警 · 点击展开排查",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
                silenced = true,
                targetRecording = true,
                targetRecDevice = "r_submix 环回",
            ),
        )
    }

    @Test
    fun arkConnectivityTestMatchesSampleLanguageToSourceLanguage() {
        val zhEn = com.phantomvoice.app.ui.PhantomViewModel.resolveArkConnectivityTestRequest("zh", "en")
        assertEquals("zh", zhEn.sourceLang)
        assertEquals("en", zhEn.targetLang)
        assertTrue(zhEn.text.contains("敌人"))

        val enZh = com.phantomvoice.app.ui.PhantomViewModel.resolveArkConnectivityTestRequest("en", "zh")
        assertEquals("en", enZh.sourceLang)
        assertEquals("zh", enZh.targetLang)
        assertTrue(enZh.text.contains("enemies"))

        // 源语种为日语、目标为中文时，不再把中文句子伪装成 sourceLang="ja"，而是测试 zh -> ja
        val jaZh = com.phantomvoice.app.ui.PhantomViewModel.resolveArkConnectivityTestRequest("ja", "zh")
        assertEquals("zh", jaZh.sourceLang)
        assertEquals("ja", jaZh.targetLang)
        assertTrue(jaZh.text.contains("敌人"))

        // 源语种为韩语、目标为英语时，测试 zh -> en
        val koEn = com.phantomvoice.app.ui.PhantomViewModel.resolveArkConnectivityTestRequest("ko", "en")
        assertEquals("zh", koEn.sourceLang)
        assertEquals("en", koEn.targetLang)

        // 源语种为 auto、目标为中文时，自动回落为 zh -> en 避免同语种互译
        val autoZh = com.phantomvoice.app.ui.PhantomViewModel.resolveArkConnectivityTestRequest("auto", "zh")
        assertEquals("zh", autoZh.sourceLang)
        assertEquals("en", autoZh.targetLang)
    }

    @Test
    fun headsetGuardEnforcesMonitorAndDubbingRulesCleanly() {
        val speakerSettings = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            localMonitorEnabled = true,
            remoteVoiceDubbingEnabled = true,
        )
        val sanitizedNoHeadset = HeadsetAudioGuard.sanitizeSettings(speakerSettings, headsetConnected = false)
        assertFalse("无耳机时禁止实时耳返", sanitizedNoHeadset.localMonitorEnabled)
        assertFalse("无耳机时自动关闭翻译对方声音并恢复原声", sanitizedNoHeadset.remoteVoiceDubbingEnabled)

        // 戴耳机时耳返与翻译对方声音均完整保留
        val sanitizedWithHeadset = HeadsetAudioGuard.sanitizeSettings(speakerSettings, headsetConnected = true)
        assertTrue(sanitizedWithHeadset.localMonitorEnabled)
        assertTrue(sanitizedWithHeadset.remoteVoiceDubbingEnabled)

        // 悬浮字幕独立开关可关闭，不影响听对方与语音播报
        val hiddenOverlaySettings = speakerSettings.copy(remoteSubtitleOverlayEnabled = false)
        val sanitizedHidden = HeadsetAudioGuard.sanitizeSettings(hiddenOverlaySettings, headsetConnected = true)
        assertFalse(sanitizedHidden.remoteSubtitleOverlayEnabled)
        assertTrue(sanitizedHidden.remoteListenEnabled)
        assertTrue(sanitizedHidden.remoteVoiceDubbingEnabled)
    }

    @Test
    fun audit4_D02_diagnosticsSummaryDistinguishesNonRunningStates() {
        assertEquals(
            "音频桥初始化中…",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.STARTING,
                silenced = false,
                targetRecording = false,
                targetRecDevice = "-",
            ),
        )
        assertEquals(
            "蜂窝通话优先 · 已自动退让",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.YIELDED_FOR_CELLULAR_CALL,
                silenced = false,
                targetRecording = false,
                targetRecDevice = "-",
            ),
        )
        assertEquals(
            "引擎启动异常 · 点击展开排查",
            com.phantomvoice.app.ui.formatDiagnosticsSummary(
                runState = com.phantomvoice.app.service.EngineRunState.ERROR,
                silenced = false,
                targetRecording = false,
                targetRecDevice = "-",
            ),
        )
    }

    @Test
    fun orbSubtitleToggleStopsDownlinkNormallyAndKeepsDubbingAlive() {
        // 普通纯字幕模式：关闭状态短按「字幕」-> 同时开启听对方与悬浮字幕
        val off = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = false,
            remoteSubtitleOverlayEnabled = true,
        )
        assertEquals(Triple(true, true, true), com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(off))

        // 普通纯字幕模式：已开启字幕时短按「字幕」-> 同步停掉下行监听（避免后台空跑云端识别耗额度）
        val normalOn = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSubtitleOverlayEnabled = true,
            subtitleOverlayTouchLocked = false,
        )
        assertEquals(Triple(false, true, true), com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(normalOn))

        // 开启「翻译对方声音」模式：短按「字幕」只切换悬浮字幕显隐，绝不误关语音翻译
        val dubbingOn = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = true,
            subtitleOverlayTouchLocked = false,
        )
        assertEquals(Triple(true, false, true), com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(dubbingOn))
        val dubbingHidden = dubbingOn.copy(remoteSubtitleOverlayEnabled = false, subtitleOverlayTouchLocked = true)
        assertEquals(Triple(true, true, true), com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(dubbingHidden))
    }

    @Test
    fun downlinkAudioTracksDefaultToggleAndSanitize() {
        val defaults = PhantomSettings()
        // 默认开启通话 + 媒体 + 未分类，主动过滤游戏音效
        assertEquals(
            setOf(
                com.phantomvoice.app.data.DownlinkAudioTrack.VOICE_COMMUNICATION,
                com.phantomvoice.app.data.DownlinkAudioTrack.MEDIA,
                com.phantomvoice.app.data.DownlinkAudioTrack.UNKNOWN,
            ),
            defaults.effectiveRemoteCaptureTracks(),
        )
        // Android AOSP AudioAttributes.USAGE_* 常量核对
        assertEquals(2, com.phantomvoice.app.data.DownlinkAudioTrack.VOICE_COMMUNICATION.audioUsage)
        assertEquals(1, com.phantomvoice.app.data.DownlinkAudioTrack.MEDIA.audioUsage)
        assertEquals(14, com.phantomvoice.app.data.DownlinkAudioTrack.GAME.audioUsage)
        assertEquals(0, com.phantomvoice.app.data.DownlinkAudioTrack.UNKNOWN.audioUsage)

        // 支持开启游戏音轨（兼容特殊游戏）与取消勾选其他轨，但至少保留 1 轨
        val withGame = defaults.toggleRemoteCaptureTrack(com.phantomvoice.app.data.DownlinkAudioTrack.GAME)
        assertEquals(4, withGame.effectiveRemoteCaptureTracks().size)

        val onlyVoice = defaults
            .toggleRemoteCaptureTrack(com.phantomvoice.app.data.DownlinkAudioTrack.MEDIA)
            .toggleRemoteCaptureTrack(com.phantomvoice.app.data.DownlinkAudioTrack.UNKNOWN)
        assertEquals(
            setOf(com.phantomvoice.app.data.DownlinkAudioTrack.VOICE_COMMUNICATION),
            onlyVoice.effectiveRemoteCaptureTracks(),
        )
        // 尝试取消最后 1 轨时必须保持不变
        val stillOnlyVoice = onlyVoice.toggleRemoteCaptureTrack(com.phantomvoice.app.data.DownlinkAudioTrack.VOICE_COMMUNICATION)
        assertEquals(
            setOf(com.phantomvoice.app.data.DownlinkAudioTrack.VOICE_COMMUNICATION),
            stillOnlyVoice.effectiveRemoteCaptureTracks(),
        )

        // 空集合安全回退默认值，sanitizeUsages 过滤非法常量
        val emptyCorrupted = PhantomSettings(remoteCaptureTracks = emptySet())
        assertEquals(
            com.phantomvoice.app.data.DownlinkAudioTrack.DEFAULT_SET,
            emptyCorrupted.effectiveRemoteCaptureTracks(),
        )
        assertEquals(
            listOf(2, 14),
            com.phantomvoice.app.data.DownlinkAudioTrack.sanitizeUsages(listOf(2, 999, 14, 2, -1)),
        )
        assertEquals(
            com.phantomvoice.app.data.DownlinkAudioTrack.DEFAULT_USAGES,
            com.phantomvoice.app.data.DownlinkAudioTrack.sanitizeUsages(listOf(99, -5)),
        )
    }

    @Test
    fun waitForProcessExitSafeHandlesShizukuIllegalArgumentExceptionWithoutPrematureKill() {
        val polls = java.util.concurrent.atomic.AtomicInteger(0)
        val fakeShizukuProc = object : java.lang.Process() {
            override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int = 0
            override fun destroy() = Unit
            override fun exitValue(): Int {
                if (polls.incrementAndGet() < 4) {
                    throw IllegalArgumentException("process hasn't exited")
                }
                return 0
            }
        }
        val exited = com.phantomvoice.app.bridge.AudioBridgeHost.waitForProcessExitSafe(fakeShizukuProc, 1_000L)
        assertTrue("应持续等待 Shizuku 进程正常退出，而不是首次抛 IllegalArgumentException 即返回 false 强杀", exited)
        assertTrue(polls.get() >= 4)
    }

    @Test
    fun voicePresetFilterRespectsCategoryDuringSearchAndDeduplicatesIds() {
        val dupCustom = com.phantomvoice.app.data.CustomVoicePreset(
            id = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
            name = "我的复刻团子",
        )
        // 分类搜索严格限定在所选分类内：在男声分类下搜“团子”不得返回女声“团子”
        val maleSearch = DoubaoVoicePresets.filter(
            category = com.phantomvoice.app.data.VoiceCategory.ZH_MALE,
            query = "团子",
            customVoices = listOf(dupCustom),
        )
        assertTrue("男声分类搜索不应漏出女声或自定义音色", maleSearch.none { it.id == DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID })

        // 全部列表需按 id 去重，防止自定义与内置同 ID 导致 Compose LazyColumn 重复 key 崩溃
        val allList = DoubaoVoicePresets.filter(
            category = com.phantomvoice.app.data.VoiceCategory.ALL,
            query = "",
            customVoices = listOf(dupCustom),
        )
        assertEquals(allList.size, allList.map { it.id }.toSet().size)
    }

    @Test
    fun unifiedLanguagePairHelpersPreserveEditedSideAndAutoSupport() {
        // 单独修改源语种时优先保留源语种并自动翻转目标语种（修复 MCP 静默回滚 Bug）
        assertEquals(
            "en" to "zh",
            com.phantomvoice.app.translation.TranslationLanguages.applySourceChange(
                newSourceCode = "en",
                currentTargetCode = "en",
                engineType = com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION,
            ),
        )
        assertEquals(
            "en" to "zh",
            com.phantomvoice.app.translation.TranslationLanguages.applySourceChange(
                newSourceCode = "en",
                currentTargetCode = "en",
                engineType = com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2,
            ),
        )
        // 单独修改目标语种时优先保留目标语种并自动翻转源语种
        assertEquals(
            "en" to "zh",
            com.phantomvoice.app.translation.TranslationLanguages.applyTargetChange(
                currentSourceCode = "zh",
                newTargetCode = "zh",
                engineType = com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION,
            ),
        )
        // 同传 2.0 仅在目标为 zh/en 时支持 auto，其他目标语不支持 auto
        assertTrue(com.phantomvoice.app.translation.TranslationLanguages.supportsAutoSource(com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2, "zh"))
        assertTrue(com.phantomvoice.app.translation.TranslationLanguages.supportsAutoSource(com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2, "en"))
        assertFalse(com.phantomvoice.app.translation.TranslationLanguages.supportsAutoSource(com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2, "ja"))
        assertTrue(com.phantomvoice.app.translation.TranslationLanguages.supportsAutoSource(com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION, "ja"))
    }

    @Test
    fun remoteVoiceDubbingGuardMutePolicyAndOrbSubtitleIsolation() {
        val base = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = true,
        )
        // 戴耳机时允许开启并触发硬件级彻底静音原声（Mix 2 LOOP_BACK）
        assertTrue(HeadsetAudioGuard.canEnableRemoteVoiceDubbing(headsetConnected = true))
        assertTrue(HeadsetAudioGuard.shouldMuteOriginalRemote(base, headsetConnected = true))

        // 拔掉耳机后严格禁止播报、立即停止静音原声，且 sanitizeSettings 自动关闭翻译对方声音
        assertFalse(HeadsetAudioGuard.canEnableRemoteVoiceDubbing(headsetConnected = false))
        assertFalse(HeadsetAudioGuard.shouldMuteOriginalRemote(base, headsetConnected = false))
        val sanitizedUnplugged = HeadsetAudioGuard.sanitizeSettings(base, headsetConnected = false)
        assertFalse(sanitizedUnplugged.remoteVoiceDubbingEnabled)

        // 切离实时翻译或关闭听对方时，绝对不再静音原声
        assertFalse(HeadsetAudioGuard.shouldMuteOriginalRemote(base.copy(sceneMode = SceneMode.REALTIME_CHAT), headsetConnected = true))
        assertFalse(HeadsetAudioGuard.shouldMuteOriginalRemote(base.copy(remoteListenEnabled = false), headsetConnected = true))

        // 开启「翻译对方声音」后，悬浮球短按「字幕」仅隐藏悬浮字幕，绝不误关听对方语音翻译
        assertEquals(
            Triple(true, false, true),
            com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(base),
        )
        assertEquals(
            Triple(true, true, true),
            com.phantomvoice.app.service.VoiceChangerService.resolveOrbSubtitleToggle(base.copy(remoteSubtitleOverlayEnabled = false)),
        )
    }

    @Test
    fun startPreflightBlocksMissingKeysForDownlinkListenEvenInPassthroughOrMute() {
        val readyShizuku = ShizukuStatus(ShizukuAvailability.READY, 2000, "已就绪")
        val base = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            voiceMode = VoiceMode.PASSTHROUGH,
            remoteListenEnabled = true,
            translationEngine = TranslationEngineType.ARK_SEED_TRANSLATION,
            targetPackages = setOf("com.tencent.mm"),
            bridgeBackendMode = BridgeBackendMode.SHIZUKU,
            doubaoAsr = DoubaoEndpointConfig(apiKey = ""),
            doubaoTts = DoubaoEndpointConfig(apiKey = ""),
            arkTranslation = ArkTranslationConfig(apiKey = ""),
        )
        // 即使上行处于原声透传或闭麦，只要开启了听对方，缺少豆包或方舟密钥仍必须拦截
        val missingDoubao = StartPreflightGuard.evaluate(base, readyShizuku, true)
        assertEquals(StartBlockerAction.GO_SETTINGS, missingDoubao?.primaryAction)

        val missingArkInMute = StartPreflightGuard.evaluate(
            base.copy(
                voiceMode = VoiceMode.MUTE,
                doubaoAsr = DoubaoEndpointConfig(apiKey = "doubao-ok"),
            ),
            readyShizuku,
            true,
        )
        assertEquals(StartBlockerAction.GO_SETTINGS, missingArkInMute?.primaryAction)
        assertTrue(missingArkInMute?.title?.contains("方舟") == true)

        // 补齐密钥后放行
        assertNull(
            StartPreflightGuard.evaluate(
                base.copy(
                    voiceMode = VoiceMode.MUTE,
                    doubaoAsr = DoubaoEndpointConfig(apiKey = "doubao-ok"),
                    arkTranslation = ArkTranslationConfig(apiKey = "ark-ok"),
                ),
                readyShizuku,
                true,
            ),
        )

        // 同传 2.0 闭麦听对方缺密钥同样拦截，补齐后放行
        val ast2Missing = base.copy(
            voiceMode = VoiceMode.MUTE,
            translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
            liveInterpret2 = com.phantomvoice.app.data.LiveInterpret2Config(apiKey = ""),
        )
        assertEquals(
            StartBlockerAction.GO_SETTINGS,
            StartPreflightGuard.evaluate(ast2Missing, readyShizuku, true)?.primaryAction,
        )
        assertNull(
            StartPreflightGuard.evaluate(
                ast2Missing.copy(liveInterpret2 = com.phantomvoice.app.data.LiveInterpret2Config(apiKey = "ast2-ok")),
                readyShizuku,
                true,
            ),
        )

        // 未开启听对方且上行原声透传时无需云端密钥，直接放行
        assertNull(
            StartPreflightGuard.evaluate(
                base.copy(remoteListenEnabled = false),
                readyShizuku,
                true,
            ),
        )
    }

    @Test
    fun mcpToolSchemasExposeRemoteVoiceDubbingAndSubtitleOverlay() {
        val router = com.phantomvoice.app.mcp.McpProtocolRouter(
            serverVersion = "2.3.2",
            bearerTokenProvider = { "test-tok" },
            executor = object : com.phantomvoice.app.mcp.McpToolExecutor {
                override suspend fun execute(name: String, arguments: org.json.JSONObject) =
                    com.phantomvoice.app.mcp.McpToolCallResult(text = "ok")
            },
        )
        val resp = kotlinx.coroutines.runBlocking {
            router.handle(
                com.phantomvoice.app.mcp.McpHttpRequest(
                    method = "POST",
                    path = "/mcp",
                    headers = mapOf("Authorization" to "Bearer test-tok"),
                    body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""",
                ),
            )
        }
        assertEquals(200, resp.statusCode)
        val tools = org.json.JSONObject(resp.body).getJSONObject("result").getJSONArray("tools")
        val targetTools = setOf("start_voice_changer", "update_voice_settings")
        var checked = 0
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            if (tool.getString("name") in targetTools) {
                val props = tool.getJSONObject("inputSchema").getJSONObject("properties")
                assertTrue(props.has("remote_voice_dubbing"))
                assertTrue(props.has("remote_subtitle_overlay"))
                checked++
            }
        }
        assertEquals(2, checked)
    }

    @Test
    fun btScoMicGainNormalizerBoostsQuietSpeechWithoutClippingLoudHeadsetOrBuiltInMic() {
        fun constantPcm16(amp: Short, samples: Int = 320): ByteArray {
            val out = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = if (i % 2 == 0) amp.toInt() else -amp.toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            return out
        }

        val norm = com.phantomvoice.app.bridge.BtScoMicGainNormalizer()

        // 1. 仅识别蓝牙通话麦（BT SCO=7 / LE Audio=26），不误触手机主麦（15）或有线麦（3）
        assertTrue(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(7))
        assertTrue(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(26))
        assertFalse(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(15))
        assertFalse(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(3))
        assertFalse(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(null))

        // 2. 蓝牙静音底噪（RMS=2）绝不误触发门限
        val silence = constantPcm16(2)
        norm.processInPlace(silence, active = true)
        assertTrue("蓝牙静音底噪增益后仍应远低于门限", PcmMath.computeRmsPcm16Le(silence) < 20)

        // 3. 低电平蓝牙通话麦（模拟实机 -48.6 dBFS / RMS=120）：首帧即刻跨过 320 门限，后续平稳抬升至清晰人声响度
        val firstQuietSpeech = constantPcm16(120)
        norm.processInPlace(firstQuietSpeech, active = true)
        val firstOutRms = PcmMath.computeRmsPcm16Le(firstQuietSpeech)
        assertTrue("首帧蓝牙小声语音应立即跨过 320 开麦门限，实际=$firstOutRms", firstOutRms >= 500)

        var steadyOutRms = firstOutRms
        repeat(15) {
            val f = constantPcm16(120)
            norm.processInPlace(f, active = true)
            steadyOutRms = PcmMath.computeRmsPcm16Le(f)
        }
        assertTrue("稳态蓝牙小声语音应收敛到 700+ RMS，实际=$steadyOutRms", steadyOutRms >= 700)

        // 4. 大音量蓝牙耳机（RMS=12000）立即触发峰值压限（含帧前半段插值起点收紧，零硬削波），且增益回落低倍
        val loudFrame = constantPcm16(12_000)
        norm.processInPlace(loudFrame, active = true)
        assertTrue("大音量蓝牙耳机瞬时压限后增益不得大于 2.2", norm.gain() <= 2.2f)
        val loudFirstSample = ((loudFrame[1].toInt() shl 8) or (loudFrame[0].toInt() and 0xFF)).toShort().toInt()
        assertTrue("帧首样本应同步收紧增益避免前半段削波，实际=$loudFirstSample", kotlin.math.abs(loudFirstSample) <= 26_500)
        repeat(15) {
            val f = constantPcm16(12_000)
            norm.processInPlace(f, active = true)
        }
        assertTrue("大音量蓝牙耳机持续说话应回落至 1.0x 直通，实际=${norm.gain()}", norm.gain() <= 1.05f)

        // 5. 切回手机内置麦（active=false）：首帧平滑淡出并复位增益，后续帧必须逐字节原样直通
        val fadeFrame = constantPcm16(1500)
        norm.processInPlace(fadeFrame, active = false)
        val builtIn = constantPcm16(1500)
        val builtInCopy = builtIn.copyOf()
        norm.processInPlace(builtIn, active = false)
        assertTrue(builtIn.contentEquals(builtInCopy))
        assertEquals(com.phantomvoice.app.bridge.BtScoMicGainNormalizer.DEFAULT_GAIN, norm.gain())
    }

    @Test
    fun btScoMicGainNormalizerSuppressesNoisyRoomFloorWithoutFalseVad() {
        fun constantPcm16(amp: Short, samples: Int = 320): ByteArray {
            val out = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = if (i % 2 == 0) amp.toInt() else -amp.toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            return out
        }

        val norm = com.phantomvoice.app.bridge.BtScoMicGainNormalizer()
        var lastRms = 0
        // 模拟室内风扇/空调 75 RMS 持续底噪（~2 秒）
        repeat(100) {
            val noise = constantPcm16(75)
            norm.processInPlace(noise, active = true)
            lastRms = PcmMath.computeRmsPcm16Le(noise)
        }
        assertTrue("高底噪环境下蓝牙增益应收敛至底噪安全上限，绝不泵吸击穿 320 VAD 门限，实际=$lastRms", lastRms < 220)
    }

    @Test
    fun headsetSanitizeRestoresSubtitleOverlayWhenPureDubbingDropsAndPreflightGuardsRecordSendPassthrough() {
        // 1. 纯听译文语音（字幕已关）拔耳机自动关播报时，同步恢复悬浮字幕防止后台黑屏空烧
        val pureDubbing = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = false,
        )
        val sanitized = HeadsetAudioGuard.sanitizeSettings(pureDubbing, headsetConnected = false)
        assertFalse(sanitized.remoteVoiceDubbingEnabled)
        assertTrue("拔耳机降级关闭播报时应自动恢复悬浮字幕", sanitized.remoteSubtitleOverlayEnabled)

        // 2. RECORD_SEND + PASSTHROUGH（无豆包密钥）不得绕过 StartPreflightGuard 预检
        val readyShizuku = ShizukuStatus(ShizukuAvailability.READY, 2000, "已就绪")
        val recordPassthroughNoKey = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.PASSTHROUGH,
            targetPackages = setOf("com.tencent.mm"),
            bridgeBackendMode = BridgeBackendMode.SHIZUKU,
            doubaoAsr = DoubaoEndpointConfig(apiKey = ""),
            doubaoTts = DoubaoEndpointConfig(apiKey = ""),
        )
        assertEquals(
            StartBlockerAction.GO_SETTINGS,
            StartPreflightGuard.evaluate(recordPassthroughNoKey, readyShizuku, true)?.primaryAction,
        )

        // 3. TTS 连接池重试策略：仅放行传输层/断链异常，严格拒绝鉴权/业务错码重试
        assertTrue(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(com.phantomvoice.app.doubao.DoubaoApiException("NETWORK", "eof")))
        assertTrue(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(com.phantomvoice.app.doubao.DoubaoApiException("SEND_BACKPRESSURE", "full")))
        assertTrue(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(java.io.EOFException("closed")))
        assertFalse(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(com.phantomvoice.app.doubao.DoubaoApiException("AUTH", "401")))
        assertFalse(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(com.phantomvoice.app.doubao.DoubaoApiException("RATE_LIMIT", "429")))
        assertFalse(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isRetryableTtsError(com.phantomvoice.app.doubao.DoubaoApiException("TTS3_4001", "bad speaker")))
    }

    @Test
    fun audit5_bridgeOutboundWriterPolicyRetryAndNonBlockingClear() {
        val rawFrames = java.util.concurrent.CopyOnWriteArrayList<com.phantomvoice.app.bridge.AudioBridgeProtocol.Frame>()
        val stallFirstWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        val stallEntered = java.util.concurrent.CountDownLatch(1)
        val pipeOut = object : java.io.OutputStream() {
            private val buf = java.io.ByteArrayOutputStream()
            override fun write(b: Int) {
                buf.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                buf.write(b, off, len)
            }
            override fun flush() {
                if (stallFirstWrite.compareAndSet(true, false)) {
                    stallEntered.countDown()
                    Thread.sleep(220L)
                }
                val bytes = buf.toByteArray()
                buf.reset()
                if (bytes.isNotEmpty()) {
                    val din = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
                    while (din.available() > 0) {
                        val f = com.phantomvoice.app.bridge.AudioBridgeProtocol.readFrame(din) ?: break
                        rawFrames.add(f)
                    }
                }
            }
        }
        val writer = com.phantomvoice.app.bridge.BridgeOutboundWriter(
            output = java.io.DataOutputStream(pipeOut),
            onWriteFailure = {},
        )
        try {
            // A02：相同轨道与静音策略两次重试（不同 policyRev）均必须真实落盘，不被静默吞掉
            assertTrue(writer.enqueueRemotePolicy(listOf(1, 2), true, policyRev = 1L))
            val deadline1 = System.currentTimeMillis() + 1_000L
            while (rawFrames.size < 1 && System.currentTimeMillis() < deadline1) Thread.sleep(10L)
            assertTrue(writer.enqueueRemotePolicy(listOf(1, 2), true, policyRev = 2L))
            val deadline2 = System.currentTimeMillis() + 1_000L
            while (rawFrames.size < 2 && System.currentTimeMillis() < deadline2) Thread.sleep(10L)

            assertEquals(2, rawFrames.size)
            val rev1 = org.json.JSONObject(rawFrames[0].payload.toString(Charsets.UTF_8)).getLong("policyRev")
            val rev2 = org.json.JSONObject(rawFrames[1].payload.toString(Charsets.UTF_8)).getLong("policyRev")
            assertEquals(1L, rev1)
            assertEquals(2L, rev2)

            // A06：底层写流阻塞 220ms 时调用 enqueueClear 绝不阻塞调用线程（< 60ms 返回），且丢弃旧代排队 PCM
            rawFrames.clear()
            stallFirstWrite.set(true)
            writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(1, 2, 3, 4))
            assertTrue(stallEntered.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS))
            writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(9, 9, 9, 9))
            val t0 = System.nanoTime()
            writer.enqueueClear()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("A06：清队不得在调用线程等待写锁，实际耗时=${elapsedMs}ms", elapsedMs < 60L)
            writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(7, 7, 7, 7))

            val deadline3 = System.currentTimeMillis() + 1_500L
            while (rawFrames.none { it.type == com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K && it.payload.contentEquals(byteArrayOf(7, 7, 7, 7)) } &&
                System.currentTimeMillis() < deadline3
            ) {
                Thread.sleep(15L)
            }
            val clearIdx = rawFrames.indexOfFirst { it.type == com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_CLEAR_QUEUE }
            val newPcmIdx = rawFrames.indexOfLast { it.type == com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K && it.payload.contentEquals(byteArrayOf(7, 7, 7, 7)) }
            assertTrue("A06：CLEAR 屏障必须先于新代首帧落盘", clearIdx >= 0 && newPcmIdx > clearIdx)
            assertTrue("A06：清队前排队的旧帧 (9,9,9,9) 必须被丢弃", rawFrames.none { it.payload.contentEquals(byteArrayOf(9, 9, 9, 9)) })
        } finally {
            writer.closeGracefully(100L)
        }
    }

    @Test
    fun audit5_downsamplerSplitCarryAndMcpProtocolVersionAndTtsFinalErrors() {
        // B07：任意拆块（4+8、1+2+3+6 等）降采样结果与整块逐字节一致
        val whole = ShortArray(24) { idx -> ((idx + 1) * 120).toShort() }
        val expected = com.phantomvoice.app.bridge.PcmDownsamplerTo16kMono().stereo48kToMono16kLe(whole)
        val splitDs = com.phantomvoice.app.bridge.PcmDownsamplerTo16kMono()
        val out = java.io.ByteArrayOutputStream()
        for (range in listOf(0 until 4, 4 until 12, 12 until 13, 13 until 15, 15 until 24)) {
            val part = whole.copyOfRange(range.first, range.last + 1)
            out.write(splitDs.stereo48kToMono16kLe(part))
        }
        assertTrue("B07：拆块降采样应与整块完全一致", expected.contentEquals(out.toByteArray()))
        splitDs.reset()
        assertEquals(0, splitDs.stereo48kToMono16kLe(ShortArray(4)).size)
        splitDs.reset()
        assertEquals(0, splitDs.stereo48kToMono16kLe(ShortArray(2)).size)

        // B02：final 事件区分正常 FLUSHED/CLOSED 与 FAILED/ERROR/TIMEOUT/ABORT
        assertNull(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.extractFinalErrorReason(org.json.JSONObject("""{"reason":"FLUSHED"}""")))
        assertNull(com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.extractFinalErrorReason(org.json.JSONObject("""{"reason":"CLOSED"}""")))
        assertEquals("FAILED", com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.extractFinalErrorReason(org.json.JSONObject("""{"reason":"FAILED"}""")))
        assertEquals("TIMEOUT", com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.extractFinalErrorReason(org.json.JSONObject("""{"status":"TIMEOUT"}""")))

        // B01：区分标点微调与新分句变化
        assertTrue(com.phantomvoice.app.engine.RemoteTranslationPipeline.isTrivialPunctuationVariant("Please go.", "Please go"))
        assertFalse(com.phantomvoice.app.engine.RemoteTranslationPipeline.isTrivialPunctuationVariant("Please go. No, please wait.", "Please go."))

        // C01：统一试听许可
        assertTrue(com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(com.phantomvoice.app.engine.StagedClipState.READY, true))
        assertTrue(com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(com.phantomvoice.app.engine.StagedClipState.DONE, true))
        assertFalse(com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(com.phantomvoice.app.engine.StagedClipState.SYNTHESIZING, true))
        assertFalse(com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(com.phantomvoice.app.engine.StagedClipState.INJECTING, true))
        assertFalse(com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(com.phantomvoice.app.engine.StagedClipState.READY, false))

        // C02：MCP 显式传递不支持或空 MCP-Protocol-Version 返回 400 且不执行工具/不回显
        val executed = java.util.concurrent.atomic.AtomicBoolean(false)
        val router = com.phantomvoice.app.mcp.McpProtocolRouter(
            serverVersion = "2.3.3",
            bearerTokenProvider = { "test-tok" },
            executor = object : com.phantomvoice.app.mcp.McpToolExecutor {
                override suspend fun execute(name: String, arguments: org.json.JSONObject): com.phantomvoice.app.mcp.McpToolCallResult {
                    executed.set(true)
                    return com.phantomvoice.app.mcp.McpToolCallResult(text = "ok")
                }
            },
        )
        val badResp = kotlinx.coroutines.runBlocking {
            router.handle(
                com.phantomvoice.app.mcp.McpHttpRequest(
                    method = "POST",
                    path = "/mcp",
                    headers = mapOf(
                        "Authorization" to "Bearer test-tok",
                        "mcp-protocol-version" to "unsupported-9999",
                    ),
                    body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""",
                ),
            )
        }
        assertEquals(400, badResp.statusCode)
        assertNull(badResp.headers["MCP-Protocol-Version"])
        assertFalse(executed.get())

        val okResp = kotlinx.coroutines.runBlocking {
            router.handle(
                com.phantomvoice.app.mcp.McpHttpRequest(
                    method = "POST",
                    path = "/mcp",
                    headers = mapOf(
                        "Authorization" to "Bearer test-tok",
                        "MCP-Protocol-Version" to "2025-11-25",
                    ),
                    body = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                ),
            )
        }
        assertEquals(200, okResp.statusCode)
        assertEquals("2025-11-25", okResp.headers["MCP-Protocol-Version"])
    }

    @Test
    fun audit6_h01_h02_m06_leasedPcmDrainBarrierAndPerTokenSynthesizeWaiters() = kotlinx.coroutines.runBlocking {
        // H01 + H02：租约 PCM 校验、排空屏障在写阻塞时不提前完成、清队取消屏障并拦截旧代迟到块
        val rawFrames = java.util.concurrent.CopyOnWriteArrayList<com.phantomvoice.app.bridge.AudioBridgeProtocol.Frame>()
        val holdFlush = java.util.concurrent.CountDownLatch(1)
        val stallActive = java.util.concurrent.atomic.AtomicBoolean(true)
        val enteredStall = java.util.concurrent.CountDownLatch(1)
        val pipeOut = object : java.io.OutputStream() {
            private val buf = java.io.ByteArrayOutputStream()
            override fun write(b: Int) { buf.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
            override fun flush() {
                if (stallActive.compareAndSet(true, false)) {
                    enteredStall.countDown()
                    holdFlush.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                val bytes = buf.toByteArray()
                buf.reset()
                if (bytes.isNotEmpty()) {
                    val din = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
                    while (din.available() > 0) {
                        val f = com.phantomvoice.app.bridge.AudioBridgeProtocol.readFrame(din) ?: break
                        rawFrames.add(f)
                    }
                }
            }
        }
        val writer = com.phantomvoice.app.bridge.BridgeOutboundWriter(
            output = java.io.DataOutputStream(pipeOut),
            onWriteFailure = {},
        )
        try {
            val leaseA = writer.enqueueClear()
            assertTrue(writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(11, 11), leaseA))
            assertTrue(enteredStall.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(11, 12), leaseA))
            val barrierA = writer.enqueueDrainBarrier(leaseA)
            kotlinx.coroutines.delay(60L)
            assertFalse("H01：写端受阻时排空屏障绝不能提前完成", barrierA.isCompleted)

            // 清队切换到租约 B：旧屏障立即返回 false，旧租约迟到块 (11,13) 必须被拒收！
            val leaseB = writer.enqueueClear()
            assertFalse("H01：清队后旧批次屏障必须返回 false", barrierA.await())
            assertFalse(
                "H02：过期租约 leaseA 的迟到 PCM 必须在队列锁内被拒收",
                writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(11, 13), leaseA),
            )
            assertTrue(writer.enqueuePcm(com.phantomvoice.app.bridge.AudioBridgeProtocol.TYPE_INJECT_PCM_24K, byteArrayOf(22, 22), leaseB))
            val barrierB = writer.enqueueDrainBarrier(leaseB)
            holdFlush.countDown()
            assertTrue("H01：新批次落盘后排空屏障必须返回 true", kotlinx.coroutines.withTimeout(2_000L) { barrierB.await() })
            assertTrue("H02：已入队但未写的旧帧 (11,12) 与迟到帧 (11,13) 不得流出", rawFrames.none { it.payload.contentEquals(byteArrayOf(11, 12)) || it.payload.contentEquals(byteArrayOf(11, 13)) })
            assertTrue("新批次帧 (22,22) 必须真实写出", rawFrames.any { it.payload.contentEquals(byteArrayOf(22, 22)) })
        } finally {
            holdFlush.countDown()
            writer.closeGracefully(100L)
        }

        // M06：PhantomRuntimeHub 独立分槽回执不互相覆盖且精确透传 reqSeq
        val waiterA = com.phantomvoice.app.service.PhantomRuntimeHub.registerSynthesizeWaiter("tok-A")
        val waiterB = com.phantomvoice.app.service.PhantomRuntimeHub.registerSynthesizeWaiter("tok-B")
        com.phantomvoice.app.service.PhantomRuntimeHub.reportSynthesizeTokenResult("tok-A", true, reqSeq = 42L)
        com.phantomvoice.app.service.PhantomRuntimeHub.reportSynthesizeTokenResult("tok-B", false)
        val ackA = waiterA.await()
        val ackB = waiterB.await()
        assertTrue(ackA.accepted)
        assertEquals(42L, ackA.reqSeq)
        assertFalse(ackB.accepted)
        assertEquals(0L, ackB.reqSeq)
    }

    @Test
    fun liveUpdateNotificationSpecCoversAllScenesActionsAndThrottling() {
        // 1. 实时对话：AI 变声 / 原声 / 静音
        val chatSnap = com.phantomvoice.app.service.RuntimeSnapshot(
            runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
            sceneMode = SceneMode.REALTIME_CHAT,
            mode = VoiceMode.AI_CHANGE,
        )
        val chatSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(chatSnap)
        assertEquals("变声中", chatSpec.shortChipText)
        assertEquals(3, chatSpec.actions.size)
        assertEquals(3, chatSpec.actions.map { it.requestCode }.toSet().size)
        assertEquals(listOf("静音", "原声", "停止"), chatSpec.actions.map { it.label })
        assertNull(chatSpec.progressPercent)

        val muteSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            chatSnap.copy(mode = VoiceMode.MUTE),
        )
        assertEquals("已静音", muteSpec.shortChipText)
        assertEquals("恢复", muteSpec.actions.first().label)

        // 2. 实时翻译：胶囊展示简短语种对
        val trSnap = chatSnap.copy(
            sceneMode = SceneMode.TRANSLATE,
            translationSourceLang = "zh",
            translationTargetLang = "en",
            translationEngine = com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2,
        )
        val trSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(trSnap)
        assertEquals("中→英", trSpec.shortChipText)
        assertTrue(trSpec.contentText.contains("同传 2.0"))
        // 实时对话/翻译中普通说话字幕或 ASR 抖动不得改变 dedupKey（避免通知限流）
        val trSpokenSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            trSnap.copy(
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    asrActive = true,
                    liveSubtitle = "你好世界",
                    lastTranslatedText = "Hello world",
                ),
            ),
        )
        assertEquals(trSpec.dedupKey, trSpokenSpec.dedupKey)

        // 3. 录音发送：合成不确定进度 + 灌入百分比步进节流
        val synthSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            chatSnap.copy(
                sceneMode = SceneMode.RECORD_SEND,
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.SYNTHESIZING,
                ),
            ),
        )
        assertEquals("合成中", synthSpec.shortChipText)
        assertEquals(
            com.phantomvoice.app.service.LiveUpdateNotificationHelper.PROGRESS_INDETERMINATE,
            synthSpec.progressPercent,
        )

        val injSpecA = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            chatSnap.copy(
                sceneMode = SceneMode.RECORD_SEND,
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.INJECTING,
                    stagedDurationMs = 10_000,
                    stagedRemainingMs = 5_100,
                ),
            ),
        )
        val injSpecB = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            chatSnap.copy(
                sceneMode = SceneMode.RECORD_SEND,
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.INJECTING,
                    stagedDurationMs = 10_000,
                    stagedRemainingMs = 5_000,
                ),
            ),
        )
        assertEquals("灌入 5s", injSpecA.shortChipText)
        assertEquals(50, injSpecA.progressPercent)
        assertEquals("细微 100ms 抖动应命中同一 dedupKey 防高频刷新", injSpecA.dedupKey, injSpecB.dedupKey)

        // 4. 来电退让
        val yieldSpec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            chatSnap.copy(runState = com.phantomvoice.app.service.EngineRunState.YIELDED_FOR_CELLULAR_CALL),
        )
        assertEquals("通话暂停", yieldSpec.shortChipText)
        assertEquals(1, yieldSpec.actions.size)
        assertTrue(yieldSpec.shortChipText.length <= 7)
    }

    @Test
    fun recordSendVoiceTranslationTranslatesIntoSelectedTtsAndKeepsBilingualState() = kotlinx.coroutines.runBlocking {
        val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
                recordTranslateEnabled = true,
                recordTargetLang = "ja",
                // 与实时翻译语种刻意不同，验证两者完全独立
                translationSourceLang = "zh",
                translationTargetLang = "fr",
            ),
        )
        val modeFlow = kotlinx.coroutines.flow.MutableStateFlow(VoiceMode.AI_CHANGE)
        val capturedTranslateReqs = mutableListOf<com.phantomvoice.app.translation.TranslationRequest>()
        val capturedTtsTexts = mutableListOf<String>()
        val fakeTranslator = object : com.phantomvoice.app.translation.TextTranslationEngine {
            override val engineType = com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION
            override suspend fun translate(
                request: com.phantomvoice.app.translation.TranslationRequest,
            ): com.phantomvoice.app.translation.TranslationResult {
                capturedTranslateReqs.add(request)
                return com.phantomvoice.app.translation.TranslationResult(
                    translatedText = "こんにちは、元気ですか？",
                    latencyMs = 42L,
                    engineName = "fake-ark",
                )
            }
        }
        val pipeline = com.phantomvoice.app.engine.VoiceChangerPipeline(
            scope = this,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            translationEngine = fakeTranslator,
            ttsStreamOverride = { _, _, text, onAudio ->
                capturedTtsTexts.add(text)
                onAudio(ByteArray(4800)) // 100ms @ 24kHz PCM16
            },
        )
        try {
            val accepted = pipeline.synthesizeTextClip("你好，最近怎么样？", requestToken = "rec-tr-1")
            assertTrue(accepted)
            kotlinx.coroutines.withTimeout(2_000L) {
                while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.READY) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            val ready = pipeline.metrics.value
            assertEquals("应按独立 recordTargetLang=ja 发起翻译", "ja", capturedTranslateReqs.single().targetLang)
            assertEquals("TTS 应合成译文而非原文", "こんにちは、元気ですか？", capturedTtsTexts.single())
            assertEquals("你好，最近怎么样？", ready.stagedText)
            assertEquals("こんにちは、元気ですか？", ready.stagedTranslatedText)

            // 再备保留双语；清空归零
            assertTrue(pipeline.rearmStagedClip())
            assertEquals("こんにちは、元気ですか？", pipeline.metrics.value.stagedTranslatedText)
            pipeline.clearStagedClip()
            assertEquals("", pipeline.metrics.value.stagedTranslatedText)

            // 关闭录音翻译后直接合成原文，不再调用翻译引擎
            settingsFlow.value = settingsFlow.value.copy(recordTranslateEnabled = false)
            assertTrue(pipeline.synthesizeTextClip("纯中文变声", requestToken = "rec-tr-2"))
            kotlinx.coroutines.withTimeout(2_000L) {
                while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.READY) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            assertEquals("关闭录音翻译后不应再调用翻译引擎", 1, capturedTranslateReqs.size)
            assertEquals("纯中文变声", capturedTtsTexts.last())
            assertEquals("", pipeline.metrics.value.stagedTranslatedText)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun naturalCompletionDoesNotResurrectClipOnConcurrentStopInject() = kotlinx.coroutines.runBlocking {
        val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
            ),
        )
        val modeFlow = kotlinx.coroutines.flow.MutableStateFlow(VoiceMode.AI_CHANGE)
        val pipeline = com.phantomvoice.app.engine.VoiceChangerPipeline(
            scope = this,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, onAudio ->
                onAudio(ByteArray(4800)) // 100ms
            },
        )
        try {
            assertTrue(pipeline.synthesizeTextClip("自然灌完防复活测试", requestToken = "done-guard-1"))
            kotlinx.coroutines.withTimeout(2_000L) {
                while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.READY) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            // 目标应用开录并自然灌完进入 DONE
            pipeline.onTargetRecordingChanged(recording = true, targetUid = 10201)
            kotlinx.coroutines.withTimeout(3_000L) {
                while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.DONE) {
                    kotlinx.coroutines.delay(20L)
                }
            }
            assertTrue(pipeline.metrics.value.stagedCompletedNaturally)

            // 模拟自然完成瞬间目标应用停录触发的并发 stopInjectStagedClip(rearmForRetry=true, onlyIfInjecting=true)
            pipeline.stopInjectStagedClip(rearmForRetry = true, onlyIfInjecting = true)
            pipeline.onTargetRecordingChanged(recording = false, targetUid = 10201)
            assertEquals(
                "已自然灌完的 DONE 语音条严禁被并发停录复活回 READY",
                com.phantomvoice.app.engine.StagedClipState.DONE,
                pipeline.metrics.value.stagedState,
            )
            assertTrue(pipeline.metrics.value.stagedCompletedNaturally)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun liveUpdateNotificationReflectsRecordSendTranslationAndDedupKey() {
        val baseSnap = com.phantomvoice.app.service.RuntimeSnapshot(
            runState = com.phantomvoice.app.service.EngineRunState.RUNNING,
            sceneMode = SceneMode.RECORD_SEND,
            mode = VoiceMode.AI_CHANGE,
            speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
            recordTranslateEnabled = false,
            recordTargetLang = "ja",
        )
        val rawIdle = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(baseSnap)
        assertEquals("待录音", rawIdle.shortChipText)
        assertEquals("幻声AI · 录音发送", rawIdle.title)

        val trIdle = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            baseSnap.copy(recordTranslateEnabled = true, recordTargetLang = "ja"),
        )
        assertEquals("译:日", trIdle.shortChipText)
        assertTrue(trIdle.title.contains("变声翻译"))
        assertTrue(trIdle.title.contains("日语"))
        assertTrue(rawIdle.dedupKey != trIdle.dedupKey)
        assertTrue(trIdle.shortChipText.length <= 7)

        val trSynth = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            baseSnap.copy(
                recordTranslateEnabled = true,
                recordTargetLang = "ja",
                metrics = com.phantomvoice.app.engine.PipelineMetrics(
                    stagedState = com.phantomvoice.app.engine.StagedClipState.SYNTHESIZING,
                    translatingActive = true,
                ),
            ),
        )
        assertEquals("翻译中", trSynth.shortChipText)
        assertTrue(trSynth.contentText.contains("日语"))
        assertEquals(com.phantomvoice.app.service.LiveUpdateNotificationHelper.PROGRESS_INDETERMINATE, trSynth.progressPercent)
    }

    @Test
    fun mcpToolCatalogExposesRecordTranslationParameters() {
        val catalog = com.phantomvoice.app.mcp.McpProtocolRouter.buildToolCatalog()
        var foundStart = false
        var foundUpdate = false
        for (i in 0 until catalog.length()) {
            val tool = catalog.getJSONObject(i)
            val name = tool.optString("name")
            val props = tool.getJSONObject("inputSchema").getJSONObject("properties")
            if (name == "start_voice_changer") {
                foundStart = true
                assertTrue(props.has("record_translate_enabled"))
                assertTrue(props.has("record_target_lang"))
            } else if (name == "update_voice_settings") {
                foundUpdate = true
                assertTrue(props.has("record_translate_enabled"))
                assertTrue(props.has("record_target_lang"))
            }
        }
        assertTrue(foundStart && foundUpdate)
    }

    @Test
    fun recordSendPipelineStopRestoresStagedMetricsCleanly() = kotlinx.coroutines.runBlocking {
        val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
                recordTranslateEnabled = true,
                recordTargetLang = "en",
            ),
        )
        val modeFlow = kotlinx.coroutines.flow.MutableStateFlow(VoiceMode.AI_CHANGE)
        val fakeTranslator = object : com.phantomvoice.app.translation.TextTranslationEngine {
            override val engineType = com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION
            override suspend fun translate(
                request: com.phantomvoice.app.translation.TranslationRequest,
            ) = com.phantomvoice.app.translation.TranslationResult(
                translatedText = "Hello world",
                latencyMs = 20L,
                engineName = "fake-ark",
            )
        }
        val pipeline = com.phantomvoice.app.engine.VoiceChangerPipeline(
            scope = this,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            translationEngine = fakeTranslator,
            ttsStreamOverride = { _, _, _, onAudio -> onAudio(ByteArray(9600)) },
        )
        assertTrue(pipeline.synthesizeTextClip("你好世界", requestToken = "stop-restore-1"))
        kotlinx.coroutines.withTimeout(2_000L) {
            while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.READY) {
                kotlinx.coroutines.delay(15L)
            }
        }
        pipeline.stop()
        val afterStop = pipeline.metrics.value
        assertEquals("你好世界", afterStop.stagedText)
        assertEquals("Hello world", afterStop.stagedTranslatedText)
        assertTrue(afterStop.stagedHasClip)
        assertEquals(0, afterStop.stagedRecordingMs)
    }

    @Test
    fun startPreflightBlocksRecordSendTranslationWhenArkKeyMissingAndTargetsExactSection() {
        val shizukuReady = com.phantomvoice.app.bridge.ShizukuStatus(
            availability = com.phantomvoice.app.bridge.ShizukuAvailability.READY,
            summary = "ready",
        )
        val missingDoubao = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.AI_CHANGE,
            targetPackages = setOf("com.tencent.mm"),
            doubaoAsr = com.phantomvoice.app.data.DoubaoEndpointConfig(apiKey = ""),
            recordTranslateEnabled = false,
            bridgeBackendMode = BridgeBackendMode.SHIZUKU,
        )
        val doubaoBlocker = StartPreflightGuard.evaluate(missingDoubao, shizukuReady, rootAvailable = true)
        assertEquals(StartBlockerAction.GO_SETTINGS, doubaoBlocker?.primaryAction)
        assertEquals(
            com.phantomvoice.app.service.StartBlockerSettingsSection.DOUBAO_API,
            doubaoBlocker?.settingsSection,
        )

        val missingRecordArk = missingDoubao.copy(
            doubaoAsr = com.phantomvoice.app.data.DoubaoEndpointConfig(apiKey = "test-doubao-key"),
            recordTranslateEnabled = true,
            arkTranslation = ArkTranslationConfig(apiKey = ""),
        )
        val arkBlocker = StartPreflightGuard.evaluate(missingRecordArk, shizukuReady, rootAvailable = true)
        assertEquals(StartBlockerAction.GO_SETTINGS, arkBlocker?.primaryAction)
        assertEquals(
            com.phantomvoice.app.service.StartBlockerSettingsSection.TRANSLATION_ENGINE,
            arkBlocker?.settingsSection,
        )

        val configuredRecordArk = missingRecordArk.copy(
            arkTranslation = ArkTranslationConfig(apiKey = "test-ark-key"),
        )
        assertNull(StartPreflightGuard.evaluate(configuredRecordArk, shizukuReady, rootAvailable = true))
    }

    @Test
    fun computeRemainingTailPreservesTailAfterAsrItnRewrite() {
        assertEquals(
            "不见不散",
            DoubaoStreamingClients.computeRemainingTail(
                fullText = "明天3点见，不见不散",
                alreadyEmitted = "明天三点见",
            ),
        )
        assertEquals(
            "不见不散",
            DoubaoStreamingClients.computeRemainingTail(
                fullText = "明天23点见，不见不散",
                alreadyEmitted = "明天二十三点见",
            ),
        )
        assertEquals(
            "不见不散",
            DoubaoStreamingClients.computeRemainingTail(
                fullText = "3点，不见不散",
                alreadyEmitted = "三点",
            ),
        )
        assertEquals(
            "",
            DoubaoStreamingClients.computeRemainingTail(
                fullText = "明天3点",
                alreadyEmitted = "明天三点",
            ),
        )
    }

    @Test
    fun ast2ProtobufSkipHugeWireLenDoesNotOverflowOrCrash() {
        // 构造带未知字段（field=15, wireType=2 WIRE_LEN）且 varint length = Int.MAX_VALUE（0x7FFFFFFF）的恶意/损坏帧
        val malformed = byteArrayOf(
            ((15 shl 3) or 2).toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07.toByte(),
            0x01, 0x02,
        )
        val decoded = com.phantomvoice.app.translation.Ast2ProtobufCodec.decodeResponse(malformed)
        assertEquals(0, decoded.event)
        assertEquals(0, decoded.statusCode)
    }

    @Test
    fun settingsStoreSanitizeNormalizesRecordSendPassthroughToAiChange() {
        val raw = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.PASSTHROUGH,
        )
        val sanitized = com.phantomvoice.app.data.SettingsStore.sanitize(raw)
        assertEquals(VoiceMode.AI_CHANGE, sanitized.voiceMode)

        val muted = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.MUTE,
        )
        assertEquals(VoiceMode.MUTE, com.phantomvoice.app.data.SettingsStore.sanitize(muted).voiceMode)
    }

    @Test
    fun stagedPipelineTargetConflictDoesNotClobberSynthesizingOrDoneError() = kotlinx.coroutines.runBlocking {
        val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(
            PhantomSettings(
                sceneMode = SceneMode.RECORD_SEND,
                voiceMode = VoiceMode.AI_CHANGE,
                speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
                recordTranslateEnabled = false,
            ),
        )
        val modeFlow = kotlinx.coroutines.flow.MutableStateFlow(VoiceMode.AI_CHANGE)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pipeline = com.phantomvoice.app.engine.VoiceChangerPipeline(
            scope = this,
            settingsFlow = settingsFlow,
            modeFlow = modeFlow,
            onInject24k = {},
            onInject16k = {},
            onClearQueue = {},
            ttsStreamOverride = { _, _, _, onAudio ->
                gate.await()
                onAudio(ByteArray(9600))
            },
        )
        try {
            assertTrue(pipeline.synthesizeTextClip("测试防误伤", requestToken = "guard-1"))
            assertEquals(com.phantomvoice.app.engine.StagedClipState.SYNTHESIZING, pipeline.metrics.value.stagedState)

            // SYNTHESIZING 期间触发多目标录音冲突，绝不能打断在途合成或覆写 lastError
            pipeline.onTargetRecordingChanged(recording = true, ambiguousMultipleTargets = true, targetUid = 1001)
            assertEquals(com.phantomvoice.app.engine.StagedClipState.SYNTHESIZING, pipeline.metrics.value.stagedState)
            assertEquals("", pipeline.metrics.value.lastError)

            gate.complete(Unit)
            kotlinx.coroutines.withTimeout(2_000L) {
                while (pipeline.metrics.value.stagedState != com.phantomvoice.app.engine.StagedClipState.READY) {
                    kotlinx.coroutines.delay(15L)
                }
            }

            // 先解除 READY 进入 DONE，再验证针对 INJECTING 的条件中止绝不会覆写 DONE 的 lastError
            assertTrue(pipeline.stopInjectStagedClip(rearmForRetry = false, expectedState = com.phantomvoice.app.engine.StagedClipState.READY))
            assertEquals(com.phantomvoice.app.engine.StagedClipState.DONE, pipeline.metrics.value.stagedState)
            assertFalse(
                pipeline.stopInjectStagedClip(
                    rearmForRetry = false,
                    expectedState = com.phantomvoice.app.engine.StagedClipState.INJECTING,
                    errorMessage = "不应被写入的迟到错误",
                ),
            )
            assertEquals("", pipeline.metrics.value.lastError)
            assertEquals(com.phantomvoice.app.engine.StagedClipState.DONE, pipeline.metrics.value.stagedState)
        } finally {
            if (!gate.isCompleted) gate.complete(Unit)
            pipeline.stop()
        }
    }

    @Test
    fun jsonOptSafeStringHandlesExplicitNullAcrossArkAndDoubao() {
        val arkResp = """{"output_text":null,"output":[{"type":"message","content":[{"text":null},{"text":"Hello"}]}]}"""
        assertEquals(
            "Hello",
            com.phantomvoice.app.translation.VolcArkTranslationEngine.parseResponsesPayload(arkResp),
        )
        val doubaoErrFinal = org.json.JSONObject("""{"event":"final","reason":null,"finish_reason":"ERROR"}""")
        assertEquals(
            "ERROR",
            com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.extractFinalErrorReason(doubaoErrFinal),
        )
        assertFalse(
            com.phantomvoice.app.doubao.DoubaoTtsConnectionPool.isFinalEventReusable(
                doubaoErrFinal,
                receivedAudio = true,
            ),
        )
    }

    @Test
    fun mcpProtocolRouterRejectsJsonNullMethodAndToolName() = kotlinx.coroutines.runBlocking {
        var executed = false
        val router = com.phantomvoice.app.mcp.McpProtocolRouter(
            serverVersion = "2.4.3",
            bearerTokenProvider = { "tok-test" },
            executor = object : com.phantomvoice.app.mcp.McpToolExecutor {
                override suspend fun execute(name: String, arguments: org.json.JSONObject): com.phantomvoice.app.mcp.McpToolCallResult {
                    executed = true
                    return com.phantomvoice.app.mcp.McpToolCallResult("ok")
                }
            },
        )
        val headers = mapOf("Authorization" to "Bearer tok-test")
        val nullMethodResp = router.handle(
            com.phantomvoice.app.mcp.McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = headers,
                body = """{"jsonrpc":"2.0","id":1,"method":null}""",
            ),
        )
        assertEquals(400, nullMethodResp.statusCode)
        assertTrue(nullMethodResp.body.contains("-32600"))

        val nullToolResp = router.handle(
            com.phantomvoice.app.mcp.McpHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = headers,
                body = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":null}}""",
            ),
        )
        assertEquals(200, nullToolResp.statusCode)
        assertTrue(nullToolResp.body.contains("-32602"))
        assertFalse(executed)
    }

    @Test
    fun headsetAudioGuardRestoresSubtitleEvenWhenRemoteListenWasOff() {
        val raw = PhantomSettings(
            remoteListenEnabled = false,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = false,
        )
        val sanitized = com.phantomvoice.app.engine.HeadsetAudioGuard.sanitizeSettings(
            raw,
            headsetConnected = false,
        )
        assertFalse(sanitized.remoteVoiceDubbingEnabled)
        assertTrue(sanitized.remoteSubtitleOverlayEnabled)
    }

    @Test
    fun liveUpdateNotificationSpecHandlesStoppedExplicitly() {
        val spec = com.phantomvoice.app.service.LiveUpdateNotificationHelper.resolveSpec(
            com.phantomvoice.app.service.RuntimeSnapshot(
                runState = com.phantomvoice.app.service.EngineRunState.STOPPED,
                sceneMode = SceneMode.REALTIME_CHAT,
                mode = VoiceMode.AI_CHANGE,
            ),
        )
        assertEquals("已停止", spec.shortChipText)
        assertTrue(spec.title.contains("已停止"))
    }

    @Test
    fun localMonitorPlayerIgnoresWriteAfterReleaseUntilReopen() {
        val player = com.phantomvoice.app.engine.LocalMonitorPlayer()
        player.release()
        player.write24kMono(ByteArray(960))
        assertFalse(player.isCurrentlyPlaying())
        player.reopen()
        player.release()
    }

    @Test
    fun settingsTransitionsEnforceRecordSendAndAntiIdleBurnAcrossAllEntryPoints() {
        // 1. RECORD_SEND 严禁 PASSTHROUGH，但保留 MUTE
        val passthrough = PhantomSettings(sceneMode = SceneMode.REALTIME_CHAT, voiceMode = VoiceMode.PASSTHROUGH)
        val toRecord = com.phantomvoice.app.data.SettingsTransitions.applySceneMode(passthrough, SceneMode.RECORD_SEND)
        assertEquals(SceneMode.RECORD_SEND, toRecord.sceneMode)
        assertEquals(VoiceMode.AI_CHANGE, toRecord.voiceMode)

        val muted = PhantomSettings(sceneMode = SceneMode.REALTIME_CHAT, voiceMode = VoiceMode.MUTE)
        val mutedToRecord = com.phantomvoice.app.data.SettingsTransitions.applySceneMode(muted, SceneMode.RECORD_SEND)
        assertEquals(VoiceMode.MUTE, mutedToRecord.voiceMode)

        // 2. toggleRemoteListen 关闭时同步关配音与锁字幕；开启且原全关时自动恢复字幕
        val listeningDubbingUnlocked = PhantomSettings(
            remoteListenEnabled = true,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = false,
            subtitleOverlayTouchLocked = false,
        )
        val toggledOff = com.phantomvoice.app.data.SettingsTransitions.toggleRemoteListen(listeningDubbingUnlocked)
        assertFalse(toggledOff.remoteListenEnabled)
        assertFalse(toggledOff.remoteVoiceDubbingEnabled)
        assertTrue(toggledOff.subtitleOverlayTouchLocked)

        val toggledBackOn = com.phantomvoice.app.data.SettingsTransitions.toggleRemoteListen(toggledOff)
        assertTrue(toggledBackOn.remoteListenEnabled)
        assertFalse(toggledBackOn.remoteVoiceDubbingEnabled)
        assertTrue("重新开启听对方且无语音无字幕时必须自动恢复悬浮字幕", toggledBackOn.remoteSubtitleOverlayEnabled)

        // 3. toggleRemoteVoiceDubbing 开启联动听对方；纯语音关闭时自动停掉听对方并恢复字幕防空烧
        val dubOn = com.phantomvoice.app.data.SettingsTransitions.toggleRemoteVoiceDubbing(
            PhantomSettings(remoteListenEnabled = false, remoteVoiceDubbingEnabled = false, remoteSubtitleOverlayEnabled = false),
            wantOn = true,
        )
        assertTrue(dubOn.remoteListenEnabled)
        assertTrue(dubOn.remoteVoiceDubbingEnabled)
        assertFalse(dubOn.remoteSubtitleOverlayEnabled)

        val dubOffNoSub = com.phantomvoice.app.data.SettingsTransitions.toggleRemoteVoiceDubbing(dubOn, wantOn = false)
        assertFalse("纯语音关闭配音时必须自动关听对方防空烧", dubOffNoSub.remoteListenEnabled)
        assertFalse(dubOffNoSub.remoteVoiceDubbingEnabled)
        assertTrue(dubOffNoSub.remoteSubtitleOverlayEnabled)
        assertTrue(dubOffNoSub.subtitleOverlayTouchLocked)

        // 4. MCP 批量 applyRemoteListenPatch 与 UI/悬浮球规则严格一致
        val mcpCloseLastOutput = com.phantomvoice.app.data.SettingsTransitions.applyRemoteListenPatch(
            cur = PhantomSettings(
                remoteListenEnabled = true,
                remoteVoiceDubbingEnabled = false,
                remoteSubtitleOverlayEnabled = true,
                subtitleOverlayTouchLocked = false,
            ),
            remoteSubtitleOverlay = false,
        )
        assertFalse(mcpCloseLastOutput.remoteListenEnabled)
        assertTrue(mcpCloseLastOutput.remoteSubtitleOverlayEnabled)
        assertTrue(mcpCloseLastOutput.subtitleOverlayTouchLocked)

        val mcpEnableListenOnly = com.phantomvoice.app.data.SettingsTransitions.applyRemoteListenPatch(
            cur = PhantomSettings(
                remoteListenEnabled = false,
                remoteVoiceDubbingEnabled = false,
                remoteSubtitleOverlayEnabled = false,
            ),
            remoteListen = true,
        )
        assertTrue(mcpEnableListenOnly.remoteListenEnabled)
        assertTrue(mcpEnableListenOnly.remoteSubtitleOverlayEnabled)

        val mcpCloseListenClearsDubbing = com.phantomvoice.app.data.SettingsTransitions.applyRemoteListenPatch(
            cur = listeningDubbingUnlocked,
            remoteListen = false,
        )
        assertFalse(mcpCloseListenClearsDubbing.remoteListenEnabled)
        assertFalse(mcpCloseListenClearsDubbing.remoteVoiceDubbingEnabled)
        assertTrue(mcpCloseListenClearsDubbing.subtitleOverlayTouchLocked)

        // 5. fallbackDisableRemoteDubbing 降级关配音且恢复隐藏的字幕
        val fallback = com.phantomvoice.app.data.SettingsTransitions.fallbackDisableRemoteDubbing(listeningDubbingUnlocked)
        assertTrue(fallback.remoteListenEnabled)
        assertFalse(fallback.remoteVoiceDubbingEnabled)
        assertTrue(fallback.remoteSubtitleOverlayEnabled)
    }

    @Test
    fun startPreflightGuardConfigAndSpeechKeysMatchAcrossCallers() {
        val emptyTarget = PhantomSettings(targetPackages = emptySet())
        assertEquals(
            StartBlockerAction.GO_APPS,
            StartPreflightGuard.evaluateConfig(emptyTarget)?.primaryAction,
        )

        val recordPassthroughNoKey = PhantomSettings(
            targetPackages = setOf("com.tencent.mm"),
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.PASSTHROUGH,
        )
        assertEquals(
            StartBlockerAction.GO_SETTINGS,
            StartPreflightGuard.evaluateSpeechKeys(recordPassthroughNoKey)?.primaryAction,
        )

        val recordTranslateNoArk = PhantomSettings(
            targetPackages = setOf("com.tencent.mm"),
            sceneMode = SceneMode.RECORD_SEND,
            voiceMode = VoiceMode.AI_CHANGE,
            recordTranslateEnabled = true,
            doubaoAsr = com.phantomvoice.app.data.DoubaoEndpointConfig(apiKey = "doubao-key"),
        )
        assertEquals(
            com.phantomvoice.app.service.StartBlockerSettingsSection.TRANSLATION_ENGINE,
            StartPreflightGuard.evaluateSpeechKeys(recordTranslateNoArk)?.settingsSection,
        )

        val okRecordTranslate = recordTranslateNoArk.copy(
            arkTranslation = ArkTranslationConfig(apiKey = "ark-key"),
        )
        assertNull(StartPreflightGuard.evaluateConfig(okRecordTranslate))
        assertNull(StartPreflightGuard.evaluateSpeechKeys(okRecordTranslate))
    }

    @Test
    fun runtimeSnapshotWithSettingsProjectsAllFieldsWithoutLeakingBackendByDefault() {
        val settings = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            voiceMode = VoiceMode.MUTE,
            speakerId = "zh_female_test",
            translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
            liveInterpret2 = com.phantomvoice.app.data.LiveInterpret2Config(denoise = true),
            translationSourceLang = "zh",
            translationTargetLang = "ja",
            recordTranslateEnabled = true,
            recordTargetLang = "ko",
            remoteSourceLang = "ja",
            remoteTargetLang = "zh",
            remoteListenEnabled = true,
            remoteVoiceDubbingEnabled = true,
            remoteSubtitleOverlayEnabled = false,
            subtitleOverlayTouchLocked = false,
            overlayEdgeGravityEnabled = false,
            overlayTapSoundEnabled = true,
            bridgeBackendMode = BridgeBackendMode.SHIZUKU,
        )
        val base = com.phantomvoice.app.service.RuntimeSnapshot(
            bridgeBackendMode = BridgeBackendMode.ROOT_KSU,
        )
        val projected = base.withSettings(settings)
        assertEquals(SceneMode.TRANSLATE, projected.sceneMode)
        assertEquals(VoiceMode.MUTE, projected.mode)
        assertEquals("zh_female_test", projected.speakerId)
        assertEquals(TranslationEngineType.LIVE_INTERPRET_2, projected.translationEngine)
        assertFalse(projected.liveInterpret2PreserveTimbre)
        assertEquals("ja", projected.translationTargetLang)
        assertTrue(projected.recordTranslateEnabled)
        assertEquals("ko", projected.recordTargetLang)
        assertTrue(projected.remoteListenEnabled)
        assertTrue(projected.remoteVoiceDubbingEnabled)
        assertFalse(projected.remoteSubtitleOverlayEnabled)
        assertFalse(projected.subtitleOverlayTouchLocked)
        assertFalse(projected.overlayEdgeGravityEnabled)
        assertTrue(projected.overlayTapSoundEnabled)
        assertEquals(
            "默认投影不应提前篡改实际运行中的 bridgeBackendMode",
            BridgeBackendMode.ROOT_KSU,
            projected.bridgeBackendMode,
        )

        val projectedWithBackend = base.withSettings(settings, includeBridgeBackend = true)
        assertEquals(BridgeBackendMode.SHIZUKU, projectedWithBackend.bridgeBackendMode)
    }

    @Test
    fun settingsTransitionsApplyRemoteListenPatchAutoEnablesListenWhenDubbingRequested() {
        val listenOff = PhantomSettings(
            remoteListenEnabled = false,
            remoteVoiceDubbingEnabled = false,
            remoteSubtitleOverlayEnabled = false,
        )
        val autoLinked = com.phantomvoice.app.data.SettingsTransitions.applyRemoteListenPatch(
            cur = listenOff,
            remoteListen = null,
            remoteDubbing = true,
        )
        assertTrue("开启译文播报且未显式关闭听对方时，必须自动联动开启听对方", autoLinked.remoteListenEnabled)
        assertTrue(autoLinked.remoteVoiceDubbingEnabled)
        assertFalse(autoLinked.remoteSubtitleOverlayEnabled)

        val explicitOffWins = com.phantomvoice.app.data.SettingsTransitions.applyRemoteListenPatch(
            cur = listenOff.copy(remoteListenEnabled = true),
            remoteListen = false,
            remoteDubbing = true,
        )
        assertFalse("显式关闭听对方时优先级更高，应同步归零译文播报", explicitOffWins.remoteListenEnabled)
        assertFalse(explicitOffWins.remoteVoiceDubbingEnabled)
    }

    @Test
    fun phantomRuntimeHubRegisterSynthesizeWaiterReusesEarlyReceipt() {
        val token = "early-receipt-token-${System.nanoTime()}"
        com.phantomvoice.app.service.PhantomRuntimeHub.reportSynthesizeTokenResult(token, accepted = true, reqSeq = 9L)
        val deferred = com.phantomvoice.app.service.PhantomRuntimeHub.registerSynthesizeWaiter(token)
        assertTrue("早到的回执必须被 registerSynthesizeWaiter 直接复用而非覆写", deferred.isCompleted)
        val result = kotlinx.coroutines.runBlocking { deferred.await() }
        assertTrue(result.accepted)
        assertEquals(9L, result.reqSeq)
        com.phantomvoice.app.service.PhantomRuntimeHub.clearSynthesizeWaiter(token)
    }

    @Test
    fun incrementalClauseEmitterIgnoresAsciiCaseAndItnNumeralRewritesWithoutReplaying() {
        // 1. 英文预览小写 → 定稿首字母大写：后续预览不停摆，终包只吐未播尾句，绝不整句重播
        val enEmitter = IncrementalClauseEmitter(strongPunctOnly = true)
        assertEquals("hello world.", enEmitter.onPreview("hello world. how are"))
        assertEquals("How are you?", enEmitter.onPreview("Hello world. How are you? We"))
        assertEquals("We go now.", enEmitter.flushTail("Hello world. How are you? We go now."))

        // 2. 中文数字 ITN 改写（三点 -> 3点）：精准锚定已播终点，仅吐剩余尾句
        val itnEmitter = IncrementalClauseEmitter(strongPunctOnly = true)
        assertEquals("明天三点见。", itnEmitter.onPreview("明天三点见。不见"))
        assertEquals("不见不散", itnEmitter.flushTail("明天3点见。不见不散"))

        // 3. 句首数字 ITN 改写（三点半 -> 3点半）同样零重播
        val headItn = IncrementalClauseEmitter(strongPunctOnly = true)
        assertEquals("三点半出发。", headItn.onPreview("三点半出发。记得"))
        assertEquals("记得带伞", headItn.flushTail("3点半出发。记得带伞"))

        // 4. 真实语义否定回改（非数字 ITN）依然保留修正后的否定词
        val semRev = IncrementalClauseEmitter()
        assertEquals("明天三点见，", semRev.onPreview("明天三点见，记得"))
        val revised = semRev.flushTail("明天三点不见，改天吧")
        assertTrue("非数字语义回改必须保留否定词修正: $revised", revised != null && revised.contains("不见"))
    }
}
