package com.phantomvoice.app.data

/**
 * 核心业务状态转换规则（单一真相源 SSOT，纯 Kotlin 零 Android 依赖）：
 *
 * 统一主界面（[com.phantomvoice.app.ui.PhantomViewModel]）、前台服务与悬浮球
 * （[com.phantomvoice.app.service.VoiceChangerService]）、耳机防回声守卫
 * （[com.phantomvoice.app.engine.HeadsetAudioGuard]）以及本地 MCP
 * （[com.phantomvoice.app.mcp.PhantomMcpToolExecutor]）四端的状态收敛逻辑，
 * 杜绝各端手工复制粘贴导致的防空烧规则或场景约束漂移。
 */
object SettingsTransitions {

    /**
     * 录音发送模式严禁原声透传（隔离真实物理麦防误发原声），一律归位至 AI 变声，绝不误改闭麦（MUTE）。
     */
    fun enforceRecordSendVoiceMode(cur: PhantomSettings): PhantomSettings =
        if (cur.sceneMode == SceneMode.RECORD_SEND && cur.voiceMode == VoiceMode.PASSTHROUGH) {
            cur.copy(voiceMode = VoiceMode.AI_CHANGE)
        } else {
            cur
        }

    /**
     * 切换场景模式，并在切入「录音发送」时自动将原声透传归位为 AI 变声。
     */
    fun applySceneMode(cur: PhantomSettings, sceneMode: SceneMode): PhantomSettings =
        enforceRecordSendVoiceMode(cur.copy(sceneMode = sceneMode))

    /**
     * 切换「听对方」总开关：
     * - 关闭时同步归零「翻译对方声音」并锁定悬浮字幕；
     * - 开启时若译文播报与悬浮字幕原为全关，自动恢复悬浮字幕开启防后台空烧。
     */
    fun toggleRemoteListen(cur: PhantomSettings): PhantomSettings {
        val nextListen = !cur.remoteListenEnabled
        val nextDubbing = if (!nextListen) false else cur.remoteVoiceDubbingEnabled
        val nextSubOverlay = if (nextListen && !nextDubbing && !cur.remoteSubtitleOverlayEnabled) {
            true
        } else {
            cur.remoteSubtitleOverlayEnabled
        }
        return cur.copy(
            remoteListenEnabled = nextListen,
            remoteVoiceDubbingEnabled = nextDubbing,
            remoteSubtitleOverlayEnabled = nextSubOverlay,
            subtitleOverlayTouchLocked = if (!nextListen) true else cur.subtitleOverlayTouchLocked,
        )
    }

    /**
     * 切换「翻译对方声音」（调用方需提前校验耳机条件）：
     * - 开启时自动联动开启「听对方」；
     * - 关闭时若悬浮字幕也为关闭，自动连同停止「听对方」并恢复字幕默认开启、锁定字幕防后台空烧。
     */
    fun toggleRemoteVoiceDubbing(cur: PhantomSettings, wantOn: Boolean): PhantomSettings {
        val disableListenToPreventIdleBurn = !wantOn && cur.remoteListenEnabled && !cur.remoteSubtitleOverlayEnabled
        return cur.copy(
            remoteListenEnabled = when {
                wantOn -> true
                disableListenToPreventIdleBurn -> false
                else -> cur.remoteListenEnabled
            },
            remoteVoiceDubbingEnabled = wantOn,
            remoteSubtitleOverlayEnabled = if (disableListenToPreventIdleBurn) true else cur.remoteSubtitleOverlayEnabled,
            subtitleOverlayTouchLocked = if (disableListenToPreventIdleBurn) true else cur.subtitleOverlayTouchLocked,
        )
    }

