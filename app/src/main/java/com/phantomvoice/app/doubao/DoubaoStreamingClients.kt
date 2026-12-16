package com.phantomvoice.app.doubao

import android.util.Log
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.optSafeString
import com.phantomvoice.app.doubao.DoubaoHttp.applyDoubaoHeaders
import java.io.Closeable
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.json.JSONObject

/**
 * ASR 实时增量分句模式：
 * - [NONE]：仅按服务端 `definite=true` 与收尾归集（适合「录音发送」整段合成）。
 * - [STRONG_PUNCT_ONLY]：仅在句末强标点（`。！？.!?`）且确认稳定后提前切分，绝不在逗号处硬切（适合「实时翻译」连说多句，兼顾低延迟与外语语序完整）。
 * - [FULL_INCREMENTAL]：支持逗号/句末标点与无标点长句稳定前缀提前切分（适合「实时对话」极限边说边变）。
 */
enum class ClauseSplitMode {
    NONE,
    STRONG_PUNCT_ONLY,
    FULL_INCREMENTAL,
}

/**
 * 实时增量分句发射器：
 * - 在豆包 ASR 尚未等到停顿定稿前，监测实时预览文本中的自然标点断句或长句稳定前缀；
 * - 一旦某分句之后已继续吐出至少 2 个稳定后续字符，立刻将该分句提前推给下游翻译/TTS；
 * - 句末收尾时通过无标点字符偏移精确提取剩余尾部，杜绝重复播报或吞尾字。
 */
