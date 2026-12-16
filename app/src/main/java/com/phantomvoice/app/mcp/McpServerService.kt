package com.phantomvoice.app.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phantomvoice.app.BuildConfig
import com.phantomvoice.app.MainActivity
import com.phantomvoice.app.PhantomVoiceApp
import com.phantomvoice.app.R
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 轻量常驻本地 MCP 待命服务（仅监听 127.0.0.1 回环端口，不占用麦克风与 Root 音频桥）：
 * - 使用 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`，极低内存/电量待命；
 * - 供大肥鱼等本机 AI Agent 随时通过语音指令拉起或控制幻声AI。
 */
class McpServerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var executor: PhantomMcpToolExecutor

    private val serverLock = Any()
    @Volatile
    private var activeServer: LocalMcpHttpServer? = null
    @Volatile
    private var activePort: Int = -1
    @Volatile
    private var latestToken: String = ""
    @Volatile
    private var keepAliveAnchor: View? = null
    @Volatile
    private var foregroundActive: Boolean = false
    @Volatile
    private var stopping: Boolean = false
    @Volatile
    private var stopJob: Job? = null
    @Volatile
    private var startGeneration: Long = 0L
    @Volatile
    private var latestStartId: Int = -1

    override fun onCreate() {
        super.onCreate()
        settingsStore = PhantomVoiceApp.settingsStore(applicationContext)
        executor = PhantomMcpToolExecutor(applicationContext, settingsStore)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            val stopGen = ++startGeneration
            synchronized(serverLock) {
                stopping = true
                foregroundActive = false
            }
            stopServerImmediate(expectedStartGen = stopGen)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            cancelNotification()
            stopJob?.cancel()
            stopJob = scope.launch {
                try {
                    if (stopGen == startGeneration && stopping) {
                        settingsStore.update { it.copy(mcpServerEnabled = false) }
                    }
                } finally {
                    if (stopGen == startGeneration && stopping) {
                        stopSelf(startId)
                    }
                }
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_REFRESH_KEEP_ALIVE) {
            if (!foregroundActive || stopping) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            val curGen = startGeneration
            scope.launch {
                if (curGen != startGeneration || stopping) return@launch
                val cur = settingsStore.current()
                updateOverlayKeepAliveAnchor(cur.mcpOverlayKeepAlive, expectedStartGen = curGen)
            }
            return START_STICKY
        }

        val myStartGen = ++startGeneration
        stopJob?.cancel()
        stopJob = null
        synchronized(serverLock) {
            stopping = false
        }
        val startedFg = runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(PhantomSettings.DEFAULT_MCP_PORT, "正在启动本机回环 MCP 服务…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            foregroundActive = true
            true
        }.getOrElse { err ->
            foregroundActive = false
            cancelNotification()
            Log.w(TAG, "McpServerService startForeground failed: ${err.message}")
            McpRuntimeHub.update {
                it.copy(running = false, lastError = "无法启动 MCP 常驻服务：${err.message}")
            }
            stopSelf()
            false
        }
        if (!startedFg) return START_NOT_STICKY

        val alreadyObserving = observing
        observeSettingsIfNeeded()
        if (alreadyObserving) {
            // 刚经过 ACTION_STOP 尚未销毁时立刻再次 ACTION_START，settingsFlow 可能无新值发射；主动重同步一次防止停在「正在启动…」
            scope.launch {
                if (myStartGen != startGeneration || stopping) return@launch
                applySettingsSnapshot(settingsStore.current(), expectedStartGen = myStartGen)
            }
        }
        return START_STICKY
    }

    @Volatile
    private var observing = false

    private fun observeSettingsIfNeeded() {
        if (observing) return
        observing = true
        scope.launch {
            settingsStore.settingsFlow.collectLatest { settings ->
                applySettingsSnapshot(settings, expectedStartGen = startGeneration)
            }
        }
    }

    private suspend fun applySettingsSnapshot(settings: PhantomSettings, expectedStartGen: Long) {
        if (stopping || expectedStartGen != startGeneration) return
        if (!settings.mcpServerEnabled) {
            // 二次核验最新持久化状态，避免快速「关→开」时滞后回流的旧 false 误杀刚重启的新服务
            val latestPersisted = runCatching { settingsStore.current() }.getOrNull()
            if (stopping || expectedStartGen != startGeneration) return
            if (latestPersisted != null && latestPersisted.mcpServerEnabled) return
            stopServerAndSelf(expectedStartGen)
            return
        }
        val token = settings.mcpBearerToken.trim().ifEmpty {
            val generated = McpRuntimeHub.generateBearerToken()
            settingsStore.update { cur ->
                if (cur.mcpBearerToken.isBlank()) cur.copy(mcpBearerToken = generated) else cur
            }
            generated
        }
        if (stopping || expectedStartGen != startGeneration) return
        latestToken = token
        ensureHttpServerBound(settings.mcpServerPort, expectedStartGen = expectedStartGen)
        updateOverlayKeepAliveAnchor(settings.mcpOverlayKeepAlive, expectedStartGen = expectedStartGen)
    }

    /**
     * 可选防冻结保活锚点：挂载 1×1 px 全透明不可触摸悬浮窗，
     * 令 ColorOS Hans 墓碑识别为 `importance=floatWindow` 而永不冻结 127.0.0.1 端口。
     */
    private fun updateOverlayKeepAliveAnchor(enabled: Boolean, expectedStartGen: Long) {
        mainHandler.post {
            if (stopping || expectedStartGen != startGeneration) return@post
            val shouldAttach = enabled && activeServer != null && Settings.canDrawOverlays(applicationContext)
            if (shouldAttach) {
                if (keepAliveAnchor != null) {
                    McpRuntimeHub.update { it.copy(overlayKeepAliveAttached = true) }
                    return@post
                }
                val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val anchor = View(applicationContext).apply {
                    alpha = 0f
                    isClickable = false
                    isFocusable = false
                }
                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                runCatching {
                    wm.addView(anchor, lp)
                    keepAliveAnchor = anchor
                    McpRuntimeHub.update { it.copy(overlayKeepAliveAttached = true) }
                    Log.i(TAG, "MCP_OVERLAY_KEEP_ALIVE_ATTACHED")
                }.onFailure { err ->
                    McpRuntimeHub.update { it.copy(overlayKeepAliveAttached = false) }
                    Log.w(TAG, "MCP_OVERLAY_KEEP_ALIVE_FAILED: ${err.message}")
                }
            } else {
                removeOverlayKeepAliveAnchorOnMain()
            }
        }
    }

    private fun removeOverlayKeepAliveAnchorOnMain() {
        McpRuntimeHub.update { it.copy(overlayKeepAliveAttached = false) }
        val anchor = keepAliveAnchor ?: return
        keepAliveAnchor = null
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.removeViewImmediate(anchor) }
    }

    private fun ensureHttpServerBound(port: Int, expectedStartGen: Long) {
        synchronized(serverLock) {
            if (stopping || expectedStartGen != startGeneration) return
            if (activeServer != null && activePort == port) {
                McpRuntimeHub.update { it.copy(running = true, port = port, lastError = "") }
                updateNotification(port, "127.0.0.1:$port/mcp · 供本地 AI 助手联动")
                return
            }
            runCatching { activeServer?.close() }
            activeServer = null
            activePort = -1

            val router = McpProtocolRouter(
                serverVersion = BuildConfig.VERSION_NAME,
                bearerTokenProvider = { latestToken },
                executor = executor,
                onToolInvoked = { toolName -> McpRuntimeHub.recordToolCall(toolName) },
            )
            val server = LocalMcpHttpServer(port = port, router = router)
            try {
                server.start()
                if (stopping || expectedStartGen != startGeneration) {
                    runCatching { server.close() }
                    return
                }
                activeServer = server
                activePort = port
                McpRuntimeHub.update {
                    it.copy(
                        running = true,
                        port = port,
                        lastError = "",
                    )
                }
                updateNotification(port, "127.0.0.1:$port/mcp · 供本地 AI 助手联动")
                Log.i(TAG, "MCP_SERVER_STARTED http://127.0.0.1:$port/mcp")
            } catch (t: Throwable) {
                runCatching { server.close() }
                val msg = "端口 $port 启动失败：${t.message ?: t.javaClass.simpleName}（可更换其他端口）"
                Log.w(TAG, msg)
                McpRuntimeHub.update {
                    it.copy(
                        running = false,
                        port = port,
                        lastError = msg,
                    )
                }
                updateNotification(port, msg)
            }
        }
    }

    private fun stopServerImmediate(expectedStartGen: Long? = null) {
        val toClose = synchronized(serverLock) {
            if (expectedStartGen != null && expectedStartGen != startGeneration) return
            val s = activeServer
            activeServer = null
            activePort = -1
            s
        }
        runCatching { toClose?.close() }
        val shouldFinalize = synchronized(serverLock) {
            expectedStartGen == null || (expectedStartGen == startGeneration && stopping)
        }
        if (shouldFinalize) {
            mainHandler.post {
                val stillValid = synchronized(serverLock) {
                    expectedStartGen == null || (expectedStartGen == startGeneration && stopping)
                }
                if (stillValid) {
                    removeOverlayKeepAliveAnchorOnMain()
                }
            }
            McpRuntimeHub.update { it.copy(running = false, lastError = "", overlayKeepAliveAttached = false) }
        }
    }

    private fun stopServerAndSelf(expectedStartGen: Long) {
        val toClose = synchronized(serverLock) {
            if (expectedStartGen != startGeneration) return
            stopping = true
            foregroundActive = false
            val s = activeServer
            activeServer = null
            activePort = -1
            s
        }
        runCatching { toClose?.close() }
        // 全部生命周期收尾切回主线程与 onStartCommand 天然串行，配合 startId 杜绝并发新启动被旧停服误杀
        val stopTargetStartId = latestStartId
        mainHandler.post {
            val stillStopping = synchronized(serverLock) {
                expectedStartGen == startGeneration && stopping
            }
            if (stillStopping) {
                removeOverlayKeepAliveAnchorOnMain()
                McpRuntimeHub.update { it.copy(running = false, lastError = "", overlayKeepAliveAttached = false) }
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                cancelNotification()
                if (stopTargetStartId >= 0) {
                    stopSelf(stopTargetStartId)
                } else {
                    stopSelf()
                }
            }
        }
    }

    private fun cancelNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "幻声AI 本地 MCP 服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "本机回环 127.0.0.1 MCP 待命通知，保障本地 AI 助手随时唤醒变声"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(port: Int, text: String) {
        if (stopping || !foregroundActive) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(port, text))
    }

    private fun buildNotification(port: Int, contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("幻声AI · 本地 MCP 待命中（:$port）")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    override fun onDestroy() {
        val toClose = synchronized(serverLock) {
            stopping = true
            foregroundActive = false
            val s = activeServer
            activeServer = null
            activePort = -1
            s
        }
        cancelNotification()
        if (::executor.isInitialized) {
            runCatching { executor.stopActivePreview() }
        }
        runCatching { toClose?.close() }
        removeOverlayKeepAliveAnchorOnMain()
        mainHandler.removeCallbacksAndMessages(null)
        McpRuntimeHub.update { it.copy(running = false, overlayKeepAliveAttached = false) }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "PhantomVoice.McpSvc"
        private const val CHANNEL_ID = "phantom_voice_mcp_channel"
        private const val NOTIFICATION_ID = 20262
        const val ACTION_START = "com.phantomvoice.app.mcp.START"
        const val ACTION_STOP = "com.phantomvoice.app.mcp.STOP"
        const val ACTION_REFRESH_KEEP_ALIVE = "com.phantomvoice.app.mcp.REFRESH_KEEP_ALIVE"

        fun start(context: Context) {
            val intent = Intent(context, McpServerService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, McpServerService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        fun refreshKeepAlive(context: Context) {
            val intent = Intent(context, McpServerService::class.java).setAction(ACTION_REFRESH_KEEP_ALIVE)
            runCatching { context.startService(intent) }
        }
    }
}
