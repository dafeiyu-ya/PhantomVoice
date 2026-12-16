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
import com.phantomvoice.app.data.SettingsTransitions
import com.phantomvoice.app.data.VoiceCategory
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.data.VoicePreset
import com.phantomvoice.app.data.optSafeString
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.SmoothPreviewPlayer
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.service.StartPreflightGuard
import com.phantomvoice.app.service.VoiceChangerService
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.VolcArkTranslationEngine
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
    private val activePreviewPlayer = java.util.concurrent.atomic.AtomicReference<SmoothPreviewPlayer?>(null)

    fun stopActivePreview() {
        activePreviewPlayer.getAndSet(null)?.stopImmediately()
    }

    private suspend fun playManagedPreview(pcm: ByteArray) {
        val player = SmoothPreviewPlayer()
        activePreviewPlayer.getAndSet(player)?.stopImmediately()
        val ctxJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = ctxJob?.invokeOnCompletion { err ->
            if (err != null) {
                player.stopImmediately()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                player.playPcm24kMono(pcm)
            }
        } finally {
            cancelHandle?.dispose()
            player.stopImmediately()
            activePreviewPlayer.compareAndSet(player, null)
        }
    }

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

        val (effOutSrc, effOutTgt) = TranslationLanguages.resolveOutgoingPair(
            settings.translationSourceLang,
            settings.translationTargetLang,
            settings.translationEngine,
        )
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
                    .put("source_lang", effOutSrc)
                    .put("target_lang", effOutTgt)
                    .put("pair_label", TranslationLanguages.shortPairLabel(effOutSrc, effOutTgt))
                    .put("ark_configured", settings.arkTranslation.isConfigured())
                    .put("live_interpret_2_configured", settings.effectiveLiveInterpret2Config().isConfigured())
                    .put("record_translate_enabled", settings.recordTranslateEnabled)
                    .put("record_target_lang", TranslationLanguages.normalizeTarget(settings.recordTargetLang))
                    .put("remote_listen_enabled", settings.remoteListenEnabled)
                    .put("remote_voice_dubbing_enabled", settings.remoteVoiceDubbingEnabled)
                    .put("remote_subtitle_overlay_enabled", settings.remoteSubtitleOverlayEnabled)
                    .put("remote_capture_tracks", JSONArray(settings.effectiveRemoteCaptureTracks().map { it.name.lowercase() }))
                    .put("remote_source_lang", settings.remoteSourceLang)
                    .put("remote_target_lang", settings.remoteTargetLang)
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
                            if (runtime.metrics.stagedTranslatedText.isNotBlank()) {
                                put("translated_text", runtime.metrics.stagedTranslatedText)
                            }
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
            SceneMode.TRANSLATE -> "实时翻译（${TranslationLanguages.shortPairLabel(effOutSrc, effOutTgt)}）"
            SceneMode.RECORD_SEND -> if (settings.recordTranslateEnabled) {
                "录音发送（变声翻译 → ${TranslationLanguages.displayName(TranslationLanguages.normalizeTarget(settings.recordTargetLang))}）"
            } else {
                "录音发送"
            }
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
        val query = args.optSafeString("query").trim()
        val categoryRaw = args.optSafeString("category", "all").trim().lowercase()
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
        val query = args.optSafeString("query").trim()
        val selectedOnly = args.optBoolean("selected_only", false)
        val allApps = withContext(Dispatchers.IO) {
            AppWhitelistProvider.loadSelectableApps(context)
        }
        val filtered = allApps.filter { app ->
            if (app.isProtected) return@filter false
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
        StartPreflightGuard.evaluateConfig(updated)?.let { blocker ->
            return McpToolCallResult(
                text = "无法启动：${blocker.message}",
                isError = true,
            )
        }

        val curState = PhantomRuntimeHub.snapshot.value.runState
        if (curState == EngineRunState.YIELDED_FOR_CELLULAR_CALL) {
            return McpToolCallResult(
                text = "当前设备正处于蜂窝通话中，幻声AI 已自动退让以保护正常通话，请挂断电话后再启动。",
                isError = true,
            )
        }
        if (curState == EngineRunState.RUNNING || curState == EngineRunState.STARTING) {
            val saved = settingsStore.update(patchTransform)
            if (!saved) {
                return McpToolCallResult(
                    text = "配置保存失败：本地持久化配置文件损坏不可读，已保护原数据未覆写，请在幻声AI 设置页确认恢复默认配置后重试。",
                    isError = true,
                )
            }
            val status = handleGetStatus()
            val stateHint = if (curState == EngineRunState.STARTING) "正在启动中" else "已在运行中"
            return McpToolCallResult(
                text = "幻声AI $stateHint，并已应用最新参数。\n${status.text}",
                structuredContent = status.structuredContent,
            )
        }

        // 启动前前置校验后端权限（Shizuku / Root），复用 StartPreflightGuard 单一真相源，未就绪直接拒绝且不污染已保存配置
        val backendBlocker = when (updated.bridgeBackendMode) {
            BridgeBackendMode.SHIZUKU -> StartPreflightGuard.evaluateShizuku(ShizukuBridgeHelper.queryStatus(context))
            BridgeBackendMode.ROOT_KSU -> StartPreflightGuard.evaluateRoot(
                withContext(Dispatchers.IO) { AudioBridgeHost.probeRootAvailable() },
            )
        }
        if (backendBlocker != null) {
            return McpToolCallResult(
                text = "无法启动：${backendBlocker.message}",
                isError = true,
            )
        }

        // 所有启动前检查通过后，再正式按增量补丁原子落盘本次参数变更（L01：写失败不启动服务）
        val savedBeforeStart = settingsStore.update(patchTransform)
        if (!savedBeforeStart) {
            return McpToolCallResult(
                text = "配置保存失败：本地持久化配置文件损坏不可读，已保护原数据未覆写，请在幻声AI 设置页确认恢复默认配置后重试。",
                isError = true,
            )
        }

        // 清除上一次遗留的 ERROR 态，防止轮询第 0 轮在服务尚未切到 STARTING 前误把旧错误当成本次失败
        if (PhantomRuntimeHub.snapshot.value.runState == EngineRunState.ERROR) {
            PhantomRuntimeHub.update {
                if (it.runState == EngineRunState.ERROR) {
                    it.copy(runState = EngineRunState.STOPPED, statusMessage = "")
                } else {
                    it
                }
            }
        }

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
        val resetEarMonitorIfPreEnabled: suspend () -> Unit = {
            if (args.has("ear_monitor") && !args.isNull("ear_monitor") && updated.localMonitorEnabled) {
                settingsStore.update { cur -> cur.copy(localMonitorEnabled = false) }
            }
        }
        if (launchErr != null) {
            resetEarMonitorIfPreEnabled()
            return McpToolCallResult(
                text = "后台启动变声引擎被系统拦截（${launchErr.message}）。请授予幻声AI「悬浮窗权限」或切回幻声AI 启动一次。",
                isError = true,
            )
        }

        // 轮询等待最多 START_WAIT_TIMEOUT_MS 获取真实启动结果（RUNNING / ERROR / YIELDED_FOR_CELLULAR_CALL）
        val deadline = System.currentTimeMillis() + START_WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val st = PhantomRuntimeHub.snapshot.value.runState
            if (st == EngineRunState.RUNNING ||
                st == EngineRunState.ERROR ||
                st == EngineRunState.YIELDED_FOR_CELLULAR_CALL
            ) {
                break
            }
            delay(150)
        }

        val finalSnap = PhantomRuntimeHub.snapshot.value
        if (finalSnap.runState == EngineRunState.STOPPED || finalSnap.runState == EngineRunState.ERROR) {
            resetEarMonitorIfPreEnabled()
        }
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
            EngineRunState.YIELDED_FOR_CELLULAR_CALL -> McpToolCallResult(
                text = "当前设备正处于蜂窝通话中，幻声AI 已自动退让保护通话，请挂断电话后再启动。\n${status.text}",
                structuredContent = status.structuredContent,
                isError = true,
            )
            EngineRunState.STOPPED -> McpToolCallResult(
                text = "启动指令未被引擎拉起（当前仍处于 stopped 状态，${finalSnap.statusMessage.ifBlank { "可能被系统后台限制拦截" }}）。\n${status.text}",
                structuredContent = status.structuredContent,
                isError = true,
            )
            EngineRunState.STARTING -> McpToolCallResult(
                text = "已发出启动指令（当前仍在启动中，${finalSnap.statusMessage}）。\n${status.text}",
                structuredContent = status.structuredContent,
            )
        }
    }

    private suspend fun handleStopEngine(): McpToolCallResult {
        settingsStore.update { it.copy(localMonitorEnabled = false) }
        VoiceChangerService.stop(context)
        val deadline = System.currentTimeMillis() + 2_500L
        while (System.currentTimeMillis() < deadline) {
            val snap = PhantomRuntimeHub.snapshot.value
            if (snap.runState == EngineRunState.STOPPED && !snap.teardownPending) break
            delay(100)
        }
        val finalSnap = PhantomRuntimeHub.snapshot.value
        val status = handleGetStatus()
        if (finalSnap.runState != EngineRunState.STOPPED || finalSnap.teardownPending) {
            val detail = if (finalSnap.teardownPending) "正在注销通道" else finalSnap.runState.name.lowercase()
            return McpToolCallResult(
                text = "已发出停止指令，但引擎尚未确认完全退出（当前状态：$detail），请稍后调用 get_status 复核。",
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

        // VoiceChangerService 持续订阅 settingsStore.settingsFlow 并实时热同步模式与场景，无需额外叠加 startService 二次写盘
        val status = handleGetStatus()
        return McpToolCallResult(
            text = "${result.text}\n${status.text}",
            structuredContent = status.structuredContent,
        )
    }

    private suspend fun handlePrepareVoiceMessage(args: JSONObject): McpToolCallResult {
        val action = args.optSafeString("action", "synthesize").trim().lowercase()
        val previewLocally = args.optBoolean("preview_locally", false)
        val requestedVoice = args.optSafeString("voice").trim()

        // 纯本机试听（不切场景模式、不打断当前实时对话、不改动全局默认音色）
        if (action == "speak_preview") {
            val text = args.optSafeString("text").trim()
            if (text.isEmpty()) {
                return McpToolCallResult(text = "请提供要试听的 text 文本内容。", isError = true)
            }
            if (text.length > MAX_VOICE_TEXT_LENGTH) {
                return McpToolCallResult(
                    text = "试听文本超出上限（当前 ${text.length} 字，最多 $MAX_VOICE_TEXT_LENGTH 字），请精简后重试。",
                    isError = true,
                )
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
            playManagedPreview(pcm)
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
                if (!VoiceChangerService.clearStagedClip(context)) {
                    return McpToolCallResult(
                        text = "清空指令派发失败：变声服务当前不可达或被系统拦截。",
                        isError = true,
                    )
                }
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
                if (snap.mode != VoiceMode.AI_CHANGE) {
                    return McpToolCallResult(
                        text = "当前处于 ${snap.mode.name.lowercase()} 模式，请先切回 ai_change 后再重备语音条。",
                        isError = true,
                    )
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
                if (!VoiceChangerService.rearmStagedClip(context)) {
                    return McpToolCallResult(
                        text = "重备指令派发失败：变声服务当前不可达或被系统拦截。",
                        isError = true,
                    )
                }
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
                val snap = PhantomRuntimeHub.snapshot.value
                val m = snap.metrics
                if (!running || !m.stagedHasClip) {
                    return McpToolCallResult(text = "当前没有可试听的已备语音条。", isError = true)
                }
                if (!com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(m.stagedState, m.stagedHasClip)) {
                    return McpToolCallResult(
                        text = "当前语音条正处于 ${m.stagedState.name.lowercase()} 状态，暂不可试听。",
                        isError = true,
                    )
                }
                if (!VoiceChangerService.previewStagedClip(context)) {
                    return McpToolCallResult(
                        text = "试听指令派发失败：变声服务当前不可达或被系统拦截。",
                        isError = true,
                    )
                }
                return McpToolCallResult(
                    text = "已向本机试听通道提交播放请求（当前语音条：${m.stagedState.name.lowercase()}）。",
                    structuredContent = JSONObject()
                        .put("preview_requested", true)
                        .put("clip_id", m.stagedClipId),
                )
            }
        }

        if (action != "synthesize") {
            return McpToolCallResult(
                text = "无效的 action：$action（仅支持 synthesize / speak_preview / preview / rearm / clear）。",
                isError = true,
            )
        }

        // action == "synthesize"：先完成全部参数/密钥/模式/运行状态校验再落盘修改全局音色（修复 R09/R07）
        val text = args.optSafeString("text").trim()
        if (text.isEmpty()) {
            return McpToolCallResult(text = "请提供要合成的 text 文本内容。", isError = true)
        }
        if (text.length > MAX_VOICE_TEXT_LENGTH) {
            return McpToolCallResult(
                text = "合成文本超出上限（当前 ${text.length} 字，最多 $MAX_VOICE_TEXT_LENGTH 字），请分段或精简后重试。",
                isError = true,
            )
        }
        if (!running && !previewLocally) {
            return McpToolCallResult(
                text = "变声引擎当前未启动，无法缓存待灌入语音条。请先调用 start_voice_changer（可设 scene_mode=record_send）后再合成，或传 preview_locally=true 仅在本机播报。",
                isError = true,
            )
        }
        val currentSettings = settingsStore.current()
        // H03：在入口一次解析并锁定不可变目标 speakerId，先用模拟配置做全量密钥校验，绝不在失败前改写全局音色或切场景
        val resolvedTargetSpeakerId = if (requestedVoice.isNotEmpty()) {
            val resolved = resolveVoice(requestedVoice, currentSettings.customVoices)
                ?: return McpToolCallResult(
                    text = "未找到匹配的豆包 3.0 音色：「$requestedVoice」。请先调用 list_voices 查看可用音色。",
                    isError = true,
                )
            resolved.id
        } else {
            currentSettings.speakerId
        }
        val effectivePrecheckSettings = currentSettings.copy(speakerId = resolvedTargetSpeakerId)
        val effectiveTtsConfig = effectivePrecheckSettings.effectiveTtsConfig()
        if (!effectiveTtsConfig.isConfigured()) {
            return McpToolCallResult(
                text = "尚未在幻声AI「设置 → 03 · 豆包语音服务」填写火山引擎 API Key。",
                isError = true,
            )
        }
        if (currentSettings.recordTranslateEnabled && !currentSettings.arkTranslation.isConfigured()) {
            return McpToolCallResult(
                text = "当前已开启「录音发送 · 变声翻译」，但尚未在幻声AI「设置 → 04 · 翻译引擎」填写火山方舟 API Key。",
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
        val targetSpeakerId = resolvedTargetSpeakerId
        val settingsBeforeUpdate = settingsStore.current()
        val voiceName = DoubaoVoicePresets.displayName(targetSpeakerId, settingsBeforeUpdate.customVoices)

        // 若引擎正在运行：单次原子落盘目标音色与「录音发送」场景（避免多次写盘与 800ms 蓝牙防抖被击穿）
        if (running) {
            val needSpeakerWrite = requestedVoice.isNotEmpty() && settingsBeforeUpdate.speakerId != targetSpeakerId
            val needSceneWrite = settingsBeforeUpdate.sceneMode != SceneMode.RECORD_SEND
            if (needSpeakerWrite || needSceneWrite) {
                val atomicSaved = settingsStore.update { cur ->
                    val withSpeaker = if (needSpeakerWrite) cur.copy(speakerId = targetSpeakerId) else cur
                    if (withSpeaker.sceneMode != SceneMode.RECORD_SEND) {
                        SettingsTransitions.applySceneMode(withSpeaker, SceneMode.RECORD_SEND)
                    } else {
                        withSpeaker
                    }
                }
                if (!atomicSaved) {
                    return McpToolCallResult(
                        text = "配置保存失败：本地持久化配置文件损坏不可读，已保护原数据未覆写，请在幻声AI 设置页确认恢复默认配置后重试。",
                        isError = true,
                    )
                }
            }
            val syncDeadline = System.currentTimeMillis() + 650L
            while (System.currentTimeMillis() < syncDeadline) {
                val snap = PhantomRuntimeHub.snapshot.value
                if (snap.speakerId == targetSpeakerId && snap.sceneMode == SceneMode.RECORD_SEND) break
                delay(30)
            }
            val syncedSnap = PhantomRuntimeHub.snapshot.value
            if (syncedSnap.runState != EngineRunState.RUNNING ||
                syncedSnap.mode != VoiceMode.AI_CHANGE ||
                syncedSnap.sceneMode != SceneMode.RECORD_SEND ||
                syncedSnap.speakerId != targetSpeakerId
            ) {
                return McpToolCallResult(
                    text = "引擎未在规定时间内同步到「录音发送 + AI 变声 + 目标音色（$voiceName）」，已拒绝发起合成。",
                    isError = true,
                )
            }

            val beforeMetrics = syncedSnap.metrics
            val prevReqSeq = beforeMetrics.stagedRequestSeq
            val prevClipId = beforeMetrics.stagedClipId
            val reqToken = "mcp-${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}"

            val synthStartedAt = System.currentTimeMillis()
            val dispatchWaiter = PhantomRuntimeHub.registerSynthesizeWaiter(reqToken)
            // A01/H03：将已核验的不可变 targetSpeakerId 直传服务与管线，杜绝异步设置漂移或并发切音色导致错音色提交 READY
            val dispatched = VoiceChangerService.synthesizeTextClip(
                context = context,
                text = text,
                requestToken = reqToken,
                speakerId = targetSpeakerId,
            )
            if (!dispatched) {
                PhantomRuntimeHub.clearSynthesizeWaiter(reqToken)
                return McpToolCallResult(
                    text = "合成指令派发失败：变声服务当前不可达或被系统后台策略拦截。",
                    isError = true,
                )
            }
            val deadline = synthStartedAt + SYNTHESIZE_WAIT_TIMEOUT_MS
            var assignedReqSeq = 0L
            try {
                delay(80)
                while (System.currentTimeMillis() < deadline) {
                    val liveSnap = PhantomRuntimeHub.snapshot.value
                    if (liveSnap.runState != EngineRunState.RUNNING) {
                        return McpToolCallResult(
                            text = "语音条合成中止：变声引擎已退出运行（当前状态：${liveSnap.runState.name.lowercase()}）。",
                            isError = true,
                        )
                    }
                    val ack = if (dispatchWaiter.isCompleted) runCatching { dispatchWaiter.await() }.getOrNull() else null
                    if (ack != null) {
                        if (!ack.accepted) {
                            val err = liveSnap.metrics.lastError.trim()
                            return McpToolCallResult(
                                text = if (err.isNotBlank()) "合成指令被引擎拒绝：$err" else "合成指令被引擎拒绝（可能已停止或场景已切换），请先确认引擎处于录音发送模式。",
                                isError = true,
                            )
                        }
                        if (assignedReqSeq == 0L && ack.reqSeq > 0L) {
                            assignedReqSeq = ack.reqSeq
                        }
                    }
                    val p = liveSnap.metrics
                    // C01：优先采用回执携带的精确 reqSeq，其次按专属 requestToken 认领；仅当快照序号严格大于本请求序号时才判被替代
                    if (assignedReqSeq == 0L && p.stagedRequestSeq > prevReqSeq && p.stagedRequestToken == reqToken) {
                        assignedReqSeq = p.stagedRequestSeq
                    }
                    if (assignedReqSeq > 0L && p.stagedRequestSeq > assignedReqSeq && p.stagedRequestToken != reqToken) {
                        return McpToolCallResult(
                            text = "语音条合成失败：已被更新的语音条请求替代。",
                            isError = true,
                        )
                    }
                    if (assignedReqSeq > 0L && p.stagedSettledSeq >= assignedReqSeq && p.stagedRequestSeq >= assignedReqSeq) {
                        val isFreshReady = p.stagedRequestSeq == assignedReqSeq &&
                            p.stagedRequestToken == reqToken &&
                            p.stagedState == StagedClipState.READY &&
                            p.stagedClipId > prevClipId &&
                            p.stagedText.trim() == text &&
                            p.stagedSpeakerId == targetSpeakerId
                        if (isFreshReady) {
                            val previewRequested = previewLocally &&
                                com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(p.stagedState, p.stagedHasClip) &&
                                VoiceChangerService.previewStagedClip(context)
                            val durSec = String.format(java.util.Locale.US, "%.1f", p.stagedDurationMs / 1000.0)
                            // M07：仅诚实报告 preview_requested（单向派单不伪造 preview_started=true）
                            val data = JSONObject()
                                .put("ready", true)
                                .put("clip_id", p.stagedClipId)
                                .put("speaker_id", targetSpeakerId)
                                .put("speaker_name", voiceName)
                                .put("duration_ms", p.stagedDurationMs)
                                .put("text", text)
                                .put("translated", p.stagedTranslatedText.isNotBlank())
                                .apply {
                                    if (p.stagedTranslatedText.isNotBlank()) {
                                        put("translated_text", p.stagedTranslatedText)
                                    }
                                }
                                .put("preview_requested", previewRequested)
                            val translatedHint = if (p.stagedTranslatedText.isNotBlank()) {
                                "（已译为：${p.stagedTranslatedText}）"
                            } else {
                                ""
                            }
                            return McpToolCallResult(
                                text = "已用「$voiceName」合成变声语音条（${durSec}s）${translatedHint}并备好！现在切到目标应用按住说话即可自动灌入。",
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
            } finally {
                PhantomRuntimeHub.clearSynthesizeWaiter(reqToken)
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

        // 若引擎未运行但用户勾选了 preview_locally：直接用已锁定目标音色的有效配置合成并在本机平滑播报（不污染持久化音色）
        if (previewLocally) {
            val previewSettings = settingsBeforeUpdate.copy(speakerId = targetSpeakerId)
            val previewTtsConfig = previewSettings.effectiveTtsConfig()
            var spokenText = text
            var translatedText = ""
            if (previewSettings.recordTranslateEnabled) {
                val targetLang = TranslationLanguages.normalizeTarget(previewSettings.recordTargetLang)
                val trResult = try {
                    VolcArkTranslationEngine(configProvider = { previewSettings.arkTranslation }).translate(
                        TranslationRequest(
                            text = text,
                            sourceLang = TranslationLanguages.AUTO,
                            targetLang = targetLang,
                        ),
                    )
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    return McpToolCallResult(
                        text = "变声翻译失败：${err.message ?: err.javaClass.simpleName}",
                        isError = true,
                    )
                }
                if (trResult.translatedText.isBlank()) {
                    return McpToolCallResult(
                        text = "变声翻译失败：未返回译文",
                        isError = true,
                    )
                }
                translatedText = trResult.translatedText.trim()
                spokenText = translatedText
            }
            val pcmOut = ByteArrayOutputStream(160 * 1024)
            DoubaoStreamingClients.synthesizePreview(
                config = previewTtsConfig,
                speakerId = targetSpeakerId,
                text = spokenText,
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
            playManagedPreview(pcm)
            val durMs = (pcm.size * 1000L / 48_000L).toInt()
            val durSec = String.format(java.util.Locale.US, "%.1f", durMs / 1000.0)
            val trNote = if (translatedText.isNotBlank()) "（已译为：$translatedText）" else ""
            val data = JSONObject()
                .put("ready", false)
                .put("preview_played", true)
                .put("speaker_id", targetSpeakerId)
                .put("speaker_name", voiceName)
                .put("duration_ms", durMs)
                .put("text", text)
                .put("translated", translatedText.isNotBlank())
                .apply {
                    if (translatedText.isNotBlank()) {
                        put("translated_text", translatedText)
                    }
                }
            return McpToolCallResult(
                text = "已用「$voiceName」在本机合成并播报完成（${durSec}s）${trNote}。如需灌入微信/QQ 语音条，请先调用 start_voice_changer 启动变声引擎。",
                structuredContent = data,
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
            val saved = settingsStore.update(patchTransform)
            if (!saved) {
                return McpToolCallResult(
                    text = "配置保存失败：本地持久化配置文件损坏不可读，已保护原数据未覆写，请在幻声AI 设置页确认恢复默认配置后重试。",
                    isError = true,
                )
            }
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
        var voiceChanged = false
        if (args.has("voice") && !args.isNull("voice")) {
            val voiceQuery = args.optSafeString("voice").trim()
            if (voiceQuery.isNotEmpty()) {
                val resolved = resolveVoice(voiceQuery, current.customVoices)
                    ?: return McpToolCallResult(
                        text = "未找到匹配的豆包 3.0 音色：「$voiceQuery」。请先调用 list_voices 查看可用 3.0 音色名称或 ID。",
                        isError = true,
                    ) to null
                nextSpeaker = resolved.id
                voiceChanged = true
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

        fun parseStrictBoolean(key: String): Pair<Boolean?, McpToolCallResult?> {
            if (!args.has(key) || args.isNull(key)) return null to null
            val v = args.opt(key)
            return if (v is Boolean) {
                v to null
            } else {
                null to McpToolCallResult(text = "参数 $key 类型错误：需要布尔值（true / false）。", isError = true)
            }
        }

        fun parseStrictInt(key: String): Pair<Int?, McpToolCallResult?> {
            if (!args.has(key) || args.isNull(key)) return null to null
            val v: Any = args.opt(key)
                ?: return null to McpToolCallResult(text = "参数 $key 类型错误：需要整数。", isError = true)
            // L02：窄化为 Int 前先在宽类型上校验有限性、整数语义与 Int 边界，禁止 64 位超大数静默截断绕回合理值
            return when (v) {
                is Int -> v to null
                is Short -> v.toInt() to null
                is Byte -> v.toInt() to null
                is Long -> {
                    if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                        v.toInt() to null
                    } else {
                        null to McpToolCallResult(text = "参数 $key 超出整数范围（$v）。", isError = true)
                    }
                }
                is Double -> {
                    if (v.isFinite() && v == kotlin.math.floor(v) &&
                        v >= Int.MIN_VALUE.toDouble() && v <= Int.MAX_VALUE.toDouble()
                    ) {
                        v.toInt() to null
                    } else {
                        null to McpToolCallResult(text = "参数 $key 类型或范围错误：需要合法 32 位整数。", isError = true)
                    }
                }
                is Float -> {
                    val d = v.toDouble()
                    if (d.isFinite() && d == kotlin.math.floor(d) &&
                        d >= Int.MIN_VALUE.toDouble() && d <= Int.MAX_VALUE.toDouble()
                    ) {
                        d.toInt() to null
                    } else {
                        null to McpToolCallResult(text = "参数 $key 类型或范围错误：需要合法 32 位整数。", isError = true)
                    }
                }
                else -> null to McpToolCallResult(text = "参数 $key 类型错误：需要整数。", isError = true)
            }
        }

        var nextRecordTranslate = current.recordTranslateEnabled
        val (parsedRecordTr, recordTrErr) = parseStrictBoolean("record_translate_enabled")
        if (recordTrErr != null) return recordTrErr to null
        if (parsedRecordTr != null) {
            nextRecordTranslate = parsedRecordTr
            changes.add("录音变声翻译 → ${if (nextRecordTranslate) "开启" else "关闭"}")
        }

        var nextRecordTgtLang = current.recordTargetLang
        if (args.has("record_target_lang") && !args.isNull("record_target_lang")) {
            val raw = args.optString("record_target_lang", "").trim().lowercase()
            val found = TranslationLanguages.findByCode(raw)?.takeIf { it.code != TranslationLanguages.AUTO }
                ?: return McpToolCallResult(
                    text = "不支持的录音翻译目标语种代码：$raw（可选 en / zh / ja / ko / ru / es / fr / de 等）",
                    isError = true,
                ) to null
            nextRecordTgtLang = found.code
            changes.add("录音翻译目标语种 → ${found.nameZh}")
        }

        var nextRemoteListen = current.remoteListenEnabled
        val (parsedRemoteListen, remoteListenErr) = parseStrictBoolean("remote_listen")
        if (remoteListenErr != null) return remoteListenErr to null
        if (parsedRemoteListen != null) {
            nextRemoteListen = parsedRemoteListen
            changes.add("听对方 → ${if (nextRemoteListen) "开启" else "关闭"}")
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

        var nextRemoteDubbing = current.remoteVoiceDubbingEnabled
        var forceEnableRemoteListenForDubbing = false
        val (parsedRemoteDubbing, remoteDubbingErr) = parseStrictBoolean("remote_voice_dubbing")
        if (remoteDubbingErr != null) return remoteDubbingErr to null
        if (parsedRemoteDubbing != null) {
            val wantDubbing = parsedRemoteDubbing
            if (wantDubbing && !HeadsetAudioGuard.canEnableRemoteVoiceDubbing(headsetConnected)) {
                return McpToolCallResult(
                    text = "${HeadsetAudioGuard.TIP_REMOTE_DUBBING_NEEDS_HEADSET}（未佩戴耳机时禁止开启翻译对方声音）。",
                    isError = true,
                ) to null
            }
            if (wantDubbing && parsedRemoteListen == false) {
                return McpToolCallResult(
                    text = "开启翻译对方声音（remote_voice_dubbing=true）时必须开启听对方（remote_listen=true）。",
                    isError = true,
                ) to null
            }
            nextRemoteDubbing = wantDubbing
            if (wantDubbing && !nextRemoteListen) {
                nextRemoteListen = true
                forceEnableRemoteListenForDubbing = true
            }
            changes.add("翻译对方声音 → ${if (wantDubbing) "开启" else "关闭"}")
        }

        var nextRemoteSubtitleOverlay = current.remoteSubtitleOverlayEnabled
        val (parsedRemoteSubOverlay, remoteSubOverlayErr) = parseStrictBoolean("remote_subtitle_overlay")
        if (remoteSubOverlayErr != null) return remoteSubOverlayErr to null
        if (parsedRemoteSubOverlay != null) {
            nextRemoteSubtitleOverlay = parsedRemoteSubOverlay
            changes.add("对方悬浮字幕 → ${if (nextRemoteSubtitleOverlay) "显示" else "隐藏"}")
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
            if (nextScene == SceneMode.RECORD_SEND && nextVoiceMode == VoiceMode.PASSTHROUGH) {
                return McpToolCallResult(
                    text = "录音发送模式（record_send）为严格隔离真实麦克风，不支持原声透传（passthrough），请使用 ai_change 或 mute。",
                    isError = true,
                ) to null
            }
            changes.add("模式 → ${nextVoiceMode.name.lowercase()}")
        } else if (nextScene == SceneMode.RECORD_SEND && nextVoiceMode == VoiceMode.PASSTHROUGH) {
            nextVoiceMode = VoiceMode.AI_CHANGE
            changes.add("模式 → ai_change（录音发送自动归位）")
        }

        var nextEarMonitor = current.localMonitorEnabled
        val (parsedEarMonitor, earMonitorErr) = parseStrictBoolean("ear_monitor")
        if (earMonitorErr != null) return earMonitorErr to null
        if (parsedEarMonitor != null) {
            val wantOn = parsedEarMonitor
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
        val (parsedOverlay, overlayErr) = parseStrictBoolean("floating_overlay")
        if (overlayErr != null) return overlayErr to null
        if (parsedOverlay != null) {
            nextOverlay = parsedOverlay
            changes.add("悬浮球 → ${if (nextOverlay) "显示" else "隐藏"}")
        }

        var nextSilenceMs = current.endpointSilenceMs
        val (parsedSilenceMs, silenceErr) = parseStrictInt("endpoint_silence_ms")
        if (silenceErr != null) return silenceErr to null
        if (parsedSilenceMs != null) {
            nextSilenceMs = parsedSilenceMs.coerceIn(300, 2000)
            changes.add("断句停顿 → ${nextSilenceMs}ms")
        }

        var nextVad = current.vadRmsThreshold
        val (parsedVad, vadErr) = parseStrictInt("vad_rms_threshold")
        if (vadErr != null) return vadErr to null
        if (parsedVad != null) {
            nextVad = parsedVad.coerceIn(80, 2000)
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
                    val token = addArr.optSafeString(i).trim()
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
                    val token = removeArr.optSafeString(i).trim()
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

        val hasOutSrcArg = args.has("translation_source_lang") && !args.isNull("translation_source_lang")
        val hasOutTgtArg = args.has("translation_target_lang") && !args.isNull("translation_target_lang")
        val hasRemSrcArg = args.has("remote_source_lang") && !args.isNull("remote_source_lang")
        val hasRemTgtArg = args.has("remote_target_lang") && !args.isNull("remote_target_lang")

        val addSet = nextTargets - current.targetPackages
        val removeSet = current.targetPackages - nextTargets
        val hasVoiceArg = voiceChanged
        val hasSceneArg = args.has("scene_mode") && !args.isNull("scene_mode")
        val hasVoiceModeArg = args.has("voice_mode") && !args.isNull("voice_mode")
        val hasEarMonitorArg = args.has("ear_monitor") && !args.isNull("ear_monitor")
        val hasOverlayArg = args.has("floating_overlay") && !args.isNull("floating_overlay")
        val hasSilenceArg = args.has("endpoint_silence_ms") && !args.isNull("endpoint_silence_ms")
        val hasVadArg = args.has("vad_rms_threshold") && !args.isNull("vad_rms_threshold")
        val hasTrEngineArg = args.has("translation_engine") && !args.isNull("translation_engine")
        val hasOutLangArg = hasTrEngineArg || hasOutSrcArg || hasOutTgtArg
        val hasRemoteListenArg = (args.has("remote_listen") && !args.isNull("remote_listen")) || forceEnableRemoteListenForDubbing
        val hasRemoteDubbingArg = args.has("remote_voice_dubbing") && !args.isNull("remote_voice_dubbing")
        val hasRemoteSubtitleOverlayArg = args.has("remote_subtitle_overlay") && !args.isNull("remote_subtitle_overlay")
        val hasRemoteLangArg = hasTrEngineArg || hasRemSrcArg || hasRemTgtArg
        val hasRecordTranslateArg = args.has("record_translate_enabled") && !args.isNull("record_translate_enabled")
        val hasRecordTargetLangArg = args.has("record_target_lang") && !args.isNull("record_target_lang")

        val patchTransform: (PhantomSettings) -> PhantomSettings = { latest ->
            val mergedTargets = (latest.targetPackages + addSet) - removeSet
            val finalScene = if (hasSceneArg) nextScene else latest.sceneMode
            val rawVoiceMode = if (hasVoiceModeArg) nextVoiceMode else latest.voiceMode
            val finalTrEngine = if (hasTrEngineArg) nextTrEngine else latest.translationEngine
            // 在 update(latest) 原子闭包内做语种归一化，防止并发 update_voice_settings 互相覆盖未传入的一侧语种
            val baseOutSrc = if (hasOutSrcArg) nextSrcLang else latest.translationSourceLang
            val baseOutTgt = if (hasOutTgtArg) nextTgtLang else latest.translationTargetLang
            val (resolvedOutSrc, resolvedOutTgt) = if (hasOutSrcArg && !hasOutTgtArg) {
                TranslationLanguages.applySourceChange(baseOutSrc, baseOutTgt, finalTrEngine)
            } else {
                TranslationLanguages.applyTargetChange(baseOutSrc, baseOutTgt, finalTrEngine)
            }
            val baseRemSrc = if (hasRemSrcArg) nextRemoteSrcLang else latest.remoteSourceLang
            val baseRemTgt = if (hasRemTgtArg) nextRemoteTgtLang else latest.remoteTargetLang
            val (resolvedRemSrc, resolvedRemTgt) = if (hasRemSrcArg && !hasRemTgtArg) {
                TranslationLanguages.applySourceChange(baseRemSrc, baseRemTgt, finalTrEngine)
            } else {
                TranslationLanguages.applyTargetChange(baseRemSrc, baseRemTgt, finalTrEngine)
            }

            val withBaseFields = SettingsTransitions.enforceRecordSendVoiceMode(
                latest.copy(
                    speakerId = if (hasVoiceArg) nextSpeaker else latest.speakerId,
                    sceneMode = finalScene,
                    voiceMode = rawVoiceMode,
                    localMonitorEnabled = if (hasEarMonitorArg) nextEarMonitor else latest.localMonitorEnabled,
                    floatingOverlayEnabled = if (hasOverlayArg) nextOverlay else latest.floatingOverlayEnabled,
                    endpointSilenceMs = if (hasSilenceArg) nextSilenceMs else latest.endpointSilenceMs,
                    vadRmsThreshold = if (hasVadArg) nextVad else latest.vadRmsThreshold,
                    targetPackages = mergedTargets,
                    translationEngine = finalTrEngine,
                    translationSourceLang = if (hasOutLangArg) resolvedOutSrc else latest.translationSourceLang,
                    translationTargetLang = if (hasOutLangArg) resolvedOutTgt else latest.translationTargetLang,
                    remoteSourceLang = if (hasRemoteLangArg) resolvedRemSrc else latest.remoteSourceLang,
                    remoteTargetLang = if (hasRemoteLangArg) resolvedRemTgt else latest.remoteTargetLang,
                    recordTranslateEnabled = if (hasRecordTranslateArg) nextRecordTranslate else latest.recordTranslateEnabled,
                    recordTargetLang = if (hasRecordTargetLangArg) nextRecordTgtLang else latest.recordTargetLang,
                ),
            )
            // 与主界面/悬浮球共享 SettingsTransitions 单一真相源，保持防空烧与字幕锁状态三端严格一致
            val withRemoteListen = SettingsTransitions.applyRemoteListenPatch(
                cur = withBaseFields,
                remoteListen = if (hasRemoteListenArg) nextRemoteListen else null,
                remoteDubbing = if (hasRemoteDubbingArg) nextRemoteDubbing else null,
                remoteSubtitleOverlay = if (hasRemoteSubtitleOverlayArg) nextRemoteSubtitleOverlay else null,
            )
            // 运行中修改音色/语种等无关参数时不按瞬时耳机态强行清洗，避免击穿 VoiceChangerService 的 800ms 蓝牙切轨防抖；
            // 但待命/错误/通话退让态，或切离「录音发送」场景时必须同步清洗，避免无耳机下残留非法耳返态。
            val runStateNow = PhantomRuntimeHub.snapshot.value.runState
            val engineIdle = runStateNow == EngineRunState.STOPPED ||
                runStateNow == EngineRunState.ERROR ||
                runStateNow == EngineRunState.YIELDED_FOR_CELLULAR_CALL
            val leavingRecordSend = hasSceneArg &&
                latest.sceneMode == SceneMode.RECORD_SEND &&
                finalScene != SceneMode.RECORD_SEND
            if (engineIdle || hasEarMonitorArg || hasRemoteDubbingArg || leavingRecordSend) {
                HeadsetAudioGuard.sanitizeSettings(withRemoteListen, headsetConnected = headsetConnected)
            } else {
                withRemoteListen
            }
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
        val allRejected = changes.isEmpty() && rejectedApps.isNotEmpty()
        return McpToolCallResult(text = summary, isError = allRejected) to (if (allRejected) null else patchTransform)
    }

    companion object {
        private const val START_WAIT_TIMEOUT_MS = 8_500L
        private const val SYNTHESIZE_WAIT_TIMEOUT_MS = 22_000L
        /** 与悬浮文字合成浮卡保持一致的单次文本长度上限，防 AI Agent 误传超长文本触发高额计费。 */
        private const val MAX_VOICE_TEXT_LENGTH = 1500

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
