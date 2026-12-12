package com.phantomvoice.app.ui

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * 底部语种选择抽屉的 4 类语义：
 * - MY_SOURCE：我说出的语种（发给对方的源语种，方舟支持自动识别）
 * - MY_TARGET：发给对方的语种（我说话后的目标译出语种）
 * - REMOTE_SOURCE：对方说的语种（听对方时的源语种，方舟支持自动识别通吃多国队友）
 * - REMOTE_TARGET：译给我看的语种（听对方后翻译呈现给我的语种，支持任意目标语言）
 */
enum class LanguagePickerKind {
    MY_SOURCE,
    MY_TARGET,
    REMOTE_SOURCE,
    REMOTE_TARGET,
}

/**
 * 暖纸编辑风实时翻译语种选择抽屉（统一物理下拉收起，无多余完成/关闭按钮）。
 */
@Composable
internal fun LanguagePickerSheetOverlay(
    visible: Boolean,
    kind: LanguagePickerKind,
    engineType: TranslationEngineType,
    selectedCode: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val allowAuto = engineType == TranslationEngineType.ARK_SEED_TRANSLATION &&
        (kind == LanguagePickerKind.MY_SOURCE || kind == LanguagePickerKind.REMOTE_SOURCE)
    val options: List<TranslationLanguage> = remember(allowAuto) {
        if (allowAuto) TranslationLanguages.sourceOptions else TranslationLanguages.targetOptions
    }

    EditorialBottomSheetOverlay(
        visible = visible,
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = when (kind) {
                    LanguagePickerKind.MY_SOURCE, LanguagePickerKind.MY_TARGET -> "OUTGOING · 我说给对方"
                    LanguagePickerKind.REMOTE_SOURCE, LanguagePickerKind.REMOTE_TARGET -> "INCOMING · 听对方"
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
                },
                fontFamily = FontFamily.Serif,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = InkMain,
            )
            Text(
                text = when (kind) {
                    LanguagePickerKind.MY_SOURCE -> if (allowAuto) {
                        "支持自动识别或指定语种，游戏报点更精准"
                    } else {
                        "同传 2.0 需指定我说的具体源语种（自动识别请用方舟）"
                    }
                    LanguagePickerKind.MY_TARGET -> if (engineType == TranslationEngineType.LIVE_INTERPRET_2) {
                        "同声传译 2.0 将以原声复刻直接向对方说出该语种"
                    } else {
                        "将以当前豆包 3.0 AI 声线实时向对方说出该语种"
                    }
                    LanguagePickerKind.REMOTE_SOURCE -> if (allowAuto) {
                        "选「自动识别」可通吃英/日/韩/俄等多国队友发言"
                    } else {
                        "同传 2.0 需指定对方语种（多国混排自动识别请切换方舟）"
                    }
                    LanguagePickerKind.REMOTE_TARGET ->
                        "对方发言将实时译为该语种显示在悬浮字幕（戴耳机可开播报）"
                },
                color = InkFaint,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
            )
        }

        HorizontalDivider(thickness = 0.6.dp, color = HairlineSoft)
        Spacer(Modifier.height(12.dp))

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 336.dp),
            contentPadding = PaddingValues(bottom = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(options, key = { it.code }) { lang ->
                val selected = lang.code == selectedCode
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
                        .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.78f) {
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
                        color = InkFaint,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
