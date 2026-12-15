package com.phantomvoice.app.service

import com.phantomvoice.app.bridge.ShizukuAvailability
import com.phantomvoice.app.bridge.ShizukuStatus
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.translation.TranslationEngineType

enum class StartBlockerAction {
    GO_APPS,
    GO_SETTINGS,
    OPEN_SHIZUKU,
    REQUEST_SHIZUKU,
    SWITCH_TO_ROOT,
    SWITCH_TO_SHIZUKU,
    OPEN_APP_SETTINGS,
}

enum class StartBlockerSettingsSection {
    NONE,
    DOUBAO_API,
    TRANSLATION_ENGINE,
}

data class StartPreflightBlocker(
    val title: String,
    val message: String,
    val primaryLabel: String,
    val primaryAction: StartBlockerAction,
    val settingsSection: StartBlockerSettingsSection = StartBlockerSettingsSection.NONE,
    val secondaryLabel: String = "知道了",
)

/**
 * 启动前友好预检拦截器：
 * 在拉起前台服务与音频桥之前，提前核验白名单、密钥、Shizuku/Root 权限；
 * 未就绪时拒绝启动并给出清晰暖纸引导，避免先弹通知栏再炸红态错误。
 */
object StartPreflightGuard {

    fun evaluate(
        settings: PhantomSettings,
        shizukuStatus: ShizukuStatus?,
        rootAvailable: Boolean?,
    ): StartPreflightBlocker? {
        evaluateConfig(settings)?.let { return it }
        return when (settings.bridgeBackendMode) {
            BridgeBackendMode.SHIZUKU -> evaluateShizuku(shizukuStatus)
            BridgeBackendMode.ROOT_KSU -> evaluateRoot(rootAvailable)
        }
    }

    /**
     * 仅校验启动所需的业务配置（白名单非空 + 语音/翻译密钥就绪），不含后端 Root/Shizuku 探活。
     * 供 UI 预检、服务启动与本地 MCP 共享同一真相源。
     */
    fun evaluateConfig(settings: PhantomSettings): StartPreflightBlocker? {
        if (settings.targetPackages.isEmpty()) {
            return StartPreflightBlocker(
                title = "请先选择目标应用",
                message = "尚未勾选需要接管麦克风的应用。请先前往「应用」页勾选至少一个目标应用（如微信、QQ、Telegram）后再启动。",
                primaryLabel = "去选择应用",
                primaryAction = StartBlockerAction.GO_APPS,
            )
        }
        return evaluateSpeechKeys(settings)
    }

    /**
     * 仅校验当前场景/模式所需的火山语音与翻译密钥配置，供已独立解析目标 UID 的服务层直接复用。
     */
    fun evaluateSpeechKeys(settings: PhantomSettings): StartPreflightBlocker? {
        val usingStandaloneAst2 = settings.sceneMode == SceneMode.TRANSLATE &&
            settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        val usingArkTranslate = settings.sceneMode == SceneMode.TRANSLATE &&
            settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION
        val usingRecordArkTranslate = settings.sceneMode == SceneMode.RECORD_SEND &&
            settings.recordTranslateEnabled
        val needsRemoteTranslationKeys = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
        val needsRecordSendAiKeys = settings.sceneMode == SceneMode.RECORD_SEND && settings.voiceMode == VoiceMode.PASSTHROUGH
        if (settings.voiceMode == VoiceMode.AI_CHANGE || needsRemoteTranslationKeys || needsRecordSendAiKeys) {
            val speechConfigured = if (usingStandaloneAst2) {
                settings.effectiveLiveInterpret2Config().isConfigured()
            } else {
                settings.effectiveAsrConfig().isConfigured() && settings.effectiveTtsConfig().isConfigured()
            }
            if (!speechConfigured) {
                val hint = if (usingStandaloneAst2) {
                    "请先在「设置 → 03 / 04」填写同声传译 2.0 密钥后再启动。"
                } else {
                    "请先在「设置 → 03 · 豆包语音服务」填写火山引擎 API Key 后再启动。"
                }
                return StartPreflightBlocker(
                    title = "尚未配置语音服务密钥",
                    message = hint,
                    primaryLabel = "前往设置",
                    primaryAction = StartBlockerAction.GO_SETTINGS,
                    settingsSection = if (usingStandaloneAst2) {
                        StartBlockerSettingsSection.TRANSLATION_ENGINE
                    } else {
                        StartBlockerSettingsSection.DOUBAO_API
                    },
                )
            }
            if ((usingArkTranslate || usingRecordArkTranslate) && !settings.arkTranslation.isConfigured()) {
                val msg = if (usingRecordArkTranslate) {
                    "当前已开启「录音发送 · 变声翻译」，请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key，或先关闭变声翻译后再启动。"
                } else {
                    "当前实时翻译使用「火山方舟」引擎，请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key，或切换为「同声传译 2.0」后再启动。"
                }
                return StartPreflightBlocker(
                    title = "尚未配置方舟翻译密钥",
                    message = msg,
                    primaryLabel = "前往设置",
                    primaryAction = StartBlockerAction.GO_SETTINGS,
                    settingsSection = StartBlockerSettingsSection.TRANSLATION_ENGINE,
                )
            }
        }
        return null
    }

    fun evaluateShizuku(status: ShizukuStatus?): StartPreflightBlocker? {
        return when (status?.availability) {
            ShizukuAvailability.READY -> null
            ShizukuAvailability.NOT_INSTALLED, null -> StartPreflightBlocker(
                title = "未安装 Shizuku",
                message = "当前已选择「Shizuku（免 Root）」模式，检测到本机尚未安装 Shizuku。请先安装并开启无线调试启动 Shizuku，或切换为 Root 模式。",
                primaryLabel = "切换至 Root 模式",
                primaryAction = StartBlockerAction.SWITCH_TO_ROOT,
            )
            ShizukuAvailability.NOT_RUNNING -> StartPreflightBlocker(
                title = "Shizuku 服务未启动",
                message = "检测到 Shizuku 尚未运行，无法建立免 Root 音频通道。请先打开 Shizuku 完成无线调试启动后再试。",
                primaryLabel = "打开 Shizuku",
                primaryAction = StartBlockerAction.OPEN_SHIZUKU,
            )
            ShizukuAvailability.NEEDS_PERMISSION -> StartPreflightBlocker(
                title = "需要授予 Shizuku 权限",
                message = "Shizuku 已在运行，但尚未向幻声AI 开放授权。请点击下方按钮完成授权后再启动引擎。",
                primaryLabel = "立即授权 Shizuku",
                primaryAction = StartBlockerAction.REQUEST_SHIZUKU,
            )
        }
    }

    fun evaluateRoot(rootAvailable: Boolean?): StartPreflightBlocker? {
        if (rootAvailable == true) return null
        return StartPreflightBlocker(
            title = "未检测到 Root 授权",
            message = "当前处于「Root（KernelSU）」模式，未能获取到超级用户权限。请先在 KernelSU 中授予幻声AI Root 权限，或切换为 Shizuku 免 Root 模式。",
            primaryLabel = "切换至 Shizuku",
            primaryAction = StartBlockerAction.SWITCH_TO_SHIZUKU,
        )
    }

    fun micPermissionDeniedBlocker(): StartPreflightBlocker = StartPreflightBlocker(
        title = "需要麦克风录音权限",
        message = "未获得麦克风录音权限，无法启动语音引擎。请在系统权限设置中为幻声AI 开启「麦克风」权限后再启动。",
        primaryLabel = "前往权限设置",
        primaryAction = StartBlockerAction.OPEN_APP_SETTINGS,
    )
}
