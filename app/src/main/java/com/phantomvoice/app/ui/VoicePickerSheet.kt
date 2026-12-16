package com.phantomvoice.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phantomvoice.app.data.CustomVoicePreset
import com.phantomvoice.app.data.DoubaoEndpointConfig
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.VoiceCategory
import com.phantomvoice.app.data.VoicePreset

// =============================================================================
// 暖纸编辑风底部音色选择抽屉（69 款豆包 3.0 + 永久自定义音色管理 + 搜索分类 + 内嵌试听）
// =============================================================================

@Composable
internal fun VoicePickerSheetOverlay(
    visible: Boolean,
    selectedSpeakerId: String,
    customVoices: List<CustomVoicePreset>,
    previewStatus: String,
    previewBusy: Boolean,
    onSelectVoice: (String) -> Unit,
    onSaveCustomVoice: (originalId: String?, name: String, speakerId: String, resourceId: String) -> Unit,
    onDeleteCustomVoice: (String) -> Unit,
    onTestPreview: () -> Unit,
    onDismiss: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var editingVoice by remember { mutableStateOf<CustomVoicePreset?>(null) }
    var showCustomEditor by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (!visible) {
            showCustomEditor = false
            editingVoice = null
        }
    }

    val queryState = rememberTextFieldState()
    val query = queryState.text.toString()
    var selectedCategory by remember { mutableStateOf(VoiceCategory.ALL) }
    val listState = rememberLazyListState()

    // 仅在用户手指真实拖拽声线列表时收起键盘，不误拦自动 BringIntoView
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                focusManager.clearFocus()
                keyboardController?.hide()
            }
        }
    }

    val categoryCounts = remember(customVoices) {
        VoiceCategory.entries.associateWith { DoubaoVoicePresets.countFor(it, customVoices) }
    }
    val filteredVoices = remember(selectedCategory, query, customVoices) {
        DoubaoVoicePresets.filter(selectedCategory, query, customVoices)
    }
    val showAllGrouped = selectedCategory == VoiceCategory.ALL && query.isBlank()
    val showCustomManageTab = selectedCategory == VoiceCategory.CUSTOM && query.isBlank()
    val customPresets = remember(customVoices) {
        customVoices.map(DoubaoVoicePresets::toVoicePreset)
    }
    val zhFemaleRows = remember { DoubaoVoicePresets.filter(VoiceCategory.ZH_FEMALE).chunked(2) }
    val zhMaleRows = remember { DoubaoVoicePresets.filter(VoiceCategory.ZH_MALE).chunked(2) }
    val dialectRows = remember { DoubaoVoicePresets.filter(VoiceCategory.DIALECT).chunked(2) }
    val englishRows = remember { DoubaoVoicePresets.filter(VoiceCategory.ENGLISH).chunked(2) }
    val filteredRows = remember(filteredVoices) { filteredVoices.chunked(2) }

    LaunchedEffect(selectedCategory, query) {
        listState.scrollToItem(0)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        EditorialBottomSheetOverlay(
            visible = visible,
            onDismiss = onDismiss,
            onBackOverride = {
                if (showCustomEditor) {
                    showCustomEditor = false
                    editingVoice = null
                    true
                } else {
                    false
                }
            },
        ) {
            // 抽屉标题栏（无多余「完成」按钮，直接下滑或点遮罩即可优雅收起）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "VOLCENGINE · 豆包语音 3.0",
                        color = InkFaint,
                        fontSize = 9.5.sp,
                        letterSpacing = 1.6.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "选择声线",
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 19.sp,
                        color = InkMain,
                    )
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(TerracottaSoft)
                        .border(0.75.dp, Terracotta.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                        .warmTapClickable(enabled = !previewBusy, onClick = onTestPreview)
                        .padding(horizontal = 12.dp, vertical = 6.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (previewBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.6.dp,
                            color = Terracotta,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = null,
                            tint = Terracotta,
                            modifier = Modifier.size(13.5.dp),
                        )
                    }
                    Text("试听", color = Terracotta, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                }
            }

                if (previewStatus.isNotBlank()) {
                    Text(
                        text = previewStatus,
                        color = when {
                            previewStatus.startsWith("试听完成") || previewStatus.startsWith("试听播放中") -> Sage
                            previewStatus.startsWith("正在") -> InkSub
                            else -> Rust
                        },
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }

                // 轻盈暖纸搜索框
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .height(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(PaperSheet)
                        .border(0.75.dp, Hairline, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(16.dp),
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (query.isEmpty()) {
                            Text(
                                text = "搜索 ${DoubaoVoicePresets.all.size + customVoices.size} 款 3.0 音色（如 团子、川妹、猴哥）",
                                color = InkFaint,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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
                            textStyle = TextStyle(color = InkMain, fontSize = 13.sp),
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
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                // 分类筛选胶囊条（横向流畅滚动）
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(VoiceCategory.entries, key = { it.name }) { cat ->
                        val active = selectedCategory == cat
                        val count = categoryCounts[cat] ?: 0
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) TerracottaSoft else PaperSheet)
                                .border(
                                    0.75.dp,
                                    if (active) Terracotta.copy(alpha = 0.55f) else Hairline,
                                    RoundedCornerShape(14.dp),
                                )
                                .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.75f) {
                                    selectedCategory = cat
                                }
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "${cat.label} · $count",
                                color = if (active) Terracotta else InkSub,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 0.75.dp, color = Hairline)

                // 虚拟化双列声线网格 + 自定义音色管理
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 430.dp),
                    contentPadding = PaddingValues(top = 12.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showCustomManageTab) {
                        item(key = "add_custom_btn") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(TerracottaSoft.copy(alpha = 0.72f))
                                    .border(0.75.dp, Terracotta.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                    .warmTapClickable(pressedScale = 0.98f, pressedAlpha = 0.78f) {
                                        editingVoice = null
                                        showCustomEditor = true
                                    }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = null,
                                    tint = Terracotta,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "添加自定义 / 声音复刻音色",
                                    color = Terracotta,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        if (customVoices.isEmpty()) {
                            item(key = "empty_custom") {
                                Text(
                                    text = "支持火山引擎声音复刻 ID（S_...）与自定义 3.0 音色\n独立绑定 Resource ID，切换内置音色绝不丢失",
                                    color = InkFaint,
                                    fontSize = 12.sp,
                                    lineHeight = 19.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 26.dp, horizontal = 8.dp),
                                )
                            }
                        } else {
                            items(
                                items = customVoices,
                                key = { "cust_mgr_${it.id}" },
                            ) { custom ->
                                CustomVoiceManageRow(
                                    custom = custom,
                                    selected = custom.id.trim() == selectedSpeakerId.trim(),
                                    onSelect = { onSelectVoice(custom.id) },
                                    onEdit = {
                                        editingVoice = custom
                                        showCustomEditor = true
                                    },
                                    onDelete = { onDeleteCustomVoice(custom.id) },
                                )
                            }
                        }
                    } else if (showAllGrouped) {
                        if (customPresets.isNotEmpty()) {
                            item(key = "hdr_custom_top") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 2.dp, bottom = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "自定义声线 (${customPresets.size})",
                                        color = Terracotta,
                                        fontSize = 10.5.sp,
                                        letterSpacing = 1.4.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "+ 添加",
                                        color = Terracotta,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier
                                            .warmTapClickable {
                                                editingVoice = null
                                                showCustomEditor = true
                                            }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            items(
                                items = customPresets.chunked(2),
                                key = { row -> "c_${row.first().id}" },
                            ) { rowItems ->
                                VoicePresetPairRow(
                                    rowItems = rowItems,
                                    selectedSpeakerId = selectedSpeakerId,
                                    onSelectVoice = onSelectVoice,
                                )
                            }
                        }
                        item(key = "hdr_zh_f") {
                            Text(
                                text = "中文女声 (${categoryCounts[VoiceCategory.ZH_FEMALE] ?: 0})",
                                color = InkFaint,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.4.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(
                                    start = 2.dp,
                                    top = if (customPresets.isNotEmpty()) 8.dp else 0.dp,
                                    bottom = 2.dp,
                                ),
                            )
                        }
                        items(items = zhFemaleRows, key = { row -> "zf_${row.first().id}" }) { rowItems ->
                            VoicePresetPairRow(rowItems, selectedSpeakerId, onSelectVoice)
                        }
                        item(key = "hdr_zh_m") {
                            Text(
                                text = "中文男声 (${categoryCounts[VoiceCategory.ZH_MALE] ?: 0})",
                                color = InkFaint,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.4.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 2.dp, top = 8.dp, bottom = 2.dp),
                            )
                        }
                        items(items = zhMaleRows, key = { row -> "zm_${row.first().id}" }) { rowItems ->
                            VoicePresetPairRow(rowItems, selectedSpeakerId, onSelectVoice)
                        }
                        item(key = "hdr_dialect") {
                            Text(
                                text = "趣味方言 (${categoryCounts[VoiceCategory.DIALECT] ?: 0})",
                                color = InkFaint,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.4.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 2.dp, top = 8.dp, bottom = 2.dp),
                            )
                        }
                        items(items = dialectRows, key = { row -> "dl_${row.first().id}" }) { rowItems ->
                            VoicePresetPairRow(rowItems, selectedSpeakerId, onSelectVoice)
                        }
                        item(key = "hdr_en") {
                            Text(
                                text = "英语外语 (${categoryCounts[VoiceCategory.ENGLISH] ?: 0})",
                                color = InkFaint,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.4.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 2.dp, top = 8.dp, bottom = 2.dp),
                            )
                        }
                        items(items = englishRows, key = { row -> "en_${row.first().id}" }) { rowItems ->
                            VoicePresetPairRow(rowItems, selectedSpeakerId, onSelectVoice)
                        }
                    } else if (filteredRows.isEmpty()) {
                        item(key = "empty_voice") {
                            Text(
                                text = "未找到匹配「$query」的音色",
                                color = InkFaint,
                                fontSize = 12.5.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                            )
                        }
                    } else {
                        item(key = "hdr_filtered") {
                            Text(
                                text = "${selectedCategory.label} (${filteredVoices.size})",
                                color = InkFaint,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.4.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 2.dp, bottom = 2.dp),
                            )
                        }
                        items(
                            items = filteredRows,
                            key = { row -> "flt_${row.first().id}" },
                        ) { rowItems ->
                            VoicePresetPairRow(
                                rowItems = rowItems,
                                selectedSpeakerId = selectedSpeakerId,
                                onSelectVoice = onSelectVoice,
                            )
                        }
                    }
                }
        }

        // 温暖编辑风自定义音色编辑浮卡（添加 / 修改昵称、Speaker ID、专属 Resource ID）
        AnimatedVisibility(
            visible = visible && showCustomEditor,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(200, easing = EditorialEaseOut)),
            exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)),
        ) {
            CustomVoiceEditorOverlay(
                initial = editingVoice,
                existingCustomVoices = customVoices,
                onDismiss = {
                    showCustomEditor = false
                    editingVoice = null
                },
                onSave = { name, speakerId, resourceId ->
                    onSaveCustomVoice(editingVoice?.id, name, speakerId, resourceId)
                    showCustomEditor = false
                    editingVoice = null
                },
            )
        }
    }
}

