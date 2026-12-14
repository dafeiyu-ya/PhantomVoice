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
                                    "阅读完毕，返回幻声AI",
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
        lead = "支持 Root（KernelSU）与免 Root（Shizuku）双后端的实时 AI 变声与双向同传工作台：全栈接入豆包流式 ASR、火山方舟翻译大模型、同声传译 2.0 与 Seed TTS 3.0，内置 69 款 3.0 音色、行内情感标签与本地 MCP 语音联动，基于标准 AOSP 零 Hook 路由，停机即归零。",
    )

    ManualSectionHeading("核心能力")

    ManualInfoCard(
        badge = "默认模式",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "实时对话（语音通话 / 游戏连麦）",
        body = "持续通话与游戏开麦场景首选。内置豆包 3.0 持久连接池与增量分句合成，边说边变声；支持一键切换「AI 变声 / 原声透传 / 闭麦静音」，底层常开外放防回声保护。",
    )

    ManualInfoCard(
        badge = "国际同传",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "双向实时翻译（双引擎 + 听对方字幕/语音）",
        body = "专为国际服开黑与 Discord / WhatsApp / Telegram 等网络语音打造。支持两套翻译引擎自由热切：①「火山方舟翻译 + 豆包 3.0 声线」（保留 69 款变声音色）；②「豆包同声传译 2.0」（端到端零样本复刻你的原声）。开启「听对方」后，默认零 Hook 只读保留对方原声并展示双语悬浮字幕；佩戴耳机还可一键开启「翻译对方声音」直接听译文语音。",
    )

    ManualInfoCard(
        badge = "语音条模式",
        badgeColor = ManualOchre,
        badgeBg = ManualPaperLinen,
        title = "录音发送（微信 / QQ 语音条）",
        body = "先预录说话或直接「文字合成」（支持 [轻笑]、[叹气]、[耳语] 等 3.0 情感标签）备好整段变声并平滑试听；切到目标应用按住录音键的 0 毫秒瞬间自动灌入，播完轻震提示松手发送。",
    )

    ManualInfoCard(
        badge = "AI 联动",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "本地 MCP 服务（本地 AI 助手语音控制）",
        body = "内置仅监听本机回环 127.0.0.1 的标准 Streamable HTTP MCP 服务与强 Bearer Token 鉴权。接入本地 AI 助手（MCP 客户端）后，直接说话即可启停变声、切换实时翻译与语种、更换 3.0 音色、纯试听或生成情感语音条。",
    )

    ManualSectionHeading("四条底层原则")

    ManualBulletList(
        listOf(
            "Root / Shizuku 双后端" to "支持「Root（KernelSU）」与免 Root 的「Shizuku（无线调试）」双后端自由切换，统一采用 AOSP 标准并发录音放行（已在 OnePlus、Google Pixel 实机验证）。",
            "按白名单接管" to "仅对「应用」页勾选的软件生效，聊天、语音房、游戏通用，不绑定单一平台。",
            "零 Hook 零注入" to "不修改目标应用进程与安装包，不依赖 Xposed / LSPosed / Frida。",
            "纯内存零残留" to "全部音频路由与权限放行仅在系统内存中临时生效，停止引擎即刻注销归零。",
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
        lead = "首次配置只需 1 分钟，之后即可在主屏或波浪悬浮球随手操控。",
    )

    ManualSectionHeading("初次准备")

    ManualStepItem(
        step = "1",
        title = "配置豆包 API 密钥",
        body = "进入「设置 → 03 · 豆包语音服务」，填入火山引擎 API Key（X-Api-Key），点「测试连通并试听当前音色」听到清晰播报即就绪。",
    )

    ManualStepItem(
        step = "2",
        title = "勾选目标应用",
        body = "切到「应用」页（已自动过滤系统杂项并将支持录音的软件排在最前），打开需要变声的应用开关即可。",
    )

    ManualStepItem(
        step = "3",
        title = "选择授权模式并启动引擎",
        body = "可在「设置 → 01 · 运行模式与浮窗」按设备选择「Root（KernelSU）」或免 Root 的「Shizuku（免 Root）」；Shizuku 模式需先通过无线调试启动 Shizuku 并点「授权」。回到「声控」页轻触启动，若权限或配置未就绪会弹出友好引导并拒绝启动，全部就绪后状态变为绿色「运行中」。",
    )

    ManualSectionHeading("日常操控速查")

    ManualInfoCard(
        badge = "实时对话",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "通话与游戏实时变声",
        body = "① 不戴耳机也能正常变声发给对方；佩戴耳机时可点击右上角「耳返」实时自听变声效果（停机或拔耳机自动关闭防啸叫）。\n② 直接在目标应用中通话或开麦即可；需要切原声或静音时，点击「原声透传 / 闭麦静音」。",
    )

    ManualInfoCard(
        badge = "实时翻译",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "国际游戏与网络通话双向同传",
        body = "① 进入「设置 → 04 · 翻译引擎」，可自由选择「方舟翻译 + 3.0 声线」或「同声传译 2.0」（支持中英混排自动识别与环境降噪开关），填入密钥并点击测试按钮确认连通。\n② 主屏滑动到「实时翻译」，顶部「我说给对方」管发给对方的语种与声道，底部统一配置卡点击「听对方」弹出暖纸抽屉：默认保留原声出悬浮双语字幕；打网络电话不想看字时，戴耳机打开「翻译对方声音」即可彻底静音所选拾音轨原声、直接听翻译后的语音（悬浮字幕可独立关闭）。\n③ 听对方默认过滤游戏音效轨（可在「设置 → 02 · 声学与收音 → 对方听译拾音轨」自由勾选 4 条下行音轨，运行中原地热切换零打断通话）。",
    )

    ManualInfoCard(
        badge = "录音发送",
        badgeColor = ManualOchre,
        badgeBg = ManualPaperLinen,
        title = "零空白发送语音条",
        body = "① 主屏向左滑动切到「录音发送」并启动引擎，点「开始预录」说话或点「文字合成」输入文字（支持一键快插 [轻笑]、[叹气]、[耳语] 等 3.0 情感标签）。\n② 合成后可平滑试听确认；也可在运行中开启右上角「耳返」，切到目标应用按住录音键 0ms 自动灌入时边灌边听，听到说完或轻震提示后精准松手发送。",
    )

    ManualInfoCard(
        badge = "本地 MCP",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "接入本地 AI 助手语音操控幻声AI",
        body = "① 进入「设置 → 05 · 本地 MCP 服务」打开开关，依次复制服务器地址与 Bearer Token，填入本地 AI 助手的「MCP 服务器」即可发现全部 7 个工具。\n② ColorOS / 一加等机型建议顺手开启「悬浮窗防冻结保活（可选）」或在系统耗电管理中允许完全后台行为，防止切后台断连。\n③ 之后可直接对 AI 助手说：“切到实时翻译中译英”“开启变声换成安逸川妹”“用猴哥本机试听一句……”“关掉变声”。",
    )

    ManualSectionHeading("手势与悬浮球")

    ManualBulletList(
        listOf(
            "波浪悬浮球" to "三层解耦窗口零闪跳：轻点无缝融成单一波浪云，横竖屏按真实剩余空间自适应展开；按住拖拽即柔收面板满屏跟手、2D 物理轻甩贴边；支持设置页可选「边缘液态引力」与长按藏入侧边微标。",
            "3.0 音色库与文字浮卡" to "内置 69 款豆包 3.0 音色与永久自定义/声音复刻（支持 similarity_boost），悬浮球内可下拉滚选；点「文字」弹出暖纸多行浮卡，自带 3.0 情感标签快插条、选区复制、自动草稿留存与横屏自适应。",
            "主界面手势" to "首页卡片支持左右滑动在「实时对话 / 实时翻译 / 录音发送」三场景间切换；底部导航栏支持轻点或按住左右拖动松手切页。",
        ),
    )

    ManualSectionHeading("快速排查")

    ManualBulletList(
        listOf(
            "Shizuku 提示未启动或未授权" to "免 Root 模式需先打开 Shizuku 完成无线调试启动，再回到幻声AI「设置 → 01」点「授权」（未启动时可直接点「打开」快捷拉起 Shizuku）。若极少数魔改 ROM 裁剪了 shell 的音频路由权限，请改用 Root（KernelSU）模式。",
            "对方听不到变声或听到原声" to "确认该软件已在「应用」页开启；通话中打开「设置 → 06 · 文档与链路诊断 → 音频桥实时诊断」，核对「授权后端」与「目标接管」是否已接管为虚拟麦克风。",
            "实时翻译感觉有重复声或回音" to "扬声器外放时对方原声易被物理麦回录，连麦或开启「翻译对方声音」请佩戴耳机。",
            "游戏队友说话不出字幕或误译游戏台词" to "打开「设置 → 02 · 声学与收音 → 对方听译拾音轨」：默认已排除「游戏音效」防止台词/播报污染字幕；若遇到小众游戏把队友语音放在游戏轨里导致不出字幕，勾选「游戏音效」即可立即生效。",
            "本地 AI 助手连接 MCP 超时" to "多为系统墓碑冻结切后台端口所致：在「设置 → 05 · 本地 MCP 服务」开启「悬浮窗防冻结保活（可选）」，或在系统应用耗电管理中开启「允许完全后台行为」。",
            "实时翻译提示未配置或无权调用" to "「方舟翻译」需在火山方舟控制台开通 doubao-seed-translation 并填入方舟 Key；「同声传译 2.0」使用新版单 X-Api-Key（固定 volc.service_type.10053），若与豆包语音 3.0 同项目开通，留空即可自动复用 03 密钥。",
            "耳返点不开" to "实时对话与实时翻译已启用代码级外放防回声硬保护，仅佩戴耳机时允许开启「耳返」（录音发送灌注不采物理麦，外放亦可安心开耳返）。",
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
        title = "底层是如何运行的",
        lead = "依靠 Android 原生 AudioPolicy 动态音频路由与 r_submix 虚拟声卡透明接管白名单应用，全程零 Hook。",
    )

    ManualSectionHeading("全链路信号流")

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowNodeCard(
            step = "STEP 1 · 原始采集",
            title = "物理麦克风（16kHz PCM · 双模式自动路由）",
            detail = "Root 模式由宿主直采 AudioSource.MIC，Shizuku 免 Root 模式由 shell uid=2000 子进程直采物理麦回传；均配合本地 VAD、400ms 开口预卷与外放防串麦门控。",
            accent = ManualInkMain,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 2 · 云端重构",
            title = "豆包流式 ASR → Seed TTS 3.0",
            detail = "WebSocket 实时识别文本，经预热好的豆包 3.0 持久连接池流式合成为目标音色，文字合成还支持 [轻笑]、[叹气] 等行内情感标签。",
            accent = ManualTerracotta,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 3 · 本地耳返 & 双后端鉴权通道",
            title = "Root LocalSocket (uid=1000) / Shizuku 匿名 stdio (uid=2000)",
            detail = "佩戴耳机开启耳返时同步低延迟监听；同时经 24 字节随机口令鉴权的专属通道（Root 走抽象域 LocalSocket，Shizuku 走进程私有匿名 stdio 管道，零 SELinux 冲突）送入受控音频桥。",
            accent = ManualOchre,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 4 · 虚拟声卡注入",
            title = "AudioPolicy + r_submix（48kHz 立体声）",
            detail = "音频桥向 AudioService 注册仅匹配白名单 UID 的动态 AudioPolicy，实时写入 r_submix 虚拟输入轨。",
            accent = ManualSage,
        )
        FlowArrow()
        FlowNodeCard(
            step = "STEP 5 · 透明接收",
            title = "目标应用原生录音",
            detail = "目标应用照常调用系统录音 API，由系统音频策略透明导向 r_submix，应用自身零感知、零修改。",
            accent = ManualSage,
        )
    }

    ManualSectionHeading("实时翻译数据流 · 一、我说给对方听（上行）")

    EditorialQuoteBlock(
        accent = ManualTerracotta,
        text = "你在本机麦克风开口说中文（或任意源语种），幻声AI 在云端实时译为目标外语，经整句防抖缓冲与 40ms 节拍泵送注入虚拟声卡，对方在游戏或语音通话里听到的就是流畅外语。",
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowNodeCard(
            step = "OUT 1 · 采音与切句",
            title = "本机物理麦克风（16kHz PCM16）",
            detail = "本地 VAD 能量检测 + 400ms 开口预卷缓存，防止句首吞字，按自然语义停顿送往所选翻译引擎。",
            accent = ManualInkMain,
        )
        FlowArrow()
        FlowNodeCard(
            step = "OUT 2 · 双引擎云端翻译与发声（二选一）",
            title = "方舟翻译 + 3.0 声线  /  豆包同声传译 2.0",
            detail = "• 引擎 A（方舟 + 3.0 声线）：豆包流式 ASR 识别源语 → 火山方舟 doubao-seed-translation 并行译为外语 → 豆包 Seed TTS 3.0 按你选的 69 款/自定义音色合成 24kHz PCM16。\n• 引擎 B（同声传译 2.0）：单路 WebSocket（volc.service_type.10053，单 X-Api-Key）端到端直出双语字幕 + 24kHz Float32 零样本复刻你的原声，本地实时转码为标准 24kHz PCM16。",
            accent = ManualTerracotta,
        )
        FlowArrow()
        FlowNodeCard(
            step = "OUT 3 · 整句防抖缓冲与 40ms 节拍泵送",
            title = "消除云端分片抖动（200ms 领先缓冲）",
            detail = "完整攒齐每句译文音频后再按 40ms/1,920B 恒定节拍送入本地通道，彻底杜绝网络波动导致对方端一卡一卡；若开启耳返则同步轻放至耳机。",
            accent = ManualOchre,
        )
        FlowArrow()
        FlowNodeCard(
            step = "OUT 4 · 虚拟麦上行注入",
            title = "双后端音频桥（uid=1000 / 2000）→ AudioPolicy Mix 1（r_submix）",
            detail = "音频桥将 24kHz 单声道线性升采样为 48kHz 立体声写入 r_submix 虚拟输入轨（Android 16/17 自动启用显式 Context 建轨回退）；白名单内的国际游戏或语音软件透明录到译文外语并发送给对方。",
            accent = ManualSage,
        )
    }

    ManualSectionHeading("实时翻译数据流 · 二、对方说给我听（下行）")

    EditorialQuoteBlock(
        accent = ManualSage,
        text = "开启「听对方」后，独立 Mix 2 仅按白名单 UID 捕获所选下行轨（默认排除游戏音效轨）：纯字幕模式无损直出原声并浮现双语字幕；佩戴耳机开启「翻译对方声音」后则原地热切为静音所选轨原声并流式播报译文，全程不触碰 Mix 1 虚拟麦。",
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowNodeCard(
            step = "IN 1 · 白名单零 Hook 播放分流",
            title = "独立 AudioPolicy Mix 2（LOOP_BACK_AND_RENDER / LOOP_BACK 双态）",
            detail = "音频桥仅按白名单 UID 与已选下行轨挂载独立 Mix 2：默认纯字幕模式以 LOOP_BACK_AND_RENDER 只读内录（原声与游戏脚步声零损耗）；戴耳机开启「翻译对方声音」后原地热切为 LOOP_BACK 硬件级静音已选轨原声（未选的 USAGE_GAME 游戏音效仍无损直出），全程不打断上行虚拟麦。",
            accent = ManualSage,
        )
        FlowArrow()
        FlowNodeCard(
            step = "IN 2 · 下行降采样与停流准点收句",
            title = "3:1 抗混叠降采样（16kHz 单声道）→ 墙钟下行 VAD",
            detail = "子进程内将 48kHz 立体声降采样为 16kHz 单声道 PCM16 经双后端通道回传宿主；独立下行 VAD 兼顾正常批次抖动与停播检测，对方停顿即准点收句，并在外放时同步联动防串麦门控。",
            accent = ManualOchre,
        )
        FlowArrow()
        FlowNodeCard(
            step = "IN 3 · 双向独立语种转译（纯字幕 / 耳机译文语音）",
            title = "方舟多语翻译（可选独立 3.0 TTS） /  同声传译 2.0（s2t / s2s）",
            detail = "• 双向语种完全独立：「我说给对方」与「听对方」分开选语种，双方互不干扰。\n• 方舟引擎：豆包流式 ASR → 火山方舟翻译，「自动识别」原生覆盖中英混说，日/韩/俄等其他外语推荐手动选择对应语种以获最佳识别率；开启「翻译对方声音」时经独立异步 3.0 TTS 队列流式播报，不阻塞字幕出字。\n• 同传 2.0 引擎：纯字幕模式走 s2t 零语音合成开销；开启「翻译对方声音」自动切 s2s 流式原声复刻直出耳机，在悬浮球「语种抽屉」可单手秒切。",
            accent = ManualTerracotta,
        )
        FlowArrow()
        FlowNodeCard(
            step = "IN 4 · 双语悬浮字幕与耳机译文播报",
            title = "暖纸半透明悬浮字幕条（可独立关闭） + 低延迟耳机播报",
            detail = "字幕条默认点击穿透不挡游戏摇杆，静默 10 秒自动淡出；开启「翻译对方声音」后可独立关闭悬浮字幕纯听译文语音，拔掉耳机立即清缓冲并自动恢复原声与字幕，长按悬浮球「字幕」或点「移动」即可自由拖动位置。",
            accent = ManualInkMain,
        )
    }

    ManualSectionHeading("四项关键机制")

    ManualInfoCard(
        badge = "VoIP 路由",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "通话场景精准命中虚拟声卡",
        body = "语音通话连接蓝牙耳机时，系统默认会优先直连蓝牙麦。幻声AI 运行期间通过官方 @SystemApi 临时清除内存优先采集表，让白名单通话顺畅走入 r_submix，停止即恢复。",
    )

    ManualInfoCard(
        badge = "零空白灌入",
        badgeColor = ManualOchre,
        badgeBg = ManualPaperLinen,
        title = "0 毫秒感知开录自动开灌",
        body = "通过系统级 AudioRecordingCallback 实时感知白名单应用开录事件；检测到录音瞬间立刻从头推送已备好的变声音频，播完轻震提醒松手。",
    )

    ManualInfoCard(
        badge = "并发不抢麦",
        badgeColor = ManualSage,
        badgeBg = ManualSageSoft,
        title = "AOSP 标准双端并发录音",
        body = "Root 与 Shizuku 均采用 AOSP 标准 AudioSystem 无障碍并发放行机制（OPLUS Root 机型额外叠加 ColorOS 双保险），确保幻声AI 采真麦的同时目标应用稳定读虚拟声卡；停止引擎自动原样归零。",
    )

    ManualInfoCard(
        badge = "本地 MCP",
        badgeColor = ManualTerracotta,
        badgeBg = ManualTerracottaSoft,
        title = "本机回环待命与按需唤醒",
        body = "独立轻量 MCP 服务仅监听 127.0.0.1 回环端口，待命时不占用麦克风、不拉起音频桥；收到 AI 启动指令时会先校验 Shizuku / Root 权限，就绪后再按需安全唤醒引擎。",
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
        lead = "不会。幻声AI 严守「零改系统分区、零 Hook、纯内存态运行」三条红线，停止引擎即完全恢复原状。",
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
                text = "零持久化系统修改承诺",
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = ManualInkMain,
            )
            Text(
                text = "不刷模块、不挂载读写系统分区、不改任何系统配置或开机脚本。卸载或重启手机后，系统内不会残留任何痕迹。",
                color = ManualInkSub,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
            )
        }
    }

    ManualSectionHeading("五项硬性安全边界")

    SafetyCheckItem(
        title = "1. 系统分区全程只读",
        detail = "/system、/vendor、/product、/odm 全程保持原生 erofs 只读，绝不触碰音频策略文件或 /data/adb/modules。",
    )

    SafetyCheckItem(
        title = "2. 纯内存态运行，停机即回收",
        detail = "AudioPolicy、并发录音参数与路由状态均只存于系统内存中；停止引擎、闪退或重启都会自动注销归零。",
    )

    SafetyCheckItem(
        title = "3. 零 Hook 架构",
        detail = "不使用 Xposed / LSPosed / Frida 等进程注入手段，完全依靠安卓原生音频路由工作，最大程度避免风控误判。",
    )

    SafetyCheckItem(
        title = "4. 硬隔离系统进程与蜂窝电话",
        detail = "系统核心 UID (<10000)、受保护通信应用与运营商蜂窝通话被硬编码隔离，来电或外呼时音频桥自动退让释放。",
    )

    SafetyCheckItem(
        title = "5. 密钥本地沙盒与本地 MCP 安全边界",
        detail = "火山引擎 API Key 仅存私有目录并禁止云端备份，语音流直连官方接口无中转；本地 MCP 仅绑定 127.0.0.1 并强校验随机 Bearer Token，绝不暴露 API Key，也无法绕过受保护应用及系统 UID 硬隔离。",
    )

    EditorialQuoteBlock(
        accent = ManualOchre,
        text = "为什么需要 Root 或 Shizuku？Android 限制普通 App 注册系统级 AudioPolicy，幻声AI 仅用它按需拉起受控一次性音频桥子进程（Root 模式为 uid=1000 + --ksu-no-new-privs；免 Root Shizuku 模式为 shell uid=2000），停机即自动销毁并还原所有状态。",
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
