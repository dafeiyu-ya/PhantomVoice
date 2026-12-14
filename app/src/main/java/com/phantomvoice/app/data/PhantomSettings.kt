package com.phantomvoice.app.data

import com.phantomvoice.app.translation.TranslationEngineType
import kotlinx.serialization.Serializable

@Serializable
enum class BridgeBackendMode {
    /** KernelSU / Magisk Root 模式（uid=1000，零 Hook 音频桥 + ColorOS 并发录音优先） */
    ROOT_KSU,
    /** 免 Root Shizuku 模式（uid=2000，通过无线调试/ADB Shizuku 启动音频桥与子进程采麦） */
    SHIZUKU,
}

@Serializable
enum class SceneMode {
    /** 录音发送模式（微信/QQ 语音条：先合成缓存试听 → 感知目标开录 0ms 自动灌入 + 播完震动提醒） */
    RECORD_SEND,
    /** 实时语音对话模式（游戏开麦 / 微信语音通话：低延迟边说边变实时注入） */
    REALTIME_CHAT,
    /** 实时同传翻译模式（国际游戏开麦 / 国际网络语音：边说边译为目标外语并以当前 AI 声线注入） */
    TRANSLATE,
}

fun SceneMode.isLiveStreaming(): Boolean =
    this == SceneMode.REALTIME_CHAT || this == SceneMode.TRANSLATE

@Serializable
enum class DownlinkAudioTrack(
    val audioUsage: Int,
    val label: String,
    val subtitle: String,
) {
    /** Android AudioAttributes.USAGE_VOICE_COMMUNICATION (2) */
    VOICE_COMMUNICATION(
        audioUsage = 2,
        label = "通话语音",
        subtitle = "微信、QQ、Telegram、Discord 等语音通话",
    ),
    /** Android AudioAttributes.USAGE_MEDIA (1) */
    MEDIA(
        audioUsage = 1,
        label = "媒体影音",
        subtitle = "游戏内置语音、语音条与视频音频",
    ),
    /** Android AudioAttributes.USAGE_GAME (14) */
    GAME(
        audioUsage = 14,
        label = "游戏音效",
        subtitle = "游戏音效与播报（默认不选）",
    ),
    /** Android AudioAttributes.USAGE_UNKNOWN (0) */
    UNKNOWN(
        audioUsage = 0,
        label = "未分类音轨",
        subtitle = "未声明用途的默认音频输出",
    ),
    ;

    companion object {
        val DEFAULT_SET: Set<DownlinkAudioTrack> = setOf(
            VOICE_COMMUNICATION,
            MEDIA,
            UNKNOWN,
        )

        val DEFAULT_USAGES: List<Int> = DEFAULT_SET.map { it.audioUsage }

        fun sanitizeUsages(rawUsages: Collection<Int>): List<Int> {
            val allowed = entries.map { it.audioUsage }.toSet()
            val valid = rawUsages.filter { it in allowed }.distinct()
            return valid.ifEmpty { DEFAULT_USAGES }
        }
    }
}

@Serializable
enum class VoiceMode {
    /** AI 实时变声（豆包流式 ASR → 双向流式 TTS → r_submix） */
    AI_CHANGE,
    /** 原声透传（真实麦克风 PCM 直送 r_submix，低延迟应急） */
    PASSTHROUGH,
    /** 闭麦静音（持续注入静音帧） */
    MUTE,
}

@Serializable
data class CustomVoicePreset(
    val id: String,
    val name: String,
    /** 专属 TTS 3.0 类型标识（留空为 seed-tts-3.0 标准音色；3.0 复刻音色为 seed-icl-3.0）。 */
    val resourceId: String = "",
)

