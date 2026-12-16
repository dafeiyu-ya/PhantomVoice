package com.phantomvoice.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguage
import com.phantomvoice.app.translation.TranslationLanguages

/**
 * 底部语种选择抽屉的 5 类语义：
 * - MY_SOURCE：我说出的语种（发给对方的源语种，方舟支持自动识别）
 * - MY_TARGET：发给对方的语种（我说话后的目标译出语种）
 * - REMOTE_SOURCE：对方说的语种（听对方时的源语种，方舟支持自动识别通吃多国队友）
 * - REMOTE_TARGET：译给我看的语种（听对方后翻译呈现给我的语种，支持任意目标语言）
 * - RECORD_TARGET：录音发送「变声翻译」目标语种（自动识别源语后译为该语种并用 3.0 声线合成）
 */
enum class LanguagePickerKind {
    MY_SOURCE,
    MY_TARGET,
    REMOTE_SOURCE,
    REMOTE_TARGET,
    RECORD_TARGET,
}

/**
 * 暖纸编辑风实时翻译语种选择抽屉（统一物理下拉收起，无多余完成/关闭按钮）。
 */
@Composable
internal fun LanguagePickerSheetOverlay(
    visible: Boolean,
    kind: LanguagePickerKind,
    engineType: TranslationEngineType,
    pairedTargetCode: String = "",
    selectedCode: String,
    recordTranslateEnabled: Boolean = false,
    arkKeyConfigured: Boolean = true,
    onToggleRecordTranslate: ((Boolean) -> Unit)? = null,
    onGoConfigureArkKey: (() -> Unit)? = null,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val isSourcePicker = kind == LanguagePickerKind.MY_SOURCE || kind == LanguagePickerKind.REMOTE_SOURCE
    val allowAuto = isSourcePicker && TranslationLanguages.supportsAutoSource(engineType, pairedTargetCode)
    val options: List<TranslationLanguage> = remember(allowAuto) {
        if (allowAuto) TranslationLanguages.sourceOptions else TranslationLanguages.targetOptions
    }

    EditorialBottomSheetOverlay(
        visible = visible,
        onDismiss = onDismiss,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = if (kind == LanguagePickerKind.RECORD_TARGET) 12.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = when (kind) {
                        LanguagePickerKind.MY_SOURCE, LanguagePickerKind.MY_TARGET -> "OUTGOING · 我说给对方"
                        LanguagePickerKind.REMOTE_SOURCE, LanguagePickerKind.REMOTE_TARGET -> "INCOMING · 听对方"
                        LanguagePickerKind.RECORD_TARGET -> "RECORD · 变声翻译"
                    },
                    color = InkFaint,
                    fontSize = 9.5.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = when (kind) {
                        LanguagePickerKind.MY_SOURCE -> "选择我说出的语种"
                        LanguagePickerKind.MY_TARGET -> "选择发给对方的语种"
                        LanguagePickerKind.REMOTE_SOURCE -> "选择对方说的语种"
                        LanguagePickerKind.REMOTE_TARGET -> "选择译给我看的语种"
                        LanguagePickerKind.RECORD_TARGET -> "语音条变声翻译"
                    },
                    fontFamily = FontFamily.Serif,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = InkMain,
                )
                Text(
                    text = when (kind) {
                        LanguagePickerKind.MY_SOURCE -> if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
                            "同传 2.0 仅在目标为中文/英语时支持「自动识别」（中英混排）；其他语种请手动指定"
                        } else {
                            "实时识别以中/英流式最稳，说日/韩/俄等其他语种建议手动指定源语种"
                        }
                        LanguagePickerKind.MY_TARGET -> if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
                            "同声传译 2.0 将端到端直接向对方说出该语种（至少一侧需含中文或英语）"
                        } else {
                            "将以当前豆包 3.0 AI 声线实时向对方说出该语种"
                        }
                        LanguagePickerKind.REMOTE_SOURCE -> if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
                            "目标译为中文/英语时可选「自动识别」（中英混排）；日/韩/俄队友请手动指定对应语种"
                        } else {
                            "「自动识别」适合中/英混排发言；若对方主要说日/韩/俄等语种，手动指定可自动切至多语识别接口"
                        }
                        LanguagePickerKind.REMOTE_TARGET -> if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
                            "对方发言将实时译为该语种（同传 2.0 要求至少一侧含中文或英语，否则自动切回对应源语种）"
                        } else {
                            "对方发言将实时译为该语种，用于悬浮双语字幕与耳机译文语音播报"
                        }
                        LanguagePickerKind.RECORD_TARGET -> if (recordTranslateEnabled) {
                            "预录或文字合成时，先经方舟译为所选语种，再以当前 3.0 声线发声"
                        } else {
                            "已关闭 · 直接点选下方任意语种将自动开启变声翻译"
                        }
                    },
                    color = InkFaint,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
            if (kind == LanguagePickerKind.RECORD_TARGET && onToggleRecordTranslate != null) {
                Switch(
                    checked = recordTranslateEnabled,
                    onCheckedChange = onToggleRecordTranslate,
                    colors = warmSwitchColors(),
                )
            }
        }

        if (kind == LanguagePickerKind.RECORD_TARGET && recordTranslateEnabled && !arkKeyConfigured) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(Rust.copy(alpha = 0.08f))
                    .border(0.65.dp, Rust.copy(alpha = 0.30f), RoundedCornerShape(11.dp))
                    .warmTapClickable(enabled = onGoConfigureArkKey != null) {
                        onDismiss()
                        onGoConfigureArkKey?.invoke()
                    }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "尚未填写火山方舟 API Key，合成时将无法翻译",
                    color = Rust,
                    fontSize = 11.5.sp,
                    modifier = Modifier.weight(1f),
                )
                if (onGoConfigureArkKey != null) {
                    Text(
                        text = "去填写 →",
                        color = Terracotta,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }

        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)
        Spacer(Modifier.height(12.dp))

        val gridAlpha by animateFloatAsState(
            targetValue = if (kind == LanguagePickerKind.RECORD_TARGET && !recordTranslateEnabled) 0.52f else 1f,
            animationSpec = tween(200),
            label = "record_lang_grid_alpha",
        )

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 336.dp)
                .alpha(gridAlpha),
            contentPadding = PaddingValues(bottom = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(options, key = { it.code }) { lang ->
                val selected = lang.code == selectedCode &&
                    (kind != LanguagePickerKind.RECORD_TARGET || recordTranslateEnabled)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(13.dp))
                        .background(if (selected) TerracottaSoft else PaperSheet)
                        .border(
                            width = if (selected) 1.dp else 0.65.dp,
                            color = if (selected) Terracotta.copy(alpha = 0.55f) else Hairline,
                            shape = RoundedCornerShape(13.dp),
                        )
                        .warmTapClickable(
                            enabled = visible,
                            pressedScale = 0.96f,
                            pressedAlpha = 0.78f,
                        ) {
                            if (!visible) return@warmTapClickable
                            onSelect(lang.code)
                            onDismiss()
                        }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(Terracotta),
                            )
                        }
                        Text(
                            text = lang.nameZh,
                            color = if (selected) Terracotta else InkMain,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = lang.nativeName,
                        color = InkSub,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
