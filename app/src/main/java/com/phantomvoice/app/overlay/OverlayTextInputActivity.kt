package com.phantomvoice.app.overlay

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.service.RuntimeSnapshot
import com.phantomvoice.app.service.VoiceChangerService
import com.phantomvoice.app.translation.TranslationLanguages
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max
import kotlin.math.min

/**
 * 悬浮球与主页共用的「文字合成」透明暖纸多行输入浮卡：
 * - 独立 `taskAffinity` + `excludeFromRecents`，拉起时绝不切出主 App，底层界面保持清晰可见；
 * - 显式禁用横屏输入法全屏抽取模式（`IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN`），并自适应横竖屏紧凑尺寸与挖孔安全区；
 * - 内置实时自动草稿记忆：误触外部收起、点「收起」或按返回键均完整保留已输入内容，仅在主动点「清空」或提交「合成变声」后清空；
 * - 内置豆包 3.0 情感标签快插条（`[轻笑]` `[叹气]` `[耳语]` `[开心]` `[委屈]` `[惊讶]`），一键插入光标位置；
 * - 120Hz `WindowInsetsAnimationCompat` 逐帧同步软键盘顶起与落回，且 100% 原生支持多行选区水滴拖动与系统复制/剪切/粘贴菜单。
 */
class OverlayTextInputActivity : ComponentActivity() {

    private lateinit var rootView: FrameLayout
    private lateinit var cardContainer: LinearLayout
    private lateinit var headerRowView: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var editText: EditText
    private lateinit var emotionTagStrip: HorizontalScrollView
    private lateinit var charCountView: TextView
    private lateinit var pasteBtn: TextView
    private lateinit var clearBtnView: TextView
    private lateinit var synthBtn: TextView

