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
                val out = BufferedOutputStream(FileOutputStream(FileDescriptor.out), 32 * 1024)
                // 立即将 System.out 重定向到 stderr，确保 stdout 管道 100% 为纯净二进制帧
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

            val muteRemoteCommVoice = cfg.optBoolean("muteRemoteCommVoice", false)
            runBridge(
                rawStdin = rawStdin,
                rawStdout = rawStdout,
                transport = transport,
                socketName = socketName,
                authToken = authToken,
                expectedHostUid = expectedHostUid,
                targetUids = targetUids,
                captureMicInChild = captureMicInChild,
                muteRemoteCommVoice = muteRemoteCommVoice,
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
        captureMicInChild: Boolean,
        muteRemoteCommVoice: Boolean,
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
            remoteOriginalMuted: Boolean = false,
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
                    .put("remoteOriginalMuted", remoteOriginalMuted)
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

        // 3. 并发录音防静音策略（AOSP 标准机制）：
        //    - 统一通过 AudioSystem.setA11yServicesUids 为实际采麦进程（Root=宿主 expectedHostUid / Shizuku=子进程 uid=2000）
        //      临时放行并发录音，兼容遵循标准 AOSP 并发策略的设备，退出时原样恢复；
        //    - 仅在 OPLUS / ColorOS 系设备且 Root 模式下额外叠加 OPLUS_SET_ALLOWED_APP_RECORD 作为双保险，非 OPLUS 设备零私参。
        val a11yTargetUid = if (captureMicInChild) myUid else expectedHostUid
        val a11yApplied = AtomicBoolean(false)
        if (setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = true)) {
            a11yApplied.set(true)
        }
        val useOplusVip = !captureMicInChild && (myUid == 1000 || myUid == 0) && isOplusDevice()
        val vipResult = if (useOplusVip) {
            setOplusRecordPriority(audioManager, expectedHostUid, 3)
        } else {
            true
        }

        // 4. 注册白名单 AudioPolicy（r_submix 环回注入，零 Hook）
        val policyHandleRef = AtomicReference(
            try {
                registerWhitelistAudioPolicy(ctx, audioManager, targetUids, muteRemoteCommVoice)
            } catch (t: Throwable) {
                if (a11yApplied.getAndSet(false)) {
                    setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = false)
                }
                if (useOplusVip) {
                    setOplusRecordPriority(audioManager, expectedHostUid, 0)
                }
                throw t
            },
        )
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

        val injectorTrackRef = AtomicReference<AudioTrack?>(null)
        val micRecordRef = AtomicReference<AudioRecord?>(null)
        val remoteRecordRef = AtomicReference<AudioRecord?>(null)
        val remoteMediaRecordRef = AtomicReference<AudioRecord?>(null)
        val dualCaptureArbitrator = DualCaptureSourceArbitrator()
        val remoteRecLock = Any()
        val remoteCaptureReadyFlag = AtomicBoolean(false)
        val remoteOriginalMutedFlag = AtomicBoolean(false)
        val bridgeReadyFlag = AtomicBoolean(false)
        var recCallback: AudioManager.AudioRecordingCallback? = null
        var recCallbackThread: HandlerThread? = null

        fun updateActiveTargetRecording(configs: List<AudioRecordingConfiguration>, pushOnChange: Boolean) {
            val matched = findActiveTargetRecordings(configs, targetUidSet)
            val matchedUid = matched.firstUid
            val matchedCount = matched.distinctUidCount
            val matchedDev = matched.firstDevice
            val matchedDevName = formatDevice(matchedDev)

            // 关键修复：若白名单目标 App 在 VoIP（MODE_IN_COMMUNICATION）中被系统 PreferredDevice 抢路由到了真实麦/蓝牙 SCO，
            // 立刻清除 VOICE_COMMUNICATION 的系统 PreferredDevice，让 EngineBase 回落命中我们的 AudioPolicyMix（r_submix）！
            if (matchedUid > 0 && matchedDev != null && matchedDev.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                clearCapturePresetPreferredDevices(audioManager)
            }

            val prevUid = activeTargetRecUid.getAndSet(matchedUid)
            val prevCount = activeTargetRecCount.getAndSet(matchedCount)
            val prevDev = activeTargetRecDev.getAndSet(matchedDevName)
            if (pushOnChange && (prevUid != matchedUid || prevCount != matchedCount || prevDev != matchedDevName) && running.get()) {
                val queueMs = (ringBuffer.availableShorts() * 1000) / (INJECT_RATE_HZ * INJECT_CHANNELS)
                sendTelemetry(
                    state = if (bridgeReadyFlag.get()) "running" else "initializing",
                    micDevice = lastMicDevice.get(),
                    trackDevice = lastTrackDevice.get(),
                    silenced = lastMicSilenced.get(),
                    micRms = lastMicRms.get(),
                    queueMs = queueMs,
                    targetRecording = matchedUid > 0,
                    recordingTargetUid = matchedUid,
                    activeTargetRecCount = matchedCount,
                    targetRecDevice = matchedDevName,
                    remoteCaptureReady = remoteCaptureReadyFlag.get(),
                    remoteOriginalMuted = remoteOriginalMutedFlag.get(),
                )
            }
        }

        val policyUnregistered = AtomicBoolean(false)
        val oplusRestored = AtomicBoolean(false)

        fun cleanupSystemPolicies() {
            if (policyUnregistered.compareAndSet(false, true)) {
                runCatching { policyHandleRef.getAndSet(null)?.unregister(audioManager) }
            }
            if (a11yApplied.getAndSet(false)) {
                setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = false)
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
            runCatching { remoteRecordRef.get()?.stop() }
            runCatching { remoteMediaRecordRef.get()?.stop() }
            closeTransport()
        }

        // socket 模式下的 stdin EOF 守护线程：宿主进程退出即刻自我清理（stdio 模式主循环本身读 stdin，无需重复守护）
        val stdinWatcher = if (socket != null) {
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
        // 注意：绝不在 MODE_IN_COMMUNICATION 下每 250ms 重复轰炸 clearPreferredDevicesForCapturePreset，
        // 仅在刚切入通话模式或目标 App 确实被抢路由到非 r_submix 时清除一次，避免系统 AudioPolicy 重算引起声道微抖。
        val callGuard = Thread({
            var lastMode = initialMode
            var guardTicks = 0
            while (running.get()) {
                try {
                    Thread.sleep(250)
                    val mode = audioManager.mode
                    if (isCellularCallMode(mode)) {
                        sendTelemetry(state = "cellular_call_yield", error = "mode=$mode")
                        requestStop("cellular_call_yield")
                        break
                    }
                    if (mode != lastMode) {
                        lastMode = mode
                        if (mode == AudioManager.MODE_IN_COMMUNICATION) {
                            clearCapturePresetPreferredDevices(audioManager)
                        }
                    }
                    runCatching {
                        updateActiveTargetRecording(audioManager.activeRecordingConfigurations, pushOnChange = true)
                    }
                    guardTicks++
                    // 按需补刷并发放行：仅在检测到物理麦被系统静音时才重下发 a11y 白名单（1s 冷却），正常态零额外 IPC
                    if (lastMicSilenced.get() && guardTicks % 4 == 0) {
                        if (setA11yConcurrencyBoost(ctx, a11yTargetUid, enable = true)) {
                            a11yApplied.set(true)
                        }
                    }
                    if (guardTicks % 2 == 0) {
                        val track = injectorTrackRef.get()
                        val dev = if (track != null) formatDevice(runCatching { track.routedDevice }.getOrNull()) else lastTrackDevice.get()
                        lastTrackDevice.set(dev)
                        val queueMs = (ringBuffer.availableShorts() * 1000) / (INJECT_RATE_HZ * INJECT_CHANNELS)
                        val recUid = activeTargetRecUid.get()
                        sendTelemetry(
                            state = if (bridgeReadyFlag.get()) "running" else "initializing",
                            micDevice = lastMicDevice.get(),
                            trackDevice = dev,
                            silenced = lastMicSilenced.get(),
                            micRms = lastMicRms.get(),
                            queueMs = queueMs,
                            targetRecording = recUid > 0,
                            recordingTargetUid = recUid,
                            activeTargetRecCount = activeTargetRecCount.get(),
                            targetRecDevice = activeTargetRecDev.get(),
                            remoteCaptureReady = remoteCaptureReadyFlag.get(),
                            remoteOriginalMuted = remoteOriginalMutedFlag.get(),
                        )
                    }
                } catch (_: Throwable) {
                    break
                }
            }
        }, "pv-call-guard").apply {
            isDaemon = true
            start()
        }

        try {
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

            // 先初始化白名单播放回环捕获轨（方案 A：底层解耦播报与消原声）：
            // - 当需要消通话原声（muteRemoteCommVoice=true）时，优先在单条 AudioPolicy 中并发挂载双路内录：
            //   Mix 2A（USAGE_VOICE_COMMUNICATION + 纯 ROUTE_FLAG_LOOP_BACK）负责微信/QQ/Discord 消原声；
            //   Mix 2B（USAGE_GAME/MEDIA/UNKNOWN + ROUTE_FLAG_LOOP_BACK_AND_RENDER）负责王者荣耀等游戏保留原声并照常捕获语音；
            // - 若个别系统拒绝 3 轨并发或任一内录轨初始化失败，绝不降级成“仅抓通话轨的半盲模式”，而是立刻安全回退为
            //   单路全 4 轨只读捕获（LOOP_BACK_AND_RENDER，remoteOriginalMuted=false），确保游戏与聊天始终能抓到声音！
            var activePolicy = policyHandleRef.get()
                ?: throw IllegalStateException("AudioPolicy missing before start")
            var effectiveMuteRemote = muteRemoteCommVoice && activePolicy.hasDualCaptureMixes()
            var remoteRecord = runCatching { activePolicy.createAudioRecordSink(ctx) }.getOrNull()
            var remoteMediaRecord = if (effectiveMuteRemote) {
                runCatching { activePolicy.createSecondaryMediaRecordSink(ctx) }.getOrNull()
            } else {
                null
            }
            val primaryOk = remoteRecord != null && remoteRecord.state == AudioRecord.STATE_INITIALIZED
            val secondaryOk = !effectiveMuteRemote ||
                (remoteMediaRecord != null && remoteMediaRecord.state == AudioRecord.STATE_INITIALIZED)
            if (!primaryOk || !secondaryOk) {
                runCatching { remoteRecord?.release() }
                runCatching { remoteMediaRecord?.release() }
                remoteRecord = null
                remoteMediaRecord = null
                if (muteRemoteCommVoice) {
                    System.err.println("PV_BRIDGE_WARN: 双路通话消原声内录轨初始化未完全就绪，已安全回退全 4 轨只读捕获（保留原声防游戏失声）")
                    effectiveMuteRemote = false
                    runCatching { activePolicy.unregister(audioManager) }
                    activePolicy = registerWhitelistAudioPolicy(ctx, audioManager, targetUids, muteRemoteCommVoice = false)
                    policyHandleRef.set(activePolicy)
                    remoteRecord = runCatching { activePolicy.createAudioRecordSink(ctx) }.getOrNull()
                    if (remoteRecord != null && remoteRecord.state != AudioRecord.STATE_INITIALIZED) {
                        runCatching { remoteRecord.release() }
                        remoteRecord = null
                    }
                }
            }
            if (remoteRecord != null) {
                remoteRecordRef.set(remoteRecord)
                if (remoteMediaRecord != null) {
                    remoteMediaRecordRef.set(remoteMediaRecord)
                }
                remoteCaptureReadyFlag.set(true)
                remoteOriginalMutedFlag.set(effectiveMuteRemote)
            } else {
                remoteOriginalMutedFlag.set(false)
            }

            val track = activePolicy.createAudioTrackSource(ctx)
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("createAudioTrackSource not initialized: ${track.state}")
            }
            injectorTrackRef.set(track)
            track.play()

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

                Thread({
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    val buf = ByteArray(MIC_CHUNK_BYTES)
                    var ticks = 0
                    var consecutiveErrors = 0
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
                        val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        runCatching {
                            sendFrame(AudioBridgeProtocol.TYPE_MIC_PCM_16K, payload)
                        }.onFailure {
                            if (running.get()) requestStop("mic_write_failed")
                            break
                        }
                        if (ticks % 10 == 0) {
                            lastMicRms.set(PcmMath.computeRmsPcm16Le(buf, read))
                            lastMicDevice.set(formatDevice(runCatching { micRec.routedDevice }.getOrNull()))
                            val sil = runCatching {
                                micRec.activeRecordingConfiguration?.isClientSilenced == true
                            }.getOrDefault(false)
                            lastMicSilenced.set(sil)
                        }
                        ticks++
                    }
                    runCatching { micRec.stop() }
                }, "pv-child-mic").apply {
                    isDaemon = true
                    start()
                }
            } else {
                null
            }

            // 启动即清除一次 VOICE_COMMUNICATION 系统首选采集设备，确保后续实时语音通话直达 AudioPolicyMix（r_submix）
            clearCapturePresetPreferredDevices(audioManager)

            // 注入轨与必要物理麦均已就绪，正式置位 bridgeReadyFlag 并向宿主发送首个 running 遥测（修复 C04）
            bridgeReadyFlag.set(true)
            val initRecUid = activeTargetRecUid.get()
            sendTelemetry(
                state = "running",
                micDevice = lastMicDevice.get(),
                silenced = lastMicSilenced.get(),
                micRms = lastMicRms.get(),
                targetRecording = initRecUid > 0,
                recordingTargetUid = initRecUid,
                activeTargetRecCount = activeTargetRecCount.get(),
                targetRecDevice = activeTargetRecDev.get(),
                remoteCaptureReady = remoteCaptureReadyFlag.get(),
                remoteOriginalMuted = remoteOriginalMutedFlag.get(),
                error = if (vipResult || a11yApplied.get()) "" else "concurrency_boost_fallback",
            )

            // 白名单目标应用播放音轨捕获线程（仅在宿主启用听对方时启动录音并回传 16kHz PCM，平时零 CPU/功耗）：
            // - 单路模式：1 个采集线程直出全部 4 轨（LOOP_BACK_AND_RENDER）；
            // - 双路分流模式：通话纯回环轨（comm）与游戏/媒体只读轨（media）并行读取，经 DualCaptureSourceArbitrator
            //   按实时活跃度 1× 节拍仲裁输出，微信自动消原声、王者照样抓语音出字幕播译文！
            fun spawnRemoteCaptureThread(
                threadName: String,
                rec: AudioRecord,
                localDownsampler: PcmDownsamplerTo16kMono,
                isPrimaryCommTrack: Boolean,
                dualMode: Boolean,
            ): Thread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                val readBuf = ShortArray(INJECT_CHUNK_FRAMES * INJECT_CHANNELS) // 20ms @ 48kHz stereo = 1920 shorts
                var recordingNow = false
                var consecutiveReadErrs = 0
                while (running.get()) {
                    val want = remoteCaptureActive.get()
                    if (!want) {
                        consecutiveReadErrs = 0
                        if (recordingNow) {
                            synchronized(remoteRecLock) {
                                runCatching { rec.stop() }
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
                    if (!recordingNow) {
                        val ok = synchronized(remoteRecLock) {
                            if (!remoteCaptureActive.get() || !running.get()) {
                                false
                            } else {
                                runCatching {
                                    rec.startRecording()
                                    true
                                }.getOrDefault(false)
                            }
                        }
                        if (!ok) {
                            consecutiveReadErrs++
                            if (consecutiveReadErrs >= 10) {
                                if (isPrimaryCommTrack || !dualMode) {
                                    remoteCaptureReadyFlag.set(false)
                                }
                                break
                            }
                            try {
                                Thread.sleep(150)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        consecutiveReadErrs = 0
                        recordingNow = true
                    }
                    val readShorts = runCatching {
                        rec.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                    }.getOrDefault(-1)
                    if (readShorts <= 0) {
                        if (!running.get()) break
                        if (!remoteCaptureActive.get()) {
                            recordingNow = false
                            consecutiveReadErrs = 0
                        } else {
                            consecutiveReadErrs++
                            if (consecutiveReadErrs >= 20) {
                                if (isPrimaryCommTrack || !dualMode) {
                                    remoteCaptureReadyFlag.set(false)
                                }
                                break
                            }
                            try {
                                Thread.sleep(30)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        continue
                    }
                    consecutiveReadErrs = 0
                    val pcm16k = localDownsampler.stereo48kToMono16kLe(readBuf, readShorts)
                    if (pcm16k.isNotEmpty() && remoteCaptureActive.get()) {
                        val shouldSend = if (!dualMode) {
                            true
                        } else if (isPrimaryCommTrack) {
                            val rms = PcmMath.computeRmsPcm16Le(pcm16k)
                            dualCaptureArbitrator.shouldEmitCommFrame(rms, System.currentTimeMillis())
                        } else {
                            dualCaptureArbitrator.shouldEmitMediaFrame(System.currentTimeMillis())
                        }
                        if (shouldSend) {
                            runCatching {
                                sendFrame(AudioBridgeProtocol.TYPE_REMOTE_PLAYBACK_PCM_16K, pcm16k)
                            }
                        }
                    }
                }
                if (recordingNow) {
                    runCatching { rec.stop() }
                }
            }, threadName).apply {
                isDaemon = true
                start()
            }

            val hasDualRemoteCapture = remoteCaptureReadyFlag.get() && remoteMediaRecordRef.get() != null
            val remoteCaptureThread = if (remoteCaptureReadyFlag.get()) {
                val primaryRec = remoteRecordRef.get()
                if (primaryRec != null) {
                    spawnRemoteCaptureThread(
                        threadName = if (hasDualRemoteCapture) "pv-remote-cap-comm" else "pv-remote-capture",
                        rec = primaryRec,
                        localDownsampler = downsampler,
                        isPrimaryCommTrack = true,
                        dualMode = hasDualRemoteCapture,
                    )
                } else {
                    null
                }
            } else {
                null
            }
            val remoteMediaCaptureThread = if (hasDualRemoteCapture) {
                val mediaRec = remoteMediaRecordRef.get()
                if (mediaRec != null) {
                    spawnRemoteCaptureThread(
                        threadName = "pv-remote-cap-media",
                        rec = mediaRec,
                        localDownsampler = PcmDownsamplerTo16kMono(),
                        isPrimaryCommTrack = false,
                        dualMode = true,
                    )
                } else {
                    null
                }
            } else {
                null
            }

            // 持续向 r_submix AudioTrack 泵送 20ms 帧（提升至音频实时优先级，循环内零 Binder IPC 与零 Socket 阻塞）
            val injectorThread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                val chunk = ShortArray(INJECT_CHUNK_FRAMES * INJECT_CHANNELS)
                while (running.get()) {
                    ringBuffer.readOrSilence(chunk, useComfortNoise = true)
                    val written = track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        requestStop("track_write_err_$written")
                        break
                    }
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
                        ringBuffer.clear()
                        upsampler.reset()
                    }
                    AudioBridgeProtocol.TYPE_SET_REMOTE_CAPTURE -> {
                        val on = frame.payload.isNotEmpty() && frame.payload[0].toInt() != 0
                        val prev = remoteCaptureActive.getAndSet(on)
                        // 关闭内录时立即 stop() 唤醒阻塞在 READ_BLOCKING 的采集线程，毫秒级释放音频焦点并重置仲裁状态
                        if (prev && !on) {
                            dualCaptureArbitrator.reset()
                            synchronized(remoteRecLock) {
                                runCatching { remoteRecordRef.get()?.stop() }
                                runCatching { remoteMediaRecordRef.get()?.stop() }
                            }
                        }
                    }
                    AudioBridgeProtocol.TYPE_CLOSE -> {
                        requestStop("host_close")
                        break
                    }
                }
            }

            // 优先注销系统策略与并发放行（<50ms），避免等待子线程 join 期间被宿主强杀导致全局策略漏恢复
            cleanupSystemPolicies()
            injectorThread.interrupt()
            injectorThread.join(500)
            micCaptureThread?.interrupt()
            micCaptureThread?.join(400)
            remoteCaptureThread?.interrupt()
            remoteCaptureThread?.join(400)
            remoteMediaCaptureThread?.interrupt()
            remoteMediaCaptureThread?.join(400)
        } finally {
            running.set(false)
            remoteCaptureActive.set(false)
            dualCaptureArbitrator.reset()
            cleanupSystemPolicies()
            recCallback?.let { cb -> runCatching { audioManager.unregisterAudioRecordingCallback(cb) } }
            recCallback = null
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
            val remoteRecToRelease = remoteRecordRef.getAndSet(null)
            runCatching { remoteRecToRelease?.stop() }
            runCatching { remoteRecToRelease?.release() }
            val remoteMediaRecToRelease = remoteMediaRecordRef.getAndSet(null)
            runCatching { remoteMediaRecToRelease?.stop() }
            runCatching { remoteMediaRecToRelease?.release() }
            closeTransport()
            stdinWatcher?.interrupt()
            callGuard.interrupt()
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
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE

    private class PolicyHandle(
        private val policyObj: Any,
        private val injectorMixObj: Any,
        private val captureMixObj: Any?,
        private val secondaryMediaCaptureMixObj: Any?,
        private val policyCls: Class<*>,
        private val mixCls: Class<*>,
    ) {
        fun hasDualCaptureMixes(): Boolean = captureMixObj != null && secondaryMediaCaptureMixObj != null
        @SuppressLint("MissingPermission", "WrongConstant")
        fun createAudioTrackSource(ctx: Context): AudioTrack {
            val primaryErr = runCatching {
                val m = policyCls.getMethod("createAudioTrackSource", mixCls)
                val t = m.invoke(policyObj, injectorMixObj) as? AudioTrack
                if (t != null && t.state == AudioTrack.STATE_INITIALIZED) return t
                runCatching { t?.release() }
                IllegalStateException("AudioTrack state=${t?.state}")
            }.exceptionOrNull()

            // Android 16/17 在 uid=2000 下 AudioPolicy.createAudioTrackSource 内部未传 Context 导致归属校验失败，
            // 回退为按 AOSP r_submix 地址标签直建并显式绑定 Context。
            val registration = runCatching {
                mixCls.getMethod("getRegistration").invoke(injectorMixObj) as? String
            }.getOrNull().orEmpty()
            val mixFormat = runCatching {
                mixCls.getMethod("getFormat").invoke(injectorMixObj) as? AudioFormat
            }.getOrNull() ?: AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(INJECT_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            if (registration.isNotBlank()) {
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

                for (perfMode in intArrayOf(
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY,
                    AudioTrack.PERFORMANCE_MODE_NONE,
                )) {
                    val candidate = runCatching {
                        val tb = AudioTrack.Builder()
                            .setAudioAttributes(attrs)
                            .setAudioFormat(mixFormat)
                            .setBufferSizeInBytes(bufSize)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setPerformanceMode(perfMode)
                            .setContext(ctx)
                        tb.build()
                    }.getOrNull()
                    if (candidate != null && candidate.state == AudioTrack.STATE_INITIALIZED) {
                        return candidate
                    }
                    runCatching { candidate?.release() }
                }
            }
            throw primaryErr ?: IllegalStateException("createAudioTrackSource failed")
        }

        @SuppressLint("MissingPermission")
        fun createAudioRecordSink(ctx: Context): AudioRecord? = createAudioRecordSinkForMix(ctx, captureMixObj)

        @SuppressLint("MissingPermission")
        fun createSecondaryMediaRecordSink(ctx: Context): AudioRecord? =
            createAudioRecordSinkForMix(ctx, secondaryMediaCaptureMixObj)

        @SuppressLint("MissingPermission")
        private fun createAudioRecordSinkForMix(ctx: Context, targetMixObj: Any?): AudioRecord? {
            val cap = targetMixObj ?: return null
            val primary = runCatching {
                val m = policyCls.getMethod("createAudioRecordSink", mixCls)
                m.invoke(policyObj, cap) as? AudioRecord
            }.getOrNull()
            if (primary != null && primary.state == AudioRecord.STATE_INITIALIZED) {
                return primary
            }
            runCatching { primary?.release() }

            // Android 16/17 在 uid=2000 下回退显式绑定 Context 的 r_submix 回环录音轨
            val registration = runCatching {
                mixCls.getMethod("getRegistration").invoke(cap) as? String
            }.getOrNull().orEmpty()
            if (registration.isBlank()) return null
            val capFormat = runCatching {
                mixCls.getMethod("getFormat").invoke(cap) as? AudioFormat
            }.getOrNull() ?: AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(INJECT_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            return runCatching {
                val attrBuilder = AudioAttributes.Builder()
                AudioAttributes.Builder::class.java
                    .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                    .invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)
                AudioAttributes.Builder::class.java
                    .getMethod("addTag", String::class.java)
                    .invoke(attrBuilder, "addr=$registration")
                val minBuf = AudioRecord.getMinBufferSize(
                    capFormat.sampleRate,
                    capFormat.channelMask,
                    capFormat.encoding,
                ).coerceAtLeast(INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2)
                val rb = AudioRecord.Builder()
                    .setAudioFormat(capFormat)
                    .setBufferSizeInBytes(maxOf(minBuf, INJECT_CHUNK_FRAMES * INJECT_CHANNELS * 2 * 2))
                    .setContext(ctx)
                AudioRecord.Builder::class.java
                    .getMethod("setAudioAttributes", AudioAttributes::class.java)
                    .invoke(rb, attrBuilder.build())
                val rec = rb.build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec
                } else {
                    runCatching { rec.release() }
                    null
                }
            }.getOrNull()
        }

        fun unregister(am: AudioManager) {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyCls).invoke(am, policyObj)
        }
    }

    private fun registerWhitelistAudioPolicy(
        ctx: Context,
        am: AudioManager,
        targetUids: List<Int>,
        muteRemoteCommVoice: Boolean = false,
    ): PolicyHandle {
        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val mixRoleInjector = staticInt(ruleCls, "MIX_ROLE_INJECTOR")
        val mixRolePlayers = staticInt(ruleCls, "MIX_ROLE_PLAYERS")
        val ruleMatchCapturePreset = staticInt(ruleCls, "RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET")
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
        val setCapturePresetMethod = AudioAttributes.Builder::class.java.getMethod("setCapturePreset", Int::class.javaPrimitiveType)

        // Mix 1：虚拟麦注入（MIX_ROLE_INJECTOR，严格白名单 UID，永不触碰蜂窝通话音源）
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

        // 下行白名单播放音轨回环捕获（方案 A 底层解耦：绝不为了消通话原声而放弃游戏/媒体音轨捕获！）：
        // - 当 muteRemoteCommVoice=true：并发注册两条独立下轨：
        //   * Mix 2A（USAGE_VOICE_COMMUNICATION + ROUTE_FLAG_LOOP_BACK）：拦截并静音微信/QQ/Discord 对方通话原声；
        //   * Mix 2B（USAGE_GAME + USAGE_MEDIA + USAGE_UNKNOWN + ROUTE_FLAG_LOOP_BACK_AND_RENDER）：保留游戏音效与原声播放，
        //     同时捕获王者荣耀/和平精英等走媒体/游戏轨输出的队友语音，彻底解决游戏内字幕与播报双失灵；
        // - 若个别系统拒绝 3 轨并发，自动安全回退为单条全 4 轨只读捕获（allUsageCaptureMix，LOOP_BACK_AND_RENDER），
        //   优先保证所有应用 100% 抓得到声音、出得了字幕、播得出译文。
        fun buildPlayersCaptureMix(usages: IntArray, routeFlags: Int): Any? = runCatching {
            val capRuleBuilder = ruleBuilderCls.getConstructor().newInstance()
            ruleBuilderCls.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                .invoke(capRuleBuilder, mixRolePlayers)
            runCatching {
                ruleBuilderCls.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                    .invoke(capRuleBuilder, true)
            }
            for (usage in usages) {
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
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(capMixBuilder, routeFlags)
            mixBuilderCls.getMethod("build").invoke(capMixBuilder)
        }.getOrNull()

        val allUsages = intArrayOf(
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_UNKNOWN,
        )
        val nonCommUsages = intArrayOf(
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_UNKNOWN,
        )
        val dualCommMix = if (muteRemoteCommVoice) {
            buildPlayersCaptureMix(intArrayOf(AudioAttributes.USAGE_VOICE_COMMUNICATION), routeFlagLoopBack)
        } else {
            null
        }
        val dualMediaMix = if (muteRemoteCommVoice) {
            buildPlayersCaptureMix(nonCommUsages, routeFlagLoopBackAndRender)
        } else {
            null
        }
        val allUsageCaptureMix = buildPlayersCaptureMix(allUsages, routeFlagLoopBackAndRender)

        fun registerWith(primaryCap: Any?, secondaryCap: Any?): PolicyHandle? {
            val pb = policyBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
            policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(pb, Looper.getMainLooper())
            policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, injectorMix)
            if (primaryCap != null) {
                policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, primaryCap)
            }
            if (secondaryCap != null) {
                policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, secondaryCap)
            }
            val policy = policyBuilderCls.getMethod("build").invoke(pb)!!
            val regCode = AudioManager::class.java
                .getMethod("registerAudioPolicy", policyCls)
                .invoke(am, policy) as Int
            return if (regCode == 0) {
                PolicyHandle(policy, injectorMix, primaryCap, secondaryCap, policyCls, mixCls)
            } else {
                null
            }
        }

        // 注册优先级：
        // 1) 若开启通话消原声：优先 3 轨并发（注入 + 通话纯回环 + 游戏媒体只读回环）；
        // 2) 回退 2 轨全量只读（注入 + 全 4 轨 LOOP_BACK_AND_RENDER），绝不为了消原声而放弃游戏音轨；
        // 3) 最终兜底纯注入 1 轨，绝不影响上行变声主链路。
        if (muteRemoteCommVoice && dualCommMix != null && dualMediaMix != null) {
            runCatching { registerWith(dualCommMix, dualMediaMix) }.getOrNull()?.let { return it }
            System.err.println("PV_BRIDGE_WARN: 3 轨并发 AudioPolicy 注册未通过，自动回退全 4 轨只读捕获")
        }
        return (if (allUsageCaptureMix != null) runCatching { registerWith(allUsageCaptureMix, null) }.getOrNull() else null)
            ?: registerWith(null, null)
            ?: throw IllegalStateException("registerAudioPolicy failed")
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
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "r_submix 环回"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            else -> "TYPE_${dev.type}"
        }
        return name
    }
}
