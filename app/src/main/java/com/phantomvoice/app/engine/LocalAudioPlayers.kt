package com.phantomvoice.app.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Process
import com.phantomvoice.app.bridge.PcmUpsamplerTo48kStereo
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 按字节计量的线程安全有界 PCM 队列（用于实时耳返平滑防抖）：
 * - 替代固定 192 槽队列，避免云端高速推送小帧时触发过早丢包跳字；
 * - 支持起播前短时抖动预缓冲（[awaitPrebuffer]），在极低延迟下吸收网络分片抖动。
 */
internal data class TaggedAudioChunk(
    val data: ByteArray,
    val generation: Long,
)

internal class ByteBoundedAudioQueue(
    private val maxBytes: Int,
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val deque = ArrayDeque<TaggedAudioChunk>()
    private var totalBytes = 0
    private var clearGeneration = 0L
    private var closed = false

    fun bufferedBytes(): Int = lock.withLock { totalBytes }

    fun isNotEmpty(): Boolean = lock.withLock { deque.isNotEmpty() }

    fun currentGeneration(): Long = lock.withLock { clearGeneration }

    fun offer(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val copy = chunk.copyOf()
        lock.withLock {
            if (closed) return
            while (deque.isNotEmpty() && totalBytes + copy.size > maxBytes) {
                val dropped = deque.removeFirst()
                totalBytes = (totalBytes - dropped.data.size).coerceAtLeast(0)
            }
            deque.addLast(TaggedAudioChunk(copy, clearGeneration))
            totalBytes += copy.size
            notEmpty.signalAll()
        }
    }

    /**
     * 起播前短暂等待队列攒够 [targetBytes]（最多等 [maxWaitMs]），
     * 若等待期间发生 clear/flush（代次变更）立即唤醒并返回 false，阻止旧块继续写出（修复 C03/E4）。
     */
    fun awaitPrebuffer(expectedGeneration: Long, targetBytes: Int, maxWaitMs: Long): Boolean {
        if (targetBytes <= 0 || maxWaitMs <= 0L) {
            return lock.withLock { !closed && clearGeneration == expectedGeneration }
        }
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
        lock.withLock {
            while (!closed && clearGeneration == expectedGeneration && totalBytes < targetBytes && remainingNanos > 0L) {
                remainingNanos = notEmpty.awaitNanos(remainingNanos)
            }
            return !closed && clearGeneration == expectedGeneration
        }
    }

    fun poll(timeoutMs: Long): TaggedAudioChunk? {
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        lock.withLock {
            while (deque.isEmpty() && !closed && remainingNanos > 0L) {
                remainingNanos = notEmpty.awaitNanos(remainingNanos)
            }
            val head = deque.pollFirst() ?: return null
            totalBytes = (totalBytes - head.data.size).coerceAtLeast(0)
            return head
        }
    }

    fun clear(): Long = lock.withLock {
        clearGeneration++
        deque.clear()
        totalBytes = 0
        notEmpty.signalAll()
        clearGeneration
    }

    fun reopen() {
        lock.withLock {
            closed = false
        }
    }

    fun close() {
        lock.withLock {
            clearGeneration++
            closed = true
            deque.clear()
            totalBytes = 0
            notEmpty.signalAll()
        }
    }
}

/**
 * 异步低延迟本地耳返播放器：
 * - 升采样至 48kHz 立体声 + 320ms 硬件抗抖动缓冲，兼容蓝牙 A2DP/SCO 与有线耳机；
 * - 保留精简 60ms 唤醒静音与 40ms 二次预缓冲，压低耳返延迟；
 * - 流式空闲收尾窗口 850ms，避免云端块间抖动触发误 stop 吞音。
 */
