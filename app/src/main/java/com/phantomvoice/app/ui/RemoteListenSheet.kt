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
import com.phantomvoice.app.engine.HeadsetAudioGuard
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.translation.TranslationLanguages

/**
 * 暖纸编辑风「听对方」专属配置抽屉：
 * - 基于 EditorialBottomSheetOverlay，无多余关闭按钮，1:1 跟手下滑收起；
 * - 集中收纳翻译方向、语音播报（含未连耳机硬保护）、悬浮字幕定位以及对方实时双语/异常状态，
 *   让主屏保持「我说给对方 + 听对方 + AI 声线」三卡一屏完整展示、零拦腰截断。
 */
@Composable
internal fun RemoteListenSheetOverlay(
    visible: Boolean,
    settings: PhantomSettings,
    runtime: RuntimeSnapshot,
    headsetConnected: Boolean,
    onToggleRemoteListen: () -> Unit,
    onPickRemoteSourceLang: () -> Unit,
    onPickRemoteTargetLang: () -> Unit,
    onToggleRemoteVoice: () -> Unit,
    onToggleSubtitleOverlay: () -> Unit,
    onToggleSubtitleLock: () -> Unit,
    onToggleSelfTest: () -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val remoteOn = settings.remoteListenEnabled
    val subtitleOverlayOn = settings.remoteSubtitleOverlayEnabled
    val selfTestOn = HeadsetAudioGuard.isTranslateSelfTestActive(settings)
    val canVoiceTranslate = HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected, selfTestOn)
    val voiceTranslateOn = settings.remoteSpeakTranslation && canVoiceTranslate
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
                    if (remoteOn && runtime.remoteListeningActive) {
                        Text(
                            text = "· 监听中",
                            color = Sage,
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

        // 区块 2：极简两项独立开关（翻译对方声音 + 悬浮字幕）
        PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 行 1：翻译对方声音（开启即直接听译文并自动替换通话原声；关闭即听原声）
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
                        Text(
                            text = "翻译对方声音",
                            color = if (canVoiceTranslate) InkMain else InkSub,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                voiceTranslateOn && !headsetConnected && selfTestOn ->
                                    "双机自测外放播报中，按住发言时自动静音"
                                voiceTranslateOn && !HeadsetAudioGuard.isDownlinkVoiceTranslationConfigured(settings) ->
                                    "请先配置完整翻译与语音密钥后生效"
                                voiceTranslateOn ->
                                    "耳机里直接听翻译后的语音（不消游戏音）"
                                headsetConnected ->
                                    "开启后直接听翻译后的语音，替换对方原声"
                                selfTestOn ->
                                    "双机自测下可外放播报对方译文"
                                else ->
                                    "需佩戴耳机开启，直接听翻译后的语音"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = voiceTranslateOn,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleRemoteVoice()
                        },
                        colors = warmSwitchColors(),
                    )
                }

                HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                // 行 2：悬浮双语字幕（支持独立开关 + 开启时可解锁拖动位置）
                val canAdjustSubtitle = runtime.runState == EngineRunState.RUNNING && remoteOn && subtitleOverlayOn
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
                                !subtitleOverlayOn -> "已关闭，屏幕不显示字幕条"
                                effectiveUnlocked -> "拖动屏幕字幕条，点锁定完成"
                                else -> "屏幕上显示对方双语字幕"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (subtitleOverlayOn) {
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
                            checked = subtitleOverlayOn,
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

        Spacer(Modifier.height(10.dp))

        // 区块 4（独立不置灰）：单人双机自测模式（半双工防串音，一键开启自动联动听对方，停机自动关闭）
        PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp)) {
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
                    Text(
                        text = "双机自测模式",
                        color = if (selfTestOn) Terracotta else InkMain,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = if (selfTestOn) {
                            "按住主屏「我发言」，松手自动听另一部手机"
                        } else {
                            "一个人用两部手机在身边测试时开启"
                        },
                        color = InkFaint,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = selfTestOn,
                    onCheckedChange = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleSelfTest()
                    },
                    colors = warmSwitchColors(),
                )
            }
        }

        Spacer(Modifier.height(22.dp))
        }
    }
}
