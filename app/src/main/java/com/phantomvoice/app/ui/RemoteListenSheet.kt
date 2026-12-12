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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Headphones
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
    onToggleRemoteSpeak: () -> Unit,
    onToggleRemoteMuteOriginal: () -> Unit,
    onToggleSubtitleLock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val remoteOn = settings.remoteListenEnabled
    val canSpeak = HeadsetAudioGuard.canEnableRemoteSpeak(headsetConnected)
    val speakOn = settings.remoteSpeakTranslation && canSpeak
    val muteOriginalOn = speakOn && settings.remoteMuteOriginalVoice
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
        Spacer(Modifier.height(14.dp))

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

        // 区块 2：收听方式（语音播报 + 未连耳机硬保护）与悬浮字幕定位
        PaperCard(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 行 1：语音播报对方译文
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
                            text = "语音播报对方译文",
                            color = if (canSpeak) InkMain else InkSub,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (canSpeak) {
                                "在耳机里朗读对方译文（默认仅字幕不挡脚步声）"
                            } else {
                                "未连耳机可正常看悬浮字幕 · 戴耳机后可开语音播报与屏蔽原声"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }

                    val speakBg by animateColorAsState(
                        targetValue = when {
                            !canSpeak -> PaperLinen.copy(alpha = 0.75f)
                            speakOn -> TerracottaSoft
                            else -> PaperLinen
                        },
                        animationSpec = tween(180),
                        label = "sheet_speak_bg",
                    )
                    val speakBorder by animateColorAsState(
                        targetValue = when {
                            !canSpeak -> HairlineSoft
                            speakOn -> Terracotta.copy(alpha = 0.45f)
                            else -> Hairline
                        },
                        animationSpec = tween(180),
                        label = "sheet_speak_border",
                    )
                    val speakInk by animateColorAsState(
                        targetValue = when {
                            !canSpeak -> InkFaint
                            speakOn -> Terracotta
                            else -> InkSub
                        },
                        animationSpec = tween(180),
                        label = "sheet_speak_ink",
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(speakBg)
                            .border(0.7.dp, speakBorder, RoundedCornerShape(14.dp))
                            .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.76f) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleRemoteSpeak()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = when {
                                !canSpeak -> Icons.Rounded.Headphones
                                speakOn -> Icons.AutoMirrored.Rounded.VolumeUp
                                else -> Icons.AutoMirrored.Rounded.VolumeOff
                            },
                            contentDescription = "对方译文语音播报",
                            tint = speakInk,
                            modifier = Modifier.size(13.5.dp),
                        )
                        Text(
                            text = when {
                                !canSpeak -> "需连耳机"
                                speakOn -> "播报开"
                                else -> "仅字幕"
                            },
                            color = speakInk,
                            fontSize = 11.5.sp,
                            fontWeight = if (speakOn) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }

                HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                // 行 1.5：可选屏蔽对方通话原声（仅听译文，默认关闭，不静音游戏音效）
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
                            text = "屏蔽对方原声（仅听译文）",
                            color = if (speakOn) InkMain else InkSub,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                !speakOn -> "先佩戴耳机并开启上方「语音播报对方译文」后可用"
                                muteOriginalOn && runtime.runState == EngineRunState.RUNNING && runtime.telemetry.remoteOriginalMuted ->
                                    "已生效 · 拦截通话音轨对方原声（不消游戏音），仅听译文"
                                muteOriginalOn && !HeadsetAudioGuard.isDownlinkVoiceTranslationConfigured(settings) ->
                                    "未生效 · 请先配置完整翻译与语音密钥后再拦截原声"
                                muteOriginalOn ->
                                    "已开启 · 实时翻译与听对方启动后仅拦截通话原声（不消游戏音）"
                                else -> "仅拦截通话音轨防叠音（不消游戏音效），关闭或切场景自动恢复"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }
                    Switch(
                        checked = muteOriginalOn,
                        enabled = speakOn,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleRemoteMuteOriginal()
                        },
                        colors = warmSwitchColors(),
                    )
                }

                HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)

                // 行 2：悬浮字幕位置调整（仅引擎运行且听对方开启时允许解锁拖动，防止待命态“解锁空气”）
                val canAdjustSubtitle = runtime.runState == EngineRunState.RUNNING && remoteOn
                val effectiveUnlocked = unlocked && canAdjustSubtitle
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
                            text = "悬浮字幕位置",
                            color = if (canAdjustSubtitle) InkMain else InkSub,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                !canAdjustSubtitle -> "启动实时翻译并开启听对方后可拖动调整位置"
                                effectiveUnlocked -> "已解锁拖拽 · 拖动屏幕字幕条至顺手位置后点锁定"
                                else -> "当前点击穿透不挡操作 · 点右侧可解锁拖动高度"
                            },
                            color = InkFaint,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }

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
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = if (effectiveUnlocked) Icons.Rounded.LockOpen else Icons.Rounded.OpenWith,
                            contentDescription = "调整悬浮字幕位置",
                            tint = lockInk,
                            modifier = Modifier.size(13.5.dp),
                        )
                        Text(
                            text = if (effectiveUnlocked) "锁定字幕" else "移动字幕",
                            color = lockInk,
                            fontSize = 11.5.sp,
                            fontWeight = if (effectiveUnlocked) FontWeight.SemiBold else FontWeight.Medium,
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

        Spacer(Modifier.height(20.dp))
    }
}