internal class IncrementalClauseEmitter(
    private val strongPunctOnly: Boolean = false,
) {
    private val emittedCleanText = StringBuilder()
    private var lastCandidatePrefix = ""
    private var candidateStableTicks = 0

    /**
     * 处理 ASR 实时预览全文，返回本次可提前送合成的稳定增量短语（若尚不稳定则返回 null）。
     */
    fun onPreview(fullText: String): String? {
        val full = fullText.trim()
        if (full.isEmpty()) return null
        val cleanFull = normalizeForMatch(full)
        val emitted = emittedCleanText.toString()
        // 若 ASR 对已发出的前缀发生了回改（如补入否定词“不”），预览阶段暂停激进切分，交由定稿/收尾按最长公共前缀或 ITN 锚定纠偏
        if (emitted.isNotEmpty() && !cleanFull.startsWith(emitted)) {
            lastCandidatePrefix = ""
            candidateStableTicks = 0
            return null
        }
        val remainder = sliceAfterCleanChars(full, emitted.length)
        if (remainder.isEmpty()) return null

        val punctSet = if (strongPunctOnly) STRONG_PUNCTUATION else CLAUSE_PUNCTUATION
        // 策略 1：标点边界提前发（标点前 >= 4 个有效字，且标点后已有 >= 2 个后续有效字确认不再回改）
        var splitIdx = -1
        for (i in remainder.indices) {
            val ch = remainder[i]
            if (ch in punctSet) {
                // 避免把小数点/版本号（3.5 / 2.0）或千分位逗号（1,000）误判为断句标点
                if ((ch == '.' || ch == ',') && i > 0 && i + 1 < remainder.length &&
                    remainder[i - 1].isDigit() && remainder[i + 1].isDigit()
                ) {
                    continue
                }
                val beforeClean = countCleanChars(remainder.substring(0, i + 1))
                val afterClean = countCleanChars(remainder.substring(i + 1))
                if (beforeClean >= MIN_PUNCT_CLAUSE_CHARS && afterClean >= MIN_CONFIRM_TRAILING_CHARS) {
                    splitIdx = i
                }
            }
        }
        if (splitIdx >= 0) {
            val clause = remainder.substring(0, splitIdx + 1).trim()
            val cleanClause = normalizeForMatch(clause)
            if (cleanClause.length >= MIN_PUNCT_CLAUSE_CHARS) {
                emittedCleanText.append(cleanClause)
                lastCandidatePrefix = ""
                candidateStableTicks = 0
                return clause
            }
        }

        if (strongPunctOnly) {
            return null
        }

        // 策略 2：无标点长句兜底（仅 FULL_INCREMENTAL 启用，连续快说超过 18 字且稳定前缀 >= 12 字，保护英文单词与数字不被拦腰截断）
        val remCleanLen = countCleanChars(remainder)
        if (remCleanLen >= LONG_CLAUSE_TRIGGER_CHARS) {
            val stableSlice = takeCleanCharsRespectingWords(remainder, LONG_CLAUSE_EMIT_CHARS).trim()
            val stableClean = normalizeForMatch(stableSlice)
            if (stableClean.length >= MIN_WORD_SAFE_EMIT_CHARS) {
                if (stableClean == lastCandidatePrefix) {
                    candidateStableTicks++
                } else {
                    lastCandidatePrefix = stableClean
                    candidateStableTicks = 1
                }
                if (candidateStableTicks >= 2) {
                    emittedCleanText.append(stableClean)
                    lastCandidatePrefix = ""
                    candidateStableTicks = 0
                    return stableSlice
                }
            }
        }
        return null
    }

    /** ASR 服务端返回 `definite=true` 分句时，按稳定前缀精准去重后输出增量部分（前缀被回改时从分歧处保留完整修正）。 */
    fun onDefiniteFullOrUtterance(fullOrAccumulatedText: String, isFinalFlush: Boolean = false): String? {
        val text = fullOrAccumulatedText.trim()
        if (text.isEmpty()) return null
        val cleanText = normalizeForMatch(text)
        if (cleanText.isEmpty()) return null
        val emitted = emittedCleanText.toString()
        // 非终包收尾阶段若服务端中间回改短于已预览发射长度，不回缩 emittedCleanText 防止重复播报，留待 flushTail 统一纠偏
        if (!isFinalFlush && emitted.isNotEmpty() && cleanText.length < emitted.length) {
            return null
        }
        val skipClean = if (emitted.isEmpty()) {
            0
        } else if (cleanText.startsWith(emitted)) {
            emitted.length
        } else {
            // 优先识别中文数字 ↔ 阿拉伯数字 ITN 改写（如「明天三点见」→「明天3点见」），避免重复播报已发前缀；
            // 若是语义回改（如插入否定词「不」），仍退回 commonPrefixLength 完整保留修正。
            findItnRewrittenBoundary(emitted, cleanText) ?: commonPrefixLength(emitted, cleanText)
        }
        if (skipClean >= cleanText.length) {
            if (cleanText.length > emitted.length) {
                emittedCleanText.setLength(0)
                emittedCleanText.append(cleanText)
            }
            return null
        }
        val tail = sliceAfterCleanChars(text, skipClean).trim()
        val tailClean = countCleanChars(tail)
        if (tailClean == 0) return null
        emittedCleanText.setLength(0)
        emittedCleanText.append(cleanText)
        lastCandidatePrefix = ""
        candidateStableTicks = 0
        return tail
    }

    /** 本轮 ASR 结束时冲刷尚未合成的剩余尾句。 */
    fun flushTail(finalFullText: String): String? = onDefiniteFullOrUtterance(finalFullText, isFinalFlush = true)

    companion object {
        private val CLAUSE_PUNCTUATION = setOf('，', '。', '！', '？', '；', ',', '.', '!', '?', ';')
        private val STRONG_PUNCTUATION = setOf('。', '！', '？', '.', '!', '?')
        private const val MIN_PUNCT_CLAUSE_CHARS = 4
        private const val MIN_CONFIRM_TRAILING_CHARS = 2
        private const val LONG_CLAUSE_TRIGGER_CHARS = 18
        private const val LONG_CLAUSE_EMIT_CHARS = 12
        private const val MIN_WORD_SAFE_EMIT_CHARS = 6

        private val STRIP_PUNC_REGEX = Regex("[\\s，。！？、；：,.!?;:\"'“”‘’（）()]+")
        private const val CN_NUMERAL_CHARS = "零〇一二两三四五六七八九十百千万亿"

        internal fun stripPunc(s: String): String =
            s.replace(STRIP_PUNC_REGEX, "")

        /** 忽略 ASCII 大小写（1-to-1 保持净字符数不变），避免英文首字母大写定稿导致预览停摆与整句重播。 */
        internal fun normalizeForMatch(s: String): String =
            stripPunc(s).lowercase(java.util.Locale.ROOT)

        private fun stripNumeralChars(s: String): String = buildString(s.length) {
            for (ch in s) {
                if (ch !in '0'..'9' && ch !in CN_NUMERAL_CHARS) {
                    append(ch)
                }
            }
        }

        private fun findItnRewrittenBoundary(emittedNorm: String, cleanTextNorm: String): Int? {
            val maxAnchor = minOf(6, emittedNorm.length)
            for (anchorLen in maxAnchor downTo 2) {
                val suffix = emittedNorm.takeLast(anchorLen)
                val searchStart = (emittedNorm.length - anchorLen - 6).coerceAtLeast(0)
                val hit = cleanTextNorm.indexOf(suffix, startIndex = searchStart)
                if (hit in searchStart..(emittedNorm.length + 4)) {
                    val endIdx = hit + anchorLen
                    val newPrefix = cleanTextNorm.substring(0, endIdx)
                    if (stripNumeralChars(emittedNorm) == stripNumeralChars(newPrefix)) {
                        return endIdx
                    }
                }
            }
            return null
        }

        internal fun countCleanChars(s: String): Int = stripPunc(s).length

        private fun commonPrefixLength(a: String, b: String): Int {
            val limit = minOf(a.length, b.length)
            var i = 0
            while (i < limit && a[i] == b[i]) i++
            return i
        }

        private fun isAsciiWordChar(ch: Char): Boolean =
            (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '\'' || ch == '_'

        internal fun sliceAfterCleanChars(full: String, skipClean: Int): String {
            if (skipClean <= 0) return full
            var seen = 0
            for (i in full.indices) {
                val ch = full[i]
                if (!isIgnorablePuncOrSpace(ch)) {
                    seen++
                    if (seen == skipClean) {
                        var next = i + 1
                        // 跳过紧随其后的标点与空白
                        while (next < full.length && isIgnorablePuncOrSpace(full[next])) {
                            next++
                        }
                        return if (next < full.length) full.substring(next) else ""
                    }
                }
            }
            return ""
        }

        private fun takeCleanCharsRespectingWords(text: String, targetClean: Int): String {
            var seen = 0
            var cutIdx = text.length - 1
            for (i in text.indices) {
                if (!isIgnorablePuncOrSpace(text[i])) {
                    seen++
                    if (seen >= targetClean) {
                        cutIdx = i
                        break
                    }
                }
            }
            // 若切分点恰好落在英文单词或数字串中间，优先回退到该词之前；若整段前缀本身是长词则向后延至词尾
            if (cutIdx + 1 < text.length && isAsciiWordChar(text[cutIdx]) && isAsciiWordChar(text[cutIdx + 1])) {
                var back = cutIdx
                while (back >= 0 && isAsciiWordChar(text[back])) {
                    back--
                }
                if (back >= 0 && countCleanChars(text.substring(0, back + 1)) >= MIN_WORD_SAFE_EMIT_CHARS) {
                    return text.substring(0, back + 1)
                }
                var forward = cutIdx + 1
                while (forward < text.length && isAsciiWordChar(text[forward])) {
                    forward++
                }
                return text.substring(0, forward)
            }
            return text.substring(0, cutIdx + 1)
        }

        private fun isIgnorablePuncOrSpace(ch: Char): Boolean =
            ch.isWhitespace() || ch in "，。！？、；：,.!?;:\"'“”‘’（）()"
    }
}

/**
 * 豆包语音合成 3.0（Seed TTS 3.0）双向流式长连接保活复用池：
 * - 直连官方端点 `wss://voice.cn-beijing.volces.com/api/v3/text-to-speech/{voice_id}/streaming-input`；
 * - 完成一次 `init → ready` 后，在空闲有效期内（90s）连续复用多轮 `text + flush → audio(PCM 24kHz) → final`；
 * - 原生开启 `enable_inline_tag: true`（支持 [轻笑]、[叹气]、[耳语] 等 80+ 情感标签）与 3.0 复刻 `similarity_boost`。
 */
class DoubaoTtsConnectionPool : Closeable {
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val dropPendingAfterTurn = AtomicBoolean(false)
    private val liveSocketRef = AtomicReference<DoubaoWebSocket?>(null)
    private val connectingSocketRef = AtomicReference<DoubaoWebSocket?>(null)
    @Volatile
    private var liveConfigSig: String = ""
    @Volatile
    private var lastActiveAtMs: Long = 0L

    fun reopen() {
        closed.set(false)
        dropPendingAfterTurn.set(false)
    }

    /** 提前异步预热豆包 3.0 长连接（例如检测到刚开口说话时调用），失败静默忽略。 */
    suspend fun prewarm(config: DoubaoEndpointConfig, speakerId: String = "") {
        val voice = speakerId.trim()
        if (closed.get() || !config.isConfigured() || voice.isEmpty()) return
        runCatching {
            mutex.withLock {
                if (closed.get()) return@withLock
                dropPendingAfterTurn.set(false)
                ensureConnectedLocked(config, voice)
                if (closed.get() || dropPendingAfterTurn.getAndSet(false)) {
                    dropLocked()
                }
            }
        }
    }

    /** 主动释放闲置长连接（如切换至闭麦/原声/同传 2.0 时调用，不永久关闭池；若正在合成则延迟到本句结束后释放，杜绝无锁打断在途会话）。 */
    fun dropIdle() {
        if (mutex.tryLock()) {
            try {
                dropPendingAfterTurn.set(false)
                dropLocked()
            } finally {
                mutex.unlock()
            }
        } else {
            dropPendingAfterTurn.set(true)
        }
    }

    /** 在已预热的复用长连接上流式合成一句文本；若旧连接已过期、半开超时、传输断链或残留空 final，自动重建并无缝重试一次。 */
    suspend fun synthesizeStream(
        config: DoubaoEndpointConfig,
        speakerId: String,
        text: String,
        onAudio24k: suspend (ByteArray) -> Unit,
    ) {
        val cleaned = text.trim()
        val voice = speakerId.trim()
        if (cleaned.isEmpty() || voice.isEmpty() || closed.get()) return
        mutex.withLock {
            if (closed.get()) return@withLock
            dropPendingAfterTurn.set(false)
            var audioDelivered = false
            var attempt = 0
            while (attempt < 2) {
                attempt++
                val (socket, reusedExisting) = ensureConnectedLocked(config, voice)
                try {
                    val reusable = runSessionOnSocket(
                        socket = socket,
                        text = cleaned,
                        onAudio24k = { chunk ->
                            audioDelivered = true
                            onAudio24k(chunk)
                        },
                    )
                    val dropRequested = dropPendingAfterTurn.getAndSet(false)
                    if (!reusable || dropRequested) {
                        Log.i(TAG, "TTS 3.0 socket ended non-reusable (closed/empty/drop), dropping from pool")
                        dropLocked()
                    } else {
                        lastActiveAtMs = System.currentTimeMillis()
                    }
                    // 复用旧连接时若残留服务端空闲 final 导致 0 字节返回，立即重建重试一次，杜绝整句静默吞掉；若外部已请求释放则不再重试
                    if (!audioDelivered && attempt == 1 && reusedExisting && !closed.get() && !dropRequested) {
                        Log.i(TAG, "TTS 3.0 reused socket returned 0 bytes, reconnecting once")
                        continue
                    }
                    return
                } catch (ce: CancellationException) {
                    dropLocked()
                    val isLocalTimeout = ce is TimeoutCancellationException && currentCoroutineContext().isActive
                    if (isLocalTimeout && attempt == 1 && !audioDelivered && reusedExisting && !closed.get()) {
                        Log.w(TAG, "TTS 3.0 reused socket timed out before first chunk, reconnecting once")
                        continue
                    }
                    throw ce
                } catch (t: Throwable) {
                    dropLocked()
                    val canRetry = attempt == 1 && !audioDelivered && !closed.get() && isRetryableTtsError(t)
                    if (canRetry) {
                        Log.i(TAG, "TTS 3.0 pooled socket failed before first chunk, reconnecting once: ${t.message}")
                        continue
                    }
                    throw t
                }
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun ensureConnectedLocked(
        config: DoubaoEndpointConfig,
        speakerId: String,
    ): Pair<DoubaoWebSocket, Boolean> {
        if (closed.get()) {
            throw CancellationException("TTS pool closed")
        }
        val sig = configSignature(config, speakerId)
        val now = System.currentTimeMillis()
        val existing = liveSocketRef.get()
        if (existing != null &&
            liveConfigSig == sig &&
            (now - lastActiveAtMs) < IDLE_TTL_MS &&
            existing.isOpen &&
            existing.messages.isEmpty
        ) {
            return existing to true
        }
        dropLocked()

        val encodedVoice = URLEncoder.encode(speakerId, Charsets.UTF_8.name())
        val url = "${DoubaoHttp.normalizeTts3WsBaseUrl(config.baseUrl)}/api/v3/text-to-speech/$encodedVoice/streaming-input"
        val request = Request.Builder()
            .url(url)
            .header("X-Api-Key", config.apiKey.trim())
            .header("X-Request-Id", UUID.randomUUID().toString())
            .build()

        val socket = DoubaoWebSocket(request)
        connectingSocketRef.set(socket)
        if (closed.get()) {
            connectingSocketRef.compareAndSet(socket, null)
            runCatching { socket.close() }
            throw CancellationException("TTS pool closed")
        }
        try {
            withTimeout(CONNECT_TIMEOUT_MS) {
                socket.awaitReady(timeoutMs = CONNECT_TIMEOUT_MS)
                val initPayload = JSONObject()
                    .put("event", "init")
                    .put("model_id", "doubao-seed-tts-3.0")
                    .put(
                        "output_format",
                        JSONObject()
                            .put("format", "pcm")
                            .put("sample_rate", DoubaoStreamingClients.TTS_SAMPLE_RATE),
                    )
                    .put("enable_inline_tag", true)
                if (DoubaoVoicePresets.isV3Clone(config.resourceId)) {
                    initPayload.put("voice_settings", JSONObject().put("similarity_boost", true))
                }
                socket.sendText(initPayload.toString())
                for (bytes in socket.messages) {
                    val obj = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                    when (obj.optString("event", "")) {
                        "ready" -> {
                            if (closed.get()) {
                                runCatching { socket.close() }
                                throw CancellationException("TTS pool closed during handshake")
                            }
                            liveSocketRef.set(socket)
                            liveConfigSig = sig
                            lastActiveAtMs = System.currentTimeMillis()
                            if (closed.get()) {
                                dropLocked()
                                throw CancellationException("TTS pool closed after handshake")
                            }
                            Log.i(TAG, "TTS_3_0_POOL_CONNECTED voice=$speakerId")
                            return@withTimeout
                        }
                        "error" -> {
                            val errObj = obj.optJSONObject("error")
                            val code = errObj?.optSafeString("code", "ERR").orEmpty().ifEmpty { "ERR" }
                            val msg = errObj?.optSafeString("message", "豆包 3.0 建连失败").orEmpty().ifEmpty { "豆包 3.0 建连失败" }
                            throw DoubaoApiException("TTS3_$code", "豆包 3.0 建连失败（$code）：$msg")
                        }
                    }
                }
                throw DoubaoApiException("TTS3_EOF", "豆包 3.0 语音合成连接提前关闭")
            }
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        } finally {
            connectingSocketRef.compareAndSet(socket, null)
        }
        return socket to false
    }

    private suspend fun runSessionOnSocket(
        socket: DoubaoWebSocket,
        text: String,
        onAudio24k: suspend (ByteArray) -> Unit,
    ): Boolean = withTimeout(SESSION_TIMEOUT_MS) {
        socket.sendText(
            JSONObject()
                .put("event", "text")
                .put("content", text)
                .toString(),
        )
        socket.sendText("""{"event":"flush"}""")

        var receivedAudio = false
        for (bytes in socket.messages) {
            val obj = try {
                JSONObject(bytes.toString(Charsets.UTF_8))
            } catch (_: Throwable) {
                // M04：活跃批次内收到不可解析的非 JSON 协议帧，立即中止并隔离故障连接，防止残缺稿误升 READY
                throw DoubaoApiException("TTS3_BAD_FRAME", "豆包 3.0 返回损坏协议帧，请重试")
            }
            when (obj.optString("event", "")) {
                "audio" -> {
                    val rawAudio = if (obj.has("audio") && !obj.isNull("audio")) obj.opt("audio") else null
                    val b64 = (rawAudio as? String)?.trim().orEmpty()
                    if (b64.isEmpty()) {
                        throw DoubaoApiException("TTS3_BAD_AUDIO", "豆包 3.0 返回缺失音频内容的分片，请重试")
                    }
                    val pcm = try {
                        Base64.getDecoder().decode(b64)
                    } catch (_: IllegalArgumentException) {
                        throw DoubaoApiException("TTS3_BAD_AUDIO", "豆包 3.0 返回损坏音频分片，请重试")
                    }
                    if (pcm.isEmpty()) {
                        throw DoubaoApiException("TTS3_BAD_AUDIO", "豆包 3.0 返回空音频分片，请重试")
                    }
                    receivedAudio = true
                    onAudio24k(pcm)
                }
                "final" -> {
                    val errReason = extractFinalErrorReason(obj)
                    if (errReason != null) {
                        throw DoubaoApiException("TTS3_FINAL_ERROR", "豆包 3.0 合成异常结束（$errReason）")
                    }
                    return@withTimeout isFinalEventReusable(obj, receivedAudio)
                }
                "error" -> {
                    val errObj = obj.optJSONObject("error")
                    val code = errObj?.optSafeString("code", "ERR").orEmpty().ifEmpty { "ERR" }
                    val msg = errObj?.optSafeString("message", "豆包 3.0 语音合成失败").orEmpty().ifEmpty { "豆包 3.0 语音合成失败" }
                    throw DoubaoApiException("TTS3_$code", "豆包 3.0 合成失败（$code）：$msg")
                }
            }
        }
        throw java.io.EOFException("TTS 3.0 pooled connection closed mid-session")
    }

    private fun dropLocked() {
        val s = liveSocketRef.getAndSet(null)
        liveConfigSig = ""
        lastActiveAtMs = 0L
        if (s != null) {
            runCatching { s.sendText("""{"event":"close"}""") }
            runCatching { s.close() }
        }
    }

    override fun close() {
        closed.set(true)
        dropPendingAfterTurn.set(false)
        connectingSocketRef.getAndSet(null)?.let { runCatching { it.close() } }
        val s = liveSocketRef.getAndSet(null)
        liveConfigSig = ""
        lastActiveAtMs = 0L
        if (s != null) {
            runCatching { s.close() }
        }
    }

    private fun configSignature(c: DoubaoEndpointConfig, v3VoiceId: String): String =
        "$v3VoiceId|${c.baseUrl.trim()}|${c.apiKey.trim()}|${c.resourceId.trim()}"

    companion object {
        private const val TAG = "PhantomVoice.TtsPool"
        // 收敛至 55s（配合 OkHttp 20s WebSocket Ping 保活，兼顾短停顿免冷建连与规避服务端业务空闲超时）
        private const val IDLE_TTL_MS = 55_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val SESSION_TIMEOUT_MS = 20_000L

        /** 放行传输层断链/发包拥塞异常重试，严格禁止对鉴权/限流/业务错码重试。 */
        internal fun isRetryableTtsError(t: Throwable): Boolean = when (t) {
            is DoubaoApiException -> t.code in setOf("NETWORK", "SEND_BACKPRESSURE", "BACKPRESSURE", "TTS3_EOF")
            is java.io.IOException -> true
            else -> false
        }

        /** 提取 `final` 事件中的异常结束原因（如 ERROR / FAIL / TIMEOUT / ABORT）；正常 FLUSHED/CLOSED 返回 null。 */
        internal fun extractFinalErrorReason(finalObj: JSONObject): String? {
            val reason = (
                finalObj.optSafeString("reason").ifBlank {
                    finalObj.optSafeString("finish_reason").ifBlank {
                        finalObj.optSafeString("status")
                    }
                }
                ).trim().uppercase()
            if (reason.isEmpty() || reason == "FLUSHED" || reason == "OK" || reason == "COMPLETED" || reason.contains("CLOSE")) {
                return null
            }
            return if (reason.contains("ERROR") || reason.contains("FAIL") ||
                reason.contains("TIMEOUT") || reason.contains("ABORT")
            ) {
                reason
            } else {
                null
            }
        }

        /**
         * 判断豆包 TTS 3.0 `final` 事件结束后底层 WebSocket 是否仍可安全复用：
         * - 仅健康 `FLUSHED`（或未标明异常结束原因）且收到有效音频时允许复用；
         * - `CLOSED`、异常结束原因或无音频返回时必须丢弃重建，避免下一句撞上半关闭连接。
         */
        internal fun isFinalEventReusable(finalObj: JSONObject, receivedAudio: Boolean): Boolean {
            if (!receivedAudio) return false
            val reason = (
                finalObj.optSafeString("reason").ifBlank {
                    finalObj.optSafeString("finish_reason").ifBlank {
                        finalObj.optSafeString("status")
                    }
                }
                ).trim().uppercase()
            if (reason.isEmpty() || reason == "FLUSHED" || reason == "OK" || reason == "COMPLETED") {
                return true
            }
            if (reason.contains("CLOSE") || reason.contains("ERROR") || reason.contains("FAIL") ||
                reason.contains("TIMEOUT") || reason.contains("ABORT")
            ) {
                return false
            }
            return true
        }
    }
}

/** ASR 流式会话结束原因：供录音发送模式严格区分「服务端终包确认」与「看门狗超时/断连」。 */
enum class AsrEndReason {
    FINAL_PACKET,
    POST_FINAL_TIMEOUT,
    STREAM_CLOSED_WITHOUT_FINAL,
}

object DoubaoStreamingClients {
    private const val TAG = "PhantomVoice.Doubao"
    const val ASR_SAMPLE_RATE = 16_000
    const val TTS_SAMPLE_RATE = 24_000
    private const val ASR_MAX_SESSION_MS = 75_000L
    private const val ASR_POST_FINAL_TIMEOUT_MS = 3_500L
    private const val TTS_SINGLE_TURN_TIMEOUT_MS = 20_000L

    /**
     * 按官方豆包 ASR 能力路由端点：
     * - 中文/英语/auto 走高速流式 `/api/v3/sauc/bigmodel_async`；
     * - 明确指定日/韩/俄/欧/东南亚等非中英语种时，切换官方多语种句级端点 `/api/v3/sauc/bigmodel_nostream` 并启用二遍增强。
     */
    internal fun resolveAsrEndpoint(sourceLang: String): Pair<String, Boolean> {
        val norm = sourceLang.trim().lowercase()
        return if (norm.isEmpty() || norm == "zh" || norm == "en" || norm == "auto") {
            "/api/v3/sauc/bigmodel_async" to false
        } else {
            "/api/v3/sauc/bigmodel_nostream" to true
        }
    }

    /**
     * 官方《一句话识别》多语种 `audio.language` 精确映射表（仅非中英语种下发，保留中/英/auto 低延迟默认策略）。
     */
    internal fun resolveAsrLanguageTag(sourceLang: String): String? = when (sourceLang.trim().lowercase()) {
        "ja" -> "ja-JP"
        "ko" -> "ko-KR"
        "ru" -> "ru-RU"
        "es" -> "es-MX"
        "pt" -> "pt-BR"
        "fr" -> "fr-FR"
        "de" -> "de-DE"
        "th" -> "th-TH"
        "vi" -> "vi-VN"
        "id" -> "id-ID"
        "ar" -> "ar-SA"
        "it" -> "it-IT"
        else -> null
    }

    /** 构造豆包 ASR 首包配置 JSON（单测可直接断言各语种 `audio.language` 与端点参数）。 */
    internal fun buildAsrConfigPayload(
        sourceLang: String,
        endpointSilenceMs: Int,
        uid: String = UUID.randomUUID().toString(),
    ): JSONObject {
        val (_, enableNonstream) = resolveAsrEndpoint(sourceLang)
        val audioObj = JSONObject()
            .put("format", "pcm")
            .put("codec", "raw")
            .put("rate", ASR_SAMPLE_RATE)
            .put("bits", 16)
            .put("channel", 1)
        resolveAsrLanguageTag(sourceLang)?.let { langTag ->
            audioObj.put("language", langTag)
        }
        return JSONObject()
            .put("user", JSONObject().put("uid", uid))
            .put("audio", audioObj)
            .put(
                "request",
                JSONObject()
                    .put("model_name", "bigmodel")
                    .put("result_type", "full")
                    .put("enable_nonstream", enableNonstream)
                    .put("show_utterances", true)
                    .put("end_window_size", endpointSilenceMs.coerceIn(250, 2000))
                    .put("enable_itn", true)
                    .put("enable_punc", true),
            )
    }

    /**
     * 豆包大模型流式 ASR（带 3.5s 收尾看门狗 + 分级增量提前分句）：
     * - [ClauseSplitMode.FULL_INCREMENTAL]（实时对话）：标点与稳定长短语即刻推送，边说边变；
     * - [ClauseSplitMode.STRONG_PUNCT_ONLY]（实时翻译）：仅在句末强标点安全切分，兼顾连说低延迟与外语语序完整；
     * - [ClauseSplitMode.NONE]（录音发送）：仅按服务端 `definite = true` 或完整终包归集，超时/异常断连绝不将临时草稿当作完整定稿。
     */
    suspend fun runAsrStream(
        config: DoubaoEndpointConfig,
        audioFrames: ReceiveChannel<ByteArray>,
        endpointSilenceMs: Int,
        splitMode: ClauseSplitMode = ClauseSplitMode.NONE,
        sourceLang: String = "zh",
        onPreview: (String) -> Unit,
        onDefiniteClause: suspend (String) -> Unit,
        onSessionEnd: (AsrEndReason) -> Unit = {},
    ): String = withTimeout(ASR_MAX_SESSION_MS) {
        coroutineScope {
            val (asrPath, _) = resolveAsrEndpoint(sourceLang)
            val url = DoubaoHttp.normalizeWsBaseUrl(config.baseUrl) + asrPath
            val request = Request.Builder()
                .url(url)
                .applyDoubaoHeaders(config, DoubaoEndpointConfig.DEFAULT_ASR_RESOURCE_ID)
                .build()

            DoubaoWebSocket(request).use { socket ->
                socket.awaitReady(timeoutMs = 10_000L)
                val reqConfig = buildAsrConfigPayload(sourceLang, endpointSilenceMs)
                socket.sendBinary(DoubaoAsrCodec.configuration(reqConfig))

                val postFinalTimedOut = AtomicBoolean(false)
                val postFinalWatchdog = CompletableDeferred<Unit>()

                // 零滞后实时发包：每帧立即送出；若服务端已主动关闭则平滑停止发包，让主接收循环消费真实业务错误码
                val sender = launch {
                    var connectionAlive = true
                    for (chunk in audioFrames) {
                        if (chunk.isNotEmpty()) {
                            if (!socket.trySendBinary(DoubaoAsrCodec.audio(chunk, isFinal = false))) {
                                connectionAlive = false
                                break
                            }
                        }
                    }
                    if (connectionAlive) {
                        runCatching {
                            socket.trySendBinary(DoubaoAsrCodec.audio(ByteArray(0), isFinal = true))
                        }
                    }
                    postFinalWatchdog.complete(Unit)
                }

                // 收尾看门狗：音频发完后最多等 3.5s，超时主动关闭消息通道防止任何僵死
                val watchdog = launch {
                    postFinalWatchdog.await()
                    delay(ASR_POST_FINAL_TIMEOUT_MS)
                    postFinalTimedOut.set(true)
                    Log.w(TAG, "ASR post-final timeout (${ASR_POST_FINAL_TIMEOUT_MS}ms), closing socket cleanly")
                    socket.messages.close()
                }

                var latestFullText = ""
                var emittedUtteranceCount = 0
                var receivedFinalPacket = false
                val emittedPrefixBuilder = StringBuilder()
                val incrementalEmitter = when (splitMode) {
                    ClauseSplitMode.NONE -> null
                    ClauseSplitMode.STRONG_PUNCT_ONLY -> IncrementalClauseEmitter(strongPunctOnly = true)
                    ClauseSplitMode.FULL_INCREMENTAL -> IncrementalClauseEmitter(strongPunctOnly = false)
                }

                try {
                    for (bytes in socket.messages) {
                        val decoded = DoubaoAsrCodec.decode(bytes)
                        val result = decoded.body.optJSONObject("result")
                        if (result != null && result.has("text") && !result.isNull("text")) {
                            latestFullText = result.optString("text", "").trim()
                            if (latestFullText.isNotEmpty()) {
                                onPreview(latestFullText)
                                incrementalEmitter?.onPreview(latestFullText)?.let { earlyClause ->
                                    Log.i(TAG, "ASR_INCREMENTAL_EMIT len=${earlyClause.length}")
                                    onDefiniteClause(earlyClause)
                                }
                            }
                        }

                        val utterances = result?.optJSONArray("utterances")
                        if (utterances != null) {
                            while (emittedUtteranceCount < utterances.length()) {
                                val u = utterances.optJSONObject(emittedUtteranceCount) ?: break
                                if (!u.optBoolean("definite", false)) break
                                val clause = u.optSafeString("text").trim()
                                emittedUtteranceCount++
                                if (clause.isNotEmpty()) {
                                    emittedPrefixBuilder.append(clause)
                                    if (incrementalEmitter != null) {
                                        incrementalEmitter.onDefiniteFullOrUtterance(emittedPrefixBuilder.toString())
                                            ?.let { onDefiniteClause(it) }
                                    } else {
                                        onDefiniteClause(clause)
                                    }
                                }
                            }
                        }

                        if (decoded.isFinal) {
                            receivedFinalPacket = true
                            break
                        }
                    }
                    val endReason = when {
                        receivedFinalPacket -> AsrEndReason.FINAL_PACKET
                        postFinalTimedOut.get() -> AsrEndReason.POST_FINAL_TIMEOUT
                        else -> AsrEndReason.STREAM_CLOSED_WITHOUT_FINAL
                    }
                    if (incrementalEmitter != null) {
                        incrementalEmitter.flushTail(latestFullText)?.let { onDefiniteClause(it) }
                    } else if (receivedFinalPacket) {
                        // 仅在服务端明确返回终包（isFinal）时才补发剩余短句尾缀，超时/异常断连绝不把草稿转正（修复 A02）
                        val tail = computeRemainingTail(latestFullText, emittedPrefixBuilder.toString())
                        if (tail.isNotEmpty()) {
                            onDefiniteClause(tail)
                        }
                    }
                    onSessionEnd(endReason)
                    latestFullText
                } finally {
                    watchdog.cancel()
                    sender.cancel()
                }
            }
        }
    }

    /**
     * 豆包双向流式 TTS V3（一次性连接，用于试听预览或独立单句合成）。
     */
    suspend fun synthesizeClauseStream(
        config: DoubaoEndpointConfig,
        speakerId: String,
        text: String,
        onAudio24k: suspend (ByteArray) -> Unit,
    ) = withTimeout(TTS_SINGLE_TURN_TIMEOUT_MS) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return@withTimeout
        DoubaoTtsConnectionPool().use { pool ->
            pool.synthesizeStream(config, speakerId, cleaned, onAudio24k)
        }
    }

    /** 一键试听测试：发送单句文本，流式返回 24kHz PCM16。 */
    suspend fun synthesizePreview(
        config: DoubaoEndpointConfig,
        speakerId: String,
        text: String,
        onAudio24k: suspend (ByteArray) -> Unit,
    ) = synthesizeClauseStream(config, speakerId, text, onAudio24k)

    internal fun computeRemainingTail(fullText: String, alreadyEmitted: String): String {
        val full = fullText.trim()
        val prev = alreadyEmitted.trim()
        if (full.isEmpty()) return ""
        if (prev.isEmpty()) return full
        if (full.startsWith(prev)) {
            return full.removePrefix(prev).trim()
        }
        val cleanFull = IncrementalClauseEmitter.stripPunc(full)
        val cleanPrev = IncrementalClauseEmitter.stripPunc(prev)
        if (cleanPrev.isEmpty()) return full
        if (cleanFull.startsWith(cleanPrev) && cleanFull.length > cleanPrev.length) {
            return IncrementalClauseEmitter.sliceAfterCleanChars(full, cleanPrev.length).trim()
        }
        // 兼容 ASR 终包 ITN 改写（如「明天三点见」->「明天3点见，不见不散」）：
        // 先在预期边界附近锚定已播后缀，找不到但终包更长时按已播净字数安全切片，避免丢掉尾句或重复播报前缀。
        val maxAnchor = minOf(6, cleanPrev.length)
        for (anchorLen in maxAnchor downTo 2) {
            val suffix = cleanPrev.takeLast(anchorLen)
            val searchStart = (cleanPrev.length - anchorLen - 6).coerceAtLeast(0)
            val hit = cleanFull.indexOf(suffix, startIndex = searchStart)
            if (hit in searchStart..(cleanPrev.length + 4)) {
                val endIdx = hit + anchorLen
                return if (endIdx < cleanFull.length) {
                    IncrementalClauseEmitter.sliceAfterCleanChars(full, endIdx).trim()
                } else {
                    ""
                }
            }
        }
        if (cleanFull.length > cleanPrev.length) {
            return IncrementalClauseEmitter.sliceAfterCleanChars(full, cleanPrev.length).trim()
        }
        return ""
    }
}
