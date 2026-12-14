package com.phantomvoice.app.translation

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable

/**
 * 实时翻译引擎方案枚举（方案 C 架构预留）：
 * - [ARK_SEED_TRANSLATION]：一期默认落地，复用现有豆包流式 ASR + 火山方舟豆包翻译大模型 + 豆包 3.0 声线，
 *   支持 69 款变声音色 + 28 国语种低成本高质量翻译；
 * - [LIVE_INTERPRET_2]：二期预留，接入火山引擎豆包同声传译 2.0 端到端 WebSocket（零样本声音复刻 + 极低延迟）。
 */
@Serializable
enum class TranslationEngineType {
    ARK_SEED_TRANSLATION,
    LIVE_INTERPRET_2,
}

data class TranslationLanguage(
    val code: String,
    val nameZh: String,
    val shortZh: String,
    val nativeName: String,
)

object TranslationLanguages {
    const val AUTO = "auto"

    val all: List<TranslationLanguage> = listOf(
        TranslationLanguage(AUTO, "自动识别", "自动", "Auto"),
        TranslationLanguage("zh", "中文", "中", "中文"),
        TranslationLanguage("en", "英语", "英", "English"),
        TranslationLanguage("ja", "日语", "日", "日本語"),
        TranslationLanguage("ko", "韩语", "韩", "한국어"),
        TranslationLanguage("ru", "俄语", "俄", "Русский"),
        TranslationLanguage("es", "西班牙语", "西", "Español"),
        TranslationLanguage("fr", "法语", "法", "Français"),
        TranslationLanguage("de", "德语", "德", "Deutsch"),
        TranslationLanguage("pt", "葡萄牙语", "葡", "Português"),
        TranslationLanguage("th", "泰语", "泰", "ไทย"),
        TranslationLanguage("vi", "越南语", "越", "Tiếng Việt"),
        TranslationLanguage("id", "印尼语", "印", "Bahasa Indonesia"),
        TranslationLanguage("ar", "阿拉伯语", "阿", "العربية"),
        TranslationLanguage("it", "意大利语", "意", "Italiano"),
    )

    val sourceOptions: List<TranslationLanguage> = all

    val targetOptions: List<TranslationLanguage> = all.filter { it.code != AUTO }

    fun findByCode(code: String): TranslationLanguage? {
        val norm = code.trim().lowercase()
        return all.firstOrNull { it.code == norm }
    }

    fun normalizeSource(code: String): String =
        findByCode(code)?.code ?: "zh"

    fun normalizeTarget(code: String): String {
        val found = findByCode(code)
        return if (found != null && found.code != AUTO) found.code else "en"
    }

    fun displayName(code: String): String = findByCode(code)?.nameZh ?: code

    fun shortName(code: String): String = findByCode(code)?.shortZh ?: code

    fun shortPairLabel(sourceCode: String, targetCode: String): String =
        "${shortName(sourceCode)}→${shortName(targetCode)}"

    fun swapPair(sourceCode: String, targetCode: String): Pair<String, String> {
        val src = normalizeSource(sourceCode)
        val tgt = normalizeTarget(targetCode)
        return if (src == AUTO) {
            val nextTarget = if (tgt == "zh") "en" else "zh"
            tgt to nextTarget
        } else if (src == tgt) {
            src to if (src == "zh") "en" else "zh"
        } else {
            tgt to src
        }
    }

    /**
     * 判断当前引擎 + 目标语种是否支持将源语种设为「自动识别（auto）」：
     * - 方舟翻译：支持全部目标语种自动识别；
     * - 同声传译 2.0：官方有限支持 `auto -> zh` 与 `auto -> en`（中英混排自动识别）。
     */
    fun supportsAutoSource(engineType: TranslationEngineType, targetCode: String): Boolean {
        if (engineType == TranslationEngineType.ARK_SEED_TRANSLATION) return true
        val tgt = normalizeTarget(targetCode)
        return tgt == "zh" || tgt == "en"
    }

