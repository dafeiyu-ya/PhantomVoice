package com.phantomvoice.app.engine

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode

/**
 * 耳机连接检测与外放防回声硬保护策略（单一事实来源）：
 * - 实时对话 / 实时翻译：未连接耳机时硬禁止开启「耳返」，杜绝外放串麦啸叫；
 * - 录音发送：灌注走虚拟声卡且不采物理麦，外放开耳返完全安全无回声，任何状态均允许开启耳返；
 * - 实时翻译下行（听对方）：
 *   - 关闭「翻译对方声音」（默认）：无损保留对方原声直出并仅展示悬浮双语字幕，零耳机门槛；
 *   - 开启「翻译对方声音」：彻底静音已选下行拾音轨原声并语音播报译文，必须佩戴耳机防回声。
 */
object HeadsetAudioGuard {

    const val TIP_MONITOR_NEEDS_HEADSET = "变声发给对方不受影响 · 仅监听耳返需佩戴耳机防啸叫"
    const val TIP_MONITOR_OPENED = "耳返已开 · 监听你发出的声音"
    const val TIP_REMOTE_DUBBING_NEEDS_HEADSET = "「翻译对方声音」需佩戴耳机防回声"
    const val TIP_REMOTE_DUBBING_ENABLED = "已开启翻译对方声音 · 已选拾音轨原声已静音，直接播报译文"
    const val TIP_REMOTE_DUBBING_DISABLED = "已关闭翻译对方声音 · 恢复对方原声并仅显示双语字幕"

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

    /** 当前耳机状态下是否允许开启「翻译对方声音」（必须佩戴耳机防回声）。 */
    fun canEnableRemoteVoiceDubbing(headsetConnected: Boolean): Boolean = headsetConnected

    /** 判断当前是否应对已选下行拾音轨启用硬件级静音（Mix 2 走 LOOP_BACK）。 */
    fun shouldMuteOriginalRemote(settings: PhantomSettings, headsetConnected: Boolean): Boolean =
        settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled &&
            settings.remoteVoiceDubbingEnabled &&
            headsetConnected

    /** 代码层硬保护清洗：非录音发送场景未连耳机时复位耳返；未连耳机时自动关闭「翻译对方声音」并恢复原声（若字幕已关则同步恢复悬浮字幕防后台空烧）。 */
    fun sanitizeSettings(settings: PhantomSettings, headsetConnected: Boolean): PhantomSettings {
        val nextMonitor = if (headsetConnected || settings.sceneMode == SceneMode.RECORD_SEND) {
            settings.localMonitorEnabled
        } else {
            false
        }
        val nextDubbing = settings.remoteVoiceDubbingEnabled && headsetConnected
        val nextSubOverlay = if (settings.remoteVoiceDubbingEnabled && !nextDubbing &&
            settings.remoteListenEnabled && !settings.remoteSubtitleOverlayEnabled
        ) {
            true
        } else {
            settings.remoteSubtitleOverlayEnabled
        }
        if (nextMonitor == settings.localMonitorEnabled &&
            nextDubbing == settings.remoteVoiceDubbingEnabled &&
            nextSubOverlay == settings.remoteSubtitleOverlayEnabled
        ) {
            return settings
        }
        return settings.copy(
            localMonitorEnabled = nextMonitor,
            remoteVoiceDubbingEnabled = nextDubbing,
            remoteSubtitleOverlayEnabled = nextSubOverlay,
        )
    }
}
