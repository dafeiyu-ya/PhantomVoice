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
 * 内置 0..5 shorts 跨块进位缓冲，确保任意拆块边界与整块输入输出完全等价、不丢样本也不错位左右声道。
 */
class PcmDownsamplerTo16kMono {
    private val carry = ShortArray(6)
    private var carryLen = 0

    fun reset() {
        carryLen = 0
    }

    fun stereo48kToMono16kLe(src: ShortArray, lengthShorts: Int = src.size): ByteArray {
        val len = lengthShorts.coerceIn(0, src.size)
        if (len <= 0) return ByteArray(0)
        // 每 3 个立体声帧（6 shorts @ 48kHz）合并输出 1 个单声道样本（2 bytes @ 16kHz）
        val totalShorts = carryLen + len
        if (totalShorts < 6) {
            System.arraycopy(src, 0, carry, carryLen, len)
            carryLen = totalShorts
            return ByteArray(0)
        }
        val outSamples = totalShorts / 6
        val rem = totalShorts % 6
        val out = ByteArray(outSamples * 2)
        var outIdx = 0
        var srcIdx = 0

        if (carryLen > 0) {
            val need = 6 - carryLen
            System.arraycopy(src, 0, carry, carryLen, need)
            srcIdx = need
            carryLen = 0
            val avg = mixSixShorts(carry, 0)
            out[outIdx++] = (avg and 0xFF).toByte()
            out[outIdx++] = ((avg ushr 8) and 0xFF).toByte()
        }

        val fullEnd = len - rem
        while (srcIdx + 6 <= fullEnd) {
            val avg = mixSixShorts(src, srcIdx)
            out[outIdx++] = (avg and 0xFF).toByte()
            out[outIdx++] = ((avg ushr 8) and 0xFF).toByte()
            srcIdx += 6
        }

        if (rem > 0) {
            System.arraycopy(src, srcIdx, carry, 0, rem)
            carryLen = rem
        }
        return out
    }