@Serializable
data class DoubaoEndpointConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val resourceId: String = "",
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://openspeech.bytedance.com"
        const val DEFAULT_TTS_3_0_BASE_URL = "https://voice.cn-beijing.volces.com"
        const val DEFAULT_ASR_RESOURCE_ID = "volc.seedasr.sauc.duration"
        const val DEFAULT_TTS_RESOURCE_ID = "seed-tts-3.0"
        const val TTS_3_0_CLONE_RESOURCE_ID = "seed-icl-3.0"
    }

    fun isConfigured(): Boolean = apiKey.trim().isNotEmpty()

    override fun toString(): String =
        "DoubaoEndpointConfig(baseUrl=$baseUrl, apiKey=<redacted>, resourceId=$resourceId)"
}

@Serializable
data class ArkTranslationConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://ark.cn-beijing.volces.com"
        const val DEFAULT_MODEL = "doubao-seed-translation-250915"
    }

    fun isConfigured(): Boolean = apiKey.trim().isNotEmpty() && model.trim().isNotEmpty()

    override fun toString(): String =
        "ArkTranslationConfig(baseUrl=$baseUrl, apiKey=<redacted>, model=$model)"
}

/**
 * 火山引擎豆包同声传译 2.0（Seed LiveInterpret 2.0 / AST 2.0）配置：
 * - 官方端点：`wss://openspeech.bytedance.com/api/v4/ast/v2/translate`
 * - 固定资源标识：`volc.service_type.10053`
 * - 统一采用新版单 `X-Api-Key` 鉴权；留空时自动复用「03 · 豆包语音服务」API Key，零样本复刻本人原声讲外语。
 */
@Serializable
data class LiveInterpret2Config(
    val baseUrl: String = DEFAULT_WS_URL,
    /** 可选专属 API Key（X-Api-Key）；留空时自动复用「03 · 豆包语音服务」密钥。 */
    val apiKey: String = "",
    /** 是否开启服务端降噪（默认 false，保留原声细节供零样本声音复刻）。 */
    val denoise: Boolean = false,
) {
    companion object {
        const val DEFAULT_WS_URL = "wss://openspeech.bytedance.com/api/v4/ast/v2/translate"
        const val DEFAULT_RESOURCE_ID = "volc.service_type.10053"
    }

    fun isConfigured(): Boolean = apiKey.trim().isNotEmpty()

    override fun toString(): String =
        "LiveInterpret2Config(baseUrl=$baseUrl, apiKey=<redacted>, denoise=$denoise)"
}

