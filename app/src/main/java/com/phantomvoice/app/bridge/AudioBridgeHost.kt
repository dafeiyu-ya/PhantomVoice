package com.phantomvoice.app.bridge

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import com.phantomvoice.app.data.BridgeBackendMode
import com.phantomvoice.app.data.DownlinkAudioTrack
import com.phantomvoice.app.data.ProtectedPackages
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 宿主侧音频桥管理器（统一支持 Root 与免 Root Shizuku 双后端）：
 * 1. Root 模式：创建抽象命名空间 LocalServerSocket，经 KernelSU `su --ksu-no-new-privs 1000` 拉起 `uid=1000` 子进程，
 *    校验 `SO_PEERCRED (uid == 1000)` 与常量时间 24 字节令牌；
 * 2. Shizuku 模式：经 Shizuku 拉起 `uid=2000 (com.android.shell)` 子进程，使用进程私有匿名 stdio 管道直传二进制帧
 *    （天然规避非 Root `u:r:shell:s0` 的 Socket SELinux 限制），校验常量时间 24 字节令牌，并在子进程内采集物理麦回传宿主。
 */
class AudioBridgeHost private constructor(
    val backendMode: BridgeBackendMode,
    val bridgeUid: Int,
    val capturesMicInChild: Boolean,
    private val process: java.lang.Process,
    private val stdinOut: java.io.OutputStream,
    private val socket: LocalSocket?,
    private val output: DataOutputStream,
    private val _telemetry: MutableStateFlow<BridgeTelemetry>,
    private val _micFrames: Channel<ByteArray>,
    private val _remotePlaybackFrames: Channel<ByteArray>,
    private val readerThread: Thread,
    private val onUnexpectedExit: (String) -> Unit,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val outboundWriter = BridgeOutboundWriter(
        output = output,
        onWriteFailure = { reason -> closeInternal(reason) },
    )

    val telemetry: StateFlow<BridgeTelemetry> get() = _telemetry.asStateFlow()
    val micFrames: ReceiveChannel<ByteArray> get() = _micFrames
    val remotePlaybackFrames: ReceiveChannel<ByteArray> get() = _remotePlaybackFrames
    val isAlive: Boolean get() = !closed.get() && isProcessAliveSafe(process)

    fun sendInjectPcm24k(pcm24kMonoLe: ByteArray, expectedGeneration: Long? = null): Boolean {
        if (closed.get() || pcm24kMonoLe.isEmpty()) return false
        return outboundWriter.enqueuePcm(AudioBridgeProtocol.TYPE_INJECT_PCM_24K, pcm24kMonoLe, expectedGeneration)
    }

    fun sendInjectPcm16k(pcm16kMonoLe: ByteArray, expectedGeneration: Long? = null): Boolean {
        if (closed.get() || pcm16kMonoLe.isEmpty()) return false
        return outboundWriter.enqueuePcm(AudioBridgeProtocol.TYPE_INJECT_PCM_16K, pcm16kMonoLe, expectedGeneration)
    }

    fun currentInjectGeneration(): Long = outboundWriter.currentInjectGeneration()

    /** 零阻塞清队：在主线程安全调用，递增注入代次丢弃排队旧帧、唤醒等待排空的旧屏障并高优派发 TYPE_CLEAR_QUEUE，返回新代次租约。 */
    fun clearInjectQueue(): Long {
        if (closed.get()) return outboundWriter.currentInjectGeneration()
        return outboundWriter.enqueueClear()
    }

    /** H01：等待单写者将 [expectedGeneration] 批次已入队的全部 PCM 实际写出到 IPC，不阻塞主线程。 */
    suspend fun awaitInjectDrain(expectedGeneration: Long, timeoutMs: Long = 3_000L): Boolean {
        if (closed.get()) return false
        val barrier = outboundWriter.enqueueDrainBarrier(expectedGeneration)
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(50L)) {
            barrier.await()
        } == true
    }

    /** 按需开关白名单目标应用播放音轨回环内录（零阻塞入队，由单写者串行落盘）。 */
    fun setRemoteCaptureEnabled(enabled: Boolean): Boolean {
        if (closed.get()) return false
        return outboundWriter.enqueueRemoteCapture(enabled)
    }

    /**
     * 原地热更新下行 Mix 2 策略（拾音轨集合、静音原声与递增版本号），零触碰 Mix 1 上行虚拟麦。
     * 不在写前做静态签名去重，确保子进程自愈降级后再次开启相同配置仍真实下发新帧。
     */
    fun reconfigureRemotePolicy(
        remoteCaptureUsages: List<Int>,
        muteOriginalRemote: Boolean,
        policyRev: Long = 0L,
    ): Boolean {
        if (closed.get()) return false
        val sanitized = remoteCaptureUsages.distinct().ifEmpty { DownlinkAudioTrack.DEFAULT_USAGES }
        return outboundWriter.enqueueRemotePolicy(sanitized, muteOriginalRemote, policyRev)
    }

    override fun close() {
        closeInternal("host_close")
    }

    private fun closeInternal(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        outboundWriter.closeGracefully(waitMs = 120L)
        runCatching { stdinOut.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { socket?.close() }
        _micFrames.close()
        _remotePlaybackFrames.close()
        runCatching {
            val exited = waitForProcessExitSafe(process, 2_000L)
            if (!exited) {
                process.destroyForcibly()
                waitForProcessExitSafe(process, 300L)
            }
        }
        outboundWriter.interruptWriter()
        readerThread.interrupt()
        if (reason != "host_close") {
            onUnexpectedExit(reason)
        }
    }

    companion object {
        private const val CHILD_CLASS = "com.phantomvoice.app.bridge.AudioBridgeChildMain"
        private const val HANDSHAKE_TIMEOUT_MS = 8_000

        /**
         * 跨进程安全存活判定：
         * - 标准本地 Process 运行中调用 exitValue() 抛出 IllegalThreadStateException；
         * - ShizukuRemoteProcess 跨 Binder IPC 时 Android Parcel 会把 IllegalThreadStateException
         *   降级反序列化为 IllegalArgumentException("process hasn't exited")，导致 JDK 默认 Process.isAlive() 直接崩溃！
         */
        internal fun isProcessAliveSafe(proc: java.lang.Process): Boolean = try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (iae: IllegalArgumentException) {
            iae.message?.contains("exit", ignoreCase = true) == true
        } catch (_: Throwable) {
            false
        }

        /**
         * 跨进程安全等待退出：
         * ShizukuRemoteProcess 调用 JDK waitFor(timeout) 时首次轮询即抛 IllegalArgumentException，
         * 直接用 [isProcessAliveSafe] 轮询至超时再强杀，确保子进程有充足时间注销 AudioPolicy 与并发白名单。
         */
        internal fun waitForProcessExitSafe(proc: java.lang.Process, timeoutMs: Long): Boolean {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            while (true) {
                if (!isProcessAliveSafe(proc)) return true
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) return !isProcessAliveSafe(proc)
                try {
                    Thread.sleep(minOf(25L, remainingMs))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return !isProcessAliveSafe(proc)
                }
            }
        }

        /**
         * 启动前轻量 Root 可用性探测（零副作用、最长耗时 1.5s），用于在未授予 Root 时提前友好拦截。
         */
        fun probeRootAvailable(timeoutMs: Long = 1_500L): Boolean = runCatching {
            val proc = ProcessBuilder(
                "su",
                "--ksu-no-new-privs",
                "-g", "1000",
                "-G", "1005",
                "1000",
                "id",
                "-u",
            ).redirectErrorStream(true).start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                return@runCatching false
            }
            if (proc.exitValue() != 0) return@runCatching false
            val out = proc.inputStream.bufferedReader().readText().trim()
            out == "1000"
        }.getOrDefault(false)

        fun start(
            context: Context,
            targetUids: List<Int>,
            backendMode: BridgeBackendMode = BridgeBackendMode.ROOT_KSU,
            remoteCaptureUsages: List<Int> = DownlinkAudioTrack.DEFAULT_USAGES,
            muteOriginalRemote: Boolean = false,
            onCellularCallYield: () -> Unit,
            onUnexpectedExit: (String) -> Unit,
        ): AudioBridgeHost {
            val sanitizedUsages = DownlinkAudioTrack.sanitizeUsages(remoteCaptureUsages)
            return when (backendMode) {
                BridgeBackendMode.ROOT_KSU -> startRootBridge(
                    context = context,
                    targetUids = targetUids,
                    remoteCaptureUsages = sanitizedUsages,
                    muteOriginalRemote = muteOriginalRemote,
                    onCellularCallYield = onCellularCallYield,
                    onUnexpectedExit = onUnexpectedExit,
                )
                BridgeBackendMode.SHIZUKU -> startShizukuBridge(
                    context = context,
                    targetUids = targetUids,
                    remoteCaptureUsages = sanitizedUsages,
                    muteOriginalRemote = muteOriginalRemote,
                    onCellularCallYield = onCellularCallYield,
                    onUnexpectedExit = onUnexpectedExit,
                )
            }
        }

        private fun startShizukuBridge(
            context: Context,
            targetUids: List<Int>,
            remoteCaptureUsages: List<Int>,
            muteOriginalRemote: Boolean,
            onCellularCallYield: () -> Unit,
            onUnexpectedExit: (String) -> Unit,
        ): AudioBridgeHost {
            val status = ShizukuBridgeHelper.queryStatus(context)
            if (!status.isReady) {
                throw IOException(status.summary)
            }
            val forbiddenUids = resolveForbiddenUids(context)
            val safeTargets = targetUids.filter { it >= 10_000 && it !in forbiddenUids }.distinct()
            require(safeTargets.isNotEmpty()) { "请先在白名单中选择至少一个目标应用" }

            val apkPath = context.applicationInfo.sourceDir
            val tokenBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val authToken = tokenBytes.joinToString("") { "%02x".format(it) }

            var process: java.lang.Process? = null
            try {
                val proc = ShizukuBridgeHelper.launchBridgeProcess(apkPath, CHILD_CLASS)
                process = proc

                val (stderrBuf, stderrThread) = startStderrCollector(proc)

                val bootstrap = JSONObject()
                    .put("transport", "stdio")
                    .put("captureMicInChild", true)
                    .put("authToken", authToken)
                    .put("expectedHostUid", Process.myUid())
                    .put("targetUids", JSONArray(safeTargets))
                    .put("forbiddenUids", JSONArray(forbiddenUids.toList()))
                    .put("remoteCaptureUsages", JSONArray(remoteCaptureUsages))
                    .put("muteOriginalRemote", muteOriginalRemote)
                    .toString() + "\n"
                proc.outputStream.write(bootstrap.toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()

                val handshakeDone = AtomicBoolean(false)
                val handshakeTimeout = Thread({
                    try {
                        Thread.sleep((HANDSHAKE_TIMEOUT_MS + 2_000).toLong())
                        if (!handshakeDone.get()) {
                            runCatching { proc.destroyForcibly() }
                        }
                    } catch (_: InterruptedException) {
                    }
                }, "pv-shizuku-handshake-timeout").apply {
                    isDaemon = true
                    start()
                }

                val input = DataInputStream(BufferedInputStream(proc.inputStream, 32 * 1024))
                val output = DataOutputStream(BufferedOutputStream(proc.outputStream, 32 * 1024))

                val authFrame = try {
                    AudioBridgeProtocol.readFrameAfterSync(input)
                } catch (e: IOException) {
                    runCatching { stderrThread.join(150) }
                    val err = synchronized(stderrBuf) { stderrBuf.toString().trim() }
                    throw IOException(extractFriendlyChildError("Shizuku 音频桥握手失败", err), e)
                } finally {
                    handshakeDone.set(true)
                    handshakeTimeout.interrupt()
                }
                if (authFrame == null) {
                    runCatching { stderrThread.join(150) }
                    val err = synchronized(stderrBuf) { stderrBuf.toString().trim() }
                    throw IOException(extractFriendlyChildError("Shizuku 音频桥启动前退出", err))
                }
                if (authFrame.type != AudioBridgeProtocol.TYPE_AUTH) {
                    throw SecurityException("Shizuku 子进程首帧非法")
                }
                val authObj = JSONObject(authFrame.payload.toString(Charsets.UTF_8))
                val peerToken = authObj.optString("token", "")
                val peerUid = authObj.optInt("uid", -1)
                if (!AudioBridgeProtocol.constantTimeEquals(authToken, peerToken)) {
                    throw SecurityException("Shizuku 子进程认证令牌不匹配")
                }
                if (peerUid != 2000) {
                    throw SecurityException(
                        "Shizuku 音频桥需运行在 shell (uid=2000) 身份，当前为 uid=$peerUid；若您以 Root 启动了 Shizuku，请直接切换至 Root 模式或改用无线调试启动 Shizuku",
                    )
                }

                AudioBridgeProtocol.writeFrame(output, AudioBridgeProtocol.TYPE_AUTH_OK)

                return attachReaderAndCreateHost(
                    backendMode = BridgeBackendMode.SHIZUKU,
                    bridgeUid = peerUid,
                    capturesMicInChild = true,
                    proc = proc,
                    socket = null,
                    input = input,
                    output = output,
                    stderrBuf = stderrBuf,
                    stderrThread = stderrThread,
                    onCellularCallYield = onCellularCallYield,
                    onUnexpectedExit = onUnexpectedExit,
                )
            } catch (t: Throwable) {
                runCatching { process?.outputStream?.close() }
                runCatching { process?.inputStream?.close() }
                runCatching { process?.errorStream?.close() }
                runCatching { process?.destroyForcibly() }
                process?.let { runCatching { waitForProcessExitSafe(it, 300L) } }
                throw t
            }
        }

        private fun startRootBridge(
            context: Context,
            targetUids: List<Int>,
            remoteCaptureUsages: List<Int>,
            muteOriginalRemote: Boolean,
            onCellularCallYield: () -> Unit,
            onUnexpectedExit: (String) -> Unit,
        ): AudioBridgeHost {
            val forbiddenUids = resolveForbiddenUids(context)
            val safeTargets = targetUids.filter { it >= 10_000 && it !in forbiddenUids }.distinct()
            require(safeTargets.isNotEmpty()) { "请先在白名单中选择至少一个目标应用" }

            val apkPath = context.applicationInfo.sourceDir
            val randomBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val randomHex = randomBytes.joinToString("") { "%02x".format(it) }
            val socketName = "phantomvoice_bridge_$randomHex"
            val tokenBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val authToken = tokenBytes.joinToString("") { "%02x".format(it) }

            val serverSocket = LocalServerSocket(socketName)
            var process: java.lang.Process? = null
            var clientSocket: LocalSocket? = null
            try {
                // 使用 KernelSU su --ksu-no-new-privs 切换为 uid=1000（android）运行 app_process（64 位优先，32 位自动回退）
                val appProcess = ShizukuBridgeHelper.resolveAppProcessPath()
                val cmd = listOf(
                    "su",
                    "--ksu-no-new-privs",
                    "-g", "1000",
                    "-G", "1005",
                    "1000",
                    "env",
                    "CLASSPATH=$apkPath",
                    appProcess,
                    "/system/bin",
                    CHILD_CLASS,
                )
                val proc = ProcessBuilder(cmd).start()
                process = proc

                val (stderrBuf, stderrThread) = startStderrCollector(proc)

                // 通过 stdin 发送引导配置（不含命令行泄露风险），并保持 stdin 打开作为存活心跳
                val bootstrap = JSONObject()
                    .put("transport", "socket")
                    .put("captureMicInChild", false)
                    .put("socketName", socketName)
                    .put("authToken", authToken)
                    .put("expectedHostUid", Process.myUid())
                    .put("targetUids", JSONArray(safeTargets))
                    .put("forbiddenUids", JSONArray(forbiddenUids.toList()))
                    .put("remoteCaptureUsages", JSONArray(remoteCaptureUsages))
                    .put("muteOriginalRemote", muteOriginalRemote)
                    .toString() + "\n"
                proc.outputStream.write(bootstrap.toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()

                // 带超时的 accept
                val acceptTimeout = Thread({
                    try {
                        Thread.sleep(HANDSHAKE_TIMEOUT_MS.toLong())
                        runCatching { serverSocket.close() }
                    } catch (_: InterruptedException) {
                    }
                }, "pv-accept-timeout").apply {
                    isDaemon = true
                    start()
                }

                val accepted = try {
                    serverSocket.accept()
                } catch (e: IOException) {
                    runCatching { stderrThread.join(150) }
                    val err = synchronized(stderrBuf) { stderrBuf.toString().trim() }
                    throw IOException(extractFriendlyChildError("音频桥启动超时或 Root 未授权", err), e)
                } finally {
                    acceptTimeout.interrupt()
                    runCatching { serverSocket.close() }
                }
                clientSocket = accepted
                accepted.soTimeout = HANDSHAKE_TIMEOUT_MS

                val creds = runCatching { accepted.peerCredentials }.getOrNull()
                if (creds == null || creds.uid != 1000) {
                    throw SecurityException("子进程 UID 校验失败（peer=${creds?.uid}）")
                }

                val input = DataInputStream(BufferedInputStream(accepted.inputStream, 32 * 1024))
                val output = DataOutputStream(BufferedOutputStream(accepted.outputStream, 32 * 1024))

                val authFrame = AudioBridgeProtocol.readFrame(input)
                    ?: throw IOException("子进程认证前断开")
                if (authFrame.type != AudioBridgeProtocol.TYPE_AUTH) {
                    throw SecurityException("子进程首帧非法")
                }
                val authObj = JSONObject(authFrame.payload.toString(Charsets.UTF_8))
                val peerToken = authObj.optString("token", "")
                if (!AudioBridgeProtocol.constantTimeEquals(authToken, peerToken)) {
                    throw SecurityException("子进程认证令牌不匹配")
                }

                AudioBridgeProtocol.writeFrame(output, AudioBridgeProtocol.TYPE_AUTH_OK)
                // 认证通过后清零读超时（防止长会话 8 秒误断开）
                accepted.soTimeout = 0

                return attachReaderAndCreateHost(
                    backendMode = BridgeBackendMode.ROOT_KSU,
                    bridgeUid = 1000,
                    capturesMicInChild = false,
                    proc = proc,
                    socket = accepted,
                    input = input,
                    output = output,
                    stderrBuf = stderrBuf,
                    stderrThread = stderrThread,
                    onCellularCallYield = onCellularCallYield,
                    onUnexpectedExit = onUnexpectedExit,
                )
            } catch (t: Throwable) {
                runCatching { serverSocket.close() }
                runCatching { clientSocket?.close() }
                runCatching { process?.outputStream?.close() }
                runCatching { process?.inputStream?.close() }
                runCatching { process?.errorStream?.close() }
                runCatching { process?.destroyForcibly() }
                process?.let { runCatching { waitForProcessExitSafe(it, 300L) } }
                throw t
            }
        }

        private fun startStderrCollector(proc: java.lang.Process): Pair<StringBuilder, Thread> {
            val stderrBuf = StringBuilder()
            val thread = Thread({
                runCatching {
                    // 必须持续排空整个 errorStream 直至 EOF，避免 Shizuku 重定向 stdout->stderr 后满管阻塞或触发 SIGPIPE
                    proc.errorStream.bufferedReader().useLines { lines ->
                        var capturedLines = 0
                        lines.forEach { line ->
                            if (capturedLines < 30) {
                                synchronized(stderrBuf) {
                                    if (stderrBuf.length < 1024) {
                                        stderrBuf.append(line).append('\n')
                                    }
                                }
                                capturedLines++
                            }
                        }
                    }
                }
            }, "pv-child-stderr").apply {
                isDaemon = true
                start()
            }
            return stderrBuf to thread
        }

        private fun extractFriendlyChildError(prefix: String, stderr: String): String {
            if (stderr.isBlank()) return prefix
            val fatal = stderr.lineSequence()
                .firstOrNull { it.contains("PV_BRIDGE_FATAL:") }
                ?.substringAfter("PV_BRIDGE_FATAL:")
                ?.trim()
                .orEmpty()
            return if (fatal.isNotEmpty()) fatal else "$prefix：$stderr"
        }

        private fun attachReaderAndCreateHost(
            backendMode: BridgeBackendMode,
            bridgeUid: Int,
            capturesMicInChild: Boolean,
            proc: java.lang.Process,
            socket: LocalSocket?,
            input: DataInputStream,
            output: DataOutputStream,
            stderrBuf: StringBuilder,
            stderrThread: Thread,
            onCellularCallYield: () -> Unit,
            onUnexpectedExit: (String) -> Unit,
        ): AudioBridgeHost {
            val telemetryFlow = MutableStateFlow(BridgeTelemetry(state = "connecting", bridgeUid = bridgeUid))
            val micFramesCh = Channel<ByteArray>(capacity = 64)
            val remoteFramesCh = Channel<ByteArray>(capacity = 64)
            val hostRef = java.util.concurrent.atomic.AtomicReference<AudioBridgeHost?>(null)
            val yieldedByCall = AtomicBoolean(false)

            val readerThread = Thread({
                try {
                    while (true) {
                        val frame = AudioBridgeProtocol.readFrame(input) ?: break
                        when (frame.type) {
                            AudioBridgeProtocol.TYPE_MIC_PCM_16K -> {
                                if (frame.payload.isNotEmpty() && !micFramesCh.trySend(frame.payload).isSuccess) {
                                    micFramesCh.tryReceive()
                                    micFramesCh.trySend(frame.payload)
                                }
                            }
                            AudioBridgeProtocol.TYPE_REMOTE_PLAYBACK_PCM_16K -> {
                                if (frame.payload.isNotEmpty() && !remoteFramesCh.trySend(frame.payload).isSuccess) {
                                    remoteFramesCh.tryReceive()
                                    remoteFramesCh.trySend(frame.payload)
                                }
                            }
                            AudioBridgeProtocol.TYPE_TELEMETRY -> {
                                val obj = runCatching {
                                    JSONObject(frame.payload.toString(Charsets.UTF_8))
                                }.getOrNull()
                                if (obj != null) {
                                    val t = BridgeTelemetry(
                                        state = obj.optString("state", "running"),
                                        micDevice = obj.optString("micDevice", "-"),
                                        trackDevice = obj.optString("trackDevice", "-"),
                                        silenced = obj.optBoolean("silenced", false),
                                        micRms = obj.optInt("micRms", 0),
                                        queueMs = obj.optInt("queueMs", 0),
                                        targetRecording = obj.optBoolean("targetRecording", false),
                                        recordingTargetUid = obj.optInt("recordingTargetUid", 0),
                                        activeTargetRecCount = obj.optInt("activeTargetRecCount", 0),
                                        targetRecDevice = obj.optString("targetRecDevice", "-"),
                                        remoteCaptureReady = obj.optBoolean("remoteCaptureReady", false),
                                        muteOriginalActive = obj.optBoolean("muteOriginalActive", false),
                                        policyRev = obj.optLong("policyRev", 0L),
                                        bridgeUid = obj.optInt("bridgeUid", bridgeUid),
                                        error = obj.optString("error", ""),
                                    )
                                    telemetryFlow.value = t
                                    if (t.state == "cellular_call_yield") {
                                        yieldedByCall.set(true)
                                        onCellularCallYield()
                                        break
                                    }
                                }
                            }
                            AudioBridgeProtocol.TYPE_CLOSE -> break
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    micFramesCh.close()
                    remoteFramesCh.close()
                    val reason = if (yieldedByCall.get()) {
                        "host_close"
                    } else {
                        runCatching { stderrThread.join(150) }
                        val err = synchronized(stderrBuf) { stderrBuf.toString().trim() }
                        val fatal = err.lineSequence()
                            .firstOrNull { it.contains("PV_BRIDGE_FATAL:") }
                            ?.substringAfter("PV_BRIDGE_FATAL:")
                            ?.trim()
                            .orEmpty()
                        fatal.ifEmpty { "child_disconnected" }
                    }
                    hostRef.get()?.closeInternal(reason)
                }
            }, "pv-host-reader")

            val created = AudioBridgeHost(
                backendMode = backendMode,
                bridgeUid = bridgeUid,
                capturesMicInChild = capturesMicInChild,
                process = proc,
                stdinOut = proc.outputStream,
                socket = socket,
                output = output,
                _telemetry = telemetryFlow,
                _micFrames = micFramesCh,
                _remotePlaybackFrames = remoteFramesCh,
                readerThread = readerThread,
                onUnexpectedExit = onUnexpectedExit,
            )
            hostRef.set(created)
            readerThread.start()
            return created
        }

        private fun resolveForbiddenUids(context: Context): Set<Int> {
            val pm = context.packageManager
            val set = HashSet<Int>()
            set.add(Process.myUid())
            for (pkg in ProtectedPackages.forbidden) {
                runCatching { pm.getApplicationInfo(pkg, 0).uid }
                    .getOrNull()
                    ?.let(set::add)
            }
            return set
        }
    }
}

/**
 * 音频桥宿主单写者异步发包器：
 * - 控制操作（清队、切换下行策略、开关内录）与 PCM 投递均仅在微秒级内存锁内入队，彻底消除主线程等待 IPC 写锁隐患；
 * - 清队递增 [injectGeneration] 并立刻清空排队旧 PCM，且高优发出 `TYPE_CLEAR_QUEUE` 屏障，防止旧块或迟到清队误清新帧；
 * - 策略切换采用最新意图覆盖（latest-wins）且不做静态签名短路，确保子端降级回退后重试与取消撤销均准确落盘。
 */
internal class BridgeOutboundWriter(
    private val output: DataOutputStream,
    private val onWriteFailure: (String) -> Unit,
    private val maxQueuedPcmFrames: Int = 96,
) {
    private sealed class QueuedPcmEntry {
        data class Frame(
            val generation: Long,
            val type: Byte,
            val payload: ByteArray,
        ) : QueuedPcmEntry()

        data class DrainBarrier(
            val generation: Long,
            val deferred: CompletableDeferred<Boolean>,
        ) : QueuedPcmEntry()
    }

    private data class PolicyItem(
        val usages: List<Int>,
        val muteOriginal: Boolean,
        val policyRev: Long,
    )

    private sealed class WorkItem {
        data object Close : WorkItem()
        data object Clear : WorkItem()
        data class Policy(val item: PolicyItem) : WorkItem()
        data class RemoteCapture(val enabled: Boolean) : WorkItem()
        data class Pcm(val item: QueuedPcmEntry.Frame) : WorkItem()
        data class Drain(val barrier: QueuedPcmEntry.DrainBarrier) : WorkItem()
    }

    private val queueLock = ReentrantLock()
    private val notEmpty = queueLock.newCondition()
    private val closed = AtomicBoolean(false)
    private val injectGeneration = AtomicLong(0L)
    private val pcmQueue = ArrayDeque<QueuedPcmEntry>()
    private var queuedFrameCount = 0
    private var leasedGenOverflowed = -1L
    private var pendingClear = false
    private var pendingPolicy: PolicyItem? = null
    private var pendingRemoteCapture: Boolean? = null
    private var lastRemoteCaptureWritten: Boolean? = null

    private val writerThread = Thread({
        runLoop()
    }, "pv-host-writer").apply {
        isDaemon = true
        start()
    }

    fun currentInjectGeneration(): Long = injectGeneration.get()

    /**
     * 入队 PCM 帧。
     * - 实时对话/翻译（[expectedGeneration] == null）：队列满时丢弃最旧帧保低延迟；
     * - 录音发送租约批次（[expectedGeneration] != null）：锁内严格比对代次租约（H02），过期立即拒收；队列满时不静默截断而是标记溢出失败（H01）。
     */
    fun enqueuePcm(type: Byte, payload: ByteArray, expectedGeneration: Long? = null): Boolean {
        if (closed.get() || payload.isEmpty()) return false
        return queueLock.withLock {
            if (closed.get()) return@withLock false
            val curGen = injectGeneration.get()
            if (expectedGeneration != null && expectedGeneration != curGen) {
                return@withLock false
            }
            if (expectedGeneration != null) {
                if (leasedGenOverflowed == curGen || queuedFrameCount >= maxQueuedPcmFrames) {
                    leasedGenOverflowed = curGen
                    failAllBarriersLocked()
                    return@withLock false
                }
            } else {
                while (queuedFrameCount >= maxQueuedPcmFrames) {
                    val idx = pcmQueue.indexOfFirst { it is QueuedPcmEntry.Frame }
                    if (idx < 0) break
                    pcmQueue.removeAt(idx)
                    queuedFrameCount--
                }
            }
            pcmQueue.addLast(QueuedPcmEntry.Frame(curGen, type, payload))
            queuedFrameCount++
            notEmpty.signalAll()
            true
        }
    }

    fun enqueueDrainBarrier(expectedGeneration: Long): CompletableDeferred<Boolean> {
        val d = CompletableDeferred<Boolean>()
        if (closed.get()) {
            d.complete(false)
            return d
        }
        queueLock.withLock {
            val curGen = injectGeneration.get()
            if (closed.get() || expectedGeneration != curGen || leasedGenOverflowed == curGen) {
                d.complete(false)
                return@withLock
            }
            pcmQueue.addLast(QueuedPcmEntry.DrainBarrier(expectedGeneration, d))
            notEmpty.signalAll()
        }
        return d
    }

    fun enqueueClear(): Long {
        if (closed.get()) return injectGeneration.get()
        return queueLock.withLock {
            if (closed.get()) return@withLock injectGeneration.get()
            val nextGen = injectGeneration.incrementAndGet()
            failAllBarriersLocked()
            pcmQueue.clear()
            queuedFrameCount = 0
            leasedGenOverflowed = -1L
            pendingClear = true
            notEmpty.signalAll()
            nextGen
        }
    }

    fun enqueueRemoteCapture(enabled: Boolean): Boolean {
        if (closed.get()) return false
        return queueLock.withLock {
            if (closed.get()) return@withLock false
            pendingRemoteCapture = enabled
            notEmpty.signalAll()
            true
        }
    }

    fun enqueueRemotePolicy(
        usages: List<Int>,
        muteOriginal: Boolean,
        policyRev: Long,
    ): Boolean {
        if (closed.get()) return false
        return queueLock.withLock {
            if (closed.get()) return@withLock false
            pendingPolicy = PolicyItem(usages, muteOriginal, policyRev)
            notEmpty.signalAll()
            true
        }
    }

    fun closeGracefully(waitMs: Long = 120L) {
        if (!closed.compareAndSet(false, true)) return
        queueLock.withLock {
            failAllBarriersLocked()
            pcmQueue.clear()
            queuedFrameCount = 0
            notEmpty.signalAll()
        }
        if (waitMs > 0L && Thread.currentThread() !== writerThread) {
            runCatching { writerThread.join(waitMs) }
        }
    }

    fun interruptWriter() {
        writerThread.interrupt()
    }

    private fun failAllBarriersLocked() {
        for (entry in pcmQueue) {
            if (entry is QueuedPcmEntry.DrainBarrier) {
                entry.deferred.complete(false)
            }
        }
    }

    private fun nextWorkItem(): WorkItem? {
        queueLock.withLock {
            while (true) {
                if (closed.get()) return WorkItem.Close
                if (pendingClear) {
                    pendingClear = false
                    return WorkItem.Clear
                }
                val policy = pendingPolicy
                if (policy != null) {
                    pendingPolicy = null
                    return WorkItem.Policy(policy)
                }
                val capture = pendingRemoteCapture
                if (capture != null) {
                    pendingRemoteCapture = null
                    if (capture != lastRemoteCaptureWritten) {
                        return WorkItem.RemoteCapture(capture)
                    }
                    continue
                }
                val currentGen = injectGeneration.get()
                while (pcmQueue.isNotEmpty()) {
                    when (val entry = pcmQueue.removeFirst()) {
                        is QueuedPcmEntry.Frame -> {
                            queuedFrameCount = (queuedFrameCount - 1).coerceAtLeast(0)
                            if (entry.generation == currentGen) {
                                return WorkItem.Pcm(entry)
                            }
                        }
                        is QueuedPcmEntry.DrainBarrier -> {
                            if (entry.generation == currentGen && leasedGenOverflowed != currentGen) {
                                return WorkItem.Drain(entry)
                            } else {
                                entry.deferred.complete(false)
                            }
                        }
                    }
                }
                try {
                    notEmpty.await()
                } catch (_: InterruptedException) {
                    return if (closed.get()) WorkItem.Close else null
                }
            }
        }
    }

    private fun runLoop() {
        try {
            while (true) {
                val work = nextWorkItem() ?: break
                when (work) {
                    WorkItem.Close -> {
                        runCatching { AudioBridgeProtocol.writeFrame(output, AudioBridgeProtocol.TYPE_CLOSE) }
                        break
                    }
                    WorkItem.Clear -> {
                        val ok = runCatching {
                            AudioBridgeProtocol.writeFrame(output, AudioBridgeProtocol.TYPE_CLEAR_QUEUE)
                        }.isSuccess
                        if (!ok && !closed.get()) {
                            onWriteFailure("write_clear_failed")
                            break
                        }
                    }
                    is WorkItem.Policy -> {
                        val payload = JSONObject()
                            .put("usages", JSONArray(work.item.usages))
                            .put("muteOriginal", work.item.muteOriginal)
                            .put("policyRev", work.item.policyRev)
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                        val ok = runCatching {
                            AudioBridgeProtocol.writeFrame(
                                output,
                                AudioBridgeProtocol.TYPE_RECONFIG_REMOTE_POLICY,
                                payload,
                            )
                        }.isSuccess
                        if (!ok && !closed.get()) {
                            onWriteFailure("write_policy_failed")
                            break
                        }
                    }
                    is WorkItem.RemoteCapture -> {
                        val ok = runCatching {
                            AudioBridgeProtocol.writeFrame(
                                output,
                                AudioBridgeProtocol.TYPE_SET_REMOTE_CAPTURE,
                                byteArrayOf(if (work.enabled) 1 else 0),
                            )
                        }.isSuccess
                        if (ok) {
                            queueLock.withLock {
                                lastRemoteCaptureWritten = work.enabled
                            }
                        } else if (!closed.get()) {
                            onWriteFailure("write_remote_capture_failed")
                            break
                        }
                    }
                    is WorkItem.Pcm -> {
                        if (work.item.generation != injectGeneration.get()) continue
                        val ok = runCatching {
                            AudioBridgeProtocol.writeFrame(output, work.item.type, work.item.payload)
                        }.isSuccess
                        if (!ok && !closed.get()) {
                            val tag = if (work.item.type == AudioBridgeProtocol.TYPE_INJECT_PCM_24K) {
                                "write_24k_failed"
                            } else {
                                "write_16k_failed"
                            }
                            onWriteFailure(tag)
                            break
                        }
                    }
                    is WorkItem.Drain -> {
                        val valid = queueLock.withLock {
                            !closed.get() &&
                                work.barrier.generation == injectGeneration.get() &&
                                leasedGenOverflowed != work.barrier.generation
                        }
                        work.barrier.deferred.complete(valid)
                    }
                }
            }
        } finally {
            queueLock.withLock {
                failAllBarriersLocked()
                pcmQueue.clear()
                queuedFrameCount = 0
            }
        }
    }
}
