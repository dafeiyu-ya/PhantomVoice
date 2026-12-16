package com.phantomvoice.app.overlay

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.scale
import androidx.core.graphics.toColorInt
import com.phantomvoice.app.R
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceCategory
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 旗舰级温暖极简 5 瓣呼吸自转波浪悬浮球（三层彻底解耦窗口架构，零抖动零停顿）：
 *
 * 1. **顶层 `orbWindow`（Z=3，终身固定 `64dp × 64dp`）**：
 *    - 从显示到销毁永不因展开/收缩/抽屉/微标触发 `relayoutWindow` 或重建 `InputChannel`；
 *    - 无论左侧还是右侧展开/收缩，圆球位置与纹理尺寸 0.00px 绝对锁死，彻底消灭 SurfaceFlinger 跨进程异步闪跳；
 *    - 任意毫秒（静止 / 刚展开 / 刚收缩）抓起圆球都是纯 `setPosition`（<0.2ms）满屏 1:1 跟手，拖动时自动柔和收起面板（方案 A1）。
 * 2. **中层 `panelWindow`（Z=2，位于圆球窗下一层）**：
 *    - 独立暖棉纸波浪云控制条与音色/语种抽屉，展开时从圆球背后纯 GPU 120Hz 丝滑滑出，收起后透明穿透零遮挡；
 *    - `FLAG_WATCH_OUTSIDE_TOUCH` 监听外部轻点自动收起（与圆球自身点击去重防误触）。
 * 3. **底层 `badgeWindow`（Z=1，纯点击穿透 `FLAG_NOT_TOUCHABLE`）**：
 *    - 独立承载圆球下方的「就绪 / 播报中 / 原声」轻提示，展开淡出、收回淡入，绝不撑大圆球窗口。
 */
