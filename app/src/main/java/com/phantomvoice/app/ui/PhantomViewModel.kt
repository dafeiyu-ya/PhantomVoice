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
import com.phantomvoice.app.PhantomVoiceApp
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
import com.phantomvoice.app.data.SettingsTransitions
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class PhantomViewModel(application: Application) : AndroidViewModel(application) {
    private val store = PhantomVoiceApp.settingsStore(application)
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

    /** 启动预检通过的一次性事件流：跨旋屏/折叠屏配置变化由新 MainActivity 在 STARTED 态接续消费，杜绝旧 Activity 注销 launcher 崩溃。 */
    private val _startPreflightPassedEvents = Channel<Unit>(capacity = Channel.CONFLATED)
    val startPreflightPassedEvents: Flow<Unit> = _startPreflightPassedEvents.receiveAsFlow()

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

    val settingsCorrupted: StateFlow<Boolean> = store.decodeCorrupted

    val runtime: StateFlow<RuntimeSnapshot> = PhantomRuntimeHub.snapshot

    /** 屏蔽 5Hz 高频 micRms 抖动的 UI 专用运行快照，避免主屏与离屏设置页每秒 5 次全树重组。 */
    val runtimeUi: StateFlow<RuntimeSnapshot> = PhantomRuntimeHub.snapshot
        .map { snap -> snap.copy(telemetry = snap.telemetry.copy(micRms = 0)) }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = PhantomRuntimeHub.snapshot.value.let {
                it.copy(telemetry = it.telemetry.copy(micRms = 0))
            },
        )

    /** 供设置页「02 · 声学与收音」电平条按需独立订阅的实时麦克风 RMS 流。 */
    val micRmsFlow: Flow<Int> = PhantomRuntimeHub.snapshot
        .map { it.telemetry.micRms }
        .distinctUntilChanged()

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
    private var mcpToggleJob: Job? = null
    @Volatile
    private var activePreviewPlayer: SmoothPreviewPlayer? = null

    init {
        registerHeadsetObserver()
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        }
        // 冷启动时确保旧版 2.0 音色平滑迁移至 3.0 默认「团子」；引擎未运行时回到「实时对话」首屏并按耳机状态硬清洗
        viewModelScope.launch {
            val curRunState = PhantomRuntimeHub.snapshot.value.runState
            val isStopped = curRunState == EngineRunState.STOPPED
            val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
            _headsetConnected.value = hasHeadset
            if (curRunState == EngineRunState.STOPPED || curRunState == EngineRunState.ERROR) {
                PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
            }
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
                    )
                } else if (validSpeaker != cur.speakerId) {
                    cur.copy(speakerId = validSpeaker)
                } else {
                    cur
                }
                val engineIdle = curRunState == EngineRunState.STOPPED ||
                    curRunState == EngineRunState.ERROR ||
                    curRunState == EngineRunState.YIELDED_FOR_CELLULAR_CALL
                if (engineIdle) {
                    HeadsetAudioGuard.sanitizeSettings(base, hasHeadset)
                } else {
                    base
                }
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
        val connected = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        _headsetConnected.value = connected
        val curRunState = PhantomRuntimeHub.snapshot.value.runState
        // 引擎运行/启动期间由 VoiceChangerService 的 800ms 蓝牙切轨防抖机制独占权威状态，
        // ViewModel 仅在待命或错误态同步 RuntimeSnapshot 并清洗外放不安全开关。
        if (curRunState == EngineRunState.STOPPED || curRunState == EngineRunState.ERROR) {
            PhantomRuntimeHub.update { it.copy(headsetConnected = connected) }
            if (!connected) {
                viewModelScope.launch {
                    store.update { cur -> HeadsetAudioGuard.sanitizeSettings(cur, headsetConnected = false) }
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
     * - 全部通过后向 [startPreflightPassedEvents] 发射一次性事件，由存活中的 Activity 接续权限申请与启动。
     */
    fun runStartPreflight() {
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
                    _startPreflightPassedEvents.trySend(Unit)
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
            val app = getApplication<Application>()
            val apps = AppWhitelistProvider.loadSelectableApps(app)
            _installedApps.value = apps
            // 自动清理已卸载或不再可用的幽灵白名单包名（仅按差集移除，防止并发覆盖用户刚新勾选的应用）
            val curTargets = store.current().targetPackages
            if (curTargets.isNotEmpty()) {
                val validTargets = withContext(Dispatchers.IO) {
                    AppWhitelistProvider.filterInstalledTargetPackages(app, curTargets)
                }
                val removed = curTargets - validTargets
                if (removed.isNotEmpty()) {
                    updateSettings { it.copy(targetPackages = it.targetPackages - removed) }
                }
            }
            _appsLoading.value = false
        }
    }

    fun updateSettings(transform: (PhantomSettings) -> PhantomSettings) {
        viewModelScope.launch {
            val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
            _headsetConnected.value = hasHeadset
            val curRunState = PhantomRuntimeHub.snapshot.value.runState
            if (curRunState == EngineRunState.STOPPED || curRunState == EngineRunState.ERROR) {
                PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
            }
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
                // 待命/错误/通话退让态，或从录音发送切离到其他场景时按耳机状态清洗；
                // 运行期修改无关设置（音色/语种/断句）交由 VoiceChangerService 800ms 蓝牙切轨防抖统一兜底。
                val engineIdle = curRunState == EngineRunState.STOPPED ||
                    curRunState == EngineRunState.ERROR ||
                    curRunState == EngineRunState.YIELDED_FOR_CELLULAR_CALL
                val leavingRecordSend = cur.sceneMode == SceneMode.RECORD_SEND &&
                    normalized.sceneMode != SceneMode.RECORD_SEND
                if (engineIdle || (leavingRecordSend && !hasHeadset)) {
                    HeadsetAudioGuard.sanitizeSettings(normalized, hasHeadset)
                } else {
                    normalized
                }
            }
        }
    }

    fun resetCorruptedSettings(onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val ok = runCatching {
                store.resetCorruptedSettings()
                true
            }.getOrDefault(false)
            onResult(ok)
        }
    }

    /** 新增或编辑自定义音色（支持专属 Resource ID），保存前拦截内置或重复 ID 冲突，保存后自动选中方便立即试听。 */
    fun saveCustomVoice(
        originalId: String?,
        name: String,
        speakerId: String,
        resourceId: String,
    ): String? {
        val cleanId = speakerId.trim()
        if (cleanId.isEmpty()) return "请填写 Speaker ID"
        if (DoubaoVoicePresets.all.any { it.id.equals(cleanId, ignoreCase = true) }) {
            return "与内置音色 ID 冲突，请勿使用内置声线 ID"
        }
        val matchKey = originalId?.trim()?.takeIf { it.isNotEmpty() }
        val existingVoices = settings.value.customVoices
        val duplicateOther = existingVoices.any { item ->
            val itemId = item.id.trim()
            itemId.equals(cleanId, ignoreCase = true) &&
                (matchKey == null || !itemId.equals(matchKey, ignoreCase = true))
        }
        if (duplicateOther) {
            return "已存在相同 ID 的自定义音色，请先修改或删除旧项"
        }
        val cleanName = name.trim().ifEmpty { cleanId }
        val cleanRes = resourceId.trim()
        updateSettings { cur ->
            val updated = cur.customVoices.toMutableList()
            val existingIdx = if (matchKey != null) {
                updated.indexOfFirst { it.id.trim().equals(matchKey, ignoreCase = true) }
            } else {
                -1
            }
            val entry = CustomVoicePreset(id = cleanId, name = cleanName, resourceId = cleanRes)
            if (existingIdx >= 0) {
                if (updated.anyIndexed { idx, item -> idx != existingIdx && item.id.trim().equals(cleanId, ignoreCase = true) }) {
                    return@updateSettings cur
                }
                updated[existingIdx] = entry
                cur.copy(customVoices = updated, speakerId = cleanId)
            } else {
                if (updated.any { it.id.trim().equals(cleanId, ignoreCase = true) }) {
                    return@updateSettings cur
                }
                updated.add(0, entry)
                cur.copy(customVoices = updated, speakerId = cleanId)
            }
        }
        return null
    }

    private inline fun <T> List<T>.anyIndexed(predicate: (index: Int, T) -> Boolean): Boolean {
        for (i in indices) {
            if (predicate(i, this[i])) return true
        }
        return false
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
        // VoiceChangerService 持续订阅 settingsFlow 并热同步模式，无需额外 startService 二次写盘或触发并发竞态
        updateSettings { cur -> SettingsTransitions.enforceRecordSendVoiceMode(cur.copy(voiceMode = mode)) }
    }

    fun selectSceneMode(sceneMode: SceneMode) {
        // VoiceChangerService 持续订阅 settingsFlow 并热同步场景，避免叠加 switchSceneMode 击穿 800ms 蓝牙切轨防抖
        updateSettings { cur -> SettingsTransitions.applySceneMode(cur, sceneMode) }
    }

    fun setTranslationSourceLang(code: String) {
        updateSettings { cur ->
            val (nextSource, nextTarget) = TranslationLanguages.applySourceChange(
                newSourceCode = code,
                currentTargetCode = cur.translationTargetLang,
                engineType = cur.translationEngine,
            )
            cur.copy(translationSourceLang = nextSource, translationTargetLang = nextTarget)
        }
    }

    fun setTranslationTargetLang(code: String) {
        updateSettings { cur ->
            val (nextSource, nextTarget) = TranslationLanguages.applyTargetChange(
                currentSourceCode = cur.translationSourceLang,
                newTargetCode = code,
                engineType = cur.translationEngine,
            )
            cur.copy(translationSourceLang = nextSource, translationTargetLang = nextTarget)
        }
    }

    fun setRecordTranslateEnabled(enabled: Boolean) {
        updateSettings { cur ->
            cur.copy(recordTranslateEnabled = enabled)
        }
    }

    fun setRecordTargetLang(code: String) {
        val norm = TranslationLanguages.normalizeTarget(code)
        updateSettings { cur ->
            cur.copy(
                recordTranslateEnabled = true,
                recordTargetLang = norm,
            )
        }
    }

    fun swapTranslationLanguages() {
        updateSettings { cur ->
            val (nextSrc, nextTgt) = TranslationLanguages.applySwap(
                currentSourceCode = cur.translationSourceLang,
                currentTargetCode = cur.translationTargetLang,
                engineType = cur.translationEngine,
            )
            cur.copy(translationSourceLang = nextSrc, translationTargetLang = nextTgt)
        }
    }

    fun setRemoteSourceLang(code: String) {
        updateSettings { cur ->
            val (nextSource, nextTarget) = TranslationLanguages.applySourceChange(
                newSourceCode = code,
                currentTargetCode = cur.remoteTargetLang,
                engineType = cur.translationEngine,
            )
            cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        }
    }

    fun setRemoteTargetLang(code: String) {
        updateSettings { cur ->
            val (nextSource, nextTarget) = TranslationLanguages.applyTargetChange(
                currentSourceCode = cur.remoteSourceLang,
                newTargetCode = code,
                engineType = cur.translationEngine,
            )
            cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        }
    }

    fun toggleRemoteListen() {
        updateSettings { cur -> SettingsTransitions.toggleRemoteListen(cur) }
    }

    /**
     * 切换「翻译对方声音」（彻底静音已选拾音轨原声，直接流式播报译文语音）：
     * - 必须佩戴耳机防回声（外放自动拦截）；
     * - 开启时自动联动开启「听对方」，无需用户手动切两次开关。
     */
    fun toggleRemoteVoiceDubbing(): String? {
        val cur = settings.value
        val wantOn = !cur.remoteVoiceDubbingEnabled
        val hasHeadset = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)
        _headsetConnected.value = hasHeadset
        val curRunState = runtime.value.runState
        if (curRunState == EngineRunState.STOPPED || curRunState == EngineRunState.ERROR) {
            PhantomRuntimeHub.update { it.copy(headsetConnected = hasHeadset) }
        }
        if (wantOn && !HeadsetAudioGuard.canEnableRemoteVoiceDubbing(hasHeadset)) {
            return HeadsetAudioGuard.TIP_REMOTE_DUBBING_NEEDS_HEADSET
        }
        updateSettings { latest -> SettingsTransitions.toggleRemoteVoiceDubbing(latest, wantOn) }
        return when {
            wantOn && curRunState == EngineRunState.RUNNING -> HeadsetAudioGuard.TIP_REMOTE_DUBBING_ENABLED
            wantOn -> "已开启翻译对方声音 · 启动引擎后将自动静音所选轨原声并播报译文"
            cur.remoteSubtitleOverlayEnabled -> HeadsetAudioGuard.TIP_REMOTE_DUBBING_DISABLED
            else -> "已关闭翻译对方声音并停止「听对方」，恢复原声且避免后台耗额度"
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
        if (wantOn && !HeadsetAudioGuard.canEnableMonitor(cur.sceneMode, hasHeadset)) {
            return HeadsetAudioGuard.TIP_MONITOR_NEEDS_HEADSET
        }
        updateSettings { it.copy(localMonitorEnabled = wantOn) }
        return if (wantOn) HeadsetAudioGuard.TIP_MONITOR_OPENED else null
    }

    /**
     * 切换屏幕上是否显示听对方悬浮双语字幕条（与悬浮球「字幕」按钮统一策略）：
     * - 开启「翻译对方声音」时：仅独立开关悬浮字幕条，继续耳机播报译文；
     * - 纯字幕模式下：关闭悬浮字幕时自动连同关闭「听对方」，避免后台继续识别翻译白耗额度。
     */
    fun toggleRemoteSubtitleOverlay(): String? {
        val cur = settings.value
        val preview = SettingsTransitions.toggleRemoteSubtitleOverlay(cur)
        updateSettings { latest -> SettingsTransitions.toggleRemoteSubtitleOverlay(latest) }
        return when {
            !preview.remoteListenEnabled && cur.remoteListenEnabled -> "已关闭「听对方」，停止下行识别避免消耗额度"
            preview.remoteListenEnabled && !preview.remoteSubtitleOverlayEnabled -> "悬浮字幕已关闭，继续语音播报对方译文"
            else -> null
        }
    }

    /** 切换悬浮字幕拖动解锁（仅引擎运行、听对方与悬浮字幕均开启且已授悬浮窗权限时允许解锁拖动，防止待命态或无权限时“解锁空气”）。 */
    fun toggleSubtitleTouchLock(): String? {
        val cur = settings.value
        val wantUnlock = cur.subtitleOverlayTouchLocked
        if (wantUnlock) {
            if (!hasOverlayPermission()) {
                return "未授予悬浮窗权限，请先在「设置」中开启悬浮窗后再移动字幕"
            }
            if (runtime.value.runState != EngineRunState.RUNNING ||
                cur.sceneMode != SceneMode.TRANSLATE ||
                !cur.remoteListenEnabled ||
                !cur.remoteSubtitleOverlayEnabled
            ) {
                return "启动实时翻译并开启悬浮字幕后可调整字幕位置"
            }
        }
        updateSettings { it.copy(subtitleOverlayTouchLocked = !it.subtitleOverlayTouchLocked) }
        return null
    }

    /** 测试火山引擎豆包同声传译 2.0 WebSocket 建连与鉴权握手（零音频计费，支持自动复用 03 密钥与即时输入覆盖）。 */
    fun testLiveInterpret2Connection(apiKeyOverride: String? = null, asrApiKeyOverride: String? = null) {
        liveInterpret2TestJob?.cancel()
        val cur = settings.value
        val effectiveSettings = cur.copy(
            doubaoAsr = if (asrApiKeyOverride != null) cur.doubaoAsr.copy(apiKey = asrApiKeyOverride.trim()) else cur.doubaoAsr,
            liveInterpret2 = if (apiKeyOverride != null) cur.liveInterpret2.copy(apiKey = apiKeyOverride.trim()) else cur.liveInterpret2,
        )
        val cfg = effectiveSettings.effectiveLiveInterpret2Config()
        if (!cfg.isConfigured()) {
            _liveInterpret2TestStatus.value = "请先在「03 · 豆包语音服务」或此处填写火山引擎 API Key"
            return
        }
        val engine = VolcLiveInterpret2Engine { cfg }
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

    /** 测试火山方舟翻译模型连通性与延迟（支持传入未落盘的即时编辑值防旧快照竞态）。 */
    fun testTranslationConnection(apiKeyOverride: String? = null, modelOverride: String? = null) {
        translationTestJob?.cancel()
        val cur = settings.value
        val arkCfg = cur.arkTranslation.copy(
            apiKey = apiKeyOverride?.trim() ?: cur.arkTranslation.apiKey,
            model = modelOverride?.trim() ?: cur.arkTranslation.model,
        )
        if (!arkCfg.isConfigured()) {
            _translationTestStatus.value = "请先填写火山方舟 API Key 与模型 ID"
            return
        }
        val engine = VolcArkTranslationEngine { arkCfg }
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

    fun previewStagedClip() {
        val snap = runtime.value
        if (snap.runState != EngineRunState.RUNNING) return
        if (!com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(snap.metrics.stagedState, snap.metrics.stagedHasClip)) return
        VoiceChangerService.previewStagedClip(getApplication())
    }

    fun rearmStagedClip() {
        val snap = runtime.value
        if (snap.runState != EngineRunState.RUNNING) return
        if (snap.sceneMode != SceneMode.RECORD_SEND || snap.mode != VoiceMode.AI_CHANGE) return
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

    /** 开关本机回环 MCP 服务（首次开启自动生成随机 Bearer Token；串行取消旧切换任务防快关快开乱序）。 */
    fun setMcpServerEnabled(enabled: Boolean) {
        mcpToggleJob?.cancel()
        mcpToggleJob = viewModelScope.launch {
            val saved = store.update { cur ->
                val token = if (enabled && cur.mcpBearerToken.isBlank()) {
                    McpRuntimeHub.generateBearerToken()
                } else {
                    cur.mcpBearerToken
                }
                cur.copy(mcpServerEnabled = enabled, mcpBearerToken = token)
            }
            if (!saved && enabled) return@launch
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

    /** 试听当前豆包 3.0 音色：先完整缓冲整句 PCM 再经平滑媒体轨播放，支持传入即时编辑的 API Key。 */
    fun testTtsPreview(apiKeyOverride: String? = null) {
        stopTtsPreview()
        val cur = settings.value
        val effective = if (apiKeyOverride != null) {
            cur.copy(doubaoAsr = cur.doubaoAsr.copy(apiKey = apiKeyOverride.trim()))
        } else {
            cur
        }
        val ttsCfg = effective.effectiveTtsConfig()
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

    fun stopTtsPreview(clearStatus: Boolean = false) {
        activePreviewPlayer?.stopImmediately()
        activePreviewPlayer = null
        previewJob?.cancel()
        previewJob = null
        _previewBusy.value = false
        if (clearStatus) {
            _previewStatus.value = ""
        }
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
