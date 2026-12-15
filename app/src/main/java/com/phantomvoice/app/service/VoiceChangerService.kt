package com.phantomvoice.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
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
import androidx.core.content.ContextCompat
import com.phantomvoice.app.MainActivity
import com.phantomvoice.app.bridge.AudioBridgeHost
import com.phantomvoice.app.bridge.BridgeTelemetry
import com.phantomvoice.app.data.AppWhitelistProvider
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.DownlinkAudioTrack
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.SettingsStore
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.HostMicCapture
import com.phantomvoice.app.engine.PipelineMetrics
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private var startInitJob: Job? = null
    private var telemetryJob: Job? = null
    private var micTelemetryJob: Job? = null
    private var metricsJob: Job? = null
    private var remoteMetricsJob: Job? = null
    private var remoteCaptureSyncJob: Job? = null
    private var remotePolicyReconfigJob: Job? = null
    private var headsetDisconnectGuardJob: Job? = null
    private var headsetReconnectJob: Job? = null
    private var callMonitorJob: Job? = null
    private var telephonyCallback: TelephonyCallback? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var lastHeadsetConnected = false

    @Volatile
    private var yieldedForCall = false

    @Volatile
    private var telephonyCallActive = false

    @Volatile
    private var activeTargetSignature: Set<String> = emptySet()

    @Volatile
    private var activeBackendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU

    @Volatile
    private var activeRemoteCaptureTracks: Set<DownlinkAudioTrack> = DownlinkAudioTrack.DEFAULT_SET

    @Volatile
    private var activeMuteOriginalRemote: Boolean = false

    @Volatile
    private var pendingRemotePolicyRev: Long = 0L

    @Volatile
    private var lastNotificationKey: String = ""

    @Volatile
    private var lastTargetRecording: Boolean = false

    @Volatile
    private var lastTargetRecUid: Int = 0

    @Volatile
    private var lastTargetRecCount: Int = 0

    @Volatile
    private var foregroundActive: Boolean = false

    @Volatile
    private var userWantsRunning: Boolean = false

    @Volatile
    private var launchGeneration: Long = 0L

    private val remoteCaptureDesiredFlow = MutableStateFlow(false)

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
            onToggleRecordTranslate = { toggleRecordTranslateFromOverlay() },
            onSelectRecordTargetLang = { code -> selectRecordTargetLangFromOverlay(code) },
            onSelectRemoteSourceLang = { code -> selectRemoteSourceLang(code) },
            onSelectRemoteTargetLang = { code -> selectRemoteTargetLang(code) },
            onTogglePreserveTimbre = { toggleLiveInterpret2PreserveTimbre() },
            onToggleRemoteListen = { toggleSubtitleOverlayFromOrb() },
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
            // 独立记录上一次已提交处理的下行捕获态，杜绝悬浮球乐观预写 settingsState.value 掩盖边沿跳变（绕过 M01/M03）
            var lastCollectedWantRemoteCapture = false
            settingsStore.settingsFlow.collectLatest { rawSettings ->
                val prev = settingsState.value
                // 录音发送模式下严禁原声透传：无论冷启还是切换，一律自动归位为 AI 变声（绝不自动解除 MUTE 闭麦，修复 A2）
                val settings = if (rawSettings.sceneMode == SceneMode.RECORD_SEND &&
                    rawSettings.voiceMode == VoiceMode.PASSTHROUGH
                ) {
                    scope.launch {
                        settingsStore.update { cur ->
                            if (cur.sceneMode == SceneMode.RECORD_SEND && cur.voiceMode == VoiceMode.PASSTHROUGH) {
                                cur.copy(voiceMode = VoiceMode.AI_CHANGE)
                            } else {
                                cur
                            }
                        }
                    }
                    rawSettings.copy(voiceMode = VoiceMode.AI_CHANGE)
                } else {
                    rawSettings
                }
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
                        recordTranslateEnabled = settings.recordTranslateEnabled,
                        recordTargetLang = settings.recordTargetLang,
                        remoteSourceLang = settings.remoteSourceLang,
                        remoteTargetLang = settings.remoteTargetLang,
                        remoteListenEnabled = settings.remoteListenEnabled,
                        remoteVoiceDubbingEnabled = settings.remoteVoiceDubbingEnabled,
                        remoteSubtitleOverlayEnabled = settings.remoteSubtitleOverlayEnabled,
                        subtitleOverlayTouchLocked = settings.subtitleOverlayTouchLocked,
                        overlayEdgeGravityEnabled = settings.overlayEdgeGravityEnabled,
                        overlayTapSoundEnabled = settings.overlayTapSoundEnabled,
                        mode = settings.voiceMode,
                    )
                }
                val wantRemoteCapture = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
                val prevWantRemoteCapture = lastCollectedWantRemoteCapture
                lastCollectedWantRemoteCapture = wantRemoteCapture
                dispatchRemoteCaptureEnabled(wantRemoteCapture)
                if (!wantRemoteCapture && prevWantRemoteCapture) {
                    // M01：关闭听对方或切离实时翻译时同步失效下行在途回合与播报缓冲
                    remotePipeline?.onListenConfigChanged(false)
                }
                val latestSnap = PhantomRuntimeHub.snapshot.value
                overlayController?.render(latestSnap)
                subtitleOverlayController?.update(latestSnap)
                updateNotification()

                if (bridgeHost != null && prev.floatingOverlayEnabled != settings.floatingOverlayEnabled) {
                    syncFloatingOverlayVisibility()
                }
                // 1) 白名单或 Root/Shizuku 后端变化：需要重建 Mix 1，350ms 防抖合并后平滑重启音频桥
                val wantTracks = settings.effectiveRemoteCaptureTracks()
                val wantMuteOriginal = HeadsetAudioGuard.shouldMuteOriginalRemote(settings, lastHeadsetConnected)
                // M03：纯字幕建轨失败后（remoteCaptureReady==false），重新打开「听对方」时强制重建 Mix 2 自愈
                val needRebuildUnreadyMix2 = wantRemoteCapture && !prevWantRemoteCapture &&
                    !latestSnap.telemetry.remoteCaptureReady
                if (bridgeHost != null && !yieldedForCall &&
                    (settings.targetPackages != activeTargetSignature ||
                        settings.bridgeBackendMode != activeBackendMode)
                ) {
                    delay(350)
                    val latestAfterDelay = settingsState.value
                    if (bridgeHost != null && !yieldedForCall &&
                        (latestAfterDelay.targetPackages != activeTargetSignature ||
                            latestAfterDelay.bridgeBackendMode != activeBackendMode)
                    ) {
                        launchBridgeAndPipeline(latestAfterDelay)
                    }
                } else if (bridgeHost != null && !yieldedForCall &&
                    ((wantRemoteCapture && wantTracks != activeRemoteCaptureTracks) ||
                        wantMuteOriginal != activeMuteOriginalRemote ||
                        needRebuildUnreadyMix2)
                ) {
                    // 2) 仅下行拾音轨或「翻译对方声音」/切场景静音原声状态变化：原地热更新独立 Mix 2，零触碰 Mix 1 上行虚拟麦（通话中零打断！）
                    scheduleRemotePolicyReconfig(
                        delayMs = if (wantMuteOriginal != activeMuteOriginalRemote || needRebuildUnreadyMix2) 0L else 250L,
                        force = needRebuildUnreadyMix2,
                    )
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

    private fun dispatchRemoteCaptureEnabled(enabled: Boolean) {
        remoteCaptureDesiredFlow.value = enabled
    }

    /** 原地热更新独立 Mix 2 AudioPolicy（仅改动下行捕获/静音，绝不注销 Mix 1 上行虚拟麦，通话中切场景/开关译文语音 0ms 零打断）。 */
    private fun scheduleRemotePolicyReconfig(delayMs: Long, force: Boolean = false) {
        remotePolicyReconfigJob?.cancel()
        val myGen = launchGeneration
        remotePolicyReconfigJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (myGen != launchGeneration || yieldedForCall || !userWantsRunning) return@launch
            val host = bridgeHost ?: return@launch
            val latest = settingsState.value
            val tracks = latest.effectiveRemoteCaptureTracks()
            val wantMute = HeadsetAudioGuard.shouldMuteOriginalRemote(latest, refreshHeadsetStateNow())
            if (!force && tracks == activeRemoteCaptureTracks && wantMute == activeMuteOriginalRemote) return@launch
            // A02/M03：递增策略版本号并经单写者零阻塞入队；实际生效以子端遥测回执为准
            val nextRev = ++pendingRemotePolicyRev
            val ok = host.reconfigureRemotePolicy(tracks.map { it.audioUsage }, wantMute, policyRev = nextRev)
            if (ok && myGen == launchGeneration && bridgeHost === host) {
                activeRemoteCaptureTracks = tracks
                activeMuteOriginalRemote = wantMute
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
        if (action == null) {
            if (!foregroundActive) {
                cancelNotification()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (action == ACTION_STOP) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        if (action != ACTION_START && !foregroundActive) {
            if (action == ACTION_SYNTHESIZE_TEXT) {
                val reqToken = intent.getStringExtra(EXTRA_REQUEST_TOKEN).orEmpty()
                PhantomRuntimeHub.reportSynthesizeTokenResult(reqToken, accepted = false)
            }
            cancelNotification()
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_SET_MODE -> {
                val name = intent.getStringExtra(EXTRA_MODE)
                val mode = runCatching { VoiceMode.valueOf(name.orEmpty()) }.getOrNull()
                if (mode != null) setMode(mode)
                return START_NOT_STICKY
            }
            ACTION_SET_SCENE_MODE -> {
                val name = intent.getStringExtra(EXTRA_SCENE_MODE)
                val scene = runCatching { SceneMode.valueOf(name.orEmpty()) }.getOrNull()
                if (scene != null) setSceneMode(scene)
                return START_NOT_STICKY
            }
            ACTION_RECORD_START -> {
                if (settingsState.value.sceneMode == SceneMode.RECORD_SEND) {
                    pipeline?.startRecordClip()
                }
                return START_NOT_STICKY
            }
            ACTION_RECORD_FINISH -> {
                pipeline?.finishRecordClip()
                return START_NOT_STICKY
            }
            ACTION_RECORD_CANCEL -> {
                val expectedSeq = intent.getLongExtra(EXTRA_EXPECTED_REQ_SEQ, 0L)
                val expectedToken = intent.getStringExtra(EXTRA_REQUEST_TOKEN).orEmpty()
                pipeline?.cancelRecordOrInject(expectedSeq, expectedToken)
                return START_NOT_STICKY
            }
            ACTION_SYNTHESIZE_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val reqToken = intent.getStringExtra(EXTRA_REQUEST_TOKEN).orEmpty()
                val speakerOverride = intent.getStringExtra(EXTRA_SPEAKER_ID)
                val accepted = if (text.isNotBlank() &&
                    settingsState.value.sceneMode == SceneMode.RECORD_SEND &&
                    modeState.value == VoiceMode.AI_CHANGE
                ) {
                    pipeline?.synthesizeTextClip(
                        text = text,
                        requestToken = reqToken,
                        speakerIdOverride = speakerOverride,
                    ) == true
                } else {
                    false
                }
                PhantomRuntimeHub.reportSynthesizeTokenResult(reqToken, accepted)
                return START_NOT_STICKY
            }
            ACTION_PREVIEW_STAGED -> {
                pipeline?.previewStagedClip()
                return START_NOT_STICKY
            }
            ACTION_REARM_STAGED -> {
                pipeline?.rearmStagedClip()
                return START_NOT_STICKY
            }
            ACTION_CLEAR_STAGED -> {
                pipeline?.clearStagedClip()
                return START_NOT_STICKY
            }
            else -> {
                stopGeneration++
                userWantsRunning = true
                try {
                    startForegroundCompat("正在启动声控引擎…")
                    foregroundActive = true
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.STARTING,
                            statusMessage = "正在启动声控引擎…",
                        )
                    }
                } catch (e: RuntimeException) {
                    if (e !is SecurityException && e !is IllegalStateException) {
                        throw e
                    }
                    foregroundActive = false
                    userWantsRunning = false
                    cancelNotification()
                    android.util.Log.w("PhantomVoice.Svc", "FGS microphone start rejected by OS: ${e.message}")
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "后台启动麦克风服务受系统限制，请授予悬浮窗权限或打开幻声AI 启动",
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startInitJob?.cancel()
                val myStartGen = ++launchGeneration
                startInitJob = scope.launch {
                    val raw = settingsStore.current()
                    if (myStartGen != launchGeneration || !userWantsRunning) return@launch
                    val normalizedSpeaker = if (DoubaoVoicePresets.isSupportedSpeaker(raw.speakerId, raw.customVoices)) {
                        raw
                    } else {
                        raw.copy(speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID).also {
                            settingsStore.update { cur -> cur.copy(speakerId = DoubaoVoicePresets.DEFAULT_V3_SPEAKER_ID) }
                        }
                    }
                    val settings = if (normalizedSpeaker.sceneMode == SceneMode.RECORD_SEND &&
                        normalizedSpeaker.voiceMode == VoiceMode.PASSTHROUGH
                    ) {
                        normalizedSpeaker.copy(voiceMode = VoiceMode.AI_CHANGE).also {
                            settingsStore.update { cur ->
                                if (cur.sceneMode == SceneMode.RECORD_SEND && cur.voiceMode == VoiceMode.PASSTHROUGH) {
                                    cur.copy(voiceMode = VoiceMode.AI_CHANGE)
                                } else {
                                    cur
                                }
                            }
                        }
                    } else {
                        normalizedSpeaker
                    }
                    settingsState.value = settings
                    modeState.value = settings.voiceMode
                    launchBridgeAndPipeline(settings)
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun setMode(mode: VoiceMode) {
        val effectiveMode = if (settingsState.value.sceneMode == SceneMode.RECORD_SEND && mode == VoiceMode.PASSTHROUGH) {
            VoiceMode.AI_CHANGE
        } else {
            mode
        }
        modeState.value = effectiveMode
        settingsState.value = settingsState.value.copy(voiceMode = effectiveMode)
        scope.launch {
            settingsStore.update { it.copy(voiceMode = effectiveMode) }
        }
        PhantomRuntimeHub.update { it.copy(mode = effectiveMode) }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun setSceneMode(sceneMode: SceneMode) {
        val hasHeadset = refreshHeadsetStateNow()
        val dropMonitor = !hasHeadset &&
            sceneMode != SceneMode.RECORD_SEND &&
            settingsState.value.localMonitorEnabled
        if (dropMonitor) {
            pipeline?.flushMonitor()
        }
        val autoSwitchFromPassthrough = sceneMode == SceneMode.RECORD_SEND &&
            (modeState.value == VoiceMode.PASSTHROUGH || settingsState.value.voiceMode == VoiceMode.PASSTHROUGH)
        val optimisticSettings = HeadsetAudioGuard.sanitizeSettings(
            settingsState.value.copy(
                sceneMode = sceneMode,
                voiceMode = if (autoSwitchFromPassthrough) VoiceMode.AI_CHANGE else settingsState.value.voiceMode,
            ),
            hasHeadset,
        )
        settingsState.value = optimisticSettings
        modeState.value = optimisticSettings.voiceMode
        scope.launch {
            settingsStore.update { cur ->
                val adjusted = if (sceneMode == SceneMode.RECORD_SEND && cur.voiceMode == VoiceMode.PASSTHROUGH) {
                    cur.copy(sceneMode = sceneMode, voiceMode = VoiceMode.AI_CHANGE)
                } else {
                    cur.copy(sceneMode = sceneMode)
                }
                HeadsetAudioGuard.sanitizeSettings(adjusted, hasHeadset)
            }
        }
        PhantomRuntimeHub.update {
            it.copy(
                sceneMode = optimisticSettings.sceneMode,
                mode = optimisticSettings.voiceMode,
            )
        }
        dispatchRemoteCaptureEnabled(sceneMode == SceneMode.TRANSLATE && optimisticSettings.remoteListenEnabled)
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
        updateNotification()
    }

    /**
     * 悬浮球短按「字幕」：
     * - 开启「翻译对方声音」时：仅独立切换「悬浮字幕」显隐，绝不误关译文语音播报；
     * - 纯字幕模式下：关闭字幕时同步停掉下行内录（防后台空跑云端识别耗额度），开启时恢复「听对方 + 悬浮字幕」。
     */
    private fun toggleSubtitleOverlayFromOrb() {
        val cur = settingsState.value
        val (nextListen, nextSubOverlay, nextLocked) = resolveOrbSubtitleToggle(cur)
        settingsState.value = cur.copy(
            remoteListenEnabled = nextListen,
            remoteSubtitleOverlayEnabled = nextSubOverlay,
            subtitleOverlayTouchLocked = nextLocked,
        )
        scope.launch {
            settingsStore.update {
                it.copy(
                    remoteListenEnabled = nextListen,
                    remoteSubtitleOverlayEnabled = nextSubOverlay,
                    subtitleOverlayTouchLocked = nextLocked,
                )
            }
        }
        PhantomRuntimeHub.update {
            it.copy(
                remoteListenEnabled = nextListen,
                remoteSubtitleOverlayEnabled = nextSubOverlay,
                subtitleOverlayTouchLocked = nextLocked,
            )
        }
        dispatchRemoteCaptureEnabled(cur.sceneMode == SceneMode.TRANSLATE && nextListen)
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun toggleSubtitleTouchLocked() {
        val cur = settingsState.value
        if (!cur.remoteListenEnabled || !cur.remoteSubtitleOverlayEnabled) {
            // 未开启听对方或未开启悬浮字幕时长按「字幕」：自动开启并直接进入拖动解锁态，绝不静默篡改隐藏态锁状态
            settingsState.value = cur.copy(
                remoteListenEnabled = true,
                remoteSubtitleOverlayEnabled = true,
                subtitleOverlayTouchLocked = false,
            )
            scope.launch {
                settingsStore.update {
                    it.copy(
                        remoteListenEnabled = true,
                        remoteSubtitleOverlayEnabled = true,
                        subtitleOverlayTouchLocked = false,
                    )
                }
            }
            PhantomRuntimeHub.update {
                it.copy(
                    remoteListenEnabled = true,
                    remoteSubtitleOverlayEnabled = true,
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
        settingsState.value = settingsState.value.copy(subtitleOverlayTouchLocked = locked)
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
        val (nextSrc, nextTgt) = TranslationLanguages.applySwap(
            cur.translationSourceLang,
            cur.translationTargetLang,
            cur.translationEngine,
        )
        settingsState.value = cur.copy(translationSourceLang = nextSrc, translationTargetLang = nextTgt)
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
        val cur = settingsState.value
        val (nextSrc, nextTgt) = TranslationLanguages.applyTargetChange(
            cur.translationSourceLang,
            code,
            cur.translationEngine,
        )
        settingsState.value = cur.copy(translationSourceLang = nextSrc, translationTargetLang = nextTgt)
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

    private fun toggleRecordTranslateFromOverlay() {
        val cur = settingsState.value
        val next = !cur.recordTranslateEnabled
        settingsState.value = cur.copy(recordTranslateEnabled = next)
        scope.launch {
            settingsStore.update { it.copy(recordTranslateEnabled = next) }
        }
        PhantomRuntimeHub.update { it.copy(recordTranslateEnabled = next) }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun selectRecordTargetLangFromOverlay(code: String) {
        val normalized = TranslationLanguages.normalizeTarget(code)
        val cur = settingsState.value
        settingsState.value = cur.copy(recordTranslateEnabled = true, recordTargetLang = normalized)
        scope.launch {
            settingsStore.update { it.copy(recordTranslateEnabled = true, recordTargetLang = normalized) }
        }
        PhantomRuntimeHub.update { it.copy(recordTranslateEnabled = true, recordTargetLang = normalized) }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun selectRemoteSourceLang(code: String) {
        val cur = settingsState.value
        val (nextSource, nextTarget) = TranslationLanguages.applySourceChange(
            code,
            cur.remoteTargetLang,
            cur.translationEngine,
        )
        settingsState.value = cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        scope.launch {
            settingsStore.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        }
        PhantomRuntimeHub.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun selectRemoteTargetLang(code: String) {
        val cur = settingsState.value
        val (nextSource, nextTarget) = TranslationLanguages.applyTargetChange(
            cur.remoteSourceLang,
            code,
            cur.translationEngine,
        )
        settingsState.value = cur.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget)
        scope.launch {
            settingsStore.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        }
        PhantomRuntimeHub.update { it.copy(remoteSourceLang = nextSource, remoteTargetLang = nextTarget) }
        val snap = PhantomRuntimeHub.snapshot.value
        overlayController?.render(snap)
        subtitleOverlayController?.update(snap)
    }

    private fun toggleLiveInterpret2PreserveTimbre() {
        val cur = settingsState.value
        val nextDenoise = !cur.liveInterpret2.denoise
        settingsState.value = cur.copy(liveInterpret2 = cur.liveInterpret2.copy(denoise = nextDenoise))
        scope.launch {
            settingsStore.update { latest ->
                latest.copy(liveInterpret2 = latest.liveInterpret2.copy(denoise = nextDenoise))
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
            StagedClipState.INJECTING -> pipe.stopInjectStagedClip(rearmForRetry = false)
        }
    }

    private fun handleOverlayRecordSecondary() {
        val snap = PhantomRuntimeHub.snapshot.value
        val pipe = pipeline ?: return
        when (snap.metrics.stagedState) {
            StagedClipState.RECORDING -> pipe.cancelRecordOrInject()
            StagedClipState.READY -> pipe.startRecordClip()
            StagedClipState.DONE -> {
                if (snap.sceneMode == SceneMode.RECORD_SEND && snap.mode == VoiceMode.AI_CHANGE) {
                    pipe.rearmStagedClip()
                }
            }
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
                putExtra(
                    OverlayTextInputActivity.EXTRA_ENGINE_RUNNING,
                    snap.runState == EngineRunState.RUNNING,
                )
                if (snap.recordTranslateEnabled) {
                    val targetLabel = TranslationLanguages.displayName(
                        TranslationLanguages.normalizeTarget(snap.recordTargetLang),
                    )
                    putExtra(OverlayTextInputActivity.EXTRA_TRANSLATE_TARGET_LABEL, targetLabel)
                }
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
        val myGen = ++launchGeneration
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = scope.launch {
            teardownBridgeAndPipeline(keepYieldState = false)

            if (!userWantsRunning || myGen != launchGeneration) return@launch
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
            val needsRemoteTranslationKeys = settings.sceneMode == SceneMode.TRANSLATE && settings.remoteListenEnabled
            if (settings.voiceMode == VoiceMode.AI_CHANGE || needsRemoteTranslationKeys) {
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
                } else if (((settings.sceneMode == SceneMode.TRANSLATE &&
                    settings.translationEngine == TranslationEngineType.ARK_SEED_TRANSLATION) ||
                    (settings.sceneMode == SceneMode.RECORD_SEND && settings.recordTranslateEnabled)) &&
                    !settings.arkTranslation.isConfigured()
                ) {
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "请先在「设置 → 04 · 翻译引擎」填写火山方舟 API Key",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                    return@launch
                }
            }

            activeTargetSignature = settings.targetPackages
            activeBackendMode = settings.bridgeBackendMode
            val resolvedCaptureTracks = settings.effectiveRemoteCaptureTracks()
            activeRemoteCaptureTracks = resolvedCaptureTracks
            val headsetNow = refreshHeadsetStateNow()
            val muteOriginalRemote = HeadsetAudioGuard.shouldMuteOriginalRemote(settings, headsetNow)
            activeMuteOriginalRemote = muteOriginalRemote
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
                    recordTranslateEnabled = settings.recordTranslateEnabled,
                    recordTargetLang = settings.recordTargetLang,
                    remoteSourceLang = settings.remoteSourceLang,
                    remoteTargetLang = settings.remoteTargetLang,
                    remoteListenEnabled = settings.remoteListenEnabled,
                    remoteVoiceDubbingEnabled = settings.remoteVoiceDubbingEnabled,
                    remoteSubtitleOverlayEnabled = settings.remoteSubtitleOverlayEnabled,
                    subtitleOverlayTouchLocked = settings.subtitleOverlayTouchLocked,
                    overlayEdgeGravityEnabled = settings.overlayEdgeGravityEnabled,
                    overlayTapSoundEnabled = settings.overlayTapSoundEnabled,
                    bridgeBackendMode = settings.bridgeBackendMode,
                    mode = settings.voiceMode,
                    statusMessage = "正在拉起 $backendLabel 音频桥（白名单 ${uids.size} 个应用）…",
                )
            }
            updateNotification()

            val hostHolder = java.util.concurrent.atomic.AtomicReference<AudioBridgeHost?>(null)
            val cancelledBeforeStart = java.util.concurrent.atomic.AtomicBoolean(false)
            val startDeferred = kotlinx.coroutines.CompletableDeferred<Result<AudioBridgeHost>>()
            enqueueSerializedBridgeStart(cancelledBeforeStart, startDeferred) {
                runCatching {
                    AudioBridgeHost.start(
                        context = applicationContext,
                        targetUids = uids,
                        backendMode = settings.bridgeBackendMode,
                        remoteCaptureUsages = resolvedCaptureTracks.map { it.audioUsage },
                        muteOriginalRemote = muteOriginalRemote,
                        onCellularCallYield = {
                            mainHandler.post {
                                if (myGen == launchGeneration) enterCallYieldState()
                            }
                        },
                        onUnexpectedExit = { reason ->
                            mainHandler.post {
                                val currentExpected = hostHolder.get()
                                if (!yieldedForCall &&
                                    myGen == launchGeneration &&
                                    currentExpected != null &&
                                    bridgeHost === currentExpected
                                ) {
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
                    ).also { createdHost ->
                        hostHolder.set(createdHost)
                    }
                }
            }
            val started = try {
                startDeferred.await()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                cancelledBeforeStart.set(true)
                startDeferred.cancel(ce)
                throw ce
            }

            val host = started.getOrElse { err ->
                if (myGen != launchGeneration || !userWantsRunning || yieldedForCall) {
                    return@launch
                }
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
            hostHolder.set(host)

            // 代次/来电/用户停机竞态防护（修复 B9）：握手返回时若已失效，立即释放刚建好的子进程与句柄
            if (myGen != launchGeneration || !userWantsRunning || yieldedForCall) {
                enqueueAsyncTeardown(null, null, null, host)
                return@launch
            }

            bridgeHost = host
            pendingRemotePolicyRev = 0L
            if (!host.isAlive || host.telemetry.value.state == "cellular_call_yield") {
                if (host.telemetry.value.state == "cellular_call_yield" || isCellularCallActive()) {
                    enterCallYieldState()
                    return@launch
                }
                teardownBridgeAndPipeline(keepYieldState = false)
                PhantomRuntimeHub.update {
                    it.copy(
                        runState = EngineRunState.ERROR,
                        statusMessage = "音频桥子进程启动后意外退出，请重试",
                    )
                }
                stopSelfSafely(keepErrorState = true)
                return@launch
            }
            runCatching { wakeLock?.acquire(4 * 60 * 60 * 1000L) }

            // Root 模式：等待子进程应用并发录音白名单（a11y + OPLUS）并注册 Mix 1 后再启动宿主物理麦，消除抢跑首帧静音竞态；
            // Shizuku 模式：由 uid=2000 子进程采物理麦经匿名管道回传，免 Root 并发录音不被系统静音。
            val mic: HostMicCapture? = if (host.capturesMicInChild) {
                null
            } else {
                withTimeoutOrNull(2_000L) {
                    host.telemetry.first {
                        it.state == "running" || it.state == "cellular_call_yield" || !host.isAlive
                    }
                }
                if (myGen != launchGeneration || !userWantsRunning || yieldedForCall) {
                    teardownBridgeAndPipeline(keepYieldState = yieldedForCall)
                    return@launch
                }
                // V3.4：子进程在等待就绪期间遇蜂窝来电自动退让；意外早退时明确进入 ERROR 并停服，杜绝永久卡死在 STARTING
                if (!host.isAlive || host.telemetry.value.state == "cellular_call_yield") {
                    if (host.telemetry.value.state == "cellular_call_yield" || isCellularCallActive()) {
                        enterCallYieldState()
                        return@launch
                    }
                    teardownBridgeAndPipeline(keepYieldState = false)
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "音频桥子进程启动后意外退出，请检查 Root 权限后重试",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                    return@launch
                }
                lateinit var localMicRef: HostMicCapture
                localMicRef = HostMicCapture(
                    onCaptureError = { errMsg ->
                        mainHandler.post {
                            if (micCapture === localMicRef && myGen == launchGeneration && !yieldedForCall) {
                                teardownBridgeAndPipeline(keepYieldState = false)
                                PhantomRuntimeHub.update {
                                    it.copy(
                                        runState = EngineRunState.ERROR,
                                        statusMessage = errMsg,
                                    )
                                }
                                stopSelfSafely(keepErrorState = true)
                            }
                        }
                    },
                )
                val micHolder = java.util.concurrent.atomic.AtomicReference<HostMicCapture?>(localMicRef)
                val micStarted = try {
                    withContext(Dispatchers.IO) {
                        runCatching { localMicRef.start() }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    micHolder.getAndSet(null)?.let { orphanMic ->
                        enqueueAsyncTeardown(null, null, orphanMic, null)
                    }
                    throw ce
                }
                if (myGen != launchGeneration || !userWantsRunning || yieldedForCall) {
                    micHolder.getAndSet(null)?.let { enqueueAsyncTeardown(null, null, it, null) }
                    teardownBridgeAndPipeline(keepYieldState = yieldedForCall)
                    return@launch
                }
                if (micStarted.isFailure) {
                    micHolder.getAndSet(null)?.let { enqueueAsyncTeardown(null, null, it, null) }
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
                micCapture = localMicRef
                localMicRef
            }

            val inVoipMode: () -> Boolean = {
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
            }
            val handleMonitorUnsafeActualRoute: () -> Unit = {
                mainHandler.post {
                    if (myGen != launchGeneration) return@post
                    val cur = settingsState.value
                    val needDisableMonitor = cur.sceneMode != SceneMode.RECORD_SEND && cur.localMonitorEnabled
                    if (!needDisableMonitor) return@post
                    scope.launch {
                        settingsStore.update { latest -> latest.copy(localMonitorEnabled = false) }
                    }
                    PhantomRuntimeHub.update {
                        it.copy(statusMessage = "检测到实际音频路由切至外放，已自动关闭实时耳返防啸叫")
                    }
                    updateNotification()
                }
            }
            val disableRemoteDubbingAndRestoreOriginal: (String, String?) -> Unit = { statusNotice, remoteErrNotice ->
                mainHandler.post {
                    if (myGen != launchGeneration) return@post
                    val cur = settingsState.value
                    if (!cur.remoteVoiceDubbingEnabled) return@post
                    remotePipeline?.flushPlayback()
                    val restoreSub = cur.remoteListenEnabled && !cur.remoteSubtitleOverlayEnabled
                    settingsState.value = cur.copy(
                        remoteVoiceDubbingEnabled = false,
                        remoteSubtitleOverlayEnabled = if (restoreSub) true else cur.remoteSubtitleOverlayEnabled,
                    )
                    scope.launch {
                        settingsStore.update { latest ->
                            latest.copy(
                                remoteVoiceDubbingEnabled = false,
                                remoteSubtitleOverlayEnabled = if (latest.remoteListenEnabled && !latest.remoteSubtitleOverlayEnabled) {
                                    true
                                } else {
                                    latest.remoteSubtitleOverlayEnabled
                                },
                            )
                        }
                    }
                    PhantomRuntimeHub.update {
                        it.copy(
                            statusMessage = statusNotice,
                            remoteLastError = remoteErrNotice ?: it.remoteLastError,
                        )
                    }
                    updateNotification()
                }
            }
            val handleRemoteUnsafeActualRoute: () -> Unit = {
                disableRemoteDubbingAndRestoreOriginal(
                    "检测到实际音频路由切至外放，已自动关闭翻译对方声音并恢复原声",
                    null,
                )
            }
            val handleRemoteDubbingUnavailable: (String) -> Unit = { errMsg ->
                disableRemoteDubbingAndRestoreOriginal(
                    "译文播报持续异常，已自动关闭翻译对方声音并恢复对方原声",
                    "译文播报失败（$errMsg），已恢复对方原声",
                )
            }
            val handleMonitorPlaybackError: (String) -> Unit = { errMsg ->
                mainHandler.post {
                    if (myGen != launchGeneration) return@post
                    val cur = settingsState.value
                    if (cur.sceneMode != SceneMode.RECORD_SEND && cur.localMonitorEnabled) {
                        scope.launch {
                            settingsStore.update { latest -> latest.copy(localMonitorEnabled = false) }
                        }
                        PhantomRuntimeHub.update {
                            it.copy(statusMessage = "实时耳返音轨异常（$errMsg），已自动关闭耳返")
                        }
                        updateNotification()
                    }
                }
            }
            val remotePipe = RemoteTranslationPipeline(
                scope = scope,
                settingsFlow = settingsState,
                isHeadsetConnected = { isHeadsetOutputConnected() },
                isCommunicationMode = inVoipMode,
                onUnsafePlaybackRoute = handleRemoteUnsafeActualRoute,
                onRemoteTtsPlaybackError = { errMsg ->
                    mainHandler.post {
                        if (myGen == launchGeneration) {
                            PhantomRuntimeHub.update { it.copy(remoteLastError = errMsg) }
                        }
                    }
                },
                onDubbingUnavailable = handleRemoteDubbingUnavailable,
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
                onInject24kWithLease = { pcm, lease -> host.sendInjectPcm24k(pcm, expectedGeneration = lease) },
                onClearQueueForLease = { host.clearInjectQueue() },
                onAwaitInjectDrain = { lease, timeoutMs -> host.awaitInjectDrain(lease, timeoutMs) },
                onStagedInjectComplete = { mainHandler.post { triggerInjectDoneHaptic() } },
                onMonitorUnsafeRoute = handleMonitorUnsafeActualRoute,
                onMonitorPlaybackError = handleMonitorPlaybackError,
            )
            pipeline = pipe
            lastTargetRecording = false
            lastTargetRecUid = 0
            lastTargetRecCount = 0
            pipe.start(mic?.frames ?: host.micFrames)
            remotePipe.start(host.remotePlaybackFrames)

            // B13：使用 StateFlow 单协程严格串行同步下行内录开关，并核验下发回执（修复 C04）
            remoteCaptureDesiredFlow.value =
                settingsState.value.sceneMode == SceneMode.TRANSLATE && settingsState.value.remoteListenEnabled
            remoteCaptureSyncJob?.cancel()
            remoteCaptureSyncJob = scope.launch(Dispatchers.IO) {
                remoteCaptureDesiredFlow.collect { want ->
                    if (bridgeHost === host && host.isAlive) {
                        val ok = host.setRemoteCaptureEnabled(want)
                        if (!ok && want && myGen == launchGeneration) {
                            if (activeMuteOriginalRemote && settingsState.value.remoteVoiceDubbingEnabled) {
                                mainHandler.post {
                                    if (myGen == launchGeneration && settingsState.value.remoteVoiceDubbingEnabled) {
                                        remotePipeline?.flushPlayback()
                                        val cur = settingsState.value
                                        val restoreSub = cur.remoteListenEnabled && !cur.remoteSubtitleOverlayEnabled
                                        settingsState.value = cur.copy(
                                            remoteVoiceDubbingEnabled = false,
                                            remoteSubtitleOverlayEnabled = if (restoreSub) true else cur.remoteSubtitleOverlayEnabled,
                                        )
                                        scope.launch {
                                            settingsStore.update {
                                                it.copy(
                                                    remoteVoiceDubbingEnabled = false,
                                                    remoteSubtitleOverlayEnabled = if (it.remoteListenEnabled && !it.remoteSubtitleOverlayEnabled) true else it.remoteSubtitleOverlayEnabled,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            PhantomRuntimeHub.update {
                                it.copy(remoteLastError = "听对方内录控制指令未送达音频桥，已自动恢复对方原声")
                            }
                        }
                    }
                }
            }

            // C04：音频桥认证通过后严格保持 STARTING，仅在子进程确认注入轨与必要麦就绪（state == "running"）后才进入 RUNNING；
            // 若 6 秒内未收到子进程业务就绪信号，直接报初始化超时并清理，绝不将 connecting/存活假报为 RUNNING！
            val bridgeReadyConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)
            fun promoteToRunningIfReady() {
                if (!bridgeReadyConfirmed.compareAndSet(false, true)) return
                if (myGen != launchGeneration || bridgeHost !== host) return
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
                        telemetry = snap.telemetry.copy(
                            state = "running",
                            bridgeUid = host.bridgeUid,
                        ),
                        statusMessage = "$sceneLabel · $modeTag 运行中（白名单 ${snap.activeTargetCount} 个应用）",
                    )
                }
                subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
                updateNotification()
                if (settingsState.value.floatingOverlayEnabled && !PhantomRuntimeHub.appInForeground.value) {
                    scope.launch {
                        delay(160)
                        if (myGen == launchGeneration && bridgeHost === host) {
                            syncFloatingOverlayVisibility()
                        }
                    }
                }
            }

            PhantomRuntimeHub.update { snap ->
                snap.copy(
                    runState = EngineRunState.STARTING,
                    bridgeBackendMode = host.backendMode,
                    telemetry = BridgeTelemetry(
                        state = "initializing",
                        bridgeUid = host.bridgeUid,
                    ),
                    statusMessage = "音频桥已认证，正在初始化虚拟音轨…",
                )
            }
            updateNotification()
            scope.launch {
                delay(6_000L)
                if (!bridgeReadyConfirmed.get() && myGen == launchGeneration && bridgeHost === host && !yieldedForCall) {
                    teardownBridgeAndPipeline(keepYieldState = false)
                    PhantomRuntimeHub.update {
                        it.copy(
                            runState = EngineRunState.ERROR,
                            statusMessage = "音频桥虚拟音轨初始化超时，请重试",
                        )
                    }
                    stopSelfSafely(keepErrorState = true)
                }
            }

            telemetryJob = scope.launch {
                host.telemetry.collectLatest { t ->
                    if (t.state != "running" && !bridgeReadyConfirmed.get()) {
                        return@collectLatest
                    }
                    if (t.state == "running") {
                        promoteToRunningIfReady()
                    }
                    val prevRec = lastTargetRecording
                    val prevUid = lastTargetRecUid
                    val prevCount = lastTargetRecCount
                    // R01：不仅比对布尔录音态，同时感知目标 UID 切换与录音应用数增减（如 A->B 或 1->2），实时下发防串台
                    if (t.targetRecording != prevRec ||
                        t.recordingTargetUid != prevUid ||
                        t.activeTargetRecCount != prevCount
                    ) {
                        lastTargetRecording = t.targetRecording
                        lastTargetRecUid = t.recordingTargetUid
                        lastTargetRecCount = t.activeTargetRecCount
                        pipe.onTargetRecordingChanged(
                            recording = t.targetRecording,
                            ambiguousMultipleTargets = t.activeTargetRecCount > 1,
                            targetUid = t.recordingTargetUid,
                        )
                    }
                    if (t.state == "running" &&
                        t.policyRev >= pendingRemotePolicyRev &&
                        !t.remoteCaptureReady &&
                        remoteCaptureDesiredFlow.value
                    ) {
                        // M03：仅在当前需要下行捕获且子端确认建轨不可用时置空已确认轨道集，避免无关设置变化反复触发 Mix 2 重建
                        activeRemoteCaptureTracks = emptySet()
                    }
                    // A02/P0 防静音黑洞与防重音：仅核对已追平当前策略版本（t.policyRev >= pendingRemotePolicyRev）的遥测，
                    // 既防止在途旧遥测误关用户刚开的配音，又确保子进程真实降级回退时立刻同步关闭并恢复字幕
                    if (t.state == "running" &&
                        t.policyRev >= pendingRemotePolicyRev &&
                        (!t.remoteCaptureReady || !t.muteOriginalActive) &&
                        activeMuteOriginalRemote &&
                        settingsState.value.remoteVoiceDubbingEnabled
                    ) {
                        activeMuteOriginalRemote = t.muteOriginalActive
                        remotePipeline?.flushPlayback()
                        val cur = settingsState.value
                        val restoreSub = cur.remoteListenEnabled && !cur.remoteSubtitleOverlayEnabled
                        settingsState.value = cur.copy(
                            remoteVoiceDubbingEnabled = false,
                            remoteSubtitleOverlayEnabled = if (restoreSub) true else cur.remoteSubtitleOverlayEnabled,
                        )
                        scope.launch {
                            settingsStore.update {
                                it.copy(
                                    remoteVoiceDubbingEnabled = false,
                                    remoteSubtitleOverlayEnabled = if (it.remoteListenEnabled && !it.remoteSubtitleOverlayEnabled) true else it.remoteSubtitleOverlayEnabled,
                                )
                            }
                        }
                    }
                    PhantomRuntimeHub.update { snap ->
                        val remoteActiveRequested = snap.sceneMode == SceneMode.TRANSLATE && snap.remoteListenEnabled
                        val remoteUnavailableHint = when {
                            !remoteActiveRequested -> ""
                            t.state == "running" && !t.remoteCaptureReady && snap.remoteLastError.isBlank() ->
                                "目标应用音频回环捕获不可用（已保留对方原声，上行变声/翻译仍正常运行）"
                            t.remoteCaptureReady && snap.remoteLastError.startsWith("目标应用音频回环捕获不可用") -> ""
                            else -> snap.remoteLastError
                        }
                        snap.copy(
                            runState = if (yieldedForCall) EngineRunState.YIELDED_FOR_CELLULAR_CALL else EngineRunState.RUNNING,
                            bridgeBackendMode = host.backendMode,
                            remoteLastError = remoteUnavailableHint,
                            telemetry = snap.telemetry.copy(
                                state = t.state,
                                micDevice = if (host.capturesMicInChild) t.micDevice else snap.telemetry.micDevice,
                                silenced = if (host.capturesMicInChild) t.silenced else snap.telemetry.silenced,
                                micRms = if (host.capturesMicInChild) t.micRms else snap.telemetry.micRms,
                                trackDevice = t.trackDevice,
                                queueMs = t.queueMs,
                                targetRecording = t.targetRecording,
                                recordingTargetUid = t.recordingTargetUid,
                                activeTargetRecCount = t.activeTargetRecCount,
                                targetRecDevice = t.targetRecDevice,
                                remoteCaptureReady = t.remoteCaptureReady,
                                muteOriginalActive = t.muteOriginalActive,
                                policyRev = t.policyRev,
                                bridgeUid = t.bridgeUid,
                                error = t.error,
                            ),
                            statusMessage = if (yieldedForCall) {
                                "蜂窝通话优先：已暂停并释放通道"
                            } else {
                                val sceneLabel = when (snap.sceneMode) {
                                    SceneMode.RECORD_SEND -> "录音发送"
                                    SceneMode.TRANSLATE -> "实时翻译"
                                    SceneMode.REALTIME_CHAT -> "实时对话"
                                }
                                val modeTag = if (host.backendMode == BridgeBackendMode.SHIZUKU) "Shizuku" else "Root"
                                "$sceneLabel · $modeTag 运行中（白名单 ${snap.activeTargetCount} 个应用）"
                            },
                        )
                    }
                    overlayController?.render(PhantomRuntimeHub.snapshot.value)
                    subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
                    updateNotification()
                }
            }

            // B15：若握手期间用户变更了白名单或后端模式，重建整桥；若仅变更下行轨或静音原声，原地热更新 Mix 2 零打断 Mix 1
            val latestNow = settingsState.value
            val latestNowTracks = latestNow.effectiveRemoteCaptureTracks()
            val latestNowMute = HeadsetAudioGuard.shouldMuteOriginalRemote(latestNow, lastHeadsetConnected)
            if (myGen == launchGeneration && !yieldedForCall) {
                if (latestNow.targetPackages != activeTargetSignature ||
                    latestNow.bridgeBackendMode != activeBackendMode
                ) {
                    scope.launch {
                        delay(200L)
                        if (myGen == launchGeneration && userWantsRunning && !yieldedForCall) {
                            launchBridgeAndPipeline(settingsState.value)
                        }
                    }
                } else if (latestNowTracks != activeRemoteCaptureTracks || latestNowMute != activeMuteOriginalRemote) {
                    scheduleRemotePolicyReconfig(delayMs = 0L)
                }
            }

            if (mic != null) {
                micTelemetryJob = scope.launch {
                    mic.telemetry.collectLatest { m ->
                        PhantomRuntimeHub.update { snap ->
                            snap.copy(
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
                    updateNotification()
                }
            }

            remoteMetricsJob = scope.launch {
                remotePipe.metrics.collectLatest { rm ->
                    PhantomRuntimeHub.update { snap ->
                        val preservedErr = if (rm.lastError.isBlank() &&
                            snap.remoteLastError.startsWith("目标应用音频回环捕获不可用") &&
                            !snap.telemetry.remoteCaptureReady
                        ) {
                            snap.remoteLastError
                        } else {
                            rm.lastError
                        }
                        snap.copy(
                            remoteListeningActive = rm.listeningActive,
                            remoteSourceSubtitle = rm.sourceSubtitle,
                            remoteTranslatedSubtitle = rm.translatedSubtitle,
                            remoteLastError = preservedErr,
                            remoteSubtitleEventSeq = rm.subtitleEventSeq,
                        )
                    }
                    subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
                }
            }
        }
    }

    private fun enterCallYieldState() {
        if (yieldedForCall && bridgeHost == null && bridgeLaunchJob?.isActive != true) return
        yieldedForCall = true
        ++launchGeneration
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = null
        teardownBridgeAndPipeline(keepYieldState = true)
        // B05/M05：退让时清空已失效的管线缓存指标与音频桥遥测，并在锁内原子同步 teardownPending 状态
        synchronized(teardownLock) {
            val tearingDown = pendingTeardownJob?.isActive == true
            PhantomRuntimeHub.update {
                it.copy(
                    runState = EngineRunState.YIELDED_FOR_CELLULAR_CALL,
                    teardownPending = tearingDown,
                    remoteListeningActive = false,
                    remoteSourceSubtitle = "",
                    remoteTranslatedSubtitle = "",
                    remoteLastError = "",
                    telemetry = BridgeTelemetry(),
                    metrics = PipelineMetrics(),
                    statusMessage = if (tearingDown) {
                        "检测到蜂窝通话，正在释放音频通道…"
                    } else {
                        "检测到蜂窝通话，已自动暂停并彻底释放音频通道"
                    },
                )
            }
        }
        overlayController?.render(PhantomRuntimeHub.snapshot.value)
        subtitleOverlayController?.update(PhantomRuntimeHub.snapshot.value)
        updateNotification()
    }

    private fun resumeFromCallYieldIfIdle() {
        if (!yieldedForCall || !userWantsRunning) return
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
                        val inCall = state != TelephonyManager.CALL_STATE_IDLE
                        telephonyCallActive = inCall
                        if (inCall) {
                            if (userWantsRunning) {
                                enterCallYieldState()
                            }
                        } else {
                            mainHandler.postDelayed({ resumeFromCallYieldIfIdle() }, 1200)
                        }
                    }
                }
                tm.registerTelephonyCallback(mainExecutor, cb)
                telephonyCallback = cb
            }
        }
        // 兜底轮询 AudioManager.mode（即使未授 READ_PHONE_STATE 也能检测蜂窝通话并退让，覆盖握手期）
        callMonitorJob = scope.launch {
            while (true) {
                delay(500)
                val active = isCellularCallActive()
                val engineBusy = bridgeHost != null || bridgeLaunchJob?.isActive == true
                if (active && !yieldedForCall && userWantsRunning && engineBusy) {
                    enterCallYieldState()
                } else if (!active && yieldedForCall) {
                    delay(1000)
                    resumeFromCallYieldIfIdle()
                }
            }
        }
    }

    private fun isCellularCallActive(): Boolean {
        if (telephonyCallActive) return true
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_CALL_SCREENING ||
            mode == AudioManager.MODE_CALL_REDIRECT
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

    private fun refreshHeadsetStateNow(): Boolean {
        val connected = isHeadsetOutputConnected()
        lastHeadsetConnected = connected
        headsetConnectedState.value = connected
        PhantomRuntimeHub.update { it.copy(headsetConnected = connected) }
        return connected
    }

    private fun syncHeadsetState() {
        val connected = refreshHeadsetStateNow()
        if (connected) {
            // 蓝牙 A2DP ↔ SCO 切轨或短暂重连恢复时取消误判，绝不误关耳返与翻译对方声音
            headsetDisconnectGuardJob?.cancel()
            headsetDisconnectGuardJob = null
            // P0 防重音：耳机重连后若静音原声态与实际 Mix 2 不一致，防抖托管单协程原地热更新 Mix 2（不打断 Mix 1）
            val cur = settingsState.value
            val wantMute = HeadsetAudioGuard.shouldMuteOriginalRemote(cur, headsetConnected = true)
            if (bridgeHost != null && !yieldedForCall && wantMute != activeMuteOriginalRemote) {
                headsetReconnectJob?.cancel()
                val myGen = launchGeneration
                headsetReconnectJob = scope.launch {
                    delay(250L)
                    if (myGen != launchGeneration || yieldedForCall || !userWantsRunning) return@launch
                    val latest = settingsState.value
                    val latestMute = HeadsetAudioGuard.shouldMuteOriginalRemote(latest, refreshHeadsetStateNow())
                    if (bridgeHost != null && latestMute != activeMuteOriginalRemote) {
                        scheduleRemotePolicyReconfig(delayMs = 0L)
                    }
                }
            }
            return
        }
        headsetReconnectJob?.cancel()
        headsetReconnectJob = null
        // 拔掉有线/USB/蓝牙耳机瞬间 0ms 立即清空本地耳返与译文播放缓冲防外放泄音，
        // 再经 800ms 二次确认真实断开后持久化关闭开关并恢复原声（防蓝牙 A2DP↔SCO 瞬态切轨误关）。
        val monitorNeedsReset = settingsState.value.localMonitorEnabled &&
            settingsState.value.sceneMode != SceneMode.RECORD_SEND
        val dubbingNeedsReset = settingsState.value.remoteVoiceDubbingEnabled
        if (monitorNeedsReset) pipeline?.flushMonitor()
        if (dubbingNeedsReset) remotePipeline?.flushPlayback()
        if ((monitorNeedsReset || dubbingNeedsReset) && headsetDisconnectGuardJob?.isActive != true) {
            headsetDisconnectGuardJob = scope.launch {
                delay(800L)
                if (refreshHeadsetStateNow()) return@launch
                val curSettings = settingsState.value
                val curMonitorReset = curSettings.localMonitorEnabled && curSettings.sceneMode != SceneMode.RECORD_SEND
                val curDubbingReset = curSettings.remoteVoiceDubbingEnabled
                if (!curMonitorReset && !curDubbingReset) return@launch
                if (curMonitorReset) pipeline?.flushMonitor()
                if (curDubbingReset) remotePipeline?.flushPlayback()
                settingsStore.update { cur -> HeadsetAudioGuard.sanitizeSettings(cur, headsetConnected = false) }
                val tip = when {
                    curMonitorReset && curDubbingReset -> "检测到耳机已断开，已自动关闭耳返与翻译对方声音并恢复原声"
                    curDubbingReset -> "检测到耳机已断开，已自动关闭翻译对方声音并恢复原声"
                    else -> "检测到耳机已断开，已自动关闭耳返防啸叫"
                }
                PhantomRuntimeHub.update {
                    it.copy(statusMessage = tip)
                }
                updateNotification()
            }
        }
    }

    private fun isHeadsetOutputConnected(): Boolean = HeadsetAudioGuard.isHeadsetOutputConnected(audioManager)

    private fun teardownBridgeAndPipeline(keepYieldState: Boolean) {
        remoteCaptureSyncJob?.cancel()
        remoteCaptureSyncJob = null
        remotePolicyReconfigJob?.cancel()
        remotePolicyReconfigJob = null
        headsetReconnectJob?.cancel()
        headsetReconnectJob = null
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
        userWantsRunning = false
        ++launchGeneration
        val gen = ++stopGeneration
        lastNotificationKey = ""
        mainHandler.removeCallbacksAndMessages(null)
        startInitJob?.cancel()
        startInitJob = null
        bridgeLaunchJob?.cancel()
        bridgeLaunchJob = null
        headsetDisconnectGuardJob?.cancel()
        headsetDisconnectGuardJob = null
        teardownBridgeAndPipeline(keepYieldState = false)
        val currentHeadset = refreshHeadsetStateNow()
        // 停止引擎时自动复位耳返、字幕锁定以及无耳机时的翻译对方声音，防止下次启动外放啸叫
        val needResetMonitor = settingsState.value.localMonitorEnabled
        val needResetLock = !settingsState.value.subtitleOverlayTouchLocked
        val needResetDubbing = !currentHeadset && settingsState.value.remoteVoiceDubbingEnabled
        if (needResetMonitor || needResetLock || needResetDubbing) {
            val cleaned = HeadsetAudioGuard.sanitizeSettings(
                settingsState.value.copy(
                    localMonitorEnabled = false,
                    subtitleOverlayTouchLocked = true,
                ),
                headsetConnected = currentHeadset,
            )
            settingsState.value = cleaned
            val store = settingsStore
            teardownScope.launch {
                runCatching {
                    store.update { cur ->
                        HeadsetAudioGuard.sanitizeSettings(
                            cur.copy(
                                localMonitorEnabled = false,
                                subtitleOverlayTouchLocked = true,
                            ),
                            headsetConnected = currentHeadset,
                        )
                    }
                }
            }
        }
        if (!keepErrorState) {
            // M05：在 teardownLock 临界区内原子读取 pendingTeardownJob 并发布 STOPPED 快照，
            // 与 enqueueAsyncTeardown finally 严格串行，彻底消除旧 tearingDown=true 覆盖已完成 false 的交错！
            synchronized(teardownLock) {
                val tearingDown = pendingTeardownJob?.isActive == true
                PhantomRuntimeHub.update {
                    RuntimeSnapshot(
                        runState = EngineRunState.STOPPED,
                        teardownPending = tearingDown,
                        sceneMode = settingsState.value.sceneMode,
                        mode = settingsState.value.voiceMode,
                        speakerId = settingsState.value.speakerId,
                        customVoices = settingsState.value.customVoices,
                        translationEngine = settingsState.value.translationEngine,
                        liveInterpret2PreserveTimbre = !settingsState.value.liveInterpret2.denoise,
                        translationSourceLang = settingsState.value.translationSourceLang,
                        translationTargetLang = settingsState.value.translationTargetLang,
                        recordTranslateEnabled = settingsState.value.recordTranslateEnabled,
                        recordTargetLang = settingsState.value.recordTargetLang,
                        remoteSourceLang = settingsState.value.remoteSourceLang,
                        remoteTargetLang = settingsState.value.remoteTargetLang,
                        remoteListenEnabled = settingsState.value.remoteListenEnabled,
                        remoteVoiceDubbingEnabled = settingsState.value.remoteVoiceDubbingEnabled,
                        remoteSubtitleOverlayEnabled = settingsState.value.remoteSubtitleOverlayEnabled,
                        subtitleOverlayTouchLocked = settingsState.value.subtitleOverlayTouchLocked,
                        overlayEdgeGravityEnabled = settingsState.value.overlayEdgeGravityEnabled,
                        overlayTapSoundEnabled = settingsState.value.overlayTapSoundEnabled,
                        headsetConnected = currentHeadset,
                        bridgeBackendMode = settingsState.value.bridgeBackendMode,
                        statusMessage = if (tearingDown) "正在注销通道并停止…" else "已停止（AudioPolicy 已注销）",
                    )
                }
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
        LiveUpdateNotificationHelper.ensureChannels(this)
    }

    private fun buildNotification(text: String, forceStarting: Boolean = false): Notification {
        val rawSnap = PhantomRuntimeHub.snapshot.value
        val snap = if (forceStarting &&
            (rawSnap.runState == EngineRunState.STOPPED || rawSnap.runState == EngineRunState.ERROR)
        ) {
            rawSnap.copy(runState = EngineRunState.STARTING)
        } else {
            rawSnap
        }
        val spec = LiveUpdateNotificationHelper.resolveSpec(snap, fallbackText = text)
        return LiveUpdateNotificationHelper.buildNotification(
            context = this,
            spec = spec,
            liveUpdateEnabled = settingsState.value.liveUpdateNotificationEnabled,
        )
    }

    private fun startForegroundCompat(text: String) {
        lastNotificationKey = ""
        startForeground(
            NOTIFICATION_ID,
            buildNotification(text, forceStarting = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }

    private fun updateNotification() {
        if (!foregroundActive) return
        val snap = PhantomRuntimeHub.snapshot.value
        val liveEnabled = settingsState.value.liveUpdateNotificationEnabled
        val spec = LiveUpdateNotificationHelper.resolveSpec(snap, fallbackText = snap.statusMessage)
        val key = "$liveEnabled|${spec.dedupKey}"
        if (key == lastNotificationKey) return
        lastNotificationKey = key
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            NOTIFICATION_ID,
            LiveUpdateNotificationHelper.buildNotification(
                context = this,
                spec = spec,
                liveUpdateEnabled = liveEnabled,
            ),
        )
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
        synchronized(teardownLock) {
            val tearingDown = pendingTeardownJob?.isActive == true
            PhantomRuntimeHub.update { snap ->
                if (snap.runState != EngineRunState.ERROR && snap.runState != EngineRunState.STOPPED) {
                    snap.copy(
                        runState = EngineRunState.STOPPED,
                        teardownPending = tearingDown,
                        remoteListeningActive = false,
                        metrics = com.phantomvoice.app.engine.PipelineMetrics(),
                        statusMessage = if (tearingDown) "正在注销通道并停止…" else "已停止（AudioPolicy 已注销）",
                    )
                } else {
                    snap
                }
            }
        }
        subtitleOverlayController?.hide()
        overlayController?.hide()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        // 进程级后台异步清理与串行起桥协调器：主线程关闭 0ms 阻塞，快速重启/切后端时严格等旧握手与旧清理完全结束再拉起新桥
        private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val teardownLock = Any()
        @Volatile
        private var pendingTeardownJob: Job? = null
        @Volatile
        private var pendingStartJob: Job? = null

        private fun enqueueSerializedBridgeStart(
            cancelledBeforeStart: java.util.concurrent.atomic.AtomicBoolean,
            resultDeferred: kotlinx.coroutines.CompletableDeferred<Result<AudioBridgeHost>>,
            starter: () -> Result<AudioBridgeHost>,
        ) {
            synchronized(teardownLock) {
                val prevStart = pendingStartJob
                lateinit var currentStart: Job
                currentStart = teardownScope.launch {
                    try {
                        prevStart?.join()
                        awaitPendingTeardown()
                        if (cancelledBeforeStart.get() || resultDeferred.isCancelled) {
                            resultDeferred.cancel()
                            return@launch
                        }
                        val res = starter()
                        if (cancelledBeforeStart.get() || !resultDeferred.complete(res)) {
                            res.getOrNull()?.let { orphan ->
                                enqueueAsyncTeardown(null, null, null, orphan)
                            }
                        }
                    } catch (t: Throwable) {
                        resultDeferred.completeExceptionally(t)
                    } finally {
                        synchronized(teardownLock) {
                            if (pendingStartJob === currentStart) {
                                pendingStartJob = null
                            }
                        }
                    }
                }
                pendingStartJob = currentStart
            }
        }

        private fun isTeardownInProgress(): Boolean =
            synchronized(teardownLock) { pendingTeardownJob?.isActive == true }

        private fun enqueueAsyncTeardown(
            pipe: VoiceChangerPipeline?,
            remotePipe: RemoteTranslationPipeline?,
            mic: HostMicCapture?,
            host: AudioBridgeHost?,
        ) {
            synchronized(teardownLock) {
                val prev = pendingTeardownJob
                PhantomRuntimeHub.update { it.copy(teardownPending = true) }
                lateinit var currentJob: Job
                currentJob = teardownScope.launch {
                    try {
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
                    } finally {
                        synchronized(teardownLock) {
                            if (pendingTeardownJob === currentJob) {
                                pendingTeardownJob = null
                                PhantomRuntimeHub.update { snap ->
                                    snap.copy(
                                        teardownPending = false,
                                        statusMessage = when (snap.runState) {
                                            EngineRunState.STOPPED -> "已停止（AudioPolicy 已注销）"
                                            EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "检测到蜂窝通话，已自动暂停并彻底释放音频通道"
                                            else -> snap.statusMessage
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                pendingTeardownJob = currentJob
            }
        }

        private suspend fun awaitPendingTeardown() {
            while (true) {
                val job = synchronized(teardownLock) { pendingTeardownJob } ?: return
                if (!job.isActive) return
                job.join()
            }
        }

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
        const val ACTION_REARM_STAGED = "com.phantomvoice.app.action.REARM_STAGED"
        const val ACTION_CLEAR_STAGED = "com.phantomvoice.app.action.CLEAR_STAGED"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SCENE_MODE = "extra_scene_mode"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_EXPECTED_REQ_SEQ = "extra_expected_req_seq"
        const val EXTRA_REQUEST_TOKEN = "extra_request_token"
        const val EXTRA_SPEAKER_ID = "extra_speaker_id"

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

        fun cancelRecordClip(context: Context, expectedReqSeq: Long = 0L, expectedRequestToken: String = "") {
            val intent = Intent(context, VoiceChangerService::class.java)
                .setAction(ACTION_RECORD_CANCEL)
            if (expectedReqSeq > 0L) {
                intent.putExtra(EXTRA_EXPECTED_REQ_SEQ, expectedReqSeq)
            }
            if (expectedRequestToken.isNotBlank()) {
                intent.putExtra(EXTRA_REQUEST_TOKEN, expectedRequestToken)
            }
            runCatching { context.startService(intent) }
        }

        fun synthesizeTextClip(
            context: Context,
            text: String,
            requestToken: String = "",
            speakerId: String? = null,
        ) {
            val intent = Intent(context, VoiceChangerService::class.java)
                .setAction(ACTION_SYNTHESIZE_TEXT)
                .putExtra(EXTRA_TEXT, text)
            if (requestToken.isNotBlank()) {
                intent.putExtra(EXTRA_REQUEST_TOKEN, requestToken)
            }
            if (!speakerId.isNullOrBlank()) {
                intent.putExtra(EXTRA_SPEAKER_ID, speakerId.trim())
            }
            runCatching { context.startService(intent) }
        }

        fun previewStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_PREVIEW_STAGED)) }
        }

        fun rearmStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_REARM_STAGED)) }
        }

        fun clearStagedClip(context: Context) {
            runCatching { context.startService(Intent(context, VoiceChangerService::class.java).setAction(ACTION_CLEAR_STAGED)) }
        }

        internal fun resolveOrbSubtitleToggle(cur: PhantomSettings): Triple<Boolean, Boolean, Boolean> {
            if (!cur.remoteListenEnabled) {
                return Triple(true, true, cur.subtitleOverlayTouchLocked)
            }
            if (cur.remoteVoiceDubbingEnabled) {
                val nextOverlay = !cur.remoteSubtitleOverlayEnabled
                val nextLocked = if (!nextOverlay) true else cur.subtitleOverlayTouchLocked
                return Triple(true, nextOverlay, nextLocked)
            }
            return if (cur.remoteSubtitleOverlayEnabled) {
                Triple(false, true, true)
            } else {
                Triple(true, true, cur.subtitleOverlayTouchLocked)
            }
        }
    }
}
