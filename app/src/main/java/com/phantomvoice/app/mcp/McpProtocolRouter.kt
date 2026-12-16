package com.phantomvoice.app.mcp

import com.phantomvoice.app.bridge.AudioBridgeProtocol
import com.phantomvoice.app.data.optSafeString
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

data class McpToolCallResult(
    val text: String,
    val structuredContent: JSONObject? = null,
    val isError: Boolean = false,
)

interface McpToolExecutor {
    suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult
}

data class McpHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
)

data class McpHttpResponse(
    val statusCode: Int,
    val statusText: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
)

/**
 * 幻声AI 本地 MCP 协议路由器（纯 JSON-RPC 2.0 + Streamable HTTP，无外部框架依赖）：
 * - 完整支持标准 MCP 2024-11-05 / 2025-03-26 / 2025-06-18 / 2025-11-25 握手与会话；
 * - 同时原生支持大肥鱼直连无状态发现（tools/list 附带 `resultType: "complete"`），一次请求即完成发现；
 * - 遵循 MCP 2025-11-25 安全规范：校验非本机 `Origin`（非法 403 拒绝防 DNS 重绑定），所有 `/mcp` 业务请求强校验 Bearer Token（`OPTIONS` 与 `/health` 为无敏感信息轻量探活）。
 */
