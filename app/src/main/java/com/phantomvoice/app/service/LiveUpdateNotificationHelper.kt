package com.phantomvoice.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.phantomvoice.app.MainActivity
import com.phantomvoice.app.R
import com.phantomvoice.app.data.DoubaoVoicePresets
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.VoiceMode
import com.phantomvoice.app.engine.StagedClipState
import com.phantomvoice.app.translation.TranslationEngineType
import com.phantomvoice.app.translation.TranslationLanguages

/**
 * Android 16+ 标准实况通知（Live Updates / Promoted Ongoing Notifications）通用构建器：
 * - 100% 遵循 AOSP 标准 API（无任何厂商私有 SDK 或设备特化）；
 * - Android 16 (API 36) 及以上启用 `setRequestPromotedOngoing(true)` + `setShortCriticalText(...)`
 *   + 录音发送灌入/合成进度条（`Notification.ProgressStyle`）；
 * - Android 14/15 或用户关闭实况通知开关时自动退回静默常规前台通知。
 */
internal object LiveUpdateNotificationHelper {
    const val LEGACY_CHANNEL_ID = "phantom_voice_service"
    const val LIVE_CHANNEL_ID = "phantom_voice_live_updates"
    const val PROGRESS_INDETERMINATE = -1

    private const val TERRACOTTA_INT = 0xFFC86438.toInt()
    private const val REQUEST_OPEN_APP = 7000
    private const val REQUEST_ACT_MUTE = 7011
    private const val REQUEST_ACT_UNMUTE = 7012
    private const val REQUEST_ACT_PASSTHROUGH = 7013
    private const val REQUEST_ACT_AI = 7014
    private const val REQUEST_ACT_STOP = 7015
    private const val REQUEST_ACT_REC_START = 7016
    private const val REQUEST_ACT_REC_FINISH = 7017
    private const val REQUEST_ACT_REC_CANCEL = 7018
    private const val REQUEST_ACT_REC_PREVIEW = 7019

    data class ActionSpec(
        val requestCode: Int,
        val label: String,
        val serviceAction: String,
        val modeExtra: VoiceMode? = null,
    )

    data class NotificationSpec(
        val shortChipText: String,
        val title: String,
        val contentText: String,
        val progressPercent: Int? = null,
        val actions: List<ActionSpec> = emptyList(),
        val dedupKey: String,
    )

