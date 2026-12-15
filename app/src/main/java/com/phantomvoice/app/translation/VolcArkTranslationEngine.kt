package com.phantomvoice.app.translation

import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.optSafeString
import com.phantomvoice.app.doubao.DoubaoHttp
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 火山方舟（Volcengine Ark）翻译引擎实现（方案 B 核心）：
 * - 优先使用官方 `/api/v3/responses` + `translation_options` 结构化直连 `doubao-seed-translation` 专用翻译大模型；
 * - 若用户填写通用模型 / 自定义接入点（`ep-xxx`）或 Responses 接口返回不支持，自动平滑回退 `/api/v3/chat/completions`；
 * - 复用长连接池（HTTP/2 + Keep-Alive），游戏报点与口语短句翻译端到端低延迟。
 */
class VolcArkTranslationEngine(
    private val client: OkHttpClient = sharedHttpClient,
    private val configProvider: () -> ArkTranslationConfig,
) : TextTranslationEngine {

    override val engineType: TranslationEngineType = TranslationEngineType.ARK_SEED_TRANSLATION

    override suspend fun translate(request: TranslationRequest): TranslationResult = withContext(Dispatchers.IO) {
        val text = request.text.trim()
        if (text.isEmpty()) {
            return@withContext TranslationResult("", 0L, ENGINE_NAME)
        }
        val cfg = configProvider()
        val apiKey = cfg.apiKey.trim()
        val model = cfg.model.trim().ifEmpty { ArkTranslationConfig.DEFAULT_MODEL }
        if (apiKey.isEmpty()) {
            throw IOException("请先在「设置 → 翻译引擎」填入火山方舟 API Key")
        }

        val src = TranslationLanguages.normalizeSource(request.sourceLang)
        val tgt = TranslationLanguages.normalizeTarget(request.targetLang)
        if (src != TranslationLanguages.AUTO && src == tgt) {
            return@withContext TranslationResult(text, 1L, ENGINE_NAME)
        }

        val base = cfg.baseUrl.trim().ifEmpty { ArkTranslationConfig.DEFAULT_BASE_URL }.trimEnd('/')
        val cacheKey = "$base|$model"
        val startedAt = System.currentTimeMillis()
        // 统一优先尝试方舟 /api/v3/responses；仅当明确确认接入点不兼容且备用 chat/completions 成功时才短期缓存回退（10min TTL），
        // 避免误填模型 ID 触发 404 时永久污染后续请求协议缓存。
        val preferResponsesApi = shouldPreferResponses(cacheKey, startedAt)

        val translated = try {
            withTimeout(TRANSLATE_TOTAL_TIMEOUT_MS) {
                if (preferResponsesApi) {
                    try {
                        val out = callResponsesApi(base, apiKey, model, text, src, tgt)
                        recordProtocolPreference(cacheKey, preferResponses = true, nowMs = startedAt)
                        out
                    } catch (_: FallbackToChatException) {
                        val out = callChatCompletionsApi(base, apiKey, model, text, src, tgt)
                        recordProtocolPreference(cacheKey, preferResponses = false, nowMs = startedAt)
                        out
                    }
                } else {
                    callChatCompletionsApi(base, apiKey, model, text, src, tgt)
                }
            }
        } catch (te: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw te
            throw IOException("方舟翻译请求超时，请检查网络连接", te)
        } catch (ste: java.net.SocketTimeoutException) {
            throw IOException("方舟翻译响应超时，请检查网络连接", ste)
        }

        val latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        TranslationResult(
            translatedText = cleanTranslatedOutput(translated),
            latencyMs = latencyMs,
            engineName = ENGINE_NAME,
        )
    }

    private suspend fun executeCancellableText(httpReq: Request): Pair<Int, String> {
        val call = client.newCall(httpReq)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                val raw = resp.body.string()
                                if (cont.isActive) {
                                    cont.resume(resp.code to raw)
                                }
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                },
            )
        }
    }

    private suspend fun callResponsesApi(
        baseUrl: String,
        apiKey: String,
        model: String,
        text: String,
        sourceLang: String,
        targetLang: String,
    ): String {
        val options = JSONObject().put("target_language", targetLang)
        if (sourceLang != TranslationLanguages.AUTO) {
            options.put("source_language", sourceLang)
        }
        val contentItem = JSONObject()
            .put("type", "input_text")
            .put("text", text)
            .put("translation_options", options)
        val inputMsg = JSONObject()
            .put("role", "user")
            .put("content", JSONArray().put(contentItem))
        val bodyJson = JSONObject()
            .put("model", model)
            .put("input", JSONArray().put(inputMsg))

        val url = if (baseUrl.endsWith("/api/v3")) "$baseUrl/responses" else "$baseUrl/api/v3/responses"
        val httpReq = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val (code, raw) = executeCancellableText(httpReq)
        if (code !in 200..299) {
            // 若接入点仅支持 chat/completions（如通用大模型或第三方代理），平滑回退
            if (code == 404 || (code == 400 && (raw.contains("translation_options", ignoreCase = true) || raw.contains("responses", ignoreCase = true)))) {
                throw FallbackToChatException()
            }
            throw IOException(friendlyHttpError(code, raw))
        }
        return parseResponsesPayload(raw)
            ?: throw IOException("火山方舟翻译返回为空，请检查模型配置")
    }

    private suspend fun callChatCompletionsApi(
        baseUrl: String,
        apiKey: String,
        model: String,
        text: String,
        sourceLang: String,
        targetLang: String,
    ): String {
        val targetName = TranslationLanguages.displayName(targetLang)
        val srcHint = if (sourceLang == TranslationLanguages.AUTO) {
            "自动识别源语言"
        } else {
            "将${TranslationLanguages.displayName(sourceLang)}"
        }
        val systemPrompt =
            "你是实时语音同传翻译引擎。请${srcHint}自然、地道、口语化地翻译为${targetName}。" +
                "适用于游戏开麦与日常语音通话：只输出最终译文，绝不附带解释、拼音、引号或多余前后缀。"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", text))
        val bodyJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.2)
            .put("stream", false)

        val url = if (baseUrl.endsWith("/api/v3")) "$baseUrl/chat/completions" else "$baseUrl/api/v3/chat/completions"
        val httpReq = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val (code, raw) = executeCancellableText(httpReq)
        if (code !in 200..299) {
            throw IOException(friendlyHttpError(code, raw))
        }
        return parseChatCompletionsPayload(raw)
            ?: throw IOException("火山方舟翻译返回为空，请检查模型配置")
    }

    private class FallbackToChatException : RuntimeException()

    private data class CachedProtocolPreference(
        val preferResponses: Boolean,
        val expiresAtMs: Long,
    )

    companion object {
        const val ENGINE_NAME = "豆包翻译大模型（火山方舟）"
        private const val TRANSLATE_TOTAL_TIMEOUT_MS = 14_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val FALLBACK_CACHE_TTL_MS = 10 * 60 * 1000L
        private val responsesSupportCache = ConcurrentHashMap<String, CachedProtocolPreference>()

        internal fun shouldPreferResponses(cacheKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            val cached = responsesSupportCache[cacheKey] ?: return true
            if (nowMs >= cached.expiresAtMs) {
                responsesSupportCache.remove(cacheKey, cached)
                return true
            }
            return cached.preferResponses
        }

        internal fun recordProtocolPreference(
            cacheKey: String,
            preferResponses: Boolean,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            responsesSupportCache[cacheKey] = CachedProtocolPreference(
                preferResponses = preferResponses,
                expiresAtMs = nowMs + FALLBACK_CACHE_TTL_MS,
            )
        }

        internal fun clearProtocolCache() {
            responsesSupportCache.clear()
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            // 与豆包语音共用底层 ConnectionPool / Dispatcher，避免重复维护多套 OkHttp 线程池
            DoubaoHttp.client.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .pingInterval(0, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** 解析火山方舟 `/api/v3/responses` 响应文本（兼容 `output_text` 与 `output[].content[].text`）。 */
        internal fun parseResponsesPayload(rawJson: String): String? {
            if (rawJson.isBlank()) return null
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val direct = root.optSafeString("output_text").trim()
            if (direct.isNotEmpty()) return direct

            val output = root.optJSONArray("output") ?: return null
            val sb = StringBuilder()
            for (i in 0 until output.length()) {
                val item = output.optJSONObject(i) ?: continue
                val contentArr = item.optJSONArray("content")
                if (contentArr != null) {
                    for (j in 0 until contentArr.length()) {
                        val part = contentArr.optJSONObject(j) ?: continue
                        val t = part.optSafeString("text")
                        if (t.isNotEmpty()) sb.append(t)
                    }
                } else {
                    val t = item.optSafeString("text")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            return sb.toString().trim().ifEmpty { null }
        }

        /** 解析标准 OpenAI / 方舟 `/api/v3/chat/completions` 响应文本。 */
        internal fun parseChatCompletionsPayload(rawJson: String): String? {
            if (rawJson.isBlank()) return null
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val choices = root.optJSONArray("choices") ?: return null
            val first = choices.optJSONObject(0) ?: return null
            val message = first.optJSONObject("message") ?: return null
            val content: Any? = if (message.isNull("content")) null else message.opt("content")
            val text = when (content) {
                null -> ""
                is String -> content
                is JSONArray -> buildString {
                    for (i in 0 until content.length()) {
                        val part = content.optJSONObject(i)
                        if (part != null) append(part.optSafeString("text"))
                    }
                }
                else -> ""
            }
            return text.trim().ifEmpty { null }
        }

        internal fun cleanTranslatedOutput(raw: String): String {
            var s = raw.trim()
            if (s.length >= 2 &&
                ((s.startsWith("\"") && s.endsWith("\"")) ||
                    (s.startsWith("“") && s.endsWith("”")))
            ) {
                s = s.substring(1, s.length - 1).trim()
            }
            return s
        }

        internal fun friendlyHttpError(code: Int, rawBody: String): String {
            val apiMsg = runCatching {
                JSONObject(rawBody).optJSONObject("error")?.optSafeString("message").orEmpty()
            }.getOrDefault("")
            return when (code) {
                401, 403 -> "火山方舟 API Key 无效或无权调用该模型，请在方舟控制台检查开通状态"
                404 -> "翻译模型或接入点不存在（请核对模型 ID，默认 doubao-seed-translation-250915）"
                429 -> "火山方舟翻译并发或额度受限，请稍后重试"
                else -> if (apiMsg.isNotBlank()) "翻译失败（HTTP $code）：$apiMsg" else "翻译请求失败（HTTP $code）"
            }
        }
    }
}
