package com.phantomvoice.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.phantomvoice.app.BuildConfig
import com.phantomvoice.app.bridge.ShizukuAvailability
import com.phantomvoice.app.bridge.ShizukuStatus
import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.DownlinkAudioTrack
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.mcp.McpRuntimeSnapshot
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.translation.TranslationEngineType
import kotlinx.coroutines.delay

// =============================================================================
// Tab 3：编辑式分章设置（统一 L1 棉纸卡片 + API 智能折叠 + 专属手册与诊断）
// =============================================================================

@Composable
internal fun SettingsTab(
    settings: PhantomSettings,
    settingsCorrupted: Boolean,
    isTabVisible: Boolean,
    runtime: RuntimeSnapshot,
    shizukuStatus: ShizukuStatus,
    mcpRuntime: McpRuntimeSnapshot,
    previewStatus: String,
    previewBusy: Boolean,
    translationTestStatus: String,
    translationTestBusy: Boolean,
    liveInterpret2TestStatus: String,
    liveInterpret2TestBusy: Boolean,
    hasOverlayPermission: Boolean,
    hasBatteryWhitelist: Boolean,
    initialExpandDiagnostics: Boolean,
    onUpdate: ((PhantomSettings) -> PhantomSettings) -> Unit,
    onResetCorruptedSettings: () -> Unit,
    onSwitchBackendMode: (BridgeBackendMode) -> Unit,
    onRequestShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRefreshShizuku: () -> Unit,
    onToggleMcp: (Boolean) -> Unit,
    onRegenerateMcpToken: () -> Unit,
    onUpdateMcpPort: (Int) -> Unit,
    onTestPreview: (apiKeyOverride: String) -> Unit,
    onTestTranslation: (apiKeyOverride: String, modelOverride: String) -> Unit,
    onTestLiveInterpret2: (astApiKeyOverride: String, asrApiKeyOverride: String) -> Unit,
    onOpenManual: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isApiConfigured = settings.effectiveAsrConfig().isConfigured() && settings.effectiveTtsConfig().isConfigured()
    val isTranslationConfigured = settings.isActiveTranslationConfigured()

    // V4.1/M08：密钥与模型输入框持有本地即时编辑态 + 待追平目标，慢写入时忽略迟到的旧保存回显不吞字
    var asrKeyInput by remember { mutableStateOf(settings.doubaoAsr.apiKey) }
    var asrKeyPending by remember { mutableStateOf<String?>(null) }
    var arkKeyInput by remember { mutableStateOf(settings.arkTranslation.apiKey) }
    var arkKeyPending by remember { mutableStateOf<String?>(null) }
    var arkModelInput by remember { mutableStateOf(settings.arkTranslation.model) }
    var arkModelPending by remember { mutableStateOf<String?>(null) }
    var ast2KeyInput by remember { mutableStateOf(settings.liveInterpret2.apiKey) }
    var ast2KeyPending by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(settings.doubaoAsr.apiKey) {
        val persisted = settings.doubaoAsr.apiKey
        if (asrKeyPending == null) {
            if (asrKeyInput != persisted) asrKeyInput = persisted
        } else if (persisted == asrKeyPending) {
            asrKeyPending = null
        }
    }
    LaunchedEffect(settings.arkTranslation.apiKey) {
        val persisted = settings.arkTranslation.apiKey
        if (arkKeyPending == null) {
            if (arkKeyInput != persisted) arkKeyInput = persisted
        } else if (persisted == arkKeyPending) {
            arkKeyPending = null
        }
    }
    LaunchedEffect(settings.arkTranslation.model) {
        val persisted = settings.arkTranslation.model
        if (arkModelPending == null) {
            if (arkModelInput != persisted) arkModelInput = persisted
        } else if (persisted == arkModelPending) {
            arkModelPending = null
        }
    }
    LaunchedEffect(settings.liveInterpret2.apiKey) {
        val persisted = settings.liveInterpret2.apiKey
        if (ast2KeyPending == null) {
            if (ast2KeyInput != persisted) ast2KeyInput = persisted
        } else if (persisted == ast2KeyPending) {
            ast2KeyPending = null
        }
    }
    LaunchedEffect(isTabVisible) {
        if (!isTabVisible) {
            asrKeyPending = null
            arkKeyPending = null
            arkModelPending = null
            ast2KeyPending = null
            asrKeyInput = settings.doubaoAsr.apiKey
            arkKeyInput = settings.arkTranslation.apiKey
            arkModelInput = settings.arkTranslation.model
            ast2KeyInput = settings.liveInterpret2.apiKey
        }
    }

    // 仅在首次进入时决定默认折叠态，避免用户输入第 1 个字符时卡片突然自动合上
    var acousticsExpanded by remember { mutableStateOf(false) }
    var apiExpanded by remember { mutableStateOf(!isApiConfigured) }
    var arkExpanded by remember { mutableStateOf(false) }
    var confirmResetCorrupted by remember { mutableStateOf(false) }

    val scrollState = rememberScrollState()
    // 仅在用户手指真实拖拽滚动时收起键盘；绝不误拦截输入法弹出时 Compose 自动 BringIntoView 滚屏！
    LaunchedEffect(scrollState) {
        scrollState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                focusManager.clearFocus()
                keyboardController?.hide()
            }
        }
    }
    var showAsrKey by remember { mutableStateOf(false) }
    var showArkKey by remember { mutableStateOf(false) }
    var showAst2Key by remember { mutableStateOf(false) }
    var mcpExpanded by remember(settings.mcpServerEnabled) { mutableStateOf(settings.mcpServerEnabled) }
    var showMcpToken by remember { mutableStateOf(false) }
    var editingPort by remember { mutableStateOf(false) }

    // U02：切离设置页、App 退后台或折叠卡片时自动恢复遮挡所有已展开的密钥与 MCP Token
    LaunchedEffect(isTabVisible) {
        if (!isTabVisible) {
            showAsrKey = false
            showArkKey = false
            showAst2Key = false
            showMcpToken = false
        }
    }
    LaunchedEffect(apiExpanded) {
        if (!apiExpanded) showAsrKey = false
    }
    LaunchedEffect(arkExpanded) {
        if (!arkExpanded) {
            showArkKey = false
            showAst2Key = false
        }
    }
    LaunchedEffect(mcpExpanded) {
        if (!mcpExpanded) showMcpToken = false
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                showAsrKey = false
                showArkKey = false
                showAst2Key = false
                showMcpToken = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var portDraft by remember(settings.mcpServerPort) { mutableStateOf(settings.mcpServerPort.toString()) }
    var copiedHint by remember { mutableStateOf("") }
    var aboutCopiedHint by remember { mutableStateOf("") }
    var showDiagnostics by remember(initialExpandDiagnostics) { mutableStateOf(initialExpandDiagnostics) }
    var diagnosticsSectionY by remember { mutableIntStateOf(0) }

    LaunchedEffect(initialExpandDiagnostics) {
        if (initialExpandDiagnostics) {
            showDiagnostics = true
            delay(180L)
            val targetY = (diagnosticsSectionY - 24).coerceAtLeast(0)
            if (targetY > 0) {
                scrollState.animateScrollTo(targetY)
            }
        }
    }

    LaunchedEffect(copiedHint) {
        if (copiedHint.isNotEmpty()) {
            delay(1800)
            copiedHint = ""
        }
    }
    LaunchedEffect(aboutCopiedHint) {
        if (aboutCopiedHint.isNotEmpty()) {
            delay(1800)
            aboutCopiedHint = ""
        }
    }

    fun copyToClipboard(label: String, text: String, hint: String, sensitive: Boolean = false) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, text).apply {
            if (sensitive) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        cm.setPrimaryClip(clip)
        copiedHint = hint
    }

    fun openExternalUrl(url: String, fallbackCopyLabel: String) {
        val opened = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }.isSuccess
        if (!opened) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(fallbackCopyLabel, url))
            aboutCopiedHint = "已复制$fallbackCopyLabel：$url"
        }
    }

    fun openContactEmail(email: String) {
        val opened = runCatching {
            context.startActivity(Intent(Intent.ACTION_SENDTO, "mailto:$email".toUri()))
        }.isSuccess
        if (!opened) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("联系邮箱", email))
            aboutCopiedHint = "未检测到邮件应用，已复制邮箱：$email"
        }
    }

    @SuppressLint("BatteryLife")
    fun openBatteryKeepAliveSettings() {
        val reqIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            "package:${context.packageName}".toUri(),
        )
        val ok = runCatching { context.startActivity(reqIntent) }.isSuccess
        if (!ok) {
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                )
            }
            .verticalScroll(scrollState)
            .padding(horizontal = PageHorizontalPadding, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        // C03：本地配置文件损坏不可读时显式警示并阻断假保存，仅在用户二次确认后重置为干净默认配置
        if (settingsCorrupted) {
            PaperCard(
                contentPadding = PaddingValues(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "本地配置文件异常，已保护原数据未覆写",
                        color = Rust,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "当前展示的是内存默认配置，新修改暂不会落盘。若无需手动抢救原文件，请点击下方确认恢复默认配置后再重新填写。",
                        color = InkSub,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    if (!confirmResetCorrupted) {
                        OutlinedButton(
                            onClick = { confirmResetCorrupted = true },
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(0.8.dp, Rust.copy(alpha = 0.6f)),
                        ) {
                            Text("恢复默认配置…", color = Rust, fontSize = 12.5.sp)
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    confirmResetCorrupted = false
                                    asrKeyPending = null
                                    arkKeyPending = null
                                    arkModelPending = null
                                    ast2KeyPending = null
                                    onResetCorruptedSettings()
                                },
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Rust, contentColor = PaperSheet),
                            ) {
                                Text("确认清空并重置", fontSize = 12.5.sp)
                            }
                            OutlinedButton(
                                onClick = { confirmResetCorrupted = false },
                                shape = RoundedCornerShape(18.dp),
                            ) {
                                Text("取消", color = InkSub, fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
        }

        // 01 · 运行模式与浮窗
        Column {
            SectionEyebrow("01 · 运行模式与浮窗")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                // 底层音频桥授权模式（Root KernelSU ↔ 免 Root Shizuku 双模式热切）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("音频桥授权模式", color = InkMain, fontSize = 14.sp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(PaperLinen)
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        val isShizuku = settings.bridgeBackendMode == BridgeBackendMode.SHIZUKU
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (!isShizuku) PaperSheet else Color.Transparent)
                                .border(
                                    0.6.dp,
                                    if (!isShizuku) Hairline else Color.Transparent,
                                    RoundedCornerShape(8.dp),
                                )
                                .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.75f) {
                                    onSwitchBackendMode(BridgeBackendMode.ROOT_KSU)
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Root（KernelSU）",
                                color = if (!isShizuku) Terracotta else InkSub,
                                fontSize = 12.sp,
                                fontWeight = if (!isShizuku) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isShizuku) PaperSheet else Color.Transparent)
                                .border(
                                    0.6.dp,
                                    if (isShizuku) Hairline else Color.Transparent,
                                    RoundedCornerShape(8.dp),
                                )
                                .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.75f) {
                                    onSwitchBackendMode(BridgeBackendMode.SHIZUKU)
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Shizuku（免 Root）",
                                color = if (isShizuku) Terracotta else InkSub,
                                fontSize = 12.sp,
                                fontWeight = if (isShizuku) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                    }

                    if (settings.bridgeBackendMode == BridgeBackendMode.SHIZUKU) {
                        val statusDot = when (shizukuStatus.availability) {
                            ShizukuAvailability.READY -> Sage
                            ShizukuAvailability.NEEDS_PERMISSION -> Terracotta
                            else -> InkFaint.copy(alpha = 0.55f)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(statusDot),
                                )
                                Text(
                                    text = shizukuStatus.summary,
                                    color = if (shizukuStatus.isReady) Sage else InkSub,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                )
                            }
                            when (shizukuStatus.availability) {
                                ShizukuAvailability.NEEDS_PERMISSION -> {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Terracotta)
                                            .warmTapClickable(onClick = onRequestShizuku)
                                            .padding(horizontal = 11.dp, vertical = 5.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "授权",
                                            color = PaperSheet,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                                ShizukuAvailability.NOT_RUNNING -> {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(TerracottaSoft)
                                            .border(0.6.dp, Terracotta.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                            .warmTapClickable(onClick = onOpenShizuku)
                                            .padding(horizontal = 11.dp, vertical = 5.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "打开",
                                            color = Terracotta,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                                else -> {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(PaperLinen)
                                            .border(0.6.dp, Hairline, RoundedCornerShape(14.dp))
                                            .warmTapClickable(onClick = onRefreshShizuku)
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "刷新",
                                            color = InkSub,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "通过 Root 按需启动音频桥，停机即自动回收",
                            color = InkFaint,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }

                CardInsetDivider()

                WarmSwitchRow(
                    title = "悬浮球",
                    subtitle = if (hasOverlayPermission) "单击展开 · 长按贴边 · 点空白收起" else "未授予悬浮窗权限",
                    checked = settings.floatingOverlayEnabled,
                    onCheckedChange = { on -> onUpdate { it.copy(floatingOverlayEnabled = on) } },
                )
                if (!hasOverlayPermission) {
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                "package:${context.packageName}".toUri(),
                            )
                            runCatching { context.startActivity(intent) }
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, Terracotta.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    ) {
                        Text("开启悬浮窗权限", color = Terracotta, fontSize = 12.sp)
                    }
                }
                AnimatedVisibility(visible = settings.floatingOverlayEnabled) {
                    Column {
                        CardInsetDivider()
                        WarmSwitchRow(
                            title = "贴边液态吸附",
                            subtitle = "贴边停靠与拽离时的磁吸动效",
                            checked = settings.overlayEdgeGravityEnabled,
                            onCheckedChange = { on -> onUpdate { it.copy(overlayEdgeGravityEnabled = on) } },
                        )
                    }
                }
                CardInsetDivider()
                WarmSwitchRow(
                    title = "灌入完成轻震提醒",
                    subtitle = "录音发送灌入完成后轻震提示松手",
                    checked = settings.vibrateOnInjectDone,
                    onCheckedChange = { on -> onUpdate { it.copy(vibrateOnInjectDone = on) } },
                )
            }
        }

        // 02 · 声学与收音（默认折叠极简摘要，点开为人话三档场景预设，零工程师术语）
        Column {
            val micPresetIdx = when {
                settings.vadRmsThreshold <= 265 -> 0
                settings.vadRmsThreshold <= 400 -> 1
                else -> 2
            }
            val micEnvLabel = when (micPresetIdx) {
                0 -> "灵敏"
                1 -> "均衡"
                else -> "抗噪"
            }
            val pacePresetIdx = when {
                settings.endpointSilenceMs <= 340 -> 0
                settings.endpointSilenceMs <= 520 -> 1
                else -> 2
            }
            val paceLabel = when (pacePresetIdx) {
                0 -> "极速"
                1 -> "标准"
                else -> "从容"
            }
            val selectedTracks = settings.effectiveRemoteCaptureTracks()
            val engineRunning = runtime.runState == EngineRunState.RUNNING
            val micTriggeredNow = engineRunning &&
                (runtime.metrics.vadSpeaking || runtime.telemetry.micRms >= settings.vadRmsThreshold)

            SectionEyebrow("02 · 声学与收音")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) {
                            acousticsExpanded = !acousticsExpanded
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        engineRunning && runtime.telemetry.silenced -> Rust
                                        micTriggeredNow -> Terracotta
                                        else -> Sage
                                    },
                                ),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "收音与断句",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (acousticsExpanded) {
                                    "按环境噪音、语速和对方拾音轨微调"
                                } else {
                                    "${micEnvLabel}收音 · ${paceLabel}节奏 · ${selectedTracks.size}轨拾音"
                                },
                                color = InkFaint,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (acousticsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(19.dp),
                    )
                }

                AnimatedVisibility(visible = acousticsExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 1. 环境收音（三档人话预设 + 运行中微电平反馈条）
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("环境收音", color = InkMain, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                                if (engineRunning) {
                                    Text(
                                        text = when {
                                            runtime.telemetry.silenced -> "麦克风被系统静音"
                                            micTriggeredNow -> "正在收音"
                                            else -> "环境安静"
                                        },
                                        color = when {
                                            runtime.telemetry.silenced -> Rust
                                            micTriggeredNow -> Terracotta
                                            else -> InkFaint
                                        },
                                        fontSize = 11.5.sp,
                                        fontWeight = if (micTriggeredNow) FontWeight.Medium else FontWeight.Normal,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(PaperLinen)
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                listOf(
                                    Triple(0, "灵敏", 220),
                                    Triple(1, "均衡", 320),
                                    Triple(2, "抗噪", 480),
                                ).forEach { (idx, label, rmsValue) ->
                                    val sel = micPresetIdx == idx
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (sel) PaperSheet else Color.Transparent)
                                            .border(
                                                0.6.dp,
                                                if (sel) Hairline else Color.Transparent,
                                                RoundedCornerShape(8.dp),
                                            )
                                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.72f) {
                                                onUpdate { it.copy(vadRmsThreshold = rmsValue) }
                                            }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (sel) Terracotta else InkSub,
                                            fontSize = 12.5.sp,
                                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    }
                                }
                            }
                            if (engineRunning) {
                                val meterScale = 900f
                                val rawFraction = (runtime.telemetry.micRms / meterScale).coerceIn(0f, 1f)
                                val animatedLevel by animateFloatAsState(
                                    targetValue = rawFraction,
                                    animationSpec = tween(durationMillis = 120),
                                    label = "micMeterLevel",
                                )
                                val thresholdFraction = (settings.vadRmsThreshold / meterScale).coerceIn(0.08f, 0.92f)
                                Canvas(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp),
                                ) {
                                    val radius = CornerRadius(size.height / 2f, size.height / 2f)
                                    drawRoundRect(
                                        color = PaperLinen,
                                        cornerRadius = radius,
                                    )
                                    val fillW = (size.width * animatedLevel).coerceAtLeast(0f)
                                    if (fillW > 0.5f) {
                                        drawRoundRect(
                                            color = if (micTriggeredNow) Terracotta else Sage.copy(alpha = 0.75f),
                                            size = Size(fillW, size.height),
                                            cornerRadius = radius,
                                        )
                                    }
                                    val tickX = size.width * thresholdFraction
                                    drawLine(
                                        color = InkSub.copy(alpha = 0.55f),
                                        start = Offset(tickX, 0f),
                                        end = Offset(tickX, size.height),
                                        strokeWidth = 2.dp.toPx(),
                                    )
                                }
                            }
                            Text(
                                text = "安静选灵敏，有风扇或杂音选抗噪",
                                color = InkFaint,
                                fontSize = 11.5.sp,
                            )
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 2. 说话断句节奏（三档人话预设）
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("说话断句节奏", color = InkMain, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(PaperLinen)
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                listOf(
                                    Triple(0, "极速", 300),
                                    Triple(1, "标准", 400),
                                    Triple(2, "从容", 700),
                                ).forEach { (idx, label, msValue) ->
                                    val sel = pacePresetIdx == idx
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (sel) PaperSheet else Color.Transparent)
                                            .border(
                                                0.6.dp,
                                                if (sel) Hairline else Color.Transparent,
                                                RoundedCornerShape(8.dp),
                                            )
                                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.72f) {
                                                onUpdate { it.copy(endpointSilenceMs = msValue) }
                                            }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (sel) Terracotta else InkSub,
                                            fontSize = 12.5.sp,
                                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    }
                                }
                            }
                            Text(
                                text = "语速快选极速，慢语速选从容（同传 2.0 自动断句）",
                                color = InkFaint,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                            )
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 3. 长句边说边变开关
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text("长句边说边变", color = InkMain, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    text = "实时对话提前出声，关闭则整句说完再变",
                                    color = InkFaint,
                                    fontSize = 11.5.sp,
                                )
                            }
                            Switch(
                                checked = settings.realtimeIncrementalEnabled,
                                onCheckedChange = { on -> onUpdate { it.copy(realtimeIncrementalEnabled = on) } },
                                colors = warmSwitchColors(),
                            )
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 4. 对方字幕下行拾音轨（4 条 Android 通用音轨自由多选，默认排除游戏音效）
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("对方听译拾音轨", color = InkMain, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                                if (selectedTracks != DownlinkAudioTrack.DEFAULT_SET) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(PaperLinen)
                                            .border(0.6.dp, Hairline, RoundedCornerShape(10.dp))
                                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.75f) {
                                                onUpdate { it.copy(remoteCaptureTracks = DownlinkAudioTrack.DEFAULT_SET) }
                                            }
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = "恢复默认",
                                            color = Terracotta,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                } else {
                                    Text(
                                        text = "已选 ${selectedTracks.size}/4 轨",
                                        color = InkFaint,
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                DownlinkAudioTrack.entries.forEach { track ->
                                    val checked = track in selectedTracks
                                    val isLastRemaining = checked && selectedTracks.size <= 1
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(11.dp))
                                            .background(if (checked) TerracottaSoft.copy(alpha = 0.55f) else PaperLinen)
                                            .border(
                                                width = 0.65.dp,
                                                color = if (checked) Terracotta.copy(alpha = 0.42f) else Hairline,
                                                shape = RoundedCornerShape(11.dp),
                                            )
                                            .warmTapClickable(
                                                enabled = !isLastRemaining,
                                                pressedScale = 0.985f,
                                                pressedAlpha = 0.78f,
                                            ) {
                                                onUpdate { it.toggleRemoteCaptureTrack(track) }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 9.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(end = 10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    text = track.label,
                                                    color = if (checked) InkMain else InkSub,
                                                    fontSize = 13.sp,
                                                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                                )
                                                if (isLastRemaining) {
                                                    Text(
                                                        text = "至少留 1 轨",
                                                        color = InkFaint,
                                                        fontSize = 10.5.sp,
                                                    )
                                                }
                                            }
                                            Text(
                                                text = track.subtitle,
                                                color = InkFaint,
                                                fontSize = 11.sp,
                                                lineHeight = 15.sp,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    when {
                                                        isLastRemaining -> Terracotta.copy(alpha = 0.55f)
                                                        checked -> Terracotta
                                                        else -> PaperSheet
                                                    },
                                                )
                                                .border(
                                                    width = 0.8.dp,
                                                    color = if (checked) Color.Transparent else Hairline,
                                                    shape = CircleShape,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            if (checked) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = null,
                                                    tint = PaperSheet,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Text(
                                text = if (engineRunning) {
                                    "勾选音轨用于听对方；开启翻译声音时会静音所选原声（实时生效）"
                                } else {
                                    "勾选音轨用于听对方；开启翻译声音时会静音所选原声"
                                },
                                color = InkFaint,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                }
            }
        }

        // 03 · 豆包语音服务（已配置默认折叠为精致摘要行，未配置自动展开）
        Column {
            SectionEyebrow("03 · 豆包语音服务")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) { apiExpanded = !apiExpanded }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (isApiConfigured) Sage else Terracotta),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (isApiConfigured) "豆包语音 3.0 · 已配置" else "豆包语音 3.0 · 未配置",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (apiExpanded) "语音识别与合成" else "点击配置密钥或试听",
                                color = InkSub,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (apiExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(19.dp),
                    )
                }

                AnimatedVisibility(visible = apiExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        @Suppress("DEPRECATION")
                        OutlinedTextField(
                            value = asrKeyInput,
                            onValueChange = { v ->
                                asrKeyInput = v
                                asrKeyPending = v
                                onUpdate {
                                    it.copy(
                                        doubaoAsr = it.doubaoAsr.copy(apiKey = v),
                                    )
                                }
                            },
                            label = { Text("火山引擎 API Key") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = warmTextFieldColors(),
                            visualTransformation = if (showAsrKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showAsrKey = !showAsrKey }) {
                                    Icon(
                                        if (showAsrKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = null,
                                        tint = InkSub,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Button(
                            onClick = { onTestPreview(asrKeyInput) },
                            enabled = !previewBusy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(22.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = PaperSheet),
                            contentPadding = PaddingValues(vertical = 12.dp),
                        ) {
                            if (previewBusy) {
                                CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = PaperSheet)
                            } else {
                                Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("测试并试听", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                        }

                        if (previewStatus.isNotBlank()) {
                            Text(
                                text = previewStatus,
                                color = when {
                                    previewStatus.startsWith("试听完成") || previewStatus.startsWith("试听播放中") -> Sage
                                    previewStatus.startsWith("正在") -> InkSub
                                    else -> Terracotta
                                },
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    }
                }
            }
        }

        // 04 · 翻译引擎（双引擎热切：火山方舟翻译 + 3.0 声线 ↔ 豆包同声传译 2.0 原声复刻）
        Column {
            val isAst2Selected = settings.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
            SectionEyebrow("04 · 翻译引擎")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) { arkExpanded = !arkExpanded }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (isTranslationConfigured) Sage else InkFaint.copy(alpha = 0.45f)),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when {
                                    isTranslationConfigured && isAst2Selected -> "同传 2.0 · 已配置"
                                    isTranslationConfigured -> "方舟翻译 · 已配置"
                                    isAst2Selected -> "同传 2.0 · 未配置"
                                    else -> "方舟翻译 · 未配置"
                                },
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (arkExpanded) {
                                    if (isAst2Selected) {
                                        "原声复刻 · 低延迟同传"
                                    } else {
                                        "多语种翻译 · 可选 3.0 声线"
                                    }
                                } else {
                                    "点击切换引擎或配置密钥"
                                },
                                color = InkFaint,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (arkExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(19.dp),
                    )
                }

                AnimatedVisibility(visible = arkExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 双引擎切换栏（方舟翻译 + 3.0 声线 ↔ 同声传译 2.0 端到端）
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("翻译引擎方案", color = InkSub, fontSize = 12.sp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(PaperLinen)
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                val arkSelected = !isAst2Selected
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (arkSelected) PaperSheet else Color.Transparent)
                                        .border(
                                            0.6.dp,
                                            if (arkSelected) Hairline else Color.Transparent,
                                            RoundedCornerShape(8.dp),
                                        )
                                        .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.75f) {
                                            onUpdate { it.copy(translationEngine = TranslationEngineType.ARK_SEED_TRANSLATION) }
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "方舟翻译 + 3.0 声线",
                                        color = if (arkSelected) Terracotta else InkSub,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (arkSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (isAst2Selected) PaperSheet else Color.Transparent)
                                        .border(
                                            0.6.dp,
                                            if (isAst2Selected) Hairline else Color.Transparent,
                                            RoundedCornerShape(8.dp),
                                        )
                                        .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.75f) {
                                            onUpdate { it.copy(translationEngine = TranslationEngineType.LIVE_INTERPRET_2) }
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "同声传译 2.0",
                                        color = if (isAst2Selected) Terracotta else InkSub,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isAst2Selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }

                        if (!isAst2Selected) {
                            @Suppress("DEPRECATION")
                            OutlinedTextField(
                                value = arkKeyInput,
                                onValueChange = { v ->
                                    arkKeyInput = v
                                    arkKeyPending = v
                                    onUpdate {
                                        it.copy(arkTranslation = it.arkTranslation.copy(apiKey = v))
                                    }
                                },
                                label = { Text("火山方舟 API Key") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = warmTextFieldColors(),
                                visualTransformation = if (showArkKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showArkKey = !showArkKey }) {
                                        Icon(
                                            if (showArkKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = null,
                                            tint = InkSub,
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            OutlinedTextField(
                                value = arkModelInput,
                                onValueChange = { v ->
                                    arkModelInput = v
                                    arkModelPending = v
                                    onUpdate {
                                        it.copy(arkTranslation = it.arkTranslation.copy(model = v))
                                    }
                                },
                                label = { Text("模型 / 接入点 ID") },
                                placeholder = { Text(ArkTranslationConfig.DEFAULT_MODEL, color = InkFaint) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = warmTextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Button(
                                onClick = { onTestTranslation(arkKeyInput, arkModelInput) },
                                enabled = !translationTestBusy,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(22.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = PaperSheet),
                                contentPadding = PaddingValues(vertical = 12.dp),
                            ) {
                                if (translationTestBusy) {
                                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = PaperSheet)
                                } else {
                                    Icon(Icons.Rounded.Translate, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("测试连通性", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            }

                            if (translationTestStatus.isNotBlank()) {
                                Text(
                                    text = translationTestStatus,
                                    color = if (translationTestStatus.startsWith("连通正常")) Sage else Terracotta,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }

                            Text(
                                text = "开通 doubao-seed-translation 并填入 API Key，支持 14 国语种与 3.0 声线。",
                                color = InkFaint,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            )
                        } else {
                            val reusingSharedKey = ast2KeyInput.isBlank() &&
                                asrKeyInput.isNotBlank()
                            @Suppress("DEPRECATION")
                            OutlinedTextField(
                                value = ast2KeyInput,
                                onValueChange = { v ->
                                    ast2KeyInput = v
                                    ast2KeyPending = v
                                    onUpdate {
                                        it.copy(liveInterpret2 = it.liveInterpret2.copy(apiKey = v))
                                    }
                                },
                                label = {
                                    Text(
                                        if (reusingSharedKey) "专属 Key（留空复用 03 密钥）"
                                        else "同传 2.0 API Key",
                                    )
                                },
                                placeholder = {
                                    Text(
                                        if (reusingSharedKey) "已自动复用豆包语音密钥"
                                        else "留空则复用豆包语音密钥",
                                        color = InkFaint,
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = warmTextFieldColors(),
                                visualTransformation = if (showAst2Key) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showAst2Key = !showAst2Key }) {
                                        Icon(
                                            if (showAst2Key) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = null,
                                            tint = InkSub,
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text("环境降噪", color = InkMain, fontSize = 13.5.sp)
                                    Text("抑制背景杂音，关闭可保留更多人声细节", color = InkFaint, fontSize = 11.5.sp)
                                }
                                Switch(
                                    checked = settings.liveInterpret2.denoise,
                                    onCheckedChange = { denoiseEnabled ->
                                        onUpdate {
                                            it.copy(liveInterpret2 = it.liveInterpret2.copy(denoise = denoiseEnabled))
                                        }
                                    },
                                    colors = warmSwitchColors(),
                                )
                            }

                            Button(
                                onClick = { onTestLiveInterpret2(ast2KeyInput, asrKeyInput) },
                                enabled = !liveInterpret2TestBusy,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(22.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = PaperSheet),
                                contentPadding = PaddingValues(vertical = 12.dp),
                            ) {
                                if (liveInterpret2TestBusy) {
                                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = PaperSheet)
                                } else {
                                    Icon(Icons.Rounded.Translate, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("测试连通性", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            }

                            if (liveInterpret2TestStatus.isNotBlank()) {
                                Text(
                                    text = liveInterpret2TestStatus,
                                    color = if (liveInterpret2TestStatus.startsWith("连通正常")) Sage else Terracotta,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }

                            Text(
                                text = "与豆包语音 3.0 同项目开通时，留空即可自动复用 03 密钥。",
                                color = InkFaint,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                }
            }
        }

        // 05 · 本地 MCP 服务（与 03/04 同源折叠摘要 + 后台防冻结检测 + 对称极简条目）
        Column {
            SectionEyebrow("05 · 本地 MCP 服务")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                val mcpEndpoint = "http://127.0.0.1:${settings.mcpServerPort}/mcp"
                val keepAliveSwitchChecked = settings.mcpOverlayKeepAlive && hasOverlayPermission
                val keepAliveAnchorActive = mcpRuntime.running && mcpRuntime.overlayKeepAliveAttached
                val needsBatteryExempt = settings.mcpServerEnabled && !hasBatteryWhitelist && !keepAliveAnchorActive
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 62.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .warmTapClickable(
                                enabled = settings.mcpServerEnabled,
                                pressedScale = 0.99f,
                                pressedAlpha = 0.82f,
                            ) { mcpExpanded = !mcpExpanded }
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        mcpRuntime.lastError.isNotBlank() -> Rust
                                        needsBatteryExempt -> Terracotta
                                        mcpRuntime.running -> Sage
                                        else -> InkFaint.copy(alpha = 0.45f)
                                    },
                                ),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "本地 MCP 服务",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = when {
                                    mcpRuntime.lastError.isNotBlank() -> mcpRuntime.lastError
                                    needsBatteryExempt -> "建议开启后台保活 · 点击查看"
                                    mcpRuntime.running && !mcpExpanded -> "运行中 :${mcpRuntime.port} · 点击配置"
                                    mcpRuntime.running -> "运行中 · 127.0.0.1:${mcpRuntime.port}"
                                    else -> "供本地 AI 助手语音控制本应用"
                                },
                                color = when {
                                    mcpRuntime.lastError.isNotBlank() -> Rust
                                    needsBatteryExempt -> Terracotta
                                    else -> InkFaint
                                },
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (settings.mcpServerEnabled) {
                            Icon(
                                imageVector = if (mcpExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = InkFaint,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Switch(
                        checked = settings.mcpServerEnabled,
                        onCheckedChange = onToggleMcp,
                        colors = warmSwitchColors(),
                    )
                }

                AnimatedVisibility(visible = settings.mcpServerEnabled && mcpExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 15.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // ColorOS / 系统后台冻结预警（放行电池白名单或开启悬浮锚点保活后自动消失）
                        if (needsBatteryExempt) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp, bottom = 4.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(TerracottaSoft.copy(alpha = 0.72f))
                                    .border(0.6.dp, Terracotta.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "未开启后台保活，切后台易断连",
                                        color = Terracotta,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "允许后台运行后，本地 AI 助手连接更稳定",
                                        color = InkSub,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Terracotta)
                                        .warmTapClickable { openBatteryKeepAliveSettings() }
                                        .padding(horizontal = 11.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "去放行",
                                        color = PaperSheet,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }

                        // 条目 1：服务器地址（极简上下双层 + 右侧单行复制胶囊）
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "服务器地址 · 仅本机回环",
                                color = InkFaint,
                                fontSize = 11.5.sp,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = mcpEndpoint,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.5.sp,
                                    color = InkMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                McpCopyPill(
                                    label = "复制",
                                    enabled = true,
                                    onClick = {
                                        copyToClipboard("PhantomVoice MCP URL", mcpEndpoint, "已复制服务器地址")
                                    },
                                )
                            }
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 条目 2：Bearer Token（上方轻文字显隐/重置 + 下方单行值与对称复制胶囊）
                        val token = settings.mcpBearerToken
                        val displayToken = when {
                            token.isBlank() -> "正在生成…"
                            showMcpToken -> token
                            else -> "${token.take(6)}••••••••••${token.takeLast(4)}"
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Bearer Token", color = InkFaint, fontSize = 11.5.sp)
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (showMcpToken) "隐藏" else "显示",
                                        color = InkSub,
                                        fontSize = 11.5.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.warmTapClickable { showMcpToken = !showMcpToken },
                                    )
                                    Text(
                                        text = "重置",
                                        color = InkSub,
                                        fontSize = 11.5.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.warmTapClickable {
                                            showMcpToken = false
                                            onRegenerateMcpToken()
                                            copiedHint = "已重置 Bearer Token"
                                        },
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = displayToken,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.5.sp,
                                    color = InkMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                McpCopyPill(
                                    label = "复制",
                                    enabled = token.isNotBlank(),
                                    onClick = {
                                        copyToClipboard(
                                            label = "PhantomVoice MCP Token",
                                            text = token,
                                            hint = "已复制 Bearer Token",
                                            sensitive = true,
                                        )
                                    },
                                )
                            }
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 条目 3：本机端口（平时精简一行，点「修改」才展开输入框）
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 11.dp, bottom = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("本机端口", color = InkFaint, fontSize = 12.sp)
                                    Text(
                                        text = "${settings.mcpServerPort}",
                                        fontFamily = FontFamily.Monospace,
                                        color = InkMain,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                Text(
                                    text = if (editingPort) "收起" else "修改",
                                    color = Terracotta,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.warmTapClickable {
                                        editingPort = !editingPort
                                        if (!editingPort) portDraft = settings.mcpServerPort.toString()
                                    },
                                )
                            }

                            AnimatedVisibility(visible = editingPort) {
                                val parsedPort = portDraft.toIntOrNull()
                                val portValid = parsedPort != null && parsedPort in 1024..65535 && parsedPort != settings.mcpServerPort
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedTextField(
                                        value = portDraft,
                                        onValueChange = { raw ->
                                            portDraft = raw.filter { it.isDigit() }.take(5)
                                        },
                                        label = { Text("端口（1024~65535）") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = warmTextFieldColors(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (portValid) Terracotta else PaperLinen)
                                            .warmTapClickable(enabled = portValid) {
                                                parsedPort?.let {
                                                    onUpdateMcpPort(it)
                                                    editingPort = false
                                                    copiedHint = "已提交端口 $it，正在重新绑定…"
                                                }
                                            }
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "保存",
                                            color = if (portValid) PaperSheet else InkFaint,
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                        // 条目 4：可选悬浮窗防冻结保活（专治 ColorOS 等墓碑切后台 7 秒断网）
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 11.dp, bottom = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text("悬浮窗防冻结保活", color = InkMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    text = if (hasOverlayPermission) {
                                        "防切后台断连（通知栏会多一条上层提示）"
                                    } else {
                                        "需先授予悬浮窗权限"
                                    },
                                    color = InkFaint,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                )
                            }
                            Switch(
                                checked = keepAliveSwitchChecked,
                                onCheckedChange = { on ->
                                    if (on && !hasOverlayPermission) {
                                        val intent = Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            "package:${context.packageName}".toUri(),
                                        )
                                        runCatching { context.startActivity(intent) }
                                    } else {
                                        onUpdate { it.copy(mcpOverlayKeepAlive = on) }
                                    }
                                },
                                colors = warmSwitchColors(),
                            )
                        }

                        if (copiedHint.isNotBlank()) {
                            Text(
                                text = copiedHint,
                                color = Sage,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }

                        if (mcpRuntime.totalRequests > 0) {
                            Text(
                                text = "已响应 ${mcpRuntime.totalRequests} 次 AI 调用 · 最近：${mcpRuntime.lastToolName}",
                                color = Sage,
                                fontSize = 11.5.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }

                        Text(
                            text = "在本地 AI 助手填入地址与 Token 即可联动，不暴露 API Key。",
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        }

        // 06 · 文档与链路诊断（手册唯一专属体面入口 + 音频桥诊断归位）
        Column(
            modifier = Modifier.onGloballyPositioned { coords ->
                diagnosticsSectionY = coords.positionInParent().y.toInt()
            },
        ) {
            SectionEyebrow("06 · 手册与诊断")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f, onClick = onOpenManual)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(TerracottaSoft),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                contentDescription = null,
                                tint = Terracotta,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "使用手册",
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.5.sp,
                                color = InkMain,
                            )
                            Text(
                                text = "简介 · 上手 · 原理 · 安全",
                                color = InkFaint,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(20.dp),
                    )
                }

                CardInsetDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) {
                            showDiagnostics = !showDiagnostics
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (runtime.telemetry.silenced) Rust.copy(alpha = 0.12f) else SageSoft),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = if (runtime.telemetry.silenced) Rust else Sage,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "音频桥诊断",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            val diagSummary = formatDiagnosticsSummary(
                                runState = runtime.runState,
                                silenced = runtime.telemetry.silenced,
                                targetRecording = runtime.telemetry.targetRecording,
                                targetRecDevice = runtime.telemetry.targetRecDevice,
                            )
                            Text(
                                text = diagSummary,
                                color = if (runtime.telemetry.silenced) Rust else InkFaint,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (showDiagnostics) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(19.dp),
                    )
                }

                AnimatedVisibility(visible = showDiagnostics) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)
                        Spacer(Modifier.height(2.dp))
                        val engineRunning = runtime.runState == EngineRunState.RUNNING
                        val backendDiag = when {
                            engineRunning && runtime.bridgeBackendMode == BridgeBackendMode.SHIZUKU ->
                                "Shizuku 免 Root (uid=${runtime.telemetry.bridgeUid})"
                            engineRunning ->
                                "Root / KernelSU (uid=${runtime.telemetry.bridgeUid.takeIf { it > 0 } ?: 1000})"
                            settings.bridgeBackendMode == BridgeBackendMode.SHIZUKU ->
                                "Shizuku 免 Root（待命）"
                            else -> "Root / KernelSU（待命）"
                        }
                        DiagInfoRow("授权后端", backendDiag)
                        DiagInfoRow(
                            "采集麦克风",
                            if (!engineRunning) {
                                "待命"
                            } else {
                                runtime.telemetry.micDevice.takeIf { it.isNotBlank() && it != "-" } ?: "采集就绪"
                            },
                        )
                        DiagInfoRow(
                            "虚拟注入轨",
                            formatVirtualTrackDiagLabel(engineRunning, runtime.telemetry.trackDevice),
                        )
                        DiagInfoRow(
                            "目标接管",
                            formatTargetTakeoverDiagLabel(
                                engineRunning = engineRunning,
                                targetRecording = runtime.telemetry.targetRecording,
                                targetRecDevice = runtime.telemetry.targetRecDevice,
                                selectedTargetCount = settings.targetPackages.size,
                            ),
                        )
                        DiagInfoRow(
                            "白名单内录",
                            when {
                                !engineRunning -> "待命"
                                runtime.telemetry.remoteCaptureReady -> "就绪"
                                else -> "未激活"
                            },
                        )
                        DiagInfoRow("当前输出", if (runtime.headsetConnected) "耳机已连接" else "外放扬声器")
                        Text(
                            text = "系统核心进程与运营商通话已自动隔离。",
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }

        // 07 · 关于与开源（GitHub 跳转 + 作者联系邮箱 + GPL-3.0 协议）
        Column {
            SectionEyebrow("07 · 关于与开源")
            PaperCard(contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) {
                            openExternalUrl("https://github.com/dafeiyu-ya/PhantomVoice", "仓库地址")
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(PaperLinen),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Code,
                                contentDescription = null,
                                tint = InkMain,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "GitHub 开源仓库",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "github.com/dafeiyu-ya/PhantomVoice",
                                fontFamily = FontFamily.Monospace,
                                color = InkFaint,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(20.dp),
                    )
                }

                CardInsetDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .warmTapClickable(pressedScale = 0.99f, pressedAlpha = 0.82f) {
                            openContactEmail("dafeiyu.ai@gmail.com")
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(TerracottaSoft),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Email,
                                contentDescription = null,
                                tint = Terracotta,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "联系作者邮箱",
                                color = InkMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "dafeiyu.ai@gmail.com",
                                fontFamily = FontFamily.Monospace,
                                color = InkFaint,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    McpCopyPill(
                        label = "复制",
                        enabled = true,
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("联系邮箱", "dafeiyu.ai@gmail.com"))
                            aboutCopiedHint = "已复制邮箱 dafeiyu.ai@gmail.com"
                        },
                    )
                }

                AnimatedVisibility(visible = aboutCopiedHint.isNotEmpty()) {
                    Text(
                        text = aboutCopiedHint,
                        color = Sage,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    )
                }
            }
        }

        // 编辑式极淡尾注
        Text(
            text = "幻声AI · v${BuildConfig.VERSION_NAME} · GPL-3.0",
            color = InkFaint,
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 22.dp),
        )
    }
}

@Composable
private fun McpCopyPill(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (enabled) TerracottaSoft else PaperLinen)
            .border(
                0.6.dp,
                if (enabled) Terracotta.copy(alpha = 0.35f) else Hairline,
                RoundedCornerShape(14.dp),
            )
            .warmTapClickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.ContentCopy,
            contentDescription = null,
            tint = if (enabled) Terracotta else InkFaint,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = label,
            color = if (enabled) Terracotta else InkFaint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun DiagInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = InkFaint, fontSize = 12.sp)
        Text(
            text = value,
            color = InkSub,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun formatDiagnosticsSummary(
    runState: EngineRunState,
    silenced: Boolean,
    targetRecording: Boolean,
    targetRecDevice: String,
): String = when (runState) {
    EngineRunState.STOPPED -> "引擎未启动 · 待命"
    EngineRunState.STARTING -> "音频桥初始化中…"
    EngineRunState.YIELDED_FOR_CELLULAR_CALL -> "蜂窝通话优先 · 已自动退让"
    EngineRunState.ERROR -> "引擎启动异常 · 点击展开排查"
    EngineRunState.RUNNING -> when {
        silenced -> "静音告警 · 点击展开排查"
        targetRecording && targetRecDevice.contains("r_submix", ignoreCase = true) -> "已接管目标录音（虚拟麦克风）"
        targetRecording && targetRecDevice.isNotBlank() && targetRecDevice != "-" -> "目标开麦中 · $targetRecDevice"
        else -> "链路正常 · 等待目标应用开麦"
    }
}

internal fun formatVirtualTrackDiagLabel(
    engineRunning: Boolean,
    trackDevice: String,
): String = when {
    !engineRunning -> "待命"
    trackDevice.contains("r_submix", ignoreCase = true) -> "虚拟麦克风已就绪（r_submix）"
    trackDevice.isNotBlank() && trackDevice != "-" -> trackDevice
    else -> "初始化中"
}

internal fun formatTargetTakeoverDiagLabel(
    engineRunning: Boolean,
    targetRecording: Boolean,
    targetRecDevice: String,
    selectedTargetCount: Int,
): String = when {
    !engineRunning -> "待命"
    targetRecording && targetRecDevice.contains("r_submix", ignoreCase = true) -> "已接管（虚拟麦克风）"
    targetRecording && targetRecDevice.isNotBlank() && targetRecDevice != "-" -> "已检测到开麦（$targetRecDevice）"
    selectedTargetCount <= 0 -> "未勾选白名单应用"
    else -> "等待白名单应用开麦（已选 ${selectedTargetCount} 个）"
}

