package com.phantomvoice.app.mcp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.phantomvoice.app.bridge.AudioBridgeHost
import com.phantomvoice.app.bridge.ShizukuBridgeHelper
import com.phantomvoice.app.data.AppWhitelistProvider
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.ProtectedPackages
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.SettingsStore
import com.phantomvoice.app.data.VoiceCategory
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.data.VoicePreset
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.SmoothPreviewPlayer
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.service.VoiceChangerService
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 幻声AI MCP 工具执行器：
 * - 实现 7 个业务工具（状态查询 / 音色检索 / 白名单查询 / 启动 / 停止 / 热改配置 / 3.0 情感语音条合成）；
 * - 严格执行 [ProtectedPackages] 硬隔离，永不读取或返回任何火山引擎 API Key 与 MCP Token。
 */
class PhantomMcpToolExecutor(
    private val context: Context,
    private val settingsStore: SettingsStore,
) : McpToolExecutor {

    override suspend fun execute(name: String, arguments: JSONObject): McpToolCallResult = when (name) {
        "get_status" -> handleGetStatus(arguments)
        "list_voices" -> handleListVoices(arguments)
        "list_target_apps" -> handleListTargetApps(arguments)
        "start_voice_changer" -> handleStartEngine(arguments)
        "stop_voice_changer" -> handleStopEngine()
        "update_voice_settings" -> handleUpdateSettings(arguments)
        "prepare_voice_message" -> handlePrepareVoiceMessage(arguments)
        else -> McpToolCallResult(
            text = "未知工具：$name",
            isError = true,
        )
    }

    private suspend fun handleGetStatus(args: JSONObject = JSONObject()): McpToolCallResult {
        val includeTranscript = args.optBoolean("include_transcript", false)
        val settings = settingsStore.current()
        val runtime = PhantomRuntimeHub.snapshot.value
        val voiceName = DoubaoVoicePresets.displayName(settings.speakerId, settings.customVoices)
        val voiceTag = DoubaoVoicePresets.displayTag(settings.speakerId, settings.customVoices)
        val apiReady = settings.effectiveAsrConfig().isConfigured() && settings.effectiveTtsConfig().isConfigured()
        val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val headsetConnected = context.getSystemService(AudioManager::class.java)
            ?.let { HeadsetAudioGuard.isHeadsetOutputConnected(it) }
            ?: runtime.headsetConnected

        val data = JSONObject()
            .put("engine_state", runtime.runState.name.lowercase())
            .put("status_message", runtime.statusMessage)
            .put("scene_mode", settings.sceneMode.name.lowercase())
            .put("voice_mode", settings.voiceMode.name.lowercase())
            .put("speaker_id", settings.speakerId)
            .put("speaker_name", voiceName)
            .put("speaker_tag", voiceTag)
            .put("ear_monitor_enabled", settings.localMonitorEnabled)
            .put("headset_connected", headsetConnected)
            .put("floating_overlay_enabled", settings.floatingOverlayEnabled)
            .put("endpoint_silence_ms", settings.endpointSilenceMs)
            .put("vad_rms_threshold", settings.vadRmsThreshold)
            .put("target_packages", JSONArray(settings.targetPackages.sorted()))
            .put("target_app_count", settings.targetPackages.size)
            .put("api_configured", apiReady)
            .put("ark_translation_configured", settings.arkTranslation.isConfigured())
            .put("live_interpret_2_configured", settings.effectiveLiveInterpret2Config().isConfigured())
            .put("mic_permission_granted", micGranted)
            .put("overlay_permission_granted", Settings.canDrawOverlays(context))
            .put(
                "translation",
                JSONObject()
                    .put("engine", settings.translationEngine.name.lowercase())
                    .put("source_lang", settings.translationSourceLang)
                    .put("target_lang", settings.translationTargetLang)
                    .put("pair_label", TranslationLanguages.shortPairLabel(settings.translationSourceLang, settings.translationTargetLang))
                    .put("ark_configured", settings.arkTranslation.isConfigured())
                    .put("live_interpret_2_configured", settings.effectiveLiveInterpret2Config().isConfigured())
                    .put("remote_listen_enabled", settings.remoteListenEnabled)
                    .put("remote_source_lang", settings.remoteSourceLang)
                    .put("remote_target_lang", settings.remoteTargetLang)
                    .put("remote_speak_translation", settings.remoteSpeakTranslation)
                    .put("remote_mute_original_voice", settings.remoteMuteOriginalVoice)
                    .put("remote_original_muted", runtime.telemetry.remoteOriginalMuted)
                    .put("remote_capture_ready", runtime.telemetry.remoteCaptureReady)
                    .put("last_latency_ms", runtime.metrics.lastTranslationLatencyMs)
                    .apply {
                        if (includeTranscript) {
                            put("remote_source_subtitle", runtime.remoteSourceSubtitle)
                            put("remote_translated_subtitle", runtime.remoteTranslatedSubtitle)
                            put("last_translated_text", runtime.metrics.lastTranslatedText)
                        }
                    },
            )
            .put(
                "staged_clip",
                JSONObject()
                    .put("state", runtime.metrics.stagedState.name.lowercase())
                    .put("has_clip", runtime.metrics.stagedHasClip)
                    .put("clip_id", runtime.metrics.stagedClipId)
                    .put("duration_ms", runtime.metrics.stagedDurationMs)
                    .put("remaining_ms", runtime.metrics.stagedRemainingMs)
                    .apply {
                        if (includeTranscript) {
                            put("text", runtime.metrics.stagedText)
                        }
                    },
            )
            .put(
                "audio_bridge",
                JSONObject()
                    .put("backend_mode", settings.bridgeBackendMode.name.lowercase())
                    .put("bridge_uid", runtime.telemetry.bridgeUid)
                    .put("mic_device", runtime.telemetry.micDevice)
                    .put("track_device", runtime.telemetry.trackDevice)
                    .put("target_rec_device", runtime.telemetry.targetRecDevice)
                    .put("silenced_alert", runtime.telemetry.silenced),
            )

        val stateLabel = when (runtime.runState) {
            EngineRunState.RUNNING -> "运行中"
            EngineRunState.STARTING -> "启动中"
            EngineRunState.STOPPED -> "已停止（待命）"
            EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "通话退让中"
            EngineRunState.ERROR -> "异常"
        }
        val sceneLabel = when (settings.sceneMode) {
            SceneMode.REALTIME_CHAT -> "实时对话"
            SceneMode.TRANSLATE -> "实时翻译（${TranslationLanguages.shortPairLabel(settings.translationSourceLang, settings.translationTargetLang)}）"
            SceneMode.RECORD_SEND -> "录音发送"
        }
        val modeLabel = when (settings.voiceMode) {
            VoiceMode.AI_CHANGE -> "AI 变声"
            VoiceMode.PASSTHROUGH -> "原声透传"
            VoiceMode.MUTE -> "闭麦静音"
        }
        val summary = buildString {
            append("幻声AI 状态：$stateLabel")
            append("｜场景：$sceneLabel｜模式：$modeLabel")
            append("｜音色：$voiceName（$voiceTag）")
            append("｜耳返：${if (settings.localMonitorEnabled) "开" else "关"}")
            append("｜白名单：${settings.targetPackages.size} 个应用")
            if (runtime.metrics.stagedHasClip) {
                append("｜已备语音条：${runtime.metrics.stagedDurationMs / 1000.0}s")
            }
            if (runtime.statusMessage.isNotBlank()) {
                append("｜提示：${runtime.statusMessage}")
            }
        }
        return McpToolCallResult(text = summary, structuredContent = data)
    }

    private suspend fun handleListVoices(args: JSONObject): McpToolCallResult {
        val settings = settingsStore.current()
        val query = args.optString("query", "").trim()
        val categoryRaw = args.optString("category", "all").trim().lowercase()
        val limit = args.optInt("limit", 25).coerceIn(1, 80)

        val category = when (categoryRaw) {
            "custom" -> VoiceCategory.CUSTOM
            "zh_female" -> VoiceCategory.ZH_FEMALE
            "zh_male" -> VoiceCategory.ZH_MALE
            "dialect" -> VoiceCategory.DIALECT
            "english" -> VoiceCategory.ENGLISH
            else -> VoiceCategory.ALL
        }

        val matched = DoubaoVoicePresets.filter(category, query, settings.customVoices)
        val sliced = matched.take(limit)
        val arr = JSONArray()
        for (v in sliced) {
            arr.put(
                JSONObject()
                    .put("speaker_id", v.id)
                    .put("name", v.name)
                    .put("tag", v.tag)
                    .put("scene", v.scene)
                    .put("selected", v.id == settings.speakerId),
            )
        }
        val data = JSONObject()
            .put("total_matched", matched.size)
            .put("returned", sliced.size)
            .put("current_speaker_id", settings.speakerId)
            .put("current_speaker_name", DoubaoVoicePresets.displayName(settings.speakerId, settings.customVoices))
            .put("voices", arr)

        val text = if (sliced.isEmpty()) {
            "未找到匹配「$query」的豆包 3.0 音色。可放宽关键词或按分类（zh_female / zh_male / dialect / english / custom）查询。"
        } else {
            val lines = sliced.joinToString("\n") { v ->
                val mark = if (v.id == settings.speakerId) " [当前]" else ""
                "- ${v.name}（${v.tag} · ${v.scene}）-> ${v.id}$mark"
            }
            "共匹配 ${matched.size} 款豆包 3.0 音色（显示前 ${sliced.size} 款）：\n$lines"
        }
        return McpToolCallResult(text = text, structuredContent = data)
    }

    private suspend fun handleListTargetApps(args: JSONObject): McpToolCallResult {
        val settings = settingsStore.current()
        val query = args.optString("query", "").trim()
        val selectedOnly = args.optBoolean("selected_only", false)
        val allApps = withContext(Dispatchers.IO) {
            AppWhitelistProvider.loadSelectableApps(context)
        }
        val filtered = allApps.filter { app ->
            val selected = app.packageName in settings.targetPackages
            if (selectedOnly && !selected) return@filter false
            if (query.isEmpty()) return@filter true
            app.label.contains(query, ignoreCase = true) ||
                app.packageName.contains(query, ignoreCase = true)
        }.take(40)

        val arr = JSONArray()
        for (app in filtered) {
            arr.put(
                JSONObject()
                    .put("label", app.label)
                    .put("package_name", app.packageName)
                    .put("selected", app.packageName in settings.targetPackages)
                    .put("has_record_audio", app.hasAudioPermission),
            )
        }
        val data = JSONObject()
            .put("selected_packages", JSONArray(settings.targetPackages.sorted()))
            .put("apps", arr)

        val text = if (filtered.isEmpty()) {
            if (selectedOnly) "当前尚未勾选任何目标应用。" else "未找到匹配「$query」的可接入第三方应用。"
        } else {
            val lines = filtered.joinToString("\n") { app ->
                val state = if (app.packageName in settings.targetPackages) "[已勾选]" else "[未勾选]"
                "- $state ${app.label}（${app.packageName}）"
            }
            "当前已勾选 ${settings.targetPackages.size} 个目标应用；本次匹配 ${filtered.size} 个：\n$lines"
        }
        return McpToolCallResult(text = text, structuredContent = data)
    }

    private suspend fun handleStartEngine(args: JSONObject): McpToolCallResult {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            return McpToolCallResult(
                text = "无法启动：尚未授予幻声AI「麦克风录音」权限，请先打开幻声AI 授予一次录音权限。",
                isError = true,
            )
        }

        val (preApply, patchTransform) = prepareSettingsPatch(args, allowEarMonitorWhenStopped = true)
        if (preApply.isError || patchTransform == null) return preApply

        val updated = patchTransform(settingsStore.current())
        if (updated.targetPackages.isEmpty()) {
            return McpToolCallResult(
                text = "无法启动：尚未勾选任何目标应用。请先调用 list_target_apps 查找并添加到白名单（例如微信、QQ、Telegram）。",
                isError = true,
            )
        }
        val usingStandaloneAst2 = updated.sceneMode == SceneMode.TRANSLATE &&
            updated.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        val usingArkTranslate = updated.sceneMode == SceneMode.TRANSLATE &&
            updated.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION
        if (updated.voiceMode == VoiceMode.AI_CHANGE) {
            if (usingStandaloneAst2) {
                if (!updated.effectiveLiveInterpret2Config().isConfigured()) {
                    return McpToolCallResult(
                        text = "无法启动：尚未在幻声AI「设置 → 豆包语音服务」或「同声传译 2.0」填写火山引擎 API Key（出于安全原因，MCP 不提供密钥写入）。",
                        isError = true,
                    )
                }
            } else if (!updated.effectiveAsrConfig().isConfigured() || !updated.effectiveTtsConfig().isConfigured()) {
                return McpToolCallResult(
                    text = "无法启动：尚未在幻声AI「设置 → 豆包语音服务」填写火山引擎 API Key（出于安全原因，MCP 不提供密钥写入）。",
                    isError = true,
                )
            } else if (usingArkTranslate && !updated.arkTranslation.isConfigured()) {
                return McpToolCallResult(
                    text = "无法启动：当前实时翻译使用「火山方舟」引擎，尚未在幻声AI「设置 → 04 翻译引擎」填写火山方舟 API Key（或先切换为同声传译 2.0）。",
                    isError = true,
                )
            }
        }

        val curState = PhantomRuntimeHub.snapshot.value.runState
        if (curState == EngineRunState.RUNNING) {
            settingsStore.update(patchTransform)
            VoiceChangerService.switchSceneMode(context, updated.sceneMode)
            VoiceChangerService.switchMode(context, updated.voiceMode)
            val status = handleGetStatus()
            return McpToolCallResult(
                text = "幻声AI 已在运行中，并已应用最新参数。\n${status.text}",
                structuredContent = status.structuredContent,
            )
        }

        // 启动前前置校验后端权限（Shizuku / Root），未就绪直接拒绝并返回清晰原因，且不污染已保存配置
        when (updated.bridgeBackendMode) {
            BridgeBackendMode.SHIZUKU -> {
                val st = ShizukuBridgeHelper.queryStatus(context)
                if (!st.isReady) {
                    return McpToolCallResult(
                        text = "无法启动：${st.summary}。请先完成 Shizuku 启动与授权后再试。",
                        isError = true,
                    )
                }
            }
            BridgeBackendMode.ROOT_KSU -> {
                val rootOk = withContext(Dispatchers.IO) { AudioBridgeHost.probeRootAvailable() }
                if (!rootOk) {
                    return McpToolCallResult(
                        text = "无法启动：未检测到 Root（KernelSU）超级用户授权，请先授权或在幻声AI 设置中切换为 Shizuku 免 Root 模式。",
                        isError = true,
                    )
                }
            }
        }

        // 所有启动前检查通过后，再正式按增量补丁原子落盘本次参数变更
        settingsStore.update(patchTransform)

        // 触发启动：若持有悬浮窗权限，使用透明无动画中转 Activity 兼容 Android 14+ 后台麦克风 FGS 限制
        val launchErr = try {
            if (Settings.canDrawOverlays(context)) {
                McpEngineLaunchActivity.launchStartEngine(context)
            } else {
                VoiceChangerService.start(context)
            }
            null
        } catch (t: Throwable) {
            t
        }
        if (launchErr != null) {
            return McpToolCallResult(
                text = "后台启动变声引擎被系统拦截（${launchErr.message}）。请授予幻声AI「悬浮窗权限」或切回幻声AI 启动一次。",
                isError = true,
            )
        }

        // 轮询等待最多 4.5s 获取真实启动结果（RUNNING / ERROR）
        val deadline = System.currentTimeMillis() + START_WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val st = PhantomRuntimeHub.snapshot.value.runState
            if (st == EngineRunState.RUNNING || st == EngineRunState.ERROR) break
            delay(150)
        }

        val finalSnap = PhantomRuntimeHub.snapshot.value
        val status = handleGetStatus()
        return when (finalSnap.runState) {
            EngineRunState.RUNNING -> McpToolCallResult(
                text = "幻声AI 变声引擎已成功启动！\n${status.text}",
                structuredContent = status.structuredContent,
            )
            EngineRunState.ERROR -> McpToolCallResult(
                text = "启动失败：${finalSnap.statusMessage.ifBlank { "音频桥初始化异常" }}",
                structuredContent = status.structuredContent,
                isError = true,
            )
            else -> McpToolCallResult(
                text = "已发出启动指令（当前状态：${finalSnap.runState.name.lowercase()}，${finalSnap.statusMessage}）。\n${status.text}",
                structuredContent = status.structuredContent,
            )
        }
    }

    private suspend fun handleStopEngine(): McpToolCallResult {
        settingsStore.update { it.copy(localMonitorEnabled = false) }
        VoiceChangerService.stop(context)
        val deadline = System.currentTimeMillis() + 2_500L
        while (System.currentTimeMillis() < deadline) {
            if (PhantomRuntimeHub.snapshot.value.runState == EngineRunState.STOPPED) break
            delay(100)
        }
        val finalState = PhantomRuntimeHub.snapshot.value.runState
        val status = handleGetStatus()
        if (finalState != EngineRunState.STOPPED) {
            return McpToolCallResult(
                text = "已发出停止指令，但引擎尚未确认完全退出（当前状态：${finalState.name.lowercase()}），请稍后调用 get_status 复核。",
                structuredContent = status.structuredContent,
                isError = true,
            )
        }
        return McpToolCallResult(
            text = "幻声AI 变声引擎已停止，虚拟声卡路由已注销，耳返已复位关闭。",
            structuredContent = status.structuredContent,
        )
    }

    private suspend fun handleUpdateSettings(args: JSONObject): McpToolCallResult {
        val result = applySettingsPatch(args, allowEarMonitorWhenStopped = false)
        if (result.isError) return result

        val updated = settingsStore.current()
        val running = PhantomRuntimeHub.snapshot.value.runState == EngineRunState.RUNNING
        if (running) {
            if (args.has("scene_mode")) {
                VoiceChangerService.switchSceneMode(context, updated.sceneMode)
            }
            if (args.has("voice_mode")) {
                VoiceChangerService.switchMode(context, updated.voiceMode)
            }
        }
        val status = handleGetStatus()
        return McpToolCallResult(
            text = "${result.text}\n${status.text}",
            structuredContent = status.structuredContent,
        )
    }

    private suspend fun handlePrepareVoiceMessage(args: JSONObject): McpToolCallResult {
        val action = args.optString("action", "synthesize").trim().lowercase()
        val previewLocally = args.optBoolean("preview_locally", false)
        val requestedVoice = args.optString("voice", "").trim()

        // 纯本机试听（不切场景模式、不打断当前实时对话、不改动全局默认音色）
        if (action == "speak_preview") {
            val text = args.optString("text", "").trim()
            if (text.isEmpty()) {
                return McpToolCallResult(text = "请提供要试听的 text 文本内容。", isError = true)
            }
            val settings = settingsStore.current()
            val targetSpeakerId = if (requestedVoice.isNotEmpty()) {
                resolveVoice(requestedVoice, settings.customVoices)?.id
                    ?: return McpToolCallResult(
                        text = "未找到匹配的豆包 3.0 音色：「$requestedVoice」。请先调用 list_voices 查看可用音色。",
                        isError = true,
                    )
            } else {
                settings.speakerId
            }
            val effectiveSettings = settings.copy(speakerId = targetSpeakerId)
            val ttsConfig = effectiveSettings.effectiveTtsConfig()
            if (!ttsConfig.isConfigured()) {
                return McpToolCallResult(
                    text = "尚未在幻声AI「设置 → 豆包语音服务」填写火山引擎 API Key。",
                    isError = true,
                )
            }
            val voiceName = DoubaoVoicePresets.displayName(targetSpeakerId, settings.customVoices)
            val pcmOut = ByteArrayOutputStream(160 * 1024)
            DoubaoStreamingClients.synthesizePreview(
                config = ttsConfig,
                speakerId = targetSpeakerId,
                text = text,
                onAudio24k = { chunk ->
                    if (pcmOut.size() + chunk.size <= 24_000 * 2 * 40) {
                        pcmOut.write(chunk)
                    }
                },
            )
            val pcm = pcmOut.toByteArray()
            if (pcm.isEmpty()) {
                return McpToolCallResult(text = "豆包 3.0 未返回音频数据，请核对音色 ID。", isError = true)
            }
            withContext(Dispatchers.IO) {
                SmoothPreviewPlayer().playPcm24kMono(pcm)
            }
            val durSec = String.format(java.util.Locale.US, "%.1f", pcm.size / 48_000.0)
            return McpToolCallResult(
                text = "已用「$voiceName」在本机平滑试听播报完成（${durSec}s，未影响当前变声模式）。",
                structuredContent = JSONObject()
                    .put("speaker_id", targetSpeakerId)
                    .put("speaker_name", voiceName)
                    .put("duration_ms", (pcm.size.toLong() * 1000L / 48_000L).toInt())
                    .put("text", text),
            )
        }

        val running = PhantomRuntimeHub.snapshot.value.runState == EngineRunState.RUNNING
        when (action) {
            "clear" -> {
                if (!running) {
                    return McpToolCallResult(text = "变声引擎当前未运行，无需清空缓存语音条。")
                }
                val before = PhantomRuntimeHub.snapshot.value.metrics
                // C02：首次合成尚未落盘（stagedHasClip=false 但 stagedState=SYNTHESIZING/RECORDING）时也必须等待清空生效确认
                val needsClearConfirm = before.stagedHasClip || before.stagedState != StagedClipState.IDLE
                VoiceChangerService.clearStagedClip(context)
                if (needsClearConfirm) {
                    val clearDeadline = System.currentTimeMillis() + 600L
                    while (System.currentTimeMillis() < clearDeadline) {
                        val cur = PhantomRuntimeHub.snapshot.value.metrics
                        if (!cur.stagedHasClip && cur.stagedState == StagedClipState.IDLE) break
                        delay(30)
                    }
                    val after = PhantomRuntimeHub.snapshot.value.metrics
                    if (after.stagedHasClip || after.stagedState != StagedClipState.IDLE) {
                        return McpToolCallResult(
                            text = "已发出清空指令，但尚未确认旧语音条解除待发（当前状态：${after.stagedState.name.lowercase()}），请稍后调用 get_status 复核。",
                            isError = true,
                        )
                    }
                }
                return McpToolCallResult(text = "已清空当前缓存的变声语音条。")
            }
            "rearm" -> {
                val snap = PhantomRuntimeHub.snapshot.value
                if (!running) {
                    return McpToolCallResult(text = "变声引擎尚未运行，无法重备语音条。", isError = true)
                }
                if (snap.sceneMode != SceneMode.RECORD_SEND) {
                    return McpToolCallResult(text = "当前未处于「录音发送」场景，无法重备语音条。", isError = true)
                }
                if (!snap.metrics.stagedHasClip) {
                    return McpToolCallResult(text = "当前没有可重备的已缓存语音条。", isError = true)
                }
                if (snap.metrics.stagedState == StagedClipState.RECORDING ||
                    snap.metrics.stagedState == StagedClipState.SYNTHESIZING ||
                    snap.metrics.stagedState == StagedClipState.INJECTING
                ) {
                    return McpToolCallResult(
                        text = "当前语音条正处于 ${snap.metrics.stagedState.name.lowercase()} 状态，暂不可重备。",
                        isError = true,
                    )
                }
                VoiceChangerService.rearmStagedClip(context)
                val rearmDeadline = System.currentTimeMillis() + 600L
                while (System.currentTimeMillis() < rearmDeadline) {
                    val cur = PhantomRuntimeHub.snapshot.value.metrics
                    if (cur.stagedHasClip && cur.stagedState == StagedClipState.READY) break
                    delay(30)
                }
                val after = PhantomRuntimeHub.snapshot.value.metrics
                if (!after.stagedHasClip || after.stagedState != StagedClipState.READY) {
                    return McpToolCallResult(
                        text = "重备语音条未确认生效（当前状态：${after.stagedState.name.lowercase()}），请稍后调用 get_status 复核。",
                        isError = true,
                    )
                }
                return McpToolCallResult(text = "已重新备好当前语音条，切到目标应用按住录音即可自动灌入。")
            }
            "preview" -> {
                if (!running || !PhantomRuntimeHub.snapshot.value.metrics.stagedHasClip) {
                    return McpToolCallResult(text = "当前没有可试听的已备语音条。", isError = true)
                }
                VoiceChangerService.previewStagedClip(context)
                return McpToolCallResult(text = "正在本机播放试听当前已备变声语音条。")
            }
        }

        // action == "synthesize"：先完成全部参数/密钥/模式校验再落盘修改全局音色（修复 R09/R07）
        val text = args.optString("text", "").trim()
        if (text.isEmpty()) {
            return McpToolCallResult(text = "请提供要合成的 text 文本内容。", isError = true)
        }
        val currentSettings = settingsStore.current()
        val ttsConfig = currentSettings.effectiveTtsConfig()
        if (!ttsConfig.isConfigured()) {
            return McpToolCallResult(
                text = "尚未在幻声AI「设置 → 豆包语音服务」填写火山引擎 API Key。",
                isError = true,
            )
        }
        if (running) {
            val snapNow = PhantomRuntimeHub.snapshot.value
            if (snapNow.mode != VoiceMode.AI_CHANGE) {
                return McpToolCallResult(
                    text = "当前处于 ${snapNow.mode.name.lowercase()} 模式，请先切回 ai_change 后再合成语音条。",
                    isError = true,
                )
            }
        }
        if (requestedVoice.isNotEmpty()) {
            val voicePatch = applySettingsPatch(JSONObject().put("voice", requestedVoice), allowEarMonitorWhenStopped = false)
            if (voicePatch.isError) return voicePatch
        }
        val settings = settingsStore.current()
        val voiceName = DoubaoVoicePresets.displayName(settings.speakerId, settings.customVoices)

        // 若引擎正在运行：切到「录音发送」并等待音色/场景同步到位后再合成，防止竞态复用旧音色或误判旧缓存
        if (running) {
            if (settings.sceneMode != SceneMode.RECORD_SEND) {
                settingsStore.update { it.copy(sceneMode = SceneMode.RECORD_SEND) }
                VoiceChangerService.switchSceneMode(context, SceneMode.RECORD_SEND)
            }
            val syncDeadline = System.currentTimeMillis() + 450L
            while (System.currentTimeMillis() < syncDeadline) {
                val snap = PhantomRuntimeHub.snapshot.value
                if (snap.speakerId == settings.speakerId && snap.sceneMode == SceneMode.RECORD_SEND) break
                delay(30)
            }
            val syncedSnap = PhantomRuntimeHub.snapshot.value
            if (syncedSnap.mode != VoiceMode.AI_CHANGE || syncedSnap.sceneMode != SceneMode.RECORD_SEND) {
                return McpToolCallResult(
                    text = "引擎未处于「录音发送 + AI 变声」就绪态，已拒绝发起合成。",
                    isError = true,
                )
            }

            val beforeMetrics = syncedSnap.metrics
            val prevReqSeq = beforeMetrics.stagedRequestSeq
            val prevClipId = beforeMetrics.stagedClipId
            val reqToken = "mcp-${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}"

            val synthStartedAt = System.currentTimeMillis()
            VoiceChangerService.synthesizeTextClip(context, text, requestToken = reqToken)
            val deadline = synthStartedAt + SYNTHESIZE_WAIT_TIMEOUT_MS
            delay(80)
            var assignedReqSeq = 0L
            while (System.currentTimeMillis() < deadline) {
                val p = PhantomRuntimeHub.snapshot.value.metrics
                // C01：仅按本次专属 requestToken 精准认领服务分配的序号，绝不误认用户并发发起的手动录音序号
                if (assignedReqSeq == 0L && p.stagedRequestSeq > prevReqSeq && p.stagedRequestToken == reqToken) {
                    assignedReqSeq = p.stagedRequestSeq
                }
                if (assignedReqSeq > 0L && p.stagedSettledSeq >= assignedReqSeq && p.stagedRequestSeq >= assignedReqSeq) {
                    val isFreshReady = p.stagedRequestSeq == assignedReqSeq &&
                        p.stagedRequestToken == reqToken &&
                        p.stagedState == StagedClipState.READY &&
                        p.stagedClipId > prevClipId &&
                        p.stagedText.trim() == text &&
                        p.stagedSpeakerId == settings.speakerId
                    if (isFreshReady) {
                        if (previewLocally) {
                            VoiceChangerService.previewStagedClip(context)
                        }
                        val durSec = String.format(java.util.Locale.US, "%.1f", p.stagedDurationMs / 1000.0)
                        val data = JSONObject()
                            .put("ready", true)
                            .put("clip_id", p.stagedClipId)
                            .put("speaker_id", settings.speakerId)
                            .put("speaker_name", voiceName)
                            .put("duration_ms", p.stagedDurationMs)
                            .put("text", text)
                            .put("preview_started", previewLocally)
                        return McpToolCallResult(
                            text = "已用「$voiceName」合成变声语音条（${durSec}s）并备好！现在切到目标应用按住说话即可自动灌入。",
                            structuredContent = data,
                        )
                    }
                    val reason = if (p.stagedRequestSeq != assignedReqSeq || p.stagedRequestToken != reqToken) {
                        "已被更新的语音条请求替代"
                    } else {
                        p.lastError.ifBlank { "语音条未就绪或已被取消（当前状态：${p.stagedState}）" }
                    }
                    return McpToolCallResult(text = "语音条合成失败：$reason", isError = true)
                }
                delay(100)
            }
            // R07/C01：仅当本次请求已按专属 token 确认被服务受理时，才按 seq + token 精准取消，绝不误杀用户手动录音！
            if (assignedReqSeq > 0L) {
                VoiceChangerService.cancelRecordClip(
                    context,
                    expectedReqSeq = assignedReqSeq,
                    expectedRequestToken = reqToken,
                )
            }
            return McpToolCallResult(
                text = if (assignedReqSeq == 0L) {
                    "合成指令未能被引擎受理（可能已被其他操作抢占或服务正忙），请稍后重试。"
                } else {
                    "语音条合成等待超时，请稍后调用 get_status 检查状态或重试。"
                },
                isError = true,
            )
        }

        // 若引擎未运行但用户勾选了 preview_locally：直接用豆包 3.0 合成并在本机平滑播报
        if (previewLocally) {
            val pcmOut = ByteArrayOutputStream(160 * 1024)
            DoubaoStreamingClients.synthesizePreview(
                config = ttsConfig,
                speakerId = settings.speakerId,
                text = text,
                onAudio24k = { chunk ->
                    if (pcmOut.size() + chunk.size <= 24_000 * 2 * 40) {
                        pcmOut.write(chunk)
                    }
                },
            )
            val pcm = pcmOut.toByteArray()
            if (pcm.isEmpty()) {
                return McpToolCallResult(text = "豆包 3.0 未返回音频数据，请核对音色 ID。", isError = true)
            }
            withContext(Dispatchers.IO) {
                SmoothPreviewPlayer().playPcm24kMono(pcm)
            }
            val durSec = String.format(java.util.Locale.US, "%.1f", pcm.size / 48_000.0)
            return McpToolCallResult(
                text = "已用「$voiceName」在本机合成并播报完成（${durSec}s）。如需灌入微信/QQ 语音条，请先调用 start_voice_changer 启动变声引擎。",
            )
        }

        return McpToolCallResult(
            text = "变声引擎当前未启动，无法缓存待灌入语音条。请先调用 start_voice_changer（可设 scene_mode=record_send）后再合成，或传 preview_locally=true 仅在本机播报。",
            isError = true,
        )
    }

    private suspend fun applySettingsPatch(
        args: JSONObject,
        allowEarMonitorWhenStopped: Boolean,
    ): McpToolCallResult {
        val (result, patchTransform) = prepareSettingsPatch(args, allowEarMonitorWhenStopped)
        if (!result.isError && patchTransform != null) {
            settingsStore.update(patchTransform)
        }
        return result
    }

    private suspend fun prepareSettingsPatch(
        args: JSONObject,
        allowEarMonitorWhenStopped: Boolean,
    ): Pair<McpToolCallResult, ((PhantomSettings) -> PhantomSettings)?> {
        val current = settingsStore.current()
        val changes = mutableListOf<String>()
        val rejectedApps = mutableListOf<String>()

        var nextSpeaker = current.speakerId
        if (args.has("voice") && !args.isNull("voice")) {
            val voiceQuery = args.optString("voice", "").trim()
            if (voiceQuery.isNotEmpty()) {
                val resolved = resolveVoice(voiceQuery, current.customVoices)
                    ?: return McpToolCallResult(
                        text = "未找到匹配的豆包 3.0 音色：「$voiceQuery」。请先调用 list_voices 查看可用 3.0 音色名称或 ID。",
                        isError = true,
                    ) to null
                nextSpeaker = resolved.id
                changes.add("音色 → ${resolved.name}（${resolved.tag}）")
            }
        }

        var nextScene = current.sceneMode
        if (args.has("scene_mode") && !args.isNull("scene_mode")) {
            val raw = args.optString("scene_mode", "").trim().lowercase()
            nextScene = when (raw) {
                "realtime_chat", "realtime", "chat" -> SceneMode.REALTIME_CHAT
                "translate", "translation", "realtime_translate" -> SceneMode.TRANSLATE
                "record_send", "record", "voice_message" -> SceneMode.RECORD_SEND
                else -> return McpToolCallResult(
                    text = "无效的 scene_mode：$raw（仅支持 realtime_chat / translate / record_send）",
                    isError = true,
                ) to null
            }
            val label = when (nextScene) {
                SceneMode.REALTIME_CHAT -> "实时对话"
                SceneMode.TRANSLATE -> "实时翻译"
                SceneMode.RECORD_SEND -> "录音发送"
            }
            changes.add("场景 → $label")
        }

        var nextSrcLang = current.translationSourceLang
        if (args.has("translation_source_lang") && !args.isNull("translation_source_lang")) {
            val raw = args.optString("translation_source_lang", "").trim().lowercase()
            val found = TranslationLanguages.findByCode(raw)
                ?: return McpToolCallResult(
                    text = "不支持的源语种代码：$raw（可选 auto / zh / en / ja / ko / ru / es / fr / de / pt / th / vi / id / ar / it）",
                    isError = true,
                ) to null
            nextSrcLang = found.code
            changes.add("翻译源语种 → ${found.nameZh}")
        }

        var nextTgtLang = current.translationTargetLang
        if (args.has("translation_target_lang") && !args.isNull("translation_target_lang")) {
            val raw = args.optString("translation_target_lang", "").trim().lowercase()
            val found = TranslationLanguages.findByCode(raw)?.takeIf { it.code != TranslationLanguages.AUTO }
                ?: return McpToolCallResult(
                    text = "不支持的目标语种代码：$raw（可选 zh / en / ja / ko / ru / es / fr / de / pt / th / vi / id / ar / it）",
                    isError = true,
                ) to null
            nextTgtLang = found.code
            changes.add("翻译目标语种 → ${found.nameZh}")
        }

        var nextTrEngine = current.translationEngine
        if (args.has("translation_engine") && !args.isNull("translation_engine")) {
            val raw = args.optString("translation_engine", "").trim().lowercase()
            nextTrEngine = when (raw) {
                "ark", "ark_seed_translation", "seed" -> TranslationEngineType.ARK_SEED_TRANSLATION
                "live_interpret_2", "ast2", "interpret2" -> TranslationEngineType.LIVE_INTERPRET_2
                else -> return McpToolCallResult(
                    text = "无效的 translation_engine：$raw（仅支持 ark / live_interpret_2）",
                    isError = true,
                ) to null
            }
            val label = if (nextTrEngine == TranslationEngineType.LIVE_INTERPRET_2) "同声传译 2.0" else "方舟翻译 + 3.0 声线"
            changes.add("翻译引擎 → $label")
        }

        var nextRemoteListen = current.remoteListenEnabled
        if (args.has("remote_listen") && !args.isNull("remote_listen")) {
            nextRemoteListen = args.optBoolean("remote_listen")
            changes.add("听对方双语字幕 → ${if (nextRemoteListen) "开启" else "关闭"}")
        }

        var nextRemoteSrcLang = current.remoteSourceLang
        if (args.has("remote_source_lang") && !args.isNull("remote_source_lang")) {
            val raw = args.optString("remote_source_lang", "").trim().lowercase()
            val found = TranslationLanguages.findByCode(raw)
                ?: return McpToolCallResult(
                    text = "不支持的听对方源语种代码：$raw（可选 auto / en / ja / ko / ru / es / fr / de / zh 等）",
                    isError = true,
                ) to null
            nextRemoteSrcLang = found.code
            changes.add("听对方语种 → ${found.nameZh}")
        }

        var nextRemoteTgtLang = current.remoteTargetLang
        if (args.has("remote_target_lang") && !args.isNull("remote_target_lang")) {
            val raw = args.optString("remote_target_lang", "").trim().lowercase()
            val found = TranslationLanguages.findByCode(raw)?.takeIf { it.code != TranslationLanguages.AUTO }
                ?: return McpToolCallResult(
                    text = "不支持的听对方接收语种代码：$raw（可选 zh / en / ja / ko / ru / es / fr / de 等）",
                    isError = true,
                ) to null
            nextRemoteTgtLang = found.code
            changes.add("听对方译出语种 → ${found.nameZh}")
        }

        val audioManager = context.getSystemService(AudioManager::class.java)
        val headsetConnected = audioManager != null && HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)

        var nextRemoteSpeak = current.remoteSpeakTranslation
        if (args.has("remote_speak_translation") && !args.isNull("remote_speak_translation")) {
            val wantSpeak = args.optBoolean("remote_speak_translation")
            if (wantSpeak && !HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected)) {
                return McpToolCallResult(
                    text = "${HeadsetAudioGuard.TIP_REMOTE_SPEAK_NEEDS_HEADSET}（当前未检测到耳机连接）。",
                    isError = true,
                ) to null
            }
            nextRemoteSpeak = wantSpeak
            changes.add("播报对方译文 → ${if (nextRemoteSpeak) "开启" else "关闭（仅字幕）"}")
        }

        var nextVoiceMode = current.voiceMode
        if (args.has("voice_mode") && !args.isNull("voice_mode")) {
            val raw = args.optString("voice_mode", "").trim().lowercase()
            nextVoiceMode = when (raw) {
                "ai_change", "ai" -> VoiceMode.AI_CHANGE
                "passthrough", "original" -> VoiceMode.PASSTHROUGH
                "mute" -> VoiceMode.MUTE
                else -> return McpToolCallResult(
                    text = "无效的 voice_mode：$raw（仅支持 ai_change / passthrough / mute）",
                    isError = true,
                ) to null
            }
            changes.add("模式 → ${nextVoiceMode.name.lowercase()}")
        }

        var nextEarMonitor = current.localMonitorEnabled
        if (args.has("ear_monitor") && !args.isNull("ear_monitor")) {
            val wantOn = args.optBoolean("ear_monitor")
            val isRunning = PhantomRuntimeHub.snapshot.value.runState == EngineRunState.RUNNING
            if (wantOn && !isRunning && !allowEarMonitorWhenStopped) {
                return McpToolCallResult(
                    text = "引擎未运行时不允许单独开启耳返（安全防啸叫策略），请先启动变声引擎或在 start_voice_changer 中传入 ear_monitor=true。",
                    isError = true,
                ) to null
            }
            if (wantOn && !HeadsetAudioGuard.canEnableMonitor(nextScene, headsetConnected)) {
                return McpToolCallResult(
                    text = "${HeadsetAudioGuard.TIP_MONITOR_NEEDS_HEADSET}（仅录音发送或佩戴耳机时允许开启）。",
                    isError = true,
                ) to null
            }
            nextEarMonitor = wantOn
            changes.add("耳返 → ${if (wantOn) "开启" else "关闭"}")
        }

        var nextOverlay = current.floatingOverlayEnabled
        if (args.has("floating_overlay") && !args.isNull("floating_overlay")) {
            nextOverlay = args.optBoolean("floating_overlay")
            changes.add("悬浮球 → ${if (nextOverlay) "显示" else "隐藏"}")
        }

        var nextSilenceMs = current.endpointSilenceMs
        if (args.has("endpoint_silence_ms") && !args.isNull("endpoint_silence_ms")) {
            nextSilenceMs = args.optInt("endpoint_silence_ms", current.endpointSilenceMs).coerceIn(300, 2000)
            changes.add("断句停顿 → ${nextSilenceMs}ms")
        }

        var nextVad = current.vadRmsThreshold
        if (args.has("vad_rms_threshold") && !args.isNull("vad_rms_threshold")) {
            nextVad = args.optInt("vad_rms_threshold", current.vadRmsThreshold).coerceIn(80, 2000)
            changes.add("开麦门限 → $nextVad")
        }

        val nextTargets = current.targetPackages.toMutableSet()
        val addArr = args.optJSONArray("add_target_apps")
        val removeArr = args.optJSONArray("remove_target_apps")
        if ((addArr != null && addArr.length() > 0) || (removeArr != null && removeArr.length() > 0)) {
            val installedApps = withContext(Dispatchers.IO) {
                AppWhitelistProvider.loadSelectableApps(context)
            }
            if (addArr != null) {
                for (i in 0 until addArr.length()) {
                    val token = addArr.optString(i, "").trim()
                    if (token.isEmpty()) continue
                    if (token in ProtectedPackages.forbidden || token.contains("大肥鱼")) {
                        rejectedApps.add("$token（受系统安全隔离保护，禁止加入）")
                        continue
                    }
                    val exact = installedApps.filter {
                        it.packageName.equals(token, ignoreCase = true) ||
                            it.label.equals(token, ignoreCase = true)
                    }
                    val candidates = exact.ifEmpty {
                        installedApps.filter { it.label.contains(token, ignoreCase = true) }
                    }
                    if (candidates.isEmpty()) {
                        rejectedApps.add("$token（未找到或属于受保护系统应用）")
                    } else if (candidates.size > 1) {
                        val pkgs = candidates.take(4).joinToString(" / ") { "${it.label}(${it.packageName})" }
                        rejectedApps.add("$token（命中多个应用存在歧义，请改传精确包名：$pkgs）")
                    } else {
                        val matched = candidates.first()
                        if (!ProtectedPackages.isAllowedTarget(matched.packageName, matched.uid)) {
                            rejectedApps.add("${matched.label}（受安全隔离保护）")
                        } else {
                            nextTargets.add(matched.packageName)
                            changes.add("白名单加入 ${matched.label}（${matched.packageName}）")
                        }
                    }
                }
            }
            if (removeArr != null) {
                for (i in 0 until removeArr.length()) {
                    val token = removeArr.optString(i, "").trim()
                    if (token.isEmpty()) continue
                    // R09：与添加路径对齐，精确包名/精确名称优先；模糊命中多个目标时拒绝猜测并给出候选列表
                    val exactPkg = nextTargets.firstOrNull { it.equals(token, ignoreCase = true) }
                    if (exactPkg != null) {
                        nextTargets.remove(exactPkg)
                        changes.add("白名单移除 $exactPkg")
                        continue
                    }
                    val exactLabels = installedApps.filter {
                        it.packageName in nextTargets && it.label.equals(token, ignoreCase = true)
                    }
                    val candidates = exactLabels.ifEmpty {
                        installedApps.filter {
                            it.packageName in nextTargets && it.label.contains(token, ignoreCase = true)
                        }
                    }
                    if (candidates.size > 1) {
                        val pkgs = candidates.take(4).joinToString(" / ") { "${it.label}(${it.packageName})" }
                        rejectedApps.add("移除 $token（命中多个白名单应用存在歧义，请改传精确包名：$pkgs）")
                    } else if (candidates.size == 1) {
                        val pkg = candidates.first().packageName
                        if (nextTargets.remove(pkg)) {
                            changes.add("白名单移除 $pkg")
                        }
                    }
                }
            }
        }

        // 与 UI 层保持 100% 一致的语种合规归一化（同传 2.0 自动规避 auto/非中英组合；方舟防同语种互译）
        val (resolvedOutSrc, resolvedOutTgt) = if (nextTrEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            TranslationLanguages.resolveOutgoingPair(nextSrcLang, nextTgtLang, TranslationEngineType.LIVE_INTERPRET_2)
        } else {
            val s = TranslationLanguages.normalizeSource(nextSrcLang)
            val t = TranslationLanguages.normalizeTarget(nextTgtLang)
            if (s != TranslationLanguages.AUTO && s == t) {
                (if (t == "zh") "en" else "zh") to t
            } else {
                s to t
            }
        }
        val (resolvedRemSrc, resolvedRemTgt) = if (nextTrEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            TranslationLanguages.resolveRemotePair(nextRemoteSrcLang, nextRemoteTgtLang, TranslationEngineType.LIVE_INTERPRET_2)
        } else {
            val s = TranslationLanguages.normalizeSource(nextRemoteSrcLang)
            val t = TranslationLanguages.normalizeTarget(nextRemoteTgtLang)
            if (s != TranslationLanguages.AUTO && s == t) {
                (if (t == "zh") "en" else "zh") to t
            } else {
                s to t
            }
        }

        val addSet = nextTargets - current.targetPackages
        val removeSet = current.targetPackages - nextTargets
        val hasVoiceArg = args.has("voice") && !args.isNull("voice")
        val hasSceneArg = args.has("scene_mode") && !args.isNull("scene_mode")
        val hasVoiceModeArg = args.has("voice_mode") && !args.isNull("voice_mode")
        val hasEarMonitorArg = args.has("ear_monitor") && !args.isNull("ear_monitor")
        val hasOverlayArg = args.has("floating_overlay") && !args.isNull("floating_overlay")
        val hasSilenceArg = args.has("endpoint_silence_ms") && !args.isNull("endpoint_silence_ms")
        val hasVadArg = args.has("vad_rms_threshold") && !args.isNull("vad_rms_threshold")
        val hasTrEngineArg = args.has("translation_engine") && !args.isNull("translation_engine")
        val hasOutLangArg = hasTrEngineArg ||
            (args.has("translation_source_lang") && !args.isNull("translation_source_lang")) ||
            (args.has("translation_target_lang") && !args.isNull("translation_target_lang"))
        val hasRemoteListenArg = args.has("remote_listen") && !args.isNull("remote_listen")
        val hasRemoteLangArg = hasTrEngineArg ||
            (args.has("remote_source_lang") && !args.isNull("remote_source_lang")) ||
            (args.has("remote_target_lang") && !args.isNull("remote_target_lang"))
        val hasRemoteSpeakArg = args.has("remote_speak_translation") && !args.isNull("remote_speak_translation")

        val patchTransform: (PhantomSettings) -> PhantomSettings = { latest ->
            val mergedTargets = (latest.targetPackages + addSet) - removeSet
            HeadsetAudioGuard.sanitizeSettings(
                latest.copy(
                    speakerId = if (hasVoiceArg) nextSpeaker else latest.speakerId,
                    sceneMode = if (hasSceneArg) nextScene else latest.sceneMode,
                    voiceMode = if (hasVoiceModeArg) nextVoiceMode else latest.voiceMode,
                    localMonitorEnabled = if (hasEarMonitorArg) nextEarMonitor else latest.localMonitorEnabled,
                    floatingOverlayEnabled = if (hasOverlayArg) nextOverlay else latest.floatingOverlayEnabled,
                    endpointSilenceMs = if (hasSilenceArg) nextSilenceMs else latest.endpointSilenceMs,
                    vadRmsThreshold = if (hasVadArg) nextVad else latest.vadRmsThreshold,
                    targetPackages = mergedTargets,
                    translationEngine = if (hasTrEngineArg) nextTrEngine else latest.translationEngine,
                    translationSourceLang = if (hasOutLangArg) resolvedOutSrc else latest.translationSourceLang,
                    translationTargetLang = if (hasOutLangArg) resolvedOutTgt else latest.translationTargetLang,
                    remoteListenEnabled = if (hasRemoteListenArg) nextRemoteListen else latest.remoteListenEnabled,
                    remoteSourceLang = if (hasRemoteLangArg) resolvedRemSrc else latest.remoteSourceLang,
                    remoteTargetLang = if (hasRemoteLangArg) resolvedRemTgt else latest.remoteTargetLang,
                    remoteSpeakTranslation = if (hasRemoteSpeakArg) nextRemoteSpeak else latest.remoteSpeakTranslation,
                ),
                headsetConnected = headsetConnected,
            )
        }

        val summary = buildString {
            if (changes.isEmpty()) {
                append("配置未变更。")
            } else {
                append("已更新：").append(changes.joinToString("；"))
            }
            if (rejectedApps.isNotEmpty()) {
                append("\n已安全拦截：").append(rejectedApps.joinToString("、"))
            }
        }
        return McpToolCallResult(text = summary) to patchTransform
    }

    companion object {
        private const val START_WAIT_TIMEOUT_MS = 8_500L
        private const val SYNTHESIZE_WAIT_TIMEOUT_MS = 22_000L

        /** 按精确 ID → 精确名称 → 模糊匹配解析豆包 3.0 音色（含自定义 3.0 音色）。 */
        fun resolveVoice(
            query: String,
            customVoices: List<CustomVoicePreset>,
        ): VoicePreset? {
            val q = query.trim()
            if (q.isEmpty()) return null
            val allPresets = customVoices.map(DoubaoVoicePresets::toVoicePreset) + DoubaoVoicePresets.all
            return allPresets.firstOrNull { it.id.equals(q, ignoreCase = true) }
                ?: allPresets.firstOrNull { it.name.equals(q, ignoreCase = true) }
                ?: allPresets.firstOrNull {
                    it.name.contains(q, ignoreCase = true) ||
                        it.tag.contains(q, ignoreCase = true) ||
                        it.id.contains(q, ignoreCase = true)
                }
        }
    }
}
