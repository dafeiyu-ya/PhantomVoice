package com.phantomvoice.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * 暖纸编辑风统一底部抽屉容器：
 * - 无多余关闭/完成按钮，支持顶部抓手直接下拉 + 内部列表滚到顶无缝接管下拉关闭；
 * - 1:1 跟手位移、遮罩透明度实时联动、向上拖拽微阻尼、快速轻甩即关、未达阈值柔和回弹；
 * - 温润 28dp 顶角 + 细描边阴影 + 拖拽时微亮拉宽的胶囊把手。
 */
@Composable
internal fun EditorialBottomSheetOverlay(
    visible: Boolean,
    onDismiss: () -> Unit,
    onBackOverride: (() -> Boolean)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnBackOverride by rememberUpdatedState(onBackOverride)
    val density = LocalDensity.current
    val dismissDistancePx = with(density) { 112.dp.toPx() }
    val dismissVelocityPx = with(density) { 920.dp.toPx() }
    val defaultSheetHeightPx = with(density) { 420.dp.toPx() }

    var renderOverlay by remember { mutableStateOf(visible) }
    var sheetHeightPx by remember { mutableFloatStateOf(defaultSheetHeightPx) }
    var isDragging by remember { mutableStateOf(false) }
    var isDismissing by remember { mutableStateOf(false) }
    // 同步跟踪当前手势位移，避免高频触控或快甩时异步 snapTo 晚于 onPreFling 导致抽屉定格半空
    var liveDragY by remember { mutableFloatStateOf(0f) }

    // progress: 0f = 完全收起（在屏外底部），1f = 完全展开
    val reveal = remember { Animatable(if (visible) 1f else 0f) }
    val dragOffsetY = remember { Animatable(0f) }

    LaunchedEffect(visible) {
        if (visible) {
            renderOverlay = true
            isDismissing = false
            isDragging = false
            liveDragY = 0f
            dragOffsetY.snapTo(0f)
            reveal.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 0.88f,
                    stiffness = 460f,
                ),
            )
        } else if (renderOverlay) {
            isDismissing = true
            isDragging = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            if (dragOffsetY.value < sheetHeightPx * 0.85f) {
                reveal.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 200, easing = EditorialEaseOut),
                )
            } else {
                reveal.snapTo(0f)
            }
            liveDragY = 0f
            dragOffsetY.snapTo(0f)
            isDismissing = false
            renderOverlay = false
        }
    }

    if (!renderOverlay) return

    BackHandler(enabled = visible && !isDismissing) {
        if (currentOnBackOverride?.invoke() != true) {
            isDismissing = true
            currentOnDismiss()
        }
    }

    fun snapDragImmediate(next: Float) {
        liveDragY = next
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dragOffsetY.snapTo(next)
        }
    }

    fun settleDrag(velocityY: Float) {
        isDragging = false
        if (isDismissing) return
        val currentOffset = maxOf(liveDragY, dragOffsetY.value)
        val shouldDismiss = currentOffset >= dismissDistancePx ||
            (velocityY >= dismissVelocityPx && currentOffset > dismissDistancePx * 0.22f)
        if (shouldDismiss) {
            isDismissing = true
            scope.launch {
                val targetY = maxOf(sheetHeightPx, defaultSheetHeightPx)
                liveDragY = targetY
                dragOffsetY.animateTo(
                    targetValue = targetY,
                    animationSpec = tween(durationMillis = 180, easing = EditorialEaseOut),
                )
                currentOnDismiss()
            }
        } else {
            scope.launch {
                liveDragY = 0f
                dragOffsetY.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                )
            }
        }
    }

    // 列表滚到顶时无缝接管向下滑动为抽屉下拉关闭
    val nestedScrollConnection = remember(dismissDistancePx, dismissVelocityPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || isDismissing) return Offset.Zero
                val dy = available.y
                // 当抽屉已被拉下偏移时，向上回拉优先把抽屉拉回原位，再滚列表
                if (dy < 0f && liveDragY > 0f) {
                    isDragging = true
                    val next = (liveDragY + dy).coerceAtLeast(0f)
                    val consumedY = next - liveDragY
                    snapDragImmediate(next)
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput || isDismissing) return Offset.Zero
                val dy = available.y
                // 列表已到顶部、仍有向下剩余滑动量 → 接管为下拉关闭抽屉
                if (dy > 0f) {
                    isDragging = true
                    val next = (liveDragY + dy).coerceAtLeast(0f)
                    snapDragImmediate(next)
                    return Offset(0f, dy)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (isDismissing) return Velocity.Zero
                val hadDrag = isDragging || liveDragY > 0f
                isDragging = false
                if (liveDragY > 0f) {
                    settleDrag(available.y)
                    return available
                }
                if (hadDrag) {
                    snapDragImmediate(0f)
                }
                return Velocity.Zero
            }
        }
    }

    val handleWidth by animateDpAsState(
        targetValue = if (isDragging) 48.dp else 38.dp,
        animationSpec = tween(160),
        label = "sheet_handle_w",
    )
    val handleColor by animateColorAsState(
        targetValue = if (isDragging) Terracotta.copy(alpha = 0.62f) else Hairline,
        animationSpec = tween(160),
        label = "sheet_handle_c",
    )

    Box(modifier = Modifier.fillMaxSize()) {
        // 联动暗遮罩（drawBehind 渲染层读取进度，零组合重组）
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val safeHeight = maxOf(sheetHeightPx, 1f)
                    val dragDismissProgress = (dragOffsetY.value / safeHeight).coerceIn(0f, 1f)
                    val scrimAlpha = (reveal.value * (1f - dragDismissProgress)).coerceIn(0f, 1f) * 0.36f
                    if (scrimAlpha > 0.001f) {
                        drawRect(Color(0xFF1F1C18).copy(alpha = scrimAlpha))
                    }
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !isDismissing,
                    onClick = {
                        if (!isDismissing) {
                            isDismissing = true
                            currentOnDismiss()
                        }
                    },
                ),
        )

        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .onSizeChanged { sz ->
                    if (sz.height > 0) sheetHeightPx = sz.height.toFloat()
                }
                .graphicsLayer {
                    val safeHeight = maxOf(sheetHeightPx, 1f)
                    translationY = (1f - reveal.value) * safeHeight + dragOffsetY.value
                }
                .nestedScroll(nestedScrollConnection)
                .shadow(
                    elevation = 18.dp,
                    shape = sheetShape,
                    ambientColor = Color(0x331F1C18),
                    spotColor = Color(0x3D1F1C18),
                )
                .clip(sheetShape)
                .background(PaperBg)
                .border(0.8.dp, Hairline.copy(alpha = 0.85f), sheetShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                )
                .pointerInput(dismissDistancePx, dismissVelocityPx) {
                    val tracker = VelocityTracker()
                    var totalDragY = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            if (isDismissing) return@detectVerticalDragGestures
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            totalDragY = 0f
                            tracker.resetTracking()
                            isDragging = true
                        },
                        onDragEnd = {
                            if (isDismissing) return@detectVerticalDragGestures
                            val vy = tracker.calculateVelocity().y
                            settleDrag(vy)
                        },
                        onDragCancel = {
                            if (isDismissing) return@detectVerticalDragGestures
                            settleDrag(0f)
                        },
                        onVerticalDrag = { change, dragAmount ->
                            if (isDismissing) return@detectVerticalDragGestures
                            change.consume()
                            totalDragY += dragAmount
                            tracker.addPosition(change.uptimeMillis, Offset(0f, totalDragY))
                            val current = liveDragY
                            val next = if (current + dragAmount < 0f) {
                                // 向上微拉柔和橡皮筋阻尼（最多上浮 10px）
                                (current + dragAmount * 0.14f).coerceAtLeast(-10f)
                            } else {
                                (current + dragAmount).coerceAtLeast(0f)
                            }
                            snapDragImmediate(next)
                        },
                    )
                }
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
        ) {
            // 顶部拖拽抓手视觉条（整张抽屉非滚动区与列表顶部均可 1:1 丝滑下拉关闭）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 11.dp, bottom = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(handleWidth)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(handleColor),
                )
            }

            // 抽屉业务内容（同样支持在非滚动标题区域直接下滑关闭）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                content = content,
            )
        }
    }
}