    fun isPlatformSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (!isPlatformSupported()) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
    }

    fun createPromotionSettingsIntent(context: Context): Intent {
        if (isPlatformSupported()) {
            val promotedIntent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            if (promotedIntent.resolveActivity(context.packageManager) != null) {
                return promotedIntent
            }
        }
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
    }

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val legacyChannel = NotificationChannel(
            LEGACY_CHANNEL_ID,
            "实时变声服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示声控引擎基础运行状态"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(legacyChannel)

        if (isPlatformSupported()) {
            // Android 16+ 实况通知要求非 IMPORTANCE_MIN，采用静默 IMPORTANCE_DEFAULT：
            // 关闭铃声、震动与角标，并配合 setOnlyAlertOnce(true)，绝不弹出横幅打扰全屏游戏。
            val liveChannel = NotificationChannel(
                LIVE_CHANNEL_ID,
                "实况通知（状态栏胶囊）",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "在状态栏实况胶囊中显示变声、翻译与录音发送状态"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(liveChannel)
        }
    }

    /**
     * 纯函数解析通知内容、实况短文案、进度与最多 3 个快捷操作。
     * 进度按整秒与 5% 步长量化写入 dedupKey，天然防高频通知限流。
     */
    fun resolveSpec(
        snapshot: RuntimeSnapshot,
        fallbackText: String = "",
    ): NotificationSpec {
        val (outSrc, outTgt) = TranslationLanguages.resolveOutgoingPair(
            snapshot.translationSourceLang,
            snapshot.translationTargetLang,
            snapshot.translationEngine,
        )
        val langPair = TranslationLanguages.shortPairLabel(outSrc, outTgt)
        val isTranslate = snapshot.sceneMode == SceneMode.TRANSLATE
        val isRecord = snapshot.sceneMode == SceneMode.RECORD_SEND
        val isAst2 = isTranslate && snapshot.translationEngine == TranslationEngineType.LIVE_INTERPRET_2
        val voiceName = DoubaoVoicePresets.displayName(snapshot.speakerId, snapshot.customVoices)
        val m = snapshot.metrics

        val stopAction = ActionSpec(REQUEST_ACT_STOP, "停止", VoiceChangerService.ACTION_STOP)

        if (snapshot.runState == EngineRunState.STARTING) {
            val content = fallbackText.ifBlank { "正在启动音频通道…" }
            return NotificationSpec(
                shortChipText = "启动中",
                title = "幻声AI · 正在启动",
                contentText = content,
                actions = listOf(stopAction),
                dedupKey = "STARTING|$content",
            )
        }

        if (snapshot.runState == EngineRunState.STOPPED) {
            val content = fallbackText.ifBlank { "音频通道已释放" }
            return NotificationSpec(
                shortChipText = "已停止",
                title = "幻声AI · 已停止",
                contentText = content,
                actions = listOf(stopAction),
                dedupKey = "STOPPED|$content",
            )
        }

        if (snapshot.runState == EngineRunState.YIELDED_FOR_CELLULAR_CALL) {
            return NotificationSpec(
                shortChipText = "通话暂停",
                title = "幻声AI · 系统通话中",
                contentText = "蜂窝通话优先，已暂停并释放通道",
                actions = listOf(stopAction),
                dedupKey = "YIELDED",
            )
        }

        if (snapshot.runState == EngineRunState.ERROR) {
            val err = fallbackText.ifBlank { snapshot.statusMessage }.ifBlank { "请打开应用查看状态" }
            return NotificationSpec(
                shortChipText = "异常",
                title = "幻声AI · 状态异常",
                contentText = err,
                actions = listOf(stopAction),
                dedupKey = "ERROR|$err",
            )
        }

        if (isRecord) {
            val recTranslateOn = snapshot.recordTranslateEnabled
            val recTargetCode = TranslationLanguages.normalizeTarget(snapshot.recordTargetLang)
            val recTargetName = TranslationLanguages.displayName(recTargetCode)
            val recTargetShort = TranslationLanguages.shortName(recTargetCode)
            val recTag = if (recTranslateOn) "TR:$recTargetCode" else "RAW"
            val title = if (recTranslateOn) {
                "幻声AI · 变声翻译（$recTargetName）"
            } else {
                "幻声AI · 录音发送"
            }
            if (snapshot.mode == VoiceMode.MUTE) {
                return NotificationSpec(
                    shortChipText = "已静音",
                    title = title,
                    contentText = "已闭麦静音 · $voiceName",
                    actions = listOf(
                        ActionSpec(REQUEST_ACT_UNMUTE, "解除闭麦", VoiceChangerService.ACTION_SET_MODE, VoiceMode.AI_CHANGE),
                        stopAction,
                    ),
                    dedupKey = "REC|MUTE|$recTag|$voiceName",
                )
            }
            return when (m.stagedState) {
                StagedClipState.RECORDING -> {
                    val recSec = (m.stagedRecordingMs / 1000).coerceAtLeast(0)
                    NotificationSpec(
                        shortChipText = "录音 ${recSec}s",
                        title = title,
                        contentText = if (recTranslateOn) {
                            "正在录音 ${recSec} 秒 · 译为${recTargetName} · $voiceName"
                        } else {
                            "正在录音 ${recSec} 秒 · $voiceName"
                        },
                        actions = listOf(
                            ActionSpec(REQUEST_ACT_REC_FINISH, "完成", VoiceChangerService.ACTION_RECORD_FINISH),
                            ActionSpec(REQUEST_ACT_REC_CANCEL, "取消", VoiceChangerService.ACTION_RECORD_CANCEL),
                            stopAction,
                        ),
                        dedupKey = "REC|RECORDING|$recTag|$recSec|$voiceName",
                    )
                }
                StagedClipState.SYNTHESIZING -> {
                    val translatingNow = m.translatingActive
                    NotificationSpec(
                        shortChipText = if (translatingNow) "翻译中" else "合成中",
                        title = title,
                        contentText = if (translatingNow) {
                            "正在译为${recTargetName} · $voiceName"
                        } else {
                            "正在合成声线 · $voiceName"
                        },
                        progressPercent = PROGRESS_INDETERMINATE,
                        actions = listOf(
                            ActionSpec(REQUEST_ACT_REC_CANCEL, "取消", VoiceChangerService.ACTION_RECORD_CANCEL),
                            stopAction,
                        ),
                        dedupKey = "REC|SYNTH|$recTag|$translatingNow|$voiceName",
                    )
                }
                StagedClipState.READY -> {
                    val durSec = ((m.stagedDurationMs + 500) / 1000).coerceAtLeast(1)
                    NotificationSpec(
                        shortChipText = "已就绪",
                        title = title,
                        contentText = "已备好 ${durSec} 秒 · 目标应用开录自动灌入",
                        actions = listOf(
                            ActionSpec(REQUEST_ACT_REC_PREVIEW, "试听", VoiceChangerService.ACTION_PREVIEW_STAGED),
                            ActionSpec(REQUEST_ACT_REC_START, "重录", VoiceChangerService.ACTION_RECORD_START),
                            stopAction,
                        ),
                        dedupKey = "REC|READY|$recTag|$durSec|$voiceName",
                    )
                }
                StagedClipState.INJECTING -> {
                    val totalMs = m.stagedDurationMs.coerceAtLeast(1)
                    val remMs = m.stagedRemainingMs.coerceIn(0, totalMs)
                    val remSec = ((remMs + 500) / 1000).coerceAtLeast(0)
                    val rawPct = (((totalMs - remMs) * 100L) / totalMs).toInt().coerceIn(0, 100)
                    val steppedPct = ((rawPct + 2) / 5) * 5
                    NotificationSpec(
                        shortChipText = if (remSec > 0) "灌入 ${remSec}s" else "灌入中",
                        title = title,
                        contentText = if (remSec > 0) "正在灌入语音 · 剩余 ${remSec} 秒" else "即将灌入完成",
                        progressPercent = steppedPct.coerceIn(0, 100),
                        actions = listOf(
                            ActionSpec(REQUEST_ACT_REC_CANCEL, "停止灌入", VoiceChangerService.ACTION_RECORD_CANCEL),
                            stopAction,
                        ),
                        dedupKey = "REC|INJECT|$recTag|$remSec|$steppedPct",
                    )
                }
                StagedClipState.DONE -> {
                    val content = if (m.stagedCompletedNaturally) {
                        "灌入完成 · 可松手发送"
                    } else {
                        "上次语音已保留 · $voiceName"
                    }
                    val acts = buildList {
                        add(ActionSpec(REQUEST_ACT_REC_START, "预录", VoiceChangerService.ACTION_RECORD_START))
                        if (m.stagedHasClip) {
                            add(ActionSpec(REQUEST_ACT_REC_PREVIEW, "试听", VoiceChangerService.ACTION_PREVIEW_STAGED))
                        }
                        add(stopAction)
                    }
                    NotificationSpec(
                        shortChipText = if (m.stagedCompletedNaturally) "已灌入" else "已保留",
                        title = title,
                        contentText = content,
                        actions = acts,
                        dedupKey = "REC|DONE|$recTag|${m.stagedCompletedNaturally}|${m.stagedHasClip}|$voiceName",
                    )
                }
                StagedClipState.IDLE -> {
                    NotificationSpec(
                        shortChipText = if (recTranslateOn) "译:$recTargetShort" else "待录音",
                        title = title,
                        contentText = if (recTranslateOn) {
                            "变声翻译（$recTargetName）· $voiceName"
                        } else {
                            "就绪 · $voiceName"
                        },
                        actions = listOf(
                            ActionSpec(REQUEST_ACT_REC_START, "预录", VoiceChangerService.ACTION_RECORD_START),
                            stopAction,
                        ),
                        dedupKey = "REC|IDLE|$recTag|$voiceName",
                    )
                }
            }
        }

        // 实时对话 / 实时翻译
        val title = if (isTranslate) {
            "幻声AI · 实时翻译 ($langPair)"
        } else {
            "幻声AI · 实时对话"
        }
        val activeDesc = when {
            isAst2 -> "同传 2.0 · 原声复刻"
            isTranslate -> "方舟翻译 · $voiceName"
            else -> "AI 变声 · $voiceName"
        }

        val (chip, content) = when (snapshot.mode) {
            VoiceMode.MUTE -> "已静音" to "已闭麦静音"
            VoiceMode.PASSTHROUGH -> "原声" to "原声透传中"
            VoiceMode.AI_CHANGE -> {
                val chipText = if (isTranslate) langPair else "变声中"
                chipText to activeDesc
            }
        }

        val muteAction = if (snapshot.mode == VoiceMode.MUTE) {
            ActionSpec(REQUEST_ACT_UNMUTE, "恢复", VoiceChangerService.ACTION_SET_MODE, VoiceMode.AI_CHANGE)
        } else {
            ActionSpec(REQUEST_ACT_MUTE, "静音", VoiceChangerService.ACTION_SET_MODE, VoiceMode.MUTE)
        }
        val passthroughAction = if (snapshot.mode == VoiceMode.PASSTHROUGH) {
            ActionSpec(
                REQUEST_ACT_AI,
                if (isTranslate) "同传" else "变声",
                VoiceChangerService.ACTION_SET_MODE,
                VoiceMode.AI_CHANGE,
            )
        } else {
            ActionSpec(REQUEST_ACT_PASSTHROUGH, "原声", VoiceChangerService.ACTION_SET_MODE, VoiceMode.PASSTHROUGH)
        }

        return NotificationSpec(
            shortChipText = chip,
            title = title,
            contentText = content,
            actions = listOf(muteAction, passthroughAction, stopAction),
            dedupKey = "LIVE|${snapshot.sceneMode}|${snapshot.mode}|$langPair|$activeDesc",
        )
    }

    fun buildNotification(
        context: Context,
        spec: NotificationSpec,
        liveUpdateEnabled: Boolean,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        if (isPlatformSupported() && liveUpdateEnabled) {
            val builder = Notification.Builder(context, LIVE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(spec.title)
                .setContentText(spec.contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openIntent)
                // 使用 API 36.0 通用标准 extra 键值请求实况提升，兼容 Android 16.0 / 16.1 / 17+（避免 16.0 上 36.1 方法缺省崩溃）
                .addExtras(
                    Bundle().apply {
                        putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                    },
                )
                .setShortCriticalText(spec.shortChipText)

            val progress = spec.progressPercent
            if (progress != null) {
                val style = Notification.ProgressStyle()
                if (progress == PROGRESS_INDETERMINATE) {
                    style.setProgressIndeterminate(true)
                } else {
                    style.addProgressSegment(
                        Notification.ProgressStyle.Segment(100).setColor(TERRACOTTA_INT),
                    )
                    style.setProgress(progress.coerceIn(0, 100))
                }
                builder.setStyle(style)
            }

            spec.actions.take(3).forEach { act ->
                val pi = buildActionPendingIntent(context, act)
                builder.addAction(Notification.Action.Builder(null, act.label, pi).build())
            }
            return builder.build()
        }

        val compat = NotificationCompat.Builder(context, LEGACY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(spec.title)
            .setContentText(spec.contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)

        val progress = spec.progressPercent
        if (progress != null) {
            if (progress == PROGRESS_INDETERMINATE) {
                compat.setProgress(0, 0, true)
            } else {
                compat.setProgress(100, progress.coerceIn(0, 100), false)
            }
        }

        spec.actions.take(3).forEach { act ->
            compat.addAction(0, act.label, buildActionPendingIntent(context, act))
        }
        return compat.build()
    }

    private fun buildActionPendingIntent(context: Context, act: ActionSpec): PendingIntent {
        val intent = Intent(context, VoiceChangerService::class.java).apply {
            action = act.serviceAction
            if (act.modeExtra != null) {
                putExtra(VoiceChangerService.EXTRA_MODE, act.modeExtra.name)
            }
        }
        return PendingIntent.getService(
            context,
            act.requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