class FloatingOverlayController(
    private val context: Context,
    private val onSelectMode: (VoiceMode) -> Unit,
    private val onToggleSceneMode: () -> Unit,
    private val onSwapTranslationLanguages: () -> Unit = {},
    private val onSelectTranslationTargetLang: (String) -> Unit = {},
    private val onToggleRecordTranslate: () -> Unit = {},
    private val onSelectRecordTargetLang: (String) -> Unit = {},
    private val onSelectRemoteSourceLang: (String) -> Unit = {},
    private val onSelectRemoteTargetLang: (String) -> Unit = {},
    private val onTogglePreserveTimbre: () -> Unit = {},
    private val onToggleRemoteListen: () -> Unit = {},
    private val onToggleSubtitleLock: () -> Unit = {},
    private val onSelectVoice: (String) -> Unit,
    private val onRecordPrimary: () -> Unit,
    private val onRecordSecondary: () -> Unit,
    private val onOpenTextInput: () -> Unit,
    private val onOpenApp: () -> Unit,
    private val onStopService: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- 三层解耦窗口句柄 ----
    // Z=1：点击穿透微标窗（68dp 宽，左右停靠 0.00px 绝对居中对齐圆球）
    private var badgeRoot: FrameLayout? = null
    private var badgeParams: WindowManager.LayoutParams? = null
    private var statusBadgeContainer: LinearLayout? = null
    private var statusBadge: TextView? = null
    private var lastBadgeAccentColor: Int = 0
    private var badgeVisible = false

    // Z=2：独立控制面板与抽屉窗
    private var panelRoot: FrameLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelBody: WavyPanelLayout? = null
    private var controlsContainer: LinearLayout? = null
    private var voiceDrawerContainer: LinearLayout? = null
    private var drawerDividerTop: View? = null
    private var drawerDividerBottom: View? = null
    private var voiceDrawerSection: LinearLayout? = null
    private var languageDrawerSection: LinearLayout? = null
    private var langDrawerPairLabel: TextView? = null
    private var langDrawerActionPill: TextView? = null
    private var langTabRowView: LinearLayout? = null
    private var langTabOutBtn: TextView? = null
    private var langTabRemoteBtn: TextView? = null
    private var langScrollView: ScrollView? = null
    private var langGridLayout: LinearLayout? = null
    private var langDrawerTabRemote: Boolean = false
    private var lastLangGridSig: String = ""
    private val langOptionViews: MutableMap<String, LangCellHolder> = LinkedHashMap()
    private var voiceScrollView: ScrollView? = null
    private var voiceListLayout: LinearLayout? = null
    private var voiceRowViews: MutableMap<String, VoiceRowHolder> = LinkedHashMap()
    private val voiceFilterBtns: MutableMap<VoiceCategory, TextView> = LinkedHashMap()
    private var activeVoiceFilter: VoiceCategory = VoiceCategory.ALL
    private var voiceDrawerPopulated: Boolean = false
    private var lastCustomVoicesSig: String = ""

    // Z=3：永恒固定尺寸的 5 瓣呼吸波浪圆球主窗
    private var orbRoot: FrameLayout? = null
    private var fadingOutOrbRoot: FrameLayout? = null
    private var fadingOutOrbFallback: Runnable? = null
    private var fadingOutOrbOnHidden: (() -> Unit)? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var orbView: WavyOrbView? = null
    private var dockPeekView: EdgeDockPeekView? = null

    // 面板主操作控件
    private var recordRow: LinearLayout? = null
    private var recPrimaryBtn: TextView? = null
    private var recSecondaryBtn: TextView? = null
    private var recTextBtn: TextView? = null

    private var realtimeRow: LinearLayout? = null
    private var rtAiBtn: TextView? = null
    private var rtPassBtn: TextView? = null
    private var rtMuteBtn: TextView? = null

    private var sceneLink: TextView? = null
    private var langDivider: TextView? = null
    private var langLink: TextView? = null
    private var subtitleDivider: TextView? = null
    private var subtitleLink: TextView? = null
    private var voiceLink: TextView? = null
    private var voiceArrowLink: TextView? = null
    private var homeDivider: TextView? = null
    private var homeLink: TextView? = null

    private var lastPlacedOrbX: Int = -1
    private var lastPlacedOrbY: Int = -1
    private var orbOnRightEdge: Boolean = false
    private var screenInteractive: Boolean = true
    private var screenStateReceiver: BroadcastReceiver? = null
    private var latestSnapshot = RuntimeSnapshot()

    private enum class OrbDrawerMode { NONE, VOICE, LANGUAGE }

    // 交互与形变状态
    private var expanded = false
    private var panelSurfaceActive = false
    private var currentDrawerHeightPx = 0
    private var edgeGravityEnabled = true
    private var tapSoundEnabled = false
    private var tapSoundPool: SoundPool? = null
    private var tapSoundId: Int = 0
    private var tapSoundLoaded: Boolean = false
    private var pendingPlayTapSound: Boolean = false
    private var lastTapStreamId: Int = 0
    private var activeDrawer: OrbDrawerMode = OrbDrawerMode.NONE
    private val voiceDrawerOpen: Boolean get() = activeDrawer == OrbDrawerMode.VOICE
    private val languageDrawerOpen: Boolean get() = activeDrawer == OrbDrawerMode.LANGUAGE
    private var dockedHidden = false
    private var dockedOnRight = false
    private var expandToLeft = false
    private var expandUpward = false

    // 触摸防重入（区分点击外部空白 vs 点击/拖动顶层圆球本身）
    private var orbTouchDown = false
    private var orbDragging = false
    private var lastOrbDownAtMs = 0L

    // 面板纯 GPU VSync 弹簧形变状态（0..1，全程不触碰 orbWindow！）
    private var morphXTarget = 0f
    private var morphX = 0f
    private var morphXVel = 0f
    private var morphYTarget = 0f
    private var morphY = 0f
    private var morphYVel = 0f
    private var animLoopRunning = false
    private var lastMorphNs = 0L

    // 圆球 2D 临界阻尼弹簧甩动状态
    private var velocityTracker: VelocityTracker? = null
    private var snapRunning = false
    private var snapCurX = 0f
    private var snapCurY = 0f
    private var snapVelX = 0f
    private var snapVelY = 0f
    private var snapTargetX = 0f
    private var snapTargetY = 0f
    private var snapLastNs = 0L

    // 拖动期 VSync 合并（消除 240Hz 触控冗余 Binder IPC）
    private var dragUpdateScheduled = false
    private var lastAppliedOrbX = Int.MIN_VALUE
    private var lastAppliedOrbY = Int.MIN_VALUE
    private val orbExclusionRect = Rect()
    private val peekExclusionRect = Rect()

    private val dragFlushTick = Runnable {
        dragUpdateScheduled = false
        val root = orbRoot ?: return@Runnable
        val params = orbParams ?: return@Runnable
        if (params.x != lastAppliedOrbX || params.y != lastAppliedOrbY) {
            lastAppliedOrbX = params.x
            lastAppliedOrbY = params.y
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private val orbSizePx get() = dp(64f).toInt()
    private val expandedBarHeightPx get() = dp(76f).toInt()
    private val controlsWidthPx get() = dp(252f).toInt()
    private val voiceDrawerHeightPx get() = dp(188f).toInt()
    private val expandedTotalWidthPx get() = orbSizePx + controlsWidthPx
    private val dockMarginPx get() = if (edgeGravityEnabled) dp(4f).toInt() else dp(10f).toInt()
    private val badgeWindowWidthPx get() = dp(68f).toInt()
    private val badgeWindowHeightPx get() = dp(28f).toInt()

    private class VoiceRowHolder(
        val row: LinearLayout,
        val nameView: TextView,
        val tagView: TextView,
        val dotView: View,
    )

    private class LangCellHolder(
        val cell: LinearLayout,
        val nameView: TextView,
        val dotView: View,
    )

    private val morphFrameTick = object : Runnable {
        override fun run() {
            val body = panelBody ?: run {
                animLoopRunning = false
                return
            }

            val now = System.nanoTime()
            val dtSec = ((now - lastMorphNs) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
            lastMorphNs = now

            // 1. 水平展开/收起：二阶弹簧积分（展开微弹性柔稳，收起干脆无回弹，中途反向天然速度连续零跳变）
            val effectiveXTarget = if (morphXTarget == 0f && morphY > 0.25f) 1f else morphXTarget
            val (nextX, nextXVel) = stepMorphSpring(
                pos = morphX,
                vel = morphXVel,
                target = effectiveXTarget,
                dtSec = dtSec,
                opening = effectiveXTarget >= morphX,
            )
            morphX = nextX
            morphXVel = nextXVel

            // 2. 纵向抽屉展开/收起：二阶弹簧积分
            val effectiveYTarget = if (morphYTarget > 0f && morphX < 0.55f) 0f else morphYTarget
            val (nextY, nextYVel) = stepMorphSpring(
                pos = morphY,
                vel = morphYVel,
                target = effectiveYTarget,
                dtSec = dtSec,
                opening = effectiveYTarget >= morphY,
            )
            morphY = nextY
            morphYVel = nextYVel

            applyPanelMorphFrame(body, morphX, morphY)

            val doneX = abs(morphX - morphXTarget) < 0.002f && abs(morphXVel) < 0.02f
            val doneY = abs(morphY - morphYTarget) < 0.002f && abs(morphYVel) < 0.02f
            if (!doneX || !doneY) {
                body.postOnAnimation(this)
            } else {
                morphX = morphXTarget
                morphXVel = 0f
                morphY = morphYTarget
                morphYVel = 0f
                applyPanelMorphFrame(body, morphX, morphY)
                animLoopRunning = false
                if (morphYTarget == 0f) {
                    voiceDrawerContainer?.visibility = View.GONE
                }
                if (morphXTarget == 0f && morphYTarget == 0f) {
                    deactivatePanelSurface()
                    if (!orbDragging && !snapRunning && !dockedHidden) {
                        render(latestSnapshot)
                    }
                }
            }
        }
    }

    private fun stopSnap(root: FrameLayout? = orbRoot) {
        snapRunning = false
        root?.removeCallbacks(snapFrameTick)
    }

    private val snapFrameTick = object : Runnable {
        override fun run() {
            if (!snapRunning) return
            val root = orbRoot ?: run {
                snapRunning = false
                return
            }
            val params = orbParams ?: run {
                snapRunning = false
                return
            }
            val now = System.nanoTime()
            val dtSec = ((now - snapLastNs) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
            snapLastNs = now

            // 二维临界阻尼弹簧积分（承接手指松手初速度，斜甩走出自然弧线，落边柔和缓冲）
            val stiffness = 260f
            val dampingRatio = 0.88f
            val damping = 2f * dampingRatio * sqrt(stiffness)

            val ax = stiffness * (snapTargetX - snapCurX) - damping * snapVelX
            val ay = stiffness * (snapTargetY - snapCurY) - damping * snapVelY
            snapVelX += ax * dtSec
            snapVelY += ay * dtSec
            snapCurX += snapVelX * dtSec
            snapCurY += snapVelY * dtSec

            val bounds = screenBounds()
            val maxBoundX = (bounds.width() - orbSizePx).coerceAtLeast(0).toFloat()
            val (minBoundYInt, maxBoundYInt) = orbVerticalBounds(bounds.height())
            val minBoundY = minBoundYInt.toFloat()
            val maxBoundY = maxBoundYInt.toFloat()

            if (snapCurX < 0f) {
                snapCurX = 0f
                if (snapVelX < 0f) snapVelX *= -0.18f
            } else if (snapCurX > maxBoundX) {
                snapCurX = maxBoundX
                if (snapVelX > 0f) snapVelX *= -0.18f
            }
            if (snapCurY < minBoundY) {
                snapCurY = minBoundY
                if (snapVelY < 0f) snapVelY *= -0.18f
            } else if (snapCurY > maxBoundY) {
                snapCurY = maxBoundY
                if (snapVelY > 0f) snapVelY *= -0.18f
            }

            params.x = snapCurX.roundToInt()
            params.y = snapCurY.roundToInt()
            lastAppliedOrbX = params.x
            lastAppliedOrbY = params.y
            runCatching { wm.updateViewLayout(root, params) }
            orbView?.setEdgeGravityTarget(computeEdgeGravityTarget(params.x, bounds.width()))

            val settled = abs(snapTargetX - snapCurX) < 0.8f &&
                abs(snapTargetY - snapCurY) < 0.8f &&
                abs(snapVelX) < 16f &&
                abs(snapVelY) < 16f
            if (!settled) {
                root.postOnAnimation(this)
            } else {
                params.x = snapTargetX.roundToInt()
                params.y = snapTargetY.roundToInt()
                lastAppliedOrbX = params.x
                lastAppliedOrbY = params.y
                lastPlacedOrbX = params.x
                lastPlacedOrbY = params.y
                orbOnRightEdge = (params.x + orbSizePx / 2) >= bounds.width() / 2
                runCatching { wm.updateViewLayout(root, params) }
                orbView?.setEdgeGravityTarget(computeEdgeGravityTarget(params.x, bounds.width()))
                snapRunning = false
                render(latestSnapshot)
            }
        }
    }

    @Suppress("ClickableViewAccessibility")
    fun show() {
        cleanupFadingOutOrb(invokePendingCallback = false)
        if (orbRoot != null) return
        if (!Settings.canDrawOverlays(context)) return

        edgeGravityEnabled = latestSnapshot.overlayEdgeGravityEnabled
        tapSoundEnabled = latestSnapshot.overlayTapSoundEnabled
        syncTapSoundPool(tapSoundEnabled)
        val initBounds = screenBounds()
        val initMargin = dockMarginPx
        val initMaxX = (initBounds.width() - orbSizePx - initMargin).coerceAtLeast(initMargin)
        val (initMinY, initMaxY) = orbVerticalBounds(initBounds.height())
        val initOrbX = if (lastPlacedOrbX < 0) {
            orbOnRightEdge = false
            initMargin
        } else if (orbOnRightEdge) {
            initMaxX
        } else {
            initMargin
        }
        val initOrbY = (if (lastPlacedOrbY >= 0) lastPlacedOrbY else dp(260f).toInt()).coerceIn(initMinY, initMaxY)

        // =====================================================================
        // 1. 底层（Z=1）：独立点击穿透微标窗（68dp 宽 0.00px 居中对齐，纯文字微标）
        // =====================================================================
        val bRoot = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val badgePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            alpha = 0f
            elevation = dp(2.5f)
            background = roundedBg("#F7FFFDF9".toColorInt(), dp(9f), HAIRLINE.toColorInt())
            setPadding(dp(7f).toInt(), dp(2.5f).toInt(), dp(7f).toInt(), dp(2.5f).toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(1f).toInt()
            }
        }
        val badge = TextView(context).apply {
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.2f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        badgePill.addView(badge)
        bRoot.addView(badgePill)
        val bParams = WindowManager.LayoutParams(
            badgeWindowWidthPx,
            badgeWindowHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = computeBadgeX(initOrbX, initBounds.width())
            y = computeBadgeY(initOrbY, initBounds.height())
        }
        badgeRoot = bRoot
        badgeParams = bParams
        statusBadgeContainer = badgePill
        statusBadge = badge
        lastBadgeAccentColor = 0

        // =====================================================================
        // 2. 中层（Z=2）：独立控制面板与音色/语种抽屉窗（永远在圆球之下）
        // =====================================================================
        val pRoot = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }
        val pBody = WavyPanelLayout(
            context = context,
            orbSizePx = orbSizePx,
            expandedBarHeightPx = expandedBarHeightPx,
            initialDrawerHeightPx = voiceDrawerHeightPx,
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                expandedTotalWidthPx,
                expandedBarHeightPx,
                Gravity.TOP or Gravity.START,
            )
        }
        panelRoot = pRoot
        panelBody = pBody

        val controls = buildControlsContainer()
        val drawerWrap = buildDrawerContainer()
        pBody.addView(controls)
        pBody.addView(drawerWrap)
        pRoot.addView(pBody)

        // 点击面板外部任意处（或未展开抽屉时点预留透明抽屉区）自动收起，与点击顶层圆球本身去重
        pRoot.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (expanded || morphXTarget > 0f || morphYTarget > 0f) {
                        mainHandler.post {
                            val now = SystemClock.uptimeMillis()
                            if (!orbTouchDown && (now - lastOrbDownAtMs) > 70L && (expanded || morphXTarget > 0f)) {
                                startCollapseAll()
                            }
                        }
                    }
                    false
                }
                MotionEvent.ACTION_DOWN -> {
                    if (expanded && activeDrawer == OrbDrawerMode.NONE && (morphY < 0.05f || morphYTarget == 0f)) {
                        val inReservedDrawerZone = if (expandUpward) {
                            ev.y < currentDrawerHeightPx
                        } else {
                            ev.y > expandedBarHeightPx
                        }
                        if (inReservedDrawerZone) {
                            startCollapseAll()
                            return@setOnTouchListener true
                        }
                    }
                    false
                }
                else -> false
            }
        }

        val pParams = WindowManager.LayoutParams(
            expandedTotalWidthPx,
            expandedBarHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            PANEL_INACTIVE_FLAGS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = initOrbX
            y = (initOrbY - (expandedBarHeightPx - orbSizePx) / 2).coerceAtLeast(dp(24f).toInt())
        }
        panelParams = pParams

        // =====================================================================
        // 3. 顶层（Z=3）：永恒锁死 64dp × 64dp 的 5 瓣呼吸自转波浪圆球主窗
        // =====================================================================
        val oRoot = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val oView = WavyOrbView(context, orbSizePx).apply {
            layoutParams = FrameLayout.LayoutParams(orbSizePx, orbSizePx, Gravity.TOP or Gravity.START)
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 0 && v.height > 0) {
                    orbExclusionRect.set(0, 0, v.width, v.height)
                    v.systemGestureExclusionRects = listOf(orbExclusionRect)
                }
            }
        }
        val peek = EdgeDockPeekView(context).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(18f).toInt(), dp(50f).toInt(), Gravity.TOP or Gravity.START)
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 0 && v.height > 0) {
                    peekExclusionRect.set(0, 0, v.width, v.height)
                    v.systemGestureExclusionRects = listOf(peekExclusionRect)
                }
            }
        }
        oRoot.addView(oView)
        oRoot.addView(peek)
        orbRoot = oRoot
        orbView = oView
        dockPeekView = peek

        val oParams = WindowManager.LayoutParams(
            orbSizePx,
            orbSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = initOrbX
            y = initOrbY
        }
        orbParams = oParams

        // 圆球主手势：永远操作固定 64dp × 64dp 窗口，0 次 relayoutWindow、0 隐形墙、任意毫秒 1:1 跟手！
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var longPressed = false
        var pendingLongPress: Runnable? = null
        val dragSlopPx = dp(4.5f)

        oView.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    orbTouchDown = true
                    lastOrbDownAtMs = SystemClock.uptimeMillis()
                    cancelPendingDragFlush(oRoot)
                    stopSnap(oRoot)
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain()
                    addScreenMovement(velocityTracker, ev)

                    startX = oParams.x
                    startY = oParams.y
                    lastAppliedOrbX = oParams.x
                    lastAppliedOrbY = oParams.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    orbDragging = false
                    longPressed = false

                    if (!expanded && !panelSurfaceActive) {
                        oView.setOrbPressScale(0.94f)
                        val lp = Runnable {
                            if (!orbDragging && !expanded && !panelSurfaceActive) {
                                longPressed = true
                                oView.setOrbPressScale(1f)
                                hapticTick(26L)
                                enterEdgeDockedMode()
                            }
                        }
                        pendingLongPress = lp
                        mainHandler.postDelayed(lp, LONG_PRESS_HIDE_MS)
                    } else {
                        oView.setOrbPressScale(0.95f)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressed || dockedHidden) return@setOnTouchListener true
                    addScreenMovement(velocityTracker, ev)
                    val rawDx = ev.rawX - touchX
                    val rawDy = ev.rawY - touchY
                    if (!orbDragging) {
                        val dist = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
                        if (dist > dragSlopPx) {
                            orbDragging = true
                            pendingLongPress?.let(mainHandler::removeCallbacks)
                            pendingLongPress = null
                            oView.setOrbPressScale(1f)
                            val inv = dragSlopPx / dist
                            touchX += rawDx * inv
                            touchY += rawDy * inv
                            startX = oParams.x
                            startY = oParams.y

                            // 方案 A1：一旦拖动圆球，立刻平滑淡出微标与面板，64dp 圆球满屏无阻自由飞走！
                            fadeOutStatusBadge(immediate = false)
                            if (expanded || panelSurfaceActive || animLoopRunning) {
                                dismissPanelForDrag()
                            }
                        }
                    }
                    if (orbDragging) {
                        val dx = (ev.rawX - touchX).roundToInt()
                        val dy = (ev.rawY - touchY).roundToInt()
                        val bounds = screenBounds()
                        val maxX = (bounds.width() - orbSizePx).coerceAtLeast(0)
                        val maxY = (bounds.height() - orbSizePx - dp(24f).toInt()).coerceAtLeast(dp(48f).toInt())

                        val newX = (startX + dx).coerceIn(0, maxX)
                        val newY = (startY + dy).coerceIn(dp(24f).toInt(), maxY)
                        if (newX != oParams.x || newY != oParams.y) {
                            val moveDeltaX = newX - oParams.x
                            oParams.x = newX
                            oParams.y = newY
                            dispatchDragLayoutCoalesced(oRoot, oParams)
                            oView.setEdgeGravityTarget(computeEdgeGravityTarget(newX, bounds.width(), moveDeltaX))
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    orbTouchDown = false
                    pendingLongPress?.let(mainHandler::removeCallbacks)
                    pendingLongPress = null
                    oView.setOrbPressScale(1f)
                    val wasDragging = orbDragging
                    orbDragging = false
                    if (longPressed || dockedHidden) {
                        cancelPendingDragFlush(oRoot)
                        velocityTracker?.recycle()
                        velocityTracker = null
                        return@setOnTouchListener true
                    }
                    addScreenMovement(velocityTracker, ev)
                    val vt = velocityTracker
                    var vx = 0f
                    var vy = 0f
                    if (vt != null) {
                        vt.computeCurrentVelocity(1000, dp(4200f))
                        vx = vt.xVelocity
                        vy = vt.yVelocity
                        vt.recycle()
                        velocityTracker = null
                    }

                    if (wasDragging) {
                        flushPendingDragLayoutNow(oRoot, oParams)
                        startSnapToEdge(oRoot, oParams, vx, vy)
                    } else {
                        cancelPendingDragFlush(oRoot)
                        v.performClick()
                        hapticTick(14L)
                        if (expanded || morphXTarget > 0f) startCollapseAll() else startExpand()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    orbTouchDown = false
                    val wasDraggingOrUnaligned = orbDragging || snapRunning
                    orbDragging = false
                    cancelPendingDragFlush(oRoot)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    pendingLongPress?.let(mainHandler::removeCallbacks)
                    pendingLongPress = null
                    oView.setOrbPressScale(1f)
                    if (!dockedHidden && (wasDraggingOrUnaligned || !isOrbAtEdge(oParams.x, screenBounds().width()))) {
                        flushPendingDragLayoutNow(oRoot, oParams)
                        startSnapToEdge(oRoot, oParams, 0f, 0f)
                    }
                    true
                }
                else -> false
            }
        }

        // 贴边隐藏微标手势：轻点或向内横向滑拉唤出波浪球，上下拖动微调高度（dp 死区 + VSync 合并 + ACTION_CANCEL）
        var peekStartY = 0
        var peekTouchX = 0f
        var peekTouchY = 0f
        var peekDragging = false
        var peekPulledOut = false
        val peekDragSlopPx = dp(6f)
        val peekPullOutPx = dp(18f)
        peek.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPendingDragFlush(oRoot)
                    peekStartY = oParams.y
                    lastAppliedOrbX = oParams.x
                    lastAppliedOrbY = oParams.y
                    peekTouchX = ev.rawX
                    peekTouchY = ev.rawY
                    peekDragging = false
                    peekPulledOut = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (peekPulledOut) return@setOnTouchListener true
                    val dx = ev.rawX - peekTouchX
                    val dy = ev.rawY - peekTouchY
                    val inwardDx = if (dockedOnRight) -dx else dx
                    if (!peekDragging && inwardDx > peekPullOutPx && abs(dx) > abs(dy) * 1.2f) {
                        peekPulledOut = true
                        cancelPendingDragFlush(oRoot)
                        hapticTick(16L)
                        exitEdgeDockedMode()
                        return@setOnTouchListener true
                    }
                    if (!peekDragging && abs(dy) > peekDragSlopPx) {
                        peekDragging = true
                    }
                    if (peekDragging) {
                        val bounds = screenBounds()
                        val minY = dp(48f).toInt()
                        val maxY = (bounds.height() - dp(100f).toInt()).coerceAtLeast(dp(80f).toInt())
                        val nextY = (peekStartY + dy.roundToInt()).coerceIn(minY, maxY)
                        if (nextY != oParams.y) {
                            oParams.y = nextY
                            dispatchDragLayoutCoalesced(oRoot, oParams)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (peekPulledOut) {
                        peekPulledOut = false
                        peekDragging = false
                        return@setOnTouchListener true
                    }
                    if (peekDragging) {
                        flushPendingDragLayoutNow(oRoot, oParams)
                    } else {
                        cancelPendingDragFlush(oRoot)
                        v.performClick()
                        hapticTick(16L)
                        exitEdgeDockedMode()
                    }
                    peekDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelPendingDragFlush(oRoot)
                    peekDragging = false
                    peekPulledOut = false
                    true
                }
                else -> false
            }
        }

        // 严格按 Z=1 (微标) → Z=2 (面板) → Z=3 (圆球) 顺序挂载，任意一层失败即完整回滚已挂载窗口，绝不残留僵尸窗！
        var badgeAdded = false
        var panelAdded = false
        var orbAdded = false
        try {
            wm.addView(bRoot, bParams)
            badgeAdded = true
            wm.addView(pRoot, pParams)
            panelAdded = true
            wm.addView(oRoot, oParams)
            orbAdded = true
            lastAppliedOrbX = oParams.x
            lastAppliedOrbY = oParams.y
            oView.setEdgeGravityImmediate(computeEdgeGravityTarget(oParams.x, initBounds.width()))
            // 入场缩放淡入统一作用于父容器 oRoot，与 oView.alpha(dimAlpha) 彻底解耦，杜绝首帧闪白与静音/退让态亮度被错拉成 1.0
            oRoot.animate().cancel()
            oRoot.alpha = 0f
            oRoot.scaleX = 0.84f
            oRoot.scaleY = 0.84f
            oRoot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190L).start()
            registerScreenStateReceiver()
            oView.setPowerInteractive(screenInteractive)
            pBody.setPowerInteractive(screenInteractive)
            oView.startAnimating()
            render(latestSnapshot)
        } catch (_: Throwable) {
            releaseTapSoundPool()
            if (orbAdded) runCatching { wm.removeViewImmediate(oRoot) }
            if (panelAdded) runCatching { wm.removeViewImmediate(pRoot) }
            if (badgeAdded) runCatching { wm.removeViewImmediate(bRoot) }
            orbView = null
            orbRoot = null
            orbParams = null
            panelRoot = null
            panelParams = null
            badgeRoot = null
            badgeParams = null
        }
    }

    /**
     * 响应横竖屏切换 / 折叠屏尺寸变化：自动收起面板并将圆球/微标重新贴合当前屏幕安全边界。
     */
    fun onConfigurationChanged() {
        mainHandler.post {
            val oRoot = orbRoot ?: return@post
            val oParams = orbParams ?: return@post
            val bounds = screenBounds()
            val screenW = bounds.width()
            val screenH = bounds.height()
            if (screenW <= 0 || screenH <= 0) return@post

            cancelPendingDragFlush(oRoot)
            stopSnap(oRoot)
            if (expanded || panelSurfaceActive || animLoopRunning) {
                forceHidePanelImmediately()
            }

            if (dockedHidden) {
                val minY = dp(48f).toInt()
                val maxY = (screenH - dp(96f).toInt()).coerceAtLeast(minY)
                oParams.gravity = Gravity.TOP or (if (dockedOnRight) Gravity.END else Gravity.START)
                oParams.x = 0
                oParams.y = oParams.y.coerceIn(minY, maxY)
                lastAppliedOrbX = oParams.x
                lastAppliedOrbY = oParams.y
                runCatching { wm.updateViewLayout(oRoot, oParams) }
                return@post
            }

            val margin = dockMarginPx
            val rightEdge = (screenW - orbSizePx - margin).coerceAtLeast(margin)
            val (minY, maxY) = orbVerticalBounds(screenH)
            oParams.gravity = Gravity.TOP or Gravity.START
            oParams.width = orbSizePx
            oParams.height = orbSizePx
            oParams.x = if (orbOnRightEdge) rightEdge else margin
            oParams.y = oParams.y.coerceIn(minY, maxY)
            lastPlacedOrbX = oParams.x
            lastPlacedOrbY = oParams.y
            lastAppliedOrbX = oParams.x
            lastAppliedOrbY = oParams.y
            runCatching { wm.updateViewLayout(oRoot, oParams) }
            orbView?.setEdgeGravityImmediate(computeEdgeGravityTarget(oParams.x, screenW))
            syncBadgeWindowPosition()
        }
    }

    // =========================================================================
    // 长按贴边隐藏 / 点击唤出
    // =========================================================================

    private fun enterEdgeDockedMode() {
        val oRoot = orbRoot ?: return
        val oView = orbView ?: return
        val peek = dockPeekView ?: return
        val oParams = orbParams ?: return
        if (dockedHidden) return

        dockedHidden = true
        cancelPendingDragFlush(oRoot)
        stopSnap(oRoot)
        forceHidePanelImmediately()
        fadeOutStatusBadge(immediate = true)

        val bounds = screenBounds()
        dockedOnRight = (oParams.x + orbSizePx / 2) >= bounds.width() / 2
        orbOnRightEdge = dockedOnRight
        val oldY = oParams.y

        oView.stopAnimating()
        oView.visibility = View.GONE
        peek.dockedOnRight = dockedOnRight
        peek.visibility = View.VISIBLE
        peek.alpha = 0f
        peek.animate().alpha(1f).setDuration(180).start()

        oParams.gravity = Gravity.TOP or (if (dockedOnRight) Gravity.END else Gravity.START)
        oParams.width = dp(18f).toInt()
        oParams.height = dp(50f).toInt()
        oParams.x = 0
        oParams.y = (oldY + dp(7f).toInt()).coerceIn(
            dp(48f).toInt(),
            (bounds.height() - dp(96f).toInt()).coerceAtLeast(dp(80f).toInt()),
        )
        lastAppliedOrbX = oParams.x
        lastAppliedOrbY = oParams.y
        runCatching { wm.updateViewLayout(oRoot, oParams) }
    }

    private fun exitEdgeDockedMode() {
        val oRoot = orbRoot ?: return
        val oView = orbView ?: return
        val peek = dockPeekView ?: return
        val oParams = orbParams ?: return
        if (!dockedHidden) return

        dockedHidden = false
        cancelPendingDragFlush(oRoot)
        val bounds = screenBounds()
        val margin = dockMarginPx

        peek.visibility = View.GONE
        oView.visibility = View.VISIBLE
        oView.setPowerInteractive(screenInteractive)
        oView.startAnimating()
        oRoot.animate().cancel()
        oRoot.scaleX = 0.72f
        oRoot.scaleY = 0.72f
        oRoot.alpha = 0.4f
        oRoot.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(200L).start()
        orbOnRightEdge = dockedOnRight

        oParams.gravity = Gravity.TOP or Gravity.START
        oParams.width = orbSizePx
        oParams.height = orbSizePx
        oParams.x = if (dockedOnRight) {
            (bounds.width() - orbSizePx - margin).coerceAtLeast(margin)
        } else {
            margin
        }
        oParams.y = (oParams.y - dp(7f).toInt()).coerceIn(
            dp(48f).toInt(),
            (bounds.height() - dp(120f).toInt()).coerceAtLeast(dp(80f).toInt()),
        )
        lastAppliedOrbX = oParams.x
        lastAppliedOrbY = oParams.y
        lastPlacedOrbX = oParams.x
        lastPlacedOrbY = oParams.y
        runCatching { wm.updateViewLayout(oRoot, oParams) }
        oView.setEdgeGravityImmediate(computeEdgeGravityTarget(oParams.x, bounds.width()))
        render(latestSnapshot)
    }

    // =========================================================================
    // 独立控制面板展开 / 抽屉延伸 / 收缩（全程 0 次触碰 orbWindow！）
    // =========================================================================

    private fun startExpand() {
        val oRoot = orbRoot ?: return
        val oParams = orbParams ?: return
        val pRoot = panelRoot ?: return
        val pBody = panelBody ?: return
        val controls = controlsContainer ?: return
        val drawer = voiceDrawerContainer ?: return
        if (dockedHidden) return
        val wasExpanded = expanded

        expanded = true
        activeDrawer = OrbDrawerMode.NONE
        stopSnap(oRoot)
        // 若在贴边滑行途中轻点展开，先立即对齐到最近侧边，杜绝圆球停在屏中与展开面板错位遮挡
        val preBounds = screenBounds()
        if (!isOrbAtEdge(oParams.x, preBounds.width())) {
            val margin = dockMarginPx
            val rightEdge = (preBounds.width() - orbSizePx - margin).coerceAtLeast(margin)
            val (minY, maxY) = orbVerticalBounds(preBounds.height())
            oParams.x = if (oParams.x + orbSizePx / 2 >= preBounds.width() / 2) rightEdge else margin
            oParams.y = oParams.y.coerceIn(minY, maxY)
            lastPlacedOrbX = oParams.x
            lastPlacedOrbY = oParams.y
            lastAppliedOrbX = oParams.x
            lastAppliedOrbY = oParams.y
            runCatching { wm.updateViewLayout(oRoot, oParams) }
            orbView?.setEdgeGravityImmediate(computeEdgeGravityTarget(oParams.x, preBounds.width()))
        }
        fadeOutStatusBadge(immediate = false)
        if (!wasExpanded) {
            playExpandTapSound()
        }

        if (!panelSurfaceActive) {
            val bounds = screenBounds()
            val halfExtraH = (expandedBarHeightPx - orbSizePx) / 2
            val barTopY = oParams.y - halfExtraH
            val barBottomY = barTopY + expandedBarHeightPx
            val safeMarginV = if (bounds.height() < dp(500f).toInt()) dp(12f).toInt() else dp(24f).toInt()
            val spaceAbove = (barTopY - safeMarginV).coerceAtLeast(0)
            val spaceBelow = (bounds.height() - safeMarginV - barBottomY).coerceAtLeast(0)

            expandToLeft = (oParams.x + orbSizePx / 2) >= bounds.width() / 2
            expandUpward = when {
                spaceBelow >= voiceDrawerHeightPx -> false
                spaceAbove >= voiceDrawerHeightPx -> true
                else -> spaceAbove > spaceBelow
            }
            val availDrawerSpace = if (expandUpward) spaceAbove else spaceBelow
            val minDrawerH = dp(116f).toInt()
            currentDrawerHeightPx = if (availDrawerSpace >= minDrawerH) {
                availDrawerSpace.coerceAtMost(voiceDrawerHeightPx)
            } else {
                availDrawerSpace.coerceAtLeast(dp(96f).toInt())
            }

            pBody.expandToLeft = expandToLeft
            pBody.expandUpward = expandUpward
            pBody.drawerHeightPx = currentDrawerHeightPx

            val hGrav = if (expandToLeft) Gravity.END else Gravity.START
            val vGrav = if (expandUpward) Gravity.BOTTOM else Gravity.TOP
            val ctrlLp = controls.layoutParams as FrameLayout.LayoutParams
            ctrlLp.height = expandedBarHeightPx
            ctrlLp.gravity = hGrav or vGrav
            if (expandToLeft) {
                ctrlLp.leftMargin = 0
                ctrlLp.rightMargin = orbSizePx
                controls.setPadding(dp(14f).toInt(), dp(11f).toInt(), dp(6f).toInt(), dp(10f).toInt())
            } else {
                ctrlLp.rightMargin = 0
                ctrlLp.leftMargin = orbSizePx
                controls.setPadding(dp(6f).toInt(), dp(11f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            }
            controls.layoutParams = ctrlLp
            controls.visibility = View.VISIBLE

            val drawerLp = drawer.layoutParams as FrameLayout.LayoutParams
            drawerLp.height = currentDrawerHeightPx
            drawerLp.gravity = Gravity.START or (if (expandUpward) Gravity.BOTTOM else Gravity.TOP)
            if (expandUpward) {
                drawerLp.topMargin = 0
                drawerLp.bottomMargin = expandedBarHeightPx
                drawer.setPadding(dp(16f).toInt(), dp(14f).toInt(), dp(16f).toInt(), dp(4f).toInt())
                drawerDividerTop?.visibility = View.GONE
                drawerDividerBottom?.visibility = View.VISIBLE
            } else {
                drawerLp.bottomMargin = 0
                drawerLp.topMargin = expandedBarHeightPx
                drawer.setPadding(dp(16f).toInt(), dp(4f).toInt(), dp(16f).toInt(), dp(14f).toInt())
                drawerDividerTop?.visibility = View.VISIBLE
                drawerDividerBottom?.visibility = View.GONE
            }
            drawer.layoutParams = drawerLp

            pRoot.animate().cancel()
            pRoot.alpha = 1f
            pRoot.visibility = View.VISIBLE
            pBody.setMorphFractions(0f, 0f)
            controls.alpha = 0f
            drawer.visibility = View.GONE
            drawer.alpha = 0f
            // 一次性预分配主条 + 抽屉最终画布，后续开关/切换抽屉 0 次纵向 relayoutWindow，彻底消灭底部先下后上错帧！
            positionPanelWindow()
            orbView?.let { pBody.syncWavePhase(it.currentWavePhaseRad()) }
            pBody.startAnimating()
        } else {
            pRoot.animate().cancel()
            pRoot.alpha = 1f
            controls.visibility = View.VISIBLE
            setPanelTouchable(true)
        }

        render(latestSnapshot)
        morphXTarget = 1f
        morphYTarget = 0f
        ensureMorphLoop(pBody)
    }

    private fun toggleDrawer(target: OrbDrawerMode) {
        val pBody = panelBody ?: return
        val drawer = voiceDrawerContainer ?: return
        if (!expanded) return

        val prevDrawer = activeDrawer
        val next = if (activeDrawer == target) OrbDrawerMode.NONE else target
        activeDrawer = next
        when (next) {
            OrbDrawerMode.VOICE -> {
                voiceDrawerSection?.let { sec ->
                    sec.visibility = View.VISIBLE
                    if (prevDrawer == OrbDrawerMode.LANGUAGE) {
                        sec.animate().cancel()
                        sec.alpha = 0f
                        sec.animate().alpha(1f).setDuration(110L).start()
                    } else {
                        sec.alpha = 1f
                    }
                }
                languageDrawerSection?.visibility = View.GONE
                if (!voiceDrawerPopulated) {
                    rebuildVoiceRows(scrollToSelected = true)
                } else {
                    highlightSelectedVoice(latestSnapshot.speakerId)
                    scrollToSelectedVoice()
                }
                drawer.visibility = View.VISIBLE
                morphYTarget = 1f
            }
            OrbDrawerMode.LANGUAGE -> {
                voiceDrawerSection?.visibility = View.GONE
                languageDrawerSection?.let { sec ->
                    sec.visibility = View.VISIBLE
                    if (prevDrawer == OrbDrawerMode.VOICE) {
                        sec.animate().cancel()
                        sec.alpha = 0f
                        sec.animate().alpha(1f).setDuration(110L).start()
                    } else {
                        sec.alpha = 1f
                    }
                }
                refreshLanguageDrawer(latestSnapshot)
                drawer.visibility = View.VISIBLE
                morphYTarget = 1f
            }
            OrbDrawerMode.NONE -> {
                morphYTarget = 0f
            }
        }
        render(latestSnapshot)
        ensureMorphLoop(pBody)
    }

    private fun closeDrawerQuietly() {
        val pBody = panelBody ?: return
        if (activeDrawer == OrbDrawerMode.NONE) return
        activeDrawer = OrbDrawerMode.NONE
        morphYTarget = 0f
        ensureMorphLoop(pBody)
    }

    private fun isOrbAtEdge(x: Int, screenW: Int): Boolean {
        if (screenW <= 0) return true
        val margin = dockMarginPx
        val rightEdge = (screenW - orbSizePx - margin).coerceAtLeast(margin)
        val tol = dp(2f).toInt().coerceAtLeast(2)
        return abs(x - margin) <= tol || abs(x - rightEdge) <= tol
    }

    private fun startCollapseAll() {
        val pBody = panelBody ?: return
        if (!expanded && morphXTarget == 0f && morphYTarget == 0f) return
        expanded = false
        activeDrawer = OrbDrawerMode.NONE
        morphYTarget = 0f
        morphXTarget = 0f
        // 立刻穿透底层点击，0 次触碰 orbWindow，纯 GPU 丝滑缩回圆球背后！
        setPanelTouchable(false)
        ensureMorphLoop(pBody)
    }

    /** 方案 A1：用户按住圆球起拖时，柔和淡出收起独立面板，圆球满屏零阻力自由移动。 */
    private fun dismissPanelForDrag() {
        val pRoot = panelRoot ?: return
        val pBody = panelBody ?: return
        expanded = false
        panelSurfaceActive = false
        activeDrawer = OrbDrawerMode.NONE
        animLoopRunning = false
        pBody.removeCallbacks(morphFrameTick)
        morphX = 0f
        morphXVel = 0f
        morphXTarget = 0f
        morphY = 0f
        morphYVel = 0f
        morphYTarget = 0f
        setPanelTouchable(false)
        orbView?.animateExpandMorphTo(0f)
        pRoot.animate().cancel()
        pRoot.animate()
            .alpha(0f)
            .setDuration(110L)
            .withEndAction {
                if (!expanded && !panelSurfaceActive) {
                    deactivatePanelSurface()
                }
            }
            .start()
    }

    private fun forceHidePanelImmediately() {
        val pRoot = panelRoot ?: return
        val pBody = panelBody ?: return
        expanded = false
        activeDrawer = OrbDrawerMode.NONE
        animLoopRunning = false
        pBody.removeCallbacks(morphFrameTick)
        pRoot.animate().cancel()
        morphX = 0f
        morphXVel = 0f
        morphXTarget = 0f
        morphY = 0f
        morphYVel = 0f
        morphYTarget = 0f
        orbView?.setExpandMorph(0f)
        deactivatePanelSurface()
    }

    private fun positionPanelWindow() {
        val pRoot = panelRoot ?: return
        val pBody = panelBody ?: return
        val pParams = panelParams ?: return
        val oParams = orbParams ?: return

        panelSurfaceActive = true
        val targetW = expandedTotalWidthPx
        val targetDrawerH = currentDrawerHeightPx.coerceAtLeast(dp(96f).toInt())
        val targetH = expandedBarHeightPx + targetDrawerH
        val bodyLp = pBody.layoutParams as FrameLayout.LayoutParams
        bodyLp.width = targetW
        bodyLp.height = targetH
        pBody.layoutParams = bodyLp

        val bounds = screenBounds()
        val halfExtraH = (expandedBarHeightPx - orbSizePx) / 2
        val rawX = if (expandToLeft) oParams.x - (targetW - orbSizePx) else oParams.x
        val rawY = if (expandUpward) {
            oParams.y - halfExtraH - targetDrawerH
        } else {
            oParams.y - halfExtraH
        }
        pParams.width = targetW
        pParams.height = targetH
        pParams.x = rawX.coerceIn(0, (bounds.width() - targetW).coerceAtLeast(0))
        pParams.y = rawY.coerceIn(0, (bounds.height() - targetH).coerceAtLeast(0))
        pParams.flags = PANEL_ACTIVE_FLAGS
        runCatching { wm.updateViewLayout(pRoot, pParams) }
    }

    private fun setPanelTouchable(touchable: Boolean) {
        val pRoot = panelRoot ?: return
        val pParams = panelParams ?: return
        val nextFlags = if (touchable) PANEL_ACTIVE_FLAGS else PANEL_INACTIVE_FLAGS
        if (pParams.flags != nextFlags) {
            pParams.flags = nextFlags
            runCatching { wm.updateViewLayout(pRoot, pParams) }
        }
    }

    private fun deactivatePanelSurface() {
        val pRoot = panelRoot ?: return
        val pBody = panelBody ?: return
        panelSurfaceActive = false
        pBody.stopAnimating()
        pBody.setMorphFractions(0f, 0f)
        controlsContainer?.visibility = View.GONE
        controlsContainer?.alpha = 0f
        controlsContainer?.translationX = 0f
        voiceDrawerContainer?.visibility = View.GONE
        voiceDrawerContainer?.alpha = 0f
        voiceDrawerContainer?.translationY = 0f
        pRoot.alpha = 1f
        pRoot.visibility = View.GONE
        setPanelTouchable(false)
        if (!orbDragging) {
            orbView?.setExpandMorph(0f)
        }
    }

    private fun ensureMorphLoop(body: WavyPanelLayout) {
        if (!animLoopRunning) {
            animLoopRunning = true
            lastMorphNs = System.nanoTime()
            body.postOnAnimation(morphFrameTick)
        }
    }

    private fun applyPanelMorphFrame(
        body: WavyPanelLayout,
        easedX: Float,
        easedY: Float,
    ) {
        val controls = controlsContainer ?: return
        val drawer = voiceDrawerContainer ?: return

        body.setMorphFractions(easedX, easedY)
        orbView?.setExpandMorph(easedX.coerceIn(0f, 1f))

        controls.alpha = ((easedX - 0.22f) / 0.78f).coerceIn(0f, 1f)
        val slideX = dp(16f) * (1f - easedX) * (if (expandToLeft) 1f else -1f)
        controls.translationX = slideX
        val ctrlScale = (0.94f + 0.06f * easedX).coerceIn(0.92f, 1.015f)
        controls.scaleX = ctrlScale
        controls.scaleY = ctrlScale

        if (drawer.visibility == View.VISIBLE) {
            drawer.alpha = ((easedY - 0.18f) / 0.82f).coerceIn(0f, 1f)
            val slideY = dp(12f) * (1f - easedY) * (if (expandUpward) 1f else -1f)
            drawer.translationY = slideY
        }
    }

    // =========================================================================
    // 独立穿透微标窗（淡入淡出 0 影响圆球窗口尺寸）
    // =========================================================================

    private fun computeBadgeX(orbX: Int, screenW: Int): Int {
        val centered = orbX + (orbSizePx - badgeWindowWidthPx) / 2
        val pad = dp(2f).toInt()
        return centered.coerceIn(pad, (screenW - badgeWindowWidthPx - pad).coerceAtLeast(pad))
    }

    private fun computeBadgeY(orbY: Int, screenH: Int): Int {
        val minY = dp(40f).toInt()
        val maxY = (screenH - badgeWindowHeightPx - dp(8f).toInt()).coerceAtLeast(minY)
        return (orbY + orbSizePx - dp(3.5f).toInt()).coerceIn(minY, maxY)
    }

    private fun syncBadgeWindowPosition() {
        val bRoot = badgeRoot ?: return
        val bParams = badgeParams ?: return
        val oParams = orbParams ?: return
        val bounds = screenBounds()
        val nextX = computeBadgeX(oParams.x, bounds.width())
        val nextY = computeBadgeY(oParams.y, bounds.height())
        if (bParams.x != nextX || bParams.y != nextY) {
            bParams.x = nextX
            bParams.y = nextY
            runCatching { wm.updateViewLayout(bRoot, bParams) }
        }
    }

    private fun fadeInStatusBadge(text: String, accentColor: Int) {
        val pill = statusBadgeContainer ?: return
        val badge = statusBadge ?: return
        syncBadgeWindowPosition()
        badge.text = text
        if (lastBadgeAccentColor != accentColor) {
            lastBadgeAccentColor = accentColor
            val tintedStroke = blendColorInt(accentColor, "#E2D9C9".toColorInt(), 0.62f)
            pill.background = roundedBg("#F7FFFDF9".toColorInt(), dp(9f), tintedStroke)
        }
        if (badgeVisible && pill.visibility == View.VISIBLE) return
        badgeVisible = true
        pill.animate().cancel()
        pill.alpha = 0f
        pill.translationY = -dp(3f)
        pill.visibility = View.VISIBLE
        pill.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .start()
    }

    private fun fadeOutStatusBadge(immediate: Boolean) {
        val pill = statusBadgeContainer ?: return
        badgeVisible = false
        pill.animate().cancel()
        if (immediate || pill.visibility != View.VISIBLE) {
            pill.alpha = 0f
            pill.translationY = 0f
            pill.visibility = View.GONE
            return
        }
        pill.animate()
            .alpha(0f)
            .translationY(-dp(3f))
            .setDuration(120L)
            .withEndAction {
                if (!badgeVisible) {
                    pill.visibility = View.GONE
                    pill.translationY = 0f
                }
            }
            .start()
    }

    // =========================================================================
    // 面板 UI 构建（保持原版暖纸美学与完整功能）
    // =========================================================================

    private fun buildControlsContainer(): LinearLayout {
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            alpha = 0f
            setPadding(dp(8f).toInt(), dp(11f).toInt(), dp(18f).toInt(), dp(10f).toInt())
            layoutParams = FrameLayout.LayoutParams(
                controlsWidthPx,
                expandedBarHeightPx,
                Gravity.START or Gravity.TOP,
            ).apply {
                leftMargin = orbSizePx - dp(4f).toInt()
            }
        }
        controlsContainer = controls

        val recRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(5f).toInt() }
        }
        recordRow = recRow

        val primaryBtn = TextView(context).apply {
            text = "开始预录"
            setTextColor(PAPER_WHITE.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = roundedBg(TERRACOTTA.toColorInt(), dp(13f))
            setPadding(dp(10f).toInt(), dp(5f).toInt(), dp(10f).toInt(), dp(5f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hapticTick(14L)
                onRecordPrimary()
            }
            attachWarmTapFeedback(this, pressedScale = 0.94f)
        }
        recPrimaryBtn = primaryBtn
        recRow.addView(primaryBtn)

        val secondaryBtn = TextView(context).apply {
            text = "重录"
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(12f))
            setPadding(dp(9f).toInt(), dp(5f).toInt(), dp(9f).toInt(), dp(5f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(6f).toInt() }
            setOnClickListener {
                hapticTick(12L)
                onRecordSecondary()
            }
            attachWarmTapFeedback(this, pressedScale = 0.93f)
        }
        recSecondaryBtn = secondaryBtn
        recRow.addView(secondaryBtn)

        val textBtn = TextView(context).apply {
            text = "文字"
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(12f))
            setPadding(dp(9f).toInt(), dp(5f).toInt(), dp(9f).toInt(), dp(5f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(5f).toInt() }
            setOnClickListener {
                hapticTick(12L)
                startCollapseAll()
                onOpenTextInput()
            }
            attachWarmTapFeedback(this, pressedScale = 0.93f)
        }
        recTextBtn = textBtn
        recRow.addView(textBtn)
        controls.addView(recRow)

        val rtRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(12f))
            setPadding(dp(2.5f).toInt(), dp(2.5f).toInt(), dp(2.5f).toInt(), dp(2.5f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(5f).toInt() }
        }
        realtimeRow = rtRow
        rtAiBtn = makeSegItem("AI 变声") {
            hapticTick(12L)
            onSelectMode(VoiceMode.AI_CHANGE)
        }
        rtPassBtn = makeSegItem("原声") {
            hapticTick(12L)
            onSelectMode(VoiceMode.PASSTHROUGH)
        }
        rtMuteBtn = makeSegItem("静音") {
            hapticTick(12L)
            onSelectMode(VoiceMode.MUTE)
        }
        rtRow.addView(rtAiBtn)
        rtRow.addView(rtPassBtn)
        rtRow.addView(rtMuteBtn)
        controls.addView(rtRow)

        val toolBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        sceneLink = makeTextLink("实时", TERRACOTTA) {
            hapticTick(12L)
            onToggleSceneMode()
        }
        langDivider = makeDotDivider().apply { visibility = View.GONE }
        langLink = makeTextLink("中→英 ▾", SAGE) {
            hapticTick(12L)
            toggleDrawer(OrbDrawerMode.LANGUAGE)
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.6f)
            setPadding(dp(1.5f).toInt(), dp(2f).toInt(), dp(1.5f).toInt(), dp(2f).toInt())
            visibility = View.GONE
        }
        subtitleDivider = makeDotDivider().apply { visibility = View.GONE }
        subtitleLink = makeTextLink("字幕", INK_SUB) {
            hapticTick(12L)
            onToggleRemoteListen()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.6f)
            setPadding(dp(1.5f).toInt(), dp(2f).toInt(), dp(1.5f).toInt(), dp(2f).toInt())
            visibility = View.GONE
            setOnLongClickListener {
                hapticTick(20L)
                onToggleSubtitleLock()
                true
            }
        }
        val onVoiceAction = {
            hapticTick(12L)
            val snap = latestSnapshot
            if (snap.sceneMode == SceneMode.TRANSLATE &&
                snap.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
            ) {
                onTogglePreserveTimbre()
            } else {
                toggleDrawer(OrbDrawerMode.VOICE)
            }
        }
        val voiceWrap = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxW = MeasureSpec.getSize(widthMeasureSpec)
                val arrow = voiceArrowLink
                val label = voiceLink
                if (label != null && arrow != null && maxW > 0) {
                    val arrowW = if (arrow.visibility == View.VISIBLE) {
                        arrow.measure(
                            MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST),
                            heightMeasureSpec,
                        )
                        arrow.measuredWidth
                    } else {
                        0
                    }
                    val targetMaxW = (maxW - arrowW - paddingLeft - paddingRight).coerceAtLeast(0)
                    if (label.maxWidth != targetMaxW) {
                        label.maxWidth = targetMaxW
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onVoiceAction() }
            attachWarmTapFeedback(this, pressedScale = 0.94f)
        }
        voiceLink = TextView(context).apply {
            text = "音色"
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.2f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2f).toInt(), dp(2f).toInt(), 0, dp(2f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        voiceArrowLink = TextView(context).apply {
            text = " ▾"
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            isSingleLine = true
            setPadding(0, dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt())
        }
        voiceWrap.addView(voiceLink)
        voiceWrap.addView(voiceArrowLink)
        val homeDiv = makeDotDivider()
        homeDivider = homeDiv
        val homeBtn = makeTextLink("主页", INK_SUB) {
            startCollapseAll()
            onOpenApp()
        }
        homeLink = homeBtn
        val stopLink = makeTextLink("停止", RUST) {
            startCollapseAll()
            onStopService()
        }
        toolBar.addView(sceneLink)
        toolBar.addView(langDivider)
        toolBar.addView(langLink)
        toolBar.addView(subtitleDivider)
        toolBar.addView(subtitleLink)
        toolBar.addView(makeDotDivider())
        toolBar.addView(voiceWrap)
        toolBar.addView(homeDiv)
        toolBar.addView(homeBtn)
        toolBar.addView(makeDotDivider())
        toolBar.addView(stopLink)
        controls.addView(toolBar)

        return controls
    }

    private fun buildDrawerContainer(): LinearLayout {
        val drawerWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            alpha = 0f
            setPadding(dp(16f).toInt(), dp(4f).toInt(), dp(16f).toInt(), dp(14f).toInt())
            layoutParams = FrameLayout.LayoutParams(
                expandedTotalWidthPx,
                voiceDrawerHeightPx,
                Gravity.START or Gravity.TOP,
            ).apply {
                topMargin = expandedBarHeightPx
            }
        }
        voiceDrawerContainer = drawerWrap

        val dividerTop = View(context).apply {
            setBackgroundColor(HAIRLINE.toColorInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(0.8f).toInt().coerceAtLeast(1),
            ).apply { bottomMargin = dp(6f).toInt() }
        }
        drawerDividerTop = dividerTop
        drawerWrap.addView(dividerTop)

        val voiceSec = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        voiceDrawerSection = voiceSec

        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(9f))
            setPadding(dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6f).toInt() }
        }
        voiceFilterBtns.clear()
        val orbCategories = listOf(
            VoiceCategory.ALL to "全部",
            VoiceCategory.CUSTOM to "自定",
            VoiceCategory.ZH_FEMALE to "女声",
            VoiceCategory.ZH_MALE to "男声",
            VoiceCategory.DIALECT to "方言",
            VoiceCategory.ENGLISH to "外语",
        )
        orbCategories.forEach { (cat, shortLabel) ->
            val btn = TextView(context).apply {
                text = shortLabel
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                gravity = Gravity.CENTER
                setPadding(dp(2f).toInt(), dp(3.5f).toInt(), dp(2f).toInt(), dp(3.5f).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (activeVoiceFilter != cat) {
                        hapticTick(10L)
                        activeVoiceFilter = cat
                        rebuildVoiceRows(scrollToSelected = false)
                    }
                }
            }
            voiceFilterBtns[cat] = btn
            filterRow.addView(btn)
        }
        voiceSec.addView(filterRow)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        voiceScrollView = scroll
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        voiceListLayout = listCol
        voiceRowViews.clear()
        voiceDrawerPopulated = false
        scroll.addView(listCol)
        voiceSec.addView(scroll)
        drawerWrap.addView(voiceSec)

        val langSec = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        languageDrawerSection = langSec

        val langTabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(9f))
            setPadding(dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6f).toInt() }
        }
        langTabRowView = langTabRow
        val outTab = TextView(context).apply {
            text = "我说"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            gravity = Gravity.CENTER
            setPadding(dp(2f).toInt(), dp(3.5f).toInt(), dp(2f).toInt(), dp(3.5f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (langDrawerTabRemote) {
                    hapticTick(10L)
                    langDrawerTabRemote = false
                    refreshLanguageDrawer(latestSnapshot)
                }
            }
        }
        val remoteTab = TextView(context).apply {
            text = "听对方"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            gravity = Gravity.CENTER
            setPadding(dp(2f).toInt(), dp(3.5f).toInt(), dp(2f).toInt(), dp(3.5f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (!langDrawerTabRemote) {
                    hapticTick(10L)
                    langDrawerTabRemote = true
                    refreshLanguageDrawer(latestSnapshot)
                }
            }
        }
        langTabOutBtn = outTab
        langTabRemoteBtn = remoteTab
        langTabRow.addView(outTab)
        langTabRow.addView(remoteTab)
        langSec.addView(langTabRow)

        val langHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(5f).toInt() }
        }
        val pairTv = TextView(context).apply {
            text = "中文 → 英语"
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6f).toInt()
            }
        }
        langDrawerPairLabel = pairTv
        val actionPill = TextView(context).apply {
            text = "⇄ 互换"
            setTextColor(TERRACOTTA.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(TERRACOTTA_SOFT.toColorInt(), dp(8f))
            setPadding(dp(7f).toInt(), dp(3f).toInt(), dp(7f).toInt(), dp(3f).toInt())
            setOnClickListener {
                hapticTick(12L)
                if (latestSnapshot.sceneMode == SceneMode.RECORD_SEND) {
                    onToggleRecordTranslate()
                } else if (!langDrawerTabRemote) {
                    onSwapTranslationLanguages()
                } else {
                    val cycle = listOf("zh", "en", "ja", "ko")
                    val cur = TranslationLanguages.normalizeTarget(latestSnapshot.remoteTargetLang)
                    val next = cycle[(cycle.indexOf(cur) + 1) % cycle.size]
                    onSelectRemoteTargetLang(next)
                }
            }
        }
        langDrawerActionPill = actionPill
        langHeaderRow.addView(pairTv)
        langHeaderRow.addView(actionPill)
        langSec.addView(langHeaderRow)

        val langScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        langScrollView = langScroll
        val langGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        langGridLayout = langGrid
        langOptionViews.clear()
        lastLangGridSig = ""
        langScroll.addView(langGrid)
        langSec.addView(langScroll)
        drawerWrap.addView(langSec)

        val dividerBottom = View(context).apply {
            visibility = View.GONE
            setBackgroundColor(HAIRLINE.toColorInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(0.8f).toInt().coerceAtLeast(1),
            ).apply { topMargin = dp(6f).toInt() }
        }
        drawerDividerBottom = dividerBottom
        drawerWrap.addView(dividerBottom)

        return drawerWrap
    }

    private fun buildLangCell(code: String, label: String): LangCellHolder {
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f).toInt(), dp(6f).toInt(), dp(8f).toInt(), dp(6f).toInt())
            setOnClickListener {
                hapticTick(12L)
                if (latestSnapshot.sceneMode == SceneMode.RECORD_SEND) {
                    onSelectRecordTargetLang(code)
                } else if (langDrawerTabRemote) {
                    onSelectRemoteSourceLang(code)
                } else {
                    onSelectTranslationTargetLang(code)
                }
                if (activeDrawer == OrbDrawerMode.LANGUAGE) {
                    toggleDrawer(OrbDrawerMode.LANGUAGE)
                }
            }
        }
        val dot = View(context).apply {
            val sz = dp(5f).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = dp(6f).toInt() }
            background = roundedBg(TERRACOTTA.toColorInt(), dp(2.5f))
            visibility = View.GONE
        }
        val tv = TextView(context).apply {
            text = label
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.6f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cell.addView(dot)
        cell.addView(tv)
        return LangCellHolder(cell, tv, dot)
    }

    private fun refreshLanguageDrawer(snapshot: RuntimeSnapshot) {
        val isRecord = snapshot.sceneMode == SceneMode.RECORD_SEND
        langTabRowView?.visibility = if (isRecord) View.GONE else View.VISIBLE
        if (!isRecord) {
            styleSegItem(langTabOutBtn, !langDrawerTabRemote, TERRACOTTA)
            styleSegItem(langTabRemoteBtn, langDrawerTabRemote, SAGE)
        }

        val allowAutoRemote = !isRecord && langDrawerTabRemote &&
            TranslationLanguages.supportsAutoSource(snapshot.translationEngine, snapshot.remoteTargetLang)
        val gridSig = "$isRecord|$langDrawerTabRemote|$allowAutoRemote"
        val grid = langGridLayout
        if (grid != null && gridSig != lastLangGridSig) {
            lastLangGridSig = gridSig
            grid.removeAllViews()
            langOptionViews.clear()
            val quickLangs = if (allowAutoRemote) TranslationLanguages.sourceOptions else TranslationLanguages.targetOptions
            var idx = 0
            while (idx < quickLangs.size) {
                val pairRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(4f).toInt() }
                }
                for (col in 0 until 2) {
                    if (idx + col < quickLangs.size) {
                        val item = quickLangs[idx + col]
                        val cellLabel = if (item.code == TranslationLanguages.AUTO) "自动识别 · 多语" else "${item.nameZh} · ${item.nativeName}"
                        val holder = buildLangCell(item.code, cellLabel)
                        holder.cell.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col == 0) rightMargin = dp(5f).toInt()
                        }
                        langOptionViews[item.code] = holder
                        pairRow.addView(holder.cell)
                    } else {
                        pairRow.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                    }
                }
                grid.addView(pairRow)
                idx += 2
            }
            langScrollView?.scrollTo(0, 0)
        }

        val activeCode: String
        val accentHex: String
        val accentBgHex: String
        if (isRecord) {
            val targetCode = TranslationLanguages.normalizeTarget(snapshot.recordTargetLang)
            val recTrOn = snapshot.recordTranslateEnabled
            langDrawerPairLabel?.text = if (recTrOn) {
                "预录翻译 · 译为${TranslationLanguages.displayName(targetCode)}"
            } else {
                "预录翻译 · 已关闭"
            }
            langDrawerActionPill?.text = if (recTrOn) "已开启" else "已关闭"
            langDrawerActionPill?.setTextColor((if (recTrOn) SAGE else INK_SUB).toColorInt())
            langDrawerActionPill?.background = roundedBg((if (recTrOn) SAGE_SOFT else PAPER_LINEN).toColorInt(), dp(8f))
            activeCode = if (recTrOn) targetCode else ""
            accentHex = TERRACOTTA
            accentBgHex = TERRACOTTA_SOFT
        } else if (!langDrawerTabRemote) {
            val (outSrc, outTgt) = TranslationLanguages.resolveOutgoingPair(
                snapshot.translationSourceLang,
                snapshot.translationTargetLang,
                snapshot.translationEngine,
            )
            langDrawerPairLabel?.text = "${TranslationLanguages.displayName(outSrc)} → ${TranslationLanguages.displayName(outTgt)}"
            langDrawerActionPill?.text = "⇄ 互换"
            langDrawerActionPill?.setTextColor(TERRACOTTA.toColorInt())
            langDrawerActionPill?.background = roundedBg(TERRACOTTA_SOFT.toColorInt(), dp(8f))
            activeCode = outTgt
            accentHex = TERRACOTTA
            accentBgHex = TERRACOTTA_SOFT
        } else {
            val (remSrc, remTgt) = TranslationLanguages.resolveRemotePair(
                snapshot.remoteSourceLang,
                snapshot.remoteTargetLang,
                snapshot.translationEngine,
            )
            val srcName = if (remSrc == TranslationLanguages.AUTO) "多语自动" else TranslationLanguages.displayName(remSrc)
            val tgtName = TranslationLanguages.displayName(remTgt)
            langDrawerPairLabel?.text = "$srcName → $tgtName"
            langDrawerActionPill?.text = "收：${TranslationLanguages.shortName(remTgt)} ↻"
            langDrawerActionPill?.setTextColor(SAGE.toColorInt())
            langDrawerActionPill?.background = roundedBg(SAGE_SOFT.toColorInt(), dp(8f))
            activeCode = remSrc
            accentHex = SAGE
            accentBgHex = SAGE_SOFT
        }

        for ((code, holder) in langOptionViews) {
            val sel = code == activeCode
            holder.cell.background = roundedBg(
                (if (sel) accentBgHex else PAPER_LINEN).toColorInt(),
                dp(9f),
            )
            holder.nameView.setTextColor((if (sel) accentHex else INK_MAIN).toColorInt())
            holder.nameView.typeface = Typeface.create("sans-serif-medium", if (sel) Typeface.BOLD else Typeface.NORMAL)
            holder.dotView.background = roundedBg(accentHex.toColorInt(), dp(2.5f))
            holder.dotView.visibility = if (sel) View.VISIBLE else View.GONE
        }
    }

    private fun rebuildVoiceRows(scrollToSelected: Boolean) {
        val listCol = voiceListLayout ?: return
        voiceFilterBtns.forEach { (cat, btn) ->
            styleSegItem(btn, cat == activeVoiceFilter, TERRACOTTA)
        }
        listCol.removeAllViews()
        voiceRowViews.clear()
        val customs = latestSnapshot.customVoices
        val items = DoubaoVoicePresets.filter(activeVoiceFilter, customVoices = customs)
        if (items.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = "暂无自定义音色，去主页添加"
                setTextColor(INK_FAINT.toColorInt())
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                gravity = Gravity.CENTER
                setPadding(dp(8f).toInt(), dp(22f).toInt(), dp(8f).toInt(), dp(22f).toInt())
            }
            listCol.addView(emptyTv)
        } else {
            items.forEach { preset ->
                val holder = buildVoiceRow(preset.id, preset.name, preset.tag)
                voiceRowViews[preset.id] = holder
                listCol.addView(holder.row)
            }
        }
        voiceDrawerPopulated = true
        lastCustomVoicesSig = customs.joinToString("|") { "${it.id}:${it.name}:${it.resourceId}" }
        highlightSelectedVoice(latestSnapshot.speakerId)
        if (scrollToSelected) {
            scrollToSelectedVoice()
        } else {
            voiceScrollView?.scrollTo(0, 0)
        }
    }

    private fun scrollToSelectedVoice() {
        val scroll = voiceScrollView ?: return
        val holder = voiceRowViews[latestSnapshot.speakerId.trim()] ?: return
        scroll.post {
            val targetY = (holder.row.top - dp(40f).toInt()).coerceAtLeast(0)
            scroll.scrollTo(0, targetY)
        }
    }

    private fun dispatchDragLayoutCoalesced(root: FrameLayout, params: WindowManager.LayoutParams) {
        if (!dragUpdateScheduled) {
            dragUpdateScheduled = true
            lastAppliedOrbX = params.x
            lastAppliedOrbY = params.y
            runCatching { wm.updateViewLayout(root, params) }
            root.postOnAnimation(dragFlushTick)
        }
    }

    private fun flushPendingDragLayoutNow(root: FrameLayout, params: WindowManager.LayoutParams) {
        cancelPendingDragFlush(root)
        if (params.x != lastAppliedOrbX || params.y != lastAppliedOrbY) {
            lastAppliedOrbX = params.x
            lastAppliedOrbY = params.y
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private fun cancelPendingDragFlush(root: FrameLayout) {
        dragUpdateScheduled = false
        root.removeCallbacks(dragFlushTick)
    }

    // =========================================================================
    // 状态渲染
    // =========================================================================

    fun render(snapshot: RuntimeSnapshot) {
        latestSnapshot = snapshot
        val gravityChanged = edgeGravityEnabled != snapshot.overlayEdgeGravityEnabled
        edgeGravityEnabled = snapshot.overlayEdgeGravityEnabled
        val nextTapSound = snapshot.overlayTapSoundEnabled
        val tapSoundChanged = tapSoundEnabled != nextTapSound
        tapSoundEnabled = nextTapSound
        val oView = orbView
        if (oView == null) {
            if (!nextTapSound) {
                releaseTapSoundPool()
            }
            return
        }
        if (tapSoundChanged) {
            syncTapSoundPool(nextTapSound)
        }
        if (gravityChanged) {
            val oRoot = orbRoot
            val oParams = orbParams
            if (oRoot != null && oParams != null && !dockedHidden) {
                oView.setEdgeGravityTarget(computeEdgeGravityTarget(oParams.x, screenBounds().width()))
                if (!expanded && !panelSurfaceActive && !orbDragging && !snapRunning) {
                    startSnapToEdge(oRoot, oParams, 0f, 0f)
                }
            }
        }

        val m = snapshot.metrics
        val isYield = snapshot.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL
        val isRecord = snapshot.sceneMode == SceneMode.RECORD_SEND
        val isTranslate = snapshot.sceneMode == SceneMode.TRANSLATE

        val rimColor: Int
        val spinDurationMs: Long
        val breathPeriodMs: Long
        val breathStrength: Float
        val dimAlpha: Float
        var progress = -1f
        val badgeText: String?

        when {
            isYield -> {
                rimColor = INK_FAINT.toColorInt()
                spinDurationMs = 0L
                breathPeriodMs = 0L
                breathStrength = 0f
                dimAlpha = 0.62f
                badgeText = "通话暂停"
            }
            snapshot.mode == VoiceMode.MUTE -> {
                rimColor = INK_FAINT.toColorInt()
                spinDurationMs = 0L
                breathPeriodMs = 0L
                breathStrength = 0f
                dimAlpha = 0.62f
                badgeText = "已静音"
            }
            snapshot.mode == VoiceMode.PASSTHROUGH -> {
                rimColor = OCHRE.toColorInt()
                spinDurationMs = 9_500L
                breathPeriodMs = 2_800L
                breathStrength = 0.9f
                dimAlpha = 1f
                badgeText = "原声"
            }
            isRecord -> when (m.stagedState) {
                StagedClipState.RECORDING -> {
                    rimColor = RUST.toColorInt()
                    spinDurationMs = 3_400L
                    breathPeriodMs = 1_150L
                    breathStrength = 1.55f
                    dimAlpha = 1f
                    badgeText = "录音 ${formatSec(m.stagedRecordingMs)}"
                }
                StagedClipState.SYNTHESIZING -> {
                    rimColor = TERRACOTTA.toColorInt()
                    spinDurationMs = 2_300L
                    breathPeriodMs = 950L
                    breathStrength = 1.45f
                    dimAlpha = 1f
                    badgeText = if (m.translatingActive) "翻译中" else "合成中"
                }
                StagedClipState.READY -> {
                    rimColor = SAGE.toColorInt()
                    spinDurationMs = 6_000L
                    breathPeriodMs = 2_000L
                    breathStrength = 1.25f
                    dimAlpha = 1f
                    badgeText = "就绪 ${formatSec(m.stagedDurationMs)}"
                }
                StagedClipState.INJECTING -> {
                    rimColor = TERRACOTTA.toColorInt()
                    spinDurationMs = 4_000L
                    breathPeriodMs = 1_350L
                    breathStrength = 1.35f
                    dimAlpha = 1f
                    progress = if (m.stagedDurationMs > 0) {
                        (1f - m.stagedRemainingMs.toFloat() / m.stagedDurationMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    badgeText = "灌入 ${formatSec(m.stagedRemainingMs)}"
                }
                StagedClipState.DONE, StagedClipState.IDLE -> {
                    rimColor = TERRACOTTA.toColorInt()
                    spinDurationMs = 8_200L
                    breathPeriodMs = 2_500L
                    breathStrength = 1.1f
                    dimAlpha = 1f
                    badgeText = null
                }
            }
            m.ttsActive || snapshot.telemetry.queueMs > 40 -> {
                rimColor = TERRACOTTA.toColorInt()
                spinDurationMs = 4_000L
                breathPeriodMs = 1_250L
                breathStrength = 1.4f
                dimAlpha = 1f
                badgeText = "播报中"
            }
            m.synthesizingActive -> {
                rimColor = if (isTranslate && snapshot.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                    SAGE.toColorInt()
                } else {
                    TERRACOTTA.toColorInt()
                }
                spinDurationMs = 3_400L
                breathPeriodMs = 1_200L
                breathStrength = 1.35f
                dimAlpha = 1f
                badgeText = if (isTranslate && snapshot.translationEngine == TranslationEngineType.LIVE_INTERPRET_2) {
                    "生成中"
                } else {
                    "合成中"
                }
            }
            isTranslate && m.translatingActive -> {
                rimColor = SAGE.toColorInt()
                spinDurationMs = 3_200L
                breathPeriodMs = 1_150L
                breathStrength = 1.4f
                dimAlpha = 1f
                badgeText = "翻译中"
            }
            m.asrActive -> {
                rimColor = SAGE.toColorInt()
                spinDurationMs = 5_500L
                breathPeriodMs = 1_550L
                breathStrength = 1.3f
                dimAlpha = 1f
                badgeText = "识别中"
            }
            isTranslate && snapshot.remoteListenEnabled && snapshot.remoteLastError.isNotBlank() -> {
                rimColor = OCHRE.toColorInt()
                spinDurationMs = 6_500L
                breathPeriodMs = 1_900L
                breathStrength = 1.25f
                dimAlpha = 1f
                badgeText = "下行异常"
            }
            isTranslate && snapshot.remoteListenEnabled && snapshot.remoteListeningActive -> {
                rimColor = SAGE.toColorInt()
                spinDurationMs = 4_800L
                breathPeriodMs = 1_450L
                breathStrength = 1.3f
                dimAlpha = 1f
                badgeText = "对方译中"
            }
            else -> {
                rimColor = TERRACOTTA.toColorInt()
                spinDurationMs = 8_200L
                breathPeriodMs = 2_500L
                breathStrength = 1.1f
                dimAlpha = 1f
                badgeText = null
            }
        }

        oView.updateVisual(
            rimColor = rimColor,
            spinDurationMs = spinDurationMs,
            breathPeriodMs = breathPeriodMs,
            breathStrength = breathStrength,
            alphaVal = dimAlpha,
            injectProgress = progress,
        )
        panelBody?.updateAccentColor(rimColor, spinDurationMs)
        dockPeekView?.setAccentColor(rimColor)

        if (!dockedHidden && !expanded && !panelSurfaceActive && !orbDragging && !snapRunning && badgeText != null) {
            fadeInStatusBadge(badgeText, rimColor)
        } else if (badgeVisible || statusBadgeContainer?.visibility == View.VISIBLE) {
            fadeOutStatusBadge(immediate = dockedHidden)
        }

        val showRecordRow = isRecord && !isYield
        recordRow?.visibility = if (showRecordRow) View.VISIBLE else View.GONE
        realtimeRow?.visibility = if (!isRecord && !isYield) View.VISIBLE else View.GONE

        if (showRecordRow) {
            if (snapshot.mode != VoiceMode.AI_CHANGE) {
                recPrimaryBtn?.text = "解除闭麦"
                recPrimaryBtn?.background = roundedBg(TERRACOTTA.toColorInt(), dp(13f))
                recSecondaryBtn?.visibility = View.GONE
                recTextBtn?.visibility = View.GONE
            } else {
                val (label, bgHex) = when (m.stagedState) {
                    StagedClipState.IDLE, StagedClipState.DONE -> "开始预录" to TERRACOTTA
                    StagedClipState.RECORDING -> "完成合成 · ${formatSec(m.stagedRecordingMs)}" to RUST
                    StagedClipState.SYNTHESIZING -> "取消合成" to INK_SUB
                    StagedClipState.READY -> "试听 · ${formatSec(m.stagedDurationMs)}" to SAGE
                    StagedClipState.INJECTING -> "停止灌入 · ${formatSec(m.stagedRemainingMs)}" to RUST
                }
                recPrimaryBtn?.text = label
                recPrimaryBtn?.background = roundedBg(bgHex.toColorInt(), dp(13f))

                val showSecondary = m.stagedState == StagedClipState.RECORDING ||
                    m.stagedState == StagedClipState.READY ||
                    (m.stagedState == StagedClipState.DONE && m.stagedHasClip)
                recSecondaryBtn?.visibility = if (showSecondary) View.VISIBLE else View.GONE
                recSecondaryBtn?.text = when (m.stagedState) {
                    StagedClipState.RECORDING -> "取消"
                    StagedClipState.READY -> "重录"
                    StagedClipState.DONE -> "再备"
                    else -> "清空"
                }

                val showTextEntry = m.stagedState == StagedClipState.IDLE ||
                    m.stagedState == StagedClipState.READY ||
                    m.stagedState == StagedClipState.DONE
                recTextBtn?.visibility = if (showTextEntry) View.VISIBLE else View.GONE
            }
        }

        rtAiBtn?.text = if (isTranslate) "同传" else "AI 变声"
        styleSegItem(rtAiBtn, snapshot.mode == VoiceMode.AI_CHANGE, TERRACOTTA)
        styleSegItem(rtPassBtn, snapshot.mode == VoiceMode.PASSTHROUGH, OCHRE)
        styleSegItem(rtMuteBtn, snapshot.mode == VoiceMode.MUTE, INK_MAIN)

        sceneLink?.text = when (snapshot.sceneMode) {
            SceneMode.RECORD_SEND -> "录发"
            SceneMode.TRANSLATE -> "翻译"
            SceneMode.REALTIME_CHAT -> "实时"
        }
        val showLangEntry = isTranslate || isRecord
        langDivider?.visibility = if (showLangEntry) View.VISIBLE else View.GONE
        langLink?.visibility = if (showLangEntry) View.VISIBLE else View.GONE
        subtitleDivider?.visibility = if (isTranslate) View.VISIBLE else View.GONE
        subtitleLink?.visibility = if (isTranslate) View.VISIBLE else View.GONE
        homeDivider?.visibility = View.VISIBLE
        homeLink?.visibility = View.VISIBLE
        if (!showLangEntry && languageDrawerOpen) {
            closeDrawerQuietly()
        }
        if (isTranslate) {
            val langArrow = if (languageDrawerOpen) "▴" else "▾"
            val (effectiveOutSrc, effectiveOutTgt) = TranslationLanguages.resolveOutgoingPair(
                snapshot.translationSourceLang,
                snapshot.translationTargetLang,
                snapshot.translationEngine,
            )
            langLink?.text = "${TranslationLanguages.shortPairLabel(effectiveOutSrc, effectiveOutTgt)}$langArrow"
            langLink?.setTextColor((if (languageDrawerOpen) TERRACOTTA else SAGE).toColorInt())
            val subOn = snapshot.remoteListenEnabled && snapshot.remoteSubtitleOverlayEnabled
            val unlocked = subOn && !snapshot.subtitleOverlayTouchLocked
            subtitleLink?.text = if (unlocked) "移字幕" else "字幕"
            subtitleLink?.setTextColor(
                when {
                    unlocked -> TERRACOTTA.toColorInt()
                    subOn -> SAGE.toColorInt()
                    else -> INK_SUB.toColorInt()
                },
            )
            if (languageDrawerOpen) {
                refreshLanguageDrawer(snapshot)
            }
        } else if (isRecord) {
            val langArrow = if (languageDrawerOpen) "▴" else "▾"
            val recTrOn = snapshot.recordTranslateEnabled
            val recShort = TranslationLanguages.shortName(
                TranslationLanguages.normalizeTarget(snapshot.recordTargetLang),
            )
            langLink?.text = if (recTrOn) "译:$recShort$langArrow" else "译:关$langArrow"
            langLink?.setTextColor(
                when {
                    languageDrawerOpen -> TERRACOTTA.toColorInt()
                    recTrOn -> SAGE.toColorInt()
                    else -> INK_SUB.toColorInt()
                },
            )
            if (languageDrawerOpen) {
                refreshLanguageDrawer(snapshot)
            }
        }
        val arrow = if (voiceDrawerOpen) "▴" else "▾"
        val isAst2 = isTranslate && snapshot.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        if (isAst2 && voiceDrawerOpen) {
            closeDrawerQuietly()
        }
        val voiceColor = when {
            isAst2 -> (if (!snapshot.liveInterpret2PreserveTimbre) TERRACOTTA else INK_MAIN).toColorInt()
            voiceDrawerOpen -> TERRACOTTA.toColorInt()
            else -> INK_MAIN.toColorInt()
        }
        voiceLink?.text = if (isAst2) {
            if (snapshot.liveInterpret2PreserveTimbre) "降噪:关" else "降噪:开"
        } else {
            DoubaoVoicePresets.displayName(snapshot.speakerId, snapshot.customVoices)
        }
        voiceLink?.setTextColor(voiceColor)
        voiceArrowLink?.visibility = if (isAst2) View.GONE else View.VISIBLE
        voiceArrowLink?.text = " $arrow"
        voiceArrowLink?.setTextColor(voiceColor)
        val customSig = snapshot.customVoices.joinToString("|") { "${it.id}:${it.name}:${it.resourceId}" }
        if (voiceDrawerOpen) {
            if (customSig != lastCustomVoicesSig) {
                rebuildVoiceRows(scrollToSelected = false)
            } else {
                highlightSelectedVoice(snapshot.speakerId)
            }
        } else if (customSig != lastCustomVoicesSig) {
            voiceDrawerPopulated = false
        }
    }

    fun hide(animated: Boolean = false, onHidden: (() -> Unit)? = null) {
        orbParams?.let { lp ->
            if (!dockedHidden) {
                lastPlacedOrbX = lp.x
                lastPlacedOrbY = lp.y
            }
        }
        animLoopRunning = false
        orbTouchDown = false
        orbDragging = false
        panelSurfaceActive = false
        currentDrawerHeightPx = 0
        snapRunning = false
        badgeVisible = false
        lastBadgeAccentColor = 0
        velocityTracker?.recycle()
        velocityTracker = null
        mainHandler.removeCallbacksAndMessages(null)
        panelBody?.removeCallbacks(morphFrameTick)
        panelBody?.stopAnimating()
        orbRoot?.removeCallbacks(snapFrameTick)
        orbRoot?.let(::cancelPendingDragFlush)
        orbView?.stopAnimating()
        unregisterScreenStateReceiver()
        releaseTapSoundPool()

        // 立刻移除底层微标窗与中层面板窗（先取消全部进行中动画，防 withEndAction 错触后续新实例）
        val bRoot = badgeRoot
        val pRoot = panelRoot
        statusBadgeContainer?.animate()?.cancel()
        pRoot?.animate()?.cancel()
        badgeRoot = null
        badgeParams = null
        statusBadgeContainer = null
        statusBadge = null
        panelRoot = null
        panelParams = null
        panelBody = null
        controlsContainer = null
        voiceDrawerContainer = null
        drawerDividerTop = null
        drawerDividerBottom = null
        voiceDrawerSection = null
        languageDrawerSection = null
        langDrawerPairLabel = null
        langDrawerActionPill = null
        langTabRowView = null
        langTabOutBtn = null
        langTabRemoteBtn = null
        langScrollView = null
        langGridLayout = null
        langDrawerTabRemote = false
        lastLangGridSig = ""
        langOptionViews.clear()
        activeDrawer = OrbDrawerMode.NONE
        voiceScrollView = null
        recTextBtn = null
        voiceListLayout = null
        voiceRowViews.clear()
        voiceFilterBtns.clear()
        voiceDrawerPopulated = false
        sceneLink = null
        langDivider = null
        langLink = null
        subtitleDivider = null
        subtitleLink = null
        homeDivider = null
        homeLink = null
        voiceLink = null
        voiceArrowLink = null
        if (bRoot != null) runCatching { wm.removeViewImmediate(bRoot) }
        if (pRoot != null) runCatching { wm.removeViewImmediate(pRoot) }

        val oRoot = orbRoot
        val oParams = orbParams
        orbRoot = null
        orbParams = null
        orbView = null
        dockPeekView = null
        expanded = false
        dockedHidden = false
        morphX = 0f
        morphXVel = 0f
        morphXTarget = 0f
        morphY = 0f
        morphYVel = 0f
        morphYTarget = 0f

        if (oRoot == null) {
            cleanupFadingOutOrb(invokePendingCallback = true)
            onHidden?.invoke()
            return
        }
        if (!animated) {
            cleanupFadingOutOrb(invokePendingCallback = true)
            runCatching { wm.removeViewImmediate(oRoot) }
            onHidden?.invoke()
            return
        }
        if (oParams != null) {
            oParams.flags = oParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { wm.updateViewLayout(oRoot, oParams) }
        }
        cleanupFadingOutOrb(invokePendingCallback = true)
        fadingOutOrbRoot = oRoot
        fadingOutOrbOnHidden = onHidden
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                val pendingCb = if (fadingOutOrbRoot === oRoot) {
                    fadingOutOrbRoot = null
                    fadingOutOrbFallback?.let { mainHandler.removeCallbacks(it) }
                    fadingOutOrbFallback = null
                    fadingOutOrbOnHidden.also { fadingOutOrbOnHidden = null }
                } else {
                    null
                }
                runCatching { wm.removeViewImmediate(oRoot) }
                pendingCb?.invoke()
            }
        }
        val fallbackRunnable = Runnable { finish() }
        fadingOutOrbFallback = fallbackRunnable
        oRoot.animate()
            .alpha(0f)
            .scaleX(0.86f)
            .scaleY(0.86f)
            .setDuration(140L)
            .withEndAction { finish() }
            .start()
        mainHandler.postDelayed(fallbackRunnable, 180L)
    }

    private fun cleanupFadingOutOrb(invokePendingCallback: Boolean = false) {
        fadingOutOrbFallback?.let { mainHandler.removeCallbacks(it) }
        fadingOutOrbFallback = null
        val pendingCb = fadingOutOrbOnHidden
        fadingOutOrbOnHidden = null
        val old = fadingOutOrbRoot
        fadingOutOrbRoot = null
        if (old != null) {
            old.animate().cancel()
            runCatching { wm.removeViewImmediate(old) }
        }
        if (invokePendingCallback) {
            pendingCb?.invoke()
        }
    }

    private fun buildVoiceRow(id: String, name: String, tag: String): VoiceRowHolder {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f).toInt(), dp(7f).toInt(), dp(10f).toInt(), dp(7f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(3f).toInt() }
            setOnClickListener {
                hapticTick(12L)
                onSelectVoice(id)
                if (voiceDrawerOpen) {
                    toggleDrawer(OrbDrawerMode.VOICE)
                }
            }
            attachWarmTapFeedback(this, pressedScale = 0.97f)
        }

        val dot = View(context).apply {
            val sz = dp(6f).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = dp(8f).toInt() }
            background = roundedBg(TERRACOTTA.toColorInt(), dp(3f))
            visibility = View.INVISIBLE
        }

        val nameTv = TextView(context).apply {
            text = name
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tagTv = TextView(context).apply {
            text = tag
            setTextColor(INK_FAINT.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            maxLines = 1
        }

        row.addView(dot)
        row.addView(nameTv)
        row.addView(tagTv)
        return VoiceRowHolder(row, nameTv, tagTv, dot)
    }

    private fun highlightSelectedVoice(selectedId: String) {
        for ((id, holder) in voiceRowViews) {
            val sel = id == selectedId
            holder.row.background = if (sel) roundedBg(TERRACOTTA_SOFT.toColorInt(), dp(10f)) else null
            holder.nameView.setTextColor((if (sel) TERRACOTTA else INK_MAIN).toColorInt())
            holder.nameView.typeface = Typeface.create("sans-serif-medium", if (sel) Typeface.BOLD else Typeface.NORMAL)
            holder.dotView.visibility = if (sel) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun addScreenMovement(vt: VelocityTracker?, ev: MotionEvent) {
        if (vt == null) return
        val copy = MotionEvent.obtain(ev)
        copy.setLocation(ev.rawX, ev.rawY)
        vt.addMovement(copy)
        copy.recycle()
    }

    private fun startSnapToEdge(
        root: FrameLayout,
        params: WindowManager.LayoutParams,
        vx: Float,
        vy: Float,
    ) {
        val bounds = screenBounds()
        val margin = dockMarginPx.toFloat()
        val rightEdge = (bounds.width() - orbSizePx - margin).coerceAtLeast(margin)
        val flingThreshold = dp(520f)

        val projectedCenterX = params.x + orbSizePx / 2f + vx * 0.14f
        val targetX = when {
            vx >= flingThreshold -> rightEdge
            vx <= -flingThreshold -> margin
            projectedCenterX >= bounds.width() / 2f -> rightEdge
            else -> margin
        }

        val (minYInt, maxYInt) = orbVerticalBounds(bounds.height())
        val minY = minYInt.toFloat()
        val maxY = maxYInt.toFloat()
        val targetY = (params.y + vy * 0.18f).coerceIn(minY, maxY)

        snapCurX = params.x.toFloat()
        snapCurY = params.y.toFloat()
        snapTargetX = targetX
        snapTargetY = targetY
        snapVelX = vx.coerceIn(-dp(3600f), dp(3600f))
        snapVelY = vy.coerceIn(-dp(2800f), dp(2800f))
        snapLastNs = System.nanoTime()

        if (!snapRunning) {
            snapRunning = true
            root.postOnAnimation(snapFrameTick)
        }
    }

    private fun stepMorphSpring(
        pos: Float,
        vel: Float,
        target: Float,
        dtSec: Float,
        opening: Boolean,
    ): Pair<Float, Float> {
        val stiffness = if (opening) 380f else 460f
        val dampingRatio = if (opening) 0.84f else 0.96f
        val damping = 2f * dampingRatio * sqrt(stiffness)
        var p = pos
        var v = vel
        var remaining = dtSec
        while (remaining > 0f) {
            val step = remaining.coerceAtMost(0.012f)
            val accel = stiffness * (target - p) - damping * v
            v += accel * step
            p += v * step
            remaining -= step
        }
        return p.coerceIn(0f, 1.04f) to v
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWarmTapFeedback(view: View, pressedScale: Float = 0.93f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(pressedScale).scaleY(pressedScale).alpha(0.76f).setDuration(75L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(130L).start()
                }
            }
            false
        }
    }

    private fun makeSegItem(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(4f).toInt(), dp(5f).toInt(), dp(4f).toInt(), dp(5f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
            attachWarmTapFeedback(this, pressedScale = 0.94f)
        }

    private fun styleSegItem(view: TextView?, active: Boolean, activeColorHex: String) {
        view ?: return
        view.background = if (active) roundedBg(PAPER_WHITE.toColorInt(), dp(9f), HAIRLINE.toColorInt()) else null
        view.setTextColor((if (active) activeColorHex else INK_SUB).toColorInt())
        view.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun makeTextLink(label: String, colorHex: String, weight: Float = 0f, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(colorHex.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt())
            layoutParams = if (weight > 0f) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            setOnClickListener { onClick() }
            attachWarmTapFeedback(this, pressedScale = 0.92f)
        }

    private fun makeDotDivider(): TextView =
        TextView(context).apply {
            text = "·"
            setTextColor(HAIRLINE.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setPadding(dp(1f).toInt(), 0, dp(1f).toInt(), 0)
        }

    private fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) setStroke(dp(0.85f).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun syncTapSoundPool(enabled: Boolean) {
        if (!enabled) {
            releaseTapSoundPool()
            return
        }
        if (tapSoundPool != null) return
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val pool = SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(attrs)
                .build()
            tapSoundPool = pool
            tapSoundLoaded = false
            pendingPlayTapSound = false
            lastTapStreamId = 0
            pool.setOnLoadCompleteListener { sp, sampleId, status ->
                // SoundPool 回调运行在音频工作线程：全部切回主线程访问状态字段与 release/play，杜绝跨线程竞态
                mainHandler.post {
                    if (sp !== tapSoundPool || sampleId != tapSoundId) return@post
                    if (status == 0) {
                        tapSoundLoaded = true
                        if (pendingPlayTapSound) {
                            pendingPlayTapSound = false
                            if (tapSoundEnabled && expanded && isTapSoundAllowedNow()) {
                                playLoadedTapSound(sp, sampleId)
                            }
                        }
                    } else {
                        releaseTapSoundPool()
                    }
                }
            }
            tapSoundId = pool.load(context, R.raw.orb_tap_sfx, 1)
        }.onFailure {
            releaseTapSoundPool()
        }
    }

    private fun isTapSoundAllowedNow(): Boolean {
        if (latestSnapshot.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        return am.ringerMode == AudioManager.RINGER_MODE_NORMAL && am.mode == AudioManager.MODE_NORMAL
    }

    private fun playExpandTapSound() {
        if (!tapSoundEnabled || !isTapSoundAllowedNow()) return
        syncTapSoundPool(true)
        val pool = tapSoundPool ?: return
        if (tapSoundLoaded && tapSoundId != 0) {
            playLoadedTapSound(pool, tapSoundId)
        } else {
            pendingPlayTapSound = true
        }
    }

    private fun playLoadedTapSound(pool: SoundPool, soundId: Int) {
        runCatching {
            if (lastTapStreamId != 0) {
                pool.stop(lastTapStreamId)
            }
            lastTapStreamId = pool.play(soundId, 0.85f, 0.85f, 1, 0, 1.0f)
        }
    }

    private fun releaseTapSoundPool() {
        pendingPlayTapSound = false
        tapSoundLoaded = false
        tapSoundId = 0
        lastTapStreamId = 0
        val pool = tapSoundPool
        tapSoundPool = null
        if (pool != null) {
            runCatching { pool.setOnLoadCompleteListener(null) }
            runCatching { pool.release() }
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        screenInteractive = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenInteractive = false
                        orbView?.setPowerInteractive(false)
                        panelBody?.setPowerInteractive(false)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenInteractive = true
                        orbView?.setPowerInteractive(true)
                        panelBody?.setPowerInteractive(true)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            screenStateReceiver = receiver
        }
    }

    private fun unregisterScreenStateReceiver() {
        val receiver = screenStateReceiver ?: return
        screenStateReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun hapticTick(durationMs: Long) {
        runCatching {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE),
                attrs,
            )
        }
    }

    private fun formatSec(ms: Int): String =
        String.format(Locale.US, "%.1fs", ms.coerceAtLeast(0) / 1000f)

    private fun screenBounds(): Rect = wm.currentWindowMetrics.bounds

    private fun orbVerticalBounds(screenH: Int): Pair<Int, Int> {
        val isLandscape = screenH < dp(500f).toInt()
        val minY = if (isLandscape) dp(18f).toInt() else dp(48f).toInt()
        val bottomPad = if (isLandscape) dp(18f).toInt() else dp(56f).toInt()
        val maxY = (screenH - orbSizePx - bottomPad).coerceAtLeast(minY)
        return minY to maxY
    }

    /**
     * 屏幕边缘液态引力场（可在设置中实时开关）：
     * - 关闭时恒返回 `0f`，悬浮球保持 `10dp` 停靠距与 360° 饱满对称 5 瓣圆球；
     * - 开启时停靠距 `4dp`，返回有符号引力系数 `[-1.12, +1.12]`（负=左屏边吸引，正=右屏边吸引）；
     * - 停靠 `4dp` 时保持圆润明显的 `~0.82` 液态磁吸弧，拽离屏边时叠加表面张力拉扯，离开 `56dp` 引力区后 Q 弹回圆。
     */
    private fun computeEdgeGravityTarget(orbX: Int, screenW: Int, dragDeltaX: Int = 0): Float {
        if (!edgeGravityEnabled || screenW <= orbSizePx) return 0f
        val zonePx = dp(56f)
        val distLeft = orbX.coerceAtLeast(0).toFloat()
        val distRight = (screenW - orbSizePx - orbX).coerceAtLeast(0).toFloat()
        val nearLeft = distLeft <= distRight
        val minDist = if (nearLeft) distLeft else distRight
        val prox = (1f - (minDist / zonePx)).coerceIn(0f, 1f)
        if (prox <= 0f) return 0f

        var strength = 0.92f * prox.pow(1.5f)
        if (dragDeltaX != 0 && minDist in dp(2f)..dp(46f)) {
            val movingAwayPx = if (nearLeft) dragDeltaX.toFloat() else -dragDeltaX.toFloat()
            if (movingAwayPx > 0f) {
                val peelBoost = (movingAwayPx / dp(11f)).coerceIn(0f, 0.46f) *
                    (1f - minDist / dp(48f)).coerceIn(0f, 1f)
                strength = (strength + peelBoost).coerceAtMost(1.12f)
            }
        }
        return if (nearLeft) -strength else strength
    }

    private fun blendColorInt(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).roundToInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt()
        return Color.argb(a, r, g, b)
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    companion object {
        private const val PANEL_ACTIVE_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        private const val PANEL_INACTIVE_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        @Volatile
        private var cachedOrbLogo: Bitmap? = null

        internal fun easeMorph(t: Float, opening: Boolean): Float {
            val c = t.coerceIn(0f, 1f)
            return if (opening) 1f - (1f - c).pow(3) else c * c
        }

        /**
         * 悬浮球展开/收起中途反向时的视觉连续性换算（修复 R15/D02）：
         * 保持原有开合曲线与手感不变，仅将原曲线下的当前视觉值反算为新曲线起点，消除反向首帧跳变。
         */
        internal fun remapMorphForDirectionChange(t: Float, wasOpening: Boolean, nowOpening: Boolean): Float {
            val clamped = t.coerceIn(0f, 1f)
            if (wasOpening == nowOpening || clamped <= 0f || clamped >= 1f) return clamped
            val visual = easeMorph(clamped, opening = wasOpening).coerceIn(0f, 1f)
            return if (nowOpening) {
                (1.0 - Math.cbrt((1f - visual).toDouble())).toFloat().coerceIn(0f, 1f)
            } else {
                kotlin.math.sqrt(visual.toDouble()).toFloat().coerceIn(0f, 1f)
            }
        }

        /** 后台线程预解码悬浮球头像，避免 show() 时阻塞 UI 主线程导致启动动画掉帧。 */
        fun preloadLogo(context: Context): Bitmap? {
            cachedOrbLogo?.let { if (!it.isRecycled) return it }
            return synchronized(this) {
                cachedOrbLogo?.takeIf { !it.isRecycled } ?: runCatching {
                    val res = context.applicationContext.resources
                    val targetPx = 256
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeResource(res, R.drawable.voice_logo, opts)
                    var sample = 1
                    while (opts.outWidth / (sample * 2) >= targetPx && opts.outHeight / (sample * 2) >= targetPx) {
                        sample *= 2
                    }
                    val raw = BitmapFactory.decodeResource(
                        res,
                        R.drawable.voice_logo,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    ) ?: return@runCatching null
                    if (raw.width > targetPx * 2) {
                        val scaled = raw.scale(targetPx, targetPx)
                        if (scaled !== raw) raw.recycle()
                        scaled
                    } else {
                        raw
                    }
                }.getOrNull().also { cachedOrbLogo = it }
            }
        }

        private const val LONG_PRESS_HIDE_MS = 460L
        const val PAPER_WHITE = "#FFFFFCF7"
        const val PAPER_LINEN = "#EDE6DA"
        const val HAIRLINE = "#E2D9C9"
        const val TERRACOTTA = "#C85A32"
        const val TERRACOTTA_SOFT = "#F5E3DA"
        const val SAGE = "#4A7856"
        const val SAGE_SOFT = "#E7F0E9"
        const val OCHRE = "#B37B2C"
        const val RUST = "#B93D32"
        const val INK_MAIN = "#1F1C18"
        const val INK_SUB = "#6B6359"
        const val INK_FAINT = "#9E9589"
    }
}

/**
 * 顶层独立 5 瓣呼吸自转波浪圆球视图（终身固定 `64dp × 64dp`）：
 * - 外圈 5 瓣波浪顺时针柔和流转与振幅呼吸，内嵌头像持续逆时针自转；
 * - 静音或长按隐藏态自动停止 Choreographer 帧循环，零主线程空转耗电。
 */
private class WavyOrbView(
    context: Context,
    private val orbSizePx: Int,
) : View(context) {

    private val logoBitmap: Bitmap? = FloatingOverlayController.preloadLogo(context)
    private val outerWavePath = Path()
    private val imgMatrix = Matrix()
    private val progressRect = RectF()

    private var orbPressScale = 1f
    private var orbPressScaleTarget = 1f
    // 方案 A：同步面板展开进度（0=独立5瓣波浪球；1=平滑融进底层唯一波浪云的无波浪圆形头像）
    private var expandMorph = 0f
    private var expandMorphTarget = 0f
    private var expandMorphAnimating = false
    // 方案 A：屏幕边缘液态引力场（负=左屏边吸引，正=右屏边吸引，轻微欠阻尼果冻弹簧驱动）
    private var edgeGravity = 0f
    private var edgeGravityTarget = 0f
    private var edgeGravityVel = 0f
    private var wavePhaseRad = 0.0
    private var logoRotationDeg = 0f
    private var breathPhaseRad = 0.0
    private var lastFrameNs = 0L
    private var running = false
    private var loopScheduled = false
    private var windowVisible = true
    private var powerInteractive = true

    private var spinDurationMs = 8_200L
    private var breathPeriodMs = 2_500L
    private var breathStrength = 1.1f
    private var injectProgress = -1f
    private var rimColorInt = "#C85A32".toColorInt()

    private val shadowFarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#1030251C".toColorInt()
    }
    private val shadowNearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#1630251C".toColorInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#FAFFFDF9".toColorInt()
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
        color = "#C85A32".toColorInt()
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(2.8f)
        color = "#C85A32".toColorInt()
    }

    private fun needsFrameLoop(): Boolean =
        spinDurationMs > 0L ||
            (breathPeriodMs > 0L && breathStrength > 0f) ||
            abs(orbPressScale - orbPressScaleTarget) > 0.001f ||
            (expandMorphAnimating && abs(expandMorph - expandMorphTarget) > 0.002f) ||
            abs(edgeGravity - edgeGravityTarget) > 0.002f ||
            abs(edgeGravityVel) > 0.02f

    private fun scheduleLoopIfNeeded() {
        if (running && windowVisible && powerInteractive && isAttachedToWindow && !loopScheduled && needsFrameLoop()) {
            loopScheduled = true
            lastFrameNs = System.nanoTime()
            postOnAnimation(frameTick)
        }
    }

    fun setPowerInteractive(interactive: Boolean) {
        if (powerInteractive == interactive) return
        powerInteractive = interactive
        if (!interactive) {
            loopScheduled = false
            removeCallbacks(frameTick)
        } else {
            scheduleLoopIfNeeded()
        }
    }

    private val frameTick = object : Runnable {
        override fun run() {
            loopScheduled = false
            if (!running || !windowVisible || !powerInteractive || !isAttachedToWindow) return
            val now = System.nanoTime()
            val dtMs = ((now - lastFrameNs) / 1_000_000.0).coerceIn(1.0, 64.0)
            lastFrameNs = now

            var changed = false
            if (spinDurationMs > 0L) {
                val dRotDeg = 360.0 * dtMs / spinDurationMs
                logoRotationDeg = (((logoRotationDeg - dRotDeg) % 360.0) + 360.0).toFloat() % 360f
                val dPhase = 5.0 * 2.0 * PI * dtMs / spinDurationMs
                wavePhaseRad = ((wavePhaseRad - dPhase) % (2.0 * PI) + 2.0 * PI) % (2.0 * PI)
                changed = true
            }
            if (breathPeriodMs > 0L && breathStrength > 0f) {
                breathPhaseRad = (breathPhaseRad + (2.0 * PI * dtMs / breathPeriodMs)) % (2.0 * PI)
                changed = true
            }
            if (abs(orbPressScale - orbPressScaleTarget) > 0.001f) {
                val lerp = (1.0 - exp(-dtMs / 26.0)).toFloat().coerceIn(0.16f, 1f)
                orbPressScale += (orbPressScaleTarget - orbPressScale) * lerp
                if (abs(orbPressScale - orbPressScaleTarget) <= 0.002f) {
                    orbPressScale = orbPressScaleTarget
                }
                changed = true
            }
            if (expandMorphAnimating) {
                val diff = expandMorphTarget - expandMorph
                if (abs(diff) <= 0.004f) {
                    expandMorph = expandMorphTarget
                    expandMorphAnimating = false
                    changed = true
                } else {
                    val lerp = (1.0 - exp(-dtMs / 34.0)).toFloat().coerceIn(0.14f, 1f)
                    expandMorph += diff * lerp
                    changed = true
                }
            }
            if (abs(edgeGravity - edgeGravityTarget) > 0.002f || abs(edgeGravityVel) > 0.02f) {
                val dtSec = (dtMs / 1000.0).toFloat().coerceIn(0.001f, 0.032f)
                val stiffness = 195f
                val damping = 2f * 0.60f * sqrt(stiffness)
                val acc = stiffness * (edgeGravityTarget - edgeGravity) - damping * edgeGravityVel
                edgeGravityVel += acc * dtSec
                edgeGravity = (edgeGravity + edgeGravityVel * dtSec).coerceIn(-1.32f, 1.32f)
                if (abs(edgeGravity - edgeGravityTarget) <= 0.002f && abs(edgeGravityVel) <= 0.02f) {
                    edgeGravity = edgeGravityTarget
                    edgeGravityVel = 0f
                }
                changed = true
            }
            if (changed) invalidate()
            if (needsFrameLoop()) {
                loopScheduled = true
                postOnAnimation(this)
            }
        }
    }

    fun startAnimating() {
        running = true
        scheduleLoopIfNeeded()
    }

    fun stopAnimating() {
        running = false
        loopScheduled = false
        removeCallbacks(frameTick)
    }

    fun currentWavePhaseRad(): Double = wavePhaseRad

    fun setEdgeGravityTarget(target: Float) {
        val clamped = target.coerceIn(-1.2f, 1.2f)
        if (abs(edgeGravityTarget - clamped) > 0.001f) {
            edgeGravityTarget = clamped
            if (!running) {
                edgeGravity = clamped
                edgeGravityVel = 0f
            } else {
                scheduleLoopIfNeeded()
            }
            invalidate()
        }
    }

    fun setEdgeGravityImmediate(value: Float) {
        val clamped = value.coerceIn(-1.2f, 1.2f)
        edgeGravity = clamped
        edgeGravityTarget = clamped
        edgeGravityVel = 0f
        invalidate()
    }

    fun setExpandMorph(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        expandMorphAnimating = false
        expandMorphTarget = clamped
        if (abs(expandMorph - clamped) > 0.0005f) {
            expandMorph = clamped
            invalidate()
        }
    }

    fun animateExpandMorphTo(target: Float) {
        val clamped = target.coerceIn(0f, 1f)
        expandMorphTarget = clamped
        if (abs(expandMorph - clamped) <= 0.002f) {
            expandMorph = clamped
            expandMorphAnimating = false
            invalidate()
            return
        }
        expandMorphAnimating = true
        if (!running) {
            expandMorph = clamped
            expandMorphAnimating = false
        } else {
            scheduleLoopIfNeeded()
        }
        invalidate()
    }

    fun setOrbPressScale(scale: Float) {
        if (orbPressScaleTarget != scale) {
            orbPressScaleTarget = scale
            if (!running) {
                orbPressScale = scale
            } else {
                scheduleLoopIfNeeded()
            }
            invalidate()
        }
    }

    fun updateVisual(
        rimColor: Int,
        spinDurationMs: Long,
        breathPeriodMs: Long,
        breathStrength: Float,
        alphaVal: Float,
        injectProgress: Float,
    ) {
        var changed = false
        if (rimColorInt != rimColor) {
            rimColorInt = rimColor
            rimPaint.color = rimColor
            progressPaint.color = rimColor
            changed = true
        }
        if (this.alpha != alphaVal) {
            this.alpha = alphaVal
            changed = true
        }
        if (this.injectProgress != injectProgress) {
            this.injectProgress = injectProgress
            changed = true
        }
        this.spinDurationMs = spinDurationMs
        this.breathPeriodMs = breathPeriodMs
        this.breathStrength = breathStrength
        scheduleLoopIfNeeded()
        if (changed) invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        val vis = visibility == View.VISIBLE
        if (windowVisible == vis) return
        windowVisible = vis
        if (!vis) {
            loopScheduled = false
            removeCallbacks(frameTick)
        } else {
            scheduleLoopIfNeeded()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        windowVisible = windowVisibility == View.VISIBLE
        loopScheduled = false
        removeCallbacks(frameTick)
        scheduleLoopIfNeeded()
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val m = expandMorph.coerceIn(0f, 1f)
        val rawShell = (1f - (m / 0.30f)).coerceIn(0f, 1f)
        val shellVis = rawShell * rawShell * (3f - 2f * rawShell)
        val embedT = m * m * (3f - 2f * m)
        val g = edgeGravity * shellVis
        val absG = abs(g).coerceIn(0f, 1.20f)
        // 无引力时保持经典 5.5dp 留白饱满大圆；贴边产生引力时自然微收 1.1dp 腾出圆润拉伸余量，杜绝弧顶切平
        val pad = dp(5.5f) + dp(1.1f) * absG.coerceAtMost(1f)
        val baseRadius = (min(w, h) / 2f - pad).coerceAtLeast(dp(16f))
        val breathSin = if (breathPeriodMs > 0L) sin(breathPhaseRad).toFloat() else 0f
        val breath01 = (breathSin + 1f) * 0.5f
        val waveBreathFactor = if (breathStrength > 0f) {
            0.55f + (0.68f * breath01 * breathStrength.coerceAtMost(1.35f))
        } else {
            0.85f
        }
        val amp = (baseRadius * 0.060f * waveBreathFactor).coerceIn(dp(1.05f), baseRadius * 0.092f)
        val innerR = (baseRadius - amp).coerceAtLeast(dp(10f))

        // 展开时平滑收敛外波浪与外阴影，融进底层唯一波浪云：m >= 0.30 起为纯粹圆形头像（0 重叠波浪）
        val embeddedRadius = (orbSizePx * 0.352f).coerceAtLeast(dp(20f))
        val effectiveAmp = amp * shellVis
        val meanR = innerR + (embeddedRadius - innerR) * embedT
        val pullSign = if (g >= 0f) 1f else -1f
        val maxPullPx = dp(5.2f)
        val safeMargin = dp(1.4f)

        outerWavePath.reset()
        if (effectiveAmp > 0.05f || absG > 0.01f) {
            val steps = 96
            for (i in 0..steps) {
                val theta = (2.0 * PI * i) / steps
                val cosT = cos(theta).toFloat()
                val sinT = sin(theta).toFloat()
                val forward = (pullSign * cosT).coerceAtLeast(0f)
                val backward = (-pullSign * cosT).coerceAtLeast(0f)
                val lobe = if (absG > 0.005f && forward > 0f) forward.pow(1.9f) else 0f
                val pullPx = maxPullPx * absG * lobe
                val backRecedePx = dp(1.35f) * absG * (backward * backward)
                val pinchPx = dp(1.25f) * absG * (sinT * sinT)
                // 每瓣波浪转到屏边时顺势向外探出，保持圆润不压平
                val localAmp = effectiveAmp * (1f + 0.32f * lobe * absG.coerceAtMost(1f))
                val r = (meanR + localAmp * sin(5.0 * theta + wavePhaseRad).toFloat() + pullPx - backRecedePx - pinchPx) * orbPressScale
                val px = (cx + r * cosT).coerceIn(safeMargin, w - safeMargin)
                val py = (cy + r * sinT).coerceIn(safeMargin, h - safeMargin)
                if (i == 0) outerWavePath.moveTo(px, py) else outerWavePath.lineTo(px, py)
            }
            outerWavePath.close()
        } else {
            outerWavePath.addCircle(cx, cy, meanR * orbPressScale, Path.Direction.CW)
        }

        if (shellVis > 0.01f) {
            shadowFarPaint.alpha = (0x10 * shellVis).roundToInt()
            shadowNearPaint.alpha = (0x16 * shellVis).roundToInt()
            canvas.save()
            canvas.translate(0f, dp(3.0f))
            canvas.drawPath(outerWavePath, shadowFarPaint)
            canvas.translate(0f, -dp(1.6f))
            canvas.drawPath(outerWavePath, shadowNearPaint)
            canvas.restore()
        }
        canvas.drawPath(outerWavePath, fillPaint)

        val bmp = logoBitmap
        if (bmp != null) {
            canvas.save()
            canvas.clipPath(outerWavePath)
            val logoShiftX = g.coerceIn(-1.12f, 1.12f) * dp(1.4f)
            if (abs(logoShiftX) > 0.05f) {
                canvas.translate(logoShiftX, 0f)
            }
            canvas.rotate(logoRotationDeg, cx, cy)
            val pullCoverPx = dp(3.6f) * absG
            val diameter = ((meanR + effectiveAmp) * orbPressScale * 2.08f + pullCoverPx).coerceAtLeast(1f)
            val scale = diameter / min(bmp.width, bmp.height).toFloat()
            imgMatrix.reset()
            imgMatrix.postScale(scale, scale)
            imgMatrix.postTranslate(
                cx - (bmp.width * scale) / 2f,
                cy - (bmp.height * scale) / 2f,
            )
            canvas.drawBitmap(bmp, imgMatrix, bitmapPaint)
            canvas.restore()
        }

        // 收起态：2.0dp 状态主色波浪边；展开态：1.25dp 柔暖细内圆环，将唯一波浪描边让位给底层云轮廓
        rimPaint.strokeWidth = dp(2.0f - 0.75f * embedT)
        rimPaint.color = if (embedT <= 0.005f) {
            rimColorInt
        } else {
            blendOrbColor(rimColorInt, "#E2D9C9".toColorInt(), 0.58f * embedT)
        }
        canvas.drawPath(outerWavePath, rimPaint)

        if (injectProgress in 0f..1f) {
            val r = (meanR + effectiveAmp) + dp(2.4f)
            progressRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(progressRect, -90f, 360f * injectProgress, false, progressPaint)
        }
    }

    private fun blendOrbColor(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).roundToInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt()
        return Color.argb(a, r, g, b)
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}

/**
 * 中层独立暖棉纸波浪云面板容器（位于 `orbWindow` 之下）：
 * - 在固定透明画布内部纯 GPU 120Hz 延展/收起波浪云胶囊与音色/语种抽屉；
 * - 绝不触碰顶层圆球窗口，圆球 0.00px 稳如泰山。
 */
private class WavyPanelLayout(
    context: Context,
    private val orbSizePx: Int,
    private val expandedBarHeightPx: Int,
    initialDrawerHeightPx: Int,
) : FrameLayout(context) {

    var expandToLeft: Boolean = false
    var expandUpward: Boolean = false
    var drawerHeightPx: Int = initialDrawerHeightPx

    private val panelWavePath = Path()
    private var morphX = 0f
    private var morphY = 0f
    private var wavePhaseRad = 0.0
    private var lastFrameNs = 0L
    private var spinDurationMs = 8_200L
    private var running = false
    private var loopScheduled = false
    private var windowVisible = true
    private var powerInteractive = true

    private val shadowFarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#1030251C".toColorInt()
    }
    private val shadowNearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#1630251C".toColorInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#FAFFFDF9".toColorInt()
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.85f)
        color = "#C85A32".toColorInt()
    }
    private var baseRimColor = "#C85A32".toColorInt()

    private fun schedulePanelLoopIfNeeded() {
        if (running && windowVisible && powerInteractive && isAttachedToWindow && !loopScheduled && spinDurationMs > 0L) {
            loopScheduled = true
            lastFrameNs = System.nanoTime()
            postOnAnimation(frameTick)
        }
    }

    fun setPowerInteractive(interactive: Boolean) {
        if (powerInteractive == interactive) return
        powerInteractive = interactive
        if (!interactive) {
            loopScheduled = false
            removeCallbacks(frameTick)
        } else {
            schedulePanelLoopIfNeeded()
        }
    }

    private val frameTick = object : Runnable {
        override fun run() {
            loopScheduled = false
            if (!running || !windowVisible || !powerInteractive || !isAttachedToWindow || spinDurationMs <= 0L) return
            val now = System.nanoTime()
            val dtMs = ((now - lastFrameNs) / 1_000_000.0).coerceIn(1.0, 64.0)
            lastFrameNs = now
            val dPhase = (5.0 * 2.0 * PI * dtMs / spinDurationMs) * 0.42
            wavePhaseRad = ((wavePhaseRad - dPhase) % (2.0 * PI) + 2.0 * PI) % (2.0 * PI)
            invalidate()
            loopScheduled = true
            postOnAnimation(this)
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
    }

    fun startAnimating() {
        running = true
        schedulePanelLoopIfNeeded()
    }

    fun stopAnimating() {
        running = false
        loopScheduled = false
        removeCallbacks(frameTick)
    }

    fun syncWavePhase(phaseRad: Double) {
        wavePhaseRad = ((phaseRad % (2.0 * PI)) + 2.0 * PI) % (2.0 * PI)
    }

    fun updateAccentColor(rimColor: Int, spinMs: Long) {
        spinDurationMs = spinMs
        val nextColor = blendColor(rimColor, "#D8CCBA".toColorInt(), 0.30f)
        val colorChanged = baseRimColor != nextColor
        baseRimColor = nextColor
        rimPaint.color = nextColor
        schedulePanelLoopIfNeeded()
        if (colorChanged) invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        val vis = visibility == View.VISIBLE
        if (windowVisible == vis) return
        windowVisible = vis
        if (!vis) {
            loopScheduled = false
            removeCallbacks(frameTick)
        } else {
            schedulePanelLoopIfNeeded()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        windowVisible = windowVisibility == View.VISIBLE
        loopScheduled = false
        removeCallbacks(frameTick)
        schedulePanelLoopIfNeeded()
    }

    fun setMorphFractions(mx: Float, my: Float) {
        val cx = mx.coerceIn(0f, 1f)
        val cy = my.coerceIn(0f, 1f)
        if (morphX != cx || morphY != cy) {
            morphX = cx
            morphY = cy
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val expandedMax = maxOf(morphX, morphY)
        if (w <= 0f || h <= 0f || expandedMax <= 0.005f) return

        val pad = dp(5.5f)
        val curW = orbSizePx + (w - orbSizePx) * morphX
        val curBarH = orbSizePx + (expandedBarHeightPx - orbSizePx) * morphX
        val curDrawerH = drawerHeightPx * morphY

        val left: Float
        val right: Float
        if (expandToLeft) {
            right = w - pad
            left = (w - curW + pad).coerceAtMost(right - dp(24f))
        } else {
            left = pad
            right = (curW - pad).coerceAtLeast(left + dp(24f))
        }

        val top: Float
        val bottom: Float
        if (expandUpward) {
            val barCenterY = h - expandedBarHeightPx / 2f
            bottom = barCenterY + curBarH / 2f - pad
            top = (barCenterY - curBarH / 2f - curDrawerH + pad).coerceAtMost(bottom - dp(24f))
        } else {
            val barCenterY = expandedBarHeightPx / 2f
            top = barCenterY - curBarH / 2f + pad
            bottom = (barCenterY + curBarH / 2f + curDrawerH - pad).coerceAtLeast(top + dp(24f))
        }

        val boxW = right - left
        val boxH = bottom - top
        val cornerR = min(min(boxW, boxH) / 2f, dp(30f))
        val waveAmp = dp(1.9f)

        buildWavyCloudPath(
            outPath = panelWavePath,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            cornerRadius = cornerR,
            waveAmp = waveAmp,
            expandedFactor = expandedMax,
            phaseRad = wavePhaseRad,
        )

        // 起手 0..0.14 柔和淡入，与顶层圆球波浪收敛无缝交接
        val cloudAlpha = (expandedMax / 0.14f).coerceIn(0f, 1f)
        shadowFarPaint.alpha = (0x10 * cloudAlpha).roundToInt()
        shadowNearPaint.alpha = (0x16 * cloudAlpha).roundToInt()
        fillPaint.alpha = (0xFA * cloudAlpha).roundToInt()
        rimPaint.color = baseRimColor
        rimPaint.alpha = (Color.alpha(baseRimColor) * cloudAlpha).roundToInt()

        canvas.save()
        canvas.translate(0f, dp(3.0f))
        canvas.drawPath(panelWavePath, shadowFarPaint)
        canvas.translate(0f, -dp(1.6f))
        canvas.drawPath(panelWavePath, shadowNearPaint)
        canvas.restore()
        canvas.drawPath(panelWavePath, fillPaint)

        val activelyMorphing = (morphX > 0.01f && morphX < 0.99f) || (morphY > 0.01f && morphY < 0.99f)
        if (activelyMorphing) {
            canvas.save()
            canvas.clipPath(panelWavePath)
            super.dispatchDraw(canvas)
            canvas.restore()
        } else {
            super.dispatchDraw(canvas)
        }

        canvas.drawPath(panelWavePath, rimPaint)
    }

    private fun buildWavyCloudPath(
        outPath: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadius: Float,
        waveAmp: Float,
        expandedFactor: Float,
        phaseRad: Double,
    ) {
        outPath.reset()
        val insetLeft = left + waveAmp
        val insetTop = top + waveAmp
        val insetRight = (right - waveAmp).coerceAtLeast(insetLeft + 2f)
        val insetBottom = (bottom - waveAmp).coerceAtLeast(insetTop + 2f)
        val r = min(cornerRadius - waveAmp, min(insetRight - insetLeft, insetBottom - insetTop) / 2f).coerceAtLeast(1f)

        val topLen = (insetRight - insetLeft - 2f * r).coerceAtLeast(0f)
        val rightLen = (insetBottom - insetTop - 2f * r).coerceAtLeast(0f)
        val arcLen = (0.5 * PI * r).toFloat()
        val perim = (2f * topLen + 2f * rightLen + 4f * arcLen).coerceAtLeast(1f)

        val s1 = topLen
        val s2 = s1 + arcLen
        val s3 = s2 + rightLen
        val s4 = s3 + arcLen
        val s5 = s4 + topLen
        val s6 = s5 + arcLen
        val s7 = s6 + rightLen

        val steps = 112
        for (i in 0..steps) {
            val s = (perim * i) / steps
            val bx: Float
            val by: Float
            val nx: Float
            val ny: Float
            when {
                s < s1 && topLen > 0f -> {
                    bx = insetLeft + r + s
                    by = insetTop
                    nx = 0f
                    ny = -1f
                }
                s < s2 -> {
                    val a = -PI / 2.0 + ((s - s1) / arcLen) * (PI / 2.0)
                    nx = cos(a).toFloat()
                    ny = sin(a).toFloat()
                    bx = insetRight - r + r * nx
                    by = insetTop + r + r * ny
                }
                s < s3 && rightLen > 0f -> {
                    bx = insetRight
                    by = insetTop + r + (s - s2)
                    nx = 1f
                    ny = 0f
                }
                s < s4 -> {
                    val a = ((s - s3) / arcLen) * (PI / 2.0)
                    nx = cos(a).toFloat()
                    ny = sin(a).toFloat()
                    bx = insetRight - r + r * nx
                    by = insetBottom - r + r * ny
                }
                s < s5 && topLen > 0f -> {
                    bx = insetRight - r - (s - s4)
                    by = insetBottom
                    nx = 0f
                    ny = 1f
                }
                s < s6 -> {
                    val a = PI / 2.0 + ((s - s5) / arcLen) * (PI / 2.0)
                    nx = cos(a).toFloat()
                    ny = sin(a).toFloat()
                    bx = insetLeft + r + r * nx
                    by = insetBottom - r + r * ny
                }
                s < s7 && rightLen > 0f -> {
                    bx = insetLeft
                    by = insetBottom - r - (s - s6)
                    nx = -1f
                    ny = 0f
                }
                else -> {
                    val a = PI + ((s - s7) / arcLen).coerceIn(0f, 1f) * (PI / 2.0)
                    nx = cos(a).toFloat()
                    ny = sin(a).toFloat()
                    bx = insetLeft + r + r * nx
                    by = insetTop + r + r * ny
                }
            }

            val u = (2.0 * PI * i) / steps
            val w5 = sin(5.0 * u + phaseRad).toFloat()
            val w15 = sin(15.0 * u + phaseRad * 3.0).toFloat()
            val wave = waveAmp * ((1f - 0.45f * expandedFactor) * w5 + (0.55f * expandedFactor) * w15)
            val px = bx + nx * wave
            val py = by + ny * wave
            if (i == 0) outPath.moveTo(px, py) else outPath.lineTo(px, py)
        }
        outPath.close()
    }

    private fun blendColor(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).roundToInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt()
        return Color.argb(a, r, g, b)
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}

/**
 * 长按隐藏贴边后的极简暖棉纸微边（仅露 `18dp × 50dp` 的柔和半胶囊 + 陶土呼吸指示线），轻点立刻弹出波浪圆球。
 */
private class EdgeDockPeekView(context: Context) : View(context) {
    var dockedOnRight: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val rect = RectF()
    private val path = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = "#EEFFFDF9".toColorInt()
        setShadowLayer(8f, 0f, 2f, "#2E30251C".toColorInt())
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = "#E2D9C9".toColorInt()
    }

    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(2.4f)
        color = "#C85A32".toColorInt()
    }

    fun setAccentColor(color: Int) {
        if (gripPaint.color != color) {
            gripPaint.color = color
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padV = dp(3f)
        val r = dp(12f)
        val radii = if (dockedOnRight) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        rect.set(
            if (dockedOnRight) dp(2f) else 0f,
            padV,
            if (dockedOnRight) w else w - dp(2f),
            h - padV,
        )
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)

        canvas.drawPath(path, bgPaint)
        canvas.drawPath(path, borderPaint)

        val gx = if (dockedOnRight) w * 0.56f else w * 0.44f
        canvas.drawLine(gx, h * 0.32f, gx, h * 0.68f, gripPaint)
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
