package com.phantomvoice.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.translation.TranslationLanguages

/**
 * 暖纸编辑风「听对方」专属配置抽屉：
 * - 基于 EditorialBottomSheetOverlay，无多余关闭按钮，1:1 跟手下滑收起；
 * - 集中收纳翻译方向、翻译对方声音、悬浮字幕开关与定位以及对方实时双语/异常状态，
 *   让主屏保持「我说给对方 + 听对方 + AI 声线」三卡一屏完整展示、零拦腰截断。
 */
@Composable
internal fun RemoteListenSheetOverlay(
    visible: Boolean,
    settings: PhantomSettings,
    runtime: RuntimeSnapshot,
    headsetConnected: Boolean,
    hasOverlayPermission: Boolean = true,
    onToggleRemoteListen: () -> Unit,
    onPickRemoteSourceLang: () -> Unit,
    onPickRemoteTargetLang: () -> Unit,
    onToggleRemoteVoiceDubbing: () -> Unit,
    onToggleSubtitleOverlay: () -> Unit,
    onToggleSubtitleLock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val remoteOn = settings.remoteListenEnabled
    val dubbingOn = settings.remoteVoiceDubbingEnabled
    val subtitleOverlayOn = settings.remoteSubtitleOverlayEnabled
    val canEnableDubbing = HeadsetAudioGuard.canEnableRemoteVoiceDubbing(headsetConnected)
    val unlocked = !settings.subtitleOverlayTouchLocked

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
    val remoteSrcLabel = remember(effRemoteSrc) {
        if (effRemoteSrc == TranslationLanguages.AUTO) "自动识别" else TranslationLanguages.displayName(effRemoteSrc)
    }
    val remoteTgtLabel = remember(effRemoteTgt) {
        TranslationLanguages.displayName(effRemoteTgt)
    }

    val detailAlpha by animateFloatAsState(
        targetValue = if (remoteOn) 1f else 0.48f,
        animationSpec = tween(200),
        label = "sheet_remote_detail_alpha",
    )

    EditorialBottomSheetOverlay(
        visible = visible,
        onDismiss = onDismiss,
    ) {
        // 抽屉标题栏（左：眉标 + 大标题；右：全 App 统一暖纸滑动总开关）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "INCOMING · 下行监听",
                    color = InkFaint,
                    fontSize = 9.5.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.Medium,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "听对方设置",
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 19.sp,
                        color = InkMain,
                    )
                    val remoteStatusLabel: Pair<String, androidx.compose.ui.graphics.Color>? = when {
                        !remoteOn -> null
                        runtime.remoteLastError.isNotBlank() -> "· 异常" to Rust
                        runtime.remoteListeningActive -> "· 转译中" to Sage
                        runtime.runState == EngineRunState.RUNNING && runtime.telemetry.remoteCaptureReady -> "· 已就绪" to Sage
                        else -> null
                    }
                    if (remoteStatusLabel != null) {
                        Text(
                            text = remoteStatusLabel.first,
                            color = remoteStatusLabel.second,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            Switch(
                checked = remoteOn,
                onCheckedChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleRemoteListen()
                },
                colors = warmSwitchColors(),
            )
        }

        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)
        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(detailAlpha),
        ) {
        // 区块 1：独立对方翻译方向（舒展上下结构 + 等宽对称双槽，永不折行）
        PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "翻译方向",
                    color = InkSub,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.4.sp,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(PaperLinen)
                            .border(0.65.dp, Hairline, RoundedCornerShape(12.dp))
                            .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.74f) {
                                onPickRemoteSourceLang()
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "对方说",
                            color = InkFaint,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Text(
                            text = "$remoteSrcLabel ▾",
                            color = if (effRemoteSrc == TranslationLanguages.AUTO) Sage else InkMain,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Text(
                        text = "→",
                        color = InkFaint,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(PaperLinen)
                            .border(0.65.dp, Hairline, RoundedCornerShape(12.dp))
                            .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.74f) {
                                onPickRemoteTargetLang()
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "译给我",
                            color = InkFaint,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Text(
                            text = "$remoteTgtLabel ▾",
                            color = Terracotta,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 区块 2：翻译对方声音（彻底静音所选拾音轨原声，直接听译文）+ 悬浮双语字幕（完全独立可关）
        PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "翻译对方声音",
                            color = if (remoteOn && dubbingOn) Terracotta else InkMain,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        val isEngineRunning = runtime.runState == EngineRunState.RUNNING
                        val muteConfirmed = isEngineRunning && runtime.telemetry.muteOriginalActive
                        Text(
                            text = when {
                                !remoteOn && dubbingOn -> "开启上方「听对方」后生效"
                                dubbingOn && muteConfirmed -> "已静音对方原声，直接听译文"
                                dubbingOn && isEngineRunning -> "正在切换，生效后播报译文"
                                dubbingOn -> "启动引擎后静音原声听译文"
                                !canEnableDubbing -> "佩戴耳机后可开启"
                                else -> "静音对方原声，直接听译文"
                            },
                            color = InkSub,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Switch(
                        checked = dubbingOn,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleRemoteVoiceDubbing()
                        },
                        colors = warmSwitchColors(),
                    )
                }

                HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                val canAdjustSubtitle = runtime.runState == EngineRunState.RUNNING &&
                    settings.sceneMode == SceneMode.TRANSLATE &&
                    remoteOn &&
                    subtitleOverlayOn &&
                    hasOverlayPermission
                val effectiveUnlocked = unlocked && canAdjustSubtitle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "悬浮字幕",
                            color = InkMain,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                !remoteOn -> "开启上方「听对方」后显示双语字幕"
                                !subtitleOverlayOn && dubbingOn -> "已关闭，仅听译文语音"
                                !subtitleOverlayOn -> "已关闭，点击重新开启"
                                !hasOverlayPermission -> "需先授予悬浮窗权限才能显示"
                                effectiveUnlocked -> "拖动字幕条调整，点锁定完成"
                                else -> "屏幕显示对方双语字幕"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (remoteOn && subtitleOverlayOn) {
                            val lockBg by animateColorAsState(
                                targetValue = when {
                                    effectiveUnlocked -> TerracottaSoft
                                    !canAdjustSubtitle -> PaperLinen.copy(alpha = 0.75f)
                                    else -> PaperLinen
                                },
                                animationSpec = tween(180),
                                label = "sheet_lock_bg",
                            )
                            val lockBorder by animateColorAsState(
                                targetValue = when {
                                    effectiveUnlocked -> Terracotta.copy(alpha = 0.45f)
                                    !canAdjustSubtitle -> HairlineSoft
                                    else -> Hairline
                                },
                                animationSpec = tween(180),
                                label = "sheet_lock_border",
                            )
                            val lockInk by animateColorAsState(
                                targetValue = when {
                                    effectiveUnlocked -> Terracotta
                                    !canAdjustSubtitle -> InkFaint
                                    else -> InkSub
                                },
                                animationSpec = tween(180),
                                label = "sheet_lock_ink",
                            )
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(lockBg)
                                    .border(0.7.dp, lockBorder, RoundedCornerShape(14.dp))
                                    .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.76f) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleSubtitleLock()
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = if (effectiveUnlocked) Icons.Rounded.LockOpen else Icons.Rounded.OpenWith,
                                    contentDescription = "调整悬浮字幕位置",
                                    tint = lockInk,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = if (effectiveUnlocked) "锁定" else "移动",
                                    color = lockInk,
                                    fontSize = 11.sp,
                                    fontWeight = if (effectiveUnlocked) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        }

                        Switch(
                            checked = remoteOn && subtitleOverlayOn,
                            onCheckedChange = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleSubtitleOverlay()
                            },
                            colors = warmSwitchColors(),
                        )
                    }
                }
            }
        }

        // 区块 3（按需出现）：对方最新一句双语或下行异常
        val remoteErr = runtime.remoteLastError.trim()
        val remoteSrc = runtime.remoteSourceSubtitle.trim()
        val remoteTgt = runtime.remoteTranslatedSubtitle.trim()
        if (remoteErr.isNotBlank() || remoteTgt.isNotBlank() || remoteSrc.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 11.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .width(2.5.dp)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(if (remoteErr.isNotBlank()) Rust else Sage.copy(alpha = 0.7f)),
                    )
                    if (remoteErr.isNotBlank()) {
                        Text(
                            text = remoteErr,
                            color = Rust,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (remoteSrc.isNotBlank()) {
                                Text(
                                    text = remoteSrc,
                                    color = InkSub,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (remoteTgt.isNotBlank()) {
                                Text(
                                    text = remoteTgt,
                                    color = InkMain,
                                    fontSize = 13.5.sp,
                                    lineHeight = 18.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        }

        Spacer(Modifier.height(22.dp))
        }
    }
}