@Composable
private fun CustomVoiceManageRow(
    custom: CustomVoicePreset,
    selected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) TerracottaSoft else PaperSheet)
            .border(
                0.75.dp,
                if (selected) Terracotta.copy(alpha = 0.6f) else Hairline,
                RoundedCornerShape(14.dp),
            )
            .warmTapClickable(pressedScale = 0.985f, pressedAlpha = 0.8f, onClick = onSelect)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (selected) Terracotta else Hairline),
        )
        Spacer(Modifier.width(9.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = custom.name.trim().ifEmpty { custom.id },
                    color = if (selected) Terracotta else InkMain,
                    fontSize = 13.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = DoubaoVoicePresets.resourceIdLabel(custom.resourceId),
                    color = if (selected) Terracotta else InkSub,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (selected) PaperSheet.copy(alpha = 0.8f) else PaperLinen)
                        .padding(horizontal = 5.dp, vertical = 1.5.dp),
                )
            }
            Text(
                text = custom.id,
                color = InkFaint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .warmTapClickable(onClick = onEdit),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = "编辑",
                    tint = InkSub,
                    modifier = Modifier.size(15.dp),
                )
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .warmTapClickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "删除",
                    tint = Rust.copy(alpha = 0.85f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun CustomVoiceEditorOverlay(
    initial: CustomVoicePreset?,
    existingCustomVoices: List<CustomVoicePreset>,
    onDismiss: () -> Unit,
    onSave: (name: String, speakerId: String, resourceId: String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var speakerId by remember(initial) { mutableStateOf(initial?.id.orEmpty()) }
    var isClone by remember(initial) {
        mutableStateOf(DoubaoVoicePresets.isV3Clone(initial?.resourceId.orEmpty()))
    }
    val trimmedId = speakerId.trim()
    val originalId = initial?.id?.trim()
    val conflictHint = remember(trimmedId, originalId, existingCustomVoices) {
        when {
            trimmedId.isEmpty() -> null
            DoubaoVoicePresets.all.any { it.id.equals(trimmedId, ignoreCase = true) } ->
                "该 ID 与内置豆包 3.0 音色冲突，请勿覆盖内置声线"
            existingCustomVoices.any { item ->
                val itemId = item.id.trim()
                itemId.equals(trimmedId, ignoreCase = true) &&
                    (originalId == null || !itemId.equals(originalId, ignoreCase = true))
            } -> "已存在相同 ID 的其他自定义音色，请先修改或删除旧项"
            else -> null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x5A1F1C18))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onDismiss()
                },
            )
            .imePadding()
            .padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .clip(RoundedCornerShape(22.dp))
                .background(PaperBg)
                .border(0.85.dp, Hairline, RoundedCornerShape(22.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "CUSTOM VOICE · 3.0",
                    color = InkFaint,
                    fontSize = 9.5.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (initial == null) "添加自定义 3.0 音色" else "编辑自定义 3.0 音色",
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = InkMain,
                )
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("音色昵称") },
                placeholder = { Text("如：我的声音复刻", color = InkFaint) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = warmTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = speakerId,
                onValueChange = { speakerId = it },
                label = { Text("3.0 音色 ID") },
                placeholder = { Text("如：S_... 或 *_v3_...", color = InkFaint) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = warmTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("音色类型", color = InkSub, fontSize = 12.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(false to "3.0 标准音色", true to "3.0 声音复刻").forEach { (cloneFlag, label) ->
                        val active = isClone == cloneFlag
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) TerracottaSoft else PaperSheet)
                                .border(
                                    0.75.dp,
                                    if (active) Terracotta.copy(alpha = 0.55f) else Hairline,
                                    RoundedCornerShape(10.dp),
                                )
                                .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.75f) {
                                    focusManager.clearFocus()
                                    keyboardController?.hide()
                                    isClone = cloneFlag
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                color = if (active) Terracotta else InkSub,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                AnimatedVisibility(visible = isClone) {
                    Text(
                        text = "自动启用声音复刻还原增强（seed-icl-3.0）",
                        color = InkFaint,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
                AnimatedVisibility(visible = conflictHint != null) {
                    Text(
                        text = conflictHint.orEmpty(),
                        color = Rust,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(PaperSheet)
                        .border(0.75.dp, Hairline, RoundedCornerShape(20.dp))
                        .warmTapClickable {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onDismiss()
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = InkSub, fontSize = 13.sp)
                }
                val canSave = trimmedId.isNotEmpty() && conflictHint == null
                Box(
                    modifier = Modifier
                        .weight(1.4f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (canSave) Terracotta else Terracotta.copy(alpha = 0.35f))
                        .warmTapClickable(enabled = canSave) {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            val res = if (isClone) DoubaoEndpointConfig.TTS_3_0_CLONE_RESOURCE_ID else ""
                            onSave(name, speakerId, res)
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "保存并选中",
                        color = PaperSheet,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun VoicePresetPairRow(
    rowItems: List<com.phantomvoice.app.data.VoicePreset>,
    selectedSpeakerId: String,
    onSelectVoice: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        rowItems.forEach { preset ->
            val sel = preset.id == selectedSpeakerId
            val shortStyle = preset.tag.substringAfter("·", preset.tag)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (sel) TerracottaSoft else PaperSheet)
                    .border(
                        0.75.dp,
                        if (sel) Terracotta.copy(alpha = 0.6f) else Hairline,
                        RoundedCornerShape(13.dp),
                    )
                    .warmTapClickable(pressedScale = 0.97f, pressedAlpha = 0.78f) {
                        onSelectVoice(preset.id)
                    }
                    .padding(horizontal = 11.dp, vertical = 10.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (sel) Terracotta else Hairline),
                    )
                    Text(
                        text = preset.name,
                        color = if (sel) Terracotta else InkMain,
                        fontSize = 13.sp,
                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    text = shortStyle,
                    color = if (sel) Terracotta.copy(alpha = 0.8f) else InkFaint,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                )
            }
        }
        if (rowItems.size == 1) {
            Spacer(Modifier.weight(1f))
        }
    }
}
