package com.phantomvoice.app.mcp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.phantomvoice.app.service.EngineRunState
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.service.VoiceChangerService

/**
 * 透明无动画中转 Activity（仅在 MCP 后台收到 `start_voice_changer` 且已获悬浮窗权限时触发）：
 * - 在 Android 14+ 严格后台麦克风前台服务（`FOREGROUND_SERVICE_TYPE_MICROPHONE`）限制下，
 *   瞬时借用前台资格拉起 [VoiceChangerService] 后短暂保持 220ms 再静默销毁，
 *   确保系统完成 `startForeground` 校验且用户留在原应用（如大肥鱼）几乎零感知。
 */
class McpEngineLaunchActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val finishTask = Runnable {
        if (!isFinishing) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        runCatching { VoiceChangerService.start(applicationContext) }
            .onFailure { t ->
                PhantomRuntimeHub.update {
                    it.copy(
                        runState = EngineRunState.ERROR,
                        statusMessage = "后台启动前台服务被系统拒绝：${t.message ?: t.javaClass.simpleName}",
                    )
                }
            }
        mainHandler.postDelayed(finishTask, HOLD_FOREGROUND_MS)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(finishTask)
        super.onDestroy()
    }

    companion object {
        private const val HOLD_FOREGROUND_MS = 220L

        fun launchStartEngine(context: Context) {
            val intent = Intent(context, McpEngineLaunchActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
            context.startActivity(intent)
        }
    }
}
