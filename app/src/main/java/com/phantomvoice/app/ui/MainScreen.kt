package com.phantomvoice.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.phantomvoice.app.R
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.overlay.OverlayTextInputActivity
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.service.StartBlockerAction
import com.phantomvoice.app.service.StartBlockerSettingsSection
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private object VoiceLogoCache {
    @Volatile
    private var cached: ImageBitmap? = null

    fun peek(): ImageBitmap? = cached

    fun getOrLoad(context: Context): ImageBitmap? {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: runCatching {
                val res = context.applicationContext.resources
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeResource(res, R.drawable.voice_logo, opts)
                var sample = 1
                while (opts.outWidth / (sample * 2) >= 288 && opts.outHeight / (sample * 2) >= 288) {
                    sample *= 2
                }
                val raw = BitmapFactory.decodeResource(
                    res,
                    R.drawable.voice_logo,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@runCatching null
                val scaled = if (raw.width > 512) raw.scale(288, 288) else raw
                scaled.asImageBitmap()
            }.getOrNull().also { cached = it }
        }
    }
}


@Composable
fun PhantomMainScreen(
    viewModel: PhantomViewModel,
    onStartEngineWithPermissions: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val settings by viewModel.settings.collectAsState()
    val settingsCorrupted by viewModel.settingsCorrupted.collectAsState()
    val runtime by viewModel.runtimeUi.collectAsState()
    val headsetConnected by viewModel.headsetConnected.collectAsState()
    val shizukuStatus by viewModel.shizukuStatus.collectAsState()
    val startBlocker by viewModel.startBlocker.collectAsState()
    val mcpRuntime by viewModel.mcpRuntime.collectAsState()
    val apps by viewModel.installedApps.collectAsState()
    val appsLoading by viewModel.appsLoading.collectAsState()
    val previewStatus by viewModel.previewStatus.collectAsState()
    val previewBusy by viewModel.previewBusy.collectAsState()
    val translationTestStatus by viewModel.translationTestStatus.collectAsState()
    val translationTestBusy by viewModel.translationTestBusy.collectAsState()
    val liveInterpret2TestStatus by viewModel.liveInterpret2TestStatus.collectAsState()
    val liveInterpret2TestBusy by viewModel.liveInterpret2TestBusy.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showManual by remember { mutableStateOf(false) }
    var showVoicePicker by remember { mutableStateOf(false) }
    var showRemoteListenSheet by remember { mutableStateOf(false) }
    var languagePickerKind by remember { mutableStateOf<LanguagePickerKind?>(null) }
    var lastLanguagePickerKind by remember { mutableStateOf(LanguagePickerKind.MY_SOURCE) }
    if (languagePickerKind != null) {
        lastLanguagePickerKind = languagePickerKind!!
    }
    var settingsFocusTarget by remember { mutableStateOf(SettingsFocusTarget.NONE) }
    var settingsFocusNonce by remember { mutableIntStateOf(0) }
    var hasOverlayPerm by remember { mutableStateOf(viewModel.hasOverlayPermission()) }
    var hasBatteryWhitelist by remember { mutableStateOf(viewModel.isIgnoringBatteryOptimizations()) }
    var toastTipVisible by remember { mutableStateOf(false) }
    var toastTipText by remember { mutableStateOf("") }
    var toastTipIsWarn by remember { mutableStateOf(false) }
    var toastTipNonce by remember { mutableIntStateOf(0) }

    fun showTransientTip(msg: String?) {
        if (msg.isNullOrBlank()) {
            toastTipVisible = false
        } else {
            toastTipText = msg
            toastTipIsWarn = msg.contains("禁止") ||
                msg.contains("需佩戴耳机") ||
                msg.contains("请先佩戴耳机") ||
                msg.contains("请先切到") ||
                msg.contains("后可调整") ||
                msg.contains("引擎运行中") ||
                msg.contains("未授予") ||
                msg.contains("无法打开") ||
                msg.contains("冲突") ||
                msg.contains("已存在") ||
                msg.contains("失败") ||
                msg.contains("请填写")
            toastTipVisible = true
            toastTipNonce++
        }
    }

    LaunchedEffect(toastTipNonce) {
        if (toastTipVisible) {
            delay(2300L)
            toastTipVisible = false
        }
    }

    // 三页保活 + 纯 GPU graphicsLayer 满帧切换状态
    var prevTab by remember { mutableIntStateOf(0) }
    var slideDirection by remember { mutableFloatStateOf(1f) }
    var secondaryTabsWarmed by remember { mutableStateOf(false) }
    val tabTransition = remember { Animatable(1f) }
    val uiScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        delay(120)
        secondaryTabsWarmed = true
    }

    fun dismissInputFocus() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    fun switchTab(target: Int) {
        if (target == selectedTab) return
        dismissInputFocus()
        if (target != 2) settingsFocusTarget = SettingsFocusTarget.NONE
        prevTab = selectedTab
        slideDirection = if (target > selectedTab) 1f else -1f
        selectedTab = target
        uiScope.launch {
            tabTransition.snapTo(0f)
            tabTransition.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 250, easing = EditorialEaseOut),
            )
            if (selectedTab == target) {
                prevTab = target
            }
        }
    }

    fun openSettingsSection(section: SettingsFocusTarget) {
        settingsFocusTarget = section
        settingsFocusNonce++
        switchTab(2)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasOverlayPerm = viewModel.hasOverlayPermission()
        hasBatteryWhitelist = viewModel.isIgnoringBatteryOptimizations()
        viewModel.refreshShizukuStatus()
        viewModel.syncMcpKeepAliveAnchorIfNeeded(hasOverlayPerm)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        dismissInputFocus()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PaperBg),
    ) {
        PaperGrainBackdrop(modifier = Modifier.fillMaxSize())

        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                EditorialPageMasthead(
                    selectedTab = selectedTab,
                    runtime = runtime,
                    localMonitorOn = settings.localMonitorEnabled,
                    monitorBlockedBySpeaker = !HeadsetAudioGuard.canEnableMonitor(settings.sceneMode, headsetConnected),
                    appsLoading = appsLoading,
                    onToggleMonitor = {
                        showTransientTip(viewModel.toggleLocalMonitor())
                    },
                    onRefreshApps = { viewModel.refreshInstalledApps() },
                )
            },
            bottomBar = {
                EditorialBottomBar(
                    selectedTab = selectedTab,
                    selectedAppCount = settings.targetPackages.size,
                    onSelectTab = { tab -> switchTab(tab) },
                )
            },
        ) { padding ->
            // 三页保活容器：切换时零销毁重建、零主线程解码，纯 GPU graphicsLayer 平移淡入（稳跑满帧 120fps）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding),
            ) {
                fun Modifier.tabLayerMotion(tabIdx: Int): Modifier = this
                    .fillMaxSize()
                    .zIndex(
                        when {
                            tabIdx == selectedTab -> 2f
                            tabIdx == prevTab -> 1f
                            else -> 0f
                        },
                    )
                    .graphicsLayer {
                        val p = tabTransition.value
                        val isCurrent = tabIdx == selectedTab
                        val isOutgoing = tabIdx == prevTab && prevTab != selectedTab && p < 0.999f
                        when {
                            isCurrent -> {
                                alpha = p
                                translationX = slideDirection * size.width * 0.10f * (1f - p)
                            }
                            isOutgoing -> {
                                alpha = (1f - p * 1.25f).coerceIn(0f, 1f)
                                translationX = -slideDirection * size.width * 0.05f * p
                            }
                            else -> {
                                alpha = 0f
                                translationX = size.width * 3f
                            }
                        }
                    }

                Box(modifier = Modifier.tabLayerMotion(0)) {
                    ConsoleTab(
                        settings = settings,
                        runtime = runtime,
                        headsetConnected = headsetConnected,
                        isTabVisible = selectedTab == 0,
                        onStart = { onStartEngineWithPermissions() },
                        onStop = { viewModel.stopEngine() },
                        onSelectSceneMode = { viewModel.selectSceneMode(it) },
                        onSelectMode = { viewModel.selectMode(it) },
                        onOpenVoicePicker = {
                            viewModel.stopTtsPreview(clearStatus = true)
                            showVoicePicker = true
                        },
                        onOpenRemoteListenSheet = { showRemoteListenSheet = true },
                        onPickSourceLang = { languagePickerKind = LanguagePickerKind.MY_SOURCE },
                        onPickTargetLang = { languagePickerKind = LanguagePickerKind.MY_TARGET },
                        onPickRecordTargetLang = { languagePickerKind = LanguagePickerKind.RECORD_TARGET },
                        onSwapLanguages = { viewModel.swapTranslationLanguages() },
                        onStartRecordClip = { viewModel.startRecordClip() },
                        onFinishRecordClip = { viewModel.finishRecordClip() },
                        onCancelRecordClip = { viewModel.cancelRecordClip() },
                        onPreviewStagedClip = { viewModel.previewStagedClip() },
                        onRearmStagedClip = { viewModel.rearmStagedClip() },
                        onClearStagedClip = { viewModel.clearStagedClip() },
                        onGoApps = { switchTab(1) },
                        onGoDoubaoSettings = { openSettingsSection(SettingsFocusTarget.DOUBAO_API) },
                        onGoTranslationSettings = { openSettingsSection(SettingsFocusTarget.TRANSLATION_ENGINE) },
                        onGoDiagnostics = { openSettingsSection(SettingsFocusTarget.DIAGNOSTICS) },
                    )
                }

                if (secondaryTabsWarmed || selectedTab == 1 || prevTab == 1) {
                    Box(modifier = Modifier.tabLayerMotion(1)) {
                        TargetAppsTab(
                            apps = apps,
                            loading = appsLoading,
                            selectedPackages = settings.targetPackages,
                            onTogglePackage = { viewModel.toggleTargetPackage(it) },
                        )
                    }
                }

                if (secondaryTabsWarmed || selectedTab == 2 || prevTab == 2) {
                    Box(modifier = Modifier.tabLayerMotion(2)) {
                        SettingsTab(
                            settings = settings,
                            settingsCorrupted = settingsCorrupted,
                            isTabVisible = selectedTab == 2,
                            runtime = runtime,
                            micRmsFlow = viewModel.micRmsFlow,
                            shizukuStatus = shizukuStatus,
                            mcpRuntime = mcpRuntime,
                            previewStatus = previewStatus,
                            previewBusy = previewBusy,
                            translationTestStatus = translationTestStatus,
                            translationTestBusy = translationTestBusy,
                            liveInterpret2TestStatus = liveInterpret2TestStatus,
                            liveInterpret2TestBusy = liveInterpret2TestBusy,
                            hasOverlayPermission = hasOverlayPerm,
                            hasBatteryWhitelist = hasBatteryWhitelist,
                            focusTarget = settingsFocusTarget,
                            focusRequestNonce = settingsFocusNonce,
                            onUpdate = { viewModel.updateSettings(it) },
                            onResetCorruptedSettings = {
                                viewModel.resetCorruptedSettings { ok ->
                                    showTransientTip(
                                        if (ok) "已恢复默认干净配置，可重新填写设置" else "恢复默认配置失败，请重试",
                                    )
                                }
                            },
                            onSwitchBackendMode = { mode ->
                                viewModel.switchBridgeBackendMode(mode) { tip -> showTransientTip(tip) }
                            },
                            onRequestShizuku = { viewModel.requestShizukuPermission() },
                            onOpenShizuku = {
                                if (!viewModel.openShizukuApp()) {
                                    showTransientTip("无法打开 Shizuku，请手动启动")
                                }
                            },
                            onRefreshShizuku = { viewModel.refreshShizukuStatus() },
                            onToggleMcp = { viewModel.setMcpServerEnabled(it) },
                            onRegenerateMcpToken = { viewModel.regenerateMcpToken() },
                            onUpdateMcpPort = { viewModel.updateMcpPort(it) },
                            onTestPreview = { key -> viewModel.testTtsPreview(apiKeyOverride = key) },
                            onTestTranslation = { key, model ->
                                viewModel.testTranslationConnection(apiKeyOverride = key, modelOverride = model)
                            },
                            onTestLiveInterpret2 = { astKey, asrKey ->
                                viewModel.testLiveInterpret2Connection(
                                    apiKeyOverride = astKey,
                                    asrApiKeyOverride = asrKey,
                                )
                            },
                            onOpenManual = {
                                dismissInputFocus()
                                showManual = true
                            },
                        )
                    }
                }
            }
        }

        // 底部暖纸音色选择抽屉（69 款豆包 3.0 内置 + 永久自定义音色管理 + 内嵌试听）
        VoicePickerSheetOverlay(
            visible = showVoicePicker,
            selectedSpeakerId = settings.speakerId,
            customVoices = settings.customVoices,
            previewStatus = previewStatus,
            previewBusy = previewBusy,
            onSelectVoice = { id ->
                viewModel.stopTtsPreview(clearStatus = true)
                viewModel.updateSettings { it.copy(speakerId = id) }
            },
            onSaveCustomVoice = { origId, name, speakerId, resourceId ->
                viewModel.stopTtsPreview(clearStatus = true)
                val conflictErr = viewModel.saveCustomVoice(origId, name, speakerId, resourceId)
                if (conflictErr != null) {
                    showTransientTip(conflictErr)
                }
            },
            onDeleteCustomVoice = { id ->
                viewModel.deleteCustomVoice(id)
            },
            onTestPreview = { viewModel.testTtsPreview() },
            onDismiss = {
                viewModel.stopTtsPreview(clearStatus = true)
                showVoicePicker = false
            },
        )

        // 底部暖纸「听对方」配置抽屉（层级位于语种抽屉之下，在抽屉内点选语种时自然叠加切换）
        RemoteListenSheetOverlay(
            visible = showRemoteListenSheet,
            settings = settings,
            runtime = runtime,
            headsetConnected = headsetConnected,
            hasOverlayPermission = hasOverlayPerm,
            onToggleRemoteListen = { viewModel.toggleRemoteListen() },
            onPickRemoteSourceLang = { languagePickerKind = LanguagePickerKind.REMOTE_SOURCE },
            onPickRemoteTargetLang = { languagePickerKind = LanguagePickerKind.REMOTE_TARGET },
            onToggleRemoteVoiceDubbing = { showTransientTip(viewModel.toggleRemoteVoiceDubbing()) },
            onToggleSubtitleOverlay = { showTransientTip(viewModel.toggleRemoteSubtitleOverlay()) },
            onToggleSubtitleLock = { showTransientTip(viewModel.toggleSubtitleTouchLock()) },
            onDismiss = { showRemoteListenSheet = false },
        )

        // 底部暖纸语种选择抽屉（U01：缓存最后一个非空 kind，退场 200ms 动画全程不闪回「我说出的语种」且禁用误触）
        val activeKind = languagePickerKind ?: lastLanguagePickerKind
        val resolvedMyPair = TranslationLanguages.resolveOutgoingPair(
            settings.translationSourceLang,
            settings.translationTargetLang,
            settings.translationEngine,
        )
        val resolvedRemotePair = TranslationLanguages.resolveRemotePair(
            settings.remoteSourceLang,
            settings.remoteTargetLang,
            settings.translationEngine,
        )
        val activeSelectedCode = when (activeKind) {
            LanguagePickerKind.MY_SOURCE -> resolvedMyPair.first
            LanguagePickerKind.MY_TARGET -> resolvedMyPair.second
            LanguagePickerKind.REMOTE_SOURCE -> resolvedRemotePair.first
            LanguagePickerKind.REMOTE_TARGET -> resolvedRemotePair.second
            LanguagePickerKind.RECORD_TARGET -> TranslationLanguages.normalizeTarget(settings.recordTargetLang)
        }
        val activeTargetForAutoCheck = when (activeKind) {
            LanguagePickerKind.MY_SOURCE -> settings.translationTargetLang
            LanguagePickerKind.REMOTE_SOURCE -> settings.remoteTargetLang
            else -> ""
        }
        LanguagePickerSheetOverlay(
            visible = languagePickerKind != null,
            kind = activeKind,
            engineType = settings.translationEngine,
            pairedTargetCode = activeTargetForAutoCheck,
            selectedCode = activeSelectedCode,
            recordTranslateEnabled = settings.recordTranslateEnabled,
            arkKeyConfigured = settings.arkTranslation.isConfigured(),
            onToggleRecordTranslate = { enabled -> viewModel.setRecordTranslateEnabled(enabled) },
            onGoConfigureArkKey = { openSettingsSection(SettingsFocusTarget.TRANSLATION_ENGINE) },
            onSelect = { code ->
                val curKind = languagePickerKind ?: return@LanguagePickerSheetOverlay
                when (curKind) {
                    LanguagePickerKind.MY_SOURCE -> viewModel.setTranslationSourceLang(code)
                    LanguagePickerKind.MY_TARGET -> viewModel.setTranslationTargetLang(code)
                    LanguagePickerKind.REMOTE_SOURCE -> viewModel.setRemoteSourceLang(code)
                    LanguagePickerKind.REMOTE_TARGET -> viewModel.setRemoteTargetLang(code)
                    LanguagePickerKind.RECORD_TARGET -> viewModel.setRecordTargetLang(code)
                }
            },
            onDismiss = { languagePickerKind = null },
        )

        // 暖纸柔化悬浮轻提示（独立缓存 toastTipText，确保淡出全程文字完整不塌缩、不闪图标）
        AnimatedVisibility(
            visible = toastTipVisible && toastTipText.isNotBlank(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 86.dp, start = 24.dp, end = 24.dp)
                .zIndex(20f),
            enter = fadeIn(tween(200, easing = EditorialEaseOut)) + slideInVertically(
                animationSpec = tween(220, easing = EditorialEaseOut),
            ) { it / 3 },
            exit = fadeOut(tween(240, easing = EditorialEaseOut)) + slideOutVertically(
                animationSpec = tween(220, easing = EditorialEaseOut),
            ) { it / 4 },
        ) {
            val tipShape = RoundedCornerShape(22.dp)
            Row(
                modifier = Modifier
                    .shadow(
                        elevation = 10.dp,
                        shape = tipShape,
                        ambientColor = Color(0x281F1C18),
                        spotColor = Color(0x321F1C18),
                    )
                    .clip(tipShape)
                    .background(PaperSheet)
                    .border(
                        0.8.dp,
                        if (toastTipIsWarn) Ochre.copy(alpha = 0.50f) else Hairline,
                        tipShape,
                    )
                    .padding(horizontal = 15.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (toastTipIsWarn) Ochre else Terracotta),
                )
                Text(
                    text = toastTipText,
                    color = InkMain,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        AnimatedVisibility(
            visible = showManual,
            enter = slideInVertically(
                animationSpec = tween(durationMillis = 280, easing = EditorialEaseOut),
            ) { fullHeight -> (fullHeight * 0.055f).roundToInt() } +
                fadeIn(tween(durationMillis = 240, easing = EditorialEaseOut)),
            exit = slideOutVertically(
                animationSpec = tween(durationMillis = 220, easing = EditorialEaseOut),
            ) { fullHeight -> (fullHeight * 0.045f).roundToInt() } +
                fadeOut(tween(durationMillis = 180)),
        ) {
            PhantomManualScreen(onClose = { showManual = false })
        }

        // 启动前友好权限/配置拦截弹窗（暖纸编辑风格，未就绪时拒绝启动并给出一键引导）
        val activeBlocker = startBlocker
        if (activeBlocker != null) {
            AlertDialog(
                onDismissRequest = { viewModel.dismissStartBlocker() },
                containerColor = PaperSheet,
                shape = RoundedCornerShape(22.dp),
                title = {
                    Text(
                        text = activeBlocker.title,
                        color = InkMain,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                text = {
                    Text(
                        text = activeBlocker.message,
                        color = InkSub,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                    )
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissStartBlocker() }) {
                        Text(
                            text = activeBlocker.secondaryLabel,
                            color = InkSub,
                            fontSize = 13.5.sp,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val action = activeBlocker.primaryAction
                            viewModel.dismissStartBlocker()
                            when (action) {
                                StartBlockerAction.GO_APPS -> switchTab(1)
                                StartBlockerAction.GO_SETTINGS -> when (activeBlocker.settingsSection) {
                                    StartBlockerSettingsSection.DOUBAO_API ->
                                        openSettingsSection(SettingsFocusTarget.DOUBAO_API)
                                    StartBlockerSettingsSection.TRANSLATION_ENGINE ->
                                        openSettingsSection(SettingsFocusTarget.TRANSLATION_ENGINE)
                                    StartBlockerSettingsSection.NONE -> switchTab(2)
                                }
                                StartBlockerAction.OPEN_SHIZUKU -> {
                                    if (!viewModel.openShizukuApp()) {
                                        showTransientTip("无法打开 Shizuku，请手动启动")
                                    }
                                }
                                StartBlockerAction.REQUEST_SHIZUKU -> {
                                    viewModel.requestShizukuPermission { granted ->
                                        uiScope.launch {
                                            if (granted) {
                                                onStartEngineWithPermissions()
                                            } else {
                                                showTransientTip("未授予 Shizuku 权限，已拒绝启动")
                                            }
                                        }
                                    }
                                }
                                StartBlockerAction.SWITCH_TO_ROOT -> {
                                    viewModel.updateSettings { it.copy(bridgeBackendMode = BridgeBackendMode.ROOT_KSU) }
                                    showTransientTip("已切换至 Root（KernelSU）模式")
                                }
                                StartBlockerAction.SWITCH_TO_SHIZUKU -> {
                                    viewModel.updateSettings { it.copy(bridgeBackendMode = BridgeBackendMode.SHIZUKU) }
                                    viewModel.refreshShizukuStatus()
                                    switchTab(2)
                                }
                                StartBlockerAction.OPEN_APP_SETTINGS -> {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                "package:${context.packageName}".toUri(),
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Terracotta,
                            contentColor = PaperSheet,
                        ),
                    ) {
                        Text(
                            text = activeBlocker.primaryLabel,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                },
            )
        }
    }
}

// =============================================================================
// 细腻纸张微粒纹理 + 页面专属编辑式报头 + 等宽三栏底栏
// =============================================================================

@Composable
private fun PaperGrainBackdrop(modifier: Modifier = Modifier) {
    val specks = remember {
        var seed = 0x5F3759DF
        List(260) {
            seed = seed * 1664525 + 1013904223
            val x = ((seed ushr 16) and 0xFFFF) / 65535f
            seed = seed * 1664525 + 1013904223
            val y = ((seed ushr 16) and 0xFFFF) / 65535f
            seed = seed * 1664525 + 1013904223
            val warm = ((seed ushr 24) and 1) == 0
            Triple(x, y, warm)
        }
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        for ((xf, yf, warm) in specks) {
            drawCircle(
                color = if (warm) Color(0x098C7355) else Color(0x12FFFFFF),
                radius = 1.4f,
                center = Offset(xf * w, yf * h),
            )
        }
    }
}

/**
 * 分页专属报头：
 * - 声控页：展示「幻声 + 运行状态」与高频「耳返」快捷胶囊（绝不塞入手册）
 * - 应用页：展示独立「目标应用」标题与「已接入 N 个」计数胶囊
 * - 设置页：展示独立「设置」标题，清爽克制
 */
@Composable
private fun EditorialPageMasthead(
    selectedTab: Int,
    runtime: RuntimeSnapshot,
    localMonitorOn: Boolean,
    monitorBlockedBySpeaker: Boolean,
    appsLoading: Boolean,
    onToggleMonitor: () -> Unit,
    onRefreshApps: () -> Unit,
) {
    val (dotColor, statusWord) = when (runtime.runState) {
        EngineRunState.RUNNING -> Sage to "运行中"
        EngineRunState.STARTING -> Terracotta to "启动中"
        EngineRunState.YIELDED_FOR_CELLULAR_CALL -> Ochre to "通话退让"
        EngineRunState.ERROR -> Rust to "异常"
        EngineRunState.STOPPED -> InkFaint to "待命"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(
                start = PageHorizontalPadding,
                end = PageHorizontalPadding,
                top = 12.dp,
                bottom = 10.dp,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = {
                    val forward = targetState > initialState
                    val enter = slideInVertically(
                        animationSpec = tween(220, easing = EditorialEaseOut),
                    ) { if (forward) (it * 0.22f).roundToInt() else -(it * 0.22f).roundToInt() } +
                        fadeIn(tween(200, easing = EditorialEaseOut))
                    val exit = fadeOut(tween(130))
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                label = "masthead_title_transition",
            ) { tab ->
                val tabEyebrow = when (tab) {
                    0 -> "PHANTOM VOICE · STUDIO"
                    1 -> "TARGET APPS · 白名单"
                    else -> "PREFERENCES · 偏好与服务"
                }
                val tabTitle = when (tab) {
                    0 -> "幻声AI"
                    1 -> "目标应用"
                    else -> "设置"
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tabEyebrow,
                        color = InkFaint,
                        fontSize = 9.5.sp,
                        letterSpacing = 2.0.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = tabTitle,
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 26.sp,
                            color = InkMain,
                        )
                        if (tab == 0) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(top = 4.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Text(statusWord, color = InkSub, fontSize = 11.5.sp)
                            }
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = {
                    val enter = fadeIn(tween(200, easing = EditorialEaseOut)) +
                        scaleIn(initialScale = 0.94f, animationSpec = tween(200, easing = EditorialEaseOut))
                    val exit = fadeOut(tween(130))
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                label = "masthead_action_transition",
            ) { tab ->
                when (tab) {
                    0 -> {
                        val showMonitorPill = runtime.runState == EngineRunState.RUNNING
                        AnimatedVisibility(
                            visible = showMonitorPill,
                            enter = fadeIn(tween(220, easing = EditorialEaseOut)) +
                                scaleIn(initialScale = 0.90f, animationSpec = tween(220, easing = EditorialEaseOut)),
                            exit = fadeOut(tween(150)) +
                                scaleOut(targetScale = 0.92f, animationSpec = tween(150)),
                        ) {
                            val effectiveMonitorOn = localMonitorOn && !monitorBlockedBySpeaker
                            val monBg by animateColorAsState(
                                targetValue = when {
                                    effectiveMonitorOn -> TerracottaSoft
                                    monitorBlockedBySpeaker -> PaperLinen.copy(alpha = 0.72f)
                                    else -> PaperSheet
                                },
                                animationSpec = tween(200),
                                label = "mon_bg",
                            )
                            val monBorder by animateColorAsState(
                                targetValue = when {
                                    effectiveMonitorOn -> Terracotta.copy(alpha = 0.55f)
                                    monitorBlockedBySpeaker -> HairlineSoft
                                    else -> Hairline
                                },
                                animationSpec = tween(200),
                                label = "mon_border",
                            )
                            val monInk by animateColorAsState(
                                targetValue = when {
                                    effectiveMonitorOn -> Terracotta
                                    monitorBlockedBySpeaker -> InkFaint
                                    else -> InkSub
                                },
                                animationSpec = tween(200),
                                label = "mon_ink",
                            )
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(monBg)
                                    .border(0.75.dp, monBorder, RoundedCornerShape(20.dp))
                                    .warmTapClickable(onClick = onToggleMonitor)
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Hearing,
                                    contentDescription = "本地耳返监听",
                                    tint = monInk,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (effectiveMonitorOn) "耳返开" else "耳返",
                                    color = monInk,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    1 -> {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(PaperSheet)
                                .border(0.75.dp, Hairline, CircleShape)
                                .warmTapClickable(enabled = !appsLoading, onClick = onRefreshApps),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (appsLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 1.8.dp,
                                    color = Terracotta,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "刷新应用列表",
                                    tint = InkSub,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                    else -> Spacer(Modifier.size(1.dp))
                }
            }
        }
    }
}

private data class BottomNavSpec(
    val index: Int,
    val label: String,
    val icon: ImageVector,
)

@Composable
private fun EditorialBottomBar(
    selectedTab: Int,
    selectedAppCount: Int,
    onSelectTab: (Int) -> Unit,
) {
    val items = listOf(
        BottomNavSpec(0, "声控", Icons.Outlined.GraphicEq),
        BottomNavSpec(1, if (selectedAppCount > 0) "应用 · $selectedAppCount" else "应用", Icons.Outlined.GridView),
        BottomNavSpec(2, "设置", Icons.Outlined.Tune),
    )
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentSelectedTab by rememberUpdatedState(selectedTab)
    val currentOnSelectTab by rememberUpdatedState(onSelectTab)

    val thumbPos = remember { Animatable(selectedTab.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    var pressedTab by remember { mutableIntStateOf(-1) }

    LaunchedEffect(selectedTab, isDragging) {
        if (!isDragging) {
            thumbPos.animateTo(
                targetValue = selectedTab.toFloat(),
                animationSpec = spring(dampingRatio = 0.80f, stiffness = 450f),
            )
        }
    }

    val thumbScale by animateFloatAsState(
        targetValue = if (isDragging) 1.03f else 1.0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 520f),
        label = "nav_thumb_scale",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(PaperBg.copy(alpha = 0.97f))
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(thickness = 0.75.dp, color = Hairline)
        // L2 浅亚麻凹槽轨道（支持轻点 + 按住 1:1 跟手滑动，松手吸附切页）
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PageHorizontalPadding, vertical = 10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(PaperLinen)
                .border(0.6.dp, Hairline.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                .padding(3.5.dp)
                .height(40.dp),
        ) {
            val tabWidth = maxWidth / items.size
            val tabWidthPx = with(density) { tabWidth.toPx() }.coerceAtLeast(1f)
            val touchSlopPx = with(density) { 6.dp.toPx() }
            val maxIdxF = (items.size - 1).toFloat()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(items.size, tabWidthPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downX = down.position.x
                            val downSlot = (downX / tabWidthPx).toInt().coerceIn(0, items.lastIndex)
                            pressedTab = downSlot

                            val startThumbLeftPx = thumbPos.value * tabWidthPx
                            val grabbedThumb = downX in startThumbLeftPx..(startThumbLeftPx + tabWidthPx)
                            val grabOffsetPx = downX - startThumbLeftPx
                            var dragged = false
                            var lastDetentSlot = thumbPos.value.roundToInt().coerceIn(0, items.lastIndex)

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val curX = change.position.x
                                if (!dragged && abs(curX - downX) > touchSlopPx) {
                                    dragged = true
                                    isDragging = true
                                    pressedTab = -1
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                if (dragged) {
                                    change.consume()
                                    val targetLeftPx = if (grabbedThumb) {
                                        curX - grabOffsetPx
                                    } else {
                                        curX - tabWidthPx / 2f
                                    }
                                    val nextPos = (targetLeftPx / tabWidthPx).coerceIn(0f, maxIdxF)
                                    scope.launch { thumbPos.snapTo(nextPos) }
                                    val slot = nextPos.roundToInt().coerceIn(0, items.lastIndex)
                                    if (slot != lastDetentSlot) {
                                        lastDetentSlot = slot
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                            }

                            pressedTab = -1
                            if (dragged) {
                                val finalSlot = thumbPos.value.roundToInt().coerceIn(0, items.lastIndex)
                                isDragging = false
                                if (finalSlot != currentSelectedTab) {
                                    currentOnSelectTab(finalSlot)
                                } else {
                                    scope.launch {
                                        thumbPos.animateTo(
                                            targetValue = finalSlot.toFloat(),
                                            animationSpec = spring(dampingRatio = 0.80f, stiffness = 450f),
                                        )
                                    }
                                }
                            } else {
                                if (downSlot != currentSelectedTab) {
                                    currentOnSelectTab(downSlot)
                                }
                            }
                        }
                    },
            ) {
                // L1 柔白棉纸滑块胶囊（纯 GPU 平移 1:1 跟手，松手弹簧落位）
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .graphicsLayer {
                            translationX = thumbPos.value * tabWidthPx
                            scaleX = thumbScale
                            scaleY = thumbScale
                        }
                        .width(tabWidth)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(12.5.dp))
                        .background(PaperSheet)
                        .border(
                            width = if (isDragging) 0.9.dp else 0.75.dp,
                            color = if (isDragging) Terracotta.copy(alpha = 0.35f) else Hairline,
                            shape = RoundedCornerShape(12.5.dp),
                        ),
                )

                val highlightedSlot = if (isDragging) {
                    thumbPos.value.roundToInt().coerceIn(0, items.lastIndex)
                } else {
                    selectedTab
                }

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEach { item ->
                        val proximity = (1f - abs(thumbPos.value - item.index)).coerceIn(0f, 1f)
                        val contentColor = lerp(InkSub, Terracotta, proximity)
                        val active = highlightedSlot == item.index
                        val scale by animateFloatAsState(
                            targetValue = if (pressedTab == item.index && !isDragging) 0.96f else 1.0f,
                            animationSpec = spring(dampingRatio = 0.75f, stiffness = 560f),
                            label = "nav_scale_${item.index}",
                        )

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                },
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = contentColor,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = item.label,
                                color = contentColor,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                letterSpacing = 0.3.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}


// =============================================================================
// Tab 1：声控主页（仪式感 Hero + L1 棉纸工作台 + 轻盈音色条 + 极简尾注）
// =============================================================================

@Composable
private fun ConsoleTab(
    settings: PhantomSettings,
    runtime: RuntimeSnapshot,
    headsetConnected: Boolean,
    isTabVisible: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSelectSceneMode: (SceneMode) -> Unit,
    onSelectMode: (VoiceMode) -> Unit,
    onOpenVoicePicker: () -> Unit,
    onOpenRemoteListenSheet: () -> Unit,
    onPickSourceLang: () -> Unit,
    onPickTargetLang: () -> Unit,
    onPickRecordTargetLang: () -> Unit,
    onSwapLanguages: () -> Unit,
    onStartRecordClip: () -> Unit,
    onFinishRecordClip: () -> Unit,
    onCancelRecordClip: () -> Unit,
    onPreviewStagedClip: () -> Unit,
    onRearmStagedClip: () -> Unit,
    onClearStagedClip: () -> Unit,
    onGoApps: () -> Unit,
    onGoDoubaoSettings: () -> Unit,
    onGoTranslationSettings: () -> Unit,
    onGoDiagnostics: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    fun sceneToPage(mode: SceneMode): Int = when (mode) {
        SceneMode.REALTIME_CHAT -> 0
        SceneMode.TRANSLATE -> 1
        SceneMode.RECORD_SEND -> 2
    }
    fun pageToScene(page: Int): SceneMode = when (page) {
        1 -> SceneMode.TRANSLATE
        2 -> SceneMode.RECORD_SEND
        else -> SceneMode.REALTIME_CHAT
    }

    val targetSettingPage = sceneToPage(settings.sceneMode)
    val pagerState = rememberPagerState(
        initialPage = targetSettingPage,
        pageCount = { 3 },
    )
    val pagerScope = rememberCoroutineScope()

    // V4.2：仅以 targetSettingPage 为 key，通过 snapshotFlow 等待当前手势滚动结束后再执行平滑翻页，
    // 彻底消除把 pagerState.isScrollInProgress 放入 LaunchedEffect key 导致 animateScrollToPage 下一帧自取消的循环！
    val latestSceneMode by rememberUpdatedState(settings.sceneMode)
    val latestOnSelectSceneMode by rememberUpdatedState(onSelectSceneMode)
    LaunchedEffect(targetSettingPage) {
        if (pagerState.isScrollInProgress) {
            androidx.compose.runtime.snapshotFlow { pagerState.isScrollInProgress }.first { !it }
        }
        if (pagerState.currentPage != targetSettingPage) {
            pagerState.animateScrollToPage(targetSettingPage)
        }
    }
    // 在手势/翻页动画彻底落定后校验可见页与最新业务场景一致，消除拖动中途逐帧 scrollBy 误触发引擎场景热切
    var isAnchoredDragging by remember { mutableStateOf(false) }
    LaunchedEffect(pagerState) {
        var wasScrolling = false
        androidx.compose.runtime.snapshotFlow {
            Triple(pagerState.isScrollInProgress, isAnchoredDragging, pagerState.settledPage)
        }.collect { (scrolling, anchoredDragging, settled) ->
            if (scrolling || anchoredDragging) {
                wasScrolling = true
            } else if (wasScrolling) {
                wasScrolling = false
                val pageMode = pageToScene(settled)
                if (latestSceneMode != pageMode) {
                    latestOnSelectSceneMode(pageMode)
                }
            }
        }
    }

    val pagerProgress = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
    // 三段声道条在「实时对话(0)」与「实时翻译(1)」均保持展示，滑向「录音发送(2)」时 1:1 丝滑收起
    val channelStripExpansion = (2f - pagerProgress).coerceIn(0f, 1f)
    // 底部配置卡上行槽位：在「实时对话(0)」收起，「实时翻译(1)」展示「听对方」，「录音发送(2)」无缝过渡为「变声翻译」
    val topConfigRowExpansion = pagerProgress.coerceIn(0f, 1f)
    val recordConfigBlend = (pagerProgress - 1f).coerceIn(0f, 1f)
    val activePage = pagerProgress.roundToInt().coerceIn(0, 2)
    val isTranslate = activePage == 1
    val isRecord = activePage == 2

    val isActive = runtime.runState == EngineRunState.RUNNING ||
        runtime.runState == EngineRunState.STARTING ||
        runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL
    val isRunning = runtime.runState == EngineRunState.RUNNING
    val isAst2 = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
    val needsKey = !(isTranslate && isAst2) && !settings.effectiveAsrConfig().isConfigured()
    val needsTranslationKey = (isTranslate && !settings.isActiveTranslationConfigured()) ||
        (isRecord && settings.recordTranslateEnabled && !settings.arkTranslation.isConfigured())
    val needsApps = settings.targetPackages.isEmpty()

    val m = runtime.metrics
    val currentVoiceName = remember(settings.speakerId, settings.customVoices) {
        DoubaoVoicePresets.displayName(settings.speakerId, settings.customVoices)
    }
    val currentVoiceTag = remember(settings.speakerId, settings.customVoices) {
        DoubaoVoicePresets.displayTag(settings.speakerId, settings.customVoices)
    }
    val (effectiveOutSourceCode, effectiveOutTargetCode) = remember(
        settings.translationSourceLang,
        settings.translationTargetLang,
        settings.translationEngine,
    ) {
        TranslationLanguages.resolveOutgoingPair(
            settings.translationSourceLang,
            settings.translationTargetLang,
            settings.translationEngine,
        )
    }
    val srcLangLabel = remember(effectiveOutSourceCode) {
        TranslationLanguages.displayName(effectiveOutSourceCode)
    }
    val tgtLangLabel = remember(effectiveOutTargetCode) {
        TranslationLanguages.displayName(effectiveOutTargetCode)
    }
    val recordTargetCode = remember(settings.recordTargetLang) {
        TranslationLanguages.normalizeTarget(settings.recordTargetLang)
    }
    val recordTgtLabel = remember(recordTargetCode) {
        TranslationLanguages.displayName(recordTargetCode)
    }

    val targetRimColor = when {
        runtime.runState == EngineRunState.ERROR -> Rust.copy(alpha = 0.65f)
        !isActive -> Hairline
        runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL || settings.voiceMode == VoiceMode.MUTE -> InkFaint
        !isRecord && settings.voiceMode == VoiceMode.PASSTHROUGH -> Ochre
        isRecord && m.stagedState == StagedClipState.RECORDING -> Rust
        isRecord && (m.stagedState == StagedClipState.READY || m.stagedState == StagedClipState.DONE) -> Sage
        isTranslate && m.translatingActive -> Sage
        else -> Terracotta
    }
    val emblemRimColor by animateColorAsState(
        targetValue = targetRimColor,
        animationSpec = tween(220),
        label = "emblem_rim_color",
    )

    val emblemSpinMs = when {
        !isTabVisible -> 0
        !isActive || settings.voiceMode == VoiceMode.MUTE || runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL -> 0
        isRecord && m.stagedState == StagedClipState.SYNTHESIZING -> 2600
        isRecord && m.stagedState == StagedClipState.RECORDING -> 3800
        isRecord && m.stagedState == StagedClipState.INJECTING -> 4400
        m.synthesizingActive -> 3000
        isTranslate && m.translatingActive -> 3200
        else -> 9000
    }

    val injectProgress = if (isRecord && m.stagedState == StagedClipState.INJECTING && m.stagedDurationMs > 0) {
        (1f - m.stagedRemainingMs.toFloat() / m.stagedDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        -1f
    }

    val heroTitle = when {
        runtime.runState == EngineRunState.STARTING -> "正在启动…"
        runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "系统通话中 · 已暂停"
        runtime.runState == EngineRunState.ERROR -> "启动失败"
        !isRunning -> "轻触启动"
        settings.voiceMode == VoiceMode.MUTE -> "已闭麦静音"
        !isRecord && settings.voiceMode == VoiceMode.PASSTHROUGH -> "原声透传中"
        isRecord -> when (m.stagedState) {
            StagedClipState.IDLE -> "准备就绪"
            StagedClipState.RECORDING -> "正在录音 · ${formatSeconds(m.stagedRecordingMs)}"
            StagedClipState.SYNTHESIZING -> if (m.translatingActive) "正在译为${recordTgtLabel}…" else "正在合成声线…"
            StagedClipState.READY -> "已备好 · ${formatSeconds(m.stagedDurationMs)}"
            StagedClipState.INJECTING -> "正在灌入 · 剩 ${formatSeconds(m.stagedRemainingMs)}"
            StagedClipState.DONE -> if (m.stagedCompletedNaturally) "灌入完成 · 可松手" else "上次语音已保留"
        }
        isTranslate -> when {
            m.ttsActive || runtime.telemetry.queueMs > 40 -> "译文播报中"
            m.synthesizingActive -> if (isAst2) "正在生成语音…" else "正在合成声线…"
            m.translatingActive -> "正在翻译…"
            m.asrActive -> "正在聆听…"
            else -> "实时翻译"
        }
        m.ttsActive || runtime.telemetry.queueMs > 40 -> "变声播报中"
        m.synthesizingActive -> "正在合成声线…"
        m.asrActive -> "正在聆听…"
        else -> "实时对话"
    }

    val heroSub = when {
        runtime.runState == EngineRunState.ERROR -> runtime.statusMessage
        runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "系统通话期间自动暂停，挂断后自动恢复"
        !isRunning -> when {
            isRecord && settings.recordTranslateEnabled -> "变声翻译（${recordTgtLabel}）· 预录或文字合成后自动灌入"
            isRecord -> "先预录或文字合成，开录时自动灌入"
            isTranslate && isAst2 -> "同声传译 2.0 · 原声复刻"
            isTranslate -> "实时双向翻译 · 支持 3.0 声线"
            else -> "实时语音变声 · 自动隔离系统通话"
        }
        settings.voiceMode == VoiceMode.MUTE -> "已暂停向目标应用发送语音 · 点击解除闭麦"
        !isRecord && settings.voiceMode == VoiceMode.PASSTHROUGH -> "直通本机麦克风原声 · 不做 AI 处理"
        isRecord && m.stagedState == StagedClipState.READY ->
            if (runtime.telemetry.targetRecording) "已检测到目标应用录音" else "到目标应用按住录音即可自动灌入"
        isRecord && settings.recordTranslateEnabled -> "变声翻译 · 译为${recordTgtLabel}"
        isRecord -> "支持预录人声或文字合成"
        isTranslate -> {
            val pair = TranslationLanguages.shortPairLabel(effectiveOutSourceCode, effectiveOutTargetCode)
            if (isAst2) {
                "$pair · 同传 2.0"
            } else {
                val lat = if (m.lastTranslationLatencyMs > 0) "${m.lastTranslationLatencyMs}ms" else "待机中"
                "$pair · 方舟翻译 · $lat"
            }
        }
        else -> if (m.firstAudioLatencyMs > 0) "开口即变声 · 首包 ${m.firstAudioLatencyMs}ms" else "开口即变声 · 待机中"
    }

    // U04：按密度与真实时间速度（VelocityTracker）判定快甩，兼容 60Hz/120Hz/240Hz 高刷屏
    val anchoredSwipeModifier = Modifier.pointerInput(pagerState) {
        val distanceThresholdPx = 42.dp.toPx()
        val flickVelocityThresholdPx = 420.dp.toPx()
        val velocityTracker = VelocityTracker()
        var totalDrag = 0f
        var startPage = 0
        detectHorizontalDragGestures(
            onDragStart = {
                isAnchoredDragging = true
                totalDrag = 0f
                startPage = pagerState.currentPage
                velocityTracker.resetTracking()
            },
            onHorizontalDrag = { change, dragAmount ->
                totalDrag += dragAmount
                velocityTracker.addPosition(change.uptimeMillis, Offset(totalDrag, 0f))
                pagerScope.launch { pagerState.scrollBy(-dragAmount) }
            },
            onDragEnd = {
                val vx = velocityTracker.calculateVelocity().x
                val curFrac = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
                val target = when {
                    vx < -flickVelocityThresholdPx || totalDrag < -distanceThresholdPx -> (startPage + 1).coerceAtMost(2)
                    vx > flickVelocityThresholdPx || totalDrag > distanceThresholdPx -> (startPage - 1).coerceAtLeast(0)
                    else -> curFrac.roundToInt().coerceIn(0, 2)
                }
                pagerScope.launch {
                    try {
                        pagerState.animateScrollToPage(target)
                    } finally {
                        isAnchoredDragging = false
                    }
                }
            },
            onDragCancel = {
                val curFrac = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
                pagerScope.launch {
                    try {
                        pagerState.animateScrollToPage(curFrac.roundToInt().coerceIn(0, 2))
                    } finally {
                        isAnchoredDragging = false
                    }
                }
            },
        )
    }

    val openTextSheet: () -> Unit = {
        val voiceName = DoubaoVoicePresets.displayName(settings.speakerId, settings.customVoices)
        val initialText = if (runtime.metrics.stagedState == StagedClipState.READY) {
            runtime.metrics.stagedText.trim()
        } else {
            ""
        }
        val intent = Intent(context, OverlayTextInputActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(OverlayTextInputActivity.EXTRA_VOICE_NAME, voiceName)
            putExtra(OverlayTextInputActivity.EXTRA_INITIAL_TEXT, initialText)
            putExtra(
                OverlayTextInputActivity.EXTRA_ENGINE_RUNNING,
                runtime.runState == EngineRunState.RUNNING,
            )
            if (settings.recordTranslateEnabled) {
                putExtra(OverlayTextInputActivity.EXTRA_TRANSLATE_TARGET_LABEL, recordTgtLabel)
            }
        }
        runCatching { context.startActivity(intent) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 1. 三场景 1:1 跟手滑动下划线切换条（实时对话 · 实时翻译 · 录音发送）
        Column(modifier = Modifier.padding(horizontal = PageHorizontalPadding)) {
            SlidingSceneTabBar(
                progress = pagerProgress,
                onSelectSceneMode = { targetMode ->
                    val targetPage = sceneToPage(targetMode)
                    onSelectSceneMode(targetMode)
                    pagerScope.launch { pagerState.animateScrollToPage(targetPage) }
                },
            )
            HorizontalDivider(thickness = 0.75.dp, color = Hairline)
        }

        // 2. 共享骨架不动（波浪球 + 启动按钮 + AI声线卡稳住），只让中间工作台卡跟手左右切换
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            // 锚点一：固定不动的中央 Hero 区（5 瓣波浪圆徽章 + 启动引擎按钮原地稳住）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(anchoredSwipeModifier)
                    .padding(horizontal = PageHorizontalPadding)
                    .padding(top = 8.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                WavyVoiceEmblem(
                    rimColor = emblemRimColor,
                    spinDurationMs = emblemSpinMs,
                    isStarting = runtime.runState == EngineRunState.STARTING,
                    isRunning = isRunning,
                    isTabVisible = isTabVisible,
                    injectProgress = injectProgress,
                    dimmed = !isActive || settings.voiceMode == VoiceMode.MUTE,
                    onClick = {
                        if (!isActive) {
                            onStart()
                        } else if (!isRunning) {
                            // STARTING / YIELDED_FOR_CELLULAR_CALL 状态不误触录制
                        } else if (settings.voiceMode == VoiceMode.MUTE) {
                            onSelectMode(VoiceMode.AI_CHANGE)
                        } else if (isRecord) {
                            when (m.stagedState) {
                                StagedClipState.IDLE, StagedClipState.DONE -> onStartRecordClip()
                                StagedClipState.RECORDING -> onFinishRecordClip()
                                StagedClipState.SYNTHESIZING -> onCancelRecordClip()
                                StagedClipState.READY -> onPreviewStagedClip()
                                StagedClipState.INJECTING -> onCancelRecordClip()
                            }
                        } else {
                            onSelectMode(VoiceMode.MUTE)
                        }
                    },
                )

                Spacer(Modifier.height(2.dp))

                AnimatedContent(
                    targetState = heroTitle,
                    transitionSpec = {
                        (
                            fadeIn(tween(210, easing = EditorialEaseOut)) +
                                slideInVertically(tween(210, easing = EditorialEaseOut)) { it / 5 }
                            ) togetherWith (
                            fadeOut(tween(130)) +
                                slideOutVertically(tween(130)) { -it / 5 }
                            ) using SizeTransform(clip = false)
                    },
                    label = "hero_title_fade",
                ) { titleText ->
                    Text(
                        text = titleText,
                        fontFamily = FontFamily.Serif,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                        color = InkMain,
                        textAlign = TextAlign.Center,
                    )
                }

                AnimatedContent(
                    targetState = heroSub to (runtime.runState == EngineRunState.ERROR),
                    transitionSpec = {
                        (
                            fadeIn(tween(210, easing = EditorialEaseOut)) +
                                slideInVertically(tween(210, easing = EditorialEaseOut)) { it / 5 }
                            ) togetherWith (
                            fadeOut(tween(130)) +
                                slideOutVertically(tween(130)) { -it / 5 }
                            ) using SizeTransform(clip = false)
                    },
                    label = "hero_sub_fade",
                ) { (subText, subIsError) ->
                    Text(
                        text = subText,
                        color = if (subIsError) Rust else InkSub,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(4.dp))

                // 待命态与启动中共享同一陶土胶囊平滑过渡，就绪后再一次切换到运行态按钮，绝不双跳闪烁
                val actionKey = when {
                    runtime.runState == EngineRunState.STARTING -> "starting"
                    runtime.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "yielded"
                    !isRunning -> "stopped"
                    isRecord && settings.voiceMode == VoiceMode.MUTE -> "record_muted"
                    isRecord -> "record_${m.stagedState.name}"
                    else -> "realtime_running"
                }
                AnimatedContent(
                    targetState = actionKey,
                    transitionSpec = {
                        (
                            fadeIn(tween(210, easing = EditorialEaseOut)) +
                                scaleIn(initialScale = 0.96f, animationSpec = tween(210, easing = EditorialEaseOut))
                            ) togetherWith (
                            fadeOut(tween(140)) +
                                scaleOut(targetScale = 0.96f, animationSpec = tween(140))
                            ) using SizeTransform(clip = false)
                    },
                    label = "hero_action_fade",
                ) { key ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (key == "starting") {
                            StartingShimmerPill()
                        } else if (key == "stopped") {
                            Button(
                                onClick = onStart,
                                shape = RoundedCornerShape(24.dp),
                                contentPadding = PaddingValues(horizontal = 28.dp, vertical = 11.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = PaperSheet),
                            ) {
                                Text(
                                    text = if (isTranslate) "启动同传" else "启动变声",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.5.sp,
                                )
                            }
                        } else if (key == "yielded") {
                            OutlinedButton(
                                onClick = onStop,
                                shape = RoundedCornerShape(24.dp),
                                border = BorderStroke(0.85.dp, Rust.copy(alpha = 0.5f)),
                                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
                            ) {
                                Text("停止引擎", color = Rust, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            }
                        } else if (key == "record_muted") {
                            Button(
                                onClick = { onSelectMode(VoiceMode.AI_CHANGE) },
                                shape = RoundedCornerShape(24.dp),
                                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = PaperSheet),
                            ) {
                                Text("解除闭麦", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                            OutlinedButton(
                                onClick = onStop,
                                shape = RoundedCornerShape(24.dp),
                                border = BorderStroke(0.75.dp, Hairline),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                Text("停止", color = InkSub, fontSize = 12.5.sp)
                            }
                        } else if (key.startsWith("record_")) {
                            // 严格按 AnimatedContent 入参 key 解析枚举，杜绝 140ms 交叉淡化期退场层读最新 stagedState 导致按钮重影
                            val keyStagedState = runCatching {
                                StagedClipState.valueOf(key.removePrefix("record_"))
                            }.getOrDefault(StagedClipState.IDLE)
                            val (btnLabel, btnColor, btnAction) = when (keyStagedState) {
                                StagedClipState.IDLE, StagedClipState.DONE -> Triple("开始预录", Terracotta, onStartRecordClip)
                                StagedClipState.RECORDING -> Triple("完成合成", Rust, onFinishRecordClip)
                                StagedClipState.SYNTHESIZING -> Triple("取消", InkSub, onCancelRecordClip)
                                StagedClipState.READY -> Triple("试听", Sage, onPreviewStagedClip)
                                StagedClipState.INJECTING -> Triple("停止灌入", Rust, onCancelRecordClip)
                            }
                            Button(
                                onClick = btnAction,
                                shape = RoundedCornerShape(24.dp),
                                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = btnColor, contentColor = PaperSheet),
                            ) {
                                Text(btnLabel, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                            if (keyStagedState == StagedClipState.READY) {
                                OutlinedButton(
                                    onClick = onStartRecordClip,
                                    shape = RoundedCornerShape(24.dp),
                                    border = BorderStroke(0.75.dp, Hairline),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text("重录", color = InkMain, fontSize = 12.5.sp)
                                }
                                OutlinedButton(
                                    onClick = onStop,
                                    shape = RoundedCornerShape(24.dp),
                                    border = BorderStroke(0.75.dp, Hairline),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text("停止", color = InkSub, fontSize = 12.5.sp)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onStop,
                                    shape = RoundedCornerShape(24.dp),
                                    border = BorderStroke(0.75.dp, Hairline),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                ) {
                                    Text("停止", color = InkSub, fontSize = 12.5.sp)
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = onStop,
                                shape = RoundedCornerShape(24.dp),
                                border = BorderStroke(0.85.dp, Rust.copy(alpha = 0.5f)),
                                contentPadding = PaddingValues(horizontal = 26.dp, vertical = 10.dp),
                            ) {
                                Text(
                                    text = if (isTranslate) "停止同传" else "停止变声",
                                    color = Rust,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }

                if (needsKey || needsTranslationKey || needsApps) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (needsKey) {
                            Text(
                                "去填豆包 Key →",
                                color = Terracotta,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.warmTapClickable(onClick = onGoDoubaoSettings),
                            )
                        } else if (needsTranslationKey) {
                            Text(
                                if (isTranslate && isAst2) "去配同传 2.0 →" else "去填方舟 Key →",
                                color = Terracotta,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.warmTapClickable(onClick = onGoTranslationSettings),
                            )
                        }
                        if (needsApps) {
                            Text(
                                "去选目标应用 →",
                                color = Terracotta,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.warmTapClickable(onClick = onGoApps),
                            )
                        }
                    }
                }
            }

            // 唯一随手指形变的核心：同一张完整闭合的 L1 棉纸工作台卡
            // - 上半区（实时字幕 ↔ 双语同传 ↔ 预录文本）1:1 跟手左右切换并平滑插值高度；
            // - 下半区（三段声道条）在实时对话与实时翻译常驻，滑向录音发送时 1:1 同步收起。
            val density = LocalDensity.current
            var realtimeTopHeightPx by remember { mutableIntStateOf(0) }
            var translateTopHeightPx by remember { mutableIntStateOf(0) }
            var recordTopHeightPx by remember { mutableIntStateOf(0) }
            val interpolatedTopHeightPx = when {
                pagerProgress <= 1f && realtimeTopHeightPx > 0 && translateTopHeightPx > 0 ->
                    (realtimeTopHeightPx + (translateTopHeightPx - realtimeTopHeightPx) * pagerProgress).roundToInt()
                pagerProgress > 1f && translateTopHeightPx > 0 && recordTopHeightPx > 0 ->
                    (translateTopHeightPx + (recordTopHeightPx - translateTopHeightPx) * (pagerProgress - 1f)).roundToInt()
                else -> 0
            }
            val topPagerHeightModifier = if (interpolatedTopHeightPx > 0) {
                Modifier.height(with(density) { interpolatedTopHeightPx.coerceAtLeast(1).toDp() })
            } else {
                Modifier
            }

            PaperCard(
                modifier = Modifier.padding(horizontal = PageHorizontalPadding),
                contentPadding = PaddingValues(vertical = 14.dp),
            ) {
                // 卡内上半区：实时字幕（0）↔ 双语同传（1）↔ 预录文本（2）1:1 跟手左右滑动
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 2,
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(topPagerHeightModifier),
                ) { pageIdx ->
                    val cardIsTranslate = pageIdx == 1
                    val cardIsRecord = pageIdx == 2
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .wrapContentHeight(align = Alignment.Top, unbounded = true)
                            .padding(horizontal = 16.dp)
                            .onSizeChanged { sz ->
                                if (sz.height > 0) {
                                    when (pageIdx) {
                                        0 -> realtimeTopHeightPx = sz.height
                                        1 -> translateTopHeightPx = sz.height
                                        else -> recordTopHeightPx = sz.height
                                    }
                                }
                            },
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = when {
                                        cardIsTranslate -> "我说给对方"
                                        cardIsRecord -> "预录文本"
                                        else -> "实时字幕"
                                    },
                                    color = InkFaint,
                                    fontSize = 11.sp,
                                    letterSpacing = 1.2.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (cardIsTranslate) {
                                    Text(
                                        text = if (isAst2) "· 同传 2.0" else "· 方舟",
                                        color = InkFaint.copy(alpha = 0.85f),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.warmTapClickable(onClick = onGoTranslationSettings),
                                    )
                                }
                            }
                            if (cardIsTranslate) {
                                // 极简语种对胶囊：点击选源语种 / 点击中间箭头一键互换 / 点击选目标语种
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(PaperLinen)
                                        .border(0.6.dp, Hairline, RoundedCornerShape(10.dp))
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "$srcLangLabel ▾",
                                        color = InkMain,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(7.dp))
                                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.72f) {
                                                onPickSourceLang()
                                            }
                                            .padding(horizontal = 5.dp, vertical = 3.dp),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(PaperSheet)
                                            .warmTapClickable(pressedScale = 0.90f, pressedAlpha = 0.75f) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onSwapLanguages()
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.SwapHoriz,
                                            contentDescription = "互换语种",
                                            tint = Terracotta,
                                            modifier = Modifier.size(13.5.dp),
                                        )
                                    }
                                    Text(
                                        text = "$tgtLangLabel ▾",
                                        color = Terracotta,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(7.dp))
                                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.72f) {
                                                onPickTargetLang()
                                            }
                                            .padding(horizontal = 5.dp, vertical = 3.dp),
                                    )
                                }
                            } else {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // 仅引擎运行且非闭麦态展示「文字合成」入口（待命或闭麦态平滑隐藏，杜绝点进后被拒）
                                    AnimatedVisibility(
                                        visible = cardIsRecord && isRunning && settings.voiceMode == VoiceMode.AI_CHANGE,
                                        enter = fadeIn(tween(180)),
                                        exit = fadeOut(tween(140)),
                                    ) {
                                        Text(
                                            text = "文字合成",
                                            color = Terracotta,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.warmTapClickable(onClick = openTextSheet),
                                        )
                                    }
                                    if (cardIsRecord && m.stagedHasClip) {
                                        val canPreviewNow = isRunning &&
                                            com.phantomvoice.app.engine.VoiceChangerPipeline.canPreviewStagedClip(
                                                m.stagedState,
                                                m.stagedHasClip,
                                            )
                                        Text(
                                            text = "试听",
                                            color = if (canPreviewNow) InkSub else InkFaint,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.warmTapClickable(
                                                enabled = canPreviewNow,
                                                onClick = onPreviewStagedClip,
                                            ),
                                        )
                                        if (m.stagedState == StagedClipState.DONE) {
                                            val canRearmNow = isRunning && settings.voiceMode == VoiceMode.AI_CHANGE
                                            Text(
                                                text = "再备",
                                                color = if (canRearmNow) Sage else InkFaint,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.warmTapClickable(
                                                    enabled = canRearmNow,
                                                    onClick = onRearmStagedClip,
                                                ),
                                            )
                                        }
                                        Text(
                                            text = "清空",
                                            color = InkSub,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.warmTapClickable(
                                                enabled = isRunning,
                                                onClick = onClearStagedClip,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        // 自适应高度陶土竖线引言块（仅呈现本端发言与本端异常；对方状态独立归属下方「听对方」卡片）
                        val displayError = m.lastError.trim()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min),
                            horizontalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(2.5.dp)
                                    .fillMaxHeight()
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            displayError.isNotBlank() -> Rust
                                            cardIsRecord && m.stagedState == StagedClipState.READY -> Sage
                                            cardIsTranslate && m.translatingActive -> Sage
                                            else -> Terracotta.copy(alpha = 0.65f)
                                        },
                                    ),
                            )
                            if (cardIsTranslate && displayError.isBlank() && (m.liveSubtitle.isNotBlank() || m.lastTranslatedText.isNotBlank())) {
                                SelectionContainer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp),
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (m.liveSubtitle.isNotBlank()) {
                                            Text(
                                                text = m.liveSubtitle,
                                                color = InkSub,
                                                fontSize = 12.sp,
                                                lineHeight = 17.sp,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(
                                            text = when {
                                                m.lastTranslatedText.isNotBlank() -> m.lastTranslatedText
                                                m.translatingActive -> "正在译为${tgtLangLabel}…"
                                                else -> "等待输出${tgtLangLabel}译文…"
                                            },
                                            color = if (m.lastTranslatedText.isNotBlank()) InkMain else InkFaint,
                                            fontSize = 14.sp,
                                            lineHeight = 19.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            } else if (cardIsRecord && displayError.isBlank() && m.stagedText.isNotBlank() &&
                                (m.stagedTranslatedText.isNotBlank() || (m.stagedState == StagedClipState.SYNTHESIZING && m.translatingActive))
                            ) {
                                val clipVoiceNote = if (m.stagedHasClip &&
                                    m.stagedSpeakerId.isNotBlank() &&
                                    m.stagedSpeakerId != settings.speakerId
                                ) {
                                    "（已备声线：${DoubaoVoicePresets.displayName(m.stagedSpeakerId, settings.customVoices)}）"
                                } else {
                                    ""
                                }
                                SelectionContainer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp),
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = if (clipVoiceNote.isNotEmpty()) "$clipVoiceNote ${m.stagedText}" else m.stagedText,
                                            color = InkSub,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = m.stagedTranslatedText.ifBlank { "正在译为${recordTgtLabel}…" },
                                            color = if (m.stagedTranslatedText.isNotBlank()) InkMain else InkFaint,
                                            fontSize = 14.sp,
                                            lineHeight = 19.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            } else {
                                val quoteText = when {
                                    displayError.isNotBlank() -> displayError
                                    cardIsRecord && m.stagedText.isNotBlank() -> {
                                        val clipVoiceNote = if (m.stagedHasClip &&
                                            m.stagedSpeakerId.isNotBlank() &&
                                            m.stagedSpeakerId != settings.speakerId
                                        ) {
                                            val clipVoiceName = DoubaoVoicePresets.displayName(m.stagedSpeakerId, settings.customVoices)
                                            "（已备声线：$clipVoiceName）\n"
                                        } else {
                                            ""
                                        }
                                        clipVoiceNote + m.stagedText
                                    }
                                    !cardIsRecord && !cardIsTranslate && m.liveSubtitle.isNotBlank() -> m.liveSubtitle
                                    cardIsTranslate && !settings.isActiveTranslationConfigured() ->
                                        if (isAst2) {
                                            "请先在「设置 → 03 / 04」填写同传 2.0 密钥。"
                                        } else {
                                            "请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key。"
                                        }
                                    cardIsTranslate && !isRunning ->
                                        if (isAst2) {
                                            "启动后开口说${srcLangLabel}，将原声复刻为${tgtLangLabel}发给对方。"
                                        } else {
                                            "启动后开口说${srcLangLabel}，将实时译为${tgtLangLabel}发给对方。"
                                        }
                                    cardIsTranslate ->
                                        "开口说${srcLangLabel}，这里会显示实时双语字幕。"
                                    cardIsRecord && settings.recordTranslateEnabled && !settings.arkTranslation.isConfigured() ->
                                        "请先在「设置 → 04 · 翻译引擎」填入火山方舟 API Key。"
                                    cardIsRecord && !isRunning ->
                                        if (settings.recordTranslateEnabled) {
                                            "先启动变声，再预录或文字合成，将译为${recordTgtLabel}并用当前声线灌入。"
                                        } else {
                                            "先启动变声，再预录或文字合成，去目标应用按住录音即可灌入。"
                                        }
                                    cardIsRecord ->
                                        if (settings.recordTranslateEnabled) {
                                            "点「开始预录」或「文字合成」，将自动译为${recordTgtLabel}并合成当前声线。"
                                        } else {
                                            "点「开始预录」或「文字合成」，备好后去目标应用按住录音即可灌入。"
                                        }
                                    !isRunning ->
                                        "先启动变声，开口说话后这里会显示实时识别字幕。"
                                    else ->
                                        "直接开口说话即可实时变声。"
                                }
                                SelectionContainer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp),
                                ) {
                                    Text(
                                        text = quoteText,
                                        color = when {
                                            displayError.isNotBlank() -> Rust
                                            (cardIsRecord && m.stagedText.isNotBlank()) ||
                                                (!cardIsRecord && !cardIsTranslate && m.liveSubtitle.isNotBlank()) -> InkMain
                                            else -> InkSub
                                        },
                                        fontSize = 13.5.sp,
                                        lineHeight = 20.sp,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // 卡内下半区（三段声道条）：实时对话与实时翻译常驻，滑向录音发送时随 channelStripExpansion (1→0) 丝滑收起
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clipToBounds()
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(
                                constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                            )
                            val visibleH = (placeable.height * channelStripExpansion).roundToInt().coerceAtLeast(0)
                            layout(placeable.width, visibleH) {
                                if (visibleH > 0) {
                                    placeable.placeRelativeWithLayer(0, 0) {
                                        alpha = ((channelStripExpansion - 0.14f) / 0.86f).coerceIn(0f, 1f)
                                        translationY = -6.dp.toPx() * (1f - channelStripExpansion)
                                    }
                                }
                            }
                        },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)
                        Spacer(Modifier.height(10.dp))
                        EditorialSegmentedBar(
                            labels = listOf(
                                if (isTranslate) "实时同传" else "AI 变声",
                                "原声透传",
                                "闭麦静音",
                            ),
                            selectedIndex = when (settings.voiceMode) {
                                VoiceMode.AI_CHANGE -> 0
                                VoiceMode.PASSTHROUGH -> 1
                                VoiceMode.MUTE -> 2
                            },
                            activeColors = listOf(Terracotta, Ochre, Rust),
                            height = 38.dp,
                            cornerRadius = 12.dp,
                            fontSize = 12.sp,
                            onSelect = { idx ->
                                onSelectMode(
                                    when (idx) {
                                        0 -> VoiceMode.AI_CHANGE
                                        1 -> VoiceMode.PASSTHROUGH
                                        else -> VoiceMode.MUTE
                                    },
                                )
                            },
                        )
                    }
                }
            }

            // 锚点二：底部统一暖纸分组配置大卡（全屏仅 2 张规整大卡，实时翻译内「听对方」行 1:1 丝滑展开，一屏完美容纳零截断）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(anchoredSwipeModifier)
                    .padding(horizontal = PageHorizontalPadding)
                    .padding(bottom = 10.dp),
            ) {
                Spacer(Modifier.height(10.dp))

                val ast2VoiceCloneActive = isTranslate && isAst2
                PaperCard(contentPadding = PaddingValues(0.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // 实时翻译（「听对方」）与录音发送（「变声翻译」）共用上行配置槽位：
                        // 实时对话→实时翻译 1:1 丝滑展开；实时翻译↔录音发送保持等高零抖动横向轻淡过渡。
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clipToBounds()
                                .layout { measurable, constraints ->
                                    val placeable = measurable.measure(
                                        constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                                    )
                                    val visibleH = (placeable.height * topConfigRowExpansion).roundToInt().coerceAtLeast(0)
                                    layout(placeable.width, visibleH) {
                                        if (visibleH > 0) {
                                            placeable.placeRelativeWithLayer(0, 0) {
                                                alpha = ((topConfigRowExpansion - 0.14f) / 0.86f).coerceIn(0f, 1f)
                                                translationY = -6.dp.toPx() * (1f - topConfigRowExpansion)
                                            }
                                        }
                                    }
                                },
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    // 错峰淡出/淡入（<=0.48 淡出，>0.48 淡入），消除 0.48 临界点高度塌陷与叠字重影
                                    if (recordConfigBlend <= 0.48f) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .graphicsLayer {
                                                    alpha = (1f - recordConfigBlend / 0.42f).coerceIn(0f, 1f)
                                                    translationX = -8.dp.toPx() * (recordConfigBlend / 0.42f).coerceIn(0f, 1f)
                                                },
                                        ) {
                                            RemoteListenSummaryRow(
                                                settings = settings,
                                                runtime = runtime,
                                                enabled = recordConfigBlend < 0.35f,
                                                onOpenSheet = onOpenRemoteListenSheet,
                                            )
                                        }
                                    }
                                    if (recordConfigBlend > 0.48f) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .graphicsLayer {
                                                    val p = ((recordConfigBlend - 0.50f) / 0.50f).coerceIn(0f, 1f)
                                                    alpha = p
                                                    translationX = 8.dp.toPx() * (1f - p)
                                                },
                                        ) {
                                            RecordTranslateSummaryRow(
                                                settings = settings,
                                                targetLabel = recordTgtLabel,
                                                enabled = recordConfigBlend > 0.65f,
                                                onOpenSheet = onPickRecordTargetLang,
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    thickness = 0.6.dp,
                                    color = HairlineSoft,
                                )
                            }
                        }

                        // 常驻下行：「AI 声线 / 同传声线」摘要行（平滑过渡，杜绝硬跳）
                        AnimatedContent(
                            targetState = ast2VoiceCloneActive,
                            transitionSpec = {
                                fadeIn(tween(180, easing = EditorialEaseOut)) togetherWith fadeOut(tween(120))
                            },
                            label = "voice_summary_row_transition",
                        ) { showAst2Clone ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .warmTapClickable(
                                        pressedScale = 0.985f,
                                        pressedAlpha = 0.78f,
                                        onClick = if (showAst2Clone) onGoTranslationSettings else onOpenVoicePicker,
                                    )
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(if (showAst2Clone) Sage else Terracotta),
                                    )
                                    Text(
                                        text = if (showAst2Clone) "同传声线" else "AI 声线",
                                        color = InkSub,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        letterSpacing = 0.5.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .padding(start = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f, fill = false),
                                        horizontalAlignment = Alignment.End,
                                        verticalArrangement = Arrangement.spacedBy(1.dp),
                                    ) {
                                        Text(
                                            text = if (showAst2Clone) "原声复刻" else currentVoiceName,
                                            fontFamily = FontFamily.Serif,
                                            color = InkMain,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (showAst2Clone) {
                                                "同传 2.0 · 点击切换引擎"
                                            } else {
                                                "豆包 3.0 · $currentVoiceTag"
                                            },
                                            color = InkFaint,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                        contentDescription = if (showAst2Clone) "切换翻译引擎" else "选择声线",
                                        tint = InkFaint,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // 仅异常/静音告警时显示轻提示
                val hasAlert = runtime.telemetry.silenced || runtime.runState == EngineRunState.ERROR
                if (hasAlert) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp, bottom = 14.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Rust.copy(alpha = 0.08f))
                            .border(0.7.dp, Rust.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
                            .warmTapClickable(pressedScale = 0.985f, pressedAlpha = 0.78f, onClick = onGoDiagnostics)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = Rust,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        val alertText = if (runtime.telemetry.silenced) {
                            "录音被静音 · 查看诊断"
                        } else {
                            "引擎异常 · 查看诊断"
                        }
                        Text(
                            text = alertText,
                            color = Rust,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
    }
}

/**
 * 暖纸扫光启动胶囊（替代传统转圈加载器）：
 * 柔和的奶油斜向光泽在陶土胶囊表面缓缓流过，与整机暖纸编辑美学高度统一。
 */
@Composable
private fun StartingShimmerPill() {
    val infinite = rememberInfiniteTransition(label = "start_shimmer")
    val sweep by infinite.animateFloat(
        initialValue = -0.2f,
        targetValue = 1.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "start_shimmer_sweep",
    )
    val textAlpha by infinite.animateFloat(
        initialValue = 0.78f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 820, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "start_shimmer_alpha",
    )

    Box(
        modifier = Modifier
            .widthIn(min = 128.dp)
            .height(42.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Terracotta.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val bandW = size.width * 0.55f
            val startX = sweep * (size.width + bandW) - bandW
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        PaperSheet.copy(alpha = 0.24f),
                        Color.Transparent,
                    ),
                    start = Offset(startX, 0f),
                    end = Offset(startX + bandW, size.height),
                ),
            )
        }
        Text(
            text = "正在启动",
            color = PaperSheet.copy(alpha = textAlpha),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.6.sp,
            modifier = Modifier.padding(horizontal = 28.dp),
        )
    }
}

/**
 * 主屏 5 瓣有机声波呼吸徽章（内嵌 `R.drawable.voice_logo`）：
 * - 内部头像端庄正向不转圈，外圈 5 瓣波浪以阻尼物理流体平滑启停（停止时缓缓停稳，零生硬弹回）；
 * - 启动就绪瞬间从波浪边缘向外荡出一圈极克制的陶土涟漪。
 */
@Composable
private fun WavyVoiceEmblem(
    rimColor: Color,
    spinDurationMs: Int,
    isStarting: Boolean,
    isRunning: Boolean,
    isTabVisible: Boolean,
    injectProgress: Float,
    dimmed: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val logoImg: ImageBitmap? by produceState(initialValue = VoiceLogoCache.peek(), key1 = context) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { VoiceLogoCache.getOrLoad(context) }
        }
    }
    val wavePath = remember { Path() }
    val ripplePath = remember { Path() }

    val targetSpeedDegPerSec = when {
        !isTabVisible -> 0f
        isStarting -> 48f
        spinDurationMs > 0 -> 360f / (spinDurationMs / 1000f)
        else -> 0f
    }
    val targetBreathFactor = when {
        !isTabVisible -> 0f
        isStarting -> 0.72f
        spinDurationMs > 0 -> 1f
        else -> 0f
    }

    var waveAngleDeg by remember { mutableFloatStateOf(0f) }
    var currentSpeedDegPerSec by remember { mutableFloatStateOf(0f) }
    var breathPhaseRad by remember { mutableFloatStateOf(0f) }
    var breathFactor by remember { mutableFloatStateOf(0f) }

    val latestTargetSpeed by rememberUpdatedState(targetSpeedDegPerSec)
    val latestTargetBreath by rememberUpdatedState(targetBreathFactor)

    LaunchedEffect(isTabVisible, targetSpeedDegPerSec > 0f, targetBreathFactor > 0f) {
        if (!isTabVisible) {
            currentSpeedDegPerSec = 0f
            breathFactor = 0f
            return@LaunchedEffect
        }
        var lastNs = 0L
        while (true) {
            val keepGoing = withFrameNanos { frameNs ->
                val dt = if (lastNs == 0L) 0.016f else ((frameNs - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastNs = frameNs
                val k = 1f - exp(-dt * 5.2f)
                val tSpeed = latestTargetSpeed
                val tBreath = latestTargetBreath
                currentSpeedDegPerSec += (tSpeed - currentSpeedDegPerSec) * k
                breathFactor += (tBreath - breathFactor) * k
                if (tSpeed == 0f && currentSpeedDegPerSec < 0.25f) currentSpeedDegPerSec = 0f
                if (tBreath == 0f && breathFactor < 0.005f) breathFactor = 0f

                waveAngleDeg = (waveAngleDeg + currentSpeedDegPerSec * dt) % 360f
                val breathOmega = if (currentSpeedDegPerSec > 55f) 4.2f else 2.1f
                if (breathFactor > 0f) {
                    breathPhaseRad = (breathPhaseRad + breathOmega * dt) % (2f * Math.PI.toFloat())
                }
                currentSpeedDegPerSec > 0f || breathFactor > 0f || tSpeed > 0f || tBreath > 0f
            }
            if (!keepGoing) break
        }
    }

    // 启动就绪瞬间荡出一圈克制的陶土涟漪（若中途停止/报错立即复位 1f，绝不留静止残影）
    val rippleProgress = remember { Animatable(1f) }
    var prevRunning by remember { mutableStateOf(isRunning) }
    LaunchedEffect(isRunning) {
        if (isRunning && !prevRunning) {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 720, easing = EditorialEaseOut),
            )
        } else if (!isRunning) {
            rippleProgress.snapTo(1f)
        }
        prevRunning = isRunning
    }

    val logoAlpha by animateFloatAsState(
        targetValue = if (dimmed) 0.62f else 1f,
        animationSpec = tween(durationMillis = 240, easing = EditorialEaseOut),
        label = "emblem_logo_alpha",
    )

    Box(
        modifier = Modifier
            .size(104.dp)
            .warmTapClickable(pressedScale = 0.94f, pressedAlpha = 0.90f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val cy = h / 2f
            val outerLimit = min(w, h) / 2f - 9.dp.toPx()
            val breath01 = ((sin(breathPhaseRad.toDouble()).toFloat() + 1f) * 0.5f) * breathFactor
            val waveAmp = outerLimit * (0.048f + 0.058f * breath01)
            val baseR = outerLimit - waveAmp
            val steps = 144
            val petals = 5
            val rotRad = Math.toRadians(waveAngleDeg.toDouble())
            wavePath.reset()
            for (i in 0..steps) {
                val theta = (2.0 * Math.PI * i) / steps
                val r = baseR + waveAmp * sin(petals * (theta - rotRad)).toFloat()
                val x = cx + r * cos(theta).toFloat()
                val y = cy + r * sin(theta).toFloat()
                if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            wavePath.close()

            // 启动就绪涟漪：严格贴合主屏徽章的同相位 5 瓣有机波浪轮廓向外柔顺荡开渐隐（8dp 外扩防容器边缘裁切）
            val rp = rippleProgress.value
            if (rp < 0.995f) {
                val expandPx = 8.dp.toPx() * rp
                val rippleBaseR = baseR + expandPx
                val rippleWaveAmp = waveAmp * (1f + 0.14f * rp)
                ripplePath.reset()
                for (i in 0..steps) {
                    val theta = (2.0 * Math.PI * i) / steps
                    val r = rippleBaseR + rippleWaveAmp * sin(petals * (theta - rotRad)).toFloat()
                    val x = cx + r * cos(theta).toFloat()
                    val y = cy + r * sin(theta).toFloat()
                    if (i == 0) ripplePath.moveTo(x, y) else ripplePath.lineTo(x, y)
                }
                ripplePath.close()
                drawPath(
                    path = ripplePath,
                    color = rimColor.copy(alpha = (1f - rp) * 0.44f),
                    style = Stroke(width = (2.2f * (1f - rp * 0.55f)).dp.toPx()),
                )
            }

            drawPath(path = wavePath, color = PaperSheet)
            val resolvedLogo = logoImg
            if (resolvedLogo != null) {
                clipPath(wavePath) {
                    val breathScale = 1f + 0.016f * breath01
                    val side = (outerLimit * 2.02f * breathScale).roundToInt().coerceAtLeast(1)
                    val left = (cx - side / 2f).roundToInt()
                    val top = (cy - side / 2f).roundToInt()
                    drawImage(
                        image = resolvedLogo,
                        dstOffset = IntOffset(left, top),
                        dstSize = IntSize(side, side),
                        alpha = logoAlpha,
                    )
                }
            }
            drawPath(
                path = wavePath,
                color = rimColor,
                style = Stroke(width = 2.dp.toPx()),
            )

            if (injectProgress in 0f..1f) {
                val pad = 4.5.dp.toPx()
                drawArc(
                    color = Terracotta,
                    startAngle = -90f,
                    sweepAngle = 360f * injectProgress,
                    useCenter = false,
                    topLeft = Offset(pad, pad),
                    size = Size(w - pad * 2, h - pad * 2),
                    style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun SlidingSceneTabBar(
    progress: Float,
    onSelectSceneMode: (SceneMode) -> Unit,
) {
    val clamped = progress.coerceIn(0f, 2f)
    val tabs = listOf(
        SceneMode.REALTIME_CHAT to "实时对话",
        SceneMode.TRANSLATE to "实时翻译",
        SceneMode.RECORD_SEND to "录音发送",
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp),
    ) {
        val colW = maxWidth / tabs.size.toFloat()
        val barW = colW * 0.56f
        val barOffsetX = colW * clamped + (colW - barW) / 2f

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { idx, (mode, title) ->
                val proximity = (1f - abs(clamped - idx)).coerceIn(0f, 1f)
                val active = proximity >= 0.5f
                val color = lerp(InkFaint, InkMain, proximity)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelectSceneMode(mode) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = title,
                        fontFamily = if (active) FontFamily.Serif else FontFamily.SansSerif,
                        color = color,
                        fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(x = barOffsetX)
                .width(barW)
                .height(2.dp)
                .clip(CircleShape)
                .background(Terracotta),
        )
    }
}

/**
 * 底部暖纸分组卡内的「听对方」摘要行（方案 A）：
 * - 与下方「AI 声线」行 100% 镜像对称（左：色点 + 标题；右：摘要 + 箭头），点击整行滑出暖纸「听对方设置」抽屉。
 */
@Composable
private fun RemoteListenSummaryRow(
    settings: PhantomSettings,
    runtime: RuntimeSnapshot,
    enabled: Boolean = true,
    onOpenSheet: () -> Unit,
) {
    val remoteOn = settings.remoteListenEnabled
    val hasRemoteErr = remoteOn && runtime.remoteLastError.isNotBlank()
    val (effRemoteSrc, effRemoteTgt) = remember(
        settings.remoteSourceLang,
        settings.remoteTargetLang,
        settings.translationEngine,
    ) {
        TranslationLanguages.resolveRemotePair(
            settings.remoteSourceLang,
            settings.remoteTargetLang,
            settings.translationEngine,
        )
    }
    val directionSummary = remember(effRemoteSrc, effRemoteTgt) {
        val s = if (effRemoteSrc == TranslationLanguages.AUTO) "自动" else TranslationLanguages.displayName(effRemoteSrc)
        val t = TranslationLanguages.displayName(effRemoteTgt)
        "$s → $t"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .warmTapClickable(
                enabled = enabled,
                pressedScale = 0.985f,
                pressedAlpha = 0.78f,
                onClick = onOpenSheet,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            hasRemoteErr -> Rust
                            remoteOn -> Sage
                            else -> InkFaint.copy(alpha = 0.45f)
                        },
                    ),
            )
            Text(
                text = "听对方",
                color = InkSub,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
            )
        }

        Row(
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = if (remoteOn) directionSummary else "已关闭",
                    fontFamily = FontFamily.Serif,
                    color = if (remoteOn) InkMain else InkSub,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        hasRemoteErr -> "异常 · 点击查看"
                        !remoteOn -> "点击开启字幕或译文播报"
                        settings.remoteVoiceDubbingEnabled && settings.remoteSubtitleOverlayEnabled -> "翻译声音 · 开字幕"
                        settings.remoteVoiceDubbingEnabled -> "翻译声音 · 纯语音"
                        !settings.remoteSubtitleOverlayEnabled -> "对方原声 · 字幕已关"
                        else -> "对方原声 · 开字幕"
                    },
                    color = if (hasRemoteErr) Rust else InkFaint,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "打开听对方设置",
                tint = InkFaint,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * 底部暖纸分组卡内的「变声翻译」摘要行（录音发送专属）：
 * - 与「听对方」及「AI 声线」保持 100% 镜像对称（左：色点 + 标题；右：摘要 + 箭头），
 *   点击整行弹出暖纸「预录变声翻译」开关与语种抽屉。
 */
@Composable
private fun RecordTranslateSummaryRow(
    settings: PhantomSettings,
    targetLabel: String,
    enabled: Boolean = true,
    onOpenSheet: () -> Unit,
) {
    val trOn = settings.recordTranslateEnabled
    val missingArkKey = trOn && !settings.arkTranslation.isConfigured()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .warmTapClickable(
                enabled = enabled,
                pressedScale = 0.985f,
                pressedAlpha = 0.78f,
                onClick = onOpenSheet,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            missingArkKey -> Rust
                            trOn -> Sage
                            else -> InkFaint.copy(alpha = 0.45f)
                        },
                    ),
            )
            Text(
                text = "变声翻译",
                color = InkSub,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
            )
        }

        Row(
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = if (trOn) "译为$targetLabel" else "已关闭",
                    fontFamily = FontFamily.Serif,
                    color = if (trOn) InkMain else InkSub,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        missingArkKey -> "需先填方舟 Key"
                        trOn -> "自动识别 · 译后变声"
                        else -> "原语种合成 · 点击开启"
                    },
                    color = if (missingArkKey) Rust else InkFaint,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "打开预录翻译设置",
                tint = InkFaint,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

