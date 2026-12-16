package com.phantomvoice.app.translation

import android.util.Log
import com.phantomvoice.app.data.LiveInterpret2Config
import com.phantomvoice.app.doubao.DoubaoHttp
import com.phantomvoice.app.doubao.safeWebSocketCloseCode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * 火山引擎豆包同声传译 2.0（Seed LiveInterpret 2.0, `ast/v2/translate`）纯 Kotlin Protobuf 编解码器。
 * 严格遵循官方 `events.proto` / `rpcmeta.proto` / `au_base.proto` / `ast_service.proto` 字段编号，零外部 Protobuf 依赖。
 */
object Ast2ProtobufCodec {
    // Client -> Server events
    const val EVENT_START_SESSION = 100
    const val EVENT_CANCEL_SESSION = 101
    const val EVENT_FINISH_SESSION = 102
    const val EVENT_TASK_REQUEST = 200

    // Server -> Client events
    const val EVENT_SESSION_STARTED = 150
    const val EVENT_SESSION_CANCELED = 151
    const val EVENT_SESSION_FINISHED = 152
    const val EVENT_SESSION_FAILED = 153
    const val EVENT_TTS_SENTENCE_START = 350
    const val EVENT_TTS_SENTENCE_END = 351
    const val EVENT_TTS_RESPONSE = 352
    const val EVENT_SOURCE_SUBTITLE_START = 650
    const val EVENT_SOURCE_SUBTITLE_RESPONSE = 651
    const val EVENT_SOURCE_SUBTITLE_END = 652
    const val EVENT_TRANSLATION_SUBTITLE_START = 653
    const val EVENT_TRANSLATION_SUBTITLE_RESPONSE = 654
    const val EVENT_TRANSLATION_SUBTITLE_END = 655

