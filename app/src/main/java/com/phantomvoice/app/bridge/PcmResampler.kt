package com.phantomvoice.app.bridge

import kotlin.math.sqrt

/**
 * 轻量实时 PCM 重采样器（零外置依赖，保留跨帧边界采样点避免爆音）。
 */
class PcmUpsamplerTo48kStereo {
    private var prev24kSample: Short = 0
    private var prev16kSample: Short = 0
    private var carry24kByte: Int = -1
    private var carry16kByte: Int = -1

    fun reset() {
        prev24kSample = 0
        prev16kSample = 0
        carry24kByte = -1
        carry16kByte = -1
    }

    /** 24 kHz MONO PCM16LE -> 48 kHz STEREO PCM16 (支持奇数长度分片字节对齐). */
    fun mono24kLeToStereo48k(pcmLeBytes: ByteArray): ShortArray {
        val aligned = alignEvenBytes(pcmLeBytes, is24k = true)
        val sampleCount = aligned.size / 2
        if (sampleCount <= 0) return ShortArray(0)
        val out = ShortArray(sampleCount * 4)
        var prev = prev24kSample.toInt()
        var outIdx = 0
        for (i in 0 until sampleCount) {
            val lo = aligned[i * 2].toInt() and 0xFF
            val hi = aligned[i * 2 + 1].toInt()
            val cur = ((hi shl 8) or lo).toShort().toInt()
            val mid = ((prev + cur) shr 1).toShort()
            val curS = cur.toShort()
            out[outIdx++] = mid
            out[outIdx++] = mid
            out[outIdx++] = curS
            out[outIdx++] = curS
            prev = cur
        }
        prev24kSample = prev.toShort()
        return out
    }

    /** 16 kHz MONO PCM16LE -> 48 kHz STEREO PCM16 (支持奇数长度分片字节对齐). */
    fun mono16kLeToStereo48k(pcmLeBytes: ByteArray): ShortArray {
        val aligned = alignEvenBytes(pcmLeBytes, is24k = false)
        val sampleCount = aligned.size / 2
        if (sampleCount <= 0) return ShortArray(0)
        val out = ShortArray(sampleCount * 6)
        var prev = prev16kSample.toInt()
        var outIdx = 0
        for (i in 0 until sampleCount) {
            val lo = aligned[i * 2].toInt() and 0xFF
            val hi = aligned[i * 2 + 1].toInt()
            val cur = ((hi shl 8) or lo).toShort().toInt()
            val s1 = ((prev * 2 + cur) / 3).toShort()
            val s2 = ((prev + cur * 2) / 3).toShort()
            val s3 = cur.toShort()
            out[outIdx++] = s1
            out[outIdx++] = s1
            out[outIdx++] = s2
            out[outIdx++] = s2
            out[outIdx++] = s3
            out[outIdx++] = s3
            prev = cur
        }
        prev16kSample = prev.toShort()
        return out
    }

    private fun alignEvenBytes(input: ByteArray, is24k: Boolean): ByteArray {
        if (input.isEmpty()) return input
        val carry = if (is24k) carry24kByte else carry16kByte
        val combined = if (carry >= 0) {
            ByteArray(input.size + 1).apply {
                this[0] = carry.toByte()
                System.arraycopy(input, 0, this, 1, input.size)
            }
        } else {
            input
        }
        val nextCarry = if ((combined.size and 1) != 0) combined[combined.size - 1].toInt() and 0xFF else -1
        if (is24k) carry24kByte = nextCarry else carry16kByte = nextCarry
        return if (nextCarry >= 0) combined.copyOf(combined.size - 1) else combined
    }
}

/**
 * 轻量抗混叠降采样器：将白名单目标 App 捕获的 48kHz STEREO PCM16 降采样为 16kHz MONO PCM16LE（3:1 均值抽取）。
 */
class PcmDownsamplerTo16kMono {
    fun stereo48kToMono16kLe(src: ShortArray, lengthShorts: Int = src.size): ByteArray {
        // 每 3 个立体声帧（6 shorts @ 48kHz）合并输出 1 个单声道样本（2 bytes @ 16kHz）
        val outSamples = lengthShorts / 6
        if (outSamples <= 0) return ByteArray(0)
        val out = ByteArray(outSamples * 2)
        var srcIdx = 0
        var outIdx = 0
        for (i in 0 until outSamples) {
            val s0 = (src[srcIdx].toInt() + src[srcIdx + 1].toInt()) shr 1
            val s1 = (src[srcIdx + 2].toInt() + src[srcIdx + 3].toInt()) shr 1
            val s2 = (src[srcIdx + 4].toInt() + src[srcIdx + 5].toInt()) shr 1
            val avg = ((s0 + s1 + s2) / 3).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[outIdx++] = (avg and 0xFF).toByte()
            out[outIdx++] = ((avg ushr 8) and 0xFF).toByte()
            srcIdx += 6
        }
        return out
    }
}

