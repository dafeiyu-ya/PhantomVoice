package com.phantomvoice.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phantomvoice.app.MainActivity
import com.phantomvoice.app.R
import com.phantomvoice.app.bridge.AudioBridgeHost
import com.phantomvoice.app.bridge.BridgeTelemetry
import com.phantomvoice.app.data.AppWhitelistProvider
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.SettingsStore
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.HostMicCapture
import com.phantomvoice.app.engine.RemoteTranslationPipeline
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.engine.VoiceChangerPipeline
import com.phantomvoice.app.overlay.FloatingOverlayController
import com.phantomvoice.app.overlay.OverlayTextInputActivity
import com.phantomvoice.app.overlay.SubtitleOverlayController
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 幻声核心前台服务：
 * - 管理按需 uid=1000 AudioPolicy 音频桥、豆包流式变声管线与悬浮控制球；
 * - 双重蜂窝通话避让（TelephonyCallback + AudioManager.mode + 子进程 250ms 守护），
 *   确保任何普通来电/去电及大肥鱼 AI 外呼/来电代接期间 100% 零干扰。
 */
class VoiceChangerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsStore: SettingsStore
    private lateinit var audioManager: AudioManager
    private lateinit var mainHandler: Handler

    private val settingsState = MutableStateFlow(PhantomSettings())
    private val modeState = MutableStateFlow(VoiceMode.AI_CHANGE)
    private val headsetConnectedState = MutableStateFlow(false)

    private var bridgeHost: AudioBridgeHost? = null
    private var micCapture: HostMicCapture? = null
    private var pipeline: VoiceChangerPipeline? = null
    private var remotePipeline: RemoteTranslationPipeline? = null
    private var overlayController: FloatingOverlayController? = null
    private var subtitleOverlayController: SubtitleOverlayController? = null
    private var bridgeLaunchJob: Job? = null
    private var telemetryJob: Job? = null
    private var micTelemetryJob: Job? = null
    private var metricsJob: Job? = null
    private var remoteMetricsJob: Job? = null
    private var remoteCaptureSyncJob: Job? = null
    private var headsetDisconnectGuardJob: Job? = null
    private var callMonitorJob: Job? = null
    private var telephonyCallback: TelephonyCallback? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var lastHeadsetConnected = false

    @Volatile
    private var yieldedForCall = false

    @Volatile
    private var activeTargetSignature: Set<String> = emptySet()

    @Volatile
    private var activeBackendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU

    @Volatile
    private var lastNotificationKey: String = ""

    @Volatile
    private var lastTargetRecording: Boolean = false

    @Volatile
    private var foregroundActive: Boolean = false

    private var stopGeneration: Int = 0

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        mainHandler = Handler(Looper.getMainLooper())
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhantomVoice::ActiveSession")?.apply {
            setReferenceCounted(false)
        }
        ensureNotificationChannel()

        overlayController = FloatingOverlayController(
            context = this,
            onSelectMode = { mode -> setMode(mode) },
            onToggleSceneMode = {
                val next = when (settingsState.value.sceneMode) {
                    SceneMode.REALTIME_CHAT -> SceneMode.TRANSLATE
                    SceneMode.TRANSLATE -> SceneMode.RECORD_SEND
                    SceneMode.RECORD_SEND -> SceneMode.REALTIME_CHAT
                }
                setSceneMode(next)
            },
            onSwapTranslationLanguages = { swapTranslationLanguages() },
            onSelectTranslationTargetLang = { code -> selectTranslationTargetLang(code) },
            onSelectRemoteSourceLang = { code -> selectRemoteSourceLang(code) },
            onSelectRemoteTargetLang = { code -> selectRemoteTargetLang(code) },
            onTogglePreserveTimbre = { toggleLiveInterpret2PreserveTimbre() },
            onToggleRemoteListen = { toggleRemoteListen() },
            onToggleSubtitleLock = { toggleSubtitleTouchLocked() },
            onSelectVoice = { speakerId -> selectVoice(speakerId) },
            onRecordPrimary = { handleOverlayRecordPrimary() },
            onRecordSecondary = { handleOverlayRecordSecondary() },
            onOpenTextInput = { openOverlayTextInput() },
            onOpenApp = { openMainAppFromOverlay() },
            onStopService = { stopSelfSafely() },
        )
        subtitleOverlayController = SubtitleOverlayController(
            context = this,
            onRequestLock = { setSubtitleTouchLocked(true) },
        )

        registerCallProtection()
        registerHeadsetProtection()

        scope.launch {
            settingsStore.settingsFlow.collectLatest { settings ->
                val prev = settingsState.value
                settingsState.value = settings
                modeState.value = settings.voiceMode
                PhantomRuntimeHub.update {
                    it.copy(
                        sceneMode = settings.sceneMode,
                        speakerId = settings.speakerId,
                        customVoices = settings.customVoices,
                        translationEngine = settings.translationEngine,
                        liveInterpret2PreserveTimbre = !settings.liveInterpret2.denoise,
                        translationSourceLang = settings.translationSourceLang,
                        translationTargetLang = settings.translationTargetLang,
                        remoteSourceLang = settings.remoteSourceLang,
                        remoteTargetLang = settings.remoteTargetLang,
                        remoteListenEnabled = settings.remoteListenEnabled,
                        remoteSpeakTranslation = settings.remoteSpeakTranslation,
                        subtitleOverlayTouchLocked = settings.subtitleOverlayTouchLocked,
                        overlayEdgeGravityEnabled = settings.overlayEdgeGravityEnabled,
                        mode = settings.voiceMode,
                    )
                }
                val wantRemoteCapture = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
                dispatchRemoteCaptureEnabled(wantRemoteCapture)
                val latestSnap = PhantomRuntimeHub.snapshot.value
                overlayController?.render(latestSnap)
                subtitleOverlayController?.update(latestSnap)
                updateNotification()

                if (bridgeHost != null && prev.floatingOverlayEnabled != settings.floatingOverlayEnabled) {
                    syncFloatingOverlayVisibility()
                }
                // 若运行中用户连续勾选多个白名单应用或切换 Root/Shizuku 后端，350ms 防抖合并后平滑重启一次音频桥
                if (bridgeHost != null && !yieldedForCall &&
                    (settings.targetPackages != activeTargetSignature || settings.bridgeBackendMode != activeBackendMode)
                ) {
                    delay(350)
                    if (bridgeHost != null && !yieldedForCall &&
                        (settings.targetPackages != activeTargetSignature || settings.bridgeBackendMode != activeBackendMode)
                    ) {
                        launchBridgeAndPipeline(settings)
                    }
                }
            }
        }

        // App 在前台时自动收隐悬浮球（避免与主页大圆徽章同屏重复），切出到微信/游戏等后台应用时自动丝滑浮现
        scope.launch {
            PhantomRuntimeHub.appInForeground.collectLatest {
                if (bridgeHost != null) {
                    syncFloatingOverlayVisibility()
                }
            }
        }
    }

    @Volatile
    private var desiredRemoteCapture: Boolean = false

    private fun dispatchRemoteCaptureEnabled(enabled: Boolean) {
        desiredRemoteCapture = enabled
        val host = bridgeHost ?: return
        // 严格单任务最新值保序派发：快速切换场景/开关时绝不出现旧协程晚到反关内录的竞态
        if (remoteCaptureSyncJob?.isActive == true) return
        remoteCaptureSyncJob = scope.launch(Dispatchers.IO) {
            while (true) {
                val target = desiredRemoteCapture
                val curHost = bridgeHost ?: break
                if (curHost !== host) break
                curHost.setRemoteCaptureEnabled(target)
                if (desiredRemoteCapture == target) break
            }
        }
    }

    private fun syncFloatingOverlayVisibility() {
        val shouldShow = bridgeHost != null &&
            settingsState.value.floatingOverlayEnabled &&
            !PhantomRuntimeHub.appInForeground.value
        if (shouldShow) {
            overlayController?.show()
        } else {
            overlayController?.hide(animated = true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        if (action != null && action != ACTION_START && !foregroundActive) {
            cancelNotification()
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_SET_MODE -> {
                val name = intent.getStringExtra(EXTRA_MODE)
                val mode = runCatching { VoiceMode.valueOf(name.orEmpty()) }.getOrNull()
                if (mode != null) setMode(mode)
                return START_STICKY
            }
            ACTION_SET_SCENE_MODE -> {
                val name = intent.getStringExtra(EXTRA_SCENE_MODE)
                val scene = runCatching { SceneMode.valueOf(name.orEmpty()) }.getOrNull()
                if (scene != null) setSceneMode(scene)
                return START_STICKY
            }
            ACTION_RECORD_START -> {
                if (settingsState.value.voiceMode != VoiceMode.AI_CHANGE) {
                    setMode(VoiceMode.AI_CHANGE)
                }
                pipeline?.startRecordClip()
                return START_STICKY
            }
            ACTION_RECORD_FINISH -> {
                pipeline?.finishRecordClip()
                return START_STICKY
            }
            ACTION_RECORD_CANCEL -> {
                pipeline?.cancelRecordOrInject()
                return START_STICKY
            }
            ACTION_SYNTHESIZE_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) {
                    if (settingsState.value.voiceMode != VoiceMode.AI_CHANGE) {
                        setMode(VoiceMode.AI_CHANGE)
                    }
                    pipeline?.synthesizeTextClip(text)
                }
                return START_STICKY
            }
            ACTION_PREVIEW_STAGED -> {
                pipeline?.previewStagedClip()
                return START_STICKY
            }
            ACTION_INJECT_STAGED -> {
                pipeline?.startInjectStagedClip(triggeredByTargetApp = false)
                return START_STICKY
            }
            ACTION_REARM_STAGED -> {
                pipeline?.rearmStagedClip()
                return START_STICKY
            }
            ACTION_CLEAR_STAGED -> {
                pipeline?.clearStagedClip()
                return START_STICKY
            }
            else -> {
                stopGeneration++
                try {
                    startForegroundCompat("正在初始化零 Hook 音频通道…")
                    foregroundActive = true
                } catch (se: SecurityException) {
                    foregroundActive = false
                    cancelNotification()
                    android.util.Log.w("PhantomVoice.Svc", "FGS microphone start rejected by OS: ${se.message}")
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "后台启动麦克风服务受系统限制，请授予悬浮窗权限或打开幻声AI 启动",
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                scope.launch {
                    val raw = settingsStore.current()
                    val settings = if (DoubaoVoicePresets.isSupportedSpeaker(raw.speakerId, raw.customVoices)) {
                        raw
                    } else {
                        raw.copy(speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID).also {
                            settingsStore.update { cur -> cur.copy(speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID) }
                        }
                    }
                    settingsState.value = settings
                    modeState.value = settings.voiceMode
                    launchBridgeAndPipeline(settings)
                }
                return START_STICKY
            }
        }
    }

    private fun setMode(mode: VoiceMode) {
        modeState.value = mode
        scope.launch {
            settingsStore.update { it.copy(voiceMode = mode) }
        }
        PhantomRuntimeHub.update { it.copy(mode = mode) }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun setSceneMode(sceneMode: SceneMode) {
        val hasHeadset = isHeadsetOutputConnected()
        val dropMonitor = !hasHeadset &&
            sceneMode != SceneMode.RECORD_SEND &&
            settingsState.value.localMonitorEnabled
        if (dropMonitor) {
            pipeline?.flushMonitor()
        }
        scope.launch {
            settingsStore.update { cur ->
                HeadsetAudioGuard.sanitizeSettings(cur.copy(sceneMode = sceneMode), hasHeadset)
            }
        }
        PhantomRuntimeHub.update { it.copy(sceneMode = sceneMode) }
        dispatchRemoteCaptureEnabled(sceneMode == SceneMode.TRANSLATE && settingsState.value.remoteListenEnabled)
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
        updateNotification()
    }

    private fun toggleRemoteListen() {
        val next = !settingsState.value.remoteListenEnabled
        val nextLocked = if (!next) true else settingsState.value.subtitleOverlayTouchLocked
        scope.launch {
            settingsStore.update {
                it.copy(
                    remoteListenEnabled = next,
                    subtitleOverlayTouchLocked = nextLocked,
                )
            }
        }
        PhantomRuntimeHub.update {
            it.copy(
                remoteListenEnabled = next,
                subtitleOverlayTouchLocked = nextLocked,
            )
        }
        dispatchRemoteCaptureEnabled(settingsState.value.sceneMode == SceneMode.TRANSLATE && next)
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun toggleSubtitleTouchLocked() {
        val cur = settingsState.value
        if (!cur.remoteListenEnabled) {
            // 未开启字幕时长按「字幕」：自动开启并直接进入拖动解锁态，绝不静默篡改隐藏态锁状态
            scope.launch {
                settingsStore.update {
                    it.copy(
                        remoteListenEnabled = true,
                        subtitleOverlayTouchLocked = false,
                    )
                }
            }
            PhantomRuntimeHub.update {
                it.copy(
                    remoteListenEnabled = true,
                    subtitleOverlayTouchLocked = false,
                )
            }
            dispatchRemoteCaptureEnabled(cur.sceneMode == SceneMode.TRANSLATE)
            val snap = PhantomRuntimeHub.snapshot.value
            overlayController?.render(snap)
            subtitleOverlayController?.update(snap)
            return
        }
        setSubtitleTouchLocked(!cur.subtitleOverlayTouchLocked)
    }

    private fun setSubtitleTouchLocked(locked: Boolean) {
        scope.launch {
            settingsStore.update { it.copy(subtitleOverlayTouchLocked = locked) }
        }
        PhantomRuntimeHub.update { it.copy(subtitleOverlayTouchLocked = locked) }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun swapTranslationLanguages() {
        val cur = settingsState.value
        val (swappedSrc, swappedTgt) = TranslationLanguages.swapPair(
            cur.translationSourceLang,
            cur.translationTargetLang,
        )
        val (nextSrc, nextTgt) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            TranslationLanguages.enforceAst2Pair(swappedSrc, swappedTgt, preferKeepSource = false)
        } else {
            swappedSrc to swappedTgt
        }
        scope.launch {
            settingsStore.update {
                it.copy(
                    translationSourceLang = nextSrc,
                    translationTargetLang = nextTgt,
                )
            }
        }
        PhantomRuntimeHub.update {
            it.copy(
                translationSourceLang = nextSrc,
                translationTargetLang = nextTgt,
            )
        }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
        updateNotification()
    }

    private fun selectTranslationTargetLang(code: String) {
        val normTarget = TranslationLanguages.normalizeTarget(code)
        val cur = settingsState.value
        val (nextSrc, nextTgt) = if (cur.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
            TranslationLanguages.enforceAst2Pair(cur.translationSourceLang, normTarget, preferKeepSource = false)
        } else {
            val s = if (cur.translationSourceLang == normTarget) {
                if (normTarget == "zh") "en" else "zh"
            } else {
                cur.translationSourceLang
            }
            s to normTarget
        }
        scope.launch {
            settingsStore.update {
                it.copy(
                    translationSourceLang = nextSrc,
                    translationTargetLang = nextTgt,
                )
            }
        }
        PhantomRuntimeHub.update {
            it.copy(
                translationSourceLang = nextSrc,
                translationTargetLang = nextTgt,
            )
        }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
        updateNotification()
    }

    private fun selectRemoteSourceLang(code: String) {
        val norm = TranslationLanguages.normalizeSource(code)
        val cur = settingsState.value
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
        scope.launch {
            settingsStore.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        }
        PhantomRuntimeHub.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun selectRemoteTargetLang(code: String) {
        val norm = TranslationLanguages.normalizeTarget(code)
        val cur = settingsState.value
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
        scope.launch {
            settingsStore.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        }
        PhantomRuntimeHub.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun toggleLiveInterpret2PreserveTimbre() {
        val nextDenoise = !settingsState.value.liveInterpret2.denoise
        scope.launch {
            settingsStore.update { cur ->
                cur.copy(liveInterpret2 = cur.liveInterpret2.copy(denoise = nextDenoise))
            }
        }
        PhantomRuntimeHub.update { it.copy(liveInterpret2PreserveTimbre = !nextDenoise) }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
    }

    private fun handleOverlayRecordPrimary() {
        val snap = PhantomRuntimeHub.snapshot.value
        if (snap.mode != VoiceMode.AI_CHANGE) {
            setMode(VoiceMode.AI_CHANGE)
            return
        }
        val pipe = pipeline ?: return
        when (snap.metrics.stagedState) {
            StagedClipState.IDLE, StagedClipState.DONE -> pipe.startRecordClip()
            StagedClipState.RECORDING -> pipe.finishRecordClip()
            StagedClipState.SYNTHESIZING -> pipe.cancelRecordOrInject()
            StagedClipState.READY -> pipe.previewStagedClip()
            StagedClipState.INJECTING -> pipe.stopInjectStagedClip(rearmForRetry = true)
        }
    }

    private fun handleOverlayRecordSecondary() {
        val pipe = pipeline ?: return
        when (PhantomRuntimeHub.snapshot.value.metrics.stagedState) {
            StagedClipState.RECORDING -> pipe.cancelRecordOrInject()
            StagedClipState.READY -> pipe.startRecordClip()
            StagedClipState.DONE -> pipe.rearmStagedClip()
            else -> pipe.clearStagedClip()
        }
    }

    private fun openOverlayTextInput() {
        runCatching {
            val snap = PhantomRuntimeHub.snapshot.value
            val voiceName = DoubaoVoicePresets.displayName(snap.speakerId, snap.customVoices)
            val initialText = if (snap.metrics.stagedState == StagedClipState.READY) {
                snap.metrics.stagedText.trim()
            } else {
                ""
            }
            val intent = Intent(this, OverlayTextInputActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(OverlayTextInputActivity.EXTRA_VOICE_NAME, voiceName)
                putExtra(OverlayTextInputActivity.EXTRA_INITIAL_TEXT, initialText)
            }
            startActivity(intent)
        }
    }

    private fun openMainAppFromOverlay() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    private fun triggerInjectDoneHaptic() {
        if (!settingsState.value.vibrateOnInjectDone) return
        runCatching {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(65L, VibrationEffect.DEFAULT_AMPLITUDE),
            )
        }
    }

    private fun selectVoice(speakerId: String) {
        scope.launch {
            settingsStore.update { it.copy(speakerId = speakerId) }
        }
    }

    private fun launchBridgeAndPipeline(settings: PhantomSettings) {
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = scope.launch {
            teardownBridgeAndPipeline(keepYieldState = false)

            if (isCellularCallActive()) {
                enterCallYieldState()
                return@launch
            }

            val uids = withContext(Dispatchers.IO) {
                FloatingOverlayController.preloadLogo(applicationContext)
                AppWhitelistProvider.resolveTargetUids(applicationContext, settings.targetPackages)
            }
            if (uids.isEmpty()) {
                PhantomRuntimeHub.update {
                    it.copy(
                        runState = EngineRunState.ERROR,
                        statusMessage = "请先在「目标应用」勾选至少一个第三方应用",
                    )
                }
                stopSelfSafely(keepErrorState = true)
                return@launch
            }

            if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                PhantomRuntimeHub.update {
                    it.copy(
                        runState = EngineRunState.ERROR,
                        statusMessage = "请先授予幻声「麦克风录音」权限后再启动",
                    )
                }
                stopSelfSafely(keepErrorState = true)
                return@launch
            }

            val usingStandaloneAst2 = settings.sceneMode == SceneMode.TRANSLATE &&
                settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
            if (settings.voiceMode == VoiceMode.AI_CHANGE) {
                if (usingStandaloneAst2) {
                    if (!settings.effectiveLiveInterpret2Config().isConfigured()) {
                        PhantomRuntimeHub.update {
                            it.copy(
                                runState = EngineRunState.ERROR,
                                statusMessage = "请先在「设置 → 豆包语音服务」或「同声传译 2.0」填写火山引擎 API Key",
                            )
                        }
                        stopSelfSafely(keepErrorState = true)
                        return@launch
                    }
                } else if (!settings.effectiveAsrConfig().isConfigured() || !settings.effectiveTtsConfig().isConfigured()) {
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "请先在「设置 → 豆包语音服务」填写火山引擎 API Key",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                    return@launch
                } else if (settings.sceneMode == SceneMode.TRANSLATE &&
                    settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION &&
                    !settings.arkTranslation.isConfigured()
                ) {
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "请先在「设置 → 翻译引擎」填写火山方舟 API Key",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                    return@launch
                }
            }

            activeTargetSignature = settings.targetPackages
            activeBackendMode = settings.bridgeBackendMode
            val backendLabel = if (settings.bridgeBackendMode == BridgeBackendMode.SHIZUKU) "Shizuku 免 Root" else "Root"
            PhantomRuntimeHub.update {
                it.copy(
                    runState = EngineRunState.STARTING,
                    sceneMode = settings.sceneMode,
                    activeTargetCount = uids.size,
                    speakerId = settings.speakerId,
                    customVoices = settings.customVoices,
                    translationEngine = settings.translationEngine,
                    liveInterpret2PreserveTimbre = !settings.liveInterpret2.denoise,
                    translationSourceLang = settings.translationSourceLang,
                    translationTargetLang = settings.translationTargetLang,
                    remoteSourceLang = settings.remoteSourceLang,
                    remoteTargetLang = settings.remoteTargetLang,
                    remoteListenEnabled = settings.remoteListenEnabled,
                    remoteSpeakTranslation = settings.remoteSpeakTranslation,
                    subtitleOverlayTouchLocked = settings.subtitleOverlayTouchLocked,
                    overlayEdgeGravityEnabled = settings.overlayEdgeGravityEnabled,
                    bridgeBackendMode = settings.bridgeBackendMode,
                    mode = settings.voiceMode,
                    statusMessage = "正在拉起 $backendLabel 音频桥（白名单 ${uids.size} 个应用）…",
                )
            }
            updateNotification()

            val started = withContext(Dispatchers.IO) {
                awaitPendingTeardown()
                runCatching {
                    AudioBridgeHost.start(
                        context = applicationContext,
                        targetUids = uids,
                        backendMode = settings.bridgeBackendMode,
                        onCellularCallYield = {
                            mainHandler.post { enterCallYieldState() }
                        },
                        onUnexpectedExit = { reason ->
                            mainHandler.post {
                                if (!yieldedForCall && bridgeHost != null) {
                                    teardownBridgeAndPipeline(keepYieldState = false)
                                    PhantomRuntimeHub.update {
                                        it.copy(
                                            runState = EngineRunState.ERROR,
                                            statusMessage = "音频桥已断开（$reason）",
                                        )
                                    }
                                    stopSelfSafely(keepErrorState = true)
                                }
                            }
                        },
                    )
                }
            }

            val host = started.getOrElse { err ->
                val fallbackMsg = if (settings.bridgeBackendMode == BridgeBackendMode.SHIZUKU) {
                    "启动 Shizuku 音频桥失败，请确认 Shizuku 已启动并授权幻声AI"
                } else {
                    "启动音频桥失败，请确认已授予 KernelSU Root 权限"
                }
                PhantomRuntimeHub.update {
                    it.copy(
                        runState = EngineRunState.ERROR,
                        statusMessage = err.message ?: fallbackMsg,
                    )
                }
                stopSelfSafely(keepErrorState = true)
                return@launch
            }

            bridgeHost = host
            runCatching { wakeLock?.acquire(4 * 60 * 60 * 1000L) }

            // Root 模式：宿主采物理麦（100% 沿用 v2.0.0 稳态）；
            // Shizuku 模式：由 uid=2000 子进程采物理麦经匿名管道回传，免 Root 并发录音不被系统静音。
            val mic: HostMicCapture? = if (host.capturesMicInChild) {
                null
            } else {
                val localMic = HostMicCapture()
                val micStarted = withContext(Dispatchers.IO) {
                    runCatching { localMic.start() }
                }
                if (micStarted.isFailure) {
                    runCatching { localMic.close() }
                    teardownBridgeAndPipeline(keepYieldState = false)
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = micStarted.exceptionOrNull()?.message ?: "本机麦克风启动失败",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                    return@launch
                }
                micCapture = localMic
                localMic
            }

            val inVoipMode: () -> Boolean = {
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
            }
            val remotePipe = RemoteTranslationPipeline(
                scope = scope,
                settingsFlow = settingsState,
                headsetConnectedFlow = headsetConnectedState,
                isCommunicationMode = inVoipMode,
            )
            remotePipeline = remotePipe

            val pipe = VoiceChangerPipeline(
                scope = scope,
                settingsFlow = settingsState,
                modeFlow = modeState,
                headsetConnectedFlow = headsetConnectedState,
                isCommunicationMode = inVoipMode,
                isRemoteSpeaking = { remotePipe.isRecentlySpeaking() },
                onInject24k = { host.sendInjectPcm24k(it) },
                onInject16k = { host.sendInjectPcm16k(it) },
                onClearQueue = { host.clearInjectQueue() },
                onStagedInjectComplete = { mainHandler.post { triggerInjectDoneHaptic() } },
            )
            pipeline = pipe
            lastTargetRecording = false
            pipe.start(mic?.frames ?: host.micFrames)
            remotePipe.start(host.remotePlaybackFrames)
            dispatchRemoteCaptureEnabled(
                settingsState.value.sceneMode == SceneMode.TRANSLATE && settingsState.value.remoteListenEnabled,
            )

            // 启动就绪立即切入 RUNNING，避免等待首条遥测延迟，并错开 160ms 轻盈浮现悬浮球以免抢占主界面动画帧
            PhantomRuntimeHub.update { snap ->
                val sceneLabel = when (snap.sceneMode) {
                    SceneMode.RECORD_SEND -> "录音发送"
                    SceneMode.TRANSLATE -> "实时翻译"
                    SceneMode.REALTIME_CHAT -> "实时对话"
                }
                val modeTag = if (host.backendMode == BridgeBackendMode.SHIZUKU) "Shizuku" else "Root"
                snap.copy(
                    runState = if (yieldedForCall) EngineRunState.YIELDED_FOR_CELLULAR_CALL else EngineRunState.RUNNING,
                    bridgeBackendMode = host.backendMode,
                    aecActive = if (host.capturesMicInChild) false else snap.aecActive,
                    telemetry = BridgeTelemetry(
                        state = "running",
                        bridgeUid = host.bridgeUid,
                    ),
                    statusMessage = "$sceneLabel · $modeTag 零 Hook 路由运行中（白名单 ${snap.activeTargetCount} 个应用）",
                )
            }
            subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
            updateNotification()
            if (settingsState.value.floatingOverlayEnabled && !PhantomRuntimeHub.appInForeground.value) {
                scope.launch {
                    delay(160)
                    syncFloatingOverlayVisibility()
                }
            }

            telemetryJob = scope.launch {
                host.telemetry.collectLatest { t ->
                    val prevRec = lastTargetRecording
                    if (t.targetRecording != prevRec) {
                        lastTargetRecording = t.targetRecording
                        pipe.onTargetRecordingChanged(t.targetRecording)
                    }
                    PhantomRuntimeHub.update { snap ->
                        snap.copy(
                            runState = if (yieldedForCall) EngineRunState.YIELDED_FOR_CELLULAR_CALL else EngineRunState.RUNNING,
                            bridgeBackendMode = host.backendMode,
                            telemetry = snap.telemetry.copy(
                                state = t.state,
                                micDevice = if (host.capturesMicInChild) t.micDevice else snap.telemetry.micDevice,
                                silenced = if (host.capturesMicInChild) t.silenced else snap.telemetry.silenced,
                                micRms = if (host.capturesMicInChild) t.micRms else snap.telemetry.micRms,
                                trackDevice = t.trackDevice,
                                queueMs = t.queueMs,
                                targetRecording = t.targetRecording,
                                recordingTargetUid = t.recordingTargetUid,
                                targetRecDevice = t.targetRecDevice,
                                remoteCaptureReady = t.remoteCaptureReady,
                                bridgeUid = t.bridgeUid,
                                error = t.error,
                            ),
                            statusMessage = if (yieldedForCall) {
                                "蜂窝通话/大肥鱼优先：已暂停并释放通道"
                            } else {
                                val sceneLabel = when (snap.sceneMode) {
                                    SceneMode.RECORD_SEND -> "录音发送"
                                    SceneMode.TRANSLATE -> "实时翻译"
                                    SceneMode.REALTIME_CHAT -> "实时对话"
                                }
                                val modeTag = if (host.backendMode == BridgeBackendMode.SHIZUKU) "Shizuku" else "Root"
                                "$sceneLabel · $modeTag 零 Hook 路由运行中（白名单 ${snap.activeTargetCount} 个应用）"
                            },
                        )
                    }
                    overlayController?.render(PhantomRuntimeHub.snapshot.value)
                    updateNotification()
                }
            }

            if (mic != null) {
                micTelemetryJob = scope.launch {
                    mic.telemetry.collectLatest { m ->
                        PhantomRuntimeHub.update { snap ->
                            snap.copy(
                                aecActive = m.aecActive,
                                telemetry = snap.telemetry.copy(
                                    micDevice = m.micDevice,
                                    silenced = m.silenced,
                                    micRms = m.micRms,
                                ),
                            )
                        }
                    }
                }
            }

            metricsJob = scope.launch {
                pipe.metrics.collectLatest { m ->
                    PhantomRuntimeHub.update { it.copy(metrics = m) }
                    overlayController?.render(PhantomRuntimeHub.snapshot.value)
                }
            }

            remoteMetricsJob = scope.launch {
                remotePipe.metrics.collectLatest { rm ->
                    PhantomRuntimeHub.update {
                        it.copy(
                            remoteListeningActive = rm.listeningActive,
                            remoteSourceSubtitle = rm.sourceSubtitle,
                            remoteTranslatedSubtitle = rm.translatedSubtitle,
                            remoteLastError = rm.lastError,
                        )
                    }
                    subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
                }
            }
        }
    }

    private fun enterCallYieldState() {
        if (yieldedForCall && bridgeHost == null) return
        yieldedForCall = true
        teardownBridgeAndPipeline(keepYieldState = true)
        PhantomRuntimeHub.update {
            it.copy(
                runState = EngineRunState.YIELDED_FOR_CELLULAR_CALL,
                statusMessage = "检测到电话/大肥鱼通话，已自动暂停并彻底释放音频通道",
            )
        }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun resumeFromCallYieldIfIdle() {
        if (!yieldedForCall) return
        if (isCellularCallActive()) return
        yieldedForCall = false
        launchBridgeAndPipeline(settingsState.value)
    }

    private fun registerCallProtection() {
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (tm != null) {
            runCatching {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        if (state != TelephonyManager.CALL_STATE_IDLE) {
                            enterCallYieldState()
                        } else {
                            mainHandler.postDelayed({ resumeFromCallYieldIfIdle() }, 1200)
                        }
                    }
                }
                tm.registerTelephonyCallback(mainExecutor, cb)
                telephonyCallback = cb
            }
        }
        // 兜底轮询 AudioManager.mode（即使未授 READ_PHONE_STATE 也能检测蜂窝通话并退让）
        callMonitorJob = scope.launch {
            while (true) {
                delay(500)
                val active = isCellularCallActive()
                if (active && !yieldedForCall && bridgeHost != null) {
                    enterCallYieldState()
                } else if (!active && yieldedForCall) {
                    delay(1000)
                    resumeFromCallYieldIfIdle()
                }
            }
        }
    }

    private fun isCellularCallActive(): Boolean {
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    private fun registerHeadsetProtection() {
        lastHeadsetConnected = isHeadsetOutputConnected()
        headsetConnectedState.value = lastHeadsetConnected
        PhantomRuntimeHub.update { it.copy(headsetConnected = lastHeadsetConnected) }
        if (!lastHeadsetConnected) {
            scope.launch {
                settingsStore.update { cur -> HeadsetAudioGuard.sanitizeSettings(cur, headsetConnected = false) }
            }
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                syncHeadsetState()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                syncHeadsetState()
            }
        }
        audioDeviceCallback = cb
        runCatching { audioManager.registerAudioDeviceCallback(cb, mainHandler) }
    }

    private fun syncHeadsetState() {
        val connected = isHeadsetOutputConnected()
        val prev = lastHeadsetConnected
        lastHeadsetConnected = connected
        headsetConnectedState.value = connected
        PhantomRuntimeHub.update { it.copy(headsetConnected = connected) }
        if (connected) {
            // 蓝牙 A2DP ↔ SCO 切轨或短暂重连恢复时取消误判，绝不误关对方播报/耳返
            headsetDisconnectGuardJob?.cancel()
            headsetDisconnectGuardJob = null
            return
        }
        // 拔掉有线/USB/蓝牙耳机后延迟 800ms 二次确认，确认真实断开再按 3B 硬保护规则自动关闭实时耳返与对方播报防回声
        // （录音发送灌注走虚拟声卡不采物理麦，外放安全，不误关录音发送耳返）
        val monitorNeedsReset = settingsState.value.localMonitorEnabled &&
            settingsState.value.sceneMode != SceneMode.RECORD_SEND
        val remoteSpeakOn = settingsState.value.remoteSpeakTranslation
        if (prev && (monitorNeedsReset || remoteSpeakOn)) {
            headsetDisconnectGuardJob?.cancel()
            headsetDisconnectGuardJob = scope.launch {
                delay(800L)
                if (isHeadsetOutputConnected()) return@launch
                val curSettings = settingsState.value
                val curMonitorReset = curSettings.localMonitorEnabled && curSettings.sceneMode != SceneMode.RECORD_SEND
                val curRemoteSpeakOn = curSettings.remoteSpeakTranslation
                if (!curMonitorReset && !curRemoteSpeakOn) return@launch
                if (curMonitorReset) pipeline?.flushMonitor()
                if (curRemoteSpeakOn) remotePipeline?.flushVoicePlayer()
                settingsStore.update { cur -> HeadsetAudioGuard.sanitizeSettings(cur, headsetConnected = false) }
                val tip = when {
                    curMonitorReset && curRemoteSpeakOn -> "检测到耳机已断开，已自动关闭耳返与对方语音播报防回声"
                    curRemoteSpeakOn -> "检测到耳机已断开，已自动关闭对方语音播报防回声（字幕继续显示）"
                    else -> "检测到耳机已断开，已自动关闭耳返防啸叫"
                }
                PhantomRuntimeHub.update {
                    it.copy(
                        remoteSpeakTranslation = false,
                        statusMessage = tip,
                    )
                }
                subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
                updateNotification()
            }
        }
    }

    private fun isHeadsetOutputConnected(): Boolean = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)

    private fun teardownBridgeAndPipeline(keepYieldState: Boolean) {
        remoteCaptureSyncJob?.cancel()
        remoteCaptureSyncJob = null
        headsetDisconnectGuardJob?.cancel()
        headsetDisconnectGuardJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        micTelemetryJob?.cancel()
        micTelemetryJob = null
        metricsJob?.cancel()
        metricsJob = null
        remoteMetricsJob?.cancel()
        remoteMetricsJob = null
        val pipe = pipeline
        pipeline = null
        val rPipe = remotePipeline
        remotePipeline = null
        val mic = micCapture
        micCapture = null
        val host = bridgeHost
        bridgeHost = null
        subtitleOverlayController?.hide()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        if (!keepYieldState) {
            yieldedForCall = false
            PhantomRuntimeHub.update { snap ->
                snap.copy(
                    aecActive = false,
                    telemetry = BridgeTelemetry(),
                )
            }
        }
        if (pipe != null || rPipe != null || mic != null || host != null) {
            enqueueAsyncTeardown(pipe, rPipe, mic, host)
        }
    }

    private fun stopSelfSafely(keepErrorState: Boolean = false) {
        foregroundActive = false
        val gen = ++stopGeneration
        lastNotificationKey = ""
        mainHandler.removeCallbacksAndMessages(null)
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = null
        teardownBridgeAndPipeline(keepYieldState = false)
        // 停止引擎时自动复位耳返为关闭、字幕条为点击穿透锁定，防止下次启动外放啸叫或字幕拦截游戏触控
        val needResetMonitor = settingsState.value.localMonitorEnabled
        val needResetLock = !settingsState.value.subtitleOverlayTouchLocked
        if (needResetMonitor || needResetLock) {
            settingsState.value = settingsState.value.copy(
                localMonitorEnabled = false,
                subtitleOverlayTouchLocked = true,
            )
            val store = settingsStore
            teardownScope.launch {
                runCatching {
                    store.update { cur ->
                        if (cur.localMonitorEnabled || !cur.subtitleOverlayTouchLocked) {
                            cur.copy(localMonitorEnabled = false, subtitleOverlayTouchLocked = true)
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        val currentHeadset = isHeadsetOutputConnected()
        if (!keepErrorState) {
            PhantomRuntimeHub.update {
                RuntimeSnapshot(
                    runState = EngineRunState.STOPPED,
                    sceneMode = settingsState.value.sceneMode,
                    mode = settingsState.value.voiceMode,
                    speakerId = settingsState.value.speakerId,
                    customVoices = settingsState.value.customVoices,
                    translationEngine = settingsState.value.translationEngine,
                    liveInterpret2PreserveTimbre = !settingsState.value.liveInterpret2.denoise,
                    translationSourceLang = settingsState.value.translationSourceLang,
                    translationTargetLang = settingsState.value.translationTargetLang,
                    remoteSourceLang = settingsState.value.remoteSourceLang,
                    remoteTargetLang = settingsState.value.remoteTargetLang,
                    remoteListenEnabled = settingsState.value.remoteListenEnabled,
                    remoteSpeakTranslation = settingsState.value.remoteSpeakTranslation,
                    subtitleOverlayTouchLocked = settingsState.value.subtitleOverlayTouchLocked,
                    overlayEdgeGravityEnabled = settingsState.value.overlayEdgeGravityEnabled,
                    headsetConnected = currentHeadset,
                    bridgeBackendMode = settingsState.value.bridgeBackendMode,
                    statusMessage = "已停止（AudioPolicy 已注销，零残留）",
                )
            }
        }
        subtitleOverlayController?.hide()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        cancelNotification()
        val controller = overlayController
        if (controller != null) {
            controller.hide(animated = true) {
                if (stopGeneration == gen) {
                    stopSelf()
                }
            }
        } else {
            stopSelf()
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "幻声AI 实时变声服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示零 Hook 变声通道运行状态"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val snap = PhantomRuntimeHub.snapshot.value
        val (outSrc, outTgt) = TranslationLanguages.resolveOutgoingPair(
            snap.translationSourceLang,
            snap.translationTargetLang,
            snap.translationEngine,
        )
        val sceneTag = when (snap.sceneMode) {
            SceneMode.RECORD_SEND -> "录音发送"
            SceneMode.TRANSLATE -> "实时翻译 (${TranslationLanguages.shortPairLabel(outSrc, outTgt)})"
            SceneMode.REALTIME_CHAT -> "实时对话"
        }
        val modeLabel = when (snap.mode) {
            VoiceMode.AI_CHANGE -> if (snap.sceneMode == SceneMode.TRANSLATE &&
                snap.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
            ) {
                val cloneLabel = if (snap.liveInterpret2PreserveTimbre) "原声复刻" else "纯净降噪"
                "$sceneTag · 同传 2.0 ($cloneLabel)"
            } else {
                "$sceneTag · ${if (snap.sceneMode == SceneMode.TRANSLATE) "同传" else "AI 变声"} (${DoubaoVoicePresets.displayName(snap.speakerId, snap.customVoices)})"
            }
            VoiceMode.PASSTHROUGH -> "$sceneTag · 原声透传"
            VoiceMode.MUTE -> "$sceneTag · 闭麦静音"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("幻声AI · $modeLabel")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        startForeground(
            NOTIFICATION_ID,
            buildNotification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }

    private fun updateNotification() {
        if (!foregroundActive) return
        val snap = PhantomRuntimeHub.snapshot.value
        val key = "${snap.sceneMode}|${snap.mode}|${snap.speakerId}|${snap.translationEngine}|${snap.liveInterpret2PreserveTimbre}|${snap.translationSourceLang}|${snap.translationTargetLang}|${snap.statusMessage}"
        if (key == lastNotificationKey) return
        lastNotificationKey = key
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(snap.statusMessage))
    }

    private fun cancelNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayController?.onConfigurationChanged()
        subtitleOverlayController?.onConfigurationChanged()
    }

    override fun onDestroy() {
        foregroundActive = false
        cancelNotification()
        mainHandler.removeCallbacksAndMessages(null)
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = null
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        telephonyCallback?.let { runCatching { tm?.unregisterTelephonyCallback(it) } }
        audioDeviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        audioDeviceCallback = null
        callMonitorJob?.cancel()
        teardownBridgeAndPipeline(keepYieldState = false)
        subtitleOverlayController?.hide()
        overlayController?.hide()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        // 进程级后台异步清理协调器：主线程关闭 0ms 阻塞，快速重启时后台自动串行等待上一次彻底释放
        private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val teardownLock = Any()
        @Volatile
        private var pendingTeardownJob: Job? = null

        private fun enqueueAsyncTeardown(
            pipe: VoiceChangerPipeline?,
            remotePipe: RemoteTranslationPipeline?,
            mic: HostMicCapture?,
            host: AudioBridgeHost?,
        ) {
            synchronized(teardownLock) {
                val prev = pendingTeardownJob
                pendingTeardownJob = teardownScope.launch {
                    prev?.join()
                    coroutineScope {
                        if (host != null) {
                            launch { runCatching { host.close() } }
                        }
                        if (mic != null) {
                            launch { runCatching { mic.close() } }
                        }
                        if (pipe != null) {
                            launch { runCatching { pipe.stop() } }
                        }
                        if (remotePipe != null) {
                            launch { runCatching { remotePipe.stop() } }
                        }
                    }
                }
            }
        }

        private suspend fun awaitPendingTeardown() {
            while (true) {
                val job = synchronized(teardownLock) { pendingTeardownJob } ?: return
                if (!job.isActive) return
                job.join()
            }
        }

        private const val CHANNEL_ID = "phantom_voice_service"
        private const val NOTIFICATION_ID = 7001
        const val ACTION_START = "com.phantomvoice.app.action.START"
        const val ACTION_STOP = "com.phantomvoice.app.action.STOP"
        const val ACTION_SET_MODE = "com.phantomvoice.app.action.SET_MODE"
        const val ACTION_SET_SCENE_MODE = "com.phantomvoice.app.action.SET_SCENE_MODE"
        const val ACTION_RECORD_START = "com.phantomvoice.app.action.RECORD_START"
        const val ACTION_RECORD_FINISH = "com.phantomvoice.app.action.RECORD_FINISH"
        const val ACTION_RECORD_CANCEL = "com.phantomvoice.app.action.RECORD_CANCEL"
        const val ACTION_SYNTHESIZE_TEXT = "com.phantomvoice.app.action.SYNTHESIZE_TEXT"
        const val ACTION_PREVIEW_STAGED = "com.phantomvoice.app.action.PREVIEW_STAGED"
        const val ACTION_INJECT_STAGED = "com.phantomvoice.app.action.INJECT_STAGED"
        const val ACTION_REARM_STAGED = "com.phantomvoice.app.action.REARM_STAGED"
        const val ACTION_CLEAR_STAGED = "com.phantomvoice.app.action.CLEAR_STAGED"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SCENE_MODE = "extra_scene_mode"
        const val EXTRA_TEXT = "extra_text"

        fun start(context: Context) {
            val intent = Intent(context, VoiceChangerService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceChangerService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        fun switchMode(context: Context, mode: VoiceMode) {
            val intent = Intent(context, VoiceChangerService::class.java)
                .setAction(ACTION_SET_MODE)
                .putExtra(EXTRA_MODE, mode.name)
            runCatching { context.startService(intent) }
        }

        fun switchSceneMode(context: Context, sceneMode: SceneMode) {
            val intent = Intent(context, VoiceChangerService::class.java)
                .setAction(ACTION_SET_SCENE_MODE)
                .putExtra(EXTRA_SCENE_MODE, sceneMode.name)
            runCatching { context.startService(intent) }
        }

        fun startRecordClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_RECORD_START)) }
        }

        fun finishRecordClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_RECORD_FINISH)) }
        }

        fun cancelRecordClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_RECORD_CANCEL)) }
        }

        fun synthesizeTextClip(context: Context, text: String) {
            val intent = Intent(context, VoiceChangerService::class.java)
                .setAction(ACTION_SYNTHESIZE_TEXT)
                .putExtra(EXTRA_TEXT, text)
            runCatching { context.startService(intent) }
        }

        fun previewStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_PREVIEW_STAGED)) }
        }

        fun injectStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_INJECT_STAGED)) }
        }

        fun rearmStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_REARM_STAGED)) }
        }

        fun clearStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_CLEAR_STAGED)) }
        }
    }
}
