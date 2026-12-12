package com.phantomvoice.app.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

// =============================================================================
// Warm Minimalism（温暖极简主义）+ Editorial Design（编辑式设计）
// 三层纸张景深：L0 底纸 PaperBg → L1 棉纸卡 PaperSheet → L2 亚麻内槽 PaperLinen
// 统一 4pt 间距网格：页边距 20dp · 卡片内边距 16dp · 板块间距 16dp · 章节间距 24dp
// =============================================================================
internal val PaperBg = Color(0xFFF6F2EA)       // L0 温润手工米白底纸
internal val PaperSheet = Color(0xFFFFFCF7)    // L1 柔白棉纸卡片
internal val PaperLinen = Color(0xFFEDE6DA)    // L2 浅亚麻凹槽轨道
internal val Hairline = Color(0xFFE2D9C9)      // 编辑式 0.75dp 暖灰细线
internal val HairlineSoft = Color(0xFFEBE4D7)  // 卡片内部极淡分隔线
internal val Terracotta = Color(0xFFC85A32)    // 陶土橙主点缀
internal val TerracottaSoft = Color(0xFFF5E3DA)// 浅陶土水彩底
internal val Sage = Color(0xFF4A7856)          // 鼠尾草绿（运行 / 已配置）
internal val SageSoft = Color(0xFFE5EFE7)      // 浅鼠尾草底
internal val Ochre = Color(0xFFB37B2C)         // 暖赭石（原声 / 硬隔离）
internal val Rust = Color(0xFFB93D32)          // 铁锈红（录制 / 停止 / 异常）
internal val InkMain = Color(0xFF1F1C18)       // 温润深墨黑
internal val InkSub = Color(0xFF6B6359)        // 暖褐次文字
internal val InkFaint = Color(0xFF9E9589)      // 极淡注脚灰

internal val PageHorizontalPadding = 20.dp
internal val EditorialEaseOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/**
 * 全局缓存 5 瓣波浪徽章头像（全生命周期仅解码缩放一次，杜绝切页回首页时的主线程解码掉帧）。
 */

private val WarmEditorialColorScheme = lightColorScheme(
    primary = Terracotta,
    onPrimary = Color(0xFFFFFCF7),
    primaryContainer = TerracottaSoft,
    onPrimaryContainer = InkMain,
    secondary = Sage,
    onSecondary = Color(0xFFFFFCF7),
    background = PaperBg,
    onBackground = InkMain,
    surface = PaperSheet,
    onSurface = InkMain,
    surfaceVariant = PaperLinen,
    onSurfaceVariant = InkSub,
    outline = Hairline,
    error = Rust,
    onError = Color.White,
)

@Composable
fun PhantomTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = WarmEditorialColorScheme, content = content)
}


// =============================================================================
// L1 棉纸卡片容器 + 章节眉标
// =============================================================================

/**
 * 暖纸编辑风统一轻触反馈：彻底消除 Android 默认难看的直角灰黑方块水波纹，
 * 改为细腻的按压微缩 + 透明度微淡回弹手感（纯 GPU graphicsLayer，零重排）。
 */
@Composable
internal fun Modifier.warmTapClickable(
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    pressedAlpha: Float = 0.58f,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 560f),
        label = "warm_tap_scale",
    )
    val alpha by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedAlpha else 1f,
        animationSpec = tween(durationMillis = 90),
        label = "warm_tap_alpha",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
        }
        .clickable(
            enabled = enabled,
            interactionSource = interaction,
            indication = null,
            onClick = onClick,
        )
}

@Composable
internal fun PaperCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(PaperSheet)
            .border(0.75.dp, Hairline, RoundedCornerShape(18.dp))
            .padding(contentPadding),
        content = content,
    )
}

@Composable
internal fun SectionEyebrow(
    text: String,
    accent: Color = InkFaint,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = accent,
        fontSize = 10.5.sp,
        letterSpacing = 1.6.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp),
    )
}


@Composable
internal fun CardInsetDivider() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = HairlineSoft,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

@Composable
internal fun WarmSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(title, color = InkMain, fontSize = 14.sp)
            Text(subtitle, color = InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = warmSwitchColors(),
        )
    }
}

@Composable
internal fun warmSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = PaperSheet,
    checkedTrackColor = Terracotta,
    uncheckedThumbColor = PaperSheet,
    uncheckedTrackColor = PaperLinen,
    uncheckedBorderColor = Hairline,
)

@Composable
internal fun warmTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Terracotta,
    unfocusedBorderColor = Hairline,
    focusedContainerColor = PaperBg.copy(alpha = 0.55f),
    unfocusedContainerColor = PaperBg.copy(alpha = 0.55f),
    focusedTextColor = InkMain,
    unfocusedTextColor = InkMain,
    focusedLabelColor = Terracotta,
    unfocusedLabelColor = InkSub,
    cursorColor = Terracotta,
)

internal fun formatSeconds(ms: Int): String =
    String.format(Locale.US, "%.1fs", ms.coerceAtLeast(0) / 1000f)