    data class DecodedResponse(
        val sessionId: String = "",
        val sequence: Int = 0,
        val statusCode: Int = 0,
        val message: String = "",
        val event: Int = 0,
        val data: ByteArray = ByteArray(0),
        val text: String = "",
        val startTimeMs: Int = 0,
        val endTimeMs: Int = 0,
    ) {
        val isError: Boolean
            get() = event == EVENT_SESSION_FAILED || (statusCode != 0 && statusCode != 20000000)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedResponse) return false
            return sessionId == other.sessionId &&
                sequence == other.sequence &&
                statusCode == other.statusCode &&
                message == other.message &&
                event == other.event &&
                data.contentEquals(other.data) &&
                text == other.text &&
                startTimeMs == other.startTimeMs &&
                endTimeMs == other.endTimeMs
        }

        override fun hashCode(): Int {
            var result = sessionId.hashCode()
            result = 31 * result + sequence
            result = 31 * result + statusCode
            result = 31 * result + message.hashCode()
            result = 31 * result + event
            result = 31 * result + data.contentHashCode()
            result = 31 * result + text.hashCode()
            result = 31 * result + startTimeMs
            result = 31 * result + endTimeMs
            return result
        }
    }

    fun encodeStartSession(
        sessionId: String,
        uid: String,
        mode: String,
        sourceLang: String,
        targetLang: String,
        denoise: Boolean,
        speakerId: String = "",
    ): ByteArray {
        val out = ByteArrayOutputStream(192)
        // 1: request_meta (SessionID = field 6)
        writeSubmessage(out, 1) { meta ->
            writeString(meta, 6, sessionId)
        }
        // 2: event = StartSession (100)
        writeVarintField(out, 2, EVENT_START_SESSION.toLong())
        // 3: user (uid = field 1, did = field 2)
        writeSubmessage(out, 3) { user ->
            writeString(user, 1, uid)
            writeString(user, 2, uid)
        }
        // 4: source_audio (format="wav", rate=16000, bits=16, channel=1)
        writeSubmessage(out, 4) { src ->
            writeString(src, 4, "wav")
            writeVarintField(src, 7, 16_000L)
            writeVarintField(src, 8, 16L)
            writeVarintField(src, 9, 1L)
        }
        // 5: target_audio (format="pcm", rate=24000) — s2s 模式启用（官方 24kHz PCM 默认返回 32-bit float 小端）
        if (mode == "s2s") {
            writeSubmessage(out, 5) { dst ->
                writeString(dst, 4, "pcm")
                writeVarintField(dst, 7, 24_000L)
            }
        }
        // 6: request (mode, source_language, target_language, optional speaker_id)
        writeSubmessage(out, 6) { req ->
            writeString(req, 1, mode)
            writeString(req, 2, sourceLang)
            writeString(req, 3, targetLang)
            if (speakerId.isNotBlank()) {
                writeString(req, 4, speakerId.trim())
            }
        }
        // 7: denoise (bool)
        if (denoise) {
            writeVarintField(out, 7, 1L)
        }
        return out.toByteArray()
    }

    fun encodeTaskRequest(
        sessionId: String,
        pcm16kChunk: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(pcm16kChunk.size + 64)
        writeSubmessage(out, 1) { meta ->
            writeString(meta, 6, sessionId)
        }
        writeVarintField(out, 2, EVENT_TASK_REQUEST.toLong())
        writeSubmessage(out, 4) { src ->
            writeBytes(src, 14, pcm16kChunk)
        }
        return out.toByteArray()
    }

    fun encodeFinishSession(sessionId: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeSubmessage(out, 1) { meta ->
            writeString(meta, 6, sessionId)
        }
        writeVarintField(out, 2, EVENT_FINISH_SESSION.toLong())
        return out.toByteArray()
    }

    fun encodeCancelSession(sessionId: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeSubmessage(out, 1) { meta ->
            writeString(meta, 6, sessionId)
        }
        writeVarintField(out, 2, EVENT_CANCEL_SESSION.toLong())
        return out.toByteArray()
    }

    fun decodeResponse(bytes: ByteArray): DecodedResponse {
        var sessionId = ""
        var sequence = 0
        var statusCode = 0
        var message = ""
        var event = 0
        var data = ByteArray(0)
        var text = ""
        var startTimeMs = 0
        var endTimeMs = 0

        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.eof()) {
            val tag = reader.readVarint().toInt()
            if (tag == 0) break
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07
            when (fieldNum) {
                1 -> if (wireType == WIRE_LEN) {
                    val sub = reader.readBytes()
                    val mr = ProtoReader(sub, 0, sub.size)
                    while (!mr.eof()) {
                        val mTag = mr.readVarint().toInt()
                        if (mTag == 0) break
                        val mField = mTag ushr 3
                        val mWire = mTag and 0x07
                        when (mField) {
                            1 -> if (mWire == WIRE_LEN) sessionId = mr.readString() else mr.skip(mWire)
                            2 -> if (mWire == WIRE_VARINT) sequence = mr.readVarint().toInt() else mr.skip(mWire)
                            3 -> if (mWire == WIRE_VARINT) statusCode = mr.readVarint().toInt() else mr.skip(mWire)
                            4 -> if (mWire == WIRE_LEN) message = mr.readString() else mr.skip(mWire)
                            else -> mr.skip(mWire)
                        }
                    }
                } else {
                    reader.skip(wireType)
                }
                2 -> if (wireType == WIRE_VARINT) event = reader.readVarint().toInt() else reader.skip(wireType)
                3 -> if (wireType == WIRE_LEN) data = reader.readBytes() else reader.skip(wireType)
                4 -> if (wireType == WIRE_LEN) text = reader.readString() else reader.skip(wireType)
                5 -> if (wireType == WIRE_VARINT) startTimeMs = reader.readVarint().toInt() else reader.skip(wireType)
                6 -> if (wireType == WIRE_VARINT) endTimeMs = reader.readVarint().toInt() else reader.skip(wireType)
                else -> reader.skip(wireType)
            }
        }
        return DecodedResponse(
            sessionId = sessionId,
            sequence = sequence,
            statusCode = statusCode,
            message = message,
            event = event,
            data = data,
            text = text,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
        )
    }

    private const val WIRE_VARINT = 0
    private const val WIRE_64 = 1
    private const val WIRE_LEN = 2
    private const val WIRE_32 = 5

    private fun writeTag(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
        writeRawVarint(out, ((fieldNumber shl 3) or wireType).toLong())
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeTag(out, fieldNumber, WIRE_VARINT)
        writeRawVarint(out, value)
    }

    private fun writeString(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        writeBytes(out, fieldNumber, value.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(out: ByteArrayOutputStream, fieldNumber: Int, bytes: ByteArray) {
        writeTag(out, fieldNumber, WIRE_LEN)
        writeRawVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private inline fun writeSubmessage(out: ByteArrayOutputStream, fieldNumber: Int, block: (ByteArrayOutputStream) -> Unit) {
        val sub = ByteArrayOutputStream(64)
        block(sub)
        val payload = sub.toByteArray()
        writeBytes(out, fieldNumber, payload)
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

    private class ProtoReader(
        private val buf: ByteArray,
        private var pos: Int,
        private val limit: Int,
    ) {
        fun eof(): Boolean = pos >= limit

        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < limit && shift < 64) {
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun readBytes(): ByteArray {
            val len = readVarint().toInt().coerceAtLeast(0)
            val safeLen = minOf(len, (limit - pos).coerceAtLeast(0))
            val copy = buf.copyOfRange(pos, pos + safeLen)
            pos += safeLen
            return copy
        }

        fun readString(): String = readBytes().toString(Charsets.UTF_8)

        fun skip(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_64 -> pos = minOf(pos + 8, limit)
                WIRE_LEN -> {
                    val len = readVarint().toInt().coerceAtLeast(0)
                    val step = minOf(len, (limit - pos).coerceAtLeast(0))
                    pos += step
                }
                WIRE_32 -> pos = minOf(pos + 4, limit)
                else -> pos = limit
            }
        }
    }
}

/**
 * 火山引擎豆包同声传译 2.0（Seed LiveInterpret 2.0）端到端语音同传客户端：
 * - 单 WebSocket 直出源语字幕、译文字幕与零样本复刻译文 24kHz PCM 语音；
 * - 严格在 `TTSSentenceStart (350)` .. `TTSSentenceEnd (351)` 之间攒齐整句 PCM 后再回调，
 *   与 `VoiceChangerPipeline` 的 40ms 节拍注入无缝衔接，保证对方端 100% 丝滑零卡顿；
 * - 支持 `mode = "s2s"`（发声模式）与 `mode = "s2t"`（听对方纯字幕模式，零语音合成开销）。
 */
class VolcLiveInterpret2Engine(
    private val httpClient: OkHttpClient = defaultClient,
    private val configProvider: () -> LiveInterpret2Config,
) : RealtimeSpeechTranslationEngine {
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
        val cfg = configProvider()
        if (!cfg.isConfigured()) {
            throw IllegalStateException("请先在「设置 → 豆包语音服务」或「翻译引擎 → 同声传译 2.0」填入火山引擎 API Key")
        }

        val resolvedTarget = TranslationLanguages.normalizeTarget(targetLang)
        val resolvedSource = TranslationLanguages.resolveAst2Source(sourceLang, resolvedTarget)
        val validZhEn = resolvedSource == "zh" || resolvedSource == "en" ||
            resolvedTarget == "zh" || resolvedTarget == "en"
        if (!validZhEn) {
            throw IllegalArgumentException("同声传译 2.0 要求源语种或目标语种至少包含中文或英语；其他语种互译请切换「方舟翻译 + 3.0 声线」")
        }
        val sessionId = UUID.randomUUID().toString()
        val connectId = UUID.randomUUID().toString()
        val effectiveMode = if (mode == "s2t") "s2t" else "s2s"

        val sessionStarted = CompletableDeferred<Unit>()
        // 使用 UNLIMITED 防止上层保序 await 期间突发音频分片溢出丢弃 SENTENCE_END / SESSION_FINISHED 控制帧
        val inbound = Channel<Ast2ProtobufCodec.DecodedResponse>(capacity = Channel.UNLIMITED)
        val failure = CompletableDeferred<Throwable>()

        val wsRequest = buildHandshakeRequest(cfg, connectId)
        val ws = httpClient.newWebSocket(
            wsRequest,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val startPayload = Ast2ProtobufCodec.encodeStartSession(
                        sessionId = sessionId,
                        uid = "phantomvoice",
                        mode = effectiveMode,
                        sourceLang = resolvedSource,
                        targetLang = resolvedTarget,
                        denoise = cfg.denoise,
                    )
                    webSocket.send(startPayload.toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = runCatching {
                        Ast2ProtobufCodec.decodeResponse(bytes.toByteArray())
                    }.getOrElse { t ->
                        val err = IllegalStateException("同声传译 2.0 响应帧解析失败：${t.message}", t)
                        sessionStarted.completeExceptionally(err)
                        failure.complete(err)
                        inbound.close(err)
                        return
                    }
                    if (decoded.event == Ast2ProtobufCodec.EVENT_SESSION_STARTED) {
                        sessionStarted.complete(Unit)
                    } else if (decoded.isError && !sessionStarted.isCompleted) {
                        val msg = decoded.message.ifBlank { "状态码 ${decoded.statusCode}" }
                        sessionStarted.completeExceptionally(IllegalStateException("同声传译 2.0 拒绝请求：$msg"))
                    }
                    inbound.trySend(decoded)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = response?.let { "HTTP ${it.code} ${it.message}" } ?: (t.message ?: "连接失败")
                    runCatching { response?.close() }
                    val err = IllegalStateException("同声传译 2.0 连接异常：$detail", t)
                    sessionStarted.completeExceptionally(err)
                    failure.complete(err)
                    inbound.close(err)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(safeWebSocketCloseCode(code), null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!sessionStarted.isCompleted) {
                        val detail = reason.ifBlank { "code=$code" }
                        sessionStarted.completeExceptionally(IllegalStateException("同声传译 2.0 握手前连接已关闭（$detail）"))
                    }
                    inbound.close()
                }
            },
        )

        try {
            withTimeout(SESSION_MAX_MS) {
                coroutineScope {
                    withTimeout(HANDSHAKE_TIMEOUT_MS) {
                        sessionStarted.await()
                    }
                    Log.i(TAG, "AST2_SESSION_STARTED mode=$effectiveMode $resolvedSource->$resolvedTarget")

                    val finishSent = CompletableDeferred<Unit>()
                    val abortedByBackpressure = java.util.concurrent.atomic.AtomicBoolean(false)
                    val sendJob: Job = launch(Dispatchers.IO) {
                        val batch = ByteArrayOutputStream(CHUNK_BYTES_80MS * 2)
                        var canceled = false
                        var skipFinish = false
                        try {
                            for (frame in audioFrames16k) {
                                if (frame.isEmpty()) continue
                                batch.write(frame)
                                if (batch.size() >= CHUNK_BYTES_80MS) {
                                    if (ws.queueSize() > MAX_WS_QUEUE_BYTES) {
                                        abortedByBackpressure.set(true)
                                        skipFinish = true
                                        batch.reset()
                                        val err = IllegalStateException("同声传译 2.0 网络发送队列拥塞，请检查网络连接")
                                        failure.complete(err)
                                        inbound.close(err)
                                        break
                                    }
                                    val packet = Ast2ProtobufCodec.encodeTaskRequest(sessionId, batch.toByteArray())
                                    batch.reset()
                                    if (!ws.send(packet.toByteString())) {
                                        skipFinish = true
                                        break
                                    }
                                }
                            }
                            if (!skipFinish && batch.size() > 0) {
                                val packet = Ast2ProtobufCodec.encodeTaskRequest(sessionId, batch.toByteArray())
                                batch.reset()
                                ws.send(packet.toByteString())
                            }
                        } catch (ce: CancellationException) {
                            canceled = true
                            throw ce
                        } finally {
                            if (!skipFinish) {
                                runCatching {
                                    val endPacket = if (canceled) {
                                        Ast2ProtobufCodec.encodeCancelSession(sessionId)
                                    } else {
                                        Ast2ProtobufCodec.encodeFinishSession(sessionId)
                                    }
                                    ws.send(endPacket.toByteString())
                                }
                            }
                            finishSent.complete(Unit)
                        }
                    }

                    // 尾包收尾看门狗：音频发完并发送 FinishSession 后最多等 6s，防止半开断流或服务端漏发结束帧永久挂死
                    val postFinishWatchdog: Job = launch {
                        finishSent.await()
                        delay(POST_FINISH_TIMEOUT_MS)
                        Log.w(TAG, "AST2 post-finish timeout (${POST_FINISH_TIMEOUT_MS}ms), closing inbound cleanly")
                        inbound.close()
                    }

                    var currentSource = ""
                    var currentTrans = ""
                    val sentenceRawBuf = ByteArrayOutputStream(192 * 1024)
                    var lockedEncoding: String? = null
                    var sentenceRawRemainder = ByteArray(0)
                    var sentenceStreamingPromoted = false

                    var sentenceHasEmittedAudio = false

                    fun emitDecodedChunk(raw: ByteArray, finalFlush: Boolean) {
                        if (raw.isEmpty() && sentenceRawRemainder.isEmpty()) return
                        val combined = if (sentenceRawRemainder.isNotEmpty()) {
                            ByteArray(sentenceRawRemainder.size + raw.size).also {
                                System.arraycopy(sentenceRawRemainder, 0, it, 0, sentenceRawRemainder.size)
                                System.arraycopy(raw, 0, it, sentenceRawRemainder.size, raw.size)
                                sentenceRawRemainder = ByteArray(0)
                            }
                        } else {
                            raw
                        }
                        val unit = if (lockedEncoding == "int16le") 2 else 4
                        val mask = (unit - 1).inv()
                        val alignedLen = if (finalFlush) {
                            combined.size and mask
                        } else {
                            val aligned = combined.size and mask
                            if (aligned < combined.size) {
                                sentenceRawRemainder = combined.copyOfRange(aligned, combined.size)
                            }
                            aligned
                        }
                        if (alignedLen < unit) return
                        val slice = if (alignedLen == combined.size) combined else combined.copyOf(alignedLen)
                        val (pcm16, detected) = decodeAst2StreamChunk(slice, lockedEncoding)
                        if (lockedEncoding == null && detected != "empty" && detected != "silent") {
                            lockedEncoding = detected
                        }
                        if (pcm16.isNotEmpty()) {
                            sentenceHasEmittedAudio = true
                            onTranslatedAudio24k(pcm16)
                        }
                    }

                    fun flushSentenceAudio() {
                        val hasPending = sentenceRawBuf.size() > 0 || sentenceRawRemainder.isNotEmpty()
                        if (hasPending) {
                            val raw = sentenceRawBuf.toByteArray()
                            sentenceRawBuf.reset()
                            if (streamAudioChunks || sentenceStreamingPromoted) {
                                emitDecodedChunk(raw, finalFlush = true)
                                sentenceRawRemainder = ByteArray(0)
                            } else {
                                val (pcm16, detectedEncoding) = decodeAst2AudioToPcm16Le(raw)
                                Log.i(
                                    TAG,
                                    "AST2_TTS_SENTENCE rawBytes=${raw.size} encoding=$detectedEncoding outPcm16Bytes=${pcm16.size}",
                                )
                                if (pcm16.isNotEmpty()) {
                                    sentenceHasEmittedAudio = true
                                    onTranslatedAudio24k(pcm16)
                                }
                            }
                        }
                        sentenceStreamingPromoted = false
                        lockedEncoding = null
                        sentenceRawRemainder = ByteArray(0)
                        if (sentenceHasEmittedAudio) {
                            sentenceHasEmittedAudio = false
                            onTranslatedAudioSentenceEnd()
                        }
                    }

                    try {
                        for (resp in inbound) {
                            if (resp.isError) {
                                val msg = resp.message.ifBlank { "状态码 ${resp.statusCode}" }
                                throw IllegalStateException("同声传译 2.0 拒绝请求：$msg")
                            }
                            when (resp.event) {
                                Ast2ProtobufCodec.EVENT_SOURCE_SUBTITLE_START -> {
                                    currentSource = ""
                                }
                                Ast2ProtobufCodec.EVENT_SOURCE_SUBTITLE_RESPONSE -> {
                                    val piece = resp.text
                                    if (piece.isNotEmpty()) {
                                        currentSource = mergeSubtitlePiece(currentSource, piece)
                                        onSourceSubtitle(currentSource.trim())
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_SOURCE_SUBTITLE_END -> {
                                    val finalSrc = resp.text.trim().ifEmpty { currentSource.trim() }
                                    if (finalSrc.isNotEmpty()) {
                                        currentSource = finalSrc
                                        onSourceSubtitle(finalSrc)
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_TRANSLATION_SUBTITLE_START -> {
                                    currentTrans = ""
                                }
                                Ast2ProtobufCodec.EVENT_TRANSLATION_SUBTITLE_RESPONSE -> {
                                    val piece = resp.text
                                    if (piece.isNotEmpty()) {
                                        currentTrans = mergeSubtitlePiece(currentTrans, piece)
                                        onTranslatedSubtitle(currentTrans.trim())
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_TRANSLATION_SUBTITLE_END -> {
                                    val finalTrans = resp.text.trim().ifEmpty { currentTrans.trim() }
                                    if (finalTrans.isNotEmpty()) {
                                        currentTrans = finalTrans
                                        onTranslatedSubtitle(finalTrans)
                                    }
                                    if (mode == "s2t") {
                                        onTranslatedAudioSentenceEnd()
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_TTS_SENTENCE_START -> {
                                    if (sentenceRawBuf.size() > 0 || sentenceRawRemainder.isNotEmpty() || sentenceHasEmittedAudio) {
                                        flushSentenceAudio()
                                    } else {
                                        sentenceRawBuf.reset()
                                        sentenceRawRemainder = ByteArray(0)
                                        sentenceStreamingPromoted = false
                                        lockedEncoding = null
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_TTS_RESPONSE -> {
                                    if (resp.data.isNotEmpty()) {
                                        if (streamAudioChunks || sentenceStreamingPromoted) {
                                            sentenceRawBuf.write(resp.data)
                                            if (sentenceRawBuf.size() >= STREAM_CHUNK_MIN_RAW_BYTES) {
                                                val chunk = sentenceRawBuf.toByteArray()
                                                sentenceRawBuf.reset()
                                                emitDecodedChunk(chunk, finalFlush = false)
                                            }
                                        } else {
                                            sentenceRawBuf.write(resp.data)
                                            // 有界整句 + 高水位平滑转流式：
                                            // - 常规短/中句（≤ 2.4s）在 SENTENCE_END 整句一次解码，100% 零句内卡顿；
                                            // - 长句/连说攒满 2.4s 安全垫即自动切入流式接续，既吸收语序停顿不卡，又把长句等待锁在 ~2.4s 内且绝不截断后半句。
                                            if (sentenceRawBuf.size() >= HIGH_WATERMARK_RAW_BYTES) {
                                                sentenceStreamingPromoted = true
                                                val initialBuffered = sentenceRawBuf.toByteArray()
                                                sentenceRawBuf.reset()
                                                Log.i(TAG, "AST2_HIGH_WATERMARK_PROMOTE rawBytes=${initialBuffered.size}")
                                                emitDecodedChunk(initialBuffered, finalFlush = false)
                                            }
                                        }
                                    }
                                }
                                Ast2ProtobufCodec.EVENT_TTS_SENTENCE_END -> {
                                    flushSentenceAudio()
                                }
                                Ast2ProtobufCodec.EVENT_SESSION_FINISHED,
                                Ast2ProtobufCodec.EVENT_SESSION_CANCELED,
                                -> {
                                    flushSentenceAudio()
                                    break
                                }
                            }
                        }
                        flushSentenceAudio()
                        if (failure.isCompleted) {
                            throw failure.await()
                        }
                    } finally {
                        postFinishWatchdog.cancel()
                        sendJob.cancel()
                        if (abortedByBackpressure.get()) {
                            runCatching { ws.cancel() }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            if (failure.isCompleted) {
                runCatching { ws.cancel() }
            } else {
                runCatching { ws.close(1000, "done") }
            }
        }
    }

    /**
     * 快速连通性验证：完成 WebSocket 鉴权 + `StartSession` -> `SessionStarted (150)` 握手并立即优雅关闭，零音频计费。
     */
    suspend fun testConnection(config: LiveInterpret2Config): Long {
        if (!config.isConfigured()) {
            throw IllegalStateException("请先在「豆包语音服务」或「同声传译 2.0」填写火山引擎 API Key")
        }
        val startedAt = System.currentTimeMillis()
        val sessionId = UUID.randomUUID().toString()
        val connectId = UUID.randomUUID().toString()
        val ready = CompletableDeferred<Unit>()
        val ws = httpClient.newWebSocket(
            buildHandshakeRequest(config, connectId),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val startPayload = Ast2ProtobufCodec.encodeStartSession(
                        sessionId = sessionId,
                        uid = "phantomvoice_probe",
                        mode = "s2t",
                        sourceLang = "zh",
                        targetLang = "en",
                        denoise = false,
                    )
                    webSocket.send(startPayload.toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = runCatching {
                        Ast2ProtobufCodec.decodeResponse(bytes.toByteArray())
                    }.getOrElse { t ->
                        ready.completeExceptionally(IllegalStateException("同声传译 2.0 响应帧解析失败：${t.message}", t))
                        return
                    }
                    when {
                        decoded.event == Ast2ProtobufCodec.EVENT_SESSION_STARTED -> {
                            ready.complete(Unit)
                            webSocket.send(Ast2ProtobufCodec.encodeFinishSession(sessionId).toByteString())
                        }
                        decoded.isError -> {
                            ready.completeExceptionally(
                                IllegalStateException(decoded.message.ifBlank { "鉴权失败（状态码 ${decoded.statusCode}）" }),
                            )
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = response?.let { "HTTP ${it.code} ${it.message}" } ?: (t.message ?: "无法连接")
                    runCatching { response?.close() }
                    ready.completeExceptionally(IllegalStateException(detail, t))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(safeWebSocketCloseCode(code), null) }
                    if (!ready.isCompleted) {
                        val detail = reason.ifBlank { "code=$code" }
                        ready.completeExceptionally(IllegalStateException("同声传译 2.0 连接被服务端关闭（$detail）"))
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!ready.isCompleted) {
                        val detail = reason.ifBlank { "code=$code" }
                        ready.completeExceptionally(IllegalStateException("同声传译 2.0 握手前连接已关闭（$detail）"))
                    }
                }
            },
        )
        try {
            withTimeout(HANDSHAKE_TIMEOUT_MS) {
                ready.await()
            }
            return (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        } finally {
            runCatching { ws.close(1000, "probe_done") }
        }
    }

    private fun buildHandshakeRequest(cfg: LiveInterpret2Config, connectId: String): Request =
        Request.Builder()
            .url(cfg.baseUrl.trim().ifEmpty { LiveInterpret2Config.DEFAULT_WS_URL })
            .header("X-Api-Key", cfg.apiKey.trim())
            .header("X-Api-Resource-Id", LiveInterpret2Config.DEFAULT_RESOURCE_ID)
            .header("X-Api-Connect-Id", connectId)
            .build()

    companion object {
        private const val TAG = "PhantomVoice.AST2"
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val SESSION_MAX_MS = 75_000L
        private const val POST_FINISH_TIMEOUT_MS = 6_000L
        // 80ms @ 16kHz 16-bit mono = 2,560 bytes（与官方 AST 2.0 推荐发包步长对齐）
        private const val CHUNK_BYTES_80MS = 16_000 * 2 * 80 / 1000
        // WebSocket 写队列背压上限（与 DoubaoCodecs 对齐，防弱网堆积无声卡死）
        private const val MAX_WS_QUEUE_BYTES = 512 * 1024
        // 有界整句高水位：2.4s @ 24kHz 32-bit float mono = 230,400 bytes（短/中句整句零卡，长句达水位即平滑切流式防久等与截断）
        internal const val HIGH_WATERMARK_RAW_BYTES = 24_000 * 4 * 2_400 / 1000
        // 流式直出单块下限：160ms @ 24kHz 32-bit float = 15,360 bytes（保证编码自检样本充足且首字极速）
        private const val STREAM_CHUNK_MIN_RAW_BYTES = 24_000 * 4 * 160 / 1000

        /** 流式增量分片解码：首块非静音样本自动锁存 float32le / int16le 编码，后续分片零开销直转。 */
        internal fun decodeAst2StreamChunk(raw: ByteArray, lockedEncoding: String?): Pair<ByteArray, String> {
            if (raw.size < 4) return ByteArray(0) to "empty"
            val payload = if (lockedEncoding == null &&
                raw[0] == 'R'.code.toByte() && raw[1] == 'I'.code.toByte() &&
                raw[2] == 'F'.code.toByte() && raw[3] == 'F'.code.toByte() && raw.size > 44
            ) {
                raw.copyOfRange(44, raw.size)
            } else {
                raw
            }
            if (lockedEncoding == "float32le") {
                return float32LeToPcm16Le(payload) to "float32le"
            }
            if (lockedEncoding == "int16le") {
                val alignedLen = payload.size and 1.inv()
                val out = if (alignedLen == payload.size) payload else payload.copyOf(alignedLen)
                return out to "int16le"
            }
            val hasNonZero = payload.any { it.toInt() != 0 }
            if (!hasNonZero) {
                return float32LeToPcm16Le(payload) to "silent"
            }
            return decodeAst2AudioToPcm16Le(payload)
        }

        internal fun mergeSubtitlePiece(accumulated: String, incoming: String): String {
            if (accumulated.isEmpty()) return incoming
            if (incoming.startsWith(accumulated)) return incoming
            return accumulated + incoming
        }

        /**
         * 将火山同声传译 2.0 返回的 `target_audio` 整句字节流解码为标准 24kHz 16-bit 小端 PCM：
         * - 火山官方协议规定 `format="pcm", rate=24000` 返回 **32-bit IEEE 754 浮点小端（Float32LE，[-1.0, 1.0]）**；
         * - 同时内置格式自检兜底：若未来节点下发 16-bit 整型 `PCM16LE`，则自动识别并无损直通，杜绝任何噪声误解。
         */
        internal fun decodeAst2AudioToPcm16Le(raw: ByteArray): Pair<ByteArray, String> {
            if (raw.size < 4) return ByteArray(0) to "empty"
            // 仅作诊断提示：若意外收到 Ogg/WAV 容器头，跳过 44B WAV 头或记录
            if (raw[0] == 'R'.code.toByte() && raw[1] == 'I'.code.toByte() &&
                raw[2] == 'F'.code.toByte() && raw[3] == 'F'.code.toByte() && raw.size > 44
            ) {
                val stripped = raw.copyOfRange(44, raw.size)
                return decodeAst2AudioToPcm16Le(stripped).let { (pcm, enc) -> pcm to "wav+$enc" }
            }
            return if (looksLikeFloat32LePcm(raw)) {
                float32LeToPcm16Le(raw) to "float32le"
            } else {
                val alignedLen = raw.size and 1.inv()
                val out = if (alignedLen == raw.size) raw else raw.copyOf(alignedLen)
                out to "int16le"
            }
        }

        internal fun looksLikeFloat32LePcm(raw: ByteArray): Boolean {
            val totalWords = raw.size / 4
            if (totalWords == 0) return false
            val bb = ByteBuffer.wrap(raw, 0, totalWords * 4).order(ByteOrder.LITTLE_ENDIAN)
            var nonZero = 0
            var invalidForFloat32 = 0
            var plausibleFloat32 = 0
            // 均匀抽样最多 512 个 32-bit 样点（覆盖全句跳过前导静音）
            val step = (totalWords / 512).coerceAtLeast(1)
            var i = 0
            while (i < totalWords) {
                val bits = bb.getInt(i * 4)
                if (bits != 0) {
                    nonZero++
                    val f = java.lang.Float.intBitsToFloat(bits)
                    val mag = abs(f)
                    if (!f.isFinite() || mag > 4.0f || (mag > 0f && mag < 1e-9f)) {
                        invalidForFloat32++
                    } else if (mag <= 1.5f) {
                        plausibleFloat32++
                    }
                }
                i += step
            }
            if (nonZero == 0) return true // 全零静音按官方 24kHz float32 处理
            return invalidForFloat32 * 10 <= nonZero && plausibleFloat32 * 10 >= nonZero * 8
        }

        internal fun float32LeToPcm16Le(raw: ByteArray): ByteArray {
            val sampleCount = raw.size / 4
            if (sampleCount <= 0) return ByteArray(0)
            val src = ByteBuffer.wrap(raw, 0, sampleCount * 4).order(ByteOrder.LITTLE_ENDIAN)
            val dst = ByteArray(sampleCount * 2)
            var outIdx = 0
            for (i in 0 until sampleCount) {
                val rawF = src.getFloat(i * 4)
                val f = if (rawF.isFinite()) rawF.coerceIn(-1.0f, 1.0f) else 0f
                val s = (f * 32767.0f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                dst[outIdx++] = (s and 0xFF).toByte()
                dst[outIdx++] = ((s ushr 8) and 0xFF).toByte()
            }
            return dst
        }

        private val defaultClient: OkHttpClient by lazy {
            // 共享底层 ConnectionPool 与 Dispatcher，复用同域名 TLS 建连并减少常驻线程
            DoubaoHttp.client.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
