package com.phantomvoice.app.engine

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode

/**
 * 耳机连接检测与外放防回声硬保护策略（单一事实来源）：
 * - 实时对话 / 实时翻译：未连接耳机时硬禁止开启「耳返」，杜绝外放串麦啸叫；
 * - 录音发送：灌注走虚拟声卡且不采物理麦，外放开耳返完全安全无回声，任何状态均允许开启耳返；
 * - 实时翻译下行（听对方）始终保留对方原声无损直出并仅展示极速悬浮双语字幕，不合成外放语音，零耳机门槛。
 */
object HeadsetAudioGuard {

    const val TIP_MONITOR_NEEDS_HEADSET = "变声发给对方不受影响 · 仅监听耳返需佩戴耳机防啸叫"
    const val TIP_MONITOR_OPENED = "耳返已开 · 监听你发出的声音"
    const val TIP_SELF_TEST_ENABLED = "双机自测已开 · 按住主屏我发言，松手自动听另一部手机出字幕"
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

    /** 代码层硬保护清洗：非录音发送场景未连耳机时复位耳返；切出实时翻译或关闭听对方时自动关闭双机自测。 */
    fun sanitizeSettings(settings: PhantomSettings, headsetConnected: Boolean): PhantomSettings {
        val nextSelfTest = settings.translateSelfTestEnabled &&
            settings.sceneMode == SceneMode.TRANSLATE &&
            settings.remoteListenEnabled
        val nextMonitor = if (headsetConnected || settings.sceneMode == SceneMode.RECORD_SEND) {
            settings.localMonitorEnabled
        } else {
            false
        }
        if (nextSelfTest == settings.translateSelfTestEnabled &&
            nextMonitor == settings.localMonitorEnabled
        ) {
            return settings
        }
        return settings.copy(
            translateSelfTestEnabled = nextSelfTest,
            localMonitorEnabled = nextMonitor,
        )
    }
}