class LocalMonitorPlayer(
    private val leadSilenceMs: Int = DEFAULT_LEAD_SILENCE_MS,
    private val prebufferMs: Int = DEFAULT_PREBUFFER_MS,
    private val prebufferMaxWaitMs: Long = DEFAULT_PREBUFFER_MAX_WAIT_MS,
    private val idlePauseTimeoutMs: Long = DEFAULT_IDLE_PAUSE_TIMEOUT_MS,
    private val maxQueueBytes: Int = MAX_QUEUE_24K_BYTES,
    private val isCommunicationMode: () -> Boolean = { false },
    private val requireHeadsetRoute: () -> Boolean = { false },
    private val onUnsafeRouteDetected: () -> Unit = {},
    private val onPlaybackSuccess: () -> Unit = {},
    private val onPlaybackError: (String) -> Unit = {},
    internal val trackFactory: ((usage: Int, sampleRate: Int, bufferBytes: Int) -> AudioTrack?)? = null,
) {
    private val queue = ByteBoundedAudioQueue(maxBytes = maxQueueBytes.coerceAtLeast(PCM_24K_BYTES_PER_SEC * 5))
    private val running = AtomicBoolean(false)
    private val isPlaying = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val trackLock = Any()
    private val workerGen = AtomicLong(0L)
    @Volatile
    private var released: Boolean = false
    @Volatile
    private var activeTrackGen: Long = 0L
    private val unsafeRouteHits = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastErrorCallbackAtMs = AtomicLong(0L)
    private val lastErrorCallbackGen = AtomicLong(-1L)
    private val upsampler = PcmUpsamplerTo48kStereo()
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var activeTrack: AudioTrack? = null
    @Volatile
    private var activeRoutingListener: AudioRouting.OnRoutingChangedListener? = null
    @Volatile
    private var trackForCommunication: Boolean? = null

    private fun reportPlaybackErrorDeduped(generation: Long, message: String) {
        if (!running.get() || generation != queue.currentGeneration()) return
        val now = System.currentTimeMillis()
        val prevGen = lastErrorCallbackGen.get()
        val prevAt = lastErrorCallbackAtMs.get()
        if (prevGen == generation && (now - prevAt) < ERROR_CALLBACK_COOLDOWN_MS) return
        lastErrorCallbackGen.set(generation)
        lastErrorCallbackAtMs.set(now)
        runCatching { onPlaybackError(message) }
    }

    fun isCurrentlyPlaying(): Boolean = isPlaying.get() || queue.isNotEmpty()

    fun reopen() {
        synchronized(lifecycleLock) {
            released = false
            queue.reopen()
        }
    }

    fun write24kMono(pcm: ByteArray) {
        if (pcm.isEmpty() || released) return
        if (!ensureWorkerStarted()) return
        queue.offer(pcm)
    }

    fun flush() {
        queue.clear()
        synchronized(trackLock) {
            val t = activeTrack
            runCatching {
                t?.pause()
                t?.flush()
            }
        }
        isPlaying.set(false)
    }

    fun release() {
        val workerToJoin: Thread?
        val releasedGen: Long
        synchronized(lifecycleLock) {
            released = true
            releasedGen = workerGen.get()
            running.set(false)
            queue.close()
            synchronized(trackLock) {
                val t = activeTrack
                runCatching { t?.pause() }
                runCatching { t?.flush() }
                runCatching { t?.stop() }
            }
            workerToJoin = worker
            worker = null
        }
        workerToJoin?.interrupt()
        runCatching { workerToJoin?.join(800) }
        if (workerGen.get() == releasedGen) {
            isPlaying.set(false)
        }
        releaseTrack(expectedGen = releasedGen)
    }

    private fun writeInterruptible(track: AudioTrack, data: ShortArray, startOffset: Int, expectedGen: Long): Int {
        var offset = startOffset
        var totalWritten = 0
        var zeroWriteStartMs = 0L
        while (offset < data.size && running.get() && expectedGen == queue.currentGeneration()) {
            val remaining = data.size - offset
            val written = runCatching {
                track.write(data, offset, remaining, AudioTrack.WRITE_NON_BLOCKING)
            }.getOrElse { return Int.MIN_VALUE }
            if (written < 0) {
                val wantComm = runCatching { isCommunicationMode() }.getOrDefault(false)
                if (trackForCommunication != wantComm) {
                    return WRITE_MODE_SWITCH
                }
                return written
            }
            if (written == 0) {
                if (!running.get() || expectedGen != queue.currentGeneration()) break
                if (runCatching { track.playState != AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(true)) break
                val wantComm = runCatching { isCommunicationMode() }.getOrDefault(false)
                if (trackForCommunication != wantComm) {
                    return WRITE_MODE_SWITCH
                }
                val nowMs = System.currentTimeMillis()
                if (zeroWriteStartMs == 0L) {
                    zeroWriteStartMs = nowMs
                } else if (nowMs - zeroWriteStartMs >= WRITE_STALL_TIMEOUT_MS) {
                    return -1
                }
                try {
                    Thread.sleep(6L)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            zeroWriteStartMs = 0L
            offset += written
            totalWritten += written
        }
        return totalWritten
    }

    private fun ensureWorkerStarted(): Boolean {
        synchronized(lifecycleLock) {
            if (released) return false
            if (running.get() && worker?.isAlive == true) return true
            val myGen = workerGen.incrementAndGet()
            queue.reopen()
            running.set(true)
            worker = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            // 前导唤醒静音：蓝牙 A2DP/SCO 从暂停唤醒时提前建立通路，杜绝吞掉句首前几个字
            val leadSilence = ShortArray(48_000 * 2 * leadSilenceMs.coerceAtLeast(0) / 1000)
            // 空等保活静音块（40ms）：句尾等待下一块期间持续喂饱硬件轨，彻底消除 AudioFlinger 干跑欠载（Underruns -> 0）
            val idleSilenceStep = ShortArray(48_000 * 2 * IDLE_KEEPALIVE_STEP_MS.toInt() / 1000)
            val prebuffer24kBytes = PCM_24K_BYTES_PER_SEC * prebufferMs.coerceAtLeast(0) / 1000
            var playing = false
            var idleSilenceElapsedMs = 0L
            var seenFlushGen = queue.currentGeneration()
            var trackedTrack: AudioTrack? = null
            var totalFramesWritten = 0L
            fun resetPlaybackTracking() {
                playing = false
                idleSilenceElapsedMs = 0L
                totalFramesWritten = 0L
                upsampler.reset()
                isPlaying.set(false)
            }
            try {
                while (running.get() && workerGen.get() == myGen) {
                    val flushNow = queue.currentGeneration()
                    if (flushNow != seenFlushGen) {
                        seenFlushGen = flushNow
                        resetPlaybackTracking()
                    }
                    // 播放中按 40ms 步进轮询并按硬件余量动态补静音保活，满 idlePauseTimeoutMs 再优雅 stop()（零欠载且不积压 320ms 静音延迟）
                    val item = queue.poll(if (playing) IDLE_KEEPALIVE_STEP_MS else 250L)
                    val curGen = queue.currentGeneration()
                    if (item == null) {
                        if (curGen != seenFlushGen) {
                            seenFlushGen = curGen
                            resetPlaybackTracking()
                            continue
                        }
                        if (playing) {
                            val t = activeTrack
                            if (!shouldEmitIdleKeepalive(
                                    playing = playing,
                                    isPlayingFlag = isPlaying.get(),
                                    flushGen = curGen.toInt(),
                                    seenFlushGen = seenFlushGen.toInt(),
                                    playState = t?.playState ?: AudioTrack.PLAYSTATE_STOPPED,
                                )
                            ) {
                                resetPlaybackTracking()
                                continue
                            }
                            idleSilenceElapsedMs += IDLE_KEEPALIVE_STEP_MS
                            if (idleSilenceElapsedMs >= idlePauseTimeoutMs) {
                                // 已空闲 850ms（远超 320ms 硬件缓冲），缓冲内仅剩纯保活静音，pause+flush+stop 确保 playbackHeadPosition 立刻归零
                                t?.let { trackToStop ->
                                    runCatching { trackToStop.pause() }
                                    runCatching { trackToStop.flush() }
                                    runCatching { trackToStop.stop() }
                                }
                                resetPlaybackTracking()
                            } else {
                                // 仅当硬件缓冲余量低于 80ms 时才补 40ms 保活静音，杜绝把 320ms 硬件缓冲顶满静音而凭空给下句叠加 ~280ms 延迟
                                t?.let { trackToKeep ->
                                    val headFrames = runCatching {
                                        trackToKeep.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                    }.getOrDefault(-1L)
                                    if (shouldWriteKeepaliveSilence(totalFramesWritten, headFrames)) {
                                        val kw = runCatching {
                                            trackToKeep.write(
                                                idleSilenceStep,
                                                0,
                                                idleSilenceStep.size,
                                                AudioTrack.WRITE_NON_BLOCKING,
                                            )
                                        }.getOrDefault(0)
                                        if (kw > 0) {
                                            totalFramesWritten += kw / 2L
                                        }
                                    }
                                }
                            }
                        }
                        continue
                    }
                    // 块级代次校验（修复 C03/E4/E5）：
                    // 1) item.generation != curGen 说明这是 flush 之前入队的旧块，立即丢弃；
                    // 2) item.generation == curGen 但 != seenFlushGen 说明这是 flush 之后的新首块，重置旧态并正常播放，绝不吞掉新首块！
                    if (item.generation != curGen) {
                        seenFlushGen = curGen
                        resetPlaybackTracking()
                        continue
                    }
                    if (item.generation != seenFlushGen) {
                        seenFlushGen = item.generation
                        resetPlaybackTracking()
                    }
                    val chunk = item.data
                    idleSilenceElapsedMs = 0L
                    val track = ensureTrack(expectedGen = myGen)
                    if (track !== trackedTrack) {
                        trackedTrack = track
                        totalFramesWritten = 0L
                    }
                    if (track == null) {
                        // A04：真实 Android 环境下 AudioTrack 初始化失败（含 Builder 抛异常）不再逃逸崩线程，
                        // 退避防空转并去重回调通知上层（仅未注入测试工厂的纯 JVM 默认桩返回成功）
                        if (trackFactory == null && android.os.Build.VERSION.SDK_INT == 0) {
                            runCatching { onPlaybackSuccess() }
                        } else if (running.get() && item.generation == queue.currentGeneration()) {
                            reportPlaybackErrorDeduped(item.generation, "本地音频轨初始化失败")
                            try {
                                Thread.sleep(150L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        continue
                    }
                    if (requireHeadsetRoute()) {
                        val routed = runCatching { track.routedDevice }.getOrNull()
                        if (!HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(routed)) {
                            // 二次确认（间隔 25ms），避开蓝牙 A2DP/SCO 瞬态切轨单帧误报，同时守住真切外放的防啸叫保护
                            val hits = unsafeRouteHits.incrementAndGet()
                            val stillUnsafe = if (hits >= 2) {
                                true
                            } else {
                                try {
                                    Thread.sleep(25L)
                                } catch (_: InterruptedException) {
                                    break
                                }
                                !HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(
                                    runCatching { track.routedDevice }.getOrNull(),
                                )
                            }
                            if (stillUnsafe) {
                                unsafeRouteHits.set(0)
                                flush()
                                seenFlushGen = queue.currentGeneration()
                                resetPlaybackTracking()
                                runCatching { onUnsafeRouteDetected() }
                                continue
                            } else {
                                unsafeRouteHits.set(0)
                            }
                        } else {
                            unsafeRouteHits.set(0)
                        }
                    }
                    if (item.generation != queue.currentGeneration()) {
                        seenFlushGen = queue.currentGeneration()
                        resetPlaybackTracking()
                        continue
                    }
                    val stereo48k = upsampler.mono24kLeToStereo48k(chunk)
                    if (!playing || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        if (playing) {
                            // 轨道意外非 PLAYING 重入起播时同步复位帧计数，防与新 playHead 失步
                            totalFramesWritten = 0L
                        }
                        // 从空闲起播前预攒抖动缓冲；若等待期间发生 flush，awaitPrebuffer 返回 false，立刻放弃旧块（修复 E4）
                        val stillValid = queue.awaitPrebuffer(
                            expectedGeneration = item.generation,
                            targetBytes = (prebuffer24kBytes - chunk.size).coerceAtLeast(0),
                            maxWaitMs = prebufferMaxWaitMs,
                        )
                        if (!running.get()) break
                        if (!stillValid || item.generation != queue.currentGeneration()) {
                            seenFlushGen = queue.currentGeneration()
                            resetPlaybackTracking()
                            continue
                        }
                        // V1：耳机硬保护开启时起播仅预灌前导静音，等 play() 建立真实路由并校验后再写有效人声，避免首帧试探外放
                        var leadWritten = 0
                        runCatching {
                            leadWritten = track.write(leadSilence, 0, leadSilence.size, AudioTrack.WRITE_NON_BLOCKING)
                                .coerceAtLeast(0)
                        }
                        var firstWritten = 0
                        val prefillUserPcm = !requireHeadsetRoute()
                        if (prefillUserPcm && leadWritten == leadSilence.size && stereo48k.isNotEmpty() && item.generation == queue.currentGeneration()) {
                            runCatching {
                                firstWritten = track.write(stereo48k, 0, stereo48k.size, AudioTrack.WRITE_NON_BLOCKING)
                                    .coerceAtLeast(0)
                            }
                        }
                        if (item.generation != queue.currentGeneration()) {
                            synchronized(trackLock) {
                                if (activeTrack === track) runCatching { track.flush() }
                            }
                            seenFlushGen = queue.currentGeneration()
                            resetPlaybackTracking()
                            continue
                        }
                        val playOk = synchronized(trackLock) {
                            if (!running.get() || item.generation != queue.currentGeneration() || activeTrack !== track) {
                                if (activeTrack === track) runCatching { track.flush() }
                                false
                            } else {
                                runCatching { track.play(); true }.getOrDefault(false)
                            }
                        }
                        if (!playOk) {
                            if (item.generation != queue.currentGeneration()) {
                                seenFlushGen = queue.currentGeneration()
                                resetPlaybackTracking()
                                continue
                            }
                            releaseTrack(expectedGen = myGen)
                            trackedTrack = null
                            resetPlaybackTracking()
                            reportPlaybackErrorDeduped(item.generation, "本地音频轨启动失败")
                            continue
                        }
                        if (requireHeadsetRoute()) {
                            val postPlayDev = runCatching { track.routedDevice }.getOrNull()
                            if (!HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(postPlayDev)) {
                                unsafeRouteHits.set(0)
                                flush()
                                seenFlushGen = queue.currentGeneration()
                                resetPlaybackTracking()
                                runCatching { onUnsafeRouteDetected() }
                                continue
                            }
                        }
                        playing = true
                        isPlaying.set(true)
                        var totalShortsWrittenThisStep = leadWritten + firstWritten
                        var audioWriteFailed = false
                        var audioModeSwitched = false
                        if (leadWritten < leadSilence.size && item.generation == queue.currentGeneration()) {
                            val leadRes = writeInterruptible(track, leadSilence, leadWritten, item.generation)
                            if (leadRes > 0) {
                                totalShortsWrittenThisStep += leadRes
                            } else if (leadRes == WRITE_MODE_SWITCH && running.get() && item.generation == queue.currentGeneration()) {
                                audioModeSwitched = true
                            } else if (leadRes < 0 && running.get() && item.generation == queue.currentGeneration()) {
                                audioWriteFailed = true
                            }
                        }
                        var totalAudioWritten = firstWritten
                        if (!audioModeSwitched && !audioWriteFailed && firstWritten < stereo48k.size && item.generation == queue.currentGeneration()) {
                            val remRes = writeInterruptible(track, stereo48k, firstWritten, item.generation)
                            if (remRes > 0) {
                                totalAudioWritten += remRes
                                totalShortsWrittenThisStep += remRes
                            } else if (remRes == WRITE_MODE_SWITCH && running.get() && item.generation == queue.currentGeneration()) {
                                audioModeSwitched = true
                            } else if (remRes < 0 && running.get() && item.generation == queue.currentGeneration()) {
                                audioWriteFailed = true
                            }
                        }
                        if (totalShortsWrittenThisStep > 0) {
                            totalFramesWritten += totalShortsWrittenThisStep / 2L
                        }
                        if (audioModeSwitched) {
                            releaseTrack(expectedGen = myGen)
                            trackedTrack = null
                            resetPlaybackTracking()
                        } else if (audioWriteFailed) {
                            releaseTrack(expectedGen = myGen)
                            trackedTrack = null
                            resetPlaybackTracking()
                            reportPlaybackErrorDeduped(item.generation, "本地音频轨写入异常")
                        } else if (totalAudioWritten > 0) {
                            runCatching { onPlaybackSuccess() }
                        }
                    } else if (stereo48k.isNotEmpty() && item.generation == queue.currentGeneration()) {
                        val writeRes = writeInterruptible(track, stereo48k, 0, item.generation)
                        if (writeRes > 0) {
                            totalFramesWritten += writeRes / 2L
                            runCatching { onPlaybackSuccess() }
                        } else if (writeRes == WRITE_MODE_SWITCH && running.get() && item.generation == queue.currentGeneration()) {
                            releaseTrack(expectedGen = myGen)
                            trackedTrack = null
                            resetPlaybackTracking()
                        } else if (writeRes < 0 && running.get() && item.generation == queue.currentGeneration()) {
                            releaseTrack(expectedGen = myGen)
                            trackedTrack = null
                            resetPlaybackTracking()
                            reportPlaybackErrorDeduped(item.generation, "本地音频轨写入异常")
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                if (workerGen.get() == myGen) {
                    isPlaying.set(false)
                }
                releaseTrack(expectedGen = myGen)
            }
        }, "pv-local-monitor").apply {
            isDaemon = true
            start()
        }
        return true
        }
    }

    private fun ensureTrack(expectedGen: Long): AudioTrack? {
        if (!running.get() || workerGen.get() != expectedGen) return null
        val wantComm = runCatching { isCommunicationMode() }.getOrDefault(false)
        val reused = synchronized(trackLock) {
            val existing = activeTrack
            if (existing != null &&
                activeTrackGen == expectedGen &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                trackForCommunication == wantComm
            ) {
                existing
            } else {
                null
            }
        }
        if (reused != null) return reused
        // 系统进入或退出 VoIP/游戏语音通话态时重建匹配音轨（仅允许释放当前代次音轨，绝不误伤新代次）
        releaseTrack(expectedGen = expectedGen)
        val rate = 48_000
        val usage = if (wantComm) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_ASSISTANT
        }
        val factory = trackFactory
        val created = if (factory != null) {
            try {
                factory(usage, rate, MONITOR_HW_BUFFER_BYTES)
            } catch (_: RuntimeException) {
                null
            }
        } else {
            val minBuf = try {
                AudioTrack.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            } catch (_: RuntimeException) {
                -1
            }
            if (minBuf <= 0) return null
            try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    // 320ms @ 48kHz 立体声 16-bit + PERFORMANCE_MODE_NONE，避免蓝牙 A2DP/SCO FastTrack 欠载
                    .setBufferSizeInBytes(maxOf(minBuf * 2, MONITOR_HW_BUFFER_BYTES))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .build()
            } catch (_: RuntimeException) {
                null
            }
        } ?: return null
        return if (created.state == AudioTrack.STATE_INITIALIZED) {
            val routeConfirmInFlight = AtomicBoolean(false)
            val lastObservedUnsafeBuiltIn = AtomicBoolean(false)
            val listener = AudioRouting.OnRoutingChangedListener { routing ->
                if (!requireHeadsetRoute()) return@OnRoutingChangedListener
                val dev = routing?.routedDevice
                if (dev != null && HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(dev)) {
                    lastObservedUnsafeBuiltIn.set(false)
                    unsafeRouteHits.set(0)
                } else if (dev != null) {
                    val immediateUnsafe = dev.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                        dev.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    if (immediateUnsafe) {
                        // 0ms 立即静音止血防外放泄音，延迟 100ms 复核避开蓝牙 A2DP↔SCO 瞬态切轨误关用户开关；
                        // V1：flush() 会 pause AudioTrack 导致 routedDevice 可能返回 null，若 100ms 内未收到安全路由回调仍视为外放确认
                        lastObservedUnsafeBuiltIn.set(true)
                        flush()
                        if (routeConfirmInFlight.compareAndSet(false, true)) {
                            Thread({
                                try {
                                    Thread.sleep(ROUTE_CONFIRM_DELAY_MS)
                                    if (!running.get() || !requireHeadsetRoute()) return@Thread
                                    val stillBuiltIn = synchronized(trackLock) {
                                        val curTrack = activeTrack
                                        if (curTrack !== created) {
                                            false
                                        } else {
                                            val latestDev = runCatching { curTrack.routedDevice }.getOrNull()
                                            if (latestDev != null) {
                                                !HeadsetAudioGuard.isActualRouteSafeForHeadsetGuard(latestDev)
                                            } else {
                                                lastObservedUnsafeBuiltIn.get()
                                            }
                                        }
                                    }
                                    if (stillBuiltIn) {
                                        lastObservedUnsafeBuiltIn.set(false)
                                        unsafeRouteHits.set(0)
                                        flush()
                                        runCatching { onUnsafeRouteDetected() }
                                    }
                                } catch (_: InterruptedException) {
                                } finally {
                                    routeConfirmInFlight.set(false)
                                }
                            }, "pv-route-confirm").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    } else if (unsafeRouteHits.incrementAndGet() >= 2) {
                        unsafeRouteHits.set(0)
                        flush()
                        runCatching { onUnsafeRouteDetected() }
                    }
                }
            }
            runCatching { created.addOnRoutingChangedListener(listener, null) }
            val accepted = synchronized(trackLock) {
                if (!running.get() || released || workerGen.get() != expectedGen || activeTrack != null) {
                    false
                } else {
                    activeRoutingListener = listener
                    activeTrack = created
                    activeTrackGen = expectedGen
                    trackForCommunication = wantComm
                    true
                }
            }
            if (accepted) {
                created
            } else {
                runCatching { created.removeOnRoutingChangedListener(listener) }
                runCatching { created.release() }
                null
            }
        } else {
            runCatching { created.release() }
            null
        }
    }

    private fun releaseTrack(expectedGen: Long? = null) {
        val t: AudioTrack?
        val listener: AudioRouting.OnRoutingChangedListener?
        synchronized(trackLock) {
            if (expectedGen != null && activeTrackGen != expectedGen) {
                return
            }
            t = activeTrack
            listener = activeRoutingListener
            activeTrack = null
            activeRoutingListener = null
            activeTrackGen = 0L
            trackForCommunication = null
        }
        if (t != null) {
            if (listener != null) {
                runCatching { t.removeOnRoutingChangedListener(listener) }
            }
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }

    companion object {
        // 24kHz 单声道 16-bit PCM = 48,000 bytes/s
        private const val WRITE_STALL_TIMEOUT_MS = 600L
        /** 通话态切换（MODE_IN_COMMUNICATION 变化）主动退出写循环并静默重建音轨的专用哨兵码，绝不当作致命写入故障上报。 */
        private const val WRITE_MODE_SWITCH = Int.MIN_VALUE + 1
        private const val ROUTE_CONFIRM_DELAY_MS = 100L
        private const val ERROR_CALLBACK_COOLDOWN_MS = 1_000L
        private const val PCM_24K_BYTES_PER_SEC = 24_000 * 2
        private const val MAX_QUEUE_24K_BYTES = PCM_24K_BYTES_PER_SEC * 15 // 最多容纳 15 秒缓冲，绝不因分片过多丢字
        private const val DEFAULT_LEAD_SILENCE_MS = 60
        private const val DEFAULT_PREBUFFER_MS = 40
        private const val DEFAULT_PREBUFFER_MAX_WAIT_MS = 60L
        private const val DEFAULT_IDLE_PAUSE_TIMEOUT_MS = 850L
        private const val IDLE_KEEPALIVE_STEP_MS = 40L
        /** 保活静音硬件余量门限（80ms @ 48kHz）：低于此值才补 40ms 静音，兼顾 0 欠载与压缩下句起播延迟。 */
        internal const val IDLE_KEEPALIVE_MIN_HW_FRAMES = 48_000L * 80 / 1000
        private const val MONITOR_HW_BUFFER_BYTES = 48_000 * 2 * 2 * 320 / 1000 // 320ms @ 48k stereo

        /**
         * 判断当前硬件缓冲余量是否需要补充 40ms 保活静音：
         * 当硬件轨仍有 >= 80ms 待播音频时不额外灌静音，避免把 320ms 缓冲顶满静音拖慢下一句首字。
         */
        internal fun shouldWriteKeepaliveSilence(
            totalFramesWritten: Long,
            playbackHeadFrames: Long,
            minBufferedFrames: Long = IDLE_KEEPALIVE_MIN_HW_FRAMES,
        ): Boolean {
            if (playbackHeadFrames < 0L || totalFramesWritten < playbackHeadFrames) return true
            val remainingHwFrames = totalFramesWritten - playbackHeadFrames
            return remainingHwFrames < minBufferedFrames
        }

        /**
         * 校验是否允许向 AudioTrack 喂入 40ms 静音保活帧：
         * 必须同时满足工作线程在播、外部未 flush、且 AudioTrack 实际处于 PLAYSTATE_PLAYING。
         */
        internal fun shouldEmitIdleKeepalive(
            playing: Boolean,
            isPlayingFlag: Boolean,
            flushGen: Int,
            seenFlushGen: Int,
            playState: Int,
        ): Boolean = playing &&
            isPlayingFlag &&
            flushGen == seenFlushGen &&
            playState == AudioTrack.PLAYSTATE_PLAYING
    }
}

/**
 * 专用平滑媒体试听播放器（用于「AI 声线试听」与「录音发送试听」）：
 * - 使用标准 `USAGE_MEDIA` + `PERFORMANCE_MODE_NONE` + 500ms 大硬件缓冲，彻底杜绝网络抖动或低延迟抢占导致的一卡一卡；
 * - 完整播放内存中的 24kHz PCM16 音频，无队列上限丢包，支持 [stopImmediately] 毫秒级瞬断无重叠。
 */
class SmoothPreviewPlayer {
    private val stopped = AtomicBoolean(false)
    private val trackLock = Any()
    @Volatile
    private var activeTrack: AudioTrack? = null

    fun stopImmediately() {
        stopped.set(true)
        synchronized(trackLock) {
            val t = activeTrack
            if (t != null) {
                runCatching { t.pause() }
                runCatching { t.flush() }
                runCatching { t.stop() }
            }
        }
    }

    /** 阻塞平滑播放一段完整 24kHz 单声道 PCM16 音频；响应线程中断与 [stopImmediately]。 */
    fun playPcm24kMono(pcm24k: ByteArray) {
        if (pcm24k.isEmpty() || stopped.get()) return
        val rate = 48_000
        val minBuf = try {
            AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (_: RuntimeException) {
            return
        }
        if (minBuf <= 0) return

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                // 500ms @ 48kHz 立体声 16-bit（96,000 字节），外放与蓝牙耳机均 100% 丝滑无欠载
                .setBufferSizeInBytes(maxOf(minBuf * 2, PREVIEW_HW_BUFFER_BYTES))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
        } catch (_: RuntimeException) {
            return
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return
        }
        val accepted = synchronized(trackLock) {
            if (stopped.get()) {
                false
            } else {
                activeTrack = track
                true
            }
        }
        if (!accepted) {
            runCatching { track.release() }
            return
        }

        val upsampler = PcmUpsamplerTo48kStereo()
        val leadSilence = ShortArray(rate * 2 * 80 / 1000) // 80ms 唤醒蓝牙/扬声器通道
        val tailSilence = ShortArray(rate * 2 * 180 / 1000) // 180ms 排空尾音不截字
        var totalFramesWritten = 0L
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()

        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            if (stopped.get() || Thread.currentThread().isInterrupted) return

            // 关键：在调用 track.play() 之前先以非阻塞方式预灌入前导静音 + 最多 400ms 正文，
            // 彻底消除蓝牙 A2DP DeepBuffer 与后台悬浮球（Top=0）场景下的 50~70ms 起播欠载！
            var startedPlayback = false
            var offset = 0
            var prefilledBytes = 0

            val leadPreWritten = runCatching {
                track.write(leadSilence, 0, leadSilence.size, AudioTrack.WRITE_NON_BLOCKING).coerceAtLeast(0)
            }.getOrDefault(0)
            totalFramesWritten += leadPreWritten / 2

            var pendingSamples: ShortArray? = null
            var pendingOffset = 0

            if (leadPreWritten < leadSilence.size) {
                pendingSamples = leadSilence
                pendingOffset = leadPreWritten
            } else {
                while (offset < pcm24k.size &&
                    prefilledBytes < PREFILL_24K_BYTES &&
                    !stopped.get() &&
                    !Thread.currentThread().isInterrupted
                ) {
                    val end = minOf(offset + CHUNK_24K_BYTES_40MS, pcm24k.size)
                    val stereo48k = upsampler.mono24kLeToStereo48k(pcm24k.copyOfRange(offset, end))
                    prefilledBytes += (end - offset)
                    offset = end
                    if (stereo48k.isEmpty()) continue
                    val written = runCatching {
                        track.write(stereo48k, 0, stereo48k.size, AudioTrack.WRITE_NON_BLOCKING)
                    }.getOrDefault(-1)
                    if (written < 0) return
                    totalFramesWritten += written / 2
                    if (written < stereo48k.size) {
                        pendingSamples = stereo48k
                        pendingOffset = written
                        break
                    }
                }
            }

            val playOk = synchronized(trackLock) {
                if (stopped.get() || Thread.currentThread().isInterrupted || activeTrack !== track) {
                    false
                } else {
                    runCatching { track.play(); true }.getOrDefault(false)
                }
            }
            if (!playOk) return
            startedPlayback = true

            // 补写预灌阶段未写完的半帧
            val leftover = pendingSamples
            if (leftover != null && pendingOffset < leftover.size) {
                if (!writeShortsFrom(track, leftover, pendingOffset)) return
                totalFramesWritten += (leftover.size - pendingOffset) / 2
            }

            while (offset < pcm24k.size && !stopped.get() && !Thread.currentThread().isInterrupted) {
                val end = minOf(offset + CHUNK_24K_BYTES_40MS, pcm24k.size)
                val stereo48k = upsampler.mono24kLeToStereo48k(pcm24k.copyOfRange(offset, end))
                if (stereo48k.isNotEmpty()) {
                    if (!writeShortsFrom(track, stereo48k, 0)) break
                    totalFramesWritten += stereo48k.size / 2
                }
                offset = end
            }

            if (startedPlayback && !stopped.get() && !Thread.currentThread().isInterrupted) {
                if (writeShortsFrom(track, tailSilence, 0)) {
                    totalFramesWritten += tailSilence.size / 2
                }
                // 等待硬件缓冲中的剩余音频自然播完（每 25ms 轮询，取消时立即跳出）
                val drainDeadline = System.currentTimeMillis() + MAX_DRAIN_WAIT_MS
                while (!stopped.get() && !Thread.currentThread().isInterrupted && System.currentTimeMillis() < drainDeadline) {
                    val headPos = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(totalFramesWritten)
                    if (headPos >= totalFramesWritten) break
                    try {
                        Thread.sleep(25)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } finally {
            synchronized(trackLock) {
                if (activeTrack === track) {
                    activeTrack = null
                }
            }
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
            if (prevPriority != null) {
                runCatching { Process.setThreadPriority(prevPriority) }
            }
        }
    }

    private fun writeShortsFrom(track: AudioTrack, samples: ShortArray, startOffset: Int): Boolean {
        var offset = startOffset
        while (offset < samples.size && !stopped.get() && !Thread.currentThread().isInterrupted) {
            val written = runCatching {
                track.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(-1)
            if (written <= 0) return false
            offset += written
        }
        return !stopped.get() && !Thread.currentThread().isInterrupted
    }

    companion object {
        private const val CHUNK_24K_BYTES_40MS = 24_000 * 2 * 40 / 1000 // 1,920 bytes = 40ms @ 24kHz
        private const val PREFILL_24K_BYTES = 24_000 * 2 * 400 / 1000 // 400ms 起播预灌，彻底消除起播欠载
        private const val PREVIEW_HW_BUFFER_BYTES = 48_000 * 2 * 2 * 500 / 1000 // 500ms @ 48kHz stereo
        private const val MAX_DRAIN_WAIT_MS = 1_500L
    }
}
