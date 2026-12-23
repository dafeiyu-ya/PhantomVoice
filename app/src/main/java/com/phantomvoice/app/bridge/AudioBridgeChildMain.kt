package com.phantomvoice.app.bridge

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.provider.Settings
import java.lang.reflect.InvocationTargetException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * 独立受控音频桥子进程入口（双模式统一复用）：
 * - Root 模式：通过 KernelSU 按需以 uid=1000 / app_process64 启动（LocalSocket 通道 + ColorOS 并发录音优先）；
 * - Shizuku 模式：通过免 Root Shizuku 以 uid=2000 (com.android.shell) 启动（匿名 stdio 管道 + 子进程采麦 + 无障碍并发放行）。
 *
 * 绝对安全边界：
 * 1. 零 Hook：不触碰任何第三方 App 内存/APK，不改动系统分区，不修改 SELinux。
 * 2. 严格白名单：拒绝所有 uid < 10000 以及 forbiddenUids（含大肥鱼、本应用）。
 * 3. 严格音源过滤：仅匹配普通麦类，永不触碰 VOICE_DOWNLINK(3) / VOICE_UPLINK(2) / VOICE_CALL(4)。
 * 4. 蜂窝通话自动避让：每 250ms 检查 AudioManager.mode，进入 MODE_IN_CALL/MODE_RINGTONE 立即注销退出。
 * 5. stdin EOF 守护：宿主崩溃或关闭通道时毫秒级停止、还原状态并 unregisterAudioPolicy，保证零残留。
 */
object AudioBridgeChildMain {
    private const val INJECT_RATE_HZ = 48_000
    private const val INJECT_CHANNELS = 2
    private const val INJECT_CHUNK_FRAMES = 960 // 20ms @ 48kHz
    private const val MIC_RATE_HZ = 16_000
    private const val MIC_CHUNK_BYTES = 640 // 20ms @ 16kHz MONO PCM16
    // 环形缓冲上限 8 秒（配合宿主节流推送，足以支持任意时长语音条且无溢出）
    private const val RING_CAPACITY_SHORTS = INJECT_RATE_HZ * INJECT_CHANNELS * 8
    private val ALLOWED_REMOTE_USAGES = setOf(
        AudioAttributes.USAGE_VOICE_COMMUNICATION,
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.USAGE_GAME,
        AudioAttributes.USAGE_UNKNOWN,
    )
    private val DEFAULT_REMOTE_USAGES = listOf(
        AudioAttributes.USAGE_VOICE_COMMUNICATION,
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.USAGE_UNKNOWN,
    )

    private fun sanitizeRemoteUsages(rawUsages: Collection<Int>): List<Int> {
        val valid = rawUsages.filter { it in ALLOWED_REMOTE_USAGES }.distinct()
        return valid.ifEmpty { DEFAULT_REMOTE_USAGES }
    }

    /** Shizuku（uid=2000）下优先采用显式绑定 Context 的音轨直建，规避框架老接口未传 Context 导致的 AppOps 归属不匹配。 */
    internal fun shouldPreferExplicitContextForUid(uid: Int): Boolean = uid == 2000

    /** 下行捕获启动/读帧退避时长：未降级期短重试快速自愈，降级确认不可用后切至 1.5s 长退避防 AppOps 高频空转。 */
    internal fun resolveRemoteCaptureRetryDelayMs(degraded: Boolean, isStartFailure: Boolean): Long =
        when {
            degraded -> 1_500L
            isStartFailure -> 150L
            else -> 30L
        }

    /** AOSP AudioRecord.SUBMIX_FIXED_VOLUME 固定常量标签（直接内联字符串，避免 API 37+ 私有字段反射告警）。 */
    internal fun resolveSubmixFixedVolumeTag(): String = "fixedVolume"