    private var engineRunning = true
    private var currentSceneMode = SceneMode.RECORD_SEND
    private var currentVoiceMode = VoiceMode.AI_CHANGE
    private var voiceNameLabel = "豆包 3.0"
    private var defaultTitle = "文字合成"
    private var translateTargetLabel = ""
    private var showingTransientError = false
    private var dismissing = false
    private var submitting = false
    private var activeSubmitToken = ""
    private var submitJob: kotlinx.coroutines.Job? = null
    private var statusTopPx = 0
    private var navBottomPx = 0
    private var cutoutLeftPx = 0
    private var cutoutRightPx = 0
    private var lastImeBottomPx = 0
    private var lastMetricsSig = ""
    private var imeAnimating = false
    private var entranceDone = false
    private val resetPasteLabelRunnable = Runnable {
        if (::pasteBtn.isInitialized) {
            pasteBtn.text = "粘贴"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    dismissSmoothly()
                }
            },
        )

        voiceNameLabel = intent.getStringExtra(EXTRA_VOICE_NAME).orEmpty().ifBlank { "豆包 3.0" }
        val initialText = intent.getStringExtra(EXTRA_INITIAL_TEXT).orEmpty()
        translateTargetLabel = intent.getStringExtra(EXTRA_TRANSLATE_TARGET_LABEL).orEmpty().trim()
        engineRunning = intent.getBooleanExtra(EXTRA_ENGINE_RUNNING, true)
        defaultTitle = buildDefaultTitle()

        // 优先恢复未提交的自动草稿，防止误触收起导致已输入文字丢失
        val restoredText = savedDraft.ifEmpty { initialText }

        val root = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { dismissSmoothly() }
        }
        rootView = root

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(PAPER_WHITE.toColorInt(), dp(22f), HAIRLINE.toColorInt())
            elevation = dp(14f)
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            )
        }
        cardContainer = card

        // 1. 顶部编辑风眉标行：陶土圆点 + 标题 + 字数统计 + 收起
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        headerRowView = headerRow

        val accentDot = View(this).apply {
            val sz = dp(7f).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = dp(8f).toInt() }
            background = roundedBg(TERRACOTTA.toColorInt(), dp(3.5f))
        }

        val titleTv = TextView(this).apply {
            text = defaultTitle
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = titleTv

        val countTv = TextView(this).apply {
            text = "${restoredText.length} 字"
            setTextColor(INK_FAINT.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, 0, dp(10f).toInt(), 0)
        }
        charCountView = countTv

        val closeBtn = TextView(this).apply {
            text = "收起"
            setTextColor(INK_SUB.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(12f))
            setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt())
            setOnClickListener { dismissSmoothly() }
        }

        headerRow.addView(accentDot)
        headerRow.addView(titleTv)
        headerRow.addView(countTv)
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        // 2. 多行原生可自由选区/拖动水滴/弹出复制剪切粘贴的暖纸输入框（横屏强制禁止输入法全屏白框模式）
        val input = EditText(this).apply {
            hint = if (translateTargetLabel.isNotBlank()) {
                "输入文字，将自动译为${translateTargetLabel}并变声…"
            } else {
                "输入要变声的文字…"
            }
            setHintTextColor(INK_FAINT.toColorInt())
            setTextColor(INK_MAIN.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(dp(4f), 1.0f)
            gravity = Gravity.TOP or Gravity.START
            isSingleLine = false
            isVerticalScrollBarEnabled = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            background = roundedBg(PAPER_BG.toColorInt(), dp(14f), HAIRLINE.toColorInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )

            if (restoredText.isNotEmpty()) {
                setText(restoredText)
                setSelection(restoredText.length)
            }
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val content = s?.toString().orEmpty()
                        savedDraft = content
                        charCountView.text = "${content.length} 字"
                        if (showingTransientError || titleView.text != defaultTitle) {
                            showingTransientError = false
                            titleView.text = defaultTitle
                            titleView.setTextColor(INK_MAIN.toColorInt())
                        }
                    }
                },
            )
        }
        editText = input
        card.addView(input)

        // 2.5 豆包 3.0 行内情感标签极简快插条（点一下直接插入光标处）
        val tagScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10f).toInt()
            }
        }
        val tagRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        EMOTION_TAGS.forEachIndexed { idx, tag ->
            val chip = TextView(this).apply {
                text = tag
                setTextColor(INK_SUB.toColorInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                background = roundedBg(PAPER_BG.toColorInt(), dp(11f), HAIRLINE.toColorInt())
                setPadding(dp(9f).toInt(), dp(4f).toInt(), dp(9f).toInt(), dp(4f).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (idx > 0) leftMargin = dp(6f).toInt()
                }
                setOnClickListener { insertAtCursor(tag) }
            }
            tagRow.addView(chip)
        }
        tagScroll.addView(tagRow)
        emotionTagStrip = tagScroll
        card.addView(tagScroll)

        // 3. 底部快捷操作条：粘贴 · 清空  |  陶土橙「合成变声」主胶囊
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val paste = TextView(this).apply {
            text = "粘贴"
            setTextColor(TERRACOTTA.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = roundedBg(TERRACOTTA_SOFT.toColorInt(), dp(14f))
            setPadding(dp(12f).toInt(), dp(7f).toInt(), dp(12f).toInt(), dp(7f).toInt())
            setOnClickListener { pasteClipboard() }
        }
        pasteBtn = paste

        val clearBtn = TextView(this).apply {
            text = "清空"
            setTextColor(INK_SUB.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg(PAPER_LINEN.toColorInt(), dp(14f))
            setPadding(dp(12f).toInt(), dp(7f).toInt(), dp(12f).toInt(), dp(7f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8f).toInt() }
            setOnClickListener {
                if (submitting) return@setOnClickListener
                savedDraft = ""
                editText.setText("")
            }
        }
        clearBtnView = clearBtn

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val synth = TextView(this).apply {
            setTextColor(PAPER_WHITE.toColorInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(20f).toInt(), dp(8.5f).toInt(), dp(20f).toInt(), dp(8.5f).toInt())
            setOnClickListener {
                // 每次点击均以最新运行时状态为准，避免输入期间重启引擎后仍被旧布尔值锁死
                engineRunning = PhantomRuntimeHub.snapshot.value.runState == EngineRunState.RUNNING
                syncEngineStateUi()
                if (!engineRunning) {
                    showTitleError("引擎未运行 · 草稿已保留")
                    return@setOnClickListener
                }
                submitSynthesis()
            }
        }
        synthBtn = synth
        syncEngineStateUi()

        footerRow.addView(paste)
        footerRow.addView(clearBtn)
        footerRow.addView(spacer)
        footerRow.addView(synth)
        card.addView(footerRow)

        root.addView(card)
        setContentView(root)
        applyOrientationMetrics(force = true)
        // 默认不抢焦点、不强弹输入法；待用户点击输入框时再唤起键盘
        root.requestFocus()

        // 实时订阅运行快照：输入期间通过悬浮球切换翻译开关、目标语种或音色时立即同步标题/提示/按钮
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PhantomRuntimeHub.snapshot.collect { snap ->
                    applyLiveSnapshot(snap)
                }
            }
        }

        // 多行输入撑高卡片时动态重算安全顶起高度，防止顶栏被顶入状态栏或挖孔区
        card.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop) && !imeAnimating && entranceDone && !dismissing) {
                card.translationY = -computeSafeImeLift(lastImeBottomPx).toFloat()
            }
        }

        // 系统栏 + 挖孔安全区 + 静止态键盘偏移同步
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            statusTopPx = max(sysBars.top, cutout.top)
            navBottomPx = sysBars.bottom
            cutoutLeftPx = max(sysBars.left, cutout.left)
            cutoutRightPx = max(sysBars.right, cutout.right)
            lastImeBottomPx = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            applyOrientationMetrics(force = false)

            if (!imeAnimating && entranceDone && !dismissing) {
                card.translationY = -computeSafeImeLift(lastImeBottomPx).toFloat()
            }
            insets
        }

        // Android 11+ 原生 120Hz 输入法动画逐帧联动：卡片紧贴输入法顶边缓慢丝滑顶起与落回
        ViewCompat.setWindowInsetsAnimationCallback(
            root,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                        imeAnimating = true
                        if (!entranceDone) {
                            card.animate().cancel()
                            card.alpha = 1f
                            entranceDone = true
                        }
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>,
                ): WindowInsetsCompat {
                    if (dismissing) return insets
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    lastImeBottomPx = imeBottom
                    card.translationY = -computeSafeImeLift(imeBottom).toFloat()
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                        imeAnimating = false
                        if (!dismissing) {
                            val finalIme = ViewCompat.getRootWindowInsets(root)
                                ?.getInsets(WindowInsetsCompat.Type.ime())
                                ?.bottom ?: lastImeBottomPx
                            lastImeBottomPx = finalIme
                            card.translationY = -computeSafeImeLift(finalIme).toFloat()
                        }
                    }
                }
            },
        )

        // 丝滑轻浮从底部滑出停稳（不强弹输入法）
        card.alpha = 0f
        card.translationY = dp(28f)
        card.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(210L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                entranceDone = true
                if (!dismissing && !imeAnimating) {
                    card.translationY = -computeSafeImeLift(lastImeBottomPx).toFloat()
                }
            }
            .start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (dismissing) {
            dismissing = false
            cardContainer.animate().cancel()
            cardContainer.alpha = 1f
            entranceDone = true
            cardContainer.translationY = -computeSafeImeLift(lastImeBottomPx).toFloat()
        }
        submitJob?.cancel()
        submitJob = null
        activeSubmitToken = ""
        submitting = false
        synthBtn.isEnabled = true
        clearBtnView.isEnabled = true
        voiceNameLabel = intent.getStringExtra(EXTRA_VOICE_NAME).orEmpty().ifBlank { voiceNameLabel }
        val initialText = intent.getStringExtra(EXTRA_INITIAL_TEXT).orEmpty()
        translateTargetLabel = intent.getStringExtra(EXTRA_TRANSLATE_TARGET_LABEL).orEmpty().trim()
        engineRunning = intent.getBooleanExtra(EXTRA_ENGINE_RUNNING, true)
        showingTransientError = false
        refreshHeaderAndHint()
        syncEngineStateUi()
        if (savedDraft.isEmpty()) {
            if (initialText.isNotEmpty()) {
                editText.setText(initialText)
                editText.setSelection(initialText.length)
            } else if (!editText.text.isNullOrEmpty()) {
                editText.setText("")
            }
        }
    }

    private fun buildDefaultTitle(): String = if (translateTargetLabel.isNotBlank()) {
        "译为$translateTargetLabel · $voiceNameLabel"
    } else {
        "文字合成 · $voiceNameLabel"
    }

    private fun refreshHeaderAndHint() {
        defaultTitle = buildDefaultTitle()
        if (!showingTransientError) {
            titleView.text = defaultTitle
            titleView.setTextColor(INK_MAIN.toColorInt())
        }
        editText.hint = if (translateTargetLabel.isNotBlank()) {
            "输入文字，将自动译为${translateTargetLabel}并变声…"
        } else {
            "输入要变声的文字…"
        }
    }

    private fun showTitleError(msg: String) {
        showingTransientError = true
        titleView.text = msg
        titleView.setTextColor(TERRACOTTA.toColorInt())
    }

    private fun applyLiveSnapshot(snap: RuntimeSnapshot) {
        engineRunning = snap.runState == EngineRunState.RUNNING
        currentSceneMode = snap.sceneMode
        currentVoiceMode = snap.mode
        if (snap.runState != EngineRunState.STOPPED) {
            if (snap.speakerId.isNotBlank()) {
                voiceNameLabel = DoubaoVoicePresets.displayName(snap.speakerId, snap.customVoices)
            }
            translateTargetLabel = if (snap.recordTranslateEnabled) {
                TranslationLanguages.displayName(TranslationLanguages.normalizeTarget(snap.recordTargetLang))
            } else {
                ""
            }
        }
        refreshHeaderAndHint()
        syncEngineStateUi()
    }

    override fun onDestroy() {
        if (::pasteBtn.isInitialized) {
            pasteBtn.removeCallbacks(resetPasteLabelRunnable)
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationMetrics(force = true)
        ViewCompat.requestApplyInsets(rootView)
    }

    private fun syncEngineStateUi() {
        val canSubmitNow = engineRunning &&
            currentSceneMode == SceneMode.RECORD_SEND &&
            currentVoiceMode == VoiceMode.AI_CHANGE
        synthBtn.text = when {
            !engineRunning -> "请先启动引擎"
            currentSceneMode != SceneMode.RECORD_SEND -> "需录音发送场景"
            currentVoiceMode == VoiceMode.MUTE -> "已闭麦 · 先解除"
            currentVoiceMode != VoiceMode.AI_CHANGE -> "需 AI 变声模式"
            translateTargetLabel.isNotBlank() -> "译并合成"
            else -> "合成变声"
        }
        synthBtn.background = roundedBg((if (canSubmitNow) TERRACOTTA else INK_FAINT).toColorInt(), dp(18f))
    }

    /**
     * 自适应横竖屏紧凑度与安全区：
     * - 竖屏：全宽 14dp 边距，3~6 行宽敞输入 + 3.0 情感标签快插条；
     * - 横屏：居中限宽 540dp（避让左右挖孔），1~2 行紧凑高度，隐藏情感标签条确保键盘弹起不顶出屏幕！
     */
    private fun applyOrientationMetrics(force: Boolean = false) {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val sig = "$isLandscape|$statusTopPx|$navBottomPx|$cutoutLeftPx|$cutoutRightPx"
        if (!force && sig == lastMetricsSig) return
        lastMetricsSig = sig
        val dm = resources.displayMetrics

        val sideSafe = max(cutoutLeftPx, cutoutRightPx) + dp(14f).toInt()
        val cardLp = cardContainer.layoutParams as FrameLayout.LayoutParams
        if (isLandscape) {
            val maxW = (dm.widthPixels - sideSafe * 2).coerceAtLeast(dp(260f).toInt())
            cardLp.width = min(maxW, dp(540f).toInt())
            cardLp.leftMargin = sideSafe
            cardLp.rightMargin = sideSafe
            cardLp.bottomMargin = navBottomPx + dp(8f).toInt()
            cardContainer.setPadding(dp(16f).toInt(), dp(10f).toInt(), dp(16f).toInt(), dp(10f).toInt())
            (headerRowView.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(7f).toInt()
            editText.minLines = 1
            editText.maxLines = 2
            editText.setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            (editText.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8f).toInt()
            emotionTagStrip.visibility = View.GONE
        } else {
            cardLp.width = FrameLayout.LayoutParams.MATCH_PARENT
            cardLp.leftMargin = max(cutoutLeftPx, dp(14f).toInt())
            cardLp.rightMargin = max(cutoutRightPx, dp(14f).toInt())
            cardLp.bottomMargin = navBottomPx + dp(14f).toInt()
            cardContainer.setPadding(dp(18f).toInt(), dp(15f).toInt(), dp(18f).toInt(), dp(15f).toInt())
            (headerRowView.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(11f).toInt()
            editText.minLines = 3
            editText.maxLines = 6
            editText.setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt())
            (editText.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(9f).toInt()
            emotionTagStrip.visibility = View.VISIBLE
        }
        cardContainer.layoutParams = cardLp
    }

    private fun computeSafeImeLift(imeBottom: Int): Int {
        val rawLift = max(0, imeBottom - navBottomPx)
        val rootH = rootView.height
        val cardH = cardContainer.height
        if (rootH <= 0 || cardH <= 0) return rawLift
        val baseMargin = (cardContainer.layoutParams as FrameLayout.LayoutParams).bottomMargin
        val maxSafeLift = (rootH - cardH - baseMargin - statusTopPx - dp(6f).toInt()).coerceAtLeast(0)
        return min(rawLift, maxSafeLift)
    }

    private fun insertAtCursor(snippet: String) {
        val editable = editText.text ?: return
        val start = editText.selectionStart.coerceAtLeast(0)
        val end = editText.selectionEnd.coerceAtLeast(0)
        val minPos = minOf(start, end)
        val maxPos = maxOf(start, end)
        editable.replace(minPos, maxPos, snippet)
        editText.setSelection((minPos + snippet.length).coerceAtMost(editable.length))
    }

    private fun pasteClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = runCatching {
            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        pasteBtn.removeCallbacks(resetPasteLabelRunnable)
        if (text.isBlank()) {
            pasteBtn.text = "剪贴板为空"
            pasteBtn.postDelayed(resetPasteLabelRunnable, 1300L)
            return
        }
        insertAtCursor(text)
        pasteBtn.text = "已粘贴"
        pasteBtn.postDelayed(resetPasteLabelRunnable, 1100L)
    }

    private fun submitSynthesis() {
        if (submitting || dismissing) return
        val rawText = editText.text?.toString()?.trim().orEmpty()
        if (rawText.isBlank()) {
            editText.hint = "请先输入要变声的文字…"
            return
        }
        // R08：超出 1500 字上限直接提示并保留完整原稿，绝不静默截断（防止劈裂末尾 emoji 或丢字）
        if (rawText.length > MAX_TEXT_LENGTH) {
            savedDraft = rawText
            showTitleError("字数超限（${rawText.length}/$MAX_TEXT_LENGTH）")
            return
        }
        // 提交时实时核对最新运行时状态（避免输入期间引擎已停止、来电退让、切离录发或非 AI 模式时丢稿，修复 D04/R08）
        val snap = PhantomRuntimeHub.snapshot.value
        if (snap.runState != EngineRunState.RUNNING) {
            engineRunning = false
            syncEngineStateUi()
            savedDraft = rawText
            showTitleError("引擎未运行 · 草稿已保留")
            return
        }
        if (snap.sceneMode != SceneMode.RECORD_SEND) {
            savedDraft = rawText
            showTitleError("请先切回「录音发送」场景")
            return
        }
        if (snap.mode != VoiceMode.AI_CHANGE) {
            savedDraft = rawText
            showTitleError(
                if (snap.mode == VoiceMode.MUTE) {
                    "当前已闭麦 · 请先解除闭麦再合成"
                } else {
                    "当前非 AI 变声模式 · 请切回 AI 变声"
                },
            )
            return
        }
        // B04/M06：派单前按唯一 requestToken 登记独立等待槽，防止与其他请求并发覆盖，并区分“明确拒绝”与“尚未确认”
        val reqToken = "overlay-${System.nanoTime()}"
        activeSubmitToken = reqToken
        savedDraft = rawText
        submitting = true
        synthBtn.isEnabled = false
        clearBtnView.isEnabled = false
        val waiter = PhantomRuntimeHub.registerSynthesizeWaiter(reqToken)
        val intent = Intent(this, VoiceChangerService::class.java).apply {
            action = VoiceChangerService.ACTION_SYNTHESIZE_TEXT
            putExtra(VoiceChangerService.EXTRA_TEXT, rawText)
            putExtra(VoiceChangerService.EXTRA_REQUEST_TOKEN, reqToken)
            if (snap.speakerId.isNotBlank()) {
                putExtra(VoiceChangerService.EXTRA_SPEAKER_ID, snap.speakerId)
            }
        }
        val startedComponent = runCatching { startService(intent) }.getOrNull()
        if (startedComponent == null) {
            PhantomRuntimeHub.clearSynthesizeWaiter(reqToken)
            submitting = false
            synthBtn.isEnabled = true
            clearBtnView.isEnabled = true
            showTitleError("提交失败 · 草稿已保留")
            return
        }
        // 统一 1.5s 回执生命周期：即使浮卡被提前关闭也能清掉匹配草稿；若 1.2s 后才迟到受理且浮卡未发起新提交，直接收起避免重复合成
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            val ack = try {
                withTimeoutOrNull(1_500L) { waiter.await() }
            } finally {
                PhantomRuntimeHub.clearSynthesizeWaiter(reqToken)
            }
            if (ack?.accepted == true) {
                val isCurrentOrClosed = isFinishing || isDestroyed || dismissing || activeSubmitToken == reqToken
                if (savedDraft == rawText && isCurrentOrClosed) {
                    savedDraft = ""
                }
                if (!isFinishing && !isDestroyed && !dismissing && activeSubmitToken == reqToken) {
                    submitting = false
                    dismissSmoothly()
                }
            }
        }
        submitJob?.cancel()
        submitJob = lifecycleScope.launch {
            val accepted: Boolean? = withTimeoutOrNull(1_200L) { waiter.await() }?.accepted
            if (activeSubmitToken != reqToken) return@launch
            submitting = false
            if (!isFinishing && !isDestroyed) {
                when (accepted) {
                    true -> {
                        if (savedDraft == rawText) {
                            savedDraft = ""
                        }
                        dismissSmoothly()
                    }
                    false -> {
                        synthBtn.isEnabled = true
                        clearBtnView.isEnabled = true
                        val err = PhantomRuntimeHub.snapshot.value.metrics.lastError.trim()
                        val conciseErr = when {
                            err.contains("方舟") -> "未填方舟 Key · 去设置 04"
                            err.contains("豆包") || err.contains("火山引擎") -> "未填豆包 Key · 去设置 03"
                            err.isNotBlank() -> err
                            else -> "提交被拒 · 草稿已保留"
                        }
                        showTitleError(conciseErr)
                    }
                    null -> {
                        synthBtn.isEnabled = true
                        clearBtnView.isEnabled = true
                        showTitleError("暂未确认 · 草稿已保留")
                    }
                }
            }
        }
    }

    private fun dismissSmoothly() {
        if (dismissing) return
        dismissing = true
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(editText.windowToken, 0)
        cardContainer.animate()
            .alpha(0f)
            .translationY(cardContainer.translationY + dp(20f))
            .setDuration(140L)
            .withEndAction {
                finish()
            }
            .start()
    }

    private fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) setStroke(dp(0.8f).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    companion object {
        const val EXTRA_VOICE_NAME = "extra_voice_name"
        const val EXTRA_INITIAL_TEXT = "extra_initial_text"
        const val EXTRA_ENGINE_RUNNING = "extra_engine_running"
        const val EXTRA_TRANSLATE_TARGET_LABEL = "extra_translate_target_label"
        private const val MAX_TEXT_LENGTH = 1500

        private val EMOTION_TAGS = listOf("[轻笑]", "[叹气]", "[耳语]", "[开心]", "[委屈]", "[惊讶]")

        /** 内存级草稿记忆：误触外部收起、点收起或按返回键后再次打开自动恢复，仅在「清空」或「合成变声」后清零。 */
        @Volatile
        private var savedDraft: String = ""

        private const val PAPER_BG = "#FFF6F2EA"
        private const val PAPER_WHITE = "#FFFFFCF7"
        private const val PAPER_LINEN = "#EDE6DA"
        private const val HAIRLINE = "#E2D9C9"
        private const val TERRACOTTA = "#C85A32"
        private const val TERRACOTTA_SOFT = "#F5E3DA"
        private const val INK_MAIN = "#1F1C18"
        private const val INK_SUB = "#6B6359"
        private const val INK_FAINT = "#9E9589"
    }
}
