package com.phantomvoice.app.doubao

import com.phantomvoice.app.data.DoubaoEndpointConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

class DoubaoApiException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

object DoubaoHttp {
    const val MAX_FRAME_BYTES: Long = 2L * 1024 * 1024

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    fun normalizeWsBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/').ifEmpty { DoubaoEndpointConfig.DEFAULT_BASE_URL }
        return when {
            trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
            trimmed.startsWith("https://") -> trimmed.replaceFirst("https://", "wss://")
            trimmed.startsWith("http://") -> trimmed.replaceFirst("http://", "ws://")
            else -> "wss://$trimmed"
        }
    }

    /** 豆包语音合成 3.0 官方专用端点（默认 voice.cn-beijing.volces.com；若用户配了私有代理则沿用代理）。 */
    fun normalizeTts3WsBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val isDefault2Host = trimmed.isEmpty() ||
            trimmed.equals(DoubaoEndpointConfig.DEFAULT_BASE_URL, ignoreCase = true) ||
            trimmed.equals("wss://openspeech.bytedance.com", ignoreCase = true) ||
            trimmed.equals("openspeech.bytedance.com", ignoreCase = true)
        return normalizeWsBaseUrl(if (isDefault2Host) DoubaoEndpointConfig.DEFAULT_TTS_3_0_BASE_URL else trimmed)
    }

    /** 火山引擎豆包 V3 统一单 X-Api-Key 鉴权头。 */
    fun Request.Builder.applyDoubaoHeaders(
        config: DoubaoEndpointConfig,
        defaultResourceId: String,
    ): Request.Builder {
        return header("X-Api-Key", config.apiKey.trim())
            .header("X-Api-Resource-Id", config.resourceId.trim().ifEmpty { defaultResourceId })
            .header("X-Api-Request-Id", UUID.randomUUID().toString())
            .header("X-Api-Connect-Id", UUID.randomUUID().toString())
    }
}

class DoubaoWebSocket(request: Request) : Closeable {
    private val ready = CompletableDeferred<Unit>()
    private val openFlag = AtomicBoolean(true)
    // 扩容至 512 槽：防止豆包 TTS 3.0 合成 30~60 秒长语音条突发回包时误触 BACKPRESSURE 强断
    val messages = Channel<ByteArray>(capacity = 512)
    val isOpen: Boolean get() = openFlag.get()

    private val ws: WebSocket = DoubaoHttp.client.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ready.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            deliver(webSocket, text.toByteArray(Charsets.UTF_8))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            deliver(webSocket, bytes.toByteArray())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = runCatching { response?.body?.string()?.trim()?.take(140).orEmpty() }.getOrDefault("")
            val suffix = if (detail.isNotEmpty()) "：$detail" else ""
            val err = when (response?.code) {
                401, 403 -> DoubaoApiException("AUTH", "豆包认证或权限失败（HTTP ${response.code}），请检查 API Key 及是否开通对应版本$suffix")
                429 -> DoubaoApiException("RATE_LIMIT", "豆包请求频率受限（HTTP 429）")
                null -> DoubaoApiException("NETWORK", "豆包连接异常：${t.message ?: t.javaClass.simpleName}", t)
                else -> DoubaoApiException("HTTP_${response.code}", "豆包服务错误（HTTP ${response.code}）$suffix", t)
            }
            response?.close()
            openFlag.set(false)
            ready.completeExceptionally(err)
            messages.close(err)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            openFlag.set(false)
            runCatching { webSocket.close(safeWebSocketCloseCode(code), null) }
            messages.close()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            openFlag.set(false)
            messages.close()
        }
    })

    private fun deliver(socket: WebSocket, bytes: ByteArray) {
        if (bytes.size > DoubaoHttp.MAX_FRAME_BYTES || !messages.trySend(bytes).isSuccess) {
            openFlag.set(false)
            val err = DoubaoApiException("BACKPRESSURE", "豆包下行帧积压，已断开重连")
            messages.close(err)
            socket.cancel()
        }
    }

    suspend fun awaitReady(timeoutMs: Long = 15_000L) = withTimeout(timeoutMs) { ready.await() }

    fun sendBinary(bytes: ByteArray) {
        if (ws.queueSize() > 512 * 1024) {
            throw DoubaoApiException("SEND_BACKPRESSURE", "网络上传拥塞，请检查网络连接")
        }
        val ok = ws.send(bytes.toByteString())
        if (!ok) {
            throw DoubaoApiException("SEND_CLOSED", "豆包语音连接已关闭")
        }
        if (ws.queueSize() > 512 * 1024) {
            throw DoubaoApiException("SEND_BACKPRESSURE", "网络上传拥塞，请检查网络连接")
        }
    }

    /**
     * 流式音频发包：仅当真实写队列积压超过 512KB 时抛 [SEND_BACKPRESSURE]；
     * 若底层连接已被服务端主动关闭（`ws.send == false`），返回 `false` 供发送协程优雅退出，
     * 避免抢先取消接收循环并掩盖服务端下发的真实业务错误码帧。
     */
    fun trySendBinary(bytes: ByteArray): Boolean {
        if (ws.queueSize() > 512 * 1024) {
            throw DoubaoApiException("SEND_BACKPRESSURE", "网络上传拥塞，请检查网络连接")
        }
        val ok = ws.send(bytes.toByteString())
        if (!ok) return false
        if (ws.queueSize() > 512 * 1024) {
            throw DoubaoApiException("SEND_BACKPRESSURE", "网络上传拥塞，请检查网络连接")
        }
        return true
    }

    fun sendText(text: String) {
        val ok = ws.send(text)
        if (!ok || ws.queueSize() > 512 * 1024) {
            throw DoubaoApiException("SEND_BACKPRESSURE", "网络上传拥塞，请检查网络连接")
        }
    }

    override fun close() {
        openFlag.set(false)
        ws.cancel()
        ready.cancel()
        messages.close(java.io.EOFException("WebSocket closed"))
    }
}