    private fun mixSixShorts(buf: ShortArray, idx: Int): Int {
        val s0 = (buf[idx].toInt() + buf[idx + 1].toInt()) shr 1
        val s1 = (buf[idx + 2].toInt() + buf[idx + 3].toInt()) shr 1
        val s2 = (buf[idx + 4].toInt() + buf[idx + 5].toInt()) shr 1
        return ((s0 + s1 + s2) / 3).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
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
 * 蓝牙通话麦（BT SCO / LE Audio）轻量自适应软增益与峰值防削波保护器：
 * - 解决部分蓝牙耳机在 VoIP 通话（MODE_IN_COMMUNICATION + BT_SCO）下原始 HFP 拾音电平比手机主麦低 20~25 dB
 *   （说话仅 -46~-52 dBFS、RMS 80~166，跨不过固定 VAD 门限且 ASR 偏小声）的问题；
 * - 仅在物理麦实际路由到蓝牙通话麦时生效，切回手机内置麦/有线麦时零开销直通；
 * - 自带瞬时峰值保护（封顶 -2 dBFS）与帧内线性增益插值，换大音量蓝牙耳机绝不爆音、无切换咔哒声。
 */
class BtScoMicGainNormalizer {
    private var currentGain: Float = MIN_GAIN
    private var btActivated: Boolean = false
    private var noiseFloorRms: Float = INITIAL_NOISE_FLOOR_RMS

    fun gain(): Float = if (btActivated) currentGain else DEFAULT_GAIN

    fun reset() {
        currentGain = MIN_GAIN
        btActivated = false
        noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
    }

    /**
     * 原地对 16-bit Little-Endian 单声道 PCM 帧应用蓝牙麦增益归一化。
     * @param active 当前实际采音设备是否为蓝牙通话麦（TYPE_BLUETOOTH_SCO / TYPE_BLE_HEADSET）
     */
    fun processInPlace(bytes: ByteArray, length: Int = bytes.size, active: Boolean) {
        val samples = length / 2
        if (samples <= 0) return

        if (!active) {
            if (btActivated) {
                btActivated = false
                noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
                if (currentGain > MIN_GAIN + 0.01f) {
                    // 挂断切回手机主麦瞬间在 1 帧（20ms）内平滑淡回 1.0x 并做峰值保护，避免爆音与咔哒声
                    var rawPeak = 0
                    for (i in 0 until samples) {
                        val lo = bytes[i * 2].toInt() and 0xFF
                        val hi = bytes[i * 2 + 1].toInt()
                        val s = ((hi shl 8) or lo).toShort().toInt()
                        val absS = if (s < 0) -s else s
                        if (absS > rawPeak) rawPeak = absS
                    }
                    val peakCap = if (rawPeak > 0) (PEAK_CEILING / rawPeak.toFloat()).coerceIn(MIN_GAIN, MAX_GAIN) else MAX_GAIN
                    val startGain = minOf(currentGain, peakCap)
                    applyLinearGain(bytes, samples, startGain, MIN_GAIN)
                }
                currentGain = MIN_GAIN
            }
            return
        }

        if (!btActivated) {
            btActivated = true
            currentGain = DEFAULT_GAIN
            noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
        }

        var sumSq = 0.0
        var rawPeak = 0
        for (i in 0 until samples) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            val absS = if (s < 0) -s else s
            if (absS > rawPeak) rawPeak = absS
            sumSq += s.toDouble() * s.toDouble()
        }
        val rawRms = sqrt(sumSq / samples).toFloat()

        // 慢速底噪估计：安静时快速收敛，仅在低幅非人声底噪带（<= 105 RMS）慢速跟进稳态风扇/环境底噪，
        // 既避免环境底噪被泵吸到 6.5x 误触发 VAD，又不把低电平蓝牙耳机人声（120+ RMS）误计为底噪
        if (rawRms < noiseFloorRms) {
            noiseFloorRms = (noiseFloorRms * 0.85f + rawRms * 0.15f).coerceIn(1.0f, MAX_TRACKED_NOISE_FLOOR_RMS)
        } else if (rawRms <= MAX_TRACKED_NOISE_FLOOR_RMS) {
            noiseFloorRms = (noiseFloorRms * 0.97f + rawRms * 0.03f).coerceIn(1.0f, MAX_TRACKED_NOISE_FLOOR_RMS)
        }

        val noiseSafeMaxGain = (MAX_BOOSTED_NOISE_RMS / noiseFloorRms).coerceIn(MIN_GAIN, MAX_GAIN)
        val speechGate = maxOf(ADAPT_SPEECH_FLOOR_RMS, noiseFloorRms * 2.5f)
        val prevGain = currentGain
        val peakCapGain = if (rawPeak > 0) {
            (PEAK_CEILING / rawPeak.toFloat()).coerceIn(MIN_GAIN, MAX_GAIN)
        } else {
            MAX_GAIN
        }

        var nextGain = currentGain
        if (rawPeak > 0 && rawPeak * nextGain > PEAK_CEILING) {
            // 瞬时峰值压限：大音量蓝牙耳机或突发爆破音立即回拉，严防削波失真
            nextGain = minOf(nextGain, peakCapGain)
        } else if (rawRms >= speechGate) {
            // 有效人声段自适应目标响度，受底噪安全上限与峰值封顶双重约束
            val desired = minOf(
                (TARGET_SPEECH_RMS / rawRms).coerceIn(MIN_GAIN, noiseSafeMaxGain),
                peakCapGain,
            )
            val coeff = if (desired < nextGain) ATTACK_ALPHA else RELEASE_ALPHA
            nextGain += (desired - nextGain) * coeff
        } else if (nextGain > noiseSafeMaxGain) {
            // 高底噪环境下自动向底噪安全上限回落，杜绝原声透传嘶嘶底噪与 VAD 误开麦
            nextGain += (noiseSafeMaxGain - nextGain) * ATTACK_ALPHA
        }
        nextGain = nextGain.coerceIn(MIN_GAIN, MAX_GAIN)
        currentGain = nextGain

        // 命中峰值压限时同步收紧插值起点，防止 20ms 帧前半段发生硬削波
        val startGain = if (rawPeak > 0 && rawPeak * prevGain > PEAK_CEILING) {
            minOf(prevGain, peakCapGain)
        } else {
            prevGain
        }
        applyLinearGain(bytes, samples, startGain, nextGain)
    }

    private fun applyLinearGain(bytes: ByteArray, samples: Int, startGain: Float, endGain: Float) {
        val invSamples = 1.0f / samples.toFloat()
        val deltaGain = endGain - startGain
        for (i in 0 until samples) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            val g = startGain + deltaGain * (i.toFloat() * invSamples)
            val scaled = (s * g).toInt().coerceIn(-32768, 32767)
            bytes[i * 2] = (scaled and 0xFF).toByte()
            bytes[i * 2 + 1] = ((scaled ushr 8) and 0xFF).toByte()
        }
    }

    companion object {
        const val MIN_GAIN = 1.0f
        const val DEFAULT_GAIN = 4.5f
        const val MAX_GAIN = 6.5f
        private const val INITIAL_NOISE_FLOOR_RMS = 10f
        private const val MAX_TRACKED_NOISE_FLOOR_RMS = 105f
        private const val MAX_BOOSTED_NOISE_RMS = 160f
        private const val TARGET_SPEECH_RMS = 1600f
        private const val ADAPT_SPEECH_FLOOR_RMS = 55f
        private const val PEAK_CEILING = 26_000f
        private const val ATTACK_ALPHA = 0.35f
        private const val RELEASE_ALPHA = 0.12f

        fun isBluetoothVoiceMicDeviceType(deviceType: Int?): Boolean =
            deviceType == 7 || deviceType == 26 // TYPE_BLUETOOTH_SCO (7) / TYPE_BLE_HEADSET (26)
    }
}
