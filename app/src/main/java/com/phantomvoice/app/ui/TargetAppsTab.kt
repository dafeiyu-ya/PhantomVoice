package com.phantomvoice.app.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phantomvoice.app.data.AppIconCache
import com.phantomvoice.app.data.InstalledAppEntry

// =============================================================================
// Tab 2：目标应用（严格等高搜索栏 + 三组杂志目录式棉纸卡片分组）
// =============================================================================

@Composable
internal fun TargetAppsTab(
    apps: List<InstalledAppEntry>,
    loading: Boolean,
    selectedPackages: Set<String>,
    onTogglePackage: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val queryState = rememberTextFieldState()
    val query = queryState.text.toString()
    var showProtected by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    // 仅响应用户手指真实拖拽列表时收起键盘，不误拦自动 BringIntoView 滚动
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                focusManager.clearFocus()
                keyboardController?.hide()
            }
        }
    }

    val (activeApps, availableApps, protectedApps) = remember(apps, query, selectedPackages) {
        val q = query.trim().lowercase()
        val matched = apps.filter { entry ->
            q.isEmpty() || entry.label.lowercase().contains(q) || entry.packageName.lowercase().contains(q)
        }
        val active = matched
            .filter { !it.isProtected && it.packageName in selectedPackages }
            .sortedBy { it.label.lowercase() }
        val available = matched
            .filter { !it.isProtected && it.packageName !in selectedPackages }
            .sortedWith(
                compareByDescending<InstalledAppEntry> { it.hasAudioPermission }
                    .thenBy { it.label.lowercase() },
            )
        val guarded = matched
            .filter { it.isProtected }
            .sortedBy { it.label.lowercase() }
        Triple(active, available, guarded)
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
            .padding(horizontal = PageHorizontalPadding),
    ) {
        // 通栏舒展搜索栏（与下方棉纸卡片左右严格齐宽，刷新按钮已轻盈归位报头右上角）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 14.dp)
                .height(46.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PaperSheet)
                .border(0.75.dp, Hairline, RoundedCornerShape(14.dp))
                .padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = InkFaint,
                modifier = Modifier.size(18.dp),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索应用名称或包名",
                        color = InkFaint,
                        fontSize = 13.sp,
                        maxLines = 1,
                    )
                }
                BasicTextField(
                    state = queryState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    onKeyboardAction = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                    textStyle = TextStyle(color = InkMain, fontSize = 13.5.sp),
                    cursorBrush = SolidColor(Terracotta),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .warmTapClickable { queryState.clearText() }
                        .padding(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "清空搜索",
                        tint = InkFaint,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        if (loading && apps.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Terracotta, strokeWidth = 2.dp)
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 28.dp),
            ) {
                // 分组 1：已接入（生效中）
                if (activeApps.isNotEmpty()) {
                    item(key = "hdr_active") {
                        SectionEyebrow(
                            text = "已接入 · 生效中 (${activeApps.size})",
                            accent = Terracotta,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    itemsIndexed(activeApps, key = { _, e -> e.packageName }) { idx, entry ->
                        GroupedPaperAppRow(
                            entry = entry,
                            checked = true,
                            isFirst = idx == 0,
                            isLast = idx == activeApps.lastIndex,
                            onToggle = {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                onTogglePackage(entry.packageName)
                            },
                            modifier = Modifier.animateItem(),
                        )
                    }
                    item(key = "sp_active") { Spacer(Modifier.height(18.dp)) }
                }

                // 分组 2：可接入应用（含麦克风权限的社交/语音/游戏应用智能靠前）
                if (availableApps.isNotEmpty() || activeApps.isEmpty()) {
                    item(key = "hdr_available") {
                        SectionEyebrow(
                            text = "可接入应用 (${availableApps.size})",
                            accent = InkFaint,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (availableApps.isEmpty()) {
                        item(key = "empty_available") {
                            PaperCard(contentPadding = PaddingValues(vertical = 18.dp, horizontal = 16.dp)) {
                                Text(
                                    text = if (query.isNotBlank()) "未找到匹配「$query」的应用" else "暂无其它可接入的第三方应用",
                                    color = InkFaint,
                                    fontSize = 12.5.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    } else {
                        itemsIndexed(availableApps, key = { _, e -> e.packageName }) { idx, entry ->
                            GroupedPaperAppRow(
                                entry = entry,
                                checked = false,
                                isFirst = idx == 0,
                                isLast = idx == availableApps.lastIndex,
                                onToggle = {
                                    focusManager.clearFocus()
                                    keyboardController?.hide()
                                    onTogglePackage(entry.packageName)
                                },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                }

                // 分组 3：系统硬隔离（默认收起，不干扰日常选 app）
                if (protectedApps.isNotEmpty()) {
                    item(key = "hdr_protected") {
                        Spacer(Modifier.height(18.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(PaperSheet)
                                .border(0.75.dp, Hairline, RoundedCornerShape(14.dp))
                                .warmTapClickable(pressedScale = 0.985f, pressedAlpha = 0.78f) {
                                    showProtected = !showProtected
                                }
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Shield,
                                    contentDescription = null,
                                    tint = Ochre,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = "系统硬隔离（${protectedApps.size} 个只读保护）",
                                    color = InkSub,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            EditorialExpandChevron(expanded = showProtected, size = 18.dp)
                        }
                    }

                    if (showProtected) {
                        item(key = "sp_protected_top") { Spacer(Modifier.height(8.dp)) }
                        itemsIndexed(protectedApps, key = { _, e -> e.packageName }) { idx, entry ->
                            GroupedPaperAppRow(
                                entry = entry,
                                checked = false,
                                isFirst = idx == 0,
                                isLast = idx == protectedApps.lastIndex,
                                onToggle = {},
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 支持 LazyColumn 高效复用的连续棉纸卡片行：
 * 真实应用圆角图标 + 干净单行包名 + 首末圆角连贯描边。
 */
@Composable
private fun GroupedPaperAppRow(
    entry: InstalledAppEntry,
    checked: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val topR = if (isFirst) 16.dp else 0.dp
    val botR = if (isLast) 16.dp else 0.dp
    val shape = RoundedCornerShape(topStart = topR, topEnd = topR, bottomStart = botR, bottomEnd = botR)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PaperSheet)
            .drawWithCache {
                val strokePx = 0.75.dp.toPx()
                val half = strokePx / 2f
                val w = size.width
                val h = size.height
                val r = 16.dp.toPx()
                val path = Path()
                if (isFirst && isLast) {
                    path.moveTo(half + r, half)
                    path.lineTo(w - half - r, half)
                    path.arcTo(Rect(w - half - 2 * r, half, w - half, half + 2 * r), -90f, 90f, false)
                    path.lineTo(w - half, h - half - r)
                    path.arcTo(Rect(w - half - 2 * r, h - half - 2 * r, w - half, h - half), 0f, 90f, false)
                    path.lineTo(half + r, h - half)
                    path.arcTo(Rect(half, h - half - 2 * r, half + 2 * r, h - half), 90f, 90f, false)
                    path.lineTo(half, half + r)
                    path.arcTo(Rect(half, half, half + 2 * r, half + 2 * r), 180f, 90f, false)
                    path.close()
                } else if (isFirst) {
                    path.moveTo(half, h)
                    path.lineTo(half, half + r)
                    path.arcTo(Rect(half, half, half + 2 * r, half + 2 * r), 180f, 90f, false)
                    path.lineTo(w - half - r, half)
                    path.arcTo(Rect(w - half - 2 * r, half, w - half, half + 2 * r), -90f, 90f, false)
                    path.lineTo(w - half, h)
                } else if (isLast) {
                    path.moveTo(half, 0f)
                    path.lineTo(half, h - half - r)
                    path.arcTo(Rect(half, h - half - 2 * r, half + 2 * r, h - half), 180f, -90f, false)
                    path.lineTo(w - half - r, h - half)
                    path.arcTo(Rect(w - half - 2 * r, h - half - 2 * r, w - half, h - half), 90f, -90f, false)
                    path.lineTo(w - half, 0f)
                } else {
                    path.moveTo(half, 0f)
                    path.lineTo(half, h)
                    path.moveTo(w - half, 0f)
                    path.lineTo(w - half, h)
                }
                val stroke = Stroke(width = strokePx)
                onDrawWithContent {
                    drawContent()
                    drawPath(path = path, color = Hairline, style = stroke)
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .warmTapClickable(
                    enabled = !entry.isProtected,
                    pressedScale = 0.99f,
                    pressedAlpha = 0.82f,
                    onClick = onToggle,
                )
                .padding(horizontal = 15.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIconThumb(
                packageName = entry.packageName,
                label = entry.label,
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = entry.label,
                    color = if (entry.isProtected) InkSub else InkMain,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = entry.packageName,
                    color = InkFaint,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.protectReason != null) {
                    Text(entry.protectReason, color = Ochre, fontSize = 10.5.sp)
                }
            }
            if (entry.isProtected) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = "受保护",
                    tint = Ochre.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp),
                )
            } else {
                Switch(
                    checked = checked,
                    onCheckedChange = { onToggle() },
                    colors = warmSwitchColors(),
                )
            }
        }
        if (!isLast) {
            HorizontalDivider(
                thickness = 0.6.dp,
                color = HairlineSoft,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}

@Composable
private fun AppIconThumb(
    packageName: String,
    label: String,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val iconPx = with(density) { 36.dp.roundToPx() }
    val icon by produceState(
        initialValue = AppIconCache.get(packageName),
        key1 = packageName,
    ) {
        if (value == null) {
            value = AppIconCache.load(context, packageName, iconPx)
        }
    }

    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(PaperLinen.copy(alpha = 0.7f))
            .border(0.5.dp, HairlineSoft, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = icon
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = label,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = label.take(1).uppercase(),
                color = InkSub,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