    /** 统一源语种变更归一化（保留用户刚选的源语种，冲突时优先调整目标语种）。 */
    fun applySourceChange(
        newSourceCode: String,
        currentTargetCode: String,
        engineType: TranslationEngineType,
    ): Pair<String, String> {
        val rawSrc = normalizeSource(newSourceCode)
        val rawTgt = normalizeTarget(currentTargetCode)
        return if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
            enforceAst2Pair(rawSrc, rawTgt, preferKeepSource = true)
        } else {
            val nextTgt = if (rawSrc != AUTO && rawSrc == rawTgt) {
                if (rawSrc == "zh") "en" else "zh"
            } else {
                rawTgt
            }
            rawSrc to nextTgt
        }
    }

    /** 统一目标语种变更归一化（保留用户刚选的目标语种，冲突时优先调整源语种）。 */
    fun applyTargetChange(
        currentSourceCode: String,
        newTargetCode: String,
        engineType: TranslationEngineType,
    ): Pair<String, String> {
        val rawSrc = normalizeSource(currentSourceCode)
        val rawTgt = normalizeTarget(newTargetCode)
        return if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
            enforceAst2Pair(rawSrc, rawTgt, preferKeepSource = false)
        } else {
            val nextSrc = if (rawSrc != AUTO && rawSrc == rawTgt) {
                if (rawTgt == "zh") "en" else "zh"
            } else {
                rawSrc
            }
            nextSrc to rawTgt
        }
    }

    /** 统一互换语种归一化。 */
    fun applySwap(
        currentSourceCode: String,
        currentTargetCode: String,
        engineType: TranslationEngineType,
    ): Pair<String, String> {
        val (s, t) = swapPair(currentSourceCode, currentTargetCode)
        return if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
            enforceAst2Pair(s, t, preferKeepSource = false)
        } else {
            s to t
        }
    }

    /**
     * 解析独立「听对方字幕」的生效语种对（与「我说给对方」完全解耦，互不乱反转）：
     * - [TranslationEngineType.ARK_SEED_TRANSLATION]：支持 `auto` 自动识别（中英流式直识；日/韩/俄等其他外语推荐手动选择以走定向多语识别），也支持手动指定全部 14 语种；
     * - [TranslationEngineType.LIVE_INTERPRET_2]：官方有限支持 `auto -> zh/en`，其他目标语自动回落具体源语种，且至少一侧为中文或英语。
     */
    fun resolveRemotePair(
        remoteSourceCode: String,
        remoteTargetCode: String,
        engineType: TranslationEngineType,
    ): Pair<String, String> {
        val tgt = normalizeTarget(remoteTargetCode)
        val src = normalizeSource(remoteSourceCode)
        return if (engineType == TranslationEngineType.ARK_SEED_TRANSLATION) {
            src to tgt
        } else {
            enforceAst2Pair(src, tgt, preferKeepSource = false)
        }
    }

    /**
     * 解析「我说给对方」的生效语种对：
     * - 方舟支持全部语种自由组合（含 `auto`）；
     * - 同传 2.0 有限支持 `auto -> zh/en`，且至少一侧为中文或英语。
     */
    fun resolveOutgoingPair(
        sourceCode: String,
        targetCode: String,
        engineType: TranslationEngineType,
    ): Pair<String, String> {
        val tgt = normalizeTarget(targetCode)
        val src = normalizeSource(sourceCode)
        return if (engineType == TranslationEngineType.ARK_SEED_TRANSLATION) {
            src to tgt
        } else {
            enforceAst2Pair(src, tgt, preferKeepSource = false)
        }
    }

    /**
     * 同声传译 2.0 协议合法性兜底：
     * 1. 官方有限支持 `auto -> zh` 与 `auto -> en`（中英混排自动识别）；其他目标语种不支持 `auto` 时自动推导具体源语种；
     * 2. 源语种与目标语种不可相同；
     * 3. 源语种或目标语种至少有一侧为中文（`zh`）或英语（`en`）。
     */
    fun enforceAst2Pair(
        sourceCode: String,
        targetCode: String,
        preferKeepSource: Boolean = false,
    ): Pair<String, String> {
        var tgt = normalizeTarget(targetCode)
        val normSrc = normalizeSource(sourceCode)
        if (normSrc == AUTO && (tgt == "zh" || tgt == "en")) {
            return AUTO to tgt
        }
        var src = resolveConcreteSource(normSrc, tgt)
        if (src == tgt) {
            if (preferKeepSource) {
                tgt = if (src == "zh") "en" else "zh"
            } else {
                src = if (tgt == "zh") "en" else "zh"
            }
        }
        val hasZhOrEn = src == "zh" || src == "en" || tgt == "zh" || tgt == "en"
        if (!hasZhOrEn) {
            if (preferKeepSource) {
                tgt = "zh"
            } else {
                src = "zh"
            }
        }
        return src to tgt
    }

    /** 同声传译 2.0 实际发送源语种解析：仅 `auto -> zh/en` 直传 `auto`，其余自动落回具体语种。 */
    fun resolveAst2Source(sourceCode: String, targetCode: String): String {
        val tgt = normalizeTarget(targetCode)
        val normSrc = normalizeSource(sourceCode)
        return if (normSrc == AUTO && (tgt == "zh" || tgt == "en")) {
            AUTO
        } else {
            resolveConcreteSource(normSrc, tgt)
        }
    }

    /** 将 `auto` 按目标语种推导为具体源语种（兜底辅助函数）。 */
    fun resolveConcreteSource(sourceCode: String, targetCode: String): String {
        val src = normalizeSource(sourceCode)
        if (src != AUTO) return src
        val tgt = normalizeTarget(targetCode)
        return if (tgt == "zh") "en" else "zh"
    }
}

data class TranslationRequest(
    val text: String,
    val sourceLang: String,
    val targetLang: String,
)

data class TranslationResult(
    val translatedText: String,
    val latencyMs: Long,
    val engineName: String,
)

/**
 * 文本翻译引擎统一抽象（方案 B 串联管线核心接口）。
 */
interface TextTranslationEngine {
    val engineType: TranslationEngineType
    suspend fun translate(request: TranslationRequest): TranslationResult
}

/**
 * 端到端语音同传引擎接口（方案 A：豆包同声传译 2.0，支持 s2s 语音复刻与 s2t 纯字幕）。
 */
interface RealtimeSpeechTranslationEngine {
    val engineType: TranslationEngineType
    suspend fun runSession(
        sourceLang: String,
        targetLang: String,
        audioFrames16k: ReceiveChannel<ByteArray>,
        mode: String = "s2s",
        streamAudioChunks: Boolean = false,
        onSourceSubtitle: (String) -> Unit,
        onTranslatedSubtitle: (String) -> Unit,
        onTranslatedAudio24k: (ByteArray) -> Unit,
        onTranslatedAudioSentenceEnd: () -> Unit = {},
    )
}