    /**
     * 主界面与悬浮球「悬浮字幕」开关统一策略：
     * - 听对方原本关闭：同时开启「听对方 + 悬浮字幕」；
     * - 正在开启「翻译对方声音」：仅独立切换悬浮字幕显隐（隐藏时自动锁定拖动），绝不误关译文语音播报；
     * - 纯字幕模式：关闭字幕时自动连同关闭「听对方」并恢复字幕默认开启（下次打开即显示）、锁定拖动，防后台空烧额度。
     */
    fun toggleRemoteSubtitleOverlay(cur: PhantomSettings): PhantomSettings {
        if (!cur.remoteListenEnabled) {
            return cur.copy(
                remoteListenEnabled = true,
                remoteSubtitleOverlayEnabled = true,
            )
        }
        if (cur.remoteVoiceDubbingEnabled) {
            val nextOverlay = !cur.remoteSubtitleOverlayEnabled
            val nextLocked = if (!nextOverlay) true else cur.subtitleOverlayTouchLocked
            return cur.copy(
                remoteSubtitleOverlayEnabled = nextOverlay,
                subtitleOverlayTouchLocked = nextLocked,
            )
        }
        return if (cur.remoteSubtitleOverlayEnabled) {
            cur.copy(
                remoteListenEnabled = false,
                remoteSubtitleOverlayEnabled = true,
                subtitleOverlayTouchLocked = true,
            )
        } else {
            cur.copy(
                remoteListenEnabled = true,
                remoteSubtitleOverlayEnabled = true,
            )
        }
    }

    /**
     * 异常降级关闭「翻译对方声音」（拔掉耳机 / 实际输出路由切外放 / 译文播报持续异常 / Mix 2 静音降级）：
     * 仅关闭译文语音播报恢复对方原声；若此前处于纯语音（无字幕）模式，则自动恢复悬浮字幕避免后台空烧。
     */
    fun fallbackDisableRemoteDubbing(cur: PhantomSettings): PhantomSettings {
        if (!cur.remoteVoiceDubbingEnabled) return cur
        val restoreSubtitle = !cur.remoteSubtitleOverlayEnabled
        return cur.copy(
            remoteVoiceDubbingEnabled = false,
            remoteSubtitleOverlayEnabled = if (restoreSubtitle) true else cur.remoteSubtitleOverlayEnabled,
        )
    }

    /**
     * 批量增量更新「听对方 / 翻译对方声音 / 悬浮字幕」三个联动开关（供 MCP 等批量补丁入口复用）：
     * 严格遵守与主界面、悬浮球一致的三条防空烧规则：
     * 1) 关闭听对方总开关时同步归零翻译对方声音；
     * 2) 显式开启听对方且未显式关字幕时，若语音与字幕原为全关，自动恢复字幕开启；
     * 3) 关闭最后一个输出时自动停掉听对方总开关（并恢复字幕默认开），杜绝无声无字幕空烧 API。
     */
    fun applyRemoteListenPatch(
        cur: PhantomSettings,
        remoteListen: Boolean? = null,
        remoteDubbing: Boolean? = null,
        remoteSubtitleOverlay: Boolean? = null,
    ): PhantomSettings {
        // 开启译文播报且未显式关闭听对方时，与 toggleRemoteVoiceDubbing 保持同一联动语义：自动开启听对方
        val rawListen = remoteListen ?: if (remoteDubbing == true) true else cur.remoteListenEnabled
        val rawDubbing = remoteDubbing ?: cur.remoteVoiceDubbingEnabled
        val rawSubOverlay = remoteSubtitleOverlay ?: cur.remoteSubtitleOverlayEnabled
        val explicitEnableListenOnly = (remoteListen == true) && (remoteSubtitleOverlay != false)

        val finalListen: Boolean
        val finalDubbing: Boolean
        val finalSubOverlay: Boolean
        when {
            !rawListen -> {
                finalListen = false
                finalDubbing = false
                finalSubOverlay = rawSubOverlay
            }
            !rawDubbing && !rawSubOverlay -> {
                if (explicitEnableListenOnly) {
                    finalListen = true
                    finalDubbing = false
                    finalSubOverlay = true
                } else {
                    finalListen = false
                    finalDubbing = false
                    finalSubOverlay = true
                }
            }
            else -> {
                finalListen = true
                finalDubbing = rawDubbing
                finalSubOverlay = rawSubOverlay
            }
        }
        val finalTouchLocked = if (!finalListen || !finalSubOverlay) {
            true
        } else {
            cur.subtitleOverlayTouchLocked
        }
        return cur.copy(
            remoteListenEnabled = finalListen,
            remoteVoiceDubbingEnabled = finalDubbing,
            remoteSubtitleOverlayEnabled = finalSubOverlay,
            subtitleOverlayTouchLocked = finalTouchLocked,
        )
    }
}