    @Suppress("DEPRECATION")
    @JvmStatic
    fun main(args: Array<String>) {
        var exitCode = 0
        try {
            exemptHiddenApis()
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper()
            }
            // 使用原始字节缓冲读取首行引导 JSON，避免 BufferedReader 预读吞掉 stdio 模式后续二进制帧
            val rawStdin = BufferedInputStream(FileInputStream(FileDescriptor.`in`), 32 * 1024)
            val bootstrapLine = readUtf8Line(rawStdin)
                ?: throw IllegalStateException("Missing bootstrap JSON on stdin")
            val cfg = JSONObject(bootstrapLine)
            val transport = cfg.optString("transport", "socket")
            val socketName = cfg.optString("socketName", "")
            val authToken = cfg.getString("authToken")
            val expectedHostUid = cfg.getInt("expectedHostUid")
            val captureMicInChild = cfg.optBoolean("captureMicInChild", false)

            val rawStdout = if (transport == "stdio") {
                // 复制 POSIX fd 1 专供二进制帧，并把原 fd 1 与 Java System.out 一并重定向到 stderr，
                // 彻底防止 ART/JNI 原生日志误入 stdout 破坏协议帧魔数
                val protoFd = runCatching {
                    val duped = android.system.Os.dup(FileDescriptor.out)
                    android.system.Os.dup2(FileDescriptor.err, 1)
                    duped
                }.getOrDefault(FileDescriptor.out)
                val out = BufferedOutputStream(FileOutputStream(protoFd), 32 * 1024)
                System.setOut(System.err)
                out
            } else {
                null
            }

            val forbiddenSet = HashSet<Int>()
            val forbiddenArr = cfg.optJSONArray("forbiddenUids")
            if (forbiddenArr != null) {
                for (i in 0 until forbiddenArr.length()) {
                    forbiddenSet.add(forbiddenArr.getInt(i))
                }
            }
            forbiddenSet.add(expectedHostUid)
            forbiddenSet.add(Process.myUid())

            val targetUids = ArrayList<Int>()
            val targetArr = cfg.optJSONArray("targetUids")
            if (targetArr != null) {
                for (i in 0 until targetArr.length()) {
                    val uid = targetArr.getInt(i)
                    if (uid >= 10_000 && uid !in forbiddenSet) {
                        targetUids.add(uid)
                    }
                }
            }
            if (targetUids.isEmpty()) {
                throw IllegalArgumentException("No valid whitelisted target UIDs")
            }

            val parsedUsages = LinkedHashSet<Int>()
            val usagesArr = cfg.optJSONArray("remoteCaptureUsages")
            if (usagesArr != null) {
                for (i in 0 until usagesArr.length()) {
                    val u = usagesArr.optInt(i, -1)
                    if (u in ALLOWED_REMOTE_USAGES) {
                        parsedUsages.add(u)
                    }
                }
            }
            val remoteCaptureUsages = sanitizeRemoteUsages(parsedUsages)

            val muteOriginalRemote = cfg.optBoolean("muteOriginalRemote", false)

            runBridge(
                rawStdin = rawStdin,
                rawStdout = rawStdout,
                transport = transport,
                socketName = socketName,
                authToken = authToken,
                expectedHostUid = expectedHostUid,
                targetUids = targetUids,
                remoteCaptureUsages = remoteCaptureUsages,
                muteOriginalRemote = muteOriginalRemote,
                captureMicInChild = captureMicInChild,
            )
        } catch (t: Throwable) {
            val root = unwrapReflectionCause(t)
            System.err.println("PV_BRIDGE_FATAL: ${root.javaClass.simpleName}: ${root.message}")
            root.printStackTrace(System.err)
            exitCode = 1
        }
        System.exit(exitCode)
    }

    private fun unwrapReflectionCause(t: Throwable): Throwable {
        var cur: Throwable = t
        while (cur is InvocationTargetException && cur.targetException != null) {
            cur = cur.targetException
        }
        return cur
    }

    private fun readUtf8Line(input: InputStream): String? {
        val buf = ByteArrayOutputStream(256)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (gotAny) buf.toString(Charsets.UTF_8.name()) else null
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                buf.write(b)
                if (buf.size() > 64 * 1024) {
                    throw IllegalStateException("Bootstrap line too large")
                }
            }
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    @SuppressLint("MissingPermission")
    private fun runBridge(
        rawStdin: BufferedInputStream,
        rawStdout: BufferedOutputStream?,
        transport: String,
        socketName: String,
        authToken: String,
        expectedHostUid: Int,
        targetUids: List<Int>,
        remoteCaptureUsages: List<Int>,
        muteOriginalRemote: Boolean,
        captureMicInChild: Boolean,
    ) {
        val myUid = Process.myUid()
        val isShellIdentity = myUid == 2000
        val ctx = buildAttributedContext(if (isShellIdentity) "com.android.shell" else "android")
        val audioManager = runCatching {
            AudioManager::class.java.getConstructor(Context::class.java).newInstance(ctx)
        }.getOrElse {
            ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } ?: throw IllegalStateException("AudioManager unavailable")

        if (myUid != 1000 && myUid != 0) {
            val hasRouting = runCatching {
                ctx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING", Process.myPid(), myUid) ==
                    PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (!hasRouting) {
                throw SecurityException(
                    "当前系统 ROM 未向 shell (uid=$myUid) 授予 MODIFY_AUDIO_ROUTING 权限，不支持免 Root Shizuku 注入，请切换 Root 模式",
                )
            }
        }

        val socket: LocalSocket?
        val input: DataInputStream
        val output: DataOutputStream
        if (transport == "stdio") {
            socket = null
            input = DataInputStream(rawStdin)
            output = DataOutputStream(rawStdout ?: throw IllegalStateException("Missing stdio output"))
        } else {
            val s = LocalSocket()
            s.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            val peerCreds = runCatching { s.peerCredentials }.getOrNull()
            if (peerCreds == null || peerCreds.uid != expectedHostUid) {
                runCatching { s.close() }
                throw SecurityException("Host SO_PEERCRED mismatch")
            }
            socket = s
            input = DataInputStream(BufferedInputStream(s.inputStream, 32 * 1024))
            output = DataOutputStream(BufferedOutputStream(s.outputStream, 32 * 1024))
        }
        val writeLock = Any()

        fun closeTransport() {
            if (socket != null) {
                runCatching { socket.close() }
            } else {
                runCatching { rawStdin.close() }
                runCatching { rawStdout?.close() }
            }
        }

        fun sendFrame(type: Byte, payload: ByteArray = ByteArray(0)) {
            synchronized(writeLock) {
                AudioBridgeProtocol.writeFrame(output, type, payload)
            }
        }

        fun sendTelemetry(
            state: String,
            micDevice: String = "-",
            trackDevice: String = "-",
            silenced: Boolean = false,
            micRms: Int = 0,
            queueMs: Int = 0,
            targetRecording: Boolean = false,
            recordingTargetUid: Int = 0,
            activeTargetRecCount: Int = 0,
            targetRecDevice: String = "-",
            remoteCaptureReady: Boolean = false,
            muteOriginalActive: Boolean = false,
            policyRev: Long = 0L,
            error: String = "",
        ) {
            runCatching {
                val obj = JSONObject()
                    .put("state", state)
                    .put("micDevice", micDevice)
                    .put("trackDevice", trackDevice)
                    .put("silenced", silenced)
                    .put("micRms", micRms)
                    .put("queueMs", queueMs)
                    .put("targetRecording", targetRecording)
                    .put("recordingTargetUid", recordingTargetUid)
                    .put("activeTargetRecCount", activeTargetRecCount)
                    .put("targetRecDevice", targetRecDevice)
                    .put("remoteCaptureReady", remoteCaptureReady)
                    .put("muteOriginalActive", muteOriginalActive)
                    .put("policyRev", policyRev)
                    .put("bridgeUid", myUid)
                    .put("error", error)
                sendFrame(AudioBridgeProtocol.TYPE_TELEMETRY, obj.toString().toByteArray(Charsets.UTF_8))
            }
        }

        // 1. 双向认证握手
        val authJson = JSONObject()
            .put("token", authToken)
            .put("uid", myUid)
            .toString()
        sendFrame(AudioBridgeProtocol.TYPE_AUTH, authJson.toByteArray(Charsets.UTF_8))
        val ack = AudioBridgeProtocol.readFrame(input)
        if (ack == null || ack.type != AudioBridgeProtocol.TYPE_AUTH_OK) {
            closeTransport()
            throw SecurityException("Auth rejected by host")
        }

        // 2. 启动前蜂窝通话保护检查
        val initialMode = audioManager.mode
        if (isCellularCallMode(initialMode)) {
            sendTelemetry(state = "cellular_call_yield", error = "mode=$initialMode")
            closeTransport()
            return
        }

        // 3. 并发录音防静音策略与独立双 AudioPolicy 资源声明（全部纳入外层 try/finally 兜底清理）
        val a11yTargetUid = if (captureMicInChild) myUid else expectedHostUid
        val a11yApplied = AtomicBoolean(false)
        val a11yLock = Any()
        val useOplusVip = !captureMicInChild && (myUid == 1000 || myUid == 0) && isOplusDevice()
        var vipResult = true
        val oplusRestored = AtomicBoolean(false)
        val injectorPolicyRef = AtomicReference<InjectorPolicyHandle?>(null)
        val remotePolicyRef = AtomicReference<RemoteCapturePolicyHandle?>(null)
        val policiesUnregistered = AtomicBoolean(false)
        val running = AtomicBoolean(true)
        val remoteCaptureActive = AtomicBoolean(false)
        val stopReason = AtomicReference<String?>(null)
        val ringBuffer = ShortRingBuffer(RING_CAPACITY_SHORTS)
        val upsampler = PcmUpsamplerTo48kStereo()
        val downsampler = PcmDownsamplerTo16kMono()
        val lastTrackDevice = AtomicReference("-")
        val lastMicDevice = AtomicReference("-")
        val lastMicSilenced = AtomicBoolean(false)
        val lastMicRms = AtomicInteger(0)
        val targetUidSet = targetUids.toHashSet()
        val activeTargetRecUid = AtomicInteger(0)
        val activeTargetRecCount = AtomicInteger(0)
        val activeTargetRecDev = AtomicReference("-")
        val lastPreferredClearAtMs = AtomicLong(0L)

        val injectorTrackRef = AtomicReference<AudioTrack?>(null)
        val micRecordRef = AtomicReference<AudioRecord?>(null)
        val remoteRecordRef = AtomicReference<AudioRecord?>(null)
        val remoteRecordExplicitCtxFlag = AtomicBoolean(false)
        val remoteRecordTriedAlternate = AtomicBoolean(false)
        val preferExplicitContext = shouldPreferExplicitContextForUid(myUid)
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        val remoteRecLock = java.lang.Object()
        var remoteReadInProgress = false
        val remoteRecGeneration = AtomicLong(0L)
        val remoteCaptureReadyFlag = AtomicBoolean(false)
        val muteOriginalActiveFlag = AtomicBoolean(false)
        val appliedPolicyRev = AtomicLong(0L)
        val injectClearGen = AtomicLong(0L)
        val activeRemoteUsagesRef = AtomicReference(remoteCaptureUsages)
        val bridgeReadyFlag = AtomicBoolean(false)
        var recCallback: AudioManager.AudioRecordingCallback? = null
        var recCallbackThread: HandlerThread? = null
        var policyLooperThread: HandlerThread? = null
        val deferredReleaseRemoteRecs = ArrayList<AudioRecord>()
        var stdinWatcher: Thread? = null
        var callGuard: Thread? = null

        fun pushTelemetryNow(error: String = "") {
            val queueMs = (ringBuffer.availableShorts() * 1000) / (INJECT_RATE_HZ * INJECT_CHANNELS)
            val recUid = activeTargetRecUid.get()
            sendTelemetry(
                state = if (bridgeReadyFlag.get()) "running" else "initializing",
                micDevice = lastMicDevice.get(),
                trackDevice = lastTrackDevice.get(),
                silenced = lastMicSilenced.get(),
                micRms = lastMicRms.get(),
                queueMs = queueMs,
                targetRecording = recUid > 0,
                recordingTargetUid = recUid,
                activeTargetRecCount = activeTargetRecCount.get(),
                targetRecDevice = activeTargetRecDev.get(),
                remoteCaptureReady = remoteCaptureReadyFlag.get(),
                muteOriginalActive = muteOriginalActiveFlag.get(),
                policyRev = appliedPolicyRev.get(),
                error = error,
            )
        }

        /**
         * 原地重建/热切换 Mix 2 独立 AudioPolicy（下行白名单播放内录/静音），全程零触碰 Mix 1 虚拟麦！
         * P0 防黑洞兜底：若请求 muteOriginal=true 但回环 AudioRecord 创建失败，立刻注销静音策略并回退 LOOP_BACK_AND_RENDER 恢复原声。
         */
        fun reconfigureRemotePolicy(
            usages: List<Int>,
            wantMuteOriginal: Boolean,
            notifyTelemetry: Boolean,
            policyRev: Long? = null,
            expectedGeneration: Long? = null,
        ) {
            if (expectedGeneration != null && remoteRecGeneration.get() != expectedGeneration) {
                return
            }
            val sanitizedUsages = sanitizeRemoteUsages(usages)
            if (expectedGeneration == null) {
                // 宿主主动重配：先在锁外递增代次并唤醒可能阻塞在 READ_BLOCKING 的旧 AudioRecord，杜绝与 remoteCaptureThread 死锁
                val oldRecToStop = remoteRecordRef.get()
                remoteRecGeneration.incrementAndGet()
                runCatching { oldRecToStop?.stop() }
            }

            synchronized(remoteRecLock) {
                if (expectedGeneration != null && remoteRecGeneration.get() != expectedGeneration) {
                    return
                }
                if (expectedGeneration != null) {
                    remoteRecGeneration.incrementAndGet()
                }
                activeRemoteUsagesRef.set(sanitizedUsages)
                val oldRec = remoteRecordRef.getAndSet(null)
                runCatching { oldRec?.stop() }
                // 先注销旧策略让 r_submix 设备立刻解绑，加速阻塞中的 READ_BLOCKING 退出
                val oldPolicy = remotePolicyRef.getAndSet(null)
                if (oldPolicy != null) {
                    runCatching { oldPolicy.unregister(audioManager) }
                }
                // 等待 remoteCaptureThread 从阻塞 read() 退出后再 release；若仍未退出则延后到 read() finally 释放，杜绝原生并发释放竞态
                val waitDeadline = System.currentTimeMillis() + 300L
                while (remoteReadInProgress && System.currentTimeMillis() < waitDeadline) {
                    runCatching { remoteRecLock.wait(25L) }
                }
                if (oldRec != null) {
                    if (remoteReadInProgress) {
                        deferredReleaseRemoteRecs.add(oldRec)
                    } else {
                        runCatching { oldRec.release() }
                    }
                }
                if (!running.get()) {
                    remoteCaptureReadyFlag.set(false)
                    muteOriginalActiveFlag.set(false)
                    return
                }

                val policyLooper = policyLooperThread?.looper ?: Looper.getMainLooper()
                var actualMuted = wantMuteOriginal
                var newPolicy = runCatching {
                    registerRemoteCaptureAudioPolicy(
                        ctx = ctx,
                        am = audioManager,
                        targetUids = targetUids,
                        remoteCaptureUsages = sanitizedUsages,
                        muteOriginalRemote = wantMuteOriginal,
                        looper = policyLooper,
                    )
                }.onFailure { t ->
                    System.err.println("PV_REMOTE_POLICY_WARN: register failed mute=$wantMuteOriginal err=${t.message}")
                }.getOrNull()
                var builtRecord = newPolicy?.let { p ->
                    runCatching { p.createAudioRecordSink(ctx, preferExplicitContext = preferExplicitContext) }
                        .onFailure { t ->
                            System.err.println("PV_REMOTE_POLICY_WARN: createSink failed mute=$wantMuteOriginal err=${t.message}")
                        }
                        .getOrNull()
                }

                if (builtRecord == null && wantMuteOriginal) {
                    // 严禁把目标应用音轨锁进无声黑洞：立刻注销 LOOP_BACK 并回退为 LOOP_BACK_AND_RENDER
                    if (newPolicy != null) {
                        runCatching { newPolicy.unregister(audioManager) }
                    }
                    actualMuted = false
                    newPolicy = runCatching {
                        registerRemoteCaptureAudioPolicy(
                            ctx = ctx,
                            am = audioManager,
                            targetUids = targetUids,
                            remoteCaptureUsages = sanitizedUsages,
                            muteOriginalRemote = false,
                            looper = policyLooper,
                        )
                    }.onFailure { t ->
                        System.err.println("PV_REMOTE_POLICY_WARN: fallback register failed err=${t.message}")
                    }.getOrNull()
                    builtRecord = newPolicy?.let { p ->
                        runCatching { p.createAudioRecordSink(ctx, preferExplicitContext = preferExplicitContext) }
                            .onFailure { t ->
                                System.err.println("PV_REMOTE_POLICY_WARN: fallback createSink failed err=${t.message}")
                            }
                            .getOrNull()
                    }
                }

                if (newPolicy != null && builtRecord != null) {
                    remotePolicyRef.set(newPolicy)
                    remoteRecordRef.set(builtRecord.record)
                    remoteRecordExplicitCtxFlag.set(builtRecord.usedExplicitContext)
                    remoteRecordTriedAlternate.set(false)
                    remoteRecGeneration.incrementAndGet()
                    remoteCaptureReadyFlag.set(true)
                    muteOriginalActiveFlag.set(actualMuted)
                } else {
                    if (newPolicy != null) {
                        runCatching { newPolicy.unregister(audioManager) }
                    }
                    remoteRecordExplicitCtxFlag.set(false)
                    remoteRecordTriedAlternate.set(false)
                    remoteCaptureReadyFlag.set(false)
                    muteOriginalActiveFlag.set(false)
                    System.err.println(
                        "PV_REMOTE_POLICY_WARN: Mix2 unavailable policy=${newPolicy != null} sink=${builtRecord != null} uid=$myUid",
                    )
                }
                if (policyRev != null) {
                    appliedPolicyRev.set(policyRev)
                }
            }
            if (notifyTelemetry && running.get()) {
                pushTelemetryNow()
            }
        }

        fun updateActiveTargetRecording(configs: List<AudioRecordingConfiguration>, pushOnChange: Boolean) {
            val matched = findActiveTargetRecordings(configs, targetUidSet)
            val matchedUid = matched.firstUid
            val matchedCount = matched.distinctUidCount
            val matchedDev = matched.firstDevice
            val matchedDevName = formatDevice(matchedDev)

            val prevUid = activeTargetRecUid.getAndSet(matchedUid)
            val prevCount = activeTargetRecCount.getAndSet(matchedCount)
            val prevDev = activeTargetRecDev.getAndSet(matchedDevName)

            // 若白名单目标 App 在 VoIP 中被系统 PreferredDevice 抢路由到了非 r_submix，带 5s 冷却按需清除一次（防 12 次/秒 Binder 轰炸）
            if (matchedUid > 0 && matchedDev != null && matchedDev.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                val nowMs = System.currentTimeMillis()
                val devChanged = prevUid != matchedUid || prevDev != matchedDevName
                val lastCleared = lastPreferredClearAtMs.get()
                if (devChanged || (nowMs - lastCleared) >= 5_000L) {
                    if (lastPreferredClearAtMs.compareAndSet(lastCleared, nowMs)) {
                        clearCapturePresetPreferredDevices(audioManager)
                    }
                }
            }

            if (pushOnChange && (prevUid != matchedUid || prevCount != matchedCount || prevDev != matchedDevName) && running.get()) {
                pushTelemetryNow()
            }
        }

        fun cleanupSystemPolicies() {
            if (policiesUnregistered.compareAndSet(false, true)) {
                synchronized(remoteRecLock) {
                    runCatching { remotePolicyRef.getAndSet(null)?.unregister(audioManager) }
                }
                runCatching { injectorPolicyRef.getAndSet(null)?.unregister(audioManager) }
            }
            synchronized(a11yLock) {
                if (a11yApplied.getAndSet(false)) {
                    setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = false)
                }
            }
            if (useOplusVip && oplusRestored.compareAndSet(false, true)) {
                setOplusRecordPriority(audioManager, expectedHostUid, 0)
            }
        }

        fun requestStop(reason: String) {
            stopReason.compareAndSet(null, reason)
            if (!running.compareAndSet(true, false)) return
            injectorTrackRef.get()?.let { t ->
                runCatching { t.pause() }
                runCatching { t.flush() }
                runCatching { t.stop() }
            }
            runCatching { micRecordRef.get()?.stop() }
            remoteRecGeneration.incrementAndGet()
            runCatching { remoteRecordRef.get()?.stop() }
            closeTransport()
        }

        try {
            if (setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = true)) {
                a11yApplied.set(true)
            }
            vipResult = if (useOplusVip) {
                setOplusRecordPriority(audioManager, expectedHostUid, 3)
            } else {
                true
            }

            // 启动真实泵消息的专用 Looper 线程，供 AudioPolicy 回调与物理麦路由监听安全消费（独立 app_process 主线程不跑 Looper.loop()）
            val policyHt = HandlerThread("pv-policy-looper").apply { start() }
            policyLooperThread = policyHt
            val policyLooper = policyHt.looper

            // 4. 注册独立 Mix 1 AudioPolicy（上行虚拟麦注入，整桥生命周期只注册一次，切场景/开关译文播报永不注销！）
            val injectorPolicy = registerInjectorAudioPolicy(ctx, audioManager, targetUids, policyLooper)
            injectorPolicyRef.set(injectorPolicy)

            // socket 模式下的 stdin EOF 守护线程：宿主进程退出即刻自我清理
            stdinWatcher = if (socket != null) {
                Thread({
                    try {
                        val scratch = ByteArray(64)
                        while (running.get()) {
                            val n = rawStdin.read(scratch)
                            if (n == -1) {
                                requestStop("stdin_eof")
                                break
                            }
                        }
                    } catch (_: Throwable) {
                        requestStop("stdin_err")
                    }
                }, "pv-stdin-watch").apply {
                    isDaemon = true
                    start()
                }
            } else {
                null
            }

            // 蜂窝通话保护守护线程：保护大肥鱼 AI 外呼/来电代接与普通通话，同时兜底刷新目标录音状态与低频遥测
            callGuard = Thread({
                var lastMode = initialMode
                var guardTicks = 0
                while (running.get()) {
                    try {
                        Thread.sleep(250)
                        if (!running.get()) break
                        val mode = audioManager.mode
                        if (isCellularCallMode(mode)) {
                            sendTelemetry(state = "cellular_call_yield", error = "mode=$mode")
                            requestStop("cellular_call_yield")
                            break
                        }
                        if (mode != lastMode) {
                            lastMode = mode
                            if (mode == AudioManager.MODE_IN_COMMUNICATION) {
                                lastPreferredClearAtMs.set(System.currentTimeMillis())
                                clearCapturePresetPreferredDevices(audioManager)
                            }
                        }
                        runCatching {
                            val activeRecs = audioManager.activeRecordingConfigurations
                            updateActiveTargetRecording(activeRecs, pushOnChange = true)
                            if (!captureMicInChild) {
                                val hostSilenced = activeRecs.any { cfg ->
                                    val uid = runCatching {
                                        AudioRecordingConfiguration::class.java.getMethod("getClientUid").invoke(cfg) as? Int
                                    }.getOrNull()
                                    uid == expectedHostUid && cfg.isClientSilenced
                                }
                                lastMicSilenced.set(hostSilenced)
                            }
                        }
                        guardTicks++
                        // 按需补刷并发放行：仅在检测到物理麦被系统静音时才重下发 a11y + OPLUS 白名单（1s 冷却），正常态零额外 IPC
                        if (lastMicSilenced.get() && guardTicks % 4 == 0 && running.get()) {
                            synchronized(a11yLock) {
                                if (running.get() && setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = true)) {
                                    a11yApplied.set(true)
                                }
                            }
                            if (useOplusVip && running.get()) {
                                setOplusRecordPriority(audioManager, expectedHostUid, 3)
                            }
                        }
                        if (guardTicks % 2 == 0) {
                            val track = injectorTrackRef.get()
                            val dev = if (track != null) formatDevice(runCatching { track.routedDevice }.getOrNull()) else lastTrackDevice.get()
                            lastTrackDevice.set(dev)
                            pushTelemetryNow()
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (t: Throwable) {
                        System.err.println("PV_CALL_GUARD_WARN: ${t.message}")
                        try {
                            Thread.sleep(200)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }, "pv-call-guard").apply {
                isDaemon = true
                start()
            }

            // 先建 Mix 1 虚拟麦注入轨并校验真实进入 PLAYSTATE_PLAYING（严管 ROM 创建成功但 play() 被拒时自动切换备用建轨方式）
            val track = injectorPolicy.createAndPlayAudioTrackSource(ctx, preferExplicitContext = preferExplicitContext)
            injectorTrackRef.set(track)

            // 注册独立 Mix 2 AudioPolicy（白名单播放内录/静音，支持运行中原地热切换零打断 Mix 1）
            reconfigureRemotePolicy(remoteCaptureUsages, muteOriginalRemote, notifyTelemetry = false)

            // 注册零 Hook 系统录音回调，毫秒级感知白名单目标 App（如微信）开始/结束录音
            runCatching {
                val ht = HandlerThread("pv-rec-cb").apply { start() }
                recCallbackThread = ht
                val cb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                        updateActiveTargetRecording(configs, pushOnChange = true)
                    }
                }
                recCallback = cb
                audioManager.registerAudioRecordingCallback(cb, Handler(ht.looper))
                updateActiveTargetRecording(audioManager.activeRecordingConfigurations, pushOnChange = false)
            }

            // Shizuku 免 Root 模式：在 uid=2000 子进程内采集物理麦克风（16kHz MONO PCM16），经管道回传宿主
            val micCaptureThread = if (captureMicInChild) {
                val micMinBuf = AudioRecord.getMinBufferSize(
                    MIC_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                require(micMinBuf > 0) { "无法获取麦克风缓冲区大小（$micMinBuf）" }
                val micBuilder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MIC_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(micMinBuf, MIC_CHUNK_BYTES * 8))
                    .setContext(ctx)
                    .setPrivacySensitive(false)
                val micRec = micBuilder.build()
                if (micRec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { micRec.release() }
                    throw IllegalStateException("Shizuku 子进程麦克风初始化失败（state=${micRec.state}）")
                }
                micRecordRef.set(micRec)
                micRec.startRecording()
                if (micRec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    micRecordRef.compareAndSet(micRec, null)
                    runCatching { micRec.stop() }
                    runCatching { micRec.release() }
                    throw IllegalStateException(
                        "Shizuku 子进程麦克风启动被系统拒绝（recordingState=${micRec.recordingState}）",
                    )
                }

                val routedDevRef = AtomicReference<AudioDeviceInfo?>(runCatching { micRec.routedDevice }.getOrNull())
                val micRoutingListener = AudioRouting.OnRoutingChangedListener { router ->
                    val d = runCatching { router.routedDevice }.getOrNull()
                    routedDevRef.set(d)
                    lastMicDevice.set(formatDevice(d))
                }
                runCatching { micRec.addOnRoutingChangedListener(micRoutingListener, Handler(policyLooper)) }

                Thread({
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    val buf = ByteArray(MIC_CHUNK_BYTES)
                    val btGainNormalizer = BtScoMicGainNormalizer()
                    var ticks = 0
                    var consecutiveErrors = 0
                    try {
                        while (running.get()) {
                            val read = runCatching { micRec.read(buf, 0, buf.size) }.getOrDefault(-1)
                            if (read <= 0) {
                                if (!running.get()) break
                                consecutiveErrors++
                                if (consecutiveErrors >= 25) {
                                    System.err.println("PV_BRIDGE_FATAL: Shizuku 子进程物理麦读取异常中断（code=$read）")
                                    requestStop("mic_read_err_$read")
                                    break
                                }
                                try {
                                    Thread.sleep(20)
                                } catch (_: InterruptedException) {
                                    break
                                }
                                continue
                            }
                            consecutiveErrors = 0
                            if (ticks % 10 == 0 || routedDevRef.get() == null) {
                                val dev = runCatching { micRec.routedDevice }.getOrNull()
                                routedDevRef.set(dev)
                                lastMicDevice.set(formatDevice(dev))
                            }
                            btGainNormalizer.processInPlace(
                                bytes = buf,
                                length = read,
                                active = BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(routedDevRef.get()?.type),
                            )
                            val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                            runCatching {
                                sendFrame(AudioBridgeProtocol.TYPE_MIC_PCM_16K, payload)
                            }.onFailure {
                                if (running.get()) requestStop("mic_write_failed")
                                break
                            }
                            if (ticks % 10 == 0) {
                                lastMicRms.set(PcmMath.computeRmsPcm16Le(buf, read))
                                val sil = runCatching {
                                    micRec.activeRecordingConfiguration?.isClientSilenced == true
                                }.getOrDefault(false)
                                lastMicSilenced.set(sil)
                            }
                            ticks++
                        }
                    } finally {
                        runCatching { micRec.removeOnRoutingChangedListener(micRoutingListener) }
                        runCatching { micRec.stop() }
                    }
                }, "pv-child-mic").apply {
                    isDaemon = true
                    start()
                }
            } else {
                null
            }

            // 启动即清除一次 VOICE_COMMUNICATION 系统首选采集设备，确保后续实时语音通话直达 AudioPolicyMix（r_submix）
            lastPreferredClearAtMs.set(System.currentTimeMillis())
            clearCapturePresetPreferredDevices(audioManager)

            // 注入轨与必要物理麦均已就绪，正式置位 bridgeReadyFlag 并向宿主发送首个 running 遥测（修复 C04）
            bridgeReadyFlag.set(true)
            pushTelemetryNow(
                error = if ((useOplusVip && vipResult) || a11yApplied.get()) "" else "concurrency_boost_fallback",
            )

            // 白名单目标应用播放音轨捕获线程（常驻轻量监听，支持 Mix 2 原地热切换且关闭内录时零 CPU 功耗）
            val remoteCaptureThread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                val readBuf = ShortArray(INJECT_CHUNK_FRAMES * INJECT_CHANNELS) // 20ms @ 48kHz stereo = 1920 shorts
                var currentRec: AudioRecord? = null
                var currentGen = -1L
                var recordingNow = false
                var consecutiveReadErrs = 0
                var degradedBackoff = false

                // 启动或读帧失败时，在同一 Mix 2 策略下原地切换到另一种 AudioRecord 构造路径自愈一次（每策略最多切换一次防抖）。
                // 返回值：0L=切换成功；-1L=已被取消/已被新策略替换（调用方直接跳过）；>0L=切换失败后的新代次（供静音降级保序校验）。
                fun trySwapAlternateRemoteRecord(expectedRec: AudioRecord, expectedGen: Long, reason: String): Long {
                    return synchronized(remoteRecLock) {
                        if (!running.get() || !remoteCaptureActive.get() ||
                            remoteRecGeneration.get() != expectedGen ||
                            remoteRecordRef.get() !== expectedRec ||
                            remoteRecordTriedAlternate.get()
                        ) {
                            return@synchronized -1L
                        }
                        val policy = remotePolicyRef.get() ?: return@synchronized -1L
                        remoteRecordTriedAlternate.set(true)
                        val wasExplicit = remoteRecordExplicitCtxFlag.get()
                        // r_submix 同一注册地址仅允许单 AudioRecord 绑定：先停释旧坏轨再绑定备用轨
                        remoteRecordRef.set(null)
                        runCatching { expectedRec.stop() }
                        runCatching { expectedRec.release() }
                        val alt = runCatching {
                            policy.createAlternateAudioRecordSink(ctx, currentUsedExplicitContext = wasExplicit)
                        }.onFailure { t ->
                            System.err.println("PV_REMOTE_CAPTURE_WARN: alternate sink failed reason=$reason err=${t.message}")
                        }.getOrNull()
                        val nextGen = remoteRecGeneration.incrementAndGet()
                        if (alt != null) {
                            remoteRecordRef.set(alt.record)
                            remoteRecordExplicitCtxFlag.set(alt.usedExplicitContext)
                            remoteCaptureReadyFlag.set(true)
                            System.err.println(
                                "PV_REMOTE_CAPTURE_INFO: swapped sink explicitCtx=$wasExplicit->${alt.usedExplicitContext} reason=$reason",
                            )
                            0L
                        } else {
                            System.err.println("PV_REMOTE_CAPTURE_WARN: alternate sink unavailable reason=$reason")
                            nextGen
                        }
                    }
                }

                while (running.get()) {
                    val want = remoteCaptureActive.get()
                    if (!want) {
                        consecutiveReadErrs = 0
                        degradedBackoff = false
                        downsampler.reset()
                        if (recordingNow && currentRec != null) {
                            synchronized(remoteRecLock) {
                                if (remoteRecGeneration.get() == currentGen && remoteRecordRef.get() === currentRec) {
                                    runCatching { currentRec.stop() }
                                }
                            }
                            recordingNow = false
                        }
                        try {
                            Thread.sleep(40)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    val snapshotPair = synchronized(remoteRecLock) {
                        remoteRecordRef.get() to remoteRecGeneration.get()
                    }
                    val rec = snapshotPair.first
                    val gen = snapshotPair.second
                    if (rec == null) {
                        currentRec = null
                        currentGen = gen
                        recordingNow = false
                        try {
                            Thread.sleep(if (degradedBackoff) 1_000L else 50L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (rec !== currentRec || gen != currentGen) {
                        currentRec = rec
                        currentGen = gen
                        recordingNow = false
                        consecutiveReadErrs = 0
                        degradedBackoff = false
                        downsampler.reset()
                    }

                    if (!recordingNow) {
                        var canceledOrSwapped = false
                        var startRecState = -1
                        var startErrMsg: String? = null
                        val ok = synchronized(remoteRecLock) {
                            if (!remoteCaptureActive.get() || !running.get() ||
                                remoteRecGeneration.get() != currentGen || remoteRecordRef.get() !== rec
                            ) {
                                canceledOrSwapped = true
                                false
                            } else {
                                runCatching {
                                    rec.startRecording()
                                    startRecState = rec.recordingState
                                    startRecState == AudioRecord.RECORDSTATE_RECORDING
                                }.onFailure { t ->
                                    startErrMsg = t.message
                                }.getOrDefault(false)
                            }
                        }
                        if (!ok) {
                            if (canceledOrSwapped || !running.get()) continue
                            consecutiveReadErrs++
                            if (consecutiveReadErrs == 1) {
                                System.err.println(
                                    "PV_REMOTE_CAPTURE_WARN: startRecording rejected state=$startRecState explicitCtx=${remoteRecordExplicitCtxFlag.get()} err=$startErrMsg",
                                )
                            }
                            if (consecutiveReadErrs >= 2 && !remoteRecordTriedAlternate.get()) {
                                val swapRes = trySwapAlternateRemoteRecord(rec, currentGen, "start_rejected_$startRecState")
                                if (swapRes <= 0L) {
                                    consecutiveReadErrs = 0
                                    continue
                                }
                                // 备用轨也无法建立时按精确代次立刻走降级恢复，绝不覆盖宿主并发新策略
                                if (muteOriginalActiveFlag.get() && running.get()) {
                                    reconfigureRemotePolicy(
                                        usages = activeRemoteUsagesRef.get(),
                                        wantMuteOriginal = false,
                                        notifyTelemetry = true,
                                        expectedGeneration = swapRes,
                                    )
                                } else if (remoteRecGeneration.get() == swapRes) {
                                    remoteCaptureReadyFlag.set(false)
                                    pushTelemetryNow(error = "remote_capture_start_failed")
                                }
                                degradedBackoff = true
                                consecutiveReadErrs = 0
                                continue
                            }
                            if (consecutiveReadErrs >= 6) {
                                // 处于原声静音态但回环无法开录：仅在代次仍为 currentGen 时自愈回退为 LOOP_BACK_AND_RENDER 恢复原声，绝不覆盖宿主新策略！
                                if (muteOriginalActiveFlag.get() && running.get()) {
                                    reconfigureRemotePolicy(
                                        usages = activeRemoteUsagesRef.get(),
                                        wantMuteOriginal = false,
                                        notifyTelemetry = true,
                                        expectedGeneration = currentGen,
                                    )
                                } else {
                                    remoteCaptureReadyFlag.set(false)
                                    pushTelemetryNow(error = "remote_capture_start_failed")
                                }
                                degradedBackoff = true
                                consecutiveReadErrs = 0
                            }
                            try {
                                Thread.sleep(resolveRemoteCaptureRetryDelayMs(degraded = degradedBackoff, isStartFailure = true))
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        consecutiveReadErrs = 0
                        degradedBackoff = false
                        recordingNow = true
                    }

                    val canRead = synchronized(remoteRecLock) {
                        if (!running.get() || !remoteCaptureActive.get() ||
                            remoteRecGeneration.get() != currentGen || remoteRecordRef.get() !== rec
                        ) {
                            false
                        } else {
                            remoteReadInProgress = true
                            true
                        }
                    }
                    if (!canRead) {
                        recordingNow = false
                        continue
                    }
                    val readShorts = try {
                        runCatching {
                            rec.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                        }.getOrDefault(-1)
                    } finally {
                        val toReleaseDeferred = synchronized(remoteRecLock) {
                            remoteReadInProgress = false
                            remoteRecLock.notifyAll()
                            if (deferredReleaseRemoteRecs.isNotEmpty()) {
                                val copy = deferredReleaseRemoteRecs.toList()
                                deferredReleaseRemoteRecs.clear()
                                copy
                            } else {
                                emptyList()
                            }
                        }
                        toReleaseDeferred.forEach { old -> runCatching { old.release() } }
                    }
                    if (readShorts <= 0) {
                        if (!running.get()) break
                        val stoppedOrSwapped = !remoteCaptureActive.get() ||
                            remoteRecGeneration.get() != currentGen ||
                            runCatching { rec.recordingState != AudioRecord.RECORDSTATE_RECORDING }.getOrDefault(false)
                        if (stoppedOrSwapped) {
                            recordingNow = false
                            consecutiveReadErrs = 0
                        } else {
                            consecutiveReadErrs++
                            if (consecutiveReadErrs == 1) {
                                System.err.println(
                                    "PV_REMOTE_CAPTURE_WARN: read failed code=$readShorts explicitCtx=${remoteRecordExplicitCtxFlag.get()}",
                                )
                            }
                            if (consecutiveReadErrs >= 5 && !remoteRecordTriedAlternate.get()) {
                                recordingNow = false
                                val swapRes = trySwapAlternateRemoteRecord(rec, currentGen, "read_err_$readShorts")
                                if (swapRes <= 0L) {
                                    consecutiveReadErrs = 0
                                    continue
                                }
                                if (muteOriginalActiveFlag.get() && running.get()) {
                                    reconfigureRemotePolicy(
                                        usages = activeRemoteUsagesRef.get(),
                                        wantMuteOriginal = false,
                                        notifyTelemetry = true,
                                        expectedGeneration = swapRes,
                                    )
                                } else if (remoteRecGeneration.get() == swapRes) {
                                    remoteCaptureReadyFlag.set(false)
                                    pushTelemetryNow(error = "remote_capture_read_failed")
                                }
                                degradedBackoff = true
                                consecutiveReadErrs = 0
                                continue
                            }
                            if (consecutiveReadErrs >= 15) {
                                if (muteOriginalActiveFlag.get() && running.get()) {
                                    reconfigureRemotePolicy(
                                        usages = activeRemoteUsagesRef.get(),
                                        wantMuteOriginal = false,
                                        notifyTelemetry = true,
                                        expectedGeneration = currentGen,
                                    )
                                } else {
                                    remoteCaptureReadyFlag.set(false)
                                    pushTelemetryNow(error = "remote_capture_read_failed")
                                }
                                degradedBackoff = true
                                consecutiveReadErrs = 0
                                recordingNow = false
                            }
                            try {
                                Thread.sleep(resolveRemoteCaptureRetryDelayMs(degraded = degradedBackoff, isStartFailure = false))
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        continue
                    }
                    consecutiveReadErrs = 0
                    degradedBackoff = false
                    if (running.get() && remoteCaptureActive.get() &&
                        remoteRecGeneration.get() == currentGen && remoteRecordRef.get() === rec
                    ) {
                        if (remoteCaptureReadyFlag.compareAndSet(false, true)) {
                            pushTelemetryNow(error = "")
                        }
                    }
                    val pcm16k = downsampler.stereo48kToMono16kLe(readBuf, readShorts)
                    if (pcm16k.isNotEmpty() && remoteCaptureActive.get() && remoteRecGeneration.get() == currentGen) {
                        runCatching {
                            sendFrame(AudioBridgeProtocol.TYPE_REMOTE_PLAYBACK_PCM_16K, pcm16k)
                        }
                    }
                }
                if (recordingNow && currentRec != null) {
                    synchronized(remoteRecLock) {
                        if (remoteRecordRef.get() === currentRec) {
                            runCatching { currentRec.stop() }
                        }
                    }
                }
            }, "pv-remote-capture").apply {
                isDaemon = true
                start()
            }

            // 持续向 r_submix AudioTrack 泵送 20ms 帧（提升至音频实时优先级，循环内零 Binder IPC 与零 Socket 阻塞）
            val injectorThread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                val chunk = ShortArray(INJECT_CHUNK_FRAMES * INJECT_CHANNELS)
                var consecutiveZeroWrites = 0
                while (running.get()) {
                    val clearGenAtRead = injectClearGen.get()
                    ringBuffer.readOrSilence(chunk, useComfortNoise = true)
                    var offset = 0
                    var fatalWrite = false
                    while (offset < chunk.size && running.get()) {
                        if (injectClearGen.get() != clearGenAtRead) {
                            // 收到清队指令，立刻放弃旧帧剩余尾部防止旧声反灌
                            break
                        }
                        val written = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            requestStop("track_write_err_$written")
                            fatalWrite = true
                            break
                        }
                        if (written == 0) {
                            if (!running.get()) break
                            consecutiveZeroWrites++
                            if (consecutiveZeroWrites >= 25) {
                                requestStop("track_write_zero")
                                fatalWrite = true
                                break
                            }
                            try {
                                Thread.sleep(10)
                            } catch (_: InterruptedException) {
                                fatalWrite = true
                                break
                            }
                        } else {
                            consecutiveZeroWrites = 0
                            offset += written
                        }
                    }
                    if (fatalWrite) break
                }
            }, "pv-inject-writer").apply { start() }

            // 主线程：接收宿主的音频注入与控制指令
            while (running.get()) {
                val frame = try {
                    AudioBridgeProtocol.readFrame(input)
                } catch (_: Throwable) {
                    null
                }
                if (frame == null) {
                    requestStop("host_eof")
                    break
                }
                when (frame.type) {
                    AudioBridgeProtocol.TYPE_INJECT_PCM_24K -> {
                        val stereo48k = upsampler.mono24kLeToStereo48k(frame.payload)
                        ringBuffer.write(stereo48k)
                    }
                    AudioBridgeProtocol.TYPE_INJECT_PCM_16K -> {
                        val stereo48k = upsampler.mono16kLeToStereo48k(frame.payload)
                        ringBuffer.write(stereo48k)
                    }
                    AudioBridgeProtocol.TYPE_CLEAR_QUEUE -> {
                        injectClearGen.incrementAndGet()
                        ringBuffer.clear()
                        upsampler.reset()
                    }
                    AudioBridgeProtocol.TYPE_SET_REMOTE_CAPTURE -> {
                        val on = frame.payload.isNotEmpty() && frame.payload[0].toInt() != 0
                        val prev = remoteCaptureActive.getAndSet(on)
                        // 关闭内录时立即 stop() 唤醒阻塞在 READ_BLOCKING 的采集线程，毫秒级释放音频焦点
                        if (prev && !on) {
                            runCatching { remoteRecordRef.get()?.stop() }
                        }
                    }
                    AudioBridgeProtocol.TYPE_RECONFIG_REMOTE_POLICY -> {
                        val cfg = runCatching {
                            JSONObject(frame.payload.toString(Charsets.UTF_8))
                        }.getOrNull()
                        if (cfg != null) {
                            val usagesArr = cfg.optJSONArray("usages")
                            val newUsages = buildList {
                                if (usagesArr != null) {
                                    for (i in 0 until usagesArr.length()) {
                                        val u = usagesArr.optInt(i, -1)
                                        if (u in ALLOWED_REMOTE_USAGES) add(u)
                                    }
                                }
                            }
                            val newMute = cfg.optBoolean("muteOriginal", false)
                            val newPolicyRev = if (cfg.has("policyRev")) cfg.optLong("policyRev", 0L) else null
                            reconfigureRemotePolicy(
                                usages = newUsages,
                                wantMuteOriginal = newMute,
                                notifyTelemetry = true,
                                policyRev = newPolicyRev,
                            )
                        }
                    }
                    AudioBridgeProtocol.TYPE_CLOSE -> {
                        requestStop("host_close")
                        break
                    }
                }
            }

            // 先停守护线程与监听回调，再注销系统策略与并发放行，杜绝退出瞬间重下发 a11y 白名单
            running.set(false)
            callGuard.interrupt()
            runCatching { callGuard.join(300) }
            recCallback?.let { cb -> runCatching { audioManager.unregisterAudioRecordingCallback(cb) } }
            recCallback = null
            cleanupSystemPolicies()
            injectorThread.interrupt()
            runCatching { injectorThread.join(500) }
            micCaptureThread?.interrupt()
            runCatching { micCaptureThread?.join(400) }
            remoteCaptureThread.interrupt()
            runCatching { remoteCaptureThread.join(400) }
        } finally {
            running.set(false)
            remoteCaptureActive.set(false)
            callGuard?.interrupt()
            runCatching { callGuard?.join(200) }
            recCallback?.let { cb -> runCatching { audioManager.unregisterAudioRecordingCallback(cb) } }
            recCallback = null
            cleanupSystemPolicies()
            runCatching { recCallbackThread?.quitSafely() }
            recCallbackThread = null
            val trackToRelease = injectorTrackRef.getAndSet(null)
            runCatching { trackToRelease?.pause() }
            runCatching { trackToRelease?.flush() }
            runCatching { trackToRelease?.stop() }
            runCatching { trackToRelease?.release() }
            val micRecToRelease = micRecordRef.getAndSet(null)
            runCatching { micRecToRelease?.stop() }
            runCatching { micRecToRelease?.release() }
            val (remoteRecToRelease, deferredRecs) = synchronized(remoteRecLock) {
                val r = remoteRecordRef.getAndSet(null)
                runCatching { r?.stop() }
                val waitDeadline = System.currentTimeMillis() + 250L
                while (remoteReadInProgress && System.currentTimeMillis() < waitDeadline) {
                    runCatching { remoteRecLock.wait(25L) }
                }
                if (remoteReadInProgress) {
                    if (r != null) deferredReleaseRemoteRecs.add(r)
                    null to emptyList()
                } else {
                    val def = deferredReleaseRemoteRecs.toList()
                    deferredReleaseRemoteRecs.clear()
                    r to def
                }
            }
            runCatching { remoteRecToRelease?.release() }
            deferredRecs.forEach { old -> runCatching { old.release() } }
            runCatching { policyLooperThread?.quitSafely() }
            policyLooperThread = null
            closeTransport()
            stdinWatcher?.interrupt()
        }
    }

    private data class ActiveTargetRecordingInfo(
        val firstUid: Int,
        val distinctUidCount: Int,
        val firstDevice: AudioDeviceInfo?,
    )

    private fun findActiveTargetRecordings(
        configs: List<AudioRecordingConfiguration>,
        targetUidSet: Set<Int>,
    ): ActiveTargetRecordingInfo {
        var firstUid = 0
        var firstDev: AudioDeviceInfo? = null
        val matchedUids = HashSet<Int>()
        for (cfg in configs) {
            val uid = runCatching {
                AudioRecordingConfiguration::class.java.getMethod("getClientUid").invoke(cfg) as? Int
            }.getOrNull() ?: continue
            if (uid in targetUidSet) {
                if (firstUid == 0) {
                    firstUid = uid
                    firstDev = cfg.audioDevice
                }
                matchedUids.add(uid)
            }
        }
        return ActiveTargetRecordingInfo(
            firstUid = firstUid,
            distinctUidCount = matchedUids.size,
            firstDevice = firstDev,
        )
    }

    /**
     * 清除 `VOICE_COMMUNICATION` / `DEFAULT` / `MIC` 的系统 PreferredDevice（@SystemApi，零 Hook）：
     * - AOSP EngineBase::getInputDeviceForAttributes 会先返回 PreferredDevice（如蓝牙 SCO）而跳过 AudioPolicyMix；
     * - 清除后白名单 App 立刻命中我们的 r_submix AudioPolicyMix，非白名单 App（含大肥鱼）自动按默认规则路由不受影响。
     */
    private fun clearCapturePresetPreferredDevices(audioManager: AudioManager) {
        val presets = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
        )
        val clearMethod = runCatching {
            AudioManager::class.java.getMethod("clearPreferredDevicesForCapturePreset", Int::class.javaPrimitiveType)
        }.getOrNull() ?: return
        for (preset in presets) {
            runCatching { clearMethod.invoke(audioManager, preset) }
        }
    }

    private fun isOplusDevice(): Boolean {
        val m = Build.MANUFACTURER.orEmpty().lowercase()
        val b = Build.BRAND.orEmpty().lowercase()
        return m in setOf("oneplus", "oppo", "realme", "oplus") ||
            b in setOf("oneplus", "oppo", "realme", "oplus")
    }

    private fun setOplusRecordPriority(audioManager: AudioManager, uid: Int, priority: Int): Boolean {
        val param = "OPLUS_SET_ALLOWED_APP_RECORD=$uid|$priority"
        val appliedViaPolicyService = runCatching {
            val smCls = Class.forName("android.os.ServiceManager")
            val binder = smCls.getMethod("getService", String::class.java).invoke(null, "media.audio_policy")
                ?: return@runCatching false
            val stubCls = Class.forName("android.media.IAudioPolicyService\$Stub")
            val svc = stubCls.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                ?: return@runCatching false
            svc.javaClass.getMethod("setParameters", String::class.java).invoke(svc, param)
            true
        }.getOrDefault(false)
        if (!appliedViaPolicyService) {
            runCatching { audioManager.setParameters(param) }
        }
        return appliedViaPolicyService
    }

    private fun isCellularCallMode(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_CALL_SCREENING ||
            mode == AudioManager.MODE_CALL_REDIRECT

    private data class BuiltRecordSink(
        val record: AudioRecord,
        val usedExplicitContext: Boolean,
    )

    private class InjectorPolicyHandle(
        private val policyObj: Any,
        private val injectorMixObj: Any,
        private val policyCls: Class<*>,
        private val mixCls: Class<*>,
    ) {
        @SuppressLint("MissingPermission", "WrongConstant")
        fun createAndPlayAudioTrackSource(ctx: Context, preferExplicitContext: Boolean): AudioTrack {
            val attempts: List<() -> Result<AudioTrack>> = if (preferExplicitContext) {
                listOf(
                    { createViaExplicitContext(ctx) },
                    { createViaPolicyApi() },
                )
            } else {
                listOf(
                    { createViaPolicyApi() },
                    { createViaExplicitContext(ctx) },
                )
            }
            var firstErr: Throwable? = null
            for (attempt in attempts) {
                val res = attempt()
                val track = res.getOrNull()
                if (track != null) {
                    val playOk = runCatching {
                        track.play()
                        track.playState == AudioTrack.PLAYSTATE_PLAYING
                    }.onFailure { t ->
                        if (firstErr == null) firstErr = t
                    }.getOrDefault(false)
                    if (playOk) {
                        return track
                    }
                    if (firstErr == null) {
                        firstErr = IllegalStateException("AudioTrack playState=${track.playState}")
                    }
                    runCatching { track.stop() }
                    runCatching { track.release() }
                } else {
                    val err = res.exceptionOrNull()
                    if (firstErr == null && err != null) firstErr = err
                }
            }
            throw firstErr ?: IllegalStateException("createAudioTrackSource failed")
        }

        private fun createViaPolicyApi(): Result<AudioTrack> = runCatching {
            val m = policyCls.getMethod("createAudioTrackSource", mixCls)
            val t = m.invoke(policyObj, injectorMixObj) as? AudioTrack
            if (t != null && t.state == AudioTrack.STATE_INITIALIZED) {
                t
            } else {
                runCatching { t?.release() }
                throw IllegalStateException("AudioTrack state=${t?.state}")
            }
        }

        @SuppressLint("MissingPermission", "WrongConstant")
        private fun createViaExplicitContext(ctx: Context): Result<AudioTrack> = runCatching {
            // 显式绑定 Context（AttributionSource）按 AOSP r_submix 地址标签直建，
            // 解决 uid=2000 下框架 createAudioTrackSource 未传 Context 导致严管 ROM 归属校验被拒的问题。
            val registration = mixCls.getMethod("getRegistration").invoke(injectorMixObj) as? String
            if (registration.isNullOrBlank()) {
                throw IllegalStateException("AudioMix registration blank")
            }
            val mixFormat = runCatching {
                mixCls.getMethod("getFormat").invoke(injectorMixObj) as? AudioFormat
            }.getOrNull() ?: AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(INJECT_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            val attrBuilder = AudioAttributes.Builder().setUsage(15) // AudioAttributes.USAGE_VIRTUAL_SOURCE
            AudioAttributes.Builder::class.java
                .getMethod("addTag", String::class.java)
                .invoke(attrBuilder, "addr=$registration")
            val attrs = attrBuilder.build()
            val minBuf = AudioTrack.getMinBufferSize(
                mixFormat.sampleRate,
                mixFormat.channelMask,
                mixFormat.encoding,
            ).coerceAtLeast(INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2)
            val bufSize = maxOf(minBuf, INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2 * 2)

            var lastErr: Throwable? = null
            for (perfMode in intArrayOf(
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY,
                AudioTrack.PERFORMANCE_MODE_NONE,
            )) {
                val candidate = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(mixFormat)
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(perfMode)
                        .setContext(ctx)
                        .build()
                }.onFailure { lastErr = it }.getOrNull()
                if (candidate != null && candidate.state == AudioTrack.STATE_INITIALIZED) {
                    return@runCatching candidate
                }
                runCatching { candidate?.release() }
            }
            throw lastErr ?: IllegalStateException("Explicit Context AudioTrack init failed")
        }

        fun unregister(am: AudioManager) {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyCls).invoke(am, policyObj)
        }
    }

    private class RemoteCapturePolicyHandle(
        private val policyObj: Any,
        private val captureMixObj: Any,
        private val policyCls: Class<*>,
        private val mixCls: Class<*>,
    ) {
        @SuppressLint("MissingPermission")
        fun createAudioRecordSink(ctx: Context, preferExplicitContext: Boolean): BuiltRecordSink? {
            if (preferExplicitContext) {
                createViaExplicitContext(ctx)?.let { return BuiltRecordSink(it, usedExplicitContext = true) }
                createViaPolicyApi()?.let { return BuiltRecordSink(it, usedExplicitContext = false) }
            } else {
                createViaPolicyApi()?.let { return BuiltRecordSink(it, usedExplicitContext = false) }
                createViaExplicitContext(ctx)?.let { return BuiltRecordSink(it, usedExplicitContext = true) }
            }
            return null
        }

        @SuppressLint("MissingPermission")
        fun createAlternateAudioRecordSink(ctx: Context, currentUsedExplicitContext: Boolean): BuiltRecordSink? =
            if (currentUsedExplicitContext) {
                createViaPolicyApi()?.let { BuiltRecordSink(it, usedExplicitContext = false) }
            } else {
                createViaExplicitContext(ctx)?.let { BuiltRecordSink(it, usedExplicitContext = true) }
            }

        private fun createViaPolicyApi(): AudioRecord? {
            val primary = runCatching {
                val m = policyCls.getMethod("createAudioRecordSink", mixCls)
                m.invoke(policyObj, captureMixObj) as? AudioRecord
            }.getOrNull()
            if (primary != null && primary.state == AudioRecord.STATE_INITIALIZED) {
                return primary
            }
            runCatching { primary?.release() }
            return null
        }

        @SuppressLint("MissingPermission")
        private fun createViaExplicitContext(ctx: Context): AudioRecord? {
            // 显式绑定 Context（AttributionSource）按 AOSP r_submix 地址标签直建下行回环录音轨：
            // 1) 规避 AOSP AudioPolicy.createAudioRecordSink 未传 mContext 导致 ColorOS 15 / Android 16-17 在 uid=2000 下 AppOps 拒录；
            // 2) 对齐 AOSP 原生附加 SUBMIX_FIXED_VOLUME 标签（失败自动降级无标签直建保兼容），防止手机调低音量导致听对方字幕丢音。
            val registration = runCatching {
                mixCls.getMethod("getRegistration").invoke(captureMixObj) as? String
            }.getOrNull().orEmpty()
            if (registration.isBlank()) return null
            val capFormat = runCatching {
                mixCls.getMethod("getFormat").invoke(captureMixObj) as? AudioFormat
            }.getOrNull() ?: AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(INJECT_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                capFormat.sampleRate,
                capFormat.channelMask,
                capFormat.encoding,
            ).coerceAtLeast(INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2)
            val bufSize = maxOf(minBuf, INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2 * 2)
            val fixedVolTag = resolveSubmixFixedVolumeTag()

            for (attachFixedVol in booleanArrayOf(true, false)) {
                val rec = runCatching {
                    val attrBuilder = AudioAttributes.Builder()
                    AudioAttributes.Builder::class.java
                        .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                        .invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    AudioAttributes.Builder::class.java
                        .getMethod("addTag", String::class.java)
                        .invoke(attrBuilder, "addr=$registration")
                    if (attachFixedVol && fixedVolTag.isNotEmpty()) {
                        runCatching {
                            AudioAttributes.Builder::class.java
                                .getMethod("addTag", String::class.java)
                                .invoke(attrBuilder, fixedVolTag)
                        }
                    }
                    val rb = AudioRecord.Builder()
                        .setAudioFormat(capFormat)
                        .setBufferSizeInBytes(bufSize)
                        .setContext(ctx)
                    AudioRecord.Builder::class.java
                        .getMethod("setAudioAttributes", AudioAttributes::class.java)
                        .invoke(rb, attrBuilder.build())
                    rb.build()
                }.getOrNull()
                if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                runCatching { rec?.release() }
            }
            return null
        }

        fun unregister(am: AudioManager) {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyCls).invoke(am, policyObj)
        }
    }

    /** 注册独立 Mix 1（上行虚拟麦注入）AudioPolicy：整桥生命周期内保持稳定，切场景/开关译文播报零注销零打断。 */
    private fun registerInjectorAudioPolicy(
        ctx: Context,
        am: AudioManager,
        targetUids: List<Int>,
        looper: Looper,
    ): InjectorPolicyHandle {
        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val mixRoleInjector = staticInt(ruleCls, "MIX_ROLE_INJECTOR")
        val ruleMatchCapturePreset = staticInt(ruleCls, "RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET")
        val ruleMatchUid = staticInt(ruleCls, "RULE_MATCH_UID")
        val routeFlagLoopBack = staticInt(mixCls, "ROUTE_FLAG_LOOP_BACK")

        val addRuleMethod = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
        val addMixRuleMethod = ruleBuilderCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        val setCapturePresetMethod = AudioAttributes.Builder::class.java.getMethod("setCapturePreset", Int::class.javaPrimitiveType)

        val injRuleBuilder = ruleBuilderCls.getConstructor().newInstance()
        ruleBuilderCls.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
            .invoke(injRuleBuilder, mixRoleInjector)
        runCatching {
            ruleBuilderCls.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                .invoke(injRuleBuilder, true)
        }
        val allowedPresets = intArrayOf(
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE,
        )
        for (preset in allowedPresets) {
            val attrBuilder = AudioAttributes.Builder()
            setCapturePresetMethod.invoke(attrBuilder, preset)
            addRuleMethod.invoke(injRuleBuilder, attrBuilder.build(), ruleMatchCapturePreset)
        }
        for (uid in targetUids) {
            addMixRuleMethod.invoke(injRuleBuilder, ruleMatchUid, Integer.valueOf(uid))
        }
        val injRule = ruleBuilderCls.getMethod("build").invoke(injRuleBuilder)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(INJECT_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val injMixBuilder = mixBuilderCls.getConstructor(ruleCls).newInstance(injRule)
        mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(injMixBuilder, format)
        mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(injMixBuilder, routeFlagLoopBack)
        val injectorMix = mixBuilderCls.getMethod("build").invoke(injMixBuilder)!!

        val pb = policyBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
        policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(pb, looper)
        policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, injectorMix)
        val policy = policyBuilderCls.getMethod("build").invoke(pb)!!
        val regCode = AudioManager::class.java
            .getMethod("registerAudioPolicy", policyCls)
            .invoke(am, policy) as Int
        if (regCode != 0) {
            throw IllegalStateException("registerInjectorAudioPolicy failed (code=$regCode)")
        }
        return InjectorPolicyHandle(policy, injectorMix, policyCls, mixCls)
    }

    /** 注册独立 Mix 2（白名单目标应用下行播放捕获/静音）AudioPolicy，支持运行中原地热替换。 */
    private fun registerRemoteCaptureAudioPolicy(
        ctx: Context,
        am: AudioManager,
        targetUids: List<Int>,
        remoteCaptureUsages: List<Int>,
        muteOriginalRemote: Boolean,
        looper: Looper,
    ): RemoteCapturePolicyHandle? {
        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val mixRolePlayers = staticInt(ruleCls, "MIX_ROLE_PLAYERS")
        val ruleMatchUsage = staticInt(ruleCls, "RULE_MATCH_ATTRIBUTE_USAGE")
        val ruleMatchUid = staticInt(ruleCls, "RULE_MATCH_UID")
        val routeFlagLoopBack = staticInt(mixCls, "ROUTE_FLAG_LOOP_BACK")
        val routeFlagLoopBackAndRender = runCatching {
            staticInt(mixCls, "ROUTE_FLAG_LOOP_BACK_AND_RENDER")
        }.getOrElse {
            routeFlagLoopBack or staticInt(mixCls, "ROUTE_FLAG_RENDER")
        }

        val addRuleMethod = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
        val addMixRuleMethod = ruleBuilderCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)

        val capRuleBuilder = ruleBuilderCls.getConstructor().newInstance()
        ruleBuilderCls.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
            .invoke(capRuleBuilder, mixRolePlayers)
        runCatching {
            ruleBuilderCls.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                .invoke(capRuleBuilder, true)
        }
        val captureUsages = remoteCaptureUsages.ifEmpty {
            listOf(
                AudioAttributes.USAGE_VOICE_COMMUNICATION,
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_UNKNOWN,
            )
        }
        for (usage in captureUsages) {
            val attr = AudioAttributes.Builder().setUsage(usage).build()
            addRuleMethod.invoke(capRuleBuilder, attr, ruleMatchUsage)
        }
        for (uid in targetUids) {
            addMixRuleMethod.invoke(capRuleBuilder, ruleMatchUid, Integer.valueOf(uid))
        }
        val capRule = ruleBuilderCls.getMethod("build").invoke(capRuleBuilder)
        val capFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(INJECT_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val capMixBuilder = mixBuilderCls.getConstructor(ruleCls).newInstance(capRule)
        mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(capMixBuilder, capFormat)
        val capRouteFlags = if (muteOriginalRemote) routeFlagLoopBack else routeFlagLoopBackAndRender
        mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(capMixBuilder, capRouteFlags)
        val captureMix = mixBuilderCls.getMethod("build").invoke(capMixBuilder)!!

        val pb = policyBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
        policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(pb, looper)
        policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, captureMix)
        val policy = policyBuilderCls.getMethod("build").invoke(pb)!!
        val regCode = AudioManager::class.java
            .getMethod("registerAudioPolicy", policyCls)
            .invoke(am, policy) as Int
        return if (regCode == 0) {
            RemoteCapturePolicyHandle(policy, captureMix, policyCls, mixCls)
        } else {
            null
        }
    }

    private fun staticInt(cls: Class<*>, name: String): Int =
        cls.getDeclaredField(name).apply { isAccessible = true }.getInt(null)

    private fun exemptHiddenApis() {
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/media/",
                "Landroid/app/",
                "Landroid/content/",
                "Landroid/os/",
            )
        }
    }

    /**
     * 免 Root Shizuku 并发录音放行：将当前 shell uid 临时追加到 AudioSystem 无障碍服务白名单，
     * 避免前台微信/QQ/游戏开麦时系统将子进程物理麦静音；停止时原样恢复系统原有列表。
     */
    private fun setA11yConcurrencyBoost(ctx: Context, selfUid: Int, enable: Boolean): Boolean = runCatching {
        val enabledRaw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        val pm = ctx.packageManager
        val sysUids = enabledRaw.split(':')
            .mapNotNull { entry -> entry.substringBefore('/').trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .mapNotNull { pkg ->
                runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
            }
        val finalUids = if (enable) (sysUids + selfUid).distinct() else sysUids.filter { it != selfUid }
        val audioSystemCls = Class.forName("android.media.AudioSystem")
        val method = audioSystemCls.getDeclaredMethod("setA11yServicesUids", IntArray::class.java)
        method.isAccessible = true
        val res = method.invoke(null, finalUids.toIntArray())
        (res as? Int ?: 0) == 0
    }.getOrDefault(false)

    private fun buildAttributedContext(packageName: String): Context {
        val activityThreadCls = Class.forName("android.app.ActivityThread")
        val thread = activityThreadCls.getMethod("systemMain").invoke(null)
        val sysCtx = activityThreadCls.getMethod("getSystemContext").invoke(thread) as Context
        val attribution = AttributionSource.Builder(Process.myUid())
            .setPackageName(packageName)
            .build()
        return object : ContextWrapper(sysCtx) {
            override fun getPackageName(): String = packageName
            override fun getOpPackageName(): String = packageName
            override fun getAttributionSource(): AttributionSource = attribution
            override fun getApplicationContext(): Context = this
        }
    }

    private fun formatDevice(dev: AudioDeviceInfo?): String {
        if (dev == null) return "-"
        val name = when (dev.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手机麦克风"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙耳机麦"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio 蓝牙耳机"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "r_submix 环回"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            else -> "TYPE_${dev.type}"
        }
        return name
    }
}