@Serializable
data class PhantomSettings(
    val doubaoAsr: DoubaoEndpointConfig = DoubaoEndpointConfig(
        resourceId = DoubaoEndpointConfig.DEFAULT_ASR_RESOURCE_ID,
    ),
    val doubaoTts: DoubaoEndpointConfig = DoubaoEndpointConfig(
        resourceId = DoubaoEndpointConfig.DEFAULT_TTS_RESOURCE_ID,
    ),
    val speakerId: String = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID,
    /** 用户保存的自定义音色列表（支持复刻音色与自定义 Resource ID，切换内置音色绝不丢失）。 */
    val customVoices: List<CustomVoicePreset> = emptyList(),
    /** 目标白名单应用包名（仅允许普通第三方应用，硬件级排除系统 UID 与大肥鱼）。 */
    val targetPackages: Set<String> = emptySet(),
    /** ASR 停顿断句窗口（ms），越小首句越快，推荐 400ms。 */
    val endpointSilenceMs: Int = 400,
    /** 本地能量 VAD 触发门限（RMS 16-bit PCM，默认 320）。 */
    val vadRmsThreshold: Int = 320,
    /** 本地耳返监听（默认关闭，防止外放回声；戴耳机时可开启听自己变声效果）。 */
    val localMonitorEnabled: Boolean = false,
    /** 运行时自动展示悬浮控制球。 */
    val floatingOverlayEnabled: Boolean = true,
    /** 悬浮球停靠与拽离屏幕边缘时启用液态引力磁吸形变（默认开启，关闭后恢复经典对称圆球）。 */
    val overlayEdgeGravityEnabled: Boolean = true,
    /** 点击展开悬浮球时播放内置趣味音效（默认关闭，手机静音模式不响）。 */
    val overlayTapSoundEnabled: Boolean = false,
    /** Android 16+ 标准实况通知（状态栏胶囊 / 系统灵动岛），低版本自动忽略。 */
    val liveUpdateNotificationEnabled: Boolean = true,
    /** 启动时默认模式。 */
    val voiceMode: VoiceMode = VoiceMode.AI_CHANGE,
    /** 处理场景模式：实时对话 / 实时翻译 / 录音发送。 */
    val sceneMode: SceneMode = SceneMode.REALTIME_CHAT,
    /** 录音发送模式下，整段变声音频灌入完成后轻震提醒松手。 */
    val vibrateOnInjectDone: Boolean = true,
    /** 录音发送模式是否开启「变声翻译」（火山方舟翻译 + 豆包 3.0 声线，默认关闭）。 */
    val recordTranslateEnabled: Boolean = false,
    /** 录音发送模式「变声翻译」目标语种代码（独立于实时翻译，默认英语 "en"）。 */
    val recordTargetLang: String = "en",
    /** 实时对话模式下启用增量分句提前合成（边说边变，大幅降低首句延迟）。 */
    val realtimeIncrementalEnabled: Boolean = true,
    /** 是否开启本机回环 MCP 服务（供大肥鱼等本地 AI Agent 联动控制幻声AI）。 */
    val mcpServerEnabled: Boolean = false,
    /** 本地 MCP 服务端口（仅绑定 127.0.0.1，默认 18765）。 */
    val mcpServerPort: Int = DEFAULT_MCP_PORT,
    /** 本地 MCP Bearer Token 鉴权密钥（首次开启自动随机生成，永不对外暴露豆包 API Key）。 */
    val mcpBearerToken: String = "",
    /** 可选：开启 MCP 时挂载 1px 全透明悬浮窗锚点，防止 ColorOS 等系统墓碑冻结本地端口。 */
    val mcpOverlayKeepAlive: Boolean = false,
    /** 实时翻译引擎方案（方案 C 双引擎自由切换：方舟翻译 + 3.0 声线 / 同声传译 2.0）。 */
    val translationEngine: TranslationEngineType = TranslationEngineType.ARK_SEED_TRANSLATION,
    /** 火山方舟（Volcengine Ark）翻译模型配置。 */
    val arkTranslation: ArkTranslationConfig = ArkTranslationConfig(),
    /** 豆包同声传译 2.0（Seed LiveInterpret 2.0）配置。 */
    val liveInterpret2: LiveInterpret2Config = LiveInterpret2Config(),
    /** 实时翻译源语种代码（如 "zh" / "en" / "auto"）。 */
    val translationSourceLang: String = "zh",
    /** 实时翻译目标语种代码（如 "en" / "ja" / "ko" / "zh"）。 */
    val translationTargetLang: String = "en",
    /** 实时翻译二期：开启白名单 App 播放回环内录，默认保留对方原声并实时输出悬浮双语字幕（默认关闭）。 */
    val remoteListenEnabled: Boolean = false,
    /** 开启「翻译对方声音」：戴耳机时彻底静音已选拾音轨原声，直接语音播报译文（默认关闭，仅双语字幕）。 */
    val remoteVoiceDubbingEnabled: Boolean = false,
    /** 是否在屏幕上显示听对方悬浮双语字幕条（默认开启；关闭后不弹悬浮字幕，可纯听译文或在抽屉内查看）。 */
    val remoteSubtitleOverlayEnabled: Boolean = true,
    /** 听对方字幕的源语种（方舟支持 "auto" 多语自动识别，同传 2.0 自动回落具体语种如 "en"）。 */
    val remoteSourceLang: String = "auto",
    /** 听对方字幕的译出目标语种（默认译为中文 "zh" 供自己阅读）。 */
    val remoteTargetLang: String = "zh",
    /** 底层音频桥授权后端：Root（KernelSU）或免 Root Shizuku。 */
    val bridgeBackendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU,
    /** 悬浮双语字幕条默认点击穿透不挡游戏操作，设为 false 可临时拖动调整字幕位置。 */
    val subtitleOverlayTouchLocked: Boolean = true,
    /** 下行字幕拾音轨多选（默认通话 + 媒体 + 未分类，主动过滤游戏引擎音效；至少保留 1 轨）。 */
    val remoteCaptureTracks: Set<DownlinkAudioTrack> = DownlinkAudioTrack.DEFAULT_SET,
) {
    companion object {
        const val DEFAULT_MCP_PORT = 18765
    }

    fun effectiveAsrConfig(): DoubaoEndpointConfig = doubaoAsr

    fun effectiveTtsConfig(): DoubaoEndpointConfig {
        val base = doubaoTts.copy(
            baseUrl = doubaoAsr.baseUrl,
            apiKey = doubaoAsr.apiKey,
        )
        val trimmedSpeaker = speakerId.trim()
        val custom = customVoices.firstOrNull { it.id.trim() == trimmedSpeaker }
        val targetRes = if (custom != null && DoubaoVoicePresets.isV3Clone(custom.resourceId)) {
            DoubaoEndpointConfig.TTS_3_0_CLONE_RESOURCE_ID
        } else {
            DoubaoEndpointConfig.DEFAULT_TTS_RESOURCE_ID
        }
        return base.copy(resourceId = targetRes)
    }

    /** 解析同声传译 2.0 实际生效配置：专属 Key 留空时自动复用「03 · 豆包语音服务」API Key。 */
    fun effectiveLiveInterpret2Config(): LiveInterpret2Config {
        val resolvedKey = liveInterpret2.apiKey.trim().ifEmpty { doubaoAsr.apiKey.trim() }
        return liveInterpret2.copy(apiKey = resolvedKey)
    }

    fun isActiveTranslationConfigured(): Boolean = when (translationEngine) {
        TranslationEngineType.ARK_SEED_TRANSLATION -> arkTranslation.isConfigured()
        TranslationEngineType.LIVE_INTERPRET_2 -> effectiveLiveInterpret2Config().isConfigured()
    }

    /** 解析生效的下行拾音轨集合（若持久化数据意外为空，安全回落至默认 3 轨）。 */
    fun effectiveRemoteCaptureTracks(): Set<DownlinkAudioTrack> =
        remoteCaptureTracks.ifEmpty { DownlinkAudioTrack.DEFAULT_SET }

    /** 切换单条下行拾音轨；至少保留 1 条已选轨，避免音频桥下行采集规则为空。 */
    fun toggleRemoteCaptureTrack(track: DownlinkAudioTrack): PhantomSettings {
        val current = effectiveRemoteCaptureTracks()
        val next = if (track in current) {
            if (current.size <= 1) return this
            current - track
        } else {
            current + track
        }
        return copy(remoteCaptureTracks = next)
    }
}

/** 永久受保护、禁止被勾选进变声白名单的包名。 */
object ProtectedPackages {
    const val DAFEIIYU = "io.github.mangi.eta"
    const val SELF = "com.phantomvoice.app"
    const val OPLUS_AI_CALL = "com.oplus.aicall"
    const val OPLUS_VDC = "com.oplus.vdc"

    val forbidden: Set<String> = setOf(
        DAFEIIYU,
        SELF,
        OPLUS_AI_CALL,
        OPLUS_VDC,
        "android",
        "com.android.phone",
        "com.android.server.telecom",
    )

    fun isAllowedTarget(packageName: String, uid: Int): Boolean {
        if (uid < 10000) return false
        if (packageName in forbidden) return false
        return true
    }
}
