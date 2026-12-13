package com.phantomvoice.app.ui

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.phantomvoice.app.bridge.AudioBridgeHost
import com.phantomvoice.app.bridge.ShizukuBridgeHelper
import com.phantomvoice.app.bridge.ShizukuStatus
import com.phantomvoice.app.data.AppWhitelistProvider
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.InstalledAppEntry
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.SettingsStore
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.doubao.DoubaoStreamingClients
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.SmoothPreviewPlayer
import com.phantomvoice.app.mcp.McpRuntimeHub
import com.phantomvoice.app.mcp.McpRuntimeSnapshot
import com.phantomvoice.app.mcp.McpServerService
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.service.StartPreflightBlocker
import com.phantomvoice.app.service.StartPreflightGuard
import com.phantomvoice.app.service.VoiceChangerService
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import com.phantomvoice.app.translation.TranslationRequest
import com.phantomvoice.app.translation.VolcArkTranslationEngine
import com.phantomvoice.app.translation.VolcLiveInterpret2Engine
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class PhantomViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SettingsStore(application)
    private val audioManager = application.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var headsetDeviceCallback: AudioDeviceCallback? = null

    private val _headsetConnected = MutableStateFlow(HeadsetAudioGuard.isHeadsetOutputConnected(audioManager))
    val headsetConnected: StateFlow<Boolean> = _headsetConnected.asStateFlow()

    private val _shizukuStatus = MutableStateFlow(ShizukuBridgeHelper.queryStatus(application))
    val shizukuStatus: StateFlow<ShizukuStatus> = _shizukuStatus.asStateFlow()

    private val _startBlocker = MutableStateFlow<StartPreflightBlocker?>(null)
    val startBlocker: StateFlow<StartPreflightBlocker?> = _startBlocker.asStateFlow()

    private val _preflightChecking = MutableStateFlow(false)
    val preflightChecking: StateFlow<Boolean> = _preflightChecking.asStateFlow()

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuStatus()
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        refreshShizukuStatus()
    }

    val settings: StateFlow<PhantomSettings> = store.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PhantomSettings(),
    )

    val runtime: StateFlow<RuntimeSnapshot> = PhantomRuntimeHub.snapshot
    val mcpRuntime: StateFlow<McpRuntimeSnapshot> = McpRuntimeHub.snapshot

    private val _installedApps = MutableStateFlow<List<InstalledAppEntry>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppEntry>> = _installedApps.asStateFlow()

    private val _appsLoading = MutableStateFlow(false)
    val appsLoading: StateFlow<Boolean> = _appsLoading.asStateFlow()

    private val _previewStatus = MutableStateFlow("")
    val previewStatus: StateFlow<String> = _previewStatus.asStateFlow()

    private val _previewBusy = MutableStateFlow(false)
    val previewBusy: StateFlow<Boolean> = _previewBusy.asStateFlow()

    private val _translationTestStatus = MutableStateFlow("")
    val translationTestStatus: StateFlow<String> = _translationTestStatus.asStateFlow()

    private val _translationTestBusy = MutableStateFlow(false)
    val translationTestBusy: StateFlow<Boolean> = _translationTestBusy.asStateFlow()

    private val _liveInterpret2TestStatus = MutableStateFlow("")
    val liveInterpret2TestStatus: StateFlow<String> = _liveInterpret2TestStatus.asStateFlow()

    private val _liveInterpret2TestBusy = MutableStateFlow(false)
    val liveInterpret2TestBusy: StateFlow<Boolean> = _liveInterpret2TestBusy.asStateFlow()

    private var previewJob: Job? = null
    private var translationTestJob: Job? = null
    private var liveInterpret2TestJob: Job? = null
    @Volatile
    private var activePreviewPlayer: SmoothPreviewPlayer? = null
    // A04：进入双机自测前快照用户原先的静音/听对方状态，退出自测时原样还原
    private var preSelfTestVoiceMode: VoiceMode? = null
    private var preSelfTestRemoteListen: Boolean? = null

    init {
        registerHeadsetObserver()
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        }
        // 冷启动时确保旧版 2.0 音色平滑迁移至 3.0 默认「团子」；引擎未运行时回到「实时对话」首屏并按耳机状态硬清洗
        viewModelScope.launch {
            val isStopped = PhantomRuntimeHub.snapshot.value.runState == EngineRunState.STOPPED
            val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
            _headsetConnected.value = hasHeadset
            PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
            store.update { cur ->
                val validSpeaker = if (DoubaoVoicePresets.isSupportedSpeaker(cur.speakerId, cur.customVoices)) {
                    cur.speakerId
                } else {
                    DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID
                }
                val base = if (isStopped) {
                    cur.copy(
                        speakerId = validSpeaker,
                        sceneMode = SceneMode.REALTIME_CHAT,
                        localMonitorEnabled = false,
                        subtitleOverlayTouchLocked = true,
                        translateSelfTestEnabled = false,
                    )
                } else if (validSpeaker != cur.speakerId) {
                    cur.copy(speakerId = validSpeaker)
                } else {
                    cur
                }
                HeadsetAudioGuard.sanitizeSettings(base, hasHeadset)
            }
            val latest = store.current()
            if (latest.mcpServerEnabled && !McpRuntimeHub.snapshot.value.running) {
                runCatching { McpServerService.start(getApplication()) }
            }
        }
        refreshInstalledApps()
    }

    private fun registerHeadsetObserver() {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                syncHeadsetConnection()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                syncHeadsetConnection()
            }
        }
        headsetDeviceCallback = cb
        runCatching { audioManager.registerAudioDeviceCallback(cb, mainHandler) }
    }

    private fun syncHeadsetConnection() {
        val prevConnected = _headsetConnected.value
        val connected = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        _headsetConnected.value = connected
        PhantomRuntimeHub.update { it.copy(headsetConnected = connected) }
        // 引擎未运行时拔掉耳机也要立刻把持久化中的对方语音播报复位，保持待命态与运行态规则完全一致（修复 D01）
        if (!connected && PhantomRuntimeHub.snapshot.value.runState == EngineRunState.STOPPED) {
            viewModelScope.launch {
                store.update { cur ->
                    if (prevConnected) {
                        HeadsetAudioGuard.sanitizeOnHeadsetDisconnected(cur)
                    } else {
                        HeadsetAudioGuard.sanitizeSettings(cur, headsetConnected = false)
                    }
                }
            }
        }
    }

    fun refreshShizukuStatus() {
        _shizukuStatus.value = ShizukuBridgeHelper.queryStatus(getApplication())
    }

    fun requestShizukuPermission(onResult: ((Boolean) -> Unit)? = null) {
        ShizukuBridgeHelper.requestPermission { granted ->
            refreshShizukuStatus()
            onResult?.invoke(granted)
        }
    }

    fun openShizukuApp(): Boolean = ShizukuBridgeHelper.openShizukuApp(getApplication())

    fun dismissStartBlocker() {
        _startBlocker.value = null
    }

    fun showMicPermissionDeniedBlocker() {
        _startBlocker.value = StartPreflightGuard.micPermissionDeniedBlocker()
    }

    /**
     * 启动前权限与配置预检：
     * - 未通过时弹出暖纸友好提示并拒绝启动（不拉起前台服务、不闪通知栏、不进红态 ERROR）；
     * - 全部通过后触发 [onPassed] 继续麦克风权限检查与服务启动。
     */
    fun runStartPreflight(onPassed: () -> Unit) {
        if (_preflightChecking.value) return
        viewModelScope.launch {
            _preflightChecking.value = true
            try {
                val cur = store.current()
                val shizuku = if (cur.bridgeBackendMode == BridgeBackendMode.SHIZUKU) {
                    ShizukuBridgeHelper.queryStatus(getApplication()).also { _shizukuStatus.value = it }
                } else {
                    null
                }
                val rootOk = if (cur.bridgeBackendMode == BridgeBackendMode.ROOT_KSU) {
                    withContext(Dispatchers.IO) { AudioBridgeHost.probeRootAvailable() }
                } else {
                    null
                }
                val blocker = StartPreflightGuard.evaluate(
                    settings = cur,
                    shizukuStatus = shizuku,
                    rootAvailable = rootOk,
                )
                if (blocker != null) {
                    _startBlocker.value = blocker
                } else {
                    _startBlocker.value = null
                    onPassed()
                }
            } finally {
                _preflightChecking.value = false
            }
        }
    }

    /**
     * 安全切换音频桥授权后端：
     * - 待命态允许自由切换（方便提前配置或查看 Shizuku 授权状态）；
     * - 运行中切换前先校验目标后端是否已就绪，未就绪则拒绝切换并返回友好提示，保护当前运行通道不被打断。
     */
    fun switchBridgeBackendMode(target: BridgeBackendMode, onBlockedTip: (String) -> Unit) {
        val currentSettings = settings.value
        if (currentSettings.bridgeBackendMode == target) {
            if (target == BridgeBackendMode.SHIZUKU) refreshShizukuStatus()
            return
        }
        val state = runtime.value.runState
        val isActive = state == EngineRunState.RUNNING || state == EngineRunState.STARTING
        if (!isActive) {
            updateSettings { it.copy(bridgeBackendMode = target) }
            if (target == BridgeBackendMode.SHIZUKU) refreshShizukuStatus()
            return
        }
        viewModelScope.launch {
            when (target) {
                BridgeBackendMode.SHIZUKU -> {
                    val st = ShizukuBridgeHelper.queryStatus(getApplication())
                    _shizukuStatus.value = st
                    if (!st.isReady) {
                        onBlockedTip("引擎运行中：${st.summary}，已保持当前 Root 通道运行")
                        return@launch
                    }
                    updateSettings { it.copy(bridgeBackendMode = BridgeBackendMode.SHIZUKU) }
                }
                BridgeBackendMode.ROOT_KSU -> {
                    val rootOk = withContext(Dispatchers.IO) { AudioBridgeHost.probeRootAvailable() }
                    if (!rootOk) {
                        onBlockedTip("引擎运行中：未检测到 Root 授权，已保持当前 Shizuku 通道运行")
                        return@launch
                    }
                    updateSettings { it.copy(bridgeBackendMode = BridgeBackendMode.ROOT_KSU) }
                }
            }
        }
    }

    fun refreshInstalledApps() {
        viewModelScope.launch {
            _appsLoading.value = true
            _installedApps.value = AppWhitelistProvider.loadSelectableApps(getApplication())
            _appsLoading.value = false
        }
    }

    fun updateSettings(transform: (PhantomSettings) -> PhantomSettings) {
        viewModelScope.launch {
            val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
            _headsetConnected.value = hasHeadset
            PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
            store.update { cur ->
                val updated = transform(cur)
                if (cur.doubaoAsr.apiKey != updated.doubaoAsr.apiKey) {
                    _previewStatus.value = ""
                    if (updated.liveInterpret2.apiKey.isBlank()) {
                        _liveInterpret2TestStatus.value = ""
                    }
                }
                if (cur.arkTranslation.apiKey != updated.arkTranslation.apiKey ||
                    cur.arkTranslation.model != updated.arkTranslation.model
                ) {
                    _translationTestStatus.value = ""
                }
                if (cur.liveInterpret2.apiKey != updated.liveInterpret2.apiKey) {
                    _liveInterpret2TestStatus.value = ""
                }
                val normalized = if (updated.translationEngine == TranslationEngineType.LIVE_INTERPRET_2 &&
                    cur.translationEngine != TranslationEngineType.LIVE_INTERPRET_2
                ) {
                    val (outSrc, outTgt) = TranslationLanguages.resolveOutgoingPair(
                        updated.translationSourceLang,
                        updated.translationTargetLang,
                        TranslationEngineType.LIVE_INTERPRET_2,
                    )
                    val (remSrc, remTgt) = TranslationLanguages.resolveRemotePair(
                        updated.remoteSourceLang,
                        updated.remoteTargetLang,
                        TranslationEngineType.LIVE_INTERPRET_2,
                    )
                    updated.copy(
                        translationSourceLang = outSrc,
                        translationTargetLang = outTgt,
                        remoteSourceLang = remSrc,
                        remoteTargetLang = remTgt,
                    )
                } else {
                    updated
                }
                HeadsetAudioGuard.sanitizeSettings(normalized, hasHeadset)
            }
        }
    }

    /** 新增或编辑自定义音色（支持专属 Resource ID），保存后自动选中方便立即试听。 */
    fun saveCustomVoice(
        originalId: String?,
        name: String,
        speakerId: String,
        resourceId: String,
    ) {
        val cleanId = speakerId.trim()
        if (cleanId.isEmpty()) return
        val cleanName = name.trim().ifEmpty { cleanId }
        val cleanRes = resourceId.trim()
        updateSettings { cur ->
            val updated = cur.customVoices.toMutableList()
            val matchKey = originalId?.trim()?.takeIf { it.isNotEmpty() } ?: cleanId
            val existingIdx = updated.indexOfFirst { it.id.trim() == matchKey }
            val entry = CustomVoicePreset(id = cleanId, name = cleanName, resourceId = cleanRes)
            if (existingIdx >= 0) {
                updated[existingIdx] = entry
                // 若修改了 ID，顺便移除同 ID 的其他重复项
                val dedup = updated.filterIndexed { idx, item -> idx == existingIdx || item.id.trim() != cleanId }
                cur.copy(customVoices = dedup, speakerId = cleanId)
            } else {
                updated.removeAll { it.id.trim() == cleanId }
                updated.add(0, entry)
                cur.copy(customVoices = updated, speakerId = cleanId)
            }
        }
    }

    fun deleteCustomVoice(id: String) {
        val cleanId = id.trim()
        updateSettings { cur ->
            val remaining = cur.customVoices.filterNot { it.id.trim() == cleanId }
            val nextSpeaker = if (cur.speakerId.trim() == cleanId) {
                DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID
            } else {
                cur.speakerId
            }
            cur.copy(customVoices = remaining, speakerId = nextSpeaker)
        }
    }

    fun toggleTargetPackage(pkg: String) {
        updateSettings { cur ->
            val next = cur.targetPackages.toMutableSet()
            if (pkg in next) next.remove(pkg) else next.add(pkg)
            cur.copy(targetPackages = next)
        }
    }

    fun selectMode(mode: VoiceMode) {
        updateSettings { it.copy(voiceMode = mode) }
        val state = runtime.value.runState
        if (state == EngineRunState.RUNNING || state == EngineRunState.STARTING) {
            VoiceChangerService.switchMode(getApplication(), mode)
        }
    }

    fun selectSceneMode(sceneMode: SceneMode) {
        updateSettings { it.copy(sceneMode = sceneMode) }
        val state = runtime.value.runState
        if (state == EngineRunState.RUNNING || state == EngineRunState.STARTING) {
            VoiceChangerService.switchSceneMode(getApplication(), sceneMode)
        }
    }

    fun setTranslationSourceLang(code: String) {
        val norm = TranslationLanguages.normalizeSource(code)
        updateSettings { cur ->
            val (nextSource, nextTarget) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                TranslationLanguages.enforceAst2Pair(norm, cur.translationTargetLang, preferKeepSource = true)
            } else {
                val t = if (norm != TranslationLanguages.AUTO && norm == cur.translationTargetLang) {
                    if (norm == "zh") "en" else "zh"
                } else {
                    cur.translationTargetLang
                }
                norm to t
            }
            cur.copy(translationSourceLang = nextSource, translationTargetLang = nextTarget)
        }
    }

    fun setTranslationTargetLang(code: String) {
        val norm = TranslationLanguages.normalizeTarget(code)
        updateSettings { cur ->
            val (nextSource, nextTarget) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                TranslationLanguages.enforceAst2Pair(cur.translationSourceLang, norm, preferKeepSource = false)
            } else {
                val s = if (cur.translationSourceLang == norm) {
                    if (norm == "zh") "en" else "zh"
                } else {
                    cur.translationSourceLang
                }
                s to norm
            }
            cur.copy(translationSourceLang = nextSource, translationTargetLang = nextTarget)
        }
    }

    fun swapTranslationLanguages() {
        updateSettings { cur ->
            val (swappedSrc, swappedTgt) = TranslationLanguages.swapPair(
                cur.translationSourceLang,
                cur.translationTargetLang,
            )
            val (nextSrc, nextTgt) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                TranslationLanguages.enforceAst2Pair(swappedSrc, swappedTgt, preferKeepSource = false)
            } else {
                swappedSrc to swappedTgt
            }
            cur.copy(translationSourceLang = nextSrc, translationTargetLang = nextTgt)
        }
    }

    fun setRemoteSourceLang(code: String) {
        val norm = TranslationLanguages.normalizeSource(code)
        updateSettings { cur ->
            val (nextSource, nextTarget) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                TranslationLanguages.enforceAst2Pair(norm, cur.remoteTargetLang, preferKeepSource = true)
            } else {
                val t = if (norm != TranslationLanguages.AUTO && norm == cur.remoteTargetLang) {
                    if (norm == "zh") "en" else "zh"
                } else {
                    cur.remoteTargetLang
                }
                norm to t
            }
            cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        }
    }

    fun setRemoteTargetLang(code: String) {
        val norm = TranslationLanguages.normalizeTarget(code)
        updateSettings { cur ->
            val (nextSource, nextTarget) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                TranslationLanguages.enforceAst2Pair(cur.remoteSourceLang, norm, preferKeepSource = false)
            } else {
                val s = if (cur.remoteSourceLang != TranslationLanguages.AUTO && cur.remoteSourceLang == norm) {
                    if (norm == "zh") "en" else "zh"
                } else {
                    cur.remoteSourceLang
                }
                s to norm
            }
            cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        }
    }

    fun toggleRemoteListen() {
        val turningOff = settings.value.remoteListenEnabled
        if (turningOff && runtime.value.runState == EngineRunState.RUNNING) {
            VoiceChangerService.setSelfTestSpeaking(getApplication(), false)
        }
        updateSettings { cur ->
            val next = !cur.remoteListenEnabled
            cur.copy(
                remoteListenEnabled = next,
                translateSelfTestEnabled = if (!next) false else cur.translateSelfTestEnabled,
                subtitleOverlayTouchLocked = if (!next) true else cur.subtitleOverlayTouchLocked,
            )
        }
    }

    /**
     * 切换本地耳返（3B 代码层硬保护）：
     * - 仅运行中允许开启；
     * - 实时对话 / 实时翻译未连接耳机时硬禁止开启并返回轻提示；
     * - 录音发送灌注走虚拟声卡不采物理麦，外放开耳返完全安全无回声。
     */
    fun toggleLocalMonitor(): String? {
        if (runtime.value.runState != EngineRunState.RUNNING) return null
        val cur = settings.value
        val wantOn = !cur.localMonitorEnabled
        val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        _headsetConnected.value = hasHeadset
        PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
        if (wantOn && !HeadsetAudioGuard.canEnableMonitor(cur.sceneMode, hasHeadset)) {
            return HeadsetAudioGuard.TIP_MONITOR_NEEDS_HEADSET
        }
        updateSettings { it.copy(localMonitorEnabled = wantOn) }
        return if (wantOn) HeadsetAudioGuard.TIP_MONITOR_OPENED else null
    }

    /**
     * 切换「翻译对方声音」：
     * - 佩戴耳机开启时：直接听翻译后的语音并自动替换对方通话原声（不消游戏音效）；
     * - 双机自测模式无耳机时：允许半双工外放播报译文；
     * - 关闭时：听对方原声，不播报译文。
     */
    fun toggleRemoteVoiceTranslation(): String? {
        val cur = settings.value
        val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        val selfTest = HeadsetAudioGuard.isTranslateSelfTestActive(cur)
        val currentlyOn = cur.remoteSpeakTranslation && HeadsetAudioGuard.canEnableRemoteSpeak(hasHeadset, selfTest)
        val wantOn = !currentlyOn
        _headsetConnected.value = hasHeadset
        PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
        if (wantOn && !HeadsetAudioGuard.canEnableRemoteSpeak(hasHeadset, selfTest)) {
            return HeadsetAudioGuard.TIP_REMOTE_SPEAK_NEEDS_HEADSET
        }
        updateSettings {
            it.copy(
                remoteSpeakTranslation = wantOn,
                remoteMuteOriginalVoice = wantOn && hasHeadset,
            )
        }
        return if (!wantOn && !cur.remoteSubtitleOverlayEnabled) {
            "已关闭翻译对方声音 · 悬浮字幕当前也已关闭"
        } else {
            null
        }
    }

    /** 切换实时翻译「单人双机自测（半双工对讲态）」：默认闭麦听对方、按住我发言防空气串音与循环互译，退出时恢复开启前的静音/听对方状态。 */
    fun toggleTranslateSelfTest(): String? {
        val cur = settings.value
        val wantOn = !cur.translateSelfTestEnabled
        if (wantOn && cur.sceneMode != SceneMode.TRANSLATE) {
            return "请先切到「实时翻译」场景后开启双机自测"
        }
        val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        if (wantOn) {
            preSelfTestVoiceMode = cur.voiceMode
            preSelfTestRemoteListen = cur.remoteListenEnabled
        } else {
            // A04：无论引擎当前处于 RUNNING 还是桥重建 STARTING，退出自测一律发一次松手清零
            VoiceChangerService.setSelfTestSpeaking(getApplication(), false)
        }
        val restoreMode = if (!wantOn) preSelfTestVoiceMode else null
        val restoreListen = if (!wantOn) preSelfTestRemoteListen else null
        if (!wantOn) {
            preSelfTestVoiceMode = null
            preSelfTestRemoteListen = null
        }
        updateSettings { latest ->
            if (wantOn) {
                latest.copy(
                    translateSelfTestEnabled = true,
                    remoteListenEnabled = true,
                    voiceMode = VoiceMode.AI_CHANGE,
                )
            } else {
                val restored = latest.copy(
                    translateSelfTestEnabled = false,
                    voiceMode = restoreMode ?: latest.voiceMode,
                    remoteListenEnabled = restoreListen ?: latest.remoteListenEnabled,
                )
                HeadsetAudioGuard.sanitizeSettings(restored, hasHeadset)
            }
        }
        return if (wantOn) HeadsetAudioGuard.TIP_SELF_TEST_ENABLED else HeadsetAudioGuard.TIP_SELF_TEST_DISABLED
    }

    fun setSelfTestSpeaking(speaking: Boolean) {
        // A04：按下仅在 RUNNING 生效；松手必须无条件投递，绝不因桥短暂重启（STARTING）丢失松手导致一直锁死在发言态
        if (speaking && runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.setSelfTestSpeaking(getApplication(), speaking)
    }

    /** 切换屏幕上是否显示听对方悬浮双语字幕条（关闭后仅靠耳机语音播报或抽屉内查看）。 */
    fun toggleRemoteSubtitleOverlay(): String? {
        val cur = settings.value
        val wantOn = !cur.remoteSubtitleOverlayEnabled
        updateSettings {
            it.copy(
                remoteSubtitleOverlayEnabled = wantOn,
                subtitleOverlayTouchLocked = if (!wantOn) true else it.subtitleOverlayTouchLocked,
            )
        }
        return if (!wantOn && !cur.remoteSpeakTranslation) {
            "当前未开启语音播报，关闭悬浮字幕后仅在本页查看译文"
        } else {
            null
        }
    }

    /** 切换悬浮字幕拖动解锁（仅引擎运行、听对方与悬浮字幕均开启时允许解锁拖动，防止待命态“解锁空气”）。 */
    fun toggleSubtitleTouchLock(): String? {
        val cur = settings.value
        val wantUnlock = cur.subtitleOverlayTouchLocked
        if (wantUnlock && (runtime.value.runState != EngineRunState.RUNNING || !cur.remoteListenEnabled || !cur.remoteSubtitleOverlayEnabled)) {
            return "启动实时翻译并开启悬浮字幕后可调整字幕位置"
        }
        updateSettings { it.copy(subtitleOverlayTouchLocked = !it.subtitleOverlayTouchLocked) }
        return null
    }

    /** 测试火山引擎豆包同声传译 2.0 WebSocket 建连与鉴权握手（零音频计费，支持自动复用 03 密钥）。 */
    fun testLiveInterpret2Connection() {
        liveInterpret2TestJob?.cancel()
        val cfg = settings.value.effectiveLiveInterpret2Config()
        if (!cfg.isConfigured()) {
            _liveInterpret2TestStatus.value = "请先在「03 · 豆包语音服务」或此处填写火山引擎 API Key"
            return
        }
        val engine = VolcLiveInterpret2Engine { settings.value.effectiveLiveInterpret2Config() }
        liveInterpret2TestJob = viewModelScope.launch(Dispatchers.IO) {
            _liveInterpret2TestBusy.value = true
            _liveInterpret2TestStatus.value = "正在握手同声传译 2.0 服务…"
            try {
                val ms = engine.testConnection(cfg)
                _liveInterpret2TestStatus.value = "连通正常 · 握手 ${ms}ms · 已就绪（支持零样本原声复刻）"
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _liveInterpret2TestStatus.value = "测试失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _liveInterpret2TestBusy.value = false
            }
        }
    }

    /** 测试火山方舟翻译模型连通性与延迟。 */
    fun testTranslationConnection() {
        translationTestJob?.cancel()
        val cur = settings.value
        if (!cur.arkTranslation.isConfigured()) {
            _translationTestStatus.value = "请先填写火山方舟 API Key 与模型 ID"
            return
        }
        val engine = VolcArkTranslationEngine { settings.value.arkTranslation }
        val testReq = resolveArkConnectivityTestRequest(
            sourceLang = cur.translationSourceLang,
            targetLang = cur.translationTargetLang,
        )
        translationTestJob = viewModelScope.launch(Dispatchers.IO) {
            _translationTestBusy.value = true
            _translationTestStatus.value = "正在测试火山方舟翻译…"
            try {
                val res = engine.translate(testReq)
                val pairLabel = TranslationLanguages.shortPairLabel(testReq.sourceLang, testReq.targetLang)
                _translationTestStatus.value = "连通正常（$pairLabel）· ${res.latencyMs}ms · 译文：${res.translatedText}"
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _translationTestStatus.value = "测试失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _translationTestBusy.value = false
            }
        }
    }

    fun startRecordClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.startRecordClip(getApplication())
    }

    fun finishRecordClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.finishRecordClip(getApplication())
    }

    fun cancelRecordClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.cancelRecordClip(getApplication())
    }

    fun synthesizeTextClip(text: String) {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.synthesizeTextClip(getApplication(), text)
    }

    fun previewStagedClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.previewStagedClip(getApplication())
    }

    fun injectStagedClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.injectStagedClip(getApplication())
    }

    fun rearmStagedClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.rearmStagedClip(getApplication())
    }

    fun clearStagedClip() {
        if (runtime.value.runState != EngineRunState.RUNNING) return
        VoiceChangerService.clearStagedClip(getApplication())
    }

    fun startEngine() {
        VoiceChangerService.start(getApplication())
    }

    fun stopEngine() {
        VoiceChangerService.stop(getApplication())
    }

    /** 开关本机回环 MCP 服务（首次开启自动生成随机 Bearer Token）。 */
    fun setMcpServerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            store.update { cur ->
                val token = if (enabled && cur.mcpBearerToken.isBlank()) {
                    McpRuntimeHub.generateBearerToken()
                } else {
                    cur.mcpBearerToken
                }
                cur.copy(mcpServerEnabled = enabled, mcpBearerToken = token)
            }
            if (enabled) {
                McpServerService.start(getApplication())
            } else {
                McpServerService.stop(getApplication())
            }
        }
    }

    fun regenerateMcpToken() {
        val nextToken = McpRuntimeHub.generateBearerToken()
        updateSettings { it.copy(mcpBearerToken = nextToken) }
    }

    fun updateMcpPort(port: Int) {
        val clamped = port.coerceIn(1024, 65535)
        updateSettings { it.copy(mcpServerPort = clamped) }
    }

    /** 返回前台后同步 MCP 防冻结悬浮锚点状态，避免补授/撤回悬浮窗权限后底层不同步。 */
    fun syncMcpKeepAliveAnchorIfNeeded(hasOverlayPermission: Boolean) {
        val cur = settings.value
        val mcp = mcpRuntime.value
        if (!cur.mcpServerEnabled || !mcp.running) return
        val shouldBeAttached = cur.mcpOverlayKeepAlive && hasOverlayPermission
        if (mcp.overlayKeepAliveAttached != shouldBeAttached) {
            McpServerService.refreshKeepAlive(getApplication())
        }
    }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(getApplication())

    fun isIgnoringBatteryOptimizations(): Boolean {
        val app = getApplication<Application>()
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(app.packageName)
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 试听当前豆包 3.0 音色：先完整缓冲整句 PCM 再经平滑媒体轨播放，彻底杜绝网络抖动卡顿与切音色重叠。 */
    fun testTtsPreview() {
        stopTtsPreview()
        val cur = settings.value
        val ttsCfg = cur.effectiveTtsConfig()
        if (!ttsCfg.isConfigured()) {
            _previewStatus.value = "请先在「设置 → 豆包语音服务」填写火山引擎 API Key"
            return
        }
        val speaker = cur.speakerId.trim()
        val speakerName = DoubaoVoicePresets.displayName(speaker, cur.customVoices)
        val sampleText = "你好，我是幻声实时变声测试，当前音色是$speakerName，连接正常。"
        val player = SmoothPreviewPlayer()
        activePreviewPlayer = player
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            _previewBusy.value = true
            _previewStatus.value = "正在合成试听音频…"
            val pcmOut = ByteArrayOutputStream(160 * 1024)
            val startAt = System.currentTimeMillis()
            var firstChunkMs = 0L
            try {
                DoubaoStreamingClients.synthesizePreview(
                    config = ttsCfg,
                    speakerId = speaker,
                    text = sampleText,
                    onAudio24k = { chunk ->
                        if (firstChunkMs == 0L) {
                            firstChunkMs = (System.currentTimeMillis() - startAt).coerceAtLeast(1L)
                            _previewStatus.value = "正在缓冲试听音频（首包 ${firstChunkMs}ms）…"
                        }
                        if (pcmOut.size() + chunk.size <= MAX_PREVIEW_PCM_BYTES) {
                            pcmOut.write(chunk)
                        }
                    },
                )
                val pcm = pcmOut.toByteArray()
                if (pcm.isEmpty()) {
                    _previewStatus.value = "连接完成但未收到音频数据，请核对音色 ID"
                    return@launch
                }
                val durationSec = pcm.size.toFloat() / (DoubaoStreamingClients.TTS_SAMPLE_RATE * 2)
                _previewStatus.value = String.format(
                    Locale.US,
                    "试听播放中 · 首包 %dms · %.1fs",
                    firstChunkMs,
                    durationSec,
                )
                player.playPcm24kMono(pcm)
                _previewStatus.value = "试听完成 · 首包 ${firstChunkMs}ms · 共 ${pcm.size / 1024} KB"
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _previewStatus.value = "试听失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                player.stopImmediately()
                if (activePreviewPlayer === player) {
                    activePreviewPlayer = null
                    _previewBusy.value = false
                }
            }
        }
    }

    fun stopTtsPreview() {
        activePreviewPlayer?.stopImmediately()
        activePreviewPlayer = null
        previewJob?.cancel()
        previewJob = null
        _previewBusy.value = false
    }

    override fun onCleared() {
        runCatching {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        }
        headsetDeviceCallback?.let { cb ->
            runCatching { audioManager.unregisterAudioDeviceCallback(cb) }
        }
        headsetDeviceCallback = null
        stopTtsPreview()
        translationTestJob?.cancel()
        liveInterpret2TestJob?.cancel()
    }

    companion object {
        private const val MAX_PREVIEW_PCM_BYTES = 24_000 * 2 * 40 // 最多 40s 试听缓存

        /**
         * 为方舟连通性测试构造语种与样本一致的请求：
         * - 避免源语种为日/韩/俄等时把中文句子标成外语发送，导致返回怪异原文。
         */
        internal fun resolveArkConnectivityTestRequest(
            sourceLang: String,
            targetLang: String,
        ): TranslationRequest {
            val src = TranslationLanguages.normalizeSource(sourceLang)
            val tgt = TranslationLanguages.normalizeTarget(targetLang)
            return when {
                src == "en" -> TranslationRequest(
                    text = "Two enemies on B site, need backup now!",
                    sourceLang = "en",
                    targetLang = if (tgt == "en") "zh" else tgt,
                )
                src == "zh" || src == TranslationLanguages.AUTO -> TranslationRequest(
                    text = "B点有两个敌人，快过来支援一下！",
                    sourceLang = "zh",
                    targetLang = if (tgt == "zh") "en" else tgt,
                )
                else -> TranslationRequest(
                    text = "B点有两个敌人，快过来支援一下！",
                    sourceLang = "zh",
                    targetLang = if (tgt != "zh") tgt else src,
                )
            }
        }
    }
}
