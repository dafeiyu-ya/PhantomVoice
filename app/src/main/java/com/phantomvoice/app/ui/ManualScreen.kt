package com.phantomvoice.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phantomvoice.app.BuildConfig
import kotlinx.coroutines.launch

// 与主界面完全一致的 Warm Minimalism + Editorial Design 色板
private val ManualPaperBg = Color(0xFFF6F2EA)
private val ManualPaperSheet = Color(0xFFFFFCF7)
private val ManualPaperLinen = Color(0xFFEDE6DA)
private val ManualHairline = Color(0xFFE2D9C9)
private val ManualTerracotta = Color(0xFFC85A32)
private val ManualTerracottaSoft = Color(0xFFF5E3DA)
private val ManualSage = Color(0xFF4A7856)
private val ManualSageSoft = Color(0xFFE5EFE7)
private val ManualOchre = Color(0xFFB37B2C)
private val ManualInkMain = Color(0xFF1F1C18)
private val ManualInkSub = Color(0xFF6B6359)
private val ManualInkFaint = Color(0xFF9E9589)

private val ManualChapters = listOf(
    "01 简介",
    "02 教程",
    "03 原理",
    "04 安全",
)

@Composable
fun PhantomManualScreen(
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { ManualChapters.size })
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val currentChapter by remember { derivedStateOf { pagerState.currentPage } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ManualPaperBg),
    ) {
        ManualPaperGrain(modifier = Modifier.fillMaxSize())

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // 极简统一报头：左侧 36dp 圆形返回键 + 标题 + 右侧轻量版本标
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ManualPaperSheet)
                        .border(0.75.dp, ManualHairline, CircleShape)
                        .warmTapClickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回",
                        tint = ManualInkMain,
                        modifier = Modifier.size(17.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = "PHANTOM VOICE · MANUAL",
                        color = ManualInkFaint,
                        fontSize = 9.sp,
                        letterSpacing = 1.8.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "使用手册",
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 21.sp,
                        color = ManualInkMain,
                    )
                }

                Text(
                    text = "v${BuildConfig.VERSION_NAME}",
                    color = ManualInkFaint,
                    fontSize = 11.sp,
                    letterSpacing = 0.6.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(ManualPaperLinen.copy(alpha = 0.8f))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }

            // 与底栏同源的暖亚麻分段滑轨（1:1 跟随左右滑页手势实时滑动）
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, bottom = 12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ManualPaperLinen)
                    .border(0.6.dp, ManualHairline.copy(alpha = 0.85f), RoundedCornerShape(14.dp))
                    .padding(3.dp)
                    .height(34.dp),
            ) {
                val tabWidth = maxWidth / ManualChapters.size
                val tabWidthPx = with(density) { tabWidth.toPx() }

                // L1 柔白棉纸滑块（纯 GPU 绘制阶段读取偏移，滑页全程零重组）
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .graphicsLayer {
                            val progress = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                                .coerceIn(0f, (ManualChapters.size - 1).toFloat())
                            translationX = progress * tabWidthPx
                        }
                        .width(tabWidth)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(11.dp))
                        .background(ManualPaperSheet)
                        .border(0.75.dp, ManualHairline, RoundedCornerShape(11.dp)),
                )

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ManualChapters.forEachIndexed { idx, label ->
                        val active = currentChapter == idx
                        val labelColor by animateColorAsState(
                            targetValue = if (active) ManualTerracotta else ManualInkSub,
                            animationSpec = tween(durationMillis = 160),
                            label = "manualChapterColor",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .warmTapClickable(pressedScale = 0.96f, pressedAlpha = 0.72f) {
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                color = labelColor,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.75.dp, color = ManualHairline)

            // 支持 1:1 左右手势滑动翻章的阅读区（各章独立纵向滚动）
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { chapter ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when (chapter) {
                        0 -> ChapterOverview()
                        1 -> ChapterTutorial()
                        2 -> ChapterArchitecture()
                        3 -> ChapterSafety()
                    }

                    // 章节底部翻页导引
                    HorizontalDivider(thickness = 0.75.dp, color = ManualHairline)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (chapter > 0) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(ManualPaperSheet)
                                    .border(0.8.dp, ManualHairline, RoundedCornerShape(18.dp))
                                    .warmTapClickable {
                                        scope.launch { pagerState.animateScrollToPage(chapter - 1) }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = null,
                                    tint = ManualInkSub,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(ManualChapters[chapter - 1], color = ManualInkSub, fontSize = 12.sp)
                            }
                        } else {
                            Spacer(Modifier.width(1.dp))
                        }

                        if (chapter < ManualChapters.lastIndex) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(ManualTerracottaSoft)
                                    .border(0.8.dp, ManualTerracotta.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                                    .warmTapClickable {
                                        scope.launch { pagerState.animateScrollToPage(chapter + 1) }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    "下一章：${ManualChapters[chapter + 1]}",
                                    color = ManualTerracotta,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Icon(
                                    Icons.AutoMirrored.Rounded.ArrowForward,
                                    contentDescription = null,
                                    tint = ManualTerracotta,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(ManualSageSoft)
                                    .border(0.8.dp, ManualSage.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                                    .warmTapClickable(onClick = onClose)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    "完成阅读",
                                    color = ManualSage,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// 01 · 产品简介
// =============================================================================

@Composable
private fun ChapterOverview() {
    ChapterTitleBlock(
        number = "CHAPTER 01",
        title = "什么是幻声AI",
        lead = "一款基于安卓原生音频路由的实时 AI 变声与双向翻译工具，支持 Root 与 Shizuku 免 Root，零 Hook、不改系统、停机即还原。",
    )

    ManualSectionHeading("四大场景")

    ManualInfoCard(
        badge = "实时对话",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "语音通话与游戏连麦",
        body = "边说边变声，支持一键切换「AI 变声 / 原声透传 / 闭麦静音」，连麦开黑随开随用。",
    )

    ManualInfoCard(
        badge = "实时翻译",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "双向语音同传",
        body = "支持「方舟翻译 + 3.0 声线」与「同声传译 2.0（原声复刻）」自由切换。开启「听对方」可看悬浮双语字幕，戴耳机还能静音原声直接听译文。",
    )

    ManualInfoCard(
        badge = "录音发送",
        badgeColor = ManualOchre,
        badgeBg = ManualPaperLinen,
        title = "微信 / QQ 变声与翻译语音条",
        body = "先预录或输入文字合成（支持 [轻笑]、[叹气] 等情感标签），还可开启「变声翻译」自动译为 14 国语种并用当前 3.0 声线发声；切到目标应用按住录音即可自动灌入，播完轻震提示松手。",
    )

    ManualInfoCard(
        badge = "本地 MCP",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "本地 AI 助手联动",
        body = "开启后可供本机 AI 助手直接语音控制启停变声、切翻译语种、换音色或生成语音条。",
    )

    ManualSectionHeading("核心特点")

    ManualBulletList(
        listOf(
            "双授权模式" to "支持 Root（KernelSU）与免 Root（Shizuku）自由切换。",
            "白名单生效" to "只对「应用」页勾选的软件生效，其他应用不受影响。",
            "零 Hook 零残留" to "不修改目标应用，不改系统分区，停止引擎即彻底还原。",
            "悬浮球与实况通知" to "切后台自动浮现波浪悬浮球（单击展开、拖动贴边、长按缩成微标）；Android 16+ 支持状态栏实况胶囊快捷控制。",
        ),
    )
}

// =============================================================================
// 02 · 使用教程
// =============================================================================

@Composable
private fun ChapterTutorial() {
    ChapterTitleBlock(
        number = "CHAPTER 02",
        title = "三步上手",
        lead = "首次配置约 1 分钟，之后在主屏或悬浮球一键操控即可。",
    )

    ManualSectionHeading("初次准备")

    ManualStepItem(
        step = "1",
        title = "填写豆包 API Key",
        body = "打开「设置 → 03 · 豆包语音服务」，填入火山引擎 API Key，点「测试并试听」听到声音即配置成功。",
    )

    ManualStepItem(
        step = "2",
        title = "勾选目标应用",
        body = "切到「应用」页，打开需要变声或翻译的应用开关。",
    )

    ManualStepItem(
        step = "3",
        title = "选择授权并启动",
        body = "在「设置 → 01」选择 Root 或 Shizuku（免 Root 需先启动 Shizuku 并点授权），回到「声控」页轻触启动即可。",
    )

    ManualSectionHeading("场景用法")

    ManualInfoCard(
        badge = "实时对话",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "通话与连麦变声",
        body = "启动后直接在目标应用开麦即可。戴耳机时可点右上角「耳返」自听变声效果，拔耳机自动关闭防啸叫。",
    )

    ManualInfoCard(
        badge = "实时翻译",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "双向翻译与听对方",
        body = "1. 在「设置 → 04 · 翻译引擎」选「方舟翻译」或「同传 2.0」并测试连通（同传 2.0 字幕实时出，短句整句平滑播报、长句满 2.4s 自动流式接续）。\n2. 主屏切到「实时翻译」选好语种；点底部「听对方」可开悬浮字幕（支持解锁拖动或独立关闭字幕），戴耳机还能开「翻译对方声音」直接听译文。",
    )

    ManualInfoCard(
        badge = "录音发送",
        badgeColor = ManualOchre,
        badgeBg = ManualPaperLinen,
        title = "发送变声 / 翻译语音条",
        body = "启动后点「开始预录」或「文字合成」，试听满意后切到微信/QQ 按住说话即可自动灌入，震动提示后松手发送。如需外语语音条，可在主屏底部「变声翻译」或悬浮球底栏「译:关」一键开启（需填写 04 方舟 Key）。",
    )

    ManualInfoCard(
        badge = "浮窗与胶囊",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "悬浮球与实况通知",
        body = "引擎启动切到后台自动浮现悬浮球：单击展开、拖动贴边、长按缩成侧边微标；可在「设置 → 01」开关贴边液态吸附、点击展开音效与 Android 16+ 实况通知（需在系统通知设置允许实况通知）。",
    )

    ManualInfoCard(
        badge = "本地 MCP",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "接入本地 AI 助手",
        body = "在「设置 → 05」打开开关，复制地址与 Token 填入本地 AI 助手即可。若切后台断连，请开启后台保活。",
    )

    ManualSectionHeading("常见问题")

    ManualBulletList(
        listOf(
            "对方听不到变声" to "确认该软件已在「应用」页勾选；通话中可在「设置 → 06 · 音频桥诊断」查看是否已接管。",
            "耳返点不开" to "实时对话与实时翻译下，为防外放啸叫，需先佩戴耳机才能开启耳返（录音发送不限）。",
            "游戏语音不出字幕或误译台词" to "打开「设置 → 02 · 声学与收音 → 收音与断句 → 对方听译拾音轨」，默认已过滤游戏音效；若小众游戏不出字幕可勾选「游戏音效」。",
            "录音变声翻译提示缺 Key" to "录音发送的「变声翻译」走火山方舟翻译，请在「设置 → 04 · 翻译引擎」填入火山方舟 API Key。",
            "同传 2.0 提示未配置" to "若与豆包语音 3.0 同项目开通，留空即可自动复用 03 密钥；否则单独填入同传 2.0 密钥。",
            "本地 MCP 切后台断连" to "请在「设置 → 05」放行电池白名单，或开启「悬浮窗防冻结保活」。",
        ),
    )
}

// =============================================================================
// 03 · 底层机制
// =============================================================================

@Composable
private fun ChapterArchitecture() {
    ChapterTitleBlock(
        number = "CHAPTER 03",
        title = "底层原理",
        lead = "通过安卓原生音频路由（AudioPolicy + 虚拟声卡）透明接管白名单应用，不注入、不修改任何目标软件。",
    )

    ManualSectionHeading("我说给对方（上行）")

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowNodeCard(
            step = "STEP 1 · 收音",
            title = "采集真实麦克风",
            detail = "按本地音量门限自动断句并保留开头缓冲，避免吞掉前几个字。",
            accent = ManualInkMain,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 2 · 云端处理",
            title = "语音识别 → 翻译 / 变声合成",
            detail = "实时变声与录音发送走豆包 3.0 声线（录音发送可叠加方舟变声翻译）；实时翻译可选「方舟翻译 + 3.0 声线」或「同传 2.0 原声复刻」。",
            accent = ManualTerracotta,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 3 · 虚拟声卡注入",
            title = "音频桥写入虚拟麦",
            detail = "将合成语音平滑送入系统虚拟声卡，仅对白名单内应用生效；开耳返时同步播到耳机。",
            accent = ManualSage,
        )
    }

    ManualSectionHeading("对方说给我听（下行）")

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowNodeCard(
            step = "IN 1 · 白名单内录",
            title = "独立捕获对方声音",
            detail = "默认只读内录，保留对方原声与游戏音效；戴耳机开「翻译对方声音」后，静音所选轨原声改播译文。",
            accent = ManualSage,
        )
        FlowArrow()
        FlowNodeCard(
            step = "IN 2 · 转译与呈现",
            title = "实时双语字幕 / 耳机播报",
            detail = "将对方语音实时转译为悬浮双语字幕；开启声音翻译时（同传 2.0 短句整句平滑/长句高水位接续，方舟走 3.0 声线流式合成）播入耳机，拔耳机自动恢复原声。",
            accent = ManualTerracotta,
        )
    }

    ManualSectionHeading("关键设计")

    ManualBulletList(
        listOf(
            "双端并发不抢麦" to "采用安卓标准并发录音机制，本应用采真麦的同时，目标应用稳定录虚拟麦。",
            "自动感知开录" to "录音发送模式下监听目标应用开录事件，按下录音键立刻自动灌入语音条。",
            "独立音轨隔离" to "上行虚拟麦与下行内录互不干扰，切换「听对方」或静音原声不会打断通话。",
        ),
    )
}

// =============================================================================
// 04 · 安全与系统完整性
// =============================================================================

@Composable
private fun ChapterSafety() {
    ChapterTitleBlock(
        number = "CHAPTER 04",
        title = "会不会损坏系统？",
        lead = "不会。不改系统分区、零 Hook、纯内存运行，停止引擎即恢复原状。",
    )

    // 醒目鼠尾草绿安全背书卡片
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(ManualSageSoft)
            .border(0.9.dp, ManualSage.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = Icons.Rounded.VerifiedUser,
            contentDescription = null,
            tint = ManualSage,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(22.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "零系统修改承诺",
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = ManualInkMain,
            )
            Text(
                text = "不刷模块、不改系统分区、不写开机脚本。卸载或重启手机后无任何残留。",
                color = ManualInkSub,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
            )
        }
    }

    ManualSectionHeading("安全边界")

    SafetyCheckItem(
        title = "1. 系统分区全程只读",
        detail = "绝不修改系统分区文件或音频配置文件。",
    )

    SafetyCheckItem(
        title = "2. 纯内存运行，停机即还原",
        detail = "所有路由策略仅在内存中临时生效，停止引擎、闪退或重启都会自动回收。",
    )

    SafetyCheckItem(
        title = "3. 零 Hook 架构",
        detail = "不使用 Xposed / LSPosed / Frida 等进程注入手段，降低风控风险。",
    )

    SafetyCheckItem(
        title = "4. 硬隔离系统进程与蜂窝电话",
        detail = "系统核心进程与运营商电话被硬隔离，来电或外呼时自动退让。",
    )

    SafetyCheckItem(
        title = "5. 密钥本地存储与 MCP 隔离",
        detail = "API Key 仅存本机私有目录并直连官方接口；本地 MCP 仅限本机访问并校验 Token，绝不暴露 API Key。",
    )

    EditorialQuoteBlock(
        accent = ManualOchre,
        text = "为什么需要 Root 或 Shizuku？安卓限制普通应用注册系统级音频路由，本应用仅用它按需启动临时音频桥，停止后立即销毁。",
    )
}

// =============================================================================
// 复用编辑风排版组件
// =============================================================================

@Composable
private fun ManualPaperGrain(modifier: Modifier = Modifier) {
    val specks = remember {
        var seed = 0x3A9C7F15
        List(220) {
            seed = seed * 1664525 + 1013904223
            val x = ((seed ushr 16) and 0xFFFF) / 65535f
            seed = seed * 1664525 + 1013904223
            val y = ((seed ushr 16) and 0xFFFF) / 65535f
            seed = seed * 1664525 + 1013904223
            val warm = ((seed ushr 24) and 1) == 0
            Triple(x, y, warm)
        }
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        for ((xf, yf, warm) in specks) {
            drawCircle(
                color = if (warm) Color(0x098C7355) else Color(0x12FFFFFF),
                radius = 1.4f,
                center = Offset(xf * w, yf * h),
            )
        }
    }
}

@Composable
private fun ChapterTitleBlock(
    number: String,
    title: String,
    lead: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(
            text = number,
            color = ManualTerracotta,
            fontSize = 10.sp,
            letterSpacing = 2.0.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = title,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 22.sp,
            lineHeight = 29.sp,
            color = ManualInkMain,
        )
        Text(
            text = lead,
            color = ManualInkSub,
            fontSize = 13.sp,
            lineHeight = 20.5.sp,
        )
    }
}

@Composable
private fun ManualSectionHeading(title: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text(
            text = title,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.5.sp,
            color = ManualInkMain,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        HorizontalDivider(thickness = 0.75.dp, color = ManualHairline)
    }
}

@Composable
private fun EditorialQuoteBlock(
    accent: Color,
    text: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(12.dp))
            .background(ManualPaperSheet)
            .border(0.75.dp, ManualHairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(accent),
        )
        Text(
            text = text,
            color = ManualInkSub,
            fontSize = 12.sp,
            lineHeight = 19.sp,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ManualInfoCard(
    badge: String,
    badgeColor: Color,
    badgeBg: Color,
    title: String,
    body: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(ManualPaperSheet)
            .border(0.8.dp, ManualHairline, RoundedCornerShape(16.dp))
            .padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(badgeBg)
                .padding(horizontal = 9.dp, vertical = 3.dp),
        ) {
            Text(
                text = badge,
                color = badgeColor,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = title,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            color = ManualInkMain,
        )
        Text(
            text = body,
            color = ManualInkSub,
            fontSize = 12.5.sp,
            lineHeight = 19.5.sp,
        )
    }
}

@Composable
private fun ManualStepItem(
    step: String,
    title: String,
    body: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(25.dp)
                .clip(CircleShape)
                .background(ManualTerracottaSoft)
                .border(0.8.dp, ManualTerracotta.copy(alpha = 0.5f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = step,
                color = ManualTerracotta,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                color = ManualInkMain,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = body,
                color = ManualInkSub,
                fontSize = 12.5.sp,
                lineHeight = 19.5.sp,
            )
        }
    }
}

@Composable
private fun ManualBulletList(items: List<Pair<String, String>>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(ManualPaperSheet)
            .border(0.8.dp, ManualHairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 15.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        items.forEachIndexed { idx, (head, desc) ->
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(ManualTerracotta),
                    )
                    Text(
                        text = head,
                        color = ManualInkMain,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = desc,
                    color = ManualInkSub,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
            if (idx < items.lastIndex) {
                HorizontalDivider(thickness = 0.6.dp, color = ManualHairline)
            }
        }
    }
}

@Composable
private fun FlowNodeCard(
    step: String,
    title: String,
    detail: String,
    accent: Color,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ManualPaperSheet)
            .border(0.8.dp, ManualHairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 15.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = step,
            color = accent,
            fontSize = 10.sp,
            letterSpacing = 1.2.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = title,
            color = ManualInkMain,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = detail,
            color = ManualInkSub,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun FlowArrow() {
    Box(
        modifier = Modifier.padding(vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.ArrowDownward,
            contentDescription = null,
            tint = ManualTerracotta.copy(alpha = 0.7f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun SafetyCheckItem(
    title: String,
    detail: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ManualPaperSheet)
            .border(0.8.dp, ManualHairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircleOutline,
            contentDescription = null,
            tint = ManualSage,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(17.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                color = ManualInkMain,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                color = ManualInkSub,
                fontSize = 12.5.sp,
                lineHeight = 18.5.sp,
            )
        }
    }
}