/**
 * 线程安全有界短整型环形缓冲（用于平滑输出到 r_submix AudioTrack，队列过长时自动丢弃最旧帧保低延迟）。
 */
class ShortRingBuffer(private val capacityShorts: Int) {
    private val data = ShortArray(capacityShorts)
    private var readPos = 0
    private var writePos = 0
    private var count = 0
    private var noiseState = 0x12345678

    @Synchronized
    fun write(src: ShortArray, offset: Int = 0, length: Int = src.size) {
        if (length <= 0) return
        if (length >= capacityShorts) {
            val start = offset + (length - capacityShorts)
            System.arraycopy(src, start, data, 0, capacityShorts)
            readPos = 0
            writePos = 0
            count = capacityShorts
            return
        }
        val overflow = (count + length) - capacityShorts
        if (overflow > 0) {
            readPos = (readPos + overflow) % capacityShorts
            count -= overflow
        }
        var remaining = length
        var srcIdx = offset
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityShorts - writePos)
            System.arraycopy(src, srcIdx, data, writePos, chunk)
            writePos = (writePos + chunk) % capacityShorts
            srcIdx += chunk
            remaining -= chunk
            count += chunk
        }
    }

    /**
     * 读取恰好 dst.size 个样本；不足部分默认以极微弱舒适底噪（±4，约 -78 dBFS，人耳不可闻）补齐，
     * 避免微信等 App 触发“连续 2 秒全零 PCM 判定为麦克风被占用并中断录音”的保护机制。
     */
    @Synchronized
    fun readOrSilence(dst: ShortArray, useComfortNoise: Boolean = true): Int {
        val toRead = minOf(dst.size, count)
        var remaining = toRead
        var dstIdx = 0
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityShorts - readPos)
            System.arraycopy(data, readPos, dst, dstIdx, chunk)
            readPos = (readPos + chunk) % capacityShorts
            dstIdx += chunk
            remaining -= chunk
            count -= chunk
        }
        if (toRead < dst.size) {
            if (!useComfortNoise) {
                dst.fill(0, toRead, dst.size)
            } else {
                var x = noiseState
                for (i in toRead until dst.size) {
                    x = x xor (x shl 13)
                    x = x xor (x ushr 17)
                    x = x xor (x shl 5)
                    // 范围 [-4, 4]（约 -78 dBFS），人耳不可闻且非全零
                    dst[i] = ((x and 7) - 4).toShort()
                }
                noiseState = if (x == 0) 0x12345678 else x
            }
        }
        return toRead
    }

    @Synchronized
    fun clear() {
        readPos = 0
        writePos = 0
        count = 0
    }

    @Synchronized
    fun availableShorts(): Int = count
}

object PcmMath {
    fun computeRmsPcm16Le(bytes: ByteArray, length: Int = bytes.size): Int {
        val samples = length / 2
        if (samples <= 0) return 0
        var sumSq = 0.0
        for (i in 0 until samples) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / samples).toInt()
    }
}

/**
 * 双路下行内录源仲裁器（通话纯回环轨 + 游戏/媒体只读轨）：
 * - 当白名单应用走独立 `USAGE_VOICE_COMMUNICATION` 通话轨（微信/QQ/Discord 等）时，
 *   一旦检测到有效人声（RMS >= [commActiveRmsThreshold]），优先输出纯净通话轨并在 [commPriorityHoldMs]
 *   内持续保持（确保句尾静默由通话轨闭合 VAD，不被游戏音效或系统提示音污染或双倍发帧）；
 * - 当通话轨无活跃语音（例如王者荣耀等游戏队友语音混在 `USAGE_MEDIA`/`USAGE_GAME`）时，
 *   无缝由媒体/游戏只读轨驱动 1× 实时帧率回传，确保字幕与译文播报永不因消原声而“失聪”。
 */
class DualCaptureSourceArbitrator(
    private val commActiveRmsThreshold: Int = DEFAULT_COMM_ACTIVE_RMS,
    private val commPriorityHoldMs: Long = DEFAULT_COMM_PRIORITY_HOLD_MS,
) {
    @Volatile
    private var lastCommActiveAtMs: Long = 0L

    fun shouldEmitCommFrame(commRms: Int, nowMs: Long): Boolean {
        if (commRms >= commActiveRmsThreshold) {
            lastCommActiveAtMs = nowMs
            return true
        }
        val last = lastCommActiveAtMs
        return last > 0L && (nowMs - last) <= commPriorityHoldMs
    }

    fun shouldEmitMediaFrame(nowMs: Long): Boolean {
        val last = lastCommActiveAtMs
        return last == 0L || (nowMs - last) > commPriorityHoldMs
    }

    fun reset() {
        lastCommActiveAtMs = 0L
    }

    companion object {
        const val DEFAULT_COMM_ACTIVE_RMS = 40
        const val DEFAULT_COMM_PRIORITY_HOLD_MS = 2_500L
    }
}
