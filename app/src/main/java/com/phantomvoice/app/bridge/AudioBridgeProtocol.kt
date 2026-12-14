package com.phantomvoice.app.bridge

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest

object AudioBridgeProtocol {
    const val MAGIC: Int = 0x50564231 // "PVB1"
    const val MAX_PAYLOAD_BYTES: Int = 128 * 1024

    const val TYPE_AUTH: Byte = 1
    const val TYPE_AUTH_OK: Byte = 2
    const val TYPE_MIC_PCM_16K: Byte = 3
    const val TYPE_INJECT_PCM_24K: Byte = 4
    const val TYPE_INJECT_PCM_16K: Byte = 5
    const val TYPE_CLEAR_QUEUE: Byte = 6
    const val TYPE_TELEMETRY: Byte = 7
    const val TYPE_CLOSE: Byte = 8
    /** 子进程捕获到的白名单目标应用播放音轨（已降采样为 16kHz MONO PCM16LE） */
    const val TYPE_REMOTE_PLAYBACK_PCM_16K: Byte = 9
    /** 宿主开关白名单目标应用播放内录（payload: 1 byte, 1=开启, 0=暂停） */
    const val TYPE_SET_REMOTE_CAPTURE: Byte = 10
    /** 宿主原地热更新 Mix 2（下行拾音轨与原声静音策略，零触碰 Mix 1 虚拟麦；payload: UTF-8 JSON） */
    const val TYPE_RECONFIG_REMOTE_POLICY: Byte = 11

    data class Frame(
        val type: Byte,
        val payload: ByteArray,
    )

    @Throws(IOException::class)
    fun writeFrame(out: DataOutputStream, type: Byte, payload: ByteArray = ByteArray(0)) {
        if (payload.size > MAX_PAYLOAD_BYTES) {
            throw IOException("Payload too large: ${payload.size}")
        }
        out.writeInt(MAGIC)
        out.writeByte(type.toInt())
        out.writeByte(0)
        out.writeShort(0)
        out.writeInt(payload.size)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    /**
     * 在 stdio 管道首帧读取前自动跳过可能存在的非协议前缀杂散字节，精确同步到 [MAGIC] 后解析首帧。
     */
    @Throws(IOException::class)
    fun readFrameAfterSync(input: DataInputStream, maxSkipBytes: Int = 4096): Frame? {
        var window = 0
        var matchedBytes = 0
        var skipped = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            window = (window shl 8) or (b and 0xFF)
            matchedBytes++
            if (matchedBytes >= 4 && window == MAGIC) {
                return readFrameBodyAfterMagic(input)
            }
            if (matchedBytes > 4) {
                skipped++
                if (skipped > maxSkipBytes) {
                    throw IOException("Bridge magic sync exceeded $maxSkipBytes bytes")
                }
            }
        }
    }

    @Throws(IOException::class)
    fun readFrame(input: DataInputStream): Frame? {
        val magic = try {
            input.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (magic != MAGIC) {
            throw IOException("Invalid bridge magic: 0x${magic.toString(16)}")
        }
        return readFrameBodyAfterMagic(input)
    }

    @Throws(IOException::class)
    private fun readFrameBodyAfterMagic(input: DataInputStream): Frame {
        val type = input.readByte()
        input.readByte() // flags
        input.readShort() // reserved
        val length = input.readInt()
        if (length < 0 || length > MAX_PAYLOAD_BYTES) {
            throw IOException("Invalid bridge frame length: $length")
        }
        val payload = ByteArray(length)
        if (length > 0) {
            input.readFully(payload)
        }
        return Frame(type, payload)
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

data class BridgeTelemetry(
    val state: String = "idle",
    val micDevice: String = "-",
    val trackDevice: String = "-",
    val silenced: Boolean = false,
    val micRms: Int = 0,
    val queueMs: Int = 0,
    val targetRecording: Boolean = false,
    val recordingTargetUid: Int = 0,
    val activeTargetRecCount: Int = 0,
    val targetRecDevice: String = "-",
    val remoteCaptureReady: Boolean = false,
    val muteOriginalActive: Boolean = false,
    val policyRev: Long = 0L,
    val bridgeUid: Int = 0,
    val error: String = "",
)
