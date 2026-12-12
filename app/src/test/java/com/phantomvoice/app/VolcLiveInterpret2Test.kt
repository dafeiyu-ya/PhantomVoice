package com.phantomvoice.app

import com.phantomvoice.app.bridge.PcmDownsamplerTo16kMono
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.LiveInterpret2Config
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.translation.Ast2ProtobufCodec
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolcLiveInterpret2Test {

    @Test
    fun ast2ProtobufCodecEncodesStartTaskAndFinishFrames() {
        val startBytes = Ast2ProtobufCodec.encodeStartSession(
            sessionId = "sess-1",
            uid = "phantomvoice",
            mode = "s2s",
            sourceLang = "zh",
            targetLang = "en",
            denoise = false,
        )
        assertTrue(startBytes.isNotEmpty())
        val startStr = startBytes.toString(Charsets.ISO_8859_1)
        assertTrue(startStr.contains("sess-1"))
        assertTrue(startStr.contains("s2s"))
        assertTrue(startStr.contains("wav"))
        assertTrue(startStr.contains("pcm"))

        val s2tBytes = Ast2ProtobufCodec.encodeStartSession(
            sessionId = "sess-2",
            uid = "phantomvoice",
            mode = "s2t",
            sourceLang = "en",
            targetLang = "zh",
            denoise = true,
        )
        val s2tStr = s2tBytes.toString(Charsets.ISO_8859_1)
        assertTrue(s2tStr.contains("s2t"))
        assertFalse(s2tStr.contains("pcm"))

        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val taskBytes = Ast2ProtobufCodec.encodeTaskRequest("sess-1", pcm)
        assertTrue(taskBytes.size > pcm.size + 6)

        val finishBytes = Ast2ProtobufCodec.encodeFinishSession("sess-1")
        assertTrue(finishBytes.isNotEmpty())
    }

    @Test
    fun ast2ProtobufCodecDecodesSubtitlesAudioAndErrors() {
        // 构造一条模拟服务端 TranslateResponse: meta(sessionId="s1", status=20000000, msg="ok"), event=654, text="Rush B!"
        val subtitlePacket = buildMockResponse(
            sessionId = "s1",
            statusCode = 20000000,
            message = "ok",
            event = Ast2ProtobufCodec.EVENT_TRANSLATION_SUBTITLE_RESPONSE,
            text = "Rush B!",
        )
        val decodedSub = Ast2ProtobufCodec.decodeResponse(subtitlePacket)
        assertEquals("s1", decodedSub.sessionId)
        assertEquals(20000000, decodedSub.statusCode)
        assertEquals(Ast2ProtobufCodec.EVENT_TRANSLATION_SUBTITLE_RESPONSE, decodedSub.event)
        assertEquals("Rush B!", decodedSub.text)
        assertFalse(decodedSub.isError)

        // 构造一条模拟服务端 TTSResponse (event=352, data=4字节PCM)
        val audioPayload = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val audioPacket = buildMockResponse(
            sessionId = "s1",
            statusCode = 0,
            message = "",
            event = Ast2ProtobufCodec.EVENT_TTS_RESPONSE,
            data = audioPayload,
        )
        val decodedAudio = Ast2ProtobufCodec.decodeResponse(audioPacket)
        assertEquals(Ast2ProtobufCodec.EVENT_TTS_RESPONSE, decodedAudio.event)
        assertArrayEquals(audioPayload, decodedAudio.data)
        assertFalse(decodedAudio.isError)

        // 构造一条失败响应 (event=153, statusCode=40100001)
        val errPacket = buildMockResponse(
            sessionId = "s1",
            statusCode = 40100001,
            message = "invalid access key",
            event = Ast2ProtobufCodec.EVENT_SESSION_FAILED,
        )
        val decodedErr = Ast2ProtobufCodec.decodeResponse(errPacket)
        assertTrue(decodedErr.isError)
        assertEquals(40100001, decodedErr.statusCode)
        assertEquals("invalid access key", decodedErr.message)
    }

    @Test
    fun mergeSubtitlePieceSupportsBothDeltaAndCumulativeModes() {
        assertEquals("Hello", VolcLiveInterpret2Engine.mergeSubtitlePiece("", "Hello"))
        assertEquals("Hello world", VolcLiveInterpret2Engine.mergeSubtitlePiece("Hello", " world"))
        assertEquals("Hello world!", VolcLiveInterpret2Engine.mergeSubtitlePiece("Hello world", "Hello world!"))
    }

    @Test
    fun pcmDownsamplerTo16kMonoPreservesDcAndAveragesStereo() {
        // 6 stereo frames @ 48kHz (12 shorts) -> 2 mono samples @ 16kHz (4 bytes)
        val stereo = shortArrayOf(
            // group 0: avg L=1000, R=3000 -> mono=2000
            1000, 3000, 1000, 3000, 1000, 3000,
            // group 1: avg L=-600, R=-1400 -> mono=-1000
            -600, -1400, -600, -1400, -600, -1400,
        )
        val out = PcmDownsamplerTo16kMono().stereo48kToMono16kLe(stereo, stereo.size)
        assertEquals(4, out.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2000.toShort(), bb.short)
        assertEquals((-1000).toShort(), bb.short)
    }

    @Test
    fun liveInterpret2ConfigRedactsSecretsReusesSharedKeyAndDecodesLegacyJson() {
        val cfg = LiveInterpret2Config(apiKey = "super-secret-single-key")
        assertTrue(cfg.isConfigured())
        assertFalse(cfg.toString().contains("super-secret-single-key"))
        assertTrue(cfg.toString().contains("<redacted>"))

        // 留空专属 Key 时自动复用「03 · 豆包语音服务」API Key
        val sharedSettings = PhantomSettings(
            doubaoAsr = DoubaoEndpointConfig(apiKey = "shared-doubao-key"),
            translationEngine = TranslationEngineType.LIVE_INTERPRET_2,
            liveInterpret2 = LiveInterpret2Config(apiKey = ""),
        )
        assertTrue(sharedSettings.isActiveTranslationConfigured())
        assertEquals("shared-doubao-key", sharedSettings.effectiveLiveInterpret2Config().apiKey)

        // 填写专属 Key 时优先使用专属 Key
        val overrideSettings = sharedSettings.copy(liveInterpret2 = cfg)
        assertEquals("super-secret-single-key", overrideSettings.effectiveLiveInterpret2Config().apiKey)

        // 向下兼容旧版含 appKey / accessKey / resourceId 的持久化 JSON
        val json = Json { ignoreUnknownKeys = true }
        val legacy = """{"appKey":"old","accessKey":"old-tok","resourceId":"volc.service_type.10053","denoise":true}"""
        val decoded = json.decodeFromString<LiveInterpret2Config>(legacy)
        assertEquals("", decoded.apiKey)
        assertTrue(decoded.denoise)

        assertEquals("en" to "zh", TranslationLanguages.reversePairForRemote("zh", "en", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("en" to "zh", TranslationLanguages.reversePairForRemote("auto", "en", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("zh" to "en", TranslationLanguages.reversePairForRemote("auto", "zh", TranslationEngineType.LIVE_INTERPRET_2))
        // 方舟引擎下行发挥多语大模型 ASR + auto 自动识别优势，通吃多国老外混排
        assertEquals("auto" to "zh", TranslationLanguages.reversePairForRemote("zh", "en", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("auto" to "zh", TranslationLanguages.reversePairForRemote("zh", "ja", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("auto" to "en", TranslationLanguages.reversePairForRemote("en", "zh", TranslationEngineType.ARK_SEED_TRANSLATION))
        // 独立听对方语种解析：方舟完整保留 auto 或手动指定；同传 2.0 支持 auto->zh/en 中英混排自动识别，其他目标语回落具体源语种
        assertEquals("auto" to "zh", TranslationLanguages.resolveRemotePair("auto", "zh", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("ja" to "zh", TranslationLanguages.resolveRemotePair("ja", "zh", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("auto" to "zh", TranslationLanguages.resolveRemotePair("auto", "zh", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("auto" to "en", TranslationLanguages.resolveRemotePair("auto", "en", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("zh" to "ja", TranslationLanguages.resolveRemotePair("auto", "ja", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("ko" to "zh", TranslationLanguages.resolveRemotePair("ko", "zh", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("auto", TranslationLanguages.resolveAst2Source("auto", "zh"))
        assertEquals("auto", TranslationLanguages.resolveAst2Source("auto", "en"))
        assertEquals("zh", TranslationLanguages.resolveAst2Source("auto", "ja"))
        assertEquals("zh", TranslationLanguages.resolveConcreteSource("auto", "en"))
        assertEquals("en", TranslationLanguages.resolveConcreteSource("auto", "zh"))
    }

    @Test
    fun ast2AudioDecoderConvertsFloat32LeToPcm16LeAndDetectsInt16Passthrough() {
        // 1. 构造含前导静音 + 真实正弦波 + 过载限幅的 24kHz IEEE 754 float32le 音频
        val sampleCount = 128
        val floatBuf = ByteBuffer.allocate(sampleCount * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val f = when {
                i < 16 -> 0.0f
                i == 16 -> 0.5f
                i == 17 -> -0.5f
                i == 18 -> 1.5f // 测试安全限幅至 1.0f
                else -> (kotlin.math.sin(i * 0.2) * 0.4).toFloat()
            }
            floatBuf.putFloat(f)
        }
        val (pcmOut, encFloat) = VolcLiveInterpret2Engine.decodeAst2AudioToPcm16Le(floatBuf.array())
        assertEquals("float32le", encFloat)
        assertEquals(sampleCount * 2, pcmOut.size)
        val outShorts = ByteBuffer.wrap(pcmOut).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.toShort(), outShorts.getShort(0))
        assertEquals(16384.toShort(), outShorts.getShort(16 * 2))
        assertEquals((-16383).toShort(), outShorts.getShort(17 * 2))
        assertEquals(32767.toShort(), outShorts.getShort(18 * 2))

        // 2. 构造标准 16-bit 整型正弦波 PCM16LE，验证格式自检能准确识别并无损直通
        val intBuf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val s = (kotlin.math.sin(i * 0.25) * 14000.0).toInt().toShort()
            intBuf.putShort(s)
        }
        val rawInt16 = intBuf.array()
        val (passOut, encInt) = VolcLiveInterpret2Engine.decodeAst2AudioToPcm16Le(rawInt16)
        assertEquals("int16le", encInt)
        assertArrayEquals(rawInt16, passOut)
    }

    @Test
    fun ast2LanguagePairConstraintAndStreamingChunkDecoderWork() {
        // 同传 2.0 必须包含中文或英语，且源/目标不可相同；仅 auto->zh/en 允许保留 auto，其他目标语自动推导具体源语种
        assertEquals("zh" to "ko", TranslationLanguages.enforceAst2Pair("ja", "ko", preferKeepSource = false))
        assertEquals("ja" to "zh", TranslationLanguages.enforceAst2Pair("ja", "ko", preferKeepSource = true))
        assertEquals("auto" to "zh", TranslationLanguages.enforceAst2Pair("auto", "zh", preferKeepSource = false))
        assertEquals("auto" to "en", TranslationLanguages.enforceAst2Pair("auto", "en", preferKeepSource = false))
        assertEquals("zh" to "ja", TranslationLanguages.enforceAst2Pair("auto", "ja", preferKeepSource = false))
        assertEquals("zh" to "ja", TranslationLanguages.resolveOutgoingPair("ko", "ja", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("ko" to "ja", TranslationLanguages.resolveOutgoingPair("ko", "ja", TranslationEngineType.ARK_SEED_TRANSLATION))
        assertEquals("zh" to "ko", TranslationLanguages.resolveRemotePair("ja", "ko", TranslationEngineType.LIVE_INTERPRET_2))
        assertEquals("ja" to "ko", TranslationLanguages.resolveRemotePair("ja", "ko", TranslationEngineType.ARK_SEED_TRANSLATION))

        // 流式分片解码：全零前导静音返回 silent，首块真实 float32 锁存 float32le，后续分片直转
        val zeroLead = ByteArray(64)
        val (zeroOut, zeroEnc) = VolcLiveInterpret2Engine.decodeAst2StreamChunk(zeroLead, lockedEncoding = null)
        assertEquals("silent", zeroEnc)
        assertEquals(32, zeroOut.size)

        val floatChunk = ByteBuffer.allocate(32 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until 32) putFloat((kotlin.math.sin(i * 0.3) * 0.5).toFloat())
        }.array()
        val (firstOut, firstEnc) = VolcLiveInterpret2Engine.decodeAst2StreamChunk(floatChunk, lockedEncoding = null)
        assertEquals("float32le", firstEnc)
        assertEquals(64, firstOut.size)
        val (nextOut, nextEnc) = VolcLiveInterpret2Engine.decodeAst2StreamChunk(floatChunk, lockedEncoding = firstEnc)
        assertEquals("float32le", nextEnc)
        assertArrayEquals(firstOut, nextOut)
    }

    private fun buildMockResponse(
        sessionId: String,
        statusCode: Int,
        message: String,
        event: Int,
        data: ByteArray = ByteArray(0),
        text: String = "",
    ): ByteArray {
        val meta = ByteArrayOutputStream()
        writeStr(meta, 1, sessionId)
        writeVarint(meta, 3, statusCode.toLong())
        if (message.isNotEmpty()) writeStr(meta, 4, message)

        val out = ByteArrayOutputStream()
        writeBytes(out, 1, meta.toByteArray())
        writeVarint(out, 2, event.toLong())
        if (data.isNotEmpty()) writeBytes(out, 3, data)
        if (text.isNotEmpty()) writeStr(out, 4, text)
        return out.toByteArray()
    }

    private fun writeVarint(out: ByteArrayOutputStream, field: Int, value: Long) {
        writeRawVarint(out, ((field shl 3) or 0).toLong())
        writeRawVarint(out, value)
    }

    private fun writeStr(out: ByteArrayOutputStream, field: Int, s: String) {
        writeBytes(out, field, s.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
        writeRawVarint(out, ((field shl 3) or 2).toLong())
        writeRawVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeRawVarint(out: ByteArrayOutputStream, raw: Long) {
        var v = raw
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }
}