/** 豆包大模型流式 ASR 二进制帧编解码（与大肥鱼协议一致）。 */
object DoubaoAsrCodec {
    data class DecodedResult(
        val body: JSONObject,
        val isFinal: Boolean,
    )

    fun configuration(body: JSONObject): ByteArray =
        encode(type = 1, flags = 0, serialization = 1, payload = body.toString().toByteArray(Charsets.UTF_8))

    fun audio(pcmBytes: ByteArray, isFinal: Boolean): ByteArray =
        encode(type = 2, flags = if (isFinal) 2 else 0, serialization = 0, payload = pcmBytes)

    private fun encode(type: Int, flags: Int, serialization: Int, payload: ByteArray): ByteArray {
        val compressed = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(payload) }
        }.toByteArray()
        return ByteBuffer.allocate(8 + compressed.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(0x11.toByte())
            .put(((type shl 4) or flags).toByte())
            .put(((serialization shl 4) or 1).toByte())
            .put(0)
            .putInt(compressed.size)
            .put(compressed)
            .array()
    }

    fun decode(bytes: ByteArray): DecodedResult {
        fun invalid(): Nothing = throw DoubaoApiException("ASR_PROTOCOL", "豆包识别返回无效协议帧")
        if (bytes.size < 8 || bytes.size > DoubaoHttp.MAX_FRAME_BYTES) invalid()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val ver = buf.get().toInt() and 0xFF
        val typeFlags = buf.get().toInt() and 0xFF
        val encoding = buf.get().toInt() and 0xFF
        val headerSize = (ver and 0x0F) * 4
        if (ver shr 4 != 1 || headerSize < 4 || headerSize > bytes.size - 4) invalid()
        buf.position(headerSize)
        val type = typeFlags shr 4
        val flags = typeFlags and 0x0F
        if (type == 15) {
            if (buf.remaining() < 8) invalid()
            val errCode = buf.int
            throw DoubaoApiException("ASR_ERR_$errCode", "豆包识别服务报错（错误码 $errCode）")
        }
        if (type != 9 || (encoding shr 4) != 1 || flags !in 0..3) invalid()
        if ((flags and 1) != 0) {
            if (buf.remaining() < 8) invalid()
            buf.int // sequence
        }
        val size = buf.int
        if (size < 0 || size != buf.remaining()) invalid()
        var payload = ByteArray(size).also(buf::get)
        when (encoding and 0x0F) {
            0 -> Unit
            1 -> payload = gunzipBounded(payload)
            else -> invalid()
        }
        return DecodedResult(
            body = JSONObject(payload.toString(Charsets.UTF_8)),
            isFinal = (flags and 2) != 0,
        )
    }

    private fun gunzipBounded(compressed: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val read = gzip.read(chunk)
                if (read == -1) break
                if (out.size() + read > DoubaoHttp.MAX_FRAME_BYTES) {
                    throw DoubaoApiException("ASR_OVERFLOW", "豆包识别响应超过长度上限")
                }
                out.write(chunk, 0, read)
            }
            out.toByteArray()
        }
}

/**
 * RFC 6455 合法 WebSocket Close 响应码过滤：
 * 屏蔽 1004/1005(空 Close 帧)/1006/1015 等不可回发的保留码与越界码，避免 OkHttp `close()` 抛 IllegalArgumentException 误报连接故障。
 */
internal fun safeWebSocketCloseCode(code: Int): Int =
    if (code in 1000..4999 && code !in 1004..1006 && code != 1015) code else 1000