class McpProtocolRouter(
    private val serverVersion: String,
    private val bearerTokenProvider: () -> String,
    private val executor: McpToolExecutor,
    private val onToolInvoked: (String) -> Unit = {},
) {
    private val sessions: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    suspend fun handle(request: McpHttpRequest): McpHttpResponse {
        val cleanPath = request.path.substringBefore('?').trimEnd('/').ifEmpty { "/" }

        // MCP 2025-11-25 Streamable HTTP 合规校验：存在 Origin 头时仅放行本机回环源，防跨站 DNS 重绑定攻击
        val origin = headerValue(request.headers, "Origin")
        if (!isAllowedOrigin(origin)) {
            return jsonResponse(
                403,
                "Forbidden",
                jsonRpcError(null, -32003, "Forbidden: invalid Origin header").toString(),
            )
        }

        if (request.method.equals("OPTIONS", ignoreCase = true)) {
            return McpHttpResponse(
                statusCode = 204,
                statusText = "No Content",
                headers = mapOf(
                    "Allow" to "POST, DELETE, GET, OPTIONS",
                ),
            )
        }

        // 极简健康探测端点（不暴露密钥与业务敏感信息）
        if (request.method.equals("GET", ignoreCase = true) && cleanPath == "/health") {
            val payload = JSONObject()
                .put("status", "ok")
                .put("service", SERVER_NAME)
                .put("version", serverVersion)
                .toString()
            return jsonResponse(200, "OK", payload)
        }

        if (cleanPath != "/mcp" && cleanPath != "/") {
            return jsonResponse(
                404,
                "Not Found",
                jsonRpcError(null, -32004, "Endpoint not found. Use POST /mcp").toString(),
            )
        }

        // 强制校验 Bearer Token（严格 Fail-Closed：空 Token 或不匹配一律 401 拒绝）
        val expectedToken = bearerTokenProvider().trim()
        if (expectedToken.isEmpty() || !isAuthorized(request.headers, expectedToken)) {
            return jsonResponse(
                401,
                "Unauthorized",
                jsonRpcError(null, -32001, "Unauthorized: missing or invalid Bearer token").toString(),
                extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
            )
        }

        if (request.method.equals("DELETE", ignoreCase = true)) {
            val sid = headerValue(request.headers, HEADER_SESSION_ID)
            if (!sid.isNullOrBlank()) {
                sessions.remove(sid)
            }
            return McpHttpResponse(204, "No Content")
        }

        if (request.method.equals("GET", ignoreCase = true)) {
            return McpHttpResponse(
                statusCode = 405,
                statusText = "Method Not Allowed",
                headers = mapOf("Allow" to "POST, DELETE, OPTIONS"),
            )
        }

        if (!request.method.equals("POST", ignoreCase = true)) {
            return McpHttpResponse(
                statusCode = 405,
                statusText = "Method Not Allowed",
                headers = mapOf("Allow" to "POST, DELETE, OPTIONS"),
            )
        }

        val reqJson = runCatching { JSONObject(request.body) }.getOrNull()
            ?: return jsonResponse(
                400,
                "Bad Request",
                jsonRpcError(null, -32700, "Parse error: invalid JSON payload").toString(),
            )

        val hasId = reqJson.has("id") && !reqJson.isNull("id")
        val id = if (hasId) reqJson.opt("id") else null
        val rpcMethod = reqJson.optSafeString("method").trim()
        val params = reqJson.optJSONObject("params") ?: JSONObject()

        if (rpcMethod.isEmpty()) {
            return jsonResponse(
                400,
                "Bad Request",
                jsonRpcError(id, -32600, "Invalid Request: missing method").toString(),
            )
        }

        // C02：遵循 MCP 2025-11-25 规范——除 initialize 外，若客户端显式传递了 MCP-Protocol-Version 头，
        // 必须校验为受支持版本，非法或空值返回 400 且绝不原样回显；缺省该头仍放行以兼容无头本地发现。
        val explicitVersionHeader = request.headers.entries
            .firstOrNull { it.key.equals(HEADER_PROTOCOL_VERSION, ignoreCase = true) }
        val validatedHeaderVersion = explicitVersionHeader?.value?.trim()
        if (rpcMethod != "initialize" && explicitVersionHeader != null) {
            if (validatedHeaderVersion.isNullOrEmpty() || validatedHeaderVersion !in SUPPORTED_PROTOCOL_VERSIONS) {
                return jsonResponse(
                    400,
                    "Bad Request",
                    jsonRpcError(
                        id,
                        -32600,
                        "Unsupported MCP-Protocol-Version header (supported: ${SUPPORTED_PROTOCOL_VERSIONS.joinToString(", ")})",
                    ).toString(),
                )
            }
        }

        // JSON-RPC Notification（例如 notifications/initialized）返回 202 Accepted
        if (!hasId || rpcMethod.startsWith("notifications/")) {
            return McpHttpResponse(202, "Accepted")
        }

        return when (rpcMethod) {
            "initialize" -> handleInitialize(id, params)
            "ping" -> jsonResponse(200, "OK", jsonRpcResult(id, JSONObject()).toString())
            "tools/list" -> handleToolsList(id, validatedHeaderVersion)
            "tools/call" -> handleToolsCall(id, params)
            else -> jsonResponse(
                200,
                "OK",
                jsonRpcError(id, -32601, "Method not found: $rpcMethod").toString(),
            )
        }
    }

    private fun handleInitialize(id: Any?, params: JSONObject): McpHttpResponse {
        val requestedVersion = params.optSafeString("protocolVersion").trim()
        val negotiated = if (requestedVersion in SUPPORTED_PROTOCOL_VERSIONS) {
            requestedVersion
        } else {
            DEFAULT_PROTOCOL_VERSION
        }
        val sessionId = issueSession()
        val result = JSONObject()
            .put("protocolVersion", negotiated)
            .put(
                "capabilities",
                JSONObject()
                    .put("tools", JSONObject().put("listChanged", false)),
            )
            .put(
                "serverInfo",
                JSONObject()
                    .put("name", SERVER_NAME)
                    .put("title", "幻声AI（PhantomVoice）")
                    .put("version", serverVersion),
            )
            .put(
                "instructions",
                "幻声AI 本地实时 AI 变声控制服务。支持查询状态、检索 69 款豆包 3.0 音色、启停变声引擎、热切换音色/模式/白名单，以及用 3.0 情感标签直接合成语音条。",
            )
        return jsonResponse(
            200,
            "OK",
            jsonRpcResult(id, result).toString(),
            extraHeaders = mapOf(
                HEADER_SESSION_ID to sessionId,
                HEADER_PROTOCOL_VERSION to negotiated,
            ),
        )
    }

    private fun handleToolsList(id: Any?, validatedVersion: String?): McpHttpResponse {
        val result = JSONObject()
            .put("tools", buildToolCatalog())
            .put("resultType", "complete")
            .put("ttlMs", 60_000L)
        val extra = if (!validatedVersion.isNullOrBlank() && validatedVersion in SUPPORTED_PROTOCOL_VERSIONS) {
            mapOf(HEADER_PROTOCOL_VERSION to validatedVersion)
        } else {
            emptyMap()
        }
        return jsonResponse(200, "OK", jsonRpcResult(id, result).toString(), extraHeaders = extra)
    }

    private suspend fun handleToolsCall(id: Any?, params: JSONObject): McpHttpResponse {
        val toolName = params.optSafeString("name").trim()
        if (toolName.isEmpty()) {
            return jsonResponse(
                200,
                "OK",
                jsonRpcError(id, -32602, "Invalid params: missing tool name").toString(),
            )
        }
        val args = params.optJSONObject("arguments") ?: JSONObject()
        onToolInvoked(toolName)

        val callResult = try {
            executor.execute(toolName, args)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            McpToolCallResult(
                text = "工具执行异常：${t.message ?: t.javaClass.simpleName}",
                isError = true,
            )
        }

        val contentArr = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", callResult.text),
        )
        val resultObj = JSONObject()
            .put("resultType", "complete")
            .put("content", contentArr)
            .put("isError", callResult.isError)
        if (callResult.structuredContent != null) {
            resultObj.put("structuredContent", callResult.structuredContent)
        }
        return jsonResponse(200, "OK", jsonRpcResult(id, resultObj).toString())
    }

    private fun issueSession(): String {
        if (sessions.size >= MAX_SESSIONS) {
            sessions.clear()
        }
        val sid = UUID.randomUUID().toString()
        sessions.add(sid)
        return sid
    }

    private fun isAuthorized(headers: Map<String, String>, expectedToken: String): Boolean {
        val auth = headerValue(headers, "authorization")?.trim().orEmpty()
        if (!auth.startsWith("Bearer ", ignoreCase = true)) return false
        val provided = auth.substring(7).trim()
        return AudioBridgeProtocol.constantTimeEquals(provided, expectedToken)
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun jsonResponse(
        code: Int,
        text: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): McpHttpResponse = McpHttpResponse(
        statusCode = code,
        statusText = text,
        headers = mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Cache-Control" to "no-store",
        ) + extraHeaders,
        body = body,
    )

    private fun jsonRpcResult(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)

    private fun jsonRpcError(id: Any?, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message),
        )

    companion object {
        const val SERVER_NAME = "phantomvoice-mcp"
        const val DEFAULT_PROTOCOL_VERSION = "2025-06-18"
        const val HEADER_SESSION_ID = "Mcp-Session-Id"
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        private const val MAX_SESSIONS = 64

        val SUPPORTED_PROTOCOL_VERSIONS = setOf(
            "2024-11-05",
            "2025-03-26",
            "2025-06-18",
            "2025-11-25",
        )

        /** 校验 MCP Streamable HTTP 的 Origin 头：未携带、`null` 或本机回环地址允许，其他跨站源一律 403 拒绝。 */
        fun isAllowedOrigin(origin: String?): Boolean {
            val raw = origin?.trim() ?: return true
            if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return true
            val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.lowercase() ?: return false
            return host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1"
        }

        fun buildToolCatalog(): JSONArray = JSONArray().apply {
            // 1. get_status
            put(
                toolDef(
                    name = "get_status",
                    title = "查询幻声状态",
                    description = "查询幻声AI 变声引擎当前运行状态、场景模式（实时对话/实时翻译/录音发送）、变声模式、当前音色、翻译语种对、耳返开关、耳机连接状态、白名单目标应用与预录语音条状态。默认不返回敏感对话正文，如需读取字幕或待发文字请显式传 include_transcript=true。",
                    properties = JSONObject()
                        .put(
                            "include_transcript",
                            prop("boolean", "是否附带当前字幕与待发语音条正文，默认 false 保护隐私"),
                        ),
                    readOnly = true,
                    idempotent = true,
                ),
            )
            // 2. list_voices
            put(
                toolDef(
                    name = "list_voices",
                    title = "检索豆包 3.0 音色库",
                    description = "按关键词或分类检索幻声AI 内置的 69 款豆包 3.0 音色与用户自定义 3.0 音色。帮用户找女声、男声、方言（四川话/粤语/长沙话/河南话）或英语音色时调用。",
                    properties = JSONObject()
                        .put(
                            "query",
                            prop("string", "可选搜索关键词（如 团子、川妹、粤语、猴哥、温柔、男声）"),
                        )
                        .put(
                            "category",
                            prop(
                                "string",
                                "可选分类：all / custom / zh_female / zh_male / dialect / english",
                                enumValues = listOf("all", "custom", "zh_female", "zh_male", "dialect", "english"),
                            ),
                        )
                        .put(
                            "limit",
                            prop("integer", "最多返回条数，默认 25，最大 80"),
                        ),
                    readOnly = true,
                    idempotent = true,
                ),
            )
            // 3. list_target_apps
            put(
                toolDef(
                    name = "list_target_apps",
                    title = "查询目标应用白名单",
                    description = "查看当前已勾选接管的变声目标应用，或按名称/包名搜索手机上可接入的第三方应用（已自动排除系统核心进程与受保护应用）。",
                    properties = JSONObject()
                        .put("query", prop("string", "可选应用名或包名搜索关键词（如 微信、QQ、Telegram、王者荣耀）"))
                        .put("selected_only", prop("boolean", "为 true 时仅返回当前已勾选生效的目标应用，默认 false")),
                    readOnly = true,
                    idempotent = true,
                ),
            )
            // 4. start_voice_changer
            put(
                toolDef(
                    name = "start_voice_changer",
                    title = "启动变声引擎",
                    description = "一键启动幻声AI 变声引擎。可选同时指定场景模式、变声模式、音色（支持中文名模糊匹配或精确 speaker_id）、耳返开关或追加目标应用。",
                    properties = JSONObject()
                        .put(
                            "scene_mode",
                            prop(
                                "string",
                                "可选场景：realtime_chat（实时对话）/ translate（实时翻译：国际游戏与语音通话同传）/ record_send（录音发送：微信/QQ语音条）",
                                enumValues = listOf("realtime_chat", "translate", "record_send"),
                            ),
                        )
                        .put("translation_source_lang", prop("string", "可选实时翻译源语种代码（如 auto / zh / en / ja / ko）"))
                        .put("translation_target_lang", prop("string", "可选实时翻译目标语种代码（如 en / zh / ja / ko / ru / es / fr / de）"))
                        .put("record_translate_enabled", prop("boolean", "可选是否开启「录音发送 · 变声翻译」（自动识别源语并译为目标语种后再用当前 3.0 声线合成）"))
                        .put("record_target_lang", prop("string", "可选录音变声翻译目标语种代码（如 en / ja / ko / zh / fr / es 等）"))
                        .put(
                            "translation_engine",
                            prop(
                                "string",
                                "可选翻译引擎：ark（火山方舟翻译 + 3.0 变声声线）/ live_interpret_2（豆包同声传译 2.0 原声复刻）",
                                enumValues = listOf("ark", "live_interpret_2"),
                            ),
                        )
                        .put("remote_listen", prop("boolean", "可选是否开启「听对方」（支持双语悬浮字幕；佩戴耳机可叠加 remote_voice_dubbing 静音原声并播报译文）"))
                        .put("remote_voice_dubbing", prop("boolean", "可选是否开启「翻译对方声音」（需佩戴耳机：彻底静音已选下行轨原声并流式播报译文，自动联动开启 remote_listen）"))
                        .put("remote_subtitle_overlay", prop("boolean", "可选是否显示对方双语悬浮字幕（默认开启；开启语音译文播报后可独立关闭字幕）"))
                        .put("remote_source_lang", prop("string", "可选听对方源语种代码（方舟支持 auto 多语自动识别，或指定 en / ja / ko / ru 等）"))
                        .put("remote_target_lang", prop("string", "可选听对方译出给我看的语种代码（默认 zh，可设 en / ja / ko 等任意目标语种）"))
                        .put(
                            "voice_mode",
                            prop(
                                "string",
                                "可选变声模式：ai_change（AI 变声）/ passthrough（原声透传）/ mute（闭麦静音）",
                                enumValues = listOf("ai_change", "passthrough", "mute"),
                            ),
                        )
                        .put("voice", prop("string", "可选音色名称（如 团子、安逸川妹、猴哥）或完整 speaker_id"))
                        .put("ear_monitor", prop("boolean", "可选是否开启本地耳返（建议仅在佩戴耳机时开启）"))
                        .put(
                            "add_target_apps",
                            JSONObject()
                                .put("type", "array")
                                .put("description", "可选同时添加到白名单的第三方应用包名或应用名称列表（系统应用与受保护应用会被自动拒绝）")
                                .put("items", JSONObject().put("type", "string")),
                        ),
                    idempotent = true,
                ),
            )
            // 5. stop_voice_changer
            put(
                toolDef(
                    name = "stop_voice_changer",
                    title = "停止变声引擎",
                    description = "停止幻声AI 变声引擎，注销虚拟声卡音频桥、自动复位耳返为关闭并收起悬浮球。",
                    properties = JSONObject(),
                    idempotent = true,
                ),
            )
            // 6. update_voice_settings
            put(
                toolDef(
                    name = "update_voice_settings",
                    title = "修改变声设置与音色",
                    description = "热更新幻声AI 配置（运行中免重启生效）：切换 3.0 音色、切换场景模式或变声模式、开关耳返或悬浮球、调整实时断句停顿时间与开麦门限、增删白名单目标应用。",
                    properties = JSONObject()
                        .put("voice", prop("string", "音色名称（如 团子、粤语小洁、温柔小雅）或完整 speaker_id"))
                        .put(
                            "scene_mode",
                            prop(
                                "string",
                                "场景模式：realtime_chat（实时对话）/ translate（实时翻译）/ record_send（录音发送）",
                                enumValues = listOf("realtime_chat", "translate", "record_send"),
                            ),
                        )
                        .put("translation_source_lang", prop("string", "实时翻译源语种代码（如 auto / zh / en / ja / ko）"))
                        .put("translation_target_lang", prop("string", "实时翻译目标语种代码（如 en / zh / ja / ko / ru / es / fr / de）"))
                        .put("record_translate_enabled", prop("boolean", "开启或关闭「录音发送 · 变声翻译」（预录与文字合成自动译为目标语种后变声）"))
                        .put("record_target_lang", prop("string", "录音变声翻译目标语种代码（如 en / ja / ko / zh / fr / es 等）"))
                        .put(
                            "translation_engine",
                            prop(
                                "string",
                                "翻译引擎：ark（火山方舟翻译 + 3.0 变声声线）/ live_interpret_2（豆包同声传译 2.0 原声复刻）",
                                enumValues = listOf("ark", "live_interpret_2"),
                            ),
                        )
                        .put("remote_listen", prop("boolean", "开启或关闭「听对方」（白名单应用零 Hook 下行内录，默认保留原声并展示双语悬浮字幕）"))
                        .put("remote_voice_dubbing", prop("boolean", "开启或关闭「翻译对方声音」（需佩戴耳机：彻底静音已选下行轨原声并流式播报译文，自动联动开启 remote_listen）"))
                        .put("remote_subtitle_overlay", prop("boolean", "开启或关闭对方双语悬浮字幕（开启语音译文播报后可独立关闭，仅听译文语音）"))
                        .put("remote_source_lang", prop("string", "听对方源语种代码（方舟默认 auto 通吃多国队友，也可指定 en / ja / ko / ru 等）"))
                        .put("remote_target_lang", prop("string", "听对方译出给我看的语种代码（默认 zh，可设 en / ja / ko 等任意目标语种）"))
                        .put(
                            "voice_mode",
                            prop(
                                "string",
                                "变声模式：ai_change / passthrough / mute",
                                enumValues = listOf("ai_change", "passthrough", "mute"),
                            ),
                        )
                        .put("ear_monitor", prop("boolean", "开启或关闭本地耳返（仅引擎运行中可开启）"))
                        .put("floating_overlay", prop("boolean", "显示或隐藏 5 瓣波浪圆悬浮球"))
                        .put("endpoint_silence_ms", prop("integer", "实时断句停顿时间（ms，范围 300~2000，推荐 300/400/600/800）"))
                        .put("vad_rms_threshold", prop("integer", "开麦触发门限 VAD RMS（范围 80~2000，室内推荐 280~380）"))
                        .put(
                            "add_target_apps",
                            JSONObject()
                                .put("type", "array")
                                .put("description", "要加入变声白名单的第三方应用包名或应用名称（受保护应用将被拒绝）")
                                .put("items", JSONObject().put("type", "string")),
                        )
                        .put(
                            "remove_target_apps",
                            JSONObject()
                                .put("type", "array")
                                .put("description", "要从变声白名单移除的应用包名或应用名称")
                                .put("items", JSONObject().put("type", "string")),
                        ),
                    idempotent = true,
                ),
            )
            // 7. prepare_voice_message
            put(
                toolDef(
                    name = "prepare_voice_message",
                    title = "文字合成语音条（支持 3.0 情感标签）",
                    description = "使用豆包 3.0 将文字合成为变声语音条（原生支持 [轻笑]、[叹气]、[耳语]、[开心]、[委屈]、[惊讶] 等行内情感标签），备好后用户在目标应用按住说话即可 0ms 灌入；也支持仅在本机试听（speak_preview，不打断实时对话）或管理当前语音条。",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop(
                                "string",
                                "操作类型：synthesize（合成待灌入语音条，默认）/ speak_preview（仅在本机试听播报，不切模式不打断实时对话）/ preview（试听当前已备语音条）/ rearm（重备已灌完语音条）/ clear（清空缓存）",
                                enumValues = listOf("synthesize", "speak_preview", "preview", "rearm", "clear"),
                            ),
                        )
                        .put("text", prop("string", "待合成的中文或英文台词，可嵌入 [轻笑]、[委屈] 等 3.0 情感标签（synthesize / speak_preview 时必填）"))
                        .put("voice", prop("string", "可选指定目标 3.0 音色名或 speaker_id（speak_preview 仅本次临时生效，不改全局默认音色）"))
                        .put("preview_locally", prop("boolean", "合成完成后是否同时在本机播放试听一遍，默认 false")),
                    openWorld = true,
                ),
            )
        }

        private fun toolDef(
            name: String,
            title: String,
            description: String,
            properties: JSONObject,
            required: List<String> = emptyList(),
            readOnly: Boolean = false,
            destructive: Boolean = false,
            idempotent: Boolean = false,
            openWorld: Boolean = false,
        ): JSONObject {
            val schema = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false)
            if (required.isNotEmpty()) {
                schema.put("required", JSONArray(required))
            }
            return JSONObject()
                .put("name", name)
                .put("title", title)
                .put("description", description)
                .put("inputSchema", schema)
                .put(
                    "annotations",
                    JSONObject()
                        .put("title", title)
                        .put("readOnlyHint", readOnly)
                        .put("destructiveHint", destructive)
                        .put("idempotentHint", idempotent)
                        .put("openWorldHint", openWorld),
                )
        }

        private fun prop(
            type: String,
            description: String,
            enumValues: List<String>? = null,
        ): JSONObject = JSONObject()
            .put("type", type)
            .put("description", description)
            .apply {
                if (!enumValues.isNullOrEmpty()) {
                    put("enum", JSONArray(enumValues))
                }
            }
    }
}
