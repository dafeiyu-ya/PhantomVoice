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
import com.phantomvoice.app.engine.AdaptiveStreamPrebuffer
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

        val base = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSpeakTranslation = true,
            remoteMuteOriginalVoice = true,
            doubaoAsr = DoubaoEndpointConfig(apiKey = "k-speech"),
            arkTranslation = ArkTranslationConfig(apiKey = "k-ark"),
        )
        assertTrue(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base, headsetConnected = true))
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base, headsetConnected = false))
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base.copy(sceneMode = SceneMode.REALTIME_CHAT), headsetConnected = true))
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base.copy(remoteSpeakTranslation = false), headsetConnected = true))
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base.copy(remoteListenEnabled = false), headsetConnected = true))
        // C01：下行译文/语音密钥缺失时禁止进入纯回环屏蔽对方原声
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base.copy(arkTranslation = ArkTranslationConfig()), headsetConnected = true))
        assertFalse(HeadsetAudioGuard.shouldMuteRemoteOriginalVoice(base.copy(doubaoAsr = DoubaoEndpointConfig()), headsetConnected = true))
        val sanitized = HeadsetAudioGuard.sanitizeSettings(base, headsetConnected = false)
        assertFalse(sanitized.remoteSpeakTranslation)
        assertFalse(sanitized.remoteMuteOriginalVoice)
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
        // 模拟旧版含历史废弃字段（shareCredentials / legacyAuth / recordAutoInjectOnTargetRecord / antiFeedbackGateEnabled）的 JSON
        val legacyJson = """{"shareCredentials":true,"recordAutoInjectOnTargetRecord":true,"antiFeedbackGateEnabled":true,"speakerId":"zh_female_vv_uranus_bigtts","endpointSilenceMs":400}"""
        val decoded = json.decodeFromString<PhantomSettings>(legacyJson)
        assertEquals(SceneMode.REALTIME_CHAT, decoded.sceneMode)
        assertTrue(decoded.vibrateOnInjectDone)
        assertTrue(decoded.realtimeIncrementalEnabled)
        assertFalse(decoded.remoteListenEnabled)
        assertFalse(decoded.remoteSpeakTranslation)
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
        // 未连接耳机：实时对话与实时翻译硬禁止开启耳返与对方语音播报；录音发送允许外放耳返
        assertFalse(HeadsetAudioGuard.canEnableMonitor(SceneMode.REALTIME_CHAT, headsetConnected = false))
        assertFalse(HeadsetAudioGuard.canEnableMonitor(SceneMode.TRANSLATE, headsetConnected = false))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.RECORD_SEND, headsetConnected = false))
        assertFalse(HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected = false))

        // 已连接耳机：三模式耳返与对方语音播报全部放行
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.REALTIME_CHAT, headsetConnected = true))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.TRANSLATE, headsetConnected = true))
        assertTrue(HeadsetAudioGuard.canEnableMonitor(SceneMode.RECORD_SEND, headsetConnected = true))
        assertTrue(HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected = true))

        // 代码层清洗：外放从录音发送切回实时翻译时，自动关闭耳返与对方播报
        val rawTranslate = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            localMonitorEnabled = true,
            remoteSpeakTranslation = true,
        )
        val cleanedTranslate = HeadsetAudioGuard.sanitizeSettings(rawTranslate, headsetConnected = false)
        assertFalse(cleanedTranslate.localMonitorEnabled)
        assertFalse(cleanedTranslate.remoteSpeakTranslation)

        // 代码层清洗：录音发送未连耳机时保留耳返，仅关闭对方播报
        val rawRecord = PhantomSettings(
            sceneMode = SceneMode.RECORD_SEND,
            localMonitorEnabled = true,
            remoteSpeakTranslation = true,
        )
        val cleanedRecord = HeadsetAudioGuard.sanitizeSettings(rawRecord, headsetConnected = false)
        assertTrue(cleanedRecord.localMonitorEnabled)
        assertFalse(cleanedRecord.remoteSpeakTranslation)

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
    fun adaptiveStreamPrebufferHoldsUntilWatermarkAndFlushesShortTurnsImmediately() {
        val emitted = ArrayList<ByteArray>()
        val prebuf = AdaptiveStreamPrebuffer(
            targetBytes = 10,
            maxTotalBytes = 18,
            onEmit = { emitted.add(it) },
        )
        // 低于起播水位先暂存
        prebuf.push(byteArrayOf(1, 2, 3, 4))
        assertTrue(emitted.isEmpty())
        prebuf.push(byteArrayOf(5, 6, 7, 8, 9))
        assertTrue(emitted.isEmpty())
        // 达到 >= 10B 水位瞬间合并放出
        prebuf.push(byteArrayOf(10, 11))
        assertEquals(1, emitted.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), emitted[0])
        // 放行后后续分片零等待直通，且严格遵守 maxTotalBytes 上限
        prebuf.push(byteArrayOf(12, 13, 14, 15))
        assertEquals(2, emitted.size)
        assertArrayEquals(byteArrayOf(12, 13, 14, 15), emitted[1])
        prebuf.push(byteArrayOf(16, 17, 18, 19, 20))
        assertEquals(3, emitted.size)
        assertArrayEquals(byteArrayOf(16, 17, 18), emitted[2])
        prebuf.finish()

        // 短句（< 水位）调用 finish() 立刻放出不干等
        emitted.clear()
        prebuf.push(byteArrayOf(42, 43, 44))
        assertTrue(emitted.isEmpty())
        prebuf.finish()
        assertEquals(1, emitted.size)
        assertArrayEquals(byteArrayOf(42, 43, 44), emitted[0])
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
    fun headsetGuardResetsMuteOriginalVoiceWhenRemoteSpeakDisabledEvenWithHeadset() {
        val withSpeakOn = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSpeakTranslation = true,
            remoteMuteOriginalVoice = true,
        )
        // 佩戴耳机且开启播报时保留消原声
        val kept = HeadsetAudioGuard.sanitizeSettings(withSpeakOn, headsetConnected = true)
        assertTrue(kept.remoteSpeakTranslation)
        assertTrue(kept.remoteMuteOriginalVoice)

        // 即使仍佩戴耳机，只要外部（如 MCP）关闭了播报，必须同步复位消原声，防止配置脱节
        val speakTurnedOff = withSpeakOn.copy(remoteSpeakTranslation = false)
        val cleaned = HeadsetAudioGuard.sanitizeSettings(speakTurnedOff, headsetConnected = true)
        assertFalse(cleaned.remoteSpeakTranslation)
        assertFalse(cleaned.remoteMuteOriginalVoice)

        // 断开耳机时两者一并关闭
        val unplugged = HeadsetAudioGuard.sanitizeSettings(withSpeakOn, headsetConnected = false)
        assertFalse(unplugged.remoteSpeakTranslation)
        assertFalse(unplugged.remoteMuteOriginalVoice)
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
    fun headsetGuardSupportsHalfDuplexSelfTestSpeakerPlaybackAndCleansUpOnExit() {
        // 正常实时翻译无耳机时：不允许外放播报对方译文
        assertFalse(HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected = false, selfTestEnabled = false))
        // 半双工单人双机自测无耳机时：允许外放播报对方译文（因采麦与播报互斥），但仍禁止耳返与屏蔽原声
        assertTrue(HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected = false, selfTestEnabled = true))

        val selfTestSettings = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSpeakTranslation = true,
            remoteMuteOriginalVoice = true,
            localMonitorEnabled = true,
            translateSelfTestEnabled = true,
        )
        val sanitizedInSelfTest = HeadsetAudioGuard.sanitizeSettings(selfTestSettings, headsetConnected = false)
        assertTrue("自测模式保留开启", sanitizedInSelfTest.translateSelfTestEnabled)
        assertTrue("自测模式无耳机时允许保留对方译文播报", sanitizedInSelfTest.remoteSpeakTranslation)
        assertFalse("自测模式无耳机时仍禁止实时耳返防按住说话啸叫", sanitizedInSelfTest.localMonitorEnabled)
        assertFalse("无耳机时不激活屏蔽对方原声", sanitizedInSelfTest.remoteMuteOriginalVoice)

        // 切出实时翻译场景时：自动关闭双机自测并复位无耳机对方播报
        val leftScene = HeadsetAudioGuard.sanitizeSettings(
            sanitizedInSelfTest.copy(sceneMode = SceneMode.REALTIME_CHAT),
            headsetConnected = false,
        )
        assertFalse("切出实时翻译必须自动关闭双机自测", leftScene.translateSelfTestEnabled)
        assertFalse("退出自测且无耳机时必须自动关闭对方播报", leftScene.remoteSpeakTranslation)

        // 手动退出双机自测且无耳机时：同步复位对方播报
        val exitedSelfTest = HeadsetAudioGuard.sanitizeSettings(
            sanitizedInSelfTest.copy(translateSelfTestEnabled = false),
            headsetConnected = false,
        )
        assertFalse(exitedSelfTest.translateSelfTestEnabled)
        assertFalse(exitedSelfTest.remoteSpeakTranslation)

        // 关闭「听对方」总开关时：必须同步退出双机自测并复位无耳机外放播报，绝不残留闭麦态
        val disabledRemoteListen = HeadsetAudioGuard.sanitizeSettings(
            sanitizedInSelfTest.copy(remoteListenEnabled = false),
            headsetConnected = false,
        )
        assertFalse("关闭听对方总开关必须自动退出双机自测", disabledRemoteListen.translateSelfTestEnabled)
        assertFalse("关闭听对方后无耳机必须同步复位对方播报", disabledRemoteListen.remoteSpeakTranslation)

        // 悬浮字幕独立开关默认开启，关闭后不影响耳机翻译对方声音
        val audioOnlySettings = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSubtitleOverlayEnabled = false,
            remoteSpeakTranslation = true,
            remoteMuteOriginalVoice = true,
        )
        val sanitizedAudioOnly = HeadsetAudioGuard.sanitizeSettings(audioOnlySettings, headsetConnected = true)
        assertFalse(sanitizedAudioOnly.remoteSubtitleOverlayEnabled)
        assertTrue(sanitizedAudioOnly.remoteSpeakTranslation)
        assertTrue(sanitizedAudioOnly.remoteMuteOriginalVoice)
    }

    @Test
    fun audit4_D01_headsetDisconnectAlwaysPausesRemoteSpeakEvenInSelfTest() {
        val selfTestWithHeadset = PhantomSettings(
            sceneMode = SceneMode.TRANSLATE,
            remoteListenEnabled = true,
            remoteSpeakTranslation = true,
            remoteMuteOriginalVoice = true,
            localMonitorEnabled = true,
            translateSelfTestEnabled = true,
        )
        val afterUnplug = HeadsetAudioGuard.sanitizeOnHeadsetDisconnected(selfTestWithHeadset)
        assertTrue("拔耳机保留双机自测本身，不打断对讲态", afterUnplug.translateSelfTestEnabled)
        assertFalse("D01：拔耳机必须暂停翻译对方声音，防止突然外放且保证与 UI 提示一致", afterUnplug.remoteSpeakTranslation)
        assertFalse("拔耳机必须恢复对方原声通路", afterUnplug.remoteMuteOriginalVoice)
        assertFalse("拔耳机必须关闭实时耳返防啸叫", afterUnplug.localMonitorEnabled)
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
    fun dualCaptureArbitratorRoutesGameMediaWhenCommIdleAndPrioritizesCommDuringVoip() {
        val arb = com.phantomvoice.app.bridge.DualCaptureSourceArbitrator(
            commActiveRmsThreshold = 40,
            commPriorityHoldMs = 2_500L,
        )

        // 1. 王者荣耀等游戏场景：通话纯回环轨（comm）持续静音（RMS=0），媒体/游戏只读轨必须 100% 放行，绝不失聪
        assertFalse(arb.shouldEmitCommFrame(commRms = 0, nowMs = 1_000L))
        assertTrue(arb.shouldEmitMediaFrame(nowMs = 1_000L))
        assertFalse(arb.shouldEmitCommFrame(commRms = 12, nowMs = 1_500L))
        assertTrue(arb.shouldEmitMediaFrame(nowMs = 1_500L))

        // 2. 微信/QQ/Discord 语音通话触发（comm RMS >= 40）：通话轨立即接管，媒体轨让出防叠帧或游戏音效污染
        assertTrue(arb.shouldEmitCommFrame(commRms = 680, nowMs = 2_000L))
        assertFalse(arb.shouldEmitMediaFrame(nowMs = 2_020L))

        // 3. 通话句尾停顿 1.0s（仍在 2.5s 保持窗内）：继续由通话轨送出尾段静默帧让 VAD 干脆收句
        assertTrue(arb.shouldEmitCommFrame(commRms = 0, nowMs = 3_000L))
        assertFalse(arb.shouldEmitMediaFrame(nowMs = 3_000L))

        // 4. 超过 2.5s 静默后切回游戏：通话轨让出，媒体/游戏只读轨无缝恢复驱动
        assertFalse(arb.shouldEmitCommFrame(commRms = 0, nowMs = 4_600L))
        assertTrue(arb.shouldEmitMediaFrame(nowMs = 4_600L))

        // 5. 关闭内录重置后立即恢复默认状态
        assertTrue(arb.shouldEmitCommFrame(commRms = 500, nowMs = 5_000L))
        arb.reset()
        assertFalse(arb.shouldEmitCommFrame(commRms = 0, nowMs = 5_100L))
        assertTrue(arb.shouldEmitMediaFrame(nowMs = 5_100L))
    }
}
