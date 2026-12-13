package com.phantomvoice.app.engine

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode

/**
 * 耳机连接检测与外放防回声硬保护策略（单一事实来源）：
 * - 实时对话 / 实时翻译：未连接耳机时硬禁止开启「耳返」与「翻译对方声音」，杜绝外放串麦啸叫/循环互译；
 * - 录音发送：灌注走虚拟声卡且不采物理麦，外放开耳返完全安全无回声，任何状态均允许开启耳返。
 */
object HeadsetAudioGuard {

    const val TIP_MONITOR_NEEDS_HEADSET = "变声发给对方不受影响 · 仅监听耳返需佩戴耳机防啸叫"
    const val TIP_REMOTE_SPEAK_NEEDS_HEADSET = "双语字幕可正常使用 · 翻译对方声音需佩戴耳机（或开启双机自测）"
    const val TIP_MONITOR_OPENED = "耳返已开 · 监听你发出的声音"
    const val TIP_SELF_TEST_ENABLED = "双机自测已开 · 按住主屏我发言，松手自动听另一部手机"
    const val TIP_SELF_TEST_DISABLED = "已退出双机自测 · 恢复正常全双工实时翻译"

    fun isTranslateSelfTestActive(settings: PhantomSettings): Boolean =
        settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled &&
            settings.translateSelfTestEnabled

    fun isHeadsetDeviceType(deviceType: Int): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        -> true
        else -> false
    }

    /**
     * 核验 AudioTrack 实际路由目标设备是否安全（防「耳机虽连着但系统输出被切到手机扬声器」导致外放回声自激，修复 B11）：
     * - 刚建轨尚未上报 routedDevice（null）时暂放行，一旦系统明确上报路由目标，非耳机类设备一律判为不安全。
     */
    fun isActualRouteSafeForHeadsetGuard(routedDevice: AudioDeviceInfo?): Boolean {
        val dev = routedDevice ?: return true
        return isHeadsetDeviceType(dev.type)
    }

    fun isHeadsetOutputConnected(audioManager: AudioManager): Boolean {
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return false
        return outputs.any { dev -> isHeadsetDeviceType(dev.type) }
    }

    /** 当前场景与耳机状态下是否允许开启「耳返」。 */
    fun canEnableMonitor(sceneMode: SceneMode, headsetConnected: Boolean): Boolean =
        sceneMode == SceneMode.RECORD_SEND || headsetConnected

    /** 当前耳机或单人双机自测（半双工闭麦听对方）状态下是否允许开启「对方译文语音播报」。 */
    fun canEnableRemoteSpeak(headsetConnected: Boolean, selfTestEnabled: Boolean = false): Boolean =
        headsetConnected || selfTestEnabled

    /** 核验当前下行译文播报所需的云端密钥是否配置完整（防止上行闭麦跳过预检后误入无译文纯回环，修复 C01）。 */
    fun isDownlinkVoiceTranslationConfigured(settings: PhantomSettings): Boolean =
        when (settings.translationEngine) {
            com.phantomvoice.app.translation.TranslationEngineType.LIVE_INTERPRET_2 ->
                settings.effectiveLiveInterpret2Config().isConfigured()
            com.phantomvoice.app.translation.TranslationEngineType.ARK_SEED_TRANSLATION ->
                settings.effectiveAsrConfig().isConfigured() &&
                    settings.arkTranslation.isConfigured() &&
                    settings.effectiveTtsConfig().isConfigured()
        }

    /** 仅当连着耳机且处于实时翻译 + 听对方 + 开启语音播报 + 下行译文播报配置完整 + 用户显式开启消原声时，才屏蔽对方通话原声。 */
    fun shouldMuteRemoteOriginalVoice(settings: PhantomSettings, headsetConnected: Boolean): Boolean =
        headsetConnected &&
            settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled &&
            settings.remoteSpeakTranslation &&
            settings.remoteMuteOriginalVoice &&
            isDownlinkVoiceTranslationConfigured(settings)

    /** 代码层硬保护清洗：未连耳机且未开半双工自测时复位对方播报；切出实时翻译或关闭听对方时自动关闭双机自测；关闭对方播报时同步复位消原声。 */
    fun sanitizeSettings(settings: PhantomSettings, headsetConnected: Boolean): PhantomSettings {
        val nextSelfTest = settings.translateSelfTestEnabled &&
            settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled
        val nextMonitor = if (headsetConnected || settings.sceneMode == SceneMode.RECORD_SEND) {
            settings.localMonitorEnabled
        } else {
            false
        }
        val nextRemoteSpeak = if (canEnableRemoteSpeak(headsetConnected, nextSelfTest)) {
            settings.remoteSpeakTranslation
        } else {
            false
        }
        val nextMuteOriginal = if (nextRemoteSpeak && headsetConnected) settings.remoteMuteOriginalVoice else false
        if (nextSelfTest == settings.translateSelfTestEnabled &&
            nextMonitor == settings.localMonitorEnabled &&
            nextRemoteSpeak == settings.remoteSpeakTranslation &&
            nextMuteOriginal == settings.remoteMuteOriginalVoice
        ) {
            return settings
        }
        return settings.copy(
            translateSelfTestEnabled = nextSelfTest,
            localMonitorEnabled = nextMonitor,
            remoteSpeakTranslation = nextRemoteSpeak,
            remoteMuteOriginalVoice = nextMuteOriginal,
        )
    }

    /**
     * 耳机真实断开事件专用清洗（修复 D01）：
     * - 无论是否处于双机自测，拔掉耳机一律先暂停「翻译对方声音」并恢复对方原声通路，防止声音突然从扬声器外放；
     * - 若用户在自测下确实希望外放播报，可再手动重新点开一次。
     */
    fun sanitizeOnHeadsetDisconnected(settings: PhantomSettings): PhantomSettings {
        val base = sanitizeSettings(settings, headsetConnected = false)
        if (!base.remoteSpeakTranslation && !base.remoteMuteOriginalVoice) {
            return base
        }
        return base.copy(
            remoteSpeakTranslation = false,
            remoteMuteOriginalVoice = false,
        )
    }
}
