package com.phantomvoice.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.RuntimeSnapshot
import kotlin.math.hypot

/**
 * 听对方双语悬浮字幕条：
 * - Warm Minimalism 半透明暖纸胶囊（不挡游戏摇杆与聊天界面），默认开启 `FLAG_NOT_TOUCHABLE` 完全点击穿透；
 * - 解锁拖动（`subtitleOverlayTouchLocked == false`）时转为可拖拽模式（陶土金边框 + 轻提示），松手记忆纵坐标，轻点一键重新锁定；
 * - 静默 10 秒后自动淡出，避免无对话时占据视野；有新字幕立即柔顺淡入。
 */
class SubtitleOverlayController(
    private val context: Context,
    private val onRequestLock: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var rootView: LinearLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var headerText: TextView? = null
    private var sourceText: TextView? = null
    private var translatedText: TextView? = null
    private var bgDrawable: GradientDrawable? = null

    private var shown = false
    private var isTouchLocked = true
    private var lastSubtitleFingerprint = ""
    private var lastPrimaryText = ""

    private val autoFadeRunnable = Runnable {
        if (isTouchLocked && shown) {
            rootView?.animate()?.alpha(0f)?.setDuration(260L)?.start()
        }
    }

    fun update(snapshot: RuntimeSnapshot) {
        val epoch = hideEpoch.get()
        mainHandler.post {
            if (hideEpoch.get() != epoch) return@post
            updateOnMain(snapshot)
        }
    }

    fun hide() {
        hideEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideOnMain()
        } else {
            mainHandler.post { hideOnMain() }
        }
    }

    /** 响应横竖屏切换 / 折叠屏尺寸变化：自动更新字幕最大宽度并钳位纵坐标防止掉出屏幕。 */
    fun onConfigurationChanged() {
        val epoch = hideEpoch.get()
        mainHandler.post {
            if (hideEpoch.get() != epoch) return@post
            val root = rootView ?: return@post
            val params = rootParams ?: return@post
            if (!shown) return@post
            val bounds = screenBounds()
            if (bounds.width() <= 0 || bounds.height() <= 0) return@post
            val maxTextW = computeMaxTextWidthPx(bounds)
            headerText?.maxWidth = maxTextW
            sourceText?.maxWidth = maxTextW
            translatedText?.maxWidth = maxTextW
            params.width = WindowManager.LayoutParams.WRAP_CONTENT
            params.y = clampSubtitleY(bounds, loadSavedSubtitleY(bounds))
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private fun updateOnMain(snapshot: RuntimeSnapshot) {
        val shouldExist = snapshot.runState == EngineRunState.RUNNING &&
            snapshot.sceneMode == SceneMode.TRANSLATE &&
            snapshot.remoteListenEnabled &&
            snapshot.remoteSubtitleOverlayEnabled &&
            Settings.canDrawOverlays(context)

        if (!shouldExist) {
            hideOnMain()
            return
        }

        if (!shown) {
            showOnMain()
        }
        val root = rootView ?: return
        val params = rootParams ?: return

        val locked = snapshot.subtitleOverlayTouchLocked
        val wasLockedBefore = isTouchLocked
        if (locked != isTouchLocked) {
            isTouchLocked = locked
            applyTouchLockState(params, locked)
            runCatching { wm.updateViewLayout(root, params) }
        }

        // 锁定态隐藏顶栏眉标节省近 1/3 高度，仅解锁拖动时显示轻提示
        headerText?.visibility = if (locked) View.GONE else View.VISIBLE
        if (!locked) {
            headerText?.text = "拖动调整 · 轻点锁定"
            headerText?.setTextColor(TERRACOTTA)
        }

        val src = snapshot.remoteSourceSubtitle.trim()
        val tr = snapshot.remoteTranslatedSubtitle.trim()
        val err = snapshot.remoteLastError.trim()

        val display = resolveSubtitleDisplay(
            src = src,
            tr = tr,
            err = err,
            locked = locked,
        )
        sourceText?.visibility = if (!display.isError && src.isNotEmpty()) View.VISIBLE else View.GONE
        sourceText?.text = if (display.isError) "" else src

        val trView = translatedText
        if (trView != null) {
            val prevText = lastPrimaryText
            val nextText = display.primaryText
            val changed = nextText != prevText
            lastPrimaryText = nextText
            trView.text = nextText
            trView.setTextColor(if (display.isError) DANGER else INK_MAIN)
            // 仅在切换新句子时柔和淡入；同一句流式逐字增量延伸时保持稳定零频闪
            val isIncrementalGrowth = prevText.isNotEmpty() &&
                nextText.length >= prevText.length &&
                nextText.startsWith(prevText.take(minOf(4, prevText.length)))
            if (changed && shown && prevText.isNotEmpty() && !isIncrementalGrowth) {
                trView.animate().cancel()
                trView.alpha = 0.60f
                trView.animate().alpha(1f).setDuration(130L).start()
            }
        }

        val hasContent = src.isNotEmpty() || tr.isNotEmpty() || err.isNotEmpty()
        // 仅以真实文本、错误与字幕事件序号构成指纹，移出 remoteListeningActive 防止 BGM/杂音误唤醒已淡出的旧字幕
        val fingerprint = "$src|$tr|$err|${snapshot.remoteSubtitleEventSeq}"
        val justLocked = locked && !wasLockedBefore
        if (!locked) {
            mainHandler.removeCallbacks(autoFadeRunnable)
            root.animate().cancel()
            root.alpha = 1f
        } else if (hasContent) {
            // 仅在真正有新字幕/错误/事件序号变化或刚重新锁定时才淡入并重置 10s 倒计时，
            // 绝不因无关遥测或非语音杂音唤醒已淡出字幕（修复 D01）！
            if (fingerprint != lastSubtitleFingerprint || justLocked) {
                lastSubtitleFingerprint = fingerprint
                root.animate().cancel()
                root.animate().alpha(1f).setDuration(180L).start()
                mainHandler.removeCallbacks(autoFadeRunnable)
                mainHandler.postDelayed(autoFadeRunnable, AUTO_FADE_MS)
            }
        } else {
            // 刚打开尚未收到语音：短暂轻提示 3.5 秒后自动淡隐，保持屏幕干净
            if (lastSubtitleFingerprint.isEmpty() || justLocked) {
                lastSubtitleFingerprint = "__standby__"
                root.animate().cancel()
                root.animate().alpha(0.88f).setDuration(180L).start()
                mainHandler.removeCallbacks(autoFadeRunnable)
                mainHandler.postDelayed(autoFadeRunnable, 3_500L)
            }
        }
    }

    private fun showOnMain() {
        if (shown) return
        val bounds = screenBounds()
        val savedY = loadSavedSubtitleY(bounds)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12f)
            setColor(SURFACE_BG)
            setStroke(dpInt(0.9f), BORDER_NORMAL)
        }
        bgDrawable = bg

        val maxTextW = computeMaxTextWidthPx(bounds)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = bg
            alpha = 0f
            setPadding(dpInt(11f), dpInt(6f), dpInt(11f), dpInt(7f))
            elevation = dp(2.5f)
        }

        val header = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(TERRACOTTA)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            maxWidth = maxTextW
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dpInt(2f))
            visibility = View.GONE
        }
        val srcTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(INK_SUB)
            gravity = Gravity.CENTER_HORIZONTAL
            isSingleLine = true
            maxWidth = maxTextW
            ellipsize = TextUtils.TruncateAt.START
            setPadding(0, 0, 0, dpInt(1f))
            visibility = View.GONE
        }
        val trTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(INK_MAIN)
            gravity = Gravity.CENTER_HORIZONTAL
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 3
            maxWidth = maxTextW
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1.5f), 1f)
        }

        container.addView(header)
        container.addView(srcTv)
        container.addView(trTv)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            LOCKED_FLAGS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = 0
            y = clampSubtitleY(bounds, savedY)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startY = 0
        var dragged = false
        val touchSlop = dp(6f)

        container.setOnTouchListener { _, event ->
            if (isTouchLocked) {
                if (dragged) {
                    dragged = false
                    saveSubtitleY(screenBounds(), params.y)
                }
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragged = true
                    }
                    if (dragged) {
                        params.y = clampSubtitleY(screenBounds(), startY + dy.toInt())
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragged) {
                        dragged = false
                        saveSubtitleY(screenBounds(), params.y)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        onRequestLock()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(container, params)
            rootView = container
            rootParams = params
            headerText = header
            sourceText = srcTv
            translatedText = trTv
            shown = true
            isTouchLocked = true
            lastSubtitleFingerprint = ""
        }
    }

    private fun applyTouchLockState(params: WindowManager.LayoutParams, locked: Boolean) {
        params.flags = if (locked) LOCKED_FLAGS else UNLOCKED_FLAGS
        bgDrawable?.setStroke(
            dpInt(if (locked) 1f else 1.5f),
            if (locked) BORDER_NORMAL else TERRACOTTA,
        )
    }

    private fun hideOnMain() {
        mainHandler.removeCallbacks(autoFadeRunnable)
        val view = rootView
        translatedText?.animate()?.cancel()
        view?.animate()?.cancel()
        rootView = null
        rootParams = null
        headerText = null
        sourceText = null
        translatedText = null
        bgDrawable = null
        shown = false
        lastSubtitleFingerprint = ""
        lastPrimaryText = ""
        if (view != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun screenBounds(): Rect = wm.currentWindowMetrics.bounds

    private fun clampSubtitleY(bounds: Rect, yPx: Int): Int {
        val topInset = runCatching {
            wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        }.getOrDefault(dpInt(28f))
        val minY = maxOf(dpInt(12f), topInset + dpInt(4f))
        val estH = maxOf(rootView?.height ?: 0, dpInt(108f))
        val byHeight = (bounds.height() - estH - dpInt(16f)).coerceAtLeast(minY)
        val maxY = minOf((bounds.height() * 0.82f).toInt(), byHeight).coerceAtLeast(minY)
        return yPx.coerceIn(minY, maxY)
    }

    private fun subtitleYKey(bounds: Rect): String =
        if (bounds.width() > bounds.height()) KEY_SUBTITLE_Y_LANDSCAPE else KEY_SUBTITLE_Y_PORTRAIT

    private fun loadSavedSubtitleY(bounds: Rect): Int {
        val key = subtitleYKey(bounds)
        val defaultY = (bounds.height() * if (bounds.width() > bounds.height()) 0.09f else 0.14f)
            .toInt()
            .coerceAtLeast(dpInt(28f))
        if (prefs.contains(key)) {
            return prefs.getInt(key, defaultY)
        }
        return if (bounds.width() <= bounds.height() && prefs.contains(KEY_SUBTITLE_Y)) {
            prefs.getInt(KEY_SUBTITLE_Y, defaultY)
        } else {
            defaultY
        }
    }

    private fun saveSubtitleY(bounds: Rect, yPx: Int) {
        prefs.edit().putInt(subtitleYKey(bounds), yPx).apply()
    }

    private fun computeMaxTextWidthPx(bounds: Rect): Int {
        val outerMax = minOf((bounds.width() * 0.76f).toInt(), dpInt(320f))
        return (outerMax - dpInt(22f)).coerceAtLeast(dpInt(140f))
    }

    private fun dp(v: Float): Float = v * context.resources.displayMetrics.density
    private fun dpInt(v: Float): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    internal data class SubtitleDisplay(
        val primaryText: String,
        val isError: Boolean,
    )

    companion object {
        private const val PREFS_NAME = "phantomvoice_subtitle_overlay"
        private const val KEY_SUBTITLE_Y = "subtitle_y_px"
        private const val KEY_SUBTITLE_Y_PORTRAIT = "subtitle_y_portrait_px"
        private const val KEY_SUBTITLE_Y_LANDSCAPE = "subtitle_y_landscape_px"
        private const val AUTO_FADE_MS = 10_000L

        /**
         * 计算悬浮字幕主文案与错误态优先级（修复 D01）：
         * 只要存在未清除的新错误，必须优先展示错误，不被上一回合残留译文遮挡。
         */
        internal fun resolveSubtitleDisplay(
            src: String,
            tr: String,
            err: String,
            locked: Boolean,
        ): SubtitleDisplay = when {
            err.isNotEmpty() -> SubtitleDisplay(primaryText = err, isError = true)
            tr.isNotEmpty() -> SubtitleDisplay(primaryText = tr, isError = false)
            !locked -> SubtitleDisplay(primaryText = "对方说话后将在此实时显示双语字幕", isError = false)
            src.isNotEmpty() -> SubtitleDisplay(primaryText = "正在翻译…", isError = false)
            else -> SubtitleDisplay(primaryText = "等待对方发言…", isError = false)
        }

        private const val LOCKED_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        private const val UNLOCKED_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        private val SURFACE_BG = Color.parseColor("#DDFDF9F3")
        private val BORDER_NORMAL = Color.parseColor("#BFD9CCBA")
        private val TERRACOTTA = Color.parseColor("#C86438")
        private val INK_MAIN = Color.parseColor("#241F1A")
        private val INK_SUB = Color.parseColor("#6E655C")
        private val DANGER = Color.parseColor("#B94A39")
    }
}
